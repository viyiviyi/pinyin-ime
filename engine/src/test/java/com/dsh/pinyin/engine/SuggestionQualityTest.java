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
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * 联想质量的客观评估。
 *
 * 联想是"给定上一个词，猜下一个词"，正好可以用真实语料当标准答案：语料里
 * 相邻的两个词就是一对，把前一个喂给引擎，看后一个在不在联想的前几位。
 *
 * 结果分两组报，这两组的难度完全不是一个量级：
 *
 *   模型词表内 —— 目标词模型见过，模型的对数概率能用上，这一组看的是模型本身。
 *   模型词表外 —— 目标词压根不在那五千词里（「天气」「世界」这类日常词全都在
 *                 这一组，因为词表是按法律语料词频选的）。它们没有模型分可用，
 *                 只能靠词频和用户学习。这一组看的是"候选池开得够不够大"。
 *
 * 出厂模型没有用户的任何学习数据，所以真实使用时这两组都会更好。
 */
public class SuggestionQualityTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../../bounded-memory-lm/data/corpus/law.txt";

    private static final int CORPUS_CHARS = 1_500_000;
    /** 每一组最多评估多少个词对。 */
    private static final int MAX_SAMPLES = 1500;
    /** 看前多少名。联想摆出来的就是这个量级。 */
    private static final int DEPTH = 10;
    /** 模拟连续联想跑多少步，切成几段看趋势。 */
    private static final int SIM_STEPS = 4000;
    private static final int SIM_SEGMENTS = 4;

    private static final class Report {
        int total;
        /** 连前 DEPTH 位都没进的。它们也是样本，不能从总数里漏掉 ——
         *  漏掉的话"前 10 命中率"会永远显示 100%。 */
        int missed;
        int top1;
        int top3;
        int top5;
        int top10;
        double averageRank;

        double percent(int hit) {
            return total == 0 ? 0 : 100.0 * hit / total;
        }
    }

    private static int rankOf(List<ImeEngine.Suggestion> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    private static List<String> segment(String run, Set<String> vocabulary) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < run.length()) {
            String hit = null;
            for (int size = Math.min(4, run.length() - i); size >= 2; size--) {
                String piece = run.substring(i, i + size);
                if (vocabulary.contains(piece)) {
                    hit = piece;
                    break;
                }
            }
            if (hit == null) {
                hit = run.substring(i, i + 1);
            }
            out.add(hit);
            i += hit.length();
        }
        return out;
    }

    @Test
    public void 评估下一个词的联想排名() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有语料，跳过", new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        Set<String> known = new HashSet<>();
        for (PinyinDict.Entry entry : engine.dict().entries()) {
            known.add(entry.word);
        }
        List<String> corpusWords = readCorpusWords(known);

        // 纯词频基线：模型权重压到 0，联想就退化成"把最高频的词摆出来"
        engine.setSuggestModelWeight(0f);
        Report plainIn = evaluate(engine, corpusWords, true);
        Report plainOut = evaluate(engine, corpusWords, false);

        float[] weights = {0.5f, 1f, 2f, 4f, 8f};
        Report[] inVocab = new Report[weights.length];
        Report[] outVocab = new Report[weights.length];
        for (int i = 0; i < weights.length; i++) {
            engine.setSuggestModelWeight(weights[i]);
            inVocab[i] = evaluate(engine, corpusWords, true);
            outVocab[i] = evaluate(engine, corpusWords, false);
        }
        engine.setSuggestModelWeight(ImeEngine.DEFAULT_SUGGEST_MODEL_WEIGHT);

        StringBuilder report = new StringBuilder();
        report.append("联想质量\n");
        report.append("========\n\n");
        report.append("拿真实语料的词序列当标准答案：给定前一个词，看后一个词在不在联想的")
                .append("前 ").append(DEPTH).append(" 位。\n");
        report.append("语料：").append(CORPUS).append("\n");
        report.append("评估的是出厂模型（没有任何用户学习数据）\n\n");

        report.append("【第一组】目标词在模型词表内（模型能给它打分）\n\n");
        report.append(describe("纯词频（模型权重 0）", plainIn));
        report.append('\n');
        report.append(table(weights, inVocab));
        report.append('\n');

        report.append("【第二组】目标词不在模型词表内（只能靠词频和用户学习）\n\n");
        report.append(describe("纯词频（模型权重 0）", plainOut));
        report.append('\n');
        report.append(table(weights, outVocab));
        report.append('\n');
        report.append("第二组全是 0 不是坏了，是这件事在这儿本来就做不到：出厂状态下，\n");
        report.append("这些词既拿不到模型分（模型没见过它们），词频又排在几千名开外\n");
        report.append("（词表本来就是按词频选的，它们在词表外说明词频更低），没有任何依据\n");
        report.append("能把它们推上来。它们要靠用户自己打过才会出现 —— 见学习曲线那份报告。\n");

        Path out = Paths.get("build", "suggestion-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 联想评估报告见 engine/build/suggestion-report.txt");

        assertTrue("评估样本太少，说明语料或词表有问题", plainIn.total + plainOut.total > 100);
        int best = indexOf(weights, ImeEngine.DEFAULT_SUGGEST_MODEL_WEIGHT);
        assertTrue("默认权重下，词表内的联想不该比纯词频还差",
                inVocab[best].top1 >= plainIn.top1);
    }

    /**
     * 连续联想到底有没有用 —— 这一条用"边打边学"来回答。
     *
     * 模拟用户一个词一个词地往下打：每打一个词，就用它当前的上文问一次联想，
     * 看真实的下一个词排在第几位；然后把这个词"上屏"（也就是点掉），账本记一笔。
     * 把整个过程切成几段，看命中率是怎么随着使用往上走的。
     *
     * 跑两组对照，因为这两路信号的失效方式完全不同：
     *   带模型   —— 模型每次上屏都在线更新，用久了可能被自己的反馈带偏；
     *   压到 0   —— 只剩词频和硬账本，纯粹检验"记住用户打过的词对"够不够用。
     * 分不清是哪一边的问题，调参就是瞎调。
     */
    @Test
    public void 连续联想会越用越准() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有语料，跳过", new File(CORPUS).exists());

        ImeEngine noLearning;
        ImeEngine byLedger;
        ImeEngine byBoth;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            noLearning = ImeEngine.create(dictIn, modelIn, false);
        }
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            byLedger = ImeEngine.create(dictIn, modelIn, false);
        }
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            byBoth = ImeEngine.create(dictIn, modelIn, false);
        }

        Set<String> known = new HashSet<>();
        for (PinyinDict.Entry entry : noLearning.dict().entries()) {
            known.add(entry.word);
        }
        List<String[]> pairs = buildPairs(readCorpusWords(known), noLearning.vocabulary());

        Curve baseline = simulate(noLearning, pairs, 0f, false);
        Curve ledgerOnly = simulate(byLedger, pairs, 0f, true);
        Curve withModel = simulate(byBoth, pairs, ImeEngine.DEFAULT_SUGGEST_MODEL_WEIGHT, true);

        StringBuilder report = new StringBuilder();
        report.append("连续联想的学习曲线\n");
        report.append("====================\n\n");
        report.append("照着语料取真实的「上一个词 → 下一个词」配对，随机打乱后依次过一遍：\n");
        report.append("每一步先用当前上文问一次联想，看真实的下一词排第几；然后把它上屏，账本记一笔。\n");
        report.append("切成 ").append(SIM_SEGMENTS).append(" 段看趋势。\n\n");
        report.append("为什么要把配对打乱：语料是沿着一份份文书铺开的，前后段的用词差别很大，\n");
        report.append("按顺序切段的话，段与段之间根本没法比 —— 一开始就是这么写的，结果最后一段\n");
        report.append("的命中率断崖式下跌，差点被当成学习机制出了问题。打乱之后各段难度一致，\n");
        report.append("曲线的涨落才真的反映学习效果。\n\n");
        report.append(describeCurve("【对照】完全不学习", baseline));
        report.append('\n');
        report.append(describeCurve("只用词频 + 硬账本（模型权重 0）", ledgerOnly));
        report.append('\n');
        report.append(describeCurve("词频 + 硬账本 + 在线模型", withModel));

        Path out = Paths.get("build", "suggestion-curve-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 联想学习曲线见 engine/build/suggestion-curve-report.txt");

        int last = SIM_SEGMENTS - 1;
        assertTrue("模拟样本太少", ledgerOnly.total[0] > 50 && ledgerOnly.total[last] > 50);
        assertTrue(String.format(Locale.US,
                        "用得越久联想该越准（第 1 段 %.1f%% → 最后一段 %.1f%%）",
                        ledgerOnly.percentTop1(0), ledgerOnly.percentTop1(last)),
                ledgerOnly.percentTop1(last) > ledgerOnly.percentTop1(0));
        assertTrue(String.format(Locale.US,
                        "加上在线模型之后不该比只用账本还差（%.1f%% vs %.1f%%）",
                        withModel.percentTop1(last), ledgerOnly.percentTop1(last)),
                withModel.percentTop1(last) >= ledgerOnly.percentTop1(last) - 2.0);
    }

    /** 把语料里相邻的词配成对，再打乱 —— 各段难度一致，才比得出学习效果。 */
    private static List<String[]> buildPairs(List<String> words, Vocabulary vocab) {
        List<String[]> pairs = new ArrayList<>();
        for (int i = 1; i < words.size(); i++) {
            String previous = words.get(i - 1);
            String target = words.get(i);
            // 上文得能拆成字表里的字，模型才有上下文可用；这是联想的适用场景
            if (!vocab.covers(previous) || previous.equals(target)) {
                continue;
            }
            pairs.add(new String[]{previous, target});
        }
        Collections.shuffle(pairs, new Random(20240303L));
        return pairs;
    }

    private static final class Curve {
        final int[] total = new int[SIM_SEGMENTS];
        final int[] top1 = new int[SIM_SEGMENTS];
        final int[] top3 = new int[SIM_SEGMENTS];
        int pairs;

        double percentTop1(int segment) {
            return total[segment] == 0 ? 0 : 100.0 * top1[segment] / total[segment];
        }

        double percentTop3(int segment) {
            return total[segment] == 0 ? 0 : 100.0 * top3[segment] / total[segment];
        }
    }

    private Curve simulate(ImeEngine engine, List<String[]> pairs, float modelWeight,
                           boolean learn) {
        engine.setSuggestModelWeight(modelWeight);
        Curve curve = new Curve();
        int steps = 0;

        for (String[] pair : pairs) {
            if (steps >= SIM_STEPS) {
                break;
            }
            String previous = pair[0];
            String target = pair[1];
            engine.setPreviousWord(previous);
            int rank = rankOf(engine.suggestions(DEPTH), target);

            int segment = Math.min(SIM_SEGMENTS - 1, steps * SIM_SEGMENTS / SIM_STEPS);
            curve.total[segment]++;
            if (rank == 0) {
                curve.top1[segment]++;
            }
            if (rank >= 0 && rank < 3) {
                curve.top3[segment]++;
            }

            if (learn) {
                // 用户把这个词打上屏了（命中与否都一样）—— 账本就记下这一对
                engine.commitSuggestion(target);
            }
            steps++;
        }
        curve.pairs = engine.learning().pairEntries();
        return curve;
    }

    private static String describeCurve(String title, Curve curve) {
        StringBuilder sb = new StringBuilder();
        sb.append(title).append('\n');
        sb.append("  段      样本      第 1 名      前 3\n");
        for (int s = 0; s < SIM_SEGMENTS; s++) {
            sb.append(String.format(Locale.US, "  第 %d 段  %6d    %7.1f%%   %7.1f%%%n",
                    s + 1, curve.total[s], curve.percentTop1(s), curve.percentTop3(s)));
        }
        sb.append("  词对表条目：").append(curve.pairs).append('\n');
        return sb.toString();
    }

    private static String table(float[] weights, Report[] reports) {
        StringBuilder sb = new StringBuilder();
        sb.append("模型权重扫描\n");
        sb.append("  权重      第 1 名      前 3       前 5       前 10      未进前 10\n");
        for (int i = 0; i < weights.length; i++) {
            Report r = reports[i];
            sb.append(String.format(Locale.US,
                    "  %-5.1f   %7.1f%%   %7.1f%%   %7.1f%%   %7.1f%%   %8.1f%%%n",
                    weights[i], r.percent(r.top1), r.percent(r.top3),
                    r.percent(r.top5), r.percent(r.top10),
                    100.0 * r.missed / Math.max(1, r.total)));
        }
        return sb.toString();
    }

    private static int indexOf(float[] values, float target) {
        int best = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < values.length; i++) {
            float diff = Math.abs(values[i] - target);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    private List<String> readCorpusWords(Set<String> known) throws IOException {
        List<String> words = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            char[] buffer = new char[65536];
            StringBuilder text = new StringBuilder();
            int read;
            while (text.length() < CORPUS_CHARS && (read = reader.read(buffer)) > 0) {
                text.append(buffer, 0, read);
            }

            StringBuilder run = new StringBuilder();
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c >= '\u4e00' && c <= '\u9fff') {
                    run.append(c);
                } else {
                    if (run.length() >= 2) {
                        words.addAll(segment(run.toString(), known));
                    }
                    run.setLength(0);
                }
            }
        }
        return words;
    }

    /**
     * @param targetInVocab true 只看"目标词在模型词表里"的样本，false 只看不在的
     */
    private Report evaluate(ImeEngine engine, List<String> words, boolean targetInVocab) {
        Report report = new Report();
        Vocabulary vocab = engine.vocabulary();
        double rankSum = 0;

        // 上文得能拆成字表里的字，模型才有上下文可用 —— 这条两组都一样。
        for (int i = 1; i < words.size() && report.total < MAX_SAMPLES; i++) {
            String previous = words.get(i - 1);
            String target = words.get(i);
            if (!vocab.covers(previous) || previous.equals(target)) {
                continue;
            }
            if (vocab.covers(target) != targetInVocab) {
                continue;
            }
            engine.setPreviousWord(previous);
            List<ImeEngine.Suggestion> list = engine.suggestions(DEPTH);
            int rank = rankOf(list, target);
            report.total++;
            if (rank < 0) {
                report.missed++;
                continue;
            }
            rankSum += rank;
            if (rank == 0) {
                report.top1++;
            }
            if (rank < 3) {
                report.top3++;
            }
            if (rank < 5) {
                report.top5++;
            }
            if (rank < 10) {
                report.top10++;
            }
        }
        report.averageRank = report.total == 0 ? 0 : rankSum / report.total;
        return report;
    }

    private static String describe(String title, Report r) {
        if (r.total == 0) {
            return title + "：没有样本\n";
        }
        return String.format(Locale.US,
                "%s%n  样本 %d，其中 %d 个（%.1f%%）连前 %d 位都没进%n"
                        + "  第 1 名 %5.1f%%   前 3 %5.1f%%   前 5 %5.1f%%   前 10 %5.1f%%%n"
                        + "  平均排名 %.2f（只算进了前 %d 位的）%n",
                title, r.total, r.missed, 100.0 * r.missed / Math.max(1, r.total), DEPTH,
                r.percent(r.top1), r.percent(r.top3), r.percent(r.top5), r.percent(r.top10),
                r.averageRank, DEPTH);
    }
}
