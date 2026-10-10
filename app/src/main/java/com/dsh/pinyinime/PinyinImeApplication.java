package com.dsh.pinyinime;

import android.app.Application;

/**
 * 应用入口，只干一件事：把崩溃日志的捕获装到全局。
 *
 * 必须在 Application 里装而不是在输入法服务里装 —— 服务崩了系统的做法是**把它
 * 重新拉起来**，用户看到的只是"闪一下又好了"，现场什么都没留下；而 Activity、
 * 后台线程崩的时候压根不经过服务。装在进程的入口上，这个进程里任何线程的崩溃
 * 都能被抄一份下来。
 */
public class PinyinImeApplication extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        CrashLog.install(this);
    }
}
