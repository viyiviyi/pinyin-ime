package com.dsh.pinyinime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 编辑一条剪贴板内容。
 *
 * **为什么是独立界面而不是输入法窗口里的浮层。** 一开始做的是浮层，马上撞上两堵墙：
 *
 *   1. 输入法窗口里的 EditText 不能真的可编辑 —— 系统会把它当成输入目标，而输入
 *      目标恰恰是输入法自己，轻则把当前那个应用的连接顶掉，重则绕成一个圈。所以
 *      那边只能 `TYPE_NULL` + `setKeyListener(null)`，代价是 `isTextEditable()`
 *      为假。
 *   2. 输入法窗口是 `FLAG_NOT_FOCUSABLE` 的，里面的 View 永远拿不到真焦点。
 *
 * 系统的光标绘制同时要求这两条，所以浮层里根本画不出系统光标；自己画一条能显示，
 * 却**点不了、换不了位置** —— 用户报的就是这个。剪贴板里的内容可能很长，改的时候
 * 需要点回中间某处、需要选中一段，自绘光标满足不了。
 *
 * 换成一个真正的 Activity 之后，上面两条统统不存在：这里是普通窗口，EditText 是
 * 普通 EditText，系统光标、点击定位、长按选中、右键粘贴全是现成的。代价是打开时
 * 输入法会先收起来（新界面抢了焦点），关掉之后要重新点一下输入框 —— 别的输入法
 * 也是这么做的。
 *
 * 替换那个浮层保持原样：它最多输入几个字，没有"点回中间"的需求，留在原地更顺手。
 */
public class ClipboardEditActivity extends Activity {

    /** 打开界面时那条内容。保存时靠它找到要改的是哪一条。测试也要读它。 */
    static final String EXTRA_TEXT = "text";

    private static final String PREFS = "settings";
    private static final String KEY_DARK = "dark";

    private boolean dark;
    private EditText box;
    private TextView saveButton;
    private String original = "";

    /**
     * 打开编辑界面。
     *
     * 必须带 `FLAG_ACTIVITY_NEW_TASK` —— 调用方是输入法服务，不是 Activity，
     * 从这个上下文启动的 Activity 没有所属任务栈，不加这个标志系统直接抛异常。
     */
    static void launch(Context context, String text) {
        Intent intent = new Intent(context, ClipboardEditActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(EXTRA_TEXT, text);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 跟随输入法里选的主题，和设置页一个道理：从暗色键盘点进来迎面一道白光是刺眼的
        dark = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_DARK, false);
        String fromIntent = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_TEXT);
        original = fromIntent == null ? "" : fromIntent;
        setTitle("编辑");

        setContentView(buildUi());
        updateSaveButton();
        // 光标落到末尾：改剪贴板内容多半是接着往后补，改中间的人自己点一下就是了
        box.setSelection(box.getText().length());
        box.requestFocus();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(background());
        root.setPadding(dp(16), dp(10), dp(16), dp(14));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView cancel = barButton("取消", false);
        cancel.setOnClickListener(v -> finish());
        bar.addView(cancel);
        // 中间这格把"取消"和"保存"顶到两头
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        saveButton = barButton("保存", true);
        saveButton.setOnClickListener(v -> save());
        bar.addView(saveButton);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        box = new EditText(this);
        box.setText(original);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        box.setTextColor(bodyColor());
        box.setHint("剪贴板内容");
        box.setHintTextColor(hintColor());
        box.setGravity(Gravity.TOP | Gravity.START);
        // 和内容替换那个浮层的框不同，这里的 EditText 是**真的可以编辑的** ——
        // 系统光标、点击定位、选中、粘贴都靠它，见类开头的说明。
        box.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(dark ? 0xFF232427 : 0xFFF6F7F9);
        boxBg.setCornerRadius(dp(10));
        boxBg.setStroke(dp(1), dark ? 0xFF3C4043 : 0xFFDADCE0);
        box.setBackground(boxBg);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                updateSaveButton();
            }
        });
        LinearLayout.LayoutParams boxParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        boxParams.topMargin = dp(10);
        root.addView(box, boxParams);
        return root;
    }

    /** 保存按钮：内容空着就不让点（和替换浮层那边一个口径）。 */
    private void updateSaveButton() {
        if (saveButton == null || box == null) {
            return;
        }
        boolean usable = !box.getText().toString().trim().isEmpty();
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(usable ? accentColor() : (dark ? 0xFF2A2B2E : 0xFFEDEEF0));
        bg.setCornerRadius(dp(8));
        saveButton.setBackground(bg);
        saveButton.setTextColor(usable ? Color.WHITE : hintColor());
        saveButton.setEnabled(usable);
    }

    /**
     * 把改好的内容交回输入法。
     *
     * 输入法和这个界面在**同一个进程**里（同一个 APK，没写 android:process），
     * 所以直接调服务上的方法就行，不需要广播、也不用 startActivityForResult
     * （服务不是 Activity，本来也拿不到那个回调）。
     */
    private void save() {
        String text = box == null ? "" : box.getText().toString();
        if (text.trim().isEmpty()) {
            return;
        }
        PinyinInputMethod ime = PinyinInputMethod.activeService();
        if (ime != null) {
            ime.applyClipboardEdit(original, text);
        }
        finish();
    }

    // ------------------------------------------------------------ 小工具 ----

    private int background() {
        return dark ? 0xFF17181A : Color.WHITE;
    }

    private int accentColor() {
        return dark ? 0xFF8AB4F8 : 0xFF1A73E8;
    }

    private int bodyColor() {
        return dark ? 0xFFE8EAED : 0xFF202124;
    }

    private int hintColor() {
        return 0xFF9AA0A6;
    }

    private TextView barButton(String label, boolean primary) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(18), dp(8), dp(18), dp(8));
        if (!primary) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(dark ? 0xFF232427 : 0xFFF1F3F4);
            bg.setCornerRadius(dp(8));
            view.setBackground(bg);
            view.setTextColor(bodyColor());
        }
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
