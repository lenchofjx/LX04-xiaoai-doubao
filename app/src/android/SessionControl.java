import java.util.concurrent.atomic.AtomicReference;

/** Process-local controls shared by the Android service and screen. */
public final class SessionControl {
    private static final AtomicReference<String> pending=new AtomicReference<String>();
    /** paused=true: 释放麦克风但保留进程与唤醒模型（会话中切小爱的过渡期使用）。 */
    public static volatile boolean paused=false;
    /**
     * passive=true: 小爱模式下的被动常驻监听 —— 保留 AudioRecord 与 KWS 引擎，
     * 与小爱 DSP 的 EN_VOICE_WAKEUP 并行；只听主唤醒词（「你好豆包」）补
     * 「小爱→豆包」语音入口，忽略「小爱同学 / 回到小爱」切换词。
     */
    public static volatile boolean passive=false;
    public static volatile boolean enabled=true, active=false, speaking=false;
    /**
     * 【2026-12-11 唤醒词可配置】主唤醒词表改写后置位此标志。
     * 唤醒引擎只在词表变化时重建（约 5 秒模型加载），所以必须等到
     * paused==true（小爱模式、麦克风已让出）时才重建，否则重建窗口里
     * 新引擎还没就绪，用户喊词会被漏掉。
     */
    public static volatile boolean reloadRequested=false;
    /**
     * 【2026-12-12 测试唤醒词】界面点「测试」后置位。待机采集循环看到它就在
     * 原来的 kanban 里多跑 4 秒「只判不唤醒」的窗口：同一条音源、同一套前端、
     * 同一个引擎，只把命中结果写文件而不进对话。这样测出来的召回才有意义——
     * 离线喂 WAV 用的是另一套读写路径，跟真机不等价。
     */
    public static volatile boolean testRequested=false;
    /** 测试窗口结束时写下的结果，界面轮询这个文件。 */
    static KwsEngine engine;
    /** 供界面读取当前生效的唤醒词 id（只读）。 */
    public static volatile String wakeWordId="doubao";
    public static void request(String command) {
        if((active && ("interrupt".equals(command)||"end".equals(command))) || (!active && "wake".equals(command)))pending.set(command);
    }
    static String poll() {return pending.getAndSet(null);}
    static void clear() {pending.set(null);active=false;speaking=false;}

    /** 会话中（云端 ASR 识别到「小爱同学」）向守护进程写模式切换请求。
     *  两条路径都写，与 WakeEndpoint.writeRequest 一致，任一成功即可。 */
    public static void writeSwitchRequest(String target) {
        String[] paths={
            "/sdcard/Android/data/local.lx04.doubao.screen/files/doubao_switch.req",
            "/data/data/local.lx04.doubao.screen/files/doubao_switch.req"
        };
        for(String path:paths) {
            try(java.io.FileOutputStream out=new java.io.FileOutputStream(path)) {
                out.write((target+"\n").getBytes("UTF-8"));
                java.io.File f=new java.io.File(path);
                f.setReadable(true,false);f.setWritable(true,false);
            }catch(Throwable ignored){}
        }
        System.out.println("VOICE_SWITCH_REQ target="+target);
    }
}
