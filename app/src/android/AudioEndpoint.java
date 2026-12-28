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
        // 单 APK 双模式：默认端侧直连（BYOK），无 Key 不自动回退中转，必须重新配置；
        // 在设置页人工切到「局域网中转」才走下面的中转通路。
        if (ApiKeyStore.directMode()) {
            if (!ApiKeyStore.validFormat(ApiKeyStore.read()))
                throw new IllegalStateException("API_KEY_MISSING");
            DoubaoDirectSession.run(args);
            return;
        }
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
        // 音箱设置页的偏好随握手上报；旧版中转服务忽略未知字段，保持兼容。
        hello.put("voice", ApiKeyStore.voiceType());
        hello.put("music", ApiKeyStore.musicEnabled());
        hello.put("websearch", ApiKeyStore.websearchEnabled());
        hello.put("loudness", ApiKeyStore.dialogLoudness());
        // 采集通路标识：VC = VOICE_COMMUNICATION + MONO（HAL 内置 AEC，电平与直连一致），
        // 中转据此把 PcmAdapter 增益从老 MIC 通路的 12 降到 1，避免削波与回声。
        hello.put("capture", "vc");
        send(out, 0, hello.toString().getBytes(StandardCharsets.UTF_8));
        if (in.readUnsignedByte() != 3 || !"ready".equals(new JSONObject(new String(body(in), StandardCharsets.UTF_8)).getString("type")))
            throw new IllegalStateException("Relay did not become ready");
        android.util.Log.i("DoubaoLatency","CONNECT tcp_ms="+(tTcp-tConn)
            +" ready_ms="+(android.os.SystemClock.elapsedRealtime()-tTcp)
            +" total_ms="+(android.os.SystemClock.elapsedRealtime()-tConn));
        } catch(Exception e) {socket.close();throw e;}
        socket.setSoTimeout(seconds==0?45000:(seconds + 20) * 1000);
        int captureMin = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int playMin = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (captureMin <= 0 || playMin <= 0) throw new IllegalStateException("Audio format unavailable");
        // 【2026-12-26 回声修复】与直连版 DoubaoDirectSession 对齐：
        // VOICE_COMMUNICATION + MONO，HAL 内置 AEC/NS/AGC；再让 AudioTrack 共用
        // capture.getAudioSessionId()，AEC 才能拿到播放参考并消掉豆包自己的声音。
        // 不再额外叠加 AcousticEchoCanceler.create()（1.4.11 实测双重 AEC 会压制近端人声）。
        final AudioRecord capture = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,16000,
                AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(captureMin,32000));
        System.out.println("IN_CFG src=VOICE_COMMUNICATION ch=MONO session="+capture.getAudioSessionId());
        // 【2026-12-16 音量重塑】用户反馈「豆包比小爱和其他音频都小，印象上要调到 80 左右才合适」。
        // 实测根因（dumpsys media.audio_flinger 的 "Stream volumes in dB"）：
        //   stream 3 = STREAM_MUSIC，被 ROM 施加固定衰减 —— 209 在 16/20 档是 −6 dB，
        //   250 在 10/20 档是 −18 dB；而 stream 0 = STREAM_VOICE_CALL 两台都是 0 dB。
        //   小爱之所以响，是它走 mdspeech 的 DSP 通道，整个绕过 Android 混音器，不吃这个衰减。
        // 所以播放改走 STREAM_VOICE_CALL（0 dB 衰减），并把数字增益从 0.95 提到 1.0。
        // 两条流都单独调好了 setVolume(1.0)，track 侧增益不吃亏。
        //
        // 兜底开关（都不建文件 = 用默认 VOICE_CALL）：
        //   files/use_music_stream      -> 退回 STREAM_MUSIC（万一 VOICE_CALL 在本机被路由到听筒/无声）
        //   files/out_gain              -> 数字增益倍数文本，如 "1.0" / "1.3" / "1.6"，默认 1.0
        // 增益是线性倍数，作用在解码后的 PCM 上；超过 1.0 时按软拐点限幅防削波，
        // 所以调大不会出现刺耳的方波失真，只会更响、动态略收。
        File filesDir=new File("/data/data/local.lx04.doubao.screen/files");
        boolean useMusicStream=new File(filesDir,"use_music_stream").isFile();
        int streamType=useMusicStream?AudioManager.STREAM_MUSIC:AudioManager.STREAM_VOICE_CALL;
        // 250 的 HAL AEC 只参考 STREAM_MUSIC（实测切 VOICE_CALL 时播报回声 RMS 7000~17000，
        // 切 MUSIC 后 0 次自我打断）；本机 MUSIC 满档仍被 ROM 固定扣 −12 dB，
        // 故默认 4× 数字补偿抵消衰减、保持与 VOICE_CALL 13/20 相当的响度，可被 out_gain 覆盖。
        double outGain=useMusicStream?4.0:1.0;
        try{
            File gf=new File(filesDir,"out_gain");
            if(gf.isFile()){
                String s;
                try(java.io.BufferedReader r=new java.io.BufferedReader(
                        new java.io.InputStreamReader(new FileInputStream(gf),StandardCharsets.UTF_8))){
                    s=r.readLine();
                }
                if(s!=null){
                    double v=Double.parseDouble(s.trim());
                    if(v>0.1&&v<=4.0)outGain=v;
                }
            }
        }catch(Throwable ignored){}
        // 应用内对话音量（0~100%，默认 100%，与系统音量无关），叠加在机型补偿之上。
        int volumePercent=80;
        try{
            File vf=new File(filesDir,"api_dialog_volume");
            if(vf.isFile()){
                String s;
                try(java.io.BufferedReader r=new java.io.BufferedReader(
                        new java.io.InputStreamReader(new FileInputStream(vf),StandardCharsets.UTF_8))){
                    s=r.readLine();
                }
                if(s!=null)volumePercent=Math.max(0,Math.min(100,Integer.parseInt(s.trim())));
            }
        }catch(Throwable ignored){}
        outGain=outGain*ApiKeyStore.gainFactor()*(volumePercent/100.0);
        final double PLAY_GAIN=outGain;
        System.out.println("OUT_CFG stream="+(useMusicStream?"MUSIC":"VOICE_CALL")
                +" gain_percent="+ApiKeyStore.gainPercent()+" gain="+PLAY_GAIN);
        System.out.println("VOLUME_CFG percent="+volumePercent);
        // 音量档位不在这里设：本 APK 没有 MODIFY_AUDIO_SETTINGS 权限，setStreamVolume 会被拒。
        // 改由守护脚本 doubao_toggle.sh 在「切入豆包模式」时用 shell 域的 media volume 抬到 16/20
        // （实测小爱会自己把档位改回 9~10，所以每次切入都补一次）。
        final AudioTrack playback = new AudioTrack(streamType,24000,
                AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(playMin,9600),
                AudioTrack.MODE_STREAM,capture.getAudioSessionId());
        try {playback.setVolume(1.0f);} catch(Throwable ignored) {}
        // VOICE_CALL 流如果被系统按通话路由处理，理论上可能走听筒。但 LX04 是纯扬声器设备
        // （无听筒硬件），而且强行 setSpeakerphoneOn(true) 会改动全局通话路由、可能反向干扰
        // 采集侧，风险大于收益，所以这里不做任何路由干预 —— 靠 OUT_CFG 日志 + 实测音量验证。
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicBoolean discard = new AtomicBoolean(false);
        final AtomicLong framesWritten = new AtomicLong();
        final Object outputLock=new Object();
        // 播报期上行回声门控：250 的 HAL AEC 残余仍会被云端 ASR 识别成用户输入
        // （静默时欢迎语被识别成「结束对话」），播报期间把上行压到 GATE_GAIN，
        // 仅由本地高置信度 VAD 开闸并触发打断。209 直连不走这里。
        final boolean echoGate=useMusicStream;
        final AtomicLong speakingSince=new AtomicLong(0);
        final AtomicBoolean gateOpen=new AtomicBoolean(false);
        System.out.println("GATE_CFG enabled="+echoGate+" gain=0.0 barge_rms=2800 grace=2000 cooldown=6000");
        SessionControl.clear();SessionControl.active=true;
        Thread receiver = new Thread(new Runnable() {
            public void run() {
                try {
                    double prosodySum = 0d, prosodySq = 0d, prosodyZcr = 0d;
                    int prosodyBlocks = 0, prosodySilent = 0;
                    while (running.get()) {
                        int kind = in.readUnsignedByte(); byte[] bytes = body(in);
                        if (kind == 2) {
                            if(discard.get())continue;
                            if(!SessionControl.speaking)speakingSince.set(SystemClock.elapsedRealtime());
                            SessionControl.speaking=true;
                            if (bytes.length % 2 != 0) throw new IllegalStateException("Misaligned output");
                            short[] pcm = new short[bytes.length / 2];
                            double avatarSumSq=0;
                            for (int i=0;i<pcm.length;i++) {
                                short value = (short)((bytes[2*i]&255) | ((bytes[2*i+1]&255)<<8));
                                // 线性增益 + 软拐点限幅（见 OUT_CFG 注释）。
                                // 限幅从 0.80 满幅开始压缩，保留 20% 余量，避免整数溢出成反相尖刺。
                                double v=value*PLAY_GAIN;
                                if(v>26214){v=26214+(v-26214)*0.15;if(v>32767)v=32767;}
                                else if(v<-26214){v=-26214+(v+26214)*0.15;if(v<-32768)v=-32768;}
                                pcm[i]=(short)v;
                                avatarSumSq+=(double)pcm[i]*pcm[i];
                            }
                            double meanRms = Math.sqrt(avatarSumSq / Math.max(1, pcm.length));
                            int zc = 0;
                            for (int i = 1; i < pcm.length; i++)
                                if ((pcm[i] >= 0) != (pcm[i - 1] >= 0)) zc++;
                            prosodySum += meanRms;
                            prosodySq += meanRms * meanRms;
                            prosodyZcr += (double) zc / Math.max(1, pcm.length - 1);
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
                            SessionControl.speaking=false;gateOpen.set(false);
                        } else if(kind==8) {
                            discard.set(false);SessionControl.speaking=false;gateOpen.set(false);
                        } else if (kind == 9) {
                            running.set(false);
                        } else if (kind == 4) {
                            UiBridge.state("error",false,false);
                            throw new IllegalStateException("Relay reported a session error");
                        } else if (kind == 3) {
                            JSONObject update=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
                            if("ui".equals(update.optString("type"))) {
                                if("speaking".equals(update.optString("state"))) {
                                    if(!SessionControl.speaking)speakingSince.set(SystemClock.elapsedRealtime());
                                    SessionControl.speaking=true;
                                }
                                UiBridge.update(update);
                            } else if("switch".equals(update.optString("type"))
                                    && "xiaoai".equals(update.optString("target"))) {
                                // 中转侧云端 ASR 识别到「小爱同学」：退出豆包，让麦给小爱。
                                System.out.println("RELAY_SWITCH_XIAOAI");
                                SessionControl.paused=true;
                                UiBridge.state("switching",false,false);
                                new Thread(new Runnable(){public void run(){
                                    SystemClock.sleep(600);
                                    SessionControl.writeSwitchRequest("xiaoai");
                                }}).start();
                                running.set(false);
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
            short[] pcm = new short[320];   // MONO 320 帧 = 20ms，发送时复制成双声道保持中转协议不变
        double previousInput=0,previousOutput=0,alpha=Math.exp(-2*Math.PI*60/16000);
        long lastInterrupt=0, lastGateBarge=0;
        double bargeGain=1.0;int loudBlocks=0, gateLoudBlocks=0;
            while (running.get() && SessionControl.enabled && SystemClock.elapsedRealtime() < deadline) {
                String command=SessionControl.poll();
                if(command!=null) {
                    synchronized(outputLock) {
                        discard.set(true);playback.pause();playback.flush();framesWritten.set(0);playback.play();
                    }
                    SessionControl.speaking=false;gateOpen.set(false);
                    send(out,7,("{\"command\":\""+command+"\"}").getBytes(StandardCharsets.UTF_8));
                    if("end".equals(command)){running.set(false);break;}
                    lastInterrupt=SystemClock.elapsedRealtime();
                }
                int count = capture.read(pcm,0,pcm.length,AudioRecord.READ_NON_BLOCKING);
                if (count < 0) throw new IllegalStateException("Capture read failed: " + count);
                if (count == 0) { SystemClock.sleep(5); continue; }
                long now = SystemClock.elapsedRealtime();
                // 60Hz 高通后 RMS：供旧 KWS 与新上行门控 VAD 共用，避免重复计算。
                double[] hp=new double[count];
                double hpSumSq=0;
                for(int i=0;i<count;i++) {
                    double sample=pcm[i],filtered=alpha*(previousOutput+sample-previousInput);
                    previousInput=sample;previousOutput=filtered;
                    hp[i]=filtered;hpSumSq+=filtered*filtered;
                }
                double rms=Math.sqrt(hpSumSq/Math.max(1,count));
                UiBridge.avatarLevel(rms);
                if(SessionControl.engine!=null && cfg.optBoolean("voice_interrupt",false) && SessionControl.speaking
                    && now-lastInterrupt>BARGE_COOLDOWN_MS) {
                    float[] mono=new float[count];
                    for(int i=0;i<count;i++)mono[i]=(float)hp[i];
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
                double sendGain=1.0;
                if(echoGate) {
                    boolean speakingNow=SessionControl.speaking;
                    if(speakingNow && !gateOpen.get()) {
                        // 播报起始 2s 宽限 + 6s 冷却 + 2800 门限/120ms，避免残余回声自打断；
                        // 正常音量说话（3000~8000）仍能可靠开闸插话。
                        if(now-speakingSince.get()>2000 && now-lastGateBarge>6000) {
                            gateLoudBlocks = rms>2800 ? gateLoudBlocks+1 : 0;
                            if(gateLoudBlocks>=6) {
                                gateOpen.set(true);
                                lastGateBarge=now;gateLoudBlocks=0;
                                SessionControl.request("interrupt");
                                System.out.println("GATE_OPEN_BARGE rms="+(int)rms);
                            }
                        } else gateLoudBlocks=0;
                    } else gateLoudBlocks=0;
                    // 实测 0.04(−28dB) 仍会被云端 ASR 拼出播报内容，播报期必须纯静音；
                // 插话由本地 VAD 独立判定，命中后开闸放行真人语音。
                if(speakingNow && !gateOpen.get()) sendGain=0.0;
                }
                // 单声道 AEC 后上行复制成 L=R 双声道，保持中转 HELLO(channels=2) 与
                // PcmAdapter(stereo->mono) 协议完全不变，只需在中转侧把增益降到 1.0。
                byte[] bytes = new byte[count*4];
                for (int i=0;i<count;i++) {
                    int v=(int)Math.round(pcm[i]*sendGain);
                    if(v<-32768)v=-32768; else if(v>32767)v=32767;
                    byte lo=(byte)v, hi=(byte)(v>>>8);
                    bytes[4*i]=lo; bytes[4*i+1]=hi;
                    bytes[4*i+2]=lo; bytes[4*i+3]=hi;
                }
                send(out,1,bytes);
            }
            if(running.get()) send(out,9,new byte[0]);
        } finally {
            running.set(false); socket.close();
            SessionControl.clear();
            // 中转链路异常退出同样补发 standby 复位，避免界面卡在 listening、按钮失灵。
            UiBridge.resetStaleSession();
            if (capture.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) capture.stop();
            capture.release();
            try { playback.stop(); } finally { playback.release(); }
            receiver.join(1000);
        }
    }
}
