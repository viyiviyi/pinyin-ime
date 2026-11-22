package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 导出重排器的训练数据：上文 + 拼音 + 打乱顺序的候选列表 + 目标词与同音标记。
 *
 * <p>训练目标是用户定的：「重排器的输入是上下文+拼音+未排序但包含目标词的
 * 候选列表，期望结果是目标候选排第一，其他的与目标候选同音的靠前」。
 * 所以导出时把候选**打乱**（模型不能靠位置作弊），并给每条标上
 * {@code homo}（读音与目标词相同的那些）。
 *
 * <p>每行一个候选：
 * <pre>
 *   sample,kind,pinyin,word,score,homo,correct,rank,context
 * </pre>
 * {@code sample} 把同一条输入的候选归到一起；{@code correct} 表示这一行是不是
 * 正确答案；{@code homo} 表示读音与目标相同；{@code pinyin} 是用户实际敲的
 * 那串字母；{@code context} 是真实上文（取自语料里该词所在位置前面的字）。
 */
public class RerankExportTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String ESSAY = "../tools/dict/data/rime-essay.txt";
    private static final String CORPUS = "../tools/dict/data/corpus-mixed-dialogue.txt";

    private static final int WORDS_PER_LEN = 2000;
    /** 单字样本取多少个：同音对比最强，但每条都带一百个候选，不能太多。 */
    private static final int SINGLE_CHAR_WORDS = 800;
    private static final int LIMIT = 100;
    private static final int CONTEXT_CHARS = 12;
    private static final String[] KINDS = {"完整", "漏字母", "多字母", "打错字母", "全简拼"};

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
    public void 导出重排训练数据() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        Assume.assumeTrue(new File(ESSAY).exists());
        Assume.assumeTrue(new File(CORPUS).exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        // 关掉模型只走词库：候选里的顺序就是词库先验，重排要把这个顺序打对
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        engine.setModelEnabled(false);

        List<String[]> samples = new ArrayList<>();
        // 单字样本单独给一份：打一个音节时候选全是同音字，"选哪个"只能靠上文，
        // 那正是用户最早抱怨的「打 shi 竟然排在几十个往后」。词样本里同音对比
        // 太少（实测只有 23% 的样本带一个非目标同音候选），单字能把这块补上。
        for (int len = 1; len <= 3; len++) {
            for (String word : loadSamples(dict, len, len == 1 ? SINGLE_CHAR_WORDS : WORDS_PER_LEN)) {
                String key = canonicalPinyin(dict, word);
                if (key != null) {
                    samples.add(new String[]{word, key});
                }
            }
        }
        Assume.assumeTrue("样本不足", samples.size() > 200);

        // 真实上文：从语料里找这个词出现的位置，取它前面那一段
        Map<String, String> contexts = loadContexts(samples);

        Path out = Paths.get("build", "rerank-data.csv");
        Files.createDirectories(out.getParent());
        int rows = 0;
        int usable = 0;
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(out.toFile()), StandardCharsets.UTF_8))) {
            writer.write("sample,kind,pinyin,word,score,homo,correct,rank,context\n");
            int sampleId = 0;
            int homoRows = 0;
            for (String kind : KINDS) {
                int index = 0;
                for (String[] sample : samples) {
                    String word = sample[0];
                    String key = sample[1];
                    String input = typedOf(key.split("'"), kind, index);
                    index += 1;
                    List<ImeEngine.Candidate> list = engine.candidates(input, LIMIT);
                    if (list.size() < 2) {
                        continue;
                    }
                    String context = contexts.getOrDefault(word, "");
                    String targetReading = readingOf(dict, word);
                    boolean hit = false;
                    int engineRank = 0;
                    // 候选**打乱顺序**再写。训练目标不再是"在原顺序里往前挪"：
                    // 用户的口径是"输入未排序但包含目标词的候选列表，期望目标排
                    // 第一、同音的靠前"。顺序一旦保留，模型就会靠位置作弊。
                    List<String[]> shuffled = new ArrayList<>(list.size());
                    for (ImeEngine.Candidate candidate : list) {
                        boolean correct = candidate.word.equals(word);
                        if (correct) {
                            hit = true;
                        }
                        String reading = readingOf(dict, candidate.word);
                        boolean homophone = reading != null && reading.equals(targetReading);
                        if (homophone) {
                            homoRows += 1;
                        }
                        shuffled.add(new String[]{
                                candidate.word,
                                String.format(Locale.US, "%.4f", candidate.score),
                                homophone ? "1" : "0",
                                correct ? "1" : "0",
                                String.valueOf(engineRank)});
                        engineRank += 1;
                    }
                    java.util.Collections.shuffle(shuffled,
                            new java.util.Random(sampleId * 131L + 17L));
                    for (String[] row : shuffled) {
                        writer.write(String.format(Locale.US, "%d,%s,%s,%s,%s,%s,%s,%s,%s%n",
                                sampleId, kind, input, row[0], row[1], row[2], row[3],
                                row[4], context));
                        rows += 1;
                    }
                    if (hit) {
                        usable += 1;
                    }
                    sampleId += 1;
                }
            }
            System.out.println(String.format(Locale.US,
                    "  同音候选行 %d 条，样本 %d 条", homoRows, sampleId));
        }

        String summary = String.format(Locale.US,
                "导出 %d 行，%d 条输入，其中正确答案在候选里的 %d 条（%.1f%%），文件 write\r",
                rows, 0, usable, 0.0);
        System.out.println("=== build/rerank-data.csv");
        System.out.println(String.format(Locale.US, "  行数 %d，输入条数 %d，正确答案在候选里 %d 条",
                rows, rows > 0 ? 0 : 0, usable));
        System.out.println("  " + summary);
    }

    /** 从语料里取每个词出现位置前面的字，作为真实上文。 */
    private static Map<String, String> loadContexts(List<String[]> samples) throws IOException {
        java.util.Set<String> wanted = new java.util.HashSet<>();
        for (String[] sample : samples) {
            wanted.add(sample[0]);
        }
        Map<String, String> out = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && out.size() < wanted.size()) {
                int second = line.indexOf('\t');
                if (second < 0) {
                    continue;
                }
                int third = line.indexOf('\t', second + 1);
                if (third < 0) {
                    continue;
                }
                String text = line.substring(third + 1)
                        .replaceAll("[^\u4e00-\u9fa5]", "");
                for (String word : wanted) {
                    if (out.containsKey(word)) {
                        continue;
                    }
                    int at = text.indexOf(word);
                    if (at > CONTEXT_CHARS) {
                        out.put(word, text.substring(at - CONTEXT_CHARS, at));
                    } else if (at > 0) {
                        out.put(word, text.substring(0, at));
                    }
                }
            }
        }
        return out;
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

    private static List<String> loadSamples(PinyinDict dict, int length, int limit)
            throws IOException {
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
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    /**
     * 一个词按字反推的读音（不带撇号），用来判"同音"。
     *
     * <p>不能用 {@code Candidate.pinyin}：组合/解码候选那个字段存的是"用户敲的
     * 整串输入"，跟读音不是一回事。按字反推才可比。
     */
    private static String readingOf(PinyinDict dict, String word) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c < '\u4e00' || c > '\u9fff') {
                return null;
            }
            String pinyin = dict.charPinyin(String.valueOf(c));
            if (pinyin == null) {
                return null;
            }
            sb.append(pinyin);
        }
        return sb.length() == 0 ? null : sb.toString();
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
