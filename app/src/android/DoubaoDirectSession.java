import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** Buyer-key direct Seeduplex session: no relay host, no cloud key on our side. */
public final class DoubaoDirectSession {
    private static final int SAMPLE_RATE = 16000;
    private static final int OUTPUT_RATE = 24000;
    private static final int PACKET_BYTES = 640;
    private static final String GREETING = "你好，我是豆包。请说吧。";
    private static final String FILES_DIR = "/data/data/local.lx04.doubao.screen/files";
    /** 语音打断（播报中再说唤醒词）：旧 MIC 裸麦通路门限。 */
    private static final double BARGE_MIN_RMS = 180.0;
    /** VOICE_COMMUNICATION 通路（HAL 已做 AGC+NS+AEC）的打断门限：低于正常说话电平、高于静默残差。 */
    private static final double BARGE_MIN_RMS_CLEAN = 260.0;
    private static final double BARGE_TARGET_RMS = 2600.0;
    private static final int BARGE_LOUD_BLOCKS = 3;
    private static final int BARGE_BLOCK_FRAMES = 320;
    private static final long BARGE_COOLDOWN_MS = 3000;
    private static final long CANCEL_ACK_TIMEOUT_MS = 5000;
    /** 本地人声插话兜底（不依赖固定唤醒词）：播报期连续 5 块 20ms 超过门限才打断，避开背景音/残余回声。 */
    private static final double LOCAL_BARGE_MIN_RMS = 2200.0;
    private static final int LOCAL_BARGE_BLOCK_FRAMES = 320;
    private static final int LOCAL_BARGE_LOUD_BLOCKS = 6;
    private static final long LOCAL_BARGE_COOLDOWN_MS = 6000;
    /** 每轮播报起始 1.2 秒内不触发本地插话，避免欢迎语/回答开头被误清。 */
    private static final long LOCAL_BARGE_GRACE_MS = 2000;

    /** Conservative explicit exit phrases; identical to relay's session_policy.is_goodbye. */
    private static boolean isGoodbye(String text) {
        if (text == null) return false;
        String compact = text.replaceAll("[\\s，。！？、,.!?：:~～]+", "");
        return compact.matches("(?:好的?|嗯|豆包|谢谢)?(?:再见|拜拜|结束对话|退出对话|不聊了|先这样吧|别说了|停一下|闭嘴)(?:豆包|了|吧)?");
    }

    private static JSONObject config(String path) throws Exception {
        File file = new File(path);
        if (file.length() > 4096) throw new IllegalArgumentException("Config too large");
        byte[] bytes = new byte[(int) file.length()];
        FileInputStream in = new FileInputStream(file);
        int n = in.read(bytes);
        in.close();
        return new JSONObject(new String(bytes, 0, Math.max(0, n), StandardCharsets.UTF_8));
    }

    private static JSONObject sessionCreate() throws Exception {
        JSONObject input = new JSONObject().put("format", new JSONObject()
                .put("type", "pcm").put("rate", SAMPLE_RATE));
        JSONObject output = new JSONObject()
                .put("format", new JSONObject().put("type", "pcm_s16le").put("rate", OUTPUT_RATE))
                .put("voice", ApiKeyStore.voiceType())
                .put("loudness", ApiKeyStore.dialogLoudness());
        JSONObject session = new JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("model", "1.2.6.1")
                .put("instructions", "你是豆包，请用中文自然、简短地回答，每次一到三句话。")
                .put("audio", new JSONObject().put("input", input).put("output", output));
        // extension 必须与 session 平级放在 session.create 顶层；与官方 Python/Web demo 一致。
        JSONObject extra = new JSONObject();
        if (ApiKeyStore.musicEnabled()) extra.put("enable_music", true);
        if (ApiKeyStore.websearchEnabled()) {
            extra.put("enable_volc_websearch", true).put("volc_websearch_type", "web_2.0");
        }
        JSONObject create = new JSONObject().put("type", "session.create").put("session", session);
        if (extra.length() > 0) {
            create.put("extension", new JSONObject().put("dialog", new JSONObject().put("extra", extra)));
        }
        return create;
    }

