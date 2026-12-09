package io.github.conanxz.carwithenhance;

import android.app.Application;
import android.content.Context;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 模块入口 —— CarWith（显示名 CarWith，包名 com.miui.carlink）。
 *
 * <p>当前版本只做一件事：修正"上车续播"被打成"播热门歌单"的问题。
 * 天气定时刷新在后续版本加入。
 *
 * <p>为什么等 Application.onCreate：需要 Context 且目标类此时已可加载；
 * 早于此时机 Xposed 环境未就绪，晚于此时机可能错过车机连接。
 */
public class HookEntry implements IXposedHookLoadPackage {

    public static final String PKG = "com.miui.carlink";

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;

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
                        ResumeFix.install(lp.classLoader, app);
                        WeatherFix.install(lp.classLoader, app);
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
