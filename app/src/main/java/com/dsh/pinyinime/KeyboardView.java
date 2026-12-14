package com.dsh.pinyinime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 自绘的 QWERTY 键盘。
 *
 * 没有用一堆 Button 拼：输入法每次弹出都要重新测量布局，按钮越多越慢，
 * 而且按键的按下反馈、圆角、字号在一堆 View 里很难统一。自己画的话，
 * 整个键盘就是一次 onDraw，触摸命中也是自己算，反而更简单。
 *
 * 每个键支持**上滑**：按住某个键往上一推，送出的不是字母而是它右上角标着的
 * 那个字符。第一排是数字 1-0，后两排是常用的符号 —— 这样不用切键盘就能打
 * 数字和标点。
 *
 * 高度按宽度推出来（大约宽度的 0.55 倍），这样在手机上单手够得着，
 * 也不会把输入框挤没。
 */
public class KeyboardView extends View {

    /** 按键回调。 */
    public interface Listener {
        void onLetter(char c);

        void onShiftChanged(boolean shifted);

        void onBackspace();

        void onEnter();

        void onSpace();

        void onToggleLanguage();

        void onPunctuation(String text);

        /** 上滑出来的字符（数字、符号）。 */
        void onSwipe(String text);

        /** 长按空格进入了语音输入：开始录音。 */
        void onVoiceStart();

        /**
         * 这次语音结束。
         *
         * @param cancelled 手指上滑出去了，这次不要上屏
         */
        void onVoiceEnd(boolean cancelled);
    }

    /** 特殊键的动作码，用负数避开普通字符。 */
    private static final int CODE_SHIFT = -1;
    private static final int CODE_BACKSPACE = -2;
    private static final int CODE_ENTER = -3;
    private static final int CODE_SPACE = -4;
    private static final int CODE_LANGUAGE = -5;
    /**
     * 什么都不做的空白键。
     *
     * 底排最左边那个位置是块留白：键面上没有字符，按下去不产生任何输出，
     * 也没有上滑（往上推到底什么都不发生）。它存在的意义只是**占住那一格** ——
     * 完全不放东西的话，那一格会被别的键吃宽，整排的宽度就不齐了。
     *
     * 进数字/符号页的入口不在这儿，在**逗号键的上滑**上（见底排的键位表）。
     */
    private static final int CODE_BLANK = -9;

    /**
     * 这一次手势判成了哪一边。
     *
     * 一个键上下各能挂一层字符：往上推出上滑字符（提示在右上角），往下拉出下滑
     * 字符（提示在右下角）。一次手势只能走一边，所以定下来之后就不再改判 ——
     * 手指抖回去不该把上滑变成下滑。
     */
    private static final int SWIPE_NONE = 0;
    private static final int SWIPE_UP = 1;
    private static final int SWIPE_DOWN = 2;

    /**
     * 判成上滑 / 下滑要推出的距离，按**键高的比例**算。
     *
     * 原来是 0.35。用户反馈打字时手指抬起较慢也会被判成上滑，于是意外打出一串
     * 符号（抬手指的时候触摸质心会往上跳一点，这一跳越过阈值就锁成上滑了）。
     * 把比例提到 0.42，相当于灵敏度下调两成：手抖那一下够不着了，真的要滑还是一样滑。
     *
     * 语音时"上滑取消"用的也是这个阈值，跟着一起变。
     */
    static final float SWIPE_THRESHOLD_RATIO = 0.42f;

    /** 切到数字页 / 符号页 / 字母页。 */
    private static final int CODE_PAGE_NUMBERS = -6;
    private static final int CODE_PAGE_SYMBOLS = -7;
    private static final int CODE_PAGE_LETTERS = -8;
    /**
     * 网格页左侧 tab 的基址。
     *
     * tab 需要知道自己是第几个，而动作码只有一个整数可用，所以用
     * {@code CODE_GRID_TAB - 下标} 来编码：比这个基址还小的码一律当成 tab。
     */
    private static final int CODE_GRID_TAB = -200;

    /** 键盘当前摆的是哪一页。 */
    public static final int PAGE_LETTERS = 0;
    /**
     * 数字 + 符号。
     *
     * 它们合在一页里：左边一列 tab（数字 / 最近 / 各种符号分类），右边是按格排的
     * 内容。做成上下两级（先进数字页、再按"符号"进符号页）的话，从数字跳到某个
     * 符号分类要点两次，回来又要再点两次。
     */
    public static final int PAGE_GRID = 1;

    /** 键盘上的键分属哪一块。 */
    private static final int AREA_MAIN = 0;
    private static final int AREA_TAB = 1;
    private static final int AREA_GRID = 2;
    /** 网格页右边那一列（加减等号、回键盘）。 */
    private static final int AREA_SIDE = 3;

    /** 引号键出的中文引号是分左右的，每次换了边要记着。见 {@link #quoteOutputOf}。 */
    private static final int QUOTE_NONE = 0;
    private static final int QUOTE_SINGLE = 1;
    private static final int QUOTE_DOUBLE = 2;

    /** 一行按键：标签 + 上滑字符 + 宽度权重 + 动作码。 */
    private static final class KeySpec {
        final String label;
        /** 上滑时输出的字符；null 表示这个键没有上滑动作。 */
        final String swipeLabel;
        /**
         * 下滑时输出的字符（**全角形**）；null 表示这个键没有下滑动作。
         *
         * 存全角形是为了让下滑和上滑共用同一套宽度规则：中文模式取半角、英文模式
         * 取全角（见 {@link #swipeDownOutputOf}），和上滑正好相反。破折号、省略号、
         * ￥ 这些没有半角对应的字符原样存着，两个模式下都一样；方括号、`@ # $ % & *`
         * 这些"全角本来就没人用"的也原样存半角。
         */
        final String downLabel;
        final float weight;
        final int code;
        /** 上滑触发的是动作而不是字符时，动作码写在这里；0 表示上滑就是出字符。 */
        final int swipeCode;
        /**
         * 这个键是个引号键，值是 {@link #QUOTE_SINGLE} 或 {@link #QUOTE_DOUBLE}。
         *
         * 引号特殊在**中文引号分左右**（「‘」和「’」是两个字符，不是同一个字符的
         * 两种宽度），一个下滑手势要给出一左一右交替，所以它的输出不是标签里那个
         * 死字符，得看上一次出的是哪一边。见 {@link #quoteOutputOf}。
         */
        final int quoteKind;
        /**
         * 英文模式下上滑换用的字符；null 表示"就出 {@link #swipeLabel}"。
         *
         * <p>只有 m 用得上：中文模式上滑「、」，英文模式上滑三个反引号（代码块
         * 围栏）。表里 {@link #swipeLabel} 存的必须是**半角** —— 全角 `｀` 不在
         * FULL_PUNCT 里，toHalfWidth 转不回来，英文模式会原样打出全角反引号。
         * 所以两个模式靠这个字段分开，而不是靠"中文存全角"那套宽度规则。
         */
        final String swipeEnglish;
        /**
         * 英文模式下换用的主字符；null 表示只做"全角转半角"。
         *
         * 需要它的原因：中文的「。」转半角就是「.」，而底排本来就有一个「.」键
         * （上滑出感叹号）—— 两个键会一模一样。所以「。」在英文模式下让位给
         * 反引号，底排于是成为 `, _ / .` 加一个反引号。
         *
         * 只有主字符需要这个口子。上滑一律走"全角转半角"（见 {@link #swipeOutputOf}）：
         * 问号、冒号、分号、括号的中文形在英文模式下正好都该出半角，没有哪个键的
         * 上滑需要换成别的字符。
         */
        final String englishLabel;
        /**
         * 英文模式下下滑换用的内容；null 表示"就出 {@link #downLabel}"。
         *
         * <p>只有 m 用得上：中文模式下它本来就没下滑，英文模式下滑给管道符 `|`。
         * 这里留着的意义是"两个模式下的下滑不是同一个字符"时有个口子，
         * 别把宽度规则硬套进去。
         */
        final String downEnglish;

        KeySpec(String label, String swipeLabel, String downLabel, float weight, int code,
                int swipeCode, String englishLabel, int quoteKind, String downEnglish,
                String swipeEnglish) {
            this.label = label;
            this.swipeLabel = swipeLabel;
            this.downLabel = downLabel;
            this.weight = weight;
            this.code = code;
            this.swipeCode = swipeCode;
            this.englishLabel = englishLabel;
            this.quoteKind = quoteKind;
            this.downEnglish = downEnglish;
            this.swipeEnglish = swipeEnglish;
        }

        KeySpec(String label, String swipeLabel, String downLabel, float weight, int code,
                int swipeCode, String englishLabel, int quoteKind) {
            this(label, swipeLabel, downLabel, weight, code, swipeCode, englishLabel, quoteKind,
                    null, null);
        }

        KeySpec(String label, String swipeLabel, String downLabel, float weight, int code,
                int swipeCode, String englishLabel) {
            this(label, swipeLabel, downLabel, weight, code, swipeCode, englishLabel, QUOTE_NONE);
        }

        KeySpec(String label, String swipeLabel, float weight, int code, int swipeCode,
                String englishLabel) {
            this(label, swipeLabel, null, weight, code, swipeCode, englishLabel);
        }

        KeySpec(String label, String swipeLabel, float weight, int code, int swipeCode) {
            this(label, swipeLabel, weight, code, swipeCode, null);
        }

        KeySpec(String label, String swipeLabel, float weight, int code) {
            this(label, swipeLabel, weight, code, 0);
        }

        KeySpec(String label, String swipeLabel, int code) {
            this(label, swipeLabel, 1f, code, 0);
        }

        KeySpec(String label, float weight, int code) {
            this(label, null, weight, code, 0);
        }

        KeySpec(String label, int code) {
            this(label, null, 1f, code, 0);
        }

        /**
         * 照抄一份，只加一个下滑字符。
         *
         * 下滑只有一部分键有，而且大多是"给已有的键补一层"。写成链式调用而不是往
         * 构造函数里再加一个参数：构造函数已经六个参数了，多一个 null 摆在那儿，
         * 满屏的键位表会变得没法读 —— 哪些键有下滑也看不出来。
         */
        KeySpec withDown(String down) {
            return new KeySpec(label, swipeLabel, down, weight, code, swipeCode, englishLabel,
                    quoteKind, downEnglish, swipeEnglish);
        }

        /**
         * 照抄一份，加一个下滑字符，并指定它在英文模式下的输出。
         *
         * 用于"两个模式下的下滑压根不是同一个字符"的键（见 {@link #downEnglish}）。
         */
        KeySpec withDown(String down, String downInEnglish) {
            return new KeySpec(label, swipeLabel, down, weight, code, swipeCode, englishLabel,
                    quoteKind, downInEnglish, swipeEnglish);
        }

        /**
         * 照抄一份，给英文模式换一个上滑字符（见 {@link #swipeEnglish}）。
         *
         * m 用：中文上滑「、」，英文上滑三个反引号。
         */
        KeySpec withSwipeInEnglish(String swipeInEnglish) {
            return new KeySpec(label, swipeLabel, downLabel, weight, code, swipeCode,
                    englishLabel, quoteKind, downEnglish, swipeInEnglish);
        }

        /** 照抄一份，标记成引号键（值为 {@link #QUOTE_SINGLE} 或 {@link #QUOTE_DOUBLE}）。 */
        KeySpec withQuote(int kind) {
            return new KeySpec(label, swipeLabel, downLabel, weight, code, swipeCode,
                    englishLabel, kind, downEnglish, swipeEnglish);
        }

        /**
         * 照抄一份，只换宽度权重。
         *
         * 底排的宽度得照着**上一排**的字母键反推，静态表里写不出来
         * （见 {@link #bottomRowSpecs}），只能在布局的时候现造。
         */
        KeySpec withWeight(float newWeight) {
            return new KeySpec(label, swipeLabel, downLabel, newWeight, code, swipeCode,
                    englishLabel, quoteKind, downEnglish, swipeEnglish);
        }
    }

