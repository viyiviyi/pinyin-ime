package com.dsh.pinyinime;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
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
 * 设置页：怎么启用、模糊音开关、看清到底学到了什么、以及一键清空。
 *
 * "学到了什么"这块是特意做的 —— 一个会自己学习的输入法，如果用户看不见
 * 它学了什么、也没法清掉，用起来是会发毛的。
 */
public class SettingsActivity extends Activity {

    private static final String PREFS = "settings";
    private static final String KEY_FUZZY = "fuzzy";
    private static final String KEY_DARK = "dark";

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

    /** 页面底色。 */
    private int background() {
        return dark ? 0xFF17181A : Color.WHITE;
    }

    private int titleColor() {
        return dark ? 0xFFE8EAED : 0xFF202124;
    }

    private int accentColor() {
        return dark ? 0xFF8AB4F8 : 0xFF1A73E8;
    }

    private int bodyColor() {
        return dark ? 0xFFC9CCD1 : 0xFF3C4043;
    }

    private int hintColor() {
        return dark ? 0xFF9AA0A6 : 0xFF9AA0A6;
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
        fuzzy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        fuzzy.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_FUZZY, true));
        fuzzy.setOnCheckedChangeListener((buttonView, checked) ->
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(KEY_FUZZY, checked).apply());
        LinearLayout.LayoutParams switchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        switchParams.topMargin = dp(8);
        root.addView(fuzzy, switchParams);
        root.addView(hint("改完开关后，重新切一次输入法即可生效。"));

        root.addView(section("学习到的内容"));
        statsView = body("");
        root.addView(statsView);
        appsView = hint("");
        root.addView(appsView);

        Button reset = new Button(this);
        reset.setText("清空全部学习数据");
        reset.setOnClickListener(v -> confirmReset());
        LinearLayout.LayoutParams resetParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        resetParams.topMargin = dp(20);
        root.addView(reset, resetParams);
        root.addView(hint("清空后模型回到内置的出厂状态，内置词库不受影响。"));

        root.addView(section("语音输入"));
        voiceStatusView = body("");
        root.addView(voiceStatusView);
        Button voiceButton = new Button(this);
        voiceButton.setText("下载或重新下载语音模型");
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
        Button shareCrash = new Button(this);
        shareCrash.setText("导出");
        shareCrash.setOnClickListener(v -> shareCrashLog());
        Button clearCrash = new Button(this);
        clearCrash.setText("清空");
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

        StringBuilder sb = new StringBuilder();
        List<UserDictionary.Entry> learned = userDict.entries();
        if (learned.isEmpty()) {
            sb.append("还没有你自己造出来的词。连着打同一串 2 到 10 个字，满 ")
                    .append(UserDictionary.MIN_COUNT).append(" 次才会记进来。\n");
        } else {
            sb.append("你自己造出来的词（连着打满 ")
                    .append(UserDictionary.MIN_COUNT).append(" 次才记）：");
            for (int i = 0; i < Math.min(learned.size(), 12); i++) {
                if (i > 0) {
                    sb.append('、');
                }
                sb.append(learned.get(i).word);
            }
            sb.append('\n');
        }
        for (String pkg : learnedPackages(file)) {
            List<String> top = store.topWords(pkg, 5);
            // 这是**统计**，不是词条：记的是在这个应用里最常打出去的内容，单字当然
            // 也在里面。和上面那份"自己造出来的词"混在一起显示过，用户看成了
            // "自造词里怎么会有单个字"，所以标题里把"最常打出去的"说明白。
            sb.append("在 ").append(pkg).append(" 里最常打出去的词：")
                    .append(String.join("、", top)).append('\n');
        }
        appsView.setText(sb.toString().trim());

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

    /** learning.txt 里以 "A" 开头的行，第二列就是包名（URL 编码过）。 */
    private java.util.List<String> learnedPackages(File file) {
        java.util.List<String> packages = new java.util.ArrayList<>();
        if (!file.exists()) {
            return packages;
        }
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new InputStreamReader(new FileInputStream(file), "UTF-8"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("A\t")) {
                    continue;
                }
                String[] parts = line.split("\t", -1);
                if (parts.length < 3) {
                    continue;
                }
                String pkg = java.net.URLDecoder.decode(parts[1], "UTF-8");
                if (!pkg.isEmpty() && !packages.contains(pkg)) {
                    packages.add(pkg);
                }
            }
        } catch (IOException e) {
            // 同上，读不到就返回已经拿到的部分
        }
        return packages;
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
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        view.setTextColor(titleColor());
        return view;
    }

    private TextView section(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        view.setTextColor(accentColor());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(24);
        params.bottomMargin = dp(6);
        view.setLayoutParams(params);
        return view;
    }

    private TextView body(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        view.setTextColor(bodyColor());
        view.setLineSpacing(dp(4), 1f);
        return view;
    }

    private TextView hint(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        view.setTextColor(hintColor());
        view.setGravity(Gravity.START);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(6);
        view.setLayoutParams(params);
        return view;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
