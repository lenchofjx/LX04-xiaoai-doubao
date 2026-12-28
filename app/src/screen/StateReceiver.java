package local.lx04.doubao.screen;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.json.JSONObject;

/** Explicit privileged updates; conversation text stays in process memory. */
public final class StateReceiver extends BroadcastReceiver {
    static String state="standby",user="",assistant="";
    static String previousUser="",previousAssistant="",previousStatus="",session="",currentId="";
    /** 同一会话内累积的完整对话记录；新会话（session 变化）时清空。 */
    static String transcript="", archivedKey="";
    static ConversationActivity visible;
    /** 冷启动场景下界面还没创建，先记下「需要直接展开设置抽屉」，onCreate 时消费。 */
    static boolean pendingOpenSettings;
    /** 唤醒拉起界面时先展示全屏表情层，onResume 消费；need_key 时保持聊天页＋设置抽屉。 */
    static boolean autoShowAvatar;
    /** 当前情绪（端侧文本关键词 + 语音韵律融合推断）。 */
    static String emotion="neutral";
    @Override public void onReceive(Context context,Intent intent) {
        String raw=intent.getStringExtra("payload");
        if(raw==null || raw.length()>24000)return;
        try {
            JSONObject data=new JSONObject(raw);
            // 纯表情数据（电平 + 情绪，10Hz）只更新表情，不触发 render / 文本重绘。
            if((data.has("level")||data.has("emotion"))&&data.length()<=2) {
                if(data.has("emotion"))emotion=data.optString("emotion","neutral");
                if(visible!=null) {
                    if(data.has("level"))visible.setLevel(data.optInt("level",0));
                    if(data.has("emotion"))visible.setEmotion(emotion);
                }
                return;
            }
            // 会话异常退出兜底：仅当界面仍停在会话态（connecting/listening/thinking/
            // speaking/interrupting）时才强制回 standby；error/switching/need_key 及
            // 已正常结束的 standby 一律不覆盖，避免吞掉错误提示或重复清记录。
            if(data.optBoolean("only_if_active",false)) {
                boolean inSession="connecting".equals(state)||"listening".equals(state)
                    ||"thinking".equals(state)||"speaking".equals(state)||"interrupting".equals(state);
                if(!inSession)return;
                data.remove("only_if_active");
            }
            if(data.optBoolean("reset_history",false)) {
                previousUser="";previousAssistant="";previousStatus="";user="";assistant="";session="";currentId="";
                transcript="";archivedKey="";
            }
            if(data.optBoolean("reset_current",false)) {
                if(!user.isEmpty()) {
                    previousUser=limit(user,100,false);previousAssistant=limit(assistant,180,true);previousStatus="complete";
                }
                user="";assistant="";currentId="";
            }
            if(data.has("state")) {
                String incoming=data.getString("state");
                // 回到待机（结束对话 / 切回小爱）时清空记录，下一轮从空白开始。
                if("standby".equals(incoming)&&!incoming.equals(state)) {
                    transcript="";archivedKey="";
                    previousUser="";previousAssistant="";previousStatus="";
                    // 结束对话后清空上一轮文本，让「说声唤醒词，开始聊天」提示可见。
                    user="";assistant="";
                }
                state=incoming;
            }
            // 【切换收尾统一走这里】语音词 / APP 按钮 / 音量双键（物理键）最终都由守护进程
            // 对 APK 发 PAUSE，VoiceService 再广播 mode=xiaoai。三个入口因此共用同一段收尾：
            // 浮一条提示 → 把「系统主界面」拉到前台 → 关掉本页。
            // 旧实现只 finish()，实测落在上一级的小爱锁屏/技能页，不是用户要的桌面。
            String mode=data.optString("mode","");
            if(!mode.isEmpty())System.out.println("MODE_EVENT "+mode+" visible="+(visible!=null));
            if("xiaoai".equals(mode)) {
                // 语音 / 按钮两条路径都「先回桌面、后让麦」，走到这里时页面已经在后台
                // （visible=null），不会重复跳。只有物理音量键切换是例外：没有前置提示，
                // 页面还开着，这里补一次回桌面（这一步豆包可能被小爱桌面杀掉，属已知代价）。
                ConversationActivity act=visible;
                if(act!=null)act.leaveToHome("已切回小爱 · 正在返回桌面",300);
            } else if("doubao".equals(mode)) {
                ConversationActivity act=visible;
                if(act!=null)act.showHint("已切换到豆包 · 说「豆包」开始对话");
            }
            if("switching".equals(state)) {
                // 语音「回到小爱」：立刻回桌面，让守护进程的 PAUSE 落在桌面已经在前面之后
                // （顺序反过来 micolauncher 会 force-stop 豆包，实测必现）。
                // 这里不再浮提示：页面消失 + 桌面出现本身就是反馈，多一条反而看不到。
                ConversationActivity act=visible;
                if(act!=null)act.leaveToHome(null,120);
            }
            if(data.has("user"))user=data.getString("user").substring(0,Math.min(1200,data.getString("user").length()));
            if(data.has("assistant"))assistant=data.getString("assistant").substring(0,Math.min(4000,data.getString("assistant").length()));
            if(data.has("session")) {
                String incoming=data.getString("session");
                if(!incoming.isEmpty() && !incoming.equals(session)) {
                    transcript="";archivedKey="";
                }
                session=incoming;
            }
            JSONObject current=data.optJSONObject("current");
            if(current!=null) {
                currentId=session+":"+current.optString("id");
                user=limit(current.optString("user"),1200,false);
                assistant=limit(current.optString("assistant"),4000,false);
            }
            JSONObject previous=data.optJSONObject("previous");
            if(previous!=null) {
                previousUser=limit(previous.optString("user"),100,false);
                previousAssistant=limit(previous.optString("assistant"),180,true);
                previousStatus=previous.optString("status");
            }
            // 把已归档的上一轮追加进会话累积记录，按 key 去重，避免流式更新重复追加。
            if(!previousUser.isEmpty()) {
                String key=previousUser+"|"+previousAssistant;
                if(!key.equals(archivedKey)) {
                    transcript+="你："+previousUser+"\n";
                    if(!previousAssistant.isEmpty())transcript+="豆包："+previousAssistant+"\n";
                    archivedKey=key;
                    if(transcript.length()>6000)transcript=transcript.substring(transcript.length()-6000);
                }
            }
            if(visible!=null)visible.render();
            if(data.optBoolean("show",false)) {
                autoShowAvatar=!data.optBoolean("open_settings",false)&&!"need_key".equals(state);
                context.startActivity(new Intent(context,ConversationActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_SINGLE_TOP));
            }
            if(data.optBoolean("open_settings",false)) {
                if(visible!=null)visible.openSettings();
                else pendingOpenSettings=true;
            }
        } catch(Exception ignored) { }
    }
    private static String limit(String value,int max,boolean tail) {
        if(value.length()<=max)return value;
        return tail?"…"+value.substring(value.length()-max):value.substring(0,max)+"…";
    }
}
