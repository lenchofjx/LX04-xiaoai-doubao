import java.util.concurrent.atomic.AtomicReference;

/** Process-local controls shared by the Android service and screen. */
public final class SessionControl {
    private static final AtomicReference<String> pending=new AtomicReference<String>();
    /** paused=true: 释放麦克风但保留进程与唤醒模型（供音量键切到小爱时使用）。 */
    public static volatile boolean paused=false;
    public static volatile boolean enabled=true, active=false, speaking=false;
    static KwsEngine engine;
    public static void request(String command) {
        if((active && ("interrupt".equals(command)||"end".equals(command))) || (!active && "wake".equals(command)))pending.set(command);
    }
    static String poll() {return pending.getAndSet(null);}
    static void clear() {pending.set(null);active=false;speaking=false;}
}
