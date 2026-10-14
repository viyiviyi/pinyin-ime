package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

/**
 * 量一下输入法常驻内存，以及用起来之后会不会越长越胖。
 *
 * 这不是精度测量 —— JVM 上 GC 什么时候回收、堆怎么涨都是不可控的。它只回答
 * 两个工程问题：装完之后大概占多少，以及敲了几千个词之后还稳不稳。
 */
public class RuntimeMemoryTest {

    private static final String DICT_PATH = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL_PATH = "../app/src/main/assets/pinyin.model";
    private static final String REPORT = "build/memory-report.txt";

    /** 保住引用，免得刚建好的东西被 GC 掉、量出来是 0。 */
    private static Object hold;

    private static boolean assetsExist() {
        return new File(DICT_PATH).exists() && new File(MODEL_PATH).exists();
    }

    private static long used() {
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    /** 反复 GC 到读数基本稳住，再取。 */
    private static long settle() throws InterruptedException {
        long last = Long.MAX_VALUE;
        for (int i = 0; i < 6; i++) {
            System.gc();
            Thread.sleep(80);
            long now = used();
            if (Math.abs(now - last) < 256 * 1024L) {
                return now;
            }
            last = now;
        }
        return last;
    }

    private static long kb(long bytes) {
        return Math.round(bytes / 1024.0);
    }

    private static ImeEngine loadEngine() throws IOException {
        try (InputStream dictIn = new FileInputStream(DICT_PATH);
             InputStream modelIn = new FileInputStream(MODEL_PATH)) {
            return ImeEngine.create(dictIn, modelIn, false);
        }
    }

    /**
     * 逐件加载并测量：词库、字表、模型权重。
     *
     * 必须单独一个方法 —— 局部变量在方法返回前都算可达，留在主流程里会让后面
     * 测引擎时把这一份词库又算一遍，凭空多出二十几兆。
     *
     * @return {空载, 加载词库后, 加字表后, 加模型后} 四个堆占用读数
     */
    private static long[] measureComponents() throws Exception {
        long base = settle();

        PinyinDict dict;
        try (InputStream in = new FileInputStream(DICT_PATH)) {
            dict = PinyinDict.load(in);
        }
        long afterDict = settle();

        Vocabulary vocab = Vocabulary.build(dict);
        long afterVocab = settle();

        NeuralRanker ranker;
        try (InputStream in = new FileInputStream(MODEL_PATH)) {
            ranker = ModelSerializer.load(in, vocab);
        }
        long afterModel = settle();

        hold = ranker;
        dict.entries().size();
        vocab.size();
        return new long[]{base, afterDict, afterVocab, afterModel};
    }

    @Test
    public void 量运行时内存() throws Exception {
        Assume.assumeTrue("assets 还没生成，跳过", assetsExist());
        new File("build").mkdirs();

        StringBuilder sb = new StringBuilder();
        sb.append("拼音输入法运行时内存（JVM 实测，非 Android 真机）\n");
        sb.append("================================================\n\n");

        long fileDict = new File(DICT_PATH).length();
        long fileModel = new File(MODEL_PATH).length();
        sb.append(String.format("磁盘上的文件：词库 %d KB，模型 %d KB，合计 %d KB%n%n",
                kb(fileDict), kb(fileModel), kb(fileDict + fileModel)));

        long[] stage = measureComponents();
        long base = stage[0];

        // 词库和字表的测量已经拿到手了，把引用松开，别让它们污染下一段
        hold = null;
        settle();

        int entries;
        int chars;

        // ---- 完整引擎 ----
        long beforeEngine = settle();
        ImeEngine engine = loadEngine();
        hold = engine;
        long afterEngine = settle();

        entries = engine.dict().entries().size();
        chars = engine.vocabulary().size();
        long paramBytes = ModelConfig.attentionParamCount() * 4L;

        long dictKb = kb(stage[1] - stage[0]);
        long vocabKb = kb(stage[2] - stage[1]);
        long modelKb = kb(stage[3] - stage[2]);
        long engineKb = kb(afterEngine - beforeEngine);
        // ④ 是"整个引擎"减去上面三件，剩下的才是音节树、联想池、各种索引。
        // 以前这里直接用"整个引擎"的增量，等于把词库、字表、模型又算了一遍 ——
        // 那一行写着"＋音节树、候选池、各种索引"，数字却是全部。
        long indexKb = engineKb - dictKb - vocabKb - modelKb;

        sb.append(String.format("① 词库（%d 条）                %6d KB%n", entries, dictKb));
        sb.append(String.format("② ＋字表（%d 字）               %6d KB%n", chars, vocabKb));
        sb.append(String.format("③ ＋模型权重                    %6d KB%n", modelKb));
        sb.append(String.format("   权重是 %d 个 float32 参数，文件 %d KB，载入后 %d KB（%.2f 倍）%n",
                ModelConfig.attentionParamCount(), kb(fileModel), modelKb,
                (double) modelKb / Math.max(1, kb(fileModel))));
        sb.append(String.format("④ ＋音节树、候选池、各种索引    %6d KB%n", indexKb));
        sb.append(String.format("   ────────────────────────────────────%n"));
        sb.append(String.format("   常驻合计                      %6d KB  ≈ %.1f MB%n%n",
                kb(afterEngine - base), (afterEngine - base) / 1048576.0));

        // ---- 用起来之后 ----
        long beforeUse = settle();
        int commits = 0;
        String[] words = {"你好", "今天", "天气", "我们", "什么", "中国", "北京", "时候",
                "一个", "没有", "知道", "可以", "这样", "因为", "所以", "但是"};
        for (int round = 0; round < 400; round++) {
            List<ImeEngine.Candidate> shown = engine.candidates("nihao", 20);
            engine.setPackage("com.tencent.mm");
            String word = words[round % words.length];
            // 走真实的上屏路径：它内部会调 train()
            String pinyin = shown.isEmpty() ? "ni'hao" : shown.get(0).pinyin;
            engine.commit(pinyin, word);
            commits++;
        }
        hold = engine;
        long afterUse = settle();
        sb.append(String.format("⑤ 上屏 %d 次之后，比刚加载多       %6d KB%n",
                commits, kb(afterUse - beforeUse)));
        sb.append(String.format("   学习数据：应用内词 %d 个，纠错条 %d 条，词对 %d 条，用户词 %d 个%n",
                engine.learning().wordsFor("com.tencent.mm"), engine.learning().correctionEntries(),
                engine.learning().pairEntries(), engine.userDictionary().entries().size()));

        Files.write(Paths.get(REPORT), sb.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("报告已写入 " + REPORT);
    }
}
