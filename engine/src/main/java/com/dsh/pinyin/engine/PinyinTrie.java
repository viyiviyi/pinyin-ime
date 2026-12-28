package com.dsh.pinyin.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 拼音音节树：把用户敲的字母串匹配到词上。
 *
 * 匹配的粒度是**音节**，树上每一条边是一个音节，而一个音节可以用这几种方式
 * 把输入吃下去：
 *
 *   1. 整音节  —— 输入从当前位置起正好是它，消费 len(音节) 个字符
 *   2. 首字母  —— 输入当前位置就是它的首字母，消费 1 个字符
 *   3. 打错一个键  —— 只认键盘上真的挨着的键（以及 n/l、f/h、r/l 这类混淆音）
 *   4. 少打一个字母  —— 音节里有字母没敲出来（konge → kong'e 时 e 其实是 ge）
 *   5. 多打一个字母  —— 只认连着敲了两下同一个字母（konggge 里的 gg）
 *
 * 前两种合起来解决了"半全拼半简拼"（zgs / zhegs / zges / zgshi 都指向
 * 「这个是」）。后三种是**容错**，每一种都有明确的边界 —— 边界这件事很重要，
 * 见下面"为什么容错必须收窄"。
 *
 * 容错会放大搜索空间，所以有三道闸门：容错次数有预算（默认 1 次）、用
 * (节点, 位置, 已用容错) 去重、以及一个总的访问次数上限。容错命中的词还会
 * 按次数打折，保证它们排在精确命中的后面。
 *
 * ## 为什么容错必须收窄
 *
 * 这三条规则一开始都是"放开"的：任何一位不同就算打错键，多一个任何字母就算
 * 多敲。那等于把**所有长度相近的音节**都当成候选，于是：
 *
 *   打 `yidou`  → dou 被读成 hou/you/kou/lou/sou/zou，前十几名是「以后」
 *                「已有」「一口」；再叠上"多一个字母"，`yidou` 还能被解释成
 *                「也都」（只取声母 y + 都，多出来的 i 丢掉）。
 *   打 `luoxia` → luo 被读成 zuo/tuo/suo，前四名是「坐下」「脱下」「所辖」「左下」。
 *
 * 而真正按用户敲的字母读出来的候选（yi+dou、luo+xia）被挤到几十名开外。
 * 用户的原话是"而不是把很多与这个拼音无关的内容塞插到前面来"。
 *
 * 收窄之后每条规则都对应一个**真实的打字动作**：按到旁边那个键、漏敲一个
 * 字母、手指抖了连敲两下。收窄的代价是有些"错法"不再救得回来 —— 那是故意的，
 * 救不回来的那些由"用户选过一次之后记住"来兜（见 ImeEngine 的纠错账本）。
 */
public final class PinyinTrie {

    /** 一条命中记录。 */
    public static final class Match {
        public final String word;
        /** 规范拼音，音节用撇号分隔。 */
        public final String pinyin;
        public final int freq;
        /** 匹配质量：全拼且没错是 1.0，缩写得越多、容错越多就越低。 */
        public final float quality;
        /** 用了几次容错（少打/多打/打错字母）。0 表示精确匹配。 */
        public final int errors;
        /** 这个词吃掉了输入串的前多少个字符（撇号已去掉）。 */
        public final int consumed;
        /**
         * 输入是不是刚好被吃完 —— 也就是这个词已经打完整了。
         * 打 nihao 时，「你好」是完整的（consumed=5），「你」只吃了前两个字母
         * （consumed=2），属于"还没打完"。
         */
        public final boolean complete;

        Match(String word, String pinyin, int freq, float quality, int errors,
              int consumed, boolean complete) {
            this.word = word;
            this.pinyin = pinyin;
            this.freq = freq;
            this.quality = quality;
            this.errors = errors;
            this.consumed = consumed;
            this.complete = complete;
        }

        /** 是不是靠容错才匹配上的。 */
        public boolean fuzzy() {
            return errors > 0;
        }

        @Override
        public String toString() {
            return word + "(" + pinyin + "," + quality + (errors > 0 ? ",错" + errors : "")
                    + (complete ? "" : ",半") + ")";
        }
    }

    private static final String[] EMPTY_SYLLABLES = new String[0];
    private static final Node[] EMPTY_NODES = new Node[0];

