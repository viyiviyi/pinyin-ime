package com.dsh.pinyinime;

/**
 * 一次退格应该删掉输入框里的几个 Java char。
 *
 * <p>问题出在 {@code deleteSurroundingText} 是按 **char** 计数的，而一个表情
 * 在 Java 里根本不是"一个 char"：
 *
 * <ul>
 *   <li>大多数 emoji（😀、👍）是一个**代理对**，占 2 个 char。删 1 个 char 会留下
 *       一个孤立的代理位，屏幕上显示成「�」或者什么都不显示，而且删第二次才删得掉。</li>
 *   <li>带肤色的（👍🏽）、带变体选择符的（❤️）在基础 emoji 后面还挂着 1 到 2 个
 *       修饰字符。</li>
 *   <li>家庭、职业这类组合 emoji（👨‍👩‍👧、🧑‍💻）用零宽连接符 U+200D 把好几个
 *       emoji 串成一个，最多能有 7 个码位。</li>
 *   <li>国旗（🇨🇳）是**两个**区域指示符拼出来的，不是代理对。</li>
 * </ul>
 *
 * <p>所以删之前要先读到光标前面的文本，数清楚"最末尾那一个字形单元"占几个 char。
 * 这套规则不求覆盖 Unicode 的全部字形簇（那要一张完整的 grapheme break 表），
 * 只求把输入法里真的会遇到的这几类处理对。
 *
 * <p>纯静态方法、不碰 Android 类，是为了能直接写普通的单元测试。
 */
final class BackspaceUnit {

    /** 零宽连接符：把一个 emoji 和下一个连成一个字形单元。 */
    private static final int ZWJ = 0x200D;
    /** 变体选择符 FE0E / FE0F。 */
    private static final int VS15 = 0xFE0E;
    private static final int VS16 = 0xFE0F;
    /** 肤色修饰符的范围（Fitzpatrick 1 到 6）。 */
    private static final int SKIN_TONE_FIRST = 0x1F3FB;
    private static final int SKIN_TONE_LAST = 0x1F3FF;
    /** 国旗：两个区域指示符。 */
    private static final int REGIONAL_FIRST = 0x1F1E6;
    private static final int REGIONAL_LAST = 0x1F1FF;
    /** 组合用变音记号（拉丁字母重音这一类，中文输入用不上，但它也属于"挂在前面那个字上"）。 */
    private static final int COMBINING_FIRST = 0x0300;
    private static final int COMBINING_LAST = 0x036F;
    /** 键帽：数字 + U+20E3 合成 1️⃣。 */
    private static final int KEYCAP = 0x20E3;

    private BackspaceUnit() {
    }

    /**
     * 光标前面这一段文本，一次退格该删掉末尾几个 char。
     *
     * @param before 光标前的文本（可以只有最后十几个字）
     * @return 至少 1；读不到文本时也返回 1（保持原来的行为）
     */
    static int countBefore(CharSequence before) {
        if (before == null || before.length() == 0) {
            return 1;
        }
        int end = before.length();

        // 0. 末尾挂着的修饰字符（肤色、变体选择符、组合记号、键帽）先算进来。
        //    它们本身不是独立字形，只删它们等于"看起来没删"。
        int tail = end;
        while (tail > 0) {
            int codePoint = Character.codePointBefore(before, tail);
            if (!isTrailingModifier(codePoint)) {
                break;
            }
            tail -= Character.charCount(codePoint);
        }
        int modifierChars = end - tail;

        // 1. 国旗。连续的区域指示符按 Unicode 是**两两成对**的，一对方是一个字形单元。
        //    所以不能只看末尾两个：末尾连了三个的话，正确的分组是"一对 + 一个落单"，
        //    这一下该删落单的那个，而不是把上一对拆开。
        int regionals = 0;
        int scan = tail;
        while (scan > 0 && regionals < 8) {
            int codePoint = Character.codePointBefore(before, scan);
            if (!isRegionalIndicator(codePoint)) {
                break;
            }
            // 区域指示符都在 BMP 之外，必然是代理对
            scan -= Character.charCount(codePoint);
            regionals++;
        }
        if (regionals > 0) {
            int take = (regionals % 2 == 1) ? 1 : 2;
            return take * 2 + modifierChars;
        }

        // 2. 普通字形单元：吃一个主体字符（代理对一次吃两个）。
        int i = tail;
        if (i > 0) {
            i -= Character.charCount(Character.codePointBefore(before, i));
        }

        // 3. 前面紧挨着零宽连接符，说明这是组合 emoji，继续往前吃
        //    「ZWJ + 主体 + 修饰符」，直到不再是组合。
        while (i > 0 && Character.codePointBefore(before, i) == ZWJ) {
            i -= 1;
            while (i > 0) {
                int codePoint = Character.codePointBefore(before, i);
                if (!isTrailingModifier(codePoint)) {
                    break;
                }
                i -= Character.charCount(codePoint);
            }
            if (i > 0) {
                i -= Character.charCount(Character.codePointBefore(before, i));
            }
        }

        return Math.max(end - i, 1);
    }

    /**
     * 光标后面这一段文本，一次**向前删**（Del，删光标右边）该删掉开头几个 char。
     *
     * <p>和 {@link #countBefore} 是镜像关系：那边从末尾往回数，这边从开头往后数。
     * 表情在右边的时候同样不能只删一个 char，否则代理对会被劈成两半。
     *
     * @param after 光标后的文本（可以只有开头十几个字）
     * @return 至少 1；读不到文本时也返回 1
     */
    static int countAfter(CharSequence after) {
        if (after == null || after.length() == 0) {
            return 1;
        }
        // 1. 国旗：开头连着的区域指示符两两成对，落单的那个只删它自己
        int regionals = 0;
        int scan = 0;
        while (scan < after.length() && regionals < 8) {
            int codePoint = Character.codePointAt(after, scan);
            if (!isRegionalIndicator(codePoint)) {
                break;
            }
            scan += Character.charCount(codePoint);
            regionals++;
        }
        if (regionals > 0) {
            int take = (regionals % 2 == 1) ? 1 : 2;
            return take * 2;
        }

        // 2. 主体字符
        int i = Character.charCount(Character.codePointAt(after, 0));
        // 3. 组合 emoji：零宽连接符后面的「主体 + 修饰符」也属于同一个字形单元
        while (i < after.length() && Character.codePointAt(after, i) == ZWJ) {
            i += 1;
            while (i < after.length()) {
                int codePoint = Character.codePointAt(after, i);
                if (!isTrailingModifier(codePoint)) {
                    break;
                }
                i += Character.charCount(codePoint);
            }
            if (i < after.length()) {
                i += Character.charCount(Character.codePointAt(after, i));
            }
        }
        // 4. 主体后面挂的修饰符（肤色、变体选择符、键帽）一起删
        while (i < after.length()) {
            int codePoint = Character.codePointAt(after, i);
            if (!isTrailingModifier(codePoint)) {
                break;
            }
            i += Character.charCount(codePoint);
        }
        return Math.max(i, 1);
    }

    private static boolean isRegionalIndicator(int codePoint) {
        return codePoint >= REGIONAL_FIRST && codePoint <= REGIONAL_LAST;
    }

    private static boolean isTrailingModifier(int codePoint) {
        return codePoint == VS15
                || codePoint == VS16
                || (codePoint >= SKIN_TONE_FIRST && codePoint <= SKIN_TONE_LAST)
                || (codePoint >= COMBINING_FIRST && codePoint <= COMBINING_LAST)
                || codePoint == KEYCAP;
    }
}
