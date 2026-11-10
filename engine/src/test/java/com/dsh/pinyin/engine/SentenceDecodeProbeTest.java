package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 词库拼不出来的句子，模型能不能解出来。
 *
 * <p>用户的判断是「这个输入法只会组词，不会组自然语言的句子」。
 * 这份报告把两类候选分开统计：
 *
 * <ul>
 *   <li><b>组合</b>（composed）：把词库里的词接起来凑满整串。词库覆盖得到就能出，
 *       覆盖不到就出不来。</li>
 *   <li><b>解码</b>（decoded）：模型逐位选字。它不看词库有没有这个短语。</li>
 * </ul>
 *
 * <p>样本分两组：
 * <ol>
 *   <li>语料里的句子（书面语，词库大体覆盖）</li>
 *   <li><b>词库覆盖不到的句子</b>（口语、网络用语、中英混排）—— 这组才是问题所在</li>
 * </ol>
 */
public class SentenceDecodeProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";
    private static final int CANDIDATES = 60;

    /** 词库大体覆盖不到的句子：口语、网络用语、中英混排。 */
    private static final String[] HARD = {
            "我用python写程序",
            "你咋这么能扯",
            "这也太离谱了吧",
            "别整这些没用的",
            "咱俩谁跟谁啊",
            "你搁这儿干啥呢",
            "这波操作我服了",
            "我tm真是服气",
            "吃完饭再说吧",
            "明天见吧老铁",
            "整挺好",
            "有点东西",
            "不是吧阿sir",
            "典中典了属于是",
            "你礼貌吗",
            "我真的会谢",
            "这活儿你接不接",
            "给我整不会了",
            "咱就是说",
            "有被冒犯到",
    };

    @Test
    public void 词库外句子的解码能力() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        StringBuilder report = new StringBuilder();
        report.append("词库外的句子，模型能不能解出来\n");
        report.append("================================\n\n");

        // ---- 第一组：语料句子（词库大体覆盖） ----
        List<String> corpusSentences = new ArrayList<>();
        if (new File(CORPUS).exists()) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
                String line;
                int lines = 0;
                while ((line = reader.readLine()) != null && lines++ < 20000) {
                    int tab = line.lastIndexOf('\t');
                    if (tab < 0 || tab + 1 >= line.length()) {
                        continue;
                    }
                    String sentence = line.substring(tab + 1).trim();
                    if (sentence.length() >= 4 && sentence.length() <= 12 && isAllHanzi(sentence)) {
                        corpusSentences.add(sentence);
                    }
                    if (corpusSentences.size() >= 200) {
                        break;
                    }
                }
            }
        }

        int[] corpusComposed = new int[3];   // 组合拼出原句 / 解码解出原句 / 都没有
        int[] corpusRank = new int[4];       // 第一名 / 前3 / 前10 / 不在候选
        for (String sentence : corpusSentences) {
            String pinyin = pinyinOf(dict, sentence);
            if (pinyin == null) {
                continue;
            }
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
            boolean hit = false;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(sentence)) {
                    hit = true;
                    if (i == 0) corpusRank[0]++;
                    if (i < 3) corpusRank[1]++;
                    if (i < 10) corpusRank[2]++;
                    break;
                }
            }
            if (!hit) corpusRank[3]++;
        }
        report.append("第一组：语料句子（词库大体覆盖），")
                .append(corpusSentences.size()).append(" 条\n");
        report.append(String.format(Locale.US,
                "  第一 %d  前 3 %d  前 10 %d  不在候选 %d%n%n",
                corpusRank[0], corpusRank[1], corpusRank[2], corpusRank[3]));

        // ---- 第二组：词库外的句子 ----
        report.append("第二组：词库覆盖不到的口语/网络用语/中英混排\n");
        report.append("  句子            全拼                    结果\n");
        int hardAny = 0;
        for (String sentence : HARD) {
            String pinyin = pinyinOf(dict, sentence);
            if (pinyin == null) {
                report.append(String.format(Locale.US, "  %-16s （有字不在词库，拼不出拼音）%n", sentence));
                continue;
            }
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
            String result;
            int rank = -1;
            boolean decodedHit = false;
            for (int i = 0; i < list.size(); i++) {
                ImeEngine.Candidate candidate = list.get(i);
                if (candidate.word.equals(sentence)) {
                    rank = i;
                    decodedHit = candidate.decoded;
                    break;
                }
            }
            if (rank < 0) {
                // 原句不在候选里，但有没有"像话"的解码候选？
                String best = null;
                for (ImeEngine.Candidate candidate : list) {
                    if (candidate.decoded) {
                        best = candidate.word;
                        break;
                    }
                }
                result = best == null ? "**连解码候选都没有**" : "原句没有；首个解码候选=" + best;
            } else {
                hardAny++;
                result = String.format(Locale.US, "第 %d 位%s", rank + 1, decodedHit ? "（解码）" : "（组合）");
            }
            report.append(String.format(Locale.US, "  %-16s %-22s %s%n", sentence, pinyin, result));
        }
        report.append('\n');
        report.append("词库外 ").append(HARD.length).append(" 句里，原句能进候选的：")
                .append(hardAny).append(" 句\n");

        Path out = Paths.get("build", "sentence-decode-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/sentence-decode-probe.txt");
        System.out.println("  语料句子第一: " + corpusRank[0] + "/" + corpusSentences.size());
        System.out.println("  词库外句子能出: " + hardAny + "/" + HARD.length);
    }

    private static boolean isAllHanzi(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '\u4e00' || c > '\u9fa5') {
                return false;
            }
        }
        return true;
    }

    private static String pinyinOf(PinyinDict dict, String word) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String pinyin = dict.charPinyin(String.valueOf(word.charAt(i)));
            if (pinyin == null) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('\'');
            }
            sb.append(pinyin);
        }
        return sb.toString();
    }
}
