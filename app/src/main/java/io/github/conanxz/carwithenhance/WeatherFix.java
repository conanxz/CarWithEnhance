package io.github.conanxz.carwithenhance;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 天气定时刷新与小米天气联动刷新。
 *
 * <p>CarWith 原版成功拿到一次天气后会把周期从 2 分钟退化为 1 小时；本模块改为 3 分钟。
 * 但 CarWith 只是读取小米天气 Provider，不会要求小米天气重新定位，所以跨城市后仍会读到
 * 旧城市。每次 CarWith 拉天气时，本模块以 root 查询小米天气的定位 Provider 触发其真实
 * 重新定位（无界面；需在 SukiSU 授权），再强制联网刷新，完成后让 CarWith 重读一次。
 */
public final class WeatherFix {

    private static final String VM_CLASS = "com.carwith.launcher.card.v2.viewmodel.WeatherViewModel";
    private static final String HELPER_CLASS = "com.carwith.launcher.view.weather.a";
    private static final String WEATHER_PKG = "com.miui.weather2";
    private static final String URI_NETWORK = "content://weather/actualWeatherData/3";
    private static final String URI_NORMAL = "content://weather/actualWeatherData";

    private static final long ORIG_INTERVAL = 3600000L;
    /** 联动刷新发出后等待回音的上限；超时视为天气侧无响应，复位后允许重试。 */
    private static final long IN_FLIGHT_TIMEOUT_MS = 45000L;
    /** 唤醒天气 App 后等待 Provider 变化的上限。 */
    private static final long WAKE_TIMEOUT_MS = 25000L;
    private static final long POLL_MS = 500L;
    private static final boolean DEV_FAST_REFRESH = false;
    private static final long NEW_INTERVAL = DEV_FAST_REFRESH ? 120000L : 180000L;
    private static final long MIN_REQUEST_INTERVAL = 60000L;

    private static volatile boolean sHooked;
    private static volatile boolean sProviderLogged;
    private static volatile int sFetchCount;
    private static volatile boolean sRefreshInFlight;
    private static volatile long sRefreshStartedAt;
    private static volatile boolean sSuppressRefresh;
    private static volatile long sLastRefreshRequestAt;
    private static volatile WeakReference<Object> sLastVm;

    private WeatherFix() {}

    static void install(ClassLoader cl, Context app) {
        Class<?> vm = XposedHelpers.findClassIfExists(VM_CLASS, cl);
        if (vm == null) return;
        if (sHooked) return;
        try {
            app.registerReceiver(new RefreshDoneReceiver(), new IntentFilter(WeatherAppFix.ACTION_DONE));
        } catch (Throwable t) {
            L.e("注册天气刷新回传失败", t);
        }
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
        try {
            hookViewModel(vm, app);
        } catch (Throwable t) {
            L.e("天气联动刷新 hook 安装失败", t);
        }
        sHooked = true;
    }

