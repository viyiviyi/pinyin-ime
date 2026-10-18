package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 在线训练的结果到底存没存住。
 *
 * 这件事曾经有个很难发现的坑：权重早先是按行 int8 量化着存的，每行 127 级，而
 * 在线学习每次只挪动几千个参数、幅度并不随行缩放。实测超高频字那一行，一次梯度
 * 下降只挪了 0.27 个量化格 —— 训练照常跑，存盘一四舍五入全抹掉，模型看起来在学，
 * 其实什么也没留下。
 *
 * 现在权重按 float32 原样存。下面这几个测试钉住的就是"一个字节都不许差"。
 */
public class ModelPersistenceTest {

    private static final String DICT_PATH = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL_PATH = "../app/src/main/assets/pinyin.model";

    private static boolean assetsExist() {
        return new File(DICT_PATH).exists() && new File(MODEL_PATH).exists();
    }

    private static byte[] readAll(String path) throws Exception {
        return Files.readAllBytes(Paths.get(path));
    }

    private static PinyinDict loadDict() throws Exception {
        try (InputStream in = new FileInputStream(DICT_PATH)) {
            return PinyinDict.load(in);
        }
    }

    private static NeuralRanker loadModel(Vocabulary vocab) throws Exception {
        try (InputStream in = new FileInputStream(MODEL_PATH)) {
            return ModelSerializer.load(in, vocab);
        }
    }

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i + 1;
            }
        }
        return -1;
    }

    private static float maxDiff(float[] a, float[] b) {
        float worst = 0f;
        for (int i = 0; i < a.length; i++) {
            worst = Math.max(worst, Math.abs(a[i] - b[i]));
        }
        return worst;
    }

    /**
     * 反复存盘读盘五十轮，权重应当一个字节都不变。
     *
     * float32 原样存，理论上第一轮就该精确一致。之所以还要跑五十轮，是因为
     * "存"和"读"各自都可能悄悄做转换（换行、字节序、缓冲），一轮看不出来、
     * 五十轮就会显出漂移。
     */
    @Test
    public void 反复存盘五十轮一个字节都不变() throws Exception {
        Assume.assumeTrue("assets 还没生成，跳过", assetsExist());

        PinyinDict dict = loadDict();
        Vocabulary vocab = Vocabulary.build(dict);
        NeuralRanker model = loadModel(vocab);

        float[] first = model.queryWeights()[0].clone();
        double firstMagnitude = model.weightMagnitude();

        for (int round = 0; round < 50; round++) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ModelSerializer.save(model, vocab, out);
            model = ModelSerializer.load(new ByteArrayInputStream(out.toByteArray()), vocab);
        }

        float worst = maxDiff(first, model.queryWeights()[0]);
        double magnitudeDrift = Math.abs(model.weightMagnitude() - firstMagnitude);

        Files.write(Paths.get("build/persistence-report.txt"),
                String.format("反复存盘读盘 50 轮%n权重最大改变 %.9f%n整体幅度漂移 %.9f%n",
                        worst, magnitudeDrift).getBytes(StandardCharsets.UTF_8));

        assertEquals("float32 原样存取，五十轮之后不该有任何改变", 0f, worst, 0f);
        assertEquals("权重总量级也不该动", firstMagnitude, model.weightMagnitude(), 0.0);
    }

    /**
     * 权重挪动的每一分，都要能原样存回来。
     *
     * 这件事曾经有个很难发现的坑：权重早先是按行 int8 量化着存的，每行 127 级，
     * 而每次更新挪动的幅度并不随行缩放 —— 实测超高频字那一行一次只挪 0.27 个
     * 量化格，存盘一四舍五入全抹掉。现在按 float32 原样存，这里钉住的就是
     * "改动一丝都不许丢"。
     *
     * 早先这个测试是用模型自己的在线学习来制造改动的。新架构砍掉了端侧训练
     * （嵌入与输出绑定共用一份权重，没有便宜的输出头可单独更新），所以改动的
     * 来源换成了直接扰动权重 —— 要验的是存取，不是学习。
     */
    @Test
    public void 权重改过之后存盘读回分毫不差() throws Exception {
        Assume.assumeTrue("assets 还没生成，跳过", assetsExist());

        PinyinDict dict = loadDict();
        Vocabulary vocab = Vocabulary.build(dict);
        NeuralRanker model = loadModel(vocab);

        float[] beforeEmbed = model.tokenEmbed().clone();
        float[] beforeQ = model.queryWeights()[0].clone();
        float[] beforeFfn = model.ffnFirstWeights()[0].clone();
        float[] beforeNorm = model.finalNormBias().clone();

        // 幅度取小一点：量化存储当年就是在这种"挪一点点"的情形下静默失效的
        model.tokenEmbed()[12345] += 0.001f;
        model.tokenEmbed()[999] -= 0.0005f;
        model.queryWeights()[0][77] -= 0.002f;
        model.ffnFirstWeights()[0][31] += 0.003f;
        model.finalNormBias()[5] += 0.004f;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ModelSerializer.save(model, vocab, out);
        NeuralRanker reloaded = ModelSerializer.load(new ByteArrayInputStream(out.toByteArray()),
                vocab);

        float embedMoved = maxDiff(beforeEmbed, model.tokenEmbed());
        float qMoved = maxDiff(beforeQ, model.queryWeights()[0]);
        float ffnMoved = maxDiff(beforeFfn, model.ffnFirstWeights()[0]);
        float normMoved = maxDiff(beforeNorm, model.finalNormBias());
        float embedLoss = maxDiff(model.tokenEmbed(), reloaded.tokenEmbed());
        float qLoss = maxDiff(model.queryWeights()[0], reloaded.queryWeights()[0]);
        float ffnLoss = maxDiff(model.ffnFirstWeights()[0], reloaded.ffnFirstWeights()[0]);
        float normLoss = maxDiff(model.finalNormBias(), reloaded.finalNormBias());

        StringBuilder sb = new StringBuilder();
        sb.append("权重扰动之后存盘读回\n\n");
        sb.append(String.format("嵌入             扰动 %.6f   读回误差 %.9f%n", embedMoved, embedLoss));
        sb.append(String.format("Q 投影           扰动 %.6f   读回误差 %.9f%n", qMoved, qLoss));
        sb.append(String.format("前馈第一层       扰动 %.6f   读回误差 %.9f%n", ffnMoved, ffnLoss));
        sb.append(String.format("输出层归一化偏置 扰动 %.6f   读回误差 %.9f%n", normMoved, normLoss));
        Files.write(Paths.get("build/model-roundtrip-report.txt"),
                sb.toString().getBytes(StandardCharsets.UTF_8));

        assertTrue("嵌入总得真的被改动过，否则这个测试什么也没验：" + embedMoved, embedMoved > 0f);
        assertTrue("Q 投影同理：" + qMoved, qMoved > 0f);
        assertTrue("前馈同理：" + ffnMoved, ffnMoved > 0f);
        assertTrue("归一化偏置同理：" + normMoved, normMoved > 0f);
        assertEquals("嵌入的改动存盘读回不许丢", 0f, embedLoss, 0f);
        assertEquals("Q 投影同理", 0f, qLoss, 0f);
        assertEquals("前馈同理", 0f, ffnLoss, 0f);
        assertEquals("归一化偏置同理", 0f, normLoss, 0f);
    }

    /**
     * 端到端：学一个词 → 存盘 → 重启 → 学到的还在。
     *
     * 这是用户真正在乎的那件事 —— "我用几天之后，它记不记得我"。走的是 App 里
     * 真用的那条路：模型存盘、学习账本写文本、用户词库写文本，重启时逐样读回。
     */
    @Test
    public void 学到的词存盘重启之后还在() throws Exception {
        Assume.assumeTrue("assets 还没生成，跳过", assetsExist());
        byte[] dictBytes = readAll(DICT_PATH);
        byte[] modelBytes = readAll(MODEL_PATH);

        // ---- 第一次运行：这个词词库里没有，用户只能一个字一个字打出来 ----
        ImeEngine engine = ImeEngine.create(new ByteArrayInputStream(dictBytes),
                new ByteArrayInputStream(modelBytes), false);
        int freshRank = rankOf(engine.candidates("yidou", 20), "一抖");
        // 打满门槛，见 UserDictionary.MIN_COUNT —— 同一串要连着打够次数才算记住
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.commit("yi", "一", "dou");
            engine.commit("dou", "抖", "");
        }
        int learnedRank = rankOf(engine.candidates("yidou", 20), "一抖");

        // ---- 落盘：完全按 PinyinInputMethod.saveNow 的那几样 ----
        ByteArrayOutputStream modelOut = new ByteArrayOutputStream();
        ModelSerializer.save(engine.ranker(), engine.vocabulary(), modelOut);
        StringWriter learningOut = new StringWriter();
        engine.learning().save(learningOut);
        StringWriter userOut = new StringWriter();
        engine.userDictionary().save(userOut);

        // ---- 重启 ----
        ImeEngine restarted = ImeEngine.create(new ByteArrayInputStream(dictBytes),
                new ByteArrayInputStream(modelOut.toByteArray()), false);
        restarted.learning().load(new StringReader(learningOut.toString()));
        restarted.importUserDictionary(new StringReader(userOut.toString()));
        int restoredRank = rankOf(restarted.candidates("yidou", 20), "一抖");

        StringBuilder sb = new StringBuilder();
        sb.append("「一抖」在 yidou 里的名次\n");
        sb.append(String.format("  全新安装（没学过）  %s%n", freshRank < 0 ? "不在候选里" : "第 " + freshRank));
        sb.append(String.format("  一个字一个字打过之后  %s%n",
                learnedRank < 0 ? "不在候选里" : "第 " + learnedRank));
        sb.append(String.format("  存盘重启之后        %s%n", restoredRank < 0 ? "不在候选里" : "第 " + restoredRank));
        sb.append(String.format("  用户词库条目 %d 个，重启后 %d 个%n",
                engine.userDictionary().entries().size(),
                restarted.userDictionary().entries().size()));
        Files.write(Paths.get("build/learning-persistence-report.txt"),
                sb.toString().getBytes(StandardCharsets.UTF_8));

        assertEquals("打过的词应该是第一", 1, learnedRank);
        assertEquals("重启之后不该忘", learnedRank, restoredRank);
    }
}
