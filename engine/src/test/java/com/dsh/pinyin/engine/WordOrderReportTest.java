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
import java.util.List;
import java.util.Locale;

/**
 * 默认词序的测量尺：**用户打一个真词的拼音，第一名是不是那个真词**。
 *
 * 和 {@link RankingQualityTest} 的分工：那条测的是"整句解码"（长输入、无空格切分），
 * 这条测的是"两三个字的词"—— 也就是日常输入里用得最多的那一档。它要回答的问题
 * 是用户报的那句话：打 `yijing`，摆在前面的到底是词库里的「已经」，还是把
 * 「以」「经」两个字现拼出来（甚至拼成别的东西）的候选。
 *
 * 样本来自 rime 词频表里两三个字的高频词，**并且只保留词库里真有这条
 * （拼音、汉字都对得上）的词**。这样"正确答案在不在候选里"就不受多音字影响：
 * 「银行」的「行」被译成 xing 时词库里根本没有 xing'hang 这条，它不进样本，
 * 而不是被算成一次失败。
 *
 * 它不写"命中率必须多少"式的断言 —— 那个数字是排序质量的函数，钉死了只会在
 * 每次调整排序时变红。断言只钉两件跟排序无关的事：样本够不够、整个候选管线
 * 有没有坏掉。
 */
