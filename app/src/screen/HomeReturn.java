package local.lx04.doubao.screen;

import android.content.Context;
import android.content.Intent;

/** 两个不同的「离开这一页」目的地，别混用：
 *  - go()      回系统桌面（按 HOME 的落点，本机是 com.xiaomi.micolauncher 的应用宫格），
 *              用于「回到小爱」——切换模式后去的地方。
 *  - goKids()  回儿童桌面（com.gkid.gkidshow），用于「返回」——只是关掉这一页，
 *              模式不变、麦克风还在豆包手里，所以在儿童桌面上照样能喊「豆包」。
 */
final class HomeReturn {
    private HomeReturn() {}

    static final String KIDS_PKG="com.gkid.gkidshow";
    static final String KIDS_ACT="org.cosinus.launchertv.Launcher";

    /** 回系统桌面。返回是否成功，调用方可据此兜底。 */
    static boolean go(Context context) {
        try {
            Intent home=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            context.startActivity(home);
            System.out.println("HOME_RETURN home");
            return true;
        } catch(Throwable ignored) {}
        // 兜底：解析不到默认桌面时直接点名系统桌面。
        try {
            Intent intent=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            intent.setClassName("com.xiaomi.micolauncher","com.xiaomi.micolauncher.Launcher");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            System.out.println("HOME_RETURN mico");
            return true;
        } catch(Throwable ignored) {}
        return false;
    }

    /** 回儿童桌面。实测 gkidshow 到前台不会 force-stop 豆包（pid 不变），所以可以放心跳。 */
    static boolean goKids(Context context) {
        try {
            Intent intent=new Intent();
            intent.setClassName(KIDS_PKG,KIDS_ACT);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            context.startActivity(intent);
            System.out.println("HOME_RETURN kids");
            return true;
        } catch(Throwable ignored) {}
        try {
            Intent launch=context.getPackageManager().getLaunchIntentForPackage(KIDS_PKG);
            if(launch==null)return false;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            context.startActivity(launch);
            System.out.println("HOME_RETURN kids-launch");
            return true;
        } catch(Throwable ignored) {}
        return false;
    }
}
