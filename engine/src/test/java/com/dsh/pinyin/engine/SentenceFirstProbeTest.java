package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 一整句拼音打进来时，模型的第一候选是不是"接不上"的那个。
 *
 * <p>用户报的现象是"一句话里面明明有语义正确的候选，模型一出反而把接不上的排到
 * 前面"。逐词测过（ModelNetEffectProbeTest）没出现这种情况，这里换成**整句**
 * 输入，看第一候选到底是什么、和上文接不接得上。
 */
public class SentenceFirstProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed-dialogue.txt";
    private static final int SAMPLES = 150;

    @Test
    public void 整句输入的第一候选() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(PY_MODEL).exists());
        Assume.assumeTrue(new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL);
             FileInputStream pyIn = new FileInputStream(PY_MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
            engine.attachPinyinModel(PinyinModel.load(pyIn));
        }
        PinyinDict dict = engine.dict();

        StringBuilder report = new StringBuilder();
        report.append("整句输入时第一候选是什么\n");
        report.append("========================\n\n");

        int total = 0;
        int fastSentenceFirst = 0, fullSentenceFirst = 0;
        int fastSentenceTop3 = 0, fullSentenceTop3 = 0;
        List<String> worse = new ArrayList<>();
        List<String> samples = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && total < SAMPLES) {
                int tab = line.lastIndexOf('\t');
                if (tab < 0) {
                    continue;
                }
                String sentence = line.substring(tab + 1).trim();
                if (sentence.length() < 6 || sentence.length() > 16 || !isAllHanzi(sentence)) {
                    continue;
                }
                String pinyin = pinyinOf(dict, sentence);
                if (pinyin == null) {
                    continue;
                }
                // 剥掉音节分隔符：用户不会打撇号
                String typed = pinyin.replace("'", "");
                // 上文取空：这一段专门看"整句内部"的排序
                engine.setPrecedingText("");
                List<ImeEngine.Candidate> fast = engine.candidatesFast(typed, 40);
                List<ImeEngine.Candidate> full = engine.candidates(typed, 40);
                int fr = rank(fast, sentence);
                int fu = rank(full, sentence);
                if (fr < 0 && fu < 0) {
                    if (samples.size() < 15) {
                        samples.add(String.format(Locale.US,
                                "  %s（都不在候选）%n    无模型: %s%n    完整  : %s",
                                sentence, head(fast), head(full)));
                    }
                    continue;
                }
                total++;
                if (fr == 1) fastSentenceFirst++;
                if (fu == 1) fullSentenceFirst++;
                if (fr > 0 && fr <= 3) fastSentenceTop3++;
                if (fu > 0 && fu <= 3) fullSentenceTop3++;
                if (fr == 1 && fu != 1) {
                    worse.add(String.format(Locale.US,
                            "  「%s」%n    无模型第1，完整第%d%n    无模型: %s%n    完整  : %s",
                            sentence, fu < 0 ? -1 : fu, head(fast), head(full)));
                }
                if (samples.size() < 10) {
                    samples.add(String.format(Locale.US,
                            "  「%s」原句第 %d 位%n    无模型: %s%n    完整  : %s",
                            sentence, fu, head(fast), head(full)));
                }
            }
        }

        report.append(String.format(Locale.US, "样本 %d 条（原句至少进了一边的候选）%n", total));
        report.append(String.format(Locale.US,
                "  原句在无模型版：第一 %d（%.0f%%）  前3 %d（%.0f%%）%n",
                fastSentenceFirst, pct(fastSentenceFirst, total),
                fastSentenceTop3, pct(fastSentenceTop3, total)));
        report.append(String.format(Locale.US,
                "  原句在完整版  ：第一 %d（%.0f%%）  前3 %d（%.0f%%）%n",
                fullSentenceFirst, pct(fullSentenceFirst, total),
                fullSentenceTop3, pct(fullSentenceTop3, total)));
        report.append('\n');
        report.append("原句本来第一、上了模型被挤下来的：").append(worse.size()).append(" 条\n");
        for (String s : worse) {
            report.append(s).append('\n');
        }
        report.append("\n抽样：\n");
        for (String s : samples) {
            report.append(s).append('\n');
        }

        Path out = Paths.get("build", "sentence-first-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/sentence-first-probe.txt");
        System.out.println("  无模型第一 " + fastSentenceFirst + " 完整第一 " + fullSentenceFirst
                + " 被挤下来 " + worse.size() + " / " + total);
    }

    private static double pct(int n, int total) {
        return total == 0 ? 0 : 100.0 * n / total;
    }

    private static boolean isAllHanzi(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '\u4e00' || c > '\u9fa5') {
                return false;
            }
        }
        return true;
    }

    private static String pinyinOf(PinyinDict dict, String word) {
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

    private static int rank(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i + 1;
            }
        }
        return -1;
    }

    private static String head(List<ImeEngine.Candidate> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(5, list.size()); i++) {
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
}
