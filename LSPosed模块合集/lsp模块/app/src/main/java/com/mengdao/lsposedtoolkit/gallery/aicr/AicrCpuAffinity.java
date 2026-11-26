package com.mengdao.lsposedtoolkit.gallery.aicr;


import com.mengdao.lsposedtoolkit.Logs;
import com.mengdao.lsposedtoolkit.gallery.AicrProtocol;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.File;

import de.robv.android.xposed.XposedHelpers;

/**
 * aicr 分析线程的 CPU 亲和性控制。
 *
 * 只作用于 aicr 自己命名的 AISearchWork* 线程（comm 截断到 15 字符，按前缀匹配）。
 * 手动启动与自动分析默认都绑小核 0-3；设置页「加速」会先停止当前分析、
 * 重新开始，再把新线程升到 4-6；再点「降级」回到 0-3。4-6 的「降级」上另有隐藏三连点，可升到 4-7；
 * 4-7 失败静默回 4-6，不退出加速。
 * 绑核结果以读回的真实亲和性为准，失败或超时上报失败。
 * 确认成功后每 3 秒重绑一次：aicr 自己会调 shieldCPU(tid, 4) 把该线程绑回低核。
 * 停止后绑回 0-3。原生库加载失败只记日志，不影响分析。
 */
final class AicrCpuAffinity {

    private static final String MODULE_PACKAGE = "com.mengdao.lsposedtoolkit";
    private static final String LIB_NAME = "libmengdao_cpuaff.so";
    private static final String ABI = "arm64-v8a";
    private static final String TARGET_THREAD = "AISearchWorkThr";
    private static final String AFFINITY_THREAD_NAME = "mengdao-aicr-affinity";
    private static final long REBIND_INTERVAL_MS = 3000L;
    /** 等待绑核结果期间的重试间隔：比维护期短，尽快拿到成功/失败。 */
    private static final long PENDING_RETRY_MS = 500L;
    /** 重启后等待新线程出生的上限；WorkManager 拉起比原先的 3 秒慢。 */
    private static final long BOOST_PENDING_TIMEOUT_MS = 8000L;
    /** 停止→重新开始的整段兜底上限。 */
    private static final long RESTART_TIMEOUT_MS = 12000L;
    private static final int ENOENT = 2;
    private static final int EINVAL = 22;

    static final int MASK_SMALL = 0x0F; // cpu 0-3
    static final int MASK_BIG = 0x70;   // cpu 4-6
    static final int MASK_MAX = 0xF0;   // cpu 4-7，隐藏档

    private static volatile String sModulePath;
    private static boolean sLoadTried;
    private static boolean sAvailable;
    private static volatile boolean sBoosted;
    private static volatile int sBoostState = AicrProtocol.BOOST_STATE_NONE;
    private static volatile boolean sBoostFailed;
    private static HandlerThread sThread;
    private static Handler sHandler;
    private static boolean sThreadInitialized;
    /** 加速的原地重启（停止→重新开始）进行中：保留 PENDING，不检测旧线程。 */
    private static volatile boolean sRestarting;
    private static int sLastResult = Integer.MIN_VALUE;
    /** -2 = 还没见过目标线程，-1 = 已消失，>=0 = 当前 tid。 */
    private static int sLastTid = -2;

    private AicrCpuAffinity() {
    }

    static void init(String modulePath) {
        sModulePath = modulePath;
    }

    /** 是否已确认绑到大核（4-6 或隐藏的 4-7）。 */
    static boolean isBoosted() {
        return sBoostState == AicrProtocol.BOOST_STATE_BOOSTED
                || sBoostState == AicrProtocol.BOOST_STATE_MAX;
    }

    /** 0=0-3，1=等待绑核结果，2=已绑 4-6。 */
    static int boostState() {
        return sBoostState;
    }

    /** 最近一次加速是否失败（仅 0-3 态有意义）。 */
    static boolean boostFailed() {
        return sBoostFailed;
    }

    /** 已加速时回到 0-3；进入加速要先停后起，由 beginRestartBoost 驱动。 */
    static synchronized void toggleBoost() {
        if (sBoostState == AicrProtocol.BOOST_STATE_PENDING
                || sBoostState == AicrProtocol.BOOST_STATE_MAX_PENDING) {
            return;
        }
        if (sBoostState == AicrProtocol.BOOST_STATE_BOOSTED
                || sBoostState == AicrProtocol.BOOST_STATE_MAX) {
            unboost();
        }
    }

