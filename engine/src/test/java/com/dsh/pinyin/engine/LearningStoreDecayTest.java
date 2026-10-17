package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;

/**
 * 使用分的记法与衰减。
 *
 * 用户给的口径：每个词都有分，用得越多越高，长时间不用往下掉，但**只掉"用出来
 * 的那部分"** —— 内置词掉回词库给它的词频，用户词掉回它出生时那个高基础分，
 * 任何情况下都不会低于它自己的原始值。
 *
 * 衰减是**惰性**的：不遍历任何表，只在算到某个词的时候看它一眼，按距上次更新
 * 多久减一档，减完写回并更新时间戳。所以这里可以直接喂一个"未来的时刻"来模拟
 * 过了多少天。
 */
public class LearningStoreDecayTest {

    private static final long DAY = 24L * 3600 * 1000;

    @Test
    public void 用出来的分按档递减且不会变成负数() {
        LearningStore store = new LearningStore();
        for (int i = 0; i < 10; i++) {
            store.recordCommit("com.test.app", "啥");
        }
        long now = System.currentTimeMillis();

        assertEquals("3 天以内不扣", 10, store.decayedUse("啥", now + 2 * DAY));
        assertEquals("3 到 7 天留六成", 6, store.decayedUse("啥", now + 5 * DAY));
        assertEquals("7 到 30 天留三成（从 6 再扣）", 1, store.decayedUse("啥", now + 20 * DAY));
        assertEquals("超过 30 天扣光，只留给基础词频那一份", 0,
                store.decayedUse("啥", now + 100 * DAY));
    }

    @Test
    public void 同一段空闲只会被扣一次() {
        LearningStore store = new LearningStore();
        for (int i = 0; i < 10; i++) {
            store.recordCommit("com.test.app", "啥");
        }
        long now = System.currentTimeMillis();

        assertEquals("过了 5 天，扣到 6", 6, store.decayedUse("啥", now + 5 * DAY));
        assertEquals("同一时刻再问一次还是 6，不会连着扣两遍", 6,
                store.decayedUse("啥", now + 5 * DAY));
    }

    @Test
    public void 再用一次就把时间刷回来() {
        LearningStore store = new LearningStore();
        for (int i = 0; i < 10; i++) {
            store.recordCommit("com.test.app", "啥");
        }
        long now = System.currentTimeMillis();

        assertEquals("先过 5 天，扣到 6", 6, store.decayedUse("啥", now + 5 * DAY));
        store.recordCommit("com.test.app", "啥");
        assertEquals("又用了一次，接着的两天里不再扣", 7,
                store.decayedUse("啥", now + 2 * DAY));
    }

    @Test
    public void 使用分和它的时间戳要能存能读() throws IOException {
        LearningStore store = new LearningStore();
        for (int i = 0; i < 5; i++) {
            store.recordCommit("com.test.app", "啥");
        }
        StringWriter out = new StringWriter();
        store.save(out);

        LearningStore fresh = new LearningStore();
        fresh.load(new StringReader(out.toString()));
        long now = System.currentTimeMillis();
        assertEquals("读回来之后使用分还在", 5, fresh.decayedUse("啥", now + 2 * DAY));
    }

    @Test
    public void 移除一个词会把它的使用分一起清掉() {
        LearningStore store = new LearningStore();
        for (int i = 0; i < 5; i++) {
            store.recordCommit("com.test.app", "啥");
        }
        store.forget("啥");
        long now = System.currentTimeMillis();
        assertEquals("移除之后不该还有分", 0, store.decayedUse("啥", now + 2 * DAY));
    }

    @Test
    public void 清空学习数据会把使用分清光() {
        LearningStore store = new LearningStore();
        for (int i = 0; i < 5; i++) {
            store.recordCommit("com.test.app", "啥");
        }
        store.clear();
        long now = System.currentTimeMillis();
        assertEquals("清空之后不该还有分", 0, store.decayedUse("啥", now + 2 * DAY));
    }

    @Test
    public void 补记组成字会动它的使用分() {
        LearningStore store = new LearningStore();
        long now = System.currentTimeMillis();
        store.recordCommit("com.test.app", "天气");
        for (char ch : "天气".toCharArray()) {
            store.recordWordPart(String.valueOf(ch));
        }
        assertEquals("整词该记一次", 1, store.decayedUse("天气", now + DAY));
        assertEquals("「天」该记一次", 1, store.decayedUse("天", now + DAY));
        assertEquals("「气」该记一次", 1, store.decayedUse("气", now + DAY));
    }

    @Test
    public void 补记组成字不会把上屏总数撑大() {
        LearningStore store = new LearningStore();
        store.recordCommit("com.test.app", "天气");
        for (char ch : "天气".toCharArray()) {
            store.recordWordPart(String.valueOf(ch));
        }
        // 只上屏了一次（一个词），补记的两个字不该算成两次额外的上屏
        assertEquals("总上屏数应当还是 1", 1L, store.totalCommits());
    }
}
