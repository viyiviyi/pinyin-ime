package com.dsh.pinyin.engine;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 汉语拼音音节表（不含声调）。
 *
 * 这里只放"合法的普通话音节"，共 400 多个。拼音切分、简拼提取、模糊音归一
 * 都以它为唯一依据，避免把规则散落到多处。
 */
public final class PinyinSyllables {

    /** 全部合法音节。 */
    private static final String RAW =
            "a ai an ang ao " +
            "ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu " +
            "ca cai can cang cao ce cen ceng cha chai chan chang chao che chen cheng chi " +
            "chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo " +
            "da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo " +
            "e ei en eng er " +
            "fa fan fang fei fen feng fo fou fu " +
            "ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo " +
            "ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo " +
            "ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun " +
            "ka kai kan kang kao ke ken keng kong kou ku kua kuai kuan kuang kui kun kuo " +
            "la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou " +
            "lu luan lun luo " +
            "ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu " +
            "na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nuo " +
            "o ou " +
            "pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu " +
            "qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun " +
            "ran rang rao re ren reng ri rong rou ru rua ruan rui run ruo " +
            "sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi " +
            "shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo " +
            "ta tai tan tang tao te teng ti tian tiao tie ting tong tou tu tuan tui tun tuo " +
            "wa wai wan wang wei wen weng wo wu " +
            "xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun " +
            "ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun " +
            "za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi " +
            "zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo";

    /** 合法音节集合（不可变）。 */
    public static final Set<String> ALL;

    /** 全部合法音节的所有前缀（含音节本身）：用来判断"打到第几位还在一个音节里"。 */
    private static final Set<String> PREFIXES;

    /**
     * 声母，按长度降序排列。
     * y / w 严格说不是声母，但简拼的首字母就是按它们取的，所以一并算进来。
     */
    private static final String[] INITIALS = {
            "zh", "ch", "sh",
            "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h",
            "j", "q", "x", "r", "z", "c", "s", "y", "w"
    };

    static {
        Set<String> set = new HashSet<>(Arrays.asList(RAW.split("\\s+")));
        // ü 在键盘上习惯打成 v（nv / lv / nve / lve），两种写法都收进来。
        // 词典里的注音统一用 v，这样切分与查词不会因为写法不同而失配。
        set.add("lv");
        set.add("nv");
        set.add("lve");
        set.add("nve");
        set.remove("");
        ALL = Collections.unmodifiableSet(set);

        Set<String> prefixes = new HashSet<>();
        for (String syllable : ALL) {
            for (int i = 1; i <= syllable.length(); i++) {
                prefixes.add(syllable.substring(0, i));
            }
        }
        PREFIXES = Collections.unmodifiableSet(prefixes);
    }

    private PinyinSyllables() {
    }

    /** 是否是合法音节。 */
    public static boolean isValid(String syllable) {
        return syllable != null && ALL.contains(syllable);
    }

    /**
     * 整个输入串是不是"某个合法音节的前缀"（音节本身也算）。
     *
     * 用来区分"用户正在敲拼音"和"用户在敲英文"。判据只能是这个：
     *
     *   sh   → 是 shi 的前缀        → 在敲拼音（想打「是」）
     *   shi  → 本身就是音节          → 在敲拼音
     *   ap   → 没有音节以 ap 开头    → 不是拼音
     *   py   → 没有音节以 py 开头    → 不是拼音（python 的开头）
     *   dsh  → 没有音节以 dsh 开头   → 不是拼音（网络简称）
     *
     * 不能拿"能不能切成完整音节"来判断：`sh` 切不出完整音节，可它明明是
     * 「是」打了一半 —— 按切分判会把 `sh` 认成英文词的开头，于是打 `sh` 时
     * 一排英文词（she、should…）压住中文单字。
     */
    public static boolean isSyllablePrefix(String input) {
        return input != null && !input.isEmpty() && PREFIXES.contains(input);
    }

    /**
     * 输入开头这一段"能念出来"的长度：最长的、同时是输入前缀和某个合法音节前缀的字符数。
     *
     * 这是拼音识别的基本单位。`lxygwqf` 里的 `l` 只能是一个音节的声母，长度 1；
     * `luo` 本身就是一个音节，长度 3；`zho` 还不是完整音节，但它是 `zhong` 的前缀，
     * 长度 3。
     *
     * 反过来，`xy` 既不是音节、也不是任何音节的前缀 —— **没有音节以 xy 开头** ——
     * 所以 `xygwqf` 开头这一段的长度只能是 1，`x` 只能是「霞」这类字的声母。
     * 光标就该停在 `x` 后面，接着敲 `ia` 补成 `xia`。任何"吃掉 xyg 三个字母"的说法
     * 都不是一个音节的读法（那只能是 x、y、g 三个字的简拼）。
     *
     * @return 输入为空时返回 0；首字母不是任何音节的开头时（比如敲了 `v`）返回 1
     */
    public static int firstSegmentLength(String input) {
        if (input == null || input.isEmpty()) {
            return 0;
        }
        int end = 0;
        for (int i = 1; i <= input.length(); i++) {
            if (!PREFIXES.contains(input.substring(0, i))) {
                break;
            }
            end = i;
        }
        return end > 0 ? end : 1;
    }

