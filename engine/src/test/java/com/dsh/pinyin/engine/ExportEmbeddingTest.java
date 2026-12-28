package com.dsh.pinyin.engine;

import org.junit.Test;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

import static org.junit.Assert.assertTrue;

/**
 * 把字级语言模型里的**字嵌入**导出成裸 float32，给训练打分器用。
 *
 * <p>为什么需要这一步：打分器里每个候选的"字义"那段，应该是**训练好的**
 * 字向量，而不是随机初始化再让打分器现学 —— 0.83M 参数既撑不起语言理解，
 * 也学不出 6870 个字的相似度。先拿现成的，再训打分器。
 *
 * <p>为什么不在 Python 里自己解文件：这个文件是 PYM1 v9，头部字段在版本之间
 * 挪过位置，我在 Python 里猜了三次都不对（版本读成 2304、层数读成 6 亿）。
 * Java 那边本来就有一套对的解析器，直接用它。
 */
public class ExportEmbeddingTest {

    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String OUT = "build/embed-chars.f32";

    @Test
    public void 导出字嵌入() throws Exception {
        File model = new File(MODEL);
        File dictFile = new File(DICT);
        assertTrue("找不到模型文件：" + MODEL, model.exists());
        assertTrue("找不到词库：" + DICT, dictFile.exists());

        Vocabulary vocab;
        try (InputStream in = new FileInputStream(dictFile)) {
            vocab = Vocabulary.build(PinyinDict.load(in));
        }
        NeuralRanker ranker;
        try (InputStream in = new FileInputStream(model)) {
            ranker = ModelSerializer.load(in, vocab);
        }

        float[] embed = ranker.tokenEmbed();
        int chars = ModelConfig.CHARS;
        int dim = embed.length / chars;
        System.out.println("字嵌入 " + chars + " 行 × " + dim + " 维 = " + embed.length);

        File out = new File(OUT);
        File parent = out.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        try (DataOutputStream os = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(out), 1 << 16))) {
            for (float v : embed) {
                os.writeFloat(v);
            }
        }
        System.out.println("已写到 " + out.getAbsolutePath() + "（" + out.length() + " 字节）");

        // 顺手验证：字向量之间要有区别，全一样说明又读错了
        double first = 0;
        double diff = 0;
        int n = Math.min(chars, 200);
        for (int i = 0; i < n; i++) {
            first += Math.abs(embed[i * dim]);
            diff += Math.abs(embed[i * dim] - embed[0]);
        }
        System.out.println("抽样：200 行第 0 列绝对值合计 " + first
                + "，与第 0 行的差合计 " + diff);
    }
}
