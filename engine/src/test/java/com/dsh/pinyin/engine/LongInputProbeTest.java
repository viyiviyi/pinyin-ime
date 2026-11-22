package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 探针：超长输入下候选栏里到底有什么。
 *
 * <p>用户的原话是「输入很长的内容……从多到少查到有词，而不是输入很多查不到就
 * 只剩单子」。这个探针把几条超长输入的前 30 个候选打出来，看两件事：
 *
 * <pre>
 *   1. 第一条候选是不是词（而不是单字）；
 *   2. 候选里还有没有词；以及整条输入要跑多久。
 * </pre>
 *
 * <p>只用来量，不参与断言。跑法：
 * {@code gradle :engine:test -PwithReports --tests '*LongInputProbeTest'}
 */
public class LongInputProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[] INPUTS = {
            "jintiantianqibucuo",                 // 今天天气不错
            "womenmingtianqugongsi",              // 我们明天去公司
            "zhegegongjuhenhaoyong",              // 这个工具很好用
            "zhongguorenminyinhang",              // 中国人民银行
            "renminribaozazhishe",                // 人民日报杂志社
            "womendejiaxiangzainalima",           // 我们的家乡在哪里吗
    };

    @Test
    public void 超长输入的候选组成() throws IOException {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        System.out.println("=== 超长输入的候选");
        // 逐字拼接在不同阈值下能走多远
        System.out.println("=== 拼接阈值扫描");
        for (String input : new String[]{"womenmingtianqugongsi", "jintiantianqibucuo",
                "womendejiaxiangzainalima", "mingtianwoyaoqugongsi"}) {
            StringBuilder line = new StringBuilder("  " + input + " -> ");
            for (float threshold : new float[]{0.3f, 1.0f, 1.5f, 2.5f, 4.0f}) {
                SentenceDecoder.Candidate candidate =
                        engine.decoder().decodeChain(input, new int[0], threshold);
                line.append(String.format(java.util.Locale.US, "[%.1f]%s ",
                        threshold, candidate == null ? "null" : candidate.toString()));
            }
            System.out.println(line);
        }
        PinyinSegmenter segmenter = new PinyinSegmenter();
        for (String input : INPUTS) {
            java.util.List<java.util.List<String>> paths = segmenter.segment(input, 8);
            System.out.println("  切法：" + input + " -> " + paths);
            long t0 = System.nanoTime();
            List<ImeEngine.Candidate> list = engine.candidates(input, 60);
            long cost = System.nanoTime() - t0;
            List<String> words = new ArrayList<>();
            int single = 0;
            int multi = 0;
            for (int i = 0; i < list.size(); i++) {
                ImeEngine.Candidate candidate = list.get(i);
                if (candidate.word.length() == 1) {
                    single++;
                } else {
                    multi++;
                }
                if (i < 30) {
                    words.add(candidate.word + (candidate.decoded ? "(解)" : ""));
                }
            }
            System.out.println(String.format(java.util.Locale.US,
                    "  输入 %-26s 用时 %5.1f 毫秒  词 %d 个 / 单字 %d 个",
                    input, cost / 1_000_000.0, multi, single));
            System.out.println("    前 30：" + words);
        }
    }
}
