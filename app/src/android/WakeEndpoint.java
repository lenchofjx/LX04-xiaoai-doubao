import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;

/** Foreground-service local wake -> conversation -> standby loop. */
public final class WakeEndpoint {
    private static final int STOP=-1,PAUSE=0,WAKE=1,SWITCH=2;
    /** 【2026-12-11】词表变更：退出采集、释放麦克风、重建主引擎。 */
    private static final int RELOAD=3;
    /** 【2026-12-12】「测试唤醒词」窗口跑完（只判不唤醒）。 */
    private static final int TEST=4;
    /** 测试窗口长度。4 秒够说两遍唤醒词，又不至于让用户等太久。 */
    private static final long TEST_MS=4000;
    /** 语音切换命中后的冷却 / 抑制窗口：请求已发出、守护进程还没 PAUSE 的这几百毫秒里，
     *  别让同一句话又把主词带进一次对话。冷却 3 秒防「回到小爱」尾音重复触发，
     *  抑制 2 秒防同一句带进对话；缩短自 5 秒以消除「回到小爱」后要等 1~2 秒才能
     *  再喊「你好豆包」的迟滞（守护进程 3 秒后发 PASSIVE 已覆盖让麦窗口）。
     *  【2026-12-09】切回豆包（ACTION_RESUME）时会把 lastSwitchAt 清零，避免窗口把
     *  刚切回来后的第一句「豆包」也吞掉。 */
    private static final long SWITCH_COOLDOWN_MS=3000, SWITCH_SUPPRESS_MS=2000;
    /** 命中切换词后，最多等守护进程 PAUSE 多久。等到了就不采集（绝不与小爱双活）。 */
    private static final long SWITCH_WAIT_PAUSE_MS=3000;
    private static volatile long lastSwitchAt=-100000L;
    /** 供 VoiceService 在 ACTION_RESUME 时反射调用，清掉切换冷却。 */
    public static void clearSwitchCooldown() {lastSwitchAt=-100000L;}
    /**
     * 命中后回看多长的音频做「是豆包还是回到小爱」判别。125 块 × 20ms = 2.5s，
     * 足够覆盖四字切换词连同一段前导静音。
     * 【架构】待机只跑一个流式 spotter（wake.txt 里两条不同音素的词，离线实测主词
     * 11/13 召回完全不变）；第二个 spotter 只在命中那一刻把历史音频喂一遍做判别，
     * 不参与流式 feed。这样 CPU 与原来单引擎一致 —— 两个 spotter 并行流式跑会把
     * worst_feed_ms 从 150ms 推到 600ms、每 5 秒丢 20~35% 音频帧。
     */
    private static final int HISTORY_BLOCKS=125;
    /**
     * 历史窗口仍在用（切换词、dumpWav 都要），但「回放判别」已经不需要了：
     * 命中结果里直接带关键词（KwsEngine.feedKeyword），判别器引擎已删除。
     *
     * 留档：旧实现命中后要回放 125 块 × 2 遍 = 250 次 feed，真机实测 **2953ms**，
     * 而建连+等 relay ready 只有 438ms —— 用户感知的「唤醒后两秒才响应」几乎全在这里。
     */
    /** 麦克风静默超过这个时长就认为 HAL 卡死，强制重建 AudioRecord。 */
    private static final long STARVE_MS=3000;
    /**
     * 每次读取的帧数。实测本 ROM 上必须与 HAL 的投递周期对齐：取 320 帧（20ms）时
     * 稳态能跑满 16000 帧/秒；取 250ms 大块反而会让 read 卡死数秒（MIC_STARVED）。
     */
    private static final int BLOCK_FRAMES=320;
    /**
     * 采集前端改用 RMS 自适应归一化，取代原来的「固定 ×12 + clamp(±32767)」。
     * 固定增益在近场/大声时会把高通后的波形硬钳成方波，音素全毁：离线回放实测
     * 音量 scale≥0.8 时削波 19~22%，「一字一顿」「慢说」立刻唤不醒；改成 AGC 后
     * 8 档音量 × 4 种语速 32/32 全命中。增益本身不敏感（1~80 都能命中），关键是不削波。
     */
    private static final double AGC_TARGET_RMS=2600.0;   // short 量级，峰值因子 4~5 时 peak≈10000，远低于 32767
    /**
     * 【2026-12-12 实测校准】底噪门限原来写 30，是照着「正常手机麦克风」定的。
     * 本机 `MIC` 通路的实测值是：底噪 RMS≈2.6 计、正常说话 RMS≈10.7 计、峰值≈232 计（约 7.9 bit）。
     * 也就是说 30 这个门限是**底噪的 11 倍、正常说话的 2.8 倍** —— AGC 几乎永远不启动，
     * 模型长期吃的是 −43 dBFS 的近静音，只有在用户喊得够近够响时才偶尔被抬高一次。
     * 这正是「要喊好几次」「要凑近」「要一字一顿」的直接原因。
     * 改成 4 计（底噪的 1.5 倍）后，正常说话就能稳定触发；上限同步放宽到 300 倍（+50 dB），
     * 把 232 计的峰值抬到 0.3 附近，正好落在模型训练时的输入量级。
     */
    private static final double AGC_NOISE_FLOOR=12.0;
    /** 初始增益取 1（不是沿用旧代码的 12）、平滑取 0.5：开口后 ~40ms 就收敛，
     *  避免最响的前几个 block 在增益降下来之前先被削成方波（block 级仿真：
     *  init=12/smooth=.15 在 scale=1.0 时「一字一顿」仍失败、削波 10%；
     *  init=1/smooth=.50 为 16/16 命中、削波 3.7%）。
     *  【2026-12-12】上限 40 -> 300：本机信号太弱，40 倍只到 0.28 峰值，且一说话就顶到上限。
     *  平滑 0.5 -> 0.35：略微放慢，避免弱信号下增益随音节抖动、把包络压平。 */
    private static final double AGC_MIN_GAIN=1.0, AGC_MAX_GAIN=120.0, AGC_SMOOTH=0.25;
    /** 音源：默认走 VOICE_COMMUNICATION(7)。
     *  【2026-12-12 实测定案】同机对照 `com.huihongcloud.xiaozhi` v1.8（也是本地 sherpa-onnx KWS）
     *  抢到麦克风时的会话是：
     *     source=VOICE_COMMUNICATION, client=1ch 16000Hz, dev=1ch 16000Hz
     *  而我们此前一直用 VOICE_RECOGNITION/STEREO，实测会话是 2ch、读数只有 3~4 计。
     *  按这条通路打开后（MONO）立刻拿到 rmsL=639 / peakL=7030，比原来高 30~200 倍。
     *  marker 仍保留用于回退对照：
     *     use_mic      -> MIC(1)（裸麦，2ch，信号弱）
     *     use_voicerec -> VOICE_RECOGNITION(6)（带 AEC，会消掉自己扬声器的声音，且极闷）
     *  未打 marker 即默认通话用例。 */
    private static int audioSource() {
        File dir=new File("/data/data/local.lx04.doubao.screen/files");
        if(new File(dir,"use_mic").isFile()) return MediaRecorder.AudioSource.MIC;
        if(new File(dir,"use_voicerec").isFile()) return MediaRecorder.AudioSource.VOICE_RECOGNITION;
        return MediaRecorder.AudioSource.VOICE_COMMUNICATION;
    }
    private static String sourceName(int src) {
        if(src==MediaRecorder.AudioSource.VOICE_COMMUNICATION)return "VOICE_COMMUNICATION";
        if(src==MediaRecorder.AudioSource.VOICE_RECOGNITION)return "VOICE_RECOGNITION";
        if(src==MediaRecorder.AudioSource.MIC)return "MIC";
        return String.valueOf(src);
    }

