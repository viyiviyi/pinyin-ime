package com.dsh.pinyinime;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.content.res.ColorStateList;
import android.os.Build;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.dsh.pinyin.engine.AppSlots;
import com.dsh.pinyin.engine.BigramModel;
import com.dsh.pinyin.engine.CandidateReranker;
import com.dsh.pinyin.engine.ImeEngine;
import com.dsh.pinyin.engine.ModelSerializer;
import com.dsh.pinyin.engine.OnlineModelStore;
import com.dsh.pinyin.engine.PinyinSyllables;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.Reader;
import java.io.Writer;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 拼音输入法服务。
 *
 * 这里是 Android 与引擎之间的那层胶水，负责三件事：
 *   1. 把敲进来的按键翻译成"拼音串 → 候选"，再把选中的词交给输入框；
 *   2. 告诉引擎「现在在哪个应用」（应用内词频就靠它区分）；
 *   3. 在合适的时候把学到的权重和学习账本写回磁盘。
 *
 * 界面分三块，从上到下：
 *   候选栏   —— 有候选时摆候选词，没候选时摆一排工具按钮（设置、光标、Tab……）；
 *   键盘区   —— 默认是 QWERTY 键盘，点工具按钮会换成设置/光标/剪贴板面板；
 *   修饰键条 —— Ctrl、Alt、Shift 三个粘滞修饰键加一个剪贴板键，三种状态下都在。
 *
 * 引擎的加载与保存都在后台线程，键盘弹出不等人。
 */
public class PinyinInputMethod extends InputMethodService implements KeyboardView.Listener {

    private static final String TAG = "PinyinIME";

    /** 停止输入多久之后把学习成果写盘。 */
    private static final long SAVE_DELAY_MS = 3000L;

    /**
     * 候选栏里最多摆多少个，再多可以横向滑。
     *
     * 摆得多是有原因的：候选分两拨 —— 把拼音打完的（打 nihao 时的「你好」）
     * 和只吃了一截的（同一次输入里的「你」）。后者排在后面，但必须能在列表里
     * 找得到，否则想逐字打的人会发现"候选里压根没单字"。
     *
     * 50 不够，150 也不够。实测「落霞与孤鹜齐飞」逐个字在首字母串里的名次：
     * 与 5、飞 9、落 55、齐 76、孤 107、霞 150、**鹜 197** —— 一个声母底下
     * 有几百个字（w 开头一千多个候选），中低频字就得排到这个位置。
     * 摆 250 个才盖得住。代价是候选栏要建 250 个 View，比原来重。
     *
     * 所以更可靠的办法是**一个字一个字打全拼**（luo、xia、yu……）：
     * 同样七个字，全拼下的名次是 3 / 8 / 1 / 9 / 33 / 7 / 2，全在前五十。
     */
    private static final int CANDIDATES_SHOWN = 250;
    /** 向引擎要多少条候选。要得比摆出来的多，留出滑动的余量。 */
    private static final int CANDIDATES_REQUESTED = 300;

    /**
     * 联想一次摆几个。
     *
     * 摆太多没意义：联想准确率本来就随名次掉得很快，而且候选栏还要给工具
     * 按钮留位置。八个大概是一行滑一下能看完的量。
     */
    private static final int SUGGESTIONS_SHOWN = 8;

    private static final String FILE_LEARNING = "learning.txt";
    private static final String FILE_APPS = "apps.txt";
    private static final String FILE_USER_DICT = "userdict.txt";
    /** 在线学习之后的模型权重。出厂那份在 assets 里改不了，所以另存一份在这儿。 */
    private static final String FILE_MODEL = "model.bin";
    /**
     * 在线学习的增量：只存改动过的输出层行（行号 + 208 个浮点）。
     *
     * <p>不再用 {@link #FILE_MODEL} 那份整模型副本。旧的 model.bin 留着也不会
     * 被读（见 openModelInput），下次清数据会一起清掉。
     */
    private static final String FILE_MODEL_DELTA = "model.delta";
    /**
     * 拼音模型学到的增量，和上面那份分开存。
     *
     * <p>两者改动的是各自的输出层：老模型按词级字表分行，新模型按拼音模型字表
     * 分行，行号含义不一样，混在一个文件里读回来会互相覆盖。
     */
    private static final String FILE_CLIPBOARD = "clipboard.txt";
    /**
     * 收藏单独一个文件。
     *
     * 不跟历史挤在一个文件里，是因为两件事的生命周期不一样：历史满 50 条会把最旧的
     * 挤掉，而收藏是用户一条条挑出来的，不能因为后来复制了几十段东西就被连带清掉。
     * 顺序也各管各的（见 ClipboardHistory 的说明）。
     */
    private static final String FILE_CLIPBOARD_FAVORITES = "clipboard-favorites.txt";

    private static final String PREFS = "settings";
    private static final String KEY_FUZZY = "fuzzy";
    private static final String KEY_DARK = "dark";
    private static final String KEY_KEYBOARD_HEIGHT = "keyboardHeight";
    /** 高低不对称：滑块位置，-1 最左、0 平直、1 最右。 */
    private static final String KEY_TILT_SHIFT = "tiltShift";
    private static final String KEY_SUGGEST = "suggest";
    /**
     * 是否让模型参与候选排序。
     *
     * <p>默认开。关掉之后只走词库查表和组合拼接，候选就是"拼音索引 + 字频"，
     * 不再有模型解码出来的整句候选，也不再有模型重排。设置里能关是为了让用户
     * 在模型效果不如预期时能退回纯词库，而不是被一个不好用的模型绑住。
     */
    private static final String KEY_MODEL_ENABLED = "modelEnabled";
    /** 排序方案：true = 文字链，false = 神经模型。 */
    private static final String KEY_BIGRAM_RANKING = "bigramRanking";
    /** 候选重排器（模型给全序）。默认关，见 setRerank 的说明。 */
    private static final String KEY_RERANK = "candidateRerank";
    /**
     * 横屏方案一：半屏（默认）还是全屏。
     *
     * 全屏走的是系统的 fullscreen 模式：IME 窗口铺满整屏，上半是系统的提取输入框、
     * 下半是键盘。半屏就是平常那样，键盘占下面一截，上面的输入框照常看得见。
     */
    private static final String KEY_LANDSCAPE_FULLSCREEN = "landscapeFullscreen";
    /** 横屏方案二：键盘铺满整个宽度，还是拆到左右两边（左右拇指各管一半）。 */
    private static final String KEY_LANDSCAPE_SPLIT = "landscapeSplit";
    /** 横屏方案三：悬浮键盘。键盘收成一块圆角面板浮在应用上面，不带底部那条修饰键。 */
    private static final String KEY_LANDSCAPE_FLOAT = "landscapeFloat";

    /**
     * 悬浮键盘四周那层底色。
     *
     * 输入法窗口永远是贴在屏幕底部的（系统的窗口类型就是这样），做不出"拖到任意
     * 位置"的自由窗口 —— 那要 SYSTEM_ALERT_WINDOW 悬浮窗权限。所以"悬浮"是**观感**
     * 上做出来的：整块界面缩进一圈、四周铺一层暗色，键盘本身带圆角，看上去就是
     * 一块浮在应用上面的面板。
     */
    private static final int FLOAT_SCRIM = 0x73000000;

    /**
     * 顶上那一条的高度。
     *
     * 候选栏、工具排、面板标题共用这一条：从左到右依次是"拼音串 / 面板标题、
     * 候选区、工具排、状态"。面板打开时这条只剩"面板标题 + 返回键盘"，
     * 高度**不跟着变** —— 所以它和候选条永远是同一个高度，切换面板时那一行不跳。
     */
    private static final int BAR_HEIGHT_DP = 37;

    /**
     * 拼音浮动条的高度。
     *
     * 取的是**压缩前**那一行（46dp）的 2/5。它不再占输入法窗口的高度 —— 见
     * {@link #composingPopup}：拼音长了、折行了，窗口一点都不动。
     */
    private static final int COMPOSING_HEIGHT_DP = 18;

    /**
     * 拼音条最多折几行。
     *
     * 折行会让它朝屏幕上方长高 —— 这是能接受的，因为它浮在窗口外面，
     * 不影响输入法窗口的高度。但也不能由着它长：打一整句四十个字母的拼音，
     * 不封顶就会盖掉小半个屏幕。
     */
    private static final int COMPOSING_MAX_LINES = 3;

    /** 键盘区当前摆的是哪一块。 */
    private static final int PANEL_KEYBOARD = 0;
    private static final int PANEL_SETTINGS = 1;
    private static final int PANEL_CURSOR = 2;
    private static final int PANEL_CLIPBOARD = 3;
    private static final int PANEL_EMOJI = 4;
    private static final int PANEL_KAOMOJI = 5;

    /** 候选栏上给实际候选词打的标记，用来和工具按钮区分开。 */
    private static final String TAG_CANDIDATE = "candidate";
    /** 候选栏上给联想词打的标记。 */
    private static final String TAG_SUGGESTION = "suggestion";