    /**
     * 加速前的原地重启：先置 PENDING，等调用方把当前分析停掉再重新开始。
     * 重启完成前不检测线程，避免旧线程消失被当成绑核失败。
     */
    static synchronized boolean beginRestartBoost() {
        if (sBoostState != AicrProtocol.BOOST_STATE_NONE) {
            return false;
        }
        sBoosted = true;
        sBoostState = AicrProtocol.BOOST_STATE_PENDING;
        sBoostFailed = false;
        sRestarting = true;
        sLastTid = -2;
        // 先发 pending，让按钮立即压暗；绑核结果由后续回报覆盖
        notifyReporter();
        startRebind();
        schedulePendingTimeout(RESTART_TIMEOUT_MS);
        return true;
    }

    /** 分析已重新进入运行态：从这里开始计时，等待新线程出生。 */
    static synchronized void finishRestart() {
        if (!sRestarting) {
            return;
        }
        sRestarting = false;
        if (sBoostState != AicrProtocol.BOOST_STATE_PENDING) {
            return;
        }
        sLastTid = -2;
        startRebind();
        schedulePendingTimeout(BOOST_PENDING_TIMEOUT_MS);
    }

    /** 重启失败：按现有规则回 0-3 并置失败，等用户重试。 */
    static synchronized void failRestart() {
        if (!sRestarting) {
            return;
        }
        sRestarting = false;
        if (sBoostState == AicrProtocol.BOOST_STATE_PENDING) {
            failBoost();
        }
    }

    static boolean isRestartingBoost() {
        return sRestarting;
    }

    /** 隐藏手势：仅从 4-6 升到 4-7；失败静默回 4-6，不置失败标记。 */
    static synchronized void activateMax() {
        if (sBoostState != AicrProtocol.BOOST_STATE_BOOSTED) {
            return;
        }
        sBoostState = AicrProtocol.BOOST_STATE_MAX_PENDING;
        sLastTid = -2;
        notifyReporter();
        startRebind();
        schedulePendingTimeout();
    }

    private static void startRebind() {
        Handler handler = handler();
        if (handler != null) {
            handler.removeCallbacks(REBIND);
            handler.post(REBIND);
        } else {
            monitorAndRebind();
        }
    }

    private static void schedulePendingTimeout() {
        schedulePendingTimeout(BOOST_PENDING_TIMEOUT_MS);
    }

    private static void schedulePendingTimeout(long delayMs) {
        Handler handler = handler();
        if (handler != null) {
            handler.removeCallbacks(PENDING_TIMEOUT);
            handler.postDelayed(PENDING_TIMEOUT, delayMs);
        }
    }

    /** 退出加速并绑回 0-3。 */
    static synchronized void stopBoost() {
        unboost();
    }

    /** 自动分析从 0-3 开始，同时清掉上一轮遗留的加速/失败状态。 */
    static synchronized void bindSmall() {
        unboost();
    }

    /** 必须在持有类锁时调用。 */
    private static void unboost() {
        sBoosted = false;
        sRestarting = false;
        sBoostState = AicrProtocol.BOOST_STATE_NONE;
        sBoostFailed = false;
        sLastTid = -2;
        cancelCallbacks();
        postBind(MASK_SMALL);
        notifyReporter();
    }

    private static void cancelCallbacks() {
        Handler handler = sHandler;
        if (handler != null) {
            handler.removeCallbacks(REBIND);
            handler.removeCallbacks(PENDING_TIMEOUT);
        }
    }

    /** 读回亲和性确认已绑到目标档位；只有 pending 态才改变 UI 结果。 */
    private static synchronized void onBindSuccess() {
        if (sBoostState == AicrProtocol.BOOST_STATE_PENDING) {
            sBoostState = AicrProtocol.BOOST_STATE_BOOSTED;
        } else if (sBoostState == AicrProtocol.BOOST_STATE_MAX_PENDING) {
            sBoostState = AicrProtocol.BOOST_STATE_MAX;
        } else {
            return;
        }
        sBoostFailed = false;
        Handler handler = sHandler;
        if (handler != null) {
            handler.removeCallbacks(PENDING_TIMEOUT);
        }
        notifyReporter();
    }