public class WordOrderReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String ESSAY = "../tools/dict/data/rime-essay.txt";

    /** 每种长度取多少个样本（按词频从高到低）。 */
    private static final int SAMPLE_PER_LEN = 500;
    /** 看前多少个候选。 */
    private static final int CANDIDATES = 120;

    /** 一个样本的测量结果。 */
    private static final class Row {
        String pinyin;
        String target;
        int rank;
        /** 第一名是谁、哪条路来的。 */
        String top1;
        boolean top1Composed;
        boolean top1Decoded;
        boolean top1Half;
    }

    @Test
    public void 常见词默认词序报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有 rime 词频表，跳过", new File(ESSAY).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("常见词默认词序报告\n");
        report.append("==================\n\n");
        report.append("样本：rime 词频表里最常用的二字词/三字词，且词库里真有这条（拼音与汉字都对得上）。\n");
        report.append("做法：逐字取词库单字主音拼成全拼，敲进引擎，看真词排第几、第一名是谁。\n");
        report.append("“组合”= 把几段词接起来拼出的候选（词库里没有这个词）；“解码”= 字格整句；\n");
        report.append("“半截”= 拼音没打完的候选。\n\n");

        List<Row> all = new ArrayList<>();
        for (int len = 2; len <= 3; len++) {
            List<String> samples = loadSamples(len);
            Assume.assumeTrue("样本不足，跳过", !samples.isEmpty());
            List<Row> rows = measure(engine, samples);
            all.addAll(rows);
            report.append(describe(len + " 字词", rows));
            report.append('\n');
        }

        // 最该看的一段：真词在候选里、却没排第一，而且第一名是现拼出来的东西。
        List<Row> squeezed = new ArrayList<>();
        for (Row row : all) {
            if (row.rank > 0 && (row.top1Composed || row.top1Half)) {
                squeezed.add(row);
            }
        }
        report.append("被现拼出来的候选压住前 60 例（真词排名 > 1）\n");
        report.append("--------------------------------------\n");
        for (int i = 0; i < squeezed.size() && i < 60; i++) {
            Row row = squeezed.get(i);
            report.append(String.format(Locale.US, "  %-24s 真词 %-8s 第 %d 名   第一名：%s%s%n",
                    row.pinyin, row.target, row.rank, row.top1,
                    row.top1Decoded ? "（解码）" : (row.top1Composed ? "（组合）" : "（半截）")));
        }
        report.append('\n');
        report.append("真词压根不在前 ").append(CANDIDATES).append(" 名里的前 40 例\n");
        report.append("--------------------------------------\n");
        int missing = 0;
        for (Row row : all) {
            if (row.rank < 0 && missing < 40) {
                report.append(String.format(Locale.US, "  %-24s 真词 %-8s   第一名：%s%n",
                        row.pinyin, row.target, row.top1));
                missing++;
            }
        }

        Path out = Paths.get("build", "word-order-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 常见词默认词序报告见 engine/build/word-order-report.txt");
        System.out.println("  样本 " + all.size() + "，被现拼候选压住 " + squeezed.size());

        ReportSummary summary = summarize(all);
        assertTrue("样本太少，说明词库或词频表有问题", all.size() > 200);
        assertTrue("真词几乎全被挤掉，候选管线多半坏了", summary.top10Percent > 50.0);
    }

    private static final class ReportSummary {
        double top10Percent;
    }

    private static ReportSummary summarize(List<Row> rows) {
        ReportSummary summary = new ReportSummary();
        int top10 = 0;
        for (Row row : rows) {
            if (row.rank >= 0 && row.rank < 10) {
                top10++;
            }
        }
        summary.top10Percent = rows.isEmpty() ? 0 : 100.0 * top10 / rows.size();
        return summary;
    }

    /** 量一批样本。 */
    private List<Row> measure(ImeEngine engine, List<String> samples) {
        List<Row> rows = new ArrayList<>();
        for (String target : samples) {
            String pinyin = canonicalPinyin(engine.dict(), target);
            if (pinyin == null) {
                continue;
            }
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
            if (list.isEmpty()) {
                continue;
            }
            Row row = new Row();
            row.pinyin = pinyin;
            row.target = target;
            row.rank = rankOf(list, target);
            ImeEngine.Candidate top = list.get(0);
            row.top1 = top.word;
            row.top1Composed = top.composed && !top.decoded;
            row.top1Decoded = top.decoded;
            row.top1Half = !top.complete;
            rows.add(row);
        }
        return rows;
    }

    /**
     * 从 rime 词频表里挑某长度的常见词，**只留词库里真有这条的**。
     *
     * 判定用的是"拼音与汉字都对得上"而不是"汉字在词库里"：前者顺带把多音字
     * 打不出来的样本挡在门外（「银行」按主音译成 xing'hang，词库里没有这条）。
     */
    private List<String> loadSamples(int length) throws IOException {
        List<String[]> candidates = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(ESSAY), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0) {
                    continue;
                }
                String word = line.substring(0, tab).trim();
                if (word.length() != length || !isAllHanzi(word)) {
                    continue;
                }
                int freq;
                try {
                    freq = Integer.parseInt(line.substring(tab + 1).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                candidates.add(new String[]{word, String.valueOf(freq)});
            }
        }
        candidates.sort(Comparator.comparingInt((String[] row) -> -Integer.parseInt(row[1])));

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        List<String> out = new ArrayList<>();
        for (String[] row : candidates) {
            String word = row[0];
            String pinyin = canonicalPinyin(dict, word);
            if (pinyin == null) {
                continue;
            }
            if (!dict.hasExact(pinyin, word)) {
                continue;
            }
            out.add(word);
            if (out.size() >= SAMPLE_PER_LEN) {
                break;
            }
        }
        return out;
    }

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isAllHanzi(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '\u4e00' || c > '\u9fff') {
                return false;
            }
        }
        return true;
    }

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

    private static String describe(String title, List<Row> rows) {
        int total = rows.size();
        int top1 = 0;
        int top3 = 0;
        int top5 = 0;
        int top10 = 0;
        int absent = 0;
        int byComposed = 0;
        int byDecoded = 0;
        int byHalf = 0;
        for (Row row : rows) {
            if (row.rank < 0) {
                absent++;
                continue;
            }
            if (row.rank == 0) {
                top1++;
            }
            if (row.rank < 3) {
                top3++;
            }
            if (row.rank < 5) {
                top5++;
            }
            if (row.rank < 10) {
                top10++;
            }
            if (row.rank > 0) {
                if (row.top1Decoded) {
                    byDecoded++;
                } else if (row.top1Composed) {
                    byComposed++;
                } else if (row.top1Half) {
                    byHalf++;
                }
            }
        }
        if (total == 0) {
            return title + "：没有样本\n";
        }
        return String.format(Locale.US,
                "%s（样本 %d）%n"
                        + "  真词第一名 %5.1f%%   前 3 %5.1f%%   前 5 %5.1f%%   前 10 %5.1f%%   不在候选 %d%n"
                        + "  真词没排第一时，第一名是：组合 %d 例、解码 %d 例、半截 %d 例%n",
                title, total, 100.0 * top1 / total, 100.0 * top3 / total,
                100.0 * top5 / total, 100.0 * top10 / total, absent,
                byComposed, byDecoded, byHalf);
    }
}
