package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 验证 Java 侧的 v9 前向：给定一串拼音，每个音节选出来的字对不对。 */
public class PinyinModelProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../tools-cache/pinyin-v9.model";

    /**
     * 句子 → 逐音节拼音（空格分隔，一个元素就是一个音节）。
     *
     * 早先这里写成整词（"jintian" 当一个音节），喂进去的是 7 个字母拼成的
     * 一个音节，模型当然给不出「今」。音节划分必须由外部给出 —— 解码器本来
     * 就是干这个的。
     */
    private static final String[][] CASES = {
            {"今天天气不错", "jin tian tian qi bu cuo"},
            {"明天我要去公司", "ming tian wo yao qu gong si"},
            {"这个方案我觉得不行", "zhe ge fang an wo jue de bu xing"},
            {"吃完饭再说吧", "chi wan fan zai shuo ba"},
    };

    @Test
    public void 拼音条件模型的前向() throws Exception {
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

        StringBuilder report = new StringBuilder();
        report.append("Java 侧 v9 前向：每个音节的预测\n");
        report.append("================================\n\n");
        report.append(String.format(Locale.US, "字表 %d，分隔符 %d，音节标记 %d%n%n",
                model.chars(), model.sepToken(), model.syllableToken()));

        int total = 0;
        int first = 0;
        int top3 = 0;
        for (String[] item : CASES) {
            String sentence = item[0];
            String pinyin = item[1];
            String[] syllables = pinyin.split(" ");
            int[][] letterIds = new int[syllables.length][];
            for (int i = 0; i < syllables.length; i++) {
                String s = syllables[i];
                letterIds[i] = new int[s.length()];
                for (int j = 0; j < s.length(); j++) {
                    letterIds[i][j] = vocab.idOf(String.valueOf(s.charAt(j)));
                }
            }
            float[][] logits = model.forward(new int[0], letterIds);
            report.append(sentence).append("  ").append(pinyin).append('\n');
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < syllables.length; i++) {
                List<String> top = topK(vocab, logits[i], 3);
                String want = String.valueOf(sentence.charAt(Math.min(i, sentence.length() - 1)));
                total++;
                if (!top.isEmpty() && top.get(0).equals(want)) {
                    first++;
                }
                if (top.contains(want)) {
                    top3++;
                }
                line.append(String.format(Locale.US, " %s→%s(%s)", syllables[i],
                        top.isEmpty() ? "?" : top.get(0),
                        String.join("/", top)));
            }
            report.append("  ").append(line).append("\n\n");
        }
        report.append(String.format(Locale.US, "第一 %d / %d，前 3 %d / %d%n",
                first, total, top3, total));

        Path out = Paths.get("build", "pinyin-model-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/pinyin-model-probe.txt  第一 " + first + "/" + total);
    }

    /** 取 logits 最高的 k 个字（跳过占位槽位和特殊标记）。 */
    private static List<String> topK(Vocabulary vocab, float[] logits, int k) {
        Integer[] order = new Integer[logits.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Float.compare(logits[b], logits[a]));
        List<String> out = new ArrayList<>(k);
        for (Integer id : order) {
            String token = vocab.tokenOf(id);
            if (token == null || token.isEmpty() || token.charAt(0) == '\uE000') {
                continue;
            }
            out.add(token);
            if (out.size() >= k) {
                break;
            }
        }
        return out;
    }
}
