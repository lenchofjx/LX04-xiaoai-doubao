import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/** Manual OTA helpers: verify an APK uploaded on the LAN configuration page,
 *  then hand it to the root /vendor daemon via doubao_ota.req.
 *  No background polling: upgrades only happen when the owner explicitly uploads one. */
public final class OtaClient {
    private static final long MAX_APK_BYTES = 64L * 1024 * 1024;

    public static File requestFile() {
        File dir = PcmPlayer.appContext.getExternalFilesDir(null);
        return dir == null ? null : new File(dir, "doubao_ota.req");
    }
    public static File stagedApk() {
        File dir = PcmPlayer.appContext.getExternalFilesDir(null);
        return dir == null ? null : new File(dir, "ota.apk");
    }
    public static boolean pending() {
        File req = requestFile();
        if (req == null || !req.isFile()) return false;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new FileInputStream(req), StandardCharsets.UTF_8))) {
            String line = r.readLine();
            // 守护进程安装后把请求文件覆盖成 "consumed"，不算待安装。
            return line != null && line.startsWith("/sdcard/");
        } catch (Exception ignored) { return false; }
    }

    /** assets/ota_version.txt = name|code|min_code (min_code optional). */
    public static String versionText() {
        try {
            InputStream in = PcmPlayer.appContext.getAssets().open("ota_version.txt");
            byte[] bytes = new byte[256];
            int n = in.read(bytes);
            in.close();
            return new String(bytes, 0, Math.max(0, n), StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) { return "0.0.0|0|0"; }
    }

    public static String version() {
        return versionText().split("\\|")[0].trim();
    }

    public static int code() {
        String[] parts = versionText().split("\\|");
        try { return parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0; }
        catch (Exception ignored) { return 0; }
    }

    public static int minCode() {
        String[] parts = versionText().split("\\|");
        try { return parts.length > 2 ? Integer.parseInt(parts[2].trim()) : 0; }
        catch (Exception ignored) { return 0; }
    }

    /** Read version metadata from a candidate APK; rejects arbitrary files. */
    public static JSONObject inspect(File apk) throws Exception {
        if (!apk.isFile() || apk.length() < 1024 || apk.length() > MAX_APK_BYTES)
            throw new IllegalStateException("升级包大小异常");
        String raw;
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry("assets/ota_version.txt");
            if (entry == null) throw new IllegalStateException("不是本项目的升级包（缺少版本信息）");
            try (InputStream in = zip.getInputStream(entry)) {
                byte[] buf = new byte[256];
                int n = in.read(buf);
                raw = new String(buf, 0, Math.max(0, n), StandardCharsets.UTF_8).trim();
            }
        }
        String[] parts = raw.split("\\|");
        int code = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
        int minCode = parts.length > 2 ? Integer.parseInt(parts[2].trim()) : 0;
        if (code <= 0) throw new IllegalStateException("升级包版本无效");
        return new JSONObject().put("version", parts[0].trim()).put("code", code).put("min_code", minCode);
    }

    /** Signature + anti-downgrade checks before staging the APK for the root daemon. */
    public static JSONObject verify(File apk) throws Exception {
        JSONObject info = inspect(apk);
        if (!signedByUs(apk)) throw new IllegalStateException("签名与当前程序不一致，拒绝安装");
        int localCode = code();
        if (localCode > 0 && info.getInt("code") < localCode)
            throw new IllegalStateException("版本低于当前版本（" + version() + "），拒绝降级");
        if (minCode() > 0 && localCode < minCode())
            throw new IllegalStateException("当前版本过旧，无法直接升级");
        return info;
    }

    /** Stage the verified APK and write the install request consumed by doubao_toggle.sh. */
    public static String requestInstall(File apk, JSONObject info) throws Exception {
        File dir = PcmPlayer.appContext.getExternalFilesDir(null);
        if (dir == null) throw new IllegalStateException("外部存储不可用");
        File target = new File(dir, "ota.apk");
        File temp = new File(dir, "ota.apk.part");
        if (!apk.renameTo(target)) {
            target.delete();
            if (!apk.renameTo(target)) throw new IllegalStateException("升级包暂存失败");
        }
        temp.delete();
        String path = target.getAbsolutePath();
        // Daemon whitelist uses /sdcard/...; getExternalFilesDir returns /storage/emulated/0/...
        if (path.startsWith("/storage/emulated/0/"))
            path = "/sdcard/" + path.substring("/storage/emulated/0/".length());
        File req = new File(dir, "doubao_ota.req");
        try (FileOutputStream out = new FileOutputStream(req)) {
            out.write((path + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return "已校验升级包 " + info.optString("version") + "（" + info.optInt("code")
                + "），正在静默安装，约 30 秒内自动重启服务";
    }

    private static boolean signedByUs(File apk) {
        try {
            PackageManager pm = PcmPlayer.appContext.getPackageManager();
            PackageInfo current = pm.getPackageInfo(PcmPlayer.appContext.getPackageName(), PackageManager.GET_SIGNATURES);
            PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            if (candidate == null || current.signatures == null || candidate.signatures == null) return false;
            if (current.signatures.length != candidate.signatures.length) return false;
            for (int i = 0; i < current.signatures.length; i++) {
                Signature a = current.signatures[i];
                Signature b = candidate.signatures[i];
                if (!java.util.Arrays.equals(a.toByteArray(), b.toByteArray())) return false;
            }
            return true;
        } catch (Exception ignored) { return false; }
    }

    public static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    /** Diagnostic entry point for adb shell / config page. */
    public static String checkNow() {
        return "manual OTA only: upload APK on http://<speaker-ip>:8080/ (local=" + version() + ")";
    }
}