    /** Two bounded dialogue turns, matching the relay's screen_text.py contract. */
    private static final class ScreenText {
        final String session = Long.toHexString(System.currentTimeMillis()) + Long.toHexString(
                (System.nanoTime() ^ (long) (Math.random() * Long.MAX_VALUE)) & 0xffffffffL);
        JSONObject current;
        ScreenText() throws Exception {
            current = new JSONObject().put("id", 1).put("user", "")
                    .put("assistant", GREETING).put("status", "listening");
        }
        JSONObject previous = null;
        int turnId = 1;
        boolean asrOpen = false, textOpen = false, textFinal = false, awaitingUser = false;
        String textMode = null, inputId = null;
        // Retired keys are committed only at archive() time, never on the first
        // response event of the current turn (that used to swallow all text deltas).
        final java.util.ArrayDeque<String> retired = new java.util.ArrayDeque<String>();
        final java.util.ArrayDeque<String> retiredInputs = new java.util.ArrayDeque<String>();
        final java.util.ArrayDeque<String> events = new java.util.ArrayDeque<String>();
        final HashSet<String> responseKeys = new HashSet<String>();

        private static String shortText(String s, int max, boolean tail) {
            if (s == null) return "";
            s = s.replaceAll("\\s+", " ").trim();
            return s.length() <= max ? s : (tail ? "…" + s.substring(s.length() - max) : s.substring(0, max) + "…");
        }

        private static void push(java.util.ArrayDeque<String> q, String value) {
            q.add(value);
            if (q.size() > 128) q.removeFirst();
        }

        private static String responseKey(JSONObject e) {
            String value = e.optString("response_id", null);
            if (value == null || value.isEmpty()) {
                JSONObject response = e.optJSONObject("response");
                if (response != null) value = response.optString("id", null);
            }
            if (value != null && !value.isEmpty()) return "response:" + value;
            String itemId = e.optString("item_id", null);
            return itemId != null && !itemId.isEmpty() ? "item:" + itemId : null;
        }

        private boolean responseAllowed(JSONObject e) {
            if (awaitingUser) return false;
            String key = responseKey(e);
            if (key != null && retired.contains(key)) return false;
            String itemId = e.optString("item_id", null);
            return itemId == null || !retired.contains("item:" + itemId);
        }

        private void archive(String status) throws Exception {
            String user = current.optString("user", "");
            if (!user.isEmpty()) {
                previous = new JSONObject()
                        .put("id", turnId)
                        .put("user", shortText(user, 100, false))
                        .put("assistant", shortText(current.optString("assistant", ""), 180, true))
                        .put("status", status);
            }
            for (String key : responseKeys) push(retired, key);
            if (inputId != null) push(retiredInputs, inputId);
        }

        private void newTurn() throws Exception {
            turnId++;
            current = new JSONObject().put("id", turnId).put("user", "")
                    .put("assistant", "").put("status", "listening");
            responseKeys.clear();
            textOpen = false; textFinal = false; textMode = null;
            asrOpen = false; inputId = null; awaitingUser = false;
        }

        private void startUser(String itemId) throws Exception {
            if (asrOpen && (itemId == null || inputId == null || itemId.equals(inputId))) {
                if (itemId != null) inputId = itemId;
                return;
            }
            if (current.optString("user", "").isEmpty()) {
                for (String key : responseKeys) push(retired, key);
                responseKeys.clear();
                current.put("assistant", "");
                textOpen = false; textMode = null; textFinal = false;
            } else {
                archive("complete".equals(current.optString("status")) ? "complete" : "interrupted");
                newTurn();
            }
            awaitingUser = false;
            asrOpen = true;
            inputId = itemId;
            current.put("status", "listening");
        }

        boolean interrupt() throws Exception {
            if (awaitingUser) return false;
            archive("interrupted");
            newTurn();
            awaitingUser = true;
            return true;
        }

        void complete() throws Exception {
            if (!awaitingUser) current.put("status", "complete");
        }

