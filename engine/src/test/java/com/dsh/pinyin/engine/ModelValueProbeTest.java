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
 * 模型到底有没有用：打错一个字母时，模型让正确候选往前挪了多少。
 *
 * <p>用户的判断是「模型废物，打错的时候也没出对的候选」。这份报告把同一种输入
 * 在**关掉模型**（权重 0）和**打开模型**（当前权重）两种设置下各跑一遍，
 * 逐条比较正确候选的排名。差别是模型唯一能证明自己有用的地方。
 *
 * <p>三种错误形态，都是真实手误：
 * <ul>
 *   <li>少打一个字母（`zhongguo` → `zhonggo`）</li>
 *   <li>多打一个字母（`zhongguo` → `zhonngguo`）</li>
 *   <li>敲到旁边那个键（`zhongguo` → `zhsngguo`，o 敲成 s 不相邻，这里只用相邻键）</li>
 * </ul>
 */
public class ModelValueProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final int LIMIT = 100;

    /** 常见词与短句，按用户真实敲法给全拼（不带撇号）。 */
    private static final String[][] SAMPLES = {
            {"中国", "zhongguo"},
            {"今天", "jintian"},
            {"明天", "mingtian"},
            {"我们", "women"},
            {"你们", "nimen"},
            {"什么", "shenme"},
            {"怎么", "zenme"},
            {"可以", "keyi"},
            {"没有", "meiyou"},
            {"知道", "zhidao"},
            {"时间", "shijian"},
            {"问题", "wenti"},
            {"工作", "gongzuo"},
            {"公司", "gongsi"},
            {"电话", "dianhua"},
            {"朋友", "pengyou"},
            {"老师", "laoshi"},
            {"学生", "xuesheng"},
            {"电脑", "diannao"},
            {"手机", "shouji"},
            {"报告", "baogao"},
            {"数据", "shuju"},
            {"系统", "xitong"},
            {"服务", "fuwu"},
            {"处理", "chuli"},
            {"需要", "xuyao"},
            {"已经", "yijing"},
            {"因为", "yinwei"},
            {"所以", "suoyi"},
            {"但是", "danshi"},
            {"如果", "ruguo"},
            {"这个", "zhege"},
            {"那个", "nage"},
            {"现在", "xianzai"},
            {"以后", "yihou"},
            {"一起", "yiqi"},
            {"东西", "dongxi"},
            {"地方", "difang"},
            {"意思", "yisi"},
            {"关系", "guanxi"},
    };

    /** 相邻键，用来模拟"敲到旁边那个键"。 */
    private static final String[] NEIGHBORS = {
            "qwertyuiop", "asdfghjkl", "zxcvbnm"
    };

    @Test
    public void 模型对打错的贡献() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("模型对打错的贡献：关掉模型 vs 打开模型\n");
        report.append("=====================================\n\n");

        // [错误类型][0=关模型,1=开模型][0=第一, 1=前3, 2=前10, 3=有候选, 4=没有]
        int[][] stats = new int[3][2 * 5];
        String[] kindName = {"少打一个字母", "多打一个字母", "敲错相邻键"};
        List<String> details = new ArrayList<>();
        int total = 0;

        for (String[] sample : SAMPLES) {
            String word = sample[0];
            String pinyin = sample[1];
            for (int kind = 0; kind < 3; kind++) {
                String broken = breakIt(pinyin, kind);
                if (broken.equals(pinyin)) {
                    continue;
                }
                total++;
                for (int mode = 0; mode < 2; mode++) {
                    engine.setModelWeight(mode == 0 ? 0f : ImeEngine.DEFAULT_MODEL_WEIGHT);
                    List<ImeEngine.Candidate> list = engine.candidates(broken, LIMIT);
                    int rank = -1;
                    for (int i = 0; i < list.size(); i++) {
                        if (list.get(i).word.equals(word)) {
                            rank = i;
                            break;
                        }
                    }
                    int base = mode * 5;
                    // 分母必须单独数：在候选/第一这些桶是互相重叠的，
                    // 加起来不是条目数（第一版就是这么错的，百分比全被稀释成 20%）。
                    stats[kind][base + 4]++;   // 先当分母用
                    if (rank >= 0) {
                        stats[kind][base + 3]++;
                        if (rank == 0) stats[kind][base]++;
                        if (rank < 3) stats[kind][base + 1]++;
                        if (rank < 10) stats[kind][base + 2]++;
                    }
                    if (mode == 1) {
                        details.add(String.format(Locale.US, "  %-8s %-14s %-10s %s",
                                word, pinyin, broken,
                                rank < 0 ? "不在候选" : "第 " + (rank + 1) + " 位"));
                    }
                }
            }
        }
        engine.setModelWeight(ImeEngine.DEFAULT_MODEL_WEIGHT);

        for (int kind = 0; kind < 3; kind++) {
            report.append(kindName[kind]).append('\n');
            for (int mode = 0; mode < 2; mode++) {
                int base = mode * 5;
                int n = stats[kind][base + 4];
                int absent = n - stats[kind][base + 3];
                if (n == 0) {
                    continue;
                }
                report.append(String.format(Locale.US,
                        "  %s  第一 %3.0f%%  前3 %3.0f%%  前10 %3.0f%%  在候选 %3.0f%%  不在 %3.0f%%  (n=%d)%n",
                        mode == 0 ? "关模型" : "开模型",
                        100.0 * stats[kind][base] / n,
                        100.0 * stats[kind][base + 1] / n,
                        100.0 * stats[kind][base + 2] / n,
                        100.0 * stats[kind][base + 3] / n,
                        100.0 * absent / n, n));
            }
            report.append('\n');
        }

        report.append("每条明细（开模型时）：\n");
        for (String line : details) {
            report.append(line).append('\n');
        }

        Path out = Paths.get("build", "model-value-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/model-value-probe.txt  样本 " + total);
    }

    /** 制造一处手误。 */
    private static String breakIt(String pinyin, int kind) {
        if (pinyin.length() < 3) {
            return pinyin;
        }
        int mid = pinyin.length() / 2;
        switch (kind) {
            case 0: // 少打一个字母
                return pinyin.substring(0, mid) + pinyin.substring(mid + 1);
            case 1: // 多打一个字母
                return pinyin.substring(0, mid) + pinyin.charAt(mid - 1) + pinyin.substring(mid);
            default: {
                char wrong = neighborOf(pinyin.charAt(mid));
                if (wrong == 0) {
                    return pinyin;
                }
                return pinyin.substring(0, mid) + wrong + pinyin.substring(mid + 1);
            }
        }
    }

    /** 这个字母在键盘上右边那个键（没有就返回 0）。 */
    private static char neighborOf(char ch) {
        for (String row : NEIGHBORS) {
            int at = row.indexOf(ch);
            if (at >= 0 && at + 1 < row.length()) {
                return row.charAt(at + 1);
            }
        }
        return 0;
    }
}
