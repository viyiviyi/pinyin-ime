package com.dsh.pinyin.engine;

/**
 * 常用字表：默认情况下"谁该排在前面"的一份人工清单。
 *
 * 为什么需要它：词库里单字的分其实来自 rime 的通用词频，而那是**语料**的统计值 ——
 * 书面语料里排不上口语里天天用的字，语料里高频的又未必是打字时最想要的那个
 * （打 luo，语料把「咯」顶在「落」「罗」前面）。这份表按常用度排一遍，引擎拿它给
 * 单字加一笔递减的档位分（见 {@code ImeEngine.COMMON_WEIGHT}）。
 *
 * 为什么档位不直接写进词库：词库里的单字分决定模型词表的顺序（{@code Vocabulary.build}
 * 按单字分排序），改一个分数，{@code pinyin.model} 里存的 vocabHash 就对不上、
 * 整个模型拒绝加载。所以档位只能在引擎这一层加。
 *
 * 这份表同时是 {@code tools/dict/build_assets.py} 的数据源 —— 它直接从这份源码里
 * 读（和音节表一个路子）。表和代码分两处放，迟早会漂。
 */
public final class CommonChars {

    /**
     * 高频字表：按常用度排列，越靠前越常用。
     *
     * 来源是一份按使用频率排的常用字表，人工过了一遍：只做两件事 —— 给单字定档
     * （表内的字排在表外的前面），以及在表内定序（越靠前分越高）。
     */
    private static final String HOT =
            "的一是了我不人在他有这上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小"
            + "多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方"
            + "期它头回位分爱老因很给名法间知世什两次使身者被高已亲其进此话常与活正感见明问力理尔点文几定本公特做外"
            + "孩相西果走将月十实向声车全信重三机工物气每并别真打太新比才便夫再书部水像眼等体却加电主界门利海受听表"
            + "德少克代员许先口由死安写性马光白或住难望教命花结乐色更拉东神记处让母父应直字场平报友关放至张认接告入"
            + "笑内英军候民岁往何度山觉路带万男边风解叫任金快原吃妈变通师立象数四失满战远格士音轻目条呢病始达深完今"
            + "提求清王化空业思切怎非找片罗钱吗语元喜曾离飞科言干流欢约各即指合反题必该论交终林请医晚制球决传画保读"
            + "运及则房早院量苦火布品近坐产答星精视五连司巴奇管类未朋且婚台夜青北队久乎越观落尽形影红爸百令周吧识步"
            + "希亚术留市半热送兴造谈容极随演收首根讲整式取照办强石古华拿计您装似足双妻尼转诉米称丽客南领节衣站黑刻"
            + "统断福城故历惊脸选包紧争另建维绝树系伤示愿持千史谁准联妇纪基买志静阿诗独复痛消社算义竟确酒需单治卡幸"
            + "兰念举仅钟怕共毛句息功味妙药批依冷突否";

    /**
     * 口语高频字：书面语料里几乎不出现，但说话时天天要用。
     *
     * 它们单独一段，因为在高频字表里排不上（书面语统计看不到），而日常输入里
     * 又天天要用 —— 打 a 得能见到「啊」，打 e 得能见到「饿」。
     */
    private static final String SPOKEN =
            "啊哦嗯哎唉喂呀吗嘛哟咦噢嘿哈饿疼冷暖累困睡吃喝玩";

    /** 每个字在高频字表里的下标（0 起）；没进表的是 -1。 */
    private static final int[] HOT_INDEX = new int[Character.MAX_VALUE + 1];
    /** 口语高频字的标记位。 */
    private static final boolean[] SPOKEN_FLAG = new boolean[Character.MAX_VALUE + 1];

    static {
        java.util.Arrays.fill(HOT_INDEX, -1);
        for (int i = 0; i < HOT.length(); i++) {
            HOT_INDEX[HOT.charAt(i)] = i;
        }
        for (int i = 0; i < SPOKEN.length(); i++) {
            SPOKEN_FLAG[SPOKEN.charAt(i)] = true;
        }
    }

    private CommonChars() {
    }

    /** 高频字表一共多少个字。 */
    public static int hotSize() {
        return HOT.length();
    }

    /** 高频字表的原文（按常用度排序）。报告和测试用它挨个量名次。 */
    public static String hotChars() {
        return HOT;
    }

    /** 口语高频字表的原文。 */
    public static String spokenChars() {
        return SPOKEN;
    }

    /** 这个字在高频字表里的位置（0 起）；不在表里返回 -1。 */
    public static int hotIndex(char ch) {
        return ch <= Character.MAX_VALUE ? HOT_INDEX[ch] : -1;
    }

    /** 这个字在不在口语高频字表里。 */
    public static boolean isSpoken(char ch) {
        return SPOKEN_FLAG[ch];
    }

    /**
     * 常用字的档位分，范围 0 ~ {@link #TOP_TIER}；不在表里的字是 0。
     *
     * 表头第一个字拿满分，往后线性递减到 {@link #FLOOR_TIER}；口语字固定
     * {@link #SPOKEN_TIER}。
     *
     * **梯度不衰减到 0**，这一点是想清楚才定下来的：表里最后一个字也仍然是"常用字"，
     * 它要压过的是**表外**那些同样常见、只是没被收进来的字。梯度只负责表内定序，
     * "是不是常用字"这一层得有个保底。衰减到 0 的话，表尾那几十个字等于白进表，
     * 该被压下去的冷僻字一个都压不住。
     *
     * 档位分只参与单字的候选排序（乘上 {@code ImeEngine} 里的权重），不碰词条、
     * 不碰模型，也不进任何存盘数据。
     */
    public static float tierOf(char ch) {
        if (isSpoken(ch)) {
            return SPOKEN_TIER;
        }
        int index = hotIndex(ch);
        if (index < 0) {
            return 0f;
        }
        float shrink = (float) index / hotSize();
        return TOP_TIER - (TOP_TIER - FLOOR_TIER) * shrink;
    }

    /** 高频字表里第一个字的档位分。 */
    public static final float TOP_TIER = 1f;
    /** 高频字表末尾那些字的档位分（见 {@link #tierOf} 里那段说明）。 */
    public static final float FLOOR_TIER = 0.6f;
    /** 口语高频字的档位分：接近表头，它们就是打字时最想要的那一批。 */
    public static final float SPOKEN_TIER = 0.95f;
}
