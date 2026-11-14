package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/** 用户报的实例：buhuihaohaochifan 应出「不会好好吃饭」，实际卡在「还」上。 */
public class BuHuiProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin-py.model";
    private static final String DOMAIN = "../app/src/main/assets/domain-words.txt";

    @Test
    public void 不好好吃饭的候选() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT)) {
            engine = ImeEngine.create(dictIn, null, true);
        }
        try (Reader in = new InputStreamReader(
                new FileInputStream(DOMAIN), StandardCharsets.UTF_8)) {
            engine.importDomainWords(in);
        }
        try (FileInputStream in = new FileInputStream(MODEL)) {
            engine.attachPinyinModel(PinyinModel.load(in));
        }

        StringBuilder report = new StringBuilder();
        report.append("buhuihaohaochifan 的候选（当前版本）\n");
        report.append("=================================\n\n");

        String[] inputs = {
                "buhuihaohaochifan",
                "buhuihao",
                "buhui",
                "buhui hao hao chi fan",
                "buhuihaohaochifan".replace("hui", "hui'"),
        };
        for (String input : inputs) {
            List<ImeEngine.Candidate> list = engine.candidates(input, 40);
            report.append(input).append('\n');
            for (int i = 0; i < Math.min(12, list.size()); i++) {
                ImeEngine.Candidate c = list.get(i);
                report.append(String.format(Locale.US, "  %2d %-16s %s%s%s%n",
                        i + 1, c.word,
                        c.decoded ? "[解码]" : "",
                        c.composed ? "[组合]" : "",
                        c.fuzzy ? "[容错]" : ""));
            }
            report.append('\n');
        }

        // 逐字确认：每个位置模型认为最像的字
        report.append("逐前缀看第一个候选：\n");
        String full = "buhuihaohaochifan";
        for (int len = 2; len <= full.length(); len++) {
            String prefix = full.substring(0, len);
            List<ImeEngine.Candidate> list = engine.candidates(prefix, 10);
            report.append(String.format(Locale.US, "  %-20s → %s%n", prefix,
                    list.isEmpty() ? "(空)" : list.get(0).word));
        }

        Path out = Paths.get("build", "buhui-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/buhui-probe.txt");
    }
}
