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

/** 库外专业词：解码器解出来了吗？组合路径给了吗？最后被哪道准入挡掉。 */
public class BlockedWordProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[][] CASES = {
            {"机班", "jiban"},
            {"附挂", "fugua"},
            {"重联", "chonglian"},
            {"联挂", "liangua"},
            {"径路", "jinglu"},
            {"报单", "baodan"},
            {"编组", "bianzu"},
            {"摘挂", "zhaigua"},
            {"值乘", "zhicheng"},
            {"车号", "chehao"},
    };

    @Test
    public void 解码与组合有没有给出() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("库外专业词：解码器解出没有 / 最终候选第几位\n");
        report.append("=========================================\n\n");

        for (String[] item : CASES) {
            String word = item[0];
            String input = item[1];
            List<SentenceDecoder.Candidate> raw = engine.decoder().decode(input, null, 3000);
            String seen = null;
            int at = -1;
            int completeCount = 0;
            for (int i = 0; i < raw.size(); i++) {
                SentenceDecoder.Candidate c = raw.get(i);
                if (!c.complete) {
                    continue;
                }
                completeCount++;
                if (c.text.equals(word)) {
                    seen = c.text;
                    at = completeCount;
                }
            }
            List<ImeEngine.Candidate> finalList = engine.candidates(input, 300);
            int rank = -1;
            boolean decodedFlag = false;
            boolean composedFlag = false;
            for (int i = 0; i < finalList.size(); i++) {
                ImeEngine.Candidate c = finalList.get(i);
                if (c.word.equals(word)) {
                    rank = i;
                    decodedFlag = c.decoded;
                    composedFlag = c.composed;
                    break;
                }
            }
            report.append(String.format(Locale.US, "%-6s %s%n", word, input));
            report.append(String.format(Locale.US,
                    "  解码器完整解 %d 条，原词%s；最终候选第 %s 位%s%n",
                    completeCount,
                    seen == null ? "没解出来" : "解出来了（第 " + at + " 条完整解）",
                    rank < 0 ? "不在" : String.valueOf(rank + 1),
                    rank < 0 ? "" : (decodedFlag ? "（解码）" : composedFlag ? "（组合）" : "（词库）")));
            if (rank < 0) {
                // 解码器给出了却被挡？把它在原始解里的分数和首屏候选对比
                if (seen != null) {
                    report.append("  → 解出来了但被准入挡掉\n");
                }
            }
        }

        Path out = Paths.get("build", "blocked-word-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/blocked-word-probe.txt");
    }
}
