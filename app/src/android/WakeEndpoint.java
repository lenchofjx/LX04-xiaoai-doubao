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
    /** 语音切换命中后的冷却 / 抑制窗口：请求已发出、守护进程还没 PAUSE 的这几百毫秒里，
     *  别让同一句话又把主词带进一次对话。两个窗口都取 5 秒，覆盖一次切换的全过程。
     *  【2026-12-09】切回豆包（ACTION_RESUME）时会把 lastSwitchAt 清零，避免窗口把
     *  刚切回来后的第一句「豆包」也吞掉。 */
    private static final long SWITCH_COOLDOWN_MS=5000, SWITCH_SUPPRESS_MS=5000;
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
    /** 判别第二遍跳过历史开头多少块（25×20ms=0.5s）。结束对话后立刻说话时，
     *  历史开头常是上一轮 TTS 的尾音，离线实测会把「一字一顿慢说」挤掉；
     *  从更靠近命中点的位置重放一次能救回，且不会引入误报（负样本本来就不命中）。 */
    private static final int SWITCH_SKIP_BLOCKS=25;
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
    private static final double AGC_NOISE_FLOOR=30.0;    // 低于此值视为底噪，不抬增益，避免放大噪声误唤醒
    /** 初始增益取 1（不是沿用旧代码的 12）、平滑取 0.5：开口后 ~40ms 就收敛，
     *  避免最响的前几个 block 在增益降下来之前先被削成方波（block 级仿真：
     *  init=12/smooth=.15 在 scale=1.0 时「一字一顿」仍失败、削波 10%；
     *  init=1/smooth=.50 为 16/16 命中、削波 3.7%）。 */
    private static final double AGC_MIN_GAIN=1.0, AGC_MAX_GAIN=40.0, AGC_SMOOTH=0.50;
    /** 音源运行时可切换：app 私有目录下存在 use_voicerec 标记 -> VOICE_RECOGNITION(6)，否则 MIC(1)。
     *  用于对比两条采集通路哪条能拿到真实麦克风数据（shell 是 root，可直接 touch/rm）。 */
    private static int audioSource() {
        return new File("/data/data/local.lx04.doubao.screen/files/use_voicerec").isFile()
            ? MediaRecorder.AudioSource.VOICE_RECOGNITION
            : MediaRecorder.AudioSource.MIC;
    }

    /**
     * 外层：暂停只是「放掉麦克风」，恢复时重建 AudioRecord，engine 全程不重置。
     */
    private static int waitForWake(KwsEngine engine,KwsEngine switchEngine,String reqExt,String reqInt,long deadline) throws Exception {
        while(SessionControl.enabled) {
            if(SessionControl.paused) {SystemClock.sleep(100);continue;}
            int result;
            try {result=captureLoop(engine,switchEngine,reqExt,reqInt,deadline);}
            catch(Throwable e) {
                // 麦克风暂时不可用：短退避后只重建 AudioRecord，模型常驻内存不重载。
                System.out.println("STANDBY_RETRY "+e.getClass().getSimpleName());
                SystemClock.sleep(300);
                continue;
            }
            if(result==PAUSE) continue;   // 已释放麦克风，原地等恢复，不打断引擎
            return result;
        }
        return STOP;
    }

    /** 一次完整的「开麦克风 -> 持续识别」过程；返回 PAUSE/WAKE/STOP 或抛异常。 */
    private static int captureLoop(KwsEngine engine,KwsEngine switchEngine,String reqExt,String reqInt,long deadline) throws Exception {
        int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT);
        int bufferBytes=Math.max(min,32000);
        // 音源可通过 use_voicerec 标记切换，便于对比 VOICE_RECOGNITION 与 MIC 两条通路。
        int src=audioSource();
        AudioRecord capture=new AudioRecord(src,16000,
            AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT,bufferBytes);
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
            short[] block=new short[BLOCK_FRAMES*2];
            java.util.ArrayDeque<float[]> history=new java.util.ArrayDeque<float[]>(HISTORY_BLOCKS+1);
            int reads=0;long frames=0;long loggedAt=SystemClock.elapsedRealtime();
            long slowestRead=0,slowestFeed=0;
            // 电平打点：用来区分「麦克风静音」和「唤醒模型没命中」，左右声道分开统计。
            long sumL=0,sumR=0,samples=0;int peakL=0,peakR=0;
            while(SessionControl.enabled && SystemClock.elapsedRealtime()<deadline) {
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
                if(count<0 || count%2!=0) throw new IllegalStateException("Standby capture failed");
                if(count>0) {lastData[0]=t1;frames+=count/2;reads++;}
                if(t1-t0>slowestRead) slowestRead=t1-t0;
                if(count==0 || starved[0]) continue;
                float[] mono=new float[count/2];
                double[] hp=new double[mono.length];
                double hpSumSq=0;
                for(int i=0;i<mono.length;i++) {
                    double sample=block[2*i];
                    double right=block[2*i+1];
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
                lastBlockRms=Math.sqrt(hpSumSq/Math.max(1,mono.length));
                if(lastBlockRms>AGC_NOISE_FLOOR) {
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
                    mono[i]=(float)Math.max(-0.98,Math.min(0.98,v));
                }
                history.addLast(mono);
                if(history.size()>HISTORY_BLOCKS)history.removeFirst();
                // 常驻流式引擎只有这一个：wake.txt 里同时挂主词与切换词（音素完全不同，
                // 离线 run/kws_dual_keyword_test.py 实测主词 11/13 召回、1 误报完全不变）。
                boolean mainHit=engine.feed(mono);
                long t2=SystemClock.elapsedRealtime();
                if(t2-t1>slowestFeed) slowestFeed=t2-t1;
                if(t2-loggedAt>=5000) {
                    System.out.println("MIC_FLOW reads="+reads+" frames="+frames
                        +" state="+capture.getRecordingState()+" worst_read_ms="+slowestRead
                        +" worst_feed_ms="+slowestFeed
                        +" src="+(src==MediaRecorder.AudioSource.MIC?"MIC":"VOICE_RECOGNITION")
                        +" rmsL="+(long)Math.sqrt(sumL/Math.max(1,samples))
                        +" rmsR="+(long)Math.sqrt(sumR/Math.max(1,samples))
                        +" peakL="+peakL+" peakR="+peakR
                        +" agc="+(Math.round(agcGain*10)/10.0)+" hpRms="+(long)lastBlockRms);
                    loggedAt=t2;reads=0;frames=0;slowestRead=0;slowestFeed=0;
                    sumL=0;sumR=0;samples=0;peakL=0;peakR=0;
                }
                if(mainHit) {
                    // 事后判别：把最近 2.5s 音频一次性喂给「只挂切换词」的判别器。
                    // 只有确凿识别到「回到小爱」才切换；判别失败就正常进对话，
                    // 避免把「豆包」误判成切换（那样等于喊豆包反而被切走）。
                    boolean isSwitch=false;int passes=0;
                    if(switchEngine!=null) {
                        // 第一遍：完整历史。
                        switchEngine.reset();passes=1;
                        for(float[] past:history) {
                            if(switchEngine.feed(past)) {isSwitch=true;break;}
                        }
                        // 第二遍：跳过开头 0.5s（通常是上一轮回答的 TTS 尾音）。
                        // 离线 run/kws_discriminator_test.py：带 TTS 尾音前缀时，
                        // 完整回放会从 7/7 掉到 6/7；重放靠后的音频能把这类漏判救回。
                        if(!isSwitch && history.size()>SWITCH_SKIP_BLOCKS+20) {
                            switchEngine.reset();passes=2;
                            int idx=0;
                            for(float[] past:history) {
                                if(idx++<SWITCH_SKIP_BLOCKS)continue;
                                if(switchEngine.feed(past)) {isSwitch=true;break;}
                            }
                        }
                    }
                    System.out.println("WAKE_DISCRIM switch="+isSwitch+" blocks="+history.size()+" passes="+passes);
                    long now=SystemClock.elapsedRealtime();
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
                    UiBridge.state("connecting",true,true);return WAKE;
                }
            }
            return STOP;
        } finally {
            running[0]=false;
            if(capture.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING)capture.stop();
            capture.release();
        }
    }

    /** 把一个「目标模式」写进请求文件。两条路径都写：/sdcard 外部私有目录（守护进程好读）
     *  与 app 内部私有目录（绝对可写）。任一成功即可，守护进程会轮询两者。 */
    private static void writeRequest(String a,String b,String target) {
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
        // 判别引擎单独创建：它加载失败只损失「语音切换」，绝不能拖垮主唤醒。
        // 它不参与流式 feed，只在主引擎命中后回看历史音频做一次判别（见 HISTORY_BLOCKS）。
        KwsEngine switchEngine=null;
        try {switchEngine=new KwsEngine(switchModel);System.out.println("SWITCH_KWS_READY");}
        catch(Throwable e) {System.out.println("SWITCH_KWS_DISABLED "+e.getClass().getSimpleName());}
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
                    +" paused="+SessionControl.paused+" discrim="+(switchEngine!=null?"on":"off")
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
                    engine.reset();if(switchEngine!=null)switchEngine.reset();
                    int result=waitForWake(engine,switchEngine,reqExt,reqInt,Long.MAX_VALUE);
                    if(result==STOP) break;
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
            if(switchEngine!=null)try {switchEngine.close();}catch(Exception ignored){}
            SessionControl.engine=null;
        }
    }
}