    /**
     * 字母页：主键盘。
     *
     * 键上最多有两层"滑"：往上推出 {@code swipeLabel}（提示画在**右上角**），
     * 往下拉出 {@code downLabel}（提示画在**右下角**）。两者互不打扰 —— 位置本身
     * 就说明了该往哪边滑。
     *
     * 两层之间是"同一个字符的两种宽度"：中文模式下上滑全角、下滑半角，英文反过来。
     *
     * **但有一批字符只有半角**：`@ # $ % & * + - = \`。它们是打密码、写代码、
     * 填命令行要用的，中文模式下换成全角，密码就输了也进不去 —— 而全角半角在手机上
     * 长得太像，用户看不出问题出在哪。所以这些字符两个模式都是半角，也没有下滑。
     *
     * 引号是另一个特例，但不是"少一层"而是"换一边"：中文引号分左右，
     * 两个手势给的是 {@code ‘ ’} / {@code “ ”} 一左一右交替，见 {@link #quoteOutputOf}。
     */
    private static final KeySpec[][] LETTERS_LAYOUT = {
            {
                    new KeySpec("q", "1", 'q'), new KeySpec("w", "2", 'w'),
                    new KeySpec("e", "3", 'e'), new KeySpec("r", "4", 'r'),
                    new KeySpec("t", "5", 't'), new KeySpec("y", "6", 'y'),
                    // 7 和 8 的下滑给花括号：写代码、填模板要用，而花括号在符号页
                    // 里还要再翻一层。和方括号一样两个模式都是半角 —— 全角花括号
                    // 没人用，换成全角反而敲不出想要的那个字符。
                    new KeySpec("u", "7", 'u').withDown("{"),
                    new KeySpec("i", "8", 'i').withDown("}"),
                    // o 和 p 的上滑是 9 和 0（这一排要保持数字），方括号放到下滑那一层：
                    // 数字有整页可打，方括号只有在符号页深处才找得到，让更需要手的那个
                    // 占着字母排。
                    //
                    // 方括号**两个模式都是半角**，和 @ # $ % & * + - = \ 同一类：
                    // 写代码、填命令行要用的东西，全角方括号压根用不到。
                    new KeySpec("o", "9", 'o').withDown("["),
                    new KeySpec("p", "0", 'p').withDown("]"),
            },
            {
                    // a 和 l 加宽 1.3 倍。它们在小指最外侧，又挨着屏幕边缘，
                    // 标准宽度下最容易点偏 —— 而点偏的代价是整整一个字母。
                    //
                    // 上滑这一排是「～@#$%&*（）」，正好九个符号对九个键。
                    // 除了 ～ （ ） 是中文标点，其余都是半角 ASCII —— 见类头那段说明。
                    new KeySpec("a", "～", 1.3f, 'a').withDown("～"),
                    // s 的下滑是反引号（Markdown 的行内代码、命令行里的 $(...)）。
                    // 它原来是半角 ASCII，两个模式都该给反引号，所以**不配下滑列**：
                    // 半角形在中文模式下经 toHalfWidth 之后原样就是 `，换成全角反而
                    // 打不出想要的那个字符 —— 和方括号、@ # $ % & 同一类。
                    new KeySpec("s", "@", 's').withDown("`"),
                    new KeySpec("d", "#", 'd'),
                    // $ 和 % 两个键的下滑给的不是"另一个宽度"，而是中文里真正会打的
                    // 那两个字符：人民币号和省略号。它们猜不出来，所以键角上要写出来。
                    new KeySpec("f", "$", 'f').withDown("￥"),
                    new KeySpec("g", "%", 'g').withDown("……"),
                    // 下滑补的是中文排版里真正会用的那个字符 —— 中英两档都用「——」，
                    // 它没有半角形，所以两个模式下都一样。
                    new KeySpec("h", "&", 'h').withDown("——"),
                    // * 同理，下滑给 ^（上标）
                    new KeySpec("j", "*", 'j').withDown("^"),
                    new KeySpec("k", "（", 'k').withDown("（"),
                    new KeySpec("l", "）", 1.3f, 'l').withDown("）"),
            },
            {
                    // 大小写切换收成和字母键一样宽（它按得远不如字母频繁），
                    // 让出来的宽度全给退格 —— 退格要长按连发，而且点偏的代价是删错字，
                    // 是最该宽的那一个。
                    new KeySpec("⇧", 1.0f, CODE_SHIFT),
                    // 上滑这一排是「+-'"：；、」，七个符号对七个键
                    // （m 例外：英文模式下它的上滑换成三个反引号，见下面那条）
                    // 等号原来占着底排一格，现在挪到 z 的下滑（同 h 上的下划线）
                    new KeySpec("z", "+", 'z').withDown("="),
                    // 下划线从底排那一格搬到了 x 的下滑。它是打密码、写代码要用的
                    // 半角 ASCII，两个模式下都一样，不给全角形。
                    new KeySpec("x", "-", 'x').withDown("_"),
                    // 引号：中文那对分左右，两个手势交替给「‘ ’」/「“ ”」；
                    // 半角那一个在另一个方向。标签里写的是左引号，只为让"两张表、
                    // 有没有另一个宽度"那几条扫描测试能按普通键处理它。
                    new KeySpec("c", "‘", 'c').withDown("‘")
                            .withQuote(QUOTE_SINGLE),
                    new KeySpec("v", "“", 'v').withDown("“")
                            .withQuote(QUOTE_DOUBLE),
                    new KeySpec("b", "：", 'b').withDown("："),
                    new KeySpec("n", "；", 'n').withDown("；"),
                    // m：中文模式上滑「、」、下滑 `|`。英文模式更特殊 ——
                    // **上滑三个反引号**（代码块围栏），下滑还是一个 `|`。
                    //
                    // 上下两层都要单独给英文一个值，走 KeySpec 的两个口子
                    // （swipeEnglish / downEnglish）。不能靠"表里存全角、英文转半角"
                    // 那套：全角 `｀` 不在 FULL_PUNCT 里，toHalfWidth 转不回来，
                    // 英文模式会原样打出全角反引号（那条"上滑字符要么是半角要么
                    // 进过全角表"的测试就是这么拦下来的）。
                    new KeySpec("m", "、", 'm').withDown("|", "|")
                            .withSwipeInEnglish("```"),
                    new KeySpec("⌫", 1.6f, CODE_BACKSPACE),
            },
            {
                    // 底排：空白、中/英、逗号、空格、斜杠、点号、句号、回车。
                    //
                    // 注意：**这一排的权重表里写多少都不作数**。别的排是"行内按权重
                    // 分"，这一排要的是"和外一排的键一样宽" —— 逗号、符号键和中/英
                    // 都跟上一排的字母键对齐，空格比它宽一点点，剩下的全给回车。
                    // 真正生效的是 bottomRowSpecs()，它按上一排的字母键反推像素宽。
                    //
                    // 最左边是**空白占位键**（见 CODE_BLANK）：键面上没有字符，按下去
                    // 什么都不做，也没有上滑 —— 它只负责占住这一格，让整排宽度齐整。
                    new KeySpec("", 1f, CODE_BLANK),
                    new KeySpec("中/英", 1f, CODE_LANGUAGE),
                    // 逗号：按下去出「，」（英文模式转半角「,」），**上滑开数字/符号页**。
                    // 那是从字母键盘进数字/符号页的唯一入口，丢了这个键盘就够不到数字。
                    // 下滑补的是它的半角形 —— 中文模式下滑正好出「,」，和别的键一致。
                    new KeySpec("，", "123", 1f, 0, CODE_PAGE_NUMBERS).withDown("，"),
                    new KeySpec("空格", 1f, CODE_SPACE),
                    // 斜杠键，上滑是反斜杠（同上）
                    new KeySpec("/", "\\", 1f, 0),
                    // 点号键，上滑是感叹号。以前这里写的是半角「!」，
                    // 于是中文模式下整个键盘上找不到一个「！」
                    new KeySpec(".", "！", 1f, 0).withDown("！"),
                    // 句号键，上滑是问号。
                    // 英文模式下主字符换用反引号 —— 因为「。」转半角就是「.」，
                    // 而左边已经有一个「.」键了，两个键一模一样没意义。
                    // 上滑不另配：英文模式下「？」自己会转成半角的「?」，
                    // 位置和中文模式完全一致。
                    new KeySpec("。", "？", 1f, 0, 0, "`").withDown("？"),
                    new KeySpec("↵", 1f, CODE_ENTER),
            },
    };

    /**
     * 网格页左侧的 tab。
     *
     * 头两个是「数字」和「最近」，后面才是各个符号分类 —— "数字键盘和符号分类放到
     * 同一个操作层级"就是这个意思：它们都是这一列里平级的选项，而不是"先进数字页、
     * 再想办法找符号"。
     *
     * 这里没有"回字母页"那一项：出口挪到右边那一列的最后一格了，不用在一列
     * 可滚动的选项里翻找。
     *
     * 名字都压在两个字以内：这一列被收窄到了 144 像素（屏宽的 13%），四个字排不下，
     * 绘制时会被自动压成很小的一号字。所以「中文符号」「英文符号」在这儿的标签是
     * 「中文」「英文」—— 在符号面板这个上下文里，不会跟输入模式的中英切换搞混。
     */
    private static final String[] GRID_TABS = {
            "数字", "最近", "常用", "中文", "英文",
            "括号", "数学", "货币", "箭头", "序号", "特殊",
            "平假", "片假", "希腊", "希俄", "拉丁", "罗马",
    };

    /** 网格页最下面那一排：空格、删除、回键盘。只有符号屏才有它。 */
    private static final String[] GRID_FUNCTION_LABELS = {"空格", "⌫", "回键盘"};
    private static final int[] GRID_FUNCTION_CODES = {
            CODE_SPACE, CODE_BACKSPACE, CODE_PAGE_LETTERS,
    };
    private static final float[] GRID_FUNCTION_WEIGHTS = {3f, 1.5f, 1.5f};

    /**
     * 数字屏右边那一列：加减等号，外加一个回键盘 —— 一行一个。
     *
     * 加减等号直接用字符码当动作码：它们不走拼音，和九宫格里的数字是同一条路。
     *
     * **只有数字屏才有这一列。** 数字屏底下不挂功能排（九宫格自带退格就够了），
     * 没有这一列就没有回字母页的路。符号屏底下本来就挂着一排
     * （空格/删除/回键盘），再摆一列就是同一屏上两个「回键盘」。
     */
    private static final String[] GRID_SIDE_LABELS = {"+", "-", "=", "回键盘"};
    private static final int[] GRID_SIDE_CODES = {'+', '-', '=', CODE_PAGE_LETTERS};

    /** 数字 tab 的内容：九宫格。 */
    private static final KeySpec[] NUMBER_GRID = {
            new KeySpec("1", '1'), new KeySpec("2", '2'), new KeySpec("3", '3'),
            new KeySpec("4", '4'), new KeySpec("5", '5'), new KeySpec("6", '6'),
            new KeySpec("7", '7'), new KeySpec("8", '8'), new KeySpec("9", '9'),
            new KeySpec(".", 0), new KeySpec("0", '0'), new KeySpec("⌫", CODE_BACKSPACE),
    };
    /** 九宫格三列，符号一格五个。 */
    private static final int NUMBER_COLUMNS = 3;
    private static final int SYMBOL_COLUMNS = 5;
    /**
     * 网格页一共几行 —— 和别的页一样四行，切页时键盘高度不跳。
     *
     * 注意这四行里头，数字屏整屏都是格子；符号屏的**最后一排**要留给空格和删除，
     * 所以只剩三行给符号。
     */
    private static final int GRID_CONTENT_ROWS = 4;
    /** 「最近」那个 tab 最多记多少个符号。 */
    private static final int MAX_RECENT_SYMBOLS = 40;

    /**
     * 符号页的内容，一个分类一行五个。数目不必一样：中文是二十个铺四行，
     * 英文是三十二个（整套 ASCII 标点）铺七行，滚一下就能看全。
     *
     * 分类的切法照着百度输入法那个符号面板：先分**中英文**，再按用途分
     * （括号、数学、货币、箭头、序号、特殊）。
     *
     * 「常用」和「中文」看着像，其实切的角度不同：常用是"日常最高频的混排那一批"，
     * 中文是"中文排版里一整套全角标点"，收得比常用更全（右侧的 `】` 之类只有在这里
     * 才找得到）。分类之间本来就允许重叠 —— 同一个符号从哪个入口进去都能拿到，
     * 比"只此一处"好找。
     *
     * 「英文」补的是真正缺的那一块：全套半角 ASCII 标点。以前想在中文模式下打一个
     * `~` 或者 `{`，只能先把输入法整个切到英文模式，再从字母键的上滑里去找。
     */
    private static final String[][] SYMBOL_CATEGORIES = {
            {
                    // 常用：日常最高频的那一批，**外加写代码最常用的那几个 ASCII**。
                    //
                    // 加分的那一段是给"中文状态下写代码"用的：打括号、下划线、管道、
                    // 反引号时最不想做的事是先切英文模式、再去符号页翻分类。
                    // 中文标点保持原样在最前面，代码符号排在它们后面 —— 用这个输入法
                    // 的人绝大多数时候还是在打字，不是写代码。
                    "，", "。", "、", "；", "：", "？", "！", "…", "—", "～",
                    "·", "“", "”", "‘", "’", "（", "）", "《", "》", "【",
                    "】", "「", "」", "『", "』", "〈", "〉", "〔", "〕", "——",
                    "(", ")", "[", "]", "{", "}", "<", ">",
                    "`", "|", "\\", "/", "~", "^", "=", "+", "-", "*",
                    "&", "%", "#", "@", "!", "$", "_", "'", "\"",
            },
            {
                    // 中文：一整套全角标点。比「常用」多出收尾的那几个和竖排那几组
                    "，", "。", "、", "；", "：", "？", "！", "…", "—", "～",
                    "·", "“", "”", "‘", "’", "（", "）", "《", "》", "【",
                    "】", "「", "」", "『", "』", "〈", "〉", "〔", "〕", "〖",
                    "〗", "〘", "〙", "〚", "〛", "﹏", "﹋", "﹌", "｡", "｢",
                    "｣", "〝", "〞", "〜",
            },
            {
                    // 英文：整套半角 ASCII 标点，按码位排，找起来有规律
                    "!", "\"", "#", "$", "%", "&", "'", "(", ")", "*",
                    "+", ",", "-", ".", "/", ":", ";", "<", "=", ">",
                    "?", "@", "[", "\\", "]", "^", "_", "`", "{", "|",
                    "}", "~",
            },
            {
                    // 括号：每一对的两个都摆出来，外加几组全角/半角宽括号
                    "（", "）", "《", "》", "【", "】", "「", "」", "『", "』",
                    "〈", "〉", "〔", "〕", "〖", "〗", "〘", "〙", "〚", "〛",
                    "｛", "｝", "［", "］", "｟", "｠", "﹙", "﹚", "﹛", "﹜",
                    "﹝", "﹞", "｢", "｣", "<", ">",
            },
            {
                    // 数学：运算符、集合、几何、逻辑
                    "＋", "－", "×", "÷", "＝", "≠", "≈", "≤", "≥", "±",
                    "∞", "∑", "∏", "√", "∫", "∴", "∵", "∈", "∉", "∪",
                    "∩", "⊂", "⊃", "⊆", "⊇", "∅", "∝", "∠", "⊥", "∥",
                    "≌", "≒", "≡", "≦", "≧", "⊕", "⊗", "⊙", "∂", "∇",
                    "∧", "∨", "¬", "∀", "∃", "≅", "∽", "∬", "∮", "‰",
            },
            {
                    "￥", "＄", "€", "£", "₩", "₽", "¢", "₪", "₫", "₴",
                    "₦", "₱", "฿", "₭", "₮", "₲", "₸", "₺", "₼", "₾",
                    "₡", "₥", "₨", "₣", "₤", "₧", "₯", "₰", "₳", "₵",
            },
            {
                    // 箭头：四向、斜向、双向、粗箭头、长箭头
                    "←", "→", "↑", "↓", "↔", "↕", "⇐", "⇒", "⇔", "⇧",
                    "⇩", "⇦", "⇨", "↗", "↘", "↙", "↖", "↩", "↪", "↻",
                    "↺", "⇄", "⇅", "⇆", "⇇", "⇉", "⇊", "⇋", "⇌", "⇕",
                    "⇖", "⇗", "⇘", "⇙", "⟵", "⟶", "⟷", "⟸", "⟹", "⟺",
            },
            {
                    // 序号：圈号、括号号、点号、汉字序号
                    "①", "②", "③", "④", "⑤", "⑥", "⑦", "⑧", "⑨", "⑩",
                    "⑪", "⑫", "⑬", "⑭", "⑮", "⑯", "⑰", "⑱", "⑲", "⑳",
                    "⑴", "⑵", "⑶", "⑷", "⑸", "⑹", "⑺", "⑻", "⑼", "⑽",
                    "⒈", "⒉", "⒊", "⒋", "⒌", "⒍", "⒎", "⒏", "⒐", "⒑",
                    "㈠", "㈡", "㈢", "㈣", "㈤", "㈥", "㈦", "㈧", "㈨", "㈩",
            },
            {
                    // 特殊：星形、图形、音乐、天气、标点符号
                    "※", "★", "☆", "♥", "♦", "♣", "♠", "♂", "♀", "℃",
                    "°", "§", "¶", "©", "®", "™", "✓", "✗", "✚", "✖",
                    "✦", "✧", "❀", "❁", "✿", "☀", "☁", "☂", "☃", "☄",
                    "☎", "☏", "☑", "☒", "☺", "☻", "♨", "♩", "♪", "♫",
                    "♬", "♭", "♮", "♯", "⚠", "⚡", "⛄", "⛅", "⌘", "⌫",
            },
            {
                    // 平假名：五十音按行排（あかさたなはまやらわ），最后补几个小的和
                    // 浊音里最常用的那几个 —— 打日文名、引用原文用得上，不做整套
                    // 浊音/拗音（那要再开一屏，还不如去切日文输入法）。
                    "あ", "い", "う", "え", "お", "か", "き", "く", "け", "こ",
                    "さ", "し", "す", "せ", "そ", "た", "ち", "つ", "て", "と",
                    "な", "に", "ぬ", "ね", "の", "は", "ひ", "ふ", "へ", "ほ",
                    "ま", "み", "む", "め", "も", "や", "ゆ", "よ",
                    "ら", "り", "る", "れ", "ろ", "わ", "を", "ん",
                    "が", "ぎ", "ぐ", "げ", "ご", "ざ", "じ", "ず", "ぜ", "ぞ",
                    "だ", "で", "ど", "ば", "び", "ぶ", "べ", "ぼ",
                    "ぱ", "ぴ", "ぷ", "ぺ", "ぽ", "っ", "ゃ", "ゅ", "ょ", "ー",
            },
            {
                    // 片假名：同上，五十音 + 常用的浊音/小字。外来语里最常用的
                    // 那几个长音符、促音放在最后。
                    "ア", "イ", "ウ", "エ", "オ", "カ", "キ", "ク", "ケ", "コ",
                    "サ", "シ", "ス", "セ", "ソ", "タ", "チ", "ツ", "テ", "ト",
                    "ナ", "ニ", "ヌ", "ネ", "ノ", "ハ", "ヒ", "フ", "ヘ", "ホ",
                    "マ", "ミ", "ム", "メ", "モ", "ヤ", "ユ", "ヨ",
                    "ラ", "リ", "ル", "レ", "ロ", "ワ", "ヲ", "ン",
                    "ガ", "ギ", "グ", "ゲ", "ゴ", "ザ", "ジ", "ズ", "ゼ", "ゾ",
                    "ダ", "デ", "ド", "バ", "ビ", "ブ", "ベ", "ボ",
                    "パ", "ピ", "プ", "ペ", "ポ", "ッ", "ャ", "ュ", "ョ", "ー",
            },
            {
                    // 希腊字母：小写在前、大写在后，按字母表顺序，24 个一组。
                    "α", "β", "γ", "δ", "ε", "ζ", "η", "θ", "ι", "κ",
                    "λ", "μ", "ν", "ξ", "ο", "π", "ρ", "σ", "τ", "υ",
                    "φ", "χ", "ψ", "ω",
                    "Α", "Β", "Γ", "Δ", "Ε", "Ζ", "Η", "Θ", "Ι", "Κ",
                    "Λ", "Μ", "Ν", "Ξ", "Ο", "Π", "Ρ", "Σ", "Τ", "Υ",
                    "Φ", "Χ", "Ψ", "Ω",
                    "ς", "ϑ", "ϕ", "ϖ", "ϱ", "ϵ",
            },
            {
                    // 希俄：西里尔字母（俄文用的那套），大写在前、小写在后。
                    "А", "Б", "В", "Г", "Д", "Е", "Ё", "Ж", "З", "И",
                    "Й", "К", "Л", "М", "Н", "О", "П", "Р", "С", "Т",
                    "У", "Ф", "Х", "Ц", "Ч", "Ш", "Щ", "Ъ", "Ы", "Ь",
                    "Э", "Ю", "Я",
                    "а", "б", "в", "г", "д", "е", "ё", "ж", "з", "и",
                    "й", "к", "л", "м", "н", "о", "п", "р", "с", "т",
                    "у", "ф", "х", "ц", "ч", "ш", "щ", "ъ", "ы", "ь",
                    "э", "ю", "я",
            },
            {
                    // 拉丁：带变音符号的那些，按常见语言分组（法/德/北欧/中欧/其他）。
                    "À", "Á", "Â", "Ã", "Ä", "Å", "Æ", "Ç", "È", "É",
                    "Ê", "Ë", "Ì", "Í", "Î", "Ï", "Ð", "Ñ", "Ò", "Ó",
                    "Ô", "Õ", "Ö", "Ø", "Ù", "Ú", "Û", "Ü", "Ý", "Þ",
                    "ß", "à", "á", "â", "ã", "ä", "å", "æ", "ç", "è",
                    "é", "ê", "ë", "ì", "í", "î", "ï", "ð", "ñ", "ò",
                    "ó", "ô", "õ", "ö", "ø", "ù", "ú", "û", "ü", "ý",
                    "þ", "ÿ", "Ā", "ā", "Č", "č", "Đ", "đ", "Ē", "ē",
                    "Ğ", "ğ", "İ", "ı", "Ł", "ł", "Ń", "ń", "Ō", "ō",
                    "Œ", "œ", "Ř", "ř", "Ś", "ś", "Ş", "ş", "Š", "š",
                    "Ū", "ū", "Ÿ", "Ź", "ź", "Ż", "ż", "Ž", "ž",
            },
            {
                    // 罗马数字：大写 1–12 和小写 1–12，再加几个复用的组合写法。
                    "Ⅰ", "Ⅱ", "Ⅲ", "Ⅳ", "Ⅴ", "Ⅵ", "Ⅶ", "Ⅷ", "Ⅸ", "Ⅹ",
                    "Ⅺ", "Ⅻ", "Ⅼ", "Ⅽ", "Ⅾ", "Ⅿ",
                    "ⅰ", "ⅱ", "ⅲ", "ⅳ", "ⅴ", "ⅵ", "ⅶ", "ⅷ", "ⅸ", "ⅹ",
                    "ⅺ", "ⅻ", "Ⅼ", "Ⅽ", "Ⅾ", "Ⅿ",
            },
    };

