package io.github.conanxz.carwithenhance;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.SystemClock;

/**
 * 小米天气侧的联动刷新入口。
 *
 * <p>CarWith 只读 content://weather/actualWeatherData，不会促使小米天气重新定位。
 * 本类注入小米天气进程，收到 CarWith 的通知后：
 * <ol>
 *   <li>清零天气 App 的定位时间缓存；</li>
 *   <li>调用 actualWeatherData/3（强制联网模式）触发重新定位；</li>
 *   <li>轮询 Provider 直到城市或发布时间变化；</li>
 *   <li>广播通知 CarWith 重读天气。</li>
 * </ol>
 *
 * <p>不 Hook Flutter/Dart 业务，也不启动 Activity，全程后台完成。
 */
public final class WeatherAppFix {

    public static final String ACTION_REFRESH =
            "io.github.conanxz.carwithenhance.action.REFRESH_WEATHER";
    public static final String ACTION_DONE =
            "io.github.conanxz.carwithenhance.action.WEATHER_REFRESH_DONE";

    private static final String PREFS = "com.miui.weather2_preferences";
    private static final String URI_NETWORK = "content://weather/actualWeatherData/3";
    private static final String URI_NORMAL = "content://weather/actualWeatherData";
    private static final long TIMEOUT_MS = 20000L;
    private static final long POLL_MS = 500L;

    private static volatile boolean sInstalled;
    private static volatile long sLastRequestAt;

    private WeatherAppFix() {}

    static void install(Context app) {
        if (sInstalled) return;
        try {
            app.registerReceiver(new RefreshReceiver(), new IntentFilter(ACTION_REFRESH));
            sInstalled = true;
            L.i("小米天气联动刷新入口已注册");
        } catch (Throwable t) {
            L.e("注册天气联动刷新入口失败", t);
        }
    }

    private static final class RefreshReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_REFRESH.equals(intent.getAction())) return;
            long now = SystemClock.elapsedRealtime();
            if (now - sLastRequestAt < 3000L) {
                L.i("天气刷新请求过于频繁，忽略");
                return;
            }
            sLastRequestAt = now;
            new Thread(() -> refresh(context), "cwe-weather-refresh").start();
        }
    }

    private static void refresh(Context context) {
        Cursor cursor = null;
        try {
            Snapshot before = readSnapshot(context, URI_NORMAL);
            L.i("小米天气联动刷新开始，当前=" + (before == null ? "无数据" : before.shortText()));

            // 无感重定位：以天气进程自己的身份发地铁到站广播（sender=com.miui.weather2），
            // 走天气自带的 StationArriveUtil.on_station_arrive → startUpdateWeather（带重新定位）。
            try {
                Intent arrive = new Intent("com.miui.stationarrive");
                arrive.setPackage("com.miui.weather2");
                context.sendBroadcast(arrive);
                L.i("已自发地铁到站广播（尝试触发后台重定位）");
            } catch (Throwable t) {
                L.w("自发到站广播失败: " + t.getMessage());
            }

            // /3 会立即返回旧数据，同时在后台重新定位并更新 Provider。
            cursor = context.getContentResolver().query(
                    Uri.parse(URI_NETWORK), null, null, null, null);
            if (cursor != null) cursor.close();
            cursor = null;

            long deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS;
            Snapshot last = before;
            while (SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(POLL_MS);
                Snapshot current = readSnapshot(context, URI_NORMAL);
                if (current == null) continue;
                last = current;
                if (changed(before, current)) {
                    L.i("小米天气联动刷新完成=" + current.shortText());
                    // /3 触发的内存态写回已在本轮完成，此刻清零可存活到下一轮
                    // （3 分钟后）的缓存闸门检查，使其判定过期 → 真定位。
                    zeroLocationCache(context);
                    notifyDone(context, true, current.shortText());
                    return;
                }
            }
            L.w("小米天气联动刷新超时，最后=" + (last == null ? "无数据" : last.shortText()));
            zeroLocationCache(context);
            notifyDone(context, false, last == null ? "无数据" : last.shortText());
        } catch (Throwable t) {
            L.e("小米天气联动刷新异常", t);
            notifyDone(context, false, t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 清零天气的"上次定位时间"缓存（DE 区 prefs，weather 自身读写同一文件）。 */
    private static void zeroLocationCache(Context context) {
        try {
            Context deContext = context.createDeviceProtectedStorageContext();
            android.content.SharedPreferences prefs =
                    deContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean committed = prefs.edit()
                    .putLong("last_location_time", 0L)
                    .putLong("location_success_time", 0L)
                    .commit();
            L.i("已清零定位缓存=" + committed);
        } catch (Throwable t) {
            L.w("清零定位缓存失败: " + t.getMessage());
        }
    }

    private static boolean changed(Snapshot before, Snapshot after) {
        if (before == null) return true;
        return before.publishTime != after.publishTime
                || !before.city.equals(after.city)
                || !before.cityId.equals(after.cityId);
    }

    private static Snapshot readSnapshot(Context context, String uri) {
        Cursor c = null;
        try {
            c = context.getContentResolver().query(
                    Uri.parse(uri), null, null, null, null);
            if (c == null || !c.moveToFirst()) return null;
            return new Snapshot(
                    value(c, "city_name", ""),
                    value(c, "city_id", ""),
                    value(c, "publish_time", "0"),
                    value(c, "temperature", ""));
        } catch (Throwable t) {
            L.w("天气联动读取 Provider 失败: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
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

    private static String value(Cursor c, String column, String fallback) {
        try {
            int i = c.getColumnIndex(column);
            if (i >= 0) {
                String v = c.getString(i);
                if (v != null) return v;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static void notifyDone(Context context, boolean success, String detail) {
        try {
            Intent intent = new Intent(ACTION_DONE);
            intent.setPackage("com.miui.carlink");
            intent.putExtra("success", success);
            intent.putExtra("detail", detail);
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            L.e("回传天气刷新结果失败", t);
        }
    }

    private static final class Snapshot {
        final String city;
        final String cityId;
        final long publishTime;
        final String temperature;

        Snapshot(String city, String cityId, String publishTime, String temperature) {
            this.city = city;
            this.cityId = cityId;
            this.publishTime = parseLong(publishTime);
            this.temperature = temperature;
        }

        String shortText() {
            return city + " (" + cityId + ") " + temperature
                    + " publish=" + publishTime;
        }

        private static long parseLong(String value) {
            try {
                return Long.parseLong(value);
            } catch (Throwable t) {
                return 0L;
            }
        }
    }
}
