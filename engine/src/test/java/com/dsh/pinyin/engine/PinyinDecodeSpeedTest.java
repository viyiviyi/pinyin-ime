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

/** 新解码路径的时间花在哪一段：分词、前向、还是取字。 */
public class PinyinDecodeSpeedTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../tools-cache/pinyin-py.model";

    @Test
    public void 解码各段耗时() throws Exception {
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
        PinyinSegmenter segmenter = new PinyinSegmenter();

        String[] inputs = {"jinian", "keyi", "tianqibucuo", "mingtianwoyaoqugongsi"};
        StringBuilder report = new StringBuilder();
        report.append("新解码路径分段耗时（桌面 JVM）\n");
        report.append("=============================\n\n");

        for (String input : inputs) {
            decoder.decode(input, new int[0], 5);
            int rounds = 30;

            long t0 = System.nanoTime();
            for (int i = 0; i < rounds; i++) {
                segmenter.segment(input, 3);
            }
            long seg = System.nanoTime() - t0;

            List<List<String>> paths = segmenter.segment(input, 3);
            List<String> syllables = paths.get(0);
            int[][] ids = new int[syllables.size()][];
            int[][] allowed = new int[syllables.size()][];
            for (int i = 0; i < syllables.size(); i++) {
                ids[i] = vocab.charsOf(syllables.get(i));
                allowed[i] = decoder.allowedForTest(syllables.get(i));
            }
            model.forward(new int[0], ids, allowed);
            t0 = System.nanoTime();
            for (int i = 0; i < rounds; i++) {
                model.forward(new int[0], ids, allowed);
            }
            long fwd = System.nanoTime() - t0;

            t0 = System.nanoTime();
            for (int i = 0; i < rounds; i++) {
                decoder.decode(input, new int[0], 5);
            }
            long all = System.nanoTime() - t0;

            report.append(String.format(Locale.US, "%-24s 音节 %d%n", input, syllables.size()));
            report.append(String.format(Locale.US, "    分词      %6.2f ms%n", seg / 1e6 / rounds));
            report.append(String.format(Locale.US, "    一次前向  %6.2f ms%n", fwd / 1e6 / rounds));
            report.append(String.format(Locale.US, "    整次解码  %6.2f ms（含 %d 种切法）%n%n",
                    all / 1e6 / rounds, Math.min(3, paths.size())));
        }

        Path out = Paths.get("build", "pinyin-decode-speed.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/pinyin-decode-speed.txt");
    }
}