        boolean event(JSONObject e) throws Exception {
            String kind = e.optString("type", "");
            String eventId = e.optString("event_id", null);
            if (eventId != null && !eventId.isEmpty()) {
                if (events.contains(eventId)) return false;
                push(events, eventId);
            }
            if (kind.contains("input_audio_transcription.")) {
                String itemId = e.optString("item_id", null);
                if (itemId != null && retiredInputs.contains(itemId)) return false;
                if (kind.endsWith(".started")) {
                    startUser(itemId);
                    return true;
                }
                if (kind.endsWith(".delta") || kind.endsWith(".completed")) {
                    String value = kind.endsWith(".delta") ? e.optString("delta", "")
                            : e.optString("transcript", e.optString("text", ""));
                    if (value.isEmpty()) return false;
                    if (!asrOpen) {
                        if (itemId != null && itemId.equals(inputId) && kind.endsWith(".delta")) return false;
                        if (kind.endsWith(".completed") && value.equals(current.optString("user"))
                                && (itemId == null || itemId.equals(inputId))) return false;
                        startUser(itemId);
                    }
                    current.put("user", shortText(value, 1200, false));
                    String cmdEmotion = EmotionEngine.feedUserText(value);
                    if (cmdEmotion != null) {
                        UiBridge.avatarEmotion(cmdEmotion);
                        System.out.println("AVATAR_CMD user=\"" + shortText(value, 40, true)
                                + "\" -> " + cmdEmotion);
                    }
                    if (kind.endsWith(".completed")) {
                        asrOpen = false;
                        current.put("status", "thinking");
                    }
                    return true;
                }
                return false;
            }
            if (!kind.startsWith("response.") || !responseAllowed(e)) return false;
            String key = responseKey(e);
            if (key != null) responseKeys.add(key);
            String itemId = e.optString("item_id", null);
            if (itemId != null) responseKeys.add("item:" + itemId);
            if (kind.equals("response.created")) {
                if (textFinal) return false;
                current.put("status", "responding");
                return true;
            }
            if (kind.equals("response.output_text.delta")) {
                if (textFinal) return false;
                String piece = e.optString("delta", "");
                if (piece.isEmpty()) return false;
                String inferred=EmotionEngine.feedText(piece);
                if(!"neutral".equals(inferred))UiBridge.avatarEmotion(inferred);
                String prev = current.optString("assistant", "");
                if (!textOpen) {
                    current.put("assistant", shortText(piece, 4000, false));
                    textOpen = true;
                } else if ("snapshot".equals(textMode)) {
                    current.put("assistant", shortText(piece, 4000, false));
                } else if (piece.length() > prev.length() && piece.startsWith(prev)) {
                    textMode = "snapshot";
                    current.put("assistant", shortText(piece, 4000, false));
                } else {
                    current.put("assistant", shortText(prev + piece, 4000, false));
                }
                current.put("status", "responding");
                return true;
            }
            if (kind.equals("response.output_text.done")) {
                String value = e.optString("text", "");
                if (!value.isEmpty()) {
                    current.put("assistant", shortText(value, 4000, false));
                    textOpen = true;
                }
                complete();
                textFinal = true;
                return true;
            }
            if (kind.equals("response.done")) complete();
            return false;
        }

        JSONObject snapshot(String state) throws Exception {
            JSONObject out = new JSONObject()
                    .put("type", "ui").put("state", state).put("session", session)
                    .put("current", current)
                    .put("user", current.optString("user", ""))
                    .put("assistant", current.optString("assistant", ""));
            if (previous != null) out.put("previous", previous);
            return out;
        }
    }

