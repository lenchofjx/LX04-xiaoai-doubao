import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/** Finite manual endpoint over a token-authenticated private LAN connection. */
public final class AudioEndpoint {
    private static final int MAX_FRAME = 262144;
    /** 【2026-12-09】barge-in 加固。旧实现是「TTS 播放期间无条件把麦克风喂给 KWS」：
     *  扬声器播出的回答被自己的麦克风收回去，再经过 filtered*12 硬钳位削成方波，
     *  KWS 极易假命中 -> 播报一半就被打断、进入听指令状态。
     *  现在要求：① 高通后能量明显高于回声/底噪 ② 连续若干块都够响（人在插话）
     *  ③ 用 RMS 归一化而不是固定增益，避免削波 ④ 打断后冷却 3 秒。
     *  另外 service-config.json 的 voice_interrupt 默认改为 false（只保留界面「打断」按钮），
     *  需要语音打断时把它改回 true 即可启用这套加固逻辑。 */
    private static final double BARGE_MIN_RMS=180.0;      // short 量级，低于此视为回声/底噪
    private static final double BARGE_TARGET_RMS=2600.0;
    private static final int BARGE_LOUD_BLOCKS=3;         // 连续 3 块（约 60ms）才算插话
    private static final long BARGE_COOLDOWN_MS=3000;
    private static synchronized void send(DataOutputStream out, int kind, byte[] bytes) throws Exception {
        if (bytes.length > MAX_FRAME) throw new IllegalArgumentException("Frame too large");
        out.writeByte(kind); out.writeInt(bytes.length); out.write(bytes); out.flush();
    }
    private static byte[] body(DataInputStream in) throws Exception {
        int length = in.readInt();
        if (length < 0 || length > MAX_FRAME) throw new IllegalArgumentException("Frame too large");
        byte[] bytes = new byte[length]; in.readFully(bytes); return bytes;
    }
    private static JSONObject config(String path) throws Exception {
        File file = new File(path);
        if (file.length() > 4096) throw new IllegalArgumentException("Config too large");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] b = new byte[1024]; int count;
            while ((count = in.read(b)) != -1) buffer.write(b, 0, count);
        }
        return new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
    }
    public static void run(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Session config required");
        JSONObject cfg = config(args[0]); int seconds = cfg.getInt("seconds");
        String host = cfg.getString("host");
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new IllegalArgumentException("IPv4 address required");
        InetAddress address = InetAddress.getByName(host);
        if ((seconds != 0 && (seconds < 10 || seconds > 120)) || !(address.isSiteLocalAddress() || address.isLoopbackAddress()))
            throw new IllegalArgumentException("Finite private-network session required");
        PcmPlayer.context();
        // 【2026-12-12 延迟打点】唤醒到出声之间这一段（建连 → hello → 服务端 ready）
        // 是最可能吃掉 1~2 秒的地方，量出来才好优化。
        long tConn=android.os.SystemClock.elapsedRealtime();
        final Socket socket = new Socket(); socket.setTcpNoDelay(true);
        final DataInputStream in;
        final DataOutputStream out;
        try {
        socket.connect(new InetSocketAddress(cfg.getString("host"), cfg.getInt("port")), 5000);
        long tTcp=android.os.SystemClock.elapsedRealtime();
        socket.setSoTimeout(15000);
        in = new DataInputStream(socket.getInputStream());
        out = new DataOutputStream(socket.getOutputStream());
        JSONObject hello = new JSONObject(); hello.put("version",1); hello.put("rate",16000);
        hello.put("channels",2); hello.put("token",cfg.getString("token"));
        send(out, 0, hello.toString().getBytes(StandardCharsets.UTF_8));
        if (in.readUnsignedByte() != 3 || !"ready".equals(new JSONObject(new String(body(in), StandardCharsets.UTF_8)).getString("type")))
            throw new IllegalStateException("Relay did not become ready");
        android.util.Log.i("DoubaoLatency","CONNECT tcp_ms="+(tTcp-tConn)
            +" ready_ms="+(android.os.SystemClock.elapsedRealtime()-tTcp)
            +" total_ms="+(android.os.SystemClock.elapsedRealtime()-tConn));
        } catch(Exception e) {socket.close();throw e;}
        socket.setSoTimeout(seconds==0?45000:(seconds + 20) * 1000);
        int captureMin = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int playMin = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (captureMin <= 0 || playMin <= 0) throw new IllegalStateException("Audio format unavailable");
        final AudioRecord capture = new AudioRecord(MediaRecorder.AudioSource.MIC,16000,
                AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT,Math.max(captureMin,32000));
        // 【2026-12-12 音量】小爱/小智在同样系统音量下明显更响，两个原因叠加：
        //  1) 下面那段 PCM 一直乘 0.5 —— 等于恒定 −6 dB 数字衰减（当初为了防削波加的）；
        //  2) 走 STREAM_MUSIC（媒体音量），本机 media 音量档位只有 12/20。
        // 现在把数字增益提到 0.95（+5.6 dB），并显式 setVolume(1.0)。
        // 仍然偏小的话，可以 touch 一个 use_voice_call_stream 标记走通话流（音量档位独立）。
        boolean useCallStream=new java.io.File("/data/data/local.lx04.doubao.screen/files/use_voice_call_stream").isFile();
        int streamType=useCallStream?android.media.AudioManager.STREAM_VOICE_CALL:AudioManager.STREAM_MUSIC;
        final AudioTrack playback = new AudioTrack(streamType,24000,
                AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(playMin,9600),AudioTrack.MODE_STREAM);
        try {playback.setVolume(1.0f);} catch(Throwable ignored) {}
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicBoolean discard = new AtomicBoolean(false);
        final AtomicLong framesWritten = new AtomicLong();
        final Object outputLock=new Object();
        SessionControl.clear();SessionControl.active=true;
        Thread receiver = new Thread(new Runnable() {
            public void run() {
                try {
                    while (running.get()) {
                        int kind = in.readUnsignedByte(); byte[] bytes = body(in);
                        if (kind == 2) {
                            if(discard.get())continue;
                            SessionControl.speaking=true;
                            if (bytes.length % 2 != 0) throw new IllegalStateException("Misaligned output");
                            short[] pcm = new short[bytes.length / 2];
                            for (int i=0;i<pcm.length;i++) {
                                short value = (short)((bytes[2*i]&255) | ((bytes[2*i+1]&255)<<8));
                                pcm[i] = (short)(value * 0.95);
                            }
                            int offset = 0;
                            while (offset < pcm.length && running.get()) {
                                synchronized(outputLock) {
                                    if(discard.get())break;
                                    int n=playback.write(pcm,offset,Math.min(480,pcm.length-offset));
                                    if(n<=0)throw new IllegalStateException("Playback write failed");
                                    offset+=n;framesWritten.addAndGet(n);
                                }
                            }
                        } else if (kind == 5) {
                            if(discard.get())continue;
                            int seq = new JSONObject(new String(bytes,StandardCharsets.UTF_8)).getInt("sequence");
                            long deadline = SystemClock.elapsedRealtime() + 3000;
                            while (running.get() && !discard.get() && (playback.getPlaybackHeadPosition() & 0xffffffffL) < framesWritten.get()
                                    && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10);
                            if(discard.get())continue;
                            if ((playback.getPlaybackHeadPosition() & 0xffffffffL) < framesWritten.get())
                                throw new IllegalStateException("Playback did not drain");
                            send(out,6,("{\"sequence\":"+seq+"}").getBytes(StandardCharsets.UTF_8));
                            SessionControl.speaking=false;
                        } else if(kind==8) {
                            discard.set(false);SessionControl.speaking=false;
                        } else if (kind == 9) {
                            running.set(false);
                        } else if (kind == 4) {
                            UiBridge.state("error",false,false);
                            throw new IllegalStateException("Relay reported a session error");
                        } else if (kind == 3) {
                            JSONObject update=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
                            if("ui".equals(update.optString("type"))) {
                                if("speaking".equals(update.optString("state")))SessionControl.speaking=true;
                                UiBridge.update(update);
                            }
                        } else if (kind != 3) {
                            throw new IllegalStateException("Unknown relay frame");
                        }
                    }
                } catch (Exception e) {
                    if (running.get()) System.out.println("OUTPUT_STOP " + e.getClass().getSimpleName());
                    running.set(false);
                }
            }
        });
        receiver.setDaemon(true);
        Thread watchdog = new Thread(new Runnable() {
            public void run() {
                SystemClock.sleep((seconds + 20) * 1000L);
                running.set(false);
                try { socket.close(); } catch (Exception ignored) { }
            }
        }); watchdog.setDaemon(true); if(seconds>0)watchdog.start();
        try {
            if (capture.getState() != AudioRecord.STATE_INITIALIZED || playback.getState() != AudioTrack.STATE_INITIALIZED)
                throw new IllegalStateException("Audio initialization failed");
            playback.play(); capture.startRecording(); receiver.start();
            long deadline = seconds==0?Long.MAX_VALUE:SystemClock.elapsedRealtime() + seconds * 1000L;
            short[] pcm = new short[640];
        double previousInput=0,previousOutput=0,alpha=Math.exp(-2*Math.PI*60/16000);
        long lastInterrupt=0;
        double bargeGain=1.0;int loudBlocks=0;
            while (running.get() && SessionControl.enabled && SystemClock.elapsedRealtime() < deadline) {
                String command=SessionControl.poll();
                if(command!=null) {
                    synchronized(outputLock) {
                        discard.set(true);playback.pause();playback.flush();framesWritten.set(0);playback.play();
                    }
                    SessionControl.speaking=false;
                    send(out,7,("{\"command\":\""+command+"\"}").getBytes(StandardCharsets.UTF_8));
                    if("end".equals(command)){running.set(false);break;}
                    lastInterrupt=SystemClock.elapsedRealtime();
                }
                int count = capture.read(pcm,0,pcm.length,AudioRecord.READ_NON_BLOCKING);
                if (count < 0) throw new IllegalStateException("Capture read failed: " + count);
                if (count == 0) { SystemClock.sleep(5); continue; }
                if (count % 2 != 0) throw new IllegalStateException("Incomplete stereo frame");
                if(SessionControl.engine!=null && cfg.optBoolean("voice_interrupt",false) && SessionControl.speaking
                    && SystemClock.elapsedRealtime()-lastInterrupt>BARGE_COOLDOWN_MS) {
                    float[] mono=new float[count/2];
                    double hpSumSq=0;
                    for(int i=0;i<mono.length;i++) {
                        double sample=pcm[2*i],filtered=alpha*(previousOutput+sample-previousInput);
                        previousInput=sample;previousOutput=filtered;
                        hpSumSq+=filtered*filtered;
                        mono[i]=(float)filtered;   // 先留原始高通值，整块统一定增益
                    }
                    double rms=Math.sqrt(hpSumSq/Math.max(1,mono.length));
                    if(rms>BARGE_MIN_RMS) {
                        double desired=BARGE_TARGET_RMS/rms;
                        if(desired<1)desired=1;
                        if(desired>40)desired=40;
                        bargeGain+=0.5*(desired-bargeGain);
                        for(int i=0;i<mono.length;i++) {
                            double v=mono[i]*bargeGain/32768.0;
                            mono[i]=(float)Math.max(-0.98,Math.min(0.98,v));
                        }
                        loudBlocks++;
                        // 只有「连续几块明显有人在说话」才把音频交给 KWS；
                        // TTS 回声能量平稳，达不到连续高能量，根本不会被喂进引擎。
                        if(loudBlocks>=BARGE_LOUD_BLOCKS && SessionControl.engine.feed(mono)) {
                            SessionControl.engine.reset();SessionControl.request("interrupt");
                            loudBlocks=0;
                        }
                    } else {
                        loudBlocks=0;bargeGain+=0.5*(1.0-bargeGain);
                    }
                } else {
                    loudBlocks=0;bargeGain+=0.5*(1.0-bargeGain);
                }
                byte[] bytes = new byte[count*2];
                for (int i=0;i<count;i++) { bytes[2*i]=(byte)pcm[i]; bytes[2*i+1]=(byte)(pcm[i]>>>8); }
                send(out,1,bytes);
            }
            if(running.get()) send(out,9,new byte[0]);
        } finally {
            running.set(false); socket.close();
            SessionControl.clear();
            if (capture.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) capture.stop();
            capture.release();
            try { playback.stop(); } finally { playback.release(); }
            receiver.join(1000);
        }
    }
}
