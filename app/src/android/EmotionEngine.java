import java.util.HashMap;
import java.util.Map;

/** 端侧情绪推断：云端 Seeduplex 不下发情绪标签，用文本关键词 + 播报韵律双通道融合。 */
public final class EmotionEngine {
    public static final String NEUTRAL = "neutral";
    public static final String HAPPY = "happy";
    public static final String SAD = "sad";
    public static final String EXCITED = "excited";
    public static final String ANXIOUS = "anxious";
    public static final String SURPRISED = "surprised";
    public static final String GENTLE = "gentle";

    /** 文本情绪命中后保留 6 秒，之后交给语气韵律，便于同一轮内表情随语气变化。 */
    private static final long TEXT_HOLD_MS = 6000L;
    private static String textEmotion = NEUTRAL;
    private static long textEmotionAt = 0L;
    private static String prosodyEmotion = NEUTRAL;
    private static String prosodyCandidate = NEUTRAL;
    private static int prosodyHits = 0;

    private static final Map<String, String> KEYWORDS = new HashMap<String, String>();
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
    }

    private static void put(String emotion, String... words) {
        for (String w : words) KEYWORDS.put(w, emotion);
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

    /** 文本情绪在有效期内优先，否则跟随语音韵律。 */
    public static synchronized String current() {
        if (!NEUTRAL.equals(textEmotion)
                && System.currentTimeMillis() - textEmotionAt < TEXT_HOLD_MS) return textEmotion;
        return prosodyEmotion;
    }

    /** 新一轮回复开始时复位，避免跨轮残留。 */
    public static synchronized void reset() {
        textEmotion = NEUTRAL;
        textEmotionAt = 0L;
        prosodyEmotion = NEUTRAL;
        prosodyCandidate = NEUTRAL;
        prosodyHits = 0;
    }
}
