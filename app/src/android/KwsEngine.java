/** Device-local keyword recognition. No sockets or microphone files. */
public final class KwsEngine implements AutoCloseable {
    static { System.loadLibrary("lx04-kws"); }
    private long handle;
    private static native long create(String directory);
    private static native boolean accept(long handle,float[] samples);
    private static native String acceptKeyword(long handle,float[] samples);
    private static native void reset(long handle);
    private static native void destroy(long handle);
    public KwsEngine(String directory) { handle=create(directory); }
    public boolean feed(float[] samples) {
        if (handle==0) throw new IllegalStateException("Closed KWS");
        return accept(handle,samples);
    }
    /**
     * 同一次解码，但返回命中的关键词（wake.txt 里 `@` 后面那段），没命中返回空串。
     *
     * 为什么需要它：主 spotter 同时挂着「你好豆包」和「回到小爱」两条词，
     * 布尔返回值分不出是哪个词，所以旧实现只能在命中后把最近 2.5 秒音频
     * 再喂一个判别器 —— 真机实测这一段占了唤醒延迟 3.4 秒里的 2953ms。
     * sherpa 的结果里本来就带 keyword，只是没往上传。
     */
    public String feedKeyword(float[] samples) {
        if (handle==0) throw new IllegalStateException("Closed KWS");
        String keyword=acceptKeyword(handle,samples);
        return keyword==null?"":keyword;
    }
    public void reset() { if (handle!=0) reset(handle); }
    public void close() { if (handle!=0) { destroy(handle); handle=0; } }
}
