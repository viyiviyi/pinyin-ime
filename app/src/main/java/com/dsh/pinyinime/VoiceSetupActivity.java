package com.dsh.pinyinime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.Locale;

/**
 * 下载语音模型的那个界面。
 *
 * <p>为什么要一个界面而不是在键盘上画个转圈：239MB 在手机网络上下几分钟很常见，
 * 用户需要知道还要多久、需要能取消、也需要看见"下完就不用再下了"。这些信息在
 * 键盘那么一小块地方摆不开。
 *
 * <p>下载期间这个界面不能是模态的、也不能自己消失：用户可能切出去回消息，回来
 * 还得看见进度。所以下载线程挂在 Activity 上，Activity 在前台时刷新进度。
 */
public class VoiceSetupActivity extends Activity {

    private static final String PREFS = "settings";
    private static final String KEY_DARK = "dark";

    private boolean dark;
    private ProgressBar bar;
    private TextView status;
    private TextView detail;
    private Button cancelButton;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 界面没了就置 false，让下载线程自己退出来。 */
    private volatile boolean alive = true;

    /** 打开下载界面。调用方是输入法服务，所以要带 NEW_TASK。 */
    static void launch(Context context) {
        Intent intent = new Intent(context, VoiceSetupActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dark = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_DARK, false);
        setTitle("语音输入");
        setContentView(buildUi());
        startDownload();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        super.onDestroy();
    }

    private View buildUi() {
        int bg = dark ? 0xFF1B1B1F : Color.WHITE;
        int fg = dark ? 0xFFEAEAEA : 0xFF202020;
        int sub = dark ? 0xFF9A9A9A : 0xFF666666;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("语音输入需要先下载模型");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTextColor(fg);
        root.addView(title);

        detail = new TextView(this);
        detail.setText("模型 239MB，只下载一次。下完之后语音识别完全在手机本地进行，"
                + "不再需要网络，录音也不会离开这台设备。");
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        detail.setTextColor(sub);
        detail.setPadding(0, dp(10), 0, dp(16));
        root.addView(detail);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setProgress(0);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));

        status = new TextView(this);
        status.setText("准备下载…");
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setTextColor(sub);
        status.setPadding(0, dp(8), 0, dp(20));
        root.addView(status);

        cancelButton = new Button(this);
        cancelButton.setText("取消");
        cancelButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.END;
        root.addView(cancelButton, params);
        return root;
    }

    private void startDownload() {
        if (VoiceModelStore.isReady(this)) {
            onDone();
            return;
        }
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    VoiceModelStore.download(VoiceSetupActivity.this,
                            new VoiceModelStore.Progress() {
                                @Override
                                public boolean onProgress(final long done, final long total) {
                                    if (!alive) {
                                        // 界面关了就别再下了：接着跑完只会白烧流量
                                        return false;
                                    }
                                    handler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            showProgress(done, total);
                                        }
                                    });
                                    return true;
                                }
                            });
                } catch (final IOException e) {
                    if (!alive) {
                        return;
                    }
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            onFailed(e.getMessage());
                        }
                    });
                    return;
                }
                if (!alive) {
                    return;
                }
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        onDone();
                    }
                });
            }
        }, "ime-voice-download");
        thread.setDaemon(true);
        thread.start();
    }

    private void showProgress(long done, long total) {
        int perMille = total <= 0 ? 0 : (int) (done * 1000 / total);
        bar.setProgress(perMille);
        status.setText(String.format(Locale.US, "%d%% · %s / %s",
                perMille / 10, mib(done), mib(total)));
        cancelButton.setText("取消");
    }

    private void onDone() {
        if (isFinishing()) {
            return;
        }
        Toast.makeText(this, "模型下好了，再按住空格就能说话", Toast.LENGTH_LONG).show();
        finish();
    }

    private void onFailed(String message) {
        if (isFinishing()) {
            return;
        }
        bar.setProgress(0);
        status.setText("下载失败：" + (message == null ? "网络不通" : message));
        cancelButton.setText("关闭");
        // 失败不能把已经下到的部分扔掉 —— .part 还留着，下次接着下
        detail.setText("下次按住空格会从断开的地方接着下载，不用从头再来。");
    }

    private static String mib(long bytes) {
        return String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