    /** 全简拼时匹配质量的下限。 */
    private static final float MIN_QUALITY = 0.5f;
    /** 每用掉一次容错预算，质量乘这个系数。 */
    private static final float ERROR_PENALTY = 0.45f;
    /** 再怎么打折也不低于这个值，否则容错候选择序时会被当成噪声丢掉。 */
    private static final float MIN_FUZZY_QUALITY = 0.12f;
    /** 一次匹配最多访问多少个树节点，防止长输入把搜索撑爆。 */
    private static final int VISIT_BUDGET = 40_000;
    /**
     * 每个音节深度最多留这么多个半截候选。
     *
     * 这里原来是**一个全局上限**：收集完之后按"吃掉输入的长度"从大到小排序，
     * 一刀切到 200 个。那个做法有个致命的副作用 —— 输入越长，能吃掉两三个
     * 字母的长词就越多，它们把名额占满，只吃一个字母的单字被整体挤出去。
     *
     * 实测：打 xygwqf，返回的 200 条全是「下一个」「选一个」「需要」这种
     * consumed=2、3 的长词，**x 开头的单字一个都没有**，「霞」彻底消失。
     * 可用户逐字输入时选的就是这些单字 —— 每个位置都必须有候选，不然
     * "一个字一个字地选"这条路根本走不通。
     *
     * 所以改成**按深度分别给配额**：吃掉 1 个字母的、2 个字母的、3 个字母的……
     * 各自有各自的额度，谁也别想挤掉谁。浅层（consumed 小）代表"这一段可以
     * 选哪些字"，是逐字输入的基础，给得最宽。总量由 VISIT_BUDGET 兜底。
     */
    private static final int PARTIAL_PER_DEPTH = 700;
    /** 半截候选的总量上限，防止超长输入把列表撑爆。 */
    private static final int PARTIAL_TOTAL_LIMIT = 5000;
    /**
     * 允许"打错一个字母"的最短音节长度。
     *
     * 两个字母的音节不能参与替换容错：它一半的字符都不一样了，等于瞎猜。
     * 不设这条，打 "zhe" 会被解释成 "z"（zhe 的首字母）+ "he"（冒充 ge），
     * 于是「这个」莫名其妙地冒出来。
     */
    private static final int MIN_SUBSTITUTION_LEN = 3;

    /**
     * 同一个音节内最多容错几次。
     *
     * <p>容错预算现在按**音节**给（见 {@code match} 里的 budget 计算），
     * 这一条是真正的约束：一个音节只允许打错一个地方，但整串可以有多个音节
     * 各错一个。于是 `zhungoqu`（zhuan 少个 a、guo 多个 o）这种长输入也能救，
     * 而不会因为放宽到"整串允许两个错"就把不相关的音节也收进来。
     */
    private static final int MAX_ERRORS_PER_SYLLABLE = 1;

    /** 词尾挂的词。 */
    private static final class Payload {
        final String word;
        final String pinyin;
        final int freq;

        Payload(String word, String pinyin, int freq) {
            this.word = word;
            this.pinyin = pinyin;
            this.freq = freq;
        }
    }

    /**
     * 一个音节节点。子节点用数组而不是 HashMap：绝大多数节点的子节点只有
     * 一两个，线性扫比哈希快，内存也省得多 —— 这棵树是常驻内存的。
     */
    private static final class Node {
        /** 给去重用的稳定编号。 */
        final int id;
        String[] syllables = EMPTY_SYLLABLES;
        Node[] children = EMPTY_NODES;
        int count;
        List<Payload> words;

        Node(int id) {
            this.id = id;
        }

        Node child(String syllable) {
            for (int i = 0; i < count; i++) {
                if (syllables[i].equals(syllable)) {
                    return children[i];
                }
            }
            return null;
        }
    }

    private static final Comparator<Match> BY_QUALITY_THEN_FREQ = (a, b) -> {
        int byQuality = Float.compare(b.quality, a.quality);
        return byQuality != 0 ? byQuality : Integer.compare(b.freq, a.freq);
    };

    /** 半截候选先按"吃掉了多少输入"从多到少排，再比质量和词频。 */
    private static final Comparator<Match> BY_CONSUMED_THEN_QUALITY = (a, b) -> {
        int byConsumed = Integer.compare(b.consumed, a.consumed);
        return byConsumed != 0 ? byConsumed : BY_QUALITY_THEN_FREQ.compare(a, b);
    };

