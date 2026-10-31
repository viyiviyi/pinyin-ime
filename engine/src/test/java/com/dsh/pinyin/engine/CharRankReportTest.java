package com.dsh.pinyin.engine;

import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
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
import java.util.TreeMap;

/**
 * 每个单字在**它自己那个全拼**下的默认名次。
 *
 * <p>用户报的是「经常出现翻十几页选一个字」。十几页按每页 12 个算，名次在 120 以后。
 * 这份报告就是找出到底是哪些字排在那里、它们是不是在常用字表里、那个拼音下面到底
 * 堆了多少同音字。
 *
 * <p>做法按**拼音**分组，一个拼音只调一次 {@code candidates}：同一个拼音下的所有
 * 单字本来就在同一张候选表里，分开调等于把同一份结果算几十遍。
 *
 * <p>口径是"没有用户学习、没有上文、只敲一个完整拼音"，和 CommonCharRankTest 一致。
 */
public class CharRankReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    /** 候选池上限。翻十几页也就这个量级，再往后没有意义。 */
    private static final int CANDIDATES = 400;

    @Test
    public void 单字默认名次报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        // 词库里所有单字，按拼音分组
        Map<String, List<String>> charsByPinyin = new TreeMap<>();
        for (PinyinDict.Entry entry : dict.entries()) {
            if (entry.word.length() != 1) {
                continue;
            }
            charsByPinyin.computeIfAbsent(entry.pinyin, k -> new ArrayList<>()).add(entry.word);
        }

        Map<Character, Integer> rankOf = new HashMap<>();
        Map<Character, String> pinyinOf = new HashMap<>();
        Map<String, Integer> poolOf = new HashMap<>();
        Map<String, Integer> singleCharCountOf = new HashMap<>();

        for (Map.Entry<String, List<String>> group : charsByPinyin.entrySet()) {
            String pinyin = group.getKey();
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
            poolOf.put(pinyin, list.size());
            singleCharCountOf.put(pinyin, group.getValue().size());

            Map<String, Integer> positionOf = new HashMap<>();
            for (int i = 0; i < list.size(); i++) {
                positionOf.putIfAbsent(list.get(i).word, i);
            }
            for (String ch : group.getValue()) {
                Integer position = positionOf.get(ch);
                if (position == null) {
                    continue;
                }
                rankOf.put(ch.charAt(0), position);
                pinyinOf.put(ch.charAt(0), pinyin);
            }
        }

        int total = rankOf.size();
        int[] buckets = new int[7];
        String[] bucketNames = {"第 1", "前 3", "前 10", "前 30", "前 100", "前 200", "200 以后"};
        for (int rank : rankOf.values()) {
            if (rank == 0) {
                buckets[0]++;
            }
            if (rank < 3) {
                buckets[1]++;
            }
            if (rank < 10) {
                buckets[2]++;
            }
            if (rank < 30) {
                buckets[3]++;
            }
            if (rank < 100) {
                buckets[4]++;
            }
            if (rank < 200) {
                buckets[5]++;
            } else {
                buckets[6]++;
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("每个单字在它自己那个全拼下的默认名次\n");
        report.append("====================================\n\n");
        report.append("口径：没有用户学习、没有上文、只敲一个完整拼音，候选池上限 ")
                .append(CANDIDATES).append("。\n\n");
        report.append("词库里有拼音的单字一共 ").append(total).append(" 个，")
                .append(charsByPinyin.size()).append(" 个拼音。\n\n");
        report.append("名次分布：\n");
        for (int i = 0; i < buckets.length; i++) {
            report.append(String.format(Locale.US, "  %-10s %5d 个  %5.1f%%%n",
                    bucketNames[i], buckets[i], 100.0 * buckets[i] / Math.max(total, 1)));
        }
        report.append('\n');

        // 排得最靠后的 60 个字
        List<Map.Entry<Character, Integer>> worst = new ArrayList<>(rankOf.entrySet());
        worst.sort(Comparator.comparingInt((Map.Entry<Character, Integer> e) -> -e.getValue()));
        report.append("排得最靠后的 60 个字：\n");
        int shown = 0;
        for (Map.Entry<Character, Integer> entry : worst) {
            if (shown++ >= 60) {
                break;
            }
            char ch = entry.getKey();
            int rank = entry.getValue();
            String pinyin = pinyinOf.get(ch);
            int hot = CommonChars.hotIndex(ch);
            report.append(String.format(Locale.US,
                    "  %s(%s) 第 %d 位   常用字表里%s，这个拼音下共 %d 个单字、候选池 %d 条%n",
                    ch, pinyin, rank + 1,
                    hot < 0 ? "**没有**" : ("第 " + (hot + 1) + " 个"),
                    singleCharCountOf.getOrDefault(pinyin, 0),
                    poolOf.getOrDefault(pinyin, 0)));
        }
        report.append('\n');

        // 同音字最多的拼音
        List<Map.Entry<String, Integer>> crowded = new ArrayList<>(singleCharCountOf.entrySet());
        crowded.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> -e.getValue()));
        report.append("同音字最多的 20 个拼音：\n");
        shown = 0;
        for (Map.Entry<String, Integer> entry : crowded) {
            if (shown++ >= 20) {
                break;
            }
            report.append(String.format(Locale.US, "  %-12s %3d 个单字，候选池 %d 条%n",
                    entry.getKey(), entry.getValue(), poolOf.getOrDefault(entry.getKey(), 0)));
        }

        Path out = Paths.get("build", "char-rank-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 单字默认名次报告见 engine/build/char-rank-report.txt");
        System.out.print("  200 名以后的字：" + buckets[6] + " 个\n");

        assertTrue("词库里该有不少单字", total > 1000);
    }
}