    /** 声道：默认 MONO。
     *  【关键】VOICE_COMMUNICATION 在 HAL 上只有 1ch；我们过去按 STEREO 申请，
     *  拿到的是一条**永远不出数据**的流（5 秒只读到 17 帧、电平全 0），
     *  这也是"通话音源是死的"这个错误结论的来源。改成 MONO 后立刻正常。
     *  marker use_stereo 可切回 2ch 做对照。 */
    private static int channelConfig() {
        File dir=new File("/data/data/local.lx04.doubao.screen/files");
        if(new File(dir,"use_stereo").isFile()) return AudioFormat.CHANNEL_IN_STEREO;
        if(new File(dir,"use_defaultch").isFile()) return AudioFormat.CHANNEL_IN_DEFAULT;
        return AudioFormat.CHANNEL_IN_MONO;
    }
    private static String channelName(int cfg) {
        if(cfg==AudioFormat.CHANNEL_IN_MONO)return "MONO";
        if(cfg==AudioFormat.CHANNEL_IN_DEFAULT)return "DEFAULT";
        return "STEREO";
    }

    /**
     * 诊断落盘。logcat 在本机被 AudioALSACaptureDataClientMi 的 buffer overflow 刷屏，
     * 环形缓冲约 2 分钟就滚完（实测 1118 行），5 秒一条的 MIC_FLOW 根本留不住，
     * 所以同时写进外部私有目录，事后直接用 adb 拉文件看。
     * 超过 128KB 就整体重写，避免无限增长。
     */
    private static final String PROBE="/sdcard/Android/data/local.lx04.doubao.screen/files/mic_probe.log";
    private static void probe(String line) {
        System.out.println(line);
        try {
            File f=new File(PROBE);
            if(f.isFile()&&f.length()>131072)f.delete();
            try(FileOutputStream out=new FileOutputStream(f,true)) {
                out.write((line+"\n").getBytes("UTF-8"));
            }
        } catch(Throwable ignored) {}
    }

