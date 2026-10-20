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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 联想（打完一个词之后猜下一个词）的命中率。
 *
 * <p>现在这条路的分数是三样拼的：词库词频、应用内词频、用户打过的词对。
 * **一步都没走模型** —— 这是它和"猜下一个字"最大的区别，也是这条路的短板：
 * 词频只知道"哪个词常见"，不知道"这个词后面通常接什么"。
 *
 * <p>尺子只量一件事：给定上一句/上一个词，真实的下一个词排在联想列表第几。
 * 现在量的是**没有学习数据的冷启动基线**（新引擎、账本为空），
 * 这样后面的模型改动带来的增量才有干净的对照。
 */
public class SuggestionProbeReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int MAX_LINES = 4000;
    private static final int MIN_OCCURRENCES = 3;
    private static final int LIMIT = 2000;

    @Test
    public void 联想的冷启动命中率报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有语料，跳过", new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        // 句内相邻词对：上一句/上一个词 → 下一个词。这是联想最常被用到的场合。
        List<String[]> pairs = new ArrayList<>();
        Map<String, Map<String, Integer>> seen = new LinkedHashMap<>();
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
                List<String> words = segment(dict, sentence);
                for (int i = 0; i + 1 < words.size(); i++) {
                    String a = words.get(i);
                    String b = words.get(i + 1);
                    if (a.length() < 2 || a.length() > 3
                            || b.length() < 2 || b.length() > 3) {
                        continue;
                    }
                    seen.computeIfAbsent(a, k -> new LinkedHashMap<>()).merge(b, 1, Integer::sum);
                }
            }
        }

        // 只留"下一个词足够集中"的词对：答对是有意义的，随机猜不算
        for (Map.Entry<String, Map<String, Integer>> entry : seen.entrySet()) {
            List<Map.Entry<String, Integer>> list = new ArrayList<>(entry.getValue().entrySet());
            list.sort((x, y) -> Integer.compare(y.getValue(), x.getValue()));
            if (list.isEmpty() || list.get(0).getValue() < MIN_OCCURRENCES) {
                continue;
            }
            pairs.add(new String[]{entry.getKey(), list.get(0).getKey()});
        }

        int total = 0;
        int top1 = 0;
        int top3 = 0;
        int top10 = 0;
        int top100 = 0;
        int anywhere = 0;
        List<String> samples = new ArrayList<>();
        for (String[] pair : pairs) {
            if (total >= 400) {
                break;
            }
            engine.setPreviousWord(pair[0]);
            List<ImeEngine.Suggestion> list = engine.suggestions(LIMIT);
            int rank = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(pair[1])) {
                    rank = i;
                    break;
                }
            }
            total++;
            if (rank == 0) {
                top1++;
            }
            if (rank >= 0 && rank < 3) {
                top3++;
            }
            if (rank >= 0 && rank < 10) {
                top10++;
            }
            if (rank >= 0 && rank < 100) {
                top100++;
            }
            if (rank >= 0) {
                anywhere++;
            }
            if (rank != 0 && samples.size() < 20) {
                samples.add(String.format(Locale.US,
                        "  上文「%s」 → 想要「%s」  排第 %s", pair[0], pair[1],
                        rank < 0 ? "池子里没有" : String.valueOf(rank + 1)));
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("联想的冷启动命中率\n");
        report.append("==================\n\n");
        report.append("语料：").append(CORPUS).append('\n');
        report.append("做法：用词库最长匹配切词，取句内相邻词对（上一个词 → 下一个词），\n");
        report.append("      只留「下一个词出现至少 ").append(MIN_OCCURRENCES)
                .append(" 次」的词对；新引擎、账本为空，量的是纯词频基线。\n\n");
        report.append(String.format(Locale.US,
                "  样本 %d   第 1 名 %.1f%%   前 3 %.1f%%   前 10 %.1f%%   "
                        + "前 100 %.1f%%   池子里有 %.1f%%%n",
                total, 100.0 * top1 / total, 100.0 * top3 / total, 100.0 * top10 / total,
                100.0 * top100 / total, 100.0 * anywhere / total));
        report.append('\n').append("答不对的例子\n");
        report.append("----------------------------------------\n");
        for (String sample : samples) {
            report.append(sample).append('\n');
        }

        Path out = Paths.get("build", "suggestion-cold-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 联想基线报告见 engine/build/suggestion-cold-report.txt");
        System.out.printf(Locale.US, "联想 样本 %d 第1名 %.1f%% 前3 %.1f%% 前10 %.1f%%%n",
                total, 100.0 * top1 / total, 100.0 * top3 / total, 100.0 * top10 / total);

        assertTrue("样本太少，说明语料或词库有问题", total > 50);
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
}
