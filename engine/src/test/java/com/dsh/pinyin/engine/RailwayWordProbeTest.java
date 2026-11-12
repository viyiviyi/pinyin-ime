package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/**
 * 铁路报单里的专业词，用全拼和首字母简拼能不能打出来。
 *
 * <p>要分清三件事：词库里根本没这条；词库有但简拼通路没给；给了但排在第一屏之外。
 */
public class RailwayWordProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final int LIMIT = 300;
    private static final int SCREEN = 12;

    /** 用户那段报单文本里的名词与短语。 */
    private static final String[] WORDS = {
            "机车", "机班", "附挂", "重联", "联挂", "径路", "报单", "乘务员", "编组",
            "无人值守", "摘挂", "补全", "值乘", "动力附挂", "勾选", "区段", "电子报单",
            "值守机车", "工作类型", "那曲", "格尔木", "拉萨", "车号", "调度", "乘务",
            "无人值守机车", "有动力附挂", "无动力附挂", "铁路", "列车", "司机",
            "那曲站", "拉萨站", "格尔木站", "编组站", "缺失径路", "联挂区段",
            "改工作类型", "报单填写", "电子报单填写", "乘务员", "机车处",
    };

    @Test
    public void 专业词的词库与简拼() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        StringBuilder report = new StringBuilder();
        report.append("铁路报单专业词：词库条目 / 全拼 / 首字母简拼\n");
        report.append("========================================\n");
        report.append("简拼=每字声母（zh/ch/sh 只取首字母），全拼=每字全拼直接相连\n\n");
        report.append(String.format(Locale.US, "%-12s %-22s %-8s %-8s %-8s%n",
                "词", "简拼", "词库", "全拼位", "简拼位"));

        int inDict = 0, fullOk = 0, shortOk = 0, neitherWord = 0;
        int total = 0;

        for (String word : WORDS) {
            if (word == null || word.isEmpty()) {
                continue;
            }
            total++;
            boolean has = dict.hasWord(word);
            if (has) {
                inDict++;
            }

            String full = fullPinyin(dict, word);
            String shortKey = initials(dict, word);
            if (full == null || shortKey == null) {
                report.append(String.format(Locale.US, "%-12s %-22s （有字不在词库）%n", word,
                        shortKey == null ? "?" : shortKey));
                if (!has) {
                    neitherWord++;
                }
                continue;
            }

            int fullRank = rankOf(engine, full, word);
            int shortRank = rankOf(engine, shortKey, word);
            if (fullRank >= 0 && fullRank < SCREEN) {
                fullOk++;
            }
            if (shortRank >= 0 && shortRank < SCREEN) {
                shortOk++;
            }
            if (!has) {
                neitherWord++;
            }

            report.append(String.format(Locale.US, "%-12s %-22s %-8s %-8s %-8s%n",
                    word, shortKey, has ? "有" : "无",
                    fullRank < 0 ? "不在" : String.valueOf(fullRank + 1),
                    shortRank < 0 ? "不在" : String.valueOf(shortRank + 1)));
        }

        report.append('\n');
        report.append(String.format(Locale.US,
                "共 %d 个词：词库有条目 %d，全拼进首屏 %d，简拼进首屏 %d，词库没有 %d%n",
                total, inDict, fullOk, shortOk, neitherWord));

        // 简拼打不出来的，把首屏内容打出来看看被什么占了
        report.append('\n');
        report.append("简拼打不出来的词，首屏被谁占着\n");
        report.append("--------------------------------\n");
        for (String word : WORDS) {
            if (word == null || word.isEmpty()) {
                continue;
            }
            String shortKey = initials(dict, word);
            if (shortKey == null) {
                continue;
            }
            List<ImeEngine.Candidate> list = engine.candidates(shortKey, LIMIT);
            int rank = rankOf(engine, shortKey, word);
            if (rank >= 0 && rank < SCREEN) {
                continue;
            }
            StringBuilder screen = new StringBuilder();
            for (int i = 0; i < Math.min(SCREEN, list.size()); i++) {
                if (i > 0) {
                    screen.append(' ');
                }
                screen.append(list.get(i).word);
            }
            report.append(String.format(Locale.US, "%-12s %-18s 首位: %s%n", word, shortKey, screen));
        }

        Path out = Paths.get("build", "railway-word-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/railway-word-probe.txt");
        System.out.println("  词库 " + inDict + " 全拼首屏 " + fullOk + " 简拼首屏 " + shortOk
                + " / " + total);
    }

    private static int rankOf(ImeEngine engine, String input, String word) {
        List<ImeEngine.Candidate> list = engine.candidates(input, LIMIT);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    /** 每字全拼直接相连（用户敲法，不带撇号）。 */
    private static String fullPinyin(PinyinDict dict, String word) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String py = dict.charPinyin(String.valueOf(word.charAt(i)));
            if (py == null) {
                return null;
            }
            sb.append(py);
        }
        return sb.toString();
    }

    /** 每字声母串（zh/ch/sh 取首字母）。 */
    private static String initials(PinyinDict dict, String word) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String py = dict.charPinyin(String.valueOf(word.charAt(i)));
            if (py == null) {
                return null;
            }
            sb.append(py.charAt(0));
        }
        return sb.toString();
    }
}
