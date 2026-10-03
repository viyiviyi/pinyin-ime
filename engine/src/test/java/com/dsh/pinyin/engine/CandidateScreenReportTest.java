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
import java.util.List;
import java.util.Locale;

/**
 * 候选条第一屏的实测：某个拼音串算完之后，候选栏上真正摆出来的是什么。
 *
 * 用户报的是"排在前面的很多时候都是字的组合，而不是词库里的词"。前一份报告
 * （{@link WordOrderReportTest}）量的是"真词排第几"，那里第一名命中率很高 ——
 * 说明问题不在真词被压住，而在**真词之外那些位置**：一屏只摆得下七八个，
 * 剩下的是不是全被"拼出来的东西"和"半截候选"填满了。
 *
 * 所以这里直接把前 12 个候选连同它们的来路打印出来，给人工看。
 *
 * 同样不做命中率断言（那是排序质量的函数），只钉"每个输入都得有候选"。
 */
public class CandidateScreenReportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 候选栏一屏大概能摆这么多 —— 报告按这个宽度展示。 */
    private static final int SCREEN = 12;

    /** 逐个看的输入串，覆盖日常高频词和逐字输入两种用法。 */
    private static final String[] INPUTS = {
            // 日常词（打完了就是词）
            "nihao", "yijing", "zhongguo", "mingtian", "wanshang", "chifan",
            "keyi", "shenme", "zenme", "duoshao", "pengyou", "gongzuo",
            "shijian", "dianhua", "weixin", "shouji", "xiexie", "duibuqi",
            "meiguanxi", "jintian", "xianzai", "yinwei", "suoyi", "keshi",
            "ranhou", "haiyou", "yiding", "keneng", "yinggai", "xuyao",
            "xihuan", "zhidao", "juede", "wenti", "fangfa", "jingji",
            // 三个字及以上
            "duomaomao", "meishenme", "zenmeyang", "weishenme", "shenmeshihou",
            "duibuqini", "woxihuanni", "nizaiganma", "chifanlema", "shangbanle",
            // 逐字拼短语（词库里没有，本来就该靠组合/解码）
            "womendejiaxiang", "mingtianwoyaoqugongsi", "zhegegongjuhenhaoyong",
            // 打错了的输入：容错的「空格」「银行」必须还在第一屏
            "konge", "yinhan",
            // 首字母串
            "nh", "wsm", "wysdshzge", "yyds",
    };

    @Test
    public void 候选条第一屏报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("候选条第一屏报告\n");
        report.append("================\n\n");
        report.append("每个输入算完之后，候选栏上真正摆出来的前 ").append(SCREEN).append(" 个。\n");
        report.append("标记：★=词库真词（整词精确命中）  ◆=字格解码  ○=按词接龙拼出来的  ");
        report.append("半=拼音没打完  猜=靠容错匹配\n\n");

        int totalComposed = 0;
        int totalShown = 0;
        // 第一屏里各类候选各占多少。这个比"全部候选里拼出来的占几成"更贴近
        // 用户看到的东西 —— 候选栏一屏只摆得下十来个，其余的要翻页。
        java.util.Map<String, Integer> screenCounts = new java.util.LinkedHashMap<>();
        for (String input : INPUTS) {
            List<ImeEngine.Candidate> list = engine.candidates(input, 60);
            report.append(String.format(Locale.US, "%-24s（候选 %d）%n", input, list.size()));
            assertTrue("输入 " + input + " 一个候选都没有", !list.isEmpty());
            StringBuilder line = new StringBuilder("   ");
            for (int i = 0; i < list.size() && i < SCREEN; i++) {
                ImeEngine.Candidate c = list.get(i);
                String mark = markOf(c);
                line.append(String.format(Locale.US, "%2d.%s%s  ", i + 1, mark, c.word));
                totalShown++;
                screenCounts.merge(mark, 1, Integer::sum);
                if (c.composed) {
                    totalComposed++;
                }
            }
            report.append(line).append('\n');
            report.append("    其余：");
            for (int i = SCREEN; i < list.size() && i < SCREEN + 10; i++) {
                ImeEngine.Candidate c = list.get(i);
                report.append(markOf(c)).append(c.word).append(' ');
            }
            report.append("\n\n");
        }

        report.append(String.format(Locale.US,
                "前 %d 个位置里，拼出来的候选（组合/解码）占 %d 个（%.1f%%）%n%n",
                totalShown, totalComposed, 100.0 * totalComposed / Math.max(1, totalShown)));
        report.append("第一屏（每个输入前 ").append(SCREEN).append(" 个，共 ")
                .append(totalShown).append(" 个位置）的构成：\n");
        for (java.util.Map.Entry<String, Integer> entry : screenCounts.entrySet()) {
            report.append(String.format(Locale.US, "  %s %-6s %4d  %5.1f%%%n",
                    entry.getKey(), labelOf(entry.getKey()), entry.getValue(),
                    100.0 * entry.getValue() / Math.max(1, totalShown)));
        }

        Path out = Paths.get("build", "candidate-screen-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 候选条第一屏报告见 engine/build/candidate-screen-report.txt");
    }

    /** 标记对应的中文说法，报告末尾的构成表用。 */
    private static String labelOf(String mark) {
        switch (mark) {
            case "★":
                return "词库精确命中";
            case "猜":
                return "容错猜出来的";
            case "◆":
                return "字格解码整句";
            case "○":
                return "按词接龙拼的";
            case "半":
                return "拼音没打完";
            default:
                return "用户教过的";
        }
    }

    private static String markOf(ImeEngine.Candidate c) {        if (c.learnt) {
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
}
