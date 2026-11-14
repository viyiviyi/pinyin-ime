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

/** 卡在谁身上：新拼音解码、旧模型打分、还是顺序精排。 */
public class LatencyBreakdownProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";

    private static long time(Runnable action, int rounds) {
        for (int i = 0; i < 2; i++) {
            action.run();
        }
        long started = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            action.run();
        }
        return (System.nanoTime() - started) / rounds;
    }

    @Test
    public void 耗时拆解() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(PY_MODEL).exists());

        ImeEngine withPy;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL);
             FileInputStream pyIn = new FileInputStream(PY_MODEL)) {
            withPy = ImeEngine.create(dictIn, modelIn, false);
            withPy.attachPinyinModel(PinyinModel.load(pyIn));
        }
        ImeEngine noPy;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            noPy = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("候选计算耗时拆解（桌面 JVM）\n");
        report.append("==========================\n\n");
        report.append(String.format(Locale.US, "%-22s %10s %10s %10s%n",
                "输入", "带拼音模型", "不带", "差"));

        String[] inputs = {"mingtianwo", "mingtianwoyaoqu", "mingtianwoyaoqugongsi"};
        for (String input : inputs) {
            long withMs = time(() -> withPy.candidates(input, 60), 5);
            long withoutMs = time(() -> noPy.candidates(input, 60), 5);
            report.append(String.format(Locale.US, "%-22s %8.1f ms %8.1f ms %8.1f ms%n",
                    input, withMs / 1e6, withoutMs / 1e6, (withMs - withoutMs) / 1e6));
        }

        report.append("\n单独看解码器本身（一次完整前向）：\n");
        PinyinDecoder decoder = withPy.pinyinDecoderForTest();
        if (decoder != null) {
            for (String input : new String[]{"mingtianwo", "mingtianwoyaoqu",
                    "mingtianwoyaoqugongsi"}) {
                long ms = time(() -> decoder.decode(input, new int[0], 40), 5);
                report.append(String.format(Locale.US, "  %-22s %8.1f ms%n", input, ms / 1e6));
            }
        }

        report.append("\n旧模型打分（候选池里每个词一次前向步）：\n");
        for (String input : inputs) {
            // 关掉模型权重算一次，差就是旧模型打分那部分
            noPy.setModelWeight(0f);
            long offMs = time(() -> noPy.candidates(input, 60), 5);
            noPy.setModelWeight(ImeEngine.DEFAULT_MODEL_WEIGHT);
            long onMs = time(() -> noPy.candidates(input, 60), 5);
            report.append(String.format(Locale.US, "  %-22s 关模型 %6.1f ms / 开模型 %6.1f ms%n",
                    input, offMs / 1e6, onMs / 1e6));
        }

        Path out = Paths.get("build", "latency-breakdown-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/latency-breakdown-probe.txt");
    }
}