    public static void run(String[] args) throws Exception {
        JSONObject cfg = config(args[0]);
        int seconds = cfg.getInt("seconds");
        String key = ApiKeyStore.read();
        if (!ApiKeyStore.validFormat(key)) throw new IllegalStateException("API_KEY_MISSING");
        long t0 = SystemClock.elapsedRealtime();
        WssClient ws = new WssClient();
        ws.connect("/api/v3/duplex/realtime/dialogue", key, 12000);
        System.out.println("DIRECT_WS_CONNECTED ms=" + (SystemClock.elapsedRealtime() - t0));
        synchronized (ws) { ws.sendText(sessionCreate().toString()); }
        while (true) {
            String message = ws.receive(10000);
            if (message == null) throw new IllegalStateException("CLOSED_BEFORE_SESSION_CREATED");
            JSONObject event = new JSONObject(message);
            String kind = event.optString("type", "");
            if ("error".equals(kind)) {
                throw new IllegalStateException("CLOUD_ERROR " + event.optJSONObject("error"));
            }
            if ("session.created".equals(kind)) break;
        }
        System.out.println("DIRECT_READY total_ms=" + (SystemClock.elapsedRealtime() - t0));
        UiBridge.state("listening", false, false);

        boolean useCall = !new File(FILES_DIR, "use_music_stream").isFile();
        int streamType = useCall ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC;
        // 语音打断与语音结束默认开启；建 no_voice_interrupt / no_voice_end 文件可分别关闭。
        boolean voiceInterrupt = !new File(FILES_DIR, "no_voice_interrupt").isFile();
        boolean voiceEnd = !new File(FILES_DIR, "no_voice_end").isFile();
        double outGain = 1.0;
        try {
            File gainFile = new File(FILES_DIR, "out_gain");
            if (gainFile.isFile()) {
                byte[] bytes = new byte[32];
                FileInputStream in = new FileInputStream(gainFile);
                int n = in.read(bytes);
                in.close();
                double parsed = Double.parseDouble(new String(bytes, 0, Math.max(0, n), StandardCharsets.UTF_8).trim());
                if (parsed >= 0.5 && parsed <= 2.0) outGain = parsed;
            }
        } catch (Exception ignored) {}
        // 应用内对话音量（0~100%，默认 100%）与系统音量无关，叠加在既有机型增益之上。
        outGain = outGain * ApiKeyStore.gainFactor() * (ApiKeyStore.dialogVolume() / 100.0);
        System.out.println("VOLUME_CFG percent=" + ApiKeyStore.dialogVolume()
                + " gain_percent=" + ApiKeyStore.gainPercent()
                + " loudness=" + ApiKeyStore.dialogLoudness() + " play_gain=" + String.format("%.2f", outGain));

        // 采集通路对齐（1.4.7 起为默认）：与待机 WakeEndpoint 统一为
        // VOICE_COMMUNICATION + MONO + AcousticEchoCanceler，并让 AudioTrack 与
        // AudioRecord 共用 audioSessionId，使系统 AEC 拿到播放参考。
        // HAL 内已做 AGC + NS + AEC（实测采集与播放参考相关性仅 0.14，线性回声
        // 已被消掉），绝不能再叠 ×12 放大；旧裸 MIC 通路仅留 legacy_mic_barge 回退。
        final boolean legacyMic = new File(FILES_DIR, "legacy_mic_barge").isFile();
        final int capChannel = legacyMic ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        final int capSource = legacyMic ? MediaRecorder.AudioSource.MIC : MediaRecorder.AudioSource.VOICE_COMMUNICATION;
        double barMin = legacyMic ? BARGE_MIN_RMS : BARGE_MIN_RMS_CLEAN;
        try {
            File rmsFile = new File(FILES_DIR, "barge_min_rms");
            if (rmsFile.isFile()) {
                byte[] bytes = new byte[32];
                FileInputStream in = new FileInputStream(rmsFile);
                int n = in.read(bytes);
                in.close();
                double parsed = Double.parseDouble(new String(bytes, 0, Math.max(0, n), StandardCharsets.UTF_8).trim());
                if (parsed >= 50 && parsed <= 8000) barMin = parsed;
            }
        } catch (Exception ignored) {}
        final double bargeMin = barMin;
        int captureMin = AudioRecord.getMinBufferSize(SAMPLE_RATE, capChannel, AudioFormat.ENCODING_PCM_16BIT);
        int playMin = AudioTrack.getMinBufferSize(OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        final AudioRecord capture = new AudioRecord(capSource, SAMPLE_RATE,
                capChannel, AudioFormat.ENCODING_PCM_16BIT, Math.max(captureMin, 32000));
        // 不再额外叠加 AcousticEchoCanceler：VOICE_COMMUNICATION 的 HAL 已内置 AEC/NS/AGC，
        // 再叠一层会在播报期把近端人声一起压制，导致云端无法实时判停插话。
        System.out.println("DIRECT_CAPTURE src=" + (legacyMic ? "MIC" : "VOICE_COMMUNICATION")
                + " ch=" + (legacyMic ? "STEREO" : "MONO") + " session=" + capture.getAudioSessionId());
        final AudioTrack playback = legacyMic
                ? new AudioTrack(streamType, OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(playMin, 9600), AudioTrack.MODE_STREAM)
                : new AudioTrack(streamType, OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(playMin, 9600), AudioTrack.MODE_STREAM,
                        capture.getAudioSessionId());
        try { playback.setVolume(1.0f); } catch (Throwable ignored) {}

        final double playGain = outGain;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong framesWritten = new AtomicLong(0);
        final Object outputLock = new Object();
        // 全双工标准流程（对照官方 Python/Web demo）：
        // 全程持续发送 input_audio_buffer.append，不发 input_audio_mute/unmute；
        // 云端在 transcription.started 时自行判停并让出，客户端只清空本地播放队列。
        final AtomicBoolean speaking = new AtomicBoolean(false);
        final AtomicBoolean cancelPending = new AtomicBoolean(false);
        final AtomicBoolean suppressOutput = new AtomicBoolean(false);
        final AtomicLong cancelStarted = new AtomicLong(0);
        final AtomicLong lastBarge = new AtomicLong(0);
        final AtomicLong speakingSince = new AtomicLong(0);
        // 云端 ASR 判停兜底：若已收到 started/delta 但迟迟无 completed，
        // 本地检测到持续静音后主动发官方 input_audio_buffer.commit 推一把。
        final AtomicBoolean asrActive = new AtomicBoolean(false);
        final AtomicBoolean asrCommitSent = new AtomicBoolean(false);
        final AtomicLong asrStarted = new AtomicLong(0);
        final AtomicLong playBase = new AtomicLong(playback.getPlaybackHeadPosition() & 0xffffffffL);
        final ScreenText screen = new ScreenText();
        final long[] lastScreen = {0};
        final long[] appendCount = {0};
        final Runnable clearPlayback = new Runnable() {
            public void run() {
                synchronized (outputLock) {
                    playBase.set(playback.getPlaybackHeadPosition() & 0xffffffffL);
                    playback.pause(); playback.flush(); framesWritten.set(0); playback.play();
                }
            }
        };
        SessionControl.clear();
        SessionControl.active = true;

        Thread receiver = new Thread(new Runnable() {
            public void run() {
                try {
                    double prosodySum = 0d, prosodySq = 0d, prosodyZcr = 0d;
                    int prosodyBlocks = 0, prosodySilent = 0;
                    while (running.get()) {
                        String message;
                        try {
                            message = ws.receive(15000);
                        } catch (java.util.concurrent.TimeoutException timeout) {
                            continue; // idle wait is normal
                        }
                        if (message == null) break;
                        JSONObject event = new JSONObject(message);
                        String kind = event.optString("type", "");
                        if ("response.canceled".equals(kind)) {
                            System.out.println("DIRECT_CANCELED");
                            cancelPending.set(false);
                            suppressOutput.set(false);
                            speaking.set(false);
                            clearPlayback.run();
                            UiBridge.update(screen.snapshot("listening"));
                            continue;
                        }
                        if (suppressOutput.get() && kind.startsWith("response.")) continue;
                        if (!"response.output_audio.delta".equals(kind)
                                && !"input_audio_transcription.delta".equals(kind)) {
                            System.out.println("DIRECT_EVT " + kind);
                        }
                        if ("error".equals(kind)) {
                            System.out.println("DIRECT_CLOUD_ERROR " + event.optJSONObject("error"));
                            UiBridge.state("error", false, false);
                            running.set(false);
                            break;
                        }
                        if ("session.closed".equals(kind)) {
                            System.out.println("DIRECT_SESSION_CLOSED");
                            break;
                        }
                        // 播报期的打断完全交给本地高置信度 VAD（见 LOCAL_BARGE_*）：
                        // 云端 transcription.started 会被残余回声误触发，不再据此清播放或 response.cancel，
                        // 避免「自己打断自己」；这里只保留事件日志便于诊断。
                        if ("conversation.item.input_audio_transcription.started".equals(kind)) {
                            System.out.println("DIRECT_USER_SPEECH cloud_started");
                            asrActive.set(true);
                            asrCommitSent.set(false);
                            asrStarted.set(SystemClock.elapsedRealtime());
                        }
                        if (kind.endsWith("input_audio_transcription.delta") && !asrActive.get()) {
                            asrActive.set(true);
                            asrCommitSent.set(false);
                            asrStarted.set(SystemClock.elapsedRealtime());
                        }
                        if (kind.endsWith("input_audio_transcription.completed")
                                || kind.endsWith("input_audio_transcription.failed")
                                || "response.created".equals(kind)) {
                            asrActive.set(false);
                            asrCommitSent.set(false);
                        }
                        if ("response.created".equals(kind)) {
                            EmotionEngine.reset();
                            UiBridge.avatarEmotion("neutral");
                        }
                        boolean changed = screen.event(event);
                        if (changed) {
                            String state = "listening";
                            if (kind.endsWith("input_audio_transcription.completed")) state = "thinking";
                            else if (kind.startsWith("response.")) state = "speaking";
                            long now = SystemClock.elapsedRealtime();
                            if (now - lastScreen[0] >= 120 || !kind.endsWith(".delta")) {
                                UiBridge.update(screen.snapshot(state));
                                lastScreen[0] = now;
                            }
                        }
                        if (voiceEnd && kind.endsWith("input_audio_transcription.completed")) {
                            String transcript = event.optString("transcript", event.optString("text", ""));
                            // 豆包会话中识别到「小爱同学」：立刻退出豆包并让出麦克风给小爱。
                            // 顺序与 WakeEndpoint 待机切换一致：先回桌面，再让守护进程重启 mivpm。
                            if (transcript.contains("小爱同学")) {
                                System.out.println("DIRECT_SWITCH_XIAOAI " + transcript);
                                clearPlayback.run();
                                SessionControl.paused = true;
                                UiBridge.state("switching", false, false);
                                new Thread(new Runnable() {
                                    public void run() {
                                        SystemClock.sleep(600);
                                        SessionControl.writeSwitchRequest("xiaoai");
                                    }
                                }).start();
                                running.set(false);
                                break;
                            }
                            if (isGoodbye(transcript) || transcript.contains("结束对话")
                                    || transcript.contains("退出对话") || transcript.contains("不聊了")) {
                                System.out.println("DIRECT_GOODBYE " + transcript);
                                clearPlayback.run();
                                UiBridge.update(screen.snapshot("standby"));
                                running.set(false);
                                break;
                            }
                            // 播报期打断统一由本地 VAD 负责，云端 completed 不再触发 response.cancel。
                        }
                        if ("response.output_audio.started".equals(kind)
                                || "response.output_audio.delta".equals(kind)) {
                            if (!speaking.get()) speakingSince.set(SystemClock.elapsedRealtime());
                            speaking.set(true);
                        }
                        if ("response.output_audio.delta".equals(kind)) {
                            byte[] pcm = android.util.Base64.decode(event.optString("delta", ""), android.util.Base64.DEFAULT);
                            synchronized (outputLock) {
                                int offset = 0;
                                while (offset < pcm.length && running.get()) {
                                    int len = Math.min(960, pcm.length - offset);
                                    len = len / 2 * 2;
                                    if (len <= 0) break;
                                    short[] samples = new short[len / 2];
                                    double avatarSumSq = 0d;
                                    for (int i = 0; i < samples.length; i++) {
                                        int v = (pcm[offset + 2 * i] & 0xff) | ((pcm[offset + 2 * i + 1] & 0xff) << 8);
                                        samples[i] = softClip((short) v, playGain);
                                        avatarSumSq += (double) samples[i] * samples[i];
                                    }
                                    double meanRms = Math.sqrt(avatarSumSq / samples.length);
                                    int zc = 0;
                                    for (int i = 1; i < samples.length; i++)
                                        if ((samples[i] >= 0) != (samples[i - 1] >= 0)) zc++;
                                    prosodySum += meanRms;
                                    prosodySq += meanRms * meanRms;
                                    prosodyZcr += (double) zc / Math.max(1, samples.length - 1);
                                    prosodyBlocks++;
                                    if (meanRms < 220d) prosodySilent++;
                                    if (prosodyBlocks >= 5) {
                                        double avg = prosodySum / prosodyBlocks;
                                        double var = prosodySq / prosodyBlocks - avg * avg;
                                        EmotionEngine.feedProsody(avg, var,
                                                prosodyZcr / prosodyBlocks,
                                                (double) prosodySilent / prosodyBlocks);
                                        prosodySum = prosodySq = prosodyZcr = 0d;
                                        prosodyBlocks = 0;
                                        prosodySilent = 0;
                                    }
                                    UiBridge.avatarLevel(meanRms);
                                    int n = playback.write(samples, 0, samples.length);
                                    if (n <= 0) throw new IllegalStateException("Playback write failed");
                                    offset += len;
                                    framesWritten.addAndGet(n);
                                }
                            }
                        }
                        if ("response.output_audio.done".equals(kind)) {
                            long deadline = SystemClock.elapsedRealtime() + 3500;
                            while (running.get() && playedFrames(playback, playBase.get()) < framesWritten.get()
                                    && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10);
                            System.out.println("DIRECT_AUDIO_DONE played=" + playedFrames(playback, playBase.get())
                                    + " written=" + framesWritten.get());
                        }
                        if ("response.done".equals(kind) || "response.output_audio.done".equals(kind)) {
                            speaking.set(false);
                            UiBridge.update(screen.snapshot("listening"));
                        }
                    }
                } catch (Exception e) {
                    if (running.get()) System.out.println("DIRECT_RECV_STOP " + e.getClass().getSimpleName());
                    running.set(false);
                }
            }
        });
        receiver.setDaemon(true);

        Thread watchdog = new Thread(new Runnable() {
            public void run() {
                SystemClock.sleep((seconds + 20) * 1000L);
                running.set(false);
                ws.close();
            }
        });
        watchdog.setDaemon(true);
        if (seconds > 0) watchdog.start();

        try {
            if (capture.getState() != AudioRecord.STATE_INITIALIZED || playback.getState() != AudioTrack.STATE_INITIALIZED)
                throw new IllegalStateException("Audio initialization failed");
            playback.play();
            capture.startRecording();
            receiver.start();
            synchronized (ws) { ws.sendText("{\"type\":\"speech_text_buffer.commit\",\"text\":\"" + GREETING + "\"}"); }
            UiBridge.update(screen.snapshot("listening"));

            long deadline = seconds == 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() + seconds * 1000L;
            short[] pcm = new short[640];
            double previousInput = 0, previousOutput = 0;
            double alpha = Math.exp(-2 * Math.PI * 60 / SAMPLE_RATE);
            ByteArrayOutputStream partial = new ByteArrayOutputStream();
            final int step = legacyMic ? 2 : 1;
            final double inputGain = legacyMic ? 12.0 : 1.0;
            double bargeSumSq = 0, endSumSq = 0, avatarSumSq = 0;
            int bargeFilled = 0, loudBlocks = 0, endFilled = 0, silentBlocks = 0, avatarFilled = 0;
            while (running.get() && SessionControl.enabled && SystemClock.elapsedRealtime() < deadline) {
                long now = SystemClock.elapsedRealtime();
                if (cancelPending.get() && now - cancelStarted.get() > CANCEL_ACK_TIMEOUT_MS) {
                    System.out.println("DIRECT_CANCEL_TIMEOUT");
                    cancelPending.set(false);
                    suppressOutput.set(false);
                    speaking.set(false);
                    UiBridge.update(screen.snapshot("listening"));
                }
                String command = SessionControl.poll();
                if (command != null) {
                    clearPlayback.run();
                    if ("interrupt".equals(command)) {
                        // 官方客户端打断：只取消当前响应，会话继续，不结束对话。
                        cancelPending.set(true);
                        suppressOutput.set(true);
                        cancelStarted.set(now);
                        lastBarge.set(now);
                        UiBridge.update(screen.snapshot("interrupting"));
                        synchronized (ws) { ws.sendText("{\"type\":\"response.cancel\"}"); }
                        System.out.println("DIRECT_CANCEL_SENT");
                    } else if ("end".equals(command)) {
                        running.set(false);
                        break;
                    }
                }
                int count = capture.read(pcm, 0, pcm.length, AudioRecord.READ_NON_BLOCKING);
                if (count < 0) throw new IllegalStateException("Capture read failed: " + count);
                if (count == 0) { SystemClock.sleep(5); continue; }
                if (legacyMic && count % 2 != 0) throw new IllegalStateException("Incomplete stereo frame");
                for (int i = 0; i < count; i += step) {
                    double sample = pcm[i];
                    double filtered = alpha * (previousOutput + sample - previousInput);
                    previousInput = sample; previousOutput = filtered;
                    int amplified = (int) Math.round(filtered * inputGain);
                    if (amplified < -32768) amplified = -32768;
                    if (amplified > 32767) amplified = 32767;
                    // 播报期上行纯静音门控（与 250 中转一致）：残余回声不再被云端 ASR
                    // 拼成「你：…」；本地 VAD 用原始 amplified 独立判定人声，命中后
                    // cancelPending=true 即刻开闸，用户后续的话正常送云端。
                    boolean gateSilence = speaking.get() && !cancelPending.get();
                    int sendSample = gateSilence ? 0 : amplified;
                    partial.write(sendSample & 0xff);
                    partial.write((sendSample >>> 8) & 0xff);
                    endSumSq += (double) sendSample * sendSample;
                    avatarSumSq += (double) amplified * amplified;
                    if (++avatarFilled >= 480) {
                        UiBridge.avatarLevel(Math.sqrt(avatarSumSq / avatarFilled));
                        avatarSumSq = 0;
                        avatarFilled = 0;
                    }
                    // 本地人声插话兜底：播报期仅靠 RMS 判定，不依赖固定唤醒词。
                    boolean bargeActive = gateSilence
                            && now - speakingSince.get() > LOCAL_BARGE_GRACE_MS
                            && now - lastBarge.get() > LOCAL_BARGE_COOLDOWN_MS;
                    if (bargeActive) {
                        bargeSumSq += (double) amplified * amplified;
                        if (++bargeFilled == LOCAL_BARGE_BLOCK_FRAMES) {
                            double rms = Math.sqrt(bargeSumSq / bargeFilled);
                            if (rms > LOCAL_BARGE_MIN_RMS) {
                                if (++loudBlocks >= LOCAL_BARGE_LOUD_BLOCKS) {
                                    clearPlayback.run();
                                    cancelPending.set(true);
                                    suppressOutput.set(true);
                                    cancelStarted.set(SystemClock.elapsedRealtime());
                                    lastBarge.set(SystemClock.elapsedRealtime());
                                    UiBridge.update(screen.snapshot("interrupting"));
                                    synchronized (ws) { ws.sendText("{\"type\":\"response.cancel\"}"); }
                                    System.out.println("DIRECT_LOCAL_BARGE_TRIGGER rms=" + (int) rms);
                                    loudBlocks = 0;
                                    bargeActive = false;
                                }
                            } else loudBlocks = 0;
                            bargeSumSq = 0; bargeFilled = 0;
                        }
                    } else {
                        bargeSumSq = 0; bargeFilled = 0; loudBlocks = 0;
                    }
                }
                endFilled += count;
                if (endFilled >= 320) {
                    double endRms = Math.sqrt(endSumSq / endFilled);
                    if (asrActive.get() && !asrCommitSent.get() && !speaking.get()
                            && now - asrStarted.get() > 2500 && endRms < 180) {
                        if (++silentBlocks >= 40) {
                            asrCommitSent.set(true);
                            silentBlocks = 0;
                            synchronized (ws) {
                                ws.sendText("{\"type\":\"input_audio_buffer.commit\"}");
                            }
                            System.out.println("DIRECT_ASR_COMMIT_SENT rms=" + (int) endRms);
                        }
                    } else silentBlocks = 0;
                    endSumSq = 0; endFilled = 0;
                }
                byte[] buffered = partial.toByteArray();
                int usable = buffered.length / PACKET_BYTES * PACKET_BYTES;
                if (usable > 0) {
                    byte[] remaining = new byte[buffered.length - usable];
                    System.arraycopy(buffered, usable, remaining, 0, remaining.length);
                    partial.reset(); partial.write(remaining, 0, remaining.length);
                    for (int offset = 0; offset < usable && running.get(); offset += PACKET_BYTES) {
                        String audio = android.util.Base64.encodeToString(buffered, offset, PACKET_BYTES,
                                android.util.Base64.NO_WRAP);
                        JSONObject append = new JSONObject().put("type", "input_audio_buffer.append").put("audio", audio);
                        synchronized (ws) { ws.sendText(append.toString()); }
                        appendCount[0]++;
                        if (appendCount[0] % 100 == 0)
                            System.out.println("DIRECT_APPEND count=" + appendCount[0]);
                    }
                }
            }
        } finally {
            running.set(false);
            try { synchronized (ws) { ws.sendText("{\"type\":\"session.close\"}"); } } catch (Exception ignored) {}
            ws.close();
            SessionControl.clear();
            // 异常退出（建连后断流 / 采集初始化失败 / 接收线程异常）时界面可能还停在
            // listening，按钮走 SessionControl.request() 会被 active=false 拦截而失灵。
            // 仅在会话态补发 standby 复位，让「开始对话」与本地唤醒立刻可用。
            UiBridge.resetStaleSession();
            if (capture.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) capture.stop();
            capture.release();
            try { playback.stop(); } finally { playback.release(); }
            receiver.join(1000);
        }
    }

    /** AudioTrack head position is a 32-bit counter that does not reset on flush. */
    private static long playedFrames(AudioTrack track, long base) {
        long head = track.getPlaybackHeadPosition() & 0xffffffffL;
        long played = (head - base) & 0xffffffffL;
        return played < 0x80000000L ? played : 0L;
    }

    private static short softClip(short value, double gain) {
        int v = (int) Math.round(value * gain);
        int threshold = 26214;
        if (v > threshold) v = threshold + (int) Math.round((v - threshold) * 0.15);
        else if (v < -threshold) v = -threshold + (int) Math.round((v + threshold) * 0.15);
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        return (short) v;
    }
}
