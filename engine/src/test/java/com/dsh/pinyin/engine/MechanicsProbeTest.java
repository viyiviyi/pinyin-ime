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

/** 不在词库的词，候选到底是怎么来的：拼音集合有多大、模型怎么选、解出什么。 */
public class MechanicsProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    @Test
    public void 候选是怎么来的() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        StringBuilder report = new StringBuilder();

        report.append("一、每个拼音位置上可选的字，全部来自词库的单字条目\n");
        report.append("==================================================\n");
        for (String syllable : new String[]{"ji", "ban", "fu", "gua", "zhong", "guo"}) {
            List<PinyinDict.Entry> chars = dict.charactersFor(syllable);
            StringBuilder sample = new StringBuilder();
            for (int i = 0; i < Math.min(12, chars.size()); i++) {
                if (i > 0) {
                    sample.append(' ');
                }
                sample.append(chars.get(i).word);
            }
            report.append(String.format(Locale.US, "  %-8s 可选 %4d 个字：%s ...%n",
                    syllable, chars.size(), sample));
        }

        report.append('\n');
        report.append("二、jiban 这个词库里有没有\n");
        report.append("==================================================\n");
        report.append("  dict.exact(\"ji'ban\") 命中：");
        List<PinyinDict.Entry> exact = dict.exact("ji'ban");
        if (exact.isEmpty()) {
            report.append("0 条（词库里没有这个词）\n");
        } else {
            for (int i = 0; i < Math.min(5, exact.size()); i++) {
                report.append(exact.get(i).word).append(' ');
            }
            report.append('\n');
        }

        report.append('\n');
        report.append("三、解码器对 jiban 给出什么（limit 60）\n");
        report.append("==================================================\n");
        List<SentenceDecoder.Candidate> raw = engine.decoder().decode("jiban", null, 60);
        int completeCount = 0;
        for (SentenceDecoder.Candidate c : raw) {
            if (!c.complete) {
                continue;
            }
            completeCount++;
            if (completeCount <= 30) {
                report.append(String.format(Locale.US, "  第 %2d  %-10s 分数 %7.2f  模型均分 %6.2f%n",
                        completeCount, c.text, c.score, c.modelAverage));
            }
        }
        report.append(String.format(Locale.US, "  完整解共 %d 条%n", completeCount));

        report.append('\n');
        report.append("四、最终候选（limit 60）\n");
        report.append("==================================================\n");
        List<ImeEngine.Candidate> finalList = engine.candidates("jiban", 60);
        for (int i = 0; i < finalList.size(); i++) {
            ImeEngine.Candidate c = finalList.get(i);
            report.append(String.format(Locale.US, "  %2d  %-10s %s%s%s%s%n",
                    i + 1, c.word,
                    c.composed ? "组合 " : "",
                    c.decoded ? "解码 " : "",
                    c.fuzzy ? "容错 " : "",
                    c.complete ? "完整" : "半截"));
        }

        Path out = Paths.get("build", "mechanics-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/mechanics-probe.txt");
    }
}
