import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/** OkHttp-backed RFC6455 client for the Seeduplex realtime endpoint. */
public final class WssClient {
    private static final String SENTINEL = new String(new char[0]);
    private OkHttpClient client;
    private WebSocket socket;
    private final BlockingQueue<String> messages = new LinkedBlockingQueue<String>(64);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public static String host() { return "openspeech.bytedance.com"; }
    public static String endpoint() { return "wss://" + host() + "/api/v3/duplex/realtime/dialogue"; }

    public void connect(String path, String apiKey, int timeoutMs) throws Exception {
        final CountDownLatch opened = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        client = new OkHttpClient.Builder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(0, TimeUnit.SECONDS)
                .build();
        Request request = new Request.Builder()
                .url("wss://" + host() + path)
                .header("X-Api-Key", apiKey)
                .build();
        socket = client.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                System.out.println("DIRECT_WS_101");
                opened.countDown();
            }
            @Override public void onMessage(WebSocket ws, String text) {
                messages.offer(text);
            }
            @Override public void onClosed(WebSocket ws, int code, String reason) {
                messages.offer(SENTINEL);
            }
            @Override public void onFailure(WebSocket ws, Throwable t, Response response) {
                System.out.println("DIRECT_WS_FAIL " + t.getClass().getSimpleName() + " " + t.getMessage());
                failure.set(t);
                opened.countDown();
                messages.offer(SENTINEL);
            }
        });
        if (!opened.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            close();
            throw new IOException("WS handshake timeout");
        }
        if (failure.get() != null) {
            close();
            throw new IOException("WS handshake failed: " + failure.get().getMessage());
        }
    }

    public synchronized void sendText(String text) throws IOException {
        if (closed.get() || socket == null) throw new IOException("WS closed");
        if (!socket.send(text)) throw new IOException("WS send rejected");
    }

    public void ping() throws IOException {
        if (closed.get() || socket == null) throw new IOException("WS closed");
    }

    /** Returns the next text message, null when closed, or throws TimeoutException on timeout. */
    public String receive(int timeoutMs) throws Exception {
        String message = messages.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (message == SENTINEL || (message == null && closed.get())) return null;
        if (message == null) throw new java.util.concurrent.TimeoutException("websocket receive timeout");
        return message;
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { if (socket != null) socket.close(1000, "done"); } catch (Exception ignored) {}
        try { if (client != null) client.dispatcher().executorService().shutdownNow(); } catch (Exception ignored) {}
        try { if (client != null) client.connectionPool().evictAll(); } catch (Exception ignored) {}
        messages.offer(SENTINEL);
    }
}