    /** 绑核失败：回 0-3 并置失败标记，等用户重试。 */
    private static synchronized void failBoost() {
        if (sBoostState != AicrProtocol.BOOST_STATE_PENDING) {
            return;
        }
        sBoosted = false;
        sBoostState = AicrProtocol.BOOST_STATE_NONE;
        sBoostFailed = true;
        sLastTid = -2;
        cancelCallbacks();
        postBind(MASK_SMALL);
        notifyReporter();
    }

    /** 4-7 失败：静默回 4-6，不置失败标记、不报红。 */
    private static synchronized void failMax() {
        if (sBoostState != AicrProtocol.BOOST_STATE_MAX_PENDING) {
            return;
        }
        sBoostState = AicrProtocol.BOOST_STATE_BOOSTED;
        sBoostFailed = false;
        Handler handler = sHandler;
        if (handler != null) {
            handler.removeCallbacks(PENDING_TIMEOUT);
        }
        postBind(MASK_BIG);
        notifyReporter();
    }

    private static final Runnable PENDING_TIMEOUT = new Runnable() {
        @Override
        public void run() {
            sRestarting = false;
            if (sBoostState == AicrProtocol.BOOST_STATE_PENDING) {
                if (Logs.ENABLED) {
                    logOnce("boost pending timeout");
                }
                failBoost();
            } else if (sBoostState == AicrProtocol.BOOST_STATE_MAX_PENDING) {
                failMax();
            }
        }
    };

