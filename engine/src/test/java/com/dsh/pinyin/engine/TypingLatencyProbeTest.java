package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * 打长拼音为什么会卡：每个字母都触发一次完整前向，代价随输入和上文一起涨。
 *
 * <p>量三件事：
 * <ol>
 *   <li>候选计算的总耗时随拼音长度怎么变；</li>
 *   <li>其中的解码前向占多少，被打的"上文"又占多少；</li>
 *   <li>同一串输入连按多次（模拟逐字母输入）时的累计耗时。</li>
 * </ol>
 */
public class TypingLatencyProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";

    @Test
    public void 打长拼音的耗时() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(PY_MODEL).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL);
             FileInputStream pyIn = new FileInputStream(PY_MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
            engine.attachPinyinModel(PinyinModel.load(pyIn));
        }

        StringBuilder report = new StringBuilder();
        report.append("打长拼音的耗时（桌面 JVM）\n");
        report.append("=========================\n\n");

        String sentence = "mingtianwoyaoqugongsi";
        report.append("一、候选计算随拼音长度的变化（上文为空）\n");
        report.append("  长度  拼音                          耗时\n");
        for (int len = 2; len <= sentence.length(); len++) {
            String input = sentence.substring(0, len);
            engine.candidates(input, 60);
            int rounds = 5;
            long started = System.nanoTime();
            for (int i = 0; i < rounds; i++) {
                engine.candidates(input, 60);
            }
            long each = System.nanoTime() - started;
            report.append(String.format(Locale.US, "  %2d    %-28s %6.2f 毫秒%n",
                    len, input, each / 1e6 / rounds));
        }

        report.append("\n二、上文长度的影响（输入固定 8 个音节）\n");
        String input = "mingtianwo";
        String[] contexts = {
                "",
                "今天天气不错",
                "今天天气不错我们出去走走吧明天再说明天要去公司开会的事情吧我觉得这个",
                "今天天气不错我们出去走走吧明天再说明天要去公司开会的事情吧我觉得这个问题需要讨论一下再说别的吧其实也不太确定到底该怎么办才好啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊",
        };
        for (String context : contexts) {
            engine.setPrecedingText(context);
            engine.candidates(input, 60);
            int rounds = 5;
            long started = System.nanoTime();
            for (int i = 0; i < rounds; i++) {
                engine.candidates(input, 60);
            }
            long each = System.nanoTime() - started;
            report.append(String.format(Locale.US, "  上文 %3d 字  →  %7.2f 毫秒%n",
                    context.length(), each / 1e6 / rounds));
        }

        report.append("\n三、逐字母敲一句话的累计耗时\n");
        engine.setPrecedingText("");
        long total = 0;
        StringBuilder line = new StringBuilder();
        for (int len = 1; len <= sentence.length(); len++) {
            String prefix = sentence.substring(0, len);
            long started = System.nanoTime();
            engine.candidates(prefix, 60);
            long each = System.nanoTime() - started;
            total += each;
            line.append(String.format(Locale.US, "  %-3d %5.1f ms%n", len, each / 1e6));
        }
        report.append(line);
        report.append(String.format(Locale.US, "  合计 %.0f 毫秒（%d 次按键）%n",
                total / 1e6, sentence.length()));

        Path out = Paths.get("build", "typing-latency-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/typing-latency-probe.txt");
    }
}