    /** 每次 WeatherViewModel.d() 都触发一次小米天气联动刷新。 */
    private static void hookViewModel(Class<?> vm, final Context app) {
        XposedBridge.hookAllMethods(vm, "d", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                sLastVm = new WeakReference<Object>(param.thisObject);
                if (!sSuppressRefresh) requestWeatherRefresh(app, "WeatherViewModel.d");
            }
        });
        L.i("已 hook 天气联动刷新入口: WeatherViewModel#d");
    }

    /**
     * 刷新链路（纯 hook，无 root、无界面）：
     * 1) 查一次强制联网 URI，拉起小米天气进程并触发一次联网更新；
     * 2) 广播通知天气侧的 WeatherAppFix（LSPosed 注入在 com.miui.weather2 进程里）
     *    清零定位缓存并重新定位刷新，完成后天气侧回传 ACTION_DONE；
     * 3) 同时轮询 Provider 快照兜底，变化即让 CarWith 重读。
     */
    private static void requestWeatherRefresh(final Context app, String reason) {
        long now = SystemClock.elapsedRealtime();
        if (sRefreshInFlight) {
            long started = sRefreshStartedAt;
            if (started > 0 && now - started > IN_FLIGHT_TIMEOUT_MS) {
                L.w("上次联动刷新超过 " + (IN_FLIGHT_TIMEOUT_MS / 1000)
                        + " 秒无回音，复位后重试");
                sRefreshInFlight = false;
            } else {
                L.i("上一次联动刷新仍在进行，跳过本次请求");
                return;
            }
        }
        if (now - sLastRefreshRequestAt < MIN_REQUEST_INTERVAL) {
            L.i("天气联动刷新距离上次不足 60 秒，跳过");
            return;
        }
        sLastRefreshRequestAt = now;
        sRefreshInFlight = true;
        sRefreshStartedAt = now;
        L.i("请求小米天气联动刷新，来源=" + reason);
        new Thread(() -> {
            Snapshot before = readSnapshot(app);
            // 1) 拉起天气进程 + 以当前缓存位置触发联网更新。
            queryUri(app, URI_NETWORK);
            // 2) 主路径：root 查询天气定位 Provider，触发真实重新定位（无界面）。
            //    Provider 是 signature 权限，仅 root 可过；天气侧收到查询会重新定位
            //    并更新定位缓存（loc.json / prefs），破解其 30 分钟定位缓存闸门。
            boolean relocated = rootRelocate();
            // 3) 以新定位刷新天气数据并写入 Provider。
            queryUri(app, URI_NETWORK);
            // 4) 轮询 Provider，城市或发布时间变化即视为刷新完成。
            long deadline = SystemClock.elapsedRealtime() + WAKE_TIMEOUT_MS;
            Snapshot last = before;
            while (SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(POLL_MS);
                Snapshot current = readSnapshot(app);
                if (current == null) continue;
                last = current;
                if (changed(before, current)) {
                    onWeatherUpdated(true, current.shortText()
                            + (relocated ? " [已重定位]" : " [未重定位]"));
                    return;
                }
            }
            onWeatherUpdated(false, "刷新后 " + (WAKE_TIMEOUT_MS / 1000)
                    + " 秒无变化，最后=" + (last == null ? "无数据" : last.shortText()));
        }, "cwe-weather-request").start();
    }

    /**
     * root 查询小米天气定位 Provider（content://weather.location/），触发其重新定位
     * 并更新定位缓存。需要用户在 SukiSU/Magisk 中授权本模块（com.miui.carlink 进程
     * 内执行 su）。授权后 su 静默放行，无任何界面。
     */
    private static boolean rootRelocate() {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c",
                    "content query --uri content://weather.location/");
            pb.redirectErrorStream(true);
            p = pb.start();
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String line;
            String first = null;
            while ((line = br.readLine()) != null) {
                if (first == null && line.startsWith("Row:")) first = line;
            }
            boolean ok = p.waitFor(20000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    && p.exitValue() == 0;
            if (ok) {
                L.i("root 重定位成功" + (first == null ? "" : " " + first));
            } else {
                L.w("root 重定位失败 exit=" + p.exitValue()
                        + "（请确认已在 SukiSU 授权 com.miui.carlink）");
            }
            return ok;
        } catch (Throwable t) {
            L.w("root 重定位异常: " + t.getClass().getSimpleName() + " " + t.getMessage());
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** 查询一次 Provider 并关闭游标（用于拉起天气进程 / 触发联网更新）。 */
    private static void queryUri(Context app, String uri) {
        Cursor c = null;
        try {
            c = app.getContentResolver().query(Uri.parse(uri), null, null, null, null);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 刷新完成后的统一收口：记录结果并立即让 CarWith 重读一次。 */
    private static void onWeatherUpdated(boolean success, String detail) {
        sRefreshInFlight = false;
        sRefreshStartedAt = 0L;
        L.i("收到小米天气刷新结果 success=" + success + " detail=" + detail);
        if (!success) return;

        Object vm = sLastVm == null ? null : sLastVm.get();
        if (vm == null) {
            L.w("天气已更新，但 WeatherViewModel 已失效，等待下次定时重读");
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                sSuppressRefresh = true;
                L.i("天气已更新，立即让 CarWith 重读一次");
                XposedHelpers.callMethod(vm, "d");
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> sSuppressRefresh = false, 10000L);
            } catch (Throwable t) {
                sSuppressRefresh = false;
                L.e("CarWith 重读天气失败", t);
            }
        }, 500L);
    }

    private static final class RefreshDoneReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !WeatherAppFix.ACTION_DONE.equals(intent.getAction())) return;
            String from;
            try {
                int suid = getSentFromUid();
                String pkg = String.valueOf(suid);
                try {
                    String[] pkgs = context.getPackageManager().getPackagesForUid(suid);
                    if (pkgs != null && pkgs.length > 0) pkg = pkgs[0];
                } catch (Throwable ignored) {
                }
                from = "uid=" + suid + " pkg=" + pkg;
            } catch (Throwable t) {
                from = "unknown(" + t.getClass().getSimpleName() + ")";
            }
            onWeatherUpdated(intent.getBooleanExtra("success", false),
                    "from[" + from + "] " + intent.getStringExtra("detail"));
        }
    }

    private static boolean changed(Snapshot before, Snapshot after) {
        if (before == null) return true;
        return before.publishTime != after.publishTime
                || !before.city.equals(after.city)
                || !before.cityId.equals(after.cityId);
    }

    private static Snapshot readSnapshot(Context app) {
        Cursor c = null;
        try {
            c = app.getContentResolver().query(
                    Uri.parse(URI_NORMAL), null, null, null, null);
            if (c == null || !c.moveToFirst()) return null;
            return new Snapshot(
                    column(c, "city_name", ""),
                    column(c, "city_id", ""),
                    column(c, "publish_time", "0"));
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String column(Cursor c, String name, String fallback) {
        try {
            int i = c.getColumnIndex(name);
            if (i >= 0) {
                String v = c.getString(i);
                if (v != null) return v;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static final class Snapshot {
        final String city;
        final String cityId;
        final long publishTime;

        Snapshot(String city, String cityId, String publishTime) {
            this.city = city;
            this.cityId = cityId;
            long t = 0L;
            try {
                t = Long.parseLong(publishTime);
            } catch (Throwable ignored) {
            }
            this.publishTime = t;
        }

        String shortText() {
            return city + " (" + cityId + ") publish=" + publishTime;
        }
    }

    /** 天气数据拉取入口，保留 Provider 快照埋点。 */
    private static void hookFetch(final Context app, ClassLoader cl) {
        Class<?> helper = XposedHelpers.findClassIfExists(HELPER_CLASS, cl);
        if (helper == null) {
            L.w("找不到 WeatherHelper（" + HELPER_CLASS + "），跳过天气快照埋点");
            return;
        }
        int n = 0;
        for (Method m : helper.getDeclaredMethods()) {
            if (!"e".equals(m.getName())) continue;
            if (!Modifier.isStatic(m.getModifiers())) continue;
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
                    if (delay != ORIG_INTERVAL) return;
                    if (!fromWeatherViewModel()) return;

                    param.args[1] = NEW_INTERVAL;
                    L.i("天气定时 " + ORIG_INTERVAL + " → " + NEW_INTERVAL
                            + "（1 小时改为 " + (NEW_INTERVAL / 1000) + " 秒）");
                    dumpWeatherProvider(app);
                } catch (Throwable t) {
                    L.e("天气 postDelayed 处理异常", t);
                }
            }
        });
        L.i("已 hook 天气定时: Handler#postDelayed（仅 WeatherViewModel 的 1 小时档）"
                + " → 间隔=" + (NEW_INTERVAL / 1000) + " 秒"
                + (DEV_FAST_REFRESH ? " [开发快速验证模式]" : " [正式模式]"));
    }

    private static boolean fromWeatherViewModel() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (StackTraceElement e : st) {
            String cn = e.getClassName();
            if (cn != null && cn.contains("WeatherViewModel")) return true;
        }
        return false;
    }

    private static void dumpWeatherProvider(Context app) {
        if (app == null) return;
        Cursor c = null;
        try {
            c = app.getContentResolver().query(
                    Uri.parse(URI_NORMAL), null, null, null, null);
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
