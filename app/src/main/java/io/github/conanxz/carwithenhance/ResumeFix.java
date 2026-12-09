package io.github.conanxz.carwithenhance;

import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.os.Bundle;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 上车续播修正。
 *
 * <p>问题根因（CarWith 4.0.25 真机实证）：车机音频通道建立后，CarWith 立即问 QQ 音乐
 * "有没有当前播放的内容"，但 QQ 音乐冷启动时 MediaSession 还是空的（state=NONE, position=0），
 * 于是判断"没得续"，转而订阅 browsable 歌单列表，最后发 playSongIdAtIndex 播列表第 3 项
 * （= 热门歌单）。约 3~5 秒后 QQ 音乐才把上次的歌曲恢复到会话里，但那时播放命令已经生效了。
 *
 * <p>做法：不改变 CarWith 的调用链（该 bind 的照 bind、该订阅的照订阅），只在最后
 * "播歌单"这一刻把它拦下来，等 QQ 音乐把会话恢复好，再走官方续播等价的
 * MediaController.play()。超时就放行原始命令，保证最差情况等于原行为。
 *
 * <p>关键点（v1.0.1 修正）：CarWith 会<b>补发多条</b>播歌单命令（实测拦截第一条 3 秒后
 * 又来一条，把已恢复的歌顶掉）。所以窗口在拦截后不能关闭，整个接管期内所有播放命令都要拦，
 * 并且 play() 成功后还要守护一段时间，一旦发现被顶掉就再纠回来。
 */
public final class ResumeFix {

    public static final String QQ = "com.tencent.qqmusic";

    /** 等 QQ 音乐恢复会话的上限 */
    private static final long WAIT_MS = 8000L;
    /** 轮询间隔 */
    private static final long POLL_MS = 400L;
    /** 自动播放接管窗口：入口方法调用后这么久内的播放命令都算"上车自动播放" */
    private static final long AUTO_WINDOW_MS = 20000L;
    /** play() 成功后的守护期：期间被顶掉就纠回来 */
    private static final long GUARD_MS = 12000L;
    /** 守护期最大纠正次数 */
    private static final int MAX_RECOVER = 3;

    /** MediaAutoPlayHelper 的混淆类名候选（4.0.25 = ra.a）。用结构校验兜底。 */
    private static final String[] HELPER_CANDIDATES = {"ra.a"};

    private static volatile Context sApp;
    private static volatile long sAutoCtxAt = 0L;
    private static volatile long sGuardUntil = 0L;
    private static volatile String sTargetTitle = null;
    private static volatile boolean sEntryHooked = false;
    private static volatile boolean sCmdHooked = false;
    private static volatile boolean sScanning = false;
    private static volatile boolean sIntercepting = false;
    private static volatile int sScanCount = 0;
    private static volatile int sInterceptCount = 0;
    /** 窗口内非播放类命令的统计（合并成一行输出，避免刷屏） */
    private static final java.util.Map<String, Integer> sOtherCmds =
            new java.util.concurrent.ConcurrentHashMap<String, Integer>();

    private ResumeFix() {}

    static void install(ClassLoader cl, Context app) {
        sApp = app;
        try {
            hookPlayCommand(cl);
        } catch (Throwable t) {
            L.e("安装播放命令拦截失败", t);
        }
        try {
            hookAutoPlayEntry(cl);
        } catch (Throwable t) {
            L.e("安装自动播放入口 hook 失败", t);
        }
    }

    // ==================== Hook 1：自动播放入口（只开时间窗） ====================

    private static void hookAutoPlayEntry(ClassLoader cl) {
        Class<?> helper = findHelper(cl);
        if (helper != null) {
            doHookEntry(helper);
            return;
        }
        L.w("候选类名未命中，启用惰性扫描（应对 CarWith 大版本更新后的类名变化）");
        installLazyScan(cl);
    }

    private static Class<?> findHelper(ClassLoader cl) {
        for (String name : HELPER_CANDIDATES) {
            try {
                Class<?> c = XposedHelpers.findClassIfExists(name, cl);
                if (c == null) {
                    L.w("候选 " + name + " 不存在");
                    continue;
                }
                if (looksLikeHelper(c)) {
                    L.i("候选类命中: " + name);
                    return c;
                }
                L.w("候选 " + name + " 存在但结构不符");
            } catch (Throwable t) {
                L.w("试 " + name + " 出错: " + t);
            }
        }
        return null;
    }

