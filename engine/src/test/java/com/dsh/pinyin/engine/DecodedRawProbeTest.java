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

/** 解码器原始输出 vs 最终候选：弄清长句是解不出来，还是被准入规则挡了。 */
public class DecodedRawProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[][] CASES = {
            {"明天我要去公司", "mingtianwoyaoqugongsi"},
            {"这个方案我觉得不行", "zhegefanganwojuedebuxing"},
            {"你咋这么能扯", "nizazhemenengche"},
            {"别整这些没用的", "biezhengzhexieweiyongde"},
            {"你搁这儿干啥呢", "nigezheerganshane"},
            {"这波操作我服了", "zhebocaozuowofule"},
            {"给我整不会了", "geiwobuzhenghuile"},
            {"咱就是说", "zanjiushishuo"},
            {"有被冒犯到", "youbeimaofandao"},
    };

    @Test
    public void 解码器原始输出() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("解码器原始完整解（limit 3000）vs 最终候选\n");
        report.append("=====================================\n\n");

        for (String[] item : CASES) {
            String sentence = item[0];
            String pinyin = item[1];
            List<SentenceDecoder.Candidate> raw = engine.decoder().decode(pinyin, null, 3000);
            int complete = 0;
            String firstComplete = null;
            int sentenceRank = -1;
            for (int i = 0; i < raw.size(); i++) {
                SentenceDecoder.Candidate c = raw.get(i);
                if (!c.complete) {
                    continue;
                }
                if (firstComplete == null) {
                    firstComplete = c.text + String.format(Locale.US, "(%.1f)", c.score);
                }
                if (c.text.equals(sentence)) {
                    sentenceRank = complete;
                }
                complete++;
            }
            List<ImeEngine.Candidate> finalList = engine.candidates(pinyin, 300);
            int finalRank = -1;
            for (int i = 0; i < finalList.size(); i++) {
                if (finalList.get(i).word.equals(sentence)) {
                    finalRank = i;
                    break;
                }
            }
            report.append(String.format(Locale.US, "%s  %s%n", sentence, pinyin));
            report.append(String.format(Locale.US,
                    "  解码器：完整解 %d 条，首要完整解=%s，原句在其内第 %d 位%n",
                    complete, firstComplete, sentenceRank < 0 ? -1 : sentenceRank + 1));
            report.append(String.format(Locale.US,
                    "  最终候选：原句第 %d 位%n%n", finalRank < 0 ? -1 : finalRank + 1));
        }

        Path out = Paths.get("build", "decoded-raw-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/decoded-raw-probe.txt");
    }
}
