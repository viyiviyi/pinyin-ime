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

/**
 * 重排器在候选多的时候要多久。
 *
 * <p>它现在排"全部候选"（前 100 个），序列长度随候选数线性涨、注意力随长度平方涨。
 * 用户对出字速度的要求是"打一个音节就出来"，所以这个数决定了能不能真的全排。
 * 桌面 JVM 的数字乘 2~3 大约是手机。
 */
public class CandidateRerankCostTest {

    private static final String RERANKER = "../app/src/main/assets/reranker.model";
    private static final String DICT = "../app/src/main/assets/pinyin.dict";

    @Test
    public void 候选数越多重排越慢() throws Exception {
        Assume.assumeTrue(new File(RERANKER).exists());
        Assume.assumeTrue(new File(DICT).exists());

        CandidateReranker reranker;
        try (FileInputStream in = new FileInputStream(RERANKER)) {
            reranker = CandidateReranker.load(in);
        }
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        // 候选词直接写死：测的是"序列多长时前向多久"，不需要真实词库
        String[] sample = {
                "你好", "今天", "明天", "我们", "你们", "他们", "什么", "为什么",
                "中国", "公司", "工作", "时间", "问题", "地方", "东西", "事情",
                "可以", "已经", "因为", "所以", "但是", "如果", "虽然", "然后",
                "知道", "觉得", "应该", "需要", "喜欢", "开始", "结束", "继续",
        };
        List<String> pool = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            pool.add(sample[i % sample.length]);
        }

        StringBuilder report = new StringBuilder();
        report.append("候选重排耗时（桌面 JVM）\n");
        report.append("========================\n\n");
        report.append("候选数   序列长度   一次前向\n");
        for (int n : new int[]{5, 10, 20, 40, 60, 80, 100}) {
            List<String> words = pool.subList(0, Math.min(n, pool.size()));
            int seqLen = 13;
            for (String word : words) {
                seqLen += word.length() + 1;
            }
            // 预热一次再计时
            for (int i = 0; i < 3; i++) {
                reranker.score("今天天气不错", words);
            }
            long started = System.nanoTime();
            int rounds = 10;
            for (int i = 0; i < rounds; i++) {
                reranker.score("今天天气不错", words);
            }
            double ms = (System.nanoTime() - started) / 1e6 / rounds;
            report.append(String.format(Locale.US, "%-8d %-10d %6.2f 毫秒%n", n, seqLen, ms));
        }

        Path out = Paths.get("build", "rerank-cost.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/rerank-cost.txt");
    }
}
