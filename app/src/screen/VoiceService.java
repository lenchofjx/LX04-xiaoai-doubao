package local.lx04.doubao.screen;

import android.app.Service;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

/** Foreground, boot-started local wake recognizer. Cloud connection starts on wake. */
public final class VoiceService extends Service {
    /** 让出麦克风（进程与唤醒模型都保留），给固件唤醒 mivpm 用（过渡期/回退） */
    public static final String ACTION_PAUSE="local.lx04.doubao.screen.action.PAUSE";
    /** 小爱模式被动常驻监听：与小爱 DSP 并行，只听主词补「小爱→豆包」 */
    public static final String ACTION_PASSIVE="local.lx04.doubao.screen.action.PASSIVE";
    /** 重新占用麦克风，模型已在内存，只重建 AudioRecord */
    public static final String ACTION_RESUME="local.lx04.doubao.screen.action.RESUME";
    /** 【2026-12-11】界面切换唤醒词：重写词表并请求引擎重建 */
    public static final String ACTION_SET_WAKE_WORD="local.lx04.doubao.screen.action.SET_WAKE_WORD";
    /** 【2026-12-12】界面「测试唤醒词」：跑一个 4 秒只判不唤醒的窗口 */
    public static final String ACTION_TEST_WAKE="local.lx04.doubao.screen.action.TEST_WAKE";
    /** 一个进程只允许一个工作线程。
     *  【2026-12-15】开机后实测出现 4 个同名线程，3 个空转，合计吃掉 ~280% CPU
     *  （4 核里近 3 核），把小爱唤醒挤到卡顿。原因：onCreate 在进程存活期间被调了
     *  多次（服务被系统销毁重建，但旧实例的线程还卡在采集循环里没退出），每次都
     *  新起一个。这里用静态开关兜底，保证进程内至多一个 worker。 */
    private static final java.util.concurrent.atomic.AtomicBoolean WORKER_RUNNING=
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile boolean running;
    private PowerManager.WakeLock wakeLock;
    private static void setPaused(boolean value) {
        try {Class.forName("SessionControl").getField("paused").setBoolean(null,value);}catch(Exception ignored){}
    }
    private static void setPassive(boolean value) {
        try {Class.forName("SessionControl").getField("passive").setBoolean(null,value);}catch(Exception ignored){}
    }
    @Override public void onCreate() {
        super.onCreate();running=true;
        // 进程被系统回收后重建（START_STICKY）时，静态标志会丢。落盘记住，
        // 否则「小爱模式」下被重建的豆包会切回豆包模式抢麦或丢失语音入口。
        setPaused(new File(getFilesDir(),"paused").isFile());
        setPassive(new File(getFilesDir(),"passive").isFile());
        NotificationManager manager=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
        manager.createNotificationChannel(new NotificationChannel("voice","豆包本地唤醒",NotificationManager.IMPORTANCE_LOW));
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,ConversationActivity.class),PendingIntent.FLAG_UPDATE_CURRENT);
        startForeground(100,new Notification.Builder(this,"voice").setContentTitle("豆包已就绪")
            .setContentText("本地等待唤醒 · "+WakeWords.byId(WakeWords.currentId(getFilesDir())).label+"（可说「回到小爱」切换）").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open).setOngoing(true).build());
        wakeLock=((PowerManager)getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"doubao:local-wake");
        wakeLock.acquire();
        if(!WORKER_RUNNING.compareAndSet(false,true)) {
            Log.w("DoubaoService","WORKER_ALREADY_RUNNING skip spawn");
        } else new Thread(()->{
            try {
            while(running) {
                try {
                    File model=new File(getFilesDir(),"model");model.mkdirs();
                    for(String name:getAssets().list("model")) {
                        File target=new File(model,name);
                        if(target.exists())continue;
                        File temporary=new File(model,name+".tmp");
                        try(InputStream in=getAssets().open("model/"+name);FileOutputStream out=new FileOutputStream(temporary)) {
                            byte[] buffer=new byte[16384];int n;
                            while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
                        }
                        if(!temporary.renameTo(target))throw new IllegalStateException("Model extraction failed");
                    }
                    // 【2026-12-11 唤醒词可配置】把用户选的唤醒词写进主词表。
                    // assets 里的 wake.txt 是默认值（豆包），上面那轮拷贝只在文件
                    // 不存在时才写，所以第一次启动后用户的选择就在这里被保住。
                    // apply() 每次都重写，保证 assets 更新后词表也跟着更新。
                    String wakeId=WakeWords.currentId(getFilesDir());
                    WakeWords.apply(getFilesDir(),wakeId);
                    try {Class.forName("SessionControl").getField("wakeWordId").set(null,wakeId);}catch(Exception ignored){}
                    File config=new File(getFilesDir(),"service-config.json");
                    if(!config.isFile()) {
                        // 首次系统应用安装（刚刷完原厂包）时配置文件还不存在，自动生成默认直连配置：
                        // 8080 配置页即可打开并由买家填写自己的火山引擎 API Key，无需电脑预置文件。
                        byte[] nonce=new byte[16];new java.security.SecureRandom().nextBytes(nonce);
                        StringBuilder hex=new StringBuilder();
                        for(byte b:nonce)hex.append(String.format("%02x",b&0xff));
                        String defaults="{\"host\":\"127.0.0.1\",\"port\":18878,\"token\":\""
                            +hex+"\",\"seconds\":0,\"voice_interrupt\":false}";
                        try(FileOutputStream out=new FileOutputStream(config)) {
                            out.write(defaults.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                        Log.i("DoubaoService","generated default service-config.json");
                    }
                    // 第二个 KWS 用独立目录：主词 wake.txt 一个字节都不动，切换词不会抢 beam。
                    File switchModel=prepareSwitchModel(model);
                    File reqInt=new File(getFilesDir(),"doubao_switch.req");
                    File reqExtDir=getExternalFilesDir(null);
                    if(reqExtDir!=null)reqExtDir.mkdirs();
                    File reqExt=reqExtDir==null?null:new File(reqExtDir,"doubao_switch.req");
                    Class.forName("PcmPlayer").getMethod("initialize",android.content.Context.class).invoke(null,this);
                    Class.forName("ConfigServer").getMethod("start").invoke(null);
                    Class.forName("WakeEndpoint").getMethod("runForever",String.class,String.class,String.class,String.class,String.class)
                        .invoke(null,model.getAbsolutePath(),config.getAbsolutePath(),switchModel.getAbsolutePath(),
                                reqExt==null?"":reqExt.getAbsolutePath(),reqInt.getAbsolutePath());
                } catch(Throwable e) {Log.e("DoubaoService","WORKER_RETRY "+e.getClass().getSimpleName()+": "+e.getMessage());}
                if(running)try {Thread.sleep(5000);}catch(InterruptedException ignored){}
            }
            } finally {WORKER_RUNNING.set(false);}
        },"doubao-local-wake").start();
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        if(intent!=null) {
            String action=intent.getAction();
            if(ACTION_PAUSE.equals(action)) {
                setPaused(true);setPassive(false);rememberPaused(true);rememberPassive(false);
                broadcastMode("xiaoai");Log.i("DoubaoService","PAUSE mic released");
            }
            else if(ACTION_PASSIVE.equals(action)) {
                // 小爱模式：放掉暂停，进入只听主词的被动常驻监听，与小爱 DSP 并行。
                setPaused(false);rememberPaused(false);
                setPassive(true);rememberPassive(true);
                broadcastMode("xiaoai");
                Log.i("DoubaoService","PASSIVE listen only (小爱->豆包语音入口就绪)");
            }
            else if(ACTION_RESUME.equals(action)) {
                setPaused(false);rememberPaused(false);setPassive(false);rememberPassive(false);
                // 切回豆包后立刻清掉「回到小爱」的 5 秒抑制窗口，
                // 否则切回来后的第一句「豆包」会被当成切换尾音吞掉。
                try {Class.forName("WakeEndpoint").getMethod("clearSwitchCooldown").invoke(null);}catch(Exception ignored){}
                broadcastMode("doubao");
                Log.i("DoubaoService","RESUME mic acquired");
            }
            else if(ACTION_TEST_WAKE.equals(action)) {
                // 【2026-12-12】测试唤醒词：只置标志，真正的采集在待机循环里做，
                // 这样用的是同一条音源、同一套前端、同一个引擎，测出来才等价于真机。
                try {Class.forName("SessionControl").getField("testRequested").setBoolean(null,true);}
                catch(Exception ignored){}
                Log.i("DoubaoService","TEST_WAKE requested");
            }
            else if(ACTION_SET_WAKE_WORD.equals(action)) {
                // 【2026-12-11 唤醒词可配置】界面改了唤醒词：重写词表 + 请求引擎重建。
                // 引擎重建要 ~5 秒，且必须等麦克风让出（paused）时才做，
                // 否则重建窗口里新引擎没就绪，用户喊词会漏。
                String id=intent.getStringExtra("wake_word_id");
                if(id!=null&&!id.isEmpty()) {
                    boolean ok=WakeWords.apply(getFilesDir(),id);
                    if(ok) {
                        try {Class.forName("SessionControl").getField("wakeWordId").set(null,id);}catch(Exception ignored){}
                        try {Class.forName("SessionControl").getField("reloadRequested").setBoolean(null,true);}catch(Exception ignored){}
                        Log.i("DoubaoService","WAKE_WORD_SET "+id);
                    } else {
                        Log.e("DoubaoService","WAKE_WORD_FAILED "+id);
                    }
                }
            }
        }
        return START_STICKY;
    }
    /** 通知界面「模式真的切完了」：APP 按钮 / 语音词 / 音量双键三条入口共用这一条信号。
     *  UiBridge 在默认包里，不能直接 import，走反射（与 SessionControl 同一种写法）。 */
    private static void broadcastMode(String mode) {
        try {Class.forName("UiBridge").getMethod("mode",String.class).invoke(null,mode);}
        catch(Throwable e) {System.out.println("MODE_BROADCAST_FAILED "+e.getClass().getSimpleName());}
    }
    private void rememberPaused(boolean value) {
        File marker=new File(getFilesDir(),"paused");
        try {if(value)marker.createNewFile();else marker.delete();}catch(Exception ignored){}
    }
    private void rememberPassive(boolean value) {
        File marker=new File(getFilesDir(),"passive");
        try {if(value)marker.createNewFile();else marker.delete();}catch(Exception ignored){}
    }

    /**
     * 语音切换「判别器」目录：只挂「回到小爱」一条词。
     * 主 spotter 的 wake.txt 同时挂主词与切换词（音素完全不同，离线
     * run/kws_dual_keyword_test.py 实测主词 11/13 召回、1 误报完全不变，切换词 7/7）；
     * 命中后由本判别器回看最近 2.5s 音频判定是哪一条，决定进对话还是切换。
     * 判别器不参与流式 feed（两个 spotter 并行流式会把 worst_feed_ms 从 150ms 推到
     * 600ms 并丢 20~35% 音频帧），所以待机 CPU 与单引擎一致。
     * 模型文件用硬链接而不是复制，避免 16MB 再占一份 /data 空间。
     */
    private File prepareSwitchModel(File model) {
        File dir=new File(getFilesDir(),"model_switch");
        dir.mkdirs();
        // 【2026-12-09 增强】run/kws_discriminator_test.py：规范 7 种「回到小爱」说法 7/7，
        // 加两条常见说法变体后总召回 7/10 -> 9/10，误报仍 0/16；「豆包」「豆包豆包」
        // 「小爱同学」零串扰，主词也不触发本引擎。同一 token 序列用不同别名挂两档阈值
        // 是官方合法语法，松档专门救回连读/吞音。历史窗口 2.5s 不能再加长：
        // 开头带上一轮 TTS 尾音会让回放掉 1/7，改由 WakeEndpoint 做「跳过前 0.5s」的第二遍。
        // 允许用外部私有目录的 doubao_switch_wake.txt 覆盖，以后调词零重编。
        byte[] keywords=(
            "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"
            +"h uí d ào x iǎo ài :3.0 #0.04 @回到小爱松\n"
            +"h uí x iǎo ài :2.5 #0.20 @回小爱\n"
            +"q iē d ào x iǎo ài :2.5 #0.20 @切到小爱\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        File ext=getExternalFilesDir(null);
        File override=ext==null?null:new File(ext,"doubao_switch_wake.txt");
        if(override!=null&&override.isFile()) {
            try {byte[] b=readAll(override);if(b.length>0)keywords=b;}catch(Exception ignored){}
        }
        try(FileOutputStream out=new FileOutputStream(new File(dir,"wake.txt"))) {
            out.write(keywords);
        }catch(Exception ignored){}
        File[] files=model.listFiles();
        if(files!=null)for(File f:files) {
            if(!f.isFile()||f.getName().equals("wake.txt")||f.getName().equals("wake_switch.txt")||f.getName().endsWith(".tmp"))continue;
            File dst=new File(dir,f.getName());
            if(dst.exists())dst.delete();   // 每次重建，防止模型升级后硬链接指向旧 inode
            try {android.system.Os.link(f.getAbsolutePath(),dst.getAbsolutePath());}
            catch(Throwable e) {copyFile(f,dst);}
        }
        return dir;
    }
    private static void copyFile(File src,File dst) {
        try(InputStream in=new FileInputStream(src);FileOutputStream out=new FileOutputStream(dst)) {
            byte[] buffer=new byte[16384];int n;
            while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
        }catch(Exception ignored){}
    }
    private static byte[] readAll(File f) throws Exception {
        byte[] b=new byte[(int)f.length()];
        try(InputStream in=new FileInputStream(f)) {
            int n=0,r;while(n<b.length&&(r=in.read(b,n,b.length-n))>0)n+=r;
        }
        return b;
    }
    @Override public IBinder onBind(Intent intent) {return null;}
    @Override public void onDestroy() {
        running=false;
        try {Class.forName("SessionControl").getField("enabled").setBoolean(null,false);}catch(Exception ignored){}
        if(wakeLock!=null && wakeLock.isHeld())wakeLock.release();
        super.onDestroy();
    }
}
