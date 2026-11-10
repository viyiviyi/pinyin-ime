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
 * 长句到底能不能用：按用户真实的敲法（整串、不带撇号）量三件事。
 *
 * <ol>
 *   <li>整串打完时，想要的整句排第几位、是不是解码候选；</li>
 *   <li>打到一半（前缀）时，候选栏里有没有"整句预测"这种东西；</li>
 *   <li>候选栏前 12 位里，解码候选占几条、位置在哪。</li>
 * </ol>
 */
public class LongSentenceProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final int LIMIT = 300;
    private static final int SCREEN = 12;

    /** 句子与其"用户会敲的整串拼音"（不带撇号、全拼）。 */
    private static final String[][] CASES = {
            {"明天我要去公司", "mingtianwoyaoqugongsi"},
            {"今天晚上吃什么", "jintianwanshangchishenme"},
            {"我们明天见面吧", "womenmingtianjianmianba"},
            {"这个方案我觉得不行", "zhegefanganwojuedebuxing"},
            {"你咋这么能扯", "nizazhemenengche"},
            {"这也太离谱了吧", "zheyetailipuleba"},
            {"别整这些没用的", "biezhengzhexieweiyongde"},
            {"咱俩谁跟谁啊", "zanliasheigensheia"},
            {"你搁这儿干啥呢", "nigezheerganshane"},
            {"这波操作我服了", "zhebocaozuowofule"},
            {"吃完饭再说吧", "chiwanfanzaishuoba"},
            {"明天见吧老铁", "mingtianjianbalaotie"},
            {"给我整不会了", "geiwobuzhenghuile"},
            {"咱就是说", "zanjiushishuo"},
            {"有被冒犯到", "youbeimaofandao"},
    };

    @Test
    public void 长句候选与增量预测() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("长句候选（整串输入、不带撇号、请求 300 条）\n");
        report.append("==========================================\n\n");

        int rank1 = 0, rank3 = 0, rank10 = 0, rankScreen = 0, absent = 0;
        int decodedInScreenTotal = 0;

        for (String[] item : CASES) {
            String sentence = item[0];
            String pinyin = item[1];
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, LIMIT);
            int rank = -1;
            boolean isDecoded = false;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(sentence)) {
                    rank = i;
                    isDecoded = list.get(i).decoded;
                    break;
                }
            }
            int decodedInScreen = 0;
            StringBuilder screen = new StringBuilder();
            for (int i = 0; i < Math.min(SCREEN, list.size()); i++) {
                ImeEngine.Candidate c = list.get(i);
                if (c.decoded) {
                    decodedInScreen++;
                }
                if (i > 0) {
                    screen.append(' ');
                }
                screen.append(c.word);
                if (c.decoded) {
                    screen.append('*');
                }
            }
            decodedInScreenTotal += decodedInScreen;

            String rankText;
            if (rank < 0) {
                absent++;
                rankText = "不在候选";
            } else {
                if (rank == 0) rank1++;
                if (rank < 3) rank3++;
                if (rank < 10) rank10++;
                if (rank < SCREEN) rankScreen++;
                rankText = String.format(Locale.US, "第 %d 位%s", rank + 1,
                        isDecoded ? "（解码）" : "（非解码）");
            }
            report.append(String.format(Locale.US, "%-16s %-28s %s%n",
                    sentence, pinyin, rankText));
            report.append(String.format(Locale.US, "    首屏 %d 条里有解码 %d 条: %s%n",
                    Math.min(SCREEN, list.size()), decodedInScreen, screen));
            report.append(String.format(Locale.US, "    候选总数 %d，解码候选总数 %d%n",
                    list.size(), countDecoded(list)));
        }

        report.append('\n');
        report.append(String.format(Locale.US,
                "汇总：第一 %d  前 3 %d  前 10 %d  首屏 %d  不在候选 %d（共 %d）%n",
                rank1, rank3, rank10, rankScreen, absent, CASES.length));
        report.append(String.format(Locale.US,
                "首屏解码候选平均 %.1f 条 / 每句%n",
                decodedInScreenTotal / (double) CASES.length));

        // ---- 增量：打到一半时有没有整句预测 ----
        report.append('\n');
        report.append("增量预测：每多打一个字母，首屏里最长的那条解码候选\n");
        report.append("----------------------------------------------------\n");
        String sentence = "明天我要去公司";
        String pinyin = "mingtianwoyaoqugongsi";
        for (int len = 2; len <= pinyin.length(); len++) {
            String prefix = pinyin.substring(0, len);
            List<ImeEngine.Candidate> list = engine.candidates(prefix, LIMIT);
            String best = null;
            int bestAt = -1;
            for (int i = 0; i < list.size(); i++) {
                ImeEngine.Candidate c = list.get(i);
                if (c.decoded && (best == null || c.word.length() > best.length())) {
                    best = c.word;
                    bestAt = i;
                }
            }
            report.append(String.format(Locale.US, "  %-28s ", prefix));
            if (best == null) {
                report.append("（首屏没有解码候选）");
                if (!list.isEmpty()) {
                    report.append("  首位=").append(list.get(0).word);
                }
            } else {
                report.append(String.format(Locale.US, "最长解码=%-12s 第 %d 位", best, bestAt + 1));
            }
            report.append('\n');
        }

        // ---- 权重 0.5 的逐句明细 ----
        engine.decoder().setModelWeight(0.5f);
        report.append('\n');
        report.append("权重 0.5 逐句明细\n");
        report.append("------------------\n");
        for (String[] item : CASES) {
            List<ImeEngine.Candidate> list = engine.candidates(item[1], LIMIT);
            int rank = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(item[0])) {
                    rank = i;
                    break;
                }
            }
            StringBuilder screen = new StringBuilder();
            for (int i = 0; i < Math.min(SCREEN, list.size()); i++) {
                if (i > 0) {
                    screen.append(' ');
                }
                screen.append(list.get(i).word);
            }
            report.append(String.format(Locale.US, "  %-16s 第 %d 位  首屏: %s%n",
                    item[0], rank < 0 ? -1 : rank + 1, screen));
        }
        engine.decoder().setModelWeight(SentenceDecoder.DEFAULT_MODEL_WEIGHT);

        // ---- 模型权重扫描：第一候选到底是错字变体还是原句 ----
        report.append('\n');
        report.append("模型权重扫描（第一 / 前 3 / 前 10 / 首屏 / 不在）\n");
        report.append("----------------------------------------------\n");
        for (float weight : new float[]{0f, 0.5f, 1f, 1.5f, 2f, 3f}) {
            engine.decoder().setModelWeight(weight);
            int r1 = 0, r3 = 0, r10 = 0, rs = 0, absentW = 0;
            for (String[] item : CASES) {
                List<ImeEngine.Candidate> list = engine.candidates(item[1], LIMIT);
                int rank = -1;
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).word.equals(item[0])) {
                        rank = i;
                        break;
                    }
                }
                if (rank < 0) {
                    absentW++;
                } else {
                    if (rank == 0) r1++;
                    if (rank < 3) r3++;
                    if (rank < 10) r10++;
                    if (rank < SCREEN) rs++;
                }
            }
            report.append(String.format(Locale.US,
                    "  权重 %.1f：第一 %d  前 3 %d  前 10 %d  首屏 %d  不在 %d%n",
                    weight, r1, r3, r10, rs, absentW));
        }
        engine.decoder().setModelWeight(SentenceDecoder.DEFAULT_MODEL_WEIGHT);

        Path out = Paths.get("build", "long-sentence-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/long-sentence-probe.txt");
        System.out.println("  第一 " + rank1 + " 前10 " + rank10 + " 首屏 " + rankScreen
                + " 不在 " + absent + " / " + CASES.length);
    }

    private static int countDecoded(List<ImeEngine.Candidate> list) {
        int n = 0;
        for (ImeEngine.Candidate c : list) {
            if (c.decoded) {
                n++;
            }
        }
        return n;
    }
}
