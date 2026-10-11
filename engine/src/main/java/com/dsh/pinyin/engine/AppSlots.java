package com.dsh.pinyin.engine;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 应用槽位表：把包名映射成模型里的一个固定下标。
 *
 * 模型的应用嵌入是一张 APP_SLOTS × APP_EMBED 的表，不可能给每个装过的应用
 * 都留一行，所以这里做一层固定容量的映射：新应用占用空槽位，槽位用满之后
 * 淘汰最久没被用到的那个。槽位 0 固定留给"通用"（包名未知、或者用户还没在
 * 任何应用里形成习惯时走这里），不参与分配。
 *
 * 淘汰掉某个应用只是让它的专属偏好暂时失效，学到的东西跟着槽位走；
 * 它下次被打开时会重新占一个槽位从头学。这个取舍换来的是内存恒定、代码简单。
 */
public final class AppSlots {

    /** 通用槽位的下标。 */
    public static final int GENERAL = 0;
    /** 包名未知时用的占位。 */
    public static final String UNKNOWN_PACKAGE = "";

    private final int capacity;
    /**
     * 包名 → 槽位下标。
     *
     * 用并发容器是因为 {@link #snapshot()} 是在**落盘线程**上跑的：它要遍历这张
     * 表复制一份出来，而主线程随时可能因为切到新应用而分配槽位（那会 put 一个、
     * 淘汰时再 remove 一个）。普通 HashMap 被这么一边遍历一边改，会抛
     * ConcurrentModificationException —— 和 1.0.73 崩溃日志里用户词库那一处是
     * 同一个毛病。
     */
    private final Map<String, Integer> slotOf = new ConcurrentHashMap<>();
    private final String[] owner;
    private final long[] lastUsed;
    private long clock;

    public AppSlots() {
        this(ModelConfig.APP_SLOTS);
    }

    public AppSlots(int capacity) {
        if (capacity < 2) {
            throw new IllegalArgumentException("槽位数至少要有 2 个（一个留给通用）");
        }
        this.capacity = capacity;
        this.owner = new String[capacity];
        this.lastUsed = new long[capacity];
        this.owner[GENERAL] = UNKNOWN_PACKAGE;
    }

    /** 取（必要时分配）某个应用的槽位。 */
    public int slotFor(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return GENERAL;
        }
        Integer existing = slotOf.get(packageName);
        if (existing != null) {
            lastUsed[existing] = ++clock;
            return existing;
        }

        int target = -1;
        for (int i = 1; i < capacity; i++) {
            if (owner[i] == null) {
                target = i;
                break;
            }
        }
        if (target < 0) {
            long oldest = Long.MAX_VALUE;
            for (int i = 1; i < capacity; i++) {
                if (lastUsed[i] < oldest) {
                    oldest = lastUsed[i];
                    target = i;
                }
            }
            String evicted = owner[target];
            if (evicted != null) {
                slotOf.remove(evicted);
            }
        }
        owner[target] = packageName;
        lastUsed[target] = ++clock;
        slotOf.put(packageName, target);
        return target;
    }

    /** 某个槽位现在归谁；空槽位返回 null，通用槽位返回空串。 */
    public String ownerOf(int slot) {
        return slot >= 0 && slot < capacity ? owner[slot] : null;
    }

    /** 当前已经分配出去的应用数量。 */
    public int assignedCount() {
        return slotOf.size();
    }

    public int capacity() {
        return capacity;
    }

    /** 导出映射，用于落盘。 */
    public Map<String, Integer> snapshot() {
        return new HashMap<>(slotOf);
    }

    /** 从落盘的数据恢复。恢复时按原有下标放回，不重新分配。 */
    public void restore(Map<String, Integer> mapping) {
        if (mapping == null) {
            return;
        }
        for (Map.Entry<String, Integer> entry : mapping.entrySet()) {
            String pkg = entry.getKey();
            Integer slot = entry.getValue();
            if (pkg == null || pkg.isEmpty() || slot == null) {
                continue;
            }
            if (slot < 1 || slot >= capacity) {
                continue;
            }
            owner[slot] = pkg;
            lastUsed[slot] = ++clock;
            slotOf.put(pkg, slot);
        }
    }
}
