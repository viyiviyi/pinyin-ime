package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.ImageView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.dsh.pinyin.engine.ImeEngine;
import com.dsh.pinyin.engine.ModelConfig;
import com.dsh.pinyin.engine.ModelSerializer;
import com.dsh.pinyin.engine.NeuralRanker;
import com.dsh.pinyin.engine.PinyinDict;
import com.dsh.pinyin.engine.PinyinModel;
import com.dsh.pinyin.engine.Vocabulary;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Android 这一层的测试，跑在 JVM 上（Robolectric）。
 *
 * 重点验三件事：内置的 assets 真的能读出来、自绘键盘的命中区域没算错、
 * 输入法服务从加载引擎到算出候选这条链路是通的。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class PinyinImeAndroidTest {

    private static Application app() {
        return RuntimeEnvironment.getApplication();
    }

    /**
     * 领域词表要真的进音节树：`bd` 第一位出「报单」，`wrzs` 出「无人值守」。
     *
     * 它走的是运行时注入（assets/domain-words.txt），不是内置词库 ——
     * 内置词库一改，模型按单字词频算的 vocabHash 就对不上，模型会拒绝加载。
     * 所以这条断言同时也在守"注入这条通道没断"。
     */
    @Test
    public void 领域词打简拼就能出来() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        for (char c : "bd".toCharArray()) {
            service.onLetter(c);
        }
        List<String> candidates = service.currentCandidatesForTest();
        assertTrue("bd 应该出「报单」，实际前 5 个：" + candidates.subList(0, Math.min(5, candidates.size())),
                candidates.contains("报单"));
        // 第 1 位可能是英文候选（原样输出 bd），跳过它比"排第一"更稳
        int firstChinese = -1;
        for (int i = 0; i < candidates.size(); i++) {
            String word = candidates.get(i);
            if (word.length() > 0 && word.charAt(0) > 0x4e00 && word.charAt(0) < 0x9fa5) {
                firstChinese = i;
                break;
            }
        }
        assertEquals("bd 的第一个中文候选该是「报单」，实际：" + candidates.subList(0, 5),
                "报单", candidates.get(firstChinese));

        clearComposing(service);
        for (char c : "wrzs".toCharArray()) {
            service.onLetter(c);
        }
        assertTrue("wrzs 应该出「无人值守」，实际：" + service.currentCandidatesForTest(),
                service.currentCandidatesForTest().contains("无人值守"));
    }

    /**
     * 设置页里拨开关，**不切输入法**，正在跑的这一份要立刻跟着变。
     *
     * 走的是设置页真正调的那条路（{@link PinyinInputMethod#applyLiveSettings()}），
     * 不是测试专用的 setter —— 要守的就是"不用重启"这件事本身。
     */
    @Test
    public void 设置页拨模型开关立刻生效不用切输入法() throws Exception {
        PinyinInputMethod service = startService();
        waitFor(service::isEngineReadyForTest, 60_000);
        String longInput = "mingtianwoyaoqugongsi";

        // 设置页写偏好 + 叫一下，输入法这边马上就该按新值来
        app().getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putBoolean("modelEnabled", false).apply();
        PinyinInputMethod.applyLiveSettings();
        assertFalse("拨完开关该立刻关掉模型", service.modelEnabledForTest());
        assertFalse("引擎那层也得跟着关",
                service.engineForTest().isModelEnabled());

        clearComposing(service);
        for (char c : longInput.toCharArray()) {
            service.onLetter(c);
        }
        assertFalse("模型关掉之后不该再有整句解码候选",
                service.visibleCandidatesForTest().contains("明天我要去公司"));

        // 再拨回去
        app().getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putBoolean("modelEnabled", true).apply();
        PinyinInputMethod.applyLiveSettings();
        assertTrue("拨回来该立刻重新打开", service.modelEnabledForTest());
        clearComposing(service);
        for (char c : longInput.toCharArray()) {
            service.onLetter(c);
        }
        assertTrue("重新打开模型后该恢复整句候选",
                service.visibleCandidatesForTest().contains("明天我要去公司"));
    }

    @Test
    public void 模型关掉之后不再出整句候选() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        // 11 个音节整串：词库那条路拼不出整句，只有模型能给
        String longInput = "mingtianwoyaoqugongsi";
        for (char c : longInput.toCharArray()) {
            service.onLetter(c);
        }
        List<String> withModel = service.visibleCandidatesForTest();
        assertTrue("前提：模型开着时该能解出整句，实际前 5 个："
                        + withModel.subList(0, Math.min(5, withModel.size())),
                withModel.contains("明天我要去公司"));

        service.setModelEnabledForTest(false);
        assertFalse("开关该关掉了", service.modelEnabledForTest());
        clearComposing(service);
        for (char c : longInput.toCharArray()) {
            service.onLetter(c);
        }
        assertFalse("模型关掉之后不该再有整句解码候选",
                service.visibleCandidatesForTest().contains("明天我要去公司"));

        // 再打开应该恢复
        service.setModelEnabledForTest(true);
        clearComposing(service);
        for (char c : longInput.toCharArray()) {
            service.onLetter(c);
        }
        assertTrue("重新打开模型后该恢复整句候选",
                service.visibleCandidatesForTest().contains("明天我要去公司"));
    }

    @Test
    public void 内置词库能读出来并查到词() throws Exception {
        try (InputStream in = app().getAssets().open("pinyin.dict")) {
            PinyinDict dict = PinyinDict.load(in);
            assertTrue("词条数应该过两万，实际 " + dict.size(), dict.size() > 20000);
            assertTrue("应该能查到「你好」", contains(dict.exact("ni'hao"), "你好"));
            assertTrue("应该能查到「中国」", contains(dict.exact("zhong'guo"), "中国"));
        }
    }

    /**
     * 随包发的模型要能读出来。
     *
     * <p>现在只剩一个 {@code pinyin.model}（旧的字级模型）：候选排序和联想，因果注意力。
     * {@code pinyin-py.model} 已经拿掉了 —— 它是"用模型生成候选"的那条路，一次整串
     * 前向桌面 30~94 毫秒、包体 26MB，而用户要的是算法出候选、模型只排序。
     */
    @Test
    public void 内置的模型都能读出来() throws Exception {
        PinyinDict dict;
        try (InputStream in = app().getAssets().open("pinyin.dict")) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);

        try (InputStream in = app().getAssets().open("pinyin.model")) {
            NeuralRanker ranker = ModelSerializer.load(in, vocab);
            assertEquals(ModelConfig.CHARS, ranker.tokenCount());
            NeuralRanker.Context ctx = ranker.context(vocab.charsOf("今天"));
            float score = ranker.score(ctx, vocab.idOf("实"));
            assertTrue("打分不该是 NaN/无穷", Float.isFinite(score));
        }
    }

    // ------------------------------------------------------------ 键盘 ----

    @Test
    public void 键盘点击能命中正确的按键() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 坐标一律按量出来的键中心取。早先这里是写死的 (55,75)/(1000,390)/(540,529)，
        // 底排一改权重，"空格中心"就落到空隙里去了 —— 布局变了测试却看不出来。
        tap(view, view.centerXForTest("q"), view.centerYForTest("q"));
        assertEquals("letter:q", events.get(0));

        // 第三行最后一个键（退格）
        tap(view, view.centerXForTest("⌫"), view.centerYForTest("⌫"));
        assertEquals("backspace", events.get(1));

        // 底排的空格
        tap(view, view.centerXForTest("空格"), view.centerYForTest("空格"));
        assertEquals("space", events.get(2));
    }

    /**
     * 手指滑到别的键上再松手，**什么都不该出**。
     *
     * 以前这里是"改主意"：按下 q、划到空格上松手，就按空格。用户的真实体验是
     * 误触 —— 手指在键盘上蹭过去，停在别的键上抬手，就凭空多打一个字。他的口径是：
     * 滑动开始那个键没有滑动动作被触发，那也不能触发最后停的那个键。
     */
    @Test
    public void 手指划到别的键上松手什么都不出() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 在 q 上按下，划到空格上再松开：q 没有"往上滑到空格"这种动作，这一下作废
        float qx = view.centerXForTest("q");
        float qy = view.centerYForTest("q");
        float sx = view.centerXForTest("空格");
        float sy = view.centerYForTest("空格");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, qx, qy, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, sx, sy, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, sx, sy, 0));
        assertTrue("滑到别的键上松手不该出字，实际：" + events, events.isEmpty());

        // 同一排横着滑也一样：a 按下、滑到 s 松手，不出 s
        float ax = view.centerXForTest("a");
        float ay = view.centerYForTest("a");
        float dx = view.centerXForTest("s");
        float dy = view.centerYForTest("s");
        long t2 = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, ax, ay, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t2, t2 + 30, MotionEvent.ACTION_MOVE, dx, dy, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t2, t2 + 60, MotionEvent.ACTION_UP, dx, dy, 0));
        assertTrue("横着划到隔壁键上也不该出字，实际：" + events, events.isEmpty());
    }

    /** 在键里按下、手指原地抖一下（没挪出这个键），照常出这个键。 */
    @Test
    public void 键内抖动仍然出这个键() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float x = view.centerXForTest("g");
        float y = view.centerYForTest("g");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_MOVE, x + 4, y + 3, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x + 4, y + 3, 0));
        assertEquals("letter:g", events.get(0));
    }

    @Test
    public void 落在键与键之间的缝里也不算漏() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // q 和 w 之间那道缝。以前落在这条竖线上抬手，keyAt 返回 null，这一下就
        // 白点了 —— 快速连点时手指落点本来就散，漏的往往正是这一下。
        RectF q = view.boundsForTest("q");
        RectF w = view.boundsForTest("w");
        float gap = w.left - q.right;
        assertTrue("q 和 w 之间本来就该留缝，实际 " + gap, gap > 0f);

        float y = q.centerY();
        tap(view, q.right + gap * 0.25f, y);
        assertEquals("缝里偏 q 一侧该算 q", "letter:q", events.get(0));
        tap(view, w.left - gap * 0.25f, y);
        assertEquals("缝里偏 w 一侧该算 w", "letter:w", events.get(1));
    }

    /**
     * 整块键盘上不该有"点不出东西"的地方。
     *
     * 这是上面那个漏键问题的根：判定区如果只等于画出来的矩形，按键之间的缝、
     * 以及键盘最外圈的边距就都是死区，手指落进去这一下就白点。这里直接问几何，
     * 把每个像素都问一遍 —— 走手势太慢，扫不完一整块键盘。
     */
    @Test
    public void 键盘上没有点不出东西的死区() {
        for (int page : new int[]{KeyboardView.PAGE_LETTERS, KeyboardView.PAGE_GRID}) {
            KeyboardView view = newKeyboard();
            view.setPage(page);
            relayout(view);

            int width = 1080;
            int height = view.getMeasuredHeight();
            assertTrue("键盘得先量出高度", height > 0);

            // 键盘顶那一小条留白本来就不该有键，从第一排开始扫
            float topInset = page == KeyboardView.PAGE_LETTERS
                    ? view.boundsForTest("q").top : 0f;
            List<String> dead = new ArrayList<>();
            for (int y = (int) topInset; y < height && dead.size() < 5; y += 3) {
                for (int x = 0; x < width; x += 3) {
                    if (view.hitLabelForTest(x, y) == null) {
                        dead.add("(" + x + "," + y + ")");
                        if (dead.size() >= 5) {
                            break;
                        }
                    }
                }
            }
            assertTrue("第 " + page + " 页上这些位置按下去一个键都算不到：" + dead,
                    dead.isEmpty());
        }
    }

    @Test
    public void 上滑时手指跑出键外也算数() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 往上推大半个键高之后，手指其实已经落在键盘上方的空白处了，
        // 但只要横向还在这个键里，就该判成上滑而不是"什么键都没按到"
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 55, 120, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, 55, 0, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, 55, 0, 0));
        assertEquals("swipe:1", events.get(0));
    }

    @Test
    public void 键盘高度随宽度走() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = view.getMeasuredHeight();
        assertTrue("键盘高度该是宽度的一半多一点，实际 " + height,
                height > 1080 * 0.4 && height < 1080 * 0.7);
    }

    // -------------------------------------------------------- 输入法服务 ----

    @Test
    public void 输入法服务能建出界面并算出候选() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        View inputView = service.onCreateInputView();
        assertNotNull(inputView);
        assertTrue(inputView instanceof LinearLayout);

        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull("引擎加载失败：" + service.loadErrorForTest(), service.loadErrorForTest());

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
            shadowOf(Looper.getMainLooper()).idle();
        }
        assertEquals("nihao", service.composingForTest());

        List<String> candidates = service.visibleCandidatesForTest();
        assertFalse("应该算出候选", candidates.isEmpty());
        assertTrue("候选里应该有「你好」，实际：" + candidates, candidates.contains("你好"));

        // 退格应当从拼音串尾部删掉一个字母
        service.onBackspace();
        assertEquals("niha", service.composingForTest());
    }

    /**
     * 滑一下候选栏，就能就地补全当前这一段的拼音。
     *
     * 这是"首字母信息量不够"的解法：打 lxygwqf 时「落」在 l 开头的几百个字里
     * 排第 55，与其让用户去翻，不如让他补两个字母变成 luo，直接进前三。
     */
    @Test
    public void 滑一下候选栏就能就地补全拼音() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull(service.loadErrorForTest());

        for (char c : "lxygwqf".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("lxygwqf", service.composingForTest());
        assertEquals("没滑候选之前不该进编辑模式", -1, service.editCursorForTest());

        // 用户横向滑了候选栏 —— 他在挑字，这时候进入编辑模式
        service.enterEditModeForTest();
        assertEquals("光标该停在第一个候选吃完的那一段后面", 1, service.editCursorForTest());
        assertEquals("拼音行里该标出光标", "l|xygwqf", service.composingViewTextForTest());

        // 敲 uo 把第一段补全成 luo
        service.onLetter('u');
        service.onLetter('o');
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("字母该插在光标处，不是接在末尾",
                "luoxygwqf", service.composingForTest());
        assertEquals("luo|xygwqf", service.composingViewTextForTest());

        List<String>补全后 = service.visibleCandidatesForTest();
        assertTrue("补全之后候选里该有「落」，实际：" + 补全后, 补全后.contains("落"));
        // 补全前「落」在 l 开头的几百个字里排第 55，补两个字母之后到第 15。
        // 进不了前三是因为后面还挂着 xygwqf，还会产生别的候选。
        int rank = 补全后.indexOf("落");
        assertTrue("补全之后「落」该明显靠前，实际第 " + (rank + 1) + " 位", rank < 30);

        // 退格删的是光标前面那个字母，不是末尾那个
        service.onBackspace();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("luoxygwqf 删掉第 3 个字母 o，该剩 luxygwqf",
                "luxygwqf", service.composingForTest());
        assertEquals("lu|xygwqf", service.composingViewTextForTest());
    }

    /**
     * 拼音浮动条要**浮**在候选栏上方，而且**不占输入法窗口的高度**。
     *
     * 这是返工过一次的地方。第一版把它做成根布局里的一行 —— 位置确实在候选栏
     * 上面，但它占一行高度：一敲字母输入法窗口就长高，宿主应用被重新排版，用户
     * 正在打字的那个输入框跟着上下跳一次，每打一个字母跳一次。现在它挂在弹层上，
     * 窗口高度跟拼音有没有、有多长完全无关。
     *
     * 所以这里断言的重点是"它不在布局里"，位置在第几反而是次要的：只要还在
     * 根布局里，不管排第几都会撑高窗口。
     */
    @Test
    public void 拼音浮动条浮在候选栏上方且不占窗口高度() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull(service.loadErrorForTest());

        View bar = service.composingBarForTest();
        assertNotNull("拼音浮动条该建出来", bar);

        // 这一条是整件事的关键：不在根布局里，就撑不高输入法窗口。
        assertFalse("拼音条不该是根布局的子 View（否则会撑高窗口、让输入框跳）",
                isDescendantOf(bar, (ViewGroup) service.rootViewForTest()));

        // 也不在候选栏里面 —— 那样宽度照样会被拼音吃掉。
        assertFalse("拼音条不该是候选栏的子 View",
                isDescendantOf(bar, service.candidateScrollForTest()));

        assertFalse("没在拼拼音时它不该露着", service.composingShownForTest());
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("有拼音时它该露出来", service.composingShownForTest());
        assertEquals("nihao", service.composingViewTextForTest());

        // 拼音落下去之后要重新收起来，否则屏幕上会一直挂着一条空的浮动条
        for (int i = 0; i < 8; i++) {
            service.onBackspace();
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertFalse("拼音清空后它该收起来", service.composingShownForTest());
    }

    /**
     * 候选栏压缩到 37dp，拼音条取的是压缩前那一行（46dp）的 2/5。
     */
    @Test
    public void 候选栏与拼音条的高度符合约定() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        float density = service.getResources().getDisplayMetrics().density;

        assertEquals("候选栏该是 37dp（原来是 46dp，压缩 1/5）",
                Math.round(37 * density), service.barHeightForTest());
        assertEquals("拼音条该是 18dp（46dp 的 2/5）",
                Math.round(18 * density), service.composingHeightForTest());
        assertTrue("拼音条该明显矮于候选栏",
                service.composingHeightForTest() * 2 <= service.barHeightForTest());
    }

    /**
     * 每打一个字母都要重新量浮层的宽度。
     *
     * 这是真机上坏过的：弹层一旦显示，尺寸就定住了，改 TextView 的文字**不会**
     * 让它重新测量。表现是——打一个字母正常，打到第二个字母起屏幕上什么都不显示
     * （文字被 TruncateAt.START 整条省略了），看着像"宽度被写死"。
     *
     * 断言的是"有没有重新量"，不是量出来多少：Robolectric 没有真实字体，
     * `measureText` 恒返回 0，宽度值永远是兜底值，看不出变没变。
     */
    @Test
    public void 每打一个字母都重新量浮层宽度() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));

        service.onLetter('n');
        shadowOf(Looper.getMainLooper()).idle();
        int one = service.composingMeasureCountForTest();
        assertTrue("打第一个字母时该量过宽度，实际 " + one, one > 0);

        for (char c : "ihaozhongguoren".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idle();
        int many = service.composingMeasureCountForTest();
        assertTrue("每多一个字母都该重新量一次，实际 " + one + " → " + many, many > one);

        // 宽度还有上限：整句拼音三四十个字母，铺满屏幕就荒唐了
        int cap = service.composingWidthCapForTest();
        int screen = service.getResources().getDisplayMetrics().widthPixels;
        assertTrue("宽度上限该是正的，实际 " + cap, cap > 0);
        assertTrue("宽度上限不该超过屏幕，实际 " + cap + " vs " + screen, cap <= screen);
    }

    /**
     * 按下字母的那一刻，候选计算必须还没跑 —— 它应该挂在后台。
     *
     * <p>这条正面守住"打字不再等前向"这件事。长拼音一次前向在手机上是几十上百
     * 毫秒，压在主线程序上就是打字卡；改回同步算，这里立刻变红。
     */
    @Test
    public void 打完字母之后候选计算还挂在后台() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        assertFalse("前提：一开始没有待办", service.candidatePendingForTest());
        service.onLetter('n');
        assertTrue("按下字母之后候选该排在后台，实际已经同步算完了",
                service.candidatePendingForTest());
        // 算完（flush）之后待办清掉，读到的是这一串的结果
        assertFalse(service.currentCandidatesForTest().isEmpty());
        assertFalse("flush 之后不该还有待办", service.candidatePendingForTest());
    }

    /**
     * 按键过程中候选栏不动，停手才算、一次出最终顺序。
     *
     * <p>以前是"先画一版不含模型的、模型算完再整批替换"，用户会看到候选先出来
     * 再变一遍顺序。现在候选只出一次，代价是停手之前候选栏是空的。
     */
    @Test
    public void 按下字母之后不立刻出候选停手才出() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        service.onLetter('n');
        assertTrue("按键过程中候选栏该是空的",
                service.visibleCandidatesForTestWithoutFlush().isEmpty());
        shadowOf(Looper.getMainLooper()).idleFor(300,
                java.util.concurrent.TimeUnit.MILLISECONDS);
        boolean appeared = waitFor(() -> {
            shadowOf(Looper.getMainLooper()).idleFor(100,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            return !service.visibleCandidatesForTestWithoutFlush().isEmpty();
        }, 5_000);
        assertTrue("停手之后该出候选，实际一直空", appeared);
        List<String> shown = service.visibleCandidatesForTestWithoutFlush();
        assertTrue("打 n 该出「你」「呢」这类词，实际：" + shown, shown.contains("你"));
    }

    /**
     * 停手之后算出来的完整候选里有「你好」，而且只算一次。
     *
     * <p>现在候选只出一次：按键过程中候选栏是空的，停手算完直接摆最终顺序。
     */
    @Test
    public void 停手之后一次算出完整候选() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        assertTrue("按键过程中候选栏该是空的",
                service.visibleCandidatesForTestWithoutFlush().isEmpty());

        shadowOf(Looper.getMainLooper()).idleFor(400, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertTrue("停手之后该算出候选", service.candidateComputationsForTest() >= 1);
        boolean filled = waitFor(() -> {
            shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS);
            List<String> now = service.visibleCandidatesForTestWithoutFlush();
            return !now.isEmpty() && now.contains("你好");
        }, 5_000);
        assertTrue("停手之后候选栏该有「你好」", filled);
    }

    /**
     * 停手之后候选栏里该有「你好」，不需要谁再点一下。
     *
     * <p>这条直接读界面上的候选条，守的是"算完真的画上去了"这条链路。
     */
    @Test
    public void 停手之后候选栏里出现你好() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idleFor(400, java.util.concurrent.TimeUnit.MILLISECONDS);
        boolean shown = waitFor(() -> {
            shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS);
            List<String> now = service.visibleCandidatesForTestWithoutFlush();
            return now.contains("你好");
        }, 5_000);
        assertTrue("停手之后候选栏里该有「你好」", shown);
    }

    /**
     * 按空格上屏的必须正是屏幕上摆着的第一个词。
     *
     * <p>这里曾经出过问题：上屏前又重算了一版完整候选，于是"看到的"和
     * "上屏的"不是一个词（实测 `keeyi` 快版第一是「可以」、完整版第一是「刻意」）。
     */
    @Test
    public void 按空格上屏的是屏幕上摆着的第一个词() throws Exception {
        PinyinInputMethod service = startService();
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });
        clearComposing(service);
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        // 现在候选是停手才算的：先让防抖过去、算出候选，再取屏幕上第一个。
        shadowOf(Looper.getMainLooper()).idleFor(400, java.util.concurrent.TimeUnit.MILLISECONDS);
        waitFor(() -> {
            shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS);
            return !service.visibleCandidatesForTestWithoutFlush().isEmpty();
        }, 5_000);
        String shownFirst = service.visibleCandidatesForTestWithoutFlush().get(0);
        service.onSpace();
        assertFalse("该上屏一个词，实际没有", committed.isEmpty());
        assertEquals("上屏的该是屏幕上第一个", shownFirst, committed.get(0));
    }

    /**
     * 打字过程中不算候选，停手才算。
     *
     * <p>这条守住"每个字母都算一次"那个毛病：连打五个字母之后待办还挂着，
     * 说明中间一次都没算。要是哪天又改回逐键立刻算，这里会变红。
     */
    @Test
    public void 每按一个字母都会把候选排上去算() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        int before = service.candidateComputationsForTest();
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
            shadowOf(Looper.getMainLooper()).idle();
        }
        // 用户要的是"打一个音节就出候选"，所以每个字母都要提交一次计算；
        // 代次会把前面那几次的结果丢掉，屏幕上只留最后那批。
        assertTrue("连打五个字母该提交过计算，实际 "
                        + (service.candidateComputationsForTest() - before),
                service.candidateComputationsForTest() - before >= 1);
    }

    /**
     * 停手之后算出来的候选，必须对应**最后那串拼音**。
     *
     * <p>这条守的是"代次"那套逻辑：中间那些输入的结果算出来也没人要，
     * 一旦画错屏，用户按空格就会选错词。
     */
    @Test
    public void 连打多个字母之后候选对应的是最后那串() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        // 一次 flush 把待办算完，中间那些被取代的输入不该留下任何痕迹
        List<String> candidates = service.currentCandidatesForTest();
        assertFalse("该拿到候选，实际空", candidates.isEmpty());
        assertTrue("nihao 的第一批里该有「你好」，实际：" + candidates.subList(0, Math.min(8, candidates.size())),
                candidates.contains("你好"));
        assertEquals("候选对应的拼音该是最后那串", "nihao", service.composingForTest());
    }

    /**
     * 后台算完要自己刷到候选栏上，不需要谁再点一下。
     *
     * <p>用轮询等，是因为这一步天然是异步的：算完在后台线程，画到界面上要回
     * 主线程。测的是"这条链路真的通了"，而不是某个时间点。
     */
    @Test
    public void 候选在后台算完之后自己会出现在候选栏上() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        // 不调用任何测试读到候选的钩子（那些会同步 flush），只让主线程跑回调
        boolean appeared = waitFor(() -> {
            // 候选是"停手之后"才算的，所以要把时间往前推过那段防抖
            shadowOf(Looper.getMainLooper()).idleFor(300, java.util.concurrent.TimeUnit.MILLISECONDS);
            return service.visibleCandidatesForTestWithoutFlush().contains("你好");
        }, 5_000);
        assertTrue("后台算出来的候选该自己刷到候选栏上", appeared);
    }

    /**
     * 候选词的上下留白不能比内容还占地方。
     *
     * 真机上坏过：候选栏从 46dp 压到 37dp，候选词上下各 9dp 的留白却没跟着收，
     * 于是"20sp 字 + 18dp 留白"顶破了栏高，露出来的候选词下边被切掉一截。
     *
     * 这里量的是留白不是高度：高度依赖字体度量，单元测试跑在没有真实字体的环境里，
     * 那个数不可信；留白是写死的。
     */
    @Test
    public void 候选词的留白不会把它自己顶破() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull(service.loadErrorForTest());

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idle();

        int padding = service.candidateVerticalPaddingForTest();
        assertTrue("该量到候选词的留白，实际 " + padding, padding >= 0);
        assertTrue("候选词上下留白 " + padding + "px 太厚，候选栏只有 "
                        + service.barHeightForTest() + "px，文字会被挤到显示不全",
                padding * 3 <= service.barHeightForTest());
    }

    /**
     * 面板打开时拼音照样露着。
     *
     * 它已经从候选栏里搬出来了，跟面板标题不在同一格，没有"让位"这回事；而用户
     * 在设置面板里调键盘高度、在剪贴板面板里翻条目时，手底下那串拼音并没有消失，
     * 把它藏起来只会让人不知道当前在拼什么。
     */
    @Test
    public void 面板打开时拼音浮动条仍然可见() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull(service.loadErrorForTest());

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("有拼音时拼音浮层该露着", service.composingShownForTest());

        service.clickToolForTest("设置");
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("设置面板打开后拼音该还在", service.composingShownForTest());
        assertEquals("nihao", service.composingViewTextForTest());
    }

    /** child 是不是 ancestor 的后代（沿 parent 往上找）。 */
    private static boolean isDescendantOf(View child, View ancestor) {
        for (ViewGroup p = (ViewGroup) child.getParent(); p != null; ) {
            if (p == ancestor) {
                return true;
            }
            p = p.getParent() instanceof ViewGroup ? (ViewGroup) p.getParent() : null;
        }
        return false;
    }

    /**
     * 补全拼音之后候选必须跟着重算，不能还摆着补全前那一批。
     *
     * 用户报的正是这件事："修改拼音是有了，但候选没更新"。所以这里不只看
     * 「落」在不在（补全前后它都在候选里，第 55 名也在 250 个之内），
     * 而是直接比**整个候选列表是不是变了**。
     *
     * 滚动那一环（OnScrollChangedListener）在 Robolectric 里触发不了 ——
     * View 没有真正 layout，scrollTo 滚不动，所以直接调 enterEditModeForTest()
     * 走它触发的同一段逻辑。
     */
    @Test
    public void 补全拼音之后候选要跟着重算() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull(service.loadErrorForTest());

        for (char c : "lxygwqf".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idle();
        List<String> before = service.visibleCandidatesForTest();
        assertFalse("补全前也该有候选", before.isEmpty());
        int rankBefore = before.indexOf("落");
        // 阈值第二次放宽：1.0.125 起第 6 位之后由候选重排器按上下文重排，
        // 「落」在这个纯首字母串里被它从第 28 名提到第 8 名。前五个仍由算法定，
        // 所以这条断言改成"它一开始不在前五个里"——那才是这条测试要的前提
        // （补全之后要能往前移）。
        assertTrue("前提：「落」在补全前不该在前五个里，实际第 " + (rankBefore + 1), rankBefore > 5);

        service.enterEditModeForTest();          // 等价于用户滑了一下候选栏
        service.onLetter('u');
        service.onLetter('o');
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals("luoxygwqf", service.composingForTest());
        List<String> after = service.visibleCandidatesForTest();
        assertFalse("候选列表必须跟着新拼音重算，不能还是补全前那一批"
                        + "\n补全前前 5 个：" + before.subList(0, Math.min(5, before.size()))
                        + "\n补全后前 5 个：" + after.subList(0, Math.min(5, after.size())),
                after.equals(before));

        int rankAfter = after.indexOf("落");
        assertTrue("「落」该从第 " + (rankBefore + 1) + " 名前移到前面，实际第 "
                + (rankAfter + 1), rankAfter >= 0 && rankAfter < rankBefore);
    }

    /**
     * 选完一个字之后，编辑点重新落到"下一个字的首音节"后面。
     *
     * 用户报的现场：`lxygwqf` → 滑一下候选 → 补 `uo` 成 `luoxygwqf` → 选「落」。
     * 剩下的 `xygwqf` 是对的（1.0.36 修的），但光标停在了 `xyg` 后面 ——
     * 而 `xyg` 根本不是一个音节的读法，用户的原话是"这里的 x 只能是一个拼音的
     * 首字母"。原因：光标取的是"第一个候选吃掉几个字母"，那是**整个词**的长度
     * （三字简拼 x-y-g），跟"我在补哪个字"是两件事。
     *
     * 现在光标只按音节边界摆：`xygwqf` 的下一段是 `x`（「霞」的声母），光标停在
     * `x` 后面，接着敲 `ia` 就补成 `xia`。
     *
     * 候选栏的滚动回调（ViewTreeObserver 在下一帧派发）这时要是来一次，也不能
     * 把光标重算到别处 —— 这条断言就是防它退回去的。
     */
    @Test
    public void 选完字之后光标停在下一个音节后面() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        StringBuilder sb = new StringBuilder();
        sb.append("== 干净词库 ==\n");
        走一遍落字流程(service, sb);

        assertEquals("「落」吃掉 luo，剩下 xygwqf", "xygwqf", service.composingForTest());
        assertEquals("x 只能是一个声母，光标停在 x 后面", 1, service.editCursorForTest());
        assertEquals("x|ygwqf", service.composingViewTextForTest());
        assertEquals("新一屏候选要退回开头", 0, service.candidateScrollXForTest());

        // 候选栏的滚动回调（ViewTreeObserver 在下一帧派发）这时要是来一次，
        // 不能把光标重新拽到"第一个候选吃掉几个字母"的位置上
        service.enterEditModeForTest();
        sb.append("再派发一次滚动回调之后 editCursor=").append(service.editCursorForTest())
                .append(" 显示=").append(service.composingViewTextForTest()).append('\n');
        assertEquals("滚动回调不能把编辑点重算到别处", 1, service.editCursorForTest());
        assertEquals("x|ygwqf", service.composingViewTextForTest());

        // 顺着这个光标接着敲 ia，就补成 xia，「霞」随之出现
        service.onLetter('i');
        service.onLetter('a');
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("xiaygwqf", service.composingForTest());
        assertTrue("补成 xia 之后候选里该有「霞」：" + service.visibleCandidatesForTest(),
                service.visibleCandidatesForTest().contains("霞"));

        // 让用户先在首字母串上选一次「霞」，引擎会把这条用户词记下来，
        // xygwqf 的第一名就换人了 —— 编辑点照样只按音节算，不能随候选变
        typeAndPick(service, "xygwqf", "霞");
        走一遍落字流程(service, sb);
        service.enterEditModeForTest();
        sb.append("再派发一次滚动回调之后 editCursor=").append(service.editCursorForTest())
                .append(" 显示=").append(service.composingViewTextForTest()).append('\n');
        assertEquals("xygwqf", service.composingForTest());
        assertEquals("候选换了，编辑点还是得按音节算", 1, service.editCursorForTest());
        assertEquals("x|ygwqf", service.composingViewTextForTest());

        java.nio.file.Path out = java.nio.file.Paths.get("build", "edit-state.txt");
        java.nio.file.Files.createDirectories(out.getParent());
        java.nio.file.Files.write(out, sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 没进编辑模式就选词，不该无端冒出一个光标来。 */
    @Test
    public void 没进编辑模式选完字不冒出光标() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        clearComposing(service);
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        List<String> candidates = service.currentCandidatesForTest();
        int index = candidates.indexOf("你");
        assertTrue("候选里应该有「你」，实际：" + candidates.subList(0, 5), index >= 0);
        service.selectCandidateForTest(index);
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals("hao", service.composingForTest());
        assertEquals("没进过编辑模式，就不该有光标", -1, service.editCursorForTest());
        assertEquals("hao", service.composingViewTextForTest());
    }

    /**
     * 走一遍用户报的那串操作：`lxygwqf` → 滑一下 → 补 `uo` → 选「落」。
     * 顺手把每一拍的现场记进报告里，出问题的时候有据可查。
     */
    private static void 走一遍落字流程(PinyinInputMethod service, StringBuilder sb) {
        clearComposing(service);
        for (char c : "lxygwqf".toCharArray()) {
            service.onLetter(c);
        }
        service.enterEditModeForTest();          // 等价于用户横向滑了一下候选栏
        service.onLetter('u');
        service.onLetter('o');
        shadowOf(Looper.getMainLooper()).idle();

        List<String> candidates = service.currentCandidatesForTest();
        int index = candidates.indexOf("落");
        assertTrue("补全之后候选里应该有「落」", index >= 0);
        sb.append("补成 ").append(service.composingForTest())
                .append("（显示 ").append(service.composingViewTextForTest()).append("）")
                .append("，「落」第 ").append(index + 1).append(" 位，吃掉 ")
                .append(service.candidateConsumedForTest().get(index)).append(" 个字母\n");

        service.selectCandidateForTest(index);
        shadowOf(Looper.getMainLooper()).idle();

        List<String> consumed = service.candidateConsumedForTest();
        sb.append("选完之后 composing=").append(service.composingForTest())
                .append(" editCursor=").append(service.editCursorForTest())
                .append(" 显示=").append(service.composingViewTextForTest())
                .append(" scrollX=").append(service.candidateScrollXForTest()).append('\n');
        sb.append("接下来这批候选(词:吃掉几个字母)=")
                .append(consumed.subList(0, Math.min(8, consumed.size()))).append('\n');
    }

    /**
     * 光标停在"开头这一个音节"后面，而不是"第一个候选吃掉几个字母"后面。
     *
     * 用户的原话："光标在 xyg 后面的意思是不合理，xyg 根本不是一个拼音，
     * 这里的 x 只能是一个拼音的首字母。"
     *
     * 按音节算的话：`x` 只能是一个声母（1），`luo` 是完整音节（3），
     * `zho` 是 zhong 的前缀（3）。打 `xygwqf` 时排第一的可能是一条三字简拼
     * （x-y-g），那个长度是**整个词**的，跟"我在补哪个字"是两件事。
     */
    @Test
    public void 补全拼音时光标停在第一个音节后面() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        // xygwqf 里的 x 只能是「霞」的声母，光标该停在 x 后面
        clearComposing(service);
        for (char c : "xygwqf".toCharArray()) {
            service.onLetter(c);
        }
        service.enterEditModeForTest();
        assertEquals("xyg 不是一个音节的读法，光标只能停在 x 后面",
                1, service.editCursorForTest());
        assertEquals("x|ygwqf", service.composingViewTextForTest());

        // 接着敲 ia 就补成 xia —— 这才是"一个字一个字地补"
        service.onLetter('i');
        service.onLetter('a');
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("xiaygwqf", service.composingForTest());
        assertEquals("xia|ygwqf", service.composingViewTextForTest());
        List<String> candidates = service.visibleCandidatesForTest();
        int rank = candidates.indexOf("霞");
        assertTrue("补成 xia 之后「霞」该在候选栏里（第 " + (rank + 1) + " 位），实际前 5 个："
                        + candidates.subList(0, Math.min(5, candidates.size())),
                rank >= 0);

        // 完整的音节按完整音节算
        clearComposing(service);
        for (char c : "luoxygwqf".toCharArray()) {
            service.onLetter(c);
        }
        service.enterEditModeForTest();
        assertEquals("luo 是一个完整音节", 3, service.editCursorForTest());
        assertEquals("luo|xygwqf", service.composingViewTextForTest());

        // 打了半个音节也算它自己的长度
        clearComposing(service);
        for (char c : "zhongguo".toCharArray()) {
            service.onLetter(c);
        }
        service.enterEditModeForTest();
        assertEquals("zho 是 zhong 的开头，光标该在 5 后面", 5, service.editCursorForTest());
    }

    @Test
    public void 拼音打完再按键会接着算候选() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue(waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull(service.loadErrorForTest());

        for (char c : "zhongguo".toCharArray()) {
            service.onLetter(c);
        }
        List<String> candidates = service.visibleCandidatesForTest();
        assertTrue("候选里应该有「中国」，实际：" + candidates, candidates.contains("中国"));
    }

    @Test
    public void 切到英文后字母直接上屏不走拼音() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue(waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));

        service.onToggleLanguage();
        service.onLetter('a');
        assertEquals("英文模式下不该攒拼音", "", service.composingForTest());
    }

    // ------------------------------------------------------------ 设置页 ----

    @Test
    public void 设置页能打开() {
        SettingsActivity activity = Robolectric.buildActivity(SettingsActivity.class).create().get();
        assertNotNull(activity);
        assertNotNull("应该渲染出内容", activity.findViewById(android.R.id.content));
    }

    /**
     * 设置页不该把学到的词摊出来。
     *
     * <p>用户的原话：「不用显示出用户创建了哪些词上屏了哪些词。那是隐私数据。」
     * 原来这里列"你自己造出来的词"前 12 条、以及每个应用里最常打出去的 5 个词，
     * 拿起手机的人一眼就能看到上一个用户输过什么。
     */
    @Test
    public void 设置页不显示学到的词() {
        SettingsActivity activity = Robolectric.buildActivity(SettingsActivity.class).create().get();
        String all = collectText(activity.findViewById(android.R.id.content));
        assertFalse("设置页不该列出造出来的词：" + all, all.contains("你自己造出来的词"));
        assertFalse("也不该列出各应用里常打的内容：" + all, all.contains("最常打出去的词"));
        assertTrue("计数还是要给的", all.contains("累计上屏"));
    }

    /** 把界面里所有 TextView 的文字拼起来，用来断言"某段话不该出现"。 */
    private static String collectText(View root) {
        StringBuilder sb = new StringBuilder();
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            View view = stack.pop();
            if (view instanceof TextView) {
                CharSequence text = ((TextView) view).getText();
                if (text != null) {
                    sb.append(text).append('\n');
                }
            }
            if (view instanceof android.view.ViewGroup) {
                android.view.ViewGroup group = (android.view.ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    stack.push(group.getChildAt(i));
                }
            }
        }
        return sb.toString();
    }

    // -------------------------------------------------------- 端到端链路 ----

    @Test
    public void 选中候选会上屏并记进学习数据() throws Exception {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue(waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull(service.loadErrorForTest());

        // 输入法平时是从系统拿 InputConnection 的，测试里替换成一个记账用的
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        List<String> candidates = service.visibleCandidatesForTest();
        int index = candidates.indexOf("你好");
        assertTrue("候选里应该有「你好」，实际：" + candidates, index >= 0);

        service.selectCandidateForTest(index);

        assertEquals("选中的词应该被送进输入框", 1, committed.size());
        assertEquals("你好", committed.get(0));
        assertEquals("上屏之后拼音串该清空", "", service.composingForTest());
        assertTrue("上屏之后候选栏该清空", service.visibleCandidatesForTest().isEmpty());

        ImeEngine engine = PinyinInputMethod.activeEngine();
        assertNotNull("引擎应当还活着", engine);
        assertTrue("这次上屏该被记进学习账本", engine.learning().totalCommits() >= 1);
        assertEquals("应该记在这个应用名下", 1, engine.learning().wordsFor(""));
    }

    /** 把假的 InputConnection 塞进服务里 —— Android 没有给这个字段留 setter。 */
    private static void attachInputConnection(PinyinInputMethod service, InputConnection connection)
            throws Exception {
        java.lang.reflect.Field field =
                android.inputmethodservice.InputMethodService.class.getDeclaredField("mInputConnection");
        field.setAccessible(true);
        field.set(service, connection);
    }

    // ---------------------------------------------------- 混拼与自动建词 ----

    @Test
    public void 混拼在完整链路上也能出候选() throws Exception {
        PinyinInputMethod service = startService();
        for (String input : new String[]{"zg", "zguo", "zhongg", "zhongguo"}) {
            clearComposing(service);
            for (char c : input.toCharArray()) {
                service.onLetter(c);
            }
            assertTrue("「" + input + "」应该能出「中国」，实际："
                            + service.visibleCandidatesForTest(),
                    service.currentCandidatesForTest().contains("中国"));
        }
    }

    @Test
    public void 连着上屏两个词会建出新词条并能混拼打出() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        // 用「这个啦」而不是「这个是」：后者已经被 CC-CEDICT 词库收录了，
        // 那样测的就成了查词而不是自动建词。
        //
        // 必须走"一次输入、分两次选"：打 zhegela，选「这个」时吃掉 zhege、
        // 还剩 la，再选「啦」把 la 也吃掉。分两次输入（先打 zhege 再打 la）
        // 按新口径不算一个词 —— 那正是要挡住的行为。
        for (int round = 0; round < com.dsh.pinyin.engine.UserDictionary.MIN_COUNT; round++) {
            clearComposing(service);
            for (char c : "zhegela".toCharArray()) {
                service.onLetter(c);
            }
            // 词条建出来之后，「这个啦」会整条出现在候选里（那时它已经是个词了）。
            // 整条能选就整条选 —— 那正是用户会走的更快的一条路；还没有这个词条时，
            // 走"一次输入、分两次选"把词攒出来。
            List<String> candidates = service.currentCandidatesForTest();
            if (candidates.contains("这个")) {
                selectFromCandidates(service, "这个");
                selectFromCandidates(service, "啦");
            } else {
                selectFromCandidates(service, "这个啦");
            }
        }

        ImeEngine engine = PinyinInputMethod.activeEngine();
        assertNotNull(engine);
        assertTrue("应该自动建出了词条", engine.userDictionary().size() > 0);

        clearComposing(service);
        for (char c : "zgl".toCharArray()) {
            service.onLetter(c);
        }
        assertTrue("zgl 应该能打出「这个啦」，实际：" + service.visibleCandidatesForTest(),
                service.currentCandidatesForTest().contains("这个啦"));
    }

    @Test
    public void 选中半截候选后剩下的字母会留着接着拼() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        List<String> candidates = service.currentCandidatesForTest();
        int index = candidates.indexOf("你");
        assertTrue("nihao 的候选里该有单字「你」，实际前 20 个是："
                        + candidates.subList(0, Math.min(20, candidates.size())),
                index >= 0);

        service.selectCandidateForTest(index);

        assertEquals("选了「你」之后，没被吃掉的那截该留着接着拼",
                "hao", service.composingForTest());
    }

    @Test
    public void 选中完整候选后输入串清空() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("你好");
        assertTrue(index >= 0);
        service.selectCandidateForTest(index);

        assertEquals("整词被打完了，输入串该清空", "", service.composingForTest());
    }

    @Test
    public void 键位往上滑会出数字和符号() {
        KeyboardView view = newKeyboard();

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 第一排：q 上滑出 1（这一排保持数字）
        swipeUp(view, view.centerXForTest("q"), view.centerYForTest("q"));
        assertEquals("swipe:1", events.get(0));

        // 第二排：a 上滑出 ～
        swipeUp(view, view.centerXForTest("a"), view.centerYForTest("a"));
        assertEquals("swipe:～", events.get(1));

        // 第三排：z 上滑出 +
        swipeUp(view, view.centerXForTest("z"), view.centerYForTest("z"));
        assertEquals("swipe:+", events.get(2));
    }

    @Test
    public void 上滑距离不够就还是普通按键() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 只往上挪一点点（不到键高的三分之一），该按普通字母处理
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 55, 75, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, 55, 55, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, 55, 55, 0));
        assertEquals("letter:q", events.get(0));
    }

    @Test
    public void 上滑阈值按灵敏度下调后要推到键高的四成二才算() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());
        float rowHeight = view.getMeasuredHeight() / 4f;   // 字母页四行

        // 键高的 38%：老阈值（35%）会判成上滑，新阈值（42%）不该 ——
        // 抬手指时质心往上跳的那一点正好是这个量级，用户就是被这个坑到的
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));
        swipeUpBy(view, view.centerXForTest("a"), view.centerYForTest("a"), rowHeight * 0.38f);
        assertEquals("键高的 38% 还不该算上滑，实际：" + events, "letter:a", events.get(0));

        events.clear();
        swipeUpBy(view, view.centerXForTest("a"), view.centerYForTest("a"), rowHeight * 0.50f);
        assertEquals("键高一半应该照样算上滑，实际：" + events, "swipe:～", events.get(0));
    }

    @Test
    public void 上滑阈值跟着键高走而不是固定一个像素数() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));

        float low = view.swipeThresholdForTest();
        assertEquals("阈值该是键高的四成二", view.rowHeightForTest() * 0.42f, low, 0.01f);

        // 键盘调高一档，阈值必须跟着长 —— 不然就是"锁死在一个固定高度"
        view.setHeightScale(1.3f);
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        float high = view.swipeThresholdForTest();
        assertEquals("键高乘 1.3，阈值也得乘 1.3", low * 1.3f, high, 0.5f);
    }

    @Test
    public void 没有上滑动作的键推上去不会触发上滑() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 退格键没有上滑字符，往上推不该冒出上滑事件
        swipeUp(view, 1000, 390);
        assertFalse("没有上滑动作的键不该出上滑事件，实际：" + events,
                !events.isEmpty() && events.get(0).startsWith("swipe:"));
    }

    @Test
    public void 选完候选之后候选栏滚动位置归零() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        service.scrollCandidatesForTest(300);
        assertTrue("先把它滚走", service.candidateScrollXForTest() > 0);

        service.selectCandidateForTest(0);

        assertEquals("选完之后该回到开头，不然下一屏候选看着像是缺了前面几个",
                0, service.candidateScrollXForTest());
    }

    // ------------------------------------------------------ 语音输入 ----

    @Test
    public void 长按空格进语音_松手上屏() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float x = view.centerXForTest("空格");
        float y = view.centerYForTest("空格");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertTrue("还没到长按阈值，不该开始录音：" + events, events.isEmpty());

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        assertEquals("长按满 380ms 该开始录音：" + events, 1, events.size());
        assertEquals("voice-start", events.get(0));

        // 手指不动，直接抬起
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 800, MotionEvent.ACTION_UP, x, y, 0));
        assertEquals("松手该结束语音，而且不能补一个空格：" + events, 2, events.size());
        assertEquals("voice-end:false", events.get(1));
    }

    /**
     * 语音提示不许挂额外的窗口。
     *
     * <p>这是**结构断言**，不是行为断言。在 Android 12 模拟器上实测过：把提示做成
     * `PopupWindow` 挂在输入法窗口上，长按空格开始录音时系统会在渲染线程或窗口
     * 管理线程里撞上"已销毁的 mutex"，整个输入法进程被 SIGABRT 杀掉，用户看到的是
     * 键盘直接消失。Robolectric 不跑真实的渲染线程，复现不了这件事 —— 所以这里
     * 只能钉住"语音相关字段里不许出现 PopupWindow"。
     */
    @Test
    public void 语音提示不挂在额外窗口上() {
        for (java.lang.reflect.Field field : PinyinInputMethod.class.getDeclaredFields()) {
            if (!field.getName().toLowerCase().contains("voice")) {
                continue;
            }
            assertFalse("语音相关的字段不能是 PopupWindow：" + field.getName(),
                    android.widget.PopupWindow.class.isAssignableFrom(field.getType()));
        }
    }

    /**
     * 语音提示画在键盘顶部、收起后画面完全恢复原样。
     *
     * <p>真的把键盘画成位图再数像素：只断言"调过 setVoiceHint"证明不了它画出来了，
     * 也证明不了收起之后没有留下残影。
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void 语音提示画在键盘顶部() {
        KeyboardView view = newKeyboard();
        Bitmap before = Bitmap.createBitmap(view.getWidth(), view.getHeight(),
                Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(before));

        view.setVoiceHint("正在听…  松手上屏 · 上滑取消");
        Bitmap after = Bitmap.createBitmap(view.getWidth(), view.getHeight(),
                Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(after));

        int topChanged = countDifferentPixels(before, after, 0, view.getHeight() / 4);
        int bottomChanged = countDifferentPixels(before, after,
                view.getHeight() * 3 / 4, view.getHeight());
        assertTrue("键盘顶部该画出提示条，实际变化的像素是 " + topChanged, topChanged > 0);
        assertEquals("提示条不该动到键盘下半部分", 0, bottomChanged);

        view.setVoiceHint(null);
        Bitmap cleared = Bitmap.createBitmap(view.getWidth(), view.getHeight(),
                Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(cleared));
        assertEquals("收起提示后应该和原来一模一样", 0,
                countDifferentPixels(before, cleared, 0, view.getHeight()));
    }

    private static int countDifferentPixels(Bitmap a, Bitmap b, int fromY, int toY) {
        int count = 0;
        for (int y = fromY; y < toY; y++) {
            for (int x = 0; x < a.getWidth(); x++) {
                if (a.getPixel(x, y) != b.getPixel(x, y)) {
                    count++;
                }
            }
        }
        return count;
    }

    @Test
    public void 语音时上滑出去再松手是取消() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float x = view.centerXForTest("空格");
        float y = view.centerYForTest("空格");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        assertEquals("voice-start", events.get(0));

        // 往上滑出去，再松手
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 600, MotionEvent.ACTION_MOVE, x, y - 120, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 700, MotionEvent.ACTION_UP, x, y - 120, 0));

        assertEquals("语音只结束一次：" + events, 2, events.size());
        assertEquals("上滑出去再松手是取消", "voice-end:true", events.get(1));
    }

    @Test
    public void 语音上滑出去之后滑回来就不取消() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float x = view.centerXForTest("空格");
        float y = view.centerYForTest("空格");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));

        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 600, MotionEvent.ACTION_MOVE, x, y - 120, 0));
        // 反悔了，滑回空格上
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 700, MotionEvent.ACTION_MOVE, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 800, MotionEvent.ACTION_UP, x, y, 0));

        assertEquals("滑回来就该照常上屏：" + events, 2, events.size());
        assertEquals("voice-end:false", events.get(1));
    }

    @Test
    public void 短按空格还是出空格() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float x = view.centerXForTest("空格");
        float y = view.centerYForTest("空格");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 150, MotionEvent.ACTION_UP, x, y, 0));

        assertEquals("短按空格还是空格：" + events, 1, events.size());
        assertEquals("space", events.get(0));

        // 松手之后语音计时器不能再响，否则每次点空格都会莫名其妙开始录音
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertEquals("松手之后不该再开始录音：" + events, 1, events.size());
    }

    @Test
    public void 长按空格时先把手指挪走就不会开始录音() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float x = view.centerXForTest("空格");
        float y = view.centerYForTest("空格");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        // 没到 380ms 就滑到别的键上：用户是在连打，不是在长按
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 100, MotionEvent.ACTION_MOVE, x + 120, y, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600));

        for (String event : events) {
            assertFalse("挪走之后不该还进语音：" + events, event.startsWith("voice-"));
        }
    }

    @Test
    public void 长按退格会连续删除() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 第三行最后一个键是退格，按下去之后手指不动
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 1000, 390, 0));

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertTrue("刚按下去还没到长按阈值，一下都不该发：" + events, events.isEmpty());

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        int repeated = events.size();
        assertTrue("长按该连着删，实际只发了 " + repeated + " 次", repeated >= 5);
        for (String event : events) {
            assertEquals("连发出来的都该是退格", "backspace", event);
        }

        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 1500, MotionEvent.ACTION_UP, 1000, 390, 0));
        assertEquals("松手时不该再补一下，否则每次都多删一个", repeated, events.size());

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("松手之后该停下来", repeated, events.size());
    }

    @Test
    public void 短按退格还是只删一个() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 1000, 390, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 120, MotionEvent.ACTION_UP, 1000, 390, 0));

        assertEquals("点一下就删一个，实际：" + events, 1, events.size());
        assertEquals("backspace", events.get(0));

        // 松手之后定时器不能再响
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertEquals("松手之后不该还接着删", 1, events.size());
    }

    @Test
    public void 长按退格时手指滑到别的键就停() {
        KeyboardView view = new KeyboardView(app());
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 1000, 390, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600));
        int before = events.size();
        assertTrue("长按该已经删了几下", before > 0);

        // 手指横向挪走（挪到同一行的 m 键上）
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 700, MotionEvent.ACTION_MOVE, 800, 390, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("手指离开退格之后就不该再连删", before, events.size());
    }

    // ------------------------------------------------------ 键盘的分页 ----

    @Test
    public void 底排的符号键上滑() {
        KeyboardView view = newKeyboard();

        assertEquals("斜杠上滑该出反斜杠", "\\", view.swipeLabelForTest("/"));
        assertEquals("点号上滑该出感叹号（全角，中文模式下必须有）",
                "！", view.swipeLabelForTest("."));
        assertEquals("句号上滑该出问号", "？", view.swipeLabelForTest("。"));

        // 开数字/符号页那个动作挂在逗号的上滑上（按下还是逗号，见下一条）
        assertTrue("逗号键上滑该绑动作（开数字键盘）",
                view.hasSwipeActionForTest("，"));

        // 最左边那个空白键是**真的空白**：没有字、没有上滑动作、按下去什么都不做
        assertEquals("空白键上不该有字", "", view.shownLabelForTest(""));
        assertNull("空白键不该有上滑字符", view.swipeLabelForTest(""));
        assertFalse("空白键不该有上滑动作", view.hasSwipeActionForTest(""));

        // 底排从左到右：空白、中/英、逗号、空格、/、.、。、回车。
        // 逗号这一格曾经被拿掉过（字符归进符号面板），结果是"中/英右边直接就是空格"，
        // 而且数字页的入口也一起丢了 —— 现在补回原位。
        List<String> labels = view.labelsForTest();
        assertTrue("底排该有逗号键", labels.contains("，"));
        assertFalse("底排不该再有下划线键（下划线挪到 x 的下滑）", labels.contains("_"));
        assertEquals("中/英后面该是逗号", labels.indexOf("，"), labels.indexOf("中/英") + 1);
        assertEquals("逗号后面该是空格", labels.indexOf("空格"), labels.indexOf("，") + 1);
        assertEquals("空格后面是斜杠", labels.indexOf("/"), labels.indexOf("空格") + 1);
        assertEquals("斜杠后面是点号", labels.indexOf("."), labels.indexOf("/") + 1);
        assertEquals("点号后面是句号", labels.indexOf("。"), labels.indexOf(".") + 1);
    }

    /**
     * 等号、破折号、下划线都在字母键的下滑上。
     *
     * 底排原来给下划线占着一格，用户要求把它们收进字母键的第二层 —— 底排于是空出
     * 一格给最左边的空白占位键。破折号原来挂在 x 上，和 x 上原本的连字符分不出
     * "猜得出来"和"猜不出来"，现在和下划线换了位置：x 下滑是下划线，破折号去 h。
     */
    /**
     * 7 和 8 的下滑出花括号。
     *
     * <p>花括号在符号页里还要再翻一层，写代码、填模板时很麻烦，所以挂到数字键的
     * 下滑上。和方括号一样两个模式都是半角 —— 全角花括号没人用，换成全角反而
     * 敲不出想要的那个字符。
     */
    @Test
    public void 数字七和八的下滑是花括号() {
        KeyboardView view = newKeyboard();

        assertEquals("7 的下滑该是左花括号", "{", view.shownSwipeDownForTest("u"));
        assertEquals("8 的下滑该是右花括号", "}", view.shownSwipeDownForTest("i"));

        view.setEnglish(false);
        assertEquals("中文模式也是半角", "{", view.shownSwipeDownForTest("u"));
        assertEquals("中文模式也是半角", "}", view.shownSwipeDownForTest("i"));
        view.setEnglish(true);
        assertEquals("英文模式打同一个字符", "{", view.shownSwipeDownForTest("u"));
        assertEquals("英文模式打同一个字符", "}", view.shownSwipeDownForTest("i"));
    }

    @Test
    public void 等号破折号和下划线在字母键下滑() {
        KeyboardView view = newKeyboard();

        assertEquals("z 的下滑该是等号", "=", view.shownSwipeDownForTest("z"));
        assertEquals("h 的下滑该是破折号", "——", view.shownSwipeDownForTest("h"));
        assertEquals("x 的下滑该是下划线", "_", view.shownSwipeDownForTest("x"));

        // 三个都是半角 ASCII / 中文特有符号，中文模式下不许换成全角
        // （等号和下划线是打密码要用的那一批，破折号没有全角形）
        view.setEnglish(false);
        assertEquals("=", view.shownSwipeDownForTest("z"));
        assertEquals("——", view.shownSwipeDownForTest("h"));
        assertEquals("_", view.shownSwipeDownForTest("x"));
        view.setEnglish(true);
        assertEquals("英文模式该打同一个字符", "=", view.shownSwipeDownForTest("z"));
        assertEquals("英文模式该打同一个字符", "——", view.shownSwipeDownForTest("h"));
        assertEquals("英文模式该打同一个字符", "_", view.shownSwipeDownForTest("x"));
    }

    // ------------------------------------------------- 下滑（第二层） ----

    /**
     * 中文模式下滑出的是**半角**。
     *
     * 和上滑正好相反：上滑那一层是"主字符的另一半"，键面摆着「，」「。」这些全角
     * 标点，英文模式下才转半角；下滑这一层是"临时借另一个宽度" —— 正打着中文，
     * 要插一个半角括号或者半角问号，从下滑拿最顺手。
     */
    @Test
    public void 中文模式下滑出半角() {
        KeyboardView view = newKeyboard();

        assertEquals("k 下滑该是半角左括号", "(", view.shownSwipeDownForTest("k"));
        assertEquals("l 下滑该是半角右括号", ")", view.shownSwipeDownForTest("l"));
        assertEquals("a 下滑该是半角波浪号", "~", view.shownSwipeDownForTest("a"));
        assertEquals("b 下滑该是半角冒号", ":", view.shownSwipeDownForTest("b"));
        assertEquals("n 下滑该是半角分号", ";", view.shownSwipeDownForTest("n"));
        assertEquals("点号下滑该是半角感叹号", "!", view.shownSwipeDownForTest("."));
        assertEquals("句号下滑该是半角问号", "?", view.shownSwipeDownForTest("。"));
        assertEquals("o 下滑该是半角左方括号", "[", view.shownSwipeDownForTest("o"));
        assertEquals("p 下滑该是半角右方括号", "]", view.shownSwipeDownForTest("p"));

        // 上滑那一边不动：全角还在全角那边
        assertEquals("k 上滑还是全角左括号", "（", view.shownSwipeForTest("k"));
        assertEquals("o 上滑还是数字 9", "9", view.shownSwipeForTest("o"));
        assertEquals("p 上滑还是数字 0", "0", view.shownSwipeForTest("p"));
    }

    /**
     * 上滑字符没有全角形的，下滑补的是中文排版里真正会用的那个字符。
     *
     * 这几个不是"全半角切换"：破折号、人民币号、省略号在中文里都是独立的字符，
     * 硬把半角连字符、$、% 换一个宽度换不出它们来。所以下滑给的是一一对应的
     * 那一个，而且两个模式下都一样。
     */
    @Test
    public void 下滑补上中文特有的那几个符号() {
        KeyboardView view = newKeyboard();

        assertEquals("h 下滑该是破折号", "——", view.shownSwipeDownForTest("h"));
        assertEquals("f 下滑该是人民币号", "￥", view.shownSwipeDownForTest("f"));
        assertEquals("g 下滑该是省略号", "……", view.shownSwipeDownForTest("g"));
        assertEquals("j 下滑该是 ^", "^", view.shownSwipeDownForTest("j"));

        // 上滑那几个是半角 ASCII（打密码要用的，见 打密码要用的 ASCII 符号两个模式都是半角）
        assertEquals("&", view.shownSwipeForTest("h"));
        assertEquals("$", view.shownSwipeForTest("f"));
        assertEquals("%", view.shownSwipeForTest("g"));
        assertEquals("*", view.shownSwipeForTest("j"));

        // 没有半角对应的字符，英文模式下也是原样
        view.setEnglish(true);
        assertEquals("——", view.shownSwipeDownForTest("h"));
        assertEquals("￥", view.shownSwipeDownForTest("f"));
        assertEquals("……", view.shownSwipeDownForTest("g"));
        assertEquals("^", view.shownSwipeDownForTest("j"));
    }

    @Test
    public void 英文模式下滑出全角() {
        KeyboardView view = newKeyboard();
        view.setEnglish(true);

        assertEquals("英文下滑该是全角左括号", "（", view.shownSwipeDownForTest("k"));
        assertEquals("英文下滑该是全角问号", "？", view.shownSwipeDownForTest("。"));

        // 上滑反过来：英文模式是半角
        assertEquals("英文上滑该是半角左括号", "(", view.shownSwipeForTest("k"));
        // o 的上滑是数字 9，不是方括号 —— 方括号只在它下滑那一层
        assertEquals("英文下 o 的上滑还是 9", "9", view.shownSwipeForTest("o"));
    }

    /**
     * 中文模式下必须有一个全角感叹号。
     *
     * 以前这里配的是半角「!」，而「!」没有全角对应可转，于是中文模式下滑出来还是
     * 半角 —— 整个字母排上找不到一个「！」，只能去符号页翻。
     */
    /**
     * 反引号在 s 的下滑，管道符在 m 的下滑，英文模式 m 的**上滑**是三个反引号。
     *
     * 演变：反引号原来放在 m 的中文下滑；后来挪到 s，m 的下滑改成 `|`，
     * 英文模式下滑给三个反引号；用户随后纠正 —— **三个反引号该在 m 的英文上滑**，
     * 下滑永远是一个 `|`。所以现在 m 的英文是"上滑 ```、下滑 |"，和中文模式
     * 正好上下颠倒。
     *
     * 反引号本身是半角 ASCII，两个模式都该给同一个字符，所以 s 那条走的是
     * "不配下滑列、只做全角转半角"的老路 —— 中文模式下全角反引号转半角正好是
     * 反引号，英文模式原样。
     */
    @Test
    public void 反引号在s下滑_管道符在m上下滑() {
        KeyboardView view = newKeyboard();
        assertEquals("中文模式 s 下滑该是反引号", "`", view.shownSwipeDownForTest("s"));
        assertEquals("中文模式 m 上滑该是顿号", "、", view.shownSwipeForTest("m"));
        assertEquals("中文模式 m 下滑该是管道符", "|", view.shownSwipeDownForTest("m"));

        view.setEnglish(true);
        assertEquals("英文模式 s 下滑还是反引号", "`", view.shownSwipeDownForTest("s"));
        assertEquals("英文模式 m 上滑该是三个反引号", "```", view.shownSwipeForTest("m"));
        assertEquals("英文模式 m 下滑还是管道符", "|", view.shownSwipeDownForTest("m"));

        // 真滑一次，确认送出去的就是这几个
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        view.setEnglish(false);
        swipeDown(view, view.centerXForTest("s"), view.centerYForTest("s"));
        assertEquals("swipe:`", events.get(0));
        swipeDown(view, view.centerXForTest("m"), view.centerYForTest("m"));
        assertEquals("swipe:|", events.get(1));

        view.setEnglish(true);
        swipeUp(view, view.centerXForTest("m"), view.centerYForTest("m"));
        assertEquals("swipe:```", events.get(2));
        swipeDown(view, view.centerXForTest("m"), view.centerYForTest("m"));
        assertEquals("swipe:|", events.get(3));
    }

    /**
     * 常用分类里得有写代码最常用的那几个 ASCII。
     *
     * 分两批断言：括号、下划线、管道、反引号这些是"在中文状态下写代码"最高频的，
     * 少了任何一个都算没补全。
     */
    @Test
    public void 常用分类里有写代码的符号() {
        String common = KeyboardView.symbolCategoryNamedForTest("常用");
        for (String must : new String[]{"(", ")", "[", "]", "{", "}", "<", ">",
                "_", "|", "\\", "/", "`", "~", "^", "=", "+", "-", "*",
                "&", "%", "#", "@", "!", "$", "\""}) {
            assertEquals("常用分类里该有「" + must + "」",
                    1, must.length());
            assertTrue("常用分类里该有「" + must + "」", common.contains(must));
        }
        // 原来的中文标点一个都不能少
        for (char c : "，。、；：？！…—“”‘’（）《》【】「」".toCharArray()) {
            assertTrue("常用分类里原来就有的「" + c + "」不该被挤掉",
                    common.indexOf(c) >= 0);
        }
    }

    @Test
    public void 中文模式能打出全角感叹号() {
        KeyboardView view = newKeyboard();
        assertEquals("中文点号上滑该是全角感叹号", "！", view.shownSwipeForTest("."));

        view.setEnglish(true);
        assertEquals("英文点号上滑该是半角", "!", view.shownSwipeForTest("."));
    }

    /**
     * 中文模式下切到大写，字母键给的是**大写字母本身**，不是拼音。
     *
     * 大写小写对拼音是同一个音节（`Ni` 和 `ni` 都拼「你」），所以早先 shift 在中文
     * 模式下等于没接上：按一下变 ⇪，打一个字母又复位，字母照样进拼音串。可用户按下
     * ⇧ 要的从来不是"把拼音首字母大写"，是要打一个英文大写字母（型号、缩写、验证码）。
     */
    @Test
    public void 中文模式下切到大写打的是大写字母() throws Exception {
        PinyinInputMethod service = startService();
        layoutKeyboardArea(service);
        List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        KeyboardView keyboard = service.keyboardForTest();
        tap(keyboard, keyboard.centerXForTest("⇧"), keyboard.centerYForTest("⇧"));
        assertTrue("按一下 ⇧ 该进大写模式", keyboard.isShifted());
        assertEquals("键面该变成 ⇪", "⇪", keyboard.shownLabelForTest("⇧"));

        tap(keyboard, keyboard.centerXForTest("q"), keyboard.centerYForTest("q"));
        tap(keyboard, keyboard.centerXForTest("w"), keyboard.centerYForTest("w"));

        assertEquals("大写模式下字母该直接上屏，不进拼音串",
                java.util.Arrays.asList("Q", "W"), committed);
        assertEquals("拼音串里不该多出东西", "", service.composingForTest());
        assertTrue("大写模式该保持到再按一次 ⇧，不是打完一个字母就复位",
                keyboard.isShifted());

        tap(keyboard, keyboard.centerXForTest("⇧"), keyboard.centerYForTest("⇧"));
        assertFalse("再按一次该回到小写", keyboard.isShifted());
        tap(keyboard, keyboard.centerXForTest("n"), keyboard.centerYForTest("n"));
        assertEquals("回到小写之后字母又进拼音串", "n", service.composingForTest());
    }

    /** 大写模式下打字母，正在拼的拼音要先落下去，别被吞掉。 */
    @Test
    public void 大写模式下打字母会把正在拼的拼音落下去() throws Exception {
        PinyinInputMethod service = startService();
        layoutKeyboardArea(service);
        List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        service.onLetter('n');
        service.onLetter('i');
        List<String> candidates = service.currentCandidatesForTest();
        assertFalse("ni 该有候选", candidates.isEmpty());

        KeyboardView keyboard = service.keyboardForTest();
        tap(keyboard, keyboard.centerXForTest("⇧"), keyboard.centerYForTest("⇧"));
        tap(keyboard, keyboard.centerXForTest("a"), keyboard.centerYForTest("a"));

        assertEquals("该先把候选落下去，再上屏大写字母",
                java.util.Arrays.asList(candidates.get(0), "A"), committed);
        assertEquals("拼音串该清空", "", service.composingForTest());
    }

    /**
     * 一个上滑字符要么是纯 ASCII，要么就得进过全角表 —— 没有中间状态。
     *
     * 这一条是**扫一遍全部键位**，盯的是"加了全角字符却忘了进 FULL_PUNCT"：真漏了
     * 的话，中文模式下会原样吐那个字符，英文模式下也吐它（toHalfWidth 认不出来），
     * 两种模式一模一样 —— 也就是这一层等于没有。
     *
     * 盯的区间是 **U+FF01–U+FF5E「全角 ASCII 形」**：`＠＃＄％＆＊＋－＝＼` 正好是
     * 这一片。它们出现在键位上只有两种可能，都不该发生 —— 要么忘了进表（英文模式下
     * 会把全角原样打出去），要么它本来就不该在这（打密码要用的符号只能是半角，
     * 见下一条）。
     *
     * 至于"哪些字符该进表"，那是产品要求、不是推出来的：`！？：；（）` 和 `＠＃＋`
     * 同属这一片，但前一组是中文标点，中文模式下就该是全角。这个名单只能人定。
     */
    @Test
    public void 上滑字符要么是半角要么进过全角表() {
        KeyboardView view = newKeyboard();

        int mapped = 0;
        int plain = 0;
        for (String key : LETTER_PAGE_KEYS) {
            String up = view.swipeLabelForTest(key);
            if (up == null) {
                continue;
            }
            boolean inTable = !up.equals(KeyboardView.toHalfWidthForTest(up));
            for (int i = 0; i < up.length(); i++) {
                char c = up.charAt(i);
                if (inTable) {
                    mapped++;
                    assertTrue("「" + key + "」的上滑「" + up + "」进了全角表，但里面还有 ASCII 字符",
                            c > 0x7F);
                } else {
                    plain++;
                    assertFalse("「" + key + "」的上滑「" + up + "」是个全角 ASCII 形（U+FF01–U+FF5E）"
                                    + "却没进全角表 —— 要么把它补进 FULL_PUNCT，要么它就不该"
                                    + "是全角（打密码要用的符号只能是半角）",
                            c >= 0xFF01 && c <= 0xFF5E);
                }
            }
        }
        assertTrue("该扫到一批全角标点，实际 " + mapped, mapped >= 8);
        assertTrue("该扫到一批半角符号，实际 " + plain, plain >= 8);
    }

    /**
     * 打密码、写代码要用的那批 ASCII 符号，**两个模式都得是半角**。
     *
     * 这批字符在中文模式下换成全角，密码就输了也进不去 —— 而全角半角在手机上长得
     * 太像，用户根本看不出问题出在哪。所以它们不许有全角形，也没有"另一个宽度"的下滑。
     *
     * 这份名单是**产品要求**，不是推出来的：`！？：；（）` 同样有全角形，但那几个是
     * 中文标点，中文模式下就该是全角。哪些属于哪一类只能人定，所以这里就明着列出来。
     */
    @Test
    public void 打密码要用的ASCII符号两个模式都是半角() {
        KeyboardView view = newKeyboard();

        // $ % * - 只是"下滑另给了中文符号"，上滑同样是半角
        for (String key : new String[]{"s", "d", "f", "g", "h", "j", "z", "x", "/"}) {
            String chinese = view.shownSwipeForTest(key);
            assertNotNull("「" + key + "」该有上滑", chinese);
            for (int i = 0; i < chinese.length(); i++) {
                assertTrue("中文模式下「" + key + "」的上滑「" + chinese + "」该是半角 ASCII",
                        chinese.charAt(i) < 0x7F);
            }
            view.setEnglish(true);
            assertEquals("「" + key + "」两个模式该打同一个字符", chinese, view.shownSwipeForTest(key));
            view.setEnglish(false);
        }

        // 方括号在字母排上只有**下滑**那一层，同样是两个模式都半角 ——
        // 它和上面那批是一类东西，全角方括号压根用不到
        for (String key : new String[]{"o", "p"}) {
            String chinese = view.shownSwipeDownForTest(key);
            assertNotNull("「" + key + "」该有下滑", chinese);
            assertTrue("「" + key + "」的下滑该是半角 ASCII，实际「" + chinese + "」",
                    chinese.charAt(0) < 0x7F);
            view.setEnglish(true);
            assertEquals("「" + key + "」的下滑两个模式该一样",
                    chinese, view.shownSwipeDownForTest(key));
            view.setEnglish(false);
        }
    }

    /**
     * 上滑字符有半角对应的，就必须配一个下滑 —— "处理干净"的判据。
     *
     * 上滑在中文模式下是全角，那半角那一半只能从下滑拿。引号当初就是漏在这儿：
     * 上滑配的是半角「'」「"」，既没有全角的上滑，也没配下滑，"另一个宽度"整个丢了。
     *
     * 判据是推出来的（"这个字符转了半角之后还是不是它自己"），不是逐个键手写的名单 ——
     * 手写的名单，加一个键就得记得回去补一行，而漏掉恰恰是这次要防的事。
     */
    @Test
    public void 有半角对应的上滑字符都配了下滑() {
        KeyboardView view = newKeyboard();

        int checked = 0;
        for (String key : LETTER_PAGE_KEYS) {
            String up = view.swipeLabelForTest(key);
            if (up == null || isDigits(up)) {
                continue;
            }
            if (up.equals(KeyboardView.toHalfWidthForTest(up))) {
                // 「、」这种中文特有的：没有"另一个宽度"可给，不要求下滑
                continue;
            }
            checked++;
            assertTrue("「" + key + "」的上滑是「" + up + "」，转了半角是「"
                            + KeyboardView.toHalfWidthForTest(up) + "」，但没配下滑",
                    view.hasSwipeDownForTest(key));
        }
        // 扫了个空也算通过的话，这条测试就等于没写（名字写错了、键位表改了，
        // 都会让它一个键都扫不到）
        assertTrue("该扫到八九个有半角对应的上滑字符，实际只扫到 " + checked, checked >= 8);
    }

    /**
     * 下滑提示只画在"猜不出来"的那几个键上。
     *
     * 右下角写的是下滑会出什么。可要是下滑出的就是上滑那个字符的另一个宽度，
     * 用户瞄一眼右上角就知道了 —— 每个键都挂两个提示，键面会很吵，其中一半信息
     * 是白写的。真正需要写出来的只有那几个"下滑换了另一个字符"的键。
     */
    @Test
    public void 只有换了字符的下滑才在右下角写提示() {
        KeyboardView view = newKeyboard();

        // 这几个下滑出的不是上滑的另一个宽度，必须写出来。
        // h 上滑是 &、下滑是破折号，x 上滑是 -、下滑是下划线，z 上滑是 +、下滑是 =，
        // 都不是"另一个宽度"，猜不出来。
        for (String key : new String[]{"o", "p", "x", "f", "g", "j", "h", "z", "，"}) {
            assertTrue("「" + key + "」的下滑提示该写出来（下滑是「"
                            + view.shownSwipeDownForTest(key) + "」，上滑是「"
                            + view.shownSwipeForTest(key) + "」）",
                    view.downHintNeededForTest(key));
        }

        // s 的下滑是反引号，跟它的上滑 @ 没有关系，也得写出来（2026-12 从 m 挪过来的）
        assertTrue("「s」的下滑是反引号，得写出来", view.downHintNeededForTest("s"));

        // 这几个的下滑只是上滑的另一个宽度（或者压根没有下滑），右下角留空
        for (String key : new String[]{"a", "d", "k", "l", "c", "v", "b", "n",
                ".", "。", "/"}) {
            assertFalse("「" + key + "」的下滑猜得出来，右下角不该再写一遍",
                    view.downHintNeededForTest(key));
        }
    }

    /**
     * 中文引号分左右，一个手势出一边，下一次换另一边。
     *
     * 这不是"同一个字符的两种宽度"——`‘` 和 `’` 是两个码位，转成半角都是 `'`，
     * 靠宽度分不出来。打「他说」之后想要的必然是右引号，不该再给一个左引号。
     *
     * 两对引号的状态是**分开**的：`‘…“…”…’` 这种嵌套是常态，共用一个开关的话
     * 嵌一层就错位。
     */
    @Test
    public void 中文引号左右交替() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        for (int i = 0; i < 3; i++) {
            swipeUp(view, view.centerXForTest("c"), view.centerYForTest("c"));
        }
        assertEquals("单引号该一左一右地出，实际：" + events,
                java.util.Arrays.asList("swipe:‘", "swipe:’", "swipe:‘"), events);

        events.clear();
        swipeUp(view, view.centerXForTest("v"), view.centerYForTest("v"));
        swipeUp(view, view.centerXForTest("v"), view.centerYForTest("v"));
        assertEquals("双引号自己记一份，和单引号不串，实际：" + events,
                java.util.Arrays.asList("swipe:“", "swipe:”"), events);

        // 键面上的提示也跟着走：下一个是哪一个就画哪一个
        assertEquals("下一个该是左双引号", "“", view.shownSwipeForTest("v"));
        assertEquals("单引号那一边不受影响", "’", view.shownSwipeForTest("c"));

        // 中文模式的下滑是半角那一个，它不分左右、也不该把计数翻掉
        events.clear();
        swipeDown(view, view.centerXForTest("c"), view.centerYForTest("c"));
        assertEquals("中文下滑该是半角撇号", "swipe:'", events.get(0));
        assertEquals("半角引号不该动交替的计数", "’", view.shownSwipeForTest("c"));
    }

    /** 英文模式反过来：上滑是半角，下滑才是中文引号（同样一左一右）。 */
    @Test
    public void 英文模式下引号上滑半角_下滑才是中文引号() {
        KeyboardView view = newKeyboard();
        view.setEnglish(true);
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        swipeUp(view, view.centerXForTest("v"), view.centerYForTest("v"));
        assertEquals("英文上滑该是半角双引号", "swipe:\"", events.get(0));

        swipeDown(view, view.centerXForTest("v"), view.centerYForTest("v"));
        swipeDown(view, view.centerXForTest("v"), view.centerYForTest("v"));
        assertEquals("下滑该一左一右地出中文引号，实际：" + events,
                java.util.Arrays.asList("swipe:\"", "swipe:“", "swipe:”"), events);
    }

    /** 换输入框之后引号从左边重新开始。 */
    @Test
    public void 换输入框之后引号从左边重新开始() throws Exception {
        PinyinInputMethod service = startService();
        layoutKeyboardArea(service);

        KeyboardView keyboard = service.keyboardForTest();
        List<String> events = new ArrayList<>();
        keyboard.setListener(new RecordingListener(events));

        swipeUp(keyboard, keyboard.centerXForTest("c"), keyboard.centerYForTest("c"));
        assertEquals("swipe:‘", events.get(0));

        service.onStartInput(null, false);
        assertEquals("新输入框里的第一对引号该从左引号开始",
                "‘", keyboard.shownSwipeForTest("c"));
    }

    /**
     * 全半角两张表必须一一对应。
     *
     * 转换是按下标对起来的（`HALF_PUNCT.charAt(FULL_PUNCT.indexOf(c))`），所以
     * 少写一个字符不是"漏了那个字符"这么轻 —— 后面全部错位，一整片符号会转成
     * 别的字符。而且错位之后单看某一个字符的测试往往是绿的（除非正好挑中错开的
     * 那一个），只有整表对一遍才看得出来。
     */
    @Test
    public void 全半角两张表一一对应() {
        String full = KeyboardView.fullPunctForTest();
        String half = KeyboardView.halfPunctForTest();
        assertEquals("两张表必须一样长，实际全角 " + full.length() + " / 半角 " + half.length(),
                full.length(), half.length());

        for (int i = 0; i < full.length(); i++) {
            char f = full.charAt(i);
            char h = half.charAt(i);
            assertEquals("全角表里不该有重复的「" + f + "」，重复了 indexOf 只会认第一个",
                    i, full.indexOf(f));
            assertEquals("「" + f + "」该转成「" + h + "」",
                    String.valueOf(h), KeyboardView.toHalfWidthForTest(String.valueOf(f)));
            assertTrue("半角那一列不该出现非 ASCII 字符：「" + h + "」", h < 0x7F);
        }
    }

    /** 全是数字就当成数字那一排（它们的全半角不参与切换）。 */
    private static boolean isDigits(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return false;
            }
        }
        return !text.isEmpty();
    }

    /**
     * 字母页上所有能挂滑动的键。
     *
     * 摆在这里而不是从 KeyboardView 读，是为了让上面那几条"扫一遍"的测试
     * **必须手写一遍这张名单** —— 加了新键而忘了补进来，测试本身就会提醒。
     */
    private static final String[] LETTER_PAGE_KEYS = {
            "q", "w", "e", "r", "t", "y", "u", "i", "o", "p",
            "a", "s", "d", "f", "g", "h", "j", "k", "l",
            "z", "x", "c", "v", "b", "n", "m",
            "，", ".", "。", "/",
    };

    @Test
    public void 手势往下滑会出下滑字符() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        swipeDown(view, view.centerXForTest("x"), view.centerYForTest("x"));
        assertEquals("swipe:_", events.get(0));

        swipeDown(view, view.centerXForTest("h"), view.centerYForTest("h"));
        assertEquals("swipe:——", events.get(1));

        swipeDown(view, view.centerXForTest("o"), view.centerYForTest("o"));
        assertEquals("swipe:[", events.get(2));

        swipeDown(view, view.centerXForTest("k"), view.centerYForTest("k"));
        assertEquals("swipe:(", events.get(3));
    }

    /** 一个键上下各挂一层；往哪边滑就走哪边，互不干扰。 */
    @Test
    public void 有上滑也有下滑的键两边互不干扰() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        swipeUp(view, view.centerXForTest("k"), view.centerYForTest("k"));
        assertEquals("swipe:（", events.get(0));
        swipeDown(view, view.centerXForTest("k"), view.centerYForTest("k"));
        assertEquals("swipe:(", events.get(1));

        // 反过来走一遍，确认不是"先判哪边就一直是哪边"
        events.clear();
        swipeDown(view, view.centerXForTest("k"), view.centerYForTest("k"));
        assertEquals("swipe:(", events.get(0));
        swipeUp(view, view.centerXForTest("k"), view.centerYForTest("k"));
        assertEquals("swipe:（", events.get(1));
    }

    @Test
    public void 往下滑距离不够就还是普通按键() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float x = view.centerXForTest("k");
        float y = view.centerYForTest("k");
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, x, y + 20, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y + 20, 0));

        assertEquals("只往下挪一点点，该按普通字母处理", "letter:k", events.get(0));
    }

    // ------------------------------------------------------ 多点触控 ----

    /**
     * 两根手指分开按两个键，**两个都要出字**，而且顺序按按下的先后。
     *
     * 用户报的是："多个手指在打字时可能出现前一个按下还没抬起，下一个就按下的情况，
     * 此时后一个按下的键并没有触发。"（复现：改动前第二根手指那条断言就红，
     * 原因是 `ACTION_POINTER_DOWN` 没有接，落到了 `default` 交给 super。）
     */
    @Test
    public void 两根手指分开按两个键都能出字且按按下顺序() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float kx = view.centerXForTest("k");
        float ky = view.centerYForTest("k");
        float ex = view.centerXForTest("e");
        float ey = view.centerYForTest("e");

        // 手指 0 按下 k 且**不抬**，手指 1 接着按下 e
        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_DOWN,
                new int[]{0}, new float[]{kx}, new float[]{ky}));
        view.dispatchTouchEvent(multiTouch(pointerAction(MotionEvent.ACTION_POINTER_DOWN, 1),
                new int[]{0, 1}, new float[]{kx, ex}, new float[]{ky, ey}));

        // 新手指按下的那一刻，先按下的 k 就被结算了 —— "先按下的先触发"落在这儿。
        // 新手指自己（e）要等它抬起来才出字，这正是普通点击原本的节奏。
        assertEquals("先按下的「k」该先出字，实际：" + events, "letter:k", events.get(0));

        // 各自抬起。手指 0 按下的 k 上面已经结算过了，这里抬起不该再出一次。
        view.dispatchTouchEvent(multiTouch(pointerAction(MotionEvent.ACTION_POINTER_UP, 0),
                new int[]{0, 1}, new float[]{kx, ex}, new float[]{ky, ey}));
        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_UP,
                new int[]{1}, new float[]{ex}, new float[]{ey}));

        assertTrue("第二根手指按下的「e」也该出字，实际：" + events, events.contains("letter:e"));
        assertEquals("一共两个字母，不多不少：" + events, 2, events.size());
        assertEquals("letter:k", events.get(0));
        assertEquals("letter:e", events.get(1));
    }

    /**
     * 两根手指按下，**后面那根先抬起**，出字顺序仍然是按下的顺序。
     *
     * 这条比上一条更接近用户遇到的实际情况：快速打字时两根手指的重叠段里，
     * 谁先松手是不一定的。要是按"谁先抬起谁先出"来算，这里就会打成「ek」。
     */
    @Test
    public void 后按下的手指先抬起也按按下顺序出字() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float kx = view.centerXForTest("k");
        float ky = view.centerYForTest("k");
        float ex = view.centerXForTest("e");
        float ey = view.centerYForTest("e");

        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_DOWN,
                new int[]{0}, new float[]{kx}, new float[]{ky}));
        view.dispatchTouchEvent(multiTouch(pointerAction(MotionEvent.ACTION_POINTER_DOWN, 1),
                new int[]{0, 1}, new float[]{kx, ex}, new float[]{ky, ey}));
        // e（后按下的）先抬
        view.dispatchTouchEvent(multiTouch(pointerAction(MotionEvent.ACTION_POINTER_UP, 1),
                new int[]{0, 1}, new float[]{kx, ex}, new float[]{ky, ey}));
        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_UP,
                new int[]{0}, new float[]{kx}, new float[]{ky}));

        assertEquals("顺序乱了：" + events, 2, events.size());
        assertEquals("先按下的仍然是先出：" + events, "letter:k", events.get(0));
        assertEquals("letter:e", events.get(1));
    }

    /**
     * 一根手指正在上滑，另一根手指按下来 —— 上滑照旧生效，不被顶掉。
     *
     * 多指打字时"先按下的先触发"是在**新手指按下的那一刻**结算前面那根的，
     * 所以结算时必须看这根手指**自己**的滑动状态。要是随手抓一个全局状态来判，
     * 这种"一根在滑、一根在按"的输入就会滑出个别的字来。
     */
    @Test
    public void 一根手指在上滑时另一根手指按下不会打断它() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float kx = view.centerXForTest("k");
        float ky = view.centerYForTest("k");
        float ex = view.centerXForTest("e");
        float ey = view.centerYForTest("e");

        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_DOWN,
                new int[]{0}, new float[]{kx}, new float[]{ky}));
        // 手指 0 把 k 往上推出去（k 的上滑是「（」）。推得要够过阈值 ——
        // 阈值是键高的 42%，60 像素已经不够了
        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_MOVE,
                new int[]{0}, new float[]{kx}, new float[]{ky - 100}));
        // 手指 1 这时按下来，把上面那根结算掉
        view.dispatchTouchEvent(multiTouch(pointerAction(MotionEvent.ACTION_POINTER_DOWN, 1),
                new int[]{0, 1}, new float[]{kx, ex}, new float[]{ky - 100, ey}));
        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_UP,
                new int[]{1}, new float[]{ex}, new float[]{ey}));

        assertEquals("先出的是 k 的上滑结果，实际：" + events, "swipe:（", events.get(0));
        assertEquals("再出第二根手指按下的 e，实际：" + events, "letter:e", events.get(1));
        assertEquals("一共两个事件：" + events, 2, events.size());
    }

    /** 多指中途被打断（CANCEL）：还没结算的手指一个都不许出字。 */
    @Test
    public void 多指中途取消不出字() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        float kx = view.centerXForTest("k");
        float ky = view.centerYForTest("k");

        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_DOWN,
                new int[]{0}, new float[]{kx}, new float[]{ky}));
        view.dispatchTouchEvent(multiTouch(MotionEvent.ACTION_CANCEL,
                new int[]{0}, new float[]{kx}, new float[]{ky}));

        assertTrue("取消的这一次触摸不该出字，实际：" + events, events.isEmpty());
    }

    // ------------------------------------------------------ 横屏两端留白 ----

    /**
     * 横屏时按键两端各留一个导航栏厚度，键盘本身照旧铺满。
     *
     * 用户报的是："横屏模式需要两端都空出一个导航栏的高度，现在是[有]导航栏那一端
     * 空出了，不好看，需要让键盘全屏然后把按键往中间的方式来做，两边留出空白。"
     * 原来只有系统让开的那一侧是空的，另一侧按键顶到屏幕边，看着是歪的。
     */
    @Test
    public void 横屏时按键两端各留一个导航栏厚度() {
        KeyboardView view = newKeyboard();
        float leftBefore = view.boundsForTest("q").left;
        float rightBefore = view.boundsForTest("↵").right;

        view.setLandscapeGutter(60);

        assertEquals("左边该留出一个导航栏厚度", 60, view.sideInsetLeftForTest());
        assertEquals("右边该留出一个导航栏厚度", 60, view.sideInsetRightForTest());
        assertEquals("最左边的键该整体右移一个留白",
                leftBefore + 60, view.boundsForTest("q").left, 0.01f);
        assertEquals("最右边的键该整体左移一个留白",
                rightBefore - 60, view.boundsForTest("↵").right, 0.01f);
    }

    /** 不留白时（竖屏）按键照旧铺满 —— 这条规则不能漏到竖屏去。 */
    @Test
    public void 不留白时按键照旧铺满() {
        KeyboardView view = newKeyboard();
        view.setLandscapeGutter(120);
        view.setLandscapeGutter(0);

        assertEquals("关掉留白后左内缩该归零", 0, view.sideInsetLeftForTest());
        assertEquals("关掉留白后右内缩该归零", 0, view.sideInsetRightForTest());
    }

    /** 横屏开"拆两边"时，两半也各自留白，不能有一半顶到屏幕边。 */
    @Test
    public void 横屏拆两边时两端照样留白() {
        KeyboardView view = newKeyboard();
        view.setSplit(true);
        relayout(view);
        view.setLandscapeGutter(60);

        float leftMost = Float.MAX_VALUE;
        float rightMost = -Float.MAX_VALUE;
        for (String label : new String[]{"q", "a", "z", "t", "g", "b", "空格", "↵"}) {
            RectF bounds = view.boundsForTest(label);
            if (bounds != null) {
                leftMost = Math.min(leftMost, bounds.left);
                rightMost = Math.max(rightMost, bounds.right);
            }
        }
        int width = view.getWidth();
        assertTrue("拆两边之后最左边的键该还在留白里，实际 " + leftMost, leftMost >= 60);
        assertTrue("拆两边之后最右边的键该还在留白里，实际 " + rightMost,
                rightMost <= width - 60);
    }

    /**
     * 造一个多指的触摸事件。
     *
     * @param action 已经带上指针下标的动作（第几根手指按下/抬起要用
     *               {@link #pointerAction} 拼进高位）
     */
    private static MotionEvent multiTouch(int action, int[] ids, float[] xs, float[] ys) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[ids.length];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[ids.length];
        for (int i = 0; i < ids.length; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = ids[i];
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = xs[i];
            coords[i].y = ys[i];
            coords[i].pressure = 1f;
            coords[i].size = 1f;
        }
        long t = SystemClock.uptimeMillis();
        return MotionEvent.obtain(t, t, action, ids.length, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    /** 把"第几根手指"编码进动作里（ACTION_POINTER_DOWN / UP 要这个）。 */
    private static int pointerAction(int action, int index) {
        return action | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    }

    @Test
    public void 没有下滑的键往下拉不会触发下滑() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        for (String label : new String[]{"q", "空格", "⌫", "⇧", "↵"}) {
            assertFalse("「" + label + "」不该有下滑", view.hasSwipeDownForTest(label));
        }

        swipeDown(view, view.centerXForTest("q"), view.centerYForTest("q"));
        assertFalse("没有下滑动作的键不该出下滑事件，实际：" + events,
                !events.isEmpty() && events.get(0).startsWith("swipe:"));
    }

    /**
     * 上滑提示画在右上角、下滑提示画在右下角。
     *
     * 位置本身就是方向 —— 有的键上下两层都有（k 上滑「（」、下滑「(」），两层提示
     * 都堆在右上角的话，只能靠颜色或者先后去分，那是要停下来想一下才读得懂的。
     * 这条真的把键盘画成位图，去数那两个角上的像素：光查"有没有这个字符串"证明不了
     * 它画在哪。
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void 上下两层的提示各占一个键角() {
        KeyboardView view = newKeyboard();
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(),
                Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(bitmap));

        // 对照：⇧ 上下都没有提示，两个角都该是干净的
        assertEquals("⇧ 右上角不该有提示", 0, hintPixels(view, bitmap, "⇧", true));
        assertEquals("⇧ 右下角不该有提示", 0, hintPixels(view, bitmap, "⇧", false));

        // q 只有上滑（数字 1）
        assertTrue("q 右上角该有上滑提示", hintPixels(view, bitmap, "q", true) > 0);
        assertEquals("q 没有下滑，右下角该是空的", 0, hintPixels(view, bitmap, "q", false));

        // x 两层都有：－ 在右上、—— 在右下
        assertTrue("x 右上角该有上滑提示", hintPixels(view, bitmap, "x", true) > 0);
        assertTrue("x 右下角该有下滑提示", hintPixels(view, bitmap, "x", false) > 0);

        // o 是 9 在右上、[ 在右下
        assertTrue("o 右上角该有上滑提示", hintPixels(view, bitmap, "o", true) > 0);
        assertTrue("o 右下角该有下滑提示", hintPixels(view, bitmap, "o", false) > 0);

        // k 有下滑，但下滑只是上滑的另一个宽度（（ 对 (），右下角该留空 ——
        // 每个键都挂两个提示，键面会很吵，而这一半信息是白写的
        assertTrue("k 右上角该有上滑提示", hintPixels(view, bitmap, "k", true) > 0);
        assertEquals("k 的右下角该是空的（下滑猜得出来）",
                0, hintPixels(view, bitmap, "k", false));
    }

    /**
     * 数一个键某个角上有多少个提示色的像素。
     *
     * 只看键右侧 30%、上下各 28% 那两条窄带 —— 主字符画在键的正中，够不到这么边上，
     * 落在这条里的深色像素只可能是角上的提示。亮度线取 0.7：提示色是 0xFF80868B，
     * 键底（白 / 0xFFD6D9DE）和键缝都在它上面留了一截余量。
     */
    private static int hintPixels(KeyboardView view, Bitmap bitmap, String label, boolean top) {
        RectF bounds = view.boundsForTest(label);
        assertNotNull("该有「" + label + "」这个键", bounds);
        int x0 = (int) (bounds.right - bounds.width() * 0.30f);
        int x1 = (int) Math.ceil(bounds.right) - 1;
        int y0 = top ? (int) bounds.top + 1 : (int) (bounds.bottom - bounds.height() * 0.28f);
        int y1 = top ? (int) (bounds.top + bounds.height() * 0.28f) : (int) bounds.bottom - 1;
        int count = 0;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                int c = bitmap.getPixel(x, y);
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                if ((r + g + b) / 3 < 178) {
                    count++;
                }
            }
        }
        return count;
    }

    @Test
    public void 第二排两端加宽到一点三倍() {
        KeyboardView view = newKeyboard();
        float middle = view.keyWidthForTest("s");

        assertEquals("a 该宽 1.3 倍", 1.3f, view.keyWidthForTest("a") / middle, 0.01f);
        assertEquals("l 该宽 1.3 倍", 1.3f, view.keyWidthForTest("l") / middle, 0.01f);
        assertEquals("中间那些键不动", 1.0f, view.keyWidthForTest("g") / middle, 0.01f);
    }

    @Test
    public void 大小写收成普通宽_退格独吞多出的宽度() {
        KeyboardView view = newKeyboard();
        float middle = view.keyWidthForTest("z");

        assertEquals("大小写切换该和字母键一样宽", 1.0f,
                view.keyWidthForTest("⇧") / middle, 0.01f);
        assertEquals("退格该宽 1.6 倍", 1.6f, view.keyWidthForTest("⌫") / middle, 0.01f);
    }

    /**
     * 底排的宽度：五个符号键和中/英都跟**上一排的字母键**一样宽，空格宽一点点，
     * 剩下的全给回车。
     *
     * 拿来比的字母键是上一排的 z，不是第一排的 q —— 上一排是 9 个键、底排是
     * 8 个，两排的可用宽度（行宽减去各自的缝）本来就不一样，拿 q 去比是对不到
     * 一起的。这一排的宽度也不是按权重表分的，而是布局时照着上一排反推出来的
     * （见 KeyboardView.bottomRowSpecs）。
     */
    @Test
    public void 底排宽度跟上一排字母键对齐() {
        KeyboardView view = newKeyboard();

        float letter = view.keyWidthForTest("z");
        assertTrue("上一排的字母键得先量得出来", letter > 0f);

        for (String symbol : new String[]{"，", "/", ".", "。"}) {
            assertEquals("符号键「" + symbol + "」该和上一排字母键一样宽",
                    letter, view.keyWidthForTest(symbol), 0.01f);
        }
        // 最左边那个空白占位键也是标准宽度 —— 它要是窄一点或者宽一点，
        // 这一排的键就整体错位了
        assertEquals("空白键该和上一排字母键一样宽",
                letter, view.keyWidthForTest(""), 0.01f);
        assertEquals("中/英该和大小写切换一样宽",
                view.keyWidthForTest("⇧"), view.keyWidthForTest("中/英"), 0.01f);
        assertEquals("中/英也就是一个字母键宽",
                letter, view.keyWidthForTest("中/英"), 0.01f);

        // 回车吃掉剩下的全部：它按下去是换行，点偏的代价比别的键都大，
        // 所以空格加宽之后它仍然是这一排最宽的键
        float enter = view.keyWidthForTest("↵");
        float space = view.keyWidthForTest("空格");
        assertTrue("回车该比空格还宽，实际 " + (enter / space) + " 倍", enter > space);
        assertTrue("回车该比字母键宽出一大截，实际 " + (enter / letter) + " 倍",
                enter > letter * 1.5f);

        // 整排加起来该正好是这一排的可用宽度。
        // 底排是 8 个键（空白、中/英、逗号、空格、/、.、。、回车），缝比键多一条。
        float q = view.keyWidthForTest("q");
        float gap = (1080f - 10f * q) / 11f; // 第一排 10 个键、11 条缝
        float row = view.keyWidthForTest("") + view.keyWidthForTest("中/英")
                + view.keyWidthForTest("，") + view.keyWidthForTest("空格")
                + view.keyWidthForTest("/")
                + view.keyWidthForTest(".") + view.keyWidthForTest("。") + enter;
        assertEquals("这一排该正好铺满可用宽度（1080 减去 9 条缝）",
                1080f - 9f * gap, row, 0.5f);
    }

    /**
     * 开数字/符号页的入口在**逗号键的上滑**上，空白键什么都不做。
     *
     * 那个入口原来就在逗号上。这一版把逗号键拿掉之后，入口一度挂在最左边那个空白
     * 占位键的上滑上 —— 那是从字母键盘进数字/符号页的唯一入口，必须留在这一排的
     * 某一个键上。现在逗号回来了，入口也跟着回来：按下出「，」，上滑出「123」。
     *
     * 空白键是**真的空白**：没有字符、没有上滑、按下去什么都不发生。
     */
    @Test
    public void 逗号键上滑会打开数字符号页() {
        KeyboardView view = newKeyboard();
        assertEquals(KeyboardView.PAGE_LETTERS, view.page());

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));
        tap(view, view.centerXForTest(""), view.centerYForTest(""));
        assertEquals("空白键按下去什么都不该发生：" + events, 0, events.size());
        assertEquals("按了空白键也不该换页", KeyboardView.PAGE_LETTERS, view.page());

        swipeUp(view, view.centerXForTest("，"), view.centerYForTest("，"));
        relayout(view);

        assertEquals(KeyboardView.PAGE_GRID, view.page());
        List<String> labels = view.labelsForTest();
        assertTrue("左边该是一列 tab：" + labels,
                labels.contains("数字") && labels.contains("最近"));
        assertTrue("符号分类和数字在同一层，不用再点一次进去",
                labels.contains("数学") && labels.contains("货币") && labels.contains("特殊"));
        assertTrue("数字屏底下不该挂功能排 —— 九宫格自己就带退格",
                view.functionLabelsForTest().isEmpty());
        assertFalse("tab 列里也不该再有 ABC 那一项", labels.contains("ABC"));
        assertEquals("默认停在数字那一格", 0, view.gridTab());
        for (String digit : new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "."}) {
            assertTrue("九宫格该有「" + digit + "」：" + labels, labels.contains(digit));
        }
    }

    @Test
    public void 数字是九宫格_符号一排五个() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);
        assertEquals("数字用三列", 3, view.gridColumnsForTest());
        assertFalse("数字那一屏里不该有顿号", view.labelsForTest().contains("、"));

        // 「常用」是第三个 tab，在可视区里（第四个往后得滚动才看得到）
        tap(view, view.centerXForTest("常用"), view.centerYForTest("常用"));
        relayout(view);

        assertEquals("常用是第三个 tab", 2, view.gridTab());
        assertEquals("符号一排五个", 5, view.gridColumnsForTest());
        assertTrue("换成常用标点了：" + view.labelsForTest(),
                view.labelsForTest().contains("、"));
        assertFalse("数字该让位", view.labelsForTest().contains("7"));
    }

    @Test
    public void 网格页按数字直接上屏不走拼音() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        tap(view, view.centerXForTest("7"), view.centerYForTest("7"));
        assertEquals("数字该当成普通字符上屏，不能进拼音串：" + events,
                "punct:7", events.get(0));
        assertTrue("输过的符号该记进「最近」", view.recentSymbolsForTest().contains("7"));
    }

    @Test
    public void 功能排只挂在符号屏的最后一排() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        // 数字屏：整屏都是九宫格，底下不挂功能排
        assertTrue("数字屏没有功能排", view.functionLabelsForTest().isEmpty());
        assertFalse("数字屏也不该有空格键", view.labelsForTest().contains("空格"));
        assertTrue("但九宫格自己带着退格", view.labelsForTest().contains("⌫"));

        tap(view, view.centerXForTest("常用"), view.centerYForTest("常用"));
        relayout(view);

        assertEquals("符号屏的最后一排该是空格、删除、回键盘",
                java.util.Arrays.asList("空格", "⌫", "回键盘"),
                view.functionLabelsForTest());
    }

    /**
     * 符号面板里得有「中文」和「英文」两个分类。
     *
     * 英文那一类是补真正缺的一块：以前中文模式下打不出 `~` `{` `|` 这些半角符号，
     * 只能把输入法整个切到英文模式，再从字母键的上滑里翻。
     */
    @Test
    public void 符号面板有中文和英文两个分类() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        List<String> tabs = view.tabLabelsForTest();
        assertTrue("tab 里该有「中文」：" + tabs, tabs.contains("中文"));
        assertTrue("tab 里该有「英文」：" + tabs, tabs.contains("英文"));

        // 中文：一整套全角标点
        tap(view, view.centerXForTest("中文"), view.centerYForTest("中文"));
        relayout(view);
        List<String> chinese = view.labelsForTest();
        for (String symbol : new String[]{"，", "。", "、", "“", "”", "《", "》", "【", "】"}) {
            assertTrue("中文分类该有「" + symbol + "」：" + chinese, chinese.contains(symbol));
        }

        // 英文：整套半角 ASCII 标点
        tap(view, view.centerXForTest("英文"), view.centerYForTest("英文"));
        relayout(view);
        List<String> english = view.labelsForTest();
        for (String symbol : new String[]{"!", "#", "$", "&", "*", "{", "|", "}", "~", "\\"}) {
            assertTrue("英文分类该有「" + symbol + "」：" + english, english.contains(symbol));
        }
        assertFalse("英文分类里不该混进全角标点：" + english, english.contains("，"));
    }

    @Test
    public void 括号分类里每一对的两个都在() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);
        tap(view, view.centerXForTest("括号"), view.centerYForTest("括号"));
        relayout(view);

        List<String> labels = view.labelsForTest();
        for (String pair : new String[]{"（）", "《》", "【】", "「」", "｛｝", "［］"}) {
            assertTrue("「" + pair.charAt(0) + "」和「" + pair.charAt(1) + "」该都在：" + labels,
                    labels.contains(String.valueOf(pair.charAt(0)))
                            && labels.contains(String.valueOf(pair.charAt(1))));
        }
    }

    /**
     * 网格页右边那一列：加、减、等号，加一个回键盘。
     *
     * **只有数字屏才有它。** 九宫格底下不挂功能排，没有这一列就没有回字母页的路；
     * 符号屏底下自带一排出口，再摆一列就是同一屏上两个「回键盘」。
     */
    @Test
    public void 网格页右边那一列只属于数字屏() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        assertEquals("数字屏右边那一列该是这四个",
                java.util.Arrays.asList("+", "-", "=", "回键盘"), view.sideLabelsForTest());

        // 数字屏上直接点它就能回字母页。这时候功能排是空的，
        // 按文字找键只会找到右边这一列的那个
        tap(view, view.centerXForTest("回键盘"), view.centerYForTest("回键盘"));
        relayout(view);
        assertEquals("数字屏右边那一列的「回键盘」得管用",
                KeyboardView.PAGE_LETTERS, view.page());

        // 加减等号直接上屏，不走拼音
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));
        tap(view, view.centerXForTest("+"), view.centerYForTest("+"));
        assertEquals("punct:+", events.get(0));
        tap(view, view.centerXForTest("-"), view.centerYForTest("-"));
        assertEquals("punct:-", events.get(1));
        tap(view, view.centerXForTest("="), view.centerYForTest("="));
        assertEquals("punct:=", events.get(2));

        // 换到符号屏，这一列就该没有了 —— 符号屏的回字母页在底排那一排上
        tap(view, view.centerXForTest("常用"), view.centerYForTest("常用"));
        relayout(view);
        assertTrue("符号屏不该有右边那一列，实际：" + view.sideLabelsForTest(),
                view.sideLabelsForTest().isEmpty());
        assertEquals("符号屏底下该自带那排出口",
                java.util.Arrays.asList("空格", "⌫", "回键盘"),
                view.functionLabelsForTest());
    }

    /**
     * 数字屏左右两列一样宽，中间那片内容区因此以屏幕中线对称 —— 九宫格铺满它就已经
     * 居中了，不用再单独算偏移。**这条只对数字屏成立**：符号屏没有右边那一列，
     * 内容区是从 tab 列一直铺到屏幕右边的。
     *
     * tab 列的宽度也在这里钉住：它砍到了原来的 2/3。
     */
    @Test
    public void 数字屏左右两列等宽_九宫格因此居中() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        RectF tab = view.boundsForTest("数字");
        RectF side = view.boundsForTest("+");
        assertEquals("左右两列该一样宽", tab.width(), side.width(), 0.01f);
        assertEquals("左边留白该和右边留白一样（否则中间那片不是居中）",
                tab.left, 1080f - side.right, 0.01f);

        // 砍宽之前是 min(屏宽 * 0.20, 行高 * 1.8)
        float before = Math.min(1080f * 0.20f, view.rowHeightForTest() * 1.8f);
        assertEquals("tab 列该砍到原来的 2/3", before * 2f / 3f, tab.width(), 0.01f);

        // 九宫格中间那一列的中心该正好落在屏幕中线上
        assertEquals("九宫格该以屏幕中线对称", 540f, view.boundsForTest("2").centerX(), 0.01f);
    }

    @Test
    public void 两屏各有各的回键盘出口() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        // 数字屏：底下不挂功能排，回字母页只有右边那一列这一条路
        tap(view, view.centerXForTest("回键盘"), view.centerYForTest("回键盘"));
        relayout(view);
        assertEquals("数字屏右边那一列的「回键盘」", KeyboardView.PAGE_LETTERS, view.page());

        // 符号屏：右边那一列没有了，出口在底排最右边那个键上
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);
        tap(view, view.centerXForTest("常用"), view.centerYForTest("常用"));
        relayout(view);

        assertTrue("符号屏不该有右边那一列", view.sideLabelsForTest().isEmpty());
        tap(view, view.centerXForTest("回键盘"), view.centerYForTest("回键盘"));
        relayout(view);
        assertEquals("符号屏底排的「回键盘」", KeyboardView.PAGE_LETTERS, view.page());
    }

    @Test
    public void 最近那个tab列出刚输过的符号() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));
        tap(view, view.centerXForTest("3"), view.centerYForTest("3"));

        // 回字母页输一个句号（逗号键已经取消，底排剩下的符号键里挑一个）
        view.setPage(KeyboardView.PAGE_LETTERS);
        relayout(view);
        tap(view, view.centerXForTest("。"), view.centerYForTest("。"));

        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);
        tap(view, view.centerXForTest("最近"), view.centerYForTest("最近"));
        relayout(view);

        assertEquals("切到「最近」那一格", 1, view.gridTab());
        List<String> recent = view.labelsForTest();
        assertTrue("刚输过的都该在里面：" + recent,
                recent.contains("。") && recent.contains("3"));
    }

    @Test
    public void 换一页会把按下的状态清干净() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 按住退格不放
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN,
                view.centerXForTest("⌫"), view.centerYForTest("⌫"), 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700));
        assertTrue("长按该已经删了几下", events.size() > 0);

        // 这时候换页（用户可能顺手滑了逗号）
        view.setPage(KeyboardView.PAGE_GRID);
        int before = events.size();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));

        assertEquals("换页之后长按连发该停下 —— 那个退格键已经不在这一页上了",
                before, events.size());
    }

    /**
     * 中英键的字要跟着模式变，而且**不重新布局也得变**。
     *
     * 这里刻意不去 measure/layout：原来键面上的字是在布局时算死存进 Key 的，
     * 切模式只 invalidate 不重新布局，字就永远停在「中/英」，用户根本看不出
     * 现在是中文还是英文。
     */
    @Test
    public void 中英键会跟着当前模式变字() {
        KeyboardView view = newKeyboard();

        assertEquals("中文模式下显示「中」", "中", view.shownLabelForTest("中/英"));

        view.setEnglish(true);
        assertEquals("英文模式下显示「英」", "英", view.shownLabelForTest("中/英"));

        view.setEnglish(false);
        assertEquals("切回来还是「中」", "中", view.shownLabelForTest("中/英"));
    }

    /**
     * 英文模式下全角标点要换成半角 —— 键面上显示的和实际打出来的都得是半角。
     *
     * 两件事都得改：英文里打「，」「。」说不通；而且键面要是还写着「，」、按下去
     * 却打出「,」，那更意外。
     */
    @Test
    public void 英文模式下标点出半角() {
        KeyboardView view = newKeyboard();
        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        // 中文模式：全角
        tap(view, view.centerXForTest("。"), view.centerYForTest("。"));
        assertEquals("punct:。", events.get(0));

        // 中文模式下问号是「。」键的上滑
        events.clear();
        swipeUp(view, view.centerXForTest("。"), view.centerYForTest("。"));
        assertEquals("中文模式下句号上滑该是全角问号", "swipe:？", events.get(0));

        view.setEnglish(true);
        // 「。」转半角就是「.」，而底排本来就有个「.」键，所以它让位给反引号
        assertEquals("英文模式下句号该让位给反引号", "`", view.shownLabelForTest("。"));
        // 主字符让位了，但上滑的位置不动：问号在两个模式下都是「。」键的上滑
        assertEquals("英文模式下句号键的上滑提示该是半角问号",
                "?", view.shownSwipeForTest("。"));

        events.clear();
        tap(view, view.centerXForTest("。"), view.centerYForTest("。"));
        assertEquals("punct:`", events.get(0));

        // 上滑跟着走的是"全角转半角"，位置不变 —— 英文模式不该少一个问号
        events.clear();
        swipeUp(view, view.centerXForTest("。"), view.centerYForTest("。"));
        assertEquals("英文模式下句号上滑该是半角问号", "swipe:?", events.get(0));

        // 上排那些上滑同理，也只是全角转半角
        events.clear();
        swipeUp(view, view.centerXForTest("n"), view.centerYForTest("n"));
        assertEquals("分号该出半角", "swipe:;", events.get(0));
        swipeUp(view, view.centerXForTest("b"), view.centerYForTest("b"));
        assertEquals("冒号该出半角", "swipe::", events.get(1));
        swipeUp(view, view.centerXForTest("k"), view.centerYForTest("k"));
        assertEquals("左括号该出半角", "swipe:(", events.get(2));
    }

    @Test
    public void 大小写键也会跟着状态变字() {
        KeyboardView view = newKeyboard();

        assertEquals("⇧", view.shownLabelForTest("⇧"));

        view.setShifted(true);
        assertEquals("按下之后该变成 ⇪", "⇪", view.shownLabelForTest("⇧"));

        view.setShifted(false);
        assertEquals("松开又变回来", "⇧", view.shownLabelForTest("⇧"));
    }

    @Test
    public void 切到英文之后输入法会把状态传给键盘() throws Exception {
        PinyinInputMethod service = startService();
        KeyboardView keyboard = service.keyboardForTest();
        assertNotNull(keyboard);
        // Robolectric 不会自动布局，得先给它一个尺寸，键才会真的算出来
        relayout(keyboard);

        assertEquals("一开始是中文", "中", keyboard.shownLabelForTest("中/英"));

        service.onToggleLanguage();
        assertEquals("切过去之后键面该说「英」", "英",
                keyboard.shownLabelForTest("中/英"));

        service.onToggleLanguage();
        assertEquals("切回来", "中", keyboard.shownLabelForTest("中/英"));
    }

    /**
     * 空格比普通键宽出半个键还多。
     *
     * 这里的"普通键"是上一排的字母键：底排那五个符号键和中/英都和它一样宽，
     * 只有空格和回车另算。1.5625 = 1.25 × 1.25 —— 先在"宽四分之一"上定下来，
     * 后来整体又加宽了四分之一。
     */
    @Test
    public void 底排空格比字母键宽出半个键还多() {
        KeyboardView view = newKeyboard();

        float letter = view.keyWidthForTest("z");
        assertTrue("字母键得先量得出来", letter > 0f);

        float ratio = view.keyWidthForTest("空格") / letter;
        assertEquals("空格该是字母键的 1.5625 倍", 1.5625f, ratio, 0.001f);
    }

    // -------------------------------------------- 高低不对称（拇指高低不同） ----

    /** 居中时和平直一模一样：一个像素都不许动。 */
    @Test
    public void 高低不对称居中时完全平直() {
        KeyboardView view = newKeyboard();
        relayout(view);
        int plainHeight = view.getMeasuredHeight();
        RectF qPlain = view.boundsForTest("q");
        RectF aPlain = view.boundsForTest("a");
        RectF zPlain = view.boundsForTest("z");
        RectF spacePlain = view.boundsForTest("空格");

        view.setTilt(0f);
        relayout(view);
        assertEquals("居中时高度不该变", plainHeight, view.getMeasuredHeight(), 0.5f);
        assertEquals("q 位置不该变", qPlain.top, view.boundsForTest("q").top, 0.01f);
        assertEquals("a 位置不该变", aPlain.top, view.boundsForTest("a").top, 0.01f);
        assertEquals("z 位置不该变", zPlain.top, view.boundsForTest("z").top, 0.01f);
        assertEquals("空格不该变", spacePlain.top, view.boundsForTest("空格").top, 0.01f);
    }

    /**
     * 底排（空格、回车）钉死不动 —— 这是这个功能最硬的一条。
     *
     * <p>用户的原话：最低下那排完全不变。加到中间那几排的键高、拉开它们之间
     * 的缝，**不能把底排跟着推下去**。
     */
    @Test
    public void 高低不对称时底排一动不动() {
        KeyboardView view = newKeyboard();
        relayout(view);
        RectF spacePlain = view.boundsForTest("空格");
        RectF enterPlain = view.boundsForTest("↵");
        // 平直时底排下沿离键盘底边多远 —— 拉开之后必须还是这么远
        float spaceGapPlain = view.getMeasuredHeight() - spacePlain.bottom;
        float enterGapPlain = view.getMeasuredHeight() - enterPlain.bottom;

        for (float shift : new float[]{-1f, -0.5f, 0.5f, 1f}) {
            view.setTilt(shift);
            relayout(view);
            int height = view.getMeasuredHeight();
            RectF space = view.boundsForTest("空格");
            RectF enter = view.boundsForTest("↵");
            // 底排贴着键盘底边坐着（键盘变高，它就跟着往下走），形状一点不变
            assertEquals("空格下沿该一直贴着键盘底（shift=" + shift + "）",
                    spaceGapPlain, height - space.bottom, 0.5f);
            assertEquals("回车下沿该一直贴着键盘底（shift=" + shift + "）",
                    enterGapPlain, height - enter.bottom, 0.5f);
            assertEquals("空格高度不该变（shift=" + shift + "）",
                    spacePlain.height(), space.height(), 0.5f);
            assertEquals("回车高度不该变（shift=" + shift + "）",
                    enterPlain.height(), enter.height(), 0.5f);
        }
    }

    /** 只有 z、a 两排的键加高；q 排和空格排不加高。 */
    @Test
    public void 高低不对称只加高za两排() {
        KeyboardView view = newKeyboard();
        relayout(view);
        RectF qPlain = view.boundsForTest("q");
        RectF aPlain = view.boundsForTest("a");
        RectF zPlain = view.boundsForTest("z");
        RectF spacePlain = view.boundsForTest("空格");

        view.setTilt(-1f);
        relayout(view);
        assertTrue("z 排该加高", view.boundsForTest("z").height() > zPlain.height() + 1f);
        assertTrue("a 排该加高", view.boundsForTest("a").height() > aPlain.height() + 1f);
        assertEquals("q 排不该加高", qPlain.height(),
                view.boundsForTest("q").height(), 0.01f);
        assertEquals("空格排不该加高", spacePlain.height(),
                view.boundsForTest("空格").height(), 0.01f);
    }

    /** 往左滑左边高、往右滑右边高，而且抬得最高的那一列不出键盘。 */
    @Test
    public void 高低不对称往两边滑() {
        KeyboardView view = newKeyboard();
        relayout(view);
        RectF qPlain = view.boundsForTest("q");
        RectF pPlain = view.boundsForTest("p");
        float rowH = view.rowHeightForTest();

        // 键盘变高了，坐标整体跟着走；判据用"离键盘顶多远"
        view.setTilt(-1f);
        relayout(view);
        float hLeft = view.getMeasuredHeight();
        float qTopFromTop = view.boundsForTest("q").top;
        float pTopFromTop = view.boundsForTest("p").top;
        assertTrue("往左滑，左边的键更靠近键盘顶（该被抬高）",
                qTopFromTop < pTopFromTop - rowH * 0.2f);

        view.setTilt(1f);
        relayout(view);
        assertTrue("往右滑，右边的键更靠近键盘顶（该被抬高）",
                view.boundsForTest("p").top < view.boundsForTest("q").top - rowH * 0.2f);

        // 任何情况下都不能有键顶出键盘
        for (float shift : new float[]{-1f, -0.3f, 0.3f, 1f}) {
            view.setTilt(shift);
            relayout(view);
            int height = view.getMeasuredHeight();
            for (String label : new String[]{"q", "w", "a", "z", "空格", "↵"}) {
                RectF r = view.boundsForTest(label);
                assertTrue("「" + label + "」顶出去了：" + r, r.top >= -0.5f);
                assertTrue("「" + label + "」底出去了：" + r, r.bottom <= height + 0.5f);
            }
        }
    }

    /** 拉开之后键还能点（触摸走的就是这份几何）。 */
    @Test
    public void 高低不对称之后键还能点() {
        KeyboardView view = newKeyboard();
        view.setTilt(-1f);
        relayout(view);

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));
        tap(view, view.centerXForTest("q"), view.centerYForTest("q"));
        assertEquals("letter:q", events.get(0));
        tap(view, view.centerXForTest("p"), view.centerYForTest("p"));
        assertEquals("letter:p", events.get(1));
    }

    /** 设置面板里有那条滑块。 */
    @Test
    public void 设置面板里有高低不对称滑块() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("设置");
        layoutRoot(service);

        View bar = service.findInKeyboardAreaForTest("tiltShift");
        assertNotNull("设置面板里该有高低不对称的滑块", bar);
        assertTrue("滑块该是个 SeekBar", bar instanceof android.widget.SeekBar);
    }

    private static KeyboardView newKeyboard() {
        KeyboardView view = new KeyboardView(app());
        relayout(view);
        return view;
    }

    /** 换页之后布局还没重算，测坐标之前得再量一次。 */
    private static void relayout(KeyboardView view) {
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, 1080, view.getMeasuredHeight());
    }

    @Test
    public void 网格页往下拖能滚动() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        // tab 有九个、一屏只摆得下四个，靠后的那些本来在屏幕下面
        float tabX = view.centerXForTest("数字");
        float beforeY = view.centerYForTest("特殊");

        dragVertical(view, tabX, 400, 100);

        assertTrue("往下拖，下面那些 tab 该冒上来（" + beforeY + " → "
                + view.centerYForTest("特殊") + "）",
                view.centerYForTest("特殊") < beforeY);
    }

    @Test
    public void 拖动滚动时不会顺手输入一个符号() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));

        dragVertical(view, view.centerXForTest("1"), 400, 100);

        assertTrue("拖动的过程是在滚动，不该把手指经过的键都当成输入：" + events,
                events.isEmpty());
    }

    private static void dragVertical(View view, float x, float fromY, float toY) {
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, fromY, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(
                t, t + 30, MotionEvent.ACTION_MOVE, x, (fromY + toY) / 2f, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_MOVE, x, toY, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 90, MotionEvent.ACTION_UP, x, toY, 0));
    }

    private static void swipeUp(View view, float x, float y) {
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        // 往上推大半个键高 —— 这会儿手指其实已经跑出按键的上下范围了
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, x, y - 120, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y - 120, 0));
    }

    /** 往上推指定距离。用来测滑动阈值本身，别处一律用 {@link #swipeUp}。 */
    private static void swipeUpBy(View view, float x, float y, float distance) {
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, x, y - distance, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y - distance, 0));
    }

    /** 往下拉，出这个键的第二层字符（下滑）。 */
    private static void swipeDown(View view, float x, float y) {
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, x, y + 120, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y + 120, 0));
    }

    private PinyinInputMethod startService() {
        PinyinInputMethod service = Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        assertNull("引擎加载失败：" + service.loadErrorForTest(), service.loadErrorForTest());
        return service;
    }

    private static void typeAndPick(PinyinInputMethod service, String pinyin, String word) {
        clearComposing(service);
        for (char c : pinyin.toCharArray()) {
            service.onLetter(c);
        }
        selectFromCandidates(service, word);
    }

    /**
     * 从当前候选里挑一个词选掉。**不清拼音** —— 选完之后剩下那段还留在输入框里，
     * 这正是"一次输入分几次选"要走的路（自造词按一次输入聚合，见
     * {@code ImeEngine.rememberComposition}）。
     */
    private static void selectFromCandidates(PinyinInputMethod service, String word) {
        List<String> candidates = service.currentCandidatesForTest();
        int index = candidates.indexOf(word);
        assertTrue("候选里应该有「" + word + "」，实际：" + candidates, index >= 0);
        service.selectCandidateForTest(index);
    }

    // ------------------------------------------------------ 候选词长按移除 ----

    /**
     * 同一个应用把输入会话重启一遍，不该把攒到一半的自造词清掉。
     *
     * 用户报的是："自建词功能有重大问题，我总是无法创建用户词，即使输入了很多次，
     * 而且奇怪的是在某些应用可以某些应用就是无法创建。"
     *
     * 根因：有些应用（WebView 内核的输入框、自绘编辑器）在上屏之后会把输入会话
     * 重启一次，`onStartInput` 于是被反复调用。它开头把 composing 清空，紧接着
     * `refreshComposing` 就把"拼音空了"当成"用户放弃输入"通知引擎，引擎于是把攒到
     * 一半的作废。累计次数永远停在 1，达不到 `UserDictionary.MIN_COUNT` ——
     * 那些应用里怎么打都建不出词，别的应用却正常。这正是"某些应用可以"的形状。
     */
    @Test
    public void 同一应用重启输入会话不会清掉攒到一半的自造词() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));
        ImeEngine engine = service.engineForTest();
        EditorInfo info = new EditorInfo();
        info.packageName = "com.example.webview";

        for (int round = 0; round < com.dsh.pinyin.engine.UserDictionary.MIN_COUNT; round++) {
            service.onStartInput(info, false);
            // 一次输入：先把 baodan 打全，选「报」时只吃掉 bao，还剩 dan
            for (char c : "baodan".toCharArray()) {
                service.onLetter(c);
            }
            selectFromCandidates(service, "报");
            assertEquals("选完「报」之后还剩 dan", "dan", service.composingForTest());
            assertEquals("选完「报」之后该攒着一个字", 1, engine.compositionCountForTest());
            // 上屏之后，应用把输入会话重启了一遍（composing 因此被清空）
            service.onStartInput(info, false);
            assertEquals("重启会话之后，攒着的那个字该还在", 1,
                    engine.compositionCountForTest());
            for (char c : "dan".toCharArray()) {
                service.onLetter(c);
            }
            assertEquals("重启之后重新打 dan", "dan", service.composingForTest());
            assertEquals("攒着的那个字该还在，等着和「单」拼起来", 1,
                    engine.compositionCountForTest());
            selectFromCandidates(service, "单");
            assertEquals("选完「单」之后这次输入该收尾，累积清空", 0,
                    engine.compositionCountForTest());
            // 注意别拿 userDictionary().entries() 当"有没有记上"：它只列已经到门槛
            // 的条目，第 1、2 轮本来就看不见。这三轮要靠最后的 isUserWord 判断。
        }

        assertTrue("同一个应用里反复重启会话，也该攒出「报单」。实际词条："
                        + engine.userDictionary().entries(),
                engine.isUserWord("报单"));
    }

    /**
     * 换了应用，攒到一半的自造词要作废。
     *
     * 这是上面那条的另一面：如果一律不清，用户在 A 应用里选了「报」、切到 B 应用
     * 再选「单」，就会凭空多出一条谁都没打过的「报单」。
     */
    @Test
    public void 换应用时攒到一半的自造词作废() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));
        ImeEngine engine = service.engineForTest();

        EditorInfo first = new EditorInfo();
        first.packageName = "com.example.one";
        EditorInfo second = new EditorInfo();
        second.packageName = "com.example.two";

        service.onStartInput(first, false);
        for (char c : "baodan".toCharArray()) {
            service.onLetter(c);
        }
        selectFromCandidates(service, "报");

        // 切到另一个应用：上一个应用里攒的「报」必须作废
        service.onStartInput(second, false);
        for (char c : "dan".toCharArray()) {
            service.onLetter(c);
        }
        selectFromCandidates(service, "单");

        assertFalse("跨应用的两个半截不该拼成「报单」：" + engine.userDictionary().entries(),
                engine.userDictionary().containsWord("报单"));
    }

    /**
     * 长按一个**自造词**：菜单是「移除自造词」，点了之后它就不再出现。
     *
     * 走真实流程造词（打字 → 选中），因为词条的拼音是从候选里取的
     * （见 `自建词条记的是用户实际敲的拼音`）。
     */
    @Test
    public void 长按候选能移除自造词() throws Exception {
        PinyinInputMethod service = startService();
        ImeEngine engine = service.engineForTest();

        // 造词直接用引擎调，不走 service 打字：这个测试要验的是长按菜单，
        // 前提就造得干脆一点。关键是"一次输入、分两次选"：选「班」时还剩 bao，
        // 再选「报」把它吃掉（见 ImeEngine.commit 的第三个参数）。
        // 打满门槛才生效，见 com.dsh.pinyin.engine.UserDictionary.MIN_COUNT。
        //
        // 为什么用「班报」而不是「报单」：报单已经是随包发的领域词（见
        // assets/domain-words.txt），移除自造词之后它仍然会从内置词条里出现，
        // 那是正确行为，用它验不出"移除生效"。班报两个词表里都没有，才是纯自造词。
        for (int round = 0; round < com.dsh.pinyin.engine.UserDictionary.MIN_COUNT; round++) {
            engine.candidates("ban", 60);
            engine.commit("ban", "班", "bao");
            engine.candidates("bao", 60);
            engine.commit("bao", "报", "");
        }
        assertTrue("前提：该造出「班报」这条自造词，实际词条：" + engine.userDictionary().entries()
                        + "，用户词条数 " + engine.userDictionary().size(),
                engine.isUserWord("班报"));

        clearComposing(service);
        for (char c : "banbao".toCharArray()) {
            service.onLetter(c);
        }
        assertTrue("前提：造完之后候选里该有它：" + service.currentCandidatesForTest(),
                service.currentCandidatesForTest().contains("班报"));

        service.longPressCandidateForTest("班报");
        assertEquals("自造词的菜单该是「移除自造词」",
                java.util.Collections.singletonList("移除自造词"),
                service.candidateMenuLabelsForTest());

        service.clickCandidateMenuForTest("移除自造词");
        assertFalse("移除之后引擎里不该还有这条自造词", engine.isUserWord("班报"));
        // 不能再断言"候选里彻底没有"：班报的两个字都常见，字格解码在
        // "没有精确答案"时会把它解出来（那是允许的通路，不是自造词）。
        // 能守住的是它**不再是自造词** —— 再长按就不该出现「移除自造词」。
        service.longPressCandidateForTest("班报");
        assertFalse("移除之后长按它不该再给出「移除自造词」，实际："
                        + service.candidateMenuLabelsForTest(),
                service.candidateMenuLabelsForTest().contains("移除自造词"));
    }

    /**
     * 长按一个**词库词**：菜单是「还原默认词频」，点了之后**词还在** ——
     * 还原的是学习账本里的加成，不是删词。
     */
    @Test
    public void 长按候选能还原词库词的默认词频() throws Exception {
        PinyinInputMethod service = startService();
        ImeEngine engine = service.engineForTest();
        assertTrue("前提：「水果」在内置词库里", engine.isDictionaryWord("水果"));
        assertFalse("前提：它不是自造词", engine.isUserWord("水果"));

        clearComposing(service);
        for (char c : "shuiguo".toCharArray()) {
            service.onLetter(c);
        }
        service.longPressCandidateForTest("水果");
        assertEquals("词库词的菜单该是「还原默认词频」",
                java.util.Collections.singletonList("还原默认词频"),
                service.candidateMenuLabelsForTest());

        service.clickCandidateMenuForTest("还原默认词频");
        assertTrue("词库里的词条一个字节都不能动", engine.isDictionaryWord("水果"));
        assertTrue("它还得在候选里：" + service.currentCandidatesForTest(),
                service.currentCandidatesForTest().contains("水果"));
    }

    /**
     * 既不是自造词、也不在词库里的候选（按词接龙拼的、整句解码出来的）**不给菜单**。
     *
     * 那些不是"被记住的词"，本来就没有东西可移除；给个菜单反而让人以为删掉了什么。
     */
    @Test
    public void 拼出来的候选不给长按菜单() throws Exception {
        PinyinInputMethod service = startService();
        clearComposing(service);
        for (char c : "mingtianwoyaoqugongsi".toCharArray()) {
            service.onLetter(c);
        }
        String decoded = "明天我要去公司";
        assertTrue("前提：整句解出来的候选在候选栏上：" + service.currentCandidatesForTest(),
                service.currentCandidatesForTest().contains(decoded));
        assertFalse("前提：它不在词库里", service.engineForTest().isDictionaryWord(decoded));

        service.longPressCandidateForTest(decoded);
        assertTrue("拼出来的候选不该弹菜单", service.candidateMenuLabelsForTest().isEmpty());
    }

    /** 把攒着的拼音清掉，回到可以重新输入的状态。 */
    private static void clearComposing(PinyinInputMethod service) {
        int guard = 0;
        while (!service.composingForTest().isEmpty() && guard++ < 64) {
            service.onBackspace();
        }
    }

    /**
     * 把键盘区按 360dp 宽的标准手机量一遍、摆一遍。
     *
     * 量尺寸和量坐标之前都得先走这一步 —— 没量过的 View 宽高位置全是 0。
     * Robolectric 默认是 mdpi，直接拿 1080px 当屏宽等于铺了块 1080dp 的虚拟屏，
     * 键宽会量出三倍多（踩过），得按 360 * density 来。
     */
    private static void layoutKeyboardArea(PinyinInputMethod service) {
        View area = service.keyboardAreaForTest();
        float density = area.getResources().getDisplayMetrics().density;
        int width = Math.round(360 * density);
        area.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        area.layout(0, 0, width, area.getMeasuredHeight());
    }

    /**
     * 整个窗口按 360dp 宽量一遍、摆一遍。
     *
     * 顶栏的高度只在根容器里才量得出来：它是由自己那份固定高度的 LayoutParams
     * 定的，单独量它反而会因为子 View 全是 MATCH_PARENT 而量不出这个数。
     */
    private static void layoutRoot(PinyinInputMethod service) {
        View root = service.rootViewForTest();
        float density = root.getResources().getDisplayMetrics().density;
        int width = Math.round(360 * density);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        root.layout(0, 0, width, root.getMeasuredHeight());
    }

    /** 键盘区的垂直中线（dp）。面板上下留白一样，所以中线就是键区的中线。 */
    private static int pageCenterY(PinyinInputMethod service) {
        View area = service.keyboardAreaForTest();
        float density = area.getResources().getDisplayMetrics().density;
        return Math.round(area.getMeasuredHeight() / density / 2f);
    }

    /** 量出来的矩形 {left, top, right, bottom} 的中心；同一个父容器下的才能互相比。 */
    private static int centerX(int[] rect) {
        assertNotNull("该能量到这个键的坐标", rect);
        return (rect[0] + rect[2]) / 2;
    }

    private static int centerY(int[] rect) {
        assertNotNull("该能量到这个键的坐标", rect);
        return (rect[1] + rect[3]) / 2;
    }

    /** 某个 View 在它父容器里的垂直中心。 */
    private static int centerY(View view) {
        return view.getTop() + view.getHeight() / 2;
    }

    /**
     * 在顶栏里按文字找一个直接子 View（面板标题就摆在那儿）。 */
    private static View findTextInBar(View topBar, String text) {
        ViewGroup group = (ViewGroup) topBar;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof TextView && text.contentEquals(((TextView) child).getText())) {
                return child;
            }
        }
        return null;
    }

    // ------------------------------------------------ 方向键长按连发 ----

    /** 按 contentDescription 找工具排里的某一个按钮。 */
    private static View toolWithDescription(View toolBar, String label) {
        ViewGroup group = (ViewGroup) toolBar;
        for (int i = 0; i < group.getChildCount(); i++) {
            CharSequence name = group.getChildAt(i).getContentDescription();
            if (name != null && label.contentEquals(name)) {
                return group.getChildAt(i);
            }
        }
        return null;
    }

    /**
     * 在工具排上"点一下"某个按钮。
     *
     * **不能用 performClick**：候选栏上的左右箭头现在挂的是 OnTouchListener（按住连发），
     * performClick 直接调 OnClickListener，绕过了触摸这一层 —— 那条路本来就没有监听器，
     * 点了什么都不会发生。只有真的走 DOWN/UP 才和用户手上的路径一致。
     */
    private static void pressTool(PinyinInputMethod service, String label) {
        View view = toolWithDescription(service.toolBarForTest(), label);
        assertNotNull("该有工具按钮：" + label, view);
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 10, 10, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, 10, 10, 0));
    }

    /** 按文字在整棵子树里找一个 View（面板里的方向键只有文字）。 */
    private static View findByText(View root, String text) {
        if (root instanceof TextView) {
            CharSequence current = ((TextView) root).getText();
            if (current != null && text.contentEquals(current)) {
                return root;
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findByText(group.getChildAt(i), text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * 候选条上的左右箭头按住不放要连续移动光标。
     *
     * 一次只走一格的话，挪十几步就得点十几下 —— 用户提的就是这条。
     */
    @Test
    public void 候选条的箭头按住会连续移动光标() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> downs = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    downs.add(event.getKeyCode());
                }
                return true;
            }
        });

        View right = toolWithDescription(service.toolBarForTest(), "→");
        assertNotNull("该有右箭头", right);

        long t = SystemClock.uptimeMillis();
        right.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 10, 10, 0));
        assertEquals("按下那一下就立刻走一格，和单击一样：实际 " + downs, 1, downs.size());
        assertEquals("该是右方向键", KeyEvent.KEYCODE_DPAD_RIGHT, (int) downs.get(0));

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        int held = downs.size();
        assertTrue("按住该一直往右走，实际只走了 " + held + " 次", held >= 5);
        for (int key : downs) {
            assertEquals("连发出来的都该是右方向键", KeyEvent.KEYCODE_DPAD_RIGHT, key);
        }

        right.dispatchTouchEvent(MotionEvent.obtain(t, t + 1000, MotionEvent.ACTION_UP, 10, 10, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("抬手之后必须停，否则光标会一直往右跑", held, downs.size());
    }

    @Test
    public void 方向键短按只走一格() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> downs = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    downs.add(event.getKeyCode());
                }
                return true;
            }
        });

        View left = toolWithDescription(service.toolBarForTest(), "←");
        assertNotNull("该有左箭头", left);
        long t = SystemClock.uptimeMillis();
        left.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 10, 10, 0));
        left.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, 10, 10, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));

        assertEquals("点一下只走一格，实际：" + downs, 1, downs.size());
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, (int) downs.get(0));
    }

    @Test
    public void 光标面板的方向键按住也会连发() throws Exception {
        PinyinInputMethod service = startService();
        service.openCursorPanelForTest();
        final List<Integer> downs = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    downs.add(event.getKeyCode());
                }
                return true;
            }
        });

        View up = findByText(service.keyboardAreaForTest(), "↑");
        assertNotNull("光标面板该有上方向键", up);
        long t = SystemClock.uptimeMillis();
        up.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 10, 10, 0));
        assertEquals("按下立刻走一格", 1, downs.size());

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        int held = downs.size();
        assertTrue("按住上键该一直往上走，实际 " + held + " 次", held >= 5);
        for (int key : downs) {
            assertEquals(KeyEvent.KEYCODE_DPAD_UP, key);
        }

        up.dispatchTouchEvent(MotionEvent.obtain(t, t + 1000, MotionEvent.ACTION_UP, 10, 10, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("抬手之后必须停", held, downs.size());
    }

    /**
     * 面板换掉的时候正在连发的那一下必须停。
     *
     * 键都被重画掉了还继续跑，就是对着一个已经不在屏幕上的目标挪光标。
     */
    @Test
    public void 换面板之后连发会停() throws Exception {
        PinyinInputMethod service = startService();
        service.openCursorPanelForTest();
        final List<Integer> downs = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    downs.add(event.getKeyCode());
                }
                return true;
            }
        });

        View right = findByText(service.keyboardAreaForTest(), "→");
        assertNotNull("光标面板该有右方向键", right);
        long t = SystemClock.uptimeMillis();
        right.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 10, 10, 0));
        int before = downs.size();

        service.openCursorPanelForTest();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("面板重建之后不该还对着旧键连发", before, downs.size());
    }

    // ---------------------------------------------------- 候选栏工具按钮 ----

    @Test
    public void 没在打字时候选栏摆出工具按钮() throws Exception {
        PinyinInputMethod service = startService();

        assertTrue("没在拼拼音时不该有候选", service.visibleCandidatesForTest().isEmpty());
        assertEquals("工具按钮该是这几个，实际：" + service.visibleToolsForTest(),
                java.util.Arrays.asList("设置", "Tab", "←", "↑", "→", "光标", "收起键盘"),
                service.visibleToolsForTest());
    }

    /**
     * 有候选时，工具排必须按内容收窄，不能继续分走半个顶栏。
     *
     * 踩过的坑：候选区和工具排是 `topBar` 里两个 weight=1 的兄弟。收窄按钮本身
     * （固定 58dp）并不够 —— 容器还是按权重分走一半，用户看到的就是"一个收起
     * 键盘的图标占了候选栏一半宽度，左边一大片空地"。
     */
    @Test
    public void 有候选时工具排按内容收窄_不占掉半个候选栏() throws Exception {
        PinyinInputMethod service = startService();

        LinearLayout.LayoutParams idle = (LinearLayout.LayoutParams)
                service.toolBarForTest().getLayoutParams();
        assertEquals("空闲时工具排该平铺整条", 1f, idle.weight, 0.001f);
        assertEquals("空闲时宽度该交给权重算", 0, idle.width);

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        assertFalse("该有候选了", service.visibleCandidatesForTest().isEmpty());

        LinearLayout.LayoutParams typed = (LinearLayout.LayoutParams)
                service.toolBarForTest().getLayoutParams();
        assertEquals("有候选时工具排不许再分走权重", 0f, typed.weight, 0.001f);
        assertEquals("有候选时宽度该按内容算",
                ViewGroup.LayoutParams.WRAP_CONTENT, typed.width);

        // 进面板之后候选区收起来了，工具排要把整条占回去、按钮靠右
        service.openCursorPanelForTest();
        LinearLayout.LayoutParams panel = (LinearLayout.LayoutParams)
                service.toolBarForTest().getLayoutParams();
        assertEquals("面板态工具排该恢复平铺", 1f, panel.weight, 0.001f);
    }

    /** 真量一遍：有候选时候选区的宽度必须远大于那个收起键盘按钮。 */
    @Test
    public void 有候选时候选区拿到的宽度远大于收起键盘按钮() throws Exception {
        PinyinInputMethod service = startService();
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        assertFalse("该有候选了", service.visibleCandidatesForTest().isEmpty());

        View topBar = service.topBarForTest();
        int width = 1080;
        topBar.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(service.barHeightForTest(),
                        View.MeasureSpec.EXACTLY));
        topBar.layout(0, 0, width, topBar.getMeasuredHeight());

        View candidateScroll = service.candidateScrollForTest();
        View toolBar = service.toolBarForTest();
        int candidates = candidateScroll.getWidth();
        int tools = toolBar.getWidth();
        assertTrue("候选区该有实宽，实际 " + candidates, candidates > 0);
        assertTrue("工具排只剩一个图标，宽度该小得多，实际 " + tools, tools > 0);
        assertTrue("候选区该比工具排宽一倍以上，实际 候选区=" + candidates + " 工具排=" + tools,
                candidates > tools * 2);
    }

    /**
     * 图标不能被撑满整个按钮。
     *
     * 这条是踩过坑的：自绘的 Drawable 忘了重写 getIntrinsicWidth/Height，
     * ImageView 一看没有固有尺寸，就会在 configureBounds 里把 drawable 的 bounds
     * 直接设成整个 View —— 传进去的图标大小等于白传，几轮"把图标改小"都没反应，
     * 用户看到的永远是"图标占满按钮"。
     */
    @Test
    public void 工具按钮的图标不会撑满整个按钮() throws Exception {
        PinyinInputMethod service = startService();
        View toolBar = service.toolBarForTest();
        assertNotNull(toolBar);

        // 给这一排一个真实的尺寸，ImageView 才有机会去算 drawable 的 bounds
        toolBar.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(108, View.MeasureSpec.EXACTLY));
        toolBar.layout(0, 0, 1080, 108);

        ImageView gear = (ImageView) ((ViewGroup) toolBar).getChildAt(0);
        Drawable icon = gear.getDrawable();
        assertNotNull(icon);

        int size = icon.getIntrinsicWidth();
        assertTrue("图标得报出自己的固有尺寸，否则 ImageView 会把它撑满整个按钮，实际 "
                        + size + "x" + icon.getIntrinsicHeight(),
                size > 0);
        assertEquals("图标该是方的", size, icon.getIntrinsicHeight());
        assertEquals("drawable 的 bounds 该是图标自己的尺寸，不是按钮的尺寸",
                size, icon.getBounds().width());
        assertTrue("图标还得比按钮矮一截，不能顶满：" + size + " vs 108", size < 108);
    }

    @Test
    public void 工具按钮是一排等分的图标按钮() throws Exception {
        PinyinInputMethod service = startService();
        View toolBar = service.toolBarForTest();
        assertNotNull("该有工具按钮那一排", toolBar);
        assertEquals(View.VISIBLE, toolBar.getVisibility());

        ViewGroup group = (ViewGroup) toolBar;
        assertEquals("七个按钮", 7, group.getChildCount());
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            LinearLayout.LayoutParams params =
                    (LinearLayout.LayoutParams) child.getLayoutParams();
            assertEquals("第 " + i + " 个按钮该等分宽度", 1f, params.weight, 0.001f);
            assertEquals("宽度该交给权重算", 0, params.width);
            assertNull("不该再套一层方框，图标直接铺在候选栏上",
                    child.getBackground());
            assertNotNull("每个按钮都该有个名字（无障碍也要用）",
                    child.getContentDescription());
        }

        // 设置、光标、收起键盘这三个换成图标；Tab 和左右箭头本来就是符号。
        //
        // 顺序上"发一下键"的和"开面板"的分开摆：Tab、←、→ 挨在一起，光标挪到这一排
        // 最后（收起键盘前面）。两类混着排，最容易点错的就是"想挪光标却开了面板"。
        assertTrue("设置该是图标", group.getChildAt(0) instanceof ImageView);
        assertTrue("Tab 该是符号按钮，摆在箭头前面", group.getChildAt(1) instanceof TextView);
        assertTrue("← 该是符号按钮", group.getChildAt(2) instanceof TextView);
        assertTrue("↑ 该是符号按钮，夹在左右中间", group.getChildAt(3) instanceof TextView);
        assertTrue("→ 该是符号按钮", group.getChildAt(4) instanceof TextView);
        assertTrue("光标该是图标，排在箭头后面", group.getChildAt(5) instanceof ImageView);
        assertTrue("收起键盘该是图标", group.getChildAt(6) instanceof ImageView);
    }

    @Test
    public void 没有联想词时工具按钮铺满整行() throws Exception {
        PinyinInputMethod service = startService();
        service.setSuggestEnabledForTest(false);

        assertTrue("关掉联想就没有联想词", service.visibleSuggestionsForTest().isEmpty());
        assertEquals("联想区该收起来，把整行让给工具按钮",
                View.GONE, service.candidateScrollForTest().getVisibility());
        assertEquals(View.VISIBLE, service.toolBarForTest().getVisibility());
    }

    /**
     * 联想词正在用的时候，也要留一个「收起键盘」。
     *
     * 这条原来断言的是"整排藏起来"（1.0.87 之前的旧口径：有候选就整排让位）。
     * 用户后来说"候选栏在有候选的情况下也要显示收起键盘"，拼音候选那条改了、
     * 联想词这条漏了 —— 表现是"输完一个词，下一排联想词里没有收起按钮"。
     */
    @Test
    public void 有联想词时也留一个收起键盘() throws Exception {
        PinyinInputMethod service = startService();
        service.setPreviousWordForTest("今天");
        assertFalse("先得有联想词", service.visibleSuggestionsForTest().isEmpty());

        assertEquals(View.VISIBLE, service.candidateScrollForTest().getVisibility());
        assertEquals("联想词正在用，工具排也得露出来",
                View.VISIBLE, service.toolBarForTest().getVisibility());
        assertEquals("只该剩一个收起键盘，实际：" + service.visibleToolsForTest(),
                java.util.Collections.singletonList("收起键盘"), service.visibleToolsForTest());

        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams)
                service.toolBarForTest().getLayoutParams();
        assertEquals("联想词正在用，工具排该按内容收窄、不抢宽度",
                0f, params.weight, 0.001f);
        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, params.width);
    }

    @Test
    public void 输入符号之后不再显示联想词() throws Exception {
        PinyinInputMethod service = startService();
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        service.setPreviousWordForTest("今天");
        assertFalse("先得有联想词", service.visibleSuggestionsForTest().isEmpty());

        service.onPunctuation("，");

        assertEquals("符号该上屏", java.util.Arrays.asList("，"), committed);
        assertTrue("符号落下之后不该还挂着联想词",
                service.visibleSuggestionsForTest().isEmpty());
        assertNull("上文也该忘掉，和按退格一个道理",
                PinyinInputMethod.activeEngine().previousWord());
        assertFalse("位置换回给工具按钮",
                service.visibleToolsForTest().isEmpty());
    }

    /**
     * 上滑出符号之后，候选栏也要清空 —— 这条原来漏了。
     *
     * 从字母键上滑打符号走的是 onSwipe，它只把字符写进输入框，没管候选栏，
     * 于是屏幕上还挂着上一个词的联想词：一排和当前输入毫无关系的候选摆在那儿，
     * 点下去就是错词。
     */
    @Test
    public void 上滑出符号之后也要清空候选() throws Exception {
        PinyinInputMethod service = startService();
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        service.setPreviousWordForTest("今天");
        assertFalse("先得有联想词", service.visibleSuggestionsForTest().isEmpty());
        assertEquals(View.VISIBLE, service.candidateScrollForTest().getVisibility());

        service.onSwipe("，");

        assertEquals("符号该上屏", java.util.Arrays.asList("，"), committed);
        assertTrue("上滑出符号之后不该还挂着联想词：" + service.visibleSuggestionsForTest(),
                service.visibleSuggestionsForTest().isEmpty());
        assertNull("上文也该忘掉，和按标点键一个道理",
                PinyinInputMethod.activeEngine().previousWord());
        assertEquals("候选那一栏该收起来",
                View.GONE, service.candidateScrollForTest().getVisibility());
        assertFalse("位置换回工具按钮", service.visibleToolsForTest().isEmpty());
    }

    @Test
    public void 有联想词时按退格只收联想不动内容() throws Exception {
        PinyinInputMethod service = startService();
        final List<String> deleted = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                deleted.add(beforeLength + "/" + afterLength);
                return true;
            }
        });

        service.setPreviousWordForTest("今天");
        assertFalse("先得有联想词", service.visibleSuggestionsForTest().isEmpty());
        assertEquals("联想词正在用的时候也得留一个收起键盘",
                View.VISIBLE, service.toolBarForTest().getVisibility());
        assertEquals(java.util.Collections.singletonList("收起键盘"),
                service.visibleToolsForTest());

        service.onBackspace();

        assertTrue("想赶走一个猜测，不该顺手删掉已经打出来的字：" + deleted, deleted.isEmpty());
        assertTrue("联想词该收起来", service.visibleSuggestionsForTest().isEmpty());
        assertNull("上文也该忘掉，否则会对着一个已经删掉的词继续猜",
                PinyinInputMethod.activeEngine().previousWord());
        assertEquals("位置换回给工具按钮",
                View.VISIBLE, service.toolBarForTest().getVisibility());
        assertEquals(View.GONE, service.candidateScrollForTest().getVisibility());
        // 收联想之后工具排要整排铺回来，不只是"露出来"——宽度也得从收窄状态恢复，
        // 否则六个按钮会挤在 64dp 里
        LinearLayout.LayoutParams restored = (LinearLayout.LayoutParams)
                service.toolBarForTest().getLayoutParams();
        assertEquals("该恢复平铺", 1f, restored.weight, 0.001f);
        assertEquals("七个工具按钮", 7,
                ((ViewGroup) service.toolBarForTest()).getChildCount());
    }

    @Test
    public void 联想收起来之后再按退格才真的删字() throws Exception {
        PinyinInputMethod service = startService();
        final List<String> deleted = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                deleted.add(beforeLength + "/" + afterLength);
                return true;
            }
        });

        service.setPreviousWordForTest("今天");
        service.onBackspace();
        assertTrue("第一下只是收联想", deleted.isEmpty());

        service.onBackspace();
        assertEquals("第二下没有联想了，该真的删一个", 1, deleted.size());
        assertEquals("1/0", deleted.get(0));
    }

    /**
     * 选中一段文字之后按退格，删的必须是选中的那段。
     *
     * 这里用真的 EditText 和真的 BaseInputConnection：这个 bug 就出在
     * {@code deleteSurroundingText(1, 0)} 只认光标、看不见选区上，拿记账用的假
     * Connection 是验不出来的 —— 它只会告诉你"删了一个"，却看不出删错了地方。
     */
    @Test
    public void 选中文字后按退格删的是选中的内容() throws Exception {
        PinyinInputMethod service = startService();
        EditText editor = new EditText(app());
        editor.setText("今天天气很好");
        // 选中「天气」（下标 2 到 4），光标停在选区末尾
        editor.setSelection(2, 4);

        // 用 EditText 自己产出的那条输入连接 —— 真机上输入法拿到的就是这一类。
        // 手搓 new BaseInputConnection(view, true) 是接不上控件里的那篇文章的。
        InputConnection ic = editor.onCreateInputConnection(new EditorInfo());
        assertNotNull("EditText 该给得出输入连接", ic);
        assertEquals("这条连接得先看得见选区", "天气", String.valueOf(ic.getSelectedText(0)));
        attachInputConnection(service, ic);

        service.onBackspace();

        assertEquals("该删掉选中的那两个字，而不是光标前面那个字",
                "今天很好", editor.getText().toString());
        assertTrue("删完不该还留着选区",
                editor.getSelectionStart() == editor.getSelectionEnd());
    }

    @Test
    public void 没有选区时退格还是只删一个字() throws Exception {
        PinyinInputMethod service = startService();
        EditText editor = new EditText(app());
        editor.setText("今天天气很好");
        // 没有选区，光标停在中间
        editor.setSelection(4);

        InputConnection ic = editor.onCreateInputConnection(new EditorInfo());
        assertNotNull(ic);
        assertNull("光标停着的时候就不该有选区", ic.getSelectedText(0));
        attachInputConnection(service, ic);

        service.onBackspace();

        assertEquals("没选区时和以前一样，删光标前面那一个",
                "今天天很好", editor.getText().toString());
    }

    /**
     * 一次退格要把整个表情删掉。
     *
     * <p>这条是用户报的：「回退无法一次性删除表情」。根因是
     * {@code deleteSurroundingText(1, 0)} 按 **char** 计数，而 😀 在 Java 里是两个
     * char（代理对），删一个只删掉一半，屏幕上看到的是没反应或者一个方块。
     *
     * <p>用真 EditText 测：假 Connection 只会记下"删了一个 char"，
     * 看不出屏幕上还剩半个表情。
     */
    @Test
    public void 退格一次删掉一整个表情() throws Exception {
        PinyinInputMethod service = startService();
        EditText editor = new EditText(app());
        // 普通表情是代理对
        String text = "我\uD83D\uDE00";
        editor.setText(text);
        editor.setSelection(text.length());

        InputConnection ic = editor.onCreateInputConnection(new EditorInfo());
        assertNotNull(ic);
        attachInputConnection(service, ic);

        service.onBackspace();

        assertEquals("退格一次该把整个表情删掉，不能只删一半", "我",
                editor.getText().toString());
    }

    /**
     * 组合表情（一家三口）也要一次删干净。
     *
     * <p>👨‍👩‍👧 是三个 emoji 用两个零宽连接符串起来的，一共 8 个 char。只删末尾一个
     * char 的话，屏幕上会剩下"👨‍👩"这种残缺的笑脸。
     */
    @Test
    public void 退格一次删掉整个组合表情() throws Exception {
        PinyinInputMethod service = startService();
        EditText editor = new EditText(app());
        String family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";
        String text = "好" + family;
        editor.setText(text);
        editor.setSelection(text.length());

        InputConnection ic = editor.onCreateInputConnection(new EditorInfo());
        assertNotNull(ic);
        attachInputConnection(service, ic);

        service.onBackspace();

        assertEquals("组合表情要整串一起删掉", "好", editor.getText().toString());
    }

    /**
     * 光标面板里那个退格，也要一次删掉一整个表情。
     *
     * <p>这条是用户报的：「删除按钮不能删除表情」。主键盘的退格走
     * {@code onBackspace()}，那里已经按字形单元删了（见上两条）；面板里的退格
     * 原来直接 {@code sendKey(KEYCODE_DEL)}，绕过了那一段，于是只删掉代理对的一半，
     * 屏幕上看着像没删，或者留个方块。现在面板也走 {@code onBackspace()}。
     */
    @Test
    public void 光标面板的退格也一次删掉一整个表情() throws Exception {
        PinyinInputMethod service = startService();
        EditText editor = new EditText(app());
        String family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";
        String text = "好" + family;
        editor.setText(text);
        editor.setSelection(text.length());

        InputConnection ic = editor.onCreateInputConnection(new EditorInfo());
        assertNotNull(ic);
        attachInputConnection(service, ic);

        service.clickToolForTest("光标");
        service.clickInKeyboardAreaForTest("退格");

        assertEquals("面板里的退格该和键盘上那个一样，一次删掉整个表情", "好",
                editor.getText().toString());
    }

    /**
     * 光标面板的「Del」（删右边）同样一次删掉一个表情。
     *
     * <p>和退格是镜像的毛病：光标右边是 😀 时 {@code KEYCODE_FORWARD_DEL} 只删一个
     * char，留下一个孤立代理位。这条和上面那条一起守着"面板里的删除键不劈表情"。
     */
    @Test
    public void 光标面板的Del也一次删掉右边一整个表情() throws Exception {
        PinyinInputMethod service = startService();
        EditText editor = new EditText(app());
        String text = "\uD83D\uDE00我";
        editor.setText(text);
        // 光标停在表情前面，Del 删的是右边
        editor.setSelection(0);

        InputConnection ic = editor.onCreateInputConnection(new EditorInfo());
        assertNotNull(ic);
        attachInputConnection(service, ic);

        service.clickToolForTest("光标");
        service.clickInKeyboardAreaForTest("Del");

        assertEquals("Del 该把右边整个表情删掉", "我", editor.getText().toString());
    }

    /**
     * 光标面板的标题也在顶栏上，面板自己不再顶一行。
     *
     * 这一页原来是唯一没有标题的（键盘区全是一眼认得出来的方向键和编辑键，
     * 标题只是白占一行）。现在标题统一挪到顶栏左边那一格、和"返回键盘"同一排，
     * 于是三块面板都有名字，而且都不再各自占一行。
     */
    @Test
    public void 光标面板的标题长在顶栏上() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("光标");
        assertEquals("cursor", service.activePanelForTest());

        assertEquals("标题该是这一页的名字", "光标", service.panelTitleForTest());
        List<String> labels = service.keyboardAreaLabelsForTest();
        assertFalse("标题不该再在面板里占一行，实际：" + labels, labels.contains("光标"));
    }

    /**
     * 有候选的时候工具排**不再是整排消失**，只留一个「收起键盘」。
     *
     * 这一条 1.0.87 改了口径：原来是"有候选就整排让位"（理由是给候选让空间），
     * 用户要求"候选栏需要在有候选的情况下也显示收起键盘按钮"。
     */
    @Test
    public void 有候选时工具排只留收起键盘() throws Exception {
        PinyinInputMethod service = startService();
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        assertEquals("有候选时工具排只该剩「收起键盘」，实际：" + service.visibleToolsForTest(),
                java.util.Arrays.asList("收起键盘"), service.visibleToolsForTest());
    }

    @Test
    public void 点设置按钮键盘区换成设置面板() throws Exception {
        PinyinInputMethod service = startService();
        assertEquals("keyboard", service.activePanelForTest());

        service.clickToolForTest("设置");
        assertEquals("settings", service.activePanelForTest());

        List<String> labels = service.keyboardAreaLabelsForTest();
        for (String expected : new String[]{"键盘高度", "主题颜色", "亮色", "暗色", "功能设置"}) {
            assertTrue("设置面板里该有「" + expected + "」，实际：" + labels,
                    labels.contains(expected));
        }
    }

    @Test
    public void 面板打开时返回键换成候选栏上的图标() throws Exception {
        PinyinInputMethod service = startService();
        assertFalse("还没开面板，不该有返回键", service.backToKeyboardShownForTest());

        service.clickToolForTest("设置");
        assertEquals("settings", service.activePanelForTest());
        assertTrue("那一排该只剩「返回键盘」这一个图标", service.backToKeyboardShownForTest());
        assertEquals("而且只摆它一个",
                java.util.Arrays.asList("返回键盘"), service.visibleToolsForTest());
        assertFalse("面板标题里不该再摆一个文字版返回按钮",
                service.keyboardAreaLabelsForTest().contains("返回键盘"));

        service.clickToolForTest("返回键盘");
        assertEquals("keyboard", service.activePanelForTest());
        assertFalse("回到键盘之后它就收起来", service.backToKeyboardShownForTest());
    }

    @Test
    public void 点光标按钮键盘区换成光标面板() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("光标");
        assertEquals("cursor", service.activePanelForTest());

        List<String> labels = service.keyboardAreaLabelsForTest();
        // 左边一组编辑键；中间九宫格（上排 撤回/↑/全选，下排 空格/Tab/回车，
        // 这几个是图标键，标签挂在 contentDescription 上）；右边一组剪贴操作
        // （粘贴/复制/剪切/退格 ——「替换」搬到顶栏去了，「全选」和退格对调过）
        for (String expected : new String[]{"Home", "End", "Del", "选择",
                "撤回", "↑", "退格", "←", "↓", "→", "空格", "Tab", "回车",
                "粘贴", "复制", "剪切", "全选"}) {
            assertTrue("光标面板里该有「" + expected + "」，实际：" + labels,
                    labels.contains(expected));
        }
    }

    /**
     * 光标面板的键大小。
     *
     * 这一页最容易被摆坏：方向键那块要是垫了空白格、或者中列给窄了，
     * 方向键就会又小又扁地夹在两边宽键中间 —— 光看渲染图不一定看得出来，
     * 得把量出来的 dp 卡住。
     *
     * 方向键的高度口径跟着布局一起变了：以前是"↑ 一行、← ↓ → 一行"，两行各占
     * **两格**高（70dp 以上）；现在那块是 3×3，九个格子一样大，四个角上各摆了一个
     * 编辑键，方向键也就只占一格了。所以这里改成卡"一格够不够手指点"（48dp 是
     * Android 的最小可点尺寸），再加一条"四个角的格子和方向键一样大"。
     */
    @Test
    public void 光标面板的键大小合理() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("光标");
        layoutKeyboardArea(service);

        View area = service.keyboardAreaForTest();
        float density = area.getResources().getDisplayMetrics().density;
        int panelHeightDp = Math.round(area.getMeasuredHeight() / density);
        java.util.Map<String, int[]> sizes = service.keyboardAreaSizesForTest();

        // 方向键是这一页的主操作：够大，手指够得着
        for (String arrow : new String[]{"↑", "←", "↓", "→"}) {
            int[] size = sizes.get(arrow);
            assertNotNull("该有「" + arrow + "」，实际：" + sizes.keySet(), size);
            assertTrue("方向键「" + arrow + "」该有 50dp 宽，实际 " + size[0] + "dp",
                    size[0] >= 50);
            assertTrue("方向键「" + arrow + "」该有 52dp 高（一格，Android 最小可点尺寸是 48dp），"
                            + "实际 " + size[1] + "dp",
                    size[1] >= 52);
        }

        // ↑ 该和 ↓ 一样宽，不然上下两个箭头的边缘对不齐（踩过：↑ 分到 59dp、↓ 54dp）
        int upWidth = sizes.get("↑")[0];
        int downWidth = sizes.get("↓")[0];
        assertTrue("↑ 该和 ↓ 一样宽，实际 ↑ " + upWidth + "dp / ↓ " + downWidth + "dp",
                Math.abs(upWidth - downWidth) <= 1);

        // 四个角上的编辑键和方向键同处一个九宫格，格子就该一样大 ——
        // 它们的作用是"键盘被这一页顶掉之后还能空格 / 撤回 / 回车 / Tab"，
        // 摆小了就等于这几个键点不准。
        //
        // 容差 1dp：一排三格的宽度是 LinearLayout 按权重分整数像素算出来的，
        // 余数必然落在后面那一两格上（量出来 53 / 54 / 54）。1dp 是整数分配的余数，
        // 不是"某几个格子被摆窄了"—— 那一次踩的坑是 59 对 54，差在有没有算外边距。
        int arrowHeight = sizes.get("↑")[1];
        for (String corner : new String[]{"撤回", "全选", "空格", "回车"}) {
            int[] size = sizes.get(corner);
            assertNotNull("四个角该有「" + corner + "」，实际：" + sizes.keySet(), size);
            assertTrue("四角的「" + corner + "」该和方向键一样高，实际 " + size[1]
                            + "dp / 方向键 " + arrowHeight + "dp",
                    Math.abs(size[1] - arrowHeight) <= 1);
            assertTrue("四角的「" + corner + "」该和方向键一样宽，实际 " + size[0]
                            + "dp / 方向键 " + upWidth + "dp",
                    Math.abs(size[0] - upWidth) <= 1);
        }

        // 文字键：够高能点，也别宽得把中间挤没
        for (String label : new String[]{
                "Home", "End", "Del", "选择", "Tab",
                "粘贴", "复制", "剪切"}) {
            int[] size = sizes.get(label);
            assertNotNull("该有「" + label + "」，实际：" + sizes.keySet(), size);
            assertTrue("文字键「" + label + "」该有 34dp 高，实际 " + size[1] + "dp",
                    size[1] >= 34);
            assertTrue("文字键「" + label + "」别超过 90dp 宽，实际 " + size[0] + "dp",
                    size[0] <= 90);
        }

        // 整页高度这里只卡个大概：它跟键盘走（见 二级面板的高度和键盘一样）。这里保证
        // 它是"一块面板"，不是"顺带把屏幕撑满了"。
        assertTrue("光标面板该是块面板，实际 " + panelHeightDp + "dp",
                panelHeightDp >= 120 && panelHeightDp <= 260);
    }

    /**
     * 光标面板正中间那一行是 ← →。
     *
     * 这一条量的是**位置**不是尺寸：九个格子的宽高都对，整块照样可能贴上边或者沉在下边。
     * 判据取整页的垂直中线 —— 面板上下留白一样，中线就是键区的中线。
     */
    @Test
    public void 光标面板的左右键落在正中间那一行() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("光标");
        layoutKeyboardArea(service);

        int pageCenterY = pageCenterY(service);
        java.util.Map<String, int[]> bounds = service.keyboardAreaBoundsForTest();

        for (String arrow : new String[]{"←", "↓", "→"}) {
            int[] rect = bounds.get(arrow);
            assertNotNull("该有「" + arrow + "」，实际：" + bounds.keySet(), rect);
            assertEquals("「" + arrow + "」该落在正中间那一行，实际 " + java.util.Arrays.toString(rect),
                    pageCenterY, centerY(rect));
        }

        // ↑ 留在中排上头：它要是也挤进中间那一行，上排两头就没地方摆角键了
        assertTrue("↑ 该在中排上面，实际 ↑ 中心 " + centerY(bounds.get("↑"))
                        + " / 中排中心 " + pageCenterY,
                centerY(bounds.get("↑")) < pageCenterY);
    }

    /**
     * 四个角：左上撤回、右上全选、左下空格、右下回车。
     *
     * 这四个键不是随手挑的：光标面板是**整块顶掉键盘**的一页，键盘一没，空格、回车
     * 就全按不到了，Tab 也只剩上面工具排上那一小格。它们摆进九宫格空出来的四个角，
     * 既补上键盘的缺，又不跟方向键抢正中间那一行。
     *
     * 右上角原来是「删除」，后来换成「撤回」，1.0.87 换成图标版「退格」；
     * 现在按用户要求把那个「退格」和右列第四格的「全选」对调了 —— 他习惯删字键在
     * 右边那一列，全选跟方向键挤在九宫格里反而不常用。
     */
    @Test
    public void 光标面板的四个角摆着键盘顶掉之后的四个键() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("光标");
        layoutKeyboardArea(service);

        java.util.Map<String, int[]> bounds = service.keyboardAreaBoundsForTest();
        for (String corner : new String[]{"撤回", "全选", "空格", "回车"}) {
            assertNotNull("四个角该有「" + corner + "」，实际：" + bounds.keySet(), bounds.get(corner));
        }

        int upY = centerY(bounds.get("↑"));
        int downY = centerY(bounds.get("↓"));
        // 上排两角和 ↑ 同一排，下排两角在 ↓ 下面那一排
        for (String top : new String[]{"撤回", "全选"}) {
            assertEquals("「" + top + "」该和 ↑ 同一排", upY, centerY(bounds.get(top)));
        }
        for (String bottom : new String[]{"空格", "回车"}) {
            assertTrue("「" + bottom + "」该在 ↓ 下面那一排，实际 " + centerY(bounds.get(bottom))
                            + " / ↓ " + downY,
                    centerY(bounds.get(bottom)) > downY);
        }
        // 左角在中间那一列的左边，右角在右边
        assertTrue("撤回该在 ↑ 左边", centerX(bounds.get("撤回")) < centerX(bounds.get("↑")));
        assertTrue("全选该在 ↑ 右边", centerX(bounds.get("全选")) > centerX(bounds.get("↑")));
        assertTrue("空格该在 ↓ 左边", centerX(bounds.get("空格")) < centerX(bounds.get("↓")));
        assertTrue("回车该在 ↓ 右边", centerX(bounds.get("回车")) > centerX(bounds.get("↓")));
        // 退格挪到了右列（原来摆全选那一格）：在回车的右边，而且比回车更高
        assertTrue("退格该在右列，即回车的右边，实际 " + centerX(bounds.get("退格"))
                        + " / 回车 " + centerX(bounds.get("回车")),
                centerX(bounds.get("退格")) > centerX(bounds.get("回车")));
        assertTrue("退格该在右列最下面一格，即比 ↓ 更靠下，实际 " + centerY(bounds.get("退格")),
                centerY(bounds.get("退格")) > downY);
        // Tab 夹在空格和回车中间（用户明确要求）
        int tabX = centerX(bounds.get("Tab"));
        assertTrue("Tab 该在空格右边", tabX > centerX(bounds.get("空格")));
        assertTrue("Tab 该在回车左边", tabX < centerX(bounds.get("回车")));
    }

    /**
     * 有选中内容时，下排的空格和回车改成「缩进」：给选中的每一行行首加空格 / Tab，
     * 并在键的左上角标出那两个字。
     *
     * 没有选中时它们仍然是普通的空格 / 回车（下面另一条测试盯着）。
     */
    @Test
    public void 有选中时空格和回车变成缩进() throws Exception {
        PinyinInputMethod service = startService();
        EditText field = hostField("第一行\n第二行", 0, 7);
        InputConnection ic = field.onCreateInputConnection(new EditorInfo());
        assertNotNull(ic);
        attachInputConnection(service, ic);

        service.clickToolForTest("光标");
        List<String> labels = service.keyboardAreaLabelsForTest();
        assertTrue("有选中时该有两个「缩进」键（空格和回车两个位置）：" + labels,
                labels.contains("缩进"));
        assertFalse("有选中时不该还是「空格」：" + labels, labels.contains("空格"));
        assertFalse("有选中时不该还是「回车」：" + labels, labels.contains("回车"));

        // 点空格那个（列表里第一个「缩进」）：每一行前面加两个空格
        service.clickInKeyboardAreaForTest("缩进");
        assertEquals("选中内容每行行首都该加两个空格",
                "  第一行\n  第二行", field.getText().toString());
    }

    /**
     * 没有选中内容时，下排仍然是普通空格和回车 —— 缩进只在有选区时出现。
     */
    @Test
    public void 没有选中时空格回车还是普通的() throws Exception {
        PinyinInputMethod service = startService();
        assertTrue("引擎加载超时", waitFor(
                () -> service.isEngineReadyForTest() || service.loadErrorForTest() != null, 60_000));
        EditText field = hostField("", 0, 0);
        InputConnection ic = field.onCreateInputConnection(new EditorInfo());
        assertNotNull(ic);
        attachInputConnection(service, ic);

        service.clickToolForTest("光标");
        List<String> labels = service.keyboardAreaLabelsForTest();
        assertTrue("没有选区时该是「空格」：" + labels, labels.contains("空格"));
        assertTrue("没有选区时该是「回车」：" + labels, labels.contains("回车"));
        assertFalse("没有选区时不该冒出「缩进」：" + labels, labels.contains("缩进"));
    }

    /**
     * 撤回键：点一下发 Ctrl+Z 让编辑器撤销，**上滑发 Ctrl+Shift+Z**（取消撤回/重做）。
     *
     * 这是主路 —— 手机上绝大多数输入框认的就是这个键。输入法手里没有文本历史，
     * 能做的只是把用户按的这个键翻译成编辑器认识的那种按法。
     *
     * 认了主路就**不再补上下文菜单那一下**，不然一次撤回会退两步。
     */
    @Test
    public void 撤回键点一下是Ctrl加Z_上滑是Ctrl加Shift加Z() throws Exception {
        PinyinInputMethod service = startService();
        final List<int[]> events = new ArrayList<>();
        final List<Integer> menuActions = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                if (isModifierKeyEvent(event)) {
                    return true;
                }
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    events.add(new int[]{event.getKeyCode(), event.getMetaState()});
                }
                return true;
            }

            @Override
            public boolean performContextMenuAction(int id) {
                menuActions.add(id);
                return true;
            }
        });
        service.clickToolForTest("光标");

        service.tapInKeyboardAreaForTest("撤回");
        assertEquals("点一下该发一个按键，实际发了 " + events.size() + " 个", 1, events.size());
        assertEquals("该是 Z", android.view.KeyEvent.KEYCODE_Z, events.get(0)[0]);
        assertTrue("该带着 Ctrl", (events.get(0)[1] & android.view.KeyEvent.META_CTRL_ON) != 0);
        assertTrue("撤回不该带 Shift",
                (events.get(0)[1] & android.view.KeyEvent.META_SHIFT_ON) == 0);
        assertTrue("主路已经认了，不该再补一次菜单动作：" + menuActions, menuActions.isEmpty());

        events.clear();
        service.swipeUpInKeyboardAreaForTest("撤回");
        assertEquals("上滑也该发一个按键", 1, events.size());
        assertEquals(android.view.KeyEvent.KEYCODE_Z, events.get(0)[0]);
        assertTrue("重做该带 Ctrl", (events.get(0)[1] & android.view.KeyEvent.META_CTRL_ON) != 0);
        assertTrue("重做该带 Shift",
                (events.get(0)[1] & android.view.KeyEvent.META_SHIFT_ON) != 0);
        assertTrue("上滑同样不该再补菜单动作：" + menuActions, menuActions.isEmpty());
    }

    /**
     * 编辑器不认 Ctrl+Z（键被吞了，{@code sendKeyEvent} 回 false）时，
     * 退回上下文菜单里的「撤销」/「重做」。
     *
     * 顺序不能反 —— 反了就是这一版之前的样子：很多输入框对菜单动作一律回 true
     * （只是"收到了"，并不代表真做了），输入法于是以为撤回了，那条真正管用的
     * Ctrl+Z 反倒不发，用户按下去就是没反应。
     */
    @Test
    public void 编辑器不认Ctrl加Z时退回菜单里的撤销() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> menuActions = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                return false;
            }

            @Override
            public boolean performContextMenuAction(int id) {
                menuActions.add(id);
                return true;
            }
        });
        service.clickToolForTest("光标");

        service.tapInKeyboardAreaForTest("撤回");
        assertEquals("键被吞了之后该退回菜单里的撤销，实际：" + menuActions,
                java.util.Arrays.asList(android.R.id.undo), menuActions);

        menuActions.clear();
        service.swipeUpInKeyboardAreaForTest("撤回");
        assertEquals("重做同理，实际：" + menuActions,
                java.util.Arrays.asList(android.R.id.redo), menuActions);
    }

    // 四个角上原来那个「删除」键已经去掉了（删字键盘上的退格键就能做，而且按着
    // 还能连删），所以"面板里的删除退的是拼音串"那一条跟着它一起没了。同一条口径
    // 仍然被键盘上的退格钉着，见 长按退格会连续删除 / 退格那几条。

    /** 另外三个角：Tab 和回车发按键，空格在没拼音时就是一个空格。 */
    @Test
    public void 光标面板四角的Tab和空格回车都发得出去() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> codes = new ArrayList<>();
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                if (isModifierKeyEvent(event)) {
                    return true;
                }
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    codes.add(event.getKeyCode());
                }
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        service.clickToolForTest("光标");
        service.clickInKeyboardAreaForTest("Tab");
        service.clickInKeyboardAreaForTest("回车");
        service.clickInKeyboardAreaForTest("空格");

        assertEquals("Tab 和回车该发按键事件，实际：" + codes,
                java.util.Arrays.asList(android.view.KeyEvent.KEYCODE_TAB,
                        android.view.KeyEvent.KEYCODE_ENTER),
                codes);
        assertEquals("没在拼拼音时空格就是一个空格，实际：" + committed,
                java.util.Arrays.asList(" "), committed);
    }

    // ------------------------------------------------------------ 替换 ----

    /**
     * 造一个带文字、带选区（或只有光标）的输入框，当宿主应用那个输入框用。
     *
     * 替换要读光标前后的文字、要看选中了什么，这些都得有一个真的 Editable 才做得了 ——
     * 前面那些测试用的 `new View(app())` 只是个占位，读不出内容。
     */
    private static EditText hostField(String text, int start, int end) {
        EditText field = new EditText(app());
        field.setText(text);
        field.setSelection(start, end);
        return field;
    }

    /**
     * 把光标面板里的「替换」按下去，返回宿主输入框。
     *
     * 连接用 EditText 自己产出的那一条 —— 真机上输入法拿到的就是这一类。
     * 手搓 {@code new BaseInputConnection(view, true)} 读不出控件里的文字
     * （那条连接背后没有这个 EditText 的 Editable），这是踩过的坑。
     */
    private static EditText openReplace(PinyinInputMethod service, EditText field) throws Exception {
        InputConnection ic = field.onCreateInputConnection(new EditorInfo());
        assertNotNull("EditText 该给得出输入连接", ic);
        attachInputConnection(service, ic);
        service.clickToolForTest("光标");
        // 1.0.87 起「替换」从键盘区右列搬到了标题栏
        service.clickToolForTest("替换");
        return field;
    }

    /**
     * 右列四个是 粘贴/复制/剪切/退格（「全选」和九宫格右角的退格对调过），
     * 「替换」搬到顶栏了。
     */
    @Test
    public void 光标面板右列是剪贴四键_替换搬到顶栏() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("光标");

        List<String> labels = service.keyboardAreaLabelsForTest();
        for (String expected : new String[]{"粘贴", "复制", "剪切", "退格"}) {
            assertTrue("光标面板右列该有「" + expected + "」：" + labels,
                    labels.contains(expected));
        }
        assertTrue("「全选」该在九宫格右角：" + labels, labels.contains("全选"));
        assertFalse("「替换」搬到顶栏去了，不该再占键盘区一格：" + labels,
                labels.contains("替换"));

        assertEquals("顶栏该是 替换 / 剪贴板 / 返回键盘：" + service.visibleToolsForTest(),
                java.util.Arrays.asList("替换", "剪贴板", "返回键盘"),
                service.visibleToolsForTest());
    }

    /**
     * 右列的「粘贴」：粘一下，**面板不关**（1.0.87 起粘贴从顶栏搬回了右列）。
     *
     * 原来在顶栏时点完会自动回键盘；搬到右列之后它就是个普通的剪贴动作键，
     * 和复制/剪切/全选一排，不该再自己关面板。
     */
    @Test
    public void 右列粘贴键发一次粘贴() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> actions = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean performContextMenuAction(int id) {
                actions.add(id);
                return true;
            }
        });

        service.clickToolForTest("光标");
        service.clickInKeyboardAreaForTest("粘贴");

        assertEquals("该发出一次粘贴，实际：" + actions,
                java.util.Arrays.asList(android.R.id.paste), actions);
        assertEquals("粘贴键在面板里，点完不该自己关面板",
                "cursor", service.activePanelForTest());
    }

    /**
     * 点「替换」：键盘回来（框里的字还得靠它打），两个框都是空的。
     *
     * **选中的内容不往查找框里填**：选区是"只在这块范围里改"，不是"要换掉的东西"。
     * 要换掉哪几个字由用户自己在查找框里打。
     */
    @Test
    public void 点替换打开浮层_选中的内容不填进查找框() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气", 2, 4));

        assertTrue("浮层该开着", service.replaceShownForTest());
        assertEquals("键盘区该换回键盘 —— 两个框里的字要靠它打进去",
                "keyboard", service.activePanelForTest());
        assertEquals("查找框不该预填选中的那段", "", service.replaceBoxTextForTest(true));
        assertEquals("替换为框该是空的", "", service.replaceBoxTextForTest(false));
        assertTrue("有选区时替换按钮该能点 —— 有选区才有可替换的范围",
                service.replaceButtonEnabledForTest());
        assertEquals("默认往上面那个框里打字", 1, service.replaceTargetForTest());
    }

    /** 没选中内容：按钮置灰，硬按下去也不能动输入框。 */
    @Test
    public void 没选中内容时替换按钮置灰() throws Exception {
        PinyinInputMethod service = startService();
        android.widget.EditText field = openReplace(service, hostField("今天的天气", 2, 2));

        assertEquals("两个框都该是空的", "", service.replaceBoxTextForTest(true));
        assertFalse("没选中内容就不让点", service.replaceButtonEnabledForTest());

        service.clickReplaceButtonForTest();
        assertEquals("置灰的按钮按下去不该动输入框", "今天的天气", field.getText().toString());
    }

    /**
     * 框里照样能打中文：拼音在下面正常拼、候选正常出，只是上屏进了框。
     *
     * 这一条是"两个框不能只认英文字母"的落地。要是把键盘的字直接塞进框，
     * 打「zuotian」进去的就真是六个字母 —— 而用户要替换成的多半是汉字。
     */
    @Test
    public void 框里能用拼音打出中文而且不上屏到应用() throws Exception {
        PinyinInputMethod service = startService();
        EditText field = openReplace(service, hostField("今天的天气", 0, 2));

        // 切到下面那个框，用拼音打「昨天」
        service.clickReplaceBoxForTest(false);
        assertEquals(2, service.replaceTargetForTest());
        for (char c : "zuotian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("昨天");
        assertTrue("候选里该有「昨天」，实际：" + service.currentCandidatesForTest(), index >= 0);
        service.selectCandidateForTest(index);

        assertEquals("候选该上屏到框里", "昨天", service.replaceBoxTextForTest(false));
        assertEquals("上面的框不该被动", "", service.replaceBoxTextForTest(true));
        assertEquals("一个字都不该进宿主应用", "今天的天气", field.getText().toString());
        assertTrue("拼音串该清干净", service.composingForTest().isEmpty());
    }

    /** 退格删的是框里的字，删不到输入框里去。 */
    @Test
    public void 浮层里的退格删框里的字() throws Exception {
        PinyinInputMethod service = startService();
        android.widget.EditText field = hostField("今天的天气", 0, 2);
        openReplace(service, field);

        // 先往上面那个框里打两个字（两个框一开始都是空的）
        for (char c : "jintian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("今天");
        assertTrue("候选里该有「今天」", index >= 0);
        service.selectCandidateForTest(index);
        assertEquals("框里该是「今天」", "今天", service.replaceBoxTextForTest(true));

        service.onBackspace();
        assertEquals("该删掉框里末尾那个字", "今", service.replaceBoxTextForTest(true));
        assertEquals("输入框一个字都不该少", "今天的天气", field.getText().toString());
    }

    /**
     * 框里正在拼拼音的时候，退格退的是**拼音串**，不是框里已经上去的字。
     *
     * 替换浮层开着时退格归框管，但"**先退拼音、再退框里的字**"这个顺序不能反：
     * 反了的话拼音一个字都退不掉，用户看到的是"退格按了没反应，拼音还挂在候选栏上"。
     * 这是实测报上来的毛病 —— 退格那一段开头曾经多出一份同样的判断，把后面正确的那份
     * 变成了永远走不到的死代码，而当时没有一条测试盯着"浮层开着 + 正在拼拼音"这个组合。
     */
    @Test
    public void 浮层里正在拼拼音时退格退的是拼音串() throws Exception {
        PinyinInputMethod service = startService();
        EditText field = hostField("今天的天气", 0, 2);
        openReplace(service, field);

        // 先往上面那个框里打「今天」
        for (char c : "jintian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("今天");
        assertTrue("候选里该有「今天」", index >= 0);
        service.selectCandidateForTest(index);
        assertEquals("框里该是「今天」", "今天", service.replaceBoxTextForTest(true));

        // 再敲一串还没选字的拼音，这一下退格该退拼音
        for (char c : "mingtian".toCharArray()) {
            service.onLetter(c);
        }
        assertEquals("正在拼的该是「mingtian」", "mingtian", service.composingForTest());

        service.onBackspace();

        assertEquals("退格该退掉拼音串末尾那个字母", "mingtia", service.composingForTest());
        assertEquals("框里那个「今天」一个字都不该少",
                "今天", service.replaceBoxTextForTest(true));
        assertEquals("输入框也不该动", "今天的天气", field.getText().toString());
    }

    /**
     * 查找框里右边那个匹配数量：数的是**这次替换的范围里**能有几处被换掉。
     *
     * 文本里三处「今天」，选区只罩住前两处里的那两处中的两处（前 12 个字符），
     * 所以数字该是 2 而不是 3 —— 这个差别正是"数量数的是选区、不是整篇"的判据。
     * 查找框一空，它就收起来（那时候没有"几处"可谈）。
     */
    @Test
    public void 查找框里的匹配数量只数选区里那几处() throws Exception {
        PinyinInputMethod service = startService();
        // 0..12 是「今天的天气很好，今天不热」，里面「今天」两处；
        // 第三个「今天」在选区外面（这份文本一共三处）
        openReplace(service, hostField("今天的天气很好，今天不热，明天比今天凉", 0, 12));

        assertFalse("查找框还空着，这时候不该显示数字", service.replaceCountVisibleForTest());
        assertEquals("这次替换的范围该是选中的那一段",
                "今天的天气很好，今天不热", service.replaceScopeForTest());

        // 查找框里打「今天」
        for (char c : "jintian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("今天");
        assertTrue("候选里该有「今天」", index >= 0);
        service.selectCandidateForTest(index);

        assertTrue("打出查找内容之后该显示出来", service.replaceCountVisibleForTest());
        assertEquals("该数选区里那两处，不是整篇里的三处",
                "2 处", service.replaceCountTextForTest());

        // 退格把查找内容删空，数字跟着收起来
        service.onBackspace();
        service.onBackspace();
        assertFalse("查找框空了，数字该收起来", service.replaceCountVisibleForTest());
    }

    /**
     * 选区里一处都没有、整篇里却有：数量该是 0，而且照样显示出来。
     *
     * 这时候写 0 是对的 —— 它说的就是"按下去一处也换不掉"。真正不能显示 0 的是
     * 另一种情况（查找内容空着 / 没有选区），那种 0 会被读成"整篇里一个都没有"。
     */
    @Test
    public void 选区里没有匹配时数量显示零() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气很好，今天不热，明天比今天凉", 0, 12));

        // 查找框里打「明天」—— 它在整篇里有，但不在选区里
        for (char c : "mingtian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("明天");
        assertTrue("候选里该有「明天」", index >= 0);
        service.selectCandidateForTest(index);

        assertTrue(service.replaceCountVisibleForTest());
        assertEquals("选区里没有「明天」，该显示 0 处", "0 处", service.replaceCountTextForTest());
    }

    /** 没有选中内容（也就没有替换范围）时，匹配数量不显示。 */
    @Test
    public void 没有选区时匹配数量不显示() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气", 2, 2));

        for (char c : "jintian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("今天");
        assertTrue("候选里该有「今天」", index >= 0);
        service.selectCandidateForTest(index);

        assertEquals("查找内容打进去了", "今天", service.replaceBoxTextForTest(true));
        assertFalse("没有选区就没有可替换的范围，数量不该显示",
                service.replaceCountVisibleForTest());
    }

    /**
     * 那个数量压在**查找框里面**的右边，而且查找框右边给它留了地方。
     *
     * 光断言"有这段文字"证明不了它画在哪、会不会压住用户打的字 —— 所以这里真的
     * 量一遍：数量控件和查找框是同一个容器里的兄弟，它落在这一格的右半边，
     * 而查找框的文字区右边（内边距）给它让开了位置。
     */
    @Test
    public void 匹配数量压在查找框里面的右边() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气很好，今天不热", 0, 12));
        for (char c : "jintian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("今天");
        service.selectCandidateForTest(index);
        assertTrue(service.replaceCountVisibleForTest());

        View count = service.replaceCountViewForTest();
        View box = service.replaceFindBoxForTest();
        assertNotNull(count);
        assertNotNull(box);
        assertSame("数量该和查找框在同一个盒子里（也就是压在框里，不是摆在框外面）",
                box.getParent(), count.getParent());

        // 把这一格摆一遍，量它落在哪儿
        ViewGroup row = (ViewGroup) box.getParent();
        float density = app().getResources().getDisplayMetrics().density;
        int rowWidth = Math.round(320 * density);
        int rowHeight = Math.round(40 * density);
        row.measure(View.MeasureSpec.makeMeasureSpec(rowWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(rowHeight, View.MeasureSpec.EXACTLY));
        row.layout(0, 0, row.getMeasuredWidth(), row.getMeasuredHeight());

        assertTrue("数量该落在这一格的右半边，实际 left=" + count.getLeft()
                        + " / 宽 " + row.getWidth(),
                count.getLeft() > row.getWidth() / 2);
        assertTrue("数量不该越过框的右边缘",
                count.getRight() <= row.getWidth());
        assertTrue("查找框右边得给它留出地方，不然用户打的字会钻到它底下",
                box.getPaddingRight() > box.getPaddingLeft());
    }

    /** 返回：收回浮层，回到进来时那一页。 */
    @Test
    public void 替换浮层的返回回到光标面板() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气", 0, 2));
        assertTrue(service.replaceShownForTest());

        service.clickReplaceBackForTest();

        assertFalse("浮层该收掉", service.replaceShownForTest());
        assertEquals("该退回光标面板", "cursor", service.activePanelForTest());
    }

    /** 从浮层里点去别的面板（工具排上的光标），浮层要跟着收掉。 */
    @Test
    public void 从浮层点去别的面板会把浮层收掉() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气", 0, 2));
        assertTrue(service.replaceShownForTest());

        service.clickToolForTest("光标");

        assertFalse("换个面板之后浮层不该还挂着", service.replaceShownForTest());
    }

    /**
     * 替换**只在选中的那一段里**做，别的地方一个字都不动。
     *
     * 选中一块是用户划出来的边界 —— "只在这里面改"。整段文本里同样几个字在选区
     * 之外还有两处，它们必须原样留着：输入法看不见用户脑子里那个范围，只能由选区
     * 告诉他。这也是这条功能一开始做错的地方（那时是"全文替换"）。
     */
    @Test
    public void 替换只在选中的那一段里做() throws Exception {
        PinyinInputMethod service = startService();
        EditText field = openReplace(
                service, hostField("今天的天气很好，今天不热，明天比今天凉", 0, 2));

        assertEquals("查找框不该预填选区里的字", "", service.replaceBoxTextForTest(true));

        // 查找框里打「今天」
        for (char c : "jintian".toCharArray()) {
            service.onLetter(c);
        }
        int findIndex = service.currentCandidatesForTest().indexOf("今天");
        assertTrue("候选里该有「今天」，实际：" + service.currentCandidatesForTest(),
                findIndex >= 0);
        service.selectCandidateForTest(findIndex);
        assertEquals("查找框里该是「今天」", "今天", service.replaceBoxTextForTest(true));

        // 替换为框里打「昨天」
        service.clickReplaceBoxForTest(false);
        for (char c : "zuotian".toCharArray()) {
            service.onLetter(c);
        }
        int withIndex = service.currentCandidatesForTest().indexOf("昨天");
        assertTrue("候选里该有「昨天」，实际：" + service.currentCandidatesForTest(),
                withIndex >= 0);
        service.selectCandidateForTest(withIndex);
        assertEquals("替换为框里该是「昨天」", "昨天", service.replaceBoxTextForTest(false));

        service.clickReplaceButtonForTest();

        assertEquals("只有选中的那一处该变，选区之外的两处「今天」原样留着",
                "昨天的天气很好，今天不热，明天比今天凉", field.getText().toString());
        assertEquals("替换完光标该落在换完的那一段后面", 2, field.getSelectionStart());
    }

    /**
     * 选区里根本没有要查找的那几个字：一个字都不动。
     *
     * 查找的内容在选区外面有（"明天"），但选区里没有 —— 那就什么都不该发生。
     */
    @Test
    public void 选区里没有要查找的内容就什么都不动() throws Exception {
        PinyinInputMethod service = startService();
        EditText field = openReplace(service, hostField("今天的天气，明天放假", 0, 2));

        // 查找框里打「明天」
        for (char c : "mingtian".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("明天");
        assertTrue("候选里该有「明天」，实际：" + service.currentCandidatesForTest(), index >= 0);
        service.selectCandidateForTest(index);
        service.clickReplaceBoxForTest(false);
        for (char c : "zuotian".toCharArray()) {
            service.onLetter(c);
        }
        int withIndex = service.currentCandidatesForTest().indexOf("昨天");
        assertTrue("候选里该有「昨天」", withIndex >= 0);
        service.selectCandidateForTest(withIndex);

        service.clickReplaceButtonForTest();

        assertEquals("选区里没有「明天」，整段文本一个字都不该变",
                "今天的天气，明天放假", field.getText().toString());
    }

    /** 窗口被藏起来的时候浮层要跟着收掉。 */
    @Test
    public void 窗口藏起来时替换浮层一起收掉() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气", 0, 2));
        assertTrue(service.replaceShownForTest());

        service.onWindowHidden();

        assertFalse("窗口都藏了，浮层不该还挂着", service.replaceShownForTest());
    }

    /**
     * 面板标题长在顶栏左边、和"返回键盘"同一排，而且不把那一行撑高。
     *
     * 以前标题是面板自己顶的一行（34dp），和顶栏那条各自为政：从键盘切到面板，顶上
     * 等于凭空多出一行，位置还和候选条对不齐。现在两条合一，判据就是"顶栏高度不变"
     * 加上"标题整个在返回键左边、两者的垂直中心对得上"。
     */
    @Test
    public void 面板标题和返回键挤在同一排且标题在左边() throws Exception {
        PinyinInputMethod service = startService();
        View topBar = service.topBarForTest();
        layoutRoot(service);
        int barHeight = topBar.getHeight();
        assertTrue("顶栏该有高度，实际 " + barHeight, barHeight > 0);

        service.clickToolForTest("设置");
        layoutRoot(service);

        assertEquals("标题就长在这一条里，不该另起一行把顶栏撑高", barHeight, topBar.getHeight());

        View title = findTextInBar(topBar, "设置");
        assertNotNull("顶栏左边该有面板标题", title);
        ViewGroup toolBar = (ViewGroup) service.toolBarForTest();
        View back = toolBar.getChildAt(0);
        assertEquals("设置面板上返回键盘该是这一排唯一一个",
                "返回键盘", String.valueOf(back.getContentDescription()));

        assertTrue("标题该整个待在返回键左边：标题右边缘 " + (title.getLeft() + title.getWidth())
                        + " / 返回键左边缘 " + (toolBar.getLeft() + back.getLeft()),
                title.getLeft() + title.getWidth()
                        <= toolBar.getLeft() + back.getLeft());
        assertEquals("两个该在同一排（垂直中心对齐）",
                toolBar.getTop() + centerY(back), centerY(title));
    }

    @Test
    public void 面板打开时底部修饰键条还在() throws Exception {
        PinyinInputMethod service = startService();
        List<String> expected =
                java.util.Arrays.asList("Ctrl", "Alt", "Shift", "剪贴板", "粘贴");
        assertEquals("底部该是这几个键，实际：" + service.visibleModifiersForTest(),
                expected, service.visibleModifiersForTest());

        service.clickToolForTest("设置");
        assertEquals("打开面板之后这一排也不该消失",
                expected, service.visibleModifiersForTest());
    }

    /**
     * 底部五个键**同宽**。
     *
     * 剪贴板原来是 1.3 倍宽（那时只有四个键，让它宽一点好点按）；加上粘贴之后
     * 五个等分才齐整 —— 差那一点摆在一条上是看得出来的。
     */
    @Test
    public void 底部五个键同宽() throws Exception {
        PinyinInputMethod service = startService();
        java.util.Map<String, Float> weights = service.modifierWeightsForTest();
        assertEquals("底部该有五个键，实际：" + weights, 5, weights.size());

        Float first = weights.get("Ctrl");
        assertNotNull("该量到 Ctrl 的权重", first);
        for (java.util.Map.Entry<String, Float> entry : weights.entrySet()) {
            assertEquals("「" + entry.getKey() + "」该和 Ctrl 一样宽，实际：" + weights,
                    first, entry.getValue(), 0.001f);
        }
    }

    /**
     * 修饰键上滑 = 持续长按，再上滑一次取消。
     *
     * 和"点一下点亮"是两回事：点亮用完就灭，持续一直有效。这条钉的是切换本身。
     */
    @Test
    public void 修饰键上滑切换持续长按() throws Exception {
        PinyinInputMethod service = startService();

        assertFalse("一开始不该是持续状态", service.modifierLockedForTest("Ctrl"));
        service.swipeModifierForTest("Ctrl");
        assertTrue("上滑之后该进持续状态", service.modifierLockedForTest("Ctrl"));
        service.swipeModifierForTest("Ctrl");
        assertFalse("再上滑一次该取消", service.modifierLockedForTest("Ctrl"));

        // Alt 和 Shift 各管各的，上滑 Ctrl 不该带上它们
        service.swipeModifierForTest("Alt");
        assertTrue(service.modifierLockedForTest("Alt"));
        assertFalse(service.modifierLockedForTest("Shift"));
        assertFalse(service.modifierLockedForTest("Ctrl"));
    }

    /**
     * 持续长按**不会**被一次按键用掉。
     *
     * 这正是它和"点亮"的全部区别：点亮是"这一下带上 Ctrl"，持续是"从现在起一直带上"。
     */
    @Test
    public void 持续长按不会被一次按键用掉() throws Exception {
        PinyinInputMethod service = startService();
        service.swipeModifierForTest("Ctrl");
        assertTrue(service.modifierLockedForTest("Ctrl"));

        for (char c : "abc".toCharArray()) {
            service.onLetter(c);
        }
        assertTrue("按了几个字母之后持续状态该还在", service.modifierLockedForTest("Ctrl"));
    }

    /**
     * 持续长按**点一下也能取消**。
     *
     * 它是个开关，"开"和"关"两个动作都该做得出来。原来只有上滑关得掉：用户上滑
     * 打开之后想关，得先想起"这个键是上滑开的"—— 而手在屏幕上最自然的动作是点一下。
     */
    @Test
    public void 持续长按点一下就能取消() throws Exception {
        PinyinInputMethod service = startService();

        service.swipeModifierForTest("Shift");
        assertTrue("上滑该进持续长按", service.modifierLockedForTest("Shift"));

        service.tapModifierForTest("Shift");

        assertFalse("点一下该把持续长按取消", service.modifierLockedForTest("Shift"));
        assertFalse("取消之后也不该留下点亮",
                service.modifierActiveForTest(PinyinInputMethod.shiftForTest()));

        // 没在持续里的时候，点一下还是"点亮"
        service.tapModifierForTest("Shift");
        assertTrue("平时点一下该点亮",
                service.modifierActiveForTest(PinyinInputMethod.shiftForTest()));
        assertFalse("点亮不是持续", service.modifierLockedForTest("Shift"));
    }

    /**
     * 长按那个小圆点画在按键的**右上角**。
     *
     * 位置本身是这条测试要的东西，所以真的把键画成位图去数像素：标识色只许出现在
     * 上半、右半那一个角里，别处一个都不许有。"这个键上有标识"证明不了它画在哪，
     * 而画在哪恰恰是这次要改的（原来它挂在文字底下）。
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void 长按标识画在按键右上角() throws Exception {
        PinyinInputMethod service = startService();
        ModifierKeyView shift = service.modifierViewForTest("modifierShift");
        assertNotNull("底部条上该有 Shift 键", shift);
        assertNull("剪贴板是普通键，不该有长按标识",
                service.modifierViewForTest("clipboard").dotBounds());

        int w = 200;
        int h = 80;
        shift.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        shift.layout(0, 0, w, h);

        float[] idle = shift.dotBounds();
        assertNotNull("Shift 上该有长按标识", idle);
        assertTrue("标识该落在右半边：" + java.util.Arrays.toString(idle), idle[0] > w / 2f);
        assertTrue("标识该落在上半边：" + java.util.Arrays.toString(idle), idle[3] < h / 2f);
        assertTrue("标识不该被切出键外：" + java.util.Arrays.toString(idle),
                idle[0] >= 0 && idle[1] >= 0 && idle[2] <= w && idle[3] <= h);

        // 进"持续长按"：走服务那条路，底色和标识一起刷新一次。
        // 直接调 setDotLocked 是不够的 —— 键底还是"没亮"那一套颜色，而亮色主题下
        // 没亮的键底和标识恰好都是白的，按颜色数像素就分不出来了。
        service.swipeModifierForTest("Shift");
        assertTrue("上滑该进持续长按", service.modifierLockedForTest("Shift"));

        // 真的画一遍。去掉文字，位图里除了一块底色就只剩这个标识 ——
        // 于是"标识色的像素在哪"可以直接按颜色数出来。
        shift.setText("");
        int dotColor = shift.dotColor();
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        shift.draw(new Canvas(bitmap));

        int count = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (bitmap.getPixel(x, y) != dotColor) {
                    continue;
                }
                count++;
                assertTrue("标识色不该出现在左下角那一片（" + x + "," + y + "）",
                        x > w / 2 && y < h / 2);
            }
        }
        assertTrue("右上角该真的画出一块标识，实际 " + count + " 个像素", count >= 4);
    }

    // ------------------------------------------------------------ 联想 ----

    @Test
    public void 上屏一个词之后候选栏会接着联想() throws Exception {
        PinyinInputMethod service = startService();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true));

        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        int index = service.currentCandidatesForTest().indexOf("你好");
        assertTrue("候选里该有「你好」", index >= 0);
        service.selectCandidateForTest(index);

        assertFalse("上屏之后该接着猜下一个词，实际："
                        + service.visibleSuggestionsForTest(),
                service.visibleSuggestionsForTest().isEmpty());
        assertTrue("此刻摆在候选栏上的是联想词，不是拼音候选",
                service.visibleCandidatesForTest().isEmpty());
        assertEquals("引擎里记的上文该是刚上屏的那个词", "你好",
                PinyinInputMethod.activeEngine().previousWord());
    }

    @Test
    public void 点了联想词之后会接着往下联想() throws Exception {
        PinyinInputMethod service = startService();
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        service.setPreviousWordForTest("今天");
        List<String> first = service.visibleSuggestionsForTest();
        assertFalse("该有联想词", first.isEmpty());

        String picked = first.get(0);
        service.clickSuggestionForTest(picked);

        assertEquals("联想词该上屏", java.util.Arrays.asList(picked), committed);
        assertEquals("上文该换成刚选的这个词", picked,
                PinyinInputMethod.activeEngine().previousWord());
        assertFalse("选完之后该顺着新词接着联想，这就是连续联想",
                service.visibleSuggestionsForTest().isEmpty());
    }

    @Test
    public void 关掉联想之后候选栏只剩工具按钮() throws Exception {
        PinyinInputMethod service = startService();
        service.setPreviousWordForTest("今天");
        assertFalse("默认该是开着的", service.visibleSuggestionsForTest().isEmpty());

        service.setSuggestEnabledForTest(false);

        assertTrue("关掉之后不该再有联想词", service.visibleSuggestionsForTest().isEmpty());
        assertFalse("工具按钮还得在", service.visibleToolsForTest().isEmpty());
        assertFalse("这个开关该被记住",
                app().getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                        .getBoolean("suggest", true));
    }

    // ------------------------------------------------------------ 主题 ----

    @Test
    public void 设置面板能切到暗色主题并且记住了() throws Exception {
        PinyinInputMethod service = startService();
        assertFalse("默认该是亮色", service.themeForTest().dark);

        service.clickToolForTest("设置");
        service.clickInKeyboardAreaForTest("暗色");

        assertTrue("点了暗色该立刻生效", service.themeForTest().dark);
        assertTrue("该记进偏好设置，下次开键盘还是暗的",
                app().getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                        .getBoolean("dark", false));
    }

    @Test
    public void 键盘高度滑块落在当前设置上() throws Exception {
        PinyinInputMethod service = startService();
        service.clickToolForTest("设置");

        View found = service.findInKeyboardAreaForTest("keyboardHeight");
        assertNotNull("设置面板里该有键盘高度滑块", found);
        android.widget.SeekBar bar = (android.widget.SeekBar) found;
        assertEquals("滑块位置该对应默认的「标准」档",
                KeyboardMetrics.progressFromScale(
                        KeyboardMetrics.scaleForStep(KeyboardMetrics.DEFAULT_STEP)),
                bar.getProgress());
    }

    // -------------------------------------------------- 粘滞修饰键 ----

    /**
     * 组合键要按**物理键盘的顺序**发：修饰键按下、字母按下抬起、修饰键抬起。
     *
     * <p>原来只发一个带 metaState 的按键。本地输入框认，但远程控制软件不认 ——
     * ToDesk、向日葵这类客户端靠监听修饰键自己的按下/抬起来跟踪 Ctrl 状态，
     * 用户反馈"Ctrl 这些键没有发送过去"就是这个原因。
     */
    @Test
    public void 组合键按物理键盘的顺序发出去() throws Exception {
        PinyinInputMethod service = startService();

        final List<String> events = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                String action = event.getAction() == android.view.KeyEvent.ACTION_DOWN
                        ? "按下" : "抬起";
                events.add(action + ":" + event.getKeyCode());
                return true;
            }
        });

        // 没有修饰键时就是普通的按下抬起，一个多余的都不该有。
        // 用方向键验这一条：普通字母是进拼音串的，根本没有按键事件。
        service.clickToolForTest("光标");
        service.clickInKeyboardAreaForTest("→");
        assertEquals("裸方向键只该按下抬起两下，实际：" + events,
                java.util.Arrays.asList(
                        "按下:" + android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                        "抬起:" + android.view.KeyEvent.KEYCODE_DPAD_RIGHT),
                events);
        events.clear();
        service.clickToolForTest("键盘");

        service.toggleModifierForTest(PinyinInputMethod.ctrlForTest());
        service.onLetter('c');
        assertEquals("Ctrl+C 该是四个事件，顺序和真键盘一样，实际：" + events,
                java.util.Arrays.asList(
                        "按下:" + android.view.KeyEvent.KEYCODE_CTRL_LEFT,
                        "按下:" + android.view.KeyEvent.KEYCODE_C,
                        "抬起:" + android.view.KeyEvent.KEYCODE_C,
                        "抬起:" + android.view.KeyEvent.KEYCODE_CTRL_LEFT),
                events);
    }

    /**
     * 多个修饰键同时点亮时，按下按 Ctrl、Alt、Shift 的顺序，抬起反过来。
     */
    @Test
    public void 多个修饰键的发出顺序也是真键盘那个顺序() throws Exception {
        PinyinInputMethod service = startService();

        final List<String> events = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                events.add((event.getAction() == android.view.KeyEvent.ACTION_DOWN ? "+" : "-")
                        + event.getKeyCode());
                return true;
            }
        });

        service.toggleModifierForTest(PinyinInputMethod.ctrlForTest());
        service.toggleModifierForTest(PinyinInputMethod.shiftForTest());
        service.onLetter('z');

        assertEquals("Ctrl+Shift+Z 的六个事件顺序不对，实际：" + events,
                java.util.Arrays.asList(
                        "+" + android.view.KeyEvent.KEYCODE_CTRL_LEFT,
                        "+" + android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                        "+" + android.view.KeyEvent.KEYCODE_Z,
                        "-" + android.view.KeyEvent.KEYCODE_Z,
                        "-" + android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                        "-" + android.view.KeyEvent.KEYCODE_CTRL_LEFT),
                events);
    }

    @Test
    public void 点亮Ctrl之后按字母发的是组合键() throws Exception {
        PinyinInputMethod service = startService();

        final List<String> keyEvents = new ArrayList<>();
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    keyEvents.add(event.getKeyCode() + "@" + event.getMetaState());
                }
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        assertFalse(service.modifierActiveForTest(PinyinInputMethod.ctrlForTest()));
        service.toggleModifierForTest(PinyinInputMethod.ctrlForTest());
        assertTrue("点一下该亮起来",
                service.modifierActiveForTest(PinyinInputMethod.ctrlForTest()));

        service.onLetter('c');

        int expectedMeta = android.view.KeyEvent.META_CTRL_ON
                | android.view.KeyEvent.META_CTRL_LEFT_ON;
        assertTrue("该发出去一个 Ctrl+C，实际：" + keyEvents,
                keyEvents.contains(android.view.KeyEvent.KEYCODE_C + "@" + expectedMeta));
        assertTrue("组合键不该走拼音", service.composingForTest().isEmpty());
        assertTrue("也不该当成普通字符上屏", committed.isEmpty());
        assertFalse("发完该自动熄灭",
                service.modifierActiveForTest(PinyinInputMethod.ctrlForTest()));
    }

    @Test
    public void 同时点亮Ctrl和Shift会带上两个修饰位() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> metas = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                if (isModifierKeyEvent(event)) {
                    return true;
                }
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    metas.add(event.getMetaState());
                }
                return true;
            }
        });

        service.toggleModifierForTest(PinyinInputMethod.ctrlForTest());
        service.toggleModifierForTest(PinyinInputMethod.shiftForTest());
        service.onLetter('a');

        assertEquals("一次组合键该只有一个按下事件", 1, metas.size());
        int meta = metas.get(0);
        assertTrue("该带 Ctrl 位", (meta & android.view.KeyEvent.META_CTRL_ON) != 0);
        assertTrue("该带 Shift 位", (meta & android.view.KeyEvent.META_SHIFT_ON) != 0);
    }

    // ------------------------------------------------------------ 剪贴板 ----

    @Test
    public void 工具栏的左右键和Tab发的是按键事件() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> codes = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                if (isModifierKeyEvent(event)) {
                    return true;
                }
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    codes.add(event.getKeyCode());
                }
                return true;
            }
        });

        pressTool(service, "←");
        pressTool(service, "→");
        service.clickToolForTest("Tab");

        assertEquals("该依次发左、右、Tab 三个按键",
                java.util.Arrays.asList(
                        android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                        android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                        android.view.KeyEvent.KEYCODE_TAB),
                codes);
    }

    /**
     * 候选栏上那两个左右键要**跟着底部那条上的修饰键一起发出去**。
     *
     * 它们长在候选栏上、修饰键条就在下面一行，用户按住 Shift 再点 →，要的是"选中右边
     * 一个字"。发一个不带修饰位的裸方向键，那个 Shift 就等于白按了 —— 还得回头去光标
     * 面板里找那个"选择"开关。
     *
     * 点亮是用完即灭（和字母键一致），持续长按不会被一次按键用掉。
     */
    @Test
    public void 候选栏的左右键会带上压着的修饰键() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> metas = new ArrayList<>();
        final List<Integer> codes = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                if (isModifierKeyEvent(event)) {
                    return true;
                }
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    codes.add(event.getKeyCode());
                    metas.add(event.getMetaState());
                }
                return true;
            }
        });

        pressTool(service, "→");
        assertEquals(1, metas.size());
        assertEquals("没压修饰键时是裸方向键", 0, metas.get(0).intValue());

        service.toggleModifierForTest(PinyinInputMethod.shiftForTest());
        pressTool(service, "→");
        assertEquals("按键还是右方向键", android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                codes.get(1).intValue());
        assertTrue("压着 Shift 时该带 Shift 位，实际 " + metas.get(1),
                (metas.get(1) & android.view.KeyEvent.META_SHIFT_ON) != 0);
        assertFalse("发完该自动熄灭（点亮是用完即灭）",
                service.modifierActiveForTest(PinyinInputMethod.shiftForTest()));

        // 持续长按（上滑打开）是"从现在起一直带上"，发一次不该把它用掉
        service.swipeModifierForTest("Shift");
        pressTool(service, "←");
        assertEquals(android.view.KeyEvent.KEYCODE_DPAD_LEFT, codes.get(2).intValue());
        assertTrue("持续长按时也该带 Shift 位，实际 " + metas.get(2),
                (metas.get(2) & android.view.KeyEvent.META_SHIFT_ON) != 0);
        assertTrue("持续长按不会被方向键用掉", service.modifierLockedForTest("Shift"));

        // Ctrl + 方向键：位要拼在一起，不是一个盖掉另一个
        service.toggleModifierForTest(PinyinInputMethod.ctrlForTest());
        pressTool(service, "←");
        int both = metas.get(3);
        assertTrue("该带 Ctrl 位，实际 " + both,
                (both & android.view.KeyEvent.META_CTRL_ON) != 0);
        assertTrue("Shift 还在持续里，也该带上，实际 " + both,
                (both & android.view.KeyEvent.META_SHIFT_ON) != 0);
    }

    @Test
    public void 光标面板的选择模式让方向键带上Shift() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> metas = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean sendKeyEvent(android.view.KeyEvent event) {
                if (isModifierKeyEvent(event)) {
                    return true;
                }
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    metas.add(event.getMetaState());
                }
                return true;
            }
        });

        service.clickToolForTest("光标");

        // 没开选择模式时，方向键就是纯移动光标
        service.clickInKeyboardAreaForTest("→");
        assertEquals(1, metas.size());
        assertEquals("没开选择时不该带修饰位", 0, metas.get(0).intValue());

        service.clickInKeyboardAreaForTest("选择");
        service.clickInKeyboardAreaForTest("→");
        assertEquals(2, metas.size());
        assertTrue("开了选择之后方向键该按住 shift 划选",
                (metas.get(1) & android.view.KeyEvent.META_SHIFT_ON) != 0);
    }

    @Test
    public void 复制之后剪贴板历史会记下来() throws Exception {
        PinyinInputMethod service = startService();
        assertTrue("一开始该是空的", service.clipboardForTest().isEmpty());

        android.content.ClipboardManager manager =
                (android.content.ClipboardManager) app()
                        .getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        manager.setPrimaryClip(
                android.content.ClipData.newPlainText("label", "复制的一段话"));

        service.captureClipboardForTest();

        assertEquals(1, service.clipboardForTest().size());
        assertEquals("复制的一段话", service.clipboardForTest().get(0));
    }

    @Test
    public void 点剪贴板键换成剪贴板面板() throws Exception {
        PinyinInputMethod service = startService();
        View clipboardKey = service.findInModifierBarForTest("clipboard");
        assertNotNull("底部条上该有剪贴板键", clipboardKey);
        clipboardKey.performClick();

        assertEquals("clipboard", service.activePanelForTest());
        // 标题以前长在面板里（自己顶一行 34dp），现在跟着"返回键盘"一起待在顶栏那一条上
        assertEquals("标题该在顶栏上", "剪贴板", service.panelTitleForTest());
        assertFalse("面板里不该再自己顶一行标题，实际：" + service.keyboardAreaLabelsForTest(),
                service.keyboardAreaLabelsForTest().contains("剪贴板"));
        assertTrue("返回键在候选栏上", service.backToKeyboardShownForTest());
    }

    /**
     * 剪贴板面板的顶栏多两个文字按钮，而且紧挨着返回键盘。
     *
     * 翻到一条想先复制走的、或者想直接粘一条出来，不用先退回光标面板去够那两个键。
     * 只要**剪贴板这一页**有它们：设置面板的顶栏该只有返回键一个。
     */
    @Test
    public void 剪贴板面板顶栏多出复制和粘贴() throws Exception {
        PinyinInputMethod service = startService();
        service.findInModifierBarForTest("clipboard").performClick();
        assertEquals("clipboard", service.activePanelForTest());

        assertEquals("这一排该是收藏、复制、粘贴、返回键盘（收藏在最左边）："
                        + service.visibleToolsForTest(),
                java.util.Arrays.asList("收藏", "复制", "粘贴", "返回键盘"),
                service.visibleToolsForTest());

        service.clickToolForTest("返回键盘");
        service.clickToolForTest("设置");
        assertEquals("别的面板不该多这两个：" + service.visibleToolsForTest(),
                java.util.Arrays.asList("返回键盘"), service.visibleToolsForTest());
    }

    // -------------------------------------------------- 剪贴板收藏与长按菜单 ----

    /**
     * 标题栏那个开关：点进去看收藏，再点一次收起回到历史。
     *
     * 用户的要求是"在标题栏加切换查看和收起收藏的功能"，所以它得是个**来回切**的
     * 开关，文字和面板标题都跟着当前视图变 —— 否则用户进了收藏之后没法判断自己
     * 在哪一页。
     */
    @Test
    public void 剪贴板标题栏能在历史和收藏之间切() throws Exception {
        PinyinInputMethod service = startService();
        service.clipboardForTest().add("甲");
        service.findInModifierBarForTest("clipboard").performClick();

        assertEquals("历史这一页的标题", "剪贴板", service.panelTitleForTest());
        assertTrue("该有收藏开关：" + service.visibleToolsForTest(),
                service.visibleToolsForTest().contains("收藏"));

        service.toggleClipboardFavoritesForTest();
        assertTrue("切到收藏了", service.clipboardFavoritesShownForTest());
        assertEquals("标题跟着变", "收藏", service.panelTitleForTest());
        assertTrue("按钮变成收起：" + service.visibleToolsForTest(),
                service.visibleToolsForTest().contains("收起收藏"));
        assertFalse("历史那一页的按钮不该同时留着",
                service.visibleToolsForTest().contains("收藏"));

        service.toggleClipboardFavoritesForTest();
        assertFalse("再点收回历史", service.clipboardFavoritesShownForTest());
        assertEquals("剪贴板", service.panelTitleForTest());
    }

    /** 收藏是空的也要能点进去 —— 那句提示正好告诉用户怎么收藏。 */
    @Test
    public void 没有收藏时进去也能看到提示() throws Exception {
        PinyinInputMethod service = startService();
        service.clipboardForTest().add("甲");
        service.findInModifierBarForTest("clipboard").performClick();

        service.toggleClipboardFavoritesForTest();
        assertEquals("收藏里一条都没有", 0, service.clipboardItemCountForTest());
        assertTrue("该有一句告诉用户怎么收藏的提示：" + service.keyboardAreaLabelsForTest(),
                service.keyboardAreaLabelsForTest().toString().contains("长按"));
    }

    /** 长按历史里的一条：菜单是 收藏 / 编辑 / 置顶。 */
    @Test
    public void 长按历史条目浮出收藏编辑置顶() throws Exception {
        PinyinInputMethod service = startService();
        service.clipboardForTest().add("要被收藏的一段话");
        service.findInModifierBarForTest("clipboard").performClick();
        assertEquals(1, service.clipboardItemCountForTest());

        service.longPressClipboardItemForTest(service.clipboardItemForTest(0));

        assertTrue("菜单该有「收藏」", service.clipboardMenuHasForTest("收藏"));
        assertTrue("菜单该有「编辑」", service.clipboardMenuHasForTest("编辑"));
        assertTrue("菜单该有「置顶」", service.clipboardMenuHasForTest("置顶"));
        assertFalse("历史里不该出现「取消收藏」",
                service.clipboardMenuHasForTest("取消收藏"));

        service.clickClipboardMenuForTest("收藏");
        assertTrue("收藏成功了",
                service.clipboardForTest().isFavorite("要被收藏的一段话"));
        assertTrue("收藏不改历史：那条还在历史里",
                service.clipboardForTest().entries().contains("要被收藏的一段话"));
    }

    /** 长按收藏里的一条：菜单是 取消收藏 / 编辑 / 置顶。 */
    @Test
    public void 长按收藏条目浮出取消收藏编辑置顶() throws Exception {
        PinyinInputMethod service = startService();
        service.clipboardForTest().add("收藏的一段");
        service.clipboardForTest().favorite("收藏的一段");
        service.findInModifierBarForTest("clipboard").performClick();
        service.toggleClipboardFavoritesForTest();
        assertEquals("收藏名单里该有一条", 1, service.clipboardItemCountForTest());

        service.longPressClipboardItemForTest(service.clipboardItemForTest(0));

        assertTrue("菜单该有「取消收藏」", service.clipboardMenuHasForTest("取消收藏"));
        assertTrue("菜单该有「编辑」", service.clipboardMenuHasForTest("编辑"));
        assertTrue("菜单该有「置顶」", service.clipboardMenuHasForTest("置顶"));
        assertFalse("收藏里不该再出现「收藏」", service.clipboardMenuHasForTest("收藏"));

        service.clickClipboardMenuForTest("取消收藏");
        assertFalse("取消掉了", service.clipboardForTest().isFavorite("收藏的一段"));
        assertTrue("取消收藏不动历史",
                service.clipboardForTest().entries().contains("收藏的一段"));
    }

    /**
     * 置顶 = 挪到最前面，不是打一个置顶标记。
     *
     * 用户明确说过"所有的置顶都是调整顺序而不是置顶状态"，所以这里断言的是**位置**，
     * 不是某个 boolean。
     */
    @Test
    public void 置顶把历史里那条挪到最前面() throws Exception {
        PinyinInputMethod service = startService();
        ClipboardHistory history = service.clipboardForTest();
        history.add("早");
        history.add("晚");
        assertEquals("晚", history.get(0));

        service.findInModifierBarForTest("clipboard").performClick();
        service.longPressClipboardItemForTest(service.clipboardItemForTest(1));
        service.clickClipboardMenuForTest("置顶");

        assertEquals("置顶之后它排第一", "早", history.get(0));
        android.widget.TextView first =
                (android.widget.TextView) service.clipboardItemForTest(0);
        assertNotNull("面板该重画过", first);
        assertEquals("面板上第一条也换成它了", "早", first.getText().toString());
    }

    /** 收藏里置顶调整的是收藏那一份的顺序，历史那份不受影响。 */
    @Test
    public void 在收藏里置顶调整的是收藏顺序() throws Exception {
        PinyinInputMethod service = startService();
        ClipboardHistory history = service.clipboardForTest();
        history.add("甲");
        history.add("乙");
        history.favorite("甲");
        history.favorite("乙");
        assertEquals(java.util.Arrays.asList("乙", "甲"), history.favorites());

        service.findInModifierBarForTest("clipboard").performClick();
        service.toggleClipboardFavoritesForTest();
        // 收藏列表里第 2 条是「甲」
        service.longPressClipboardItemForTest(service.clipboardItemForTest(1));
        service.clickClipboardMenuForTest("置顶");

        assertEquals("收藏里「甲」排到了第一", "甲", history.favorites().get(0));
        assertEquals("历史顺序是另一份，它本来就该是「乙」在前", "乙", history.get(0));
    }

    // ------------------------------------------------------------ 剪贴板编辑 ----

    /**
     * 长按菜单里的「编辑」打开的是**独立界面**，不是输入法窗口里的浮层。
     *
     * 原来那版是浮层，用户退了回来："这个光标无法点击换位置。" 根子在于输入法窗口
     * 里造不出系统光标 —— 那边为了不变成输入目标，EditText 只能 TYPE_NULL + 把
     * keyListener 置空（输入法自己窗口里的可编辑 EditText 会被系统当成输入目标，
     * 而输入目标恰恰是输入法自己），可这样一来系统就不画光标了；自己画一条能显示，
     * 却响应不了点击。剪贴板里的内容常常要改中间某处，这条不能忍，所以整个搬到
     * Activity 里去（见 ClipboardEditActivity 的类注释）。
     */
    @Test
    public void 点编辑打开的是独立界面() throws Exception {
        PinyinInputMethod service = startService();
        service.clipboardForTest().add("要改的一条");
        service.findInModifierBarForTest("clipboard").performClick();
        service.longPressClipboardItemForTest(service.clipboardItemForTest(0));
        service.clickClipboardMenuForTest("编辑");

        android.content.Intent started = shadowOf((Application) app()).getNextStartedActivity();
        assertNotNull("该打开编辑界面，实际没启动任何界面", started);
        assertNotNull("启动的 Intent 该指名道姓是那个界面", started.getComponent());
        assertEquals("该打开的是剪贴板编辑界面",
                ClipboardEditActivity.class.getName(), started.getComponent().getClassName());
        assertEquals("原文要跟着传过去 —— 界面靠它知道改的是哪一条",
                "要改的一条", started.getStringExtra(ClipboardEditActivity.EXTRA_TEXT));
    }

    /**
     * 编辑界面保存之后把结果交回来，**两个名单一起变**。
     *
     * 同一条内容可能既在历史里又被收藏了，用户长按它点"编辑"想改的是"这条内容"，
     * 不是"历史里的那一份"。只改一边会留下两份不一样的文本。
     *
     * 接住结果的入口是 {@code applyClipboardEdit}（界面保存时调的就是它）。
     */
    @Test
    public void 编辑结果回传后两个名单一起改() throws Exception {
        PinyinInputMethod service = startService();
        ClipboardHistory history = service.clipboardForTest();
        history.add("原来的内容");
        history.favorite("原来的内容");

        service.applyClipboardEditForTest("原来的内容", "原来的内容改过了");

        assertTrue("历史里改了：" + history.entries(),
                history.entries().contains("原来的内容改过了"));
        assertTrue("收藏里也改了", history.isFavorite("原来的内容改过了"));
        assertFalse("旧的那条不该还留着", history.isFavorite("原来的内容"));
    }

    /**
     * 传回空内容不能把条目改没了。
     *
     * 界面那边内容为空时「保存」是置灰的，正常点不到；但这条路径不能只靠那边把关 ——
     * 万一哪天界面放开了，空条目粘出去什么也没有，还会在列表里占位置。
     */
    @Test
    public void 回传空内容不会把条目改没() throws Exception {
        PinyinInputMethod service = startService();
        ClipboardHistory history = service.clipboardForTest();
        history.add("甲");

        service.applyClipboardEditForTest("甲", "   ");

        assertTrue("原内容一个字都不该少", history.entries().contains("甲"));
    }

    /** 顶栏那两个复制 / 粘贴作用在输入框上，和光标面板里那两个是一回事。 */
    @Test
    public void 剪贴板顶栏的复制粘贴作用在输入框上() throws Exception {
        PinyinInputMethod service = startService();
        final List<Integer> actions = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean performContextMenuAction(int id) {
                actions.add(id);
                return true;
            }
        });

        service.findInModifierBarForTest("clipboard").performClick();
        service.clickToolForTest("复制");
        service.clickToolForTest("粘贴");

        assertEquals("该依次发出输入框的复制和粘贴，实际：" + actions,
                java.util.Arrays.asList(android.R.id.copy, android.R.id.paste), actions);
    }

    /**
     * 剪贴板键是这一页的开关：开着的时候再点一次就收起来。
     *
     * 想收起来时，用户伸手够到的还是同一个键。让他先去顶栏那头找一个"返回键盘"，
     * 是白跑一趟 —— 而且剪贴板这一页的顶栏本来就比别的页面挤。
     */
    @Test
    public void 再点一次剪贴板键会关掉剪贴板() throws Exception {
        PinyinInputMethod service = startService();
        View clipboardKey = service.findInModifierBarForTest("clipboard");
        assertNotNull("底部条上该有剪贴板键", clipboardKey);

        clipboardKey.performClick();
        assertEquals("clipboard", service.activePanelForTest());
        assertEquals("剪贴板", service.panelTitleForTest());

        clipboardKey.performClick();
        assertEquals("再点一次该收起来", "keyboard", service.activePanelForTest());
        assertEquals("标题跟着收起来", "", service.panelTitleForTest());
        assertFalse("返回键也收起来", service.backToKeyboardShownForTest());

        clipboardKey.performClick();
        assertEquals("还能再打开", "clipboard", service.activePanelForTest());
    }

    @Test
    public void 剪贴板历史里点一条会粘进输入框() throws Exception {
        PinyinInputMethod service = startService();
        final List<String> committed = new ArrayList<>();
        attachInputConnection(service, new BaseInputConnection(new View(app()), true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                committed.add(text.toString());
                return true;
            }
        });

        service.clipboardForTest().add("先前复制的地址");
        service.findInModifierBarForTest("clipboard").performClick();
        assertEquals("clipboard", service.activePanelForTest());

        service.clickInKeyboardAreaForTest("先前复制的地址");

        assertEquals("该把那条内容粘出去",
                java.util.Arrays.asList("先前复制的地址"), committed);
        assertEquals("粘完该回到键盘", "keyboard", service.activePanelForTest());
    }

    // ------------------------------------------------------------ 工具 ----

    private static boolean contains(List<PinyinDict.Entry> list, String word) {
        for (PinyinDict.Entry entry : list) {
            if (entry.word.equals(word)) {
                return true;
            }
        }
        return false;
    }

    private static void tap(View view, float x, float y) {
        long t = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0));
    }

    /**
     * 等一个条件成立。引擎是在后台线程加载的，加载完往主线程 post 一个结果，
     * 所以要一边 sleep 一边把主线程的任务跑掉，不然那个 post 永远轮不到执行。
     */
    /**
     * 是不是我们自己"按下去"的那个修饰键。
     *
     * <p>组合键现在按真键盘的顺序发（修饰键按下、主键、修饰键抬起），所以记录
     * 按键的测试会多看到 Ctrl/Alt/Shift 这三下。旧断言关心的是主键，先把这三下
     * 滤掉；要验顺序的测试（见「组合键按物理键盘的顺序发出去」）自己不去滤。
     */
    private static boolean isModifierKeyEvent(android.view.KeyEvent event) {
        int code = event.getKeyCode();
        return code == android.view.KeyEvent.KEYCODE_CTRL_LEFT
                || code == android.view.KeyEvent.KEYCODE_ALT_LEFT
                || code == android.view.KeyEvent.KEYCODE_SHIFT_LEFT;
    }

    private static boolean waitFor(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        shadowOf(Looper.getMainLooper()).idle();
        return condition.getAsBoolean();
    }

    /** 把所有按键回调记成字符串，方便断言。 */
    private static final class RecordingListener implements KeyboardView.Listener {
        private final List<String> events;

        RecordingListener(List<String> events) {
            this.events = events;
        }

        @Override
        public void onLetter(char c) {
            events.add("letter:" + c);
        }

        @Override
        public void onShiftChanged(boolean shifted) {
            events.add("shift:" + shifted);
        }

        @Override
        public void onBackspace() {
            events.add("backspace");
        }

        @Override
        public void onEnter() {
            events.add("enter");
        }

        @Override
        public void onSpace() {
            events.add("space");
        }

        @Override
        public void onToggleLanguage() {
            events.add("lang");
        }

        @Override
        public void onPunctuation(String text) {
            events.add("punct:" + text);
        }

        @Override
        public void onSwipe(String text) {
            events.add("swipe:" + text);
        }

        @Override
        public void onVoiceStart() {
            events.add("voice-start");
        }

        @Override
        public void onVoiceEnd(boolean cancelled) {
            events.add("voice-end:" + cancelled);
        }
    }

    // ------------------------------------------------------ 横屏的三套方案 ----

    /**
     * 方案一：默认半屏 —— 横屏时键盘高度要有个上限。
     *
     * 不压的话行高是按**宽度**推出来的（`width / 10 * 1.4`），而横屏宽度是竖屏的
     * 两倍多，四行排下来直接把整屏占满，上面那个输入框就看不见了。上限的口径是
     * "整块面板（候选栏 + 键盘 + 底部修饰键条）大约占屏高一半"。
     */
    @Test
    @Config(qualifiers = "land")
    public void 横屏默认半屏且键盘高度有上限() throws Exception {
        PinyinInputMethod service = startService();
        KeyboardView keyboard = service.keyboardForTest();
        assertTrue("横屏时该给键盘一个高度上限，实际 " + keyboard.maxHeightForTest(),
                keyboard.maxHeightForTest() > 0);

        keyboard.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST));
        assertTrue("四行压完不能超过上限：" + keyboard.getMeasuredHeight()
                        + " > " + keyboard.maxHeightForTest(),
                keyboard.getMeasuredHeight() <= keyboard.maxHeightForTest());

        // 前提：不加限制的话，这个宽度下四行确实会超过 1000
        KeyboardView free = new KeyboardView(app());
        free.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        assertTrue("前提：不加限制时四行会超过 1000，实际 " + free.getMeasuredHeight(),
                free.getMeasuredHeight() > 1000);
    }

    @Test
    public void 竖屏不限键盘高度() throws Exception {
        PinyinInputMethod service = startService();
        assertEquals("竖屏照旧按宽度推行高", 0,
                service.keyboardForTest().maxHeightForTest());
    }

    /**
     * 方案一的分支：全屏（上半输入框、下半键盘）走系统的 fullscreen 模式，
     * 在设置里切换，而且**只有横屏**才有意义 —— 竖屏本来就够高，全屏只会把
     * 候选栏顶掉。
     */
    @Test
    @Config(qualifiers = "land")
    public void 横屏可以在设置里切半屏和全屏() throws Exception {
        PinyinInputMethod service = startService();
        assertFalse("默认半屏", service.onEvaluateFullscreenMode());

        service.setFullscreenForTest(true);
        assertTrue("选了全屏就该走系统的全屏模式", service.onEvaluateFullscreenMode());

        service.setFullscreenForTest(false);
        assertFalse(service.onEvaluateFullscreenMode());
    }

    @Test
    public void 竖屏不进全屏模式() throws Exception {
        PinyinInputMethod service = startService();
        service.setFullscreenForTest(true);
        assertFalse("竖屏选了全屏也不进，全屏是横屏的方案",
                service.onEvaluateFullscreenMode());
    }

    /** 方案二：铺满还是拆两边，也在设置里切换，竖屏不拆。 */
    @Test
    @Config(qualifiers = "land")
    public void 横屏可以在设置里选铺满或拆两边() throws Exception {
        PinyinInputMethod service = startService();
        assertFalse("默认铺满", service.keyboardForTest().isSplit());

        service.setSplitForTest(true);
        assertTrue(service.keyboardForTest().isSplit());

        service.setSplitForTest(false);
        assertFalse(service.keyboardForTest().isSplit());
    }

    @Test
    public void 竖屏不拆键盘() throws Exception {
        PinyinInputMethod service = startService();
        service.setSplitForTest(true);
        assertFalse("竖屏不拆", service.keyboardForTest().isSplit());
    }

    /**
     * 拆到两边时，一行从中间切开：左半靠左、右半靠右，中间空出一道缝。
     *
     * 拆开的理由是**大拇指的行程**：横屏一千多像素宽，手指够不到屏幕正中那一片。
     */
    @Test
    public void 拆两边的键各靠一边() {
        KeyboardView split = new KeyboardView(app());
        split.setSplit(true);
        split.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));

        RectF q = split.boundsForTest("q");
        RectF t = split.boundsForTest("t");
        RectF y = split.boundsForTest("y");
        RectF p = split.boundsForTest("p");
        assertNotNull("找不到 q", q);
        assertNotNull("找不到 t", t);
        assertNotNull("找不到 y", y);
        assertNotNull("找不到 p", p);
        assertTrue("q 该在左半屏：" + q, q.right < 500);
        assertTrue("t 是左半最后一个键，也该在左半：" + t, t.right < 500);
        assertTrue("y 是右半第一个键，该在右半：" + y, y.left >= 500);
        assertTrue("p 该贴到最右边：" + p, p.right > 950);
        float splitGap = y.left - t.right;

        KeyboardView full = new KeyboardView(app());
        full.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        float fullGap = full.boundsForTest("y").left - full.boundsForTest("t").right;

        assertTrue("拆开之后中间该空出一条够不着的带：拆 " + splitGap + " 对铺满 " + fullGap,
                splitGap > 60f && splitGap > fullGap + 40f);

        // 底排：左半边该拿到空格，右半边该拿到回车（按个数对半分，不是按权重）
        assertTrue("空格该在左半边：" + split.boundsForTest("空格"),
                split.boundsForTest("空格").right < 500);
        assertTrue("回车该在右半边：" + split.boundsForTest("↵"),
                split.boundsForTest("↵").left >= 500);
    }

    /** 方案三：悬浮键盘的开关就在"设置"右边，而且只有横屏才有这个按钮。 */
    @Test
    @Config(qualifiers = "land")
    public void 横屏工具栏多出悬浮按钮() throws Exception {
        PinyinInputMethod service = startService();
        assertEquals("这一排该是八个，悬浮按钮紧挨着设置：" + service.visibleToolsForTest(),
                java.util.Arrays.asList("设置", "悬浮键盘", "Tab", "←", "↑", "→", "光标", "收起键盘"),
                service.visibleToolsForTest());
    }

    @Test
    public void 竖屏没有悬浮按钮() throws Exception {
        PinyinInputMethod service = startService();
        assertEquals("竖屏这一排是七个：" + service.visibleToolsForTest(),
                java.util.Arrays.asList("设置", "Tab", "←", "↑", "→", "光标", "收起键盘"),
                service.visibleToolsForTest());
    }

    /**
     * 二级面板的高度跟键盘走。
     *
     * 面板是**顶掉键盘**摆进同一个位置的：高度不跟键盘走，从键盘切到面板，整个输入法
     * 窗口就会突然变高变矮，上面那条候选栏和下面的修饰键条都跟着往上/往下跳一下。
     *
     * 设置面板不走这条：它那一堆滑块和按钮的高度是内容说了算，硬撑到键盘高只会多出
     * 一大片空白。所以这里比的是"面板开着时键盘区多高"和"键盘自己多高"。
     */
    @Test
    public void 二级面板的高度和键盘一样() throws Exception {
        PinyinInputMethod service = startService();

        layoutRoot(service);
        int keyboardHeight = service.keyboardAreaForTest().getMeasuredHeight();
        assertTrue("键盘该量得出高度，实际 " + keyboardHeight, keyboardHeight > 0);

        // 光标面板：里面是九宫格，撑满外框得靠权重，不能写死像素
        service.clickToolForTest("光标");
        layoutRoot(service);
        assertEquals("光标面板该和键盘一样高",
                keyboardHeight, service.keyboardAreaForTest().getMeasuredHeight());

        service.clickToolForTest("返回键盘");
        layoutRoot(service);
        assertEquals("回到键盘该还是原来的高度",
                keyboardHeight, service.keyboardAreaForTest().getMeasuredHeight());

        // 剪贴板面板：里面是一个列表，键盘调高就多露几条
        service.clipboardForTest().add("一条");
        service.findInModifierBarForTest("clipboard").performClick();
        layoutRoot(service);
        assertEquals("剪贴板面板该和键盘一样高",
                keyboardHeight, service.keyboardAreaForTest().getMeasuredHeight());

        // 键盘高度改了，面板得跟着走 —— 高度是"宽度推出来的"，两边要不是同一份算法，
        // 这里就会差出几 dp 来
        service.findInModifierBarForTest("clipboard").performClick();
        service.setKeyboardHeightForTest(KeyboardMetrics.stepCount() - 1);
        service.clickToolForTest("光标");
        layoutRoot(service);
        int taller = service.keyboardAreaForTest().getMeasuredHeight();
        assertTrue("键盘调高之后面板也该跟着变高，实际 " + taller + " vs " + keyboardHeight,
                taller > keyboardHeight);

        service.clickToolForTest("返回键盘");
        layoutRoot(service);
        assertEquals("调高之后，键盘自己有多高，面板就得有多高",
                service.keyboardAreaForTest().getMeasuredHeight(), taller);
    }

    /**
     * 横屏：底部那条修饰键（Ctrl/Alt/Shift）整个不出现 —— **不管是不是悬浮模式**。
     *
     * 用户的要求是"横屏时去掉最底下有 ctrl 键那一排"。原来是"只在悬浮时才收起来"，
     * 所以横屏正常模式下它还占着一整排 —— 而横屏的竖向空间本来就紧，那四行键要占满。
     */
    @Test
    @Config(qualifiers = "land")
    public void 横屏不带底部修饰键条() throws Exception {
        PinyinInputMethod service = startService();
        View modifierBar = service.modifierBarForTest();
        assertEquals("横屏（普通模式）底部那条 Ctrl/Alt/Shift 就不该出现",
                View.GONE, modifierBar.getVisibility());

        service.toggleFloatForTest();
        assertTrue(service.landscapeFloatForTest());
        assertEquals("悬浮时同样不出现", View.GONE, modifierBar.getVisibility());
        assertTrue("悬浮时整块界面要缩进一圈：left="
                        + service.rootViewForTest().getPaddingLeft(),
                service.rootViewForTest().getPaddingLeft() > 0);
        assertTrue("按钮该变成「取消悬浮键盘」：" + service.visibleToolsForTest(),
                service.visibleToolsForTest().contains("取消悬浮键盘"));

        service.toggleFloatForTest();
        assertFalse(service.landscapeFloatForTest());
        assertEquals("取消悬浮之后它也还是不出现（横屏一律没有）",
                View.GONE, modifierBar.getVisibility());
        assertEquals("取消悬浮之后不留缩进", 0,
                service.rootViewForTest().getPaddingLeft());
        assertTrue("按钮该变回「悬浮键盘」：" + service.visibleToolsForTest(),
                service.visibleToolsForTest().contains("悬浮键盘"));
    }

    /** 竖屏照旧：底部那条修饰键在，别被横屏的改动带走了。 */
    @Test
    public void 竖屏照旧带底部修饰键条() throws Exception {
        PinyinInputMethod service = startService();
        assertEquals("竖屏的 Ctrl/Alt/Shift 一直都在",
                View.VISIBLE, service.modifierBarForTest().getVisibility());
    }

    /**
     * 横屏时排与排之间的空隙减半，而按键**左右**之间的间隙一点都不动。
     *
     * 用户的要求是"减少每一排之间的间隙为现在的一半"。只该动纵向 —— keyGap 是横竖
     * 共用的，直接改它会把左右间隙也带着窄下去，那不是要改的东西。
     */
    @Test
    @Config(qualifiers = "land")
    public void 横屏行间距减半() throws Exception {
        PinyinInputMethod service = startService();
        KeyboardView keyboard = service.keyboardForTest();
        keyboard.measure(
                View.MeasureSpec.makeMeasureSpec(1024, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        assertEquals("横屏的行间距该是键间距的一半", 0.5f,
                keyboard.rowGapScaleForTest(), 0.001f);
        assertEquals("量出来的行间距也得真的是一半",
                keyboard.keyGapForTest() / 2f, keyboard.rowGapForTest(), 0.01f);
    }

    /** 竖屏的行间距保持原样，别被横屏那一条带走了。 */
    @Test
    public void 竖屏行间距不变() throws Exception {
        PinyinInputMethod service = startService();
        KeyboardView keyboard = service.keyboardForTest();
        keyboard.measure(
                View.MeasureSpec.makeMeasureSpec(1024, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        assertEquals(1f, keyboard.rowGapScaleForTest(), 0.001f);
        assertEquals("竖屏行间距和键间距一样", keyboard.keyGapForTest(),
                keyboard.rowGapForTest(), 0.01f);
    }

    /**
     * 候选词的文字靠**居中**定位，不是靠上下 padding 顶到中间。
     *
     * 用户报的是："居中效果都不能用 padding，要不然在横屏压缩高度时字会超出可显示
     * 范围。" 候选栏高度是定死的，靠 padding 顶的话栏一压矮字就出界；改成居中之后
     * 文字也不会因为字体额外留白而偏下。
     */
    @Test
    public void 候选词的文字靠居中对齐() throws Exception {
        PinyinInputMethod service = startService();
        for (char c : "ni".toCharArray()) {
            service.onLetter(c);
        }
        View first = service.candidateViewForTest(0);
        assertNotNull("该有候选才对", first);
        assertTrue("候选词该按可用高度居中（gravity 里要有 CENTER_VERTICAL），实际是 "
                        + ((TextView) first).getGravity(),
                (((TextView) first).getGravity() & Gravity.CENTER_VERTICAL) != 0);
        assertFalse("要关掉字体额外留白，否则中文看着偏下、还白占高度",
                ((TextView) first).getIncludeFontPadding());
    }

    // ------------------------------------------------------ 带底色的候选 ----

    /**
     * 带底色的候选之间必须留出缝。
     *
     * 用户报的是"两个紧挨着的候选的背景色之间缺少间隔"。候选是一个挨一个排的，
     * 背景铺满整个 View 的话，连着两个带底色的候选会糊成一条色带，看不出是几个词。
     *
     * 判据落在背景自己身上：它得是一个"往里收过"的 drawable，左右各 3dp。
     * 收窄的是背景不是 View —— 候选的宽度和点击范围一点没变（见
     * layoutCandidateBar，它按 View 的测量宽度排版）。
     */
    @Test
    public void 带底色的候选之间留出间隔() {
        Drawable bg = PinyinInputMethod.candidateHighlightBackground(0x33FF8800, 2f);
        assertTrue("底色得是往里收过的，否则相邻两个候选会连成一片：" + bg,
                bg instanceof PinyinInputMethod.CandidateHighlightDrawable);
        assertEquals("左右各收 3dp（密度 2 就是 6px）", 6,
                ((PinyinInputMethod.CandidateHighlightDrawable) bg).inset);
        // 收窄只能体现在"底色画多大"上，绝不能顺带把候选的留白也报出去 ——
        // 下一测试盯的就是这一条被违反时的后果。
        Rect padding = new Rect();
        assertFalse("底色不该向 View 报 padding", bg.getPadding(padding));
    }

    /**
     * 底色只许收窄自己，**不许动候选的左右留白**。
     *
     * 这条是补出来的 —— 上一版的底色用 InsetDrawable，而 InsetDrawable 默认会
     * 通过 {@code getPadding()} 把自己的 inset 报成 View 的 padding（上面那条测试
     * 断言的就是这个 6/6）。偏偏 {@code setBackground} 是拿这个值去覆盖 View 自己的
     * 留白的，于是右边那 14dp 被压成 3dp，左边没变 —— 候选字整体贴到右边去，
     * 看着就是"字间距没了"。用户当场报的就是这个，而我当时在提交信息里写了
     * "View 的 padding、宽度和点击范围一点没动"，**那句话是错的，也没验证**。
     *
     * 所以这条测试盯的不是 drawable 长什么样，而是**候选 View 自己的留白**：
     * 上下左右都得和设进去的一模一样。
     */
    @Test
    public void 候选的底色不许改掉候选自己的留白() {
        Application app = RuntimeEnvironment.getApplication();
        TextView view = new TextView(app);
        view.setPadding(14, 4, 14, 4);
        view.setBackground(PinyinInputMethod.candidateHighlightBackground(0x33FF8800, 2f));
        assertEquals("左边留白被底色改掉了", 14, view.getPaddingLeft());
        assertEquals("右边留白被底色改掉了 —— 字会整体贴到右边", 14, view.getPaddingRight());
        assertEquals("上边留白被底色改掉了", 4, view.getPaddingTop());
        assertEquals("下边留白被底色改掉了", 4, view.getPaddingBottom());
    }

    /**
     * 把"几个相邻的带底色候选"真画出来：底色之间要有缝，候选自己的留白要完好。
     *
     * 这是**补做**的验证。上一版加完 InsetDrawable 之后，我只断言了 drawable 自己的
     * padding 是 6/6，既没验证候选 View 的留白有没有被它覆盖（结果被覆盖了，14px
     * 压成 6px），也没真看一眼画出来什么样 —— 却在那次的说明里写了"渲染成位图数像素"，
     * 那句话当时是假的。所以这一次是真的画：measure / layout / draw 到 Bitmap、
     * 逐像素扫，并且把图落到 app/build/candidate-highlight.png 供人直接打开看。
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void 候选底色的实际渲染有缝且留白不变() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        float density = app.getResources().getDisplayMetrics().density;
        int padH = Math.round(14 * density);
        int padV = Math.round(4 * density);

        LinearLayout bar = new LinearLayout(app);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFFFFFFFF);
        for (int i = 0; i < 3; i++) {
            TextView candidate = new TextView(app);
            candidate.setText("候选");
            candidate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            candidate.setTextColor(0xFF202124);
            candidate.setPadding(padH, padV, padH, padV);
            candidate.setBackground(
                    PinyinInputMethod.candidateHighlightBackground(0x3300AAFF, density));
            bar.addView(candidate);
            assertEquals("第 " + i + " 个候选的左边留白被底色改掉了",
                    padH, candidate.getPaddingLeft());
            assertEquals("第 " + i + " 个候选的右边留白被底色改掉了",
                    padH, candidate.getPaddingRight());
        }

        bar.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(
                        Math.round(44 * density), View.MeasureSpec.EXACTLY));
        bar.layout(0, 0, bar.getMeasuredWidth(), bar.getMeasuredHeight());

        Bitmap bitmap = Bitmap.createBitmap(
                bar.getWidth(), bar.getHeight(), Bitmap.Config.ARGB_8888);
        bar.draw(new Canvas(bitmap));

        // 底色是半透明的蓝叠在白底上：b 明显大于 r 的像素就是底色。
        // 扫最上面那一行（在文字之上、留白之内），只看底色本身怎么铺。
        int runs = 0;
        boolean inColor = false;
        for (int x = 0; x < bitmap.getWidth(); x++) {
            int color = bitmap.getPixel(x, 1);
            boolean colored = ((color & 0xFF) - ((color >> 16) & 0xFF)) > 20;
            if (colored != inColor) {
                runs++;
                inColor = colored;
            }
        }
        // 三个色块、每块两边各一条缝：色块的边界一共出现 6 次。
        assertTrue("三个相邻候选的底色之间该看得到缝（底色边界只出现 " + runs
                + " 次）—— 次数少了说明底色又铺满了整个 View", runs >= 6);

        File out = new File("build/candidate-highlight.png");
        out.getParentFile().mkdirs();
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos);
        }
        assertTrue("渲染图该写出来了：" + out.getAbsolutePath(), out.length() > 0);
    }

    // ------------------------------------------------------ 浮层的光标 ----

    /**
     * 内容替换浮层的输入框得是"会自己画光标"的那种。
     *
     * 系统画不出来，这不是样式问题是机制问题：那个框为了不变成输入目标，是
     * TYPE_NULL + keyListener 置空的（输入法自己的窗口里放真的可编辑 EditText，
     * 系统会把它当成输入目标，而输入目标恰恰是输入法自己）。而系统画光标的前提是
     * "可编辑 **且** 有焦点"——输入法窗口本身是 FLAG_NOT_FOCUSABLE，里面的 View
     * 永远拿不到真焦点。所以光标只能自己画，见 {@link PopupEditText}。
     *
     * **剪贴板编辑不再走这条路**：那边要的是能点、能选中，自绘光标给不了，所以整个
     * 搬去独立界面了（见 ClipboardEditActivity 和 `点编辑打开的是独立界面`）。替换
     * 这个框保持原样 —— 最多输入几个字，没有"点回中间"的需求，浮层更顺手。
     */
    @Test
    public void 替换浮层的输入框会自己画光标() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气", 0, 2));
        assertTrue("替换浮层的输入框该会自己画光标，实际是 "
                        + service.replaceFindBoxForTest().getClass().getSimpleName(),
                service.replaceFindBoxForTest() instanceof PopupEditText);
    }

    /**
     * 两个框都要能放多行。
     *
     * 用户要的："替换功能需要支持输入多行内容。" 原来的框是 setSingleLine(true)，
     * 换行符根本进不去 —— 一整段多行文字没处落。
     */
    @Test
    public void 替换的两个框都能放多行() throws Exception {
        PinyinInputMethod service = startService();
        openReplace(service, hostField("今天的天气", 0, 2));

        for (View view : new View[]{service.replaceFindBoxForTest(),
                service.replaceWithBoxForTest()}) {
            assertNotNull("两个框都该建出来", view);
            EditText box = (EditText) view;
            assertTrue("框不该是单行模式，实际 maxLines=" + box.getMaxLines(),
                    box.getMaxLines() > 1);
            assertTrue("多行内容要从第一行往下排，gravity 得含 TOP，实际 "
                    + box.getGravity(), (box.getGravity() & Gravity.TOP) != 0);
        }
    }

    /** 浮层开着时回车 = 往当前那个框里换一行，不是往宿主应用送换行。 */
    @Test
    public void 替换浮层里回车是往框里换行() throws Exception {
        PinyinInputMethod service = startService();
        EditText host = openReplace(service, hostField("今天的天气", 0, 2));

        service.onEnter();

        EditText find = (EditText) service.replaceFindBoxForTest();
        assertEquals("回车该往正在编辑的那个框里塞一个换行，实际："
                        + find.getText().toString().replace("\n", "\\n"),
                "\n", find.getText().toString());
        assertEquals("宿主应用那边一个字都不该动", "今天的天气",
                host.getText().toString());
    }

    /** 换行之后第二行也要能画光标（多行框的光标按行算）。 */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void 多行框的光标画在第二行() throws Exception {
        PopupEditText box = new PopupEditText(app());
        box.setText("上\n下");
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.setTextColor(0xFF000000);
        int w = 200;
        int h = 80;
        // setSelection 会让 TextView 去查自己的布局参数（checkForResize），
        // 没有 params 就是空指针，所以先给它一份
        box.setLayoutParams(new ViewGroup.LayoutParams(w, h));
        box.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        box.layout(0, 0, w, h);
        box.setSelection(3);   // 文本末尾，第二行后面

        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        box.draw(new Canvas(bmp));

        android.text.Layout layout = box.getLayout();
        int firstLineBottom = layout.getLineBottom(0) + box.getCompoundPaddingTop();
        int cursorX = Math.round(layout.getPrimaryHorizontal(3))
                + box.getCompoundPaddingLeft();

        int top = -1;
        int bottom = -1;
        for (int y = 0; y < h; y++) {
            if ((bmp.getPixel(cursorX, y) >>> 24) > 0) {
                if (top < 0) {
                    top = y;
                }
                bottom = y;
            }
        }
        assertTrue("第二行该画得出来光标，实际没找到", top >= 0);
        assertTrue("光标该落在第二行（第一行底线 " + firstLineBottom
                + " 以下），实际从 " + top + " 起", top >= firstLineBottom);
    }

    /**
     * 自绘光标的高度要接近一整行。
     *
     * 用户的原话："模拟光标需要更高和更细一些。" 原来是上下各留 5dp，比一行字
     * 矮掉一截，看着像个短竖杠；现在只留 2dp，基本顶满行高。
     *
     * 这里渲染成位图数竖线上连续亮着的像素，直接钉住那个高度 —— 光看常量改没改
     * 不算数，那可能是改了常量却没走到。
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void 自绘光标的高度接近一整行() throws Exception {
        PopupEditText box = new PopupEditText(app());
        box.setText("中");
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.setTextColor(0xFF000000);
        int w = 200;
        int h = 60;
        box.setLayoutParams(new ViewGroup.LayoutParams(w, h));
        box.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        box.layout(0, 0, w, h);
        box.setSelection(1);

        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        box.draw(new Canvas(bmp));

        android.text.Layout layout = box.getLayout();
        int lineHeight = layout.getLineBottom(0) - layout.getLineTop(0);
        int cursorX = Math.round(layout.getPrimaryHorizontal(1))
                + box.getCompoundPaddingLeft();

        int tallest = 0;
        for (int x = Math.max(0, cursorX - 2); x <= Math.min(w - 1, cursorX + 2); x++) {
            int run = 0;
            for (int y = 0; y < h; y++) {
                if ((bmp.getPixel(x, y) >>> 24) > 0) {
                    run++;
                    if (run > tallest) {
                        tallest = run;
                    }
                } else {
                    run = 0;
                }
            }
        }

        assertTrue("光标该量得出来，实际一个亮像素都没有", tallest > 0);
        // 上下各留 2dp（density 1 时是 2 像素），所以理论上等于 行高 - 4，留 2 像素余量
        assertTrue("光标该几乎顶满一整行：行高 " + lineHeight + "，实际 " + tallest
                        + " 像素。原来上下各留 5dp 时只有 " + (lineHeight - 10) + " 左右",
                tallest >= lineHeight - 6);
        assertTrue("光标不该越过文字行：实际 " + tallest + " vs 行高 " + lineHeight,
                tallest <= lineHeight);
    }

    /**
     * 候选条往哪边滑，拼音的光标就送到哪一头。
     *
     * 用户的要求是这么定的：向左滑（看后面的候选）→ 移到**第一个拼音**；
     * 向右滑（看前面的候选）→ 移到**整串末尾**。
     *
     * 这条和 {@link #滑一下候选栏就能就地补全拼音} 的分工：那条管"横向滑了会进编辑
     * 模式"，这条管"进编辑模式时光标停在哪儿"。方向按**手指位移**算，不按候选条
     * scrollX 的增减 —— 程序自己也会把候选条滚回开头（选完词之后），只看 scrollX
     * 会把它误认成"用户往右滑了"。
     */
    @Test
    public void 候选条按滑动方向决定光标位置() throws Exception {
        PinyinInputMethod service = startService();
        for (char c : "lxygwqf".toCharArray()) {
            service.onLetter(c);
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("lxygwqf", service.composingForTest());
        assertEquals("还没滑，不该进编辑模式", -1, service.editCursorForTest());

        // **这条断言是防回归的关键，不是凑数的。** 真机上候选项是一堆可点击的
        // TextView，它们会把 ACTION_DOWN 消费掉；而 ViewGroup 只有"没有任何子 View
        // 消费"时才会把事件交给自己的 OnTouchListener —— 上一版就是挂在
        // setOnTouchListener 上，于是连 DOWN 都收不到、方向永远判成"向右滑"，
        // 用户报的正是"两个方向都没用"。这里先确认候选条里确实摆着可点击的候选项，
        // 后面的滑动才是走真机那条路径。
        View scroll = service.candidateScrollForTest();
        assertNotNull("该有候选条", scroll);
        ViewGroup bar = (ViewGroup) ((ViewGroup) scroll).getChildAt(0);
        assertTrue("候选条里该摆着候选项，否则测不出真机那条路径", bar.getChildCount() > 0);
        assertTrue("候选项该是可点击的（正是它会消费 DOWN）", bar.getChildAt(0).isClickable());

        // **这条才是真正守住那个 bug 的断言。**
        //
        // 光靠下面几条行为断言在 Robolectric 里抓不住它 —— 实测过：把实现改回
        // setOnTouchListener，下面几条照样全绿（Robolectric 的事件分发和真机不一样，
        // 这里子 View 消费了 DOWN 之后事件仍会落到 OnTouchListener 上）。可在真机上
        // ViewGroup 只有在"没有任何子 View 消费"时才会把事件交给自己的 OnTouchListener，
        // 而候选项恰恰会把 DOWN 吃掉 —— 于是 DOWN 收不到、方向永远判成右滑。
        //
        // 所以这里直接钉住**结构**：候选条必须是个覆写过 dispatchTouchEvent 的子类
        // （事件进这个 View 的第一站），而不是光秃秃的 HorizontalScrollView
        // 再挂一个 OnTouchListener。改回后者这条立刻红。
        assertTrue("候选条该自己覆写 dispatchTouchEvent 来跟踪滑动，不能靠 OnTouchListener"
                        + "（真机上候选项会消费 DOWN，OnTouchListener 连 DOWN 都收不到）。"
                        + "当前类型：" + scroll.getClass().getName(),
                scroll.getClass() != android.widget.HorizontalScrollView.class);

        // 向左滑 = 看后面的候选 → 光标落在第一个拼音（l）后面
        service.swipeCandidateBarForTest(-40f);
        assertEquals("向左滑该把光标送到第一个拼音后面", 1, service.editCursorForTest());
        assertEquals("l|xygwqf", service.composingViewTextForTest());

        // 向右滑 = 看前面的候选 → 光标落到整串末尾
        service.swipeCandidateBarForTest(40f);
        assertEquals("向右滑该把光标送到整串末尾", 7, service.editCursorForTest());
        assertEquals("lxygwqf|", service.composingViewTextForTest());

        // 再往左滑能回到开头 —— 两个位置之间可以来回切
        service.swipeCandidateBarForTest(-40f);
        assertEquals("再向左滑该回到第一个拼音后面", 1, service.editCursorForTest());

        // 位移小于判定的阈值时不算滑动，光标不动
        int before = service.editCursorForTest();
        service.swipeCandidateBarForTest(-2f);
        assertEquals("轻轻碰一下不该改光标", before, service.editCursorForTest());
    }

    /**
     * 横屏要给输入法窗口加"铺满整屏"的标志。
     *
     * 用户报过两次"横屏键盘没占满屏幕宽度、有任务栏那一侧是空的"。根因是系统给
     * 输入法窗口的宽度可能已经避开了侧边导航栏 —— 那种情况下键盘再怎么两端内缩也
     * 补不回那一条，因为窗口根本画不到那里。这两个标志就是让窗口越过常规边界。
     *
     * 竖屏不能带 FLAG_LAYOUT_NO_LIMITS：竖屏的窗口本来就不该伸到导航栏下面去。
     */
    @Test
    @Config(qualifiers = "land")
    public void 横屏给窗口加上铺满整屏的标志() throws Exception {
        PinyinInputMethod service = startService();
        assumeTrue("Robolectric 下拿不到软键盘窗口就跳过", service.getWindow() != null);
        WindowManager.LayoutParams params =
                service.getWindow().getWindow().getAttributes();
        assertTrue("横屏该带 FLAG_LAYOUT_NO_LIMITS（当前 flags=0x"
                        + Integer.toHexString(params.flags) + "）",
                (params.flags & WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) != 0);
        assertTrue("横屏该带 FLAG_LAYOUT_IN_SCREEN",
                (params.flags & WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN) != 0);
    }

    /** 竖屏不铺满：那条标志不该出现在竖屏的窗口上。 */
    @Test
    public void 竖屏不加铺满整屏的标志() throws Exception {
        PinyinInputMethod service = startService();
        assumeTrue("Robolectric 下拿不到软键盘窗口就跳过", service.getWindow() != null);
        WindowManager.LayoutParams params =
                service.getWindow().getWindow().getAttributes();
        assertFalse("竖屏不该带 FLAG_LAYOUT_NO_LIMITS",
                (params.flags & WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) != 0);
    }

    /**
     * 布局诊断信息要能把四层几何都吐出来。
     *
     * 这是给"导出崩溃日志"用的：布局类的问题（横屏没铺满最典型）在开发机上复现不出来，
     * 只有真机的这些数字能说明系统到底给了输入法多大窗口。所以这几个字段一个都不能少 ——
     * 少一个，用户导出回来的东西就少一条线索。
     */
    @Test
    @Config(qualifiers = "land")
    public void 布局诊断信息包含四层几何() throws Exception {
        PinyinInputMethod service = startService();
        String diag = service.layoutDiagnostics();
        assertTrue("要有横竖屏：" + diag, diag.contains("横屏"));
        assertTrue("要有导航栏厚度：" + diag, diag.contains("导航栏厚度:"));
        assertTrue("要有屏幕尺寸：" + diag, diag.contains("屏幕(横x竖):"));
        assertTrue("要有根布局那一段：" + diag, diag.contains("根布局:"));
        assertTrue("要有键盘那一段（含按键内缩）：" + diag, diag.contains("按键内缩"));
    }

    /**
     * 符号页底下把 Alt / Shift 换成表情入口，**最左边的 Ctrl 不动**。
     *
     * 用户的口径是"符号键盘界面下方的 ctrl、alt、shift 换成 Emoji、颜文字、表情包"，
     * 下一轮改成"不要表情包功能，且符号界面最左边的 ctrl 键保持不变"。所以现在
     * 符号页是 Ctrl / Emoji / 颜文字 / 剪贴板 / 粘贴，回到字母页恢复成
     * Ctrl / Alt / Shift / 剪贴板 / 粘贴。
     */
    @Test
    public void 符号页底部只换掉Alt和Shift() throws Exception {
        PinyinInputMethod service = startService();

        assertEquals("字母页该是修饰键", java.util.Arrays.asList("Ctrl", "Alt", "Shift", "剪贴板", "粘贴"),
                service.visibleModifiersForTest());

        service.keyboardForTest().setPage(KeyboardView.PAGE_GRID);
        assertEquals("符号页：Ctrl 留着，Alt/Shift 换成两个表情入口",
                java.util.Arrays.asList("Ctrl", "Emoji", "颜文字", "剪贴板", "粘贴"),
                service.visibleModifiersForTest());

        service.keyboardForTest().setPage(KeyboardView.PAGE_LETTERS);
        assertEquals("回到字母页该换回修饰键",
                java.util.Arrays.asList("Ctrl", "Alt", "Shift", "剪贴板", "粘贴"),
                service.visibleModifiersForTest());
    }

    /** 两个表情入口各开各的面板。表情包那个面板已经按用户要求删掉了。 */
    @Test
    public void 两个表情入口各开一个面板() throws Exception {
        PinyinInputMethod service = startService();
        service.keyboardForTest().setPage(KeyboardView.PAGE_GRID);

        ViewGroup bar = (ViewGroup) service.modifierBarForTest();
        assertNotNull("该找到 Emoji 键", bar.findViewWithTag("panelEmoji"));
        bar.findViewWithTag("panelEmoji").performClick();
        assertEquals("emoji", service.activePanelForTest());

        service.keyboardForTest().setPage(KeyboardView.PAGE_GRID);
        bar.findViewWithTag("panelKaomoji").performClick();
        assertEquals("kaomoji", service.activePanelForTest());

        assertNull("表情包入口该已经删掉", bar.findViewWithTag("panelSticker"));
    }

    /** Emoji 面板里真有格子，颜文字面板末尾那个「＋」在。 */
    @Test
    public void 表情面板里有内容() throws Exception {
        PinyinInputMethod service = startService();
        service.keyboardForTest().setPage(KeyboardView.PAGE_GRID);
        ViewGroup bar = (ViewGroup) service.modifierBarForTest();

        bar.findViewWithTag("panelEmoji").performClick();
        assertNotNull("Emoji 面板该有格子", service.findInKeyboardAreaForTest("emojiItem"));
        assertTrue("Emoji 面板不该只有空格子提示",
                EmojiStore.emoji().size() > 100);

        bar.findViewWithTag("panelKaomoji").performClick();
        assertNotNull("颜文字面板该有格子", service.findInKeyboardAreaForTest("kaomojiItem"));
        assertNotNull("颜文字面板末尾该有「＋」", service.findInKeyboardAreaForTest("kaomojiAdd"));
    }

    /** 逗号下滑：中文模式半角逗号，英文模式全角逗号。 */
    @Test
    public void 逗号下滑是半角逗号() {
        KeyboardView view = newKeyboard();
        assertEquals("中文模式下滑该出半角逗号", ",", view.shownSwipeDownForTest("，"));

        view.setEnglish(true);
        assertEquals("英文模式下滑该出全角逗号", "，", view.shownSwipeDownForTest("，"));

        List<String> events = new ArrayList<>();
        view.setListener(new RecordingListener(events));
        view.setEnglish(false);
        swipeDown(view, view.centerXForTest("，"), view.centerYForTest("，"));
        assertEquals("swipe:,", events.get(0));
    }

    /** 符号页每个分类都得够厚：一屏就到底的分类至少要 30 个符号。 */
    @Test
    public void 符号分类都补厚了() {
        java.util.List<String> thin = new java.util.ArrayList<>();
        for (String tab : new String[]{"常用", "中文", "英文", "括号", "数学",
                "货币", "箭头", "序号", "特殊"}) {
            int size = KeyboardView.symbolCategoryNamedForTest(tab).length();
            if (size < 30) {
                thin.add(tab + "=" + size);
            }
        }
        assertEquals("不该还有一屏就到底的分类（每个分类都该 >= 30）", 
                java.util.Collections.emptyList(), thin);
    }

    /**
     * 1.0.143 加的六个语言分类：平假、片假、希腊、希俄、拉丁、罗马。
     *
     * 按 tab 名字取，不按下标 —— 分类会往后加，按下标写的断言一加就错位
     * （这次就踩到了：原来用 index 0 取「常用」）。
     */
    @Test
    public void 符号页有六种语言符号() {
        // 每个分类都得有东西，而且不能太少
        for (String tab : new String[]{"平假", "片假", "希腊", "希俄", "拉丁", "罗马"}) {
            String content = KeyboardView.symbolCategoryNamedForTest(tab);
            assertTrue("「" + tab + "」分类该有内容", content.length() >= 30);
        }
        // 抽几个必需的进去对一眼：{分类, 必须有的符号...}
        String[][] checks = {
                {"平假", "あ", "ん", "っ"},
                {"片假", "ア", "ン", "ー"},
                {"希腊", "α", "Ω", "ω"},
                {"希俄", "А", "я", "ё"},
                {"拉丁", "é", "ß", "ø"},
                {"罗马", "Ⅰ", "Ⅹ", "ⅻ"},
        };
        for (String[] row : checks) {
            String content = KeyboardView.symbolCategoryNamedForTest(row[0]);
            for (int k = 1; k < row.length; k++) {
                assertTrue("「" + row[0] + "」里该有「" + row[k] + "」", content.contains(row[k]));
            }
        }
    }

    /** 六个新 tab 真的进到了网格页的 tab 列里。 */
    @Test
    public void 语言分类出现在tab列() {
        KeyboardView view = newKeyboard();
        view.setPage(KeyboardView.PAGE_GRID);
        relayout(view);
        java.util.List<String> tabs = view.tabLabelsForTest();
        for (String tab : new String[]{"平假", "片假", "希腊", "希俄", "拉丁", "罗马"}) {
            assertTrue("tab 列里该有「" + tab + "」：" + tabs, tabs.contains(tab));
        }
    }
}
