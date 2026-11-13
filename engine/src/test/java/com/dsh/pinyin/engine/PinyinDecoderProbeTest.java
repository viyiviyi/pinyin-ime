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

/** 新解码路径：一次前向看完整串拼音，量它解歧义和长句的能力，以及耗时。 */
public class PinyinDecoderProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../tools-cache/pinyin-py2.model";

    /** 上文、用户敲的音节、期望结果。 */
    private static final Object[][] CASES = {
            {"我们", new String[]{"ji", "nian"}, "今年"},
            {"他是我最好的", new String[]{"pen", "you"}, "朋友"},
            {"你", new String[]{"mei", "you"}, "没有"},
            {"这个", new String[]{"ke", "yi"}, "可以"},
            {"今天", new String[]{"tian", "qi", "bu", "cuo"}, "天气不错"},
            {"我们", new String[]{"ming", "tian", "jian"}, "明天见"},
            {"", new String[]{"ming", "tian", "wo", "yao", "qu", "gong", "si"}, "明天我要去公司"},
            {"", new String[]{"jin", "tian", "wan", "shang", "chi", "shen", "me"}, "今天晚上吃什么"},

            // ---- 带手误的输入：这才是这次改造的正题 ----
            // 多打一个字母（拇指连击）
            {"", new String[]{"woo", "men"}, "我们"},
            {"", new String[]{"nii", "men"}, "你们"},
            {"", new String[]{"kee", "yi"}, "可以"},
            // 少打一个字母
            {"", new String[]{"jin", "tian"}, "今天"},
            {"", new String[]{"zhong", "guo"}, "中国"},
            // 打错一个键（相邻键）
            {"", new String[]{"zhong", "guo"}, "中国"},
            // 长句里带错：后面的拼音要帮前面纠回来
            {"", new String[]{"ming", "tian", "wo", "yao", "qy", "gong", "si"}, "明天我要去公司"},
            {"", new String[]{"jin", "tian", "wan", "shang", "chi", "shen", "me"}, "今天晚上吃什么"},
    };

    @Test
    public void 新解码路径() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        PinyinModel model;
        try (FileInputStream in = new FileInputStream(MODEL)) {
            model = PinyinModel.load(in);
        }
        PinyinDecoder decoder = new PinyinDecoder(model, dict, vocab);

        StringBuilder report = new StringBuilder();
        report.append("新解码路径（带拼音输入）\n");
        report.append("======================\n\n");

        int ok = 0;
        for (Object[] item : CASES) {
            String context = (String) item[0];
            String[] syllables = (String[]) item[1];
            String expected = (String) item[2];
            String input = String.join("", syllables);

            long started = System.nanoTime();
            List<PinyinDecoder.Result> results = decoder.decode(input, vocab.charsOf(context), 5);
            long elapsed = System.nanoTime() - started;

            String top = results.isEmpty() ? "(空)" : results.get(0).text;
            boolean hit = top.equals(expected);
            if (hit) {
                ok++;
            }
            report.append(String.format(Locale.US, "上文「%s」输入 %s%n", context, input));
            for (int i = 0; i < Math.min(3, results.size()); i++) {
                PinyinDecoder.Result r = results.get(i);
                report.append(String.format(Locale.US, "    %d. %-16s 均分 %.2f%n",
                        i + 1, r.text, r.average));
            }
            report.append(String.format(Locale.US, "  期望 %s  %s  用时 %.1f ms%n%n",
                    expected, hit ? "✓" : "✗", elapsed / 1e6));
        }
        report.append(String.format(Locale.US, "第一完全正确 %d / %d%n", ok, CASES.length));

        Path out = Paths.get("build", "pinyin-decoder-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/pinyin-decoder-probe.txt  " + ok + "/" + CASES.length);
    }
}
