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

/** 多打一个字母、少打一个字母时，音节树到底收到了什么。 */
public class TypoPathProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[][] CASES = {
            {"我们", "woomen"},
            {"你们", "niimen"},
            {"可以", "keeyi"},
            {"可以", "keui"},
            {"今天", "jintian"},
            {"今天", "jinnian"},
            {"知道", "zhidao"},
            {"没有", "meiiyou"},
    };

    @Test
    public void 容错通路收到什么() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT)) {
            engine = ImeEngine.create(dictIn, null, false);
        }
        PinyinTrie trie = engine.trie();

        StringBuilder report = new StringBuilder();
        report.append("音节树对打错输入的输出（maxErrors=1）\n");
        report.append("==================================\n\n");
        for (String[] item : CASES) {
            String word = item[0];
            String broken = item[1];
            report.append(broken).append("  想要：").append(word).append('\n');
            List<PinyinTrie.Match> matches = trie.match(broken, 400, 1);
            int shown = 0;
            for (PinyinTrie.Match m : matches) {
                if (m.word == null) {
                    continue;
                }
                boolean isTarget = m.word.equals(word);
                if (shown < 12 || isTarget) {
                    report.append(String.format(Locale.US,
                            "    %-10s pinyin=%-16s 吃掉 %d 字符  完整=%s 容错=%s 质量=%.2f%n",
                            m.word, m.pinyin, m.consumed, m.complete, m.fuzzy(), m.quality));
                    shown++;
                }
            }
            boolean found = false;
            for (PinyinTrie.Match m : matches) {
                if (m.word != null && m.word.equals(word)) {
                    found = true;
                    break;
                }
            }
            report.append("    目标词在音节树输出里：").append(found ? "在" : "不在").append('\n');
            report.append("    音节树共 ").append(matches.size()).append(" 条\n\n");
        }

        Path out = Paths.get("build", "typo-path-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/typo-path-probe.txt");
    }
}
