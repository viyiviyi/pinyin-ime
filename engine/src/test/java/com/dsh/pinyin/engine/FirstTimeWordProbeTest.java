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

/** 库外专业词第一次用全拼打，能不能出现在候选里、第几位。 */
public class FirstTimeWordProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[][] CASES = {
            {"机班", "jiban"},
            {"附挂", "fugua"},
            {"重联", "chonglian"},
            {"联挂", "liangua"},
            {"径路", "jinglu"},
            {"报单", "baodan"},
            {"编组", "bianzu"},
            {"摘挂", "zhaigua"},
            {"补全", "buquan"},
            {"值乘", "zhicheng"},
            {"勾选", "gouxuan"},
            {"区段", "quduan"},
            {"车号", "chehao"},
    };

    @Test
    public void 第一次全拼的候选() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("库外专业词第一次用全拼打（请求 300 条）\n");
        report.append("===================================\n\n");

        for (String[] item : CASES) {
            String word = item[0];
            String input = item[1];
            List<ImeEngine.Candidate> list = engine.candidates(input, 300);
            int rank = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(word)) {
                    rank = i;
                    break;
                }
            }
            StringBuilder screen = new StringBuilder();
            for (int i = 0; i < Math.min(12, list.size()); i++) {
                if (i > 0) {
                    screen.append(' ');
                }
                screen.append(list.get(i).word);
            }
            report.append(String.format(Locale.US, "%-6s %-12s 第 %s 位%n", word, input,
                    rank < 0 ? "不在" : String.valueOf(rank + 1)));
            report.append("    首屏: ").append(screen).append('\n');
        }

        Path out = Paths.get("build", "first-time-word-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/first-time-word-probe.txt");
    }
}
