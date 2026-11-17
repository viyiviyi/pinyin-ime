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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 重排器的前提：正确词到底在不在前 100 个候选里。
 *
 * <p>打算换的做法是"候选由索引给，模型只做一次重排"。重排只能在前 100 里挑，
 * 所以先要量：正确词进前 100 的比例有多高。这个数就是重排器的天花板 ——
 * 不在前 100 的那些，重排再准也救不回来。
 *
 * <p>同时量打错、漏字母、简拼这几种输入下的覆盖率，因为用户最在意的就是
 * 打错的时候能不能猜出来。
 */
public class RerankCoverageProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String ESSAY = "../tools/dict/data/rime-essay.txt";
    private static final int LIMIT = 100;
    private static final int SAMPLE_PER_LEN = 150;

    private static final String[][] NEIGHBORS = {
            {"a", "sqz"}, {"b", "vghn"}, {"c", "xdfv"}, {"d", "swfrc"},
            {"e", "wrsd"}, {"f", "drtgv"}, {"g", "ftyhb"}, {"h", "gyujb"},
            {"i", "ujko"}, {"j", "huikn"}, {"k", "jiolm"}, {"l", "kop"},
            {"m", "njk"}, {"n", "bhjm"}, {"o", "iklp"}, {"p", "ol"},
            {"q", "wa"}, {"r", "edft"}, {"s", "awedxz"}, {"t", "rfgy"},
            {"u", "yhji"}, {"v", "cfgb"}, {"w", "qeas"}, {"x", "zsdc"},
            {"y", "tghu"}, {"z", "asx"},
    };

    @Test
    public void 正确词进前100的比例() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(ESSAY).exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        List<String[]> samples = new ArrayList<>();
        for (int len = 2; len <= 3; len++) {
            for (String word : loadSamples(dict, len)) {
                String key = canonicalPinyin(dict, word);
                if (key != null) {
                    samples.add(new String[]{word, key});
                }
            }
        }
        Assume.assumeTrue("样本不足", samples.size() > 100);

        StringBuilder report = new StringBuilder();
        report.append("正确词进前 100 的比例\n");
        report.append("====================\n\n");
        report.append("样本 ").append(samples.size()).append(" 个高频二字词、三字词。\n");
        report.append("用当前引擎取前 ").append(LIMIT).append(" 个候选，看正确词排第几。\n\n");
        report.append(String.format(Locale.US, "%-12s %-8s %-8s %-8s %-8s%n",
                "输入", "第1", "前10", "前50", "前100"));

        for (String kind : new String[]{"完整", "漏字母", "多字母", "打错字母", "全简拼"}) {
            int[] rank = new int[]{0, 0, 0, 0, 0};
            int index = 0;
            for (String[] sample : samples) {
                String input = typedOf(sample[1].split("'"), kind, index);
                index += 1;
                List<ImeEngine.Candidate> list = engine.candidates(input, LIMIT);
                int at = -1;
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).word.equals(sample[0])) {
                        at = i;
                        break;
                    }
                }
                if (at == 0) {
                    rank[0] += 1;
                }
                if (at >= 0 && at < 10) {
                    rank[1] += 1;
                }
                if (at >= 0 && at < 50) {
                    rank[2] += 1;
                }
                if (at >= 0) {
                    rank[3] += 1;
                }
            }
            report.append(String.format(Locale.US, "%-12s %5.1f%% %6.1f%% %6.1f%% %6.1f%%%n",
                    kind,
                    100.0 * rank[0] / samples.size(),
                    100.0 * rank[1] / samples.size(),
                    100.0 * rank[2] / samples.size(),
                    100.0 * rank[3] / samples.size()));
        }

        Path out = Paths.get("build", "rerank-coverage.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println(report);
    }

    private static String typedOf(String[] syllables, String kind, int index) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < syllables.length; i++) {
            String syllable = syllables[i];
            if ("全简拼".equals(kind)) {
                sb.append(syllable.charAt(0));
                continue;
            }
            boolean target = i == index % syllables.length;
            if (target) {
                switch (kind) {
                    case "漏字母":
                        if (syllable.length() >= 3) {
                            int at = syllable.length() / 2;
                            syllable = syllable.substring(0, at) + syllable.substring(at + 1);
                        }
                        break;
                    case "多字母":
                        if (syllable.length() >= 2) {
                            int at = syllable.length() / 2;
                            syllable = syllable.substring(0, at + 1) + syllable.charAt(at)
                                    + syllable.substring(at + 1);
                        }
                        break;
                    case "打错字母":
                        if (!syllable.isEmpty()) {
                            int at = syllable.length() / 2;
                            char c = syllable.charAt(at);
                            for (String[] row : NEIGHBORS) {
                                if (row[0].charAt(0) == c) {
                                    syllable = syllable.substring(0, at) + row[1].charAt(0)
                                            + syllable.substring(at + 1);
                                    break;
                                }
                            }
                        }
                        break;
                    default:
                        break;
                }
            }
            sb.append(syllable);
        }
        return sb.toString();
    }

    private static List<String> loadSamples(PinyinDict dict, int length) throws IOException {
        List<String[]> candidates = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(ESSAY), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0) {
                    continue;
                }
                String word = line.substring(0, tab).trim();
                if (word.length() != length || !isAllHanzi(word)) {
                    continue;
                }
                int freq;
                try {
                    freq = Integer.parseInt(line.substring(tab + 1).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                candidates.add(new String[]{word, String.valueOf(freq)});
            }
        }
        candidates.sort(Comparator.comparingInt((String[] row) -> -Integer.parseInt(row[1])));

        List<String> out = new ArrayList<>();
        for (String[] row : candidates) {
            String word = row[0];
            String pinyin = canonicalPinyin(dict, word);
            if (pinyin == null || !dict.hasExact(pinyin, word)) {
                continue;
            }
            out.add(word);
            if (out.size() >= SAMPLE_PER_LEN) {
                break;
            }
        }
        return out;
    }

    private static boolean isAllHanzi(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '\u4e00' || c > '\u9fff') {
                return false;
            }
        }
        return true;
    }

    private static String canonicalPinyin(PinyinDict dict, String word) {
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