    /**
     * 滚动 15 秒环形缓冲：只要这一窗里出现过明显的语音电平，就把整个环形缓冲
     * 落成 WAV（覆盖写）。这样「人什么时候说的」不再重要——只要说过，最后一句
     * 一定在盘上，可以拉回 PC 用离线脚本复核，也能直接喂 KWS 看命不命中。
     * 这也是下一步「测试唤醒词」自检入口的底座。
     */
    private static final int DUMP_RATE=16000,DUMP_SECONDS=15;
    private static final float[] dumpRing=new float[DUMP_RATE*DUMP_SECONDS];
    private static int dumpPos=0,dumpFilled=0;
    /** 连着说好几遍时不能只留最后一句：按 0..4 轮转写 5 个文件，凑一小份真实语料。 */
    private static int dumpSeq=0;
    private static final String DUMP_DIR="/sdcard/Android/data/local.lx04.doubao.screen/files/";
    /** marker dump_raw：把「AGC 之前」的波形落盘，用来离线比较
     *  「不放大 / 快 AGC（现在这套）/ 慢 AGC / 固定增益」哪个才喂得动模型。
     *  只在诊断时打开——它绕过了我们唯一的防削波保护。 */
    private static boolean dumpRaw() {
        return new File("/data/data/local.lx04.doubao.screen/files/dump_raw").isFile();
    }

    private static void dumpPush(float[] mono) {
        for(float v:mono) {dumpRing[dumpPos]=v;dumpPos=(dumpPos+1)%dumpRing.length;
            if(dumpFilled<dumpRing.length)dumpFilled++;}
    }
    private static synchronized void dumpWav(long peak) {
        if(dumpFilled<DUMP_RATE)return;   // 不到 1 秒，多半是瞬态噪声
        try {
            int n=dumpRing.length,start=dumpPos;   // 最老的一帧就是 dumpPos
            java.io.ByteArrayOutputStream body=new java.io.ByteArrayOutputStream(n*2);
            for(int i=0;i<n;i++) {
                int idx=(start+i)%n;
                int s=(int)Math.max(-32768,Math.min(32767,Math.round(dumpRing[idx]*32768)));
                body.write(s&0xff);body.write((s>>8)&0xff);
            }
            byte[] pcm=body.toByteArray();
            String path=DUMP_DIR+"probe"+(dumpSeq%5)+".wav";
            dumpSeq++;
            try(FileOutputStream out=new FileOutputStream(path)) {
                writeAscii(out,"RIFF");writeInt(out,36+pcm.length);writeAscii(out,"WAVEfmt ");
                writeInt(out,16);writeShort(out,1);writeShort(out,1);
                writeInt(out,DUMP_RATE);writeInt(out,DUMP_RATE*2);
                writeShort(out,2);writeShort(out,16);writeAscii(out,"data");
                writeInt(out,pcm.length);out.write(pcm);
            }
            probe("WAV_DUMP peak="+peak+" seconds="+(dumpFilled/DUMP_RATE)+" file="+path
                +" raw="+dumpRaw());
        } catch(Throwable e) {probe("WAV_FAIL "+e.getClass().getSimpleName());}
    }
    private static void writeAscii(FileOutputStream out,String s) throws java.io.IOException {
        for(int i=0;i<s.length();i++)out.write(s.charAt(i));
    }
    private static void writeInt(FileOutputStream out,int v) throws java.io.IOException {
        out.write(v&0xff);out.write((v>>8)&0xff);out.write((v>>16)&0xff);out.write((v>>24)&0xff);
    }
    private static void writeShort(FileOutputStream out,int v) throws java.io.IOException {
        out.write(v&0xff);out.write((v>>8)&0xff);
    }