    /** 第 index 个符号分类里摆了几个符号（测试用：防止某个分类又瘦回一屏）。 */
    static int symbolCategorySizeForTest(int index) {
        return SYMBOL_CATEGORIES[index].length;
    }

    /** 第 index 个分类里都有哪些符号，拼成一个串（测试用：断言某个符号收没收进来）。 */
    static String symbolCategoryForTest(int index) {
        return String.join("", SYMBOL_CATEGORIES[index]);
    }

    /**
     * 按 tab 名字取分类内容；名字对不上返回空串。
     *
     * <p>测试和界面都靠名字找分类，不按下标 —— 分类是会加、会挪的（1.0.143 就在
     * 后面一口气加了六个语言分类），按下标写死的断言一加分类就全错位。
     */
    static String symbolCategoryNamedForTest(String tabName) {
        for (int i = 0; i < GRID_TABS.length; i++) {
            if (GRID_TABS[i].equals(tabName) && i >= FIRST_SYMBOL_TAB) {
                return String.join("", SYMBOL_CATEGORIES[i - FIRST_SYMBOL_TAB]);
            }
        }
        return "";
    }

    /** 第一个符号分类在 {@link #GRID_TABS} 里的下标（前面是数字和最近）。 */
    private static final int FIRST_SYMBOL_TAB = 2;

    /** 布局算好之后的一个按键。 */
    private static final class Key {
        /**
         * 普通键对应的那条规格；网格页里现造的键这里是 null。
         *
         * 留着它，是因为键面上的字并非一成不变 —— 中英切换要显示「中」还是「英」、
         * 大小写要显示 ⇧ 还是 ⇪，都得到绘制那一刻才算。之前把 label 在布局时就
         * 算死存进 Key，结果切换状态只 invalidate 不重新布局，键面上的字压根不刷新，
         * 用户当然"看不出现在是中文还是英文"。
         */
        final KeySpec spec;
        /** 基础文字。测试和无障碍描述用这个。 */
        final String label;
        final String swipeLabel;
        /** 下滑输出的**全角形**字符；null 表示这个键没有下滑。 */
        final String downLabel;
        final int code;
        /** 上滑触发的动作码；0 表示上滑就是出 swipeLabel 那个字符。 */
        final int swipeCode;
        /** 这个键属于哪一块：普通键、左侧 tab、还是右侧格子。 */
        final int area;
        final RectF bounds = new RectF();

        Key(KeySpec spec, int area) {
            this.spec = spec;
            this.label = spec.label;
            this.swipeLabel = spec.swipeLabel;
            this.downLabel = spec.downLabel;
            this.code = spec.code;
            this.swipeCode = spec.swipeCode;
            this.area = area;
        }

        /** 网格页里现造的键（tab、符号格子），文字是固定的。 */
        Key(String label, int code, int area) {
            this.spec = null;
            this.label = label;
            this.swipeLabel = null;
            this.downLabel = null;
            this.code = code;
            this.swipeCode = 0;
            this.area = area;
        }
    }

    private final Paint keyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** 铺底色用。悬浮键盘时底色是圆角的，得走 Path 不能用 drawColor。 */
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<Key> keys = new ArrayList<>();

    private ImeTheme theme = ImeTheme.of(ImeTheme.LIGHT);
    /** 键盘高度的缩放系数，由设置里的滑块给。 */
    private float heightScale = 1f;
    /**
     * 键盘最多占多高（像素），0 表示不限。
     *
     * 横屏要它：行高是按**宽度**推的（`width / 10 * 1.4`），横屏宽度是竖屏的两倍多，
     * 四行排下来直接把整屏占满 —— 上面那个输入框就看不见了。上层按"半屏"给一个
     * 上限，这里照着压住。
     */
    private int maxHeightPx;
    /** 拆到两边：一行从中间切开，左半靠左、右半靠右（横屏的左右手方案）。 */
    private boolean split;
    /** 下边两个角的圆角半径（dp）。悬浮键盘时用，0 表示直角。 */
    private int bottomRadiusDp;

    /**
     * 横屏时两端各要留出多宽（像素）。0 表示不留。切横竖屏时由上层告诉它。
     *
     * 留的是**一个导航栏的厚度** —— 横屏时导航栏在屏幕的一侧，只有那一侧自然
     * 让出了空白，另一侧按键一直顶到屏幕边，看着是歪的。见 {@link #updateSideInsets}。
     */
    private int landscapeGutterPx;
    /** 实际算出来的左右内缩（像素）。摆键用它，见 {@link #updateSideInsets}。 */
    private int sideInsetLeft;
    private int sideInsetRight;

    private Listener listener;
    private boolean shifted;
    private boolean english;
    /** 当前摆的是哪一页。 */
    private int page = PAGE_LETTERS;
    /**
     * 当前这一页的行布局。
     *
     * 不每次现算，是因为网格页之外的三页都是固定的几张表，而 onMeasure 和 onDraw
     * 都会被调用不止一次。
     */
    private KeySpec[][] activeLayout = LETTERS_LAYOUT;

    // ---- 网格页（数字 + 符号）----

    /** 左侧那一列 tab，以及右侧那一片格子。分开存是因为它们的坐标算法不一样。 */
    private final List<Key> tabKeys = new ArrayList<>();
    private final List<Key> gridKeys = new ArrayList<>();
    /** 最下面那一排功能键。它们横跨整个宽度，单独放，免得和左边的 tab 区撞上。 */
    private final List<Key> functionKeys = new ArrayList<>();
    /** 右边那一列（加减等号、回键盘）。 */
    private final List<Key> sideKeys = new ArrayList<>();
    /** 当前选中的 tab：0 是数字，1 是最近，2 往后是各个符号分类。 */
    private int gridTab = 0;
    /** 两侧各自的纵向滚动偏移。 */
    private float tabScroll;
    private float gridScroll;
    /** 网格页这次触摸是不是已经变成滚动了。滚过就不算点选。 */
    private boolean gridScrolling;
    /** 中间那片内容区的左右边界，用来区分这次触摸落的是 tab、内容还是右边那一列。 */
    private float gridLeft;
    private float gridRight;
    /** 曾经输入过的符号，最近的在最前面。 */
    private final Deque<String> recentSymbols = new ArrayDeque<>();
    /**
     * 网格页那一次触摸按到的键。**只有网格页用这一份**（它是一张符号表，
     * 没有多指连打的需求，逻辑也复杂得多）；主键盘那三页用下面的 {@link #fingers}。
     */
    private Key downKey;
    /** 网格页手指当前所在（用来画高亮）。 */
    private Key pressedKey;
    private float rowHeight;
    private float keyGap;
    /**
     * 行与行之间的间隙。
     *
     * 默认跟 {@link #keyGap} 一样，横屏时按 {@link #rowGapScale} 收窄 —— 用户要的是
     * "每一排之间的间隙减为现在的一半"。**不能直接改 keyGap**：它是横竖共用的，
     * 改下去连按键的左右间隙也会跟着窄，那不是要改的东西。
     */
    private float rowGap;
    /** 行间距相对键间距的比例：竖屏 1，横屏 0.5（排与排之间的空隙正好减半）。 */
    private float rowGapScale = 1f;

    /**
     * 高低不对称：滑块位置，-1 最左、0 居中（完全平直）、1 最右。
     *
     * <p>往左边滑，左边那几排就被抬高加高；往右边滑，右边那几排。抬多少、
     * 高多少都由 {@link #tiltCurve} 算出来的权重乘上一个封顶的量。居中时
     * 权重全是 0，布局和平直时**逐像素一致**。
     */
    private float tiltShift;

    /** 每一排的键最多加高到原来的几倍。 */
    private static final float MAX_KEY_RATIO = 1.5f;
    /** 每一排下面那道缝最多加宽到原来的几倍。 */
    private static final float MAX_GAP_RATIO = 2f;

    /** 正在摆第几排、一共几排。 */
    private int currentRow;
    private int currentRowCount;

    /** 网格页那一次触摸：按下的位置和"往哪边推出了多远"，用来判断上滑 / 下滑。 */
    private float downY;
    /** 网格页那次手势已经判成了哪一边。见 {@link #SWIPE_NONE} 那几个常量。 */
    private int swipeDir = SWIPE_NONE;
    private float swipeThreshold;

    /**
     * 正按着键盘的手指，**按按下的先后顺序**排。
     *
     * 主键盘（字母、数字、符号三页）的每一次触摸都在这儿留一条记录。原来这些状态
     * 是单份的（就是上面那组字段），于是多指一起打字时，第二根手指按下来会把第一根的
     * 痕迹冲掉；更糟的是 `ACTION_POINTER_DOWN` 根本没接，直接落到 `default` 交给了
     * super —— **后按下的那个键完全不会触发**。用户报的就是这个：
     * "前一个按下还没抬起，下一个就按下，此时后一个按下的键并没有触发。"
     *
     * 列表有序这一点本身就是"先按下的先触发"的依据：新手指按下来时先把已有的手指
     * 各自结算掉（见 {@link #settlePendingFingers}），新手指再排队进场。
     */
    private final List<Finger> fingers = new ArrayList<>();

    /**
     * 一根手指从按下到抬起的全部状态。
     *
     * 为什么不能所有手指共用一份：每根手指按的键、从哪个高度按下去、有没有滑出去、
     * 有没有开始连发，全是各管各的。混在一起就会出现"第二根手指把第一根的高亮顶掉"、
     * "松手时拿错了键"这两类问题。
     */
    private static final class Finger {
        /** 系统给的指针 id，用来在 MOVE / UP 里认出这是哪根手指。 */
        final int pointerId;
        /** 按下时按到的键。整段手势以它为参照，不跟着手指跑。 */
        Key downKey;
        /** 手指当前所在（用来画高亮）。 */
        Key pressedKey;
        /** 按下时的 y 坐标。 */
        float downY;
        /** 这次手势已经判成了哪一边。 */
        int swipeDir = SWIPE_NONE;
        /** 长按连发已经触发过 —— 松手时不再补那一下，否则每次都多删一个。 */
        boolean repeated;
        /** 已经结算过了（字已经出去）。无论是自己抬起的还是被后来的手指顶掉的。 */
        boolean settled;
        /** 这根手指的长按连发任务。 */
        Runnable repeatTask;
        /** 这根手指按的是空格、而且已经长按进了语音输入。 */
        boolean voiceActive;
        /** 语音状态下手指上滑超过了阈值 —— 这时候松手是取消，不上屏。 */
        boolean voiceCancelled;
        /** 这根手指的长按语音计时器。 */
        Runnable voiceTask;