    private final Node root = new Node(0);
    private int wordCount;
    private int nodeCount = 1;
    private int nextNodeId = 1;

    /** 插入一个词。同一个词重复插入会覆盖掉旧的词频。 */
    public void insert(String pinyin, String word, int freq) {
        if (pinyin == null || pinyin.isEmpty() || word == null || word.isEmpty()) {
            return;
        }
        String[] parts = pinyin.split("'");
        Node node = root;
        for (String part : parts) {
            if (part.isEmpty() || !PinyinSyllables.isValid(part)) {
                // 拼音串不合法就整条丢掉，免得在树上留下走不到头的枝
                return;
            }
            node = childOrCreate(node, part);
        }
        if (node.words == null) {
            node.words = new ArrayList<>(1);
        } else {
            for (int i = 0; i < node.words.size(); i++) {
                if (node.words.get(i).word.equals(word)) {
                    node.words.set(i, new Payload(word, pinyin, freq));
                    return;
                }
            }
        }
        node.words.add(new Payload(word, pinyin, freq));
        wordCount++;
    }

    private Node childOrCreate(Node node, String syllable) {
        Node found = node.child(syllable);
        if (found != null) {
            return found;
        }
        if (node.count == node.syllables.length) {
            int capacity = node.count == 0 ? 2 : node.count * 2;
            node.syllables = Arrays.copyOf(node.syllables, capacity);
            node.children = Arrays.copyOf(node.children, capacity);
        }
        Node created = new Node(nextNodeId++);
        node.syllables[node.count] = syllable;
        node.children[node.count] = created;
        node.count++;
        nodeCount++;
        return created;
    }

    /** 只做精确匹配（不启用容错）。 */
    public List<Match> match(String input, int limit) {
        return match(input, limit, 0);
    }

    /**
     * 匹配一个输入串。
     *
     * @param input     用户敲进来的字母，撇号会被忽略（它只是给用户自己看的分隔）
     * @param maxErrors 允许容错几次（少打/多打/打错一个字母）。0 表示只做精确匹配。
     * @return 命中的词。**已经把输入吃完的排在前面**，只吃了一截的跟在后面
     */
    public List<Match> match(String input, int limit, int maxErrors) {
        List<Match> out = new ArrayList<>();
        if (input == null || limit <= 0) {
            return out;
        }
        String cleaned = input.replace("'", "").toLowerCase(Locale.ROOT);
        if (cleaned.isEmpty()) {
            return out;
        }
        // 容错出来的结果只是候选的一部分，可信度比精确匹配低 —— 这个判断交给
        // 上层去做（ImeEngine 会把它们排在精确候选后面），这里照样收。
        // 容错预算按**音节**算：每个音节允许 maxErrors 个错，而不是整串共用。
        // 字母数的一半当音节数上限（最短的常用音节是两个字母）。
        int budget = maxErrors > 0
                ? maxErrors * Math.max(1, cleaned.length() / 2)
                : 0;
        Set<Long> visited = budget > 0 ? new HashSet<>() : null;
        int[] visitBudget = {VISIT_BUDGET};

        // 两类候选分开收。
        //
        // 合在一起收会出事：深度浅的节点先被 DFS 走到，「zhongg」这种输入会先
        // 攒下一大堆只吃了一截的单字（中、种、重…），把上限占满，等真正走到底的
        // 「中国」出现时已经没位置了。用户要的是"都能出现在候选里"，
        // 那就得让完整的和半截的各自有额度。
        List<Match> complete = new ArrayList<>();
        List<Match> partial = new ArrayList<>();
        // 半截候选按"吃掉几个字母"分层记账，每层各有各的额度 —— 详见
        // PARTIAL_PER_DEPTH 的说明。数组下标就是吃掉的长度。
        int[] depthCount = new int[cleaned.length() + 1];
        walk(root, cleaned, 0, 0, 0, 0, budget, 0, visited, visitBudget,
                complete, partial, limit, depthCount);

        complete.sort(BY_QUALITY_THEN_FREQ);
        partial.sort(BY_CONSUMED_THEN_QUALITY);
        out.addAll(complete);
        out.addAll(partial.size() > PARTIAL_TOTAL_LIMIT
                ? partial.subList(0, PARTIAL_TOTAL_LIMIT) : partial);
        return out;
    }

