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
                .put("voice", "zh_female_vv_jupiter_bigtts");
        JSONObject session = new JSONObject()
                .put("model", "1.2.6.1")
                .put("instructions", "你是豆包，请用中文自然、简短地回答，每次一到三句话。")
                .put("audio", new JSONObject().put("input", input).put("output", output));
        return new JSONObject().put("type", "session.create").put("session", session);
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

        boolean useCall = !new File("/data/data/local.lx04.doubao.screen/files/use_music_stream").isFile();
        int streamType = useCall ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC;
        double outGain = 1.0;
        try {
            File gainFile = new File("/data/data/local.lx04.doubao.screen/files/out_gain");
            if (gainFile.isFile()) {
                byte[] bytes = new byte[32];
                FileInputStream in = new FileInputStream(gainFile);
                int n = in.read(bytes);
                in.close();
                double parsed = Double.parseDouble(new String(bytes, 0, Math.max(0, n), StandardCharsets.UTF_8).trim());
                if (parsed >= 0.5 && parsed <= 2.0) outGain = parsed;
            }
        } catch (Exception ignored) {}

        int captureMin = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int playMin = AudioTrack.getMinBufferSize(OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        final AudioRecord capture = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT, Math.max(captureMin, 32000));
        final AudioTrack playback = new AudioTrack(streamType, OUTPUT_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(playMin, 9600), AudioTrack.MODE_STREAM);
        try { playback.setVolume(1.0f); } catch (Throwable ignored) {}

        final double playGain = outGain;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong framesWritten = new AtomicLong(0);
        final Object outputLock = new Object();
        final AtomicBoolean speaking = new AtomicBoolean(false);
        final AtomicBoolean audioDone = new AtomicBoolean(false);
        final AtomicBoolean responseDone = new AtomicBoolean(false);
        final AtomicBoolean responseHasAudio = new AtomicBoolean(false);
        final AtomicLong playBase = new AtomicLong(playback.getPlaybackHeadPosition() & 0xffffffffL);
        final ScreenText screen = new ScreenText();
        final long[] lastScreen = {0};
        final long[] resumeAt = {0};
        final long[] appendCount = {0};
        final long[] audioDoneAt = {0};
        final Runnable finishResponse = new Runnable() {
            public void run() {
                try {
                    screen.complete();
                    UiBridge.update(screen.snapshot("listening"));
                    speaking.set(false);
                    audioDone.set(false);
                    responseDone.set(false);
                    resumeAt[0] = SystemClock.elapsedRealtime() + 250;
                    synchronized (ws) { ws.sendText("{\"type\":\"input_audio_unmute.commit\"}"); }
                    System.out.println("DIRECT_UNMUTE appended=" + appendCount[0]);
                } catch (Exception e) {
                    System.out.println("DIRECT_UNMUTE_ERR " + e.getClass().getSimpleName());
                    running.set(false);
                }
            }
        };
        SessionControl.clear();
        SessionControl.active = true;

        Thread receiver = new Thread(new Runnable() {
            public void run() {
                try {
                    while (running.get()) {
                        String message;
                        try {
                            message = ws.receive(15000);
                        } catch (java.util.concurrent.TimeoutException timeout) {
                            continue; // idle wait is normal; do not end the session
                        }
                        if (message == null) break;
                        JSONObject event = new JSONObject(message);
                        String kind = event.optString("type", "");
                        if (!"response.output_audio.delta".equals(kind)
                                && !"input_audio_transcription.delta".equals(kind)) {
                            System.out.println("DIRECT_EVT " + kind + " speaking=" + speaking.get()
                                    + " audioDone=" + audioDone.get() + " responseDone=" + responseDone.get());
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
                        if ("response.created".equals(kind)) {
                            audioDone.set(false);
                            responseDone.set(false);
                            responseHasAudio.set(false);
                            audioDoneAt[0] = 0;
                        }
                        if ("response.created".equals(kind) || "response.output_audio.delta".equals(kind)) {
                            if (!speaking.get()) {
                                speaking.set(true);
                                synchronized (ws) { ws.sendText("{\"type\":\"input_audio_mute.commit\"}"); }
                            }
                        }
                        if ("response.output_audio.delta".equals(kind)) {
                            responseHasAudio.set(true);
                            byte[] pcm = android.util.Base64.decode(event.optString("delta", ""), android.util.Base64.DEFAULT);
                            synchronized (outputLock) {
                                int offset = 0;
                                while (offset < pcm.length && running.get()) {
                                    int len = Math.min(960, pcm.length - offset);
                                    len = len / 2 * 2;
                                    if (len <= 0) break;
                                    short[] samples = new short[len / 2];
                                    for (int i = 0; i < samples.length; i++) {
                                        int v = (pcm[offset + 2 * i] & 0xff) | ((pcm[offset + 2 * i + 1] & 0xff) << 8);
                                        samples[i] = softClip((short) v, playGain);
                                    }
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
                            audioDone.set(true);
                            audioDoneAt[0] = SystemClock.elapsedRealtime();
                            System.out.println("DIRECT_AUDIO_DONE played=" + playedFrames(playback, playBase.get())
                                    + " written=" + framesWritten.get());
                            // Unmute after response.done, matching the relay's PLAYED ACK timing.
                        }
                        if ("response.done".equals(kind)) {
                            responseDone.set(true);
                            if (speaking.get() && (!responseHasAudio.get() || audioDone.get())) finishResponse.run();
                        }
                        if ("response.canceled".equals(kind)) {
                            screen.interrupt();
                            synchronized (outputLock) {
                                playBase.set(playback.getPlaybackHeadPosition() & 0xffffffffL);
                                playback.pause(); playback.flush(); framesWritten.set(0); playback.play();
                            }
                            finishResponse.run();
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
            while (running.get() && SessionControl.enabled && SystemClock.elapsedRealtime() < deadline) {
                long now = SystemClock.elapsedRealtime();
                if (speaking.get() && audioDone.get() && !responseDone.get()
                        && audioDoneAt[0] > 0 && now - audioDoneAt[0] > 3000) {
                    System.out.println("DIRECT_UNMUTE_FALLBACK response.done missing");
                    finishResponse.run();
                }
                String command = SessionControl.poll();
                if (command != null) {
                    synchronized (outputLock) {
                        playBase.set(playback.getPlaybackHeadPosition() & 0xffffffffL);
                        playback.pause(); playback.flush(); framesWritten.set(0); playback.play();
                    }
                    speaking.set(false);
                    if ("interrupt".equals(command)) {
                        screen.interrupt();
                        synchronized (ws) { ws.sendText("{\"type\":\"response.cancel\"}"); }
                    } else if ("end".equals(command)) {
                        running.set(false);
                        break;
                    }
                }
                int count = capture.read(pcm, 0, pcm.length, AudioRecord.READ_NON_BLOCKING);
                if (count < 0) throw new IllegalStateException("Capture read failed: " + count);
                if (count == 0) { SystemClock.sleep(5); continue; }
                if (count % 2 != 0) throw new IllegalStateException("Incomplete stereo frame");
                for (int i = 0; i < count; i += 2) {
                    double sample = pcm[i];
                    double filtered = alpha * (previousOutput + sample - previousInput);
                    previousInput = sample; previousOutput = filtered;
                    int amplified = (int) Math.round(filtered * 12.0);
                    if (amplified < -32768) amplified = -32768;
                    if (amplified > 32767) amplified = 32767;
                    partial.write(amplified & 0xff);
                    partial.write((amplified >>> 8) & 0xff);
                }
                byte[] buffered = partial.toByteArray();
                int usable = buffered.length / PACKET_BYTES * PACKET_BYTES;
                if (usable > 0) {
                    byte[] remaining = new byte[buffered.length - usable];
                    System.arraycopy(buffered, usable, remaining, 0, remaining.length);
                    partial.reset(); partial.write(remaining, 0, remaining.length);
                    int offset = 0;
                    while (offset < usable && running.get()) {
                        if (!speaking.get() && SystemClock.elapsedRealtime() >= resumeAt[0]) {
                            String audio = android.util.Base64.encodeToString(buffered, offset, PACKET_BYTES,
                                    android.util.Base64.NO_WRAP);
                            JSONObject append = new JSONObject().put("type", "input_audio_buffer.append").put("audio", audio);
                            synchronized (ws) { ws.sendText(append.toString()); }
                            appendCount[0]++;
                            if (appendCount[0] % 100 == 0)
                                System.out.println("DIRECT_APPEND count=" + appendCount[0]);
                        }
                        offset += PACKET_BYTES;
                    }
                }
            }
        } finally {
            running.set(false);
            try { synchronized (ws) { ws.sendText("{\"type\":\"session.close\"}"); } } catch (Exception ignored) {}
            ws.close();
            SessionControl.clear();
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
