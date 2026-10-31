package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 词库到底收了哪些"字 + 读音"。
 *
 * <p>问题：多音字在非最常用读音下大量打不出来（见 MultiPinyinRankReportTest）。
 * 但 Unihan 里的读音包含古音和生僻读音，不能照单全收。**可靠的口径是看词库自己的
 * 多字词**：一个词条 `yin'hang → 银行` 就是在说「行」在 hang 这个读音下真的被用过。
 *
 * <p>这份探针把两个集合列出来：
 *   - 单字条目里有的读音（打这个字能出候选的）
 *   - 多字词用过、但单字条目里没有的读音（打这个字出不来，但它在词里用过）
 */
public class ReadingCoverageReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    @Test
    public void 词库收录的读音覆盖报告() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        // 1. 单字条目：字 -> 读音集合
        Map<Character, Set<String>> singleReadings = new HashMap<>();
        for (PinyinDict.Entry entry : dict.entries()) {
            if (entry.word.length() != 1) {
                continue;
            }
            singleReadings.computeIfAbsent(entry.word.charAt(0), k -> new HashSet<>())
                    .add(entry.pinyin);
        }

        // 2. 多字词里用过的读音：字 -> 读音 -> 出现次数（按词条数）
        Map<Character, Map<String, Integer>> usedInWords = new LinkedHashMap<>();
        int multiWordCount = 0;
        int alignedCount = 0;
        for (PinyinDict.Entry entry : dict.entries()) {
            if (entry.word.length() < 2) {
                continue;
            }
            multiWordCount++;
            String[] syllables = entry.pinyin.split("'");
            if (syllables.length != entry.word.length()) {
                continue;
            }
            alignedCount++;
            for (int i = 0; i < syllables.length; i++) {
                char ch = entry.word.charAt(i);
                usedInWords.computeIfAbsent(ch, k -> new HashMap<>())
                        .merge(syllables[i], 1, Integer::sum);
            }
        }

        // 3. 找出"词里用过、单字条目没有"的读音
        Map<Character, Map<String, Integer>> missing = new LinkedHashMap<>();
        for (Map.Entry<Character, Map<String, Integer>> entry : usedInWords.entrySet()) {
            char ch = entry.getKey();
            Set<String> known = singleReadings.getOrDefault(ch, new HashSet<>());
            for (Map.Entry<String, Integer> reading : entry.getValue().entrySet()) {
                if (!known.contains(reading.getKey())) {
                    missing.computeIfAbsent(ch, k -> new LinkedHashMap<>())
                            .put(reading.getKey(), reading.getValue());
                }
            }
        }

        int pairs = 0;
        int chars = missing.size();
        for (Map<String, Integer> value : missing.values()) {
            pairs += value.size();
        }

        // 4. 按"在多少词里出现过"排序，常用的那些才是真正该补的
        List<Map.Entry<Character, Map<String, Integer>>> ordered =
                new ArrayList<>(missing.entrySet());
        ordered.sort((a, b) -> Integer.compare(bestCount(b.getValue()), bestCount(a.getValue())));

        StringBuilder report = new StringBuilder();
        report.append("词库收录的读音覆盖\n");
        report.append("==================\n\n");
        report.append("单字条目出现的字：").append(singleReadings.size()).append(" 个\n");
        report.append("多字词：").append(multiWordCount).append(" 条，其中拼音音节数和字数对得上的 ")
                .append(alignedCount).append(" 条\n");
        report.append("**词里用过、但单字条目里没有的读音**：").append(chars)
                .append(" 个字、").append(pairs).append(" 个(字,读音)组合\n\n");
        report.append("按\"被多少个词用过\"排序，前 60 个：\n");
        int shown = 0;
        for (Map.Entry<Character, Map<String, Integer>> entry : ordered) {
            if (shown++ >= 60) {
                break;
            }
            char ch = entry.getKey();
            List<Map.Entry<String, Integer>> readings =
                    new ArrayList<>(entry.getValue().entrySet());
            readings.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < Math.min(3, readings.size()); i++) {
                Map.Entry<String, Integer> r = readings.get(i);
                line.append(String.format(Locale.US, "%s(%d 个词) ", r.getKey(), r.getValue()));
            }
            report.append(String.format(Locale.US, "  %s : %s%n", ch, line.toString().trim()));
        }

        Path out = Paths.get("build", "reading-coverage-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 读音覆盖报告见 engine/build/reading-coverage-report.txt");
    }

    private static int bestCount(Map<String, Integer> readings) {
        int best = 0;
        for (int count : readings.values()) {
            best = Math.max(best, count);
        }
        return best;
    }
}