    private static final int MOD_CTRL = 0;
    private static final int MOD_ALT = 1;
    private static final int MOD_SHIFT = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());


    /**
     * 候选计算跑在这个线程上。
     *
     * <p>打一长串拼音时，每按一个字母都要跑一次完整前向：3 句上文 + 整串拼音
     * 一起过 3 层注意力。桌面实测 17~66 毫秒，手机上还要再乘几倍 —— 压在主线程上
     * 就是打字卡。挪到后台之后，按键本身立刻响应，候选算好再画。
     *
     * <p>单个线程就够：同一时刻只有"最新那一串拼音"有意义，中间那些输入的结果
     * 算出来也没人要（见 {@link #scheduleCandidates}）。
     */
    private java.util.concurrent.ExecutorService candidateExecutor;
    /**
     * 候选计算的互斥锁。
     *
     * <p>引擎不是线程安全的（候选缓存在里面），而 {@link #flushCandidates} 会在
     * 主线程上再算一遍。两边必须串行。
     */
    private final Object candidateLock = new Object();
    /**
     * 输入的代次。
     *
     * <p>每次拼音变化就加一。后台算完一对代次，发现又变了就整份丢掉 —— 否则
     * 用户已经多打了两个字，屏幕上却刷出一批基于旧输入的候选。
     */
    private volatile int candidateGeneration;
    /** 还没算完的那串拼音；{@code null} 表示没有待办。 */
    private String pendingCandidateInput;
    private int pendingCandidateGeneration;

    /**
     * 真正开算了几次（每次在后台线程里算之前加一）。
     *
     * <p>测试用它判断"打字过程中到底有没有算"：光看待办在不在不够 ——
     * 立刻排后台也会把待办挂着，那个标志分不出"推迟了"和"马上算了"。
     */
    private int candidateComputations;
    private final Runnable saveTask = this::saveNow;

    /** 按住方向键多久开始连发、连发间隔多少毫秒。 */
    private static final long REPEAT_DELAY_MS = 380;
    private static final long REPEAT_INTERVAL_MS = 55;

    /** 当前正在连发的那个键（同一时刻只允许一个，见 {@link RepeatTouch}）。 */
    private RepeatTouch activeRepeat;

    /** 自己留一份剪贴板历史 —— 系统的只记最近一次。 */
    private final ClipboardHistory clipboardHistory = new ClipboardHistory();

    /**
     * 当前活着的引擎。设置页要清空学习数据时得直接够到它，
     * 否则内存里那份旧数据会在下一次落盘时把删掉的文件又写回来。
     */
    private static WeakReference<ImeEngine> activeEngine = new WeakReference<>(null);

    public static ImeEngine activeEngine() {
        return activeEngine.get();
    }

    /**
     * 当前活着的输入法服务。
     *
     * 剪贴板编辑界面要在大老远的另一个窗口里把改好的内容交回来。它和服务在
     * **同一个进程**（同一个 APK，没写 android:process），所以一条静态引用就够，
     * 不用广播；而且服务不是 Activity，`startActivityForResult` 那套回调本来
     * 也拿不到。用弱引用是为了不给服务续命 —— 界面还开着而服务已经被系统回收时，
     * 拿到的就是 null，那边保存时判断一下就行。
     */
    private static WeakReference<PinyinInputMethod> activeService = new WeakReference<>(null);

    static PinyinInputMethod activeService() {
        return activeService.get();
    }

    /**
     * 设置页改完开关后叫一下：正在跑的输入法立刻按新设置重来，**不用切换输入法**。
     *
     * 以前这几个开关是 {@code onCreate} 里读一次的，改完得切走再切回来才生效 ——
     * 用户明确说不要那样。没有活着的输入法时什么也不做，下次启动自然会读到新设置。
     */
    static void applyLiveSettings() {
        PinyinInputMethod ime = activeService();
        if (ime != null) {
            ime.reloadSettings();
        }
    }

    /** 重读那几个能在运行中切换的开关，并马上应用。 */
    private void reloadSettings() {
        SharedPreferences prefs = prefs();
        modelEnabled = prefs.getBoolean(KEY_MODEL_ENABLED, true);
        bigramRanking = prefs.getBoolean(KEY_BIGRAM_RANKING, false);
        rerankEnabled = prefs.getBoolean(KEY_RERANK, false);
        ImeEngine current = engine;
        if (current == null) {
            // 引擎还在后台加载，它加载时读的就是刚存下去的值
            return;
        }
        current.setModelEnabled(modelEnabled);
        current.setBigramRanking(bigramRanking);
        applyRerank(current);
        refreshCandidates();
    }

    /**
     * 按开关挂上或摘掉候选重排器。
     *
     * 模型文件是启动时**按开关决定挂不挂**的，所以运行中打开开关得当场读一次；
     * 读文件放在候选线程上，读完回主线程挂上，别让设置页卡一下。
     */
    private void applyRerank(ImeEngine target) {
        if (!rerankEnabled) {
            target.attachCandidateReranker(null);
            return;
        }
        if (target.candidateReranker() != null) {
            return;
        }
        candidateExecutor().execute(() -> {
            com.dsh.pinyin.engine.ScorerReranker loaded = null;
            try (InputStream in = getAssets().open("scorer.model")) {
                com.dsh.pinyin.engine.Vocabulary vocab =
                        com.dsh.pinyin.engine.Vocabulary.build(loadFactoryDict());
                com.dsh.pinyin.engine.PinyinDict dict = loadFactoryDict();
                loaded = com.dsh.pinyin.engine.ScorerReranker.load(in, vocab, dict);
            } catch (Exception e) {
                Log.w(TAG, "候选打分器加载失败，不重排", e);
            }
            final com.dsh.pinyin.engine.ScorerReranker ready = loaded;
            handler.post(() -> {
                if (ready != null && engine == target && rerankEnabled) {
                    target.attachScorerReranker(ready);
                    refreshCandidates();
                }
            });
        });
    }

    private ImeEngine engine;
    private boolean engineReady;
    private String loadError;

    private ImeTheme theme = ImeTheme.of(ImeTheme.LIGHT);
    private float keyboardHeight = KeyboardMetrics.scaleForStep(KeyboardMetrics.DEFAULT_STEP);
    /** 高低不对称滑块位置：-1 最左、0 平直、1 最右。 */
    private float tiltShift;

    private LinearLayout rootView;
    private LinearLayout topBar;
    private LinearLayout keyboardArea;
    private KeyboardView keyboard;
    private TextView composingView;
    /**
     * 拼音浮动条所在的弹层。
     *
     * 它**不是**根布局的子 View —— 这是这个字段存在的全部理由。早先拼音条是
     * 根布局里的一行，有它没它输入法窗口的高度差一行：一敲字母窗口就长高、
     * 拼音上屏窗口又缩回去，宿主应用的输入框跟着上下跳一次。做成弹层之后，
     * 输入法窗口的高度由候选栏（{@link #BAR_HEIGHT_DP}）+ 键盘 + 底部条决定，
     * 跟拼音有没有、有多长完全无关。
     */
    private PopupWindow composingPopup;
    /**
     * 拼音浮层此刻该不该露着。
     *
     * 跟 {@code composingPopup.isShowing()} 不是一回事：这里记的是**意图**，
     * 而弹层真正显示还得等候选栏挂到窗口上（{@code getWindowToken()} 非空）。
     * 单元测试跑在没有真实窗口的环境里，只能断言这个意图；实际弹出由真机验证。
     */
    private boolean composingShown;
    /**
     * 浮层宽度重新量过几次。
     *
     * 这个计数器存在的唯一目的是让"每次刷新都重新量宽度"这条可测。宽度值本身在
     * 单元测试里量不准 —— Robolectric 没有真实字体，`measureText` 恒返回 0，
     * 算出来的永远是兜底宽度，看不出变没变。"有没有重新量"才是那个 bug 的根因：
     * 第一版只改文字不重新量，宽度就停在第 1 个字母上。
     */
    private int composingMeasureCount;
    /**
     * 面板打开时顶栏左边那个标题。
     *
     * 它取代了原来长在面板内部的那一行标题（设置 / 剪贴板各顶一行，占掉 34dp 还不
     * 跟顶栏对齐）。现在标题跟着"返回键盘"走，一起待在候选栏那一条上。
     */
    private TextView panelTitleView;
    private LinearLayout candidateBar;
    private HorizontalScrollView candidateScroll;
    /** 候选栏右边那一排工具按钮。它不跟着候选一起滚动，位置是固定的。 */
    private LinearLayout toolBar;
    private TextView statusView;
    private LinearLayout modifierBar;
    /**
     * 三个粘滞修饰键。类型是 {@link ModifierKeyView} 而不是普通的 TextView ——
     * "持续长按"那个小圆点画在键的**右上角**，它不是文字的附属物，是键自己的一部分
     * （见那个类的说明）。
     */
    private ModifierKeyView ctrlKeyView;
    private ModifierKeyView altKeyView;
    private ModifierKeyView shiftKeyView;
    private ModifierKeyView clipboardKeyView;
    /** 底部那一条最右边那个"粘贴"键。作用在输入框上，和剪贴板面板里那个同义。 */
    private ModifierKeyView pasteKeyView;
    /**
     * 符号页时代替 Alt / Shift 的两个表情入口（**Ctrl 不动**，见
     * {@link #refreshModifierKeys}）。
     *
     * 这几个键都常驻在修饰键条里，靠 {@link #refreshModifierKeys} 按当前键盘页
     * 切换显示哪一批 —— 换视图比重建控件省事，也不会把"点亮"状态搞丢。
     */
    private ModifierKeyView emojiKeyView;
    private ModifierKeyView kaomojiKeyView;

    /**
     * 替换浮层：两个输入框（查找 / 替换为）加底下那排 返回、替换。
     *
     * 和拼音浮动条一样挂在 {@link PopupWindow} 上，**不进根布局** —— 两个输入框
     * 里的字还得靠下面那个键盘打进去，键盘一挡住就没法用了；而插进根布局又会让
     * 输入法窗口变高一条。
     */
    private PopupWindow replacePopup;
    private EditText replaceFindBox;
    private EditText replaceWithBox;
    /** 查找框里右边那个匹配数量（压在框里面，见 {@link #refreshReplaceMatchCount}）。 */
    private TextView replaceFindCount;
    private TextView replaceDoButton;
    /**
     * 现在往哪个框里塞字。
     *
     * 输入法窗口里的 EditText 不能真的去连 InputConnection（见
     * {@link #newReplaceBox}），所以"谁在接收输入"这件事只能自己记着。
     */
    private EditText replaceActiveBox;
    /**
     * 替换浮层此刻该不该露着。
     *
     * 跟拼音条那个 {@code composingShown} 是一个道理：记的是**意图**，不是
     * {@code replacePopup.isShowing()} —— 弹层真显示还得等候选栏挂到窗口上，
     * 而单元测试跑在没有真实窗口的环境里。键盘的字往哪儿走，看的就是这个。
     */
    private boolean replaceShown;
    /**
     * 打开浮层的那一刻输入框里有没有选中内容。
     *
     * 它是"替换"按钮能不能点的唯一依据：**选区就是这次替换的范围**，没有选中就没有
     * 范围可谈，按钮只能是灰的。这个状态在开浮层时定下来，之后不再变 —— 浮层虽然
     * 只占候选栏上方那一条，但用户要改的范围是他在打开浮层之前划好的。
     */
    private boolean replaceAllowed;
    /**
     * 这次替换的范围：打开浮层那一刻选中的文字，原样存一份。
     *
     * 存下来而不是每次现问，是为了让"匹配数量"和"替换按钮能不能点"看的是同一块
     * 地方 —— 现问的话，用户在浮层开着的时候又去点了点原文，数字和按钮就会各说各话。
     */
    private String replaceScope = "";

    /**
     * 剪贴板面板现在看的是收藏还是历史。
     *
     * 它只影响**这一个面板显示哪一份名单**（见 {@link #buildClipboardPanel}）：切到收藏时
     * 面板还是那个面板、位置还是那个位置，只是列表内容换了，标题栏上那个按钮也跟着
     * 从「收藏」变成「收起收藏」。不做成"另一个面板"，是因为剪贴板的复制/粘贴按钮、
     * 粘贴行为两边完全一样，没必要复制一套。
     */
    private boolean clipboardShowingFavorites;

    /**
     * 剪贴板面板里当前摆着的那些条目 View，按显示顺序。
     *
     * 只在 {@link #buildClipboardPanel} 里填一次。留着是为了让测试能"长按第几条"——
     * 面板是每次重建的，从外面按 tag 找不稳（同 tag 的有一堆），自己记一份最直接。
     */
    private final List<View> clipboardItemViews = new ArrayList<>();

    /** 长按条目浮出来的那个小菜单（收藏 / 编辑 / 置顶）。 */
    private PopupWindow clipboardMenu;
    /** 长按候选词浮出来的小菜单（移除自造词 / 还原默认词频），同一时刻只会有一个。 */
    private PopupWindow candidateMenu;

    /**
     * 编辑走的是**独立的 Activity**（{@link ClipboardEditActivity}），不在这儿留状态。
     *
     * 这里原来有一整套编辑浮层（PopupWindow + 输入框 + 保存按钮 + 一份"正在编辑的
     * 原文"）。用户退回来的原因是浮层里自绘的光标点不了、换不了位置 —— 输入法窗口
     * 里造不出系统光标，只能自己画一条，而自己画的那条不响应点击。剪贴板里的内容
     * 常常要改中间某处，这条不能忍，所以整个搬到 Activity 里去了。
     */

    private int activePanel = PANEL_KEYBOARD;

    /**
     * 现在是不是横屏。横屏那三种方案、拆不拆、悬浮按钮都看它。
     *
     * 在 onCreate 里读一次，之后靠 onConfigurationChanged 更新 —— 每个触摸事件里
     * 都去问 Configuration 是白花钱。
     */
    private boolean landscape;
    /** 横屏方案一：全屏（上半输入框、下半键盘）。默认半屏。 */
    private boolean landscapeFullscreen;
    /** 横屏方案二：键盘拆到左右两边。默认铺满。 */
    private boolean landscapeSplit;
    /** 横屏方案三：悬浮键盘。默认不悬浮。 */
    private boolean landscapeFloat;

    /** 三个粘滞修饰键。点亮之后按下一个字母，发出去的是组合键。 */
    private boolean ctrlSticky;
    private boolean altSticky;
    private boolean shiftSticky;
    /**
     * 三个修饰键的"持续长按"状态（上滑切换）。
     *
     * 和 {@link #ctrlSticky} 那组是**两回事**，这是这块唯一的复杂点：
     *
     *   点亮（点一下）  用完就灭 —— 按一个字母发一次组合键，然后自己复位
     *   持续（上滑）    一直有效，按多少字母都带着它，直到再上滑一次解除
     *
     * 两者可以互相顶掉：点亮之后再上滑就进持续；已经在持续时，**点一下就是取消它**
     * （见 {@link #toggleModifier}）—— 长按是个开关，"开"和"关"两个动作都该做得出来，
     * 只让上滑关得掉的话，用户得先想起"这个键是上滑开的"才能把它关掉。
     */
    private boolean ctrlLocked;
    private boolean altLocked;
    private boolean shiftLocked;
    /**
     * 候选条横向拖动的判定阈值（像素）：手指横着挪过这么多才算"滑动光标"，
     * 否则当点击。**不再是**按键上滑的阈值 —— 那个现在按按键自己的高度算
     * （见 {@link #swipeSlopFor}）。
     */
    private float swipeUpSlop;
    /** 光标面板里的"选择"：打开后方向键会按住 shift，用来划选文字。 */
    private boolean selectMode;

    private String composing = "";
    /**
     * 拼音的编辑光标位置；-1 表示"没在编辑，新字母接在末尾"。
     *
     * 用户打 `lxygwqf` 想拼「落霞与孤鹜齐飞」，而「落」在 l 开头的几百个字里
     * 排第 55 —— 一个首字母的信息量根本不够定位中低频字。与其让用户去几百个
     * 候选里翻，不如让他就地补全：**开始横向滑候选**（说明他在挑字）时，把光标
     * 移到**开头这一个音节**后面，再敲的字母就插在这里。于是 `lxygwqf` + 敲 `uo`
     * 变成 `luoxygwqf`，「落」从第 55 名升到第 15 名。
     *
     * 这个"一段"的长度按音节算（PinyinSyllables.firstSegmentLength），**不取候选
     * 吃掉几个字母**：候选吃掉的是一整个词的长度，打 `xygwqf` 时排第一的可能是一条
     * 三字简拼（x-y-g），于是光标被摆到 `xyg` 后面 —— 可 `xyg` 根本不是一个音节的
     * 读法，用户要补的只是 `x`（「霞」的声母），敲 `ia` 就该得到 `xia`。
     *
     * 选完一个字之后光标**不回到 -1**，而是跟着被吃掉的那一段往前挪，停在
     * 剩下拼音的接缝上：在 `luo|xygwqf` 上选掉「落」（吃掉 luo），编辑点就落到
     * `xygwqf` 的开头。回到 -1 是不行的 —— 下一次候选栏的滚动回调会把它重新
     * 算一遍，光标就会跳到用户没选过的位置。停在接缝上时
     * enterEditModeAtCurrentSegment() 会因为 editCursor >= 0 直接返回，位置就稳住了。
     */
    private int editCursor = -1;
    /** 下一次刷新候选栏时，无条件把候选栏的横向滚动退回开头。 */
    private boolean snapCandidateBar;
    /**
     * 候选条上手指这次滑动的方向：0 = 还没定，-1 = 向左（看后面的候选），
     * 1 = 向右（看前面的候选）。
     *
     * 方向按**手指的位移**判，不按候选条 scrollX 的增减。理由是程序自己也会把
     * 候选条滚回开头（选完词之后，见 refreshCandidates），那个动作和用户没关系，
     * 只看 scrollX 会把它误当成"往右滑了一下"。
     */
    private int candidateSwipeDir;
    /** 手指是不是还按在候选条上（按着时的滚动才算用户在滑）。 */
    private boolean candidateTouching;
    /** 手指按下时在候选条里的横坐标，用来看位移方向。 */
    private float candidateDownX;
    private boolean english;
    /**
     * 上一次 onStartInput 拿到的包名。
     *
     * 用它区分"换了应用"和"同一个应用把输入会话重启了一遍"：前者要把攒到一半的
     * 自造词作废，后者必须留着，否则有些应用里永远攒不满生效门槛。
     */
    private String lastInputPackage;
    /**
     * 正在处理一次 onStartInput。
     *
     * 这期间拼音被清空，是换输入会话带出来的，不是用户把拼音删了。onStartInput
     * 内部会调好几次 refreshComposing（showPanel 里一次、末尾一次），用"下一次
     * 跳过"那种一次性标记挡不住第二次 —— 第一次被 showPanel 用掉，末尾那次照样
     * 把引擎里攒到一半的自造词清干净。所以这里用一个覆盖整段过程的开关。
     */
    private boolean inputSessionRestarting;
    private List<ImeEngine.Candidate> currentCandidates = Collections.emptyList();
    /** 联想开关。默认开着 —— 一个中文输入法上屏之后不接着猜下一个词是说不过去的。 */
    private boolean suggestEnabled = true;
    /** 模型是否参与候选排序。关掉就退回纯词库。 */
    private boolean modelEnabled = true;
    /** 用文字链排序（设置里那个开关）。 */
    private boolean bigramRanking;
    /** 候选重排器开关。 */
    private boolean rerankEnabled;
    /** 此刻摆在候选栏上的联想词。 */
    private List<ImeEngine.Suggestion> currentSuggestions = Collections.emptyList();

    // ------------------------------------------------------------ 生命周期 ----

    @Override
    public void onCreate() {
        super.onCreate();
        // 引擎是纯 Java，打不了 logcat；重排器自检（两条路的耗时、数值误差）
        // 通过这个出口打出来，`adb logcat -s PinyinIME` 就能看到。
        CandidateReranker.setLogger(message -> Log.i(TAG, message));
        activeService = new WeakReference<>(this);
        SharedPreferences prefs = prefs();
        theme = ImeTheme.of(prefs.getBoolean(KEY_DARK, false));
        keyboardHeight = KeyboardMetrics.sanitize(
                prefs.getFloat(KEY_KEYBOARD_HEIGHT,
                        KeyboardMetrics.scaleForStep(KeyboardMetrics.DEFAULT_STEP)));
        tiltShift = prefs.getFloat(KEY_TILT_SHIFT, 0f);
        tiltShift = Math.max(-1f, Math.min(1f, tiltShift));
        suggestEnabled = prefs.getBoolean(KEY_SUGGEST, true);
        modelEnabled = prefs.getBoolean(KEY_MODEL_ENABLED, true);
        bigramRanking = prefs.getBoolean(KEY_BIGRAM_RANKING, false);
        rerankEnabled = prefs.getBoolean(KEY_RERANK, false);
        landscapeFullscreen = prefs.getBoolean(KEY_LANDSCAPE_FULLSCREEN, false);
        landscapeSplit = prefs.getBoolean(KEY_LANDSCAPE_SPLIT, false);
        landscapeFloat = prefs.getBoolean(KEY_LANDSCAPE_FLOAT, false);
        landscape = isLandscapeNow();
        loadEngineAsync();
    }

    /**
     * 系统在横竖屏切换时叫这里。
     *
     * 输入法窗口不会因为转屏被重建（服务一直活着），所以横屏那套东西必须自己在这里
     * 重新算：高度上限、拆不拆、悬浮、还有工具栏上那个只在横屏出现的悬浮按钮。
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean now = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (now == landscape) {
            return;
        }
        landscape = now;
        applyLandscapeMode();
    }

    private boolean isLandscapeNow() {
        return getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(saveTask);
        handler.removeCallbacks(candidateDebounceTask);
        if (candidateExecutor != null) {
            candidateExecutor.shutdownNow();
            candidateExecutor = null;
        }
        // 正在录音时输入法被销毁：先把麦克风松开，再把模型那 239MB 还回去。
        // 这两件事都不做的话，进程看起来退了，native 那边还攥着麦克风和几百 MB
        voiceRecorder.discard();
        hideVoicePopup();
        if (voiceRecognizer != null) {
            voiceRecognizer.release();
            voiceRecognizer = null;
        }
        dismissComposingPopup();
        saveNow();
        super.onDestroy();
    }

    /**
     * 输入法窗口被系统藏起来时，把拼音浮层一起收掉。
     *
     * 浮层是挂在输入法窗口上的子窗口，理论上父窗口一藏它也跟着藏；这一句是兜底 ——
     * 万一某个厂商的实现在这一步没把子窗口带走，屏幕上就会留下一串没主的拼音。
     * 这个方法 API 28 才有，低版本不会调到，那边的父子窗口机制本来也是可靠的。
     */
    @Override
    public void onWindowHidden() {
        // 键盘收起就是"这一轮学习结束了"：**立刻落盘**，不走那 3 秒的防抖。
        // 用户收起键盘之后多半会离开这个应用，甚至锁屏；只剩 3 秒的定时器
        // 很可能根本没机会跑到，学到的东西就丢了。
        saveNow();
        saveModelDelta();
        dismissComposingPopup();
        hideReplacePopup();
        // 语音浮层和录音也要跟着收：窗口都没了，浮层会留在屏幕上无处可去
        hideVoicePopup();
        voiceRecorder.discard();
        super.onWindowHidden();
    }

    @Override
    public View onCreateInputView() {
        rootView = new LinearLayout(this);
        rootView.setOrientation(LinearLayout.VERTICAL);
        rootView.setBackgroundColor(theme.barBackground);

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(theme.barBackground);

        // 拼音浮动条。它**不占输入法窗口的高度**，做成贴在上方的一层弹层
        // （见 {@link #composingPopup}）。
        //
        // 早先它是根布局里的一个子 View，拼音一出现整块输入法就往上长一截。
        // 而输入法窗口一变高，系统就会让宿主应用重新排版，用户正在打字的那个
        // 输入框跟着上下跳一次 —— 还是每打一个字母跳一次。拼音条只是个提示，
        // 不该有这个后果，所以它改成浮在候选栏上方、跟布局高度无关的一层。
        composingView = new TextView(this);
        // 拼音是"正在拼的字母"，不是候选词：用主色的浅底胶囊把它和下面那排黑字
        // 候选区分开。原来是一小块和候选栏同色的底、压着候选栏顶边的一条细字，
        // 看着像从上一屏漏下来的残字。
        composingView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        composingView.setTextColor(theme.accent);
        composingView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        composingView.setGravity(Gravity.CENTER);
        composingView.setPadding(dp(12), dp(4), dp(12), dp(4));
        // 折行、最多三行。**折行会让它变高，这没问题** —— 它是浮在窗口外面的
        // 一层，长高只朝屏幕上方长，输入法窗口一个像素都不动，输入框不会跟着跳。
        // （这一点和最早那版正好相反：那版它是根布局里的一行，折行就是撑高窗口。）
        composingView.setMaxLines(COMPOSING_MAX_LINES);
        composingView.setEllipsize(TextUtils.TruncateAt.START);
        composingView.setBackground(composingPill());
        // 弹层的内容 View 也得有 LayoutParams：手动 measure 它的时候要用到，
        // 没有就是一句 NullPointerException。
        composingView.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 弹层本身不在这里建。它的宽度要按文字量出来，而文字是输入过程中一直在变的，
        // 所以推迟到每次要显示的时候再建（见 showComposingPopup）——
        // PopupWindow 一旦显示，尺寸就定住了，改文字不会让它重新测量。

        // 面板标题。拼音搬走之后这一格就是它自己的了。
        panelTitleView = new TextView(this);
        panelTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        panelTitleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        panelTitleView.setTextColor(theme.barText);
        panelTitleView.setPadding(dp(16), 0, dp(6), 0);
        panelTitleView.setSingleLine(true);
        panelTitleView.setGravity(Gravity.CENTER_VERTICAL);
        panelTitleView.setVisibility(View.GONE);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusView.setTextColor(theme.barSubText);
        statusView.setPadding(dp(12), dp(6), dp(12), dp(6));
        statusView.setSingleLine(true);

        candidateBar = new LinearLayout(this);
        candidateBar.setOrientation(LinearLayout.HORIZONTAL);
        candidateBar.setGravity(Gravity.CENTER_VERTICAL);

        // 横向滑候选条有两个作用：换一屏看后面/前面的候选，以及**把拼音的光标
        // 挪到这一串的开头或末尾**，好接着补字。
        //
        // 方向按手指位移分（见 candidateSwipeDir 的说明）：
        //   向左滑（看后面的候选）→ 光标移到**第一个拼音**后面，接着补首字；
        //   向右滑（看前面的候选）→ 光标移到**整串末尾**，接着往后打。
        // 两头的语义是一致的：往哪个方向翻候选，就把光标送到那一头去。
        //
        // **跟踪挂在 dispatchTouchEvent 上，不能挂 setOnTouchListener。**
        // 挂 OnTouchListener 的版本上线过一次，两个方向全都不工作 —— 原因是
        // HorizontalScrollView 是个 ViewGroup，它的子 View（候选项就是一堆可点击的
        // TextView）会把 ACTION_DOWN 消费掉；而 ViewGroup 只有**没有任何子 View
        // 消费**时才会把事件交给自己的 OnTouchListener。于是 DOWN 收不到、
        // candidateDownX 一直是初值，方向判出来永远是"向右滑"。dispatchTouchEvent
        // 是事件进这个 View 的第一站，无论最后谁消费都一定经过这里。
        //
        // 不消费事件（super 照常返回）：滚动本身还是交给 ScrollView 做，这里只是
        // 搭个便车看方向。用 ViewTreeObserver 判 scrollX 的增减也不行 —— 程序自己
        // 也会把候选条滚回开头（选完词之后），那一下会被误认成"用户往右滑了"。
        HorizontalScrollView scroll = new HorizontalScrollView(this) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent event) {
                trackCandidateSwipe(event);
                return super.dispatchTouchEvent(event);
            }
        };
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setBackgroundColor(theme.barBackground);
        scroll.addView(candidateBar, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        candidateScroll = scroll;

        // 用户开始横向滑候选 = 他在挑字，这时候进入"补全当前这一段"的编辑模式。
        // 用 ViewTreeObserver 而不是 setOnScrollChangeListener：后者要 API 23，
        // 而这个输入法 minSdk 是 21。
        //
        // 手指按着的那种滚动已经在上面按方向处理过了，这里只兜底"没有触摸来源的
        // 滚动"（鼠标滚轮、无障碍、程序自身），行为保持改动前那样：进入编辑模式、
        // 光标停在开头这一段后面。
        scroll.getViewTreeObserver().addOnScrollChangedListener(() -> {
            if (candidateTouching) {
                return;
            }
            if (scroll.getScrollX() > 0) {
                enterEditModeAtCurrentSegment();
            }
        });

        // 工具按钮单独一排，不放进上面那个滚动区里。
        // 放一起的话，联想词一多就把它们顶到屏幕外，用户想找设置得先滑一段。
        toolBar = new LinearLayout(this);
        toolBar.setOrientation(LinearLayout.HORIZONTAL);
        toolBar.setGravity(Gravity.CENTER_VERTICAL);
        toolBar.setBackgroundColor(theme.barBackground);
        buildToolButtons();

        // 拼音条**不往 rootView 里加**。它挂在 composingPopup 上，浮在候选栏上方，
        // 这样它占不到输入法窗口一个像素的高度（见 composingPopup 的说明）。
        topBar.addView(panelTitleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        topBar.addView(scroll, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        topBar.addView(toolBar, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        topBar.addView(statusView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        rootView.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(BAR_HEIGHT_DP)));

        keyboardArea = new LinearLayout(this);
        keyboardArea.setOrientation(LinearLayout.VERTICAL);
        keyboard = new KeyboardView(this);
        keyboard.setListener(this);
        // 换页（字母 ↔ 数字符号）时把底部那三个键换掉：符号页要表情入口
        keyboard.setOnPageChanged(this::refreshModifierKeys);
        keyboard.setTheme(theme);
        keyboard.setHeightScale(keyboardHeight);
        keyboard.setTilt(tiltShift);
        keyboardArea.addView(keyboard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootView.addView(keyboardArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        modifierBar = new LinearLayout(this);
        modifierBar.setOrientation(LinearLayout.HORIZONTAL);
        modifierBar.setGravity(Gravity.CENTER_VERTICAL);
        swipeUpSlop = dp(14);
        ctrlKeyView = modifierKey("Ctrl", "modifierCtrl", MOD_CTRL);
        altKeyView = modifierKey("Alt", "modifierAlt", MOD_ALT);
        shiftKeyView = modifierKey("Shift", "modifierShift", MOD_SHIFT);
        clipboardKeyView = modifierKey("剪贴板", "clipboard", -1);
        clipboardKeyView.setOnClickListener(v -> {
            // 再点一次就关掉：剪贴板键是这一页唯一的开关，用户想收起来时
            // 伸手够到的还是同一个键 —— 让他先去顶栏找一个"返回键盘"，是白跑一趟
            if (activePanel == PANEL_CLIPBOARD) {
                showPanel(PANEL_KEYBOARD);
                return;
            }
            // 点开之前先收一次，用户刚复制的东西不会漏掉
            captureClipboard();
            showPanel(PANEL_CLIPBOARD);
        });
        // 粘贴：直接对输入框动手，和剪贴板面板 / 光标面板里那两个"粘贴"同义
        pasteKeyView = modifierKey("粘贴", "paste", -1);
        pasteKeyView.setOnClickListener(v -> contextMenu(android.R.id.paste));
        // 五个键**同宽**。剪贴板原来是 1.3 倍宽（那时只有四个键，让它多一点方便点按），
        // 加上粘贴之后五个同宽才齐整 —— 那点宽度差摆在一条上是看得出来的。
        addWithWeight(modifierBar, ctrlKeyView, 1f);
        addWithWeight(modifierBar, altKeyView, 1f);
        addWithWeight(modifierBar, shiftKeyView, 1f);
        // 符号页专用那两个：用户的要求是"符号页下方在 Ctrl 后面补上表情入口"。
        // 都常驻、默认藏起来，由 refreshModifierKeys 按键盘页切换 —— 位置紧跟在
        // Alt/Shift 后面，这样在符号页把它们藏掉之后，两个表情键正好顶上去。
        emojiKeyView = modifierKey("Emoji", "panelEmoji", -1);
        emojiKeyView.setOnClickListener(v -> showPanel(PANEL_EMOJI));
        addWithWeight(modifierBar, emojiKeyView, 1f);
        kaomojiKeyView = modifierKey("颜文字", "panelKaomoji", -1);
        kaomojiKeyView.setOnClickListener(v -> showPanel(PANEL_KAOMOJI));
        addWithWeight(modifierBar, kaomojiKeyView, 1f);
        addWithWeight(modifierBar, clipboardKeyView, 1f);
        addWithWeight(modifierBar, pasteKeyView, 1f);
        refreshModifierKeys();
        // 每个键左右留条缝，不然圆角背景会连成一条
        for (int i = 0; i < modifierBar.getChildCount(); i++) {
            View child = modifierBar.getChildAt(i);
            LinearLayout.LayoutParams params =
                    (LinearLayout.LayoutParams) child.getLayoutParams();
            params.setMargins(dp(3), dp(5), dp(3), dp(5));
            child.setLayoutParams(params);
        }
        rootView.addView(modifierBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));

        applyTheme();
        // 横屏那三种方案（高度上限、拆不拆、悬浮、悬浮按钮）在这里统一落一次
        applyLandscapeMode();
        refreshStatus();
        refreshCandidates();
        return rootView;
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        composing = "";
        currentCandidates = Collections.emptyList();
        currentSuggestions = Collections.emptyList();
        // 这一段里拼音被清空是换输入会话带出来的，不是用户把拼音删了。整个过程中
        // 会有好几次 refreshComposing（showPanel 里一次、方法末尾一次），用一个
        // 覆盖全程的开关挡住它们；换应用时该作废的那一次由下面的 engine.onComposing
        // 显式做，不走这条路。
        inputSessionRestarting = true;
        // 换了输入框就从面板退回键盘，不然用户会对着设置页发呆
        showPanel(PANEL_KEYBOARD);
        clearModifiers();
        if (keyboard != null) {
            // 上次可能停在数字页或符号页，换个输入框该从字母页重新开始
            keyboard.resetPage();
            // 中文引号左右交替的计数也跟着重来：新输入框里的第一对引号该是左引号
            keyboard.resetQuotePairing();
        }
        String packageName = attribute == null ? "" : attribute.packageName;
        if (engine != null) {
            // 换了应用才算"这一轮输入结束了"，攒到一半的自造词作废 —— 不然会拿
            // 上一个应用里选的几个字和这个应用里的拼成一个没人打过的词。
            //
            // 同一个应用内部的会话重启**不作废**，这是用户报的那个 bug 的根子：
            // 有些应用（WebView 内核的输入框、自绘编辑器）在上屏之后会把输入会话
            // 重启一次，onStartInput 于是被反复调用。原来这里把每一次都当成"用户
            // 放弃输入"，攒到一半的总是被清掉，累计次数停在 1，永远到不了生效门槛
            // （见 UserDictionary.MIN_COUNT）—— 用户看到的就是"这些应用里怎么打
            // 都建不出词"，而别的应用正常。
            if (!packageName.equals(lastInputPackage)) {
                engine.onComposing("");
            }
            lastInputPackage = packageName;
            engine.setPackage(packageName);
            syncPrecedingText();
        }
        // 下面 refreshComposing 会带着"拼音现在空了"去通知引擎。这一次清空是换输入
        // 会话带出来的，不是用户把拼音删了，免死牌在方法开头就挂好了。
        captureClipboard();
        refreshComposing();
        refreshCandidates();
        // 会话重启这一段过完了，之后的拼音清空才重新算"用户放弃输入"
        inputSessionRestarting = false;
    }

    @Override
    public void onFinishInput() {
        handler.removeCallbacks(saveTask);
        saveNow();
        // 切到别的输入法也算"这一轮结束"，学到的东西得跟着落盘
        saveModelDelta();
        super.onFinishInput();
    }

    /**
     * 输入法窗口重新露出来的时候。
     *
     * <p>唯一要管的事：从「添加颜文字」那个界面回来之后，面板上还是旧内容 ——
     * 那个界面把数据写进了 EmojiStore 然后自己关掉，不会往回传结果。
     * 这里整块重铺一次，新加的东西才看得见。
     */
    @Override
    public void onWindowShown() {
        super.onWindowShown();
        if (activePanel == PANEL_KAOMOJI) {
            showPanel(activePanel);
        }
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        // 全屏（上半输入框、下半键盘）是横屏的一个可选方案，在设置里切换。
        // 竖屏一律不要：竖屏本来就够高，全屏只会把候选栏顶掉。
        return landscape && landscapeFullscreen;
    }

    /**
     * 外接实体键盘（平板、蓝牙键盘）走这条路。
     * 处理不了的交回给系统，免得把音量键、返回键这类也吞掉。
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            onLetter((char) ('a' + keyCode - KeyEvent.KEYCODE_A));
            return true;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DEL:
                onBackspace();
                return true;
            case KeyEvent.KEYCODE_SPACE:
                onSpace();
                return true;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                onEnter();
                return true;
            case KeyEvent.KEYCODE_ESCAPE:
                // 按 ESC 放弃当前这次拼音；没在拼就把面板收回键盘
                if (!composing.isEmpty()) {
                    composing = "";
                    refreshComposing();
                    refreshCandidates();
                    return true;
                }
                if (activePanel != PANEL_KEYBOARD) {
                    showPanel(PANEL_KEYBOARD);
                    return true;
                }
                return super.onKeyDown(keyCode, event);
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    // ------------------------------------------------------------ 引擎 ----

    private void loadEngineAsync() {
        new Thread(() -> {
            ImeEngine created = null;
            String failure = null;
            try {
                try (InputStream dictIn = getAssets().open("pinyin.dict");
                     InputStream englishIn = openEnglishInput()) {
                    created = ImeEngine.create(dictIn, openModelInput(), englishIn,
                            readFuzzySetting());
                }
            } catch (Exception modelProblem) {
                // 模型文件坏了、或者和词库对不上（改过词库没重训），绝不能因此
                // 让整个输入法不可用 —— 候选本来就是词库给的，模型只负责排序，
                // 没有模型照样能打字，只是顺序差一点。
                Log.w(TAG, "模型加载失败，退回纯词频排序继续跑", modelProblem);
                try {
                    try (InputStream dictIn = getAssets().open("pinyin.dict");
                         InputStream englishIn = openEnglishInput()) {
                        // 先试一次**出厂模型**再放弃：上面失败的很可能是在线学出来的
                        // 那一份（写到一半被杀、或者词库换了导致校验不过），而出厂那份
                        // 是随包发的、不会坏。真不行才退回纯词频。
                        created = ImeEngine.create(dictIn, openFactoryModel(), englishIn,
                                readFuzzySetting());
                    }
                } catch (Exception fatal) {
                    failure = fatal.getMessage() == null
                            ? fatal.getClass().getSimpleName() : fatal.getMessage();
                    Log.e(TAG, "连词库都加载不了", fatal);
                }
            }

            if (created != null) {
                try {
                    restoreLearning(created);
                } catch (Exception e) {
                    // 学习数据读不回来不该拖累打字，干净从头开始就是了
                    Log.w(TAG, "恢复学习数据失败，忽略", e);
                }
                // 带拼音的模型（pinyin-py.model）已经拿掉了：它是"用模型生成候选"
                // 的那条路，一次整串前向桌面 30~94 毫秒、包体 26MB，而用户要的是
                // 算法出候选、模型只排序。现在解码退回旧的字格解码（用 pinyin.model
                // 打分），排序与联想仍然走 pinyin.model。
                //
                // 设置里关掉模型的话，引擎从一开始就别跑解码
                created.setModelEnabled(modelEnabled);
                try {
                    loadDomainWords(created);
                } catch (Exception e) {
                    // 领域词表读不出来也只是少了几个专业词，不影响正常打字
                    Log.w(TAG, "领域词表加载失败，忽略", e);
                }
                loadModelDelta(created);
                // 文字链：和神经模型二选一，由设置页那个开关决定。
                try {
                    loadBigram(created);
                } catch (Exception e) {
                    Log.w(TAG, "文字链加载失败，忽略", e);
                }
                created.setBigramRanking(bigramRanking);
                // 候选重排器：**默认不挂**。
                //
                // 实测（engine/build/char-coverage-report.txt，1992 个字、无上下文）：
                // 不挂时前 20 覆盖率 98.9%、第 1 37.4%；挂上并让它给全序之后掉到
                // 前 20 69.1%、第 1 29.1% —— 它训练时只看候选词之间的相对次序，
                // 对"单字/常用字"基本没有判断力，反而把常用字挤到后面。
                // 所以留成开关，默认关；开了之后它给的是全序（不再重复前五）。
                if (rerankEnabled) {
                    try {
                        loadCandidateReranker(created);
                    } catch (Exception e) {
                        Log.w(TAG, "候选重排器加载失败，不重排", e);
                    }
                }
            }

            final ImeEngine ready = created;
            final String error = failure;
            handler.post(() -> {
                if (ready != null) {
                    engine = ready;
                    activeEngine = new WeakReference<>(ready);
                    engineReady = true;
                } else {
                    loadError = error == null ? "未知错误" : error;
                }
                refreshStatus();
                refreshCandidates();
            });
        }, "ime-engine-load").start();
    }

    /**
     * 模型权重。**永远读出厂的 assets 那份**，在线学到的内容另外用一个增量文件
     * 覆盖上来（见 {@link #loadModelDelta}）。
     *
     * <p>1.0.84 起是在线学习后整份重写私有目录里的模型，代价是每次上屏之后要写
     * 17.1 MB，而真正改动的只有输出矩阵里的一行（832 字节）。现在改成增量：
     * 出厂权重只读、不可能被写坏，学到的内容单独一份，用户清掉它就等于忘掉。
     */
    private InputStream openModelInput() {
        return openFactoryModel();
    }

    /**
     * 把在线学到的输出层行覆盖到出厂模型上。
     *
     * <p>文件不存在、版本不对、写到一半坏掉，都只当作"什么都没学过"——
     * 学到的排序偏好坏了不该让输入法起不来。
     */
    private void loadModelDelta(ImeEngine target) {
        File delta = new File(getFilesDir(), FILE_MODEL_DELTA);
        if (!delta.isFile()) {
            return;
        }
        try (InputStream in = new FileInputStream(delta)) {
            int applied = OnlineModelStore.load(target.ranker(), in);
            Log.i(TAG, "在线学习的增量已覆盖 " + applied + " 行");
        } catch (IOException e) {
            Log.w(TAG, "增量模型读不出来，用出厂权重", e);
        }
    }

    /**
     * 加载文字链（{@code bigram.model}，约 505KB）。
     *
     * <p>和神经模型是二选一的排序方案，开关在设置页。读不出来就当没有 ——
     * 那边会退回神经模型。
     */
    private void loadBigram(ImeEngine target) {
        try (InputStream in = getAssets().open("bigram.model")) {
            target.attachBigram(BigramModel.load(in));
            Log.i(TAG, "文字链已挂载");
        } catch (java.io.FileNotFoundException e) {
            Log.i(TAG, "没有随包的文字链");
        } catch (IOException e) {
            Log.w(TAG, "文字链读不出来", e);
        }
    }

    /**
     * 加载候选重排器（{@code reranker.model}，fp16 约 5.8MB）。
     *
     * <p>它只做一件事：把第 6 位之后的候选按上下文重排。前五个由算法定，
     * 一条都不动。权重文件读不出来就当作不重排，不影响打字。
     */
    private void loadCandidateReranker(ImeEngine target) {
        try (InputStream in = getAssets().open("scorer.model")) {
            com.dsh.pinyin.engine.PinyinDict dict = loadFactoryDict();
            target.attachScorerReranker(com.dsh.pinyin.engine.ScorerReranker.load(
                    in, com.dsh.pinyin.engine.Vocabulary.build(dict), dict));
            Log.i(TAG, "候选打分器已挂载");
        } catch (java.io.FileNotFoundException e) {
            Log.i(TAG, "没有随包的打分器，不重排");
        } catch (IOException e) {
            Log.w(TAG, "打分器读不出来，不重排", e);
        }
    }

    /** 读随包的词库（打分器要用它把字映射到字表下标、查注音）。 */
    private com.dsh.pinyin.engine.PinyinDict loadFactoryDict() throws IOException {
        try (InputStream in = getAssets().open("pinyin.dict")) {
            return com.dsh.pinyin.engine.PinyinDict.load(in);
        }
    }

    /** assets 里那份出厂模型。没有它也能跑，引擎会退回纯词频排序。 */    private InputStream openFactoryModel() {
        try {
            return getAssets().open("pinyin.model");
        } catch (IOException e) {
            Log.w(TAG, "没有内置模型，从零开始学", e);
            return null;
        }
    }

    /**
     * 英文候选词表。没有它也照样能跑 —— 只是打 `python`、`dsh` 这些词的时候
     * 没有英文候选，中文那一套不受影响。
     */
    private InputStream openEnglishInput() {
        try {
            return getAssets().open("english-words.txt");
        } catch (IOException e) {
            Log.w(TAG, "没有英文词表，英文候选这一路关掉", e);
            return null;
        }
    }

    private boolean readFuzzySetting() {
        return prefs().getBoolean(KEY_FUZZY, true);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    /**
     * 把随包发的领域词表注入音节树。
     *
     * <p>它不进 pinyin.dict：那个文件一改，模型按单字词频算的 vocabHash 就对不上，
     * 模型会拒绝加载。领域词全是多字词条，走运行时注入既能被简拼命中，也不用重训。
     */

    private void loadDomainWords(ImeEngine target) throws IOException {
        try (Reader reader = new InputStreamReader(
                getAssets().open("domain-words.txt"), "UTF-8")) {
            int count = target.importDomainWords(reader);
            Log.i(TAG, "领域词表已注入 " + count + " 条");
        }
    }

    private void restoreLearning(ImeEngine target) {
        File learning = new File(getFilesDir(), FILE_LEARNING);
        if (learning.exists()) {
            try (Reader in = new InputStreamReader(new FileInputStream(learning), "UTF-8")) {
                target.learning().load(in);
            } catch (IOException e) {
                Log.w(TAG, "学习数据读取失败，忽略", e);
            }
        }
        File apps = new File(getFilesDir(), FILE_APPS);
        if (apps.exists()) {
            Map<String, Integer> slots = new HashMap<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(apps), "UTF-8"))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab <= 0) {
                        continue;
                    }
                    try {
                        slots.put(line.substring(tab + 1), Integer.parseInt(line.substring(0, tab)));
                    } catch (NumberFormatException ignore) {
                        // 单行脏数据不该拖垮整个恢复过程
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "应用槽位读取失败，忽略", e);
            }
            target.appSlots().restore(slots);
        }
        File userWords = new File(getFilesDir(), FILE_USER_DICT);
        if (userWords.exists()) {
            try (Reader in = new InputStreamReader(new FileInputStream(userWords), "UTF-8")) {
                target.importUserDictionary(in);
            } catch (IOException e) {
                Log.w(TAG, "用户词库读取失败，忽略", e);
            }
        }
        File clipboard = new File(getFilesDir(), FILE_CLIPBOARD);
        if (clipboard.exists()) {
            try (Reader in = new InputStreamReader(new FileInputStream(clipboard), "UTF-8")) {
                clipboardHistory.load(in);
            } catch (IOException e) {
                Log.w(TAG, "剪贴板历史读取失败，忽略", e);
            }
        }
        File favorites = new File(getFilesDir(), FILE_CLIPBOARD_FAVORITES);
        if (favorites.exists()) {
            try (Reader in = new InputStreamReader(new FileInputStream(favorites), "UTF-8")) {
                clipboardHistory.loadFavorites(in);
            } catch (IOException e) {
                Log.w(TAG, "剪贴板收藏读取失败，忽略", e);
            }
        }
        target.markClean();
    }

    /** 把学习数据写盘。已经在后台线程里，不会卡住键盘。 */
    private void saveNow() {
        final ImeEngine target = engine;
        if (target == null) {
            return;
        }
        final File learningFile = new File(getFilesDir(), FILE_LEARNING);
        final File appsFile = new File(getFilesDir(), FILE_APPS);
        final File userDictFile = new File(getFilesDir(), FILE_USER_DICT);
        final File clipboardFile = new File(getFilesDir(), FILE_CLIPBOARD);
        final File favoritesFile = new File(getFilesDir(), FILE_CLIPBOARD_FAVORITES);
        final AppSlots slots = target.appSlots();
        new Thread(() -> {
            // 这里原先有一句 synchronized (target)，注释写着"在线训练发生在主线程，
            // 落盘时和它互斥一下，避免读到改了一半的权重"。那句话是**假的**：全项目
            // 只有这一处 synchronized，没有任何一个写入方去拿这把锁，它连一次互斥
            // 都没产生过（见 PROGRESS.md）。
            //
            // 模型权重现在**要**写在这里了：1.0.84 把嵌入与输出解绑，在线学习只更新
            // 输出矩阵的那几行，所以模型不再是只读的，学到的东西得存下来。
            // 出厂那份在 assets 里改不了，这里写的是同目录下的副本。
            //
            // 真正要存的是下面这几份"按词统计"的数据：它们和主线程的写入是**结构性**
            // 冲突，遍历到一半被改就会抛 ConcurrentModificationException（1.0.73 的
            // 真机崩溃）。那些集合已经换成允许并发遍历的实现，见 UserDictionary、
            // LearningStore、ClipboardHistory 三处的说明。
            if (!target.isDirty()) {
                return;
            }
            try {
                try (Writer writer = new OutputStreamWriter(
                        new FileOutputStream(learningFile), "UTF-8")) {
                    target.learning().save(writer);
                }
                try (PrintWriter writer = new PrintWriter(new OutputStreamWriter(
                        new FileOutputStream(appsFile), "UTF-8"))) {
                    for (Map.Entry<String, Integer> entry : slots.snapshot().entrySet()) {
                        writer.println(entry.getValue() + "\t" + entry.getKey());
                    }
                }
                try (Writer writer = new OutputStreamWriter(
                        new FileOutputStream(userDictFile), "UTF-8")) {
                    target.userDictionary().save(writer);
                }
                try (Writer writer = new OutputStreamWriter(
                        new FileOutputStream(clipboardFile), "UTF-8")) {
                    clipboardHistory.save(writer);
                }
                try (Writer writer = new OutputStreamWriter(
                        new FileOutputStream(favoritesFile), "UTF-8")) {
                    clipboardHistory.saveFavorites(writer);
                }
                target.markClean();
            } catch (IOException e) {
                Log.w(TAG, "学习数据保存失败", e);
            }
        }, "ime-engine-save").start();
    }

    /**
     * 把在线学到的模型改动写盘。**只在收起键盘时调用。**
     *
     * <p>为什么不跟着那 3 秒防抖一起存：模型这一份是"越用越懂你的输入习惯"的
     * 全部成果，每次上屏都会动到它，但真正变动的只有输出矩阵里的一行 832 字节。
     * 用户给的口径是"收起键盘时才保存"—— 那时写一次，量小、不丢、也不打扰打字。
     *
     * <p>写法和原来一样绕一步临时文件再改名：写到一半被杀会留下半截文件，
     * 下次启动读到它就完蛋了。改名在同一个目录里是原子的。
     */


    private void saveModelDelta() {
        final ImeEngine target = engine;
        if (target == null) {
            return;
        }
        final File file = new File(getFilesDir(), FILE_MODEL_DELTA);
        new Thread(() -> {
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            try {
                int rows;
                try (OutputStream out = new FileOutputStream(tmp)) {
                    rows = target.saveOnlineDelta(out);
                }
                if (rows == 0) {
                    // 没有改动就不动磁盘：删掉临时文件，别留下一个空壳
                    if (tmp.exists() && !tmp.delete()) {
                        Log.w(TAG, "空增量文件删不掉，忽略");
                    }
                    return;
                }
                if (!tmp.renameTo(file)) {
                    Log.w(TAG, "增量改名失败，这次不存");
                } else {
                    Log.i(TAG, "在线学习增量已保存 " + rows + " 行");
                }
            } catch (IOException e) {
                Log.w(TAG, "在线学习增量保存失败", e);
            }
        }, "ime-online-save").start();
    }

    private void scheduleSave() {
        handler.removeCallbacks(saveTask);
        handler.postDelayed(saveTask, SAVE_DELAY_MS);
    }

    // ------------------------------------------------------------ 界面 ----

    private void refreshStatus() {
        if (statusView == null) {
            return;
        }
        if (loadError != null) {
            statusView.setText("引擎加载失败：" + loadError);
            statusView.setVisibility(View.VISIBLE);
        } else if (!engineReady) {
            statusView.setText("词库加载中…");
            statusView.setVisibility(View.VISIBLE);
        } else {
            statusView.setText("");
            // 一定要 GONE，不能只是把文字清空：空着的 TextView 照样占宽度，
            // 会把旁边那一排工具按钮挤窄，六个图标就散不开了
            statusView.setVisibility(View.GONE);
        }
    }

    private void refreshComposing() {
        // 拼音被清空 = 这一次输入结束了。自造词按"一次输入"聚合，引擎得知道
        // 这个边界：用户把剩下的拼音删掉重打时，攒到一半的内容要作废，不能
        // 和新选的字拼成一个他没打过的词。放在最前面，不受下面那个提前返回影响。
        if (engine != null && !inputSessionRestarting) {
            engine.onComposing(composing);
        }
        // 只看 composingView：弹层本身是延迟创建的（要按文字量宽度），
        // 拿 composingPopup 当准入条件会让这里每次都提前返回，拼音一个字都设不进去。
        if (composingView == null) {
            return;
        }
        if (composing.isEmpty()) {
            editCursor = -1;
            dismissComposingPopup();
            return;
        }
        composingView.setText(markedComposing());
        // 面板打开时拼音照样露着。它在候选栏上方单独一层，跟面板标题不在同一格，
        // 没有"让位"这回事；而用户在设置面板里调键盘高度、在剪贴板面板里翻条目时，
        // 手底下那串拼音并没有消失，把它藏起来只会让人不知道当前在拼什么。
        showComposingPopup();
    }

    /**
     * 把拼音条浮到候选栏上方。
     *
     * 两处口径都要对，否则表现会很怪：
     *
     * 1. **位置**：`showAsDropDown` 是"弹层左上角 = 锚点左下角 + (xoff, yoff)"，
     *    所以往上挪的距离是**候选栏高度 + 弹层高度** —— 少算候选栏那一截，
     *    弹层就会压在候选词上。
     *
     * 2. **宽度**：弹层一旦显示出来，尺寸就定住了，之后改 TextView 的文字
     *    **不会**让它重新测量。第一版就是这么坏的：第一次显示时只有一个字母，
     *    宽度就按一个字母定死，后面打到两个字母以上，文字被
     *    {@code TruncateAt.START} 整条省略，屏幕上什么都不剩。
     *    所以每次刷新都要重新量一遍宽度，已经显示的话用 `update` 改尺寸
     *    （只改尺寸不改位置，左边缘不动）。
     */
    private void showComposingPopup() {
        composingShown = true;
        if (composingView == null) {
            return;
        }
        // 先把尺寸量出来。量尺寸不依赖窗口，所以放在窗口检查**前面** ——
        // 反过来的话，没有窗口时连量都不量，尺寸就永远不会更新了。
        int[] size = measureComposing();
        int width = size[0];
        int height = size[1];
        if (topBar == null || topBar.getWindowToken() == null) {
            return;
        }
        if (composingPopup != null && composingPopup.isShowing()) {
            // 只改尺寸、不改位置：左边缘贴着候选栏，宽度和高度随文字增减
            composingPopup.update(width, height);
            return;
        }
        // 没在显示的时候得重建一个 —— PopupWindow 没有 setWidth，尺寸只能在
        // 构造函数里给。重建很轻（就是一个窗口对象），而且只在"从没有拼音到有拼音"
        // 这一步发生，不在每次按键上。
        composingPopup = newComposingPopup(width, height);
        // 往上挪"候选栏高度 + 弹层高度"：弹层的**底边**因此贴着候选栏的上边缘。
        // 折行多出来的高度全部朝屏幕上方长，候选栏和键盘一动不动。
        composingPopup.showAsDropDown(topBar, 0, -(dp(BAR_HEIGHT_DP) + height));
    }

    /** 建一个拼音浮层。尺寸只能从这里给，理由见 {@link #showComposingPopup}。 */
    private PopupWindow newComposingPopup(int width, int height) {
        PopupWindow popup = new PopupWindow(composingView, width, height);
        // 弹层按定义就画在锚点之外，不关裁剪它根本露不出来
        popup.setClippingEnabled(false);
        popup.setFocusable(false);
        popup.setTouchable(false);
        popup.setBackgroundDrawable(null);
        popup.setOutsideTouchable(false);
        return popup;
    }

    /**
     * 量一次拼音条的尺寸：宽度随文字走，宽到装不下就折行、高度朝上长。
     *
     * 宽度上限是必需的：整句拼音能有三四十个字母，不封顶就横着铺满整个屏幕。
     * 到了上限就在那之内折行（最多 {@link #COMPOSING_MAX_LINES} 行），行数也满了
     * 才从**开头**省略 —— 逐字输入时用户盯的是末尾那一段，留它比留开头有用。
     *
     * @return {宽, 高}，单位都是像素
     */
    private int[] measureComposing() {
        composingMeasureCount++;
        int cap = composingWidthCap();
        composingView.setMaxWidth(cap);
        composingView.measure(
                View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int width = Math.max(dp(48), Math.min(composingView.getMeasuredWidth(), cap));
        int height = Math.max(dp(COMPOSING_HEIGHT_DP), composingView.getMeasuredHeight());
        return new int[]{width, height};
    }

    /** 拼音条宽度的上限：屏宽的九成。 */
    private int composingWidthCap() {
        return (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
    }

    private void dismissComposingPopup() {
        composingShown = false;
        if (composingPopup != null && composingPopup.isShowing()) {
            composingPopup.dismiss();
        }
    }

    /**
     * 拼音串的显示形式：编辑光标处插一根竖线。
     *
     * 没进编辑模式时（editCursor 为 -1）显示的就是原来的拼音串，和以前一样。
     */
    private String markedComposing() {
        if (editCursor < 0 || editCursor > composing.length()) {
            return composing;
        }
        return composing.substring(0, editCursor) + "|" + composing.substring(editCursor);
    }

    /**
     * 进入"补全当前这一段"的编辑模式：光标停在**开头这一个音节**的后面。
     *
     * 这一段有多长由 {@link PinyinSyllables#firstSegmentLength} 算：`lxygwqf` 的
     * `l` 是一个声母（1），`luoxygwqf` 的 `luo` 是一个完整音节（3），`zho` 是
     * `zhong` 的前缀（3）。
     *
     * 以前这里取的是"第一个候选吃掉几个字母"，那是**整个词**的长度 —— 打
     * `xygwqf` 时排第一的可能是一条三字简拼（x-y-g，比如「下一个」），光标就被
     * 摆到了 `xyg` 后面。可用户要补的是当前这一个字：`x` 只能是「霞」的声母，
     * 光标该在 `x` 后面，敲 `ia` 补成 `xia`。候选吃多少字母和"我在补哪个字"
     * 本来就是两件事，不该混在一起。
     */
    private void enterEditModeAtCurrentSegment() {
        if (editCursor >= 0 || composing.isEmpty()) {
            return;
        }
        editCursor = segmentEnd();
        refreshComposing();
    }

    /**
     * 候选条上的手指轨迹：横向位移第一次超过阈值时定方向，并把编辑光标送过去。
     *
     * 只认**第一次**定下来的方向（`candidateSwipeDir` 一旦非 0 就不再改）：一次滑动
     * 中途手指难免有回抖，反复改方向会让光标在两头之间跳。
     *
     * 为什么这个方法挂在 `dispatchTouchEvent` 上而不是 `setOnTouchListener`：
     * 见 buildTopBar 里那段说明 —— 挂 OnTouchListener 会连 DOWN 都收不到。
     */
    private void trackCandidateSwipe(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                candidateTouching = true;
                candidateDownX = event.getX();
                candidateSwipeDir = 0;
                break;
            case MotionEvent.ACTION_MOVE:
                if (candidateSwipeDir == 0) {
                    float dx = event.getX() - candidateDownX;
                    if (Math.abs(dx) > swipeUpSlop) {
                        candidateSwipeDir = dx < 0 ? -1 : 1;
                        moveEditCursorTo(candidateSwipeDir < 0);
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                candidateTouching = false;
                candidateSwipeDir = 0;
                break;
            default:
                break;
        }
    }

    /**
     * 把拼音串的编辑光标送到**开头那一段之后**，或者**整串末尾**。
     *
     * 候选条往左滑（看后面的候选）时送到开头：用户多半是想补首字 —— 打 `xygwqf`
     * 想拼「霞」，左滑之后光标落在 `x` 后面，再敲 `ia` 就成了 `xia...`。
     * 往右滑（看前面的候选）时送到末尾：前面已经看过了，那是"接着往后打"。
     *
     * 和 {@link #enterEditModeAtCurrentSegment} 的区别有两点：一是按方向挑位置，
     * 二是**已经在编辑模式里也照样挪** —— 不然用户没法用滑动在两个位置之间来回切。
     */
    private void moveEditCursorTo(boolean atStart) {
        if (composing.isEmpty()) {
            return;
        }
        int target = atStart ? segmentEnd() : composing.length();
        if (editCursor == target) {
            return;
        }
        editCursor = target;
        refreshComposing();
    }

    /**
     * 开头这一个音节到哪儿结束 —— 编辑光标就该停在那儿。
     *
     * 判定在 {@link PinyinSyllables#firstSegmentLength}：`l` 是声母（1）、
     * `luo` 是完整音节（3）、`zho` 是 zhong 的前缀（3）、`xy` 什么都不是（1）。
     */
    private int segmentEnd() {
        return Math.min(PinyinSyllables.firstSegmentLength(composing), composing.length());
    }

    private void refreshCandidates() {
        if (candidateBar == null) {
            return;
        }
        // 候选一重画，原来那个锚点 View 就没了 —— 菜单再浮着就没地方可依（位置会
        // 停在旧坐标上）。所以重画之前先把它收掉。
        hideCandidateMenu();
        // 候选栏上的左右箭头会被重画掉，正在连发的那一下必须停 —— 否则它会对着
        // 一个已经不存在的键继续挪光标。
        stopRepeat();
        // 面板打开的时候，候选栏让给"回键盘"那个图标
        if (activePanel != PANEL_KEYBOARD) {
            showBackToKeyboard();
            return;
        }
        // 拼音一变就是一次重新拼写：横向滚动立刻退回开头（这个动作不依赖计算，
        // 不必等新候选）。候选**不先清空** —— 新的一批算好之前，上一批继续留在
        // 屏幕上，用户的要求就是「一经出现的候选，在下一次候选算好前都是显示的」。
        if (snapCandidateBar || editCursor < 0) {
            snapCandidateBar = false;
            if (candidateScroll != null) {
                candidateScroll.scrollTo(0, 0);
            }
        }
        if (engine == null || composing.isEmpty()) {
            candidateBar.removeAllViews();
            currentCandidates = Collections.emptyList();
            // 从面板回到键盘时，这一排得从"只有回键盘"换回六个工具按钮
            buildToolButtons();
            showSuggestions();
            layoutIdleBar(!currentSuggestions.isEmpty());
            return;
        }
        buildToolButtons();
        layoutCandidateBar();
        scheduleCandidates(composing);
    }

    /**
     * 把候选计算排到后台线程。
     *
     * <p>同一时刻只有最新那串输入的结果有用，所以每次按键只记一个待办、并且
     * 代次加一；后台任务一开始先比对代次，被取代的直接返回（几微秒），不会
     * 积压成一长串没用的前向。
     *
     * <p>候选**只出一次**：停手之后算完完整候选才画。以前是"先画一版不含模型的、
     * 模型算完再整批替换"，用户会看到候选栏先跳出来再变一遍顺序；候选是给人选
     * 的，顺序变一次就要重新看一遍，反而更慢。现在宁可等停手那一下。
     */
    private void scheduleCandidates(String input) {
        final int generation = ++candidateGeneration;
        pendingCandidateInput = input;
        pendingCandidateGeneration = generation;
        handler.removeCallbacks(candidateDebounceTask);
        // **立刻算，不再等停手 160 毫秒。** 用户要的是"打一个音节就出候选"；
        // 屏幕上这一批在下一批算好之前一直留着（见 refreshCandidates），所以
        // 快也不会闪空。
        candidateDebounceTask.run();
    }

    /**
     * 停手之后真正开算。
     *
     * <p>时间点由 {@link #scheduleCandidates} 那个计时器决定，这里只负责把当时
     * 记下的那串输入丢到后台线程。
     */
    private final Runnable candidateDebounceTask = () -> {
        String input = pendingCandidateInput;
        if (input == null) {
            return;
        }
        final int generation = pendingCandidateGeneration;
        candidateComputations++;
        candidateExecutor().execute(() -> {
            if (generation != candidateGeneration) {
                return;
            }
            List<ImeEngine.Candidate> list;
            synchronized (candidateLock) {
                list = engine.candidates(input, CANDIDATES_REQUESTED);
            }
            if (generation != candidateGeneration) {
                return;
            }
            handler.post(() -> applyCandidates(generation, list));
        });
    };

    /** 后台算完一批候选：代次还是最新的才画上去。 */
    private void applyCandidates(int generation, List<ImeEngine.Candidate> list) {
        if (generation != candidateGeneration) {
            return;
        }
        pendingCandidateInput = null;
        currentCandidates = list;
        if (activePanel != PANEL_KEYBOARD) {
            // 这段时间里用户切到面板了，候选栏让给"回键盘"，这批判不要画
            return;
        }
        renderCandidateList(list);
    }

    /** 把一批候选画到候选栏上。 */
    private void renderCandidateList(List<ImeEngine.Candidate> list) {
        if (candidateBar == null) {
            return;
        }
        // 记住横向位置：完整候选替换快版时，用户可能已经滑到后面在看了，
        // 这时候把位置弹回开头等于把他在找的那个词藏起来。
        final int scrollX = candidateScroll == null ? 0 : candidateScroll.getScrollX();
        candidateBar.removeAllViews();
        int shown = Math.min(list.size(), CANDIDATES_SHOWN);
        for (int i = 0; i < shown; i++) {
            candidateBar.addView(makeCandidateView(list.get(i), i == 0));
        }
        if (candidateScroll != null && scrollX > 0) {
            candidateScroll.post(() -> candidateScroll.scrollTo(scrollX, 0));
        }
    }

    /**
     * 立刻把还没算完的那批候选算出来（在主线程上）。
     *
     * <p>三种情况必须用：要按第一个候选上屏、用户点了某个候选、以及测试读候选。
     * 不这么做的话，用户打完字立刻按空格，用的还是上一个字母的那批候选 —— 会选错词。
     */
    private void flushCandidates() {
        String input = pendingCandidateInput;
        if (input == null || engine == null) {
            return;
        }
        pendingCandidateInput = null;
        handler.removeCallbacks(candidateDebounceTask);
        // 让后台那份结果作废：它算的是同一串输入，但我们要的是"现在就拿到"
        candidateGeneration++;
        List<ImeEngine.Candidate> list;
        synchronized (candidateLock) {
            // 模型开关已经在引擎里同步过（setModelEnabled），这里不需要再分岔：
            // 分岔会让"关掉模型"变成"走另一条入口"，两条路的候选规则迟早会
            // 对不上。引擎内部会把 skipModel 置上。
            list = engine.candidates(input, CANDIDATES_REQUESTED);
        }
        currentCandidates = list;
        if (activePanel == PANEL_KEYBOARD) {
            renderCandidateList(list);
        }
    }

    private java.util.concurrent.ExecutorService candidateExecutor() {
        if (candidateExecutor == null) {
            candidateExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "ime-candidates");
                thread.setDaemon(true);
                // 打字是交互操作，别让它排到后台任务后面去
                thread.setPriority(Thread.NORM_PRIORITY + 1);
                return thread;
            });
        }
        return candidateExecutor;
    }

    /**
     * 面板打开时，候选栏那一排换成"面板标题 + 回键盘"。
     *
     * 标题在最左边、回键盘在最右边，两条都待在候选条那一条上（{@link #BAR_HEIGHT_DP}），
     * 所以从键盘切到面板、再切回来，顶上那一行的高度和位置都不动。
     *
     * 这取代了原来面板自己顶一行标题的做法：那时候标题长在面板里（34dp 一行），
     * 和顶栏那条各自为政，上下还对不齐。
     */
    private void showBackToKeyboard() {
        if (candidateScroll != null) {
            candidateScroll.setVisibility(View.GONE);
        }
        refreshPanelTitle();
        if (toolBar != null) {
            toolBar.setVisibility(View.VISIBLE);
            // 面板态候选区是藏起来的，工具排独占剩余宽度、按钮靠右。从候选态
            // （那时它是收窄的）进面板必须把宽度还回去，否则按钮会挤到标题旁边。
            layoutToolBarFill(true);
            buildToolButtons();
        }
    }

    /** 面板的名字。键盘状态没有标题，返回空串。 */
    private String panelTitleText(int panel) {
        switch (panel) {
            case PANEL_SETTINGS:
                return "设置";
            case PANEL_CURSOR:
                return "光标";
            case PANEL_CLIPBOARD:
                // 标题跟着视图走：翻的是收藏还是历史，一眼看得出来
                return clipboardShowingFavorites ? "收藏" : "剪贴板";
            case PANEL_EMOJI:
                return "Emoji";
            case PANEL_KAOMOJI:
                return "颜文字";
            default:
                return "";
        }
    }

    /** 顶栏左边那个标题：只在面板打开时露出来，内容跟着当前是哪块面板走。 */
    private void refreshPanelTitle() {
        if (panelTitleView == null) {
            return;
        }
        boolean onPanel = activePanel != PANEL_KEYBOARD;
        panelTitleView.setText(onPanel ? panelTitleText(activePanel) : "");
        panelTitleView.setVisibility(onPanel ? View.VISIBLE : View.GONE);
    }

    /**
     * 上屏之后接着猜下一个词。
     *
     * 这就是"连续联想"：选了联想词之后 composing 仍然是空的，会重新走一遍
     * 这里，于是又能顺着新词往下猜。一路点下去能打完一整句话，中间不用敲键盘。
     */
    private void showSuggestions() {
        currentSuggestions = Collections.emptyList();
        if (!suggestEnabled || engine == null) {
            return;
        }
        // 后台可能正在算候选，两边都会碰引擎里那些非线程安全的缓存
        List<ImeEngine.Suggestion> list;
        synchronized (candidateLock) {
            list = engine.suggestions(SUGGESTIONS_SHOWN);
        }
        currentSuggestions = list;
        for (ImeEngine.Suggestion suggestion : list) {
            candidateBar.addView(makeSuggestionView(suggestion));
        }
    }

    /**
     * 联想词的显示方式和候选词**完全一致**。
     *
     * 一开始给它单独做了一套"小一号、灰一点、带浅色圆角底"的样式，想表达
     * "这是猜的、不是打出来的"。结果适得其反：同一个位置两套字号看着很乱，
     * 圆角底又让它像个不能点的标签。它本来就是候选 —— 只不过来路是猜的。
     */
    private View makeSuggestionView(ImeEngine.Suggestion suggestion) {
        TextView view = new TextView(this);
        view.setText(suggestion.word);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        view.setTextColor(theme.barText);
        // 和候选词同一套尺寸：它们本来就该长得一样，见 makeCandidateView 的说明
        view.setPadding(dp(14), dp(4), dp(14), dp(4));
        view.setTag(TAG_SUGGESTION);
        view.setOnClickListener(v -> commitSuggestion(suggestion.word));
        return view;
    }

    /** 用户点了联想出来的词。 */
    private void commitSuggestion(String word) {
        if (word == null || word.isEmpty() || engine == null) {
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        // 顺序和选拼音候选保持一致：先落到输入框，再告诉引擎，最后用输入框里的
        // 真实文本校正一遍上文。反过来的话，上文的这个词会被记两次。
        ic.commitText(word, 1);
        synchronized (candidateLock) {
            engine.commitSuggestion(word);
        }
        refreshCandidates();
        syncPrecedingText();
        scheduleSave();
    }

    /** 工具排现在按哪一块面板摆的。只有换面板（或换主题）时才需要重建。 */
    private int toolBarPanel = PANEL_KEYBOARD;

    /**
     * 当前是不是"有候选"的状态。
     *
     * 有候选时工具栏不再整排藏起来，而是只留一个「收起键盘」——用户明确要求
     * "候选栏需要在有候选的情况下也显示收起键盘按钮"。这个标志同时是工具排的
     * 重建依据（内容跟着它变），所以和 {@link #toolBarPanel} 一起当缓存键。
     */
    private boolean candidateBarActive;
    private boolean toolBarCandidateBar;

    private void buildToolButtons() {
        buildToolButtons(false);
    }

    /**
     * 造工具按钮那一排。内容跟着当前状态走：面板打开时它只剩"回键盘"，
     * 剪贴板面板还多两个文字按钮（复制 / 粘贴）。
     *
     * @param force 换主题之类的时候得强制重建 —— 图标的颜色是画上去的，不会自己变
     */
    private void buildToolButtons(boolean force) {
        if (toolBar == null) {
            return;
        }
        int panel = activePanel;
        if (!force && panel == toolBarPanel && candidateBarActive == toolBarCandidateBar
                && toolBar.getChildCount() > 0) {
            return;
        }
        toolBarPanel = panel;
        toolBarCandidateBar = candidateBarActive;
        toolBar.removeAllViews();

        // 有候选、而且没开面板：这一排只留「收起键盘」一个，**固定宽度**。
        // 它不能走 addToolButton（那会 weight=1 占满整行），否则候选栏被挤掉一半。
        if (panel == PANEL_KEYBOARD && candidateBarActive) {
            toolBar.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    dp(58), ViewGroup.LayoutParams.MATCH_PARENT);
            params.setMargins(dp(3), dp(5), dp(3), dp(5));
            toolBar.addView(iconToolButton(ImeIcons.HIDE_KEYBOARD, "收起键盘",
                    v -> requestHideSelf(0)), params);
            return;
        }

        if (panel != PANEL_KEYBOARD) {
            // 面板打开时这一排只剩"回键盘"（剪贴板还多两个），靠右摆 ——
            // 手指从右边划过来顺手，也不占左边标题的位置
            toolBar.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
            if (panel == PANEL_CLIPBOARD) {
                // 历史 / 收藏两个名单的开关。**排在「复制」「粘贴」左边** —— 这一排
                // 是从右往左数的：最右边是「返回键盘」，往左依次是被用得最多的操作。
                // 收藏是空的时候也让它点得动：点进去那句提示正好告诉用户"长按一条
                // 就能收藏"，藏起来他就永远不知道有这功能。
                addPanelBarButton(clipboardShowingFavorites ? "收起收藏" : "收藏",
                        v -> toggleClipboardFavorites());
                // 在剪贴板面板里翻到一条想先复制走的、或者想直接粘一条出来，
                // 不用先退回光标面板去够那两个键
                addPanelBarButton("复制", v -> contextMenu(android.R.id.copy));
                addPanelBarButton("粘贴", v -> contextMenu(android.R.id.paste));
            }
            if (panel == PANEL_CURSOR) {
                // 光标面板顶栏右侧三个，按用户指定的顺序：替换 / 剪贴板 / 回到键盘。
                // 「替换」从右列第四格搬上来（那一格让给「粘贴」）；
                // 「剪贴板」是直接跳去剪贴板面板的捷径，省得先回键盘再点底排那个键。
                toolBar.addView(barIconButton(ImeIcons.REPLACE, "替换",
                        v -> openReplacePopup()));
                toolBar.addView(barIconButton(ImeIcons.CLIPBOARD, "剪贴板",
                        v -> showPanel(PANEL_CLIPBOARD)));
            }
            toolBar.addView(barIconButton(ImeIcons.KEYBOARD, "返回键盘",
                    v -> showPanel(PANEL_KEYBOARD)));
            return;
        }
        toolBar.setGravity(Gravity.CENTER_VERTICAL);
        addToolButton(iconToolButton(ImeIcons.GEAR, "设置",
                v -> showPanel(PANEL_SETTINGS)));
        // 悬浮键盘的开关紧挨着设置。**只有横屏有它** —— 竖屏的输入法窗口本来就只有
        // 小半屏，缩进一圈变成"悬浮"没有意义，反而更难点。
        if (landscape) {
            addToolButton(floatToolButton());
        }
        // Tab 和左右箭头是一类东西：按一下就往输入框里发一个键，不用开面板。
        // 光标是**开面板**的开关，和它们不是一类，摆在一排的最后（"收起键盘"前面）。
        // 开面板的和不开面板的混在一起，最容易点错的就是"想挪光标却开了面板"。
        addToolButton(toolButton("Tab", v -> sendKey(KeyEvent.KEYCODE_TAB)));
        addToolButton(arrowToolButton("←", KeyEvent.KEYCODE_DPAD_LEFT));
        // 上箭头夹在左右中间：三个方向键是一组，拆开摆用户就得转头找
        addToolButton(arrowToolButton("↑", KeyEvent.KEYCODE_DPAD_UP));
        addToolButton(arrowToolButton("→", KeyEvent.KEYCODE_DPAD_RIGHT));
        addToolButton(iconToolButton(ImeIcons.CURSOR, "光标",
                v -> showPanel(PANEL_CURSOR)));
        addToolButton(iconToolButton(ImeIcons.HIDE_KEYBOARD, "收起键盘",
                v -> requestHideSelf(0)));
    }

    /**
     * 在"剪贴板历史"和"收藏"之间来回切。
     *
     * 按钮文字跟着当前视图变（历史里显示「收藏」，收藏里显示「收起收藏」），所以
     * 必须强制重建工具排 —— {@link #buildToolButtons(boolean)} 有一层"面板没变就
     * 不重建"的缓存，而切换视图时活动面板一直是 PANEL_CLIPBOARD，不强制的话
     * 按钮上的字会一直停在「收藏」，用户点进收藏之后就没法判断自己在哪一页。
     */
    private void toggleClipboardFavorites() {
        clipboardShowingFavorites = !clipboardShowingFavorites;
        buildToolButtons(true);
        showPanel(PANEL_CLIPBOARD);
    }

    /**
     * 排一下候选栏这一行。三种状态：
     *
     *   正在拼拼音 → 摆拼音候选 + 只剩「收起键盘」
     *   有联想词   → 摆联想词   + 只剩「收起键盘」
     *   什么都没有 → 摆六个工具按钮
     *
     * 前两种都是"候选区正在用"，工具排一律收成一个「收起键盘」。
     *
     * 原来联想词这一格是**整排藏起来**的，理由是"用户一个词一个词往下点的时候，
     * 旁边那排操作图标只会碍事、还挤掉一半宽度"。用户随后要求候选栏在有候选时
     * 也要能收起键盘，拼音候选那条路改了、这一条漏了 —— 表现就是"输完一个词，
     * 下一个词的那排联想词里没有收起按钮，必须再敲一下退格才收得起来"。
     * 现在两边一致：只留一个图标，收窄不抢宽度，既不碍事也不挤联想词。
     */
    private void layoutIdleBar(boolean hasSuggestions) {
        if (candidateScroll == null || toolBar == null) {
            return;
        }
        candidateScroll.setVisibility(hasSuggestions ? View.VISIBLE : View.GONE);
        // 有联想词 = 候选区正在用，跟拼音候选一样收成「只剩收起键盘」；
        // 没有联想词才把六个工具按钮铺回来。两个方向都要重建，不能只处理回到空闲。
        if (candidateBarActive != hasSuggestions) {
            candidateBarActive = hasSuggestions;
            buildToolButtons(true);
        }
        toolBar.setVisibility(View.VISIBLE);
        // 空闲时工具排把整条占回来（五个按钮得平铺才点得准），有联想词时收窄。
        layoutToolBarFill(!hasSuggestions);
    }

    /**
     * 工具排要不要平铺整条顶栏。
     *
     * 只有「键盘态、没有候选」时才平铺 —— 那时这一排是五个工具按钮，等分最好点，
     * 面板态也用平铺（候选区是藏起来的，它独占剩余宽度、按钮靠右）。
     *
     * 有候选时**必须按内容收窄**：topBar 里候选区和工具排是各占 weight 1 的两个
     * 兄弟，工具排里只有一个「收起键盘」图标，却仍然分走半个顶栏，左边那一大片
     * 空地看上去就像候选被裁掉了一半。
     */
    private void layoutToolBarFill(boolean fill) {
        if (toolBar == null) {
            return;
        }
        ViewGroup.LayoutParams raw = toolBar.getLayoutParams();
        if (!(raw instanceof LinearLayout.LayoutParams)) {
            return;
        }
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) raw;
        float weight = fill ? 1f : 0f;
        int width = fill ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT;
        if (params.weight == weight && params.width == width) {
            return;
        }
        params.weight = weight;
        params.width = width;
        toolBar.setLayoutParams(params);
    }

    /** 有拼音候选的时候：候选区铺开，工具栏收成只剩「收起键盘」。 */
    private void layoutCandidateBar() {
        if (candidateScroll == null || toolBar == null) {
            return;
        }
        candidateScroll.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams scrollParams =
                (LinearLayout.LayoutParams) candidateScroll.getLayoutParams();
        scrollParams.weight = 1f;
        candidateScroll.setLayoutParams(scrollParams);
        // 候选区和工具排是 topBar 里两个 weight=1 的兄弟。不收窄工具排的话，
        // 它里面虽然只有一个图标，容器照样分走半个顶栏 —— 用户看到的正是
        // 「一个收起键盘的按钮占了候选栏一半宽度」，左边那一大片是空的。
        layoutToolBarFill(false);
        // 工具栏**不再整个藏起来**：用户要的是"有候选时也能收起键盘"。
        // 内容由 buildToolButtons 按 candidateBarActive 重建，这里只负责摆出来。
        if (!candidateBarActive || toolBar.getChildCount() == 0) {
            candidateBarActive = true;
            buildToolButtons(true);
        }
        toolBar.setVisibility(View.VISIBLE);
    }

    /** 每个按钮等宽、垂直居中 —— 这一排要平铺整齐。 */
    private void addToolButton(View button) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        params.setMargins(dp(3), dp(5), dp(3), dp(5));
        toolBar.addView(button, params);
    }

    private View iconToolButton(int icon, String name, View.OnClickListener onClick) {
        ImageView view = new ImageView(this);
        // 描边画法本身就比实心轻，尺寸再收一点，和旁边那些细笔画才配得上
        view.setImageDrawable(ImeIcons.of(icon, theme.barSubText, dp(21)));
        view.setContentDescription(name);
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setOnClickListener(onClick);
        return view;
    }

    /** 顶栏右侧那种**固定宽度**的图标按钮（面板页用的就是它，不平铺）。 */
    private View barIconButton(int icon, String name, View.OnClickListener onClick) {
        View view = iconToolButton(icon, name, onClick);
        // 面板顶栏右侧这几个图标带一块白底圆角：面板底色是浅灰蓝，白块和它分得开，
        // 也让"这一格能点"有边界。空闲工具栏那边保持裸图标（旧约定：不套方框）。
        view.setBackground(roundedFill(theme.panelKey, 12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                dp(58), ViewGroup.LayoutParams.MATCH_PARENT);
        params.setMargins(dp(3), dp(5), dp(3), dp(5));
        view.setLayoutParams(params);
        return view;
    }

    /**
     * 悬浮键盘的开关按钮。
     *
     * 开着的时候图标用强调色 —— 这一排六个按钮都是灰的，只有它能一眼看出
     * 当前处在哪种方案下。
     */
    private View floatToolButton() {
        ImageView view = new ImageView(this);
        view.setImageDrawable(ImeIcons.of(ImeIcons.FLOAT,
                landscapeFloat ? theme.accent : theme.barSubText, dp(21)));
        view.setContentDescription(landscapeFloat ? "取消悬浮键盘" : "悬浮键盘");
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setOnClickListener(v -> toggleLandscapeFloat());
        return view;
    }

    /**
     * 让按键类的文字**真正**垂直居中。
     *
     * 两个动作缺一不可，也都不能拿 padding 顶替：
     *
     *   {@code Gravity.CENTER} —— 按可用高度居中。原来有些键是靠上下 padding 把字
     *   "挤"到中间，键一被压矮（横屏会按屏高限制键盘高度）字就顶到可显示范围之外。
     *   用户报的就是这个："居中效果都不能用 padding，要不然在横屏压缩高度时字会
     *   超出可显示范围。"
     *
     *   {@code setIncludeFontPadding(false)} —— 系统默认在文字上下各留一块字体额外
     *   留白（本来是给声调符号那种东西用的），中文看过去会整体偏下；关掉之后 CENTER
     *   才是视觉上的居中，能用的文字高度也多出那两块。
     *
     * 主键盘和数字符号页的键是自绘的（{@code KeyboardView.drawKey} 里按 FontMetrics
     * 算基线），本来就是居中的，不在这里管。
     */
    private static void centerKeyText(TextView view) {
        view.setGravity(Gravity.CENTER);
        view.setIncludeFontPadding(false);
    }

    private View toolButton(String label, View.OnClickListener onClick) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        view.setTextColor(theme.barSubText);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        centerKeyText(view);
        view.setContentDescription(label);
        view.setOnClickListener(onClick);
        return view;
    }

    /**
     * 候选条上的左右箭头：按住不放连续移动光标（见 {@link RepeatTouch}）。
     *
     * 点击走 {@code onClick} 那条路在这里走不到了 —— 触摸已经被 RepeatTouch
     * 整段接管，DOWN 就立刻触发一次，行为上仍然等于"点一下移一格"。
     * contentDescription 照旧由 {@link #toolButton} 设好，无障碍和测试都靠它认键。
     */
    /**
     * 候选栏上的方向键：← ↑ →。
     *
     * @param keyCode 要发给输入框的方向键（DPAD_LEFT / DPAD_UP / DPAD_RIGHT）
     */
    private View arrowToolButton(String label, int keyCode) {
        View view = toolButton(label, null);
        view.setOnTouchListener(new RepeatTouch(() -> sendCursorKey(keyCode)));
        return view;
    }

    /**
     * 顶栏上那种**文字**按钮（剪贴板面板的复制 / 粘贴）。
     *
     * 宽度由文字自己撑开，不画图标：这一条上本来就已经有一个图标按钮（返回键盘），
     * 再来两个图标就是三个大小差不多的图形挤在一起，反而要停下来分辨。文字一眼就认得。
     */
    private void addPanelBarButton(String label, View.OnClickListener onClick) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        view.setTextColor(theme.accent);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setBackground(roundedFill(theme.candidateHighlight, 14));
        centerKeyText(view);
        view.setContentDescription(label);
        view.setPadding(dp(12), 0, dp(12), 0);
        view.setOnClickListener(onClick);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        params.setMargins(dp(3), dp(5), dp(3), dp(5));
        toolBar.addView(view, params);
    }

    private View makeCandidateView(ImeEngine.Candidate candidate) {
        return makeCandidateView(candidate, false);
    }

    /**
     * 一个候选词。
     *
     * @param primary 是不是第一个候选（直接敲空格上屏的那个）。是的话用主色加粗，
     *                其余保持主文字色 —— 一屏候选里得有个"默认答案"，但它不能
     *                靠一块底色抢眼（原来那种浅蓝底只在"当前应用偏好"时才出现，
     *                看起来像随机染色）。
     */
    private View makeCandidateView(ImeEngine.Candidate candidate, boolean primary) {
        TextView view = new TextView(this);
        // 纠错学来的词前面加个记号，用户能看出"这是我教它的"
        view.setText(candidate.fromCorrection ? "★" + candidate.word : candidate.word);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        view.setTextColor(candidate.fromCorrection || primary ? theme.accent : theme.barText);
        view.setTypeface(primary ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        // 上下留 4dp 只当**最小留白**，字的位置交给居中：候选栏高度是定死的，
        // 靠上下 padding 把字顶到中间的话，栏一被压矮字就出界（用户报过这个）。
        centerKeyText(view);
        view.setPadding(dp(14), dp(4), dp(14), dp(4));
        if (candidate.appPreferred) {
            // 在当前应用里特别常用的词，底色浅一点
            view.setBackground(candidateHighlightBackground(theme.candidateHighlight, dp(1)));
        }
        view.setTag(TAG_CANDIDATE);
        view.setOnClickListener(v -> commitCandidate(candidate));
        // 长按 = 移除这个词（自造词删掉、词库词还原默认词频），见 showCandidateMenu。
        // 返回 true 表示这次长按被吃掉了，不再往下传 —— 候选条是横向滚动容器，
        // 长按不移动手指本来也不会滚，这里只是把意图说清楚。
        view.setOnLongClickListener(v -> {
            showCandidateMenu(view, candidate.word);
            return true;
        });
        return view;
    }

    // ------------------------------------------------------ 候选词长按菜单 ----

    /**
     * 长按一个候选词，浮出小菜单。
     *
     * 菜单项跟着"这个词是从哪来的"走：
     *   **用户自己造的词条** → 「移除自造词」，从用户词库里删掉，以后不再出现；
     *   **内置词库里的词**   → 「还原默认词频」，清掉学习账本里的那些加成
     *                          （应用内高频、纠错学来的、容错救回来的、词对），
     *                          让它回到词库本来的分数 —— 词条本身一个字节都不动。
     *
     * 两样都不是的（按词接龙拼出来的、整句解码出来的）**不给菜单**：那些不是
     * "被记住的词"，本来就没有东西可移除，给个菜单反而让人以为删掉了什么。
     */
    private void showCandidateMenu(View anchor, String word) {
        hideCandidateMenu();
        if (engine == null || word == null || word.isEmpty()) {
            return;
        }
        boolean userWord = engine.isUserWord(word);
        boolean dictWord = engine.isDictionaryWord(word);
        if (!userWord && !dictWord) {
            return;
        }

        LinearLayout menu = panelColumn();
        menu.setBackground(roundedFill(theme.panelKey, 14, theme.panelKeyPressed, 1));
        menu.setPadding(dp(4), dp(4), dp(4), dp(4));
        // 自造词优先报"移除"：万一某个词既在用户词库里又在词库里，删掉自造的那份
        // 才是用户长按想要的，"还原词频"对他没有意义。
        addCandidateMenuItem(menu, userWord ? "移除自造词" : "还原默认词频", word);

        int width = dp(130);
        menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        candidateMenu = new PopupWindow(menu, width,
                Math.max(menu.getMeasuredHeight(), dp(40)));
        candidateMenu.setClippingEnabled(false);
        // 和剪贴板菜单一样**不抢焦点**：一抢输入法窗口就失去焦点，键盘跟着收起来
        candidateMenu.setFocusable(false);
        candidateMenu.setTouchable(true);
        candidateMenu.setBackgroundDrawable(null);
        candidateMenu.setOutsideTouchable(true);
        candidateMenu.showAsDropDown(anchor, 0, 0);
    }

    /** 候选菜单里的那一项：点了就执行移除，然后重算候选并提示结果。 */
    private void addCandidateMenuItem(LinearLayout menu, String label, String word) {
        TextView item = new TextView(this);
        item.setText(label);
        item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        item.setTextColor(theme.panelText);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(14), 0, dp(14), 0);
        item.setSingleLine(true);
        item.setTag(label);
        item.setOnClickListener(v -> {
            hideCandidateMenu();
            boolean removedUserWord = engine.forget(word);
            // 分数变了，候选得重新算一遍，不然用户还看着刚才那一屏
            refreshCandidates();
            Toast.makeText(this, removedUserWord
                            ? "已移除自造词「" + word + "」"
                            : "「" + word + "」已还原默认词频",
                    Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        menu.addView(item, params);
    }

    private void hideCandidateMenu() {
        if (candidateMenu != null && candidateMenu.isShowing()) {
            candidateMenu.dismiss();
        }
    }

    // -------------------------------------------------------- 键盘区的面板 ----

    /**
     * 候选词那块底色的画法：**左右各收 3dp**，相邻两个候选之间才有缝。
     *
     * 候选是一个挨一个排的（没有外边距，见 {@link #layoutCandidateBar}），背景铺满
     * 整个 View 的话，连着两个带底色的候选会糊成一条色带，看不出是几个词 ——
     * 用户报的正是这个（"两个紧挨着的候选的背景色之间缺少间隔"）。
     *
     * 收窄的是**背景**：候选自己的左右留白（14dp）、宽度、点击范围一点都不能动，
     * 所以这里返回的是 {@link CandidateHighlightDrawable} 而不是裸的 InsetDrawable
     * —— 后者会把 inset 当 padding 报给 View，把候选的留白覆盖掉（那个坑见下面）。
     *
     * @param highlightColor 底色（{@code ImeTheme.candidateHighlight}）
     * @param density        1dp 等于几个像素
     */
    static android.graphics.drawable.Drawable candidateHighlightBackground(
            int highlightColor, float density) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(highlightColor);
        bg.setCornerRadius(6 * density);
        return new CandidateHighlightDrawable(bg, Math.round(3 * density));
    }

    /**
     * 往里收过、但**不把自己的 inset 报成 View 的 padding** 的底色。
     *
     * 这是踩过的坑，写在这儿免得再犯：{@code InsetDrawable.getPadding()} 返回的是
     * 它自己的 inset，而 {@code View.setBackground()} 会拿这个值去覆盖 View 自己的
     * 留白。于是候选左右各 14px 的内边距被压成 3dp 的 inset（6px），候选字左右几乎
     * 贴在一起 —— 用户看到的就是"候选的底色和字间距一下子全没了"，而当时的提交信息
     * 还写着"View 的 padding 一点没动"（那句话是错的，也没验证过）。
     *
     * 收窄只该影响**底色画多大**，不该影响文字排版，所以这里把 padding 报成"没有"。
     */
    static final class CandidateHighlightDrawable extends InsetDrawable {
        /** 左右各收几个像素。测试要断言它，所以留个口子。 */
        final int inset;

        CandidateHighlightDrawable(Drawable inner, int inset) {
            super(inner, inset, 0, inset, 0);
            this.inset = inset;
        }

        @Override
        public boolean getPadding(Rect padding) {
            padding.set(0, 0, 0, 0);
            return false;
        }
    }

    /**
     * 把键盘区换成某一块。
     *
     * 用增删子 View 而不是几个 View 切 visibility：设置面板里有滑块和一堆按钮，
     * 高度和键盘差得多，摆着不显示也会被算进测量，白占地方。
     */
    private void showPanel(int panel) {
        activePanel = panel;
        // 面板一换，键盘区整块重建，原来按着的方向键已经不在屏幕上了 —— 连发要停
        stopRepeat();
        // 从替换浮层里点去别的面板（工具排上的设置/光标），浮层要跟着收掉 ——
        // 它浮在候选栏上方，留下来就是一层和当前面板毫无关系的框。
        if (panel != PANEL_KEYBOARD) {
            hideReplacePopup();
            hideClipboardMenu();
            hideCandidateMenu();
        }
        // 顶栏左边那一格是"面板标题 / 拼音串"共用的，换页时两个一起刷：
        // 标题只在面板打开时露出来，拼音串反过来只在键盘上露出来
        refreshPanelTitle();
        refreshComposing();
        if (keyboardArea == null || keyboard == null) {
            return;
        }
        keyboardArea.removeAllViews();
        View content;
        switch (panel) {
            case PANEL_SETTINGS:
                content = buildSettingsPanel();
                break;
            case PANEL_CURSOR:
                content = buildCursorPanel();
                break;
            case PANEL_CLIPBOARD:
                content = buildClipboardPanel();
                break;
            case PANEL_EMOJI:
                content = buildEmojiPanel();
                break;
            case PANEL_KAOMOJI:
                content = buildKaomojiPanel();
                break;
            default:
                content = keyboard;
                break;
        }
        keyboardArea.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 面板换了，候选栏那一排也跟着换（面板打开时它让给"回键盘"）
        refreshCandidates();
    }

    /** 把整套配色重新铺一遍。切主题、改高度之后都走这里。 */
    private void applyTheme() {
        if (rootView != null) {
            rootView.setBackgroundColor(theme.barBackground);
        }
        if (topBar != null) {
            topBar.setBackgroundColor(theme.barBackground);
        }
        if (candidateScroll != null) {
            candidateScroll.setBackgroundColor(theme.barBackground);
        }
        if (composingView != null) {
            composingView.setTextColor(theme.accent);
            composingView.setBackground(composingPill());
        }
        if (panelTitleView != null) {
            // 标题是这一条上的"屏名"，比旁边那些灰按钮重一档
            panelTitleView.setTextColor(theme.barText);
        }
        if (statusView != null) {
            statusView.setTextColor(theme.barSubText);
        }
        if (keyboard != null) {
            keyboard.setTheme(theme);
            keyboard.setHeightScale(keyboardHeight);
        }
        if (toolBar != null) {
            toolBar.setBackgroundColor(theme.barBackground);
            // 图标的颜色是画上去的，换主题得强制重画一套
            buildToolButtons(true);
        }
        refreshModifiers();
        // 悬浮那套外观是叠在主题色上面的（面板圆角 + 四周那层暗色），
        // 换主题之后得重新铺一遍
        applyFloatChrome();
        // 面板里的按钮颜色是在构建时定死的，换主题得整块重建
        if (activePanel != PANEL_KEYBOARD) {
            showPanel(activePanel);
        }
        refreshPanelTitle();
        refreshCandidates();
    }

    private void applyKeyboardHeight() {
        if (keyboard != null) {
            keyboard.setHeightScale(keyboardHeight);
            keyboard.setTilt(tiltShift);
        }
    }

    /**
     * 把高低不对称的滑块位置落到键盘上。
     *
     * <p>只改键盘自己的几何，**不重建设置面板** —— 否则正在拖的那条滑块
     * 会被换掉，手一松就断了。
     */
    private void applyTilt() {
        if (keyboard == null) {
            return;
        }
        keyboard.setTilt(tiltShift);
        if (keyboardArea != null) {
            keyboardArea.requestLayout();
        }
        if (rootView != null) {
            rootView.requestLayout();
        }
        keyboard.invalidate();
    }

    private void persistTilt() {
        prefs().edit().putFloat(KEY_TILT_SHIFT, tiltShift).apply();
    }

    /** 滑块位置的文字说明。 */
    private String tiltDescribe() {
        if (tiltShift == 0f) {
            return "平直";
        }
        int percent = Math.round(Math.abs(tiltShift) * 100);
        return (tiltShift < 0 ? "左边高 " : "右边高 ") + percent + "%";
    }

    // ------------------------------------------------------- 横屏三种方案 ----

    /**
     * 把横屏那三种方案落到界面上。
     *
     *   方案一 半屏 / 全屏   —— 全屏是系统的 fullscreen 模式（上半是系统的提取输入框），
     *                          这里只负责让框架重新评估一次；半屏则要给键盘一个高度
     *                          上限，否则按宽度推出来的行高会把整屏占满。
     *   方案二 铺满 / 拆两边 —— 交给 KeyboardView.setSplit。
     *   方案三 悬浮          —— 整块界面缩进一圈 + 铺一层暗色，键盘带圆角，看着是
     *                          浮在应用上的一块面板；底部那条修饰键（Ctrl/Alt/Shift/
     *                          剪贴板）整个不出现。
     *
     * 竖屏时这三样全部复位（横屏的方案不该影响竖屏），悬浮按钮也不出现在工具栏上。
     */
    private void applyLandscapeMode() {
        applyWindowLayoutFlags();
        if (keyboard != null) {
            keyboard.setMaxHeightPx(landscape ? landscapeKeyboardMaxHeight() : 0);
            keyboard.setSplit(landscape && landscapeSplit);
            // 横屏两端各留一个导航栏厚度。键盘的底色照旧铺满（它是画在 KeyboardView
            // 整个区域上的），留白的只是按键 —— 见 KeyboardView.updateSideInsets。
            keyboard.setLandscapeGutter(landscape ? navigationBarThicknessPx() : 0);
            // 横屏把排间距收到一半：屏幕本来就矮，四行键加上原来的空隙占得太满
            keyboard.setRowGapScale(landscape ? LANDSCAPE_ROW_GAP_SCALE : 1f);
        }
        if (modifierBar != null) {
            // **横屏整条修饰键排都收起来**，不只是悬浮模式 —— 用户的要求：
            // "横屏时去掉最底下有 ctrl 键那一排"。横屏的竖向空间要留给四行键，
            // Ctrl/Alt/Shift 在横屏本来就基本用不上（那是外接键盘才需要的）。
            modifierBar.setVisibility(landscape ? View.GONE : View.VISIBLE);
        }
        applyFloatChrome();
        // 悬浮按钮只在横屏出现，得强制重建这一排
        buildToolButtons(true);
        // 全屏/半屏变了要让框架重新评估，不然用户得切出去再回来才生效
        updateFullscreenMode();
    }

    /**
     * 横屏时键盘最多占多高。
     *
     * "半屏"不是拿屏高除以二那么简单：上面还有候选栏、下面还有那条修饰键，
     * 它们也算在这半屏里的。所以先扣掉那两条，剩下的才是键盘的额度。
     *
     * 下限 dp(150) 是兜底：极端比例的屏（比如矮胖的平板横屏）算出来会让四行键
     * 矮到按不准，宁可稍微超过半屏也不能让人点不着。
     */
    private int landscapeKeyboardMaxHeight() {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        // 横屏时屏幕的"高"是短边
        int screenHeight = Math.min(metrics.widthPixels, metrics.heightPixels);
        int panel = Math.round(screenHeight * LANDSCAPE_PANEL_RATIO) - dp(BARS_HEIGHT_DP);
        return Math.max(dp(150), panel);
    }

    /** 横屏时整块输入面板占屏高的比例（"半屏"这个方案的由来）。 */
    private static final float LANDSCAPE_PANEL_RATIO = 0.55f;
    /** 横屏时行间距相对竖屏的比例：排与排之间的空隙正好减半。 */
    private static final float LANDSCAPE_ROW_GAP_SCALE = 0.5f;
    /** 候选栏那一条 + 底部修饰键条大约占掉多少 dp。 */
    private static final int BARS_HEIGHT_DP = 86;

    /**
     * 导航栏的厚度（像素）。
     *
     * 横屏时它就是屏幕侧边那一条的宽度。键盘两端各留这么宽，才跟系统自己已经让出来的
     * 那一条对称 —— 原来只有有导航栏的那一侧空着，另一侧按键顶到屏幕边，看着是歪的
     * （用户原话："现在是[有]导航栏那一端空出了，不好看"）。
     *
     * 取不到这个资源（有的设备不出）就用 48dp 兜底，那是导航栏的常见厚度。
     */
    private int navigationBarThicknessPx() {
        int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
        if (id > 0) {
            int px = getResources().getDimensionPixelSize(id);
            if (px > 0) {
                return px;
            }
        }
        return dp(48);
    }

    /**
     * 横屏时让输入法窗口铺满整屏（包括侧边导航栏那一条）。
     *
     * 为什么需要它：系统给输入法窗口的宽度**可能已经避开了侧边的导航栏**。那种情况下
     * 键盘再怎么"两端内缩"也补不回那一条 —— 窗口根本画不到那里，用户看到的就是
     * "有任务栏/导航栏那一侧是空的"（用户原话："手机任务栏那部分还是没有内容"）。
     *
     * 两手一起上，各管一件事：
     *   1. 这里加 {@code FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS}，让窗口可以
     *      越过常规的屏幕边界 —— 决定"键盘底色能不能铺到导航栏下面"的是这一步；
     *   2. 键盘那边仍按**屏幕坐标**各自补差（{@code KeyboardView.updateSideInsets}）——
     *      万一第 1 步在某些 ROM 上被忽略，按键的位置照样是对称的。
     *
     * 第 2 步是兜底，第 1 步才是那一条空白的正主。竖屏不加这个标志：竖屏的窗口本来
     * 就不该伸到导航栏下面去。
     */
    private void applyWindowLayoutFlags() {
        if (getWindow() == null) {
            return;
        }
        Window window = getWindow().getWindow();
        if (window == null) {
            return;
        }
        WindowManager.LayoutParams params = window.getAttributes();
        int wanted = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (landscape) {
            if ((params.flags & wanted) == wanted && params.horizontalMargin == 0f) {
                return;
            }
            params.flags |= wanted;
            params.horizontalMargin = 0f;
        } else {
            if ((params.flags & WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) == 0) {
                return;
            }
            params.flags &= ~WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        }
        window.setAttributes(params);
    }

    /**
     * 当前布局的几何数字，给崩溃日志和设置页的"导出诊断信息"用。
     *
     * 这些数字存在的理由：布局类的问题（横屏键盘没铺满屏幕是最典型的一个）在开发机
     * 和模拟器上复现不出来 —— 它们取决于那台设备的系统给了输入法窗口多大。把屏幕、
     * 窗口、根布局、键盘四层的尺寸和位置都记下来，用户导出一份就能定位。
     */
    String layoutDiagnostics() {
        StringBuilder sb = new StringBuilder();
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        sb.append("横竖屏: ").append(landscape ? "横屏" : "竖屏").append('\n');
        sb.append("导航栏厚度: ").append(navigationBarThicknessPx()).append("px\n");
        sb.append("屏幕(横x竖): ")
                .append(Math.max(metrics.widthPixels, metrics.heightPixels)).append('x')
                .append(Math.min(metrics.widthPixels, metrics.heightPixels))
                .append(" density=").append(metrics.density).append('\n');
        if (rootView != null) {
            int[] location = new int[2];
            rootView.getLocationOnScreen(location);
            sb.append("根布局: 屏幕位置=(").append(location[0]).append(',').append(location[1])
                    .append(") 尺寸=").append(rootView.getWidth()).append('x')
                    .append(rootView.getHeight()).append('\n');
        } else {
            sb.append("根布局: 还没建\n");
        }
        if (keyboard != null) {
            int[] location = new int[2];
            keyboard.getLocationOnScreen(location);
            sb.append("键盘: 屏幕位置=").append(location[0])
                    .append(" 宽度=").append(keyboard.getWidth())
                    .append(" 按键内缩 左=").append(keyboard.sideInsetLeftForTest())
                    .append(" 右=").append(keyboard.sideInsetRightForTest()).append('\n');
        } else {
            sb.append("键盘: 还没建\n");
        }
        if (getWindow() != null && getWindow().getWindow() != null) {
            WindowManager.LayoutParams params = getWindow().getWindow().getAttributes();
            sb.append("窗口: 宽=").append(params.width).append(" 高=").append(params.height)
                    .append(" flags=0x").append(Integer.toHexString(params.flags))
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * 悬浮键盘的外观。
     *
     * 上面说过：输入法窗口是系统钉在屏幕底部的，"悬浮"只能在观感上做 —— 四周缩进
     * 一圈、铺一层暗色，键盘和候选栏合成一块带圆角的面板，看着就是浮在应用上面。
     */
    private void applyFloatChrome() {
        if (rootView == null) {
            return;
        }
        boolean floating = landscape && landscapeFloat;
        if (floating) {
            rootView.setBackgroundColor(FLOAT_SCRIM);
            rootView.setPadding(dp(16), dp(10), dp(16), dp(10));
        } else {
            rootView.setBackgroundColor(theme.barBackground);
            rootView.setPadding(0, 0, 0, 0);
        }
        if (topBar != null) {
            if (floating) {
                topBar.setBackground(roundedPanel(theme.barBackground, 14, 0));
            } else {
                topBar.setBackgroundColor(theme.barBackground);
            }
        }
        if (candidateScroll != null) {
            candidateScroll.setBackgroundColor(floating ? 0 : theme.barBackground);
        }
        if (keyboard != null) {
            // 键盘自己铺底色（KeyboardView.onDraw 里那一层），所以圆角也得画在它身上
            keyboard.setBottomRadiusDp(floating ? 14 : 0);
        }
    }

    /**
     * 一个纯色的圆角块，可以带一圈很细的描边。
     *
     * <p>界面里几乎所有"面"（胶囊拼音条、工具按钮底、面板键、选中的选项）都是
     * 这一种画法，只是颜色、圆角和描边不同。统一走这里，省得到处手写
     * GradientDrawable 时一处一个圆角、一处一个描边粗细，最后看着像七拼八凑。
     */
    private GradientDrawable roundedFill(int color, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radiusDp));
        return bg;
    }

    private GradientDrawable roundedFill(int color, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable bg = roundedFill(color, radiusDp);
        bg.setStroke(Math.max(1, Math.round(dp(strokeDp))), strokeColor);
        return bg;
    }

    /** 拼音浮层那颗胶囊：浅主色底 + 主色文字。 */
    private GradientDrawable composingPill() {
        return roundedFill(theme.candidateHighlight, 12);
    }

    /** 滑块统一用主色：系统默认主题是绿色，和我们的明蓝主色打架。 */
    private void tintSeekBar(SeekBar bar) {
        bar.setProgressTintList(ColorStateList.valueOf(theme.accent));
        bar.setThumbTintList(ColorStateList.valueOf(theme.accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(theme.panelKeyPressed));
    }

    /** 开关也用主色：打开是明蓝，关闭是灰轨 + 灰钮。 */
    private void tintSwitch(Switch sw) {
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        // 打开：主色轨道 + 白色圆钮；关闭：灰轨 + 灰钮。原来打开时钮和轨都是
        // 浅蓝，圆钮糊在轨道里看不出是个开关。
        int uncheckedThumb = theme.dark ? 0xFF8C99AE : 0xFF9AA6B8;
        int checkedThumb = theme.dark ? 0xFF101827 : 0xFFFFFFFF;
        sw.setThumbTintList(new ColorStateList(states,
                new int[]{checkedThumb, uncheckedThumb}));
        sw.setTrackTintList(new ColorStateList(states,
                new int[]{theme.accent, theme.panelKeyPressed}));
    }

    /** 只有上半圆角或只有下半圆角的面板底色。 */
    private GradientDrawable roundedPanel(int color, int topRadiusDp, int bottomRadiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        float top = dp(topRadiusDp);
        float bottom = dp(bottomRadiusDp);
        bg.setCornerRadii(new float[]{top, top, top, top, bottom, bottom, bottom, bottom});
        return bg;
    }

    private void setLandscapeFullscreen(boolean fullscreen) {
        if (landscapeFullscreen == fullscreen) {
            return;
        }
        landscapeFullscreen = fullscreen;
        prefs().edit().putBoolean(KEY_LANDSCAPE_FULLSCREEN, fullscreen).apply();
        applyLandscapeMode();
        showPanel(PANEL_SETTINGS);   // 重建面板，让选中的那一项高亮跟上
    }

    private void setLandscapeSplit(boolean split) {
        if (landscapeSplit == split) {
            return;
        }
        landscapeSplit = split;
        prefs().edit().putBoolean(KEY_LANDSCAPE_SPLIT, split).apply();
        applyLandscapeMode();
        showPanel(PANEL_SETTINGS);
    }

    private void toggleLandscapeFloat() {
        landscapeFloat = !landscapeFloat;
        prefs().edit().putBoolean(KEY_LANDSCAPE_FLOAT, landscapeFloat).apply();
        applyLandscapeMode();
    }

    // ---------------------------------------------------------- 设置面板 ----

    private View buildSettingsPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(theme.panelBackground);
        panel.setPadding(dp(14), dp(8), dp(14), dp(10));

        panel.addView(panelLabel("键盘高度"));
        final TextView heightValue = new TextView(this);
        heightValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        heightValue.setTextColor(theme.barSubText);
        heightValue.setText(KeyboardMetrics.describe(keyboardHeight));

        SeekBar bar = new SeekBar(this);
        tintSeekBar(bar);
        bar.setTag("keyboardHeight");
        bar.setMax(KeyboardMetrics.PROGRESS_MAX);
        bar.setProgress(KeyboardMetrics.progressFromScale(keyboardHeight));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                // 拖动过程中是连续的，手感跟手
                keyboardHeight = KeyboardMetrics.scaleFromProgress(progress);
                heightValue.setText(KeyboardMetrics.describe(keyboardHeight));
                applyKeyboardHeight();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                // 松手吸附到最近的档，这样"五档"是能被重复选中的
                keyboardHeight = KeyboardMetrics.snap(keyboardHeight);
                persistHeight();
                seekBar.setProgress(KeyboardMetrics.progressFromScale(keyboardHeight));
                heightValue.setText(KeyboardMetrics.describe(keyboardHeight));
                applyKeyboardHeight();
            }
        });

        LinearLayout heightRow = new LinearLayout(this);
        heightRow.setOrientation(LinearLayout.HORIZONTAL);
        heightRow.setGravity(Gravity.CENTER_VERTICAL);
        addWithWeight(heightRow, bar, 1f);
        heightRow.addView(heightValue, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        heightRow.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        panel.addView(heightRow);

        // 五档刻度，让人看得出现在落在哪一档
        LinearLayout ticks = new LinearLayout(this);
        ticks.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < KeyboardMetrics.stepCount(); i++) {
            TextView tick = new TextView(this);
            tick.setText(KeyboardMetrics.labelForStep(i));
            tick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            tick.setTextColor(i == KeyboardMetrics.nearestStep(keyboardHeight)
                    ? theme.accent : theme.barSubText);
            tick.setGravity(Gravity.CENTER);
            addWithWeight(ticks, tick, 1f);
        }
        ticks.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(16)));
        panel.addView(ticks);

        // 高低不对称：居中平直，往左滑左边那几排被抬高，往右滑右边
        panel.addView(panelLabel("高低不对称（拇指高低不一样时用）"));
        final TextView tiltValue = new TextView(this);
        tiltValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tiltValue.setTextColor(theme.barSubText);
        tiltValue.setText(tiltDescribe());

        SeekBar tiltBar = new SeekBar(this);
        tintSeekBar(tiltBar);
        tiltBar.setTag("tiltShift");
        // -1..1 映射成 0..200，中间点 100 就是平直
        tiltBar.setMax(200);
        tiltBar.setProgress(Math.round((tiltShift + 1f) * 100f));
        tiltBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                tiltShift = Math.max(-1f, Math.min(1f, (progress - 100f) / 100f));
                tiltValue.setText(tiltDescribe());
                applyTilt();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                // 松手吸附回正中间：平直是常用状态，不能拖出一格半格的偏差
                if (Math.abs(tiltShift) < 0.06f) {
                    tiltShift = 0f;
                }
                persistTilt();
                seekBar.setProgress(Math.round((tiltShift + 1f) * 100f));
                tiltValue.setText(tiltDescribe());
                applyTilt();
            }
        });

        LinearLayout tiltRow = new LinearLayout(this);
        tiltRow.setOrientation(LinearLayout.HORIZONTAL);
        tiltRow.setGravity(Gravity.CENTER_VERTICAL);
        addWithWeight(tiltRow, tiltBar, 1f);
        tiltRow.addView(tiltValue, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        tiltRow.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        panel.addView(tiltRow);

        panel.addView(panelLabel("横屏键盘"));
        panel.addView(panelChoiceRow(
                panelChoice("半屏", !landscapeFullscreen,
                        v -> setLandscapeFullscreen(false)),
                panelChoice("全屏", landscapeFullscreen,
                        v -> setLandscapeFullscreen(true))));
        panel.addView(panelChoiceRow(
                panelChoice("铺满", !landscapeSplit, v -> setLandscapeSplit(false)),
                panelChoice("拆两边", landscapeSplit, v -> setLandscapeSplit(true))));

        panel.addView(panelLabel("主题颜色"));
        LinearLayout themeRow = new LinearLayout(this);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView light = panelChoice("亮色", !theme.dark, v -> setDark(false));
        TextView dark = panelChoice("暗色", theme.dark, v -> setDark(true));
        addWithWeight(themeRow, light, 1f);
        addWithWeight(themeRow, dark, 1f);
        themeRow.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42)));
        panel.addView(themeRow);

        panel.addView(panelLabel("输入习惯"));
        Switch suggestSwitch = new Switch(this);
        suggestSwitch.setText("词语联想（上屏之后接着猜下一个词）");
        suggestSwitch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        suggestSwitch.setTextColor(theme.panelText);
        tintSwitch(suggestSwitch);
        suggestSwitch.setChecked(suggestEnabled);
        suggestSwitch.setTag("suggest");
        suggestSwitch.setOnCheckedChangeListener((buttonView, checked) -> {
            suggestEnabled = checked;
            prefs().edit().putBoolean(KEY_SUGGEST, checked).apply();
            // 立刻按新设置重排候选栏，不用等下一次上屏
            refreshCandidates();
        });
        panel.addView(suggestSwitch);

        panel.addView(panelLabel("功能设置"));
        panel.addView(panelAction("打开输入法设置（模糊音、学习数据）", v -> openAppSettings()));

        return panel;
    }

    private void setDark(boolean dark) {
        if (theme.dark == dark) {
            return;
        }
        prefs().edit().putBoolean(KEY_DARK, dark).apply();
        theme = ImeTheme.of(dark);
        applyTheme();
    }

    /** 从输入法里跳去程序自己的设置页（模糊音、学了什么、一键清空）。 */
    private void openAppSettings() {
        Intent intent = new Intent(this, SettingsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (Exception e) {
            // 少数系统会拦后台启动 Activity，至少别把输入法搞崩
            Log.w(TAG, "打不开设置页", e);
        }
    }

    // -------------------------------------------------------- 光标面板 ----

    private View buildCursorPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(theme.panelBackground);
        // 面板标题在顶栏上（和"返回键盘"同一排，见 panelTitleText），这一页自己
        // 不再顶一行标题，所以上下不用为标题留位置，只留一圈边
        panel.setPadding(dp(10), dp(8), dp(10), dp(8));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        // 左：编辑键，四个一列。
        //
        // Home / End 走的是 sendKey，而 sendKey **本来就带底部那条 Ctrl/Alt/Shift
        // 的修饰位**（见 modifierMeta），所以按住 Ctrl 时 Ctrl+Home 会带着 meta
        // 原样发出去。能不能真的跳到文首取决于输入框认不认这个组合 —— 那是应用
        // 那边的事，输入法能做的只是把它发对。
        LinearLayout left = panelColumn();
        addWithWeight(left, panelKey("Home", v -> sendKey(KeyEvent.KEYCODE_MOVE_HOME)), 1f);
        addWithWeight(left, panelKey("End", v -> sendKey(KeyEvent.KEYCODE_MOVE_END)), 1f);
        addWithWeight(left, panelKey("Del", v -> deleteForward()), 1f);
        TextView selectKey = panelKey("选择", v -> toggleSelectMode());
        selectKey.setTag("selectMode");
        styleSelectKey(selectKey);
        addWithWeight(left, selectKey, 1f);

        // 中：3×3
        //
        //   上排  撤回(文字)   ↑   全选
        //   中排     ←         ↓      →
        //   下排  空格(图标)  Tab  回车(图标)
        //
        // 上排两个角原来是 Tab 和「撤回」，后来换成图标；这一版按用户要求又改了两处：
        // 撤回回退成**文字**（图标那个弯箭头他认不出来），右角从「退格」换成「全选」——
        // 退格搬去右列第四格，和原来摆在那儿「全选」对调。"删字键盘上也有，全选只有
        // 这一处"这个理由仍然成立，只是用户更习惯删字键在右下角那一列。
        //
        // **有选中内容时**，空格和回车改成"给选中的每一行行首加缩进"，键的左上角
        // 标上「缩进」两个字：那会儿用户要的不是打一个空格，而是整段往右推。
        boolean selecting = hasSelection();
        LinearLayout center = panelColumn();
        LinearLayout arrowTop = new LinearLayout(this);
        arrowTop.setOrientation(LinearLayout.HORIZONTAL);
        addWithWeight(arrowTop, undoKey(), 1f);
        addWithWeight(arrowTop, arrowKey("↑", KeyEvent.KEYCODE_DPAD_UP), 1f);
        addWithWeight(arrowTop, panelKey("全选", v -> contextMenu(android.R.id.selectAll)), 1f);

        LinearLayout arrowMiddle = new LinearLayout(this);
        arrowMiddle.setOrientation(LinearLayout.HORIZONTAL);
        addWithWeight(arrowMiddle, arrowKey("←", KeyEvent.KEYCODE_DPAD_LEFT), 1f);
        addWithWeight(arrowMiddle, arrowKey("↓", KeyEvent.KEYCODE_DPAD_DOWN), 1f);
        addWithWeight(arrowMiddle, arrowKey("→", KeyEvent.KEYCODE_DPAD_RIGHT), 1f);

        LinearLayout arrowBottom = new LinearLayout(this);
        arrowBottom.setOrientation(LinearLayout.HORIZONTAL);
        if (selecting) {
            addWithWeight(arrowBottom, iconPanelKey(ImeIcons.SPACE, "缩进", "缩进",
                    v -> indentSelection(false), null), 1f);
        } else {
            addWithWeight(arrowBottom, iconPanelKey(ImeIcons.SPACE, "空格", null,
                    v -> onSpace(), null), 1f);
        }
        addWithWeight(arrowBottom, panelKey("Tab", v -> sendKey(KeyEvent.KEYCODE_TAB)), 1f);
        if (selecting) {
            addWithWeight(arrowBottom, iconPanelKey(ImeIcons.ENTER, "缩进", "缩进",
                    v -> indentSelection(true), null), 1f);
        } else {
            addWithWeight(arrowBottom, iconPanelKey(ImeIcons.ENTER, "回车", null,
                    v -> onEnter(), null), 1f);
        }
        addWithWeight(center, arrowTop, 1f);
        addWithWeight(center, arrowMiddle, 1f);
        addWithWeight(center, arrowBottom, 1f);

        // 右：剪贴板四个动作，从上到下 粘贴 / 复制 / 剪切 / 退格。
        //
        // 「替换」从这一列搬去了标题栏（用户要求），「粘贴」从标题栏搬回这一列。
        // 第四格原来是「全选」，现在和九宫格上排右角的「退格」对调（用户要求）。
        // 退格走 {@link #onBackspace()}，不是直接发 KEYCODE_DEL —— 那条路上才有
        // "按字形单元删"（见 {@link BackspaceUnit}），表情才能一次删干净。
        LinearLayout right = panelColumn();
        addWithWeight(right, panelKey("粘贴", v -> contextMenu(android.R.id.paste)), 1f);
        addWithWeight(right, panelKey("复制", v -> contextMenu(android.R.id.copy)), 1f);
        addWithWeight(right, panelKey("剪切", v -> contextMenu(android.R.id.cut)), 1f);
        addWithWeight(right, iconPanelKey(ImeIcons.BACKSPACE, "退格", null,
                v -> onBackspace(), null), 1f);

        // 中列宽得多：这一列里横着要摆下三个格子（上排 Tab ↑ 删除、下排 空格 回车），
        // 左右两列只摆一个。中列窄了，四个角上的字就会挤成两行。
        addWithWeight(row, left, 1f);
        addWithWeight(row, center, 2.4f);
        addWithWeight(row, right, 1f);
        // 三排按权重分掉整块高度，不写死像素：外框量成键盘那么高（见 PanelFrame），
        // 用户把键盘拖高拖矮，这一页跟着一起变，两边不会一大一小。
        //
        // 每排一格。行高不写死还有个好处：键盘调矮的时候这一页不会顶破面板。
        // 键本身另带 8dp 外边距，@360dp 宽分下来一格 60dp 左右，实际高度 52dp，
        // 够手指点（Android 的最小可点尺寸是 48dp）。
        panel.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return wrapToKeyboardHeight(panel);
    }

    /**
     * 把面板套进一个"和键盘一样高"的外框。
     *
     * 面板是**顶掉键盘**摆进同一个位置的：高度不跟键盘走的话，从键盘切到面板，
     * 整个输入法窗口会突然变高变矮，上下两截界面都跟着跳一下。设置面板不走这里 ——
     * 它那一堆滑块和按钮的高度是内容说了算，硬撑到键盘高只会多出一片空白。
     */
    private View wrapToKeyboardHeight(View content) {
        PanelFrame frame = new PanelFrame();
        frame.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return frame;
    }

    /**
     * 面板外框：量的时候把自己撑成键盘那么高。
     *
     * 高度得在这里算，不能在造面板的时候算 —— 那时候布局还没跑，拿不到宽度，
     * 而键盘的高度是"宽度 / 10 × 1.4 × 档位 × 行数"推出来的。横屏压了总高、
     * 悬浮缩进一圈这些情况，宽度也不是屏幕宽度，只能等真正量的时候才知道。
     */
    private class PanelFrame extends LinearLayout {

        PanelFrame() {
            super(PinyinInputMethod.this);
            setOrientation(LinearLayout.VERTICAL);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = View.MeasureSpec.getSize(widthMeasureSpec);
            int target = keyboard == null ? 0 : keyboard.heightForWidth(width);
            if (target <= 0) {
                // 宽度还没定（或者键盘还没造出来），退回按内容量，别量成 0 高
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                return;
            }
            super.onMeasure(widthMeasureSpec,
                    View.MeasureSpec.makeMeasureSpec(target, View.MeasureSpec.EXACTLY));
        }
    }

    /**
     * 方向键：九宫格里九个格子一样大，箭头靠字号把自己和四角那些文字键区分开 ——
     * 28sp 对 15sp，一眼就能看出哪几个是主操作。
     *
     * 按住不放连续触发（见 {@link RepeatTouch}）：走长文本时一下一下点太累。
     */
    private TextView arrowKey(String label, int keyCode) {
        TextView view = panelKey(label, v -> sendArrow(keyCode));
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        view.setTextColor(theme.accent);
        view.setOnTouchListener(new RepeatTouch(() -> sendArrow(keyCode)));
        return view;
    }

    /**
     * 光标面板右上角那个「撤回」键：点一下撤回，**上滑取消撤回**（也就是重做）。
     *
     * 一个键两个方向两件事，和底部那三个修饰键是同一个路子。面板里的键本来是
     * 普通 TextView（只挂 OnClickListener），要认上滑就得整段触摸自己接管，
     * 见 {@link SwipeUpTouch}。
     */
    private TextView undoKey() {
        TextView view = panelKey("撤回", null);
        view.setOnTouchListener(new SwipeUpTouch(this::undo, this::redo));
        return view;
    }

    private void toggleSelectMode() {
        selectMode = !selectMode;
        if (activePanel == PANEL_CURSOR) {
            showPanel(PANEL_CURSOR);
        }
    }

    private void styleSelectKey(TextView view) {
        view.setBackground(roundedFill(selectMode ? theme.accent : theme.panelKey, 14));
        view.setTextColor(selectMode ? activeTextColor() : theme.panelText);
    }

    // -------------------------------------------------------- 替换浮层 ----

    /**
     * 打开替换浮层（入口是光标面板右列第四个键）。
     *
     * 打开时做三件事：
     *
     * 1. 键盘区换回**键盘** —— 两个框里的字要靠它打进去；
     * 2. 查一眼有没有选中的内容，据此决定「替换」能不能点。**选区是这次替换的
     *    范围，不是要被换掉的内容** —— 没有选区就没有范围可谈，按钮只能是灰的；
     *    反过来，选中了哪几个字也**不往框里填**：「查找」框里填的是用户自己指定
     *    要找的那几个字，和"选了多大一块"是两件事；
     * 3. 把浮层挂到候选栏上方 —— 位置口径和拼音浮动条完全一样，输入法窗口
     *    一个像素都不动。
     */
    void openReplacePopup() {
        ensureReplaceContent();
        replaceScope = selectedText();
        replaceAllowed = !TextUtils.isEmpty(replaceScope);
        setReplaceBoxText(replaceFindBox, "");
        setReplaceBoxText(replaceWithBox, "");
        setReplaceTarget(replaceFindBox);
        styleReplaceButton();
        replaceShown = true;
        // 工具排那边原来挂着的联想词和这次替换没关系，先收掉 —— 不然候选栏上
        // 摆着一排"接着猜下一个词"，而用户现在要的是往框里打字
        if (engine != null) {
            engine.forgetPreviousWord();
        }
        showPanel(PANEL_KEYBOARD);
        showReplacePopup();
    }

    /** 收回浮层，回到进来时那一页（光标面板）。 */
    private void closeReplacePanel() {
        hideReplacePopup();
        showPanel(PANEL_CURSOR);
    }

    private void hideReplacePopup() {
        replaceShown = false;
        if (replacePopup != null && replacePopup.isShowing()) {
            replacePopup.dismiss();
        }
    }

    /**
     * 把浮层挂到候选栏上方。
     *
     * 位置上移"候选栏高度 + 浮层高度"：`showAsDropDown` 是"弹层左上角 = 锚点
     * 左下角 + (xoff, yoff)"，所以弹层的**底边**因此贴着候选栏的上边缘。
     * 底下那个键盘一点都不挡 —— 两个框里的字还得靠它打进去。
     */
    private void showReplacePopup() {
        if (replacePopup == null || topBar == null || topBar.getWindowToken() == null) {
            return;
        }
        if (replacePopup.isShowing()) {
            return;
        }
        // 往上多留一条拼音条的高度：框里照样要拼拼音（拼音浮层照常出现），
        // 而它和浮层抢的是同一块地方 —— 先把位置让出来，拼音出现、消失的时候
        // 这一块面板都不会跟着上下跳。
        replacePopup.showAsDropDown(topBar, 0,
                -(dp(BAR_HEIGHT_DP) + dp(COMPOSING_HEIGHT_DP) + replacePopup.getHeight()));
    }

    /** 浮层的内容只造一次，之后打开就是换个文字、刷一遍颜色。 */
    private void ensureReplaceContent() {
        if (replacePopup != null) {
            return;
        }
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackground(roundedFill(theme.panelKey, 18, theme.panelKeyPressed, 1));
        content.setPadding(dp(12), dp(12), dp(12), dp(12));

        replaceFindBox = newReplaceBox("查找内容");
        replaceWithBox = newReplaceBox("替换为");
        // 查找框右边那个匹配数量，压在框里面
        replaceFindCount = new TextView(this);
        replaceFindCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        replaceFindCount.setTextColor(theme.barSubText);
        replaceFindCount.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        replaceFindCount.setSingleLine(true);
        replaceFindCount.setVisibility(View.GONE);
        content.addView(replaceRow(replaceFindBox, replaceFindCount));
        LinearLayout.LayoutParams withParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        withParams.topMargin = dp(6);
        content.addView(replaceRow(replaceWithBox, null), withParams);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView back = replaceButton("返回");
        back.setOnClickListener(v -> closeReplacePanel());
        replaceDoButton = replaceButton("替换");
        replaceDoButton.setOnClickListener(v -> applyReplace());
        addWithWeight(row, back, 1f);
        addWithWeight(row, replaceDoButton, 1f);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(REPLACE_ROW_HEIGHT_DP));
        rowParams.topMargin = dp(6);
        content.addView(row, rowParams);

        int width = replacePopupWidth();
        int height = replacePopupHeight(content);
        replacePopup = new PopupWindow(content, width, height);
        // 弹层按定义就画在锚点之外，不关裁剪它根本露不出来
        replacePopup.setClippingEnabled(false);
        // 要能点（两个框和两个按钮都在它上面），但**不抢焦点** ——
        // 一抢焦点输入法窗口就失去了焦点，底下那个键盘会跟着收起来。
        replacePopup.setFocusable(false);
        replacePopup.setTouchable(true);
        replacePopup.setBackgroundDrawable(null);
        replacePopup.setOutsideTouchable(false);
    }

    /** 浮层的宽度：跟候选栏一样宽；候选栏还没量过就退回屏宽。 */
    private int replacePopupWidth() {
        int width = topBar != null && topBar.getWidth() > 0
                ? topBar.getWidth() : getResources().getDisplayMetrics().widthPixels;
        return Math.max(width, dp(120));
    }

    /**
     * 浮层该有多高：内容自己量出来的高度，最少三格（两个框加按钮），
     * 最多屏高的一半 —— 再高就把底下那个键盘盖掉了，而框里的字还得靠它打进去。
     */
    private int replacePopupHeight(View content) {
        int width = replacePopupWidth();
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = Math.max(content.getMeasuredHeight(), dp(REPLACE_ROW_HEIGHT_DP * 3));
        return Math.min(height, getResources().getDisplayMetrics().heightPixels / 2);
    }

    /**
     * 框里多打一行，浮层就要跟着长高。
     *
     * PopupWindow 的高度是创建时定死的，不主动 update 的话，第二行字会被裁在框外 ——
     * 用户在框里打字，却看不见自己打到了哪一行。位置也得一起重算：浮层的底边贴着
     * 候选栏上沿（见 {@link #showReplacePopup}），高度一变，那个向上的偏移量就变了。
     */
    private void resizeReplacePopup() {
        if (replacePopup == null || topBar == null) {
            return;
        }
        View content = replacePopup.getContentView();
        if (content == null) {
            return;
        }
        int width = replacePopupWidth();
        int height = replacePopupHeight(content);
        if (height == replacePopup.getHeight() && width == replacePopup.getWidth()) {
            return;
        }
        replacePopup.setWidth(width);
        replacePopup.setHeight(height);
        if (replacePopup.isShowing() && topBar.getWindowToken() != null) {
            replacePopup.update(topBar, 0,
                    -(dp(BAR_HEIGHT_DP) + dp(COMPOSING_HEIGHT_DP) + height), width, height);
        }
    }

    private static final int REPLACE_ROW_HEIGHT_DP = 40;

    /** 替换框最多显示几行文字。再多就撑得太高，会把底下那个键盘盖住。 */
    private static final int REPLACE_BOX_MAX_LINES = 6;

    /**
     * 造一个替换用的输入框。
     *
     * **它不能真的去连 InputConnection。** 输入法自己的窗口里放一个可编辑的
     * EditText，系统会试着把它当成输入目标，而输入目标恰恰是输入法自己 ——
     * 轻则当前那个应用的连接被顶掉，重则绕成一个圈。所以这里把输入类型设成
     * {@code TYPE_NULL}、键盘监听设成 null（`onCheckIsTextEditor()` 因此返回假），
     * 字的来源只有一条：底下那个自绘键盘，由 {@link #insertIntoReplaceBox} 塞进来。
     */
    private EditText newReplaceBox(String hint) {
        // 用自己画的输入框：输入法窗口拿不到真焦点，系统永远不会画光标
        // （见 PopupEditText 的说明）。两个浮层（内容替换、剪贴板编辑）都走这里。
        EditText box = new PopupEditText(this);
        box.setHint(hint);
        box.setGravity(Gravity.TOP | Gravity.START);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.setTextColor(theme.panelText);
        box.setHintTextColor(theme.barSubText);
        box.setInputType(InputType.TYPE_NULL);
        box.setKeyListener(null);
        box.setFocusable(true);
        box.setFocusableInTouchMode(false);
        box.setBackground(null);
        // **多行必须放在 setInputType / setKeyListener 之后。** 那两个方法会按输入
        // 类型重算单行模式：TYPE_NULL 身上没有 MULTI_LINE 这个 flag，它们会顺手把
        // 单行打开、maxLines 打回 1。先设多行会被它们悄悄改回去，框看着还是单行。
        box.setSingleLine(false);
        box.setMaxLines(REPLACE_BOX_MAX_LINES);
        // 空着的时候仍是一行的高度，不然两个框会缩成一条缝
        box.setMinHeight(dp(REPLACE_ROW_HEIGHT_DP));
        // 点一下就把输入目标换成它。不用真的 requestFocus：焦点一进这个窗口，
        // 系统那边还有一套输入目标的账要算，不值得为一道描边去碰它。
        box.setOnClickListener(v -> setReplaceTarget(box));
        return box;
    }

    /**
     * 一个输入框外面那层"盒子"。
     *
     * 为什么要在外面再套一层：查找框的**里面**右边要摆一个匹配数量，它得压着框的
     * 内边缘、又不跟用户打的字抢地方 —— 一个 FrameLayout 正好：EditText 铺满一层
     * （右边留出数量的位置），数量靠右摆在它上面。底色和描边画在这层上，两个框的
     * 观感才一致（不然查找框多一层背景，和下面那个长得就不一样了）。
     */
    private FrameLayout replaceRow(EditText box, TextView extra) {
        FrameLayout row = new FrameLayout(this);
        // 高度跟着内容走：框里打了几行，这一格就长几行（封顶见 REPLACE_BOX_MAX_LINES），
        // 不能像原来那样钉死 40dp —— 钉死的话第二行字根本露不出来。
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 点框里任何一处（包括右边那个数量）都算"我要往这里打字"
        row.setOnClickListener(v -> setReplaceTarget(box));
        row.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (extra != null) {
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
            params.gravity = Gravity.END;
            params.rightMargin = dp(10);
            row.addView(extra, params);
        }
        styleReplaceRow(row, box, false);
        return row;
    }

    private TextView replaceButton(String label) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        centerKeyText(view);
        view.setTag(label);
        return view;
    }

    private void setReplaceTarget(EditText box) {
        replaceActiveBox = box;
        styleReplaceBoxes();
    }

    /** 两个框只有一个是"正在接收输入"的，靠一圈描边分出来。 */
    private void styleReplaceBoxes() {
        View findRow = replaceFindBox == null ? null : (View) replaceFindBox.getParent();
        View withRow = replaceWithBox == null ? null : (View) replaceWithBox.getParent();
        styleReplaceRow(findRow, replaceFindBox, replaceFindBox == replaceActiveBox);
        styleReplaceRow(withRow, replaceWithBox, replaceWithBox == replaceActiveBox);
    }

    private void styleReplaceRow(View row, EditText box, boolean active) {
        if (row == null || box == null) {
            return;
        }
        // 键盘敲出来的字进哪个框，得一眼看得出来：激活的框是 2dp 主色描边，
        // 另一个是 1dp 淡描边。圆角和整页卡片同一档。
        row.setBackground(roundedFill(theme.panelKey, 12,
                active ? theme.accent : theme.panelKeyPressed, active ? 2 : 1));
        // 查找框右边要让出"N 处"那一块，不然用户打的字会钻到它底下。
        // 走的是内边距而不是遮罩：文字自己就会在它左边停下，长文本也是。
        // 上下各留 8dp：多行内容贴着上下描边会显得局促，光标也顶到框边。
        box.setPadding(dp(10), dp(8), dp(box == replaceFindBox ? 54 : 10), dp(8));
    }

    /**
     * 「替换」那个按钮。
     *
     * 没选中内容的时候置灰、不可点：要替换的是选中的那段，没有选中就没有可替换的
     * 东西。上框里那个查找内容也来自选区，所以这两个状态本来就是一件事。
     */
    private void styleReplaceButton() {
        if (replaceDoButton == null) {
            return;
        }
        replaceDoButton.setBackground(roundedFill(
                replaceAllowed ? theme.accent : theme.panelKeyPressed, 21));
        replaceDoButton.setTextColor(replaceAllowed ? activeTextColor() : theme.barSubText);
        replaceDoButton.setEnabled(replaceAllowed);
    }

    /**
     * 键盘敲进来的字符往当前那个框里塞。
     *
     * 光标默认停在框的末尾，从末尾追加就够了 —— 这两个框是"敲一串字进去"用的，
     * 不是拿来改文档的。
     */
    private void insertIntoReplaceBox(String text) {
        if (replaceActiveBox == null || TextUtils.isEmpty(text)) {
            return;
        }
        Editable editable = replaceActiveBox.getText();
        int start = replaceActiveBox.getSelectionStart();
        int end = replaceActiveBox.getSelectionEnd();
        if (start < 0 || start > editable.length()) {
            start = editable.length();
        }
        if (end < start || end > editable.length()) {
            end = start;
        }
        editable.replace(start, end, text);
        replaceActiveBox.setSelection(start + text.length());
        // 打进查找框的每一个字都会让匹配数量变，顺手刷一下
        refreshReplaceMatchCount();
        // 多行内容可能刚把框撑高，浮层要跟着长
        resizeReplacePopup();
    }

    /** 退格：删光标前面那一个；有选中就删选中的那一段。 */
    private void backspaceInReplaceBox() {
        if (replaceActiveBox == null) {
            return;
        }
        Editable editable = replaceActiveBox.getText();
        int start = replaceActiveBox.getSelectionStart();
        int end = replaceActiveBox.getSelectionEnd();
        if (start < 0 || start > editable.length()) {
            start = editable.length();
        }
        if (end < start || end > editable.length()) {
            end = start;
        }
        if (start == end) {
            if (start == 0) {
                return;
            }
            editable.delete(start - 1, start);
            replaceActiveBox.setSelection(start - 1);
        } else {
            editable.delete(start, end);
            replaceActiveBox.setSelection(start);
        }
        refreshReplaceMatchCount();
        // 删掉一行之后框会缩回去，浮层也跟着缩，别留一块空白
        resizeReplacePopup();
    }

    /** 往框里放一段文字，并把光标挪到末尾（不然下一个字会插到开头去）。 */
    private void setReplaceBoxText(EditText box, String text) {
        if (box == null) {
            return;
        }
        Editable editable = box.getText();
        editable.replace(0, editable.length(), text);
        box.setSelection(editable.length());
        refreshReplaceMatchCount();
        resizeReplacePopup();
    }

    /**
     * 刷一下查找框右边那个匹配数量。
     *
     * 数的是**这次替换的范围里**出现了几次 —— 替换只作用在选中的那一段，所以这个
     * 数字就是"按下去会改掉几处"。不是"整篇文档里有几处"：那个数在这儿没有用，
     * 用户按下去也改不了选区外的字。
     *
     * 查找框空着、或者压根没有选区（范围是空的）时不显示。这时候写个 0 会被读成
     * "整篇里一个都没有"，而真实的意思是"这一下没得换"。
     */
    private void refreshReplaceMatchCount() {
        if (replaceFindCount == null || replaceFindBox == null) {
            return;
        }
        String find = replaceFindBox.getText().toString();
        if (find.isEmpty() || replaceScope.isEmpty()) {
            replaceFindCount.setText("");
            replaceFindCount.setVisibility(View.GONE);
            return;
        }
        replaceFindCount.setText(getString(R.string.replace_match_count,
                countOccurrences(replaceScope, find)));
        replaceFindCount.setVisibility(View.VISIBLE);
    }

    /** 这段文字里出现了几次 needle（不重叠），口径和 {@code String.replace} 一致。 */
    private static int countOccurrences(String text, String needle) {
        if (needle.isEmpty()) {
            return 0;
        }
        int count = 0;
        int at = text.indexOf(needle);
        while (at >= 0) {
            count++;
            at = text.indexOf(needle, at + needle.length());
        }
        return count;
    }

    /**
     * 真的动手替换。
     *
     * **范围就是当前选中的那一段，别的地方一个字都不动。** 用户选中一块，是划出
     * 一个"只在这里面改"的边界 —— 底下一整篇文档里同样几个字不该跟着变。这也是
     * 光靠词频猜不出来的那类事：输入法看不见用户脑子里那个范围，只能由选区告诉他。
     *
     * 实现上不必去读前后文、更不用算绝对位置：选区本身就是"要改的那一段"，
     * 一次 {@code commitText} 就是"把选中的内容换成新文本"，光标自然落在新文本
     * 末尾 —— 这也正是 InputConnection 上最稳的一条路。
     */
    private void applyReplace() {
        if (!replaceShown || !replaceAllowed) {
            return;
        }
        if (replaceFindBox == null || replaceWithBox == null) {
            return;
        }
        String find = replaceFindBox.getText().toString();
        if (find.isEmpty()) {
            return;
        }
        String replacement = replaceWithBox.getText().toString();
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        String selected = textOf(ic.getSelectedText(0));
        if (selected.isEmpty() || !selected.contains(find)) {
            // 选区没了，或者这一段里根本没有要换的东西
            return;
        }
        ic.commitText(selected.replace(find, replacement), 1);
        syncPrecedingText();
    }

    /** 当前输入框里选中的那段文字；没有选区就返回空串。 */
    private String selectedText() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return "";
        }
        CharSequence selected = ic.getSelectedText(0);
        return selected == null ? "" : selected.toString();
    }

    private static String textOf(CharSequence text) {
        return text == null ? "" : text.toString();
    }

    // ------------------------------------------------------ 剪贴板面板 ----

    /**
     * 剪贴板面板：看的是**历史**还是**收藏**，由 {@link #clipboardShowingFavorites} 决定。
     *
     * 两份名单共用一个面板（点一下就是粘贴、长按就出菜单），只有列表内容、空列表的
     * 提示语、长按菜单的第一项不一样。做成两个面板的话这些都得抄一遍。
     */
    private View buildClipboardPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(theme.panelBackground);
        panel.setPadding(dp(14), dp(8), dp(14), dp(10));

        List<String> items = clipboardShowingFavorites
                ? clipboardHistory.favorites() : clipboardHistory.entries();
        // 先清空：空列表那条路会直接 return，不清的话这里会留着上一次画出来的
        // 那几个 View（切到空的收藏时就是这种情况）
        clipboardItemViews.clear();

        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(clipboardShowingFavorites
                    ? "还没有收藏。长按剪贴板里的一条，选「收藏」，它就收到这儿了。"
                    : "还没有复制过东西。复制之后回到这里，能翻出前几条。");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(theme.barSubText);
            empty.setTag(clipboardShowingFavorites ? "clipboardFavoritesEmpty" : "clipboardEmpty");
            empty.setPadding(0, dp(16), 0, dp(16));
            panel.addView(empty);
            return wrapToKeyboardHeight(panel);
        }

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (String entry : items) {
            TextView item = panelKey(oneLine(entry), v -> {
                commitText(entry);
                showPanel(PANEL_KEYBOARD);
            });
            // 面板里一行放不下就省略，粘出去的还是完整内容
            item.setSingleLine(true);
            item.setEllipsize(TextUtils.TruncateAt.END);
            item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            item.setTag(clipboardShowingFavorites ? "clipboardFavoriteItem" : "clipboardItem");
            // 长按浮出菜单。点一下还是粘贴（老行为不动）—— 粘贴是高频动作，
            // 收藏/编辑/置顶是低频的整理动作，用长按分开正好。
            item.setOnLongClickListener(v -> {
                showClipboardItemMenu(v, entry);
                return true;
            });
            LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
            itemParams.setMargins(dp(2), dp(2), dp(2), dp(2));
            list.addView(item, itemParams);
            clipboardItemViews.add(item);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 列表吃掉外框剩下的高度，不写死"能放下几条"：外框和键盘一样高（见
        // PanelFrame），键盘调高就多露几条，调矮也不会把面板顶破
        panel.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return wrapToKeyboardHeight(panel);
    }

    // ------------------------------------------------------ 表情面板 ----

    /**
     * Emoji 面板：内置的一组，点一下上屏。
     *
     * <p>面板**不关**：连着挑几个表情是常态，每挑一个就退回键盘会烦死人。
     */
    private View buildEmojiPanel() {
        List<View> cells = new ArrayList<>();
        for (String emoji : EmojiStore.emoji()) {
            TextView cell = panelCell(emoji, 20);
            cell.setTag("emojiItem");
            cell.setContentDescription(emoji);
            cell.setOnClickListener(v -> commitText(emoji));
            cells.add(cell);
        }
        return panelWithGrid(cells, 8);
    }

    /**
     * 颜文字面板：内置的 + 自己加的，末尾一格「＋」去添加。
     *
     * <p>自己加的那几条排在后面 —— 内置的是"随时找得到的一组"，用户加的是补充。
     */
    private View buildKaomojiPanel() {
        List<View> cells = new ArrayList<>();
        for (String text : EmojiStore.kaomoji(this)) {
            TextView cell = panelCell(text, 13);
            cell.setTag("kaomojiItem");
            cell.setContentDescription(text);
            cell.setOnClickListener(v -> commitText(text));
            cells.add(cell);
        }
        TextView add = panelCell("＋", 18);
        add.setTag("kaomojiAdd");
        add.setContentDescription("添加颜文字");
        add.setOnClickListener(v -> KaomojiEditActivity.launch(this));
        cells.add(add);
        return panelWithGrid(cells, 5);
    }

    /** 面板底色 + 内边距，等下往里塞一个可滚动的格子区。 */
    private LinearLayout emojiPanelFrame() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(theme.panelBackground);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        return panel;
    }

    /** 把一堆格子按每行 columns 个铺满面板，多的在里面滚动。 */
    private View panelWithGrid(List<View> cells, int columns) {
        LinearLayout panel = emojiPanelFrame();
        panel.addView(gridScroll(cells, columns), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return wrapToKeyboardHeight(panel);
    }

    private ScrollView gridScroll(List<View> cells, int columns) {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = null;
        for (int i = 0; i < cells.size(); i++) {
            if (i % columns == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                grid.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            View cell = cells.get(i);
            if (cell.getLayoutParams() == null) {
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(48), 1f);
                params.setMargins(dp(2), dp(2), dp(2), dp(2));
                cell.setLayoutParams(params);
            }
            row.addView(cell);
        }
        // 最后一行不满就补空位，格子宽度才不会被拉得不一样
        if (row != null) {
            int remainder = cells.size() % columns;
            if (remainder != 0) {
                for (int i = remainder; i < columns; i++) {
                    View spacer = new View(this);
                    spacer.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
                    row.addView(spacer);
                }
            }
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    /** 面板里的一格：和 {@link #panelKey} 同一个外观，只是字号和内容由调用方定。 */
    private TextView panelCell(String text, int sizeSp) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(theme.panelText);
        view.setSingleLine(true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(2), dp(2), dp(2), dp(2));
        view.setBackground(roundedFill(theme.panelKey, 14));
        return view;
    }

    // ------------------------------------------------------ 剪贴板长按菜单 ----

    /**
     * 长按一条剪贴板内容，浮出小菜单。
     *
     * 菜单项跟着"现在看的是哪份名单"走（用户的要求）：
     *   历史里是 收藏 / 编辑 / 置顶
     *   收藏里是 取消收藏 / 编辑 / 置顶
     *
     * "置顶"在两边都是**把这条挪到最前面**，不是打一个置顶标记 —— 用户明确说了
     * "所有的置顶都是调整顺序而不是置顶状态"。所以菜单点完就完事，列表上看不到
     * 任何"已置顶"的痕迹，只有位置变了。
     */
    private void showClipboardItemMenu(View anchor, String text) {
        hideClipboardMenu();
        LinearLayout menu = panelColumn();
        menu.setBackground(roundedFill(theme.panelKey, 14, theme.panelKeyPressed, 1));
        menu.setPadding(dp(4), dp(4), dp(4), dp(4));

        if (clipboardShowingFavorites) {
            addClipboardMenuItem(menu, "取消收藏", true, () -> clipboardHistory.unfavorite(text));
        } else {
            addClipboardMenuItem(menu, "收藏", true, () -> clipboardHistory.favorite(text));
        }
        // 编辑这一项不重画面板：它要跳去另一个界面，重画一遍这边纯属白干
        addClipboardMenuItem(menu, "编辑", false, () -> openClipboardEdit(text));
        addClipboardMenuItem(menu, "置顶", true, () -> {
            if (clipboardShowingFavorites) {
                clipboardHistory.moveFavoriteToTop(text);
            } else {
                clipboardHistory.moveEntryToTop(text);
            }
        });

        int width = dp(120);
        menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        clipboardMenu = new PopupWindow(menu, width,
                Math.max(menu.getMeasuredHeight(), dp(40)));
        // 弹层按定义画在锚点之外，不关裁剪它根本露不出来（和替换浮层同一个坑）
        clipboardMenu.setClippingEnabled(false);
        // 和替换浮层一样**不抢焦点**：一抢，输入法窗口就失去焦点，键盘跟着收起来
        clipboardMenu.setFocusable(false);
        clipboardMenu.setTouchable(true);
        clipboardMenu.setBackgroundDrawable(null);
        // 点菜单外面先把菜单收掉（点进来是"什么也不做"，不是误触到某一条）
        clipboardMenu.setOutsideTouchable(true);
        clipboardMenu.showAsDropDown(anchor, 0, 0);
    }

    /**
     * 菜单里的一项。点一下：先把菜单收掉，执行动作，再把面板重画一遍。
     *
     * @param refresh 动作改的是"名单"（收藏、顺序）时给 true，重画才看得到结果；
     *                动的是"浮层"（编辑）时给 false —— 重画会把浮层一起收掉。
     */
    private void addClipboardMenuItem(LinearLayout menu, String label, boolean refresh,
                                      Runnable action) {
        TextView item = new TextView(this);
        item.setText(label);
        item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        item.setTextColor(theme.panelText);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(14), 0, dp(14), 0);
        item.setSingleLine(true);
        item.setTag(label);
        item.setOnClickListener(v -> {
            hideClipboardMenu();
            action.run();
            if (refresh) {
                // 菜单动的是名单本身（收藏/顺序/内容），重画面板才看得到结果
                scheduleSave();
                showPanel(PANEL_CLIPBOARD);
            }
        });
        menu.addView(item, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
    }

    private void hideClipboardMenu() {
        if (clipboardMenu != null && clipboardMenu.isShowing()) {
            clipboardMenu.dismiss();
        }
    }

    // -------------------------------------------------------- 剪贴板编辑 ----

    /**
     * 打开编辑界面。
     *
     * 是一个**独立的 Activity**，不是输入法窗口里的浮层 —— 原来那版浮层被用户退回，
     * 原因是自绘的光标点不了、换不了位置（完整原因见 {@link ClipboardEditActivity}
     * 的类注释）：输入法窗口里的 EditText 不能真的可编辑，窗口本身又拿不到焦点，
     * 系统光标根本画不出来，只能自己画一条；而自己画的那条不响应点击，剪贴板里的
     * 内容常常要改中间某处，这条就不能忍。
     *
     * 代价是打开时输入法窗口会先收起来（新界面抢焦点），关掉之后要重新点一下
     * 输入框 —— 别的输入法也是这么做的。
     */
    private void openClipboardEdit(String text) {
        ClipboardEditActivity.launch(this, text);
    }

    /**
     * 编辑界面保存之后把结果接回来。
     *
     * 输入法和那个界面在同一个进程里（同一个 APK，没写 android:process），所以直接
     * 调就行，不用广播；服务不是 Activity，`startActivityForResult` 那套也拿不到。
     *
     * @param original 打开界面时那条内容，用来定位改的是哪一条
     * @param edited   改完之后的内容
     */
    void applyClipboardEdit(String original, String edited) {
        if (!clipboardHistory.edit(original, edited)) {
            // 一个字都没改，或者改成了空内容（那边会拒）—— 都不是错，什么都不用做
            return;
        }
        scheduleSave();
        if (activePanel == PANEL_CLIPBOARD) {
            // 正在看剪贴板就重画一遍。实际上界面抢焦点时输入法已经收起来了，
            // 回来多半停在键盘页，这一句是给"服务没被收起"的情况兜底。
            showPanel(PANEL_CLIPBOARD);
        }
    }

    private static String oneLine(String text) {
        return text.replace('\n', ' ');
    }

    // ------------------------------------------------------ 面板小零件 ----

    private TextView panelLabel(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setLetterSpacing(0.04f);
        view.setTextColor(theme.barSubText);
        view.setPadding(dp(4), dp(12), 0, dp(4));
        return view;
    }

    private LinearLayout panelColumn() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    /**
     * 面板里用来占位的空白格，带着和键一样的外边距。
     *
     * 权重分配是在**扣掉子 View 外边距之后**做的，所以占位格要是光秃秃的，它就会
     * 比同排带 8dp 外边距的键宽出一截，整排格子对不齐。补上一样的外边距，
     * 两边扣掉的一样多，宽度才一致。
     *
     * （这个坑最早是在方向键块里踩到的：一排只有 ↑、另一排有 ← ↓ →，
     * 量出来 ↑ 59dp、↓ 54dp，上下两个箭头边缘对不齐。）
     */
    private View spacerWithKeyMargin() {
        View view = new View(this);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        params.setMargins(dp(4), dp(4), dp(4), dp(4));
        view.setLayoutParams(params);
        return view;
    }

    private TextView panelKey(String label, View.OnClickListener onClick) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setTextColor(theme.panelText);
        centerKeyText(view);
        view.setPadding(dp(8), dp(8), dp(8), dp(8));
        view.setBackground(roundedFill(theme.panelKey, 14));
        view.setOnClickListener(onClick);
        // 带一圈外边距。挤在一起的话，一整列按钮会贴成一根被切了几刀的长条，
        // 看不出是几个独立的键
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(4), dp(4), dp(4), dp(4));
        view.setLayoutParams(params);
        return view;
    }

    /**
     * 面板里的**图标键**：外观和 {@link #panelKey} 一样（同底、同圆角、同外边距），
     * 只是内容从文字换成图标。
     *
     * @param badge 左上角那个小角标（有选中内容时的「缩进」），null 就不放
     * @param touch 额外接管的触摸监听（撤回键要认上滑重做），null 时只用点击
     */
    private View iconPanelKey(int icon, String name, String badge,
                              View.OnClickListener onClick, View.OnTouchListener touch) {
        FrameLayout holder = new FrameLayout(this);
        holder.setBackground(roundedFill(theme.panelKey, 14));

        ImageView image = new ImageView(this);
        image.setImageDrawable(ImeIcons.of(icon, theme.panelText, dp(22)));
        image.setScaleType(ImageView.ScaleType.CENTER);
        holder.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        holder.setContentDescription(name);
        holder.setOnClickListener(onClick);
        if (touch != null) {
            holder.setOnTouchListener(touch);
        }
        if (badge != null && !badge.isEmpty()) {
            TextView tag = new TextView(this);
            tag.setText(badge);
            tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
            tag.setTextColor(theme.panelText);
            tag.setPadding(dp(5), dp(2), 0, 0);
            holder.addView(tag, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.LEFT));
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(4), dp(4), dp(4), dp(4));
        holder.setLayoutParams(params);
        return holder;
    }

    /** 输入框里现在有没有选中的内容。有些框不实现 getSelectedText，当作"没选中"。 */
    private boolean hasSelection() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return false;
        }
        try {
            CharSequence selected = ic.getSelectedText(0);
            return selected != null && selected.length() > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 给选中的内容**每一行行首**加缩进，然后整段写回去。
     *
     * 空格用两个半角空格：制表符在很多输入框里宽度由控件自己定，两三个字宽的缩进
     * 反而比 Tab 更接近"缩进"的观感；而真需要 Tab 的场合（代码块）用户要的就
     * 是那个字符本身，所以两个键都留着。
     */
    private void indentSelection(boolean asTab) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        CharSequence selected;
        try {
            selected = ic.getSelectedText(0);
        } catch (RuntimeException e) {
            selected = null;
        }
        if (selected == null || selected.length() == 0) {
            return;
        }
        String prefix = asTab ? "\t" : "  ";
        String[] lines = selected.toString().split("\n", -1);
        StringBuilder sb = new StringBuilder(selected.length() + lines.length * prefix.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(prefix).append(lines[i]);
        }
        ic.commitText(sb.toString(), 1);
    }

    /** 设置面板里那种"宽扁的整行"。 */
    private View panelAction(String label, View.OnClickListener onClick) {
        TextView view = panelKey(label, onClick);
        view.setBackground(roundedFill(theme.accent, 22));
        view.setTextColor(activeTextColor());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        params.setMargins(0, dp(6), 0, 0);
        view.setLayoutParams(params);
        return view;
    }

    /**
     * 把两三个并排的选项摆成一行。
     *
     * 高度必须在这里定死（横排里子 View 用的是 MATCH_PARENT 高度，见 addWithWeight）。
     */
    private View panelChoiceRow(View... choices) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (View choice : choices) {
            addWithWeight(row, choice, 1f);
        }
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42)));
        return row;
    }

    /** 主题选择那种左右并排的按钮，选中的那个高亮。 */    private TextView panelChoice(String label, boolean selected, View.OnClickListener onClick) {
        TextView view = panelKey(label, onClick);
        view.setBackground(roundedFill(selected ? theme.accent : theme.panelKey, 21));
        view.setTextColor(selected ? activeTextColor() : theme.panelText);
        view.setTag(selected ? "selected" : "unselected");
        return view;
    }

    private int activeTextColor() {
        // 亮色的强调色是深蓝，配白字；暗色的是浅蓝，得配深字
        return theme.dark ? 0xFF202124 : 0xFFFFFFFF;
    }

    /**
     * 按父容器的方向，把这个子 View 摆成"占满、按权重分"。
     *
     * 横排里用 0 宽 + 权重、竖排里用 0 高 + 权重。注意横排那条用的是
     * MATCH_PARENT 高度，所以横排容器的**高度必须是自己定死的**，
     * 不能挂 WRAP_CONTENT —— 那样子 View 的高度会先按 0 算，整行压扁。
     *
     * 子 View 自己带 LayoutParams 的话（面板键都带了一圈外边距），改它的尺寸和
     * 权重、把外边距**留着** —— 不留的话一整列按钮会贴成一根长条。
     */
    private void addWithWeight(LinearLayout parent, View child, float weight) {
        boolean horizontal = parent.getOrientation() == LinearLayout.HORIZONTAL;
        LinearLayout.LayoutParams params =
                (LinearLayout.LayoutParams) child.getLayoutParams();
        if (params == null) {
            params = horizontal
                    ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT,
                            weight)
                    : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0,
                            weight);
        } else {
            if (horizontal) {
                params.width = 0;
                params.height = ViewGroup.LayoutParams.MATCH_PARENT;
            } else {
                params.width = ViewGroup.LayoutParams.MATCH_PARENT;
                params.height = 0;
            }
            params.weight = weight;
        }
        parent.addView(child, params);
    }

    // ------------------------------------------------------ 修饰键条 ----

    private ModifierKeyView modifierKey(String label, String tag, int which) {
        ModifierKeyView view = new ModifierKeyView(this);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        centerKeyText(view);
        view.setTag(tag);
        if (which >= 0) {
            // 点一下 = 点亮（用完即灭），已经持续亮着的时候点一下 = 取消持续；
            // 上滑 = 切换持续长按。见 SwipeUpTouch。
            view.setOnTouchListener(new SwipeUpTouch(
                    () -> toggleModifier(which), () -> toggleModifierLock(which)));
            // 右上角那个小圆点：平时淡着（"这个键能上滑"），持续长按时高亮。
            // 离键角留得比圆角半径远一点，免得点落在被切掉的那个角上。
            view.setDotMetrics(dp(2.5f), dp(7f));
            view.setDotColors(idleDotColor(), activeTextColor());
        }
        return view;
    }

    /**
     * 一个键上挂两层的触摸处理：点一下走 {@code tap}，往上滑走 {@code swipeUp}。
     *
     * 底部那三个修饰键（点=点亮、上滑=持续长按）和光标面板的「撤回」（点=撤回、
     * 上滑=取消撤回）用的都是它 —— 都是"同一个键，两个方向两件事"。
     *
     * 不能只挂个 OnClickListener 再补一个 OnTouchListener —— 后者返回 false 的话
     * 后续的 MOVE / UP 根本收不到，认不出上滑；返回 true 又会把点击吃掉。
     * 所以这一段整个接管：DOWN 记位置，MOVE 看有没有往上走，UP 决定是哪种。
     */
    /**
     * 上滑判定的距离：按**按下去那个按钮自己的高度**算一个比例，和键盘上的下滑
     * 用的是同一个比例。
     *
     * 原来这里是死值 {@code dp(14)}：不管按钮多高、什么机型，都只推 14dp 就触发。
     * 按钮越高，14dp 相对就越小，抬手指时质心抖一下就能踩中 —— 用户说的
     * "会被锁到附近的一个固定高度"就是这个。
     */
    private float swipeSlopFor(View v) {
        return Math.max(dp(10), v.getHeight() * KeyboardView.SWIPE_THRESHOLD_RATIO);
    }

    private final class SwipeUpTouch implements View.OnTouchListener {
        private final Runnable tap;
        private final Runnable swipeUp;
        private float downY;
        /** 这一次按下要推出多远才算上滑。按下时按**这个按钮自己的高度**算。 */
        private float slop;
        private boolean swiped;

        SwipeUpTouch(Runnable tap, Runnable swipeUp) {
            this.tap = tap;
            this.swipeUp = swipeUp;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY = event.getY();
                    slop = swipeSlopFor(v);
                    swiped = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (downY - event.getY() > slop) {
                        swiped = true;
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (swiped) {
                        swipeUp.run();
                    } else {
                        tap.run();
                    }
                    return true;
                default:
                    return true;
            }
        }
    }

    /**
     * 按住不放就连续触发。
     *
     * 用在光标面板的四个方向键和候选条上的左右箭头上 —— 要挪十几个字的时候，
     * 一下一下点会把手指点到发麻。
     *
     * 触发节奏：按下**先立刻走一次**（单击的手感不能变），停 REPEAT_DELAY_MS
     * 之后再开始连发，之后每 REPEAT_INTERVAL_MS 一次；抬手或系统取消就停。
     *
     * 同一时刻只允许一个键在连发：手指滚到相邻键上、或者面板被重建，上一次的
     * 连发任务要是还挂着，光标就会朝两个方向轮流跳。所以按下新键时先把旧的停掉，
     * 换页和候选重算时也调 {@link #stopRepeat}。
     */
    private final class RepeatTouch implements View.OnTouchListener {
        private final Runnable action;
        private boolean repeating;

        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!repeating) {
                    return;
                }
                action.run();
                handler.postDelayed(this, REPEAT_INTERVAL_MS);
            }
        };

        RepeatTouch(Runnable action) {
            this.action = action;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    stopRepeat();
                    activeRepeat = this;
                    repeating = true;
                    action.run();
                    handler.postDelayed(tick, REPEAT_DELAY_MS);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    finish();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    // 手指滑出这个键的方块就停 —— 和键盘上长按退格的手感一致：
                    // 滑走的意思是"我不要了"，不该对着滑到新位置的键继续走
                    if (repeating && outOfBounds(v, event)) {
                        finish();
                    }
                    return true;
                default:
                    return true;
            }
        }

        private boolean outOfBounds(View v, MotionEvent event) {
            float x = event.getX();
            float y = event.getY();
            return x < 0 || y < 0 || x > v.getWidth() || y > v.getHeight();
        }

        private void finish() {
            repeating = false;
            handler.removeCallbacks(tick);
            if (activeRepeat == this) {
                activeRepeat = null;
            }
        }
    }

    /** 停掉正在连发的那个键。换面板、重算候选时都要调，否则它会在旧目标上继续跑。 */
    private void stopRepeat() {
        if (activeRepeat != null) {
            activeRepeat.finish();
        }
    }

    /**
     * 上滑：切换"持续长按"。
     *
     * 进持续状态时把"点亮"清掉 —— 两个状态同时亮着没有意义，而持续的语义
     * （一直带着这个修饰键）本来就包含点亮那个（这次按键带它）。
     */
    private void toggleModifierLock(int which) {
        boolean locked = !isModifierLocked(which);
        setModifierLocked(which, locked);
        if (locked) {
            setModifierSticky(which, false);
        }
        refreshModifiers();
    }

    private static String modifierTag(int which) {
        switch (which) {
            case MOD_CTRL:
                return "modifierCtrl";
            case MOD_ALT:
                return "modifierAlt";
            default:
                return "modifierShift";
        }
    }

    /**
     * 点一下。
     *
     * 平时是"点亮"（发完一个组合键就灭）；**已经处在持续长按里的时候，这一下是取消**。
     *
     * 持续长按是个开关，开和关两个动作都该做得出来。原来只有上滑关得掉，于是用户上滑
     * 打开之后想关，得先想起"这个键是上滑开的" —— 而手在屏幕上最自然的动作是点一下。
     * 点亮那个状态本身仍然是"再点一下灭掉"，两条路不冲突：先看有没有持续，没有才试点亮。
     */
    private void toggleModifier(int which) {
        if (isModifierLocked(which)) {
            setModifierLocked(which, false);
            setModifierSticky(which, false);
        } else {
            setModifierSticky(which, !isModifierSticky(which));
        }
        refreshModifiers();
    }

    /** 这个修饰键此刻是不是"持续长按"。 */
    private boolean isModifierLocked(int which) {
        switch (which) {
            case MOD_CTRL:
                return ctrlLocked;
            case MOD_ALT:
                return altLocked;
            default:
                return shiftLocked;
        }
    }

    private void setModifierLocked(int which, boolean locked) {
        switch (which) {
            case MOD_CTRL:
                ctrlLocked = locked;
                break;
            case MOD_ALT:
                altLocked = locked;
                break;
            default:
                shiftLocked = locked;
                break;
        }
    }

    /** 这个修饰键此刻是不是"点亮"。 */
    private boolean isModifierSticky(int which) {
        switch (which) {
            case MOD_CTRL:
                return ctrlSticky;
            case MOD_ALT:
                return altSticky;
            default:
                return shiftSticky;
        }
    }

    private void setModifierSticky(int which, boolean sticky) {
        switch (which) {
            case MOD_CTRL:
                ctrlSticky = sticky;
                break;
            case MOD_ALT:
                altSticky = sticky;
                break;
            default:
                shiftSticky = sticky;
                break;
        }
    }

    private void clearModifiers() {
        // 只清"点亮"。**持续长按不清** —— 那是用户上滑明确定下来的状态，
        // 要是按一个字母就没了，它和"点亮"就没有区别了。
        ctrlSticky = false;
        altSticky = false;
        shiftSticky = false;
        refreshModifiers();
    }

    private boolean hasStickyModifier() {
        return ctrlSticky || altSticky || shiftSticky
                || ctrlLocked || altLocked || shiftLocked;
    }

    private void refreshModifiers() {
        if (modifierBar != null) {
            modifierBar.setBackgroundColor(theme.barBackground);
        }
        styleModifierKey(ctrlKeyView, ctrlSticky, ctrlLocked);
        styleModifierKey(altKeyView, altSticky, altLocked);
        styleModifierKey(shiftKeyView, shiftSticky, shiftLocked);
        // 剪贴板和粘贴不参与粘滞，就是两个普通按钮
        stylePlainKey(clipboardKeyView);
        stylePlainKey(pasteKeyView);
        stylePlainKey(emojiKeyView);
        stylePlainKey(kaomojiKeyView);
    }

    /**
     * 修饰键条按当前键盘页换那三个键：字母页是 Ctrl/Alt/Shift，符号页是表情入口。
     *
     * 六个键一直都在条里，只切换显示 —— 换视图比重建控件省事，也不会把修饰键的
     * "点亮 / 持续"状态弄丢（那两个状态存在字段里，重建之后还得再刷一遍）。
     */
    private void refreshModifierKeys() {
        if (modifierBar == null) {
            return;
        }
        boolean gridPage = keyboard != null && keyboard.page() == KeyboardView.PAGE_GRID;
        // Ctrl 一直留着（用户的要求：符号页最左边那个 Ctrl 保持不变），
        // 只把 Alt / Shift 这两格换成表情入口。
        int sticky = gridPage ? View.GONE : View.VISIBLE;
        altKeyView.setVisibility(sticky);
        shiftKeyView.setVisibility(sticky);
        int panels = gridPage ? View.VISIBLE : View.GONE;
        emojiKeyView.setVisibility(panels);
        kaomojiKeyView.setVisibility(panels);
    }

    /**
     * 画一个修饰键。
     *
     * @param active 点亮（点一下，用完即灭）
     * @param locked 持续长按（上滑切换，点一下取消）
     */
    private void styleModifierKey(ModifierKeyView view, boolean active, boolean locked) {
        if (view == null) {
            return;
        }
        paintKey(view, active || locked);
        // 右上角那个小圆点：持续长按时高亮。
        //
        // 点亮和持续用的都是同一个强调色底，光看底色分不出是哪种 —— 可这两种手感
        // 完全不同（一个用完就灭、一个一直有效），必须有个东西能一眼分开。
        // 它画在**键的右上角**，不是文字下面：位置按键自己的宽高算，文字有多长、
        // 键有多宽都影响不到它（见 ModifierKeyView）。
        view.setDotColors(idleDotColor(), activeTextColor());
        view.setDotLocked(locked);
    }

    /** 剪贴板 / 粘贴这种不参与粘滞的普通键：只有一块底色，不带标记点。 */
    private void stylePlainKey(ModifierKeyView view) {
        if (view == null) {
            return;
        }
        paintKey(view, false);
        view.setDotMetrics(0f, 0f);
        view.setDotLocked(false);
    }

    private void paintKey(TextView view, boolean highlighted) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(highlighted ? theme.accent : theme.panelKey);
        bg.setCornerRadius(dp(12));
        view.setBackground(bg);
        view.setTextColor(highlighted ? activeTextColor() : theme.barSubText);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    }

    /** 没在持续长按时那个点的颜色：留着形，但压得很淡，不至于抢眼。 */
    private int idleDotColor() {
        return (theme.barSubText & 0x00FFFFFF) | 0x40000000;
    }

    // ------------------------------------------------------------ 按键 ----

    @Override
    public void onLetter(char c) {
        // 有粘滞修饰键压着，这个字母是组合键的一部分，不能拿去做拼音
        if (hasStickyModifier()) {
            sendModifiedKey(c);
            clearModifiers();
            return;
        }
        if (!ensureEngine()) {
            return;
        }
        if (activePanel != PANEL_KEYBOARD) {
            showPanel(PANEL_KEYBOARD);
        }
        if (english) {
            commitText(String.valueOf(c));
            return;
        }
        // 中文模式下切到大写，字母键给的是**大写字母本身**，不是拼音。
        //
        // 大写和小写对拼音是同一个音节（`Ni` 和 `ni` 都拼「你」），所以早先这里
        // 把 shift 当成"打完一个字母就复位、字母照样进拼音串"。可用户按下 ⇧ 想要
        // 的从来不是"把拼音首字母大写"，而是要打一个英文大写字母 —— 比如型号、
        // 缩写、验证码。现在它和大写模式这个身份对上了：⇧ 点亮（键面变成 ⇪）之后，
        // 字母键一律当英文字母上屏，直到再按一次 ⇧。
        if (Character.isUpperCase(c)) {
            if (!composing.isEmpty()) {
                // 和标点、滑动一个道理：先把正在拼的落下去，别把它吞掉
                commitCandidate(firstCandidateOrNull());
            }
            commitText(String.valueOf(c));
            // 句子到这儿断开了，别再照着已经结束的上文联想
            engine.forgetPreviousWord();
            refreshCandidates();
            return;
        }
        if (composing.isEmpty()) {
            syncPackage();
        }
        char lower = Character.toLowerCase(c);
        // 编辑模式下标在光标处，否则接在末尾
        int at = (editCursor >= 0 && editCursor <= composing.length())
                ? editCursor : composing.length();
        composing = composing.substring(0, at) + lower + composing.substring(at);
        if (editCursor >= 0) {
            editCursor = at + 1;
        }
        // 拼音变了，候选条退回开头。新算出来的是一批新候选，停在上一轮的横向位置上
        // 会让人以为前面没词了；**编辑模式也一样** —— 敲一个字母就是重新拼一次，
        // 没有理由留在原来的位置。（这条与 commitCandidate() 立的是同一个标志。）
        snapCandidateBar = true;
        refreshComposing();
        refreshCandidates();
    }

    @Override
    public void onShiftChanged(boolean shifted) {
        if (english && keyboard != null) {
            keyboard.setEnglish(true);
        }
    }

    @Override
    public void onBackspace() {
        // 删拼音串里的字母根本不碰输入框，所以不能因为拿不到 InputConnection
        // 就把这一步也挡掉 —— 那样用户会发现自己退格退不动拼音
        if (!composing.isEmpty()) {
            // 编辑模式删光标前面那个字母，否则删末尾
            if (editCursor > 0 && editCursor <= composing.length()) {
                composing = composing.substring(0, editCursor - 1) + composing.substring(editCursor);
                editCursor--;
                if (editCursor <= 0) {
                    editCursor = -1;   // 退到开头就当退出编辑模式
                }
            } else {
                composing = composing.substring(0, composing.length() - 1);
            }
            // 同上：退掉一个字母也是重新拼一次，候选条退回开头。
            snapCandidateBar = true;
            refreshComposing();
            refreshCandidates();
            return;
        }
        // 替换浮层开着：退格删的是框里的字，跟输入框没关系。
        //
        // **必须放在"拼音串"那一段后面。** 顺序反过来的话，框里正在拼拼音时这一下
        // 会去删框里已经上去的字（框空着就什么都不发生），那串拼音却一个字都退不掉 ——
        // 用户看到的是"退格按了没反应，拼音还挂在候选栏上"。这是实测报上来的毛病：
        // 开头曾经有过一份同样的判断，把这里变成了永远走不到的死代码（有测试钉着，
        // 见 浮层里正在拼拼音时退格退的是拼音串）。
        if (replaceShown) {
            backspaceInReplaceBox();
            return;
        }
        // 候选栏里正摆着联想词：这一下先把联想收起来，**不动已经上屏的内容**。
        //
        // 联想词是猜的，用户看到不想要，最顺手的动作就是按一下退格把它赶走。
        // 如果那一按顺手删掉了刚打出来的字，是很气人的 —— 想赶走一个猜测，
        // 代价却是丢一个字。
        if (engine != null && !currentSuggestions.isEmpty()) {
            engine.forgetPreviousWord();
            refreshCandidates();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        // 没有正在拼的内容，说明删的是已经上屏的字 —— 这可能是一次"选错了"
        if (engine != null) {
            engine.backspaceOnCommitted();
        }
        deleteSelectionOrChar(ic);
        // 删掉的那个词不再是上文了，联想跟着收起来，位置让回给工具按钮
        if (engine != null) {
            engine.forgetPreviousWord();
        }
        refreshCandidates();
        syncPrecedingText();
    }

    /**
     * 删一次：有选区就删选区，没有才删光标前面那"一个字形单元"。
     *
     * <p>"一个字形单元"不一定是一个 char —— 表情是代理对、可能带肤色修饰、还可能
     * 用零宽连接符串成一串（见 {@link BackspaceUnit}）。{@code deleteSurroundingText}
     * 是按 char 计数的，所以删之前得先数清末尾那一个占几个 char。
     *
     * {@code deleteSurroundingText(1, 0)} 的字面意思是"删掉光标前面 1 个字符"，
     * 它只认光标位置，**看不见选区**。用户先选中一段文字再按退格，期望的是把选中的
     * 那段删掉；而它会把光标前面那个字悄悄删掉 —— 选中的内容一字未动，选区外面的
     * 字却没了。这是最让人措手不及的一类错：改的不是你以为要改的地方。
     *
     * 常见做法是退格时一律发 KEYCODE_DEL 交给编辑器处理（它自己知道有没有选区）。
     * 但 sendKeyEvent 不是所有输入框都认，有些会把它吞掉，那 "删不掉" 比 "删错" 还难受。
     * 所以这里只在**确实存在选区**时才换条路：用空文本提交一次，就是把选中的内容
     * 替换成空 —— 这也正是删选区的标准写法。没有选区时，行为和以前一模一样。
     */
    private void deleteSelectionOrChar(InputConnection ic) {
        CharSequence selected = ic.getSelectedText(0);
        if (selected != null && selected.length() > 0) {
            ic.commitText("", 1);
            return;
        }
        // 一个表情在 Java 里不是一个 char：😀 是代理对（2 个），👍🏽 带肤色修饰，
        // 👨‍👩‍👧 用零宽连接符串了五六个码位。deleteSurroundingText 按 char 计数，
        // 直接删 1 个只会删掉表情的一半，留下一个孤立代理位 —— 屏幕上看着像没删，
        // 或者出现一个方块，还得再按一次。
        //
        // 所以先读光标前面一小段，让 BackspaceUnit 数清楚"末尾那一个字形单元"
        // 占几个 char。读不到就按 1 处理，保持原来的行为。
        CharSequence before = ic.getTextBeforeCursor(BACKSPACE_LOOKBACK, 0);
        int count = BackspaceUnit.countBefore(before);
        ic.deleteSurroundingText(count, 0);
    }

    /**
     * 退格前最多往回读几个 char。
     *
     * <p>16 够最长的一类组合 emoji（家庭 emoji 用 4 个 emoji 加 3 个零宽连接符，
     * 约 11 个 char）。读多了没意义，而且某些输入框对长度敏感。
     */
    private static final int BACKSPACE_LOOKBACK = 16;

    /**
     * 向前删一次（Del，删光标**右边**）：有选区删选区，没有就删右边那"一个字形单元"。
     *
     * <p>和退格同一个道理：{@code KEYCODE_FORWARD_DEL} 在编辑器里也是按 char 删的，
     * 光标右边是表情时会把代理对劈成两半。所以先读光标后面一小段，数清楚开头
     * 那一个字形单元占几个 char，再用 {@code deleteSurroundingText(0, count)}。
     */
    private void deleteForward() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        CharSequence selected = ic.getSelectedText(0);
        if (selected != null && selected.length() > 0) {
            ic.commitText("", 1);
            return;
        }
        CharSequence after = ic.getTextAfterCursor(BACKSPACE_LOOKBACK, 0);
        ic.deleteSurroundingText(0, BackspaceUnit.countAfter(after));
    }

    @Override
    public void onSpace() {
        if (hasStickyModifier()) {
            sendModifiedKey(' ');
            clearModifiers();
            return;
        }
        if (!composing.isEmpty()) {
            // 先 flush：打完最后一个字母马上按空格时，后台那批候选可能还没算完
            ImeEngine.Candidate candidate = firstCandidateOrNull();
            if (candidate != null) {
                commitCandidate(candidate);
                return;
            }
        }
        commitText(" ");
    }

    // ------------------------------------------------------------ 语音 ----
    //
    // 交互：按住空格 380ms 开始录音，松手上屏，手指上滑出去再松手是取消。
    // 为什么选 239MB 的 SenseVoice、为什么模型不进 APK，见 VoiceRecognizer 与
    // VoiceModelStore 的类注释。

    private final VoiceRecorder voiceRecorder = new VoiceRecorder();
    /** 模型只在第一次识别时加载。239MB 的 onnx，不能每次说话都重来一遍。 */
    private volatile VoiceRecognizer voiceRecognizer;

    /** 有没有一条加载线程正在读模型。见 {@link #warmUpVoiceModel()}。 */
    private volatile boolean voiceLoading;
    /** 正在录音或正在识别。识别期间再长按不会重复触发。 */
    private boolean voiceBusy;

    /**
     * 语音空闲多久把模型还回去。
     *
     * <p>239MB 的 int8 模型加载之后，进程的 TOTAL PSS 实测到 **598MB**（含
     * onnxruntime 的 native 内存）。输入法是常驻服务，一直挂着这个数会被系统
     * 直接清掉，而且清掉的是整个键盘，不只是语音。所以用完一段时间就还回去：
     * 连续用语音时不必重复加载，闲下来就把内存交还。
     */
    private static final long VOICE_IDLE_RELEASE_MS = 90_000L;

    /**
     * 松手时最多等已经开始的加载多久。
     *
     * <p>正常情况下这个循环一秒都不会转：用户按下空格就开始加载，说话这两三秒
     * 正好把 239MB 的模型读完，松手时 {@link #voiceRecognizer} 已经就绪。这个上限
     * 只是兜底 —— 话说得太短（比如只说了一个字）时加载还没完成，这时候等一下
     * 总比重新读一遍强。
     */
    private static final long VOICE_LOAD_WAIT_MS = 20_000L;

    private final Runnable releaseVoiceModel = new Runnable() {
        @Override
        public void run() {
            if (voiceBusy) {
                // 又开始了，等这一轮结束再说
                handler.postDelayed(this, VOICE_IDLE_RELEASE_MS);
                return;
            }
            if (voiceRecognizer != null) {
                voiceRecognizer.release();
                voiceRecognizer = null;
            }
        }
    };

    @Override
    public void onVoiceStart() {
        if (voiceBusy) {
            return;
        }
        // 要开始用了，别让归还定时器在半路把模型撤走
        handler.removeCallbacks(releaseVoiceModel);
        if (!VoicePermissionActivity.hasPermission(this)) {
            // 第一次用：去要权限。授权之后用户得再按住一次空格 —— 权限框弹出来的
            // 这段时间里手指早就抬起来了，这是系统流程本身的节奏，不是我把它做复杂了
            VoicePermissionActivity.request(this);
            return;
        }
        if (!VoiceModelStore.isReady(this)) {
            // 还没有模型：去下载。下完之后同样要再按住一次
            VoiceSetupActivity.launch(this);
            return;
        }
        if (!voiceRecorder.start()) {
            Toast.makeText(this, "麦克风打不开", Toast.LENGTH_SHORT).show();
            return;
        }
        // **边说边加载。** 原来模型是在松手之后的识别线程里才第一次加载的，
        // 于是每说一句话都要在说完之后再等 3.8 秒（239MB 模型的读取和建 session），
        // 用户感觉到的就是"语音输入很慢"。加载和录音并行之后，说话的时间正好用来
        // 读模型，松手时通常已经就绪，只需要识别那 0.2 秒。
        warmUpVoiceModel();
        showVoicePopup("正在听…  松手上屏 · 上滑取消");
    }

    /**
     * 在后台把模型准备好。已经在加载、已经就绪时什么都不做。
     *
     * <p>加载线程只有一条：这个标志是抢锁，避免长按两次起两个线程同时读同一个
     * onnx 文件（那不但白费内存，onnxruntime 那边也会出问题）。
     */
    private void warmUpVoiceModel() {
        if (voiceRecognizer != null && voiceRecognizer.isReady()) {
            return;
        }
        if (voiceLoading) {
            return;
        }
        voiceLoading = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                long startedAt = System.currentTimeMillis();
                try {
                    VoiceRecognizer fresh = new VoiceRecognizer();
                    fresh.load(
                            VoiceModelStore.modelFile(PinyinInputMethod.this).getAbsolutePath(),
                            VoiceModelStore.tokensFile(PinyinInputMethod.this).getAbsolutePath());
                    voiceRecognizer = fresh;
                    Log.i(TAG, "语音：模型预加载完成 "
                            + (System.currentTimeMillis() - startedAt) + "ms");
                } catch (Throwable t) {
                    // 这里不弹提示：用户还在说话，弹了他也顾不上看。真正松手时
                    // recognizeAndCommit 会再试一次，那一次失败才值得报出来。
                    Log.w(TAG, "语音：模型预加载失败 " + t);
                } finally {
                    voiceLoading = false;
                }
            }
        }, "ime-voice-load").start();
    }

    @Override
    public void onVoiceEnd(boolean cancelled) {
        short[] pcm = voiceRecorder.stop();
        hideVoicePopup();
        if (cancelled) {
            // 上滑出去了：用户改主意了，这一句不要
            return;
        }
        if (pcm == null) {
            // 按得太短，或者一句话都没录到
            return;
        }
        recognizeAndCommit(pcm);
    }

    /** 把录到的 PCM 送去识别，结果回到主线程上屏。 */
    private void recognizeAndCommit(final short[] pcm) {
        if (voiceBusy) {
            return;
        }
        voiceBusy = true;
        // 这一轮要用模型，把归还定时器撤掉
        handler.removeCallbacks(releaseVoiceModel);
        showVoicePopup("正在识别…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String text = null;
                String failure = null;
                long startedAt = System.currentTimeMillis();
                long loadedAt = startedAt;
                try {
                    // 等按下空格时就已经开始的那次加载。正常情况这里一秒都不用等：
                    // 用户说话的两三秒里模型早读完了。
                    long deadline = System.currentTimeMillis() + VOICE_LOAD_WAIT_MS;
                    while (voiceLoading && System.currentTimeMillis() < deadline) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (voiceRecognizer == null || !voiceRecognizer.isReady()) {
                        // 预加载没成功，或者这一次根本没走到预加载（比如按住不到
                        // 380ms 就被判成普通空格，走的不是这条路）。这里兜底再读一次。
                        VoiceRecognizer fresh = new VoiceRecognizer();
                        fresh.load(
                                VoiceModelStore.modelFile(PinyinInputMethod.this).getAbsolutePath(),
                                VoiceModelStore.tokensFile(PinyinInputMethod.this).getAbsolutePath());
                        voiceRecognizer = fresh;
                    }
                    loadedAt = System.currentTimeMillis();
                    text = voiceRecognizer.recognize(pcm);
                    // 这两个数在真机上是要盯的：正常情况"等加载"应该接近 0（加载已经
                    // 在说话时并行做完了），识别是几百毫秒级
                    Log.i(TAG, "语音：松手后等加载 " + (loadedAt - startedAt) + "ms，识别 "
                            + (System.currentTimeMillis() - loadedAt) + "ms，音频 "
                            + pcm.length / (VoiceRecorder.SAMPLE_RATE / 1000) + "ms");
                } catch (Throwable t) {
                    failure = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    // 加载失败时把半成品扔掉，下次重新加载，别让一个坏实例一直挡着
                    if (voiceRecognizer != null) {
                        voiceRecognizer.release();
                        voiceRecognizer = null;
                    }
                }
                final String result = text;
                final String broken = failure;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        voiceBusy = false;
                        hideVoicePopup();
                        // 这一轮完了，过一会儿把模型还回去（连续用语音时会撤回）
                        handler.removeCallbacks(releaseVoiceModel);
                        handler.postDelayed(releaseVoiceModel, VOICE_IDLE_RELEASE_MS);
                        if (broken != null) {
                            Toast.makeText(PinyinInputMethod.this,
                                    "语音识别不可用：" + broken, Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (result == null || result.isEmpty()) {
                            Toast.makeText(PinyinInputMethod.this, "没听清", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        commitVoiceText(result);
                    }
                });
            }
        }, "ime-voice-recognize").start();
    }

    /** 语音结果上屏。有拼音挂着的话先把它收掉，不然屏幕上会留一串没用的字母。 */
    private void commitVoiceText(String text) {
        if (!composing.isEmpty()) {
            composing = "";
            refreshComposing();
            refreshCandidates();
        }
        commitText(text);
    }

    private void showVoicePopup(String text) {
        // 提示交给键盘自己画，不再弹 PopupWindow。原因见 KeyboardView.voiceHint：
        // 在输入法窗口上弹浮层会让系统在渲染线程或窗口管理线程里撞上已销毁的
        // mutex，整个进程被 SIGABRT 杀掉，Android 12 模拟器上两次都必现。
        if (keyboard != null) {
            keyboard.setVoiceHint(text);
        }
    }

    private void hideVoicePopup() {
        if (keyboard != null) {
            keyboard.setVoiceHint(null);
        }
    }

    @Override
    public void onEnter() {
        // 替换浮层开着时回车不往应用里送换行 —— 用户还在往框里填内容。
        // 但框本身是多行的，回车在这里就该是"换一行"：整片多行文字没有换行符
        // 根本打不进去，两个框上的多行也就白做了。
        if (replaceShown) {
            insertIntoReplaceBox("\n");
            return;
        }
        if (!composing.isEmpty()) {
            // 还有拼音没上屏，直接按原样送出去，别把用户的输入吞掉
            commitText(composing);
            composing = "";
            refreshComposing();
            refreshCandidates();
            return;
        }
        sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER);
    }

    @Override
    public void onToggleLanguage() {
        english = !english;
        if (keyboard != null) {
            keyboard.setEnglish(english);
            keyboard.setShifted(false);
        }
        if (english && !composing.isEmpty()) {
            commitText(composing);
            composing = "";
            refreshComposing();
            refreshCandidates();
        }
    }

    @Override
    public void onPunctuation(String text) {
        if (TextUtils.isEmpty(text)) {
            return;
        }
        if (!composing.isEmpty()) {
            // 标点先落下去，把当前拼音一起上屏，避免丢字
            commitCandidate(firstCandidateOrNull());
        }
        commitText(text);
        // 符号落下之后就别接着联想了 —— 和按退格一个道理：句子到这儿断开了，
        // 再照着一个已经结束的上文往下猜没有意义。顺带把候选栏从那排联想词
        // 切回工具按钮。
        if (engine != null) {
            engine.forgetPreviousWord();
        }
        refreshCandidates();
    }

    /**
     * 键位往上滑出来的字符（第一排是数字，后两排是符号）。
     * 处理方式和标点一样：先把正在拼的拼音落下去，别把它吞掉。
     */
    @Override
    public void onSwipe(String text) {
        if (TextUtils.isEmpty(text)) {
            return;
        }
        if (engine == null) {
            return;
        }
        if (!composing.isEmpty()) {
            commitCandidate(firstCandidateOrNull());
        }
        commitText(text);
        // 和 onPunctuation 一模一样：符号落下之后句子就断开了，候选栏得**清空**。
        //
        // 这里原来漏了这两步，于是上滑出一个符号之后，候选栏还挂着上一个词的
        // 联想词 —— 屏幕上摆着一排和当前输入毫无关系的候选，点下去就是错词。
        engine.forgetPreviousWord();
        refreshCandidates();
    }

    // -------------------------------------------------- 光标与组合键 ----

    /**
     * 候选栏上的左右箭头：把光标挪一格。
     *
     * **底部那条上压着的 Ctrl / Alt / Shift 要跟着一起发出去**（见 {@link #modifierMeta}）。
     * 这两个键长在候选栏上、修饰键条就在它们下面，用户按住 Shift 再点 →，要的是"选中
     * 右边一个字"，而不是"光标往右走一格" —— 发一个不带修饰位的裸方向键，那个 Shift
     * 就等于白按了，还得回头去用光标面板那个"选择"开关。
     *
     * 发完跟字母键一样把"点亮"清掉（持续长按不清，见 {@link #clearModifiers}）。
     *
     * 上箭头走的是同一个口子：它同样是把一个方向键连同修饰位送给输入框，只是换了个
     * 键码（DPAD_UP，光标上移一行）。
     */
    private void sendCursorKey(int keyCode) {
        int meta = modifierMeta();
        if (meta == 0) {
            sendKey(keyCode);
            return;
        }
        sendKeyWithMeta(keyCode, meta);
        clearModifiers();
    }

    private void sendKey(int keyCode) {
        sendDownUpKeyEvents(keyCode);
    }

    /**
     * 把底部那三个粘滞修饰键（点亮 + 持续长按，共六种状态）拼成一个 metaState。
     *
     * 拼法只有这一处：字母走 {@link #sendModifiedKey}、方向键走这里，两边的位定义
     * 要是各写一份，迟早会出现"Ctrl+A 是组合键、Ctrl+← 不是"这种对不上的情况。
     */
    private int modifierMeta() {
        int meta = 0;
        if (ctrlSticky || ctrlLocked) {
            meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        }
        if (altSticky || altLocked) {
            meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        if (shiftSticky || shiftLocked) {
            meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        }
        return meta;
    }

    /**
     * 按**物理键盘的顺序**发一个组合键：修饰键按下 → 主键按下抬起 → 修饰键抬起。
     *
     * <p>为什么不能只发一个"带 metaState 的按键"：远程控制软件（ToDesk、向日葵
     * 这类）靠监听修饰键自己的按下和抬起来跟踪 Ctrl 状态，光看 metaState 它不认，
     * 用户在远端按 Ctrl+C 就是没反应。真键盘发出来的本来就是一串事件，
     * 这里照着发一遍，客户端那边才跟得上。
     *
     * <p>没有修饰键时就是普通的按下抬起，和原来的行为一字节不差。
     *
     * @return 主键的按下事件有没有被输入框认掉（撤销靠它决定要不要退回菜单动作）
     */
    private boolean sendCombo(int keyCode, int meta) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        int[] modifiers = modifierKeyCodes(meta);
        for (int modifier : modifiers) {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, modifier, 0, meta));
        }
        boolean handled =
                ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta));
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta));
        // 抬起顺序反过来，和真键盘一样：后按下的先松开
        for (int i = modifiers.length - 1; i >= 0; i--) {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, modifiers[i], 0, meta));
        }
        return handled;
    }

    /** metaState 里点了哪几个修饰键，按 Ctrl、Alt、Shift 的固定顺序给出键码。 */
    private static int[] modifierKeyCodes(int meta) {
        boolean ctrl = (meta & KeyEvent.META_CTRL_ON) != 0;
        boolean alt = (meta & KeyEvent.META_ALT_ON) != 0;
        boolean shift = (meta & KeyEvent.META_SHIFT_ON) != 0;
        int[] out = new int[(ctrl ? 1 : 0) + (alt ? 1 : 0) + (shift ? 1 : 0)];
        int at = 0;
        if (ctrl) {
            out[at++] = KeyEvent.KEYCODE_CTRL_LEFT;
        }
        if (alt) {
            out[at++] = KeyEvent.KEYCODE_ALT_LEFT;
        }
        if (shift) {
            out[at++] = KeyEvent.KEYCODE_SHIFT_LEFT;
        }
        return out;
    }

    private boolean sendKeyWithMeta(int keyCode, int meta) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return false;
        }
        return sendCombo(keyCode, meta);
    }

    /**
     * 方向键单独处理：光标面板的"选择"模式要给它们带上 shift，
     * 底部那三个修饰键（Ctrl / Alt / Shift）也一起算进去。
     */
    private void sendArrow(int keyCode) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        // "选择"就是按住 shift 划选，它和用户自己按住的 Shift 是同一件事
        int meta = modifierMeta();
        if (selectMode) {
            meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        }
        sendCombo(keyCode, meta);
        syncPrecedingText();
    }

    private void contextMenu(int action) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.performContextMenuAction(action);
        }
    }

    /**
     * 撤回（撤销上一步编辑）。
     *
     * **先按 Ctrl+Z，这条路走不通才去问上下文菜单里的「撤销」。** 顺序原来正好
     * 是反的，结果是：很多输入框对 {@code performContextMenuAction(undo)} 一律
     * 回 true（它只是"收到请求"了，并不代表真做了事），于是输入法以为已经撤回、
     * 那条真正管用的 Ctrl+Z 反倒不发 —— 用户按下去就是没反应。实测下来手机上
     * 绝大多数输入框认的都是 Ctrl+Z。
     *
     * 反过来之后两件事都保住了：认键的输入框直接撤回；只认菜单动作（不认键）的
     * 输入框，{@code sendKeyEvent} 会回 false，再补一次菜单动作。判断依据就是它的
     * 返回值 —— 认了**绝不再补**，不然一下撤回会退两步。
     */
    private void undo() {
        if (sendKeyWithMeta(KeyEvent.KEYCODE_Z,
                KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON)) {
            return;
        }
        performContextMenuAction(android.R.id.undo);
    }

    /** 取消撤回（重做）：同样是先 Ctrl+Shift+Z，走不通再问上下文菜单。 */
    private void redo() {
        int meta = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON
                | KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        if (sendKeyWithMeta(KeyEvent.KEYCODE_Z, meta)) {
            return;
        }
        performContextMenuAction(android.R.id.redo);
    }

    /** 让编辑器执行一个上下文菜单动作；返回它到底认不认这一条。 */
    private boolean performContextMenuAction(int action) {
        InputConnection ic = getCurrentInputConnection();
        return ic != null && ic.performContextMenuAction(action);
    }

    /**
     * 把粘滞修饰键和这个字母拼成一个组合键发出去。
     *
     * 不能用 commitText —— 那只会把字符写进输入框，收不到 Ctrl+C 这种快捷键。
     * 得真的发 KeyEvent，并且把 metaState 带上。
     */
    private void sendModifiedKey(char c) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        int keyCode = keyCodeFor(c);
        if (keyCode == 0) {
            // 认不出的字符就退化成直接上屏，至少不吞键
            commitText(String.valueOf(c));
            return;
        }
        sendCombo(keyCode, modifierMeta());
    }

    private static int keyCodeFor(char c) {
        if (c >= 'a' && c <= 'z') {
            return KeyEvent.KEYCODE_A + (c - 'a');
        }
        if (c >= 'A' && c <= 'Z') {
            return KeyEvent.KEYCODE_A + (c - 'A');
        }
        if (c >= '0' && c <= '9') {
            return KeyEvent.KEYCODE_0 + (c - '0');
        }
        if (c == ' ') {
            return KeyEvent.KEYCODE_SPACE;
        }
        return 0;
    }

    // ---------------------------------------------------------- 剪贴板 ----

    /** 读一眼系统剪贴板，有新东西就记进历史。 */
    private void captureClipboard() {
        try {
            ClipboardManager manager =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager == null || !manager.hasPrimaryClip()) {
                return;
            }
            ClipData clip = manager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            if (text == null) {
                return;
            }
            clipboardHistory.add(text.toString());
        } catch (Exception e) {
            // 有些系统在后台读剪贴板会抛异常，静默跳过就好
            Log.w(TAG, "读剪贴板失败", e);
        }
    }

    // ------------------------------------------------------------ 工具 ----

    private boolean ensureEngine() {
        if (engine != null) {
            return true;
        }
        if (engineReady || loadError != null) {
            return false;
        }
        refreshStatus();
        return false;
    }

    private void commitCandidate(ImeEngine.Candidate candidate) {
        if (candidate == null) {
            return;
        }
        // 替换浮层开着：候选上屏到浮层里那个框，不进宿主应用。
        //
        // 这一条也是"框里怎么打中文"的答案 —— 拼音照常在下面拼、候选照常出，
        // 只是最后上屏的地方换了个人。不让框里只能打英文字母。
        if (replaceShown) {
            insertIntoReplaceBox(candidate.word);
            composing = "";
            editCursor = -1;
            snapCandidateBar = true;
            refreshComposing();
            refreshCandidates();
            return;
        }
        // 编辑剪贴板那条走的是独立 Activity，这儿不用管：那个界面有自己的 EditText
        // 和系统输入法，不走我们这条上屏路径。
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || engine == null) {
            return;
        }
        ic.commitText(candidate.word, 1);

        // 这个词吃掉的只是输入的一部分（打 nihao 时选「你」，只吃掉 ni），
        // 那就用真正触发这次选择的那个拼音去记学习数据
        String normalized = normalizeInput(composing);
        int consumed = Math.min(Math.max(candidate.consumed, 0), normalized.length());
        // 剩下没被吃掉的字母要留在输入框里接着拼，而不是跟着一起清空
        String rest = normalized.substring(consumed);
        // "还剩多少拼音"一并送过去：自造词靠它划**一次输入**的边界 —— 打 shawany
        // 先选「啥」时剩下 wany，接着选「玩意」把 wany 也吃掉，这一整串才算一个词；
        // 下一次重新打进来的拼音，rest 从头开始，绝不会和这一次的内容拼在一起。
        synchronized (candidateLock) {
            engine.commit(normalized.substring(0, consumed), candidate.word, rest);
        }
        composing = rest;
        // 编辑点重新落到"下一个字的首音节"后面：在 luo|xygwqf 上选掉「落」
        // （吃掉 luo）之后剩下 xygwqf，光标停在 x 后面，接着敲 ia 就补成 xia（霞）。
        // 逐字往下打一整句就是这么走通的。
        //
        // 注意不能复位成 -1：那样候选栏下一次滚动回调就会把它重新算一遍，光标
        // 会跳到用户没选过的位置上。停在音节边界上（>= 0）时
        // enterEditModeAtCurrentSegment() 会直接返回，位置就稳住了。
        if (editCursor >= 0) {
            editCursor = segmentEnd();
        }
        // 接下来这一屏是全新的候选，横向滚动退回开头
        snapCandidateBar = true;
        refreshComposing();
        refreshCandidates();
        syncPrecedingText();
        scheduleSave();
    }

    /** 输入串在内部统一小写、去掉撇号来用（和引擎、音节树保持一致）。 */
    private static String normalizeInput(String input) {
        return input == null ? "" : input.toLowerCase(Locale.ROOT).replace("'", "");
    }

    private void commitText(String text) {
        // 替换浮层开着的时候，这段文字的去处是浮层里那个框，不是宿主应用。
        // 所有"上屏"的路（字母、空格、标点、滑动、候选）最后都汇到这两个方法上，
        // 所以这里拦一道就够了 —— 挨个在按键回调里拦，漏一个就是往应用里漏字。
        if (replaceShown) {
            insertIntoReplaceBox(text);
            return;
        }
        // 剪贴板编辑走独立 Activity（见 ClipboardEditActivity），不在这儿拦：
        // 那边有真的 EditText，字由系统输入法直接送进去。
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.commitText(text, 1);
        }
        if (!text.trim().isEmpty()) {
            syncPrecedingText();
        }
    }

    private void syncPackage() {
        if (engine == null) {
            return;
        }
        EditorInfo info = getCurrentInputEditorInfo();
        engine.setPackage(info == null ? "" : info.packageName);
    }

    /** 把光标之前的文本告诉引擎，纠错学习要用它当上下文。 */
    private void syncPrecedingText() {
        if (engine == null) {
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return;
        }
        CharSequence before = ic.getTextBeforeCursor(24, 0);
        engine.setPrecedingText(before == null ? "" : before.toString());
    }

    private void persistHeight() {
        prefs().edit().putFloat(KEY_KEYBOARD_HEIGHT, keyboardHeight).apply();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------- 给测试用的视图 ----

    /** 引擎是否已经加载完成。 */
    boolean isEngineReadyForTest() {
        return engineReady;
    }

    /** 当前正在拼的拼音串。 */
    String composingForTest() {
        return composing;
    }

    /** 测试用：模拟"用户开始横向滑候选栏"。 */
    void enterEditModeForTest() {
        enterEditModeAtCurrentSegment();
    }

    /** 测试用：当前拼音编辑光标的位置；-1 表示没在编辑。 */
    int editCursorForTest() {
        return editCursor;
    }

    /**
     * 测试用：在候选条上滑一下。
     *
     * @param dx 手指的横向位移，负数是向左滑（看后面的候选），正数是向右滑
     */
    void swipeCandidateBarForTest(float dx) {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        long t = SystemClock.uptimeMillis();
        float x = 200f;
        float y = 12f;
        candidateScroll.dispatchTouchEvent(
                MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        candidateScroll.dispatchTouchEvent(
                MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_MOVE, x + dx, y, 0));
        candidateScroll.dispatchTouchEvent(
                MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, x + dx, y, 0));
    }

    /** 测试用：候选栏上方那行拼音此刻显示成什么样（含光标竖线）。 */
    String composingViewTextForTest() {
        return composingView == null || composingView.getText() == null
                ? "" : composingView.getText().toString();
    }

    /** 拼音浮动条的内容 View。它挂在弹层上，**不是**根布局的子 View。 */
    View composingBarForTest() {
        return composingView;
    }

    /** 拼音浮层此刻该不该露着。真机上还要等候选栏挂上窗口才真的弹出来。 */
    boolean composingShownForTest() {
        return composingShown;
    }

    /** 拼音浮层的**最小**高度（像素）。折行时实际高度比它大。 */
    int composingHeightForTest() {
        return dp(COMPOSING_HEIGHT_DP);
    }

    /** 浮层最多折几行。 */
    int composingMaxLinesForTest() {
        return COMPOSING_MAX_LINES;
    }

    /** 浮层宽度重新量过几次。见 {@link #composingMeasureCount}。 */
    int composingMeasureCountForTest() {
        return composingMeasureCount;
    }

    /** 浮层宽度的上限（屏宽的九成）。 */
    int composingWidthCapForTest() {
        return composingWidthCap();
    }

    /**
     * 候选词上下留白之和（像素）。
     *
     * 量留白而不是量高度：候选词的自然高度依赖字体度量，而单元测试跑在没有真实
     * 字体的环境里，那个数不可信。留白是写死的，量得准，而且"留白比内容还占
     * 地方"正是候选栏压缩之后把文字顶破的原因。
     */
    int candidateVerticalPaddingForTest() {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        if (candidateBar == null) {
            return -1;
        }
        for (int i = 0; i < candidateBar.getChildCount(); i++) {
            View child = candidateBar.getChildAt(i);
            if (TAG_CANDIDATE.equals(child.getTag())) {
                return child.getPaddingTop() + child.getPaddingBottom();
            }
        }
        return -1;
    }

    /** 候选栏那一条的高度（像素）。 */
    int barHeightForTest() {
        return dp(BAR_HEIGHT_DP);
    }

    /** 顶栏左边那个面板标题此刻的文字。没开面板时是空串。 */
    String panelTitleForTest() {
        return panelTitleView == null || panelTitleView.getText() == null
                ? "" : panelTitleView.getText().toString();
    }

    /** 候选栏里此刻显示的词（不含没候选时那排工具按钮）。 */
    /** 测试用：拿到引擎，用来直接造词条、查学习账本。 */
    ImeEngine engineForTest() {
        return engine;
    }

    /**
     * 候选还没算完（还挂在后台）。
     *
     * <p>用来证明"按键本身不再等前向"：打完字母的那一刻这里必须是 true，
     * 否则说明又退回主线程同步算了。
     */
    boolean candidatePendingForTest() {
        return pendingCandidateInput != null;
    }

    /** 真正开算过几次（打字过程中应该是 0）。 */
    int candidateComputationsForTest() {
        return candidateComputations;
    }

    /**
     * 候选栏里此刻摆着的词，**不 flush**。
     *
     * <p>给"后台算完会不会自己刷上来"那条测试用：调用方要观察的是异步链路，
     * 一旦 flush 就等于替它把活干完了，测出来永远是通的。
     */
    List<String> visibleCandidatesForTestWithoutFlush() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (candidateBar == null) {
            return out;
        }
        for (int i = 0; i < candidateBar.getChildCount(); i++) {
            View child = candidateBar.getChildAt(i);
            if (child instanceof TextView && TAG_CANDIDATE.equals(child.getTag())) {
                out.add(((TextView) child).getText().toString());
            }
        }
        return out;
    }

    List<String> visibleCandidatesForTest() {
        flushCandidates();
        java.util.List<String> out = new java.util.ArrayList<>();
        if (candidateBar == null) {
            return out;
        }
        for (int i = 0; i < candidateBar.getChildCount(); i++) {
            View child = candidateBar.getChildAt(i);
            if (child instanceof TextView && TAG_CANDIDATE.equals(child.getTag())) {
                out.add(((TextView) child).getText().toString());
            }
        }
        return out;
    }

    /** 候选栏上没候选时那排工具按钮的名字。图标按钮取它的无障碍描述。 */
    List<String> visibleToolsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (toolBar == null || toolBar.getVisibility() != View.VISIBLE) {
            return out;
        }
        for (int i = 0; i < toolBar.getChildCount(); i++) {
            CharSequence name = toolBar.getChildAt(i).getContentDescription();
            if (name != null) {
                out.add(name.toString());
            }
        }
        return out;
    }

    /** 工具按钮那一排。测试要检查它的布局。 */
    View toolBarForTest() {
        return toolBar;
    }

    /**
     * 顶上那一条（从左到右：面板标题 / 拼音串、候选区、工具排、状态）。
     *
     * 面板标题和"返回键盘"都长在这一条上，所以要卡"标题归位了没有""高度没跳"
     * 这些事，量的对象是它，不是键盘区。
     */
    View topBarForTest() {
        return topBar;
    }

    /** 自绘的键盘本体。 */
    KeyboardView keyboardForTest() {
        return keyboard;
    }

    /** 整个输入面板的最外层容器。 */
    View rootViewForTest() {
        return rootView;
    }

    /** 底部那条修饰键（Ctrl/Alt/Shift/剪贴板）。 */
    View modifierBarForTest() {
        return modifierBar;
    }

    /** 现在算不算横屏。 */
    boolean landscapeForTest() {
        return landscape;
    }

    /** 悬浮键盘开着没有。 */
    boolean landscapeFloatForTest() {
        return landscapeFloat;
    }

    /** 相当于用户点了工具栏上那个悬浮按钮。 */
    void toggleFloatForTest() {
        toggleLandscapeFloat();
    }

    /** 相当于用户在设置里选"半屏/全屏"。 */
    void setFullscreenForTest(boolean fullscreen) {
        setLandscapeFullscreen(fullscreen);
    }

    /** 相当于用户在设置里选"铺满/拆两边"。 */
    void setSplitForTest(boolean split) {
        setLandscapeSplit(split);
    }

    /** 联想词区（可以横向滑的那块）。 */
    View candidateScrollForTest() {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        return candidateScroll;
    }

    /** 候选栏里此刻显示的联想词。 */
    List<String> visibleSuggestionsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (candidateBar == null) {
            return out;
        }
        for (int i = 0; i < candidateBar.getChildCount(); i++) {
            View child = candidateBar.getChildAt(i);
            if (child instanceof TextView && TAG_SUGGESTION.equals(child.getTag())) {
                out.add(((TextView) child).getText().toString());
            }
        }
        return out;
    }

    /** 相当于用户点了某个联想词。 */
    void clickSuggestionForTest(String word) {
        if (candidateBar == null) {
            return;
        }
        for (int i = 0; i < candidateBar.getChildCount(); i++) {
            View child = candidateBar.getChildAt(i);
            if (child instanceof TextView && TAG_SUGGESTION.equals(child.getTag())
                    && word.contentEquals(((TextView) child).getText())) {
                child.performClick();
                return;
            }
        }
    }

    /** 引擎给出的联想候选，按顺序。 */
    List<String> currentSuggestionsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (ImeEngine.Suggestion suggestion : currentSuggestions) {
            out.add(suggestion.word);
        }
        return out;
    }

    boolean suggestEnabledForTest() {
        return suggestEnabled;
    }

    boolean modelEnabledForTest() {
        return modelEnabled;
    }

    /** 相当于用户在设置里拨了"使用模型"开关。 */
    void setModelEnabledForTest(boolean enabled) {
        modelEnabled = enabled;
        prefs().edit().putBoolean(KEY_MODEL_ENABLED, enabled).apply();
        if (engine != null) {
            engine.setModelEnabled(enabled);
        }
        refreshCandidates();
    }

    /** 相当于先上屏了某个词，看看候选栏接着联想什么。 */
    void setPreviousWordForTest(String word) {
        if (engine != null) {
            engine.setPreviousWord(word);
        }
        refreshCandidates();
    }

    /** 相当于用户拨了设置面板里的联想开关。 */
    void setSuggestEnabledForTest(boolean enabled) {
        suggestEnabled = enabled;
        prefs().edit().putBoolean(KEY_SUGGEST, enabled).apply();
        refreshCandidates();
    }

    /** 相当于用户点了候选栏里的第几个词。 */
    void selectCandidateForTest(int index) {
        flushCandidates();
        if (index >= 0 && index < currentCandidates.size()) {
            commitCandidate(currentCandidates.get(index));
        }
    }

    /**
     * 第一个候选，没有就是 {@code null}。
     *
     * <p>**不 flush**，直接取屏幕上现在摆着的那个。用户按空格上屏的应该正是
     * 他看到的那个词；如果这里再重算一版完整候选，第一候选可能变了（实测
     * `keeyi` 快版第一是「可以」、完整版第一是「刻意」），于是用户看到「可以」
     * 按下空格却出来「刻意」—— 那是选错词，比慢一点严重得多。
     *
     * <p>候选栏里的东西一直和当前拼音对得上：每次输入变化都会同步摆上快版
     * （见 scheduleCandidates），不会出现"还停在上一个字母"的情况。
     */
    private ImeEngine.Candidate firstCandidateOrNull() {
        return currentCandidates.isEmpty() ? null : currentCandidates.get(0);
    }

    /** 相当于用户点了工具按钮里的某一个。面板打开时"返回键盘"在候选栏上，一起找。 */
    void clickToolForTest(String label) {
        if (clickByDescription(toolBar, label)) {
            return;
        }
        clickByDescription(candidateBar, label);
    }

    /**
     * 直接切到光标面板。
     *
     * 有候选时工具排只剩「收起键盘」一个，`clickToolForTest("光标")` 点不到它 ——
     * 可是"候选态进面板"正是要验的路径之一（工具排得把宽度还回去）。
     */
    void openCursorPanelForTest() {
        showPanel(PANEL_CURSOR);
    }

    private static boolean clickByDescription(ViewGroup group, String label) {
        if (group == null) {
            return false;
        }
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            CharSequence name = child.getContentDescription();
            if (name != null && label.contentEquals(name)) {
                child.performClick();
                return true;
            }
        }
        return false;
    }

    /** 键盘区。面板就摆在这儿，测试要把它渲染出来看。 */
    View keyboardAreaForTest() {
        return keyboardArea;
    }

    /** 面板打开时，那一排上那个"返回键盘"的图标在不在。 */
    boolean backToKeyboardShownForTest() {
        if (toolBar == null || toolBar.getVisibility() != View.VISIBLE) {
            return false;
        }
        for (int i = 0; i < toolBar.getChildCount(); i++) {
            CharSequence name = toolBar.getChildAt(i).getContentDescription();
            if (name != null && "返回键盘".contentEquals(name)) {
                return true;
            }
        }
        return false;
    }

    /** 当前键盘区摆的是键盘还是某块面板。 */
    String activePanelForTest() {
        switch (activePanel) {
            case PANEL_SETTINGS:
                return "settings";
            case PANEL_CURSOR:
                return "cursor";
            case PANEL_CLIPBOARD:
                return "clipboard";
            case PANEL_EMOJI:
                return "emoji";
            case PANEL_KAOMOJI:
                return "kaomoji";
            default:
                return "keyboard";
        }
    }

    /** 在键盘区里按 tag 找一个控件（设置面板的滑块之类）。 */
    View findInKeyboardAreaForTest(Object tag) {
        return keyboardArea == null ? null : keyboardArea.findViewWithTag(tag);
    }

    // -------------------------------------------------- 替换浮层给测试的 ----

    /** 浮层此刻该不该露着（意图，见 {@link #replaceShown}）。 */
    boolean replaceShownForTest() {
        return replaceShown;
    }

    /** 浮层的真窗口开着没有（不带窗口的单元测试里恒为假）。 */
    boolean replacePopupShowingForTest() {
        return replacePopup != null && replacePopup.isShowing();
    }

    /** 「替换」按钮此刻能不能点。 */
    boolean replaceButtonEnabledForTest() {
        return replaceDoButton != null && replaceDoButton.isEnabled();
    }

    /** 框里现在的文字。find 为真取上面那个「查找」框。 */
    String replaceBoxTextForTest(boolean find) {
        EditText box = find ? replaceFindBox : replaceWithBox;
        return box == null ? "" : box.getText().toString();
    }

    /** 点某个框，把它变成接收键盘输入的那一个。 */
    void clickReplaceBoxForTest(boolean find) {
        setReplaceTarget(find ? replaceFindBox : replaceWithBox);
    }

    /** 此刻哪个框在接收键盘输入（1 = 上框，2 = 下框，0 = 都没有）。 */
    int replaceTargetForTest() {
        if (replaceActiveBox == null) {
            return 0;
        }
        return replaceActiveBox == replaceFindBox ? 1 : 2;
    }

    /** 点「替换」按钮。 */
    void clickReplaceButtonForTest() {
        if (replaceDoButton != null) {
            replaceDoButton.performClick();
        }
    }

    /** 点「返回」按钮。 */
    void clickReplaceBackForTest() {
        closeReplacePanel();
    }

    /** 查找框右边那个匹配数量此刻显示的文字（不显示时是空串）。 */
    String replaceCountTextForTest() {
        return replaceFindCount == null ? "" : replaceFindCount.getText().toString();
    }

    /** 那个匹配数量此刻露着没有。 */
    boolean replaceCountVisibleForTest() {
        return replaceFindCount != null && replaceFindCount.getVisibility() == View.VISIBLE;
    }

    /** 这次替换的范围（打开浮层那一刻的选区，见 {@link #replaceScope}）。 */
    String replaceScopeForTest() {
        return replaceScope;
    }

    /** 那个匹配数量控件自己（测试用来量它在查找框里的位置）。 */
    View replaceCountViewForTest() {
        return replaceFindCount;
    }

    /** 查找框自己（测试用来比对它和数量控件是不是同一个容器里的）。 */
    View replaceFindBoxForTest() {
        return replaceFindBox;
    }

    /** 「替换为」那个框（测试用来验多行和换行）。 */
    View replaceWithBoxForTest() {
        return replaceWithBox;
    }

    /** 在底部那条里按 tag 找控件（剪贴板键）。 */
    View findInModifierBarForTest(Object tag) {
        return modifierBar == null ? null : modifierBar.findViewWithTag(tag);
    }

    /** 底部条上某个修饰键的视图 —— 右上角那个标识要量它的位置。 */
    ModifierKeyView modifierViewForTest(Object tag) {
        View found = findInModifierBarForTest(tag);
        return found instanceof ModifierKeyView ? (ModifierKeyView) found : null;
    }

    /** 相当于点了键盘区面板上的某个键（按文字找）。 */
    void clickInKeyboardAreaForTest(String label) {
        if (keyboardArea == null) {
            return;
        }
        View found = findTextIn(keyboardArea, label);
        if (found != null) {
            found.performClick();
        }
    }

    /**
     * 相当于在键盘区面板的某个键上**点一下**，走真实触摸（不是 performClick）。
     *
     * 面板里有的键（「撤回」）把整段触摸自己接管了 —— 那种键没有 OnClickListener，
     * {@code performClick()} 什么都不会发生，只能这么点。
     */
    void tapInKeyboardAreaForTest(String label) {
        if (keyboardArea == null) {
            return;
        }
        View found = findTextIn(keyboardArea, label);
        if (found == null) {
            return;
        }
        long t = SystemClock.uptimeMillis();
        float x = found.getWidth() / 2f;
        float y = found.getHeight() / 2f;
        found.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        found.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, x, y, 0));
    }

    /**
     * 相当于在键盘区面板的某个键上**往上滑**（按文字找）。
     *
     * 面板里的键是普通 TextView，只挂 OnClickListener 的话量不出上滑 —— 这条测试
     * 走的就是 {@link SwipeUpTouch} 那条整段接管的触摸路径，和修饰键那条一样。
     */
    void swipeUpInKeyboardAreaForTest(String label) {
        if (keyboardArea == null) {
            return;
        }
        View found = findTextIn(keyboardArea, label);
        if (found == null) {
            return;
        }
        long t = SystemClock.uptimeMillis();
        float x = found.getWidth() / 2f;
        float y = found.getHeight() / 2f;
        float slop = swipeSlopFor(found) + 1;
        found.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        found.dispatchTouchEvent(MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_MOVE,
                x, y - slop, 0));
        found.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP,
                x, y - slop, 0));
    }

    /** 键盘区里所有按键的文字，测试用来确认面板内容。 */
    List<String> keyboardAreaLabelsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (keyboardArea != null) {
            collectLabels(keyboardArea, out);
        }
        return out;
    }

    /**
     * 键盘区里每个键摆好之后的实际宽高（单位 dp），测试用来卡尺寸。
     *
     * 布局量出来之前是 0，所以测试得先 measure / layout 再调这个方法。
     */
    java.util.Map<String, int[]> keyboardAreaSizesForTest() {
        java.util.Map<String, int[]> out = new java.util.LinkedHashMap<>();
        if (keyboardArea != null) {
            collectSizes(keyboardArea, out);
        }
        return out;
    }

    private void collectSizes(ViewGroup group, java.util.Map<String, int[]> out) {
        float density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            CharSequence name = null;
            if (child instanceof TextView) {
                CharSequence text = ((TextView) child).getText();
                if (text != null && text.length() > 0) {
                    name = text;
                }
            }
            if (name == null) {
                // 图标键没有文字，标签在 contentDescription 上
                CharSequence desc = child.getContentDescription();
                if (desc != null && desc.length() > 0) {
                    name = desc;
                }
            }
            if (name != null) {
                out.put(name.toString(), new int[]{
                        Math.round(child.getWidth() / density),
                        Math.round(child.getHeight() / density)});
                continue;
            }
            if (child instanceof ViewGroup) {
                collectSizes((ViewGroup) child, out);
            }
        }
    }

    /**
     * 键盘区里每个键摆好之后的位置（单位 dp，相对于键盘区左上角），
     * 形如 {left, top, right, bottom}。
     *
     * 尺寸量得出来不代表位置对：光标面板那九个格子要看的是"← → 有没有落在正中间
     * 那一行""四个角是不是真在四个角"。这些光看宽高看不出来，得把坐标也量出来。
     * 同样得先 measure / layout 再调。
     */
    java.util.Map<String, int[]> keyboardAreaBoundsForTest() {
        java.util.Map<String, int[]> out = new java.util.LinkedHashMap<>();
        if (keyboardArea != null) {
            collectBounds(keyboardArea, out, 0, 0);
        }
        return out;
    }

    /**
     * 递归收坐标。{@code getLeft() / getTop()} 是相对父容器的，得一层层把偏移累加
     * 下来，否则嵌在"行 → 列 → 行"里的键量出来全是相对自己那一小格的坐标。
     */
    private void collectBounds(ViewGroup group, java.util.Map<String, int[]> out, int dx, int dy) {
        float density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            int left = dx + child.getLeft();
            int top = dy + child.getTop();
            CharSequence name = null;
            if (child instanceof TextView) {
                CharSequence text = ((TextView) child).getText();
                if (text != null && text.length() > 0) {
                    name = text;
                }
            }
            if (name == null) {
                // 图标键没有文字，标签在 contentDescription 上
                CharSequence desc = child.getContentDescription();
                if (desc != null && desc.length() > 0) {
                    name = desc;
                }
            }
            if (name != null) {
                out.put(name.toString(), new int[]{
                        Math.round(left / density),
                        Math.round(top / density),
                        Math.round((left + child.getWidth()) / density),
                        Math.round((top + child.getHeight()) / density)});
                continue;
            }
            if (child instanceof ViewGroup) {
                collectBounds((ViewGroup) child, out, left, top);
            }
        }
    }

    private static View findTextIn(ViewGroup group, String label) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof TextView && label.contentEquals(((TextView) child).getText())) {
                return child;
            }
            // 图标键没有文字，它的标签挂在 contentDescription 上。
            // 注意 String.contentEquals(null) 会抛 NPE（它内部直接读 cs.length()），
            // 所以这里必须先判空。
            CharSequence desc = child.getContentDescription();
            if (desc != null && label.contentEquals(desc)) {
                return child;
            }
            if (child instanceof ViewGroup) {
                View found = findTextIn((ViewGroup) child, label);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void collectLabels(ViewGroup group, List<String> out) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof TextView) {
                CharSequence text = ((TextView) child).getText();
                if (text != null && text.length() > 0) {
                    out.add(text.toString());
                    continue;
                }
            }
            // 图标键的标签在 contentDescription 上（没有文字可收）
            CharSequence desc = child.getContentDescription();
            if (desc != null && desc.length() > 0) {
                out.add(desc.toString());
                continue;
            }
            if (child instanceof ViewGroup) {
                collectLabels((ViewGroup) child, out);
            }
        }
    }

    /** 点一下底部条上的 Ctrl / Alt / Shift。 */
    void toggleModifierForTest(int which) {
        toggleModifier(which);
    }

    boolean modifierActiveForTest(int which) {
        switch (which) {
            case MOD_CTRL:
                return ctrlSticky;
            case MOD_ALT:
                return altSticky;
            default:
                return shiftSticky;
        }
    }

    static int ctrlForTest() {
        return MOD_CTRL;
    }

    static int altForTest() {
        return MOD_ALT;
    }

    static int shiftForTest() {
        return MOD_SHIFT;
    }

    /** 底部条上那五个键的文字。 */
    List<String> visibleModifiersForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (modifierBar == null) {
            return out;
        }
        for (int i = 0; i < modifierBar.getChildCount(); i++) {
            View child = modifierBar.getChildAt(i);
            // 只算露着的：Ctrl/Alt/Shift 和三个表情入口常驻同一条里，靠可见性切换
            if (child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (child instanceof TextView) {
                out.add(((TextView) child).getText().toString());
            }
        }
        return out;
    }

    /**
     * 底部条上每个键的**布局权重**，按文字索引。
     *
     * 不量像素宽：LinearLayout 里等权就是等宽，而像素宽要先 layout 过才有值，
     * 单元测试里那一步不一定跑过。权重是写死的，量得准。
     */
    java.util.Map<String, Float> modifierWeightsForTest() {
        java.util.Map<String, Float> out = new java.util.LinkedHashMap<>();
        if (modifierBar == null) {
            return out;
        }
        for (int i = 0; i < modifierBar.getChildCount(); i++) {
            View child = modifierBar.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (!(child instanceof TextView)) {
                continue;
            }
            ViewGroup.LayoutParams raw = child.getLayoutParams();
            if (raw instanceof LinearLayout.LayoutParams) {
                out.put(((TextView) child).getText().toString(),
                        ((LinearLayout.LayoutParams) raw).weight);
            }
        }
        return out;
    }

    /** 上滑某个修饰键（测试用）：切换"持续长按"。 */
    void swipeModifierForTest(String label) {
        if (modifierBar == null) {
            return;
        }
        for (int i = 0; i < modifierBar.getChildCount(); i++) {
            View child = modifierBar.getChildAt(i);
            if (!(child instanceof TextView)
                    || !label.equals(((TextView) child).getText().toString())) {
                continue;
            }
            long t = SystemClock.uptimeMillis();
            float x = Math.max(1f, child.getWidth() / 2f);
            float y = Math.max(1f, child.getHeight() / 2f);
            float slop = swipeSlopFor(child) + 1;
            child.dispatchTouchEvent(MotionEvent.obtain(
                    t, t, MotionEvent.ACTION_DOWN, x, y, 0));
            child.dispatchTouchEvent(MotionEvent.obtain(
                    t, t + 10, MotionEvent.ACTION_MOVE, x, y - slop, 0));
            child.dispatchTouchEvent(MotionEvent.obtain(
                    t, t + 20, MotionEvent.ACTION_UP, x, y - slop, 0));
            return;
        }
    }

    /** 点一下某个修饰键（测试用）：不滑动，走的就是"点亮 / 取消持续"那条路。 */
    void tapModifierForTest(String label) {
        View child = modifierChild(label);
        if (child == null) {
            return;
        }
        long t = SystemClock.uptimeMillis();
        float x = Math.max(1f, child.getWidth() / 2f);
        float y = Math.max(1f, child.getHeight() / 2f);
        child.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0));
        child.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, x, y, 0));
    }

    /** 底部那条里文字是 label 的那个键。 */
    private View modifierChild(String label) {
        if (modifierBar == null) {
            return null;
        }
        for (int i = 0; i < modifierBar.getChildCount(); i++) {
            View child = modifierBar.getChildAt(i);
            if (child instanceof TextView
                    && label.equals(((TextView) child).getText().toString())) {
                return child;
            }
        }
        return null;
    }

    /** 某个修饰键此刻是不是"持续长按"。 */
    boolean modifierLockedForTest(String label) {
        if ("Ctrl".equals(label)) {
            return ctrlLocked;
        }
        if ("Alt".equals(label)) {
            return altLocked;
        }
        if ("Shift".equals(label)) {
            return shiftLocked;
        }
        return false;
    }

    void captureClipboardForTest() {
        captureClipboard();
    }

    ClipboardHistory clipboardForTest() {
        return clipboardHistory;
    }

    /** 现在看的是收藏还是历史。 */
    boolean clipboardFavoritesShownForTest() {
        return clipboardShowingFavorites;
    }

    /** 点一下标题栏那个切换按钮。 */
    void toggleClipboardFavoritesForTest() {
        toggleClipboardFavorites();
    }

    /** 长按某一条浮出菜单（菜单项的点击由测试自己去点）。 */
    void longPressClipboardItemForTest(View item) {
        item.performLongClick();
    }

    /** 面板里第 index 个条目，按显示顺序。 */
    View clipboardItemForTest(int index) {
        return index >= 0 && index < clipboardItemViews.size()
                ? clipboardItemViews.get(index) : null;
    }

    int clipboardItemCountForTest() {
        return clipboardItemViews.size();
    }

    /** 菜单里有没有这一项；点它一下。 */
    boolean clipboardMenuHasForTest(String label) {
        return clipboardMenu != null && clipboardMenu.getContentView() != null
                && clipboardMenu.getContentView().findViewWithTag(label) != null;
    }

    void clickClipboardMenuForTest(String label) {
        if (clipboardMenu == null || clipboardMenu.getContentView() == null) {
            return;
        }
        View item = clipboardMenu.getContentView().findViewWithTag(label);
        if (item != null) {
            item.performClick();
        }
    }

    /** 测试用：长按候选条上的某个词（找不到那个词就什么都不做，菜单不会弹出来）。 */
    void longPressCandidateForTest(String word) {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        if (candidateBar == null) {
            return;
        }
        for (int i = 0; i < candidateBar.getChildCount(); i++) {
            View child = candidateBar.getChildAt(i);
            if (!(child instanceof TextView)) {
                continue;
            }
            String shown = ((TextView) child).getText().toString();
            // 纠错学来的词前面有个 ★ 记号（见 makeCandidateView），比对时去掉
            if (shown.equals(word) || shown.equals("★" + word)) {
                showCandidateMenu(child, word);
                return;
            }
        }
    }

    /** 测试用：候选菜单开着吗；开着的话里面有哪些项（按显示顺序）。 */
    List<String> candidateMenuLabelsForTest() {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        List<String> labels = new ArrayList<>();
        if (candidateMenu == null || !candidateMenu.isShowing()
                || candidateMenu.getContentView() == null) {
            return labels;
        }
        ViewGroup menu = (ViewGroup) candidateMenu.getContentView();
        for (int i = 0; i < menu.getChildCount(); i++) {
            View child = menu.getChildAt(i);
            if (child instanceof TextView) {
                labels.add(((TextView) child).getText().toString());
            }
        }
        return labels;
    }

    /** 测试用：点候选菜单里的某一项。 */
    void clickCandidateMenuForTest(String label) {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        if (candidateMenu == null || candidateMenu.getContentView() == null) {
            return;
        }
        View item = candidateMenu.getContentView().findViewWithTag(label);
        if (item != null) {
            item.performClick();
        }
    }

    /**
     * 模拟"编辑界面保存之后把结果交回来"。
     *
     * 真实路径是 ClipboardEditActivity 保存时调 {@link #applyClipboardEdit}，这里直接
     * 调同一个方法，测的是"接住结果"这一半；另一半（界面上打字、点保存）在
     * ClipboardEditActivityTest 里单独测。
     */
    void applyClipboardEditForTest(String original, String edited) {
        applyClipboardEdit(original, edited);
    }

    /**
     * 测试用：把候选栏滚到某个位置，看看下次刷新会不会归零。
     * 直接改 mScrollX —— scrollTo 会按内容宽度钳制，而测试里的候选栏
     * 没经过真实测量布局，钳一下永远是 0，测不出东西。
     */
    void scrollCandidatesForTest(int x) {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        if (candidateScroll == null) {
            return;
        }
        try {
            java.lang.reflect.Field field = View.class.getDeclaredField("mScrollX");
            field.setAccessible(true);
            field.setInt(candidateScroll, x);
        } catch (Exception e) {
            candidateScroll.scrollTo(x, 0);
        }
    }

    int candidateScrollXForTest() {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        return candidateScroll == null ? 0 : candidateScroll.getScrollX();
    }

    /** 候选栏里第 index 个候选的 View —— 测试用它看对齐方式和底色。 */
    View candidateViewForTest(int index) {
        // 候选现在是后台算的，读之前先把它算完（测试保持同步语义）
        flushCandidates();
        if (candidateBar == null || index < 0 || index >= candidateBar.getChildCount()) {
            return null;
        }
        return candidateBar.getChildAt(index);
    }

    /** 当前候选词的原始文本（不带界面上的修饰符号）。 */
    List<String> currentCandidatesForTest() {
        flushCandidates();
        java.util.List<String> out = new java.util.ArrayList<>();
        for (ImeEngine.Candidate candidate : currentCandidates) {
            out.add(candidate.word);
        }
        return out;
    }

    /** 当前候选词各自吃掉几个字母，形如「落:3」。 */
    List<String> candidateConsumedForTest() {
        flushCandidates();
        java.util.List<String> out = new java.util.ArrayList<>();
        for (ImeEngine.Candidate candidate : currentCandidates) {
            out.add(candidate.word + ":" + candidate.consumed);
        }
        return out;
    }

    String loadErrorForTest() {
        return loadError;
    }

    ImeTheme themeForTest() {
        return theme;
    }

    float keyboardHeightForTest() {
        return keyboardHeight;
    }

    /** 按档位号改键盘高度，和设置面板里拖完松手走的是同一条路。 */
    void setKeyboardHeightForTest(int step) {
        keyboardHeight = KeyboardMetrics.scaleForStep(step);
        applyKeyboardHeight();
    }
}
