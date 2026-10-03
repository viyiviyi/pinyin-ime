package com.dsh.pinyin.engine;

import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 任意输入串的候选探针：把某个拼音算出来的候选**逐条**摊开，连来路、分段和分数一起看。
 *
 * 为什么单独要这么一个东西：{@link CandidateScreenReportTest} 盯的是一批固定输入
 * 的第一屏，用来防止回归；可用户报的具体某串拼音（"我打 fugua 出来一堆没关系的
 * 三字组合"）必须能立刻复现出来看清楚，而不是靠猜哪条规则起了作用。
 *
 * 输入从 {@code engine/build/probe-inputs.txt} 读，一行一个（`#` 开头是注释）。
 * 文件不在就用下面的默认几个 —— 所以这个测试永远跑得动，改输入也不用重编译 Java。
 *
 * 报告落在 engine/build/probe-report.txt；不打命中率断言，只钉"每个输入都有候选"。
 */
public class InputProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 一行一个输入串。写成文件是为了改输入不用动 Java。 */
    private static final Path INPUT_FILE = Paths.get("build", "probe-inputs.txt");

    /** 文件不在时看这些。挑的都是"用户报过的"和"结构上有代表性的"。 */
    private static final String[] DEFAULT_INPUTS = {
            "fugua", "fuhua", "fugai", "buka", "shuiguo", "women",
    };

    /** 每个输入最多摊开多少条。 */
    private static final int LIMIT = 60;

    @Test
    public void 候选探针报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        List<String> inputs = readInputs();
        // 语义分探针：算的是"模型给这个词的平均每字对数概率"，和候选集合无关，
        // 所以能拿来设绝对门槛（候选内 softmax 那一项做不到，见 SemanticProbe 的说明）。
        SemanticProbe scoreProbe = new SemanticProbe(engine.ranker(), engine.vocabulary());
        StringBuilder report = new StringBuilder();
        report.append("候选探针报告\n");
        report.append("============\n\n");
        report.append("输入来自 ").append(INPUT_FILE.toAbsolutePath()).append("（`#` 开头是注释）。\n");
        report.append("标记：★=词库真词（整词精确命中）  ◆=字格解码  ○=按词接龙  ");
        report.append("半=拼音没打完  猜=靠容错匹配  学=用户教过\n");
        report.append("段数=这个候选的拼音被切成几段（组合候选看它，段数越多越是硬凑）。\n");
        report.append("  ⚠ 段数是按拼音里的撇号数数的，只对**分段全是单字**的组合准。"
                + "像「我们」这种本身带撇号的词算一段，数出来会偏大；\n");
        report.append("    引擎判断\"够不够格当候选\"用的是每一段对应的是词还是字"
                + "（见 ImeEngine.MIN_PARTS_NEEDING_WORD），不是这个数。\n");
        report.append("成词=候选的汉字里能被词库真实存在的多字词盖住的比例。\n\n");

        for (String input : inputs) {
            List<ImeEngine.Candidate> list = engine.candidates(input, LIMIT);
            report.append(String.format(Locale.US, "=== %s（候选 %d 条）%n", input, list.size()));
            assertTrue("输入 " + input + " 一个候选都没有", !list.isEmpty());
            PinyinDict dict = engine.dict();
            for (int i = 0; i < list.size(); i++) {
                ImeEngine.Candidate c = list.get(i);
                // 后两列是"语义分"：模型给这个词的**平均每字对数概率**（nats，越接近 0 越
                // 像自然语言）。两列的区别见 scoreProbe 的说明 —— 同上下文那列假设词内各字
                // 互不影响，逐步推进那列才是真正的语言模型读法。
                report.append(String.format(Locale.US,
                        "%4d. %s %-14s %-22s 段%d 分%8.2f  吃%d  语义[同%6.2f 逐%6.2f] 成词%3.0f%%%n",
                        i + 1, markOf(c), c.word, c.pinyin, segmentsOf(c), c.score, c.consumed,
                        scoreProbe.sameContext(c.word), scoreProbe.stepByStep(c.word),
                        100 * coverage(dict, c.word)));
                if (c.composed) {
                    report.append("      ").append(explainComposed(dict, c)).append('\n');
                }
            }
            report.append('\n');
        }

        Path out = Paths.get("build", "probe-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 候选探针报告见 engine/build/probe-report.txt");
    }

    /**
     * 成词覆盖率：这个候选的汉字，有多大比例能被**词库里真实存在的多字词**盖住。
     *
     * 为什么会想要这个指标：用户要的是"短句至少得限制为语义正确的自然语言"，
     * 而模型那条路已经试过了 —— 语义分把「富国亚」(-7.8)、「副歌呀」(-7.9) 排在
     * 真词「浮华」(-11.6) **前面**，这个 5M 的字级模型只学到"哪些字常见"，分不出
     * 成不成词。词库倒是分得出：自然语言里总有一批字是落在词上的
     * （「明天我要去公司」里"明天""公司"都是词），而硬凑出来的「副股阿」三个字
     * 一个词都凑不成。覆盖率就是把这个差别量出来。
     *
     * 算法是从左到右贪心取最长的词（词库最长六个字），匹配不上就跳过这一个字 ——
     * 只用来做诊断，不需要精确分词。
     */
    private static float coverage(PinyinDict dict, String word) {
        int covered = 0;
        int i = 0;
        while (i < word.length()) {
            int matched = 0;
            for (int len = Math.min(6, word.length() - i); len >= 2; len--) {
                if (dict.wordFreq(word.substring(i, i + len)) != null) {
                    matched = len;
                    break;
                }
            }
            if (matched > 0) {
                covered += matched;
                i += matched;
            } else {
                i++;
            }
        }
        return word.isEmpty() ? 0f : (float) covered / word.length();
    }

    /** 组合候选的拼音是各段接起来的，撇号数 + 1 就是段数。 */
    private static int segmentsOf(ImeEngine.Candidate c) {
        int n = 1;
        for (int i = 0; i < c.pinyin.length(); i++) {
            if (c.pinyin.charAt(i) == '\'') {
                n++;
            }
        }
        return n;
    }

    /** 把组合候选拆成段，每段标出词库里这一段的候选词，看清它是怎么凑出来的。 */
    private static String explainComposed(PinyinDict dict, ImeEngine.Candidate c) {
        StringBuilder sb = new StringBuilder("分段：");
        for (String segment : c.pinyin.split("'")) {
            sb.append('[').append(segment);
            List<PinyinDict.Entry> exact = dict.exact(segment);
            for (int i = 0; i < exact.size() && i < 3; i++) {
                sb.append(i == 0 ? ':' : '/').append(exact.get(i).word);
            }
            sb.append("] ");
        }
        return sb.toString();
    }

    private static String markOf(ImeEngine.Candidate c) {
        if (c.learnt) {
            return "学";
        }
        if (c.composed) {
            return c.decoded ? "◆" : "○";
        }
        if (!c.complete) {
            return "半";
        }
        if (c.fuzzy) {
            return "猜";
        }
        return "★";
    }

    private static List<String> readInputs() throws IOException {
        List<String> out = new ArrayList<>();
        if (Files.exists(INPUT_FILE)) {
            for (String raw : Files.readAllLines(INPUT_FILE, StandardCharsets.UTF_8)) {
                // 用 indexOf 而不是 split("#")：一行只有一个 "#" 时
                // `"#".split("#")` 返回的是**长度 0** 的数组（全被当分隔符、尾部空串又被去掉），
                // 取 [0] 直接越界 —— 这个坑踩过一次。
                int comment = raw.indexOf('#');
                String line = (comment < 0 ? raw : raw.substring(0, comment))
                        .trim().toLowerCase(Locale.ROOT);
                if (!line.isEmpty()) {
                    out.add(line);
                }
            }
        }
        if (out.isEmpty()) {
            for (String input : DEFAULT_INPUTS) {
                out.add(input);
            }
        }
        return out;
    }
}
