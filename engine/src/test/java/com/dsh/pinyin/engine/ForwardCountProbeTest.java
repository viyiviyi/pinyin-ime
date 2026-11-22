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
 * 一次候选计算到底要跑几次模型前向、每次多久。
 *
 * <p>用户报"手机上要一秒才出候选"。一秒不是一次前向能花掉的，要看的是：
 * 一次输入会切成几种切法，每种切法各跑一次完整前向。这里把切法数、总耗时、
 * 单次前向耗时打出来，判断该砍切法数还是该砍模型。
 */
public class ForwardCountProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin-py.model";

    private static final String[] INPUTS = {
            "ni", "nihao", "mingtian", "bucuo",
            "mingtianwoyaoqugongsi", "jintianwan",
    };

    @Test
    public void 一次候选要跑几次前向() throws Exception {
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
        report.append("一次候选要跑几次前向\n");
        report.append("======================\n\n");
        report.append(String.format(Locale.US, "%-26s %-6s %-10s %-10s%n",
                "输入", "切法数", "总耗时", "每次前向"));

        for (String input : INPUTS) {
            // 预热一次，避免把类加载和 JIT 算进去
            decoder.decode(input, new int[0], 16);

            long start = System.nanoTime();
            List<PinyinDecoder.Result> results = decoder.decode(input, new int[0], 16);
            long micros = (System.nanoTime() - start) / 1000;
            int splits = decoder.splits(input, 2).size();
            long per = splits > 0 ? micros / splits : micros;
            report.append(String.format(Locale.US, "%-26s %-8d %-12s %-12s（解出 %d 条）%n",
                    input, splits, micros + " 微秒", per + " 微秒", results.size()));
        }

        Path out = Paths.get("build", "forward-count.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/forward-count.txt");
        System.out.println(report);
    }
}