        Finger(int pointerId) {
            this.pointerId = pointerId;
        }
    }

    /** 长按多久之后开始连续触发。 */
    private static final long REPEAT_START_DELAY_MS = 400L;
    /** 连续触发的间隔。 */
    private static final long REPEAT_INTERVAL_MS = 55L;
    /**
     * 空格按住多久之后进语音输入。
     *
     * 380ms 比退格的连发延迟（400ms）略短：退格连发一触发就会删字，等久一点更稳；
     * 语音只是开始录音，早一点没有副作用，跟手更重要。
     */
    private static final long VOICE_HOLD_DELAY_MS = 380L;

    private final Handler repeatHandler = new Handler(Looper.getMainLooper());

    public KeyboardView(Context context) {
        this(context, null);
    }

    public KeyboardView(Context context, AttributeSet attrs) {
        super(context, attrs);
        textPaint.setColor(theme.keyText);
        textPaint.setTextAlign(Paint.Align.CENTER);
        keyPaint.setStyle(Paint.Style.FILL);
        setFocusable(true);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** 换配色。整套界面自己画，所以换主题只要重画一次。 */
    public void setTheme(ImeTheme theme) {
        this.theme = theme == null ? ImeTheme.of(ImeTheme.LIGHT) : theme;
        textPaint.setColor(this.theme.keyText);
        invalidate();
        requestLayout();
    }

    public ImeTheme theme() {
        return theme;
    }

    /**
     * 键盘高度系数。高度是按宽度推出来的，这里乘一下就能整体长高长矮。
     * 改了要重新测量，不然只有下一次布局才生效。
     */
    public void setHeightScale(float scale) {
        float bounded = KeyboardMetrics.sanitize(scale);
        if (Math.abs(bounded - heightScale) < 0.001f) {
            return;
        }
        heightScale = bounded;
        requestLayout();
        invalidate();
    }

    public float heightScale() {
        return heightScale;
    }

    /**
     * 这个宽度下键盘会占多高（像素）。
     *
     * 面板块要贴着键盘的高度摆（{@code PinyinInputMethod.PanelFrame}），所以高度
     * 不能只在 {@link #onMeasure} 里算完就扔。两份算法早晚会对不上，这里就是
     * 唯一的一份 —— onMeasure 自己也走这里。
     *
     * 宽度传 0 或者负数（布局还没跑）时返回 0，调用方自己去兜底。
     */
    public int heightForWidth(int width) {
        if (width <= 0) {
            return 0;
        }
        int rows = rowCount();
        return Math.round(rowHeightForWidth(width, rows) * rows);
    }

    /** 键盘总共几行。网格页是固定的，其余几页看当前这一页的表。 */
    private int rowCount() {
        return page == PAGE_GRID ? GRID_CONTENT_ROWS : activeLayout.length;
    }

    /**
     * 单行高度。
     *
     * 十列排下来每个键大约这么宽，行高取它的 1.4 倍，手指点得中；横屏压了总高
     * （{@link #setMaxHeightPx}）的时候按行数平分。
     */
    private float rowHeightForWidth(int width, int rows) {
        float height = width / 10f * 1.4f * heightScale;
        if (maxHeightPx > 0 && height * rows > maxHeightPx) {
            height = maxHeightPx / (float) rows;
        }
        return height;
    }

    /** 横屏时压住键盘总高（像素）；0 表示不限制。 */
    public void setMaxHeightPx(int px) {
        if (maxHeightPx == px) {
            return;
        }
        maxHeightPx = px;
        requestLayout();
        invalidate();
    }

    /**
     * 拆到两边。
     *
     * 只作用于字母页这几页（网格页是另一套布局算法，见 {@link #layoutGrid}）：
     * 数字和符号那几页是"一列 tab + 一片格子"，本来就不需要左右手分区。
     */
    public void setSplit(boolean split) {
        if (this.split == split) {
            return;
        }
        this.split = split;
        requestLayout();
        invalidate();
    }

    public boolean isSplit() {
        return split;
    }

    /**
     * 行与行之间的空隙按什么比例算：横屏传 0.5（排间距减半），竖屏传 1。
     *
     * 只动**纵向**的空隙，按键左右之间的 keyGap 一点不变 —— 用户要改的只是
     * "每一排之间的间隙"，横向跟着窄下去会让整排键挤在一起。
     */
    public void setRowGapScale(float scale) {
        if (rowGapScale == scale) {
            return;
        }
        rowGapScale = scale;
        requestLayout();
        invalidate();
    }

    /** 当前行间距相对键间距的比例，测试用。 */
    float rowGapScaleForTest() {
        return rowGapScale;
    }

    /** 摆好之后某一行键的纵向空隙，测试用来确认横屏确实窄了一半。 */
    float rowGapForTest() {
        return rowGap;
    }

    /** 判成上滑 / 下滑要推出的距离（像素），测试用。 */
    float swipeThresholdForTest() {
        return swipeThreshold;
    }

    /** 按键之间的横向空隙（行间距的参照物），测试用。 */
    float keyGapForTest() {
        return keyGap;
    }

    /** 下边两个角做成圆角（dp），悬浮键盘用；0 恢复直角。 */
    public void setBottomRadiusDp(int radiusDp) {
        if (bottomRadiusDp == radiusDp) {
            return;
        }
        bottomRadiusDp = radiusDp;
        invalidate();
    }

    public boolean isShifted() {
        return shifted;
    }

    public void setShifted(boolean shifted) {
        this.shifted = shifted;
        invalidate();
    }

    /** 英文模式下字母直接上屏，不做拼音。 */
    public void setEnglish(boolean english) {
        this.english = english;
        invalidate();
    }

    // --------------------------------------------------------- 尺寸 ----

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            width = getResources().getDisplayMetrics().widthPixels;
        }
        // 网格页和别的页一样四行
        int rows = rowCount();
        rowHeight = rowHeightForWidth(width, rows);
        keyGap = rowHeight * 0.09f;
        rowGap = keyGap * rowGapScale;
        swipeThreshold = rowHeight * SWIPE_THRESHOLD_RATIO;
        int height = page == PAGE_GRID
                ? Math.round(rowHeight * rows)
                : Math.round(stackedHeight());
        setMeasuredDimension(width, height);
        layoutKeys(width, height);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (rowHeight <= 0) {
            int rows = page == PAGE_GRID ? GRID_CONTENT_ROWS : activeLayout.length;
            float extra = page == PAGE_GRID ? 0f : tiltExtraHeight() * Math.abs(tiltShift);
            rowHeight = h / (rows + extra / Math.max(1f, rowHeight));
            keyGap = rowHeight * 0.09f;
            rowGap = keyGap * rowGapScale;
            swipeThreshold = rowHeight * SWIPE_THRESHOLD_RATIO;
        }
        updateSideInsets();
        layoutKeys(w, h);
        textPaint.setTextSize(rowHeight * 0.42f);
    }

    /** 横屏时两端各留多宽（像素）。0 表示不留。 */
    public void setLandscapeGutter(int px) {
        if (landscapeGutterPx == px) {
            return;
        }
        landscapeGutterPx = px;
        updateSideInsets();
    }

    /**
     * 按**屏幕**坐标算出左右各要内缩多少，好让按键在屏幕上左右对称。
     *
     * 为什么不干脆在窗口里左右各缩一份：不同机器对横屏导航栏的处理不一样 ——
     * 有的机器输入法窗口铺满整屏（导航栏盖在它上面），有的机器窗口会主动让开
     * 那一段。窗口要是已经让开了、我们再左右各缩一份，就变成一头一个 gutter、
     * 另一头两个，还是歪的。所以这里量的是"键盘离屏幕左右边缘各有多远"，各自
     * 补到 gutter 为止 —— 两种情况都会得到"视觉上两端各留一个 gutter"。
     */
    private void updateSideInsets() {
        int left = 0;
        int right = 0;
        if (landscapeGutterPx > 0 && getWidth() > 0) {
            int[] location = new int[2];
            getLocationOnScreen(location);
            DisplayMetrics metrics = getResources().getDisplayMetrics();
            // 横屏时屏幕的"宽"是长边
            int screenWidth = Math.max(metrics.widthPixels, metrics.heightPixels);
            int leftGap = Math.max(0, location[0]);
            int rightGap = Math.max(0, screenWidth - location[0] - getWidth());
            left = Math.max(0, landscapeGutterPx - leftGap);
            right = Math.max(0, landscapeGutterPx - rightGap);
        }
        if (left == sideInsetLeft && right == sideInsetRight) {
            return;
        }
        sideInsetLeft = left;
        sideInsetRight = right;
        if (getWidth() > 0) {
            layoutKeys(getWidth(), getHeight());
        }
        invalidate();
    }

    /** 按键区域左右各内缩了多少（像素）。给测试用。 */
    int sideInsetLeftForTest() {
        return sideInsetLeft;
    }

    int sideInsetRightForTest() {
        return sideInsetRight;
    }

    /**
     * 曲线：横向位置 {@code x}（0..1）处拿到多大的加高权重（0..1）。
     *
     * <p>往左滑时左边最高，权重从左边 1 平滑降到右边 0；往右滑反过来。
     * 用二次曲线，中间凹、两边陡 —— 这正是"键盘上边缘是一条下凹的弧"。
     * 返回值夹在 0 和 1 之间，所以拿它乘上任何封顶的量都不会越界。
     */
    private float tiltCurve(float x) {
        float t = Math.max(0f, Math.min(1f, x));
        float raw = tiltShift < 0f ? (1f - t) * (1f - t) : t * t;
        // 滑块越往边上推，这一侧的抬升越满；居中时全为 0
        return raw * Math.abs(tiltShift);
    }

    /**
     * 抬得最高的那一列（曲线权重 = 1）最上面那条边落在哪里。
     *
     * <p>就是逐层相加：从底排下沿往上，把每一排的高度、每一道缝加起来。结果
     * 是负数说明它顶出了键盘，需要整体下移这么多。
     */
    private float topmostLine() {
        if (tiltShift == 0f) {
            return rowGap;
        }
        int rows = activeLayout.length;
        float y = rows * rowHeight - rowGap;
        for (int r = rows - 1; r >= 0; r--) {
            float h = (r + 1) * rowHeight - rowGap - (r * rowHeight + rowGap);
            if (rowGrows(r)) {
                h += keyGrowMax();
            }
            y -= h;
            if (r > 0) {
                float g = rowGap * 2f;
                if (r == rows - 2 || r == rows - 3) {
                    g += gapGrowMax();
                }
                y -= g;
            }
        }
        return y;
    }

    /** 这一排的键最多能加高多少像素（滑块拉到底、权重满额时）。 */
    private float keyGrowMax() {
        return keyHeight() * (MAX_KEY_RATIO - 1f);
    }

    /** 这一排下面那道缝最多能加宽多少像素（滑块拉到底、权重满额时）。 */
    private float gapGrowMax() {
        return rowGap * 2f * (MAX_GAP_RATIO - 1f);
    }

    /**
     * 这一排参不参与加高。
     *
     * <p>用户口径：**只有 z 排和 a 排加高**。空格那排不加高（只被下面的
     * 加高顶上去），q 排也不加高（它坐在 a 排上面，跟着一起被顶上去）。
     *
     * @param r 排号，0 是最上面一排
     */
    private boolean rowGrows(int r) {
        int rows = activeLayout.length;
        return r == rows - 2 || r == rows - 3;
    }

    /** 一排按键的高度（不含上下留的缝）。 */
    private float keyHeight() {
        return rowHeight - rowGap * 2f;
    }

    /** 设置滑块位置：-1 最左、0 居中（平直）、1 最右。 */
    public void setTilt(float shift) {
        float bounded = Math.max(-1f, Math.min(1f, shift));
        if (Math.abs(bounded - tiltShift) < 0.001f) {
            return;
        }
        tiltShift = bounded;
        requestLayout();
        invalidate();
    }

    /** 当前滑块位置。 */
    public float tiltShift() {
        return tiltShift;
    }

    /**
     * 键盘整体要多高。
     *
     * <p>平直是 {@code rowHeight × rows}。拉开之后，抬得最高的那一列多长出来
     * 多少，键盘就长多少 —— 这里只加不缩，底边永远在最后一行下面。
     */
    private float tiltExtraHeight() {
        if (tiltShift == 0f) {
            return 0f;
        }
        // 抬得最高的那一列（曲线权重 = 1）：从底排往上累加，一共长出来多少。
        // 键盘高度就是这么加出来的 —— 底排底边不动，内容都是从它往上堆的。
        int rows = activeLayout.length;
        float extra = 0f;
        for (int r = rows - 1; r >= 0; r--) {
            if (rowGrows(r)) {
                extra += keyGrowMax();
            }
            if (r == rows - 2 || r == rows - 3) {
                extra += gapGrowMax();
            }
        }
        return extra;
    }

    private void layoutKeys(int width, int height) {
        keys.clear();
        tabKeys.clear();
        gridKeys.clear();
        functionKeys.clear();
        sideKeys.clear();
        if (page == PAGE_GRID) {
            layoutGrid(width, height);
            return;
        }
        // 两端留白之后，真正能摆键的是中间那一段
        int usable = Math.max(0, width - sideInsetLeft - sideInsetRight);
        currentRowCount = activeLayout.length;
        for (int r = 0; r < activeLayout.length; r++) {
            KeySpec[] row = activeLayout[r];
            currentRow = r;
            // 底排的宽度是照着它上面那一排反推的，不能直接用表里的权重
            if (r > 0 && r == activeLayout.length - 1) {
                row = bottomRowSpecs(row, activeLayout[r - 1], usable);
            }
            float top = r * rowHeight + rowGap;
            float bottom = (r + 1) * rowHeight - rowGap;
            layoutRow(row, top, bottom, width, r == activeLayout.length - 1);
        }
    }

    /**
     * 摆一行键。
     *
     * 铺满时按键的权重横向分完整宽度；拆到两边时从中间切开，左半靠左、右半靠右，
     * 中间留一道缝。
     *
     * 拆开的道理是**大拇指的行程**：横屏时屏幕有一千多像素宽，手指从边上够不到
     * 正中那一片（"t/y" 那一带）。拆开之后每一边各占半屏、各自贴着自己那边的
     * 屏幕边，拇指正好落上去 —— 中间那道缝就是两只手都够不着的那条。
     */
    private void layoutRow(KeySpec[] row, float top, float bottom, int width,
                           boolean bottomRow) {
        // 横屏两端各留一个导航栏厚度：留白之内不摆键，键盘的底色照旧铺满整条
        float left = sideInsetLeft;
        float usable = Math.max(0, width - sideInsetLeft - sideInsetRight);
        if (!split) {
            layoutGroup(row, 0, row.length, left, usable, top, bottom);
            return;
        }
        // 按权重切还是按个数切：字母排的键宽窄不一样（`a` `l` `⌫` 是加宽的），
        // 按权重切两半才一样宽；底排正相反 —— 回车把剩下的宽度全吃了，
        // 按权重切会把空格划到左边、回车划到右边还剩一堆零碎，按个数切才对得上
        // "左手管一半、右手管一半"。
        int cut = bottomRow ? (row.length + 1) / 2 : splitPoint(row);
        // 中间那道缝取屏宽的一小截。这不是"顺手留的间距"，是**够不着的那条带**：
        // 太窄（只是键缝的三倍）两个半边会贴到中间，拆分就白拆了。
        float gap = Math.max(keyGap * 3f, usable * SPLIT_GAP_RATIO);
        float halfWidth = (usable - gap) / 2f;
        layoutGroup(row, 0, cut, left, halfWidth, top, bottom);
        layoutGroup(row, cut, row.length, left + halfWidth + gap, halfWidth, top, bottom);
    }

    /** 中间那条"够不着的带"占屏宽的比例。 */
    private static final float SPLIT_GAP_RATIO = 0.08f;

    /**
     * 一行从第几个键切开：按累计权重找到"一半"落在哪儿。
     *
     * 按权重而不是按键数切，是因为有的键是加宽的（`a` `l` `⌫`），按键数切会让
     * 两半的宽度差一截。
     */
    private static int splitPoint(KeySpec[] row) {
        float total = 0f;
        for (KeySpec spec : row) {
            total += spec.weight;
        }
        float half = total / 2f;
        float acc = 0f;
        for (int i = 0; i < row.length - 1; i++) {
            acc += row[i].weight;
            if (acc >= half) {
                return i + 1;
            }
        }
        return row.length / 2;
    }

    /** 把 row 的 [from, to) 摆进 [left, left+groupWidth)。 */
    private void layoutGroup(KeySpec[] row, int from, int to, float left, float groupWidth,
                            float top, float bottom) {
        float totalWeight = 0f;
        for (int i = from; i < to; i++) {
            totalWeight += row[i].weight;
        }
        float usable = groupWidth - keyGap * ((to - from) + 1);
        float x = left + keyGap;
        for (int i = from; i < to; i++) {
            float w = usable * (row[i].weight / totalWeight);
            Key key = new Key(row[i], AREA_MAIN);
            // 这个键在横向上的位置（0..1），用它到曲线上取权重
            float t = (x + w / 2f - sideInsetLeft)
                    / Math.max(1f, getWidth() - sideInsetLeft - sideInsetRight);
            // 搭积木：这一列从最上面一排往下摞出来的每一排的上下沿
            float[] lines = stackLines(t);
            key.bounds.set(x, lines[currentRow * 2], x + w, lines[currentRow * 2 + 1]);
            keys.add(key);
            x += w + keyGap;
        }
    }

    /**
     * 第 {@code r} 排下面（含自己）累计被顶高了多高。
     *
     * <p>就是加法：从底排往上，把每一排自己加的高和它下面那道缝加的宽加起来。
     * 一排被加高了，它上面所有排就一起被顶上去 —— 和摞积木一样。
     *
     * @param r     要算的是第几排
     * @param g     这一排在当前位置的曲线权重
     * @param t     当前位置的横向比例（0..1）
     */
    /**
     * 搭积木：从最下面一排往上，算出每一排的上下沿。
     *
     * <p>用户的口径就是这个顺序 —— **先定每排自己的高度和它下面的间隔，再
     * 从最后面一排开始往上摞**。哪一排被加高了，它上面所有排就一起被顶上去，
     * 不需要谁去算"该抬多少"。
     *
     * @param t 这一列的横向比例（0..1），用来取曲线权重
     * @return 长度为 rows+1 的数组，下标 0 是最上面那排的上沿，下标 rows 是
     *         最下面那排的下沿
     */
    private float[] stackLines(float t) {
        int rows = activeLayout.length;
        float w = tiltCurve(t);
        float[] lines = new float[rows * 2];
        // **从最下面一排开始往上摞**：底排的下沿取键盘底边（键盘长高了，它就跟着
        // 坐在键盘底上；每排之间、每排自己的高度都从这个点往上量）
        float cursor = stackedHeight() - rowGap;
        for (int r = rows - 1; r >= 0; r--) {
            float h = (bottomOfRow(r) - topOfRow(r));
            if (rowGrows(r)) {
                h += keyGrowMax() * w;
            }
            lines[r * 2 + 1] = cursor;      // 这排的下沿
            lines[r * 2] = cursor - h;      // 这排的上沿
            // 往上走一排之前，跨过它下面那道缝
            float gap = rowGap * 2f;
            if (r == rows - 2 || r == rows - 3) {
                gap += gapGrowMax() * w;
            }
            cursor = cursor - h - gap;
        }
        return lines;
    }

    /**
     * 键盘总高：所有排的高度加上所有缝，取抬得最高的那一列。
     *
     * <p>这就是"累加出来的总高"，不是事先定死的数。
     */
    private float stackedHeight() {
        int rows = activeLayout.length;
        float amount = Math.abs(tiltShift);
        float h = rowGap;  // 顶上那道留白
        for (int r = 0; r < rows; r++) {
            h += (bottomOfRow(r) - topOfRow(r));
            if (rowGrows(r)) {
                h += keyGrowMax() * amount;
            }
            if (r < rows - 1) {
                h += rowGap * 2f;
                if (r == rows - 2 || r == rows - 3) {
                    h += gapGrowMax() * amount;
                }
            }
        }
        return h + rowGap;
    }

    /** 第 r 排平直时的上沿。 */
    private float topOfRow(int r) {
        return r * rowHeight + rowGap;
    }

    /** 第 r 排平直时的下沿。 */
    private float bottomOfRow(int r) {
        return (r + 1) * rowHeight - rowGap;
    }

    /**
     * 空格比一个普通字母键宽多少。
     *
     * 1.5625 = 1.25 × 1.25：先在"比字母键宽四分之一"上定下来，后来整体又加宽了
     * 四分之一 —— 早先那个宽度看着不像个空格键。加宽的宽度只能从回车身上出，
     * 因为这一排除了空格就只有回车拿的是"剩下的全部"。
     */
    private static final float SPACE_WIDTH_FACTOR = 1.5625f;
    /** 回车至少留这么宽，免得极窄的宽度下被挤没。 */
    private static final float ENTER_MIN_FACTOR = 1.2f;

    /**
     * 底排的宽度。
     *
     * 规则：五个符号键和中/英都跟**上一排的字母键**一样宽；空格宽
     * {@link #SPACE_WIDTH_FACTOR} 倍；剩下的全给回车。
     *
     * 实现上把"想要多少像素"直接当成权重用：行内分配是
     * {@code w = usable * (weight / totalWeight)}，只要这一排的权重之和等于
     * usable，分配出来的宽度就正好等于权重本身。于是这里不必去解比例方程，
     * 算出来的宽度是精确值而不是近似值 —— 键盘高度系数一改，比例会动，
     * 写死的权重表就对不上了。
     */
    private KeySpec[] bottomRowSpecs(KeySpec[] row, KeySpec[] above, int width) {
        float unit = unitWidth(above, width);
        float usable = width - keyGap * (row.length + 1);
        KeySpec[] out = new KeySpec[row.length];
        float used = 0f;
        for (int i = 0; i < row.length; i++) {
            KeySpec spec = row[i];
            float want;
            if (spec.code == CODE_ENTER) {
                // 回车占位，等别的都定下来之后再吃剩下的
                want = 0f;
            } else if (spec.code == CODE_SPACE) {
                want = unit * SPACE_WIDTH_FACTOR;
            } else {
                want = unit;
            }
            out[i] = spec.withWeight(want);
            used += want;
        }
        float enter = Math.max(usable - used, unit * ENTER_MIN_FACTOR);
        for (int i = 0; i < row.length; i++) {
            if (row[i].code == CODE_ENTER) {
                out[i] = row[i].withWeight(enter);
            }
        }
        return out;
    }

    /** 一行里"一个普通宽度的键"实际有多宽（权重 1.0 对应的像素宽）。 */
    private float unitWidth(KeySpec[] row, int width) {
        float total = 0f;
        for (KeySpec spec : row) {
            total += spec.weight;
        }
        return (width - keyGap * (row.length + 1)) / total;
    }

    // ----------------------------------------------------- 网格页的布局 ----

    /**
     * 网格页左侧 tab 那一列的宽度（数字屏右边那一列用的是同一个宽度）。
     *
     * 原来占屏宽的 20%，砍到它的 2/3：tab 上最多两个字，那点宽度有大半是空着的。
     * 省下来的宽度还给中间的内容区。
     */
    private float tabColumnWidth(int width) {
        return Math.min(width * 0.20f, rowHeight * 1.8f) * 2f / 3f;
    }

    /**
     * 有没有右边那一列。只有数字屏有（见 {@link #GRID_SIDE_LABELS}）。
     */
    private boolean hasSideColumn() {
        return gridTab == 0;
    }

    /**
     * 网格页的布局，两屏的骨架并不一样：
     *
     * <pre>
     * 数字屏   tab 列 | 三列九宫格 | 加减等号那一列
     * 符号屏   tab 列 | 三行符号（一格五个） | 底下还有一排空格/删除/回键盘
     * </pre>
     *
     * 这是两套结构，不是"同一套东西换个内容"：九宫格底下不挂功能排，得靠右边
     * 那一列回字母页；符号屏底下自带一排出口，就不需要右边那一列了。
     *
     * tab 列和中间那片都能纵向滚 —— tab 有十一个、四行装不下；"最近"用久了也会
     * 攒出几十个符号。滚动量直接加到 y 上，绘制的时候用 clipRect 裁掉露到框外的
     * 部分。右边那一列和最下面那一排都不滚。
     *
     * 数字屏的内容区是**以屏幕中线对称**的：左右两列一样宽、两侧留的 keyGap 也一样，
     * 所以九宫格铺满内容区就等于居中，不用再单独算偏移。
     */
    private void layoutGrid(int width, int height) {
        float tabWidth = tabColumnWidth(width);
        gridLeft = keyGap + tabWidth + keyGap;
        float sideWidth = hasSideColumn() ? tabWidth : 0f;
        gridRight = width - keyGap - (sideWidth > 0f ? sideWidth + keyGap : 0f);
        int columns = gridColumns();
        float cellWidth = (gridRight - gridLeft - keyGap * (columns - 1)) / columns;

        for (int i = 0; i < GRID_TABS.length; i++) {
            float top = i * rowHeight + rowGap - tabScroll;
            Key key = new Key(GRID_TABS[i], CODE_GRID_TAB - i, AREA_TAB);
            key.bounds.set(keyGap, top, keyGap + tabWidth, top + rowHeight - rowGap);
            tabKeys.add(key);
        }

        if (hasSideColumn()) {
            for (int i = 0; i < GRID_SIDE_LABELS.length; i++) {
                float top = i * rowHeight + rowGap;
                Key key = new Key(GRID_SIDE_LABELS[i], GRID_SIDE_CODES[i], AREA_SIDE);
                key.bounds.set(width - keyGap - sideWidth, top, width - keyGap,
                        top + rowHeight - rowGap);
                sideKeys.add(key);
            }
        }

        KeySpec[] items = gridItems();
        for (int i = 0; i < items.length; i++) {
            int column = i % columns;
            int row = i / columns;
            float left = gridLeft + column * (cellWidth + keyGap);
            float top = row * rowHeight + rowGap - gridScroll;
            Key key = new Key(items[i], AREA_GRID);
            key.bounds.set(left, top, left + cellWidth, top + rowHeight - rowGap);
            gridKeys.add(key);
        }

        if (!hasFunctionRow()) {
            return;
        }
        // 符号屏的最后一排：空格、删除、回键盘。它横跨整条内容区 ——
        // 符号屏没有右边那一列，回字母页就靠这一个出口
        float top = (GRID_CONTENT_ROWS - 1) * rowHeight + rowGap;
        float bottom = GRID_CONTENT_ROWS * rowHeight - rowGap;
        float totalWeight = 0f;
        for (float weight : GRID_FUNCTION_WEIGHTS) {
            totalWeight += weight;
        }
        float usable = gridRight - gridLeft
                - keyGap * (GRID_FUNCTION_LABELS.length - 1);
        float x = gridLeft;
        for (int i = 0; i < GRID_FUNCTION_LABELS.length; i++) {
            float w = usable * (GRID_FUNCTION_WEIGHTS[i] / totalWeight);
            Key key = new Key(GRID_FUNCTION_LABELS[i], GRID_FUNCTION_CODES[i], AREA_GRID);
            key.bounds.set(x, top, x + w, bottom);
            functionKeys.add(key);
            x += w + keyGap;
        }
    }

    /**
     * 有没有最下面那排功能键。
     *
     * 只有符号那几屏才有 —— 数字屏不需要：九宫格自己就带着退格，"回键盘"在
     * 数字屏上也没什么意义（用户多半是来输数字的）。这样数字和符号两件事就
     * 分得清清楚楚，而不是在整页底下挂一排两边共用的按钮。
     */
    private boolean hasFunctionRow() {
        return gridTab != 0;
    }

    /** 右侧内容区能露几行。符号屏要匀一行给功能键，所以只有三行。 */
    private int gridVisibleRows() {
        return hasFunctionRow() ? GRID_CONTENT_ROWS - 1 : GRID_CONTENT_ROWS;
    }

    /** 当前 tab 该摆什么。 */
    private KeySpec[] gridItems() {
        if (gridTab == 0) {
            return NUMBER_GRID;
        }
        if (gridTab == 1) {
            KeySpec[] items = new KeySpec[recentSymbols.size()];
            int i = 0;
            for (String symbol : recentSymbols) {
                items[i++] = new KeySpec(symbol, 0);
            }
            return items;
        }
        String[] symbols = SYMBOL_CATEGORIES[gridTab - 2];
        KeySpec[] items = new KeySpec[symbols.length];
        for (int i = 0; i < symbols.length; i++) {
            items[i] = new KeySpec(symbols[i], 0);
        }
        return items;
    }

    private int gridColumns() {
        return gridTab == 0 ? NUMBER_COLUMNS : SYMBOL_COLUMNS;
    }

    /** 内容总高超过可视高度多少；两侧各自算。 */
    private float tabScrollRange() {
        return Math.max(0f, GRID_TABS.length * rowHeight - GRID_CONTENT_ROWS * rowHeight);
    }

    private float gridScrollRange() {
        int rows = (gridItems().length + gridColumns() - 1) / gridColumns();
        return Math.max(0f, rows * rowHeight - gridVisibleRows() * rowHeight);
    }

    /** 记一个刚输入的符号，供「最近」那个 tab 用。 */
    private void rememberSymbol(String symbol) {
        if (symbol == null || symbol.isEmpty()) {
            return;
        }
        recentSymbols.remove(symbol);
        recentSymbols.addFirst(symbol);
        while (recentSymbols.size() > MAX_RECENT_SYMBOLS) {
            recentSymbols.removeLast();
        }
    }

    /**
     * 全角标点，和下面那行一一对应。
     *
     * **只收中文标点，不收"全角 ASCII 符号"。** `＠＃＄％＆＊＋－＝＼＇＂` 这些
     * 字符进过一次表，又拿出去了：它们是打密码、写代码、填命令行要用的，中文模式下
     * 换成全角，密码就输了也进不去 —— 而全角半角在手机上长得太像，用户看不出问题
     * 出在哪。所以 `@ # $ % & * + - = \` 两个模式都出半角，键面上也不给全角形。
     *
     * 顿号、省略号、破折号没进来 —— 它们是中文特有的，硬凑一个近似字符
     * （「、」变「\」之类）比不改还怪。
     *
     * 这张表是**上下两层滑动共用的**：上滑字符在中文模式下显示全角形、英文模式下
     * 转半角；下滑字符反过来。所以表里漏一个字符，那一对就有一边是错的。
     */
    private static final String FULL_PUNCT = "，。？！：；（）【】《》“”‘’～［］";
    private static final String HALF_PUNCT = ",.?!:;()[]<>\"\"''~[]";

    /** 把全角标点换成半角；表里没有的字符原样保留。 */
    private static String toHalfWidth(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            int index = FULL_PUNCT.indexOf(text.charAt(i));
            sb.append(index >= 0 ? HALF_PUNCT.charAt(index) : text.charAt(i));
        }
        return sb.toString();
    }

    /**
     * 全角转半角，给"扫一遍全部键位"的测试用（见 有半角对应的上滑字符都配了下滑）。
     *
     * 那几条测试要拿它推"这个上滑字符有没有另一个宽度"，而不是照着一份手写的
     * 名单去比对 —— 手写的名单漏一项，测试就跟着漏一项。
     */
    static String toHalfWidthForTest(String text) {
        return toHalfWidth(text);
    }

    /** 全角表原文，给"两张表必须一一对应"那条测试用。 */
    static String fullPunctForTest() {
        return FULL_PUNCT;
    }

    /** 半角表原文。 */
    static String halfPunctForTest() {
        return HALF_PUNCT;
    }

    /**
     * 这个字符在当前模式下实际该显示/打出什么。
     *
     * 英文模式把全角标点转成半角：英文里打「，」和「。」是说不通的，用户看到的
     * 键面也得和实际打出来的东西一致 —— 否则按下「，」打出「,」会很意外。
     */
    private String displayText(String text) {
        return english ? toHalfWidth(text) : text;
    }

    private String labelOf(KeySpec spec) {
        // 只有字母才跟着大小写变；数字和符号调 toUpperCase 没有意义
        if (spec.code >= 'a' && spec.code <= 'z' && shifted) {
            return spec.label.toUpperCase();
        }
        if (spec.code == CODE_SHIFT && shifted) {
            return "⇪";
        }
        if (spec.code == CODE_LANGUAGE) {
            // 显示的是"现在是什么"，不是"点了会变成什么" —— 后者每看一眼都得在
            // 脑子里绕一道弯，而且"中/英"三个字本身就两种都可能，等于没说
            return english ? "英" : "中";
        }
        if (english && spec.englishLabel != null) {
            return spec.englishLabel;
        }
        return displayText(spec.label);
    }

    /** 这个键此刻实际会打出的字符（含英文模式的替换和全角转半角）。 */
    private String outputOf(Key key) {
        return key.spec != null ? labelOf(key.spec) : displayText(key.label);
    }

    /** 上滑实际会打出的字符。 */
    private String swipeOutputOf(Key key) {
        if (key.spec != null && key.spec.quoteKind != QUOTE_NONE) {
            // 引号键：中文出下一个中文引号，英文出半角那一个
            return english ? asciiQuote(key.spec.quoteKind)
                    : quoteOutputOf(key.spec.quoteKind);
        }
        if (english && key.spec != null && key.spec.swipeEnglish != null) {
            // 英文模式下上滑压根是另一个字符（目前只有 m 的三个反引号）
            return key.spec.swipeEnglish;
        }
        return displayText(key.swipeLabel);
    }

    /**
     * 下滑实际会打出的字符；这个键没有下滑就返回 null。
     *
     * 规则和上滑正好相反：**中文模式出半角、英文模式出全角**。
     *
     * 为什么反过来：上滑那一层是"主字符的另一半"——键面上摆着「，」「。」这些
     * 全角标点，英文模式下它们才转半角。下滑那一层是"临时借一下另一个宽度"，
     * 中文模式下正打着中文，要插一个半角括号 / 半角问号，从下滑拿最顺手；
     * 英文模式下反过来，要的才是全角。
     *
     * 表里存的都是全角形，所以中文这边过一遍 toHalfWidth。破折号、省略号、￥、^
     * 这些没有半角对应的字符过完还是原样 —— 它们本来就是"补一个中文里才有的符号"，
     * 两个模式下一样。
     */
    private String swipeDownOutputOf(Key key) {
        if (key.downLabel == null) {
            return null;
        }
        if (key.spec != null && key.spec.quoteKind != QUOTE_NONE) {
            // 引号键反过来：中文出半角，英文出下一个中文引号
            return english ? quoteOutputOf(key.spec.quoteKind)
                    : asciiQuote(key.spec.quoteKind);
        }
        if (english && key.spec != null && key.spec.downEnglish != null) {
            // 两个模式下的下滑压根不是同一个字符（目前只有 m 的反引号）
            return key.spec.downEnglish;
        }
        return english ? key.downLabel : toHalfWidth(key.downLabel);
    }
    // ------------------------------------------------------------ 引号 ----

    /**
     * 中文引号是**分左右**的，而一个键只有两层，所以两层轮流给左右两边。
     *
     * 这不是"同一个字符的两种宽度"，是**两个字符**：`‘` 和 `’` 是两个码位，
     * 换成半角之后都是 `'`，靠宽度分不出来。所以得记着上一次出的是哪一边，
     * 下一次换一边 —— 用户打「他说」之后想要的必然是右引号，不该再给一个左引号。
     *
     * 状态**按引号种类分开**（单引号、双引号各记一份）：`‘…“…”…’` 这种嵌套是常态，
     * 用一个开关两对引号共用一个计数，嵌套一层就错位了。
     */
    private boolean singleQuoteOpen = true;
    private boolean doubleQuoteOpen = true;

    private boolean quoteOpen(int kind) {
        return kind == QUOTE_SINGLE ? singleQuoteOpen : doubleQuoteOpen;
    }

    /** 下一次这个引号键会打出的中文引号。**只看不改** —— 每画一帧都会调它。 */
    private String quoteOutputOf(int kind) {
        boolean open = quoteOpen(kind);
        if (kind == QUOTE_SINGLE) {
            return open ? "‘" : "’";
        }
        return open ? "“" : "”";
    }

    /** 半角那一个。它不分左右，所以不参与交替。 */
    private static String asciiQuote(int kind) {
        return kind == QUOTE_SINGLE ? "'" : "\"";
    }

    /**
     * 真的打出一个中文引号了，把状态换到另一边。
     *
     * 必须和"画提示"分开：{@link #quoteOutputOf} 每帧都被调用，边翻边画的话
     * 键面上的提示会自己闪，而且每帧翻一次等于没翻。
     */
    private void flipQuote(int kind) {
        if (kind == QUOTE_SINGLE) {
            singleQuoteOpen = !singleQuoteOpen;
        } else {
            doubleQuoteOpen = !doubleQuoteOpen;
        }
    }

    /**
     * 引号左右重新从头开始：下一次是左引号。
     *
     * 换输入框时调用。上一个输入框里打了一半的引号，和这一个没关系 ——
     * 新输入框里的第一对引号当然该从左引号开始。
     */
    void resetQuotePairing() {
        singleQuoteOpen = true;
        doubleQuoteOpen = true;
    }

    /**
     * 这个键的下滑要不要在右下角写出来。
     *
     * **只有"下滑出的不是上滑那个字符的另一个宽度"时才写。** 右上角写着「（」，
     * 往下拉出什么已经能猜到了（另一个宽度而已，而且键面上那一个也在）；而 o 键
     * 右上角写着「9」、往下拉出的是「[」，f 键右上角是「＄」、往下拉出的是「￥」——
     * 不写出来没人猜得到。
     *
     * 判据是"两个方向转成半角之后是不是同一个字符"，不是逐个键手写的标志位：
     * 手写的话，以后往键位表里加一层就得记得同步改那个标志，漏了就会出现
     * "提示写了但其实猜得到"或者反过来的情况。
     */
    private boolean downHintNeeded(Key key) {
        if (key.downLabel == null) {
            return false;
        }
        if (key.swipeLabel == null) {
            return true;
        }
        return !toHalfWidth(key.downLabel).equals(toHalfWidth(key.swipeLabel));
    }

    // --------------------------------------------------------- 绘制 ----

    /**
     * 语音录音时压在键盘顶部的提示；null 表示不显示。
     *
     * <p>为什么画在键盘自己身上、而不是弹一个浮层：实测在输入法窗口上
     * `PopupWindow.showAtLocation` 会让系统在渲染线程或窗口管理线程里
     * 撞上 `pthread_mutex_lock called on a destroyed mutex` 然后整个进程
     * 被 SIGABRT 杀掉（Android 12 模拟器上必现，两次崩溃线程还不一样）。
     * 键盘自己的 onDraw 不碰窗口管理，几条绘制指令就画完了。
     */
    private String voiceHint;

    /** 设置这条提示（null 或空串表示收起）。 */
    public void setVoiceHint(String hint) {
        String next = (hint == null || hint.isEmpty()) ? null : hint;
        if (next == null ? voiceHint == null : next.equals(voiceHint)) {
            return;
        }
        voiceHint = next;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bottomRadiusDp > 0) {
            // 悬浮键盘的下半角是圆的。drawColor 会铺满整个矩形，圆角就没了
            float r = bottomRadiusDp * getResources().getDisplayMetrics().density;
            Path bg = new Path();
            bg.addRoundRect(new RectF(0, 0, getWidth(), getHeight()),
                    new float[]{0, 0, 0, 0, r, r, r, r}, Path.Direction.CW);
            bgPaint.setColor(theme.keyboardBackground);
            canvas.drawPath(bg, bgPaint);
        } else {
            canvas.drawColor(theme.keyboardBackground);
        }
        textPaint.setColor(theme.keyText);
        float radius = keyGap * 1.6f;
        float baseTextSize = rowHeight * 0.42f;

        if (page == PAGE_GRID) {
            drawGridPage(canvas, radius, baseTextSize);
            return;
        }
        for (Key key : keys) {
            drawKey(canvas, key, radius, baseTextSize, false);
        }
        if (voiceHint != null) {
            drawVoiceHint(canvas);
        }
    }

    /**
     * 把语音提示画成一个压在键盘顶部的圆角条。
     *
     * 盖住最上面一排的一部分是可接受的：录音只有几秒，而这正是用户此刻
     * 唯一需要看的一行字。放在键盘外面就得开窗口，那正是崩溃的来源。
     */
    private void drawVoiceHint(Canvas canvas) {
        float pad = keyGap * 1.6f;
        float height = Math.min(rowHeight * 0.92f, getHeight() * 0.24f);
        if (height <= 0f) {
            return;
        }
        RectF box = new RectF(pad, pad, getWidth() - pad, pad + height);
        keyPaint.setColor(theme.keyPressed);
        canvas.drawRoundRect(box, height / 2f, height / 2f, keyPaint);
        textPaint.setColor(theme.panelText);
        textPaint.setTextSize(height * 0.42f);
        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        float baseline = box.centerY() - (metrics.ascent + metrics.descent) / 2f;
        canvas.drawText(voiceHint, box.centerX(), baseline, textPaint);
        textPaint.setColor(theme.keyText);
    }

    /**
     * 画一个键。
     *
     * @param highlighted 当前选中的（网格页左侧那个 tab）
     * @param textScale   字号缩放，网格页的 tab 比主键盘的键小一圈
     */
    private void drawKey(Canvas canvas, Key key, float radius, float textScale,
                         boolean highlighted) {
        // 功能键（负数和零码）用另一套底色，一眼能认出来
        boolean special = key.code < 0 || key.code == 0;
        boolean swipingUp = swipeDirOf(key) == SWIPE_UP && key.swipeLabel != null;
        boolean swipingDown = swipeDirOf(key) == SWIPE_DOWN
                && key.downLabel != null;
        boolean swiping = swipingUp || swipingDown;
        // 英文模式下中英键整键高亮：光靠一个字变化太容易看漏
        boolean englishMode = key.code == CODE_LANGUAGE && english;
        keyPaint.setColor(swiping || highlighted || englishMode ? theme.keySwipe
                : (isPressed(key) ? theme.keyPressed
                : (special ? theme.specialKey : theme.key)));
        canvas.drawRoundRect(key.bounds, radius, radius, keyPaint);
        textPaint.setColor(highlighted || englishMode ? theme.accent : theme.keyText);

        if (key.code == CODE_SPACE) {
            // 空格键不写字，画一条居中的横线 —— 整排键里就它一个字最宽，
            // 换成图形之后这一排看着整齐多了
            float unit = Math.min(key.bounds.width() * 0.5f, rowHeight * 0.7f);
            ImeIcons.draw(canvas, ImeIcons.SPACE, key.bounds.centerX(), key.bounds.centerY(),
                    unit, textPaint.getColor());
            textPaint.setColor(theme.keyText);
            return;
        }
        if (key.code == CODE_PAGE_LETTERS) {
            // 符号屏最后一排的"回键盘"。和候选栏上那个用同一个图标 —— 同一个动作
            // 两处长得不一样，是最容易让人犹豫一下的那种不一致
            float unit = Math.min(key.bounds.width() * 0.30f, rowHeight * 0.5f);
            ImeIcons.draw(canvas, ImeIcons.KEYBOARD, key.bounds.centerX(),
                    key.bounds.centerY(), unit, textPaint.getColor());
            textPaint.setColor(theme.keyText);
            return;
        }

        // 中英、大小写这些键面上的字是要跟着状态变的，所以每次都现算；
        // 正在滑的时候把这一边会打出的字符顶到正面来，让用户看清这一下会出什么
        String main = swipingUp ? swipeOutputOf(key)
                : (swipingDown ? swipeDownOutputOf(key) : outputOf(key));
        float size = textScale;
        if (main.length() > 2) {
            size = textScale * 0.75f;
        }
        // 网格里的格子窄，两三个字符就得再收一收，不然会溢出到隔壁
        if (key.area != AREA_MAIN && main.length() > 1) {
            size = Math.min(size, key.bounds.width() / main.length() * 0.85f);
        }

        // 字号必须先定下来，再取度量算基线。
        //
        // 反过来的话（先算 baseline 再设字号），拿到的其实是**上一个键**留下的
        // 度量 —— 提示的字号小一号，于是谁的前面跟着一个带提示的键，谁的
        // 垂直位置就偏一点，一整排主字符看过去参差不齐。主字符的居中不该受
        // 提示的影响。
        textPaint.setTextSize(size);
        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        float baseline = key.bounds.centerY() - (metrics.ascent + metrics.descent) / 2f;
        canvas.drawText(main, key.bounds.centerX(), baseline, textPaint);

        drawSwipeHints(canvas, key, textScale, swipingUp, swipingDown);
        textPaint.setColor(theme.keyText);
    }

    /**
     * 键角上那两行提示。
     *
     * **位置就是方向**：上滑那一层画在右上角，下滑那一层画在右下角。做成一上一下
     * 而不是都堆在右上角，是因为有的键两层都有（k 上滑「（」、下滑「(`」），堆在
     * 一起就得靠颜色或者先后去分，那是要停下来想一下才能读懂的。
     *
     * 右下角那一层**只在猜不出来的时候才画**（见 {@link #downHintNeeded}）：下滑
     * 是上滑的另一个宽度时，右边那个角是空的 —— 每个键都挂两个提示，键面会变得
     * 很吵，而其中有一半信息是白写的。
     *
     * 正在滑的那一边不画自己的提示：那个字已经顶到键面正中去了。
     */
    private void drawSwipeHints(Canvas canvas, Key key, float textScale,
                                boolean swipingUp, boolean swipingDown) {
        if (key.swipeLabel != null && !swipingUp) {
            drawCornerHint(canvas, swipeOutputOf(key), key, textScale, true);
        }
        if (downHintNeeded(key) && !swipingDown) {
            drawCornerHint(canvas, swipeDownOutputOf(key), key, textScale, false);
        }
    }

    /**
     * 画一个键角提示。
     *
     * 位置按**它自己的字号**算，不用写死的经验值 —— 否则字号一改，一整排提示的
     * 上下位置就跟着飘。
     */
    private void drawCornerHint(Canvas canvas, String hint, Key key, float textScale,
                                boolean top) {
        if (hint == null || hint.isEmpty()) {
            return;
        }
        // 三个字符的提示（逗号上的 "123"）得再小一号，才不至于压到主标签
        float small = textScale * (hint.length() > 2 ? 0.36f : 0.55f);
        textPaint.setTextSize(small);
        textPaint.setColor(theme.keySubText);
        textPaint.setTextAlign(Paint.Align.RIGHT);
        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        float baseline = top
                ? key.bounds.top + keyGap * 0.6f - metrics.ascent
                : key.bounds.bottom - keyGap * 0.6f - metrics.descent;
        canvas.drawText(hint, key.bounds.right - keyGap * 0.8f, baseline, textPaint);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    /** 网格页：左边 tab 列、中间格子、右边一列功能键，各自裁剪、各自滚动。 */
    private void drawGridPage(Canvas canvas, float radius, float baseTextSize) {
        // tab 列占满四行；中间的内容在符号屏只占三行，最后一行留给功能键 ——
        // 滚出去的内容不能画到那一排上去
        float contentBottom = gridVisibleRows() * rowHeight;

        canvas.save();
        canvas.clipRect(0, 0, gridLeft, GRID_CONTENT_ROWS * rowHeight);
        for (Key key : tabKeys) {
            drawKey(canvas, key, radius, baseTextSize * 0.72f,
                    key.code == CODE_GRID_TAB - gridTab);
        }
        canvas.restore();

        canvas.save();
        canvas.clipRect(gridLeft, 0, gridRight, contentBottom);
        if (gridKeys.isEmpty()) {
            textPaint.setTextSize(rowHeight * 0.26f);
            textPaint.setColor(theme.keySubText);
            canvas.drawText("还没有输入过符号",
                    (gridLeft + gridRight) / 2f, rowHeight * 1.7f, textPaint);
            textPaint.setColor(theme.keyText);
        }
        for (Key key : gridKeys) {
            drawKey(canvas, key, radius, baseTextSize, false);
        }
        canvas.restore();

        // 右边那一列和最下面那一排都不参与滚动，也不跟着中间裁
        for (Key key : sideKeys) {
            drawKey(canvas, key, radius, baseTextSize, false);
        }
        for (Key key : functionKeys) {
            drawKey(canvas, key, radius, baseTextSize, false);
        }
    }

    // --------------------------------------------------------- 触摸 ----

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (page == PAGE_GRID) {
            return onGridTouch(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                return onFingerDown(event);

            case MotionEvent.ACTION_MOVE:
                return onFingersMove(event);

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                return onFingerUp(event);

            case MotionEvent.ACTION_CANCEL:
                cancelFingers();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    /**
     * 一根手指按下来了。
     *
     * `ACTION_POINTER_DOWN` 是"第二根及以后的手指"。原来这一支根本没接，落到
     * `default` 交给了 super —— 多指打字时后按下的键因此完全没有反应，这正是
     * 用户报的那个问题。
     */
    private boolean onFingerDown(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            // 新的一次触摸：上一次万一有残留（比如 CANCEL 没送到）先清干净
            cancelFingers();
        } else {
            // 还有手指按着的时候又按下一根 —— 用户显然是在连着打字。
            // 先把前面那些结算掉，出字的顺序就永远是按下的顺序。
            settlePendingFingers();
        }
        int index = event.getActionIndex();
        Finger finger = new Finger(event.getPointerId(index));
        finger.downKey = keyAt(event.getX(index), event.getY(index));
        finger.pressedKey = finger.downKey;
        finger.downY = event.getY(index);
        fingers.add(finger);
        if (repeats(finger.downKey)) {
            startRepeat(finger);
        }
        if (finger.downKey != null && finger.downKey.code == CODE_SPACE) {
            startVoiceHold(finger);
        }
        invalidate();
        // 一律消费掉这次按下。返回 false 的话后面的 MOVE/UP 就不会再送到
        // 这个 View 上，这一次点击就彻底丢了 —— 宁可接住什么都不做，
        // 也不能让它掉在地上
        return true;
    }

    /** 手指动了：每根手指各判各的，滑动用它**自己**按下的那个键做参照。 */
    private boolean onFingersMove(MotionEvent event) {
        for (int i = 0; i < event.getPointerCount(); i++) {
            Finger finger = fingerOf(event.getPointerId(i));
            if (finger != null) {
                trackFinger(finger, event.getX(i), event.getY(i));
            }
        }
        invalidate();
        return true;
    }

    /**
     * 一根手指动手的过程：先判滑动，再跟高亮。
     *
     * 顺序不能反，而且要用 downKey（这根手指按下时那个键）而不是它现在所在的键：
     * 手指一滑就会跑出按键的上下范围，如果拿"当前位置的键"去判，那多半已经是别的行
     * 甚至 null 了，滑动永远判不出来。横向也得还在这个键的范围内 —— 往旁边拖不算
     * 滑动，那次按下也就作废（见 {@link #settleFinger}）。
     */
    private void trackFinger(Finger finger, float x, float y) {
        Key down = finger.downKey;
        if (finger.voiceActive) {
            // 语音状态下只有一件事要判：手指是不是往上滑出去了。
            //
            // 用 downY 和当前位置的差，而不是"现在在哪一行"：语音时手指可能已经
            // 滑到键盘外面，位置并不落在任何一个键上。往回滑到阈值以内就恢复，
            // 所以这个判据是实时的，松手那一刻的值才算数。
            finger.voiceCancelled = finger.downY - y > swipeThreshold;
            return;
        }
        if (finger.swipeDir == SWIPE_NONE && down != null
                && x >= down.bounds.left - keyGap
                && x <= down.bounds.right + keyGap) {
            if ((down.swipeLabel != null || down.swipeCode != 0)
                    && finger.downY - y > swipeThreshold) {
                finger.swipeDir = SWIPE_UP;
            } else if (down.downLabel != null && y - finger.downY > swipeThreshold) {
                finger.swipeDir = SWIPE_DOWN;
            }
            if (finger.swipeDir != SWIPE_NONE) {
                return;
            }
        }
        if (finger.swipeDir == SWIPE_NONE) {
            Key current = keyAt(x, y);
            if (current != finger.pressedKey) {
                finger.pressedKey = current;
            }
            // 手指挪到别的键上了，就别再接着连删了，也别再算长按语音
            if (current != finger.downKey) {
                stopRepeat(finger);
                stopVoiceHold(finger);
            }
        }
    }

    /** 一根手指抬起来了：结算它（出字），并把它从列表里去掉。 */
    private boolean onFingerUp(MotionEvent event) {
        Finger finger = fingerOf(event.getPointerId(event.getActionIndex()));
        if (finger != null) {
            settleFinger(finger);
        }
        invalidate();
        return true;
    }

    /**
     * 结算一根手指：把它按住的那个键真的触发出去。
     *
     * 触发的是**这根手指自己**按的那个键（`downKey` / `pressedKey`），不是"当前事件
     * 位置上的键" —— 多指同时在按的时候，后者根本不知道该听谁的。
     */
    private void settleFinger(Finger finger) {
        if (finger.settled) {
            return;
        }
        finger.settled = true;
        stopRepeat(finger);
        stopVoiceHold(finger);
        fingers.remove(finger);
        if (finger.voiceActive) {
            // 语音已经开过了，松手就是"说完了"或者"不要了"，不能再补一个空格
            if (listener != null) {
                listener.onVoiceEnd(finger.voiceCancelled);
            }
            return;
        }
        Key down = finger.downKey;
        if (down == null) {
            return;
        }
        int dir = finger.swipeDir;
        int quoted = quoteFor(down, dir);
        if (dir == SWIPE_UP && down.swipeCode != 0) {
            // 上滑绑的是动作（比如逗号上滑开数字键盘），不是字符
            handleSwipeAction(down.swipeCode);
        } else if (dir == SWIPE_UP && down.swipeLabel != null) {
            // 滑动用"按下时那个键"，手指现在跑到哪了不重要
            if (listener != null) {
                listener.onSwipe(swipeOutputOf(down));
            }
            if (quoted != QUOTE_NONE) {
                flipQuote(quoted);
            }
        } else if (dir == SWIPE_DOWN && down.downLabel != null) {
            String text = swipeDownOutputOf(down);
            if (listener != null && text != null) {
                listener.onSwipe(text);
            }
            if (quoted != QUOTE_NONE) {
                flipQuote(quoted);
            }
        } else if (!finger.repeated) {
            // 普通按下：只出**按下时那个键**。
            //
            // 用户的口径：滑动开始的那个键如果没有任何滑动动作被触发，那也不能去
            // 触发手指最后停在哪儿的那个键 —— 手指在键盘上滑过去、停在别的键上
            // 松手，那是一次误触，不该凭空多打一个字。以前这里出的是 pressedKey
            // （"改主意"），真实体验就是滑走之后多出一个字。
            //
            // 落在键与键之间的缝里（pressedKey 为 null）仍然算按下那个键：快速连点
            // 时手指落点本来就散，缝里抬手不该白点。
            //
            // 长按连发过的就不再补这一下，否则每次松手都会多删一个。
            if (finger.pressedKey != null && finger.pressedKey != down) {
                return;
            }
            fire(down);
        }
    }

    /**
     * 把还按着的手指**按按下顺序**全部结算掉。
     *
     * 只在一个时候调用：又有一根新手指按了下来。这时候用户显然是在连打，前一根
     * 手指按下的键就该先出字 —— 等它抬起来再出，一来晚了，二来如果两根手指的
     * 抬起顺序反了，打出来的字就是反的。用户要的"先按下的先触发"落在这里。
     */
    private void settlePendingFingers() {
        while (!fingers.isEmpty()) {
            settleFinger(fingers.get(0));
        }
    }

    /** 这次触摸作废：全部丢掉，一个都不触发。 */
    private void cancelFingers() {
        for (Finger finger : fingers) {
            finger.settled = true;
            stopRepeat(finger);
            stopVoiceHold(finger);
            if (finger.voiceActive && listener != null) {
                // 正在录的时候界面被收走（切应用、键盘被隐藏），按取消处理，
                // 不然录音线程会一直开着
                listener.onVoiceEnd(true);
            }
        }
        fingers.clear();
        invalidate();
    }

    private Finger fingerOf(int pointerId) {
        for (Finger finger : fingers) {
            if (finger.pointerId == pointerId) {
                return finger;
            }
        }
        return null;
    }

    /** 按住这个键的那根手指正在往哪边滑（没有就是 NONE）。绘制时用。 */
    private int swipeDirOf(Key key) {
        if (key == pressedKey) {
            return swipeDir;                    // 网格页那一份
        }
        for (Finger finger : fingers) {
            if (finger.pressedKey == key) {
                return finger.swipeDir;
            }
        }
        return SWIPE_NONE;
    }

    /** 这个键现在有没有被手指按着（绘制高亮用）。多指时可能同时有好几个。 */
    private boolean isPressed(Key key) {
        if (key == pressedKey) {
            return true;                        // 网格页那一份
        }
        for (Finger finger : fingers) {
            if (finger.pressedKey == key) {
                return true;
            }
        }
        return false;
    }

    private Key keyAt(float x, float y) {
        return keyIn(keys, x, y);
    }

    /**
     * 这一次滑动打出的是不是中文引号；是就返回引号种类，用来翻转左右。
     *
     * 引号键的两个方向一边是中文引号、一边是半角引号，而且**中文模式下的上滑和
     * 英文模式下的下滑**才是中文那一个 —— 光看方向判断不了，得连模式一起看。
     */
    private int quoteFor(Key key, int dir) {
        if (key.spec == null || key.spec.quoteKind == QUOTE_NONE) {
            return QUOTE_NONE;
        }
        boolean chinese = (dir == SWIPE_UP) != english;
        return chinese ? key.spec.quoteKind : QUOTE_NONE;
    }

    // ----------------------------------------------------- 网格页的触摸 ----

    /**
     * 网格页的触摸：点选，外加两侧各自的纵向滚动。
     *
     * 这里没有上滑 —— 格子只是把符号摆出来，没有第二层含义。反过来，纵向拖动
     * 要用来滚动，所以判定阈值比主键盘的上滑宽一点：手指抖一下不该把滚动当成点选。
     */
    private boolean onGridTouch(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = y;
                gridScrolling = false;
                downKey = keyAtInGrid(x, y);
                pressedKey = downKey;
                invalidate();
                return true;

            case MotionEvent.ACTION_MOVE:
                if (!gridScrolling && Math.abs(y - downY) > rowHeight * 0.25f) {
                    // 拖动开始了，这一下就不再是"点某个键"
                    gridScrolling = true;
                    downKey = null;
                    pressedKey = null;
                }
                if (gridScrolling) {
                    float delta = downY - y;
                    if (x < gridLeft) {
                        tabScroll = clamp(tabScroll + delta, tabScrollRange());
                    } else {
                        gridScroll = clamp(gridScroll + delta, gridScrollRange());
                    }
                    downY = y;
                    layoutKeys(getWidth(), getHeight());
                    invalidate();
                }
                return true;

            case MotionEvent.ACTION_UP:
                Key key = downKey;
                boolean scrolled = gridScrolling;
                downKey = null;
                pressedKey = null;
                gridScrolling = false;
                invalidate();
                if (!scrolled && key != null) {
                    fire(key);
                }
                return true;

            case MotionEvent.ACTION_CANCEL:
                downKey = null;
                pressedKey = null;
                gridScrolling = false;
                invalidate();
                return true;
            default:
                return true;
        }
    }

    /** 按下的位置落在哪一块，就在哪一块里找键。 */
    private Key keyAtInGrid(float x, float y) {
        if (x < gridLeft) {
            return keyIn(tabKeys, x, y);
        }
        // 右边那一列只有数字屏才有；符号屏这一片要落到中间那格子的判定区里，
        // 否则键盘最右边一条就点不出东西了
        if (hasSideColumn() && x > gridRight) {
            return keyIn(sideKeys, x, y);
        }
        // 中间先看功能排（只有符号屏才有它），再找格子
        Key hit = keyIn(functionKeys, x, y);
        return hit != null ? hit : keyIn(gridKeys, x, y);
    }

    /**
     * 落点算哪个键。
     *
     * 两段判定，顺序很重要：
     *
     * 1. 先按**画出来的形状**判。落在某个键的矩形里就一定是它，别人抢不走 ——
     *    如果一上来就按"离谁近"算，宽度不一样的键会互相咬掉一块：a 比 s 宽，
     *    两个键心连线的中点会落到 a 的矩形内部，紧贴 a 右边缘的地方就会被判成 s。
     * 2. 没落在任何键里，才在**外扩过的判定区**里找键心最近的那个。
     *
     * 外扩量横竖都是一个 keyGap：按键之间横着留 keyGap、竖着留 2*keyGap，外扩
     * 之后相邻的判定区正好**边界相接**，链式地一直连到键盘最外圈。于是整块键盘
     * 再没有点不出东西的地方 —— 以前落在缝里 {@code keyAt} 返回 null，这一下就
     * 白点了；快速连点时手指落点本来就散，漏的往往就是这一下。
     */
    private Key keyIn(List<Key> pool, float x, float y) {
        for (Key key : pool) {
            if (key.bounds.contains(x, y)) {
                return key;
            }
        }
        Key best = null;
        float bestDistance = Float.MAX_VALUE;
        for (Key key : pool) {
            RectF b = key.bounds;
            if (x < b.left - keyGap || x > b.right + keyGap
                    || y < b.top - keyGap || y > b.bottom + keyGap) {
                continue;
            }
            // 用"到键心的距离除以键自身尺寸"来比较，宽键矮键一视同仁
            float dx = Math.abs(x - b.centerX()) / Math.max(1f, b.width());
            float dy = Math.abs(y - b.centerY()) / Math.max(1f, b.height());
            if (dx + dy < bestDistance) {
                bestDistance = dx + dy;
                best = key;
            }
        }
        return best;
    }

    private static float clamp(float value, float max) {
        return Math.max(0f, Math.min(max, value));
    }

    // ------------------------------------------------------- 长按连发 ----

    /**
     * 这个键按住不放该不该连续触发。
     *
     * 目前只有退格。往后想加也不难 —— 方向键、空格这类按住连发都很自然，
     * 判断条件写在这里就行。
     */
    private static boolean repeats(Key key) {
        return key != null && key.code == CODE_BACKSPACE;
    }

    /**
     * 开始计时。先等 {@link #REPEAT_START_DELAY_MS} 毫秒 —— 这个延迟不能省：
     * 一按下去就狂奔的话，用户想删一个字结果删了一串。
     *
     * 计时器挂在**这根手指**身上（而不是键盘全局一个）：多指一起按的时候，
     * 每根手指的连发是各管各的，谁抬起来就停谁的。
     */
    private void startRepeat(final Finger finger) {
        stopRepeat(finger);
        finger.repeatTask = new Runnable() {
            @Override
            public void run() {
                // 手指可能已经挪走、已经被后来的手指顶掉、或者这次触摸已经结束了
                if (finger.settled || !fingers.contains(finger) || listener == null) {
                    return;
                }
                finger.repeated = true;
                listener.onBackspace();
                repeatHandler.postDelayed(this, REPEAT_INTERVAL_MS);
            }
        };
        repeatHandler.postDelayed(finger.repeatTask, REPEAT_START_DELAY_MS);
    }

    private void stopRepeat(Finger finger) {
        if (finger.repeatTask != null) {
            repeatHandler.removeCallbacks(finger.repeatTask);
            finger.repeatTask = null;
        }
    }

    /**
     * 空格按住的时间够了：进语音输入。
     *
     * <p>计时器挂在**这根手指**身上，和连发一个道理：多指一起按的时候，谁的长按
     * 归谁，谁抬起来就停谁的。
     *
     * <p>到点之前手指挪出空格键，{@link #trackFinger} 会把这个计时器停掉 ——
     * 用户是在连打别的键，不是在长按空格。
     */
    private void startVoiceHold(final Finger finger) {
        stopVoiceHold(finger);
        finger.voiceTask = new Runnable() {
            @Override
            public void run() {
                if (finger.settled || !fingers.contains(finger) || listener == null) {
                    return;
                }
                finger.voiceActive = true;
                listener.onVoiceStart();
            }
        };
        repeatHandler.postDelayed(finger.voiceTask, VOICE_HOLD_DELAY_MS);
    }

    private void stopVoiceHold(Finger finger) {
        if (finger.voiceTask != null) {
            repeatHandler.removeCallbacks(finger.voiceTask);
            finger.voiceTask = null;
        }
    }

    /** 停掉所有手指的连发。 */
    private void stopAllRepeats() {
        for (Finger finger : fingers) {
            stopRepeat(finger);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        // 键盘收起来了，别让定时器还攥着这个 View 不放
        stopAllRepeats();
        cancelFingers();
        downKey = null;
        pressedKey = null;
        super.onDetachedFromWindow();
    }

    private void fire(Key key) {
        // 左侧 tab 不是"动作"，是"换右边那一屏"
        if (key.area == AREA_TAB) {
            if (key.code == CODE_PAGE_LETTERS) {
                setPage(PAGE_LETTERS);
            } else {
                setGridTab(CODE_GRID_TAB - key.code);
            }
            return;
        }
        switch (key.code) {
            case CODE_SHIFT:
                shifted = !shifted;
                invalidate();
                if (listener != null) {
                    listener.onShiftChanged(shifted);
                }
                break;
            case CODE_BACKSPACE:
                if (listener != null) {
                    listener.onBackspace();
                }
                break;
            case CODE_ENTER:
                if (listener != null) {
                    listener.onEnter();
                }
                break;
            case CODE_SPACE:
                if (listener != null) {
                    listener.onSpace();
                }
                break;
            case CODE_LANGUAGE:
                if (listener != null) {
                    listener.onToggleLanguage();
                }
                break;
            case CODE_BLANK:
                // 空白占位键：按下去什么都不做，也没有上滑 —— 进数字/符号页的入口
                // 在逗号键的上滑上（见底排的键位表）。
                break;
            case CODE_PAGE_NUMBERS:
            case CODE_PAGE_SYMBOLS:
            case CODE_PAGE_LETTERS:
                handleSwipeAction(key.code);
                break;
            default:
                if (listener == null) {
                    break;
                }
                if (key.code >= 'a' && key.code <= 'z') {
                    char c = (char) key.code;
                    if (shifted) {
                        c = Character.toUpperCase(c);
                    }
                    listener.onLetter(c);
                } else {
                    // 数字和符号不走拼音，直接上屏；顺便记一笔给"最近"那个 tab。
                    // 英文模式下这里出来的是半角，账本记的也该是实际打出去的那个。
                    String symbol = outputOf(key);
                    rememberSymbol(symbol);
                    listener.onPunctuation(symbol);
                }
                break;
        }
    }

    // --------------------------------------------------------- 换页 ----

    /** 上滑绑定的动作，和键位点击共用一套。 */
    private void handleSwipeAction(int code) {
        switch (code) {
            case CODE_PAGE_NUMBERS:
            case CODE_PAGE_SYMBOLS:
                setPage(PAGE_GRID);
                break;
            case CODE_PAGE_LETTERS:
                setPage(PAGE_LETTERS);
                break;
            default:
                break;
        }
    }

    public void setPage(int newPage) {
        if (page == newPage) {
            return;
        }
        page = newPage;
        if (page == PAGE_GRID) {
            // 从字母页进来一律停在「数字」—— 这一页的入口本来就是"开数字键盘"
            gridTab = 0;
            tabScroll = 0f;
            gridScroll = 0f;
        }
        rebuildLayout();
        notifyPageChanged();
    }

    /**
     * 换页之后通知外面。
     *
     * 输入法要靠它把底部那三格换成 Emoji / 颜文字（用户的口径：符号页下方
     * Alt/Shift 让位给表情入口，最左边的 Ctrl 不动）。做成一个可空的回调而不是往
     * Listener 接口里加方法 —— 那个接口有十几个实现（大量测试各建各的），加一次
     * 方法就得改一遍。
     */
    private Runnable pageChangedListener;

    void setOnPageChanged(Runnable listener) {
        pageChangedListener = listener;
    }

    private void notifyPageChanged() {
        if (pageChangedListener != null) {
            pageChangedListener.run();
        }
    }

    public int page() {
        return page;
    }

    /** 回到字母页。换输入框的时候调用，免得下次弹出还停在数字符号页。 */
    public void resetPage() {
        page = PAGE_LETTERS;
        gridTab = 0;
        tabScroll = 0f;
        gridScroll = 0f;
        rebuildLayout();
        notifyPageChanged();
    }

    /** 换右边那一屏。 */
    private void setGridTab(int tab) {
        int bounded = Math.max(0, Math.min(GRID_TABS.length - 1, tab));
        if (gridTab == bounded) {
            return;
        }
        gridTab = bounded;
        // 换了内容就从头看，别停在上一屏的滚动位置上
        gridScroll = 0f;
        stopAllRepeats();
        cancelFingers();
        downKey = null;
        pressedKey = null;
        if (getWidth() > 0) {
            layoutKeys(getWidth(), getHeight());
        }
        invalidate();
    }

    /** 当前选中的 tab：0 是数字，1 是最近，2 往后是符号分类。 */
    public int gridTab() {
        return gridTab;
    }

    private void rebuildLayout() {
        activeLayout = LETTERS_LAYOUT;
        // 换页会把按键对象整个换掉，之前按下和高亮的那些引用就悬空了，
        // 长按连发的定时器也可能正指着退格 —— 一并清掉
        stopAllRepeats();
        cancelFingers();
        downKey = null;
        pressedKey = null;
        swipeDir = SWIPE_NONE;
        gridScrolling = false;
        requestLayout();
        invalidate();
    }

    // ------------------------------------------------- 给测试用的视图 ----

    /** 当前这一页上所有能点的键。网格页的键分在三处，得合起来看。 */
    private java.util.List<Key> allKeysForTest() {
        if (page != PAGE_GRID) {
            return keys;
        }
        java.util.List<Key> all = new java.util.ArrayList<>(tabKeys);
        all.addAll(gridKeys);
        all.addAll(functionKeys);
        // sideKeys 放最后：它那个"回键盘"和功能排里的同名，测试按文字找键时
        // 应该先找到功能排那个
        all.addAll(sideKeys);
        return all;
    }

    /** 最下面那排功能键的文字，从左到右。 */
    java.util.List<String> functionLabelsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Key key : functionKeys) {
            out.add(key.label);
        }
        return out;
    }

    /** 左边 tab 列的文字，从上到下。 */
    java.util.List<String> tabLabelsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Key key : tabKeys) {
            out.add(key.label);
        }
        return out;
    }

    /** 右边那一列的文字，从上到下。 */
    java.util.List<String> sideLabelsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Key key : sideKeys) {
            out.add(key.label);
        }
        return out;
    }

    /** 某个键的宽度。同名的取第一个。 */
    float keyWidthForTest(String label) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(label)) {
                return key.bounds.width();
            }
        }
        return 0f;
    }

    /** 当前这一页所有键的文字，按行从左到右。 */
    java.util.List<String> labelsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Key key : allKeysForTest()) {
            out.add(key.label);
        }
        return out;
    }

    /** 某个键上滑会出什么字符；上滑绑的是动作、或者没有上滑，都返回 null。 */
    String swipeLabelForTest(String label) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(label)) {
                return key.swipeLabel;
            }
        }
        return null;
    }

    /** 某个键的上滑是不是绑了动作。 */
    boolean hasSwipeActionForTest(String label) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(label)) {
                return key.swipeCode != 0;
            }
        }
        return false;
    }

    /** 某个键此刻**实际显示**的字。中英、大小写这些会跟着状态变，得现算。 */
    String shownLabelForTest(String baseLabel) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(baseLabel)) {
                return key.spec != null ? labelOf(key.spec) : key.label;
            }
        }
        return null;
    }

    /** 某个键此刻上滑**实际会打出**的字符（含英文模式的全角转半角）。 */
    String shownSwipeForTest(String baseLabel) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(baseLabel)) {
                return swipeOutputOf(key);
            }
        }
        return null;
    }

    /** 某个键有没有下滑；没有下滑的键返回 false。 */
    boolean hasSwipeDownForTest(String baseLabel) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(baseLabel)) {
                return key.downLabel != null;
            }
        }
        return false;
    }

    /**
     * 某个键此刻下滑**实际会打出**的字符；没有下滑返回 null。
     *
     * 中文模式是半角、英文模式是全角 —— 和上滑正好相反（见 swipeDownOutputOf）。
     */
    String shownSwipeDownForTest(String baseLabel) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(baseLabel)) {
                return swipeDownOutputOf(key);
            }
        }
        return null;
    }

    /** 某个键的下滑提示会不会画在右下角（见 downHintNeeded）。 */
    boolean downHintNeededForTest(String baseLabel) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(baseLabel)) {
                return downHintNeeded(key);
            }
        }
        return false;
    }

    /** 某个键的中心点，测试里拿来模拟点击。 */
    float centerXForTest(String label) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(label)) {
                return key.bounds.centerX();
            }
        }
        return 0f;
    }

    float centerYForTest(String label) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(label)) {
                return key.bounds.centerY();
            }
        }
        return 0f;
    }

    /** 右侧格子的列数，测试要确认"一排五个"。 */
    int gridColumnsForTest() {
        return gridColumns();
    }

    /** 一行按键的高（含上下留的缝更宽），测试拿来反推行高。 */
    float rowHeightForTest() {
        return rowHeight;
    }

    /** 键盘的总高上限，0 表示不限。 */
    int maxHeightForTest() {
        return maxHeightPx;
    }

    /** 某个键**画出来的**矩形。测试拿它算"缝在哪" —— 判定区比它大一圈。 */
    RectF boundsForTest(String label) {
        for (Key key : allKeysForTest()) {
            if (key.label.equals(label)) {
                return new RectF(key.bounds);
            }
        }
        return null;
    }

    /**
     * 落点算哪个键，返回它的文字；一个键都没算上则返回 null。
     *
     * 给"键盘上有没有点不出东西的死区"那条测试用：直接问几何，不用模拟手势，
     * 于是可以把整个键盘逐像素扫一遍。
     */
    String hitLabelForTest(float x, float y) {
        Key key = page == PAGE_GRID ? keyAtInGrid(x, y) : keyAt(x, y);
        return key == null ? null : key.label;
    }

    /** 「最近」里记了哪些符号。 */
    java.util.List<String> recentSymbolsForTest() {
        return new java.util.ArrayList<>(recentSymbols);
    }
}
