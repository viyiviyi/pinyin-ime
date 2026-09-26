package com.dsh.pinyin.engine;

/**
 * QWERTY 键盘上"谁挨着谁"。
 *
 * 用来纠正"按错了旁边那个键"：打 ww 很可能是想打 we —— w 和 e 在键盘上紧挨着。
 * 这是真实输入法都做的事（Gboard 里叫空间模型 / spatial model）。
 *
 * 只收**真正贴在一起**的键。隔一个键的误触概率低得多，都算进来的话候选会被
 * 一大堆似是而非的东西淹掉，反而找不到想要的那个。
 */
public final class QwertyNeighbors {

    private static final String[] NEIGHBORS = new String[26];

    private static void put(char c, String neighbors) {
        NEIGHBORS[c - 'a'] = neighbors.replace(" ", "");
    }

    static {
        // 按键的实际排布：
        //     q w e r t y u i o p
        //      a s d f g h j k l
        //       z x c v b n m
        // 下面按这个几何关系列出每个键的上下左右斜角邻居。

        // 第一行
        put('q', "w a s");
        put('w', "q e a s");
        put('e', "w r s d");
        put('r', "e t d f");
        put('t', "r y f g");
        put('y', "t u g h");
        put('u', "y i h j");
        put('i', "u o j k");
        put('o', "i p k l");
        put('p', "o l");

        // 第二行
        put('a', "q w s z x");
        put('s', "q w e a d z x c");
        put('d', "w e r s f x c v");
        put('f', "e r t d g c v b");
        put('g', "r t y f h v b n");
        put('h', "t y u g j b n m");
        put('j', "y u i h k n m");
        put('k', "u i o j l m");
        put('l', "i o p k");

        // 第三行
        put('z', "a s x");
        put('x', "a s d z c");
        put('c', "s d f x v");
        put('v', "d f g c b");
        put('b', "f g h v n");
        put('n', "g h j b m");
        put('m', "h j k n");
    }

    private QwertyNeighbors() {
    }

    /** 这个字母旁边挨着哪些键；不是 a-z 的字符返回空串。 */
    public static String of(char c) {
        if (c < 'a' || c > 'z') {
            return "";
        }
        String result = NEIGHBORS[c - 'a'];
        return result == null ? "" : result;
    }

    /** 这两个字母在键盘上是不是挨着的。 */
    public static boolean adjacent(char a, char b) {
        return of(a).indexOf(b) >= 0;
    }
}
