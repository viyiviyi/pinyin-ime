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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 决策头的置信度在真实输入上的表现。
 *
 * <p>验两件事：
 * 1. Java 侧的 {@link DecisionHead} 和 Python 训练时算出来的一致（ECE 应该在
 *    0.03 到 0.05 之间，不能差一个量级 —— 差了就说明特征或标准化对不上）。
 * 2. 按不同阈值自动上屏，各会接受多少、错多少。这是"高置信度自动上屏"
 *    能开多大口的依据。
 */
public class ConfidenceReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int CORPUS_LINES = 20000;
    private static final int MIN_OCCURRENCES = 5;
    private static final int CANDIDATES = 30;
    private static final int MAX_PER_PAIR = 20;
    private static final int MAX_WORDS_PER_PINYIN = 3;
    private static final int BUCKETS = 10;

    @Test
    public void 决策头置信度报告() throws IOException {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(CORPUS).exists());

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

        Map<String, List<String>> rivals = new LinkedHashMap<>();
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
        }

        List<float[]> samples = new ArrayList<>();   // {置信度, 是否对}
        Map<String, Integer> used = new LinkedHashMap<>();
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
                String pairKey = pinyin + '|' + target;
                if (used.merge(pairKey, 1, Integer::sum) > MAX_PER_PAIR) {
                    continue;
                }
                engine.setPreviousWord(words.get(i - 1));
                List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
                if (list.isEmpty()) {
                    continue;
                }
                boolean correct = list.get(0).word.equals(target);
                samples.add(new float[]{engine.lastConfidence(), correct ? 1f : 0f});
            }
        }

        int correct = 0;
        double confidenceSum = 0;
        double[] bucketConfidence = new double[BUCKETS];
        int[] bucketCount = new int[BUCKETS];
        int[] bucketCorrect = new int[BUCKETS];
        for (float[] sample : samples) {
            float confidence = sample[0];
            boolean hit = sample[1] == 1f;
            if (hit) {
                correct++;
            }
            confidenceSum += confidence;
            int bucket = Math.min(BUCKETS - 1, Math.max(0, (int) (confidence * BUCKETS)));
            bucketConfidence[bucket] += confidence;
            bucketCount[bucket]++;
            if (hit) {
                bucketCorrect[bucket]++;
            }
        }
        int total = samples.size();
        double accuracy = (double) correct / Math.max(total, 1);
        double averageConfidence = confidenceSum / Math.max(total, 1);
        double ece = 0;
        for (int b = 0; b < BUCKETS; b++) {
            if (bucketCount[b] == 0) {
                continue;
            }
            double bucketAccuracy = (double) bucketCorrect[b] / bucketCount[b];
            double bucketAvg = bucketConfidence[b] / bucketCount[b];
            ece += ((double) bucketCount[b] / total) * Math.abs(bucketAccuracy - bucketAvg);
        }

        StringBuilder report = new StringBuilder();
        report.append("决策头的置信度（Java 侧实测）\n");
        report.append("============================\n\n");
        report.append("样本：同音字难样本 ").append(total).append(" 条。\n");
        report.append(String.format(Locale.US,
                "准确率 %.1f%%   平均置信度 %.1f%%   差值 %+.1f 个百分点   ECE %.4f%n%n",
                accuracy * 100, averageConfidence * 100,
                (averageConfidence - accuracy) * 100, ece));

        report.append("按置信度分桶\n");
        report.append("  区间        样本   实际准确率   平均置信度\n");
        for (int b = 0; b < BUCKETS; b++) {
            if (bucketCount[b] == 0) {
                continue;
            }
            report.append(String.format(Locale.US, "  %.1f - %.1f  %4d     %5.1f%%      %5.1f%%%n",
                    b / (double) BUCKETS, (b + 1) / (double) BUCKETS, bucketCount[b],
                    100.0 * bucketCorrect[b] / bucketCount[b],
                    100.0 * bucketConfidence[b] / bucketCount[b]));
        }
        report.append('\n');

        report.append("不同阈值下自动上屏的效果\n");
        report.append("  阈值   自动接受     其中错的     放弃\n");
        double[] thresholds = {0.80, 0.85, 0.90, 0.95, 0.98, 0.99};
        for (double threshold : thresholds) {
            int accept = 0;
            int bad = 0;
            for (float[] sample : samples) {
                if (sample[0] >= threshold) {
                    accept++;
                    if (sample[1] != 1f) {
                        bad++;
                    }
                }
            }
            report.append(String.format(Locale.US, "  %.2f   %4d (%.1f%%)   %4d (%.1f%%)   %4d%n",
                    threshold, accept, 100.0 * accept / total,
                    bad, 100.0 * bad / Math.max(accept, 1), total - accept));
        }

        Path out = Paths.get("build", "confidence-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 置信度报告见 engine/build/confidence-report.txt");
        System.out.print("  ECE " + String.format(Locale.US, "%.4f", ece)
                + "，准确率 " + String.format(Locale.US, "%.1f%%", accuracy * 100) + "\n");

        assertTrue("样本太少", total > 200);
        assertTrue("ECE 应该明显好于现有排序分的 0.2030，实测 " + ece, ece < 0.10);
    }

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
}
