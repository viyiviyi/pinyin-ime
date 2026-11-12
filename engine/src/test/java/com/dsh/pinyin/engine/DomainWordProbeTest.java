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

/** 领域词注入之后，简拼能不能出词；以及模型还能不能加载。 */
public class DomainWordProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String DOMAIN = "../app/src/main/assets/domain-words.txt";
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
            {"动力", "dl"},
    };

    @Test
    public void 领域词的简拼命中() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(DOMAIN).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        try (Reader in = new InputStreamReader(
                new FileInputStream(DOMAIN), StandardCharsets.UTF_8)) {
            engine.importDomainWords(in);
        }

        StringBuilder report = new StringBuilder();
        report.append("领域词注入后的简拼命中（注入 ")
                .append(engine.domainWordCount()).append(" 条）\n");
        report.append("=========================================\n\n");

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

        // 全拼也要能出，而且不该被词库里的同音词压住
        report.append('\n');
        report.append("全拼命中的名次\n");
        for (String[] item : WORDS) {
            String word = item[0];
            String pinyin = pinyinKeyOf(engine.dict(), word);
            if (pinyin == null) {
                continue;
            }
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, LIMIT);
            int rank = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(word)) {
                    rank = i;
                    break;
                }
            }
            report.append(String.format(Locale.US, "  %-10s %-20s %s%n",
                    word, pinyin.replace("'", ""),
                    rank < 0 ? "不在候选" : "第 " + (rank + 1)));
        }

        Path out = Paths.get("build", "domain-word-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/domain-word-probe.txt  第一 " + first
                + " 首屏 " + top12 + " 不在 " + absent + " / " + WORDS.length);
    }

    private static String pinyinKeyOf(PinyinDict dict, String word) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String pinyin = dict.charPinyin(String.valueOf(word.charAt(i)));
            if (pinyin == null) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('\'');
            }
            sb.append(pinyin);
        }
        return sb.toString();
    }
}
