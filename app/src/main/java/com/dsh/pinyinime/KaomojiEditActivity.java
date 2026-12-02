package com.dsh.pinyinime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 添加一条自己的颜文字。
 *
 * <p>和剪贴板编辑一样要做成独立界面：输入法窗口是 FLAG_NOT_FOCUSABLE 的，里面的
 * EditText 拿不到焦点、画不出系统光标（详见 {@link ClipboardEditActivity} 的类注释）。
 * 这里只输一行短文本，本来用浮层也能凑合，但既然已经有这个现成的形态，就跟着做，
 * 免得再写一套"键盘把字符喂进框里"的逻辑。
 *
 * <p>保存直接写 {@link EmojiStore}，不往回传结果 —— 输入法那边回到前台时会重铺面板，
 * 自然就看到新加的那条。
 */
public final class KaomojiEditActivity extends Activity {

    static void launch(Context context) {
        Intent intent = new Intent(context, KaomojiEditActivity.class);
        // 调用方是输入法服务，不是 Activity；不加这个标志会抛异常
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF5F5F5);
        root.setPadding(dp(20), dp(24), dp(20), dp(16));

        TextView title = new TextView(this);
        title.setText("添加颜文字");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTextColor(0xFF202124);
        root.addView(title, matchWrap());

        TextView hint = new TextView(this);
        hint.setText("用任意字符拼，比如 (๑•̀ㅂ•́)و✧ 。保存之后会出现在颜文字面板最后一格后面。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hint.setTextColor(0xFF5F6368);
        hint.setPadding(0, dp(6), 0, dp(12));
        root.addView(hint, matchWrap());

        EditText box = new EditText(this);
        box.setHint("(｡･ω･｡)");
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        box.setInputType(InputType.TYPE_CLASS_TEXT);
        box.setImeOptions(EditorInfo.IME_ACTION_DONE);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(0xFFFFFFFF);
        boxBg.setCornerRadius(dp(8));
        boxBg.setStroke(dp(1), 0xFFDADCE0);
        box.setBackground(boxBg);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.addView(box, matchWrap());

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        buttons.setPadding(0, dp(16), 0, 0);

        Button cancel = new Button(this);
        cancel.setText("取消");
        cancel.setOnClickListener(v -> finish());
        buttons.addView(cancel, wrapWrap());

        Button save = new Button(this);
        save.setText("保存");
        save.setOnClickListener(v -> {
            EmojiStore.addKaomoji(this, box.getText().toString());
            finish();
        });
        buttons.addView(save, wrapWrap());

        root.addView(buttons, matchWrap());
        setContentView(root);
        box.requestFocus();
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
