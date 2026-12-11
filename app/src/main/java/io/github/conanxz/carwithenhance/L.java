package io.github.conanxz.carwithenhance;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import de.robv.android.xposed.XposedBridge;

/**
 * 日志：同时写 logcat 与目标进程外部目录，方便 adb 直接取。
 * 落盘位置：/sdcard/Android/data/com.miui.carlink/files/carwith_enhance.log
 */
public final class L {

    private static final String TAG = "CarWithEnhance";
    private static final long MAX_SIZE = 512 * 1024;
    private static final String NAME = "carwith_enhance.log";

    private static volatile File sFile;
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private L() {}

    static void init(Context ctx) {
        if (ctx == null || sFile != null) return;
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir == null) dir = ctx.getFilesDir();
            sFile = new File(dir, NAME);
            i("日志文件: " + sFile.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "日志初始化失败", t);
        }
    }

    public static void i(String msg) {
        Log.i(TAG, msg);
        xlog(msg);
        write("I", msg);
    }

    public static void w(String msg) {
        Log.w(TAG, msg);
        xlog(msg);
        write("W", msg);
    }

    public static void e(String msg) {
        Log.e(TAG, msg);
        xlog(msg);
        write("E", msg);
    }

    public static void e(String msg, Throwable t) {
        Log.e(TAG, msg, t);
        write("E", msg + " :: " + (t == null ? "null" : t.getClass().getSimpleName() + ": " + t.getMessage()));
    }

    /** 同时落到 LSPosed 日志（modules.log）：天气进程外部目录不可写时由此兜底可见。 */
    private static void xlog(String msg) {
        try {
            XposedBridge.log("[CarWithEnhance] " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void write(String level, String msg) {
        File f = sFile;
        if (f == null) return;
        try {
            if (f.length() > MAX_SIZE) {
                File old = new File(f.getParentFile(), NAME + ".1");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            FileWriter w = new FileWriter(f, true);
            w.write(FMT.format(new Date()) + " " + level + " " + msg + "\n");
            w.close();
        } catch (Throwable ignored) {
            // 落盘失败不影响功能
        }
    }
}
