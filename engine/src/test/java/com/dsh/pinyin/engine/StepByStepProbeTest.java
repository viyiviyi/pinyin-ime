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
 * 逐字打一个库外专业词，每一步那个字到底能不能选到。
 *
 * <p>用户真实操作是"打全拼、从候选里挑字"。如果中间某个字的候选里根本没有它，
 * 这个词就永远建不起来。这里逐步打印每一步的首屏候选。
 */
public class StepByStepProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 词 → 逐字拼音。 */
    private static final String[][] CASES = {
            {"机班", "ji", "ban"},
            {"附挂", "fu", "gua"},
            {"重联", "chong", "lian"},
            {"联挂", "lian", "gua"},
            {"径路", "jing", "lu"},
            {"报单", "bao", "dan"},
            {"编组", "bian", "zu"},
            {"摘挂", "zhai", "gua"},
            {"值乘", "zhi", "cheng"},
            {"车号", "che", "hao"},
    };

    @Test
    public void 逐字打每一步() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("库外专业词逐字打：每一步那个字在候选里第几位\n");
        report.append("==========================================\n\n");

        for (String[] item : CASES) {
            String word = item[0];
            report.append(String.format(Locale.US, "== %s%n", word));
            // 第一步：完整的整串输入，看第一个字
            String first = String.valueOf(word.charAt(0));
            List<ImeEngine.Candidate> full = engine.candidates(
                    item[1] + item[2], 300);
            int at = indexOf(full, first);
            report.append(String.format(Locale.US,
                    "  整串 %-12s 首字「%s」第 %s 位%n",
                    item[1] + item[2], first, at < 0 ? "不在" : String.valueOf(at + 1)));

            // 第二步：选中第一个字之后，剩下的拼音单独求候选
            List<ImeEngine.Candidate> rest = engine.candidates(item[2], 300);
            String second = String.valueOf(word.charAt(1));
            int at2 = indexOf(rest, second);
            report.append(String.format(Locale.US,
                    "  剩下 %-12s 次字「%s」第 %s 位%n",
                    item[2], second, at2 < 0 ? "不在" : String.valueOf(at2 + 1)));

            // 首屏内容
            StringBuilder screen1 = new StringBuilder();
            for (int i = 0; i < Math.min(8, full.size()); i++) {
                if (i > 0) screen1.append(' ');
                screen1.append(full.get(i).word);
            }
            StringBuilder screen2 = new StringBuilder();
            for (int i = 0; i < Math.min(8, rest.size()); i++) {
                if (i > 0) screen2.append(' ');
                screen2.append(rest.get(i).word);
            }
            report.append("    首屏1: ").append(screen1).append('\n');
            report.append("    首屏2: ").append(screen2).append('\n');
        }

        Path out = Paths.get("build", "step-by-step-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/step-by-step-probe.txt");
    }

    private static int indexOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }
}
