import java.util.HashMap;
import java.util.Map;

/** 端侧情绪推断：云端 Seeduplex 不下发情绪标签，用「用户表情指令 + 回复文本关键词 + 播报韵律」融合。 */
public final class EmotionEngine {
    public static final String NEUTRAL = "neutral";
    public static final String HAPPY = "happy";
    public static final String SAD = "sad";
    public static final String EXCITED = "excited";
    public static final String ANXIOUS = "anxious";
    public static final String SURPRISED = "surprised";
    public static final String GENTLE = "gentle";
    public static final String ANGRY = "angry";

    /** 文本情绪命中后保留 6 秒，之后交给语气韵律，便于同一轮内表情随语气变化。 */
    private static final long TEXT_HOLD_MS = 6000L;
    /** 用户显式点名表情（如「给一个开心的表情」「生气的样子」）保留 8 秒，优先级最高。 */
    private static final long COMMAND_HOLD_MS = 8000L;
    private static String forcedEmotion = NEUTRAL;
    private static long forcedAt = 0L;
    private static String textEmotion = NEUTRAL;
    private static long textEmotionAt = 0L;
    private static String prosodyEmotion = NEUTRAL;
    private static String prosodyCandidate = NEUTRAL;
    private static int prosodyHits = 0;

    private static final Map<String, String> KEYWORDS = new HashMap<String, String>();
    private static final Map<String, String> COMMANDS = new HashMap<String, String>();
    static {
        put(HAPPY, "哈哈", "呵呵", "嘻嘻", "太好了", "真棒", "棒棒", "开心", "高兴", "快乐",
                "喜欢", "恭喜", "太厉害", "笑死", "真好", "太赞", "美滋滋", "乐呵呵");
        put(SAD, "难过", "抱歉", "对不起", "可惜", "伤心", "遗憾", "失落", "抱抱",
                "别灰心", "辛苦了", "安慰", "唉", "呜", "心疼", "不好意思");
        put(EXCITED, "哇塞", "太棒了", "太激动", "超级", "太酷", "冲呀", "耶", "惊艳",
                "太惊喜", "哇哦", "太厉害啦", "超级棒", "简直", "！！", "!!" );
        put(ANXIOUS, "快点", "赶紧", "赶快", "着急", "来不及", "别耽误", "快一点",
                "注意", "小心", "紧急", "抓紧", "马上", "别拖");
        put(SURPRISED, "真的吗", "居然", "竟然", "没想到", "咦", "诶", "啊？", "诶？", "什么？", "天哪");
        put(GENTLE, "轻轻", "慢慢", "温柔", "别怕", "放松", "深呼吸", "乖", "晚安",
                "睡前", "安静", "陪你", "慢慢来", "不着急", "好好休息", "小声");
        put(ANGRY, "生气", "愤怒", "气死", "发火", "恼火", "可恶", "讨厌", "滚", "闭嘴");

        // 用户主动点名表情：必须带明确指令词，或本身是短句，避免长句闲聊误触发。
        putCmd(HAPPY, "开心的表情", "开心的样子", "高兴的表情", "高兴的样子", "快乐的表情",
                "笑一个", "笑一笑", "给我一个笑脸", "做个笑脸", "开心点", "高兴点", "开心", "高兴", "微笑");
        putCmd(ANGRY, "生气的表情", "生气的样子", "愤怒的表情", "愤怒的样子", "发火的样子",
                "气死我了", "做个生气", "给我生气", "生气点", "生气", "愤怒", "发怒", "发火");
        putCmd(SAD, "难过的表情", "难过的样子", "委屈的表情", "伤心的表情", "哭的样子",
                "委屈点", "难过", "伤心", "委屈", "哭一下", "可怜");
        putCmd(EXCITED, "兴奋的表情", "兴奋的样子", "激动的表情", "嗨起来", "兴奋点", "兴奋", "激动");
        putCmd(ANXIOUS, "着急的表情", "着急的样子", "紧张的表情", "慌张的表情", "着急点", "着急", "紧张", "慌张");
        putCmd(SURPRISED, "惊讶的表情", "惊讶的样子", "震惊的表情", "惊讶点", "惊讶", "震惊", "目瞪口呆");
        putCmd(GENTLE, "温柔的表情", "温柔的样子", "卖萌的表情", "温柔点", "乖巧点", "温柔", "卖萌", "乖巧");
        putCmd(NEUTRAL, "收起表情", "正常表情", "别做表情", "平静的表情", "恢复默认表情");
    }

