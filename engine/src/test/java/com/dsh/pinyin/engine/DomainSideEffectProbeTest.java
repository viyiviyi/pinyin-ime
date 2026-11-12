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

/** 领域词注入之后，常用简拼的前几名有没有被挤坏。 */
public class DomainSideEffectProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String DOMAIN = "../app/src/main/assets/domain-words.txt";

    @Test
    public void 常用简拼的前几名() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(DOMAIN).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        try (Reader in = new InputStreamReader(
                new FileInputStream(DOMAIN), StandardCharsets.UTF_8)) {
            engine.importDomainWords(in);
        }

        StringBuilder report = new StringBuilder();
        report.append("领域词注入后，常用简拼的前 8 名\n");
        report.append("================================\n\n");
        String[] inputs = {"jc", "sj", "bd", "jb", "cl", "jl", "zg", "dl", "fg", "ls",
                "wm", "nm", "zg", "gs", "gz", "sj", "xt", "fw", "cl", "xy", "yj"};
        for (String input : inputs) {
            List<ImeEngine.Candidate> list = engine.candidates(input, 100);
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < Math.min(8, list.size()); i++) {
                if (i > 0) {
                    line.append(' ');
                }
                line.append(list.get(i).word);
            }
            report.append(String.format(Locale.US, "  %-6s %s%n", input, line));
        }

        Path out = Paths.get("build", "domain-side-effect-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/domain-side-effect-probe.txt");
    }
}
