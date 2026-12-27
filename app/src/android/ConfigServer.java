import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** LAN-only configuration page for the buyer's own API key, runtime mode and manual OTA.
 *  Fixed URL http://<device-ip>:8080/update; the page embeds the current token for /api/*.
 *  Never checks for updates automatically. */
public final class ConfigServer {
    private static final int PORT = 8080;
    private static final String PAGE_PATH = "/update";
    private static final long MAX_UPLOAD_BYTES = 64L * 1024 * 1024;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    /** Always resolve this device's own LAN IP; never hardcode a unit's address. */
    public static String lanAddress() {
        try {
            WifiManager wifi = (WifiManager) PcmPlayer.appContext.getSystemService(android.content.Context.WIFI_SERVICE);
            int ip = wifi.getConnectionInfo().getIpAddress();
            if (ip != 0) return String.format("%d.%d.%d.%d", ip & 0xff, (ip >>> 8) & 0xff,
                    (ip >>> 16) & 0xff, (ip >>> 24) & 0xff);
        } catch (Exception ignored) {}
        // 部分 Android 8.1 ROM 的 WifiManager 返回 0，回退直接读网卡（优先 wlan0）。
        try {
            java.util.Enumeration<java.net.NetworkInterface> nics =
                    java.net.NetworkInterface.getNetworkInterfaces();
            java.net.InetAddress fallback = null;
            while (nics.hasMoreElements()) {
                java.net.NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof java.net.Inet4Address) || addr.isLoopbackAddress()) continue;
                    if ("wlan0".equals(nic.getName())) return addr.getHostAddress();
                    if (fallback == null) fallback = addr;
                }
            }
            if (fallback != null) return fallback.getHostAddress();
        } catch (Exception ignored) {}
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", "dhcp.wlan0.ipaddress"});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.US_ASCII));
            String line = r.readLine();
            r.close();
            p.waitFor();
            if (line != null && line.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") && !line.startsWith("0.")) return line;
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }

    /** Fixed, shareable URL; no random token in the QR or the address shown on screen. */
    public static String configUrl() {
        return "http://" + lanAddress() + ":" + PORT + PAGE_PATH;
    }

    public static void start() {
        if (!RUNNING.compareAndSet(false, true)) return;
        // 开机/重置后立刻落盘配置 token，保证发货重置脚本能读到最新访问令牌。
        ApiKeyStore.configToken();
        Thread thread = new Thread(new Runnable() {
            public void run() {
                ServerSocket server = null;
                try {
                    server = new ServerSocket();
                    server.setReuseAddress(true);
                    server.bind(new InetSocketAddress(PORT), 16);
                    while (RUNNING.get()) {
                        final Socket client = server.accept();
                        Thread worker = new Thread(new Runnable() {
                            public void run() { handle(client); }
                        }, "doubao-cfg-http");
                        worker.setDaemon(true);
                        worker.start();
                    }
                } catch (Exception e) {
                    System.out.println("CONFIG_SERVER_FAILED " + e.getClass().getSimpleName());
                } finally {
                    RUNNING.set(false);
                    try { if (server != null) server.close(); } catch (Exception ignored) {}
                }
            }
        }, "doubao-cfg-listen");
        thread.setDaemon(true);
        thread.start();
    }

    private static void handle(Socket socket) {
        try {
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                head.write(b);
                if (head.size() > 16384) return;
                byte[] bytes = head.toByteArray();
                int n = bytes.length;
                if (n >= 4 && bytes[n - 4] == '\r' && bytes[n - 3] == '\n'
                        && bytes[n - 2] == '\r' && bytes[n - 1] == '\n') break;
            }
            String header = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
            String[] lines = header.split("\r\n");
            if (lines.length == 0) return;
            String[] first = lines[0].split(" ");
            if (first.length < 2) return;
            String method = first[0];
            String target = first[1];
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            Map<String, String> query = parseQuery(q < 0 ? "" : target.substring(q + 1));
            // 固定页面与二维码免 token 打开；页面内嵌当前 token 供 /api/* 调用。
            // 发货重置会轮换 token，旧页面中的 API 调用随之失效。
            boolean publicPage = "GET".equals(method)
                    && (PAGE_PATH.equals(path) || "/".equals(path)
                        || "/index.html".equals(path) || "/qrcode.png".equals(path));
            if (!publicPage && !ApiKeyStore.configToken().equals(query.get("t"))) {
                respond(socket, 403, "text/plain; charset=utf-8",
                        "请从音箱屏幕扫码或复制完整配置地址".getBytes(StandardCharsets.UTF_8));
                return;
            }
            byte[] result;
            String type = "application/json; charset=utf-8";
            // APK 上传是原始二进制流（fetch body: File），不能先按表单读进内存。
            if ("POST".equals(method) && "/api/ota".equals(path)) {
                int len = -1;
                try { len = Integer.parseInt(headerValue(lines, "Content-Length").trim()); } catch (Exception ignored) {}
                result = uploadApk(socket, in, len).toString().getBytes(StandardCharsets.UTF_8);
                respond(socket, 200, type, result);
                return;
            }
            String body = "";
            if ("POST".equals(method)) {
                String length = headerValue(lines, "Content-Length");
                int len = 0;
                try { len = Integer.parseInt(length.trim()); } catch (Exception ignored) {}
                if (len > 0 && len <= 8192) {
                    byte[] buf = new byte[len];
                    int got = 0;
                    while (got < len) {
                        int n = in.read(buf, got, len - got);
                        if (n < 0) break;
                        got += n;
                    }
                    body = new String(buf, 0, got, StandardCharsets.UTF_8);
                }
            }
            if ("GET".equals(method) && "/qrcode.png".equals(path)) {
                result = qrPng(configUrl());
                type = "image/png";
            } else if ("GET".equals(method) && "/api/status".equals(path)) {
                result = statusJson().toString().getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && "/api/key".equals(path)) {
                result = saveKey(body).toString().getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && "/api/test".equals(path)) {
                result = testKey(body).toString().getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && "/api/clear".equals(path)) {
                result = clearKey(body).toString().getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && "/api/mode".equals(path)) {
                result = setMode(body).toString().getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && "/api/voice".equals(path)) {
                result = setVoice(body).toString().getBytes(StandardCharsets.UTF_8);
            } else if ("GET".equals(method) && (PAGE_PATH.equals(path) || "/".equals(path)
                    || "/index.html".equals(path))) {
                result = page().getBytes(StandardCharsets.UTF_8);
                type = "text/html; charset=utf-8";
            } else {
                respond(socket, 404, "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            respond(socket, 200, type, result);
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private static void respond(Socket socket, int code, String type, byte[] body) throws Exception {
        String head = "HTTP/1.1 " + code + " OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
        socket.close();
    }

    private static String headerValue(String[] lines, String name) {
        for (String line : lines) {
            if (line.toLowerCase(java.util.Locale.ROOT).startsWith(name.toLowerCase(java.util.Locale.ROOT) + ":")) {
                return line.substring(line.indexOf(':') + 1);
            }
        }
        return "";
    }

    private static Map<String, String> parseQuery(String query) throws Exception {
        Map<String, String> map = new HashMap<String, String>();
        if (query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) map.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                    URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
        }
        return map;
    }

    private static JSONObject statusJson() throws Exception {
        String key = ApiKeyStore.read();
        return new JSONObject()
                .put("configured", ApiKeyStore.validFormat(key))
                .put("key_masked", ApiKeyStore.mask(key))
                .put("mode", ApiKeyStore.modeName())
                .put("direct_mode", ApiKeyStore.directMode())
                .put("websearch", ApiKeyStore.websearchEnabled())
                .put("voice", ApiKeyStore.voiceType())
                .put("enable_music", ApiKeyStore.musicEnabled())
                .put("dialog_volume", ApiKeyStore.dialogVolume())
                .put("gain_percent", ApiKeyStore.gainPercent())
                .put("ota_version", OtaClient.version())
                .put("ota_code", OtaClient.code())
                .put("ota_pending", OtaClient.pending())
                .put("url", configUrl());
    }

    private static JSONObject saveKey(String body) {
        try {
            Map<String, String> form = parseQuery(body);
            String key = form.containsKey("key") ? form.get("key") : new JSONObject(body).optString("key", "");
            if (!ApiKeyStore.validFormat(key)) return error("密钥格式不正确，请检查是否复制完整");
            String check = verify(key);
            if (!"ok".equals(check)) return error(check);
            ApiKeyStore.save(key);
            ApiKeyStore.setDirectMode(true);
            return statusJson().put("ok", true).put("message", "已保存并验证通过，当前为端侧直连，喊「豆包豆包」即可对话");
        } catch (Exception e) {
            return error("保存失败：" + e.getClass().getSimpleName());
        }
    }

    private static JSONObject testKey(String body) {
        try {
            Map<String, String> form = parseQuery(body);
            String key = form.containsKey("key") ? form.get("key") : ApiKeyStore.read();
            if (!ApiKeyStore.validFormat(key)) return error("尚未配置密钥");
            String check = verify(key);
            return "ok".equals(check) ? new JSONObject().put("ok", true).put("message", "密钥可用，已连通豆包实时语音")
                    : error(check);
        } catch (Exception e) {
            return error("测试失败：" + e.getClass().getSimpleName());
        }
    }

    private static JSONObject clearKey(String body) {
        try {
            Map<String, String> form = parseQuery(body);
            boolean keepToken = "1".equals(form.get("keep_token"));
            if (SessionControl.active) SessionControl.request("end");
            ApiKeyStore.clear();
            String token = keepToken ? ApiKeyStore.configToken() : ApiKeyStore.resetToken();
            String message = ApiKeyStore.directMode()
                    ? "密钥已清除，当前仍为端侧直连模式，请重新扫码配置 API Key 后才能对话；配置访问令牌已重置"
                    : "密钥已清除，当前为局域网中转模式；配置访问令牌已重置";
            return statusJson().put("ok", true).put("token", token).put("message", message);
        } catch (Exception e) {
            return error("清除失败：" + e.getClass().getSimpleName());
        }
    }

    /** 设置音色与唱歌开关；下次会话生效，凭证与运行模式不变。 */
    private static JSONObject setVoice(String body) {
        try {
            Map<String, String> form = parseQuery(body);
            String voice = form.containsKey("voice") ? form.get("voice") : new JSONObject(body).optString("voice", "");
            String musicRaw = form.containsKey("music") ? form.get("music") : new JSONObject(body).optString("music", "");
            String webRaw = form.containsKey("websearch") ? form.get("websearch") : new JSONObject(body).optString("websearch", "");
            String volumeRaw = form.containsKey("volume") ? form.get("volume") : new JSONObject(body).optString("volume", "");
            String gainRaw = form.containsKey("gain_percent") ? form.get("gain_percent") : new JSONObject(body).optString("gain_percent", "");
            if (!voice.isEmpty() && !ApiKeyStore.validVoice(voice)) return error("音色 ID 格式不正确");
            boolean music = "1".equals(musicRaw) || "true".equalsIgnoreCase(musicRaw);
            boolean web = "1".equals(webRaw) || "true".equalsIgnoreCase(webRaw);
            if (SessionControl.active) SessionControl.request("end");
            if (!voice.isEmpty()) ApiKeyStore.setVoiceType(voice);
            if (!musicRaw.isEmpty()) ApiKeyStore.setMusic(music);
            if (!webRaw.isEmpty()) ApiKeyStore.setWebsearch(web);
            if (!volumeRaw.isEmpty()) ApiKeyStore.setDialogVolume(Integer.parseInt(volumeRaw));
            if (!gainRaw.isEmpty()) ApiKeyStore.setGainPercent(Integer.parseInt(gainRaw));
            return statusJson().put("ok", true).put("message", "已保存音色与能力设置，下次对话生效");
        } catch (Exception e) {
            return error("保存音色失败：" + e.getClass().getSimpleName());
        }
    }

    /** 人工切换运行模式：direct = 端侧直连（BYOK），relay = 局域网中转。 */
    private static JSONObject setMode(String body) {
        try {
            Map<String, String> form = parseQuery(body);
            String mode = form.containsKey("mode") ? form.get("mode") : new JSONObject(body).optString("mode", "");
            if (!"direct".equals(mode) && !"relay".equals(mode)) return error("模式参数无效");
            if (SessionControl.active) SessionControl.request("end");
            ApiKeyStore.setDirectMode("direct".equals(mode));
            String message = "direct".equals(mode)
                    ? (ApiKeyStore.validFormat(ApiKeyStore.read())
                        ? "已切到端侧直连模式，喊「豆包豆包」即可对话"
                        : "已切到端侧直连模式，请扫码配置自己的 API Key 后才能对话")
                    : "已切到局域网中转模式（需保证中转服务可达）";
            return statusJson().put("ok", true).put("message", message);
        } catch (Exception e) {
            return error("切换失败：" + e.getClass().getSimpleName());
        }
    }

    /** 手动上传 APK：校验签名与版本后交给 root 守护静默安装，不自动检测更新。 */
    private static JSONObject uploadApk(Socket socket, InputStream in, int length) {
        try {
            socket.setSoTimeout(60000);
            File dir = PcmPlayer.appContext.getExternalFilesDir(null);
            if (dir == null) return error("外部存储不可用");
            dir.mkdirs();
            File temp = new File(dir, "ota.apk.part");
            long limit = length > 0 ? Math.min(length, MAX_UPLOAD_BYTES) : MAX_UPLOAD_BYTES;
            long total = 0;
            try (OutputStream out = new FileOutputStream(temp)) {
                byte[] buf = new byte[16384];
                while (total < limit) {
                    int want = (int) Math.min(buf.length, limit - total);
                    int n = in.read(buf, 0, want);
                    if (n < 0) break;
                    out.write(buf, 0, n);
                    total += n;
                }
            }
            if (length > MAX_UPLOAD_BYTES || total > MAX_UPLOAD_BYTES) {
                temp.delete();
                return error("升级包超过 64MB");
            }
            if (total < 1024) {
                temp.delete();
                return error("未收到有效的升级包（" + total + " 字节）");
            }
            JSONObject info = OtaClient.verify(temp);
            String message = OtaClient.requestInstall(temp, info);
            return new JSONObject().put("ok", true).put("version", info.optString("version"))
                    .put("code", info.optInt("code")).put("message", message);
        } catch (Exception e) {
            return error("升级失败：" + e.getMessage());
        }
    }

    private static JSONObject error(String message) {
        try {
            return new JSONObject().put("ok", false).put("message", message);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** One real session.create round-trip to verify the buyer's key. */
    public static String verify(String key) {
        if (key == null || key.trim().isEmpty()) key = ApiKeyStore.read();
        WssClient ws = new WssClient();
        try {
            System.out.println("DIRECT_VERIFY key_len=" + key.length() + " hash=" + Integer.toHexString(key.hashCode()));
            ws.connect("/api/v3/duplex/realtime/dialogue", key, 10000);
            System.out.println("DIRECT_VERIFY connected");
            synchronized (ws) {
                JSONObject input = new JSONObject().put("format", new JSONObject()
                        .put("type", "pcm").put("rate", 16000));
                JSONObject output = new JSONObject()
                        .put("format", new JSONObject().put("type", "pcm_s16le").put("rate", 24000))
                        .put("voice", ApiKeyStore.voiceType())
                        .put("loudness", ApiKeyStore.dialogLoudness());
                JSONObject session = new JSONObject().put("model", "1.2.6.1")
                        .put("instructions", "你是豆包。")
                        .put("audio", new JSONObject().put("input", input).put("output", output));
                JSONObject create = new JSONObject().put("type", "session.create").put("session", session);
                JSONObject extra = new JSONObject();
                if (ApiKeyStore.musicEnabled()) extra.put("enable_music", true);
                if (ApiKeyStore.websearchEnabled()) {
                    extra.put("enable_volc_websearch", true).put("volc_websearch_type", "web_2.0");
                }
                if (extra.length() > 0) {
                    create.put("extension", new JSONObject().put("dialog", new JSONObject().put("extra", extra)));
                }
                ws.sendText(create.toString());
            }
            String message;
            try {
                message = ws.receive(10000);
            } catch (java.util.concurrent.TimeoutException timeout) {
                return "豆包响应超时，请稍后重试";
            }
            System.out.println("DIRECT_VERIFY recv=" + (message == null ? "null" : message.substring(0, Math.min(120, message.length()))));
            if (message == null) return "连接被关闭，请确认已开通端到端实时语音";
            JSONObject event = new JSONObject(message);
            if ("session.created".equals(event.optString("type"))) {
                try { synchronized (ws) { ws.sendText("{\"type\":\"session.close\"}"); } } catch (Exception ignored) {}
                return "ok";
            }
            if ("error".equals(event.optString("type"))) {
                JSONObject err = event.optJSONObject("error");
                String code = err == null ? "" : err.optString("code", "");
                if ("42000020".equals(code)) return "联网搜索权限未开通";
                return "豆包拒绝：" + code + " " + (err == null ? "" : err.optString("message", ""));
            }
            return "未收到会话确认，请检查密钥与服务开通状态";
        } catch (Exception e) {
            String message = e.getMessage();
            if (message != null && message.contains("HTTP 401")) return "密钥无效或已过期";
            if (message != null && message.contains("HTTP 403")) return "未开通实时语音权限或账号欠费";
            return "无法连接豆包：" + e.getClass().getSimpleName();
        } finally {
            ws.close();
        }
    }

    public static Bitmap qrBitmap() throws Exception {
        return qrBitmap(configUrl());
    }

    public static Bitmap qrBitmap(String text) throws Exception {
        Map<EncodeHintType, Object> hints = new HashMap<EncodeHintType, Object>();
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.MARGIN, 1);
        BitMatrix matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 240, 240, hints);
        Bitmap bitmap = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 240; y++)
            for (int x = 0; x < 240; x++)
                bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
        return bitmap;
    }

    private static byte[] qrPng(String text) throws Exception {
        Bitmap bitmap = qrBitmap(text);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        bitmap.recycle();
        return out.toByteArray();
    }

    private static String page() {
        return "<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>小爱豆包 · 配置与升级</title>"
                + "<style>body{font-family:system-ui,sans-serif;background:#0c1421;color:#e8eef8;margin:0;padding:24px}"
                + ".card{max-width:460px;margin:auto;background:#162131;border-radius:14px;padding:24px}"
                + "h1{font-size:20px;margin:0 0 6px}h2{font-size:15px;margin:22px 0 6px;color:#83ddc7}"
                + "p{color:#9fb0c4;font-size:14px;line-height:1.6}"
                + "input{width:100%;box-sizing:border-box;padding:12px;border-radius:8px;border:1px solid #2e415c;"
                + "background:#0c1421;color:#e8eef8;font-size:14px;margin:10px 0}"
                + "input[type=file]{padding:9px}"
                + "select{width:100%;box-sizing:border-box;padding:12px;border-radius:8px;border:1px solid #2e415c;"
                + "background:#0c1421;color:#e8eef8;font-size:14px;margin:10px 0}"
                + "label{display:flex;align-items:center;gap:8px;color:#e8eef8;font-size:14px;margin:10px 0}"
                + "label input[type=checkbox]{width:auto;margin:0}"
                + "button{width:100%;padding:12px;border:0;border-radius:8px;background:#1e9c86;color:#fff;font-size:15px}"
                + "button.alt{background:#243650;margin-top:10px}"
                + "button.danger{background:#7a3236;margin-top:10px}"
                + ".row{display:flex;gap:8px;margin:8px 0}"
                + ".row button{margin:0;font-size:13px;background:#243650}"
                + ".row button.on{background:#1e9c86}"
                + "#msg,#voiceMsg,#otaMsg,#progress{font-size:14px;margin-top:12px;min-height:20px}"
                + ".ok{color:#83ddc7}.bad{color:#f0a08a}"
                + "code{background:#0c1421;padding:2px 6px;border-radius:4px;color:#83ddc7}</style>"
                + "<div class=\"card\"><h1>小爱豆包 · 配置与升级</h1>"
                + "<p>填写你自己的火山引擎 API Key 可走端侧直连，不经过任何第三方中转；"
                + "也可人工切到「局域网中转」模式。用量与费用在你自己的火山引擎控制台结算。</p>"
                + "<p>当前状态：<span id=\"status\">读取中…</span> · 固件 <span id=\"ver\">…</span></p>"
                + "<h2>运行模式（人工切换）</h2>"
                + "<div class=\"row\"><button id=\"mDirect\" onclick=\"setMode('direct')\">端侧直连（BYOK）</button>"
                + "<button id=\"mRelay\" onclick=\"setMode('relay')\">局域网中转</button></div>"
                + "<input id=\"key\" type=\"password\" placeholder=\"粘贴 API Key（X-Api-Key）\" autocomplete=\"off\">"
                + "<button onclick=\"save()\">保存并测试</button>"
                + "<button class=\"alt\" onclick=\"test()\">只测试当前密钥</button>"
                + "<button class=\"danger\" onclick=\"clearKey()\">清除密钥并重置</button>"
                + "<div id=\"msg\"></div>"
                + "<h2>音色选择</h2>"
                + "<p>选择豆包播报音色，与音箱「设置」页下拉一致；自定义复刻音色可在此输入。"
                + "保存后下次对话生效。</p>"
                + "<select id=\"voice\"></select>"
                + "<input id=\"voiceCustom\" placeholder=\"自定义音色 ID（复刻音色 / 其他官方音色）\" autocomplete=\"off\" style=\"display:none\">"
                + "<h2>能力开关</h2>"
                + "<label><input id=\"music\" type=\"checkbox\"> 开启唱歌能力（说「唱首歌」由曲库演唱）</label>"
                + "<label><input id=\"websearch\" type=\"checkbox\"> 开启联网能力（实时联网搜索，web_2.0）</label>"
                + "<h2>对话音量（仅应用内，不改系统音量）</h2>"
                + "<p>拉低可降低豆包播报响度，与音箱「设置」页滑块同步，下次对话生效。</p>"
                + "<input id=\"volume\" type=\"range\" min=\"0\" max=\"100\" step=\"5\" value=\"80\" style=\"width:100%\">"
                + "<div id=\"volumeVal\" style=\"font-size:12px\">80%</div>"
                + "<h2>播报增益（相对基准 −20%~+60%，不改系统音量）</h2>"
                + "<p>只调豆包回答的响度，0% 为当前基准，每档 10%，与音箱「设置」页滑块同步。</p>"
                + "<input id=\"gain\" type=\"range\" min=\"-20\" max=\"60\" step=\"10\" value=\"0\" style=\"width:100%\">"
                + "<div id=\"gainVal\" style=\"font-size:12px\">0%（基准）</div>"
                + "<button onclick=\"saveVoice()\">保存音色与能力设置</button>"
                + "<div id=\"voiceMsg\"></div>"
                + "<h2>手动升级固件</h2>"
                + "<p>选择已签名的 APK 文件上传，音箱校验签名与版本后静默安装，约 30 秒自动重启服务。"
                + "不会自动联网检测更新。</p>"
                + "<input id=\"apk\" type=\"file\" accept=\".apk\">"
                + "<button onclick=\"upload()\">上传并安装升级包</button>"
                + "<div id=\"progress\"></div><div id=\"otaMsg\"></div>"
                + "<p style=\"margin-top:20px;font-size:12px\">开通步骤：火山引擎控制台 → 实名认证 → 开通「端到端实时语音」→ API Key 管理创建密钥。</p>"
                + "</div><script>"
                + "var t=" + JSONObject.quote(ApiKeyStore.configToken()) + ";"
                + "var VOICES=["
                + "['zh_female_vv_jupiter_bigtts','Vivi 2.0 · 活泼女声（默认，支持唱歌）'],"
                + "['multi_female_xiaohe_taiwan_v3_uranus_bigtts','小何 3.0 · 甜美陪聊（支持唱歌）'],"
                + "['multi_female_tuanzi_v3_uranus_bigtts','团子 3.0 · 通用女声（支持唱歌）'],"
                + "['multi_female_shaoergushi_v3_uranus_bigtts','少儿故事 3.0 · 儿童故事（支持唱歌）'],"
                + "['multi_male_m191_v3_uranus_bigtts','云舟 3.0 · 清爽男声（支持唱歌）'],"
                + "['multi_male_taocheng_v3_uranus_bigtts','小天 3.0 · 磁性男声（支持唱歌）'],"
                + "['zh_female_xiaohe_jupiter_bigtts','小何 2.0 · 甜美女声（支持唱歌）'],"
                + "['zh_male_yunzhou_jupiter_bigtts','云舟 2.0 · 清爽男声（支持唱歌）'],"
                + "['multi_male_tim_v3_uranus_bigtts','Tim 3.0 · 美式英语男声'],"
                + "['multi_female_dacey_v3_uranus_bigtts','Dacey 3.0 · 美式英语女声'],"
                + "['__custom__','自定义音色 ID（复刻 / 其他官方音色）']];"
                + "var sel=document.getElementById('voice');"
                + "VOICES.forEach(function(v){var o=document.createElement('option');o.value=v[0];o.textContent=v[1];sel.appendChild(o);});"
                + "sel.onchange=function(){document.getElementById('voiceCustom').style.display="
                + "sel.value==='__custom__'?'':'none';};"
                + "function api(path,data){return fetch(path+'?t='+encodeURIComponent(t),"
                + "{method:data?'POST':'GET',headers:data?{'Content-Type':'application/x-www-form-urlencoded'}:{},"
                + "body:data?new URLSearchParams(data):undefined}).then(r=>r.json())}"
                + "function load(){api('/api/status').then(d=>{"
                + "document.getElementById('status').textContent="
                + "(d.configured?('已配置 '+d.key_masked):'未配置')+' · '+(d.direct_mode?'端侧直连':'局域网中转');"
                + "document.getElementById('ver').textContent=d.ota_version+'|'+d.ota_code+(d.ota_pending?'（安装中）':'');"
                + "document.getElementById('mDirect').className=d.direct_mode?'on':'';"
                + "document.getElementById('mRelay').className=d.direct_mode?'':'on';"
                + "var v=d.voice||'zh_female_vv_jupiter_bigtts';"
                + "var known=VOICES.some(function(x){return x[0]===v;});"
                + "sel.value=known?v:'__custom__';"
                + "document.getElementById('voiceCustom').value=known?'':v;"
                + "document.getElementById('voiceCustom').style.display=known?'none':'';"
                + "document.getElementById('music').checked=!!d.enable_music;"
                + "document.getElementById('websearch').checked=!!d.websearch;"
                + "var vol=d.dialog_volume==null?80:d.dialog_volume;"
                + "document.getElementById('volume').value=vol;"
                + "document.getElementById('volumeVal').textContent=vol+'%';"
                + "var gp=d.gain_percent==null?0:d.gain_percent;"
                + "document.getElementById('gain').value=gp;"
                + "document.getElementById('gainVal').textContent=(gp>0?'+':'')+gp+'%（0% 为基准）';"
                + "})}"
                + "document.getElementById('volume').oninput=function(){"
                + "document.getElementById('volumeVal').textContent=this.value+'%';};"
                + "document.getElementById('gain').oninput=function(){var g=+this.value;"
                + "document.getElementById('gainVal').textContent=(g>0?'+':'')+g+'%（0% 为基准）';};"
                + "function show(d,id){var m=document.getElementById(id||'msg');m.textContent=d.message||'';"
                + "m.className=d.ok?'ok':'bad';load()}"
                + "function save(){var k=document.getElementById('key').value.trim();"
                + "if(!k){show({ok:false,message:'请输入 API Key'});return;}"
                + "api('/api/key',{key:k}).then(d=>{show(d);if(d.ok)document.getElementById('key').value='';})"
                + ".catch(e=>show({ok:false,message:'请求失败'}))}"
                + "function test(){api('/api/test',{}).then(d=>show(d)).catch(e=>show({ok:false,message:'请求失败'}))}"
                + "function setMode(mode){api('/api/mode',{mode:mode}).then(d=>show(d))"
                + ".catch(e=>show({ok:false,message:'请求失败'}))}"
                + "function saveVoice(){var v=sel.value;"
                + "if(v==='__custom__')v=document.getElementById('voiceCustom').value.trim();"
                + "if(!v){show({ok:false,message:'请输入自定义音色 ID'},'voiceMsg');return;}"
                + "api('/api/voice',{voice:v,music:document.getElementById('music').checked?'1':'0',"
                + "websearch:document.getElementById('websearch').checked?'1':'0',"
                + "volume:document.getElementById('volume').value,"
                + "gain_percent:document.getElementById('gain').value})"
                + ".then(d=>show(d,'voiceMsg')).catch(e=>show({ok:false,message:'请求失败'},'voiceMsg'))}"
                + "function clearKey(){if(!confirm('确定清除本机 API Key 并重置配置访问令牌？\\n清除后需重新扫码打开配置页，旧页面将失效。'))return;"
                + "api('/api/clear',{}).then(function(d){show(d);"
                + "if(d.ok&&d.token){t=d.token;"
                + "document.getElementById('key').value='';}}).catch(e=>show({ok:false,message:'请求失败'}))}"
                + "function upload(){var f=document.getElementById('apk').files[0];"
                + "if(!f){show({ok:false,message:'请先选择 APK 文件'},'otaMsg');return;}"
                + "var xhr=new XMLHttpRequest();var pr=document.getElementById('progress');var out=document.getElementById('otaMsg');"
                + "pr.textContent='上传中 0%';out.textContent='';"
                + "xhr.upload.onprogress=function(e){if(e.lengthComputable)pr.textContent='上传中 '+Math.round(e.loaded*100/e.total)+'%';};"
                + "xhr.onload=function(){pr.textContent='';var d={};try{d=JSON.parse(xhr.responseText)}catch(e){};"
                + "show(d,'otaMsg');if(d.ok)document.getElementById('apk').value='';};"
                + "xhr.onerror=function(){pr.textContent='';show({ok:false,message:'上传失败，请检查音箱是否在同一局域网'},'otaMsg');};"
                + "xhr.open('POST','/api/ota?t='+encodeURIComponent(t));"
                + "xhr.setRequestHeader('Content-Type','application/octet-stream');xhr.send(f);}"
                + "load();</script></html>";
    }
}