    /**
     * @param syllables 已经吃掉的音节个数
     * @param abbrev    其中有多少个是只打了首字母的
     * @param errors    已经用掉的容错次数
     */
    private void walk(Node node, String input, int pos, int syllables, int abbrev, int errors,
                      int maxErrors, int lastBoundaryErrors, Set<Long> visited, int[] visitBudget,
                      List<Match> complete, List<Match> partial,
                      int completeLimit, int[] depthCount) {
        if (--visitBudget[0] <= 0) {
            return;
        }
        // 容错会从好几条路径走到同一个状态，不去重的话搜索量会指数膨胀。
        // 精确匹配时路径是唯一的，不需要这层开销。
        if (visited != null) {
            long key = ((long) node.id << 24) | ((long) pos << 4) | errors;
            if (!visited.add(key)) {
                return;
            }
        }

        if (pos == input.length()) {
            if (node.words != null) {
                for (Payload payload : node.words) {
                    if (complete.size() >= completeLimit) {
                        return;
                    }
                    complete.add(new Match(payload.word, payload.pinyin, payload.freq,
                            qualityOf(syllables, abbrev, errors), errors, pos, true));
                }
            }
            return;
        }

        // 走到一个音节边界，这里挂着的词也收下 —— 哪怕输入还没用完。
        //
        // 用户打 ww 的时候，第一个 w 本身就是一个完整的输入单位（它对应
        // 「我」「为」这些字），这些候选必须出现，否则用户既选不到，
        // 也没法拿它去建自造词条。
        //
        // 额度是按 pos（这个节点吃掉了几个字母）分的，不是全局共用一个 ——
        // 否则吃得多的长词会把吃得少的单字挤光，见 PARTIAL_PER_DEPTH。
        if (node.words != null && pos < depthCount.length
                && depthCount[pos] < PARTIAL_PER_DEPTH) {
            for (Payload payload : node.words) {
                if (depthCount[pos] >= PARTIAL_PER_DEPTH) {
                    break;
                }
                partial.add(new Match(payload.word, payload.pinyin, payload.freq,
                        qualityOf(syllables, abbrev, errors), errors, pos, false));
                depthCount[pos]++;
            }
        }

        char c = input.charAt(pos);
        int remaining = input.length();

        // 第一遍：只走精确匹配（整音节、首字母）。
        //
        // 精确匹配必须全部走完再碰容错。两件事混在一个循环里深度优先走的话，
        // 容错分支会先把访问预算吃光，后面那些音节的精确匹配根本排不上 ——
        // 实测：打 zhongguo 时「中」一直不出现，就是 zha、zhe 这些分支的容错
        // 试探把预算耗完了，等轮到 zhong 已经没额度了。
        for (int i = 0; i < node.count; i++) {
            String syllable = node.syllables[i];
            Node child = node.children[i];
            int len = syllable.length();

            // 整音节：消费整个音节
            if (input.startsWith(syllable, pos)) {
                walk(child, input, pos + len, syllables + 1, abbrev, errors,
                        maxErrors, errors, visited, visitBudget, complete, partial,
                        completeLimit, depthCount);
            }
            // 首字母：只消费一个字符。单字母音节走上面那条就够了，再走这条会重复
            if (len > 1 && syllable.charAt(0) == c) {
                walk(child, input, pos + 1, syllables + 1, abbrev + 1, errors,
                        maxErrors, errors, visited, visitBudget, complete, partial,
                        completeLimit, depthCount);
            }

        }

        if (errors >= maxErrors) {
            return;
        }
        // 当前音节已经错过一次了，不在这个音节上再容错。整串预算放大到
        // "每个音节一个"之后，这一条才是真正的约束。
        if (errors - lastBoundaryErrors >= MAX_ERRORS_PER_SYLLABLE) {
            return;
        }

        // 第二遍：容错（打错、少打、多打一个字母）
        for (int i = 0; i < node.count; i++) {
            String syllable = node.syllables[i];
            Node child = node.children[i];
            int len = syllable.length();

            // 打错了一个键：长度一样、只差一位，而且那一对字母在键盘上是**挨着**的
            // （或者是最常见的混淆音 n/l、f/h、r/l）。见 plausibleTypo 的说明：
            // 认任意一个字母等于把所有同长度的音节都收进来。
            // **两字母音节也要能救**（ni→mi、de→se 这种），它们占了词库音节的
            // 三成 —— 全排除掉等于三成的常用词打错一个字就找不回来（实测 23%）。
            //
            // 但要防"假切法"：输入片段本身已经是一个**完整音节**时（打 zhe 想要
            // 「这」），不能再把它当成"前一段音节 + 一个被打错的两字母音节"来拆。
            // 实测的坏例子：zhe 被拆成 z + he，而 he 又被当成 ge（h/g 是邻键，
            // he 是合法音节，两道检查都过），于是「这个」在输入 zhe 时就以
            // "错 1 个"冒出来 —— 用户还没打 ge 呢。这条由 PinyinTrieTest
            // 的「输入用完时不再往深处走」守着。
            boolean fragmentIsWholeSyllable =
                    pos + len <= remaining && PinyinSyllables.isValid(input.substring(pos, pos + len));
            boolean substitutionOkay = len >= MIN_SUBSTITUTION_LEN
                    || (len == 2 && !fragmentIsWholeSyllable && plausibleTypoApart(syllable, input, pos)
                        && PinyinSyllables.isValid(input.substring(pos, pos + len)));
            if (substitutionOkay && plausibleTypoApart(syllable, input, pos)) {
                walk(child, input, pos + len, syllables + 1, abbrev, errors + 1,
                        maxErrors, errors + 1, visited, visitBudget, complete, partial,
                        completeLimit, depthCount);
            }
            // 少打了一个字母：音节比输入片段长一位（konge 里的 e 其实是 ge）
            if (len > 1 && pos + len - 1 <= remaining
                    && syllableOneDeletionFrom(syllable, input, pos, len - 1)) {
                walk(child, input, pos + len - 1, syllables + 1, abbrev, errors + 1,
                        maxErrors, errors + 1, visited, visitBudget, complete, partial,
                        completeLimit, depthCount);
            }
            // 多打了一个字母：输入片段比音节长一位，**而且多出来的那个是重复敲的
            // 同一个字母**（konggge 里的 gg）。见 doubledLetterApart 的说明。
            //
            // 这条**不受 MIN_SUBSTITUTION_LEN 限制**：那个门槛是给"替换成任意键"
            // 定的（两个字母的音节换一个就面目全非），而重复字母有独立的强证据
            // （多出来的字母和相邻字母完全相同），短音节照样成立。
            // 实测 `keeyi`（可以）就是 ke + e + yi，卡在门槛外就永远出不来。
            if (pos + len + 1 <= remaining
                    && doubledLetterApart(input, pos, len + 1, syllable)) {
                walk(child, input, pos + len + 1, syllables + 1, abbrev, errors + 1,
                        maxErrors, errors + 1, visited, visitBudget, complete, partial,
                        completeLimit, depthCount);
            }
        }
    }

