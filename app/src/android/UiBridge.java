import android.content.Intent;
import android.content.ComponentName;
import org.json.JSONObject;

/** Display updates contain text/status only, never cloud credentials. */
public final class UiBridge {
    static void update(JSONObject payload) {
        if(PcmPlayer.appContext==null)return;
        try {
            Intent intent=new Intent("local.lx04.doubao.SCREEN_STATE");
            intent.setComponent(new ComponentName("local.lx04.doubao.screen","local.lx04.doubao.screen.StateReceiver"));
            intent.putExtra("payload",payload.toString());
            PcmPlayer.appContext.sendBroadcast(intent);
        } catch(Exception e) {System.out.println("SCREEN_UPDATE_FAILED "+e.getClass().getSimpleName());}
    }
    static void state(String state,boolean show,boolean clear) {
        try {
            JSONObject payload=new JSONObject().put("state",state).put("show",show);
            if(clear)payload.put("reset_current",true).put("user","").put("assistant","");
            update(payload);
        } catch(Exception ignored) { }
    }
    private static long lastAvatarLevelAt=0L;
    /** RMS -> 0..100 对数映射，避免大音量饱和。 */
    public static int avatarLevelOf(double rms) {
        double v=Math.log1p(Math.max(0d,rms))/Math.log1p(8000d)*100d;
        return (int)Math.max(0,Math.min(100,Math.round(v)));
    }
    /** 表情层音频电平：10Hz 上限，附带当前情绪，StateReceiver 短路处理不触发 render。 */
    public static void avatarLevel(double rms) {
        long now=System.currentTimeMillis();
        if(now-lastAvatarLevelAt<100L)return;
        lastAvatarLevelAt=now;
        try {update(new JSONObject().put("level",avatarLevelOf(rms)).put("emotion",EmotionEngine.current()));}
        catch(Exception ignored) { }
    }
    /** 文本关键词命中情绪时立即下发，不等下一个 100ms 电平周期。 */
    public static void avatarEmotion(String emotion) {
        try {update(new JSONObject().put("emotion",emotion == null ? "neutral" : emotion));}
        catch(Exception ignored) { }
    }
    /** 标准直连版：唤醒时未配置 API Key，拉起对话页并直接打开设置抽屉（二维码）。 */
    public static void needKey() {
        try {
            update(new JSONObject().put("state", "need_key").put("show", true)
                    .put("open_settings", true).put("reset_current", true)
                    .put("user", "").put("assistant", ""));
        } catch (Exception ignored) { }
    }
    /** 会话异常退出后的 UI 兜底复位（直连 / 中转两条链路的 finally 调用）。
     *  only_if_active 让 StateReceiver 仅在界面仍停在会话态时转 standby：
     *  不覆盖 error / switching / need_key / 已正常结束的 standby，避免吞掉错误提示。 */
    public static void resetStaleSession() {
        try {update(new JSONObject().put("state", "standby").put("only_if_active", true));}
        catch(Exception ignored) { }
    }
    /** 模式真正切换完成的信号（PAUSE=已让出麦克风/小爱模式，RESUME=已拿回麦克风/豆包模式）。
     *  界面用它做收尾（回桌面）和「已切换到豆包」的浮动提示——比按钮点击更可信。
     *  public：VoiceService 在另一个包里，只能通过反射调用（getMethod 只认 public）。 */
    public static void mode(String value) {
        try {update(new JSONObject().put("mode",value));} catch(Exception ignored) { }
    }
}
