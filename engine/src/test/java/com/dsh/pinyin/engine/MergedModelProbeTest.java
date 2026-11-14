package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/**
 * 合并后的那个模型：同一个文件既要解拼音，也要纯靠上文猜下一个字。
 *
 * <p>这份探针同时量两件事，缺一不可：
 * <ul>
 *   <li>纯上文预测：`今天天气` 后面该是「不、很、真、太」，不是随机字；</li>
 *   <li>解拼音：错拼、长拼、带下文纠错都要还在。</li>
 * </ul>
 */
public class MergedModelProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin-py.model";
    private static final String DOMAIN = "../app/src/main/assets/domain-words.txt";

    /** 纯上文：上文 → 预期落在前 10 的字。 */
    private static final String[][] NEXT = {
            {"今天天气", "不很真好太特预"},
            {"他说话很", "多好难不容易"},
            {"这道菜太好", "了吃玩看"},
            {"这个方案我觉", "得"},
            {"请你把文件", "给删放写发"},
            {"他把手机放在桌", "上子面"},
            {"这也太离谱了", "吧啊"},
    };

    /** 解拼音：输入 → 期望的文字。 */
    private static final String[][] DECODE = {
            {"nihao", "你好"},
            {"woomen", "我们"},
            {"niimen", "你们"},
            {"keeyi", "可以"},
            {"mingtianwoyaoqugongsi", "明天我要去公司"},
            {"mingtianwoyaoqygongsi", "明天我要去公司"},
            {"buhuihaohaochifan", "不会好好吃饭"},
            {"jintianwanshangchishenme", "今天晚上吃什么"},
    };

    @Test
    public void 合并后的模型两种用法() throws Exception {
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
        report.append("合并后的模型：纯上文预测 + 解拼音\n");
        report.append("=============================\n");
        report.append(String.format(Locale.US, "文件 %d 字节（%.1f MB），支持纯上文预测：%s%n%n",
                new File(MODEL).length(), new File(MODEL).length() / 1048576.0,
                model.supportsNextChar()));

        // ---- 一、纯上文预测 ----
        report.append("一、纯上文猜下一个字（整张字表前 10）\n");
        int nextHit = 0;
        for (String[] item : NEXT) {
            String context = item[0];
            String expect = item[1];
            float[] scores = model.nextScores(vocab.charsOf(context));
            if (scores == null) {
                report.append("  「").append(context).append("」模型不支持\n");
                continue;
            }
            Integer[] order = new Integer[scores.length];
            for (int i = 0; i < scores.length; i++) {
                order[i] = i;
            }
            java.util.Arrays.sort(order, (a, b) -> Float.compare(scores[b], scores[a]));
            StringBuilder top = new StringBuilder();
            boolean hit = false;
            for (int k = 0; k < 10; k++) {
                String ch = vocab.tokens().get(order[k]);
                if (k > 0) {
                    top.append(' ');
                }
                top.append(ch);
                if (expect.indexOf(ch) >= 0) {
                    hit = true;
                }
            }
            if (hit) {
                nextHit++;
            }
            report.append(String.format(Locale.US, "  「%s」→ %s%s%n",
                    context, top, hit ? "" : "   ← 预期里没有：" + expect));
        }
        report.append(String.format(Locale.US, "  命中 %d / %d%n%n", nextHit, NEXT.length));

        // ---- 二、解拼音 ----
        report.append("二、解拼音（走完整候选）\n");
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT)) {
            engine = ImeEngine.create(dictIn, null, false);
        }
        try (Reader in = new InputStreamReader(
                new FileInputStream(DOMAIN), StandardCharsets.UTF_8)) {
            engine.importDomainWords(in);
        }
        try (FileInputStream in = new FileInputStream(MODEL)) {
            engine.attachPinyinModel(PinyinModel.load(in));
        }
        int decoded = 0;
        for (String[] item : DECODE) {
            List<ImeEngine.Candidate> list = engine.candidates(item[0], 30);
            int rank = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(item[1])) {
                    rank = i;
                    break;
                }
            }
            if (rank == 0) {
                decoded++;
            }
            report.append(String.format(Locale.US, "  %-26s → %-14s %s%n",
                    item[0], item[1], rank < 0 ? "不在候选" : "第 " + (rank + 1)));
        }
        report.append(String.format(Locale.US, "  第一候选正确 %d / %d%n", decoded, DECODE.length));

        Path out = Paths.get("build", "merged-model-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/merged-model-probe.txt  上文命中 " + nextHit
                + "/" + NEXT.length + "  解码第一 " + decoded + "/" + DECODE.length);
    }
}
