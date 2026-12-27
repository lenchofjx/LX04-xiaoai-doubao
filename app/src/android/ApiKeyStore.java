import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/** Buyer-supplied Volcano Engine key, kept on the speaker only. Never logged. */
public final class ApiKeyStore {
    private static final SecureRandom RANDOM = new SecureRandom();

    private static File dir() {
        if (PcmPlayer.appContext == null) throw new IllegalStateException("App context unavailable");
        return PcmPlayer.appContext.getFilesDir();
    }

    public static File keyFile() { return new File(dir(), "api_key"); }
    public static File directFlag() { return new File(dir(), "direct_mode"); }
    /** 存在即表示「局域网中转模式」；不存在（默认）即「端侧直连模式」。 */
    public static File relayFlag() { return new File(dir(), "relay_mode"); }
    public static File tokenFile() { return new File(dir(), "config_token"); }
    public static File websearchFile() { return new File(dir(), "api_websearch"); }
    public static File voiceFile() { return new File(dir(), "voice_type"); }
    public static File musicFile() { return new File(dir(), "enable_music"); }
    /** 应用内对话音量百分比（0~100，默认 80），与系统音量无关。 */
    public static File dialogVolumeFile() { return new File(dir(), "api_dialog_volume"); }
    /** 播报增益相对基准百分比（−20~+60，步进 10，默认 0）：只调豆包回答，不改系统音量与提示音。 */
    public static File gainPercentFile() { return new File(dir(), "api_gain_percent"); }

    /** S2S 全双工主推音色（Vivi 2.0），也是出厂默认。 */
    public static final String DEFAULT_VOICE = "zh_female_vv_jupiter_bigtts";

    public static String read() {
        try {
            File file = keyFile();
            if (!file.isFile()) return "";
            byte[] bytes = new byte[(int) Math.min(4096, file.length())];
            FileInputStream in = new FileInputStream(file);
            int n = in.read(bytes);
            in.close();
            return new String(bytes, 0, Math.max(0, n), StandardCharsets.UTF_8).trim();
        } catch (Exception e) { return ""; }
    }

    public static boolean validFormat(String key) {
        if (key == null) return false;
        String trimmed = key.trim();
        return trimmed.length() >= 16 && trimmed.length() <= 512
                && !trimmed.isEmpty() && !trimmed.matches(".*\\s+.*");
    }