    /**
     * 打错的那一个键，是不是"真的可能按错"。
     *
     * 只认两类：
     *   1. 键盘上紧挨着的键（QWERTY 空间模型，和 ImeEngine 里"换邻键"那条路
     *      用的是同一张表）；
     *   2. 最常见的那几组混淆音：n/l、f/h、r/l。
     *
     * **不能是任意一个字母。** 放开成任意字母等于把"所有长度相同的音节"都算成
     * 候选：打 `yidou`，`dou` 会被读成 hou/you/kou/lou/sou/zou，前十几名全是
     * 「以后」「已有」「一口」这种跟输入无关的词；打 `luoxia`，`luo` 会被读成
     * zuo/tuo/suo，前四名是「坐下」「脱下」「所辖」「左下」。用户的原话是
     * "而不是把很多与这个拼音无关的内容塞插到前面来" —— 那些不是"打错了"，
     * 是输入法自己换了一个音节。
     */
    private static boolean plausibleTypo(char typed, char expected) {
        if (typed == expected) {
            return true;
        }
        if (QwertyNeighbors.adjacent(typed, expected)) {
            return true;
        }
        return (typed == 'n' && expected == 'l') || (typed == 'l' && expected == 'n')
                || (typed == 'f' && expected == 'h') || (typed == 'h' && expected == 'f')
                || (typed == 'r' && expected == 'l') || (typed == 'l' && expected == 'r');
    }

