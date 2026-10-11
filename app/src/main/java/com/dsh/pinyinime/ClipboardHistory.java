package com.dsh.pinyinime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 剪贴板历史与收藏。
 *
 * 系统剪贴板只记得"最近一次"，复制了第二样东西，第一样就没了。输入法这边
 * 常见的需求恰恰是要回头再粘一次刚才那段，所以这里自己留一份。
 *
 * 只存文本。图片、文件之类的一来没法直接粘进大多数输入框，二来占地方，
 * 存下来多半是垃圾。
 *
 * **历史和收藏是两份独立的名单**，不是"历史里的条目打个收藏标记"。这么做
 * 有两个实在的理由：
 *   1. 历史满 {@link #MAX_ENTRIES} 条会把最旧的挤掉，可收藏是用户主动挑出来的，
 *      不能因为后来复制了几十段东西就被连带清掉；
 *   2. 两边的顺序各管各的 —— 历史按时间倒序，收藏按用户自己排的顺序。用户说的
 *      "置顶"就是"把这一条挪到最前面"，两个名单各有一个挪动入口。
 *
 * 落盘的格式是一行一条，文本里的反斜杠和换行都转义过，所以一条记录不会
 * 被拆成好几行 —— 否则读回来的时候根本分不清哪几行原本属于同一段话。
 * 历史和收藏各写一个文件，互不影响。
 */
public final class ClipboardHistory {

    /** 留太多既没用又占内存，五十条足够回头找东西了。 */
    public static final int MAX_ENTRIES = 50;

    /**
     * 收藏的安全阀。
     *
     * 收藏是用户一条条点出来的，正常用不会到这么多；设一个上限只是为了：
     * 万一哪天出了"自动往收藏里塞东西"的 bug，不至于把落盘文件撑到无限大。
     * 到顶之后丢的是**最旧的**那几条收藏，而不是拒绝新的。
     */
    public static final int MAX_FAVORITES = 200;

    /**
     * 剪贴板历史，最新在前。
     *
     * 两个名单都用写时复制的实现，理由和引擎那边一样：落盘在后台线程上遍历
     * 名单（{@code PinyinInputMethod.saveNow}），而主线程随时可能因为用户又复制了
     * 一段东西往名单里写。普通 ArrayList 的迭代器会在遍历途中被改写时抛
     * ConcurrentModificationException。这里的写入很少（一次复制、一次收藏），
     * 读很多，写时复制正合适 —— 读的一方永远不会看到改了一半的名单。
     */
    private final List<String> entries = new CopyOnWriteArrayList<>();
    /** 收藏，最前的那条就是列表里最靠上的。顺序由"收藏/置顶"决定。 */
    private final List<String> favorites = new CopyOnWriteArrayList<>();

    // ------------------------------------------------------------ 历史 ----

    /** 记一条新的。重复的内容会被提到最前面，而不是留两个一样的。 */
    public void add(String text) {
        String normalized = normalize(text);
        if (normalized == null) {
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

    /**
     * 把历史里的一条挪到最前面（长按菜单里的"置顶"）。
     *
     * 这里**不是**给这条打一个"已置顶"的标记 —— 用户明确说过"所有的置顶都是
     * 调整顺序而不是置顶状态"。所以列表上没有小旗子、没有图标，只有位置变了。
     */
    public boolean moveEntryToTop(String text) {
        return moveToTop(entries, text);
    }

    public void clear() {
        entries.clear();
    }

    // ------------------------------------------------------------ 收藏 ----

    public boolean isFavorite(String text) {
        return text != null && favorites.contains(text);
    }

    /** 收藏一条，放在收藏名单的最前面。已经在名单里的不重复加。 */
    public void favorite(String text) {
        String normalized = normalize(text);
        if (normalized == null) {
            return;
        }
        favorites.remove(normalized);
        favorites.add(0, normalized);
        while (favorites.size() > MAX_FAVORITES) {
            favorites.remove(favorites.size() - 1);
        }
    }

    /** 取消收藏。只从收藏名单里拿掉，剪贴板历史里的那条不动。 */
    public boolean unfavorite(String text) {
        return text != null && favorites.remove(text);
    }

    /** 收藏名单，前面的排在列表上面。 */
    public List<String> favorites() {
        return Collections.unmodifiableList(favorites);
    }

    public int favoriteCount() {
        return favorites.size();
    }

    public boolean hasFavorites() {
        return !favorites.isEmpty();
    }

    /** 把收藏的一条挪到最前面。和历史那边的"置顶"是同一件事，只是换了个名单。 */
    public boolean moveFavoriteToTop(String text) {
        return moveToTop(favorites, text);
    }

    // ------------------------------------------------------------ 编辑 ----

    /**
     * 改一条的内容，**两个名单一起改**。
     *
     * 为什么两边都改：同一条内容可能既在历史里、又被收藏了，用户长按它点"编辑"
     * 想改的是"这条内容"，不是"历史里的那一份"。只改一边会留下两份不一样的文本，
     * 下次看到就得猜哪个是新的。
     *
     * 位置保持不动 —— 编辑是改内容，不是"用过一次"，不该让它跳到最前面。
     * 改成空内容直接拒绝：空条目粘出去什么也没有，留在列表里只会占位置。
     *
     * @return 有没有真的改到东西
     */
    public boolean edit(String oldText, String newText) {
        String normalized = normalize(newText);
        if (oldText == null || normalized == null) {
            return false;
        }
        boolean touched = replaceInPlace(entries, oldText, normalized);
        touched |= replaceInPlace(favorites, oldText, normalized);
        return touched;
    }

    // ------------------------------------------------------------ 内部 ----

    /** 空白内容一律不收，换行统一成 \n。返回 null 表示"这条不要"。 */
    private static String normalize(String text) {
        if (text == null) {
            return null;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        return normalized.trim().isEmpty() ? null : normalized;
    }

    private static boolean moveToTop(List<String> list, String text) {
        if (text == null || !list.remove(text)) {
            return false;
        }
        list.add(0, text);
        return true;
    }

    /**
     * 把 list 里的 oldText 换成 newText，保持它原来的位置。
     *
     * 新内容如果名单里已经有了，就只删不插 —— 结果是"两条并成一条"，
     * 而不是留下两条一模一样的。
     */
    private static boolean replaceInPlace(List<String> list, String oldText, String newText) {
        int at = list.indexOf(oldText);
        if (at < 0) {
            return false;
        }
        list.removeAll(Collections.singletonList(oldText));
        if (!list.contains(newText)) {
            list.add(Math.min(at, list.size()), newText);
        }
        return true;
    }

    // ------------------------------------------------------------ 落盘 ----

    public void save(Writer writer) throws IOException {
        writeAll(writer, entries);
    }

    public void load(Reader reader) throws IOException {
        entries.clear();
        entries.addAll(readAll(reader, MAX_ENTRIES));
    }

    public void saveFavorites(Writer writer) throws IOException {
        writeAll(writer, favorites);
    }

    public void loadFavorites(Reader reader) throws IOException {
        favorites.clear();
        favorites.addAll(readAll(reader, MAX_FAVORITES));
    }

    private static void writeAll(Writer writer, List<String> list) throws IOException {
        for (String entry : list) {
            writer.write(escape(entry));
            writer.write('\n');
        }
    }

    private static List<String> readAll(Reader reader, int limit) throws IOException {
        List<String> out = new ArrayList<>();
        BufferedReader buffered = reader instanceof BufferedReader
                ? (BufferedReader) reader : new BufferedReader(reader);
        String line;
        while ((line = buffered.readLine()) != null) {
            if (line.isEmpty()) {
                continue;
            }
            // 文件里本来就是"最前在前"，直接往后接，不要再走 add 的置顶逻辑
            out.add(unescape(line));
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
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
