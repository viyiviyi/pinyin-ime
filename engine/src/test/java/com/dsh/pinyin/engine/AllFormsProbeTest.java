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
 * 自造词生效之后，用户说的那几种打法（jiban / jb / jiba / jban / jib）分别能不能出。
 *
 * <p>这是用户的原话：「jiban jb jiba jban jib 这些都有打」。造词通路既然要求
 * 「一次输入内逐字选完」，那造好之后的命中面就必须覆盖这些写法，否则用户会
 * 觉得"我明明打过很多次了还是不出来"。
 */
public class AllFormsProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[] FORMS = {"jiban", "jb", "jiba", "jban", "jib", "jibn", "jiban"};

    @Test
    public void 造好之后各种写法() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("自造词「机班」生效后，各种写法的命中情况\n");
        report.append("=====================================\n\n");

        report.append("造词之前：\n");
        for (String form : FORMS) {
            report.append(String.format(Locale.US, "  %-8s 第 %s 位%n", form, rank(engine, form)));
        }

        // 按用户真实打法造词：打 jiban，逐字选「机」「班」，重复三次
        for (int i = 0; i < 3; i++) {
            engine.commit("ji", "机", "ban");
            engine.commit("ban", "班", "");
        }
        report.append(String.format(Locale.US, "%n造词三次后（用户词条 %d），已生效=%s%n",
                engine.userDictionary().size(),
                engine.userDictionary().contains("ji'ban", "机班")));

        for (String form : FORMS) {
            String rank = rank(engine, form);
            report.append(String.format(Locale.US, "  %-8s 第 %s 位%n", form, rank));
        }

        Path out = Paths.get("build", "all-forms-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/all-forms-probe.txt");
        System.out.println(report);
    }

    private static String rank(ImeEngine engine, String input) {
        List<ImeEngine.Candidate> list = engine.candidates(input, 300);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals("机班")) {
                return String.valueOf(i + 1);
            }
        }
        return "不在";
    }
}