    /**
     * 整个输入串能不能**完全**切成合法音节，而且每个音节都是打全的。
     *
     * 用例：
     *
     *   baodan   → bao + dan            → true（全拼，打得干干净净）
     *   baaodan  → ba + ao + dan        → true（多出来的那个 a 也自成音节）
     *   mingtian → ming + tian          → true
     *   konge    → ko 不是音节，切不开    → false（要靠容错猜「空格」）
     *   zgs      → z 不是音节，切不开     → false（首字母串）
     *
     * 它的用途是分清楚"用户打的是全拼"还是"用户打的是首字母/半截"。两种情况下
     * 解码器都能把每个字母当成一个"半截音节"各出一个字，于是 `baaodan` 这种
     * 7 个字母的输入会被解出 7 个字（「保安安哦的按钮」）：每一段都合法，可是
     * 没有任何一段是用户打出来的音节。整串能切成完整音节的时候，就不该再给
     * 这种逐字母的解释。
     */
    public static boolean canSplitIntoFullSyllables(String input) {
        if (input == null || input.isEmpty()) {
            return false;
        }
        int n = input.length();
        // 从后往前填表：ok[i] 表示"从 i 到结尾能不能全切成合法音节"。
        // 不能用递归裸搜：最坏分支是每个位置试 6 个长度，深了就是指数级。
        boolean[] ok = new boolean[n + 1];
        ok[n] = true;
        for (int i = n - 1; i >= 0; i--) {
            for (int len = 1; len <= MAX_SYLLABLE_LENGTH && i + len <= n; len++) {
                if (isValid(input.substring(i, i + len)) && ok[i + len]) {
                    ok[i] = true;
                    break;
                }
            }
        }
        return ok[0];
    }

    /** 最长的汉语拼音音节是六个字母（zhuang / chuang / shuang）。 */
    private static final int MAX_SYLLABLE_LENGTH = 6;

    /**
     * 取音节的声母；零声母（a / an / e / ou …）返回空串。
     */
    public static String initialOf(String syllable) {
        if (syllable == null) {
            return "";
        }
        for (String ini : INITIALS) {
            if (syllable.length() > ini.length() && syllable.startsWith(ini)) {
                return ini;
            }
        }
        return "";
    }

    /** 取音节的韵母；零声母音节返回整个音节。 */
    public static String finalOf(String syllable) {
        if (syllable == null) {
            return "";
        }
        String ini = initialOf(syllable);
        return syllable.substring(ini.length());
    }

    /**
     * 把拼音串归一成"模糊音等价类"的键。
     *
     * 处理四组最常见的方言混淆：
     *   zh↔z、ch↔c、sh↔s（翘舌／平舌）
     *   ang↔an、eng↔en、ing↔in（前后鼻音）
     *
     * 注意这是**单向归一**：把复杂的那个写法折到简单的写法上，于是
     * "zhong" 和 "zong" 归一到同一个键。归一后的键不再保证是合法音节，
     * 它只用来做相等比较。
     */
    public static String fuzzyKey(String syllable) {
        if (syllable == null || syllable.isEmpty()) {
            return "";
        }
        String s = syllable;
        if (s.startsWith("zh")) {
            s = "z" + s.substring(2);
        } else if (s.startsWith("ch")) {
            s = "c" + s.substring(2);
        } else if (s.startsWith("sh")) {
            s = "s" + s.substring(2);
        }
        if (s.endsWith("ang")) {
            s = s.substring(0, s.length() - 3) + "an";
        } else if (s.endsWith("eng")) {
            s = s.substring(0, s.length() - 3) + "en";
        } else if (s.endsWith("ing")) {
            s = s.substring(0, s.length() - 3) + "in";
        }
        return s;
    }

    /**
     * 把用户实际敲出来的片段折算成词典里使用的标准写法。
     *
     * 目前只做 ü 的归一：用户在键盘上敲 lue / nue，词典里存的是 lve / nve。
     * 返回 null 表示既不是合法音节、也不是可归一的写法。
     */
    public static String canonicalize(String piece) {
        if (piece == null || piece.isEmpty()) {
            return null;
        }
        if (ALL.contains(piece)) {
            return piece;
        }
        // lue → lve、nue → nve
        if (piece.startsWith("lue") || piece.startsWith("nue")) {
            String candidate = piece.charAt(0) + "ve" + piece.substring(3);
            if (ALL.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}
