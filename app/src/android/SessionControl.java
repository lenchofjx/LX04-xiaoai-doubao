import java.util.concurrent.atomic.AtomicReference;

/** Process-local controls shared by the Android service and screen. */
public final class SessionControl {
    private static final AtomicReference<String> pending=new AtomicReference<String>();
    /** paused=true: 释放麦克风但保留进程与唤醒模型（供音量键切到小爱时使用）。 */
    public static volatile boolean paused=false;
    public static volatile boolean enabled=true, active=false, speaking=false;
    /**
     * 【2026-12-11 唤醒词可配置】主唤醒词表改写后置位此标志。
     * 唤醒引擎只在词表变化时重建（约 5 秒模型加载），所以必须等到
     * paused==true（小爱模式、麦克风已让出）时才重建，否则重建窗口里
     * 新引擎还没就绪，用户喊词会被漏掉。
     */
    public static volatile boolean reloadRequested=false;
    static KwsEngine engine;
    /** 供界面读取当前生效的唤醒词 id（只读）。 */
    public static volatile String wakeWordId="doubao";
    public static void request(String command) {
        if((active && ("interrupt".equals(command)||"end".equals(command))) || (!active && "wake".equals(command)))pending.set(command);
    }
    static String poll() {return pending.getAndSet(null);}
    static void clear() {pending.set(null);active=false;speaking=false;}
}
