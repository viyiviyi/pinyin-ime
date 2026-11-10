package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * 联想质量，用现有语料量：给定语料里相邻的两个词，看后一个在不在联想前 10。
 *
 * <p>旧的评估用 bounded-memory-lm 的 law.txt，那个语料已经不在了。这里改用
 * 现在训练模型用的 corpus-mixed.txt，同一套口径。
 */
public class SuggestionCorpusProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed.txt";

    private static final int DEPTH = 10;
    /** 每段最多评估多少个词对；语料太大，全部跑完要几分钟。 */
    private static final int MAX_SAMPLES = 2000;
    private static final int MAX_LINES = 80000;

    @Test
    public void 联想在语料上的前10命中() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        Set<String> known = new HashSet<>();
        for (PinyinDict.Entry entry : engine.dict().entries()) {
            known.add(entry.word);
        }
        List<String> words = readWords(known);
        List<String[]> pairs = buildPairs(words, engine.vocabulary());

        int total = 0;
        int top1 = 0, top3 = 0, top5 = 0, top10 = 0, missed = 0;
        double rankSum = 0;
        List<String> misses = new ArrayList<>();

        for (String[] pair : pairs) {
            if (total >= MAX_SAMPLES) {
                break;
            }
            engine.setPreviousWord(pair[0]);
            List<ImeEngine.Suggestion> list = engine.suggestions(DEPTH);
            int rank = rankOf(list, pair[1]);
            total++;
            if (rank < 0) {
                missed++;
                if (misses.size() < 40) {
                    misses.add(pair[0] + " → " + pair[1]);
                }
                continue;
            }
            rankSum += rank;
            if (rank == 0) top1++;
            if (rank < 3) top3++;
            if (rank < 5) top5++;
            if (rank < 10) top10++;
        }

        StringBuilder report = new StringBuilder();
        report.append("联想质量（语料相邻词对）\n");
        report.append("========================\n\n");
        report.append("语料：").append(CORPUS).append('\n');
        report.append("样本：").append(total).append(" 对，看前 ").append(DEPTH).append(" 位\n\n");
        report.append(String.format(Locale.US,
                "前 1 %5.1f%%   前 3 %5.1f%%   前 5 %5.1f%%   前 10 %5.1f%%   连前 10 都没进 %5.1f%%%n",
                pct(top1, total), pct(top3, total), pct(top5, total), pct(top10, total),
                pct(missed, total)));
        report.append(String.format(Locale.US, "平均排名 %.2f（只算进了前 %d 位的）%n%n",
                top10 == 0 ? 0 : rankSum / Math.max(1, total - missed), DEPTH));
        report.append("没进前 10 的例子：\n");
        for (String miss : misses) {
            report.append("  ").append(miss).append('\n');
        }

        Path out = Paths.get("build", "suggestion-corpus-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/suggestion-corpus-probe.txt");
        System.out.println(String.format(Locale.US, "  前 1 %.1f%%  前 10 %.1f%%",
                pct(top1, total), pct(top10, total)));
    }

    private static double pct(int hit, int total) {
        return total == 0 ? 0 : 100.0 * hit / total;
    }

    private static int rankOf(List<ImeEngine.Suggestion> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    private static List<String[]> buildPairs(List<String> words, Vocabulary vocab) {
        List<String[]> pairs = new ArrayList<>();
        for (int i = 1; i < words.size(); i++) {
            String previous = words.get(i - 1);
            String target = words.get(i);
            if (!vocab.covers(previous) || previous.equals(target)) {
                continue;
            }
            pairs.add(new String[]{previous, target});
        }
        Collections.shuffle(pairs, new Random(20260303L));
        return pairs;
    }

    private static List<String> readWords(Set<String> known) throws IOException {
        List<String> words = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            int lines = 0;
            while ((line = reader.readLine()) != null && lines++ < MAX_LINES) {
                int tab = line.lastIndexOf('\t');
                if (tab < 0) {
                    continue;
                }
                String sentence = line.substring(tab + 1);
                StringBuilder run = new StringBuilder();
                for (int i = 0; i < sentence.length(); i++) {
                    char c = sentence.charAt(i);
                    if (c >= '\u4e00' && c <= '\u9fff') {
                        run.append(c);
                    } else {
                        if (run.length() >= 2) {
                            words.addAll(segment(run.toString(), known));
                        }
                        run.setLength(0);
                    }
                }
                if (run.length() >= 2) {
                    words.addAll(segment(run.toString(), known));
                }
            }
        }
        return words;
    }

    private static List<String> segment(String run, Set<String> vocabulary) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < run.length()) {
            String hit = null;
            for (int size = Math.min(4, run.length() - i); size >= 2; size--) {
                String piece = run.substring(i, i + size);
                if (vocabulary.contains(piece)) {
                    hit = piece;
                    break;
                }
            }
            if (hit == null) {
                hit = run.substring(i, i + 1);
            }
            out.add(hit);
            i += hit.length();
        }
        return out;
    }
}
