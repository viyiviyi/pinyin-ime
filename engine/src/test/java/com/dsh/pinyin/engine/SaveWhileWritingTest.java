package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.StringWriter;
import java.io.Writer;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 落盘的时候，主线程还在往词库和账本里写 —— 这件事本身不许炸。
 *
 * 背景（1.0.73 的真机崩溃日志）：
 *   java.util.ConcurrentModificationException
 *     at java.util.HashMap$HashIterator.nextNode
 *     at com.dsh.pinyin.engine.UserDictionary.save(UserDictionary.java:223)
 *     at com.dsh.pinyinime.PinyinInputMethod.lambda$saveNow$5(PinyinInputMethod.java:970)
 *     at java.lang.Thread.run
 * 线程名是 ime-engine-save —— 落盘被放在后台线程，而输入法主线程随时在造词、
 * 记学习账本。落盘的实现直接遍历了那些普通 HashMap，于是就炸在迭代器里。
 *
 * 这里要钉住的不是"哪一次巧合"，而是这个性质：**遍历的过程中数据被改写，也不许抛异常**。
 * 写入方只有一个（输入法主线程），读出的是落盘线程，所以这里需要的是"边写边读不炸"，
 * 不是多写方之间的原子性。
 */
public class SaveWhileWritingTest {

    /** 词条数量要撑到序列化结果超过落盘的缓冲区，改写才可能落在遍历途中。 */
    private static final int BIG = 3000;

    /**
     * 一个在**第一次被写入时**去改数据的 Writer。
     *
     * 落盘实现都用 BufferedWriter 包了一层，所以这个回调被调用就意味着缓冲区满了一次。
     * 只要总输出比缓冲区大，第一次调用必然发生在遍历还没结束的时候 —— 此时改数据，
     * 旧实现（HashMap / ArrayList 的迭代器）会在下一次 next() 抛
     * ConcurrentModificationException。
     */
    private static final class MutatingWriter extends Writer {
        private final Runnable onFirstWrite;
        int calls;
        boolean mutated;

        MutatingWriter(Runnable onFirstWrite) {
            this.onFirstWrite = onFirstWrite;
        }

        @Override
        public void write(char[] cbuf, int off, int len) {
            calls++;
            if (!mutated) {
                mutated = true;
                onFirstWrite.run();
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /** 回调只有落在遍历途中，这条测试才算真的测到了东西。 */
    private static void assertMutatedInFlight(MutatingWriter writer) {
        assertTrue("第一次写入没有发生（数据量太小，缓冲没满），这条测试没盖住目标路径",
                writer.mutated);
        assertTrue("写入只发生了一次，说明那是收尾的 flush，改动没落在遍历途中",
                writer.calls >= 2);
    }

    @Test
    public void 用户词库落盘途中被改动不许抛异常() throws Exception {
        UserDictionary dict = new UserDictionary();
        for (int i = 0; i < BIG; i++) {
            dict.record("pinyin" + i, "词组" + i);
        }

        MutatingWriter writer = new MutatingWriter(() -> {
            // 门槛是打满 3 次才算记住（见 UserDictionary.MIN_COUNT）。这里打满它，
            // 好让下面那句断言测的是"记下了"，而不是"到没到门槛"。
            for (int i = 0; i < UserDictionary.MIN_COUNT; i++) {
                dict.record("zzz", "落盘期间新造的词");
            }
        });
        dict.save(writer);

        assertMutatedInFlight(writer);
        assertTrue("落盘期间新造的词应当照常记下", dict.containsWord("落盘期间新造的词"));
    }

    @Test
    public void 学习账本落盘途中被改动不许抛异常() throws Exception {
        LearningStore store = new LearningStore();
        for (int i = 0; i < BIG * 2; i++) {
            store.recordCommit("app.pkg." + i, "词" + i);
        }

        MutatingWriter writer = new MutatingWriter(
                () -> store.recordCommit("later.pkg", "后记的词"));
        store.save(writer);

        assertMutatedInFlight(writer);
        assertTrue("落盘期间记的那一笔应当照常算数",
                store.appBoost("later.pkg", "后记的词") > 0f);
    }

    /**
     * 跨线程的版本：一边造词一边反复落盘，两边都不许抛异常。
     *
     * 这条对着的就是崩溃日志里的现场 —— 两个线程，一个 ime-engine-save 在存，
     * 一个在主线程上造词。
     */
    @Test
    public void 一边造词一边落盘不许抛异常() throws Exception {
        final UserDictionary dict = new UserDictionary();
        for (int i = 0; i < 200; i++) {
            for (int r = 0; r < UserDictionary.MIN_COUNT; r++) {
                dict.record("pinyin" + i, "词组" + i);
            }
        }

        final AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try {
                for (int i = 0; i < 3000; i++) {
                    for (int r = 0; r < UserDictionary.MIN_COUNT; r++) {
                        dict.record("late" + i, "后造的词" + i);
                    }
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "test-writer");
        writer.start();

        try {
            for (int round = 0; round < 200; round++) {
                dict.save(new StringWriter());
            }
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
        }
        writer.join(10000);

        if (failure.get() != null) {
            throw new AssertionError("一边造词一边落盘，炸了：" + failure.get(), failure.get());
        }
        // 每条都打满了门槛，所以"记住的条数"等于"写进去的条数"
        assertEquals(3200, dict.size());
    }

    /**
     * 应用槽位表的导出也是在落盘线程上跑的（{@code saveNow} 里读的是
     * {@code slots.snapshot()}），而主线程切应用时会分配、淘汰槽位。
     *
     * 这里没法像上面两条那样用"同一线程里改"的办法复现 —— 复制是 Collections
     * 拷贝构造里一次做掉的，插不进去。所以这条就用真实的两线程现场。
     */
    @Test
    public void 一边分配应用槽位一边导出不许抛异常() throws Exception {
        final AppSlots slots = new AppSlots(4096);
        for (int i = 0; i < 4000; i++) {
            slots.slotFor("pkg." + i);
        }

        final AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread allocator = new Thread(() -> {
            try {
                // 表已经快满了，每分配一个新包名都会淘汰一个旧的：一边 put 一边 remove
                for (int i = 0; i < 20000; i++) {
                    slots.slotFor("later.pkg." + i);
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "test-allocator");
        allocator.start();

        try {
            for (int round = 0; round < 3000; round++) {
                slots.snapshot();
            }
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
        }
        allocator.join(10000);

        if (failure.get() != null) {
            throw new AssertionError("一边分配槽位一边导出，炸了：" + failure.get(), failure.get());
        }
    }
}