    /**
     * 结构特征匹配（不依赖混淆后的方法名）：
     * 1) 有 (String, boolean) -> void   —— 自动播放入口 g(String, boolean)
     * 2) 有 (String) -> boolean         —— 会话探测 o(String)
     * 3) 有 static () -> 自身类型        —— 单例 l()
     */
    private static boolean looksLikeHelper(Class<?> c) {
        try {
            boolean hasStart = false, hasProbe = false, hasSingleton = false;
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == String.class && p[1] == boolean.class
                        && m.getReturnType() == void.class) {
                    hasStart = true;
                } else if (p.length == 1 && p[0] == String.class && m.getReturnType() == boolean.class) {
                    hasProbe = true;
                } else if (p.length == 0 && Modifier.isStatic(m.getModifiers())
                        && c.equals(m.getReturnType())) {
                    hasSingleton = true;
                }
            }
            return hasStart && hasProbe && hasSingleton;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void doHookEntry(final Class<?> helper) {
        if (sEntryHooked) return;
        Method target = null;
        for (Method m : helper.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == String.class && p[1] == boolean.class
                    && m.getReturnType() == void.class) {
                target = m;
                break;
            }
        }
        if (target == null) {
            L.e("结构匹配到类但找不到入口方法: " + helper.getName());
            return;
        }
        sEntryHooked = true;
        final Method entry = target;
        XposedBridge.hookMethod(entry, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    String pkg = (String) param.args[0];
                    if (!QQ.equals(pkg)) return;
                    sAutoCtxAt = System.currentTimeMillis();
                    sInterceptCount = 0;
                    sTargetTitle = null;
                    sOtherCmds.clear();
                    L.i("上车自动播放开始（" + helper.getName() + "#" + entry.getName()
                            + "），开启接管窗口 " + AUTO_WINDOW_MS + "ms");
                } catch (Throwable t) {
                    L.e("入口 hook 异常", t);
                }
            }
        });
        L.i("已 hook 自动播放入口: " + helper.getName() + "#" + entry.getName());
    }

    private static void installLazyScan(final ClassLoader cl) {
        if (sScanning) return;
        sScanning = true;
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (sEntryHooked) return;
                    if (sScanCount > 8000) return;
                    try {
                        Object r = param.getResult();
                        if (!(r instanceof Class)) return;
                        Class<?> c = (Class<?>) r;
                        if (c.getClassLoader() != cl) return;
                        String n = c.getName();
                        if (n == null || n.length() > 16) return;
                        sScanCount++;
                        if (!looksLikeHelper(c)) return;
                        synchronized (ResumeFix.class) {
                            if (sEntryHooked) return;
                            L.i("惰性扫描命中: " + n);
                            doHookEntry(c);
                        }
                    } catch (Throwable ignored) {
                        // 单个类判断失败不影响整体
                    }
                }
            });
            L.i("惰性扫描已安装");
        } catch (Throwable t) {
            L.e("惰性扫描安装失败", t);
        }
    }

    // ==================== Hook 2：播歌单命令（真正的拦截点） ====================

    /**
     * QQ 音乐第三方 SDK 的 AIDL 代理。类名来自 QQ 音乐官方契约，不随 QQ 音乐/OEM 混淆变化：
     * com.tencent.qqmusic.third.api.contract.IQQMusicApi$Stub$Proxy
     */
    private static void hookPlayCommand(ClassLoader cl) {
        Class<?> proxy = XposedHelpers.findClassIfExists(
                "com.tencent.qqmusic.third.api.contract.IQQMusicApi$Stub$Proxy", cl);
        if (proxy == null) {
            L.e("找不到 IQQMusicApi$Stub$Proxy，播放命令拦截未安装（功能退化为原样）");
            return;
        }
        int hooked = 0;
        for (Method m : proxy.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            // execute(String, Bundle) 同步版 & executeAsync(String, Bundle, Callback) 异步版都挂
            if (p.length >= 2 && p[0] == String.class && p[1] == Bundle.class) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            onCommand(param);
                        } catch (Throwable t) {
                            L.e("播放命令 hook 异常", t);
                        }
                    }
                });
                hooked++;
            }
        }
        if (hooked == 0) {
            L.e("IQQMusicApi$Stub$Proxy 里找不到 execute/executeAsync");
            return;
        }
        sCmdHooked = true;
        L.i("已 hook 播放命令: " + proxy.getName() + " 共 " + hooked + " 个方法");
    }

    private static void onCommand(XC_MethodHook.MethodHookParam param) {
        String cmd = (String) param.args[0];
        if (cmd == null) return;
        boolean isPlay = cmd.startsWith("play") || cmd.contains("playSong");

        boolean inWindow = inAutoWindow();
        boolean inGuard = System.currentTimeMillis() < sGuardUntil;

        if (!isPlay) {
            // 只统计不逐条打，避免每次连接刷几十行噪音
            if (inWindow || inGuard) {
                Integer c = sOtherCmds.get(cmd);
                sOtherCmds.put(cmd, c == null ? 1 : c + 1);
            }
            return;
        }

        if (!inWindow && !inGuard) {
            // 不在接管期：用户自己点的播放，原样放行（不打日志以免刷屏）
            return;
        }

        // 接管期内：一律拦下，绝不交给 QQ 音乐
        param.setResult(null);
        sInterceptCount++;
        int n = sInterceptCount;

        Bundle b = (Bundle) (param.args.length > 1 ? param.args[1] : null);
        if (n == 1) {
            L.i("★ 拦截播歌单命令 [" + cmd + "] 第 1 条，等 QQ 音乐恢复会话（上限 " + WAIT_MS + "ms）");
            L.i("  参数: " + brief(b));
            L.i("  期间其他命令: " + otherCmdsBrief());
            dumpCurrentSession("  拦截时会话", sApp);
            // 延长接管窗口：CarWith 会补发命令，必须全程拦住
            sAutoCtxAt = System.currentTimeMillis();
            startIntercept(param.method, param.thisObject, param.args.clone(), cmd);
        } else {
            L.i("★ 追加拦截 CarWith 补发命令 [" + cmd + "] 第 " + n + " 条 —— 已丢弃");
            L.i("  参数: " + brief(b));
        }
    }

    private static void startIntercept(final java.lang.reflect.Member orig,
                                       final Object self, final Object[] args, final String cmd) {
        if (sIntercepting) return;
        sIntercepting = true;
        final Context ctx = sApp;
        if (ctx == null) {
            sIntercepting = false;
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String title = null;
                try {
                    long t0 = System.currentTimeMillis();
                    title = waitForTitle(ctx, QQ, WAIT_MS);
                    long cost = System.currentTimeMillis() - t0;
                    if (title != null) {
                        L.i("会话已恢复 title=" + title + "，耗时 " + cost + "ms");
                        sTargetTitle = title;
                        ok = play(ctx, QQ);
                        L.i("续播 play() " + (ok ? "成功" : "失败"));
                    } else {
                        L.w("等待超时 " + cost + "ms，未拿到 title");
                    }
                } catch (Throwable t) {
                    L.e("等待/续播过程异常", t);
                } finally {
                    sIntercepting = false;
                }

                if (!ok) {
                    L.w("降级：执行原始播歌单命令");
                    try {
                        XposedBridge.invokeOriginalMethod(orig, self, args);
                        L.i("原始命令已放行");
                    } catch (Throwable t) {
                        L.e("放行原始命令失败", t);
                    }
                    return;
                }

                // play 成功：进入守护期，防止被后续命令/QQ 自身队列顶掉
                guard(ctx);
            }
        }, "cwe-resume").start();
    }

    /** 守护：play 之后的一段时间内持续盯着标题，被顶掉就纠回来 */
    private static void guard(Context ctx) {
        sGuardUntil = System.currentTimeMillis() + GUARD_MS;
        String target = sTargetTitle;
        if (target == null) return;
        L.i("进入守护期 " + GUARD_MS + "ms，目标 title=" + target);
        int recover = 0;
        while (System.currentTimeMillis() < sGuardUntil) {
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                return;
            }
            String cur = currentTitle(ctx, QQ);
            if (cur == null) continue;
            if (target.equals(cur)) continue;
            // 被顶掉了
            if (recover >= MAX_RECOVER) {
                L.w("已被顶成 " + cur + "，纠正次数达上限，放弃守护");
                return;
            }
            recover++;
            L.w("⚠ 被顶成 " + cur + "，第 " + recover + " 次纠回 " + target);
            play(ctx, QQ);
        }
        L.i("守护期结束，最终 title=" + currentTitle(ctx, QQ));
    }

    private static boolean inAutoWindow() {
        long at = sAutoCtxAt;
        return at > 0 && (System.currentTimeMillis() - at) <= AUTO_WINDOW_MS;
    }

    // ==================== 媒体会话操作（系统标准接口，不碰 QQ 音乐内部） ====================

    private static MediaSessionManager msm(Context ctx) {
        return (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
    }

    /** 把窗口内收到的非播放命令合并成一行，例如 hi×4, getFolderList×9 */
    private static String otherCmdsBrief() {
        if (sOtherCmds.isEmpty()) return "无";
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : sOtherCmds.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append("×").append(e.getValue());
        }
        return sb.toString();
    }

    private static String brief(Bundle b) {        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        try {
            for (String k : b.keySet()) {
                Object v = b.get(k);
                String s = String.valueOf(v);
                if (s.length() > 120) s = s.substring(0, 120) + "...";
                sb.append(k).append("=").append(s).append(" | ");
            }
        } catch (Throwable t) {
            sb.append("读取异常:").append(t);
        }
        return sb.toString();
    }

    private static void dumpCurrentSession(String tag, Context ctx) {
        if (ctx == null) return;
        try {
            MediaSessionManager m = msm(ctx);
            if (m == null) {
                L.i(tag + ": MediaSessionManager null");
                return;
            }
            List<MediaController> list = m.getActiveSessions(null);
            if (list == null || list.isEmpty()) {
                L.i(tag + ": 当前无任何媒体会话");
                return;
            }
            boolean found = false;
            for (MediaController mc : list) {
                if (!QQ.equals(mc.getPackageName())) continue;
                found = true;
                MediaMetadata md = mc.getMetadata();
                CharSequence title = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_TITLE);
                CharSequence artist = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_ARTIST);
                int state = mc.getPlaybackState() == null ? -1 : mc.getPlaybackState().getState();
                long pos = mc.getPlaybackState() == null ? -1 : mc.getPlaybackState().getPosition();
                L.i(tag + ": title=" + title + " artist=" + artist + " state=" + state + " pos=" + pos);
            }
            if (!found) L.i(tag + ": 会话列表里没有 QQ 音乐（进程可能还没起来）");
        } catch (Throwable t) {
            L.e(tag + " 失败", t);
        }
    }

    private static String currentTitle(Context ctx, String pkg) {
        try {
            MediaSessionManager m = msm(ctx);
            if (m == null) return null;
            List<MediaController> list = m.getActiveSessions(null);
            if (list == null) return null;
            for (MediaController mc : list) {
                if (!pkg.equals(mc.getPackageName())) continue;
                MediaMetadata md = mc.getMetadata();
                CharSequence cs = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_TITLE);
                if (cs != null && cs.length() > 0) return cs.toString();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String waitForTitle(Context ctx, String pkg, long maxMs) {
        MediaSessionManager m = msm(ctx);
        if (m == null) {
            L.e("MediaSessionManager 为 null");
            return null;
        }
        long end = System.currentTimeMillis() + maxMs;
        int round = 0;
        while (true) {
            round++;
            List<MediaController> list;
            try {
                list = m.getActiveSessions(null);
            } catch (Throwable t) {
                L.e("getActiveSessions 失败（可能缺 MEDIA_CONTENT_CONTROL 权限）", t);
                return null;
            }
            if (list != null) {
                for (MediaController mc : list) {
                    if (!pkg.equals(mc.getPackageName())) continue;
                    MediaMetadata md = mc.getMetadata();
                    CharSequence cs = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_TITLE);
                    if (cs != null && cs.length() > 0) {
                        L.i("  第 " + round + " 轮命中 title=" + cs + "（"
                                + (System.currentTimeMillis() - (end - maxMs)) + "ms）");
                        return cs.toString();
                    }
                }
            }
            if (System.currentTimeMillis() >= end) break;
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
        L.w("共扫 " + round + " 轮未拿到 title");
        return null;
    }

    private static boolean play(Context ctx, String pkg) {
        try {
            MediaSessionManager m = msm(ctx);
            if (m == null) return false;
            List<MediaController> list = m.getActiveSessions(null);
            if (list == null) return false;
            MediaController best = null;
            for (MediaController mc : list) {
                if (!pkg.equals(mc.getPackageName())) continue;
                MediaMetadata md = mc.getMetadata();
                if (md != null && md.getText(MediaMetadata.METADATA_KEY_TITLE) != null) {
                    best = mc;
                    break;
                }
                if (best == null) best = mc;
            }
            if (best == null) {
                L.w("找不到 QQ 音乐的 MediaController");
                return false;
            }
            best.getTransportControls().play();
            return true;
        } catch (Throwable t) {
            L.e("play() 异常", t);
            return false;
        }
    }
}
