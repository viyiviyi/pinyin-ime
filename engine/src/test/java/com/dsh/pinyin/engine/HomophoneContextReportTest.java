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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 专测"同一个拼音，答案随上文变"的那种样本。
 *
 * 为什么另起一把尺子：原来那把（{@link RankingQualityTest} 里"给定上一个词"的那份）
 * 是在法律语料上量的，而法律文本用词很规范 —— 同一个拼音下"语料里最常用的那个词"
 * 往往碰巧就是答案，于是**纯词频的基线虚高到 86.4%，看不出上下文模型有什么用**。
 *
 * 用户指出得对：`yijing` 有六十个候选，该选哪个取决于前面是什么 ——
 * 「他___走了」是「已经」，「这首诗的___」是「意境」，「___研究」是「一经」。
 * 词频只能给出**脱离上下文**最常用的那一个。**这才是上下文模型该被考的地方。**
 *
 * 造样本的办法：先把语料用词库最长匹配切成词，建"拼音 → {词: 出现次数}"。
 * 只留**同一拼音下至少两个词都出现过 {@link #MIN_OCCURRENCES} 次以上**的那些串 ——
 * 这些串上，光看词频必然答不全，谁答得对只能靠上文。
 *
 * 报告把样本分成两组分别统计：
 *   · 词频首选的那个词           —— 词频本来就答得对，不说明模型有用
 *   · **不是词频首选的那些词**   —— 这一组才是模型存在的理由
 */
public class HomophoneContextReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int CORPUS_LINES = 20000;
    private static final int MIN_OCCURRENCES = 5;
    private static final int CANDIDATES = 200;
    /** 每个 (拼音, 词) 最多量这么多次 —— 候选计算很贵，够看趋势就行。 */
    private static final int MAX_PER_PAIR = 20;
    /** 每个拼音最多取几个词（按出现次数），免得一个热门拼音刷满样本。 */
    private static final int MAX_WORDS_PER_PINYIN = 3;

    private static final class Tally {
        int total;
        int top1;
        int top3;

        void add(int rank) {
            if (rank < 0) {
                return;
            }
            total++;
            if (rank == 0) {
                top1++;
            }
            if (rank < 3) {
                top3++;
            }
        }

        String line(String title) {
            if (total == 0) {
                return String.format(Locale.US, "  %-22s 没有样本%n", title);
            }
            return String.format(Locale.US, "  %-22s 样本 %5d   第 1 名 %5.1f%%   前 3 %5.1f%%%n",
                    title, total, 100.0 * top1 / total, 100.0 * top3 / total);
        }
    }

    @Test
    public void 同拼音多答案的命中率报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有语料，跳过", new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        List<List<String>> sentences = new ArrayList<>();
        Map<String, Map<String, Integer>> byPinyin = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            int lines = 0;
            while ((line = reader.readLine()) != null && lines++ < CORPUS_LINES) {
                int tab = line.lastIndexOf('\t');
                if (tab < 0 || tab + 1 >= line.length()) {
                    continue;
                }
                String sentence = line.substring(tab + 1).trim();
                if (sentence.length() < 4 || sentence.length() > 60) {
                    continue;
                }
                List<String> words = segment(dict, sentence);
                if (words.size() < 2) {
                    continue;
                }
                sentences.add(words);
                for (String word : words) {
                    if (word.length() < 2 || word.length() > 3) {
                        continue;
                    }
                    String pinyin = pinyinOf(dict, word);
                    if (pinyin == null) {
                        continue;
                    }
                    byPinyin.computeIfAbsent(pinyin, k -> new LinkedHashMap<>())
                            .merge(word, 1, Integer::sum);
                }
            }
        }

        // 只留"至少两个词都出现够多次"的拼音：这种串上，词频必然答不全
        Map<String, List<String>> rivals = new LinkedHashMap<>();
        Map<String, String> favourite = new HashMap<>();
        for (Map.Entry<String, Map<String, Integer>> entry : byPinyin.entrySet()) {
            List<Map.Entry<String, Integer>> list = new ArrayList<>(entry.getValue().entrySet());
            list.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> -e.getValue()));
            if (list.size() < 2 || list.get(1).getValue() < MIN_OCCURRENCES) {
                continue;
            }
            List<String> words = new ArrayList<>();
            for (int i = 0; i < Math.min(MAX_WORDS_PER_PINYIN, list.size()); i++) {
                words.add(list.get(i).getKey());
            }
            rivals.put(entry.getKey(), words);
            favourite.put(entry.getKey(), list.get(0).getKey());
        }

        Tally noContextAll = new Tally();
        Tally noContextOther = new Tally();
        Tally withContextAll = new Tally();
        Tally withContextOther = new Tally();
        List<String> samples = new ArrayList<>();
        Map<String, Integer> used = new HashMap<>();

        for (List<String> words : sentences) {
            for (int i = 1; i < words.size(); i++) {
                String target = words.get(i);
                if (target.length() < 2 || target.length() > 3) {
                    continue;
                }
                String pinyin = pinyinOf(dict, target);
                if (pinyin == null || !rivals.containsKey(pinyin)
                        || !rivals.get(pinyin).contains(target)) {
                    continue;
                }
                boolean isFavourite = target.equals(favourite.get(pinyin));

                String pairKey = pinyin + '|' + target;
                if (used.merge(pairKey, 1, Integer::sum) > MAX_PER_PAIR) {
                    continue;
                }

                engine.setPreviousWord(null);
                int rankPlain = rankOf(engine.candidates(pinyin, CANDIDATES), target);
                engine.setPreviousWord(words.get(i - 1));
                int rankCtx = rankOf(engine.candidates(pinyin, CANDIDATES), target);

                noContextAll.add(rankPlain);
                withContextAll.add(rankCtx);
                if (!isFavourite) {
                    noContextOther.add(rankPlain);
                    withContextOther.add(rankCtx);
                    if (samples.size() < 30) {
                        samples.add(String.format(Locale.US,
                                "  %-14s 上文「%s」 → 想要「%s」（词频首选是「%s」）  纯词频第 %s，带上文第 %s",
                                pinyin, words.get(i - 1), target, favourite.get(pinyin),
                                rankPlain < 0 ? "没有" : String.valueOf(rankPlain + 1),
                                rankCtx < 0 ? "没有" : String.valueOf(rankCtx + 1)));
                    }
                }
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("同拼音多答案的命中率\n");
        report.append("======================\n\n");
        report.append("语料：").append(CORPUS).append('\n');
        report.append("做法：把语料用词库最长匹配切成词，只留「同一个拼音下至少两个词都出现过 ")
                .append(MIN_OCCURRENCES).append(" 次以上」的串；\n");
        report.append("      每一处出现都把**真实的上一个词**当上下文，看想要的那个词排第几。\n\n");
        report.append("可用的拼音 ").append(rivals.size()).append(" 个\n\n");
        report.append("按全部样本算（和旧尺子口径类似，会掩盖问题）：\n");
        report.append(noContextAll.line("纯词频，不喂上文"));
        report.append(withContextAll.line("模型，喂真实上文"));
        report.append('\n');
        report.append("**只看「不是词频首选」的那些词**（模型存在的理由就在这一组）：\n");
        report.append(noContextOther.line("纯词频，不喂上文"));
        report.append(withContextOther.line("模型，喂真实上文"));
        report.append('\n');
        report.append("例子\n");
        report.append("----------------------------------------\n");
        for (String sample : samples) {
            report.append(sample).append('\n');
        }

        Path out = Paths.get("build", "homophone-context-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 同拼音多答案报告见 engine/build/homophone-context-report.txt");
        System.out.print(noContextOther.line("纯词频（非首选）"));
        System.out.print(withContextOther.line("模型（非首选）"));

        assertTrue("样本太少，说明语料或词库有问题", withContextAll.total > 50);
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

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }
}
