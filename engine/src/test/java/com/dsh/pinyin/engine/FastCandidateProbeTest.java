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
 * 分段出候选：不含模型的那一版有多快，和完整版差多少。
 *
 * <p>界面要的是"先有东西可看"，所以快版必须在个位数毫秒量级；完整版可以慢，
 * 反正它在后台。这份报告同时看两件事：快版耗时，以及快版前几条对不对。
 */
public class FastCandidateProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";

    private static final String[][] CASES = {
            {"我们", "women"},
            {"你好", "nihao"},
            {"报单", "bd"},
            {"明天", "mingtian"},
            {"今天", "jintian"},
            {"中国", "zg"},
            {"机班", "jb"},
            {"可以", "keeyi"},
            {},
            {"明天我要去公司", "mingtianwoyaoqugongsi"},
            {"无人值守", "wrzs"},
    };

    private static long time(Runnable action, int rounds) {
        for (int i = 0; i < 3; i++) {
            action.run();
        }
        long started = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            action.run();
        }
        return (System.nanoTime() - started) / rounds;
    }

    @Test
    public void 快版候选的耗时() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(PY_MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL);
             FileInputStream pyIn = new FileInputStream(PY_MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
            engine.attachPinyinModel(PinyinModel.load(pyIn));
        }

        StringBuilder report = new StringBuilder();
        report.append("快版候选 vs 完整候选（桌面 JVM）\n");
        report.append("=============================\n\n");
        report.append(String.format(Locale.US, "%-24s %10s %10s   %s%n",
                "输入", "快版", "完整版", "快版前 3 / 完整前 3"));

        for (String[] item : CASES) {
            String input = item.length > 1 ? item[1] : "";
            if (input.isEmpty()) {
                continue;
            }
            long fast = time(() -> engine.candidatesFast(input, 60), 20);
            long full = time(() -> engine.candidates(input, 60), 5);
            List<ImeEngine.Candidate> fastList = engine.candidatesFast(input, 60);
            List<ImeEngine.Candidate> fullList = engine.candidates(input, 60);
            report.append(String.format(Locale.US, "%-24s %8.2f ms %8.2f ms   %s | %s%n",
                    input, fast / 1e6, full / 1e6,
                    head(fastList), head(fullList)));
        }

        Path out = Paths.get("build", "fast-candidate-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/fast-candidate-probe.txt");
    }

    private static String head(List<ImeEngine.Candidate> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, list.size()); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(list.get(i).word);
        }
        return sb.toString();
    }
}
