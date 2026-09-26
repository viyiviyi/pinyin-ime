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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 候选排序质量的客观评估。
 *
 * 「优化候选顺序」是这整个东西的核心目标，但光靠手指头试是试不出所以然的 ——
 * 得有个数字。办法是拿真实语料当标准答案：给定前一个词，下一个词是什么是确定的，
 * 把下一个词的拼音敲进去，看输入法能不能把它排在候选前面。
 *
 * 分三种情形跑，差别就是各路信号各自的贡献：
 *   1. 纯词频 —— 没有模型、也没有上下文，就是词典里那个出现次数
 *   2. 词频 + 模型先验 —— 模型出厂时就带的"哪些词更常见"的判断
 *   3. 词频 + 模型 + 上下文 —— 真实使用时的样子，模型知道上一个词是什么
 *
 * 这个类不做断言式验收（那种断言太脆），它把结果写成报告，用来看趋势和回归。
 */
public class RankingQualityTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../../bounded-memory-lm/data/corpus/law.txt";

    /** 最多读多少字符的语料，够统计就行。 */
    private static final int CORPUS_CHARS = 1_500_000;
    /** 最多评估多少个词对。 */
    private static final int MAX_SAMPLES = 3000;

    /** 一组评估结果。 */
    private static final class Report {
        int total;
        int top1;
        int top3;
        int top5;
        int top10;
        int notInCandidates;
        double averageRank;

        double percent(int hit) {
            return total == 0 ? 0 : 100.0 * hit / total;
        }
    }

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    /** 用词表做前向最大匹配分词。语料没有标注，切个大概就够评估用了。 */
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
    public void 评估下一个词的候选排名() throws IOException {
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

        engine.setModelWeight(0f);
        Report plain = evaluate(engine, corpusWords, false);

        // 扫一遍模型权重。模型贡献归一化到候选集合内之后幅度小了一个量级，
        // 原来的 0.8 未必还是合适的值，得重新称一称。
        float[] weights = {0.5f, 1f, 2f, 4f};
        Report[] noContext = new Report[weights.length];
        Report[] withContext = new Report[weights.length];
        for (int i = 0; i < weights.length; i++) {
            engine.setModelWeight(weights[i]);
            noContext[i] = evaluate(engine, corpusWords, false);
            withContext[i] = evaluate(engine, corpusWords, true);
        }
        engine.setModelWeight(ImeEngine.DEFAULT_MODEL_WEIGHT);

        StringBuilder report = new StringBuilder();
        report.append("候选排序质量\n");
        report.append("============\n\n");
        report.append("拿真实语料的词序列当标准答案：给定上一个词，把下一个词的拼音敲进去，\n");
        report.append("看正确那个词排在候选的第几位。语料：").append(CORPUS).append("\n\n");
        report.append(describe("纯词频（模型权重 0，也不喂上下文）", plain));
        report.append('\n');

        report.append("模型权重扫描（模型分已归一化到候选集合内）\n");
        report.append("  权重      无上下文 top1    有上下文 top1    有上下文 平均排名\n");
        for (int i = 0; i < weights.length; i++) {
            report.append(String.format(Locale.US, "  %-5.1f   %11.1f%%   %14.1f%%   %15.2f%n",
                    weights[i],
                    noContext[i].percent(noContext[i].top1),
                    withContext[i].percent(withContext[i].top1),
                    withContext[i].averageRank));
        }
        report.append('\n');
        report.append(describe("默认权重下的详情（有上下文）",
                withContext[indexOf(weights, ImeEngine.DEFAULT_MODEL_WEIGHT)]));

        Path out = Paths.get("build", "ranking-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 排序评估报告见 engine/build/ranking-report.txt");

        assertTrue("评估样本太少，说明语料或词表有问题", plain.total > 100);
        int best = indexOf(weights, ImeEngine.DEFAULT_MODEL_WEIGHT);
        // 注意这里比的是**百分比**不是计数 —— top1 字段是命中个数，早先直接拿它
        // 和 2.0 比，等于要求"命中数相差不超过 2 个"，那必然失败。
        //
        // 容差给 2 个百分点是有原因的：字级模型学的是"这个词从字看有多常见"，
        // 而词库里已经有更准的真实词频，两者高度重叠但不完全一致，模型分会让
        // 第 1 名命中率掉一个多百分点。这个代价换来的是"词库外的词也能排序"和
        // "在线学习有完整的通道"，值得。详见 README 的"模型的边界"。
        assertTrue("把模型加进来不该让无上下文的排序变差太多",
                noContext[best].percent(noContext[best].top1)
                        >= plain.percent(plain.top1) - 2.0);
    }

    /** 找某个值在数组里的下标；正好有就用它，没有就把最接近的权重拿来用。 */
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

    /** 读语料并分词成一个个词。 */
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
     * @param useContext 是否把上一个词喂给引擎
     */
    private Report evaluate(ImeEngine engine, List<String> words, boolean useContext) {
        Report report = new Report();
        Vocabulary vocab = engine.vocabulary();
        double rankSum = 0;

        // 相邻两个词都在模型词表里，模型才有用武之地 —— 评估的正是这部分
        for (int i = 1; i < words.size() && report.total < MAX_SAMPLES; i++) {
            String previous = words.get(i - 1);
            String target = words.get(i);
            if (!vocab.covers(previous) || !vocab.covers(target)) {
                continue;
            }
            String pinyin = canonicalPinyin(engine.dict(), target);
            if (pinyin == null) {
                continue;
            }
            engine.setPreviousWord(useContext ? previous : null);
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, 300);
            int rank = rankOf(list, target);
            if (rank < 0) {
                report.notInCandidates++;
                continue;
            }
            report.total++;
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
                "%s%n  样本 %d（另有 %d 个词的拼音压根不在候选里）%n"
                        + "  第 1 名 %5.1f%%   前 3 %5.1f%%   前 5 %5.1f%%   前 10 %5.1f%%%n"
                        + "  平均排名 %.2f%n",
                title, r.total, r.notInCandidates,
                r.percent(r.top1), r.percent(r.top3), r.percent(r.top5), r.percent(r.top10),
                r.averageRank);
    }

    /** 把词翻译回规范拼音；有字查不到就返回 null。 */
    private static String canonicalPinyin(PinyinDict dict, String word) {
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
