package io.github.conanxz.carwithenhance;

import android.app.Application;
import android.content.Context;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 模块入口。
 *
 * <p>CarWith 进程：上车续播修正 + 天气定时与联动刷新。
 * 小米天气进程：接收 CarWith 通知，清零定位缓存并强制刷新天气。
 */
public class HookEntry implements IXposedHookLoadPackage {

    public static final String PKG = "com.miui.carlink";
    public static final String WEATHER_PKG = "com.miui.weather2";

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName) && !WEATHER_PKG.equals(lp.packageName)) return;

        XposedBridge.log("[CarWithEnhance] 注入进程 " + lp.processName);

        try {
            XposedBridge.hookAllMethods(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Context app = (Context) param.thisObject;
                        L.init(app);
                        L.i("==================== CarWithEnhance 启动 ====================");
                        L.i("进程=" + lp.processName + " pid=" + android.os.Process.myPid()
                                + " 包名=" + lp.packageName);
                        if (PKG.equals(lp.packageName)) {
                            ResumeFix.install(lp.classLoader, app);
                            WeatherFix.install(lp.classLoader, app);
                        } else {
                            WeatherAppFix.install(app);
                        }
                        L.i("安装流程结束");
                    } catch (Throwable t) {
                        L.e("初始化失败", t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[CarWithEnhance] hook Application.onCreate 失败: " + t);
        }
    }
}
