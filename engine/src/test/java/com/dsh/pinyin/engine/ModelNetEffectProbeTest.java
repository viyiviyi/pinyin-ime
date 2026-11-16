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
 * 模型到底是在帮忙还是在帮倒忙：拿语料里真实的「上文 → 下一个词」来量。
 *
 * <p>对每一对相邻词：上文取句子开头到前一个词结束，输入取后一个词的全拼，
 * 比较**无模型**和**完整模型**下正确词的名次。重点看两类：
 * <ul>
 *   <li>正确词在无模型时排第一、上了模型反而被挤下去 —— 用户报的就是这个；</li>
 *   <li>反过来，无模型时没排第一、上了模型排上来 —— 这是模型的功劳。</li>
 * </ul>
 */
public class ModelNetEffectProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed-dialogue.txt";
    private static final int SAMPLES = 400;

    @Test
    public void 模型是帮忙还是帮倒忙() throws Exception {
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
        report.append("模型是帮忙还是帮倒忙（语料相邻词，上文真实）\n");
        report.append("====================================\n\n");

        int total = 0;
        int fastFirst = 0, fullFirst = 0;
        int fastTop3 = 0, fullTop3 = 0;
        int pushedDown = 0;      // 无模型第一，上模型掉出前三
        int liftedUp = 0;        // 无模型不在前三，上模型进前三
        List<String> pushed = new ArrayList<>();
        List<String> lifted = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && total < SAMPLES) {
                int tab = line.lastIndexOf('\t');
                if (tab < 0) {
                    continue;
                }
                String sentence = line.substring(tab + 1).trim();
                if (sentence.length() < 4 || sentence.length() > 24 || !isAllHanzi(sentence)) {
                    continue;
                }
                List<String> words = segment(dict, sentence);
                if (words.size() < 2) {
                    continue;
                }
                // 取最后两个词：前一个是上文，后一个是目标
                String previous = words.get(words.size() - 2);
                String target = words.get(words.size() - 1);
                if (target.length() < 2 || target.length() > 3) {
                    continue;
                }
                String context = sentence.substring(0, sentence.length() - target.length());
                String pinyin = pinyinOf(dict, target);
                if (pinyin == null) {
                    continue;
                }
                engine.setPrecedingText(context);
                List<ImeEngine.Candidate> fast = engine.candidatesFast(pinyin, 60);
                List<ImeEngine.Candidate> full = engine.candidates(pinyin, 60);
                int fr = rank(fast, target);
                int fu = rank(full, target);
                if (fr < 0 && fu < 0) {
                    continue;
                }
                total++;
                if (fr == 1) fastFirst++;
                if (fu == 1) fullFirst++;
                if (fr > 0 && fr <= 3) fastTop3++;
                if (fu > 0 && fu <= 3) fullTop3++;
                if (fr == 1 && fu > 3) {
                    pushedDown++;
                    if (pushed.size() < 12) {
                        pushed.add(String.format(Locale.US, "  「%s」+ %s 要「%s」：无模型第1，模型第%d（%s）",
                                context, pinyin, target, fu < 0 ? -1 : fu, head(full)));
                    }
                }
                if ((fr < 0 || fr > 3) && fu >= 1 && fu <= 3) {
                    liftedUp++;
                    if (lifted.size() < 12) {
                        lifted.add(String.format(Locale.US, "  「%s」+ %s 要「%s」：无模型第%d，模型第%d",
                                context, pinyin, target, fr < 0 ? -1 : fr, fu));
                    }
                }
            }
        }

        report.append(String.format(Locale.US, "样本 %d 条%n", total));
        report.append(String.format(Locale.US, "  无模型 第一 %d（%.1f%%）  前3 %d（%.1f%%）%n",
                fastFirst, 100.0 * fastFirst / total, fastTop3, 100.0 * fastTop3 / total));
        report.append(String.format(Locale.US, "  完整   第一 %d（%.1f%%）  前3 %d（%.1f%%）%n",
                fullFirst, 100.0 * fullFirst / total, fullTop3, 100.0 * fullTop3 / total));
        report.append(String.format(Locale.US, "%n  被模型挤下去的（无模型第一 → 模型掉出前三）：%d%n", pushedDown));
        for (String s : pushed) {
            report.append(s).append('\n');
        }
        report.append(String.format(Locale.US, "%n  被模型救上来的（无模型前三之外 → 模型进前三）：%d%n", liftedUp));
        for (String s : lifted) {
            report.append(s).append('\n');
        }

        Path out = Paths.get("build", "model-net-effect-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/model-net-effect-probe.txt");
        System.out.println("  无模型第一 " + fastFirst + " 完整第一 " + fullFirst
                + " 挤下去 " + pushedDown + " 救上来 " + liftedUp + " / " + total);
    }

    /** 最长匹配分词，够用就行。 */
    private static List<String> segment(PinyinDict dict, String sentence) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < sentence.length()) {
            int take = 1;
            for (int len = Math.min(4, sentence.length() - i); len >= 2; len--) {
                String piece = sentence.substring(i, i + len);
                String pinyin = pinyinOf(dict, piece);
                if (pinyin != null && !dict.exact(pinyin).isEmpty()) {
                    take = len;
                    break;
                }
            }
            out.add(sentence.substring(i, i + take));
            i += take;
        }
        return out;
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
        for (int i = 0; i < Math.min(4, list.size()); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(list.get(i).word);
        }
        return sb.toString();
    }
}