    /** syllable 与 input[pos, pos+len) 是否长度相同、只差一个"可能按错"的键。 */
    private static boolean plausibleTypoApart(String syllable, String input, int pos) {
        int len = syllable.length();
        if (pos + len > input.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < len; i++) {
            char expected = syllable.charAt(i);
            char typed = input.charAt(pos + i);
            if (expected != typed) {
                if (++diff > 1 || !plausibleTypo(typed, expected)) {
                    return false;
                }
            }
        }
        return diff == 1;
    }

    /**
     * input 的 [pos, pos+inputLen) 去掉一个**重复字母**之后是否等于 syllable。
     *
     * 也就是"手指哆嗦把同一个键敲了两下"：konggge → kong + gge，多出来的那个 g
     * 和旁边那个 g 一模一样。
     *
     * 为什么必须限定"重复"：不限定的话，多出来的可以是任意字母，于是
     * `yidou` 会被解释成 也（只取声母 y）+ 都（`idou` 去掉那个 i）—— 「也都」
     * 就这么冒到了第一名，而它跟用户敲的 yi+dou 没有任何关系。漏敲一个字母
     * （上面那条）不受影响：**漏敲是最常见的，多敲基本只发生在连击上。**
     */
    private static boolean doubledLetterApart(String input, int pos, int inputLen,
                                             String syllable) {
        if (inputLen != syllable.length() + 1) {
            return false;
        }
        int end = pos + inputLen;
        for (int k = pos; k < end; k++) {
            char extra = input.charAt(k);
            // "重复"的判据要**跨音节边界**看：拇指连击多按一下时，多出来的那个
            // 字母紧挨着的是上一个音节的末字母，不在这一段的片段里。
            //
            // 实测被打回来的三个：woomen（wo|o|men）、niimen（ni|i|men）、
            // keeyi（ke|e|yi）。多出来的 o/i/e 各自和上一个音节的末字母相同，
            // 只看片段内部就一个都认不出来，于是「我们」「你们」「可以」全不在
            // 候选里。加上 pos-1 这一个字符的检查就全中，而 `yidou` 那种
            // 真打错（i 前面是 y，不相同）依然挡得住。
            boolean repeated = (k > pos && input.charAt(k - 1) == extra)
                    || (k == pos && pos > 0 && input.charAt(pos - 1) == extra)
                    || (k + 1 < end && input.charAt(k + 1) == extra);
            if (!repeated) {
                continue;
            }
            if (syllable.equals(input.substring(pos, k) + input.substring(k + 1, end))) {
                return true;
            }
        }
        return false;
    }

    /**
     * syllable 删掉一个字符后，是否等于 input 的 [pos, pos+inputLen)。
     * 也就是"用户少打了一个字母"。
     */
    private static boolean syllableOneDeletionFrom(String syllable, String input,
                                                   int pos, int inputLen) {
        if (syllable.length() != inputLen + 1) {
            return false;
        }
        int j = 0;
        int i = pos;
        int end = pos + inputLen;
        boolean skipped = false;
        while (j < syllable.length() && i < end) {
            if (syllable.charAt(j) == input.charAt(i)) {
                i++;
                j++;
            } else if (!skipped) {
                skipped = true;
                j++;
            } else {
                return false;
            }
        }
        return i == end;
    }

    private static float qualityOf(int syllables, int abbrev, int errors) {
        if (syllables <= 0) {
            return 1f;
        }
        float quality = 1f - (1f - MIN_QUALITY) * ((float) abbrev / syllables);
        for (int i = 0; i < errors; i++) {
            quality *= ERROR_PENALTY;
        }
        return Math.max(quality, MIN_FUZZY_QUALITY);
    }

    /** 树里有多少个词。 */
    public int wordCount() {
        return wordCount;
    }

    /** 树里有多少个节点，主要给测试和内存评估用。 */
    public int nodeCount() {
        return nodeCount;
    }

    /** 清空。用户词库被清掉时用它重建。 */
    public void clear() {
        root.syllables = EMPTY_SYLLABLES;
        root.children = EMPTY_NODES;
        root.count = 0;
        root.words = null;
        wordCount = 0;
        nodeCount = 1;
        nextNodeId = 1;
    }

    /** 空树。 */
    public static PinyinTrie empty() {
        return new PinyinTrie();
    }

    /** 只读的空结果，省得调用方判空。 */
    static List<Match> none() {
        return Collections.emptyList();
    }
}
