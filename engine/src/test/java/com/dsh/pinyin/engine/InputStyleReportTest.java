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
 * 四种打法的命中率尺子。
 *
 * 用户报的是"完整或不完整的拼音都很难准确地打出需要的词"。只测全拼的那把尺子
 * （{@link WordOrderReportTest}）看不出这句话指的是哪种打法，所以这里把日常真会
 * 用到的四种都量一遍：
 *
 * <pre>
 *   全拼   zhongguo
 *   简拼   zg            每个音节都只打首字母
 *   混拼   zhongg        第一个音节打全，其余打首字母
 *   半截   zhonggu       全拼少打最后一个字母
 * </pre>
 *
 * 样本还是 rime 词频表里最常用的二字/三字词，只留词库里真有这条（拼音和汉字
 * 都对得上）的，免得把多音字算成失败。
 *
 * 只出报告，不写"命中率必须多少"的断言 —— 那个数字会随每次调排序而变。
 */
public class InputStyleReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String ESSAY = "../tools/dict/data/rime-essay.txt";

    private static final int SAMPLE_PER_LEN = 300;
    private static final int CANDIDATES = 200;

    /** 一种打法的统计。 */
    private static final class Tally {
        final String name;
        int total;
        int top1;
        int top3;
        int top5;
        int top10;
        int absent;
        /** 真词没排第一时，第一名是什么路数（用来定位病灶）。 */
        final List<String> squeezed = new ArrayList<>();

        Tally(String name) {
            this.name = name;
        }

        void add(int rank, String input, String target, String topWord, String topTag) {
            total++;
            if (rank < 0) {
                absent++;
                if (squeezed.size() < 25) {
                    squeezed.add(String.format(Locale.US,
                            "  %-22s → %-10s 真词不在候选里   第一名：%s", input, target, topWord));
                }
                return;
            }
            if (rank == 0) {
                top1++;
            }
            if (rank < 3) {
                top3++;
            }
            if (rank < 5) {
                top5++;
            }
            if (rank < 10) {
                top10++;
            }
            if (rank > 0 && squeezed.size() < 25) {
                squeezed.add(String.format(Locale.US,
                        "  %-22s → %-10s 第 %-4d 第一名：%s%s", input, target, rank + 1, topWord, topTag));
            }
        }

        String summary() {
            if (total == 0) {
                return name + "：没有样本\n";
            }
            return String.format(Locale.US,
                    "%-6s 样本 %4d   第 1 名 %5.1f%%   前 3 %5.1f%%   前 5 %5.1f%%   前 10 %5.1f%%   不在候选 %d%n",
                    name, total, 100.0 * top1 / total, 100.0 * top3 / total,
                    100.0 * top5 / total, 100.0 * top10 / total, absent);
        }
    }

    @Test
    public void 四种打法的命中率报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有 rime 词频表，跳过", new File(ESSAY).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        List<String> samples = new ArrayList<>();
        for (int len = 2; len <= 3; len++) {
            samples.addAll(loadSamples(len));
        }

        Tally full = new Tally("全拼");
        Tally brief = new Tally("简拼");
        Tally mixed = new Tally("混拼");
        Tally half = new Tally("半截");

        for (String word : samples) {
            String pinyin = canonicalPinyin(engine.dict(), word);
            if (pinyin == null) {
                continue;
            }
            String[] parts = pinyin.split("'");
            String flat = pinyin.replace("'", "");
            if (flat.length() < 3) {
                continue;
            }
            measure(engine, full, flat, word);
            measure(engine, brief, initials(parts), word);
            measure(engine, mixed, parts[0] + initialsOf(parts, 1), word);
            measure(engine, half, flat.substring(0, flat.length() - 1), word);
        }

        StringBuilder report = new StringBuilder();
        report.append("四种打法的命中率报告\n");
        report.append("======================\n\n");
        report.append("样本：rime 词频表里最常用的二字词/三字词，且词库里真有这条。\n");
        report.append("四种打法：全拼 / 简拼（每音节首字母）/ 混拼（首音节全拼＋其余首字母）/ 半截（全拼少一个字母）。\n");
        report.append("“第 1 名”= 敲进去之后目标词就摆在第一个。\n\n");
        report.append("样本总数 ").append(samples.size()).append('\n').append('\n');
        for (Tally tally : new Tally[]{full, brief, mixed, half}) {
            report.append(tally.summary());
        }
        for (Tally tally : new Tally[]{brief, mixed, half}) {
            report.append('\n');
            report.append(tally.name).append("：真词没排第一的例子\n");
            report.append("----------------------------------------\n");
            for (String line : tally.squeezed) {
                report.append(line).append('\n');
            }
        }

        Path out = Paths.get("build", "input-style-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 四种打法的命中率报告见 engine/build/input-style-report.txt");
        for (Tally tally : new Tally[]{full, brief, mixed, half}) {
            System.out.print("  " + tally.summary());
        }

        assertTrue("样本太少，说明词库或词频表有问题", samples.size() > 200);
    }

    private static void measure(ImeEngine engine, Tally tally, String input, String target) {
        List<ImeEngine.Candidate> list = engine.candidates(input, CANDIDATES);
        if (list.isEmpty()) {
            return;
        }
        int rank = -1;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(target)) {
                rank = i;
                break;
            }
        }
        ImeEngine.Candidate top = list.get(0);
        String tag = top.decoded ? "（解码）" : (top.composed ? "（组合）"
                : (!top.complete ? "（半截）" : (top.fuzzy ? "（容错）" : "")));
        tally.add(rank, input, target, top.word, tag);
    }

    private static String initials(String[] parts) {
        return initialsOf(parts, 0);
    }

    private static String initialsOf(String[] parts, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < parts.length; i++) {
            if (!parts[i].isEmpty()) {
                sb.append(parts[i].charAt(0));
            }
        }
        return sb.toString();
    }

    /** 从 rime 词频表里挑某长度的常见词，只留词库里真有这条的。 */
    private static List<String> loadSamples(int length) throws IOException {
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
}
