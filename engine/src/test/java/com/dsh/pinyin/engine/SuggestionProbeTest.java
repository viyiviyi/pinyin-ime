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

/** 上屏之后的联想候选长什么样：模型权重开与关各看一遍。 */
public class SuggestionProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 常见上文，以及人觉得最该联想的几个词。 */
    private static final String[][] CASES = {
            {"今天", "天气", "晚上", "早上", "下午"},
            {"明天", "早上", "上午", "下午", "天气"},
            {"我们", "一起", "公司", "明天", "已经"},
            {"公司", "同事", "领导", "老板", "项目"},
            {"现在", "时间", "开始", "几点", "下班"},
            {"这个", "问题", "方案", "东西", "事情"},
            {"谢谢", "你", "大家", "支持", "各位"},
            {"手机", "号码", "号", "电池", "屏幕"},
            {"吃饭", "了吗", "时间", "去吧", "没有"},
            {"孩子", "上学", "学校", "教育", "学习"},
    };

    @Test
    public void 联想候选实测() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());

        StringBuilder report = new StringBuilder();
        report.append("联想候选实测（上屏一个词之后给出什么）\n");
        report.append("====================================\n\n");

        int hitAny = 0;
        int total = 0;
        for (String[] item : CASES) {
            String previous = item[0];
            String[] expected = new String[item.length - 1];
            System.arraycopy(item, 1, expected, 0, expected.length);

            ImeEngine engine = newEngine();
            engine.commit("", previous);
            List<ImeEngine.Suggestion> list = engine.suggestions(10);

            StringBuilder shown = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    shown.append(' ');
                }
                shown.append(list.get(i).word);
            }
            String hit = "";
            for (String want : expected) {
                for (ImeEngine.Suggestion s : list) {
                    if (s.word.equals(want)) {
                        hit = hit.isEmpty() ? want : hit + "、" + want;
                        break;
                    }
                }
            }
            total += expected.length;
            int found = hit.isEmpty() ? 0 : hit.split("、").length;
            hitAny += found;
            report.append(String.format(Locale.US, "%s → %s%n", previous, shown));
            report.append(String.format(Locale.US, "    期望中命中：%s%n",
                    hit.isEmpty() ? "（一个都没有）" : hit));
        }
        report.append(String.format(Locale.US, "%n期望词命中 %d / %d%n", hitAny, total));

        Path out = Paths.get("build", "suggestion-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/suggestion-probe.txt");
        System.out.println("  命中 " + hitAny + "/" + total);
    }

    private static ImeEngine newEngine() throws Exception {
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            return ImeEngine.create(dictIn, modelIn, false);
        }
    }
}
