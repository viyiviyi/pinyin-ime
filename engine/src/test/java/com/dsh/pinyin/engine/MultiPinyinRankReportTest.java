package com.dsh.pinyin.engine;

import static org.junit.Assert.assertTrue;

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
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 多音字在"非最常用读音"下的名次。
 *
 * <p>用户报「翻十几页选一个字」。全拼单字的整体分布其实不差（最差 109 位，而且
 * 排在那里的是麂、鲚、笄这类生僻字），所以真正要怀疑的是**多音字**：词库给每个字
 * 只记一个最常用读音，用户按第二个读音打时，这个字可能被挤到很后面。
 *
 * <p>数据源是 Unihan 的 kHanyuPinyin（一个字的全部读音），对照词库的
 * charPinyin（最常用读音）。
 */
public class MultiPinyinRankReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String UNIHAN =
            "C:/apps/dsh_workspace/bounded-memory-lm/data/Unihan_Readings.txt";
    private static final int CANDIDATES = 400;

    @Test
    public void 多音字次读音的名次报告() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue("没有 Unihan 数据，跳过", new File(UNIHAN).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        // 1. 从 Unihan 读每个字的全部读音
        Map<Character, List<String>> allReadings = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(UNIHAN), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#") || !line.contains("\tkHanyuPinyin\t")) {
                    continue;
                }
                int tab = line.indexOf('\t');
                String code = line.substring(2, tab);
                char ch;
                try {
                    ch = (char) Integer.parseInt(code, 16);
                } catch (NumberFormatException e) {
                    continue;
                }
                String value = line.substring(line.lastIndexOf('\t') + 1);
                Set<String> readings = new LinkedHashSet<>();
                for (String piece : value.split("[ ,:]+")) {
                    String plain = stripTones(piece.trim());
                    if (plain.matches("[a-z]+")) {
                        readings.add(plain);
                    }
                }
                if (readings.size() > 1) {
                    allReadings.put(ch, new ArrayList<>(readings));
                }
            }
        }

        // 2. 只保留词库里真的有的单字
        Map<Character, String> mainReading = new LinkedHashMap<>();
        for (PinyinDict.Entry entry : dict.entries()) {
            if (entry.word.length() != 1) {
                continue;
            }
            Character ch = entry.word.charAt(0);
            if (allReadings.containsKey(ch)) {
                mainReading.put(ch, entry.pinyin);
            }
        }

        // 3. 收集要查的 (拼音)，每个拼音只调一次 candidates
        Set<String> pinyins = new LinkedHashSet<>();
        for (Map.Entry<Character, String> entry : mainReading.entrySet()) {
            pinyins.add(entry.getValue());
            pinyins.addAll(allReadings.get(entry.getKey()));
        }
        Map<String, Map<String, Integer>> rankByPinyin = new HashMap<>();
        for (String pinyin : pinyins) {
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
            Map<String, Integer> position = new HashMap<>();
            for (int i = 0; i < list.size(); i++) {
                position.putIfAbsent(list.get(i).word, i);
            }
            rankByPinyin.put(pinyin, position);
        }

        // 4. 主读音 vs 次读音
        int mainTotal = 0;
        int mainTop10 = 0;
        int mainTop30 = 0;
        int secondTotal = 0;
        int secondTop10 = 0;
        int secondTop30 = 0;
        int secondMissing = 0;
        List<String> worst = new ArrayList<>();
        Map<Character, Integer> worstRank = new HashMap<>();

        for (Map.Entry<Character, String> entry : mainReading.entrySet()) {
            char ch = entry.getKey();
            String main = entry.getValue();
            Integer mainPos = rankByPinyin.get(main).get(String.valueOf(ch));
            if (mainPos != null) {
                mainTotal++;
                if (mainPos < 10) {
                    mainTop10++;
                }
                if (mainPos < 30) {
                    mainTop30++;
                }
            }
            for (String reading : allReadings.get(ch)) {
                if (reading.equals(main)) {
                    continue;
                }
                Integer pos = rankByPinyin.get(reading).get(String.valueOf(ch));
                secondTotal++;
                if (pos == null) {
                    secondMissing++;
                    worstRank.putIfAbsent(ch, Integer.MAX_VALUE);
                    continue;
                }
                if (pos < 10) {
                    secondTop10++;
                }
                if (pos < 30) {
                    secondTop30++;
                }
                worstRank.merge(ch, pos, Math::max);
            }
        }

        List<Map.Entry<Character, Integer>> ordered = new ArrayList<>(worstRank.entrySet());
        ordered.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        for (Map.Entry<Character, Integer> entry : ordered) {
            if (worst.size() >= 40) {
                break;
            }
            char ch = entry.getKey();
            int rank = entry.getValue();
            worst.add(String.format(Locale.US, "  %s  最差名次 %s  （常用字表里%s）",
                    ch, rank == Integer.MAX_VALUE ? "**根本不在候选里**" : String.valueOf(rank + 1),
                    CommonChars.hotIndex(ch) < 0 ? "没有" : "有"));
        }

        StringBuilder report = new StringBuilder();
        report.append("多音字在非最常用读音下的名次\n");
        report.append("=========================\n\n");
        report.append("数据源：Unihan kHanyuPinyin（字的全部读音）+ 词库 charPinyin（最常用读音）。\n");
        report.append("口径：没有用户学习、没有上文、只敲一个完整拼音，候选池上限 ")
                .append(CANDIDATES).append("。\n\n");
        report.append("词库里能找到的多音字 ").append(mainReading.size()).append(" 个。\n\n");
        report.append(String.format(Locale.US, "最常用读音：%d 次，第 1 名 %.1f%%，前 10 %.1f%%，前 30 %.1f%%%n",
                mainTotal,
                100.0 * mainTop10 / Math.max(mainTotal, 1),
                100.0 * mainTop10 / Math.max(mainTotal, 1),
                100.0 * mainTop30 / Math.max(mainTotal, 1)));
        report.append(String.format(Locale.US, "非最常用读音：%d 次，前 10 %.1f%%，前 30 %.1f%%，其中 %d 次这个字根本没进候选%n",
                secondTotal,
                100.0 * secondTop10 / Math.max(secondTotal, 1),
                100.0 * secondTop30 / Math.max(secondTotal, 1),
                secondMissing));
        report.append('\n');
        report.append("在次读音下名次最差的 40 个字：\n");
        for (String line : worst) {
            report.append(line).append('\n');
        }

        Path out = Paths.get("build", "multi-pinyin-rank-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 多音字报告见 engine/build/multi-pinyin-rank-report.txt");
        System.out.print("  次读音前 30：" + (secondTotal == 0 ? 0 : 100 * secondTop30 / secondTotal) + "%\n");

        assertTrue("该有不少多音字", mainReading.size() > 100);
    }

    private static String stripTones(String pinyin) {
        String decomposed = Normalizer.normalize(pinyin, Normalizer.Form.NFD);
        return decomposed.replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }
}