    /** 状态变化后立即回报，设置页不必等 10 秒心跳。 */
    private static void notifyReporter() {
        Handler handler = sHandler;
        if (handler != null) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    AicrStateReporter.reportCurrentNow();
                }
            });
        } else {
            AicrStateReporter.reportCurrentNow();
        }
    }

    private static final Runnable REBIND = new Runnable() {
        @Override
        public void run() {
            if (!sBoosted) {
                return;
            }
            monitorAndRebind();
            Handler handler = sHandler;
            if (handler != null && sBoosted) {
                boolean pending = sBoostState == AicrProtocol.BOOST_STATE_PENDING
                        || sBoostState == AicrProtocol.BOOST_STATE_MAX_PENDING;
                handler.postDelayed(this, pending ? PENDING_RETRY_MS : REBIND_INTERVAL_MS);
            }
        }
    };

    /** 当前档位对应的 CPU 掩码。 */
    private static int targetMask() {
        if (sBoostState == AicrProtocol.BOOST_STATE_MAX_PENDING
                || sBoostState == AicrProtocol.BOOST_STATE_MAX) {
            return MASK_MAX;
        }
        if (sBoostState == AicrProtocol.BOOST_STATE_PENDING
                || sBoostState == AicrProtocol.BOOST_STATE_BOOSTED) {
            return MASK_BIG;
        }
        return MASK_SMALL;
    }

    /**
     * 读目标线程的真实亲和性，和当前档位不一致就重绑。
     * 只有重绑失败才记日志，成功路径静默：aicr 会周期性把线程改回低核，
     * 每次成功重绑都记会让日志被同一事实刷满。
     */
    private static void monitorAndRebind() {
        if (!sBoosted || sRestarting) {
            return;
        }
        if (!load()) {
            return;
        }
        int target = targetMask();
        if (target == MASK_SMALL) {
            return;
        }
        int[] state = new int[2];
        int rc;
        try {
            rc = nativeThreadState(TARGET_THREAD, state);
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                logOnce("thread state failed: " + t);
            }
            return;
        }
        if (rc == -ENOENT) {
            if (sLastTid >= 0) {
                if (Logs.ENABLED) {
                    Logs.d("" + "affinity target thread gone");
                }
                sLastTid = -1;
            } else if (sLastTid == -2) {
                if (Logs.ENABLED) {
                    logOnce("cpu affinity waiting for " + TARGET_THREAD + " thread");
                }
                sLastTid = -1;
            }
            return;
        }
        if (rc < 0) {
            if (Logs.ENABLED) {
                logOnce("thread state failed (errno=" + (-rc) + ")");
            }
            return;
        }
        int tid = state[0];
        int mask = state[1];
        sLastTid = tid;
        if (mask == target) {
            onBindSuccess();
            return;
        }

        int applied = nativeBindThread(target, TARGET_THREAD);
        if (applied == -ENOENT) {
            // 线程暂时不在：保持 pending，由超时兜底
            return;
        }
        int after = -1;
        if (nativeThreadState(TARGET_THREAD, state) == 0) {
            after = state[1];
        }
        if (after == target) {
            onBindSuccess();
            return;
        }
        int errno = applied < 0 ? -applied : EINVAL;
        if (Logs.ENABLED) {
            logOnce(errno == EINVAL
                    ? "cpu affinity blocked by cpuset (errno=22)"
                    : "cpu affinity rebind failed (errno=" + errno + ")");
        }
        if (sBoostState == AicrProtocol.BOOST_STATE_PENDING) {
            failBoost();
        } else if (sBoostState == AicrProtocol.BOOST_STATE_MAX_PENDING) {
            failMax();
        }
    }

    private static void postBind(final int mask) {
        Handler handler = handler();
        if (handler != null) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    bindNow(mask);
                }
            });
        } else {
            bindNow(mask);
        }
    }

    private static void bindNow(int mask) {
        if (!load()) {
            return;
        }
        try {
            int result = nativeBindThread(mask, TARGET_THREAD);
            if (result == -ENOENT) {
                if (Logs.ENABLED) {
                    logOnce("cpu affinity waiting for " + TARGET_THREAD + " thread");
                }
                return;
            }
            if (result < 0) {
                if (Logs.ENABLED) {
                    logOnce("cpu affinity mask=0x" + Integer.toHexString(mask)
                            + " skipped (errno=" + (-result) + ")");
                }
                return;
            }
            if (Logs.ENABLED) {
                logOnce("cpu affinity applied mask=0x" + Integer.toHexString(result));
            }
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                logOnce("cpu affinity failed: " + t);
            }
        }
    }

    /** 同样的结果只写一次日志，避免 3 秒循环刷屏。 */
    private static void logOnce(String message) {
        int hash = message.hashCode();
        if (hash == sLastResult) {
            return;
        }
        sLastResult = hash;
        if (Logs.ENABLED) {
            Logs.d("" + "" + message);
        }
    }

    private static synchronized Handler handler() {
        if (sThreadInitialized) {
            return sHandler;
        }
        sThreadInitialized = true;
        try {
            HandlerThread thread = new HandlerThread(AFFINITY_THREAD_NAME);
            thread.setDaemon(true);
            thread.start();
            sThread = thread;
            sHandler = new Handler(thread.getLooper());
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                Logs.d("" + "affinity thread start failed: " + t);
            }
            sThread = null;
            sHandler = null;
        }
        return sHandler;
    }

    private static boolean load() {
        if (sLoadTried) {
            return sAvailable;
        }
        sLoadTried = true;
        String apk = sModulePath;
        if (apk == null) {
            apk = resolveModuleApk();
        }
        if (apk == null) {
            if (Logs.ENABLED) {
                Logs.d("" + "cpu affinity skipped, module apk unknown");
            }
            return false;
        }
        String zipPath = apk + "!/lib/" + ABI + "/" + LIB_NAME;
        try {
            System.load(zipPath);
            sAvailable = true;
            return true;
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                Logs.d("" + "cpu affinity lib load from apk failed: " + t);
            }
        }
        try {
            File lib = new File(new File(apk).getParentFile(), "lib/" + ABI + "/" + LIB_NAME);
            System.load(lib.getAbsolutePath());
            sAvailable = true;
            return true;
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                Logs.d("" + "cpu affinity lib unavailable: " + t);
            }
        }
        return false;
    }

    /** 兜底：通过 PackageManager 找模块自己的 APK（zygote 路径拿不到时使用）。 */
    private static String resolveModuleApk() {
        try {
            Context context = appContext();
            if (context == null) {
                return null;
            }
            ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(MODULE_PACKAGE, 0);
            return info == null ? null : info.sourceDir;
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                Logs.d("" + "module apk lookup failed: " + t);
            }
            return null;
        }
    }

    private static Context appContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object application = XposedHelpers.callStaticMethod(activityThread, "currentApplication");
            return application instanceof Context ? (Context) application : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static native int nativeBindThread(int mask, String namePrefix);

    private static native int nativeThreadState(String namePrefix, int[] out);
}
