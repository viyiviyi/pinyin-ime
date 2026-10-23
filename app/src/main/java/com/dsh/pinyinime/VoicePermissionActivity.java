package com.dsh.pinyinime;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.widget.Toast;

/**
 * 申请麦克风权限的一个空壳界面。
 *
 * <p>为什么要一个 Activity：输入法服务不是 Activity，没有可以弹系统权限框的地方。
 * 这个界面自己不画任何东西，启动后立刻弹系统那个"允许录音吗"，用户选完就关掉。
 *
 * <p>为什么不在安装时就要这个权限：录音是很少有人主动用的功能，一装就挂牌要
 * 麦克风，多数人会直接不装。真正需要它的时候再问，拒绝的人也知道拒绝的是什么。
 */
public class VoicePermissionActivity extends Activity {

    private static final int REQUEST = 4101;

    /** 有没有录音权限。API 21/22 装的时候就已经授过权了。 */
    static boolean hasPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        return context.checkPermission(Manifest.permission.RECORD_AUDIO,
                Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 去要权限。
     *
     * 必须带 `FLAG_ACTIVITY_NEW_TASK`：调用方是输入法服务，从一个没有 Activity
     * 的上下文启动界面，不加这个标志系统直接抛异常。
     */
    static void request(Context context) {
        Intent intent = new Intent(context, VoicePermissionActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (hasPermission(this)) {
            finish();
            return;
        }
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        if (requestCode != REQUEST) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
            return;
        }
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        // 用户选完这一下之后要回到键盘，而不是停在一个空白界面上。提示放在 Toast 上：
        // 这个界面一闪就没了，写到界面里等于没写。
        Toast.makeText(this, granted
                        ? "已允许录音，再按住空格就能说话"
                        : "没有麦克风权限，语音输入用不了",
                granted ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
        finish();
    }
}
