package com.dsh.pinyinime;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.dsh.pinyin.engine.ImeEngine;
import com.dsh.pinyin.engine.LearningStore;
import com.dsh.pinyin.engine.ModelConfig;
import com.dsh.pinyin.engine.UserDictionary;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.List;

/**
 * 设置页：怎么启用、模糊音开关、学习数据的**计数**与一键清空。
 *
 * <p>早期这里还列了"你造过哪些词""在哪个应用里最常打什么"，本意是让用户看得见
 * 输入法学了什么。用户后来指出那是隐私数据（"不用显示出用户创建了哪些词上屏了
 * 哪些词"）—— 拿起手机的人不该看到上一个用户的输入内容。所以现在只显示**几条规定几**，
 * 具体是哪些词一律不显示，清理入口保留。
 */
public class SettingsActivity extends Activity {

    private static final String PREFS = "settings";
    private static final String KEY_FUZZY = "fuzzy";
    private static final String KEY_DARK = "dark";
    /** 和输入法里那个开关同名，关掉就退回纯词库排序。 */
    private static final String KEY_MODEL_ENABLED = "modelEnabled";
    private static final String KEY_BIGRAM_RANKING = "bigramRanking";
    private static final String KEY_RERANK = "candidateRerank";

    private boolean dark;

    private TextView statsView;
    private TextView appsView;
    private TextView crashCountView;
    private TextView voiceStatusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 跟随输入法里选的主题。用户把键盘调成暗色之后，从这里点进来
        // 迎面一道白光是很刺眼的。
        dark = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_DARK, false);
        setContentView(buildUi());
        reloadStats();
    }

    // 和输入法面板同一套色（见 ImeTheme）：冷调浅灰蓝底、白色卡片、唯一明蓝主色。
    // 原来底色是纯白、正文深灰、强调色偏蓝紫，开关还是系统默认的绿色 —— 和键盘
    // 里那套蓝白面板对不上，像两个应用拼起来的。

    /** 页面底色。 */
    private int background() {
        return dark ? 0xFF0F141D : 0xFFEEF2F9;
    }

    private int cardColor() {
        return dark ? 0xFF1D2532 : 0xFFFFFFFF;
    }

    private int titleColor() {
        return dark ? 0xFFF0F3FA : 0xFF1B2333;
    }

    private int accentColor() {
        return dark ? 0xFF8FB0FF : 0xFF3366FF;
    }

    private int accentSoft() {
        return dark ? 0xFF22324F : 0xFFE1EBFF;
    }

    private int bodyColor() {
        return dark ? 0xFFDDE4F0 : 0xFF344055;
    }

    private int hintColor() {
        return dark ? 0xFF8C99AE : 0xFF6B7790;
    }

    private int dividerColor() {
        return dark ? 0xFF2D394C : 0xFFD7DEEB;
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radiusDp));
        return bg;
    }

    /** 把一行开关包进白色圆角卡片里。 */
    private View card(View child) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(rounded(cardColor(), 16));
        box.setPadding(dp(14), dp(4), dp(12), dp(4));
        box.addView(child, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    /** 页面里的主/次按钮，统一成胶囊。 */
    private Button pill(String text, boolean primary) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setStateListAnimator(null);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(18), dp(12), dp(18), dp(12));
        if (primary) {
            button.setBackground(rounded(accentColor(), 24));
            button.setTextColor(dark ? 0xFF101827 : 0xFFFFFFFF);
        } else {
            button.setBackground(rounded(cardColor(), 24));
            button.setTextColor(accentColor());
        }
        return button;
    }

    /** 开关的配色跟输入法设置面板一致：打开明蓝、关闭灰轨。 */
    private void tintSwitch(Switch sw) {
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        int uncheckedThumb = dark ? 0xFF8C99AE : 0xFF9AA6B8;
        int checkedThumb = dark ? 0xFF101827 : 0xFFFFFFFF;
        sw.setThumbTintList(new ColorStateList(states, new int[]{checkedThumb, uncheckedThumb}));
        sw.setTrackTintList(new ColorStateList(states, new int[]{accentColor(), dividerColor()}));
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        sw.setTextColor(bodyColor());
        sw.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        sw.setPadding(dp(2), dp(8), dp(2), dp(8));
        sw.setShowText(false);
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(24));
        root.setBackgroundColor(background());
        scroll.addView(root);

        root.addView(title("拼音输入法"));
        root.addView(body("内置约 0.5M 参数的可训练模型。它会自己学两件事：\n" +
                "· 你在不同应用里各自爱用什么词；\n" +
                "· 你选错词、删掉重选之后，真正想要的是哪个词。"));

        root.addView(section("启用方法"));
        root.addView(body("1. 系统设置 → 语言和输入法 → 管理输入法\n" +
                "2. 勾选「拼音输入法」\n" +
                "3. 在任意输入框里把当前输入法切到它"));

        root.addView(section("输入选项"));
        Switch fuzzy = new Switch(this);
        fuzzy.setText("模糊音（zh/z、ch/c、sh/s、前后鼻音）");
        // Switch 和 Button 不会自动跟随页面配色：默认主题给的是黑字，
        // 暗色主题的深色底上就只剩一片黑，看不见字。
        tintSwitch(fuzzy);
        fuzzy.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_FUZZY, true));
        fuzzy.setOnCheckedChangeListener((buttonView, checked) ->
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(KEY_FUZZY, checked).apply());
        LinearLayout.LayoutParams switchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        switchParams.topMargin = dp(8);
        root.addView(card(fuzzy), switchParams);
        root.addView(hint("模糊音这一项要重新切一次输入法才生效（引擎是按它建的）。"
                + "下面几个开关改完立刻生效，不用切换输入法。"));

        Switch model = new Switch(this);
        model.setText("使用模型（关掉只用词库，候选立刻出）");
        tintSwitch(model);
        model.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_MODEL_ENABLED, true));
        model.setOnCheckedChangeListener((buttonView, checked) -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_MODEL_ENABLED, checked).apply();
            PinyinInputMethod.applyLiveSettings();
        });
        LinearLayout.LayoutParams modelParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        modelParams.topMargin = dp(16);
        root.addView(card(model), modelParams);
        root.addView(hint("关掉之后不再有模型解码出来的整句候选，也不再按上下文重排；"
                + "候选就是词库查表加字频，打字不会因为等模型而变慢。"));

        Switch bigram = new Switch(this);
        bigram.setText("用文字链排序（每个字后面最常接什么字）");
        tintSwitch(bigram);
        bigram.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_BIGRAM_RANKING, false));
        bigram.setOnCheckedChangeListener((buttonView, checked) -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_BIGRAM_RANKING, checked).apply();
            PinyinInputMethod.applyLiveSettings();
        });
        LinearLayout.LayoutParams bigramParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bigramParams.topMargin = dp(16);
        root.addView(card(bigram), bigramParams);
        Switch rerank = new Switch(this);
        rerank.setText("模型接管候选顺序（重排器）");
        tintSwitch(rerank);
        rerank.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_RERANK, false));
        rerank.setOnCheckedChangeListener((buttonView, checked) -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_RERANK, checked).apply();
            PinyinInputMethod.applyLiveSettings();
        });
        LinearLayout.LayoutParams rerankParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rerankParams.topMargin = dp(16);
        root.addView(card(rerank), rerankParams);
        root.addView(hint("关（默认）：候选顺序全部由词库、词频、用户学习和字频规则决定。"
                + "开：3M 的重排器按上下文给全部候选排序。实测它会把常用字挤到后面"
                + "（前 20 覆盖率 98.9% → 69.1%），除非你在特定场景觉得更好，别开。"));

        root.addView(hint("从语料里统计的「相邻两个字」链条，505KB、查表即得。"
                + "它只看前一个字，长句上明显不如模型准（实测「苹果」能救回来，"
                + "「会议」这类要靠更长的上下文）。开不开随你，改完立刻生效。"));

        root.addView(section("学习到的内容"));
        statsView = body("");
        root.addView(statsView);
        appsView = hint("");
        root.addView(appsView);

        Button reset = pill("清空全部学习数据", false);
        reset.setOnClickListener(v -> confirmReset());
        LinearLayout.LayoutParams resetParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        resetParams.topMargin = dp(20);
        root.addView(reset, resetParams);
        root.addView(hint("清空后模型回到内置的出厂状态，内置词库不受影响。"));

        root.addView(section("语音输入"));
        voiceStatusView = body("");
        root.addView(voiceStatusView);
        Button voiceButton = pill("下载或重新下载语音模型", true);
        voiceButton.setOnClickListener(v -> openVoiceSetup());
        LinearLayout.LayoutParams voiceParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        voiceParams.topMargin = dp(12);
        root.addView(voiceButton, voiceParams);
        root.addView(hint("按住空格 380 毫秒开始说话，松手上屏，手指往上滑出去再松手就不上屏。\n"
                + "模型 239MB，只下载一次，之后识别完全在手机本地进行，录音不会离开设备。"));

        root.addView(section("崩溃日志"));        crashCountView = body("");
        root.addView(crashCountView);
        root.addView(hint("输入法崩了之后系统会立刻把它拉起来，看着就像「闪了一下」。\n"
                + "这里记下了每一次的现场（版本、机型、屏幕和窗口尺寸、异常堆栈），"
                + "导出成文本发给开发者就能定位。"));

        LinearLayout crashRow = new LinearLayout(this);
        crashRow.setOrientation(LinearLayout.HORIZONTAL);
        Button shareCrash = pill("导出", true);
        shareCrash.setOnClickListener(v -> shareCrashLog());
        Button clearCrash = pill("清空", false);
        clearCrash.setOnClickListener(v -> {
            CrashLog.clear(this);
            reloadStats();
        });
        LinearLayout.LayoutParams crashParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        crashParams.topMargin = dp(16);
        crashRow.addView(shareCrash, crashParams);
        crashRow.addView(clearCrash, crashParams);
        root.addView(crashRow);

        return scroll;
    }

    /**
     * 把崩溃日志导出成一段文本发出去。
     *
     * 走 {@code ACTION_SEND} 的纯文本，不带附件 —— 不用配 FileProvider，用户发到
     * 微信、邮件、备忘录哪儿都行，开发者收到直接能看。末尾再附一份**当前**的诊断
     * 信息（屏幕、窗口、键盘的尺寸和位置）：很多问题（比如横屏键盘没铺满）并不伴随
     * 崩溃，用户"导出一次"就能连这个一起带上。
     */
    private void shareCrashLog() {
        String logs = CrashLog.readAll(this);
        String text = (logs.isEmpty() ? "（还没有记录到崩溃）\n" : logs)
                + "\n===== 当前诊断信息 =====\n" + CrashLog.snapshot(this);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, "拼音输入法崩溃日志");
        intent.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(intent, "导出崩溃日志"));
    }

    // ------------------------------------------------------------ 统计 ----

    private void reloadStats() {
        LearningStore store = new LearningStore();
        File file = new File(getFilesDir(), "learning.txt");
        if (file.exists()) {
            try (InputStreamReader reader = new InputStreamReader(
                    new FileInputStream(file), "UTF-8")) {
                store.load(reader);
            } catch (IOException e) {
                // 读不了就当没学过，页面上照常显示 0
            }
        }

        UserDictionary userDict = loadUserDictionary();

        statsView.setText("累计上屏：" + store.totalCommits() + " 次\n"
                + "记录过的应用：" + store.trackedApps() + " 个\n"
                + "纠错上下文：" + store.correctionEntries() + " 条\n"
                + "救回来的拼错输入：" + store.inputFixEntries() + " 个\n"
                + "自动建立的词条：" + userDict.size() + " 条\n"
                + "模型：" + describeModel());

        // **不在界面上列出学到的词。**
        //
        // 用户明确说过：「不用显示出用户创建了哪些词上屏了哪些词。那是隐私数据。」
        // 原来这里把"你自己造出来的词"前 12 条、以及每个应用里最常打出去的 5 个词
        // 都摊在设置页上 —— 等于把用户的输入内容直接展示在任何一个拿起手机的人面前。
        // 现在只留计数（几条规定几，不含内容），具体是什么一律不显示。
        appsView.setText("学过的词和在各应用里常打的内容属于你的隐私，不在界面上显示。"
                + "想清掉的话点下面的按钮。");

        int crashes = CrashLog.count(this);
        crashCountView.setText(crashes == 0
                ? "还没有记录到崩溃。"
                : "记录了 " + crashes + " 次崩溃，导出后可以发给开发者分析。");

        voiceStatusView.setText(VoiceModelStore.isReady(this)
                ? "模型已就绪，可以直接用语音输入。"
                : "还没下载模型。按住空格时会先带你去下载。");
    }

    /** 打开语音模型的下载界面。已经下好了的先确认一次再删，免得手滑白下 239MB。 */
    private void openVoiceSetup() {
        if (!VoiceModelStore.isReady(this)) {
            VoiceSetupActivity.launch(this);
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("重新下载模型")
                .setMessage("会先删掉现在这份 239MB 的模型，再从头下一遍。")
                .setPositiveButton("重新下载", (dialog, which) -> {
                    VoiceModelStore.clear(this);
                    VoiceSetupActivity.launch(this);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private UserDictionary loadUserDictionary() {
        UserDictionary userDict = new UserDictionary();
        File file = new File(getFilesDir(), "userdict.txt");
        if (file.exists()) {
            try (InputStreamReader reader = new InputStreamReader(
                    new FileInputStream(file), "UTF-8")) {
                userDict.load(reader);
            } catch (IOException e) {
                // 读不到就当没造过词
            }
        }
        return userDict;
    }

    /**
     * 模型现在**只读**：在线训练砍掉之后权重不再写回，用的永远是内置那份。
     *
     * <p>旧版本会在设备上训练并把权重写到 {@code files/model.bin}，装过老版本的机器上
     * 那个文件还在。它不会再被读到（格式也已经是旧的），留着只占空间，所以在这里
     * 说一声，清理入口是下面的「清空学习数据」。
     */
    private String describeModel() {
        String base = "内置预训练模型（" + ModelConfig.paramCount()
                + " 参数，不会随使用改变）";
        File stale = new File(getFilesDir(), "model.bin");
        if (stale.exists()) {
            return base + "\n旧版本留下的模型文件："
                    + String.format(java.util.Locale.US, "%.0f KB", stale.length() / 1024.0)
                    + "，已经用不上了，可在下面清空";
        }
        return base;
    }

    // ------------------------------------------------------------ 清空 ----

    private void confirmReset() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("清空学习数据")
                .setMessage("会删掉学到的偏好、纠错记录和自造词条，输入法回到出厂状态。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", (dialog, which) -> doReset())
                .show();
    }

    private void doReset() {
        // 先清内存里的那份：输入法服务可能还活着，它手里有一份旧数据，
        // 不一起清掉的话下一次落盘又会把删掉的文件写回来
        ImeEngine engine = PinyinInputMethod.activeEngine();
        if (engine != null) {
            engine.resetLearning();
        }
        for (String name : new String[]{"model.bin", "learning.txt", "apps.txt", "userdict.txt"}) {
            File file = new File(getFilesDir(), name);
            if (file.exists() && !file.delete()) {
                Toast.makeText(this, "删除 " + name + " 失败", Toast.LENGTH_SHORT).show();
            }
        }
        reloadStats();
        Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------ 小工具 ----

    private TextView title(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        view.setTextColor(titleColor());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(10);
        view.setLayoutParams(params);
        return view;
    }

    private TextView section(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setLetterSpacing(0.08f);
        view.setTextColor(accentColor());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(28);
        params.bottomMargin = dp(8);
        params.leftMargin = dp(4);
        view.setLayoutParams(params);
        return view;
    }

    private TextView body(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        view.setTextColor(bodyColor());
        view.setLineSpacing(dp(5), 1f);
        return view;
    }

    private TextView hint(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        view.setTextColor(hintColor());
        view.setLineSpacing(dp(3), 1f);
        view.setGravity(Gravity.START);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        params.leftMargin = dp(4);
        params.rightMargin = dp(4);
        view.setLayoutParams(params);
        return view;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