    public static void save(String key) throws Exception {
        String trimmed = key == null ? "" : key.trim();
        if (!validFormat(trimmed)) throw new IllegalArgumentException("Key 格式不正确");
        File file = keyFile();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(trimmed.getBytes(StandardCharsets.UTF_8));
        }
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }

    /** 只清 Key，不动运行模式：直连模式下清完仍留在直连，必须重新扫码配置才能对话。 */
    public static void clear() {
        keyFile().delete();
        directFlag().delete();   // 兼容旧标记；当前模式由 relay_mode 决定
        websearchFile().delete();
    }

    /** Rotate the LAN config token so any previously shown QR/link stops working. */
    public static String resetToken() {
        tokenFile().delete();
        return configToken();
    }

    /** 单 APK 双模式：默认端侧直连；files/relay_mode 存在时切到局域网中转。 */
    public static boolean directMode() { return !relayFlag().isFile(); }
    public static String modeName() { return directMode() ? "direct" : "relay"; }
    public static void setDirectMode(boolean enabled) throws Exception {
        File relay = relayFlag();
        File flag = directFlag();
        if (enabled) {
            relay.delete();
            if (!flag.isFile()) {
                try (FileOutputStream out = new FileOutputStream(flag)) { out.write('1'); }
            }
        } else {
            flag.delete();
            if (!relay.isFile()) {
                try (FileOutputStream out = new FileOutputStream(relay)) { out.write('1'); }
            }
        }
    }

    public static boolean websearchEnabled() { return websearchFile().isFile(); }
    public static void setWebsearch(boolean enabled) throws Exception {
        File flag = websearchFile();
        if (enabled) {
            if (!flag.isFile()) {
                try (FileOutputStream out = new FileOutputStream(flag)) { out.write('1'); }
            }
        } else flag.delete();
    }

    /** 音色 ID 合法性：允许官方精品音色、TTS 3.0 音色与复刻音色 ID，拒绝路径与空白。 */
    public static boolean validVoice(String voice) {
        return voice != null && voice.matches("[A-Za-z0-9_.-]{3,128}");
    }

    public static String voiceType() {
        try {
            File file = voiceFile();
            if (!file.isFile()) return DEFAULT_VOICE;
            byte[] bytes = new byte[256];
            FileInputStream in = new FileInputStream(file);
            int n = in.read(bytes);
            in.close();
            String value = new String(bytes, 0, Math.max(0, n), StandardCharsets.US_ASCII).trim();
            return validVoice(value) ? value : DEFAULT_VOICE;
        } catch (Exception e) { return DEFAULT_VOICE; }
    }

    public static void setVoiceType(String voice) throws Exception {
        String trimmed = voice == null ? "" : voice.trim();
        if (!validVoice(trimmed)) throw new IllegalArgumentException("音色 ID 格式不正确");
        try (FileOutputStream out = new FileOutputStream(voiceFile())) {
            out.write(trimmed.getBytes(StandardCharsets.US_ASCII));
        }
    }

    /** 唱歌能力开关：顶层 extension.dialog.extra.enable_music 透传给 Seeduplex 全双工会话。 */
    public static boolean musicEnabled() { return musicFile().isFile(); }
    public static void setMusic(boolean enabled) throws Exception {
        File flag = musicFile();
        if (enabled) {
            if (!flag.isFile()) {
                try (FileOutputStream out = new FileOutputStream(flag)) { out.write('1'); }
            }
        } else flag.delete();
    }

    /** 应用内对话音量 0~100（默认 80）。100% = 原基准响度，0% = 静音；不影响系统音量。 */
    public static int dialogVolume() {
        try {
            File file = dialogVolumeFile();
            if (!file.isFile()) return 80;
            byte[] bytes = new byte[16];
            FileInputStream in = new FileInputStream(file);
            int n = in.read(bytes);
            in.close();
            int value = Integer.parseInt(new String(bytes, 0, Math.max(0, n), StandardCharsets.US_ASCII).trim());
            return Math.max(0, Math.min(100, value));
        } catch (Exception e) { return 100; }
    }

    public static void setDialogVolume(int value) throws Exception {
        if (value < 0 || value > 100) throw new IllegalArgumentException("对话音量需在 0~100 之间");
        try (FileOutputStream out = new FileOutputStream(dialogVolumeFile())) {
            out.write(Integer.toString(value).getBytes(StandardCharsets.US_ASCII));
        }
    }

    /** 云端 audio.output.loudness 范围 [-50,100]，0=默认；与端侧数字增益叠加使用。 */
    public static int dialogLoudness() {
        return (int) Math.round(-50.0 * (100 - dialogVolume()) / 100.0);
    }

    /** 播报增益档位：−20~+60，10% 一档，默认 0（基准）。 */
    public static int gainPercent() {
        try {
            File file = gainPercentFile();
            if (!file.isFile()) return 0;
            byte[] bytes = new byte[16];
            FileInputStream in = new FileInputStream(file);
            int n = in.read(bytes);
            in.close();
            int value = Integer.parseInt(new String(bytes, 0, Math.max(0, n), StandardCharsets.US_ASCII).trim());
            value = Math.max(-20, Math.min(60, value));
            return (int) Math.round(value / 10.0) * 10;
        } catch (Exception e) { return 0; }
    }

    public static void setGainPercent(int value) throws Exception {
        if (value < -20 || value > 60 || value % 10 != 0)
            throw new IllegalArgumentException("播报增益需为 −20~+60 且 10 的倍数");
        try (FileOutputStream out = new FileOutputStream(gainPercentFile())) {
            out.write(Integer.toString(value).getBytes(StandardCharsets.US_ASCII));
        }
    }

    /** 播报增益系数：0% → 1.0，+20% → 1.2，−20% → 0.8。 */
    public static double gainFactor() { return 1.0 + gainPercent() / 100.0; }

    public static String mask(String key) {
        if (key == null || key.isEmpty()) return "未配置";
        if (key.length() <= 8) return "****";
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }

    public static String configToken() {
        File file = tokenFile();
        if (file.isFile()) {
            try {
                byte[] bytes = new byte[64];
                FileInputStream in = new FileInputStream(file);
                int n = in.read(bytes);
                in.close();
                String value = new String(bytes, 0, Math.max(0, n), StandardCharsets.US_ASCII).trim();
                if (value.length() >= 16) return value;
            } catch (Exception ignored) {}
        }
        byte[] raw = new byte[12];
        RANDOM.nextBytes(raw);
        String value = android.util.Base64.encodeToString(raw,
                android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(value.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception ignored) {}
        return value;
    }
}
