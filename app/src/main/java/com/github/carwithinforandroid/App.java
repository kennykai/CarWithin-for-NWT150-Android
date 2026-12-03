package com.github.carwithinforandroid;

import android.app.Application;

import com.github.carwithinforandroid.core.CrashGuard;
import com.github.carwithinforandroid.core.LogFile;

/** 进程启动时就开始记文件日志，投屏服务先于界面起来时也不会丢。 */
public final class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        LogFile.install(this);
        CrashGuard.install(this);
    }
}
