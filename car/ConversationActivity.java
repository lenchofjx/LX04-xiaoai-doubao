package local.lx04.doubao.screen;

import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.SeekBar;
import android.content.res.ColorStateList;

/** A pinned previous-turn summary above one prominent current-turn card. */
public final class ConversationActivity extends Activity {
    TextView status,user,assistant,footer,primary,previousLabel,previousUser,previousAssistant;
    /** 浮动提示条：所有「一次性告知」都走它，1.8 秒自动淡出。 */
    TextView hint;
    LinearLayout previousBox,currentBox;
    ScrollView scroll;
    /** 【2026-12-11】唤醒词选择面板：位于设置抽屉内，选中后自动收起抽屉。 */
    LinearLayout wakePanel;
    TextView wakePanelTitle;
    /** 方案 A 设置抽屉：收纳全部次要入口，顶栏只留一个「设置」。 */
    LinearLayout settingsOverlay;
    /** 全屏表情层：与聊天视图共用本 Activity，切页不改模式、不收麦、不进 Activity 栈。 */
    FrameLayout avatarOverlay;
    RobotFaceView face;
    TextView avatarStatus;
    boolean avatarMode;
    TextView keyStatus, configUrlView, selfTestResult, modeDirect, modeRelay;
    TextView voiceStatus, musicToggle, webToggle, appVersion, volumeLabel;
    SeekBar volumeBar, gainBar;
    TextView gainLabel;
    Spinner voiceSpinner, wakeSpinner;
    AdapterView.OnItemSelectedListener voiceListener, wakeListener;
    /** 与 Web 配置页 VOICES 下拉保持一致的预设音色。 */
    static final String[] VOICE_IDS={
        "zh_female_vv_jupiter_bigtts",
        "multi_female_xiaohe_taiwan_v3_uranus_bigtts",
        "multi_female_tuanzi_v3_uranus_bigtts",
        "multi_female_shaoergushi_v3_uranus_bigtts",
        "multi_male_m191_v3_uranus_bigtts",
        "multi_male_taocheng_v3_uranus_bigtts",
        "zh_female_xiaohe_jupiter_bigtts",
        "zh_male_yunzhou_jupiter_bigtts",
        "multi_male_tim_v3_uranus_bigtts",
        "multi_female_dacey_v3_uranus_bigtts"};
    static final String[] VOICE_LABELS={
        "Vivi 2.0 · 活泼女声（默认）",
        "小何 3.0 · 甜美陪聊",
        "团子 3.0 · 通用女声",
        "少儿故事 3.0 · 儿童故事",
        "云舟 3.0 · 清爽男声",
        "小天 3.0 · 磁性男声",
        "小何 2.0 · 甜美女声",
        "云舟 2.0 · 清爽男声",
        "Tim 3.0 · 美式英语男声",
        "Dacey 3.0 · 美式英语女声"};
    ImageView qrImage;
    /** 灵敏度五档按钮，选中态要高亮，所以留着引用重建。 */
    LinearLayout sensitivityRow;
    String renderedTurn="";
    /** 已经在回桌面的路上：翻译成「别再响应第二次切换广播」，否则会重复 finish / 重复跳桌面。 */
    boolean leaving;
    /** leaving 标志有效期：只保护切回小爱后 1.5s 内的被动 resume，过期后点图标视为主动进入。 */
    private long leavingAt=0L;
    private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable hideHint=new Runnable(){public void run() {
        hint.animate().alpha(0f).translationY(dp(6)).setDuration(200).withEndAction(new Runnable(){
            public void run() {hint.setVisibility(View.GONE);}
        }).start();
    }};
    private int dp(int n) {return Math.round(n*getResources().getDisplayMetrics().density);}
    private void command(String value) {
        try {Class.forName("SessionControl").getMethod("request",String.class).invoke(null,value);}
        catch(Exception ignored){}
    }
    /** 豆包是否已让出麦克风（= 当前在小爱模式）。语音键切走后本进程仍活着，静态标志最可靠。 */
    private boolean micPaused() {
        try {return Class.forName("SessionControl").getField("paused").getBoolean(null);}
        catch(Throwable ignored){return false;}
    }
    /** 小爱模式被动监听（paused=false, passive=true）：同样不是豆包模式，点图标进来必须抢回麦。 */
    private boolean micPassive() {
        try {return Class.forName("SessionControl").getField("passive").getBoolean(null);}
        catch(Throwable ignored){return false;}
    }
    /** 统一的提示交互：底部浮起一层胶囊，自动消失，不改状态行文字。 */
    void showHint(String message) {
        if(message==null||message.isEmpty()||hint==null)return;
        hint.setText(message);
        hint.animate().cancel();
        handler.removeCallbacks(hideHint);
        hint.setVisibility(View.VISIBLE);
        hint.setAlpha(0f);
        hint.setTranslationY(dp(8));
        hint.animate().alpha(1f).translationY(0f).setDuration(160).start();
        handler.postDelayed(hideHint,1800);
        System.out.println("HINT "+message);
    }
    /** 「回到小爱」：回系统桌面 + 让守护进程让出麦克风。
     *  切换请求先落盘：HOME 时偶尔会被 micolauncher 顺手 force-stop（见 goHome 注释），
     *  进程没了也要保证模式真的切过去，否则界面在桌面、豆包还以为自己握着麦克风。 */
    void switchToXiaoai() {
        if(leaving)return;
        leaving=true;leavingAt=System.currentTimeMillis();
        showHint("正在切回小爱…");
        requestSwitch("xiaoai");
        command("end");
        handler.postDelayed(new Runnable(){public void run() {goHome();}},80);
        handler.postDelayed(new Runnable(){public void run() {if(!isFinishing())finish();}},900);
    }
    /** 只回桌面，不动模式（语音切换词走这条：守护进程稍后才收麦克风）。
     *  【2026-12-11 修复】必须置 leaving：语音说「回到小爱」时本页只是退到后台、
     *  并没有 finish，如果留着 leaving=false，一旦系统把本页短暂 resume（或用户
     *  手指擦到屏幕），onResume 就会当成「用户主动进豆包页」而发 doubao 请求，
     *  把刚切好的小爱模式又改回豆包 —— 实测就是「语音切完，唤醒模式还是豆包」。
     *  置位后 onResume 会消费掉这个标志并跳过自动抢麦，用户之后主动点磁贴进来
     *  时 leaving 已被消费，仍然能自动要回麦克风。 */
    void leaveToHome(String message,int delayMs) {
        leaving=true;leavingAt=System.currentTimeMillis();
        if(message!=null&&!message.isEmpty())showHint(message);
        handler.postDelayed(new Runnable(){public void run() {goHome();}},Math.max(0,delayMs));
    }
    /** 「返回」：回儿童桌面。只做界面跳转——不改模式、不收麦克风、不 finish。
     *  本页留在后台，进程与唤醒模型继续活着；再点磁贴是 resume 不是冷启动，
     *  而且在儿童桌面上直接喊「豆包」也能唤醒（模式没变）。
     *  注意这里不动 `leaving` 也不清 `StateReceiver.visible`：
     *  页面只是退到后台，语音喊「回到小爱」时仍要能走 leaveToHome 的收尾。 */
    void backToKids() {
        if(!HomeReturn.goKids(this))showHint("没找到儿童桌面");
    }
    private static Object callDefault(String cls,String method,Class<?>[] types,Object... args) {
        try {return Class.forName(cls).getMethod(method,types).invoke(null,args);}
        catch(Throwable e){return null;}
    }
    /** 单 APK 双模式：默认端侧直连；files/relay_mode 存在即为局域网中转。 */
    private boolean directMode() {
        return Boolean.TRUE.equals(callDefault("ApiKeyStore","directMode",new Class<?>[0]));
    }
    private void applyMode(boolean direct) {
        callDefault("ApiKeyStore","setDirectMode",new Class<?>[]{boolean.class},direct);
        showHint(direct?(keyConfigured()?"已切到端侧直连":"已切到端侧直连 · 请扫码配置 API Key")
                       :"已切到局域网中转模式");
        refreshSettings();
        render();
    }
    private boolean keyConfigured() {
        String key=(String)callDefault("ApiKeyStore","read",new Class<?>[0]);
        return Boolean.TRUE.equals(callDefault("ApiKeyStore","validFormat",new Class<?>[]{String.class},key));
    }
    /** 方案 A：打开/关闭设置抽屉，刷新 Key 状态与配 Key 二维码。 */
    public void openSettings() {
        if(settingsOverlay==null)return;
        settingsOverlay.setVisibility(View.VISIBLE);
        refreshSettings();
    }
    private void closeSettings() {
        if(settingsOverlay!=null)settingsOverlay.setVisibility(View.GONE);
    }
    private void refreshSettings() {
        refreshWakePanel();
        String key=(String)callDefault("ApiKeyStore","read",new Class<?>[0]);
        Boolean valid=(Boolean)callDefault("ApiKeyStore","validFormat",new Class<?>[]{String.class},key);
        Boolean direct=(Boolean)callDefault("ApiKeyStore","directMode",new Class<?>[0]);
        boolean configured=Boolean.TRUE.equals(valid);
        boolean isDirect=Boolean.TRUE.equals(direct);
        if(keyStatus!=null) {
            String masked=configured?(String)callDefault("ApiKeyStore","mask",new Class<?>[]{String.class},key):"未配置";
            String suffix=isDirect?" · 端侧直连":" · 中转模式";
            String empty=isDirect?"未配置 · 请扫码填写自己的 API Key（否则无法对话）":"未配置 · 当前为中转模式，可扫码启用直连";
            keyStatus.setText(configured?(masked+suffix):empty);
            keyStatus.setTextColor(Color.parseColor((configured||!isDirect)?"#83DDC7":"#D7B47B"));
        }
        refreshModeRow(isDirect);
        refreshVoicePanel();
        if(appVersion!=null){
            String v=(String)callDefault("OtaClient","version",new Class<?>[0]);
            Integer c=(Integer)callDefault("OtaClient","code",new Class<?>[0]);
            appVersion.setText("v"+(v==null?"?":v)+(c==null?"":"|"+c));
        }
        String url=(String)callDefault("ConfigServer","configUrl",new Class<?>[0]);
        if(configUrlView!=null&&url!=null)configUrlView.setText(url);
        try {
            android.graphics.Bitmap bitmap=(android.graphics.Bitmap)callDefault("ConfigServer","qrBitmap",new Class<?>[0]);
            if(qrImage!=null)qrImage.setImageBitmap(bitmap);
        } catch(Throwable ignored) {}
    }
    /** 高亮当前运行模式（端侧直连 / 局域网中转）。 */
    private void refreshModeRow(boolean isDirect) {
        if(modeDirect==null||modeRelay==null)return;
        modeDirect.setTextColor(Color.parseColor(isDirect?"#0C1421":"#C3D0E2"));
        modeDirect.setBackground(card(isDirect?"#1E9C86":"#1B293D"));
        modeRelay.setTextColor(Color.parseColor(isDirect?"#C3D0E2":"#0C1421"));
        modeRelay.setBackground(card(isDirect?"#1B293D":"#1E9C86"));
    }
    /** 深色下拉适配器：与设置抽屉深色卡片风格一致，避免系统白色弹窗突兀。 */
    private ArrayAdapter<String> darkAdapter(final String[] items) {
        return new ArrayAdapter<String>(this,android.R.layout.simple_spinner_item,items){
            private TextView styled(TextView v){
                v.setTextColor(Color.parseColor("#E8F0FA"));
                v.setTextSize(14);
                v.setPadding(dp(12),dp(9),dp(12),dp(9));
                return v;
            }
            @Override public View getView(int pos,View convert,ViewGroup parent){
                TextView v=(TextView)super.getView(pos,convert,parent);
                styled(v);v.setBackgroundColor(Color.TRANSPARENT);return v;
            }
            @Override public View getDropDownView(int pos,View convert,ViewGroup parent){
                TextView v=(TextView)super.getDropDownView(pos,convert,parent);
                styled(v);v.setBackground(card("#1B293D"));return v;
            }
        };
    }
    /** 音色下拉与能力开关：与 Web 配置页共用同一套偏好文件。 */
    private String voiceLabel(String id) {
        if(id==null)return "默认";
        for(int i=0;i<VOICE_IDS.length;i++)if(VOICE_IDS[i].equals(id))return VOICE_LABELS[i];
        return id.length()>24?id.substring(0,24)+"…":id;
    }
    private void refreshVoicePanel() {
        if(voiceStatus==null||musicToggle==null||webToggle==null||voiceSpinner==null)return;
        String voice=(String)callDefault("ApiKeyStore","voiceType",new Class<?>[0]);
        boolean music=Boolean.TRUE.equals(callDefault("ApiKeyStore","musicEnabled",new Class<?>[0]));
        boolean web=Boolean.TRUE.equals(callDefault("ApiKeyStore","websearchEnabled",new Class<?>[0]));
        voiceStatus.setText("当前音色："+voiceLabel(voice));
        musicToggle.setText(music?"唱歌能力：已开启":"唱歌能力：已关闭");
        musicToggle.setTextColor(Color.parseColor(music?"#0C1421":"#C3D0E2"));
        musicToggle.setBackground(card(music?"#1E9C86":"#1B293D"));
        webToggle.setText(web?"联网能力：已开启":"联网能力：已关闭");
        webToggle.setTextColor(Color.parseColor(web?"#0C1421":"#C3D0E2"));
        webToggle.setBackground(card(web?"#1E9C86":"#1B293D"));
        int idx=-1;
        for(int i=0;i<VOICE_IDS.length;i++)if(VOICE_IDS[i].equals(voice)){idx=i;break;}
        // 同步选中项时先摘掉监听，避免 setSelection 的异步回调误触发「已切换音色」提示。
        voiceSpinner.setOnItemSelectedListener(null);
        voiceSpinner.setSelection(idx<0?VOICE_IDS.length:idx,false);
        voiceSpinner.post(()->voiceSpinner.setOnItemSelectedListener(voiceListener));
        if(volumeBar!=null&&volumeLabel!=null){
            Integer vol=(Integer)callDefault("ApiKeyStore","dialogVolume",new Class<?>[0]);
            int percent=vol==null?100:vol;
            volumeLabel.setText("对话音量："+percent+"%");
            volumeBar.setProgress(percent);
        }
        if(gainBar!=null&&gainLabel!=null){
            Integer gp=(Integer)callDefault("ApiKeyStore","gainPercent",new Class<?>[0]);
            int percent=gp==null?0:gp;
            gainLabel.setText("播报增益："+(percent>0?"+":"")+percent+"%（0% 为基准）");
            gainBar.setProgress((percent+20)/10);
        }
    }
    /** 重画面板：同步唤醒词下拉选中项与灵敏度。 */
    private void refreshWakePanel() {
        if(wakePanel==null||wakePanelTitle==null||wakeSpinner==null)return;
        String current=WakeWords.currentId(getFilesDir());
        int level=WakeWords.currentSensitivity(getFilesDir());
        wakePanelTitle.setText("唤醒词 · 当前："+WakeWords.byId(current).label
            +" · 灵敏度"+WakeWords.SENSITIVITY_LABELS[level]);
        buildSensitivityRow();
        for(int i=0;i<WakeWords.CHOICES.length;i++){
            if(WakeWords.CHOICES[i].id.equals(current)){
                wakeSpinner.setOnItemSelectedListener(null);
                wakeSpinner.setSelection(i,false);
                wakeSpinner.post(()->wakeSpinner.setOnItemSelectedListener(wakeListener));
                break;
            }
        }
    }
    /** 重建灵敏度那一行：最左最灵敏、最右最严格，当前档高亮。 */
    private void buildSensitivityRow() {
        if(sensitivityRow==null)return;
        sensitivityRow.removeAllViews();
        int current=WakeWords.currentSensitivity(getFilesDir());
        TextView caption=text("灵敏度",12,"#8797AC");
        LinearLayout.LayoutParams capParams=new LinearLayout.LayoutParams(-2,-2);
        capParams.rightMargin=dp(8);
        sensitivityRow.addView(caption,capParams);
        for(int i=0;i<WakeWords.SENSITIVITY_LABELS.length;i++) {
            boolean selected=i==current;
            TextView cell=text(WakeWords.SENSITIVITY_LABELS[i],12,selected?"#83DDC7":"#9FB0C4");
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(dp(6),dp(5),dp(6),dp(5));
            cell.setBackground(card(selected?"#1B3A34":"#1B293D"));
            final int level=i;
            cell.setOnClickListener(v->applySensitivity(level));
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,-2,1f);
            params.rightMargin=dp(4);
            sensitivityRow.addView(cell,params);
        }
    }

    /** 应用灵敏度：写文件 + 重写词表，再请求服务重建引擎（模型重载约 2.5 秒）。 */
    private void applySensitivity(int level) {
        int current=WakeWords.currentSensitivity(getFilesDir());
        if(level==current) {showHint("当前已是「"+WakeWords.SENSITIVITY_LABELS[level]+"」");return;}
        if(!WakeWords.applySensitivity(getFilesDir(),level)) {showHint("灵敏度保存失败");return;}
        // 复用「换唤醒词」那条重建通路：apply() 已按新灵敏度重写词表，这里只需触发重载。
        try {
            Intent intent=new Intent(this,VoiceService.class);
            intent.setAction(VoiceService.ACTION_SET_WAKE_WORD);
            intent.putExtra("wake_word_id",WakeWords.currentId(getFilesDir()));
            startService(intent);
        } catch(Throwable ignored) {}
        showHint("灵敏度已改为「"+WakeWords.SENSITIVITY_LABELS[level]+"」· 约 2 秒生效");
        refreshWakePanel();
    }

    /** 应用新的唤醒词：重写词表 + 请求服务重建引擎。 */
    private void applyWakeWord(String id) {
        WakeWords.Choice choice=WakeWords.byId(id);
        if(choice.id.equals(WakeWords.currentId(getFilesDir()))) {
            showHint("当前已经是「"+choice.label+"」");
            closeSettings();
            return;
        }
        // 先落盘：即使服务没起来（进程被杀），下次启动也会用新词表。
        if(!WakeWords.apply(getFilesDir(),choice.id)) {
            showHint("切换失败 · 词表写入失败");
            return;
        }
        try {
            Intent intent=new Intent(this,VoiceService.class);
            intent.setAction(VoiceService.ACTION_SET_WAKE_WORD);
            intent.putExtra("wake_word_id",choice.id);
            startService(intent);
            showHint("唤醒词已改为「"+choice.label+"」");
        } catch(Throwable e) {
            showHint("已保存「"+choice.label+"」· 服务重启后生效");
        }
        closeSettings();
        refreshWakePanel();
    }
    /** 「测试唤醒词」：请求服务跑一个只判不唤醒的窗口，之后轮询结果文件。
     *  为什么不在这里自己开麦克风：待机循环正握着麦克风，且只有这样才用得上
     *  同一条音源、同一套前端、同一个引擎，测出来的召回才等价于真机。 */
    private void runWakeSelfTest() {
        closeSettings();
        showHint("请说唤醒词 · 4 秒");
        try {
            Intent intent=new Intent(this,VoiceService.class);
            intent.setAction(VoiceService.ACTION_TEST_WAKE);
            startService(intent);
        } catch(Throwable e) {
            showHint("测试请求发送失败");
            return;
        }
        final java.io.File result=new java.io.File(getExternalFilesDir(null),"selftest.txt");
        final long issued=System.currentTimeMillis();
        final int[] tries={0};
        Runnable poll=new Runnable(){public void run() {
            tries[0]++;
            try {
                if(result.isFile()) {
                    String text=new String(java.nio.file.Files.readAllBytes(result.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8).trim();
                    long at=parseLong(field(text,"at"),0);
                    // 只认本次请求之后写下的结果，避免看到上一次的旧文件。
                    if(at>=issued-500) {
                        int hits=(int)parseLong(field(text,"hits"),0);
                        long peak=parseLong(field(text,"peak"),0);
                        String tip=hits>0?"识别到了 · 命中 "+hits+" 次"
                            :(peak<300?"没听到声音 · 峰值 "+peak+"（太远/麦克风没开）"
                                      :"有声音但没识别到 · 峰值 "+peak);
                        showHint(tip);
                        return;
                    }
                }
            } catch(Throwable ignored) {}
            if(tries[0]<20)handler.postDelayed(this,400);
        }};
        handler.postDelayed(poll,600);
    }
    private static String field(String text,String key) {
        for(String part:text.split("\\s+")) {
            int eq=part.indexOf('=');
            if(eq>0&&part.substring(0,eq).equals(key))return part.substring(eq+1);
        }
        return "0";
    }
    private static long parseLong(String v,long fallback) {
        try {return Long.parseLong(v.trim());} catch(Throwable ignored) {return fallback;}
    }

    /** 把系统桌面拉到前台。
     *  为什么不能只 finish()：实测会退回任务栈下一层（小爱锁屏 / 技能页），不是桌面。
     *  【已知代价】micolauncher 回到前台时会把「上一个前台包」force-stop
     *  （logcat: quit package ... from pid 1037）。实测这一步是竞态的：有时杀（进程 1 秒内
     *  被 ActivityManager 重启、唤醒模型重载 ~5s），有时不杀。杀不掉是因为它按
     *  “最后持有音频的包”记账，豆包重启后不再被记账。为了桌面正确，这个代价接受；
     *  万一被杀，守护进程看门狗会用 PAUSE 预热拉起，切回豆包只多几秒。 */
    private void goHome() {
        try {
            if(isFinishing())return;
            if(StateReceiver.visible==ConversationActivity.this)StateReceiver.visible=null;
            HomeReturn.go(ConversationActivity.this);
        } catch(Throwable ignored) {}
    }
    /** 软件切换：写「目标模式」请求文件，由 root 守护进程消费（与物理按键、语音词共用同一套互斥逻辑）。
     *  两条路径都写：外部私有目录无需任何权限，内部私有目录绝对可写，任一成功即可。 */
    private void requestSwitch(String target) {
        try {
            java.io.File[] dirs={getExternalFilesDir(null),getFilesDir()};
            for(java.io.File dir:dirs) {
                if(dir==null)continue;
                dir.mkdirs();
                java.io.File f=new java.io.File(dir,"doubao_switch.req");
                try(java.io.FileOutputStream out=new java.io.FileOutputStream(f)) {
                    out.write((target+"\n").getBytes("UTF-8"));
                }catch(Exception ignored){}
                // 请求文件属主是 u0_a49:sdcard_rw；sdcardfs 忽略 chmod/chown，
                // 真正的读权限来自 rc 里给守护进程补的 sdcard_rw 组（需重启生效）。
                // 这里的 chmod 只是尽力而为（部分 FUSE 实现会生效），留着无害。
                try {f.setReadable(true,false);f.setWritable(true,false);}catch(Throwable ignored){}
            }
        }catch(Throwable ignored){}
    }
    private TextView text(String value,int size,String color) {
        TextView view=new TextView(this);view.setText(value);view.setTextSize(size);view.setTextColor(Color.parseColor(color));
        view.setIncludeFontPadding(false);return view;
    }
    private GradientDrawable card(String color) {
        GradientDrawable shape=new GradientDrawable();shape.setColor(Color.parseColor(color));shape.setCornerRadius(dp(10));return shape;
    }
    private TextView button(String label,String action) {
        TextView view=text(label,12,"#D5E1F3");view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12),dp(9),dp(12),dp(9));view.setBackground(card("#1B293D"));view.setOnClickListener(v->command(action));return view;
    }
    private void line(LinearLayout parent,TextView view,int top) {
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);params.topMargin=dp(top);parent.addView(view,params);
    }
    private void setText(TextView view,String value) {if(!view.getText().toString().equals(value))view.setText(value);}
    /** 方案 A 设置抽屉：AI Key 二维码配置 + 唤醒设置 + 模式切换。 */
    private LinearLayout buildSettingsOverlay() {
        LinearLayout page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0C1421"));page.setPadding(dp(16),dp(10),dp(16),dp(10));
        LinearLayout top=new LinearLayout(this);top.setGravity(Gravity.CENTER_VERTICAL);
        TextView back=button("‹ 返回","");back.setTextColor(Color.parseColor("#B9C8DC"));
        back.setOnClickListener(v->closeSettings());
        top.addView(back);
        TextView title=text("设置",18,"#F2F5FB");title.setTypeface(null,Typeface.BOLD);
        appVersion=text("",11,"#7F91AA");
        LinearLayout.LayoutParams avp=new LinearLayout.LayoutParams(-2,-2);avp.leftMargin=dp(8);
        top.addView(appVersion,avp);
        LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(0,-2,1);tp.leftMargin=dp(12);
        top.addView(title,tp);
        page.addView(top,new LinearLayout.LayoutParams(-1,dp(36)));

        ScrollView scroller=new ScrollView(this);
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(2),dp(8),dp(2),dp(8));

        LinearLayout ai=new LinearLayout(this);ai.setOrientation(LinearLayout.VERTICAL);
        ai.setPadding(dp(12),dp(10),dp(12),dp(10));ai.setBackground(card("#162131"));
        TextView aiTitle=text("AI 服务 · 连接豆包",13,"#83DDC7");aiTitle.setTypeface(null,Typeface.BOLD);
        ai.addView(aiTitle);
        keyStatus=text("",12,"#D7B47B");line(ai,keyStatus,6);
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
        qrImage=new ImageView(this);
        row.addView(qrImage,new LinearLayout.LayoutParams(dp(120),dp(120)));
        TextView guide=text("手机扫码，或电脑浏览器打开下方地址，填写你自己的火山引擎 API Key、"
            +"人工切换运行模式或上传 APK 手动升级。直连模式下清除密钥后需重新扫码配置。",12,"#C3D0E2");
        guide.setLineSpacing(dp(2),1);
        LinearLayout.LayoutParams gp=new LinearLayout.LayoutParams(0,-2,1);gp.leftMargin=dp(12);
        row.addView(guide,gp);
        LinearLayout.LayoutParams rowParams=new LinearLayout.LayoutParams(-1,-2);rowParams.topMargin=dp(8);
        ai.addView(row,rowParams);
        configUrlView=text("",11,"#83DDC7");configUrlView.setTextIsSelectable(true);
        configUrlView.setSingleLine(true);configUrlView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        line(ai,configUrlView,6);
        selfTestResult=text("",11,"#9FB0C4");line(ai,selfTestResult,4);
        TextView testKey=button("检测密钥是否可用","");
        testKey.setOnClickListener(v->{
            selfTestResult.setText("正在连接豆包…");
            new Thread(()->{
                final String result=(String)callDefault("ConfigServer","verify",
                    new Class<?>[]{String.class},"");
                runOnUiThread(()->{selfTestResult.setText(result==null?"检测失败":"ok".equals(result)?"密钥可用，已连通豆包":result);refreshSettings();});
            }).start();
        });
        LinearLayout.LayoutParams tkParams=new LinearLayout.LayoutParams(-1,-2);tkParams.topMargin=dp(6);
        ai.addView(testKey,tkParams);

        TextView modeTitle=text("运行模式（人工切换）",12,"#83DDC7");
        LinearLayout.LayoutParams mtParams=new LinearLayout.LayoutParams(-1,-2);mtParams.topMargin=dp(10);
        ai.addView(modeTitle,mtParams);
        LinearLayout modeRow=new LinearLayout(this);modeRow.setGravity(Gravity.CENTER_VERTICAL);
        modeDirect=text("端侧直连（BYOK）",12,"#C3D0E2");
        modeDirect.setGravity(Gravity.CENTER);modeDirect.setPadding(dp(6),dp(8),dp(6),dp(8));
        modeDirect.setOnClickListener(v->applyMode(true));
        modeRelay=text("局域网中转",12,"#C3D0E2");
        modeRelay.setGravity(Gravity.CENTER);modeRelay.setPadding(dp(6),dp(8),dp(6),dp(8));
        modeRelay.setOnClickListener(v->applyMode(false));
        modeRow.addView(modeDirect,new LinearLayout.LayoutParams(0,-2,1));
        LinearLayout.LayoutParams mrParams=new LinearLayout.LayoutParams(0,-2,1);mrParams.leftMargin=dp(6);
        modeRow.addView(modeRelay,mrParams);
        LinearLayout.LayoutParams mrowParams=new LinearLayout.LayoutParams(-1,-2);mrowParams.topMargin=dp(6);
        ai.addView(modeRow,mrowParams);
        body.addView(ai);

        LinearLayout voiceCard=new LinearLayout(this);voiceCard.setOrientation(LinearLayout.VERTICAL);
        voiceCard.setPadding(dp(12),dp(10),dp(12),dp(10));voiceCard.setBackground(card("#162131"));
        TextView voiceTitle=text("音色选择",13,"#83DDC7");voiceTitle.setTypeface(null,Typeface.BOLD);
        voiceCard.addView(voiceTitle);
        voiceStatus=text("",12,"#C3D0E2");line(voiceCard,voiceStatus,6);
        String[] voiceOptions=new String[VOICE_IDS.length+1];
        System.arraycopy(VOICE_LABELS,0,voiceOptions,0,VOICE_LABELS.length);
        voiceOptions[VOICE_IDS.length]="自定义音色（在网页配置）";
        voiceSpinner=new Spinner(this);
        voiceSpinner.setAdapter(darkAdapter(voiceOptions));
        voiceSpinner.setPopupBackgroundDrawable(card("#1B293D"));
        voiceListener=new AdapterView.OnItemSelectedListener(){
            public void onItemSelected(AdapterView<?> parent,View view,int pos,long id){
                if(pos<0||pos>=VOICE_IDS.length)return;
                String vid=VOICE_IDS[pos];
                callDefault("ApiKeyStore","setVoiceType",new Class<?>[]{String.class},vid);
                command("end");
                showHint("已切换音色："+VOICE_LABELS[pos]+"，下次对话生效");
                refreshVoicePanel();
            }
            public void onNothingSelected(AdapterView<?> parent){}
        };
        voiceSpinner.setOnItemSelectedListener(voiceListener);
        LinearLayout.LayoutParams vsParams=new LinearLayout.LayoutParams(-1,-2);vsParams.topMargin=dp(7);
        voiceCard.addView(voiceSpinner,vsParams);
        body.addView(voiceCard);

        LinearLayout abilityCard=new LinearLayout(this);abilityCard.setOrientation(LinearLayout.VERTICAL);
        abilityCard.setPadding(dp(12),dp(10),dp(12),dp(10));abilityCard.setBackground(card("#162131"));
        TextView abilityTitle=text("能力开关",13,"#83DDC7");abilityTitle.setTypeface(null,Typeface.BOLD);
        abilityCard.addView(abilityTitle);
        musicToggle=button("唱歌能力：已关闭","");
        musicToggle.setOnClickListener(v->{
            boolean now=Boolean.TRUE.equals(callDefault("ApiKeyStore","musicEnabled",new Class<?>[0]));
            callDefault("ApiKeyStore","setMusic",new Class<?>[]{boolean.class},!now);
            command("end");
            showHint(!now?"已开启唱歌能力，下次对话生效":"已关闭唱歌能力，下次对话生效");
            refreshVoicePanel();
        });
        line(abilityCard,musicToggle,8);
        webToggle=button("联网能力：已关闭","");
        webToggle.setOnClickListener(v->{
            boolean now=Boolean.TRUE.equals(callDefault("ApiKeyStore","websearchEnabled",new Class<?>[0]));
            callDefault("ApiKeyStore","setWebsearch",new Class<?>[]{boolean.class},!now);
            command("end");
            showHint(!now?"已开启联网能力，下次对话生效":"已关闭联网能力，下次对话生效");
            refreshVoicePanel();
        });
        line(abilityCard,webToggle,7);
        body.addView(abilityCard);

        LinearLayout volumeCard=new LinearLayout(this);volumeCard.setOrientation(LinearLayout.VERTICAL);
        volumeCard.setPadding(dp(12),dp(10),dp(12),dp(10));volumeCard.setBackground(card("#162131"));
        TextView volumeTitle=text("对话音量（仅应用内，不改系统音量）",13,"#83DDC7");
        volumeTitle.setTypeface(null,Typeface.BOLD);
        volumeCard.addView(volumeTitle);
        volumeLabel=text("",12,"#C3D0E2");line(volumeCard,volumeLabel,8);
        volumeBar=new SeekBar(this);volumeBar.setMax(100);
        volumeBar.setProgressTintList(ColorStateList.valueOf(Color.parseColor("#1E9C86")));
        volumeBar.setThumbTintList(ColorStateList.valueOf(Color.parseColor("#83DDC7")));
        volumeBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#2B3A50")));
        volumeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar sb,int progress,boolean fromUser){
                if(volumeLabel!=null)volumeLabel.setText("对话音量："+progress+"%");
            }
            public void onStartTrackingTouch(SeekBar sb){}
            public void onStopTrackingTouch(SeekBar sb){
                int v=sb.getProgress();
                callDefault("ApiKeyStore","setDialogVolume",new Class<?>[]{int.class},v);
                command("end");
                showHint("对话音量已设为 "+v+"%，下次对话生效");
                refreshVoicePanel();
            }
        });
        LinearLayout.LayoutParams vbParams=new LinearLayout.LayoutParams(-1,-2);
        vbParams.topMargin=dp(4);
        volumeCard.addView(volumeBar,vbParams);
        body.addView(volumeCard);

        LinearLayout gainCard=new LinearLayout(this);gainCard.setOrientation(LinearLayout.VERTICAL);
        gainCard.setPadding(dp(12),dp(10),dp(12),dp(10));gainCard.setBackground(card("#162131"));
        TextView gainTitle=text("播报增益（相对基准 −20%~+60%，不改系统音量）",13,"#83DDC7");
        gainTitle.setTypeface(null,Typeface.BOLD);
        gainCard.addView(gainTitle);
        gainLabel=text("",12,"#C3D0E2");line(gainCard,gainLabel,8);
        gainBar=new SeekBar(this);gainBar.setMax(8);
        gainBar.setProgressTintList(ColorStateList.valueOf(Color.parseColor("#1E9C86")));
        gainBar.setThumbTintList(ColorStateList.valueOf(Color.parseColor("#83DDC7")));
        gainBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#2B3A50")));
        gainBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar sb,int progress,boolean fromUser){
                int pct=progress*10-20;
                if(gainLabel!=null)gainLabel.setText("播报增益："+(pct>0?"+":"")+pct+"%（0% 为基准）");
            }
            public void onStartTrackingTouch(SeekBar sb){}
            public void onStopTrackingTouch(SeekBar sb){
                int pct=sb.getProgress()*10-20;
                callDefault("ApiKeyStore","setGainPercent",new Class<?>[]{int.class},pct);
                command("end");
                showHint("播报增益已设为 "+(pct>0?"+":"")+pct+"%，下次对话生效");
                refreshVoicePanel();
            }
        });
        LinearLayout.LayoutParams gbParams=new LinearLayout.LayoutParams(-1,-2);
        gbParams.topMargin=dp(4);
        gainCard.addView(gainBar,gbParams);
        body.addView(gainCard);

        TextView wakeTitle=text("唤醒设置",13,"#83DDC7");wakeTitle.setTypeface(null,Typeface.BOLD);
        LinearLayout.LayoutParams wtParams=new LinearLayout.LayoutParams(-1,-2);wtParams.topMargin=dp(10);
        body.addView(wakeTitle,wtParams);
        body.addView(wakePanel,new LinearLayout.LayoutParams(-1,-2));

        LinearLayout modes=new LinearLayout(this);modes.setGravity(Gravity.CENTER_VERTICAL);
        TextView toXiaoai=button("回到小爱","");toXiaoai.setOnClickListener(v->{closeSettings();switchToXiaoai();});
        modes.addView(toXiaoai,new LinearLayout.LayoutParams(0,-2,1));
        TextView toDoubao=button("切到豆包","");
        toDoubao.setOnClickListener(v->{closeSettings();requestSwitch("doubao");showHint("正在切换到豆包…");});
        LinearLayout.LayoutParams tdParams=new LinearLayout.LayoutParams(0,-2,1);tdParams.leftMargin=dp(7);
        modes.addView(toDoubao,tdParams);
        TextView toKids=button("返回儿童桌面","");toKids.setOnClickListener(v->{closeSettings();backToKids();});
        LinearLayout.LayoutParams tk2=new LinearLayout.LayoutParams(0,-2,1);tk2.leftMargin=dp(7);
        modes.addView(toKids,tk2);
        LinearLayout.LayoutParams mParams=new LinearLayout.LayoutParams(-1,-2);mParams.topMargin=dp(10);
        body.addView(modes,mParams);

        scroller.addView(body);
        page.addView(scroller,new LinearLayout.LayoutParams(-1,0,1));
        return page;
    }
    /** 全屏表情层：整屏即脸，无按钮无字幕，仅一个悬浮状态胶囊（点它回聊天窗口）。 */
    private FrameLayout buildAvatarOverlay() {
        FrameLayout overlay=new FrameLayout(this);
        overlay.setBackgroundColor(Color.parseColor("#08131E"));
        face=new RobotFaceView(this);
        face.setLowRam(((android.app.ActivityManager)getSystemService(ACTIVITY_SERVICE)).isLowRamDevice());
        face.setOnClickListener(v->{
            String s=StateReceiver.state;
            command("standby".equals(s)||"error".equals(s)||"need_key".equals(s)?"wake":"interrupt");
            face.giggle();
        });
        overlay.addView(face,new FrameLayout.LayoutParams(-1,-1));
        avatarStatus=text("",13,"#F2F5FB");
        avatarStatus.setGravity(Gravity.CENTER);
        avatarStatus.setPadding(dp(14),dp(6),dp(14),dp(6));
        GradientDrawable pill=new GradientDrawable();
        pill.setColor(Color.parseColor("#0C1B2A"));
        pill.setCornerRadius(dp(16));
        pill.setStroke(1,Color.parseColor("#2C4A5C"));
        avatarStatus.setBackground(pill);
        avatarStatus.setOnClickListener(v->showChatView());
        FrameLayout.LayoutParams sp=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        sp.topMargin=dp(14);
        overlay.addView(avatarStatus,sp);
        return overlay;
    }
    void showAvatarView() {
        if(avatarOverlay==null)return;
        avatarMode=true;
        avatarOverlay.setVisibility(View.VISIBLE);
        face.setState(StateReceiver.state);
        face.setPaused(false);
        updateAvatarStatus();
    }
    void showChatView() {
        avatarMode=false;
        if(avatarOverlay!=null)avatarOverlay.setVisibility(View.GONE);
        if(face!=null)face.setPaused(true);
    }
    void setLevel(int value) {if(face!=null)face.setLevel(value);}
    void setEmotion(String value) {
        if(face!=null)face.setEmotion(value);
        updateAvatarStatus();
    }
    private void updateAvatarStatus() {
        if(avatarStatus==null)return;
        String s=StateReceiver.state,label="待机";
        if("need_key".equals(s))label="需要配置密钥";
        else if("connecting".equals(s))label="连接中";
        else if("listening".equals(s))label="聆听中";
        else if("thinking".equals(s))label="思考中";
        else if("speaking".equals(s))label="回答中";
        else if("interrupting".equals(s))label="打断中";
        else if("switching".equals(s))label="切换中";
        else if("stopped".equals(s))label="已停止";
        else if("error".equals(s))label="连接异常";
        else if("selftest".equals(s))label="唤醒测试";
        String emo="",e=StateReceiver.emotion;
        if(e!=null&&!e.isEmpty()&&!"neutral".equals(e)) {
            if("happy".equals(e))emo=" · 开心";
            else if("sad".equals(e))emo=" · 难过";
            else if("excited".equals(e))emo=" · 兴奋";
            else if("anxious".equals(e))emo=" · 着急";
            else if("surprised".equals(e))emo=" · 惊讶";
            else if("gentle".equals(e))emo=" · 温柔";
            else if("angry".equals(e))emo=" · 生气";
        }
        setText(avatarStatus,label+emo+" · 点此回聊天");
    }
    /** 触控校准（仅按标记文件启用，默认全关）：
     *  - files/mirror_touch：X 轴左右镜像时按 x' = w - x 翻转；
     *  - files/touch_y_calib：车机 GT9xx 的 Y 轴约 1.046 倍缩放 + 偏移（视觉 28→报 22、
     *    视觉 576→报 595，导致底栏按钮 y=560..592 点不到），按 y' = 0.956y + 7 还原。
     *  只作用于本 Activity（含表情层与设置抽屉），不动系统分区与其他 App；删标记即回滚。 */
    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        try {
            java.io.File files=new java.io.File("/data/data/local.lx04.doubao.screen/files");
            if(new java.io.File(files,"mirror_touch").isFile()) {
                int w=getResources().getDisplayMetrics().widthPixels;
                if(w>0) {
                    float before=ev.getX();
                    Matrix flip=new Matrix();
                    flip.setScale(-1f,1f,w/2f,0f);
                    ev.transform(flip);
                    if(ev.getAction()==MotionEvent.ACTION_DOWN)
                        System.out.println("TOUCH_FLIP w="+w+" in="+(int)before+" -> "+(int)ev.getX());
                }
            }
            if(new java.io.File(files,"touch_y_calib").isFile()) {
                float before=ev.getY();
                Matrix calib=new Matrix();
                calib.setScale(1f,0.956f);
                calib.postTranslate(0f,7f);
                ev.transform(calib);
                if(ev.getAction()==MotionEvent.ACTION_DOWN)
                    System.out.println("TOUCH_Y in="+(int)before+" -> "+(int)ev.getY());
            }
        } catch(Throwable ignored) {}
        return super.dispatchTouchEvent(ev);
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0C1421"));root.setPadding(dp(16),dp(10),dp(16),dp(8));
        LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=text("豆包",22,"#F2F5FB");title.setTypeface(null,Typeface.BOLD);header.addView(title);
        status=text("",12,"#83DDC7");LinearLayout.LayoutParams label=new LinearLayout.LayoutParams(0,-2,1);label.leftMargin=dp(12);header.addView(status,label);
        // 表情窗口入口：整屏即脸的全屏表情层，与聊天视图互跳；files/no_avatar 可关闭。
        if(!new java.io.File(getFilesDir(),"no_avatar").isFile()) {
            TextView avatar=button("表情 ›","");avatar.setTextColor(Color.parseColor("#83DDC7"));
            avatar.setOnClickListener(v->showAvatarView());
            header.addView(avatar);
        }
        // 方案 A：顶栏保留「设置」入口，其余操作收进设置抽屉。
        TextView settings=button("设置","");settings.setTextColor(Color.parseColor("#B9C8DC"));
        settings.setOnClickListener(v->openSettings());
        header.addView(settings);
        root.addView(header,new LinearLayout.LayoutParams(-1,dp(36)));

        // 【方案 A】唤醒词选择面板放在设置抽屉内，点一个即切换并收起抽屉。
        wakePanel=new LinearLayout(this);wakePanel.setOrientation(LinearLayout.VERTICAL);
        wakePanel.setPadding(dp(10),dp(7),dp(10),dp(7));wakePanel.setBackground(card("#162131"));
        wakePanelTitle=text("",12,"#8797AC");wakePanel.addView(wakePanelTitle);
        String[] wakeLabels=new String[WakeWords.CHOICES.length];
        for(int i=0;i<WakeWords.CHOICES.length;i++)wakeLabels[i]=WakeWords.CHOICES[i].label;
        wakeSpinner=new Spinner(this);
        wakeSpinner.setAdapter(darkAdapter(wakeLabels));
        wakeSpinner.setPopupBackgroundDrawable(card("#1B293D"));
        wakeListener=new AdapterView.OnItemSelectedListener(){
            public void onItemSelected(AdapterView<?> parent,View view,int pos,long id){
                if(pos<0||pos>=WakeWords.CHOICES.length)return;
                applyWakeWord(WakeWords.CHOICES[pos].id);
            }
            public void onNothingSelected(AdapterView<?> parent){}
        };
        wakeSpinner.setOnItemSelectedListener(wakeListener);
        wakePanel.addView(wakeSpinner,new LinearLayout.LayoutParams(-1,-2));

        // 【2026-12-12 灵敏度】五档门槛，点一下即改词表并重建引擎（~2.5 秒）。
        // 越灵敏越容易唤醒、也越容易误唤醒；感冒/鼻音/离得远时往左调一档通常就够。
        sensitivityRow=new LinearLayout(this);sensitivityRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams sensParams=new LinearLayout.LayoutParams(-1,-2);
        sensParams.topMargin=dp(8);
        wakePanel.addView(sensitivityRow,sensParams);
        buildSensitivityRow();

        // 【2026-12-12】「测试唤醒词」：跑一个 4 秒只判不唤醒的窗口，把「到底认不认」量化出来。
        // 用的是待机时同一条音源 / 同一套前端 / 同一个引擎，所以结果等价于真机体验。
        TextView test=text("  ▷ 测试唤醒词（4 秒，不会跳转）",13,"#8FD6C8");
        test.setGravity(Gravity.CENTER_VERTICAL);
        test.setPadding(dp(10),dp(7),dp(10),dp(7));
        LinearLayout.LayoutParams testParams=new LinearLayout.LayoutParams(-1,-2);
        testParams.topMargin=dp(6);
        test.setOnClickListener(v->runWakeSelfTest());
        wakePanel.addView(test,testParams);

        previousBox=new LinearLayout(this);previousBox.setOrientation(LinearLayout.VERTICAL);
        previousBox.setPadding(dp(10),dp(7),dp(10),dp(7));previousBox.setBackground(card("#162131"));
        previousLabel=text("",10,"#8797AC");previousBox.addView(previousLabel);
        previousUser=text("",12,"#A9B8CD");previousUser.setSingleLine(true);previousUser.setEllipsize(TextUtils.TruncateAt.END);line(previousBox,previousUser,4);
        previousAssistant=text("",12,"#A9B8CD");previousAssistant.setSingleLine(true);previousAssistant.setEllipsize(TextUtils.TruncateAt.START);line(previousBox,previousAssistant,3);
        LinearLayout.LayoutParams previousParams=new LinearLayout.LayoutParams(-1,-2);previousParams.topMargin=dp(7);root.addView(previousBox,previousParams);

        scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setVerticalScrollBarEnabled(true);
        currentBox=new LinearLayout(this);currentBox.setOrientation(LinearLayout.VERTICAL);
        currentBox.setPadding(dp(12),dp(10),dp(12),dp(12));currentBox.setBackground(card("#142C31"));
        TextView heading=text("对话记录",12,"#83DDC7");heading.setTypeface(null,Typeface.BOLD);currentBox.addView(heading);
        TextView userLabel=text("同一会话连续对话",10,"#96ADB8");line(currentBox,userLabel,9);
        user=text("",16,"#D5E1F3");user.setTextIsSelectable(true);user.setLineSpacing(dp(5),1);line(currentBox,user,4);
        assistant=text("",18,"#F2F5FB");assistant.setVisibility(View.GONE);
        scroll.addView(currentBox);LinearLayout.LayoutParams scrollParams=new LinearLayout.LayoutParams(-1,0,1);scrollParams.topMargin=dp(8);scrollParams.bottomMargin=dp(7);root.addView(scroll,scrollParams);

        LinearLayout controls=new LinearLayout(this);controls.setGravity(Gravity.CENTER_VERTICAL);
        footer=text("",10,"#7F91AA");controls.addView(footer,new LinearLayout.LayoutParams(0,-2,1));
        primary=button("打断","interrupt");primary.setOnClickListener(v->command(StateReceiver.state.equals("standby")||StateReceiver.state.equals("error")?"wake":"interrupt"));controls.addView(primary);
        LinearLayout.LayoutParams endParams=new LinearLayout.LayoutParams(-2,-2);endParams.leftMargin=dp(7);controls.addView(button("结束对话","end"),endParams);
        // 方案 A：底栏只留「结束对话」与「打断/开始对话」两个按钮，其余收进设置抽屉。
        root.addView(controls);

        // 提示条浮在按钮行上方：切到豆包 / 切回小爱 / 切换超时都用它，位置固定、自动消失。
        FrameLayout frame=new FrameLayout(this);frame.addView(root,new FrameLayout.LayoutParams(-1,-1));
        avatarOverlay=buildAvatarOverlay();
        avatarOverlay.setVisibility(View.GONE);
        frame.addView(avatarOverlay,new FrameLayout.LayoutParams(-1,-1));
        // 方案 A：设置抽屉全屏覆盖，对话页保持不动。
        settingsOverlay=buildSettingsOverlay();
        settingsOverlay.setVisibility(View.GONE);
        frame.addView(settingsOverlay,new FrameLayout.LayoutParams(-1,-1));
        hint=text("",13,"#F2F5FB");hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(16),dp(9),dp(16),dp(9));hint.setBackground(card("#2C3E5C"));
        hint.setMaxWidth(dp(360));hint.setVisibility(View.GONE);hint.setAlpha(0f);
        FrameLayout.LayoutParams hintParams=new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        hintParams.bottomMargin=dp(56);
        frame.addView(hint,hintParams);
        setContentView(frame);StateReceiver.visible=this;render();
        if(StateReceiver.pendingOpenSettings) {
            StateReceiver.pendingOpenSettings=false;
            openSettings();
        }
    }
    @Override protected void onResume() {
        super.onResume();
        StateReceiver.visible=this;
        // 【2026-12-11 修复】先把「这次 resume 是不是我们自己发起的离开」记下来，再清标志。
        // 旧写法先 leaving=false 再判断 !leaving，条件恒为真 —— 语音说完「回到小爱」、
        // 页面被系统短暂 resume 时会立刻发 doubao 请求，把小爱模式又改回豆包。
        // 现在：leaving=true 的这次 resume 跳过自动抢麦（并消费掉标志），
        // 用户之后主动点磁贴进来时标志已是 false，仍然自动要回麦克风。
        boolean returningFromLeave=leaving && (System.currentTimeMillis()-leavingAt<1500L);
        leaving=false;
        render();
        if(StateReceiver.autoShowAvatar) {
            StateReceiver.autoShowAvatar=false;
            if(!new java.io.File(getFilesDir(),"no_avatar").isFile()
                    && !StateReceiver.state.equals("need_key"))showAvatarView();
        }
        // 从小爱模式点「豆包对话」磁贴进来时，服务还停在 PAUSE（麦克风让给小爱）。
        // 这一页就是豆包意图本身，直接要回麦克风，用户不用再去按音量双键。
        System.out.println("RESUME paused="+micPaused()+" passive="+micPassive()+" fromLeave="+returningFromLeave);
        if(!returningFromLeave&&(micPaused()||micPassive())) {requestSwitch("doubao");showHint("正在切换回豆包…");}
    }
    @Override protected void onPause() {
        if(face!=null)face.setPaused(true);
        super.onPause();
    }
    void render() {
        String state=StateReceiver.state,label="待机 · 本地唤醒";
        if(state.equals("need_key"))label="未配置 API Key · 请点设置扫码";
        else if(state.equals("connecting"))label="已唤醒 · 正在连接";
        else if(state.equals("listening"))label="正在听你说";
        else if(state.equals("thinking"))label="正在思考";
        else if(state.equals("speaking"))label="正在回答";
        else if(state.equals("interrupting"))label="正在打断 · 准备下一轮";
        else if(state.equals("switching"))label="已切回小爱 · 正在返回桌面";
        else if(state.equals("stopped"))label="服务已停止";
        else if(state.equals("error"))label="连接异常 · 请重新唤醒";
        boolean needKey=state.equals("need_key")||(directMode()&&!keyConfigured()&&state.equals("standby"));
        if(needKey&&state.equals("standby"))label="待配置 API Key · 请点设置扫码";
        setText(status,"●  "+label);
        status.setTextColor(Color.parseColor(needKey?"#D7B47B":"#83DDC7"));
        setText(primary,state.equals("standby")||state.equals("error")||state.equals("need_key")?"开始对话":"打断");
        // 同一会话内连续展示问答，不再拆成「上一轮 / 当前」，也不再出现「尚未收到回复」占位。
        previousBox.setVisibility(View.GONE);
        boolean changed=!renderedTurn.equals(StateReceiver.currentId);
        boolean atBottom=currentBox.getHeight()-scroll.getHeight()-scroll.getScrollY()<dp(60);
        String wakeLabel=WakeWords.byId(WakeWords.currentId(getFilesDir())).label;
        if(state.equals("need_key")) {
            user.setTextColor(Color.parseColor("#D5E1F3"));
            setText(user,"请先配置 API Key\n已打开设置页：手机扫码或电脑打开下方地址，填写你自己的火山引擎 API Key，保存后喊「"
                +wakeLabel+"」即可对话。");
        } else if(state.equals("standby")||state.equals("stopped")||state.equals("error")) {
            // 待机 / 结束对话 / 异常：常驻醒目唤醒提示，不再被上一轮文本挤掉。
            user.setTextColor(Color.parseColor("#83DDC7"));
            setText(user,"说声「"+wakeLabel+"」，开始聊天");
        } else {
            user.setTextColor(Color.parseColor("#D5E1F3"));
            StringBuilder sb=new StringBuilder(StateReceiver.transcript);
            if(!StateReceiver.user.isEmpty())sb.append("你：").append(StateReceiver.user).append("\n");
            if(!StateReceiver.assistant.isEmpty())sb.append("豆包：").append(StateReceiver.assistant);
            else if(state.equals("thinking"))sb.append("豆包：正在组织回答…");
            String content=sb.toString().trim();
            setText(user,content.isEmpty()
                ?((state.equals("standby")||state.equals("connecting"))?"说声「"+wakeLabel+"」，开始聊天":"正在听你说…")
                :content);
        }
        setText(footer,state.equals("stopped")?"服务已停止"
            :(state.equals("standby")||state.equals("error")?"点「开始对话」或直接喊「"+wakeLabel+"」":"同一会话连续对话 · 点「结束对话」退出"));
        renderedTurn=StateReceiver.currentId;
        if(changed||atBottom)scroll.post(()->scroll.fullScroll(View.FOCUS_DOWN));
        if(face!=null)face.setState(state);
        updateAvatarStatus();
    }
    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        // 别把「回桌面」的延迟收尾一起取消掉了：leaveToHome 的 postDelayed 也在这个 handler 上，
        // 但 onDestroy 只会在真的销毁时发生（此时收尾已经跑完或不再需要）。
        if(StateReceiver.visible==this)StateReceiver.visible=null;
        super.onDestroy();
    }
}
