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
 * 每次按键都把拼音模型跑一遍，可那些结果真的用上了吗。
 *
 * <p>候选池里"解码出来"的东西，其实只有词库拼不出整串时才起作用（词库已经有
 * 这个词，解码结果会被直接丢掉）。这份报告量：常用词逐字母输入时，解码结果
 * 最终出现在候选里的比例。
 */
public class DecodeValueProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";

    /** 常用词的全拼：这些词库里都有现成的词条。 */
    private static final String[] COMMON = {
            "women", "nimen", "tamen", "shenme", "zenme", "keyi", "meiyou",
            "zhidao", "shijian", "wenti", "gongzuo", "gongsi", "dianhua",
            "pengyou", "laoshi", "xuesheng", "diannao", "shouji", "baogao",
            "shuju", "xitong", "fuwu", "chuli", "xuyao", "yijing", "yinwei",
            "suoyi", "danshi", "ruguo", "zhege", "nage", "xianzai", "yihou",
            "yiqi", "dongxi", "difang", "yisi", "guanxi", "jintian", "mingtian",
    };

    @Test
    public void 解码结果到底用上了多少() throws Exception {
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
        report.append("解码结果到底用上了多少\n");
        report.append("======================\n\n");
        report.append("每个常用词**逐字母**输入（模拟真实打字），看每次按键的候选里\n");
        report.append("有没有解码出来的东西：\n\n");

        int totalKeys = 0;
        int keysWithDecoded = 0;
        int keysWithWholeWord = 0;
        int wordsFullyCovered = 0;
        int keysWholeExact = 0;

        for (String word : COMMON) {
            boolean covered = true;
            for (int len = 2; len <= word.length(); len++) {
                String input = word.substring(0, len);
                List<ImeEngine.Candidate> list = engine.candidates(input, 60);
                totalKeys++;
                boolean hasDecoded = false;
                boolean hasWhole = false;
                for (ImeEngine.Candidate c : list) {
                    if (c.decoded) {
                        hasDecoded = true;
                        if (c.word.equals(word)) {
                            hasWhole = true;
                        }
                    }
                }
                if (hasDecoded) {
                    keysWithDecoded++;
                }
                if (hasWhole) {
                    keysWithWholeWord++;
                }
                // 这一串输入有没有被词库"整串覆盖"：要么整词命中，要么几个词
                // 拼起来正好吃完。覆盖了的话，解码结果本来就会被丢掉。
                boolean wholeExact = false;
                for (ImeEngine.Candidate c : list) {
                    if (!c.decoded && !c.composed && c.complete) {
                        wholeExact = true;
                        break;
                    }
                }
                if (wholeExact) {
                    keysWholeExact++;
                } else {
                    covered = false;
                }
            }
            if (covered) {
                wordsFullyCovered++;
            }
        }

        report.append(String.format(Locale.US, "  按键总数 %d%n", totalKeys));
        report.append(String.format(Locale.US,
                "  候选里出现解码结果的按键 %d（%.0f%%）%n",
                keysWithDecoded, 100.0 * keysWithDecoded / totalKeys));
        report.append(String.format(Locale.US,
                "  候选里出现**这个词本身**解码结果的按键 %d（%.0f%%）%n",
                keysWithWholeWord, 100.0 * keysWithWholeWord / totalKeys));
        report.append(String.format(Locale.US,
                "  输入已被词库整串覆盖的按键 %d（%.0f%%）—— 这些按键的模型前向纯属白算%n",
                keysWholeExact, 100.0 * keysWholeExact / totalKeys));
        report.append(String.format(Locale.US,
                "  全程没用到解码的词 %d / %d%n", wordsFullyCovered, COMMON.length));

        Path out = Paths.get("build", "decode-value-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/decode-value-probe.txt");
        System.out.println("  有解码结果的按键 " + keysWithDecoded + "/" + totalKeys);
    }
}
