package com.dsh.pinyin.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型用的 token 表：把每一个可能的输入单元映射成从 0 开始的下标。
 *
 * 表是**定长**的（{@link ModelConfig#CHARS}），最后一位固定留给"表里没有的字符"。
 * 定长是有意的：模型形状要能在代码里一眼看清，也要能被校验和钉住 —— 表长一变，
 * 所有权重的下标都会错位。
 *
 * 表里放四类东西，顺序也是写死的：
 *
 *   1. 汉字      6870 个，按字频降序（词库覆盖到的全部汉字）
 *   2. 小写字母  a-z
 *   3. 数字      0-9
 *   4. 标点      常用中英标点，见 {@link #PUNCT}
 *
 * 字母和数字必须进表，因为这一版的语料是中英混排的：模型要能读「我用python
 * 写的」这种句子，就得有 p、y、t、h、o、n 这些 token。标点同理 —— 句号是
 * 断句信号，模型看不到它就没法知道"这里是一个新句子的开头"。
 *
 * 汉字只收**词库覆盖到的**，不是 GB2312 全集：解码时候选集合来自拼音到字的
 * 映射，映射本身来自词库；字表里有而词库里没有的字，永远不可能出现在候选里，
 * 只会白占一行权重。
 */
public final class Vocabulary {

    /** 小写字母。语料里的字母统一折成小写（见 build_corpus.py），所以只需要这一套。 */
    public static final String LETTERS = "abcdefghijklmnopqrstuvwxyz";

    /** 数字。 */
    public static final String DIGITS = "0123456789";

    /**
     * 常用中英标点，顺序写死。
     *
     * 这个顺序 Java 和 Python 两边必须一模一样，改一个字都会让所有标点拿到
     * 别人的权重而且不报错 —— 所以 tools/dict 里的脚本直接从这份源码里读它
     * （和读 PinyinSyllables 的音节表是同一个做法），不另抄一份。
     *
     * 内容就是 build_corpus.py 的 KEEP_PUNCT 那一套：语料里保留下来的标点必须
     * 都在这里，否则它们在训练时会被折进"未知槽位"，句读信息就全丢了。
     */
    public static final String PUNCT = " ，。！？；：、（）《》“”‘’—…·【】,.!?;:()\"'-/`";

    /** 表里没有的字符落到的槽位。 */
    private static final int UNKNOWN_ID = ModelConfig.CHARS - 1;

    /** 占位槽位的前缀字符。这些槽位不映射任何真实字符，只是把表长补满。 */
    private static final char PLACEHOLDER = '\uE000';

    private final List<String> tokens;
    private final Map<String, Integer> ids;
    /**
     * 单字符 → 下标，直接按字符编码查。
     *
     * 表里绝大多数 token 都是单个字符（汉字、字母、数字、标点），而查表是
     * 解码里最热的一步 —— 每个位置、每个候选字都要查一次。走 {@code ids}
     * 那张 HashMap 意味着每个字都要先造一个单字符 String 再算哈希；这里改成一个
     * 定长数组，一次数组访问就够。非单字符的 token（不存在）落回 UNKNOWN。
     */
    private final int[] charIds = new int[1 << 16];

    private Vocabulary(List<String> tokens) {
        this.tokens = Collections.unmodifiableList(tokens);
        this.ids = new HashMap<>(tokens.size() * 2);
        java.util.Arrays.fill(charIds, UNKNOWN_ID);
        for (int i = 0; i < tokens.size(); i++) {
            // 占位槽位不进映射表：它们只占位置，不接收任何真实输入
            String token = tokens.get(i);
            if (token.charAt(0) != PLACEHOLDER) {
                ids.put(token, i);
                if (token.length() == 1) {
                    charIds[token.charAt(0)] = i;
                }
            }
        }
    }

    /**
     * 按词库建表。
     *
     * 规则必须是确定性的：先按词频降序，词频相同按字典序。否则同一个词库在不同
     * 设备上会得到不同的下标，模型权重就对不上了。
     *
     * 只在多字词里出现、没有单字条目的字，词频记 0 —— 它们排在末尾，但仍然进表。
     * 这类字不多（十来个），少了它们，含这些字的词就只能整词落到未知槽位。
     */
    public static Vocabulary build(PinyinDict dict) {
        Map<String, Integer> freq = new HashMap<>();
        for (PinyinDict.Entry entry : dict.entries()) {
            String word = entry.word;
            boolean single = word.length() == 1;
            for (int i = 0; i < word.length(); i++) {
                String ch = String.valueOf(word.charAt(i));
                if (!isHan(ch)) {
                    continue;
                }
                int value = single ? entry.freq : 0;
                Integer old = freq.get(ch);
                if (old == null || value > old) {
                    freq.put(ch, value);
                }
            }
        }

        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(freq.entrySet());
        ranked.sort((a, b) -> {
            int byFreq = Integer.compare(b.getValue(), a.getValue());
            return byFreq != 0 ? byFreq : a.getKey().compareTo(b.getKey());
        });

        int hanziRoom = ModelConfig.CHARS - 1
                - LETTERS.length() - DIGITS.length() - PUNCT.length();
        List<String> tokens = new ArrayList<>(ModelConfig.CHARS - 1);
        for (int i = 0; i < ranked.size() && tokens.size() < hanziRoom; i++) {
            tokens.add(ranked.get(i).getKey());
        }
        for (int i = 0; i < LETTERS.length(); i++) {
            tokens.add(String.valueOf(LETTERS.charAt(i)));
        }
        for (int i = 0; i < DIGITS.length(); i++) {
            tokens.add(String.valueOf(DIGITS.charAt(i)));
        }
        for (int i = 0; i < PUNCT.length(); i++) {
            tokens.add(String.valueOf(PUNCT.charAt(i)));
        }
        fillPlaceholders(tokens);
        return new Vocabulary(tokens);
    }

    /** 从一串字符直接建表（主要给测试用）。不足的部分用占位槽位补满。 */
    public static Vocabulary of(List<String> values) {
        List<String> tokens = new ArrayList<>(ModelConfig.CHARS - 1);
        for (String value : values) {
            if (value != null && !value.isEmpty() && tokens.size() < ModelConfig.CHARS - 1) {
                tokens.add(value);
            }
        }
        fillPlaceholders(tokens);
        return new Vocabulary(tokens);
    }

    private static void fillPlaceholders(List<String> tokens) {
        int n = 0;
        while (tokens.size() < ModelConfig.CHARS - 1) {
            tokens.add(PLACEHOLDER + Integer.toString(n));
            n++;
        }
    }

    private static boolean isHan(String ch) {
        char c = ch.charAt(0);
        return c >= '\u4e00' && c <= '\u9fff';
    }

    /** 含未知槽位在内的表长，也就是模型输出层的行数。恒等于 ModelConfig.CHARS。 */
    public int size() {
        return ModelConfig.CHARS;
    }

    /** 未知字符的槽位下标。 */
    public int unknownId() {
        return UNKNOWN_ID;
    }

    /** 查下标；字符不在表里就落到未知槽位。 */
    public int idOf(String ch) {
        Integer id = ids.get(ch);
        return id == null ? UNKNOWN_ID : id;
    }

    /**
     * 单个字符的下标；不在表里落到未知槽位。
     *
     * 解码的热路径（每个位置的每个候选字）走这一条，不走 {@link #idOf(String)}：
     * 后者要先造一个单字符 String 再算哈希。
     *
     * char 是 16 位无符号，天然落在这张表里，不需要判越界。
     */
    public int charId(char ch) {
        return charIds[ch];
    }

    /** 下标对应的字符；未知槽位或占位槽位返回 null。 */
    public String tokenOf(int id) {
        if (id < 0 || id >= tokens.size()) {
            return null;
        }
        String token = tokens.get(id);
        return token.charAt(0) == PLACEHOLDER ? null : token;
    }

    /** 全部 token（含占位槽位），长度是 ModelConfig.CHARS - 1。 */
    public List<String> tokens() {
        return tokens;
    }

    /**
     * 把一个词拆成 token 下标序列。
     *
     * 表里没有的字落到未知槽位 —— 这正是"词库里没有的词也能被模型打分"的关键：
     * 不管这个词多陌生，只要它是汉字组成的，就一定能转成下标序列。
     */
    public int[] charsOf(String word) {
        if (word == null || word.isEmpty()) {
            return new int[0];
        }
        int[] out = new int[word.length()];
        for (int i = 0; i < word.length(); i++) {
            out[i] = charId(word.charAt(i));
        }
        return out;
    }

    /** 词里的字符是不是全都在表里。 */
    public boolean covers(String word) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            if (charId(word.charAt(i)) == UNKNOWN_ID) {
                return false;
            }
        }
        return true;
    }
}
