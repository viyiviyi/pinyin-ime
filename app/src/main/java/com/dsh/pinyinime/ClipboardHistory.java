package com.dsh.pinyinime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 剪贴板历史。
 *
 * 系统剪贴板只记得"最近一次"，复制了第二样东西，第一样就没了。输入法这边
 * 常见的需求恰恰是要回头再粘一次刚才那段，所以这里自己留一份。
 *
 * 只存文本。图片、文件之类的一来没法直接粘进大多数输入框，二来占地方，
 * 存下来多半是垃圾。
 *
 * 落盘的格式是一行一条，文本里的反斜杠和换行都转义过，所以一条记录不会
 * 被拆成好几行 —— 否则读回来的时候根本分不清哪几行原本属于同一段话。
 */
public final class ClipboardHistory {

    /** 留太多既没用又占内存，五十条足够回头找东西了。 */
    public static final int MAX_ENTRIES = 50;

    private final List<String> entries = new ArrayList<>();

    /** 记一条新的。重复的内容会被提到最前面，而不是留两个一样的。 */
    public void add(String text) {
        if (text == null) {
            return;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.trim().isEmpty()) {
            return;
        }
        entries.remove(normalized);
        entries.add(0, normalized);
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(entries.size() - 1);
        }
    }

    /** 从最新到最旧。 */
    public List<String> entries() {
        return Collections.unmodifiableList(entries);
    }

    public int size() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public String get(int index) {
        return entries.get(index);
    }

    public void clear() {
        entries.clear();
    }

    public void save(Writer writer) throws IOException {
        for (String entry : entries) {
            writer.write(escape(entry));
            writer.write('\n');
        }
    }

    public void load(Reader reader) throws IOException {
        entries.clear();
        BufferedReader buffered = reader instanceof BufferedReader
                ? (BufferedReader) reader : new BufferedReader(reader);
        String line;
        while ((line = buffered.readLine()) != null) {
            if (line.isEmpty()) {
                continue;
            }
            // 文件里本来就是"最新在前"，直接往后接，不要再走 add 的置顶逻辑
            entries.add(unescape(line));
            if (entries.size() >= MAX_ENTRIES) {
                break;
            }
        }
    }

    private static String escape(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }

    private static String unescape(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\\' || i + 1 >= text.length()) {
                sb.append(c);
                continue;
            }
            char next = text.charAt(++i);
            switch (next) {
                case 'n':
                    sb.append('\n');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case '\\':
                    sb.append('\\');
                    break;
                default:
                    // 认不出来的转义原样保留，别把用户复制的内容吃掉
                    sb.append('\\').append(next);
                    break;
            }
        }
        return sb.toString();
    }
}
