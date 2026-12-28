package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;

/**
 * Python 训练侧和 Java 推理侧必须算出同一组分数。
 *
 * <p>这是整个改动里最容易沉默出错的一环：权重的布局（{@code [out][in]} 还是
 * {@code [in][out]}）、LN 的先后、池化的方式，任何一处错了**都不会报错**，
 * 只是分数变成"某种数"。方阵转不转置看不出区别，前馈 512×128 一转就全错。
 *
 * <p>对照数据由 {@code tools/dict/gen_scorer_parity.py} 生成。
 */
public class ScorerRerankerParityTest {

    private static final String MODEL = "../app/src/main/assets/scorer.model";
    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String PARITY = "build/scorer-parity.json";

    @Test
    public void 与训练侧分数一致() throws Exception {
        File model = new File(MODEL);
        File parity = new File(PARITY);
        Assume.assumeTrue("还没有导出打分器模型", model.exists());
        Assume.assumeTrue("还没有生成对照数据（跑 gen_scorer_parity.py）", parity.exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        ScorerReranker scorer;
        try (FileInputStream in = new FileInputStream(model)) {
            scorer = ScorerReranker.load(in, vocab, dict);
        }

        String json = new String(Files.readAllBytes(parity.toPath()), StandardCharsets.UTF_8);
        List<Case> cases = parse(json);
        assertTrue("对照数据是空的", !cases.isEmpty());

        // 候选向量对照：看"得很"在两边算出来一不一样
        float[] cv = scorer.candidateVectorForTest("得很", "de'hen");
        StringBuilder cvb = new StringBuilder("Java 候选「得很」字义前6：");
        for (int i = 0; i < 6; i++) cvb.append(String.format("%.5f ", cv[i]));
        cvb.append(" 拼音前6：");
        for (int i = 32; i < 38; i++) cvb.append(String.format("%.5f ", cv[i]));
        cvb.append(" 匹配：");
        for (int i = 64; i < 72; i++) cvb.append(String.format("%.0f ", cv[i]));
        System.out.println(cvb);
        System.out.println("（Python 侧：字义 -0.03450 0.02735 0.06608 0.19989 -0.12773 -0.01163）");
        System.out.println("（Python 侧：拼音 0.05476 0.29336 0.09316 -0.03947 0.35098 -0.09119）");

        // 单 token 对照：注意力退化成恒等，能隔离出投影 / LN 的问题
        scorer.setDebug(true);
        float[] one = scorer.contextVectorForTest("的");
        scorer.setDebug(false);
        StringBuilder oneB = new StringBuilder("单token 上文向量前4：");
        for (int i = 0; i < 4 && i < one.length; i++) {
            oneB.append(String.format("%.6f ", one[i]));
        }
        System.out.println(oneB);
        System.out.println("（Python 侧应为 1.593209 0.814601 1.846916 -0.561768）");

        // 先比上文向量：这一步错了，后面全错，单独打出来好定位
        scorer.setDebug(true);
        float[] vec = scorer.contextVectorForTest("知道外国有个明星长");
        scorer.setDebug(false);
        System.out.println("（Python 侧：-0.018322 0.002448 0.003115 0.070491 0.005605 0.487181）");
        System.out.println("（Python 逐层第1层：-4.307529 -2.181971 0.393196 5.232007）");
        StringBuilder head = new StringBuilder("Java 上文向量前6：");
        for (int i = 0; i < 6 && i < vec.length; i++) {
            head.append(String.format("%.6f ", vec[i]));
        }
        System.out.println(head);

        double worst = 0;
        int checked = 0;
        for (Case c : cases) {
            float[] got = scorer.score(c.context, c.typed, c.words);
            for (int i = 0; i < c.words.size() && i < c.scores.length; i++) {
                if (Float.isInfinite(got[i])) {
                    continue;
                }
                double diff = Math.abs(got[i] - c.scores[i]);
                worst = Math.max(worst, diff);
                checked++;
            }
        }
        System.out.println("parity：比了 " + checked + " 个分数，最大偏差 " + worst);
        // 训练和推理的浮点路径不同（float32 累加顺序、GELU 用 tanh 近似），
        // 允许千分之几到百分之一的误差；布局错了会差到整数级别（实测 24+）。
        assertTrue("Java 与训练侧差太多（最大偏差 " + worst
                + "），多半是权重布局或公式不对", worst < 0.15);
    }

    // ---- 极简 JSON 解析：格式是自己生成的一层数组，不值得引入依赖 ----

    private static final class Case {
        String context;
        String typed;
        List<String> words = new ArrayList<>();
        double[] scores;
    }

    private static List<Case> parse(String json) {
        List<Case> out = new ArrayList<>();
        int pos = 0;
        while (true) {
            int ctx = json.indexOf("\"context\"", pos);
            if (ctx < 0) {
                break;
            }
            Case c = new Case();
            c.context = readString(json, ctx + 9);
            int py = json.indexOf("\"typed\"", ctx);
            c.typed = readString(json, py + 7);
            int next = json.indexOf("\"scores\"", py);
            int wordsAt = json.indexOf("\"words\"", py);
            c.words = readArray(json, wordsAt + 7);
            c.scores = readNumbers(json, next + 8);
            out.add(c);
            pos = next + 9;
        }
        return out;
    }

    private static String readString(String s, int from) {
        int q1 = s.indexOf('"', from);
        int q2 = s.indexOf('"', q1 + 1);
        return s.substring(q1 + 1, q2);
    }

    private static List<String> readArray(String s, int from) {
        List<String> out = new ArrayList<>();
        int open = s.indexOf('[', from);
        int close = s.indexOf(']', open);
        String body = s.substring(open + 1, close).trim();
        if (body.isEmpty()) {
            return out;
        }
        int at = 0;
        while (true) {
            int q1 = body.indexOf('"', at);
            if (q1 < 0) {
                break;
            }
            int q2 = body.indexOf('"', q1 + 1);
            out.add(body.substring(q1 + 1, q2));
            at = q2 + 1;
        }
        return out;
    }

    private static double[] readNumbers(String s, int from) {
        int open = s.indexOf('[', from);
        int close = s.indexOf(']', open);
        String body = s.substring(open + 1, close).trim();
        if (body.isEmpty()) {
            return new double[0];
        }
        String[] parts = body.split(",");
        double[] out = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Double.parseDouble(parts[i].trim());
        }
        return out;
    }
}
