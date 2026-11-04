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
 * 给定上文，打一个字的全拼，这个字排第几。
 *
 * <p>用户的原话是「优化模型在上下文里面猜输入的拼音最可能是哪个字」——
 * 这份报告就是这个口径：**输入是一个音节的拼音，候选里全是同音字，看模型能不能
 * 靠上文挑对**。
 *
 * <p>和 {@link HomophoneContextReportTest} 的区别：那个是词级（yijing → 已经／意境／
 * 一经），这个是字级。字级的候选更多（`shi` 有 70 个同音字）、单个字的上下文也
 * 更短，是更难的一档。
 *
 * <p>同时对比"不喂上文"和"喂上文"，差值就是模型在上下文上真正学到的东西。
 */
public class CharContextReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int CORPUS_LINES = 20000;
    private static final int CANDIDATES = 100;
    /** 每个字最多量这么多次，候选计算很贵。 */
    private static final int MAX_PER_CHAR = 6;

    @Test
    public void 字级上下文命中率报告() throws IOException {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        // 语料里每个字的出现次数，用来挑"常用单字"作为样本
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

        // 只量词库里有的、而且有拼音的单字；按语料频次排序，取前 800 个
        List<Character> chars = new ArrayList<>(freq.keySet());
        chars.sort(Comparator.comparingInt((Character c) -> -freq.get(c)));
        List<Character> targets = new ArrayList<>();
        for (char ch : chars) {
            if (targets.size() >= 800) {
                break;
            }
            if (dict.charPinyin(String.valueOf(ch)) != null) {
                targets.add(ch);
            }
        }

        Map<String, Integer> used = new HashMap<>();
        List<int[]> plainRanks = new ArrayList<>();    // {rank, -1 表示不在候选里}
        List<int[]> contextRanks = new ArrayList<>();
        List<String> samples = new ArrayList<>();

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
                String key = pinyin + '|' + target;
                if (used.merge(key, 1, Integer::sum) > MAX_PER_CHAR) {
                    continue;
                }

                engine.setPreviousWord(null);
                int plain = rankOf(engine.candidates(pinyin, CANDIDATES), target);
                engine.setPreviousWord(String.valueOf(sentence.charAt(i - 1)));
                int context = rankOf(engine.candidates(pinyin, CANDIDATES), target);

                plainRanks.add(new int[]{plain});
                contextRanks.add(new int[]{context});
                if (samples.size() < 25 && plain >= 0 && context >= 0 && context < plain) {
                    samples.add(String.format(Locale.US,
                            "  %s(%s) 上文「%s」  不喂上文第 %d，喂上文第 %d",
                            target, pinyin, sentence.charAt(i - 1), plain + 1, context + 1));
                }
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("字级上下文命中率（打一个字的全拼，看这个字排第几）\n");
        report.append("================================================\n\n");
        report.append("样本：语料里最常用的 800 个单字，每个最多量 ").append(MAX_PER_CHAR)
                .append(" 次；候选池 ").append(CANDIDATES).append(" 条。\n");
        report.append("共 ").append(plainRanks.size()).append(" 条样本。\n\n");

        report.append(tally(plainRanks, "不喂上文（纯词频 + 档位）"));
        report.append(tally(contextRanks, "喂上一个字当上文"));
        report.append('\n');
        report.append("例子（喂上文之后名次变好的）：\n");
        for (String sample : samples) {
            report.append(sample).append('\n');
        }

        Path out = Paths.get("build", "char-context-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 字级上下文报告见 engine/build/char-context-report.txt");
        System.out.print("  不喂上文前 10：" + percent(plainRanks, 10) + "%\n");
        System.out.print("  喂上文前 10：" + percent(contextRanks, 10) + "%\n");

        assertTrue("样本太少", plainRanks.size() > 500);
    }

    private static String tally(List<int[]> ranks, String title) {
        int[] limits = {1, 3, 5, 10, 20, 50};
        StringBuilder sb = new StringBuilder();
        sb.append(title).append("：\n");
        int total = 0;
        for (int[] r : ranks) {
            if (r[0] >= 0) {
                total++;
            }
        }
        sb.append(String.format(Locale.US, "  在候选里 %d 条（%.1f%%）%n",
                total, 100.0 * total / Math.max(ranks.size(), 1)));
        for (int limit : limits) {
            sb.append(String.format(Locale.US, "  前 %-2d  %5.1f%%%n", limit, percent(ranks, limit)));
        }
        double sum = 0;
        int counted = 0;
        for (int[] r : ranks) {
            if (r[0] >= 0) {
                sum += r[0] + 1;
                counted++;
            }
        }
        sb.append(String.format(Locale.US, "  平均名次 %.2f%n", sum / Math.max(counted, 1)));
        return sb.toString();
    }

    private static double percent(List<int[]> ranks, int limit) {
        int hit = 0;
        for (int[] r : ranks) {
            if (r[0] >= 0 && r[0] < limit) {
                hit++;
            }
        }
        return 100.0 * hit / Math.max(ranks.size(), 1);
    }

    private static int rankOf(List<ImeEngine.Candidate> list, char target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.length() == 1 && list.get(i).word.charAt(0) == target) {
                return i;
            }
        }
        return -1;
    }
}
