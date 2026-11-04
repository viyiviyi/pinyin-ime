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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 扫描模型权重，看字级「第一候选就对」的比例最高能到多少。
 *
 * <p>用户要的是「模型在上下文里猜输入的拼音最可能是哪个字」。现在的排序里模型
 * 那一项的权重是 1.0，这个值是 1.0.78 时代定的，之后模型从 1 层加到了 3 层、
 * 加了顺序精排，从没重新扫过。
 */
public class ModelWeightScanTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";
    private static final int CANDIDATES = 50;
    private static final int CORPUS_LINES = 8000;
    private static final int MAX_PER_CHAR = 4;

    @Test
    public void 扫描模型权重() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        Map<Character, Integer> freq = new HashMap<>();
        List<String> sentences = new ArrayList<>();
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
                if (sentence.length() < 6) {
                    continue;
                }
                sentences.add(sentence);
                for (int i = 0; i < sentence.length(); i++) {
                    char ch = sentence.charAt(i);
                    if (ch >= '\u4e00' && ch <= '\u9fa5') {
                        freq.merge(ch, 1, Integer::sum);
                    }
                }
            }
        }

        List<Character> chars = new ArrayList<>(freq.keySet());
        chars.sort(Comparator.comparingInt((Character c) -> -freq.get(c)));
        List<Character> targets = new ArrayList<>();
        for (char ch : chars) {
            if (targets.size() >= 400) {
                break;
            }
            if (dict.charPinyin(String.valueOf(ch)) != null) {
                targets.add(ch);
            }
        }

        // 先把样本固定下来（同一个上文、同一个字），再对每个权重跑一遍候选
        List<String[]> samples = new ArrayList<>();
        Map<String, Integer> used = new HashMap<>();
        for (String sentence : sentences) {
            for (int i = 1; i < sentence.length(); i++) {
                char target = sentence.charAt(i);
                if (!targets.contains(target)) {
                    continue;
                }
                String pinyin = dict.charPinyin(String.valueOf(target));
                if (pinyin == null) {
                    continue;
                }
                if (used.merge(pinyin + '|' + target, 1, Integer::sum) > MAX_PER_CHAR) {
                    continue;
                }
                samples.add(new String[]{pinyin, String.valueOf(target),
                        String.valueOf(sentence.charAt(i - 1))});
            }
        }

        float[] weights = {0.0f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f};
        StringBuilder report = new StringBuilder();
        report.append("模型权重的字级命中率扫描\n");
        report.append("========================\n\n");
        report.append("样本 ").append(samples.size()).append(" 条，候选池 ")
                .append(CANDIDATES).append(" 条，上文是前一个字。\n\n");
        report.append("  权重    第 1 名    前 3    前 10   平均名次\n");

        for (float weight : weights) {
            engine.setModelWeight(weight);
            int top1 = 0;
            int top3 = 0;
            int top10 = 0;
            double sum = 0;
            int counted = 0;
            for (String[] sample : samples) {
                engine.setPreviousWord(sample[2]);
                List<ImeEngine.Candidate> list = engine.candidates(sample[0], CANDIDATES);
                int rank = -1;
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).word.equals(sample[1])) {
                        rank = i;
                        break;
                    }
                }
                if (rank < 0) {
                    continue;
                }
                counted++;
                if (rank == 0) {
                    top1++;
                }
                if (rank < 3) {
                    top3++;
                }
                if (rank < 10) {
                    top10++;
                }
                sum += rank + 1;
            }
            int total = Math.max(counted, 1);
            report.append(String.format(Locale.US,
                    "  %4.2f   %5.1f%%   %5.1f%%  %5.1f%%   %6.2f%n",
                    weight, 100.0 * top1 / total, 100.0 * top3 / total,
                    100.0 * top10 / total, sum / total));
        }

        Path out = Paths.get("build", "model-weight-scan.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 权重扫描见 engine/build/model-weight-scan.txt");
    }
}
