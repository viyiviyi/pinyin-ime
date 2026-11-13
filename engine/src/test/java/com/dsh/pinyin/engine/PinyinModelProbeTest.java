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
 * 新模型能不能把旧管线解不出的歧义输入解对。
 *
 * <p>这几条是旧管线的硬伤：`jinian`、`penyou`、`meiou` 去掉一个字母之后
 * 本身就是另一个合法音节，语法上两种读法都成立，只能靠上文和"后面还有什么"判断。
 * 新模型把整串拼音一起看，正该在这几条上赢。
 */
public class PinyinModelProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../tools-cache/pinyin-py.model";

    /** 上文、每个音节的"用户敲的"字母、期望的字。 */
    private static final Object[][] CASES = {
            // 旧管线要翻到第 15 位才有「今天」
            {"我们", new String[]{"ji", "nian"}, "今天"},
            {"他是我最好的", new String[]{"pen", "you"}, "朋友"},
            {"你", new String[]{"mei", "ou"}, "没有"},
            {"这个", new String[]{"ke", "yi"}, "可以"},
            {"", new String[]{"ji", "nian"}, "今年"},
            {"", new String[]{"pen", "you"}, "朋友"},
            // 无错的全拼，验证没退化
            {"今天", new String[]{"tian", "qi", "bu", "cuo"}, "天气不错"},
            {"我们", new String[]{"ming", "tian", "jian"}, "明天见"},
    };

    @Test
    public void 新模型解歧义输入() throws Exception {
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
        report.append("新模型（带拼音输入）解歧义输入\n");
        report.append("============================\n\n");

        for (Object[] item : CASES) {
            String context = (String) item[0];
            String[] syllables = (String[]) item[1];
            String expected = (String) item[2];

            int[][] ids = new int[syllables.length][];
            for (int i = 0; i < syllables.length; i++) {
                ids[i] = vocab.charsOf(syllables[i]);
            }
            float[][] logits = model.forward(vocab.charsOf(context), ids);

            StringBuilder got = new StringBuilder();
            StringBuilder detail = new StringBuilder();
            for (int s = 0; s < syllables.length; s++) {
                // **跨音取字**：用户敲 pen 想打的是 peng（朋友）。模型看到的
                // 就是字面的 pen，能不能想到 peng 全靠它自己学到的音节相似性 ——
                // 所以不能把候选限制在 pen 的同音字里（第一版就是这么错的）。
                int[] top = topK(logits[s], vocab, 3);
                StringBuilder alts = new StringBuilder();
                for (int i = 0; i < top.length; i++) {
                    if (i > 0) {
                        alts.append('/');
                    }
                    alts.append(vocab.tokenOf(top[i]));
                }
                String best = vocab.tokenOf(top[0]);
                got.append(best);
                detail.append(String.format(Locale.US, "  %-6s → %s%n", syllables[s], alts));
            }
            boolean ok = got.toString().equals(expected);
            report.append(String.format(Locale.US, "上文「%s」%n", context));
            report.append(detail);
            report.append(String.format(Locale.US, "  期望 %s，得到 %s  %s%n%n",
                    expected, got, ok ? "✓" : "✗"));
        }

        Path out = Paths.get("build", "pinyin-model-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/pinyin-model-probe.txt");
    }

    private static int[] topK(float[] logits, Vocabulary vocab, int k) {
        int n = logits.length;
        int[] best = new int[k];
        java.util.Arrays.fill(best, -1);
        float[] bestScore = new float[k];
        java.util.Arrays.fill(bestScore, Float.NEGATIVE_INFINITY);
        for (int t = 0; t < n; t++) {
            String token = vocab.tokenOf(t);
            if (token == null || token.length() != 1) {
                continue;
            }
            char c = token.charAt(0);
            if (c < 0x4e00 || c > 0x9fa5) {
                continue;
            }
            float v = logits[t];
            for (int i = 0; i < k; i++) {
                if (v > bestScore[i]) {
                    System.arraycopy(best, i, best, i + 1, k - i - 1);
                    System.arraycopy(bestScore, i, bestScore, i + 1, k - i - 1);
                    best[i] = t;
                    bestScore[i] = v;
                    break;
                }
            }
        }
        return best;
    }
}
