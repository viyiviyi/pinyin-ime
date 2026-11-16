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
 * 模型一上，次序怎么会翻：同一串拼音，无模型版与完整版的头几名对比。
 *
 * <p>用户报的是"一句话里明明有语义正确的候选，模型结果一出反而把接不上的排到
 * 前面"。这份报告把两种情况并排打出来，看翻的是哪几条、翻得有没有道理。
 * 同时验证已上屏上文到底有没有进模型。
 */
public class ModelReorderProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";

    /** {上文, 拼音, 期望（写下来方便对照）}。 */
    private static final String[][] CASES = {
            {"", "nihao", "你好"},
            {"今天天气", "bucuo", "不错"},
            {"他说话很", "youqu", "有趣"},
            {"我打开电脑准备", "gongzuo", "工作"},
            {"请你把文件", "fageiwo", "发给我"},
            {"这件事我觉得很", "mafan", "麻烦"},
            {"明天早上我们", "yiqiqu", "一起去"},
            {"这个方案还", "keyi", "可以"},
            {"他说的话很", "you", "有"},
            {"我想问一下", "shijian", "时间"},
    };

    @Test
    public void 模型把次序改成什么样() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(PY_MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL);
             FileInputStream pyIn = new FileInputStream(PY_MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
            engine.attachPinyinModel(PinyinModel.load(pyIn));
        }

        StringBuilder report = new StringBuilder();
        report.append("无模型 vs 完整模型的头 6 名\n");
        report.append("=========================\n\n");

        for (String[] item : CASES) {
            String context = item[0];
            String pinyin = item[1];
            String expect = item[2];
            engine.setPrecedingText(context);

            List<ImeEngine.Candidate> fast = engine.candidatesFast(pinyin, 40);
            List<ImeEngine.Candidate> full = engine.candidates(pinyin, 40);

            report.append(String.format(Locale.US, "上文「%s」+ %s   期望「%s」%n",
                    context.isEmpty() ? "（空）" : context, pinyin, expect));
            report.append("  无模型: ");
            report.append(head(fast));
            report.append("  完整  : ");
            report.append(head(full));
            report.append(String.format(Locale.US, "  期望词位置：无模型 第 %d，完整 第 %d%n%n",
                    rank(fast, expect), rank(full, expect)));
        }

        // 同一串拼音、不同上文，看结果会不会变 —— 变说明上文真的进了模型
        report.append("同一串拼音在不同上文下的结果（验证上文是否参与）：\n");
        for (String context : new String[]{"", "他说话很", "这道菜很"}) {
            engine.setPrecedingText(context);
            List<ImeEngine.Candidate> list = engine.candidates("youqu", 10);
            report.append(String.format(Locale.US, "  上文「%s」→ %s%n",
                    context.isEmpty() ? "（空）" : context, head(list)));
        }

        Path out = Paths.get("build", "model-reorder-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/model-reorder-probe.txt");
    }

    private static String head(List<ImeEngine.Candidate> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(6, list.size()); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            ImeEngine.Candidate c = list.get(i);
            sb.append(c.word);
            if (c.decoded) {
                sb.append('*');
            }
        }
        return sb.toString();
    }

    private static int rank(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i + 1;
            }
        }
        return -1;
    }
}
