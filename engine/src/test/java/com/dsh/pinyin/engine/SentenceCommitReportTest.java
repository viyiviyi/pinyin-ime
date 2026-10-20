package com.dsh.pinyin.engine;

import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「一整串全拼打进去、按一下空格，第一候选就是那句话」的正确率。
 *
 * <p>这是纯手动输入的最快形态：每字四到五个键、零次选择、零次翻页。它的天花板
 * 完全由第一候选的正确率决定 —— 第一候选对了，用户根本不需要看候选栏。
 *
 * <p>所以这把尺子只量一件事：打完一整句的拼音之后，第一候选是不是原句。
 * 前 3、前 10 一起量，用来分清「差一点」和「差很远」。
 *
 * <p>句子直接取自训练语料（它本来就是按句切好的），逐字取词库读音拼成全拼串，
 * 和用户实际敲的样子一致：没有分隔符。
 */
public class SentenceCommitReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int MAX_LINES = 4000;
    /** 每档最多量这么多句 —— 长句一次要几十毫秒，够看趋势就行。 */
    private static final int TARGET_PER_BUCKET = 150;
    private static final int CANDIDATES = 30;

    private static final class Tally {
        int total;
        int first;
        int top3;
        int top10;

        void add(int rank) {
            if (rank < 0) {
                return;
            }
            total++;
            if (rank == 0) {
                first++;
            }
            if (rank < 3) {
                top3++;
            }
            if (rank < 10) {
                top10++;
            }
        }

        String line(String title) {
            if (total == 0) {
                return String.format(Locale.US, "  %-10s 没有样本%n", title);
            }
            return String.format(Locale.US,
                    "  %-10s 样本 %4d   第 1 名 %5.1f%%   前 3 %5.1f%%   前 10 %5.1f%%%n",
                    title, total, 100.0 * first / total,
                    100.0 * top3 / total, 100.0 * top10 / total);
        }
    }

    @Test
    public void 整句一次按空格上屏的正确率报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有语料，跳过", new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        // 四档：短句是日常最常用的长度，长句是"一次打一段"的目标
        String[] names = {"4 到 6 字", "7 到 9 字", "10 到 12 字", "13 字以上"};
        Tally[] tallies = {new Tally(), new Tally(), new Tally(), new Tally()};
        List<String> samples = new ArrayList<>();
        int[] wrong = new int[4];

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            int lines = 0;
            while ((line = reader.readLine()) != null && lines++ < MAX_LINES) {
                int tab = line.lastIndexOf('\t');
                if (tab < 0 || tab + 1 >= line.length()) {
                    continue;
                }
                String sentence = line.substring(tab + 1).trim();
                if (!isAllHan(sentence)) {
                    continue;
                }
                // 语料句子是按 15 到 50 字切的，直接量它没有短句样本。改成从句子
                // 开头按词取 2 到 7 个词拼成片段 —— 片段也是真实的连续文本，
                // 而且覆盖了用户实际会一次打完的那些长度。
                List<String> words = segment(dict, sentence);
                for (int wordCount = 2; wordCount <= 7 && wordCount <= words.size(); wordCount++) {
                    StringBuilder piece = new StringBuilder();
                    for (int i = 0; i < wordCount; i++) {
                        piece.append(words.get(i));
                    }
                    String target = piece.toString();
                    if (!isAllHan(target)) {
                        continue;
                    }
                    int bucket = bucketOf(target.length());
                    if (bucket < 0 || tallies[bucket].total >= TARGET_PER_BUCKET) {
                        continue;
                    }
                    String pinyin = fullPinyinOf(dict, target);
                    if (pinyin == null) {
                        continue;
                    }
                    engine.setPrecedingText("");
                    List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
                    int rank = rankOf(list, target);
                    tallies[bucket].add(rank);
                    if (rank != 0 && wrong[bucket] < 6) {
                        wrong[bucket]++;
                        String got = list.isEmpty() ? "没有候选" : list.get(0).word;
                        samples.add(String.format(Locale.US,
                                "  [%s] %s → 想要「%s」 第一是「%s」 想要排第 %s",
                                names[bucket], pinyin, target, got,
                                rank < 0 ? "没有" : String.valueOf(rank + 1)));
                    }
                }
                if (allFull(tallies)) {
                    break;
                }
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("整句一次按空格上屏的正确率\n");
        report.append("==========================\n\n");
        report.append("语料：").append(CORPUS).append('\n');
        report.append("做法：每句逐字取词库读音拼成无分隔的全拼串，"
                + "上文留空（模拟新起一句），\n");
        report.append("      调 candidates，看原句排第几。第 1 名就是「按一下空格直接上屏」。\n\n");
        Tally all = new Tally();
        for (int i = 0; i < tallies.length; i++) {
            report.append(tallies[i].line(names[i]));
            all.total += tallies[i].total;
            all.first += tallies[i].first;
            all.top3 += tallies[i].top3;
            all.top10 += tallies[i].top10;
        }
        report.append('\n').append(all.line("合计"));
        report.append('\n').append("第一候选不对的例子\n");
        report.append("----------------------------------------\n");
        for (String sample : samples) {
            report.append(sample).append('\n');
        }

        Path out = Paths.get("build", "sentence-commit-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 整句上屏报告见 engine/build/sentence-commit-report.txt");
        System.out.print(all.line("合计"));

        assertTrue("样本太少，说明语料或词库有问题", all.total > 50);
    }

    private static boolean allFull(Tally[] tallies) {
        for (Tally tally : tallies) {
            if (tally.total < TARGET_PER_BUCKET) {
                return false;
            }
        }
        return true;
    }

    /** 词库最长匹配切词。够用来找样本，不必是真正的分词器。 */
    private static List<String> segment(PinyinDict dict, String sentence) {
        List<String> out = new ArrayList<>();
        int at = 0;
        while (at < sentence.length()) {
            int room = Math.min(4, sentence.length() - at);
            String hit = null;
            for (int len = room; len >= 1; len--) {
                String piece = sentence.substring(at, at + len);
                if (dict.hasWord(piece)) {
                    hit = piece;
                    break;
                }
            }
            if (hit == null) {
                hit = sentence.substring(at, at + 1);
            }
            out.add(hit);
            at += hit.length();
        }
        return out;
    }

    private static int bucketOf(int length) {
        if (length >= 4 && length <= 6) {
            return 0;
        }
        if (length >= 7 && length <= 9) {
            return 1;
        }
        if (length >= 10 && length <= 12) {
            return 2;
        }
        if (length >= 13 && length <= 20) {
            return 3;
        }
        return -1;
    }

    private static boolean isAllHan(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x4E00 || c > 0x9FFF) {
                return false;
            }
        }
        return true;
    }

    /** 逐字取词库读音，不加分隔符 —— 用户打整句就是这么打的。 */
    private static String fullPinyinOf(PinyinDict dict, String sentence) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sentence.length(); i++) {
            String pinyin = dict.charPinyin(String.valueOf(sentence.charAt(i)));
            if (pinyin == null) {
                return null;
            }
            sb.append(pinyin);
        }
        return sb.toString();
    }

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    /** 给别的探针复用：把一句汉字转成全拼串，转不了返回 null。 */
    static String pinyinOfSentence(PinyinDict dict, String sentence) {
        return fullPinyinOf(dict, sentence);
    }

    /** 给别的探针复用：在一组候选里找词的位置。 */
    static int rankIn(List<ImeEngine.Candidate> list, String word) {
        return rankOf(list, word);
    }
}
