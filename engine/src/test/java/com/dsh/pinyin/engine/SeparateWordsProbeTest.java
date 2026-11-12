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
 * 新的自造词口径下，哪些**不该**被拼成一个词。
 *
 * <p>用户的原话是「不要校验拼音是否输完整！……我连着选了就是词」，于是累积的
 * 边界从"一次输入"放宽到"连着上屏"。放宽之后最容易造的垃圾是：用户删掉剩下的
 * 拼音、改打另一个词，两个不相干的字被接在一起。
 */
public class SeparateWordsProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    @Test
    public void 不同词不该被拼在一起() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());

        StringBuilder report = new StringBuilder();
        report.append("新口径下的反例：哪些组合不该出现\n");
        report.append("================================\n\n");

        // 1. 打完「机」把剩下 ban 删掉，改打「车」
        ImeEngine engine = newEngine();
        for (int i = 0; i < 4; i++) {
            engine.commit("ji", "机", "ban");
            engine.onComposing("");        // 剩下的 ban 被删掉
            engine.commit("che", "车", "");
        }
        report.append(String.format(Locale.US, "机 + 车 分两次打：机班=%s，机车=%s%n",
                engine.isUserWord("机班"), engine.isUserWord("机车")));

        // 2. 正常连着选「机」「班」两次
        engine = newEngine();
        for (int i = 0; i < 4; i++) {
            engine.commit("ji", "机", "ban");
            engine.commit("ban", "班", "");
        }
        report.append(String.format(Locale.US, "机 + 班 连着选：机班=%s%n",
                engine.isUserWord("机班")));

        // 3. 单字反复上屏，不该变成词
        engine = newEngine();
        String[] pinyins = {"wo", "de", "shi", "zai", "you", "he", "jiu", "bu"};
        String[] chars = {"我", "的", "是", "在", "有", "和", "就", "不"};
        for (int round = 0; round < 6; round++) {
            for (int i = 0; i < chars.length; i++) {
                engine.commit(pinyins[i], chars[i], "");
            }
        }
        boolean anySingle = engine.isUserWord("我") || engine.isUserWord("的")
                || engine.isUserWord("是") || engine.isUserWord("在");
        report.append(String.format(Locale.US, "单字反复上屏：单字成词=%s，词条数=%d%n",
                anySingle, engine.userDictionary().size()));
        report.append("  实际记下的：" + engine.userDictionary().entries() + "\n");
        for (String[] pair : new String[][]{{"我们", "wo'men"}, {"的是", "de'shi"},
                {"在有", "zai'you"}, {"不和", "bu'he"}, {"就把", "jiu'ba"}}) {
            report.append(String.format(Locale.US, "  跨词碎片「%s」成词=%s%n",
                    pair[0], engine.isUserWord(pair[0])));
        }

        Path out = Paths.get("build", "separate-words-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println(report);
    }

    private static ImeEngine newEngine() throws Exception {
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            return ImeEngine.create(dictIn, modelIn, false);
        }
    }
}