    /** 「测试唤醒词」结果：一行 key=value，界面轮询它。放外部私有目录，
     *  既能被 adb 直接读，也让 app 自己无需任何权限写。 */
    private static final String SELFTEST="/sdcard/Android/data/local.lx04.doubao.screen/files/selftest.txt";
    private static void writeSelfTest(int hits,int peak,String src,String ch) {
        String text="at="+System.currentTimeMillis()
            +" hits="+hits+" peak="+peak
            +" src="+src+" ch="+ch
            +" seconds="+(TEST_MS/1000)+"\n";
        try(FileOutputStream out=new FileOutputStream(SELFTEST)) {
            out.write(text.getBytes("UTF-8"));
        } catch(Throwable ignored) {}
        probe("SELFTEST_RESULT "+text.trim());
    }

    /**
     * 外层：暂停只是「放掉麦克风」，恢复时重建 AudioRecord，engine 全程不重置。
     */
    private static int waitForWake(KwsEngine engine,String reqExt,String reqInt,long deadline) throws Exception {
        while(SessionControl.enabled) {
            if(SessionControl.paused) {SystemClock.sleep(100);continue;}
            int result;
            try {result=captureLoop(engine,reqExt,reqInt,deadline);}
            catch(Throwable e) {
                // 麦克风暂时不可用：短退避后只重建 AudioRecord，模型常驻内存不重载。
                System.out.println("STANDBY_RETRY "+e.getClass().getSimpleName());
                SystemClock.sleep(300);
                continue;
            }
            if(result==PAUSE) continue;   // 已释放麦克风，原地等恢复，不打断引擎
            if(result==TEST) {engine.reset();continue;}   // 测试窗口结束，继续待机
            return result;
        }
        return STOP;
    }

