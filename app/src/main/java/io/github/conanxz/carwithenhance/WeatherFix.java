package io.github.conanxz.carwithenhance;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 天气定时刷新修正。
 *
 * <p>问题（CarWith 4.0.25 反编译实证）：天气卡片本身有定时器，但周期会"退化"——
 * <pre>
 * d() = fetchWeather：拉一次天气，然后 postDelayed(runnable, 120000)    // 2 分钟
 * f() = onDataGot   ：数据回来后 postValue，然后调 h()
 * h()              ：removeCallbacksAndMessages(null)
 *                    postDelayed(new a(this), 3600000)                 // 1 小时！
 * </pre>
 * 也就是"首次 2 分钟一刷，只要成功拿到一次数据就退化成 1 小时一刷"。
 * 长途自驾跨城市时，一小时才重读一次天气，看起来就是"天气永远停在出发地"。
 *
 * <p>做法：hook {@link Handler#postDelayed(Runnable, long)}，当延迟恰好是 3600000ms
 * 且调用方在 WeatherViewModel 里时，把它改成 10 分钟。不动 120000（那是首刷/重试节奏）。
 *
 * <p>另附观测埋点：每次天气刷新时读一次系统天气 ContentProvider，把 city_name /
 * publish_time 记进日志——这是判断"改周期到底有没有用"的唯一依据。如果 city_name
 * 一直不变，说明是小米天气自己没重新定位，只改 CarWith 周期解决不了。
 */
public final class WeatherFix {

    /** 目标类（com.carwith 包下的具名类，未被混淆） */
    private static final String VM_CLASS = "com.carwith.launcher.card.v2.viewmodel.WeatherViewModel";
    /** 天气数据拉取封装（类名稳定，方法名 e 为混淆名，靠"静态+单参"兜底） */
    private static final String HELPER_CLASS = "com.carwith.launcher.view.weather.a";

    /** CarWith 原版的"成功后间隔"：1 小时 */
    private static final long ORIG_INTERVAL = 3600000L;

    /**
     * 开发期快速验证开关：true → 2 分钟一刷（配 Fake Location 跑城市用）。
     * <p><b>发布前必须改回 false</b>，否则正式版会每 2 分钟发一次天气请求。
     */
    private static final boolean DEV_FAST_REFRESH = false;
    /** 正式版 10 分钟；开发验证 2 分钟 */
    private static final long NEW_INTERVAL = DEV_FAST_REFRESH ? 120000L : 600000L;

    private static volatile boolean sHooked = false;
    private static volatile boolean sProviderLogged = false;
    private static volatile int sFetchCount = 0;

    private WeatherFix() {}

    static void install(ClassLoader cl, Context app) {
        // 只在实际用到天气卡片的进程里装（多进程中大部分进程没有这个类）
        Class<?> vm = XposedHelpers.findClassIfExists(VM_CLASS, cl);
        if (vm == null) return;
        if (sHooked) return;
        try {
            hookPostDelayed(app);
        } catch (Throwable t) {
            L.e("天气定时 hook 安装失败", t);
        }
        try {
            hookFetch(app, cl);
        } catch (Throwable t) {
            L.e("天气拉取埋点安装失败", t);
        }
    }

    /**
     * 天气数据拉取入口 com.carwith.launcher.view.weather.a#e(WeatherView.b)，
     * 每次刷新都会走这里。挂它只为了打数据快照——能画出"车在动、城市变不变"的时间线。
     */
    private static void hookFetch(final Context app, ClassLoader cl) {
        Class<?> helper = XposedHelpers.findClassIfExists(HELPER_CLASS, cl);
        if (helper == null) {
            L.w("找不到 WeatherHelper（" + HELPER_CLASS + "），跳过天气快照埋点");
            return;
        }
        int n = 0;
        for (java.lang.reflect.Method m : helper.getDeclaredMethods()) {
            if (!"e".equals(m.getName())) continue;
            if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            if (m.getParameterTypes().length != 1) continue;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        L.i("— 天气拉取（第 " + (++sFetchCount) + " 次）");
                        dumpWeatherProvider(app);
                    } catch (Throwable t) {
                        L.e("天气快照异常", t);
                    }
                }
            });
            n++;
        }
        if (n > 0) L.i("已 hook 天气拉取入口: " + HELPER_CLASS + "#e 共 " + n + " 个");
        else L.w("WeatherHelper 里没找到静态 e(单参) 方法");
    }

    private static void hookPostDelayed(final Context app) {
        XposedBridge.hookAllMethods(Handler.class, "postDelayed", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (param.args.length != 2) return;
                    if (!(param.args[1] instanceof Long)) return;
                    long delay = (Long) param.args[1];
                    if (delay != ORIG_INTERVAL) return;      // 只看 1 小时这一档
                    if (!fromWeatherViewModel()) return;     // 别的模块的 1 小时定时不动

                    param.args[1] = NEW_INTERVAL;
                    L.i("天气定时 " + ORIG_INTERVAL + " → " + NEW_INTERVAL + "（1 小时改为 10 分钟）");
                    dumpWeatherProvider(app);
                } catch (Throwable t) {
                    L.e("天气 postDelayed 处理异常", t);
                }
            }
        });
        sHooked = true;
        L.i("已 hook 天气定时: Handler#postDelayed（仅 WeatherViewModel 的 1 小时档）"
                + " → 间隔=" + (NEW_INTERVAL / 1000) + " 秒"
                + (DEV_FAST_REFRESH ? " [开发快速验证模式]" : " [正式模式]"));
    }

    /** 调用栈里是否有 WeatherViewModel —— 用它做收窄，避免误伤其它 1 小时定时 */
    private static boolean fromWeatherViewModel() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (StackTraceElement e : st) {
            String cn = e.getClassName();
            if (cn != null && cn.contains("WeatherViewModel")) return true;
        }
        return false;
    }

    /**
     * 读一次小米天气的 ContentProvider，把关键字段记进日志。
     * 只看数据，不写、不触发刷新——用来回答"刷的是不是新地方"。
     */
    private static void dumpWeatherProvider(Context app) {
        if (app == null) return;
        Cursor c = null;
        try {
            c = app.getContentResolver().query(
                    Uri.parse("content://weather/actualWeatherData"), null, null, null, null);
            if (c == null || !c.moveToFirst()) {
                L.i("天气 Provider: 无数据");
                return;
            }
            StringBuilder sb = new StringBuilder();
            int cols = c.getColumnCount();
            for (int i = 0; i < cols; i++) {
                String v;
                try {
                    v = c.getString(i);
                } catch (Throwable t) {
                    v = "<非文本>";
                }
                if (v != null && v.length() > 40) v = v.substring(0, 40) + "...";
                sb.append(c.getColumnName(i)).append("=").append(v);
                if (i < cols - 1) sb.append(", ");
                if (sb.length() > 400) {
                    sb.append(" ...");
                    break;
                }
            }
            L.i("天气 Provider: " + sb);
            sProviderLogged = true;
        } catch (Throwable t) {
            L.w("读天气 Provider 失败（可能无权限）: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
