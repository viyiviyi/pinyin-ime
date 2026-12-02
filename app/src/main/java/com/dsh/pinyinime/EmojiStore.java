package com.dsh.pinyinime;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 两个表情面板的数据：内置 Emoji、颜文字（可增删）。
 *
 * <p>为什么单独一个类：这些数据要同时被输入法服务（画面板）和「添加颜文字」那个
 * Activity 读写，放在服务里就成了"Activity 去戳服务"的耦合。这里只认 Context，
 * 谁都能拿。
 *
 * <p>落盘方式刻意选得最笨：一行一条、换行转义。没有数据库、没有 JSON 库 ——
 * 这几百条数据量不值当。
 */
final class EmojiStore {

    private static final String PREFS = "emoji";
    /** 自定义颜文字（JSON 数组，顺序就是显示顺序）。内置那些不存。 */
    private static final String KEY_KAOMOJI = "kaomoji";

    /**
     * 内置 Emoji。挑的是打字时最常用的那一批，按用途粗排（表情 → 手势 → 物件）。
     *
     * <p>不收肤色修饰和 ZWJ 组合：它们在很多输入框里会被拆开，观感比没有更差。
     */
    private static final String[] EMOJI = {
            "😀", "😃", "😄", "😁", "😆", "😅", "😂", "🤣", "😊", "😇",
            "🙂", "🙃", "😉", "😌", "😍", "🥰", "😘", "😗", "😙", "😚",
            "😋", "😛", "😝", "😜", "🤪", "🤨", "🧐", "🤓", "😎", "🥳",
            "😏", "😒", "🙄", "😬", "🤥", "😶", "😐", "😑", "😯", "😦",
            "😧", "😮", "😲", "🥺", "😢", "😭", "😱", "😖", "😣", "😞",
            "😔", "😟", "😕", "🙁", "☹️", "😩", "😫", "🥱", "😤", "😡",
            "😠", "🤬", "😈", "👿", "💀", "☠️", "💩", "🤡", "👻", "👽",
            "🤖", "😺", "😸", "😹", "😻", "😼", "😽", "🙀", "😿", "😾",
            "👍", "👎", "👌", "✌️", "🤞", "🤟", "🤘", "🤙", "👈", "👉",
            "👆", "👇", "☝️", "✋", "🤚", "🖐️", "🖖", "👋", "🤝", "🙏",
            "💪", "👏", "🙌", "👐", "🤲", "🤝", "✍️", "💅", "👀", "👁️",
            "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "💔", "❣️",
            "💕", "💞", "💓", "💗", "💖", "💘", "💝", "💟", "✨", "⭐",
            "🌟", "💫", "⚡", "🔥", "💥", "💦", "💨", "🎉", "🎊", "🎁",
            "🌸", "🌹", "🌻", "🌈", "☀️", "🌙", "⛅", "🌧️", "❄️", "🍀",
            "🍎", "🍉", "🍇", "🍓", "🍑", "🍒", "🍌", "🍕", "🍔", "🍟",
            "🍜", "🍚", "🍰", "🎂", "☕", "🍵", "🍺", "🍻", "🥂", "🍷",
            "⚽", "🏀", "🎮", "🎧", "🎵", "📱", "💻", "⌨️", "📷", "💰",
            "💳", "📌", "📎", "✏️", "📝", "📖", "✅", "❌", "❓", "❕",
            "⚠️", "🚀", "🚗", "✈️", "🏠", "🌍", "⏰", "⌛", "💤", "🆗",
    };

    /**
     * 内置颜文字。挑的是"一眼看得出情绪、又不吃宽度"的那些：太长的在候选栏那样的
     * 窄格里会被压成一团。
     */
    private static final String[] KAOMOJI = {
            "(｡･ω･｡)", "(๑•̀ㅂ•́)و✧", "(╯°□°）╯︵ ┻━┻", "┬─┬﻿ ノ( ゜-゜ノ)",
            "(´･_･`)", "(￣▽￣)", "(￣︶￣)", "(｀・ω・´)", "(・∀・)", "(◕‿◕)",
            "(๑´ㅂ`๑)", "(๑•́ ₃ •̀๑)", "(⁄ ⁄•⁄ω⁄•⁄ ⁄)", "(๑>؂<๑)", "(。・ω・。)",
            "(＾▽＾)", "(＾ω＾)", "(；′⌒`)", "(；へ：)", "(T_T)", "(〒▽〒)",
            "(ಥ_ಥ)", "(╥﹏╥)", "(つд⊂)", "(ノへ￣、)", "(´；ω；`)", "(＞﹏＜)",
            "(*/ω＼*)", "(๑•ี_เ•ี๑)", "(・_・;)", "(￣ー￣)", "(¬_¬)", "( ˘•ω•˘ )",
            "(๑˙❥˙๑)", "ヾ(≧▽≦*)o", "o(*￣▽￣*)ブ", "(๑•̀ㅂ•́)ﾉ➹♡",
            "(*^▽^*)", "(๑╹◡╹๑)", "ヽ(✿ﾟ▽ﾟ)ノ", "(ノ°ο°)ノ",
    };

    private EmojiStore() {
    }

    static List<String> emoji() {
        return Collections.unmodifiableList(Arrays.asList(EMOJI));
    }

    /** 内置颜文字 + 用户自己加的（自己加的排在后面）。 */
    static List<String> kaomoji(Context context) {
        List<String> all = new ArrayList<>(Arrays.asList(KAOMOJI));
        all.addAll(userKaomoji(context));
        return all;
    }

    static int builtinKaomojiCount() {
        return KAOMOJI.length;
    }

    private static List<String> userKaomoji(Context context) {
        List<String> list = readList(context, KEY_KAOMOJI);
        // 万一和内置的撞了，只留一份
        list.removeAll(Arrays.asList(KAOMOJI));
        return list;
    }

    static void addKaomoji(Context context, String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        List<String> list = userKaomoji(context);
        if (list.contains(trimmed)) {
            return;
        }
        list.add(trimmed);
        writeList(context, KEY_KAOMOJI, list);
    }

    static void removeKaomoji(Context context, String text) {
        List<String> list = userKaomoji(context);
        if (list.remove(text)) {
            writeList(context, KEY_KAOMOJI, list);
        }
    }

    /** 内置的不能删 —— 用户只是想清掉自己加的那些。 */
    static boolean isBuiltinKaomoji(String text) {
        return Arrays.asList(KAOMOJI).contains(text);
    }

    // ------------------------------------------------------- 落盘 ----

    private static List<String> readList(Context context, String key) {
        String raw = prefs(context).getString(key, "");
        List<String> list = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return list;
        }
        // 自己拼的转义格式：一行一条，换行写成 \n。够用，也不引 JSON 库。
        for (String line : raw.split("\n", -1)) {
            if (!line.isEmpty()) {
                list.add(unescape(line));
            }
        }
        return list;
    }

    private static void writeList(Context context, String key, List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String item : list) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(escape(item));
        }
        prefs(context).edit().putString(key, sb.toString()).apply();
    }

    /**
     * 一条一行的存储格式要求：内容里不能有裸的换行和反斜杠。
     *
     * 只转这两个字符就够 —— 颜文字、文件名里不会出现别的需要转义的东西。
     */
    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\n", "\\n");
    }

    private static String unescape(String line) {
        StringBuilder sb = new StringBuilder(line.length());
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                char next = line.charAt(++i);
                sb.append(next == 'n' ? '\n' : next);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
