package com.dsh.pinyinime;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 选一张图当表情包。
 *
 * <p>为什么要一个 Activity：输入法服务不是 Activity，没有
 * {@code startActivityForResult} 可用 —— 而选图一定要拿到回调才知道用户挑了哪张。
 * 这个页面自己没有界面（透明主题），只负责打开系统文件选择器、把选中的图片复制进
 * 私有目录、然后关掉自己。输入法那边靠 onWindowShown 重新铺一次面板来看到新图。
 */
public final class StickerPickActivity extends Activity {

    private static final int REQUEST_PICK = 1;
    /** 表情包不需要 4K 大图：超过这个大小的会被原样存下来，只是显示时缩略。 */
    private static final int MAX_BYTES = 4 * 1024 * 1024;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            // 转屏重建之后不再重开选择器（用户可能已经选完了）
            finish();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        try {
            startActivityForResult(intent, REQUEST_PICK);
        } catch (RuntimeException e) {
            // 有的机器上没有文件选择器（被精简掉的系统）
            Toast.makeText(this, "这台设备上打不开图片选择器", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            finish();
            return;
        }
        Uri uri = data.getData();
        String name = copyIn(uri);
        if (name == null) {
            Toast.makeText(this, "这张图读不出来", Toast.LENGTH_SHORT).show();
        } else {
            EmojiStore.addSticker(this, name);
            Toast.makeText(this, "已加入表情包", Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    /** 复制进 filesDir/stickers，返回文件名；失败返回 null。 */
    private String copyIn(Uri uri) {
        File dir = EmojiStore.stickerDir(this);
        String name = "s_" + System.currentTimeMillis() + extensionOf(uri);
        File target = new File(dir, name);
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(target)) {
            if (in == null) {
                return null;
            }
            byte[] buffer = new byte[16 * 1024];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                total += read;
                if (total > MAX_BYTES) {
                    // 太大就不要了，别把用户的空间吃掉
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    return null;
                }
                out.write(buffer, 0, read);
            }
            out.flush();
            return name;
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            return null;
        }
    }

    /** 扩展名只用来让系统按类型识别，随便给一个也能用；给对了更稳。 */
    private String extensionOf(Uri uri) {
        String type = getContentResolver().getType(uri);
        if (type == null) {
            return ".img";
        }
        if (type.contains("png")) {
            return ".png";
        }
        if (type.contains("gif")) {
            return ".gif";
        }
        if (type.contains("webp")) {
            return ".webp";
        }
        if (type.contains("jpeg") || type.contains("jpg")) {
            return ".jpg";
        }
        return ".img";
    }
}
