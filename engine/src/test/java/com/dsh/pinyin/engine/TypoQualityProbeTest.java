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
 * 纠错的测量尺：同一个词，分别打完整、漏一个字母、多一个字母、打错一个字母、
 * 只打首字母，看模型还能不能把那个词解出来。
 *
 * <p>这是这一轮重训的核心验收项。训练语料按"每个音节位置都当一次出错位"穷举，
 * 那就要能量出"打错之后正确字还在不在前 5"。
 *
 * <p>走的是 {@link PinyinDecoder#decode}，不是词库候选：纠错靠的是模型的
 * 拼音条件能力，词库那条路本来就不认错字。
 */
public class TypoQualityProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String PY_MODEL_NEW = "../tools-cache/pinyin-py-v22.model";
    private static final String PY_MODEL_OLD = "../app/src/main/assets/pinyin-py.model";
    private static final String ESSAY = "../tools/dict/data/rime-essay.txt";

    private static final int SAMPLE_PER_LEN = 200;
    private static final int DECODE_LIMIT = 5;

    /** 键盘相邻键，和训练脚本的 ADJACENT 一致。 */
    private static final String[][] NEIGHBORS = {
            {"a", "sqz"}, {"b", "vghn"}, {"c", "xdfv"}, {"d", "swfrc"},
            {"e", "wrsd"}, {"f", "drtgv"}, {"g", "ftyhb"}, {"h", "gyujb"},
            {"i", "ujko"}, {"j", "huikn"}, {"k", "jiolm"}, {"l", "kop"},
            {"m", "njk"}, {"n", "bhjm"}, {"o", "iklp"}, {"p", "ol"},
            {"q", "wa"}, {"r", "edft"}, {"s", "awedxz"}, {"t", "rfgy"},
            {"u", "yhji"}, {"v", "cfgb"}, {"w", "qeas"}, {"x", "zsdc"},
            {"y", "tghu"}, {"z", "asx"},
    };

    private static final class Stat {
        int first;
        int top3;
        int top5;
        int empty;
        int total;
    }

    @Test
    public void 打字出错之后还能不能解出原词() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(PY_MODEL_OLD).exists());
        Assume.assumeTrue(new File(ESSAY).exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);

        List<String[]> samples = new ArrayList<>();
        for (int len = 2; len <= 3; len++) {
            for (String word : loadSamples(dict, len)) {
                String key = canonicalPinyin(dict, word);
                if (key != null) {
                    samples.add(new String[]{word, key});
                }
            }
        }
        Assume.assumeTrue("样本不足，跳过", samples.size() > 100);

        List<String> models = new ArrayList<>();
        if (new File(PY_MODEL_NEW).exists()) {
            models.add(PY_MODEL_NEW);
        }
        models.add(PY_MODEL_OLD);

        StringBuilder report = new StringBuilder();
        report.append("打字出错之后还能不能解出原词\n");
        report.append("============================\n\n");
        report.append("样本：rime 词频表高频二字词、三字词里词库真有这条的，共 ")
                .append(samples.size()).append(" 个。\n");
        report.append("每次只在一个随机音节上做一处变形，看原词在 decode 前 5 里的排名。\n");
        report.append("“解不出”= decode 一条都没返回，连候选都没有。\n\n");

        java.util.Map<String, java.util.Map<String, java.util.Map<String, Integer>>> ranksByModel =
                new java.util.LinkedHashMap<>();
        for (String path : models) {
            PinyinModel model;
            try (FileInputStream in = new FileInputStream(path)) {
                model = PinyinModel.load(in);
            }
            PinyinDecoder decoder = new PinyinDecoder(model, dict, vocab);
            String name = new File(path).getName();
            report.append(name).append('\n');
            report.append("------------------------------------------\n");
            report.append(String.format(Locale.US, "%-12s %-8s %-8s %-8s %-8s%n",
                    "输入", "第一", "前3", "前5", "解不出"));
            java.util.Map<String, java.util.Map<String, Integer>> perKind =
                    new java.util.LinkedHashMap<>();
            for (String kind : new String[]{"完整", "漏字母", "多字母", "打错字母", "全简拼"}) {
                java.util.Map<String, Integer> ranks = new java.util.LinkedHashMap<>();
                Stat stat = measure(decoder, samples, kind, ranks);
                perKind.put(kind, ranks);
                report.append(String.format(Locale.US, "%-12s %5.1f%% %7.1f%% %7.1f%% %7.1f%%%n",
                        kind,
                        100.0 * stat.first / stat.total,
                        100.0 * stat.top3 / stat.total,
                        100.0 * stat.top5 / stat.total,
                        100.0 * stat.empty / stat.total));
            }
            ranksByModel.put(name, perKind);
            report.append('\n');
        }

        // 逐词对比：新模型把哪些词从前 5 里丢了、又把哪些词救回来了。
        // 只看"多字母"和"打错字母"——这两项新模型反而退了。
        if (ranksByModel.size() >= 2) {
            java.util.Iterator<String> it = ranksByModel.keySet().iterator();
            String newName = it.next();
            String oldName = it.next();
            for (String kind : new String[]{"多字母", "打错字母"}) {
                report.append(String.format(Locale.US, "%s：%s 丢掉、救回的词%n", kind, newName));
                report.append("------------------------------------------\n");
                java.util.Map<String, Integer> now = ranksByModel.get(newName).get(kind);
                java.util.Map<String, Integer> before = ranksByModel.get(oldName).get(kind);
                int lost = 0;
                int gained = 0;
                for (String word : now.keySet()) {
                    int a = now.get(word);
                    int b = before.get(word);
                    boolean inNow = a >= 0 && a < 5;
                    boolean inBefore = b >= 0 && b < 5;
                    if (inBefore && !inNow && lost < 20) {
                        report.append(String.format(Locale.US, "  丢掉 %-8s 旧第 %d → 新%s%n",
                                word, b + 1, a < 0 ? "不在前5" : "第 " + (a + 1)));
                        lost += 1;
                    }
                    if (!inBefore && inNow && gained < 20) {
                        report.append(String.format(Locale.US, "  救回 %-8s 旧%s → 新第 %d%n",
                                word, b < 0 ? "不在前5" : "第 " + (b + 1), a + 1));
                        gained += 1;
                    }
                }
                report.append('\n');
            }
        }

        Path out = Paths.get("build", "typo-quality.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/typo-quality.txt");
    }

    private static Stat measure(PinyinDecoder decoder, List<String[]> samples, String kind,
                                java.util.Map<String, Integer> ranks) {
        Stat stat = new Stat();
        int index = 0;
        for (String[] sample : samples) {
            String word = sample[0];
            String[] syllables = sample[1].split("'");
            String input = typedOf(syllables, kind, index);
            index += 1;
            List<PinyinDecoder.Result> results = decoder.decode(input, new int[0], DECODE_LIMIT);
            stat.total += 1;
            if (results.isEmpty()) {
                stat.empty += 1;
                ranks.put(word, -1);
                continue;
            }
            int rank = -1;
            for (int i = 0; i < results.size(); i++) {
                if (results.get(i).text.equals(word)) {
                    rank = i;
                    break;
                }
            }
            ranks.put(word, rank);
            if (rank == 0) {
                stat.first += 1;
            }
            if (rank >= 0 && rank < 3) {
                stat.top3 += 1;
            }
            if (rank >= 0 && rank < 5) {
                stat.top5 += 1;
            }
        }
        return stat;
    }

    private static String typedOf(String[] syllables, String kind, int index) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < syllables.length; i++) {
            String syllable = syllables[i];
            if ("全简拼".equals(kind)) {
                // 全简拼是**每个**音节都只打首字母，不是只挑一个音节
                sb.append(syllable.substring(0, 1));
                continue;
            }
            // 其余四种只在一个音节上动手，和训练时"逐音节轮流当出错位"一致
            boolean target = i == index % syllables.length;
            if (target) {
                switch (kind) {
                    case "漏字母":
                        syllable = dropMiddle(syllable);
                        break;
                    case "多字母":
                        syllable = doubleOne(syllable);
                        break;
                    case "打错字母":
                        syllable = swapNear(syllable);
                        break;
                    default:
                        break;
                }
            }
            sb.append(syllable);
        }
        return sb.toString();
    }

    private static String dropMiddle(String syllable) {
        if (syllable.length() < 3) {
            return syllable;
        }
        int at = syllable.length() / 2;
        return syllable.substring(0, at) + syllable.substring(at + 1);
    }

    private static String doubleOne(String syllable) {
        if (syllable.length() < 2) {
            return syllable;
        }
        int at = syllable.length() / 2;
        return syllable.substring(0, at + 1) + syllable.charAt(at) + syllable.substring(at + 1);
    }

    private static String swapNear(String syllable) {
        if (syllable.isEmpty()) {
            return syllable;
        }
        int at = syllable.length() / 2;
        char c = syllable.charAt(at);
        for (String[] row : NEIGHBORS) {
            if (row[0].charAt(0) == c && !row[1].isEmpty()) {
                return syllable.substring(0, at) + row[1].charAt(0) + syllable.substring(at + 1);
            }
        }
        return syllable;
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