    /** 一次完整的「开麦克风 -> 持续识别」过程；返回 PAUSE/WAKE/STOP 或抛异常。 */
    private static int captureLoop(KwsEngine engine,String reqExt,String reqInt,long deadline) throws Exception {
        // 声道数先决定：buffer 与交错解析都要跟着它走，否则整段错位。
        int cfg=channelConfig();
        int chans=cfg==AudioFormat.CHANNEL_IN_STEREO?2:1;
        boolean dumpRawMark=dumpRaw();
        int min=AudioRecord.getMinBufferSize(16000,cfg,AudioFormat.ENCODING_PCM_16BIT);
        int bufferBytes=Math.max(min,32000);
        // 音源可通过 marker 切换，便于对比三条采集通路（见 audioSource()）。
        int src=audioSource();
        AudioRecord capture=new AudioRecord(src,16000,
            cfg,AudioFormat.ENCODING_PCM_16BIT,bufferBytes);
        /**
         * 【2026-12-12】通话音源本身不做回声消除：扬声器的声音会被自己的麦收回去，
         * 播放 TTS 时可能把自己叫醒。小智安卓版是 `AcousticEchoCanceler.create(sessionId)
         * .setEnabled(true)`，我们照做。只在 VOICE_COMMUNICATION 上开：
         * MIC 通路上开 AEC 会把信号进一步压小（实测 VOICE_RECOGNITION 已经被削到不能唤醒）。
         * 失败不影响主流程 —— 有些 ROM 的系统 AEC 需要厂商 effect 库。
         */
        android.media.audiofx.AcousticEchoCanceler aec=null;
        if(src==MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            try {
                if(android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                    aec=android.media.audiofx.AcousticEchoCanceler.create(capture.getAudioSessionId());
                    if(aec!=null)aec.setEnabled(true);
                }
            } catch(Throwable ignored) {}
            probe("AEC "+(aec!=null?"on":"unavailable"));
        }
        double previousInput=0,previousOutput=0,alpha=Math.exp(-2*Math.PI*60/16000);
        double agcGain=1.0,lastBlockRms=0;
        final AudioRecord handle=capture;
        final long[] lastData={SystemClock.elapsedRealtime()};
        final boolean[] running={true},starved={false};
        Thread guard=new Thread(()->{
            while(running[0]) {
                SystemClock.sleep(500);
                if(!running[0]) return;
                if(SessionControl.paused) {lastData[0]=SystemClock.elapsedRealtime();continue;}
                if(SystemClock.elapsedRealtime()-lastData[0]>STARVE_MS) {
                    if(handle.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING) {
                        starved[0]=true;
                        System.out.println("MIC_STARVED");
                        try {handle.stop();} catch(Exception ignored) {}
                    }
                    return;
                }
            }
        },"doubao-mic-guard");
        guard.setDaemon(true);
        try {
            if(capture.getState()!=AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("Standby microphone unavailable");
            capture.startRecording();
            guard.start();
            UiBridge.state("standby",false,false);
            short[] block=new short[BLOCK_FRAMES*chans];
            java.util.ArrayDeque<float[]> history=new java.util.ArrayDeque<float[]>(HISTORY_BLOCKS+1);
            int reads=0;long frames=0;long loggedAt=SystemClock.elapsedRealtime();
            long slowestRead=0,slowestFeed=0;
            // 电平打点：用来区分「麦克风静音」和「唤醒模型没命中」，左右声道分开统计。
            long sumL=0,sumR=0,samples=0;int peakL=0,peakR=0;
            // 「测试唤醒词」窗口：只统计命中，不进对话、不切模式。
            boolean testing=false;long testEnd=0;int testHits=0,testPeak=0;
            while(SessionControl.enabled && SystemClock.elapsedRealtime()<deadline) {
                if(!testing && SessionControl.testRequested) {
                    SessionControl.testRequested=false;
                    testing=true;testEnd=SystemClock.elapsedRealtime()+TEST_MS;
                    testHits=0;testPeak=0;
                    engine.reset();
                    UiBridge.state("selftest",false,false);
                    probe("SELFTEST_BEGIN src="+sourceName(src)+" ch="+channelName(cfg));
                }
                // 暂停：立刻跳出，finally 释放麦克风（进程与推理引擎都保留）
                if(SessionControl.paused) return PAUSE;
                // 【2026-12-11 唤醒词可配置】用户改了唤醒词：现在就把麦克风还回去，
                // 让外层重建引擎（~5 秒模型加载）。这样不必等用户切到小爱模式才生效。
                // 这里返回 RELOAD 而不是继续跑：重建期间没有引擎，喊什么都不会误触发。
                if(SessionControl.reloadRequested) return RELOAD;
                if(starved[0]) throw new IllegalStateException("Standby mic starved");
                if("wake".equals(SessionControl.poll())) {
                    UiBridge.state("connecting",true,true);return WAKE;
                }
                // 本 ROM 上 READ_NON_BLOCKING 会一直返回 0（服务端明明在采集），必须阻塞读。
                long t0=SystemClock.elapsedRealtime();
                int count=capture.read(block,0,block.length,AudioRecord.READ_BLOCKING);
                long t1=SystemClock.elapsedRealtime();
                if(count<0 || count%chans!=0) throw new IllegalStateException("Standby capture failed");
                if(count>0) {lastData[0]=t1;frames+=count/chans;reads++;}
                if(t1-t0>slowestRead) slowestRead=t1-t0;
                if(count==0 || starved[0]) continue;
                float[] mono=new float[count/chans];
                double[] hp=new double[mono.length];
                double hpSumSq=0;
                for(int i=0;i<mono.length;i++) {
                    double sample=block[chans*i];
                    double right=chans>1?block[chans*i+1]:sample;
                    sumL+=sample*sample;sumR+=right*right;
                    int al=(int)Math.abs(sample),ar=(int)Math.abs(right);
                    if(al>peakL)peakL=al;
                    if(ar>peakR)peakR=ar;
                    samples++;
                    double filtered=alpha*(previousOutput+sample-previousInput);
                    previousInput=sample;previousOutput=filtered;
                    hp[i]=filtered;
                    hpSumSq+=filtered*filtered;
                }
                // 先按整块能量定增益，再统一缩放：保证 scaled peak 远低于 32767，
                // 不会因为说话人靠近 / 放慢 / 一字一顿而触发硬钳位削波。
                // 【2026-12-12】VOICE_COMMUNICATION 是通话处理链，HAL 内部已经做了
                // AGC + NS + AEC，原始电平实测已是 −4.7 dBFS（peak 19083）。再叠我们的
                // AGC 会直接把波形顶到 0.98 削波（实测），所以这条通路固定 1.0 倍。
                lastBlockRms=Math.sqrt(hpSumSq/Math.max(1,mono.length));
                if(src==MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                    agcGain=1.0;
                } else if(lastBlockRms>AGC_NOISE_FLOOR) {
                    double desired=AGC_TARGET_RMS/lastBlockRms;
                    if(desired<AGC_MIN_GAIN)desired=AGC_MIN_GAIN;
                    if(desired>AGC_MAX_GAIN)desired=AGC_MAX_GAIN;
                    agcGain+=AGC_SMOOTH*(desired-agcGain);
                } else {
                    // 静音/底噪：缓慢回落到 1。只升不降会让一次瞬态噪声把增益推到 40
                    // 并卡住，下一句开头的前几十毫秒又被高增益削波。
                    agcGain+=AGC_SMOOTH*(AGC_MIN_GAIN-agcGain);
                }
                for(int i=0;i<mono.length;i++) {
                    double v=hp[i]*agcGain/32768.0;
                    float scaled=(float)Math.max(-0.98,Math.min(0.98,v));
                    mono[i]=scaled;
                    int as=(int)Math.abs(scaled*32768);
                    if(as>testPeak)testPeak=as;
                }
                history.addLast(mono);
                if(history.size()>HISTORY_BLOCKS)history.removeFirst();
                // dump_raw 时落 AGC 之前的波形，供离线对比不同增益策略。
                if(dumpRawMark) {
                    float[] rawBlock=new float[hp.length];
                    for(int i=0;i<hp.length;i++)rawBlock[i]=(float)Math.max(-0.98,Math.min(0.98,hp[i]/32768.0));
                    dumpPush(rawBlock);
                } else {
                    dumpPush(mono);
                }
                // 常驻流式引擎只有这一个：wake.txt 里同时挂主词与切换词（音素完全不同，
                // 离线 run/kws_dual_keyword_test.py 实测主词 11/13 召回、1 误报完全不变）。
                // 【2026-12-12】改取「命中哪个词」而不是布尔值：有了关键词就无需
                // 事后回放判别（那一步实测吃掉 2953ms）。
                String hitWord=engine.feedKeyword(mono);
                boolean mainHit=!hitWord.isEmpty();
                long t2=SystemClock.elapsedRealtime();
                if(t2-t1>slowestFeed) slowestFeed=t2-t1;
                if(testing && mainHit) testHits++;
                // 测试窗口到点：写结果、回待机（引擎不重建，用户下一句仍能正常唤醒）。
                if(testing && t2>=testEnd) {
                    testing=false;
                    writeSelfTest(testHits,testPeak,sourceName(src),channelName(cfg));
                    return TEST;
                }
                if(t2-loggedAt>=5000) {
                    // 门槛 300 约 -40dBFS：正常说话近距离远高于它，底噪远低于它。
                    if(peakL>300||peakR>300)dumpWav(Math.max(peakL,peakR));
                    probe("MIC_FLOW reads="+reads+" frames="+frames
                        +" state="+capture.getRecordingState()+" worst_read_ms="+slowestRead
                        +" worst_feed_ms="+slowestFeed
                        +" src="+sourceName(src)+" ch="+channelName(cfg)+"/"+capture.getChannelCount()
                        +" rmsL="+(long)Math.sqrt(sumL/Math.max(1,samples))
                        +" rmsR="+(long)Math.sqrt(sumR/Math.max(1,samples))
                        +" peakL="+peakL+" peakR="+peakR
                        +" agc="+(Math.round(agcGain*10)/10.0)+" hpRms="+(long)lastBlockRms);
                    loggedAt=t2;reads=0;frames=0;slowestRead=0;slowestFeed=0;
                    sumL=0;sumR=0;samples=0;peakL=0;peakR=0;
                }
                if(mainHit) {
                    // 测试窗口内只要统计，不进对话（否则测一次就跳走了）。
                    if(testing) {engine.reset();continue;}
                    long tHit=SystemClock.elapsedRealtime();
                    // 【2026-12-12】判别器回放已去掉：命中结果里直接带着是哪个词。
                    // 旧实现（125 块 × 2 遍回放）真机实测 2953ms，现在这一段是 0ms。
                    boolean isSwitch=isSwitchWord(hitWord);
                    long now=SystemClock.elapsedRealtime();
                    probe("WAKE_DECIDE word="+hitWord+" switch="+isSwitch
                        +" passive="+SessionControl.passive+" cost_ms="+(now-tHit));
                    if(SessionControl.passive) {
                        // 小爱模式被动常驻监听：只补「小爱→豆包」这一条语音入口，
                        // 主词命中则写 doubao 请求让守护进程切回豆包模式，并立刻进入会话。
                        if(isSwitch) {
                            // 【1.5.5 协同放麦】豆包先听到「小爱同学 / 回到小爱」时主动放麦，
                            // 让小爱 ASR 独占 VOICE_RECOGNITION 3ch，避免双路采集导致
                            // 「小爱同学要喊两遍才识别」。只放麦不改模式，由 wake_watch 的
                            // MSG_TTS_PLAY_FINISH+2s（或 10s 兜底）恢复 PASSIVE。
                            engine.reset();
                            SessionControl.paused=true;
                            try {
                                new File("/data/data/local.lx04.doubao.screen/files/paused").createNewFile();
                                java.io.FileOutputStream fo=new java.io.FileOutputStream("/sdcard/doubao_xiaoai_wake_start");
                                fo.write(String.valueOf(System.currentTimeMillis()/1000L).getBytes());
                                fo.close();
                                new File("/sdcard/doubao_xiaoai_active").createNewFile();
                            }catch(Exception ignored){}
                            System.out.println("VOICE_SWITCH passive heard switch word -> PAUSE release mic for xiaoai");
                            continue;
                        }
                        lastSwitchAt=now;
                        engine.reset();
                        writeRequest(reqExt,reqInt,"doubao");
                        System.out.println("VOICE_SWITCH 小爱->豆包 主词="+hitWord+" 请求已写入");
                        UiBridge.state("connecting",true,true);return WAKE;
                    }
                    if(isSwitch && now-lastSwitchAt>SWITCH_COOLDOWN_MS) {
                        lastSwitchAt=now;
                        engine.reset();
                        // 【体验】先给屏幕一个明确反馈，让界面回系统桌面；【顺序很关键】
                        // 必须等界面先离开前台，再让守护进程 PAUSE 收麦克风——
                        // 反过来（先 PAUSE 再回桌面）micolauncher 会 force-stop 豆包，
                        // 实测必现，进程重启 + 唤醒模型重载 ~5s，切回豆包就得等。
                        // 600ms = 广播 → StateReceiver → 守护进程代发 HOME 的实测余量。
                        UiBridge.state("switching",false,false);
                        SystemClock.sleep(600);
                        writeRequest(reqExt,reqInt,"xiaoai");
                        System.out.println("VOICE_SWITCH 回到小爱 -> xiaoai request written, ui=switching");
                        // 不进对话：让守护进程 PAUSE 豆包并重启 mivpm，小爱自己接管。
                        return SWITCH;
                    }
                    if(now-lastSwitchAt<SWITCH_SUPPRESS_MS) {
                        // 切换请求刚发出、守护进程还没 PAUSE，别再被同一句话带进对话。
                        engine.reset();continue;
                    }
                    probe("WAKE_GATE total_ms="+(SystemClock.elapsedRealtime()-tHit)+" -> session");
                    UiBridge.state("connecting",true,true);return WAKE;
                }
            }
            return STOP;
        } finally {
            running[0]=false;
            if(aec!=null)try {aec.setEnabled(false);aec.release();}catch(Throwable ignored){}
            if(capture.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING)capture.stop();
            capture.release();
        }
    }

    /** 命中的关键词是否属于「切回小爱」那一族。
     *  词表里 `@` 后面的标签就是判据：包含「小爱」即视为切换词，涵盖
     *  「回到小爱 / 回到小爱松 / 回小爱 / 切到小爱」这些别名。 */
    private static boolean isSwitchWord(String keyword) {
        return keyword!=null && keyword.contains("小爱");
    }

    /** 把一个「目标模式」写进请求文件。两条路径都写：/sdcard 外部私有目录（守护进程好读）
     *  与 app 内部私有目录（绝对可写）。任一成功即可，守护进程会轮询两者。 */
    public static void writeRequest(String a,String b,String target) {
        for(String path:new String[]{a,b}) {
            if(path==null||path.isEmpty())continue;
            try(FileOutputStream out=new FileOutputStream(path)) {
                out.write((target+"\n").getBytes("UTF-8"));
            }catch(Throwable ignored){}
            // 同 ConversationActivity：sdcardfs 忽略 chmod，真正的读权限来自
            // rc 的 sdcard_rw 组；这里的 chmod 尽力而为、留着无害。
            try {
                File f=new File(path);f.setReadable(true,false);f.setWritable(true,false);
            }catch(Throwable ignored){}
        }
    }

    public static void runForever(String model,String config,String switchModel,String reqExt,String reqInt) throws Exception {
        // 【不要在这里写 paused=false】VoiceService 可能带 ACTION_PAUSE 冷启动（小爱模式下预热），
        // onStartCommand 已经把 paused 置 true。若在此覆盖成 false，预热进程会立刻抢麦把小爱顶聋。
        PcmPlayer.context();SessionControl.enabled=true;
        UiBridge.state("standby",false,true);
        // 【2026-12-12】判别引擎已删除：主 spotter 现在直接返回「命中哪个词」，
        // 不再需要第二个模型回放历史。省掉一份 3.3M 模型 + 一个 onnxruntime session
        // （本机只有 1GB RAM），也省掉唤醒时 2953ms 的回放。
        // 参数 switchModel 保留在签名里，避免与 VoiceService 的反射调用不一致。
        try {
            // 【2026-12-11 唤醒词可配置】主引擎改成「可重建」结构：
            // 词表改了之后需要重新创建 spotter（keywords_file 在 create() 时固化，
            // 改文件不会自动生效），而模型加载要 ~5 秒。
            // 所以循环体每次进来都新建引擎，reloadRequested 置位且当前处于
            // 小爱模式（paused，麦克风已让出）时才重建 —— 重建窗口不抢麦，
            // 也不会把新引擎尚未就绪时喊的词漏掉。
            while(SessionControl.enabled) {
                long t0=SystemClock.elapsedRealtime();
                KwsEngine engine=new KwsEngine(model);
                // 模型加载完成才打这一行：切回豆包快不快，全看它结束得早不早。
                System.out.println("KWS_READY load_ms="+(SystemClock.elapsedRealtime()-t0)
                    +" paused="+SessionControl.paused
                    +" wake_word="+SessionControl.wakeWordId);
                SessionControl.engine=engine;
                boolean wasPaused=false;
                boolean rebuilt=false;
                while(SessionControl.enabled&&!rebuilt) {
                    // 词表待重载：只在麦克风不在我们手上时才做。
                    if(SessionControl.reloadRequested&&SessionControl.paused) {
                        SessionControl.reloadRequested=false;
                        System.out.println("KWS_RELOAD wake_word="+SessionControl.wakeWordId);
                        rebuilt=true;
                        break;
                    }
                    if(SessionControl.paused) {wasPaused=true;SystemClock.sleep(100);continue;}
                    // 守护进程 RESUME（按键/按钮切回豆包）后立刻清掉切换冷却，
                    // 否则 5 秒抑制窗口会把切回来后的第一句「豆包」也吞掉。
                    if(wasPaused) {lastSwitchAt=-100000L;wasPaused=false;}
                    engine.reset();
                    int result=waitForWake(engine,reqExt,reqInt,Long.MAX_VALUE);
                    if(result==STOP) break;
                    if(result==TEST) {
                        // 「测试唤醒词」窗口已跑完，结果文件已写。直接回待机，
                        // 不重建引擎、不进对话 —— 用户下一句喊词照样能唤醒。
                        engine.reset();
                        System.out.println("SELFTEST_DONE");
                        continue;
                    }
                    if(result==RELOAD) {
                        // 词表变了：麦克风已在 captureLoop 的 finally 里释放，
                        // 这里直接重建引擎（~5 秒），不必等切到小爱模式。
                        SessionControl.reloadRequested=false;
                        System.out.println("KWS_RELOAD wake_word="+SessionControl.wakeWordId);
                        rebuilt=true;
                        break;
                    }
                    if(result==SWITCH) {
                        // 【体验/正确性】等守护进程真正 PAUSE 再回到待机循环：
                        // 旧版只 sleep 300ms 就继续采集，切换的那 1 秒里麦克风还开着，
                        // 同一句话的尾音/回声会再次命中主词，而此时判别历史刚被清空，
                        // 判别失败 -> 被当成「豆包」唤醒进对话（用户说的「有时还会唤醒豆包」）。
                        long t=SystemClock.elapsedRealtime();
                        while(!SessionControl.paused && SessionControl.enabled
                                && SystemClock.elapsedRealtime()-t<SWITCH_WAIT_PAUSE_MS) SystemClock.sleep(50);
                        System.out.println("VOICE_SWITCH_PAUSE paused="+SessionControl.paused
                            +" wait_ms="+(SystemClock.elapsedRealtime()-t));
                        if(!SessionControl.paused) writeRequest(reqExt,reqInt,"xiaoai"); // 兜底重发，幂等
                        continue;
                    }
                    // 端侧直连模式下 Key 未配置：直接拉起设置抽屉扫码，不起会话、不报连接异常；
                    // 中转模式不需要 Key，照常连中转。
                    if(ApiKeyStore.directMode() && !ApiKeyStore.validFormat(ApiKeyStore.read())) {
                        System.out.println("DIRECT_NEED_KEY");
                        UiBridge.needKey();
                        SystemClock.sleep(1500);
                        continue;
                    }
                    try {AudioEndpoint.run(new String[]{config});}
                    catch(Exception e) {System.out.println("SESSION_FAILED "+e.getClass().getSimpleName());UiBridge.state("error",false,false);}
                    SessionControl.clear();SystemClock.sleep(500);
                }
                engine.close();
                SessionControl.engine=null;
                if(!rebuilt)break;
                // 重建前先让出麦克风（paused 已经在上面保证了这一点），
                // 模型加载 ~5 秒，期间不占用麦克风。
                SystemClock.sleep(200);
            }
        } finally {
            SessionControl.engine=null;
        }
    }
}
