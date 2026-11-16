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
 * 简拼的测量尺：常用词打首字母，两条路各自能不能出词。
 *
 * <p>补训练之前必须先有这把尺子。没有基线就只能说"好像好了点"，
 * 那不算验收。这里对同一批词同时量四条路：
 *
 * <ul>
 *   <li>全拼 · 词库候选（{@code candidates}）—— 回归项，改切分不能把它拖坏；</li>
 *   <li>全拼 · 模型整句（{@code PinyinDecoder.decode}）—— 同上；</li>
 *   <li>简拼 · 词库候选 —— 词库兜底的能力；</li>
 *   <li>简拼 · 模型整句 —— 这次要训练补上的能力。</li>
 * </ul>
 *
 * <p>样本取自 rime 词频表的高频二字词、三字词，且词库里真有这条
 * （拼音与汉字都对得上），所以"没命中"只可能是排序或解码的问题，
 * 不是这个词根本不在词库里。
 *
 * <p>{@link #PY_MODELS} 里列几个模型就量几栏，用来对比重训前后。
 */
public class AbbrevQualityProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String RANKER_MODEL = "../app/src/main/assets/pinyin.model";
    /** 依次量这几个模型。第一个是当前出包用的那个。 */
    private static final String[] PY_MODELS = {
            "../app/src/main/assets/pinyin-py.model",
            "../tools-cache/pinyin-py-v15.model",
    };
    private static final String ESSAY = "../tools/dict/data/rime-essay.txt";

    private static final int SAMPLE_PER_LEN = 300;
    private static final int CANDIDATES = 120;
    private static final int DECODE_LIMIT = 5;

    /** 一个模型在四条路上的结果。 */
    private static final class Panel {
        final String path;
        final int[] fullDict = new int[3];
        final int[] fullModel = new int[3];
        final int[] iniDict = new int[3];
        final int[] iniModel = new int[3];
        final List<String> failures = new ArrayList<>();

        Panel(String path) {
            this.path = path;
        }
    }

    @Test
    public void 简拼基线与全拼回归() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(RANKER_MODEL).exists());
        Assume.assumeTrue(new File(ESSAY).exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(RANKER_MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        // 样本只装一次，所有模型共用，保证几栏之间可比。
        List<String[]> samples = new ArrayList<>();
        for (int len = 2; len <= 3; len++) {
            for (String word : loadSamples(dict, len)) {
                String key = canonicalPinyin(dict, word);
                if (key != null) {
                    samples.add(new String[]{word, key});
                }
            }
        }
        Assume.assumeTrue("样本不足，跳过", samples.size() > 200);

        List<Panel> panels = new ArrayList<>();
        for (String path : PY_MODELS) {
            if (!new File(path).exists()) {
                continue;
            }
            PinyinModel model;
            try (FileInputStream in = new FileInputStream(path)) {
                model = PinyinModel.load(in);
            }
            PinyinDecoder decoder = new PinyinDecoder(model, dict, vocab);
            Panel panel = new Panel(path);
            for (String[] sample : samples) {
                String word = sample[0];
                String key = sample[1];
                String full = key.replace("'", "");
                String initials = initialsOf(key);

                tally(panel.fullDict, rankOf(engine.candidates(full, CANDIDATES), word));
                tally(panel.fullModel,
                        rankInDecode(decoder.decode(full, new int[0], DECODE_LIMIT), word));
                tally(panel.iniDict, rankOf(engine.candidates(initials, CANDIDATES), word));
                int iniRank = rankInDecode(
                        decoder.decode(initials, new int[0], DECODE_LIMIT), word);
                tally(panel.iniModel, iniRank);
                if (iniRank != 0 && panel.failures.size() < 15) {
                    panel.failures.add(String.format(Locale.US, "  %-8s %-10s %-6s  模型前3：%s",
                            word, key, initials, top3(decoder, initials)));
                }
            }
            panels.add(panel);
        }
        Assume.assumeTrue("一个模型都没找到，跳过", !panels.isEmpty());

        StringBuilder report = new StringBuilder();
        report.append("简拼基线与全拼回归\n");
        report.append("==================\n\n");
        report.append("样本：rime 词频表里最常用的二字词、三字词，词库里真有这条，共 ")
                .append(samples.size()).append(" 个。\n");
        report.append("全拼 = 逐字主音拼起来（yijing），简拼 = 每字首字母（yj）。\n");
        report.append("词库 = ImeEngine.candidates 前 120；模型 = PinyinDecoder.decode 前 5。\n\n");

        for (Panel panel : panels) {
            report.append(panel.path).append('\n');
            report.append("------------------------------------------\n");
            report.append(String.format(Locale.US, "%-14s %-8s %-8s %-8s%n",
                    "路径", "第一", "前3", "前5"));
            appendRow(report, "全拼 · 词库", panel.fullDict, samples.size());
            appendRow(report, "全拼 · 模型", panel.fullModel, samples.size());
            appendRow(report, "简拼 · 词库", panel.iniDict, samples.size());
            appendRow(report, "简拼 · 模型", panel.iniModel, samples.size());
            report.append("  简拼模型没命中的前 15 例\n");
            for (String line : panel.failures) {
                report.append(line).append('\n');
            }
            report.append('\n');
        }

        Path out = Paths.get("build", "abbrev-quality.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/abbrev-quality.txt");
        for (Panel panel : panels) {
            System.out.println(String.format(Locale.US,
                    "  %s：全拼词库 %d 全拼模型 %d 简拼词库 %d 简拼模型前5 %d",
                    new File(panel.path).getName(), panel.fullDict[0], panel.fullModel[0],
                    panel.iniDict[0], total(panel.iniModel)));
        }
    }

    private static String top3(PinyinDecoder decoder, String initials) {
        StringBuilder top = new StringBuilder();
        for (PinyinDecoder.Result r : decoder.decode(initials, new int[0], 3)) {
            if (top.length() > 0) {
                top.append(" / ");
            }
            top.append(r.text);
        }
        return top.toString();
    }

    private static int total(int[] stat) {
        return stat[0] + stat[1] + stat[2];
    }

    private static void appendRow(StringBuilder report, String name, int[] stat, int count) {
        report.append(String.format(Locale.US, "%-14s %6d %6d %6d   （共 %d）%n",
                name, stat[0], stat[1], stat[2], count));
    }

    /** rank<0 → 不在候选；0 → 第一；1、2 → 前3；3、4 → 前5。 */
    private static void tally(int[] stat, int rank) {
        if (rank == 0) {
            stat[0]++;
        } else if (rank > 0 && rank < 3) {
            stat[1]++;
        } else if (rank >= 3 && rank < 5) {
            stat[2]++;
        }
    }

    private static int rankInDecode(List<PinyinDecoder.Result> results, String word) {
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i).text.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    private static String initialsOf(String key) {
        StringBuilder sb = new StringBuilder();
        for (String syllable : key.split("'")) {
            if (!syllable.isEmpty()) {
                sb.append(syllable.charAt(0));
            }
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

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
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
