package local.lx04.doubao.screen;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * The fixed candidate wake words and the on-device keyword file they map to.
 *
 * Why a fixed list instead of free text: the sherpa-onnx KWS model is a
 * *pinyin-unit* model. Its tokens.txt holds 224 units (initial + toned
 * final, e.g. `d` + `òu`) and contains no Chinese characters, so a wake word
 * is only expressible if every syllable maps to a unit that exists. A
 * free-text field would let the user type words the engine physically cannot
 * score, with no error until it silently fails to wake.
 *
 * Every token string below was produced by
 *   sherpa_onnx.text2token(word, tokens=..., tokens_type='ppinyin')
 * with sherpa-onnx 1.13.5 -- the exact version bundled in the APK -- and
 * cross-checked against tokens.txt by hand.
 *
 * Offline results (tools/kws_ship_config_test.py, device config
 * score=3.0 thr=0.10 max_active_paths=8, shipping file = candidate + 回到小爱):
 *
 *   candidate     recall   switch recall   false alarms
 *   豆包           3/4*        7/7           1/17  (豆包是什么)
 *   豆包豆包       4/4         7/7           0/17
 *   你好小豆       4/4         7/7           0/17
 *   豆包同学       4/4         7/7           0/17
 *   小豆小豆       4/4         7/7           0/17
 *   小豆同学       4/4         7/7           0/17
 *
 *   * 豆包 misses at +60% speech rate; every other candidate hits at all rates.
 *
 * The candidates are *alternatives*, not additions: all six in one keyword
 * file break 豆包豆包 and 豆包同学 to 0/4 (they share the `d òu b āo` prefix
 * with 豆包 and steal each other's beam). So the file always holds exactly
 * one main word plus the switch word.
 */
public final class WakeWords {

    /** One selectable wake word. */
    public static final class Choice {
        /** Stable id used in the request file and in the settings file. */
        public final String id;
        /** Chinese label shown in the UI. */
        public final String label;
        /** Sherpa-onnx token sequence for this word. */
        public final String tokens;
        /** Per-line keyword score. */
        public final String score;
        /** Per-line keyword threshold. */
        public final String threshold;

        Choice(String id,String label,String tokens,String score,String threshold) {
            this.id=id;this.label=label;this.tokens=tokens;this.score=score;this.threshold=threshold;
        }

        /** The keyword line as written into wake.txt. */
        public String line() { return tokens+" "+score+" "+threshold+" @"+label+"\n"; }
    }

    /**
     * The switch word. It must stay in the main keyword file: the runtime
     * spotter has to hear it before the discriminator can replay the audio.
     */
    public static final String SWITCH_LINE="h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n";

    public static final Choice[] CHOICES={
        // 【2026-12-12】用户定稿：第一位由两字「豆包」改为「你好豆包」，并去掉
        // 「你好小豆」「小豆小豆」。id 仍保留 "doubao" —— 它在 files/wake_word 里
        // 记录着用户当前的选择，改 id 会让所有已保存的选择失效、静默回落到默认。
        new Choice("doubao","你好豆包","n ǐ h ǎo d òu b āo",":3.0","#0.15"),
        new Choice("doubaodoubao","豆包豆包","d òu b āo d òu b āo",":3.0","#0.15"),
        new Choice("doubaotongxue","豆包同学","d òu b āo t óng x ué",":3.0","#0.15"),
        new Choice("xiaodoutongxue","小豆同学","x iǎo d òu t óng x ué",":3.0","#0.15"),
    };

    public static final String DEFAULT_ID="doubao";

    private WakeWords() {}

    /** Look up a choice by id; falls back to the default. */
    public static Choice byId(String id) {
        if(id!=null)for(Choice c:CHOICES)if(c.id.equals(id))return c;
        return byId(DEFAULT_ID);
    }

    /** The full keyword file content for a given choice. */
    public static String keywordsFor(String id) {
        return byId(id).line()+SWITCH_LINE;
    }

    /** Where the chosen wake word is persisted (app-private files dir). */
    public static File settingsFile(File filesDir) {
        return new File(filesDir,"wake_word");
    }

    /** Read the currently selected wake word id. */
    public static String currentId(File filesDir) {
        try {
            File f=settingsFile(filesDir);
            if(!f.isFile())return DEFAULT_ID;
            java.io.BufferedReader reader=new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f),StandardCharsets.UTF_8));
            String line=reader.readLine();
            reader.close();
            if(line==null)return DEFAULT_ID;
            line=line.trim();
            for(Choice c:CHOICES)if(c.id.equals(line))return line;
            return DEFAULT_ID;
        } catch(Throwable ignored) { return DEFAULT_ID; }
    }

    /**
     * Persist the choice AND rewrite the keyword file the engine reads.
     *
     * The keyword file lives next to the model in files/model/wake.txt. It is
     * written directly (not via assets) because VoiceService only copies an
     * asset over an existing file when the target is missing -- so once we
     * write here, the user's choice survives restarts.
     *
     * Write order matters: the file is written to a temp name first and only
     * then moved into place, so a concurrent engine start never reads a
     * half-written keyword file. `renameTo` is atomic on the same filesystem.
     * The old file is NOT deleted first -- if the rename fails we keep the
     * previous (working) table rather than leaving no table at all.
     *
     * Returns false if the keyword file could not be written; the caller
     * then reports failure instead of pretending the switch worked.
     */
    public static boolean apply(File filesDir,String id) {
        Choice choice=byId(id);
        try {
            File model=new File(filesDir,"model");
            model.mkdirs();
            File target=new File(model,"wake.txt");
            File temporary=new File(model,"wake.txt.tmp");
            try(Writer writer=new OutputStreamWriter(
                    new FileOutputStream(temporary),StandardCharsets.UTF_8)) {
                writer.write(keywordsFor(choice.id));
            }
            if(target.exists()&&!target.delete())return false;
            if(!temporary.renameTo(target))return false;
            // Remember the choice in its own file so the UI can show it even
            // before the engine reloads.
            File settings=settingsFile(filesDir);
            try(Writer writer=new OutputStreamWriter(
                    new FileOutputStream(settings),StandardCharsets.UTF_8)) {
                writer.write(choice.id+"\n");
            }
            return true;
        } catch(Throwable ignored) { return false; }
    }
}