    private static void put(String emotion, String... words) {
        for (String w : words) KEYWORDS.put(w, emotion);
    }
    private static void putCmd(String emotion, String... words) {
        for (String w : words) COMMANDS.put(w, emotion);
    }

    /**
     * 每收到一段用户 ASR 文本（input_audio_transcription.delta / completed）调用。
     * 命中显式表情指令时返回情绪（含 neutral 复位），未命中返回 null。
     */
    public static synchronized String feedUserText(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        String s = text.trim().replaceAll("[，。！？!?、,.\\s]", "");
        String best = NEUTRAL;
        int bestLen = 0;
        for (Map.Entry<String, String> e : COMMANDS.entrySet()) {
            String word = e.getKey();
            if (s.contains(word) && word.length() > bestLen) {
                best = e.getValue();
                bestLen = word.length();
            }
        }
        boolean explicit = isExplicitCommand(s);
        if ((!NEUTRAL.equals(best) && (explicit || s.length() <= 8))
                || (NEUTRAL.equals(best) && explicit && hasNeutralCommand(s))) {
            forcedEmotion = best;
            forcedAt = System.currentTimeMillis();
            return best;
        }
        return null;
    }

    private static boolean isExplicitCommand(String s) {
        return s.contains("表情") || s.contains("样子") || s.contains("给我") || s.contains("做个")
                || s.contains("做一") || s.contains("摆出") || s.contains("笑一个") || s.contains("笑一笑")
                || s.contains("变个") || s.contains("收起") || s.contains("恢复默认");
    }
    private static boolean hasNeutralCommand(String s) {
        return s.contains("收起表情") || s.contains("正常表情") || s.contains("别做表情")
                || s.contains("平静的表情") || s.contains("恢复默认表情");
    }

    /** 每收到一段 response.output_text.delta 调用；命中关键词时返回新的情绪。 */
    public static synchronized String feedText(String delta) {
        if (delta == null || delta.isEmpty()) return current();
        String best = NEUTRAL;
        int bestLen = 0;
        for (Map.Entry<String, String> e : KEYWORDS.entrySet()) {
            String word = e.getKey();
            if (delta.contains(word) && word.length() > bestLen) {
                best = e.getValue();
                bestLen = word.length();
            }
        }
        if (!NEUTRAL.equals(best)) {
            textEmotion = best;
            textEmotionAt = System.currentTimeMillis();
        }
        return current();
    }

    /** 每 100ms 调用一次：avgRms 平均能量，rmsVar 能量方差，zcr 过零率，silenceRatio 静音块占比。 */
    public static synchronized String feedProsody(double avgRms, double rmsVar, double zcr, double silenceRatio) {
        double cv = avgRms > 1d ? Math.sqrt(Math.max(0d, rmsVar)) / avgRms : 0d;
        String guess = NEUTRAL;
        if (avgRms < 900d) guess = GENTLE;
        else if (avgRms > 4200d && cv > 0.42d && zcr > 0.13d) guess = EXCITED;
        else if (avgRms > 3600d && silenceRatio < 0.10d) guess = ANXIOUS;
        else if (avgRms < 1800d && cv < 0.35d) guess = SAD;
        else if (avgRms > 5200d && cv > 0.55d) guess = SURPRISED;
        if (guess.equals(prosodyCandidate)) {
            if (++prosodyHits >= 2) prosodyEmotion = guess;
        } else {
            prosodyCandidate = guess;
            prosodyHits = 1;
        }
        return current();
    }

    /** 用户显式指令 > 回复文本情绪（有效期内） > 语音韵律。 */
    public static synchronized String current() {
        long now = System.currentTimeMillis();
        if (!NEUTRAL.equals(forcedEmotion) && now - forcedAt < COMMAND_HOLD_MS) return forcedEmotion;
        if (!NEUTRAL.equals(forcedEmotion)) forcedEmotion = NEUTRAL;
        if (!NEUTRAL.equals(textEmotion) && now - textEmotionAt < TEXT_HOLD_MS) return textEmotion;
        return prosodyEmotion;
    }

    /** 新一轮回复开始时复位回复文本/韵律推断；用户点名的表情保留到 8 秒自然过期。 */
    public static synchronized void reset() {
        textEmotion = NEUTRAL;
        textEmotionAt = 0L;
        prosodyEmotion = NEUTRAL;
        prosodyCandidate = NEUTRAL;
        prosodyHits = 0;
    }
}
