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
 * 简拼（只打首字母）到底能不能出词。
 *
 * <p>手机拇指打字的主流用法是"几个字母"：`bd` 要出「报单」，`jc` 要出
 * 「机车」。这份报告按真实敲法量：词库里有的词，打它的首字母串，第几位出来。
 */
public class InitialsProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final int LIMIT = 200;

    private static final String[][] WORDS = {
            {"报单", "bd"},
            {"机班", "jb"},
            {"机车", "jc"},
            {"附挂", "fg"},
            {"重联", "cl"},
            {"联挂", "lg"},
            {"径路", "jl"},
            {"乘务员", "cwy"},
            {"无人值守", "wrzs"},
            {"编组", "bz"},
            {"摘挂", "zg"},
            {"补全", "bq"},
            {"值乘", "zc"},
            {"电子报单", "dzbd"},
            {"工作类型", "gzlx"},
            {"那曲", "nq"},
            {"格尔木", "gem"},
            {"拉萨", "ls"},
            {"司机", "sj"},
            {"换车", "hc"},
            {"机车", "jc"},
            {"动力", "dl"},
            {"我们", "wm"},
            {"你们", "nm"},
            {"中国", "zg"},
            {"北京", "bj"},
            {"上海", "sh"},
            {"广州", "gz"},
            {"深圳", "sz"},
            {"杭州", "hz"},
            {"成都", "cd"},
            {"武汉", "wh"},
            {"西安", "xa"},
            {"公司", "gs"},
            {"工作", "gz"},
            {"时间", "sj"},
            {"问题", "wt"},
            {"电话", "dh"},
            {"朋友", "py"},
            {"老师", "ls"},
            {"学生", "xs"},
            {"电脑", "dn"},
            {"手机", "sj"},
            {"数据", "sj"},
            {"系统", "xt"},
            {"服务", "fw"},
            {"处理", "cl"},
            {"需要", "xy"},
            {"已经", "yj"},
            {"因为", "yw"},
            {"所以", "sy"},
            {"但是", "ds"},
            {"如果", "rg"},
            {"这个", "zg"},
            {"那个", "ng"},
            {"现在", "xz"},
            {"以后", "yh"},
            {"一起", "yq"},
            {"东西", "dx"},
            {"地方", "df"},
            {"意思", "ys"},
            {"关系", "gx"},
    };

    @Test
    public void 简拼能不能出词() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("简拼（首字母）能不能出词\n");
        report.append("=======================\n\n");
        report.append(String.format(Locale.US, "%-10s %-8s %s%n", "词", "简拼", "第几位"));

        int first = 0, top3 = 0, top12 = 0, inList = 0, absent = 0;
        for (String[] item : WORDS) {
            String word = item[0];
            String initials = item[1];
            List<ImeEngine.Candidate> list = engine.candidates(initials, LIMIT);
            int rank = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(word)) {
                    rank = i;
                    break;
                }
            }
            if (rank < 0) {
                absent++;
            } else {
                inList++;
                if (rank == 0) first++;
                if (rank < 3) top3++;
                if (rank < 12) top12++;
            }
            report.append(String.format(Locale.US, "%-10s %-8s %s%n",
                    word, initials, rank < 0 ? "不在候选" : "第 " + (rank + 1)));
        }
        report.append('\n');
        report.append(String.format(Locale.US,
                "第一 %d  前3 %d  首屏 %d  在候选 %d  不在 %d（共 %d）%n",
                first, top3, top12, inList, absent, WORDS.length));

        Path out = Paths.get("build", "initials-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/initials-probe.txt  第一 " + first
                + " 首屏 " + top12 + " 不在 " + absent + " / " + WORDS.length);
    }
}
