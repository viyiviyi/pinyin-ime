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
 * 用户真实会怎么打一个词库里没有的专业词。三种打法分开量：
 *
 * <ol>
 *   <li><b>分两次打</b>：先打 ji 选「机」，再打 ban 选「班」；</li>
 *   <li><b>一次打完逐字选</b>：打 jiban，先选「机」（吃掉 ji），再选「班」；</li>
 *   <li><b>整词上屏</b>：从候选里直接选「机班」（但候选里根本没有它）。</li>
 * </ol>
 *
 * 每种打法重复多次，然后看下次简拼 jb 能不能出「机班」。
 */
public class HowUserTypesProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    @Test
    public void 三种打法能不能记住() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());

        StringBuilder report = new StringBuilder();
        report.append("同一个库外词，三种打法分别能不能被记住\n");
        report.append("======================================\n\n");

        report.append("打法一：分两次输入（ji 上屏，再 ban 上屏）\n");
        report.append("--------------------------------------\n");
        for (int round = 0; round < 5; round++) {
            ImeEngine engine = newEngine();
            // 五次"分两次打"
            for (int i = 0; i < 4; i++) {
                engine.commit("ji", "机", "");
                engine.commit("ban", "班", "");
            }
            report.append(String.format(Locale.US, "  打 4 轮后：用户词条 %d 条，jb 第 %s 位%n",
                    engine.userDictionary().size(),
                    rank(engine, "jb", "机班")));
        }
        report.append('\n');

        report.append("打法二：一次打完整串、逐字选（jiban 里选「机」再选「班」）\n");
        report.append("----------------------------------------------------\n");
        for (int round = 0; round < 3; round++) {
            ImeEngine engine = newEngine();
            for (int i = 0; i < 4; i++) {
                engine.commit("ji", "机", "ban");
                engine.commit("ban", "班", "");
            }
            report.append(String.format(Locale.US, "  打 4 轮后：用户词条 %d 条，jb 第 %s 位%n",
                    engine.userDictionary().size(),
                    rank(engine, "jb", "机班")));
        }
        report.append('\n');

        report.append("对照：整词一次上屏（commit(\"jiban\",\"机班\")）\n");
        report.append("-----------------------------------------------\n");
        for (int rounds = 1; rounds <= 4; rounds++) {
            ImeEngine engine = newEngine();
            for (int i = 0; i < rounds; i++) {
                engine.commit("jiban", "机班", "");
            }
            report.append(String.format(Locale.US,
                    "  上屏 %d 次后：用户词条 %d 条，jiban 第 %s 位，jb 第 %s 位%n",
                    rounds, engine.userDictionary().size(),
                    rank(engine, "jiban", "机班"), rank(engine, "jb", "机班")));
        }

        Path out = Paths.get("build", "how-user-types-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/how-user-types-probe.txt");
    }

    private static ImeEngine newEngine() throws Exception {
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            return ImeEngine.create(dictIn, modelIn, false);
        }
    }

    private static String rank(ImeEngine engine, String input, String word) {
        List<ImeEngine.Candidate> list = engine.candidates(input, 300);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return String.valueOf(i + 1);
            }
        }
        return "不在";
    }
}
