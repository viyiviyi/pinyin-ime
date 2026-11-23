package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 退格该删几个 char。
 *
 * <p>源码里不直接写 emoji，一律用 \\u 转义拼：表情在编译器和编辑器之间转一手很容易
 * 变成问号或替换字符，那样测试照样跑绿、测的东西却已经不对了。
 */
public class BackspaceUnitTest {

    /** 😀 U+1F600。 */
    private static final String GRIN = "\uD83D\uDE00";
    /** 👍 后面跟肤色修饰 U+1F3FD，整段是"点赞 + 中等肤色"。 */
    private static final String THUMB_MEDIUM = "\uD83D\uDC4D\uD83C\uDFFD";
    /** ❤️ 是 U+2764（1 个 char）+ 变体选择符 U+FE0F。 */
    private static final String HEART = "\u2764\uFE0F";
    /** 👨‍👩‍👧 一家三口：三个 emoji 用两个零宽连接符串起来。 */
    private static final String FAMILY =
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";
    /** 🇨🇳 国旗，是两个区域指示符。 */
    private static final String CHINA_FLAG = "\uD83C\uDDE8\uD83C\uDDF3";
    /** 1️⃣ 键帽：数字 + 变体选择符 + U+20E3。 */
    private static final String KEYCAP_ONE = "1\uFE0F\u20E3";

    @Test
    public void 普通汉字和字母都只删一个() {
        assertEquals(1, BackspaceUnit.countBefore("abc"));
        assertEquals(1, BackspaceUnit.countBefore("今天"));
        assertEquals(1, BackspaceUnit.countBefore("a"));
    }

    @Test
    public void 一个普通表情是代理对要删两个char() {
        assertEquals(2, BackspaceUnit.countBefore(GRIN));
        assertEquals(2, BackspaceUnit.countBefore("a" + GRIN));
        // 两个连着的时候只删最后一个
        assertEquals(2, BackspaceUnit.countBefore(GRIN + GRIN));
    }

    @Test
    public void 带肤色的表情要把修饰符一起删掉() {
        assertEquals(4, BackspaceUnit.countBefore(THUMB_MEDIUM));
        assertEquals(4, BackspaceUnit.countBefore("好" + THUMB_MEDIUM));
    }

    @Test
    public void 带变体选择符的表情要把选择符一起删掉() {
        assertEquals(2, BackspaceUnit.countBefore(HEART));
    }

    @Test
    public void 键帽表情三个char一起删() {
        assertEquals(3, BackspaceUnit.countBefore(KEYCAP_ONE));
    }

    @Test
    public void 家庭表情整串一起删() {
        assertEquals(FAMILY.length(), BackspaceUnit.countBefore(FAMILY));
        assertEquals(FAMILY.length(), BackspaceUnit.countBefore("我" + FAMILY));
    }

    @Test
    public void 国旗两个区域指示符一起删() {
        assertEquals(4, BackspaceUnit.countBefore(CHINA_FLAG));
    }

    @Test
    public void 三连区域指示符只删最后一对() {
        // 🇨🇳 + 落单的 🇺：按 Unicode 的规矩是一对国旗加一个落单，
        // 退格该把落单那个删掉，而不是把上一对拆开
        String text = CHINA_FLAG + "\uD83C\uDDFA";
        assertEquals(2, BackspaceUnit.countBefore(text));
    }

    @Test
    public void 读不到文本时按一个算() {
        assertEquals(1, BackspaceUnit.countBefore(null));
        assertEquals(1, BackspaceUnit.countBefore(""));
    }

    // ------------------------------------------------ 向前删（Del，删右边） ----
    //
    // 镜像的一组：光标右边是表情时，KEYCODE_FORWARD_DEL 同样只删一个 char，
    // 会把代理对劈成两半，所以 Del 也要先数字形单元。

    @Test
    public void 向前删时开头那个字占几个char() {
        assertEquals(1, BackspaceUnit.countAfter("abc"));
        assertEquals(1, BackspaceUnit.countAfter("我很好"));
        assertEquals(2, BackspaceUnit.countAfter(GRIN));
        assertEquals(2, BackspaceUnit.countAfter(GRIN + "好"));
        assertEquals(3, BackspaceUnit.countAfter(KEYCAP_ONE));
        // 👍 是代理对（2 个 char）+ 肤色修饰（也是代理对，2 个 char）
        assertEquals(4, BackspaceUnit.countAfter(THUMB_MEDIUM));
    }

    @Test
    public void 向前删时家庭表情整串一起删() {
        assertEquals(FAMILY.length(), BackspaceUnit.countAfter(FAMILY));
        assertEquals(FAMILY.length(), BackspaceUnit.countAfter(FAMILY + "我"));
    }

    @Test
    public void 向前删时国旗成对() {
        assertEquals(4, BackspaceUnit.countAfter(CHINA_FLAG));
        assertEquals(4, BackspaceUnit.countAfter(CHINA_FLAG + "好"));
        // 一落单的 🇺 + 一面旗：开头那个落单的只删它自己
        assertEquals(2, BackspaceUnit.countAfter("\uD83C\uDDFA" + CHINA_FLAG));
    }

    @Test
    public void 向前删读不到文本时按一个算() {
        assertEquals(1, BackspaceUnit.countAfter(null));
        assertEquals(1, BackspaceUnit.countAfter(""));
    }
}
