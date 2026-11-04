package com.dsh.pinyin.engine;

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
 * 导出"上下文 + 候选 + 正确答案"的数据，给训练决策头用。
 *
 * <p>背景：现有排序分的置信度完全没有信息量（ECE 0.2030，分差对错对的 AUC
 * 0.5147，见 CalibrationReportTest）。要回答的问题是：**模型内部表示里到底有没有
 * "这个候选对不对"这个信号，只是现在的打分方式没取出来？**
 *
 * <p>做法：对每条同音字难样本，取候选前 N 个，记录每个候选的
 * 模型对数概率、词频、长度、在候选里的名次，以及"它是不是正确答案"。
 * 后端拿这些特征训一个小分类器，看 top-1 准确率能不能超过现在的 56.9%。
 *
 * <p>导出成 CSV，能被 Python 直接读。
 */
public class CalibrationExportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int CORPUS_LINES = 20000;
    private static final int MIN_OCCURRENCES = 5;
    private static final int CANDIDATES = 400;
    private static final int TOP_N = 20;
    private static final int MAX_PER_PAIR = 20;
    private static final int MAX_WORDS_PER_PINYIN = 3;

    @Test
    public void 导出候选与标签() throws IOException {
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

        StringBuilder csv = new StringBuilder();
        csv.append("sample,rank,word,logProb,wordFreq,len,correct,contextLen\n");
        Map<String, Integer> used = new HashMap<>();
        int sample = 0;
        int rows = 0;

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

                String previous = words.get(i - 1);
                engine.setPreviousWord(previous);
                List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
                if (list.isEmpty()) {
                    continue;
                }

                // 候选内 softmax 的 logits：ImeEngine 的 score 是对数域的总分，
                // 直接当 logits 用（CalibrationReportTest 就是这么算的）
                int n = Math.min(TOP_N, list.size());
                float maxScore = Float.NEGATIVE_INFINITY;
                for (int k = 0; k < n; k++) {
                    maxScore = Math.max(maxScore, list.get(k).score);
                }
                float sumExp = 0f;
                float[] probs = new float[n];
                for (int k = 0; k < n; k++) {
                    probs[k] = (float) Math.exp(list.get(k).score - maxScore);
                    sumExp += probs[k];
                }

                boolean hasCorrect = false;
                for (int k = 0; k < n; k++) {
                    if (list.get(k).word.equals(target)) {
                        hasCorrect = true;
                        break;
                    }
                }
                if (!hasCorrect) {
                    sample++;
                    continue;
                }

                for (int k = 0; k < n; k++) {
                    ImeEngine.Candidate candidate = list.get(k);
                    boolean correct = candidate.word.equals(target);
                    Integer freq = dict.wordFreq(candidate.word);
                    csv.append(String.format(Locale.US, "%d,%d,%s,%.6f,%d,%d,%d,%d%n",
                            sample, k, candidate.word,
                            probs[k] / sumExp,
                            freq == null ? -1 : freq,
                            candidate.word.length(),
                            correct ? 1 : 0,
                            previous.length()));
                    rows++;
                }
                sample++;
            }
        }

        Path out = Paths.get("build", "calibration-data.csv");
        Files.createDirectories(out.getParent());
        Files.write(out, csv.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 导出 " + rows + " 行 / " + sample + " 条样本，见 engine/build/calibration-data.csv");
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
