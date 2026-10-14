package com.dsh.pinyin.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 分句规则：**训练语料和推理共用这一条**。
 *
 * 语言模型是"按句滑动"的注意力模型：它最多看前 3 句上下文，每读到一个边界
 * 就把上下文截一次。所以"哪算一句"这件事，语料构建（{@code tools/dict/build_corpus.py}）
 * 与手机上的推理必须完全一致 —— 语料里按老办法切出来的长句，推理时根本不会
 * 出现；而不一致的症状不是报错，是"模型好像变笨了"，那是最难查的一类。
 *
 * ## 数值只在本文件里写一份
 *
 * {@code build_corpus.py} 与预训练脚本都**从本文件的源码里解析** {@link #MIN_LEN}、
 * {@link #MAX_LEN}、{@link #BOUNDARY}，用的是 {@code pretrain.py} 从
 * {@code ModelConfig.java} 读形状的同一套手法。两个语言各写一份常量、靠人去同步，
 * 迟早会漂。
 *
 * ## 规则
 *
 * 1. 文本按边界拆成片段。边界是 {@link #BOUNDARY} 里的任一字符，**以及任何空白**
 *    —— 语料那一边在 {@code scrub()} 里已经把边界标点换成了空格，所以"按空白拆"
 *    就是"按停顿拆"；
 * 2. 片段依次往当前句里累计，**累计到 {@link #MIN_LEN} 字、又碰到了下一个边界**，
 *    就收成一句、重新开始累计；累计不到 {@code MIN_LEN} 不算一句，继续和后面的
 *    一起攒；
 * 3. 一段里一直没有边界、自己就超过 {@link #MAX_LEN} 字 → **整段丢掉**；
 * 4. 收出来的句子长度必须落在 {@code MIN_LEN ~ MAX_LEN}，越界的丢掉；
 * 5. 一个输入单元（一行 / 一段文本）末尾剩下的那一段，按同一个窗口**正常收**。
 *
 * ## 别把"行尾是分界点"和"这一段算不算一句"搅成一件东西
 *
 * **行尾是分界点**，它终止当前这一段的累计；**终止之后那一段够不够格算一句，
 * 仍然由 {@code MIN_LEN} 判**。
 *
 * 这条踩过一次坑，写在这里免得再踩：句末标点被换成空格、末尾再 strip 之后，
 * 一段正常的收尾也会显得"末尾没有边界"。一度按"没边界就没法确认它是一句"
 * 把末尾整段丢掉，结果把 Tatoeba 那种"一行就是一句"的短句打掉了 93%。
 * 也一度反过来，以为 {@code MIN_LEN} 管的是"边界算不算数"、把末尾那段的下限
 * 去掉 —— 那同样是错的，{@code MIN_LEN} 管的就是"小于 15 字的**不被当成一句**"。
 * 实测数字见 {@code tools/dict/.probe/split-report.md}。
 *
 * ## 为什么有这两个数
 *
 * - {@code MIN_LEN = 15}：下界之下的一句话太短，上文不够模型学词序；更要紧的是
 *   它把"碎片"挡在句子之外 —— 一段两三个字的残渣不该算一句。
 * - {@code MAX_LEN = 50}：训练窗口的硬上限。再长就该在下一个停顿处断开了，
 *   一条 300 字的段落塞进窗口会横跨好几个话题。
 */
public final class SentenceRules {

    /** 一句的下界：小于这个字数的**不作为一句**（继续和后面的一起攒，或整段丢掉）。 */
    public static final int MIN_LEN = 15;

    /** 一句的上界，也是训练窗口的硬上限。 */
    public static final int MAX_LEN = 50;

    /**
     * 边界标点：停顿/转折的地方。全角与半角都列上，不依赖全角折半角的顺序。
     *
     * <p>括号、书名号、引号、破折号、间隔号**不算**边界：它们夹在一个整体里面
     * （书名、引语、参数表），在那里断句会把一个整体切成两半。
     *
     * <p>任何空白（空格、Tab、换行）**也算**边界，见 {@link #isBoundary}。
     */
    public static final String BOUNDARY = "，。！？；：、…,.!?;:";

    private SentenceRules() {
    }

    /** 这个字符是不是边界。空白一律算。 */
    public static boolean isBoundary(char ch) {
        return Character.isWhitespace(ch) || BOUNDARY.indexOf(ch) >= 0;
    }

    /**
     * 把一段文本切成句子，顺序不变。
     *
     * <p>换行等同于"一个输入单元的结束" —— 与语料侧"一行一次 {@code split_sentences()}"
     * 的行为一致。所以整段文本里每一行各自收尾，不会跨行攒成一句。
     *
     * @param text 任意文本；null 或空串返回空列表。
     * @return 句子列表，可能是空列表。
     */
    public static List<String> split(String text) {
        if (text == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        // -1 保留末尾空串，'\n' 两侧各自成为一个输入单元
        for (String unit : text.split("\n", -1)) {
            splitUnit(unit, out, false);
        }
        return out;
    }

    /**
     * 推理侧的窗口：最后若干句，**末尾还没打完的那一段也留着**。
     *
     * <p>和 {@link #recent} 只差一处：用户刚打下的那几个字常常不够一句（15 字），
     * 在语料里那叫碎片、该丢；可在手机上它就是最要紧的上文 —— 打「今天天」时
     * 模型必须看见「今天天」，而不是当它不存在。
     *
     * @param text         已经上屏的文本
     * @param maxSentences 最多取几句（模型那边是 {@code ModelConfig.MAX_SENTENCES}）
     * @return 最后若干句，顺序不变；空文本返回空列表
     */
    public static List<String> window(String text, int maxSentences) {
        if (text == null || text.isEmpty() || maxSentences <= 0) {
            return Collections.emptyList();
        }
        List<String> all = new ArrayList<>();
        for (String unit : text.split("\n", -1)) {
            splitUnit(unit, all, true);
        }
        int from = Math.max(0, all.size() - maxSentences);
        return new ArrayList<>(all.subList(from, all.size()));
    }

    /**
     * 取最后若干句 —— 这是模型要看的上下文窗口（最多 3 句）。
     *
     * @param text 已上屏（或语料）的文本。
     * @param maxSentences 最多取几句；小于等于 0 时返回空列表。
     * @return 最后 {@code min(maxSentences, 总句数)} 句，保持原有顺序。
     */
    public static List<String> recent(String text, int maxSentences) {
        if (maxSentences <= 0) {
            return Collections.emptyList();
        }
        List<String> all = split(text);
        int from = Math.max(0, all.size() - maxSentences);
        return new ArrayList<>(all.subList(from, all.size()));
    }

    /**
     * 切一个"输入单元"（一行，或整段没有换行的文本）。
     *
     * <p>与 {@code build_corpus.py} 的 {@code split_sentences()} 逐步对应。
     *
     * @param keepTail 末尾不足 {@link #MIN_LEN} 的那一段要不要留下。训练语料不要
     *                 （那是碎片），推理要（见 {@link #window}）。
     */
    private static void splitUnit(String unit, List<String> out, boolean keepTail) {
        List<String> pieces = new ArrayList<>();
        int at = 0;
        int n = unit.length();
        while (at < n) {
            while (at < n && isBoundary(unit.charAt(at))) {
                at += 1;
            }
            int start = at;
            while (at < n && !isBoundary(unit.charAt(at))) {
                at += 1;
            }
            if (at > start) {
                pieces.add(unit.substring(start, at));
            }
        }

        List<String> buf = new ArrayList<>();
        int total = 0;
        int last = pieces.size() - 1;
        for (int i = 0; i <= last; i += 1) {
            String piece = pieces.get(i);
            if (piece.length() > MAX_LEN) {
                // 规则 3：这一整段里一个边界都没有，自己就越过了上限
                buf.clear();
                total = 0;
                continue;
            }
            buf.add(piece);
            total += piece.length();
            if (i == last) {
                // 末尾这一段后面没有"下一个边界"，交给下面统一收
                break;
            }
            if (total < MIN_LEN) {
                continue;
            }
            // 第 i 段之后就是边界、累计也够了 → 收成一句
            String sentence = String.join(" ", buf);
            buf.clear();
            total = 0;
            if (sentence.length() <= MAX_LEN) {
                out.add(sentence);
            }
        }
        // 规则 5：末尾这一段照窗口正常收。行尾是分界点（它终止累计），
        // 但够不够格算一句仍由 MIN_LEN 判。
        if (!buf.isEmpty()) {
            String sentence = String.join(" ", buf);
            if (sentence.length() > MAX_LEN) {
                // 末尾累计越过了上限。训练语料那边是整段丢掉；推理这边丢掉就等于
                // 把上文清空，不如只留最后 MAX_LEN 个字。
                sentence = sentence.substring(sentence.length() - MAX_LEN);
            }
            if (sentence.length() >= MIN_LEN) {
                out.add(sentence);
            } else if (keepTail && !sentence.isEmpty()) {
                out.add(sentence);
            }
        }
    }
}
