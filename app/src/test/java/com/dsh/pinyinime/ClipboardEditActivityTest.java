package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * 剪贴板编辑界面。
 *
 * 这个界面存在的理由见 {@link ClipboardEditActivity} 的类注释：浮层里造不出系统
 * 光标，自绘的那条点不了、换不了位置。所以这里要钉住的恰恰是"浮层给不了的那些
 * 能力"和"结果怎么交回去"：
 *
 *   · 打开时预填原文、光标在末尾；
 *   · 里面的 EditText 是**真的可编辑**的（浮层里那个只能 TYPE_NULL），所以
 *     `setSelection` 能落在中间 —— 这正是"点哪改哪"的前提；
 *   · 内容空着时「保存」置灰；
 *   · 点「保存」把结果交给输入法（同进程直接调）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ClipboardEditActivityTest {

    private ClipboardEditActivity start(String text) {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(),
                ClipboardEditActivity.class);
        intent.putExtra(ClipboardEditActivity.EXTRA_TEXT, text);
        return Robolectric.buildActivity(ClipboardEditActivity.class, intent).create().get();
    }

    private static EditText box(ClipboardEditActivity activity) {
        View root = activity.findViewById(android.R.id.content);
        EditText found = findByType(root, EditText.class);
        assertNotNull("界面上该有一个输入框", found);
        return found;
    }

    private static TextView button(ClipboardEditActivity activity, String label) {
        View root = activity.findViewById(android.R.id.content);
        TextView found = findByText(root, label);
        assertNotNull("界面上该有「" + label + "」这个按钮", found);
        return found;
    }

    @Test
    public void 打开时预填原文且光标在末尾() {
        ClipboardEditActivity activity = start("要改的一条内容");
        EditText box = box(activity);

        assertEquals("该预填原文", "要改的一条内容", box.getText().toString());
        assertEquals("光标该落在末尾（接着往后补是常态）",
                box.getText().length(), box.getSelectionStart());
    }

    /**
     * 输入框是**真的可编辑**的。
     *
     * 这一条是这次改动的全部意义：浮层里那个框为了不变成输入目标只能 TYPE_NULL +
     * keyListener 置空，系统因此不画光标，自绘的光标又不响应点击 —— 用户要的
     * "点一下换位置"就没法实现。这里换成普通 EditText，选中位置想放哪放哪。
     */
    @Test
    public void 输入框可以改光标位置() {
        ClipboardEditActivity activity = start("甲乙丙丁");
        EditText box = box(activity);

        // `isTextEditable()` 是 protected，测试里够不着；它判的就是 keyListener 在不在。
        // 浮层里那个框恰恰是 `setKeyListener(null)`，所以这一条足以把它区分开。
        assertNotNull("输入框该是可编辑的（浮层里那个做不到）", box.getKeyListener());

        box.setSelection(2);
        assertEquals("光标该停在中间那个位置", 2, box.getSelectionStart());

        // 从中间插入，前后都保留 —— 这就是"点哪改哪"
        box.getText().replace(2, 2, "X");
        assertEquals("从中间插进去", "甲乙X丙丁", box.getText().toString());
    }

    @Test
    public void 内容空着时保存置灰() {
        ClipboardEditActivity activity = start("甲");
        TextView save = button(activity, "保存");
        assertTrue("有内容时能保存", save.isEnabled());

        box(activity).setText("");
        assertFalse("清空之后该置灰", save.isEnabled());

        box(activity).setText("   ");
        assertFalse("只有空白也置灰 —— 空条目粘出去什么也没有", save.isEnabled());

        box(activity).setText("乙");
        assertTrue("又有内容了，恢复可点", save.isEnabled());
    }

    /**
     * 点「保存」把改好的内容交给输入法。
     *
     * 输入法和这个界面在同一个进程里，所以走过去的就是一条静态引用（见
     * {@code PinyinInputMethod.activeService}），不用广播、也没有
     * `startActivityForResult` 可用（服务不是 Activity）。
     */
    @Test
    public void 保存把结果交给输入法() {
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        ClipboardHistory history = service.clipboardForTest();
        history.add("原来的内容");
        history.favorite("原来的内容");

        ClipboardEditActivity activity = start("原来的内容");
        box(activity).setText("改过了");
        button(activity, "保存").performClick();

        assertTrue("保存之后界面该关掉", activity.isFinishing());
        assertTrue("历史里改了：" + history.entries(),
                history.entries().contains("改过了"));
        assertTrue("收藏里也一起改了", history.isFavorite("改过了"));
        assertFalse("旧的那条不该还留着", history.isFavorite("原来的内容"));
    }

    /** 点「取消」什么都不动。 */
    @Test
    public void 取消不改任何东西() {
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        ClipboardHistory history = service.clipboardForTest();
        history.add("原来的内容");

        ClipboardEditActivity activity = start("原来的内容");
        box(activity).setText("改过了");
        button(activity, "取消").performClick();

        assertTrue("取消之后界面也该关掉", activity.isFinishing());
        assertTrue("内容一个字都不该变：" + history.entries(),
                history.entries().contains("原来的内容"));
        assertFalse("不该冒出新的一条", history.entries().contains("改过了"));
    }

    // ------------------------------------------------------------ 小工具 ----

    private static <T extends View> T findByType(View root, Class<T> type) {
        if (root == null) {
            return null;
        }
        if (type.isInstance(root)) {
            return type.cast(root);
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = findByType(group.getChildAt(i), type);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static TextView findByText(View root, String label) {
        if (root == null) {
            return null;
        }
        if (root instanceof TextView && label.contentEquals(((TextView) root).getText())) {
            return (TextView) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = findByText(group.getChildAt(i), label);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
