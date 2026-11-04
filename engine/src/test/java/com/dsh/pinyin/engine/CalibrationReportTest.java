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
 * 候选排序的置信度校准报告。
 *
 * <p>这是"借鉴 Jev"的第一步，不需要训练：先量清楚**现在的排序分到底有多可信**。
 * Jev 那类决策模型真正超出语言模型的地方不是排序更准，而是它给出的是**校准过的**
 * 概率 —— 说 90% 的时候真有 90% 是对的。有了这个数才谈得上"高置信度自动上屏"。
 *
 * <p>做法：拿同音字难样本（同一个拼音下有好几个都常见的词，答案只能靠上文），
 * 对每个样本取前 {@link #TOP} 个候选，在候选内做 softmax 得到"top1 的置信度"，
 * 再按 10 个桶算 ECE = Σ (桶占比 × |桶准确率 − 桶平均置信度|)。
 *
 * <p>同时试温度缩放：`softmax(score / T)`，在**一半样本上拟合 T**，在另一半上评估。
 * 温度缩放只有一个参数，不需要重训模型。
 */
public class CalibrationReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int CORPUS_LINES = 20000;
    private static final int MIN_OCCURRENCES = 5;
    /** 只取前这么多个候选来比。20 个已经超出第一屏，再往后几乎不会选。 */
    private static final int TOP = 20;
    private static final int MAX_PER_PAIR = 20;
    private static final int MAX_WORDS_PER_PINYIN = 3;
    private static final int BUCKETS = 10;

    /** 一条样本：两件事——正确答案在候选里排第几，以及那 20 个候选的分数。 */
    private static final class Sample {
        float[] scores;
        /** 正确答案在 scores 里的下标；不在前 TOP 个里时是 -1。 */
        int correctIndex;

        private float[] probabilities(float temperature) {
            int best = 0;
            for (int i = 1; i < scores.length; i++) {
                if (scores[i] > scores[best]) {
                    best = i;
                }
            }
            float[] out = new float[scores.length];
            double sum = 0;
            for (int i = 0; i < scores.length; i++) {
                out[i] = (float) Math.exp((scores[i] - scores[best]) / temperature);
                sum += out[i];
            }
            for (int i = 0; i < out.length; i++) {
                out[i] /= sum;
            }
            return out;
        }

        /** top1 的置信度。 */
        float confidence(float temperature) {
            int best = 0;
            for (int i = 1; i < scores.length; i++) {
                if (scores[i] > scores[best]) {
                    best = i;
                }
            }
            return probabilities(temperature)[best];
        }

        boolean correctIsTop1() {
            return correctIndex == 0;
        }

        /**
         * 交叉熵：正确答案那个候选的对数概率。
         *
         * <p>**必须用正确答案的概率，不能用 top1 的概率。** 第一版写成了"top1 对就
         * 拿 top1 的置信度、top1 错就固定罚 0.01"，于是温度只受正确样本影响 ——
         * 拟合出来 T = 0.60（越自信越好），而校准反而更差（ECE 0.203 → 0.269）。
         * 正确答案的概率才同时惩罚"猜错"和"过度自信"两件事。
         */
        float nll(float temperature) {
            float probability = correctIndex >= 0
                    ? probabilities(temperature)[correctIndex] : 1e-4f;
            return (float) -Math.log(Math.max(probability, 1e-6));
        }
    }

    @Test
    public void 候选排序置信度校准报告() throws IOException {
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

        List<Sample> samples = new ArrayList<>();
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
                List<ImeEngine.Candidate> list = engine.candidates(pinyin, TOP);
                if (list.isEmpty()) {
                    continue;
                }
                Sample sample = new Sample();
                sample.scores = new float[list.size()];
                sample.correctIndex = -1;
                for (int k = 0; k < list.size(); k++) {
                    sample.scores[k] = list.get(k).score;
                    if (list.get(k).word.equals(target)) {
                        sample.correctIndex = k;
                    }
                }
                samples.add(sample);
            }
        }

        // 用一半样本拟合温度，另一半评估
        List<Sample> fit = new ArrayList<>();
        List<Sample> eval = new ArrayList<>();
        for (int i = 0; i < samples.size(); i++) {
            (i % 2 == 0 ? fit : eval).add(samples.get(i));
        }

        float bestT = 1f;
        double bestNll = Double.MAX_VALUE;
        for (float t = 0.6f; t <= 8.01f; t += 0.05f) {
            double sum = 0;
            for (Sample sample : fit) {
                sum += sample.nll(t);
            }
            double nll = sum / Math.max(fit.size(), 1);
            if (nll < bestNll) {
                bestNll = nll;
                bestT = t;
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("候选排序的置信度校准\n");
        report.append("====================\n\n");
        report.append("样本：同音字难样本 ").append(samples.size()).append(" 条（同一个拼音下至少两个词都常见过 ")
                .append(MIN_OCCURRENCES).append(" 次，答案只能靠上文）。\n");
        report.append("做法：取前 ").append(TOP).append(" 个候选，在候选内做 softmax 得到 top1 的置信度；\n");
        report.append("      ECE 按 ").append(BUCKETS).append(" 个桶算，每桶加权 |准确率 − 平均置信度|。\n\n");
        report.append("拟合集 ").append(fit.size()).append(" 条，评估集 ").append(eval.size()).append(" 条。\n\n");

        for (float t : new float[]{1f, bestT}) {
            report.append(String.format(Locale.US, "温度 T = %.2f%s%n", t,
                    t == 1f ? "（不做校准）" : "（拟合出来的最优值）"));
            appendMetrics(report, eval, t);
            report.append('\n');
        }

        report.append("按置信度分桶（T = ").append(String.format(Locale.US, "%.2f", bestT)).append("）\n");
        appendBuckets(report, eval, bestT);

        // 分数到底有没有区分度：按 top1 和第二名的分差分桶，看准确率是不是单调上升。
        // 温度缩放只能改整体偏移，救不了"高置信度也不更准"。
        report.append('\n');
        report.append("按 top1 与第二名的分差分桶（T = 1.00）\n");
        report.append("  分差区间          样本   实际准确率\n");
        double[] edges = {0, 0.5, 1, 2, 4, 8, 16, 32, Double.MAX_VALUE};
        int[] counts = new int[edges.length - 1];
        int[] hits = new int[edges.length - 1];
        for (Sample sample : eval) {
            float first = Float.NEGATIVE_INFINITY;
            float second = Float.NEGATIVE_INFINITY;
            for (float score : sample.scores) {
                if (score > first) {
                    second = first;
                    first = score;
                } else if (score > second) {
                    second = score;
                }
            }
            double margin = first - second;
            int bucket = edges.length - 2;
            for (int i = 0; i < edges.length - 1; i++) {
                if (margin >= edges[i] && margin < edges[i + 1]) {
                    bucket = i;
                    break;
                }
            }
            counts[bucket]++;
            if (sample.correctIsTop1()) {
                hits[bucket]++;
            }
        }
        for (int b = 0; b < counts.length; b++) {
            if (counts[b] == 0) {
                continue;
            }
            double upper = edges[b + 1] == Double.MAX_VALUE ? 999.0 : edges[b + 1];
            report.append(String.format(Locale.US, "  %.1f - %.1f          %4d     %5.1f%%%n",
                    edges[b], upper, counts[b], 100.0 * hits[b] / counts[b]));
        }

        // AUC：拿"top1 与第二名的分差"当预测分，能多好地区分"top1 对"和"top1 错"。
        // 0.5 等于瞎猜；分差要是连 AUC 都上不去，那它根本不携带"我对不对"的信息。
        report.append('\n');
        report.append(String.format(Locale.US, "分差对「top1 对不对」的 AUC：%.4f%n",
                aucOfMargin(eval)));
        report.append("（0.5 = 和瞎猜一样，0.7 以上才算有预测力）\n");

        Path out = Paths.get("build", "calibration-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 置信度校准报告见 engine/build/calibration-report.txt");
        System.out.print("  样本 " + samples.size() + " 条，最优 T = " + String.format(Locale.US, "%.2f", bestT) + "\n");

        assertTrue("样本太少，说明语料或词库有问题", samples.size() > 200);
    }

    private static void appendMetrics(StringBuilder report, List<Sample> eval, float temperature) {
        int correct = 0;
        double confidenceSum = 0;
        for (Sample sample : eval) {
            if (sample.correctIsTop1()) {
                correct++;
            }
            confidenceSum += sample.confidence(temperature);
        }
        double accuracy = (double) correct / Math.max(eval.size(), 1);
        double averageConfidence = confidenceSum / Math.max(eval.size(), 1);
        double ece = ece(eval, temperature);
        report.append(String.format(Locale.US,
                "  准确率 %.1f%%   平均置信度 %.1f%%   差值 %+.1f 个百分点   ECE %.4f%n",
                accuracy * 100, averageConfidence * 100,
                (averageConfidence - accuracy) * 100, ece));
    }

    /**
     * 用"top1 与第二名的分差"当预测分，算它能多好地区分「top1 对」和「top1 错」。
     *
     * <p>做法是标准的 Mann-Whitney：所有正负样本两两比较，预测分更高的那一对赢。
     * 样本量六千多，直接两两比是 3000 × 3000 = 900 万次，够快。
     */
    private static double aucOfMargin(List<Sample> eval) {
        List<Double> positive = new ArrayList<>();
        List<Double> negative = new ArrayList<>();
        for (Sample sample : eval) {
            float first = Float.NEGATIVE_INFINITY;
            float second = Float.NEGATIVE_INFINITY;
            for (float score : sample.scores) {
                if (score > first) {
                    second = first;
                    first = score;
                } else if (score > second) {
                    second = score;
                }
            }
            double margin = first - second;
            (sample.correctIsTop1() ? positive : negative).add(margin);
        }
        if (positive.isEmpty() || negative.isEmpty()) {
            return 0.5;
        }
        double wins = 0;
        for (double good : positive) {
            for (double bad : negative) {
                if (good > bad) {
                    wins += 1;
                } else if (good == bad) {
                    wins += 0.5;
                }
            }
        }
        return wins / ((double) positive.size() * negative.size());
    }

    private static double ece(List<Sample> eval, float temperature) {
        double[] confidenceSum = new double[BUCKETS];
        int[] count = new int[BUCKETS];
        int[] correct = new int[BUCKETS];
        for (Sample sample : eval) {
            float confidence = sample.confidence(temperature);
            int bucket = Math.min(BUCKETS - 1, (int) (confidence * BUCKETS));
            confidenceSum[bucket] += confidence;
            count[bucket]++;
            if (sample.correctIsTop1()) {
                correct[bucket]++;
            }
        }
        double ece = 0;
        int total = eval.size();
        for (int b = 0; b < BUCKETS; b++) {
            if (count[b] == 0) {
                continue;
            }
            double accuracy = (double) correct[b] / count[b];
            double confidence = confidenceSum[b] / count[b];
            ece += ((double) count[b] / total) * Math.abs(accuracy - confidence);
        }
        return ece;
    }

    private static void appendBuckets(StringBuilder report, List<Sample> eval, float temperature) {
        double[] confidenceSum = new double[BUCKETS];
        int[] count = new int[BUCKETS];
        int[] correct = new int[BUCKETS];
        for (Sample sample : eval) {
            float confidence = sample.confidence(temperature);
            int bucket = Math.min(BUCKETS - 1, (int) (confidence * BUCKETS));
            confidenceSum[bucket] += confidence;
            count[bucket]++;
            if (sample.correctIsTop1()) {
                correct[bucket]++;
            }
        }
        report.append("  置信度区间        样本   实际准确率   平均置信度   差\n");
        for (int b = 0; b < BUCKETS; b++) {
            if (count[b] == 0) {
                continue;
            }
            double accuracy = (double) correct[b] / count[b];
            double confidence = confidenceSum[b] / count[b];
            report.append(String.format(Locale.US, "  %.1f - %.1f        %4d     %5.1f%%      %5.1f%%    %+5.1f%n",
                    b / (double) BUCKETS, (b + 1) / (double) BUCKETS, count[b],
                    accuracy * 100, confidence * 100, (accuracy - confidence) * 100));
        }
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
