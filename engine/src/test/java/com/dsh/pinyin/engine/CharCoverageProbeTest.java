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
import java.util.Random;

/**
 * 从语料里抽样，逐字测"这个字在候选前 20 里吗"。
 *
 * <p>用户的口径是：「从语料里面随便找一些内容来测试我们的输入的候选字能不能都在
 * 前 20 个」。所以这里按字测：每个字用词库里的常用读音单独打一次（带上它前面
 * 那句话当上文），看它排第几。
 *
 * <p>注意两点偏差，报告里也写了：
 * <ul>
 *   <li>多音字按 {@code charPinyin} 给的那个读音打，语料里可能读别的（「的」读 de
 *       还是 di）—— 这类会被算成"打错拼音"，略微低估；</li>
 *   <li>单字输入本来就比词难：同音字多的时候只能靠上文，这正是要量的东西。</li>
 * </ul>
 *
 * <p>报告落在 engine/build/char-coverage-report.txt。
 */
public class CharCoverageProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int SENTENCES = 200;
    private static final int LIMIT = 20;
    private static final int CONTEXT_CHARS = 8;

    @Test
    public void 候选字前20覆盖率() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        // 真机上候选重排器是挂着的，这里也挂上 —— 否则测的排序不是用户看到的。
        File rerankerFile = new File("../app/src/main/assets/reranker.model");
        if (rerankerFile.exists()) {
            try (FileInputStream in = new FileInputStream(rerankerFile)) {
                engine.attachCandidateReranker(CandidateReranker.load(in));
            }
        }

        List<String> sentences = sampleSentences();
        Assume.assumeTrue("语料里该抽到句子", sentences.size() > 10);

        int total = 0;
        int top1 = 0;
        int top5 = 0;
        int top20 = 0;
        int missing = 0;
        long rankSum = 0;
        List<String> failures = new ArrayList<>();

        for (String sentence : sentences) {
            for (int i = 0; i < sentence.length(); i++) {
                String ch = String.valueOf(sentence.charAt(i));
                String pinyin = engine.dict().charPinyin(ch);
                if (pinyin == null || pinyin.isEmpty()) {
                    continue;
                }
                // 用户的要求：**不带上下文**，每个字单独打。
                engine.setPrecedingText("");
                List<ImeEngine.Candidate> list = engine.candidates(pinyin, LIMIT);
                int rank = -1;
                for (int k = 0; k < list.size(); k++) {
                    if (list.get(k).word.equals(ch)) {
                        rank = k;
                        break;
                    }
                }
                total++;
                if (rank == 0) {
                    top1++;
                }
                if (rank >= 0 && rank < 5) {
                    top5++;
                }
                if (rank >= 0) {
                    top20++;
                    rankSum += rank + 1;
                } else {
                    missing++;
                    if (failures.size() < 60) {
                        failures.add(ch + "(" + pinyin + ") 前20："
                                + words(list));
                    }
                }
            }
        }

        // 整句：把整句拼音一次打进去，看正确的那句在不在前 20。
        int sentenceTop1 = 0;
        int sentenceTop20 = 0;
        int sentenceMissing = 0;
        List<String> sentenceFailures = new ArrayList<>();
        int sentenceRuns = 0;
        for (String sentence : sentences) {
            if (sentenceRuns++ >= 60) {
                break;
            }
            String pinyin = pinyinOf(engine, sentence);
            if (pinyin == null) {
                continue;
            }
            engine.setPrecedingText("");
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, LIMIT);
            int rank = -1;
            for (int k = 0; k < list.size(); k++) {
                if (list.get(k).word.equals(sentence)) {
                    rank = k;
                    break;
                }
            }
            if (rank == 0) {
                sentenceTop1++;
            }
            if (rank >= 0) {
                sentenceTop20++;
            } else {
                sentenceMissing++;
                if (sentenceFailures.size() < 20) {
                    sentenceFailures.add(sentence.length() + " 字：" + sentence
                            + " → 第一是「" + (list.isEmpty() ? "" : list.get(0).word) + "」");
                }
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("候选字前 20 覆盖率（语料随机抽样）\n");
        report.append("================================\n\n");
        report.append(String.format(Locale.US, "句子 %d 句，字 %d 个，每个字**不带上下文**单独打\n\n",
                sentences.size(), total));
        report.append(String.format(Locale.US, "  第 1 名    %6d  %5.1f%%\n", top1, pct(top1, total)));
        report.append(String.format(Locale.US, "  前 5 名    %6d  %5.1f%%\n", top5, pct(top5, total)));
        report.append(String.format(Locale.US, "  前 20 名   %6d  %5.1f%%\n", top20, pct(top20, total)));
        report.append(String.format(Locale.US, "  前 20 之外 %6d  %5.1f%%\n", missing, pct(missing, total)));
        if (top20 > 0) {
            report.append(String.format(Locale.US, "  命中时平均名次 %.2f\n\n",
                    rankSum / (double) top20));
        }
        report.append(String.format(Locale.US,
                "\n整句（整串拼音一次打，前 %d 句）：第 1 名 %d / %.1f%%，前 20 %d / %.1f%%，不在 %d\n\n",
                Math.min(60, sentences.size()), sentenceTop1, pct(sentenceTop1, Math.min(60, sentences.size())),
                sentenceTop20, pct(sentenceTop20, Math.min(60, sentences.size())), sentenceMissing));
        report.append("整句没进前 20 的例子\n");
        for (String line : sentenceFailures) {
            report.append("  ").append(line).append('\n');
        }
        report.append("\n没进前 20 的例子（最多 60 条）\n");
        report.append("--------------------------------\n");
        for (String line : failures) {
            report.append(line).append('\n');
        }
        Path out = Paths.get("build", "char-coverage-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/char-coverage-report.txt");
    }

    private static String pinyinOf(ImeEngine engine, String text) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            String pinyin = engine.dict().charPinyin(String.valueOf(text.charAt(i)));
            if (pinyin == null || pinyin.isEmpty()) {
                return null;
            }
            sb.append(pinyin);
        }
        return sb.toString();
    }

    private static double pct(int part, int total) {
        return total == 0 ? 0 : 100.0 * part / total;
    }

    private static String words(List<ImeEngine.Candidate> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(8, list.size()); i++) {
            sb.append(list.get(i).word).append(' ');
        }
        return sb.toString();
    }

    /** 从语料里按标点切句，过滤出 6~30 个汉字的句子，固定种子抽 200 句。 */
    private List<String> sampleSentences() throws Exception {
        List<String> pool = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                for (String piece : line.split("[，。！？；：、,.!?;:\\s]+")) {
                    if (piece.length() >= 6 && piece.length() <= 18 && isHan(piece)) {
                        pool.add(piece);
                    }
                }
                if (pool.size() > 20000) {
                    break;
                }
            }
        }
        Random random = new Random(20261122L);
        List<String> picked = new ArrayList<>();
        for (int i = 0; i < SENTENCES && !pool.isEmpty(); i++) {
            picked.add(pool.get(random.nextInt(pool.size())));
        }
        return picked;
    }

    private static boolean isHan(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '\u4e00' || c > '\u9fa5') {
                return false;
            }
        }
        return true;
    }
}
