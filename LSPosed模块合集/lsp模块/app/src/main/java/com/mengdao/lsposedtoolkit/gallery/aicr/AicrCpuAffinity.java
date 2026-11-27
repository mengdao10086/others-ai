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
 * 手动启动与自动分析默认都绑小核 0-3；设置页「加速」直接把现有线程升到 4-6
 * （未运行则先启动，线程出现后绑一次）；再点「降级」回到 0-3。
 * 绑核结果以读回的真实亲和性为准，失败或超时上报失败。
 * shieldCPU/bindCPU 被屏蔽后改为 60 秒健康检查；屏蔽未生效时保留 3 秒重绑。
 * 停止后绑回 0-3。原生库加载失败只记日志，不影响分析。
 */
final class AicrCpuAffinity {

    private static final String MODULE_PACKAGE = "com.mengdao.lsposedtoolkit";
    private static final String LIB_NAME = "libmengdao_cpuaff.so";
    private static final String ABI = "arm64-v8a";
    private static final String TARGET_THREAD = "AISearchWorkThr";
    private static final String AFFINITY_THREAD_NAME = "mengdao-aicr-affinity";
    /** 屏蔽 hook 未生效时的兜底重绑周期：aicr 会周期性地把线程拉回小核。 */
    private static final long REBIND_INTERVAL_MS = 3000L;
    /** 屏蔽 hook 生效后的健康检查周期。 */
    private static final long HEALTH_CHECK_INTERVAL_MS = 60000L;
    /** 等待绑核结果期间的重试间隔：比维护期短，尽快拿到成功/失败。 */
    private static final long PENDING_RETRY_MS = 500L;
    /** 健康检查发现线程消失后，短轮询等新线程的上限次数（每次 500ms）。 */
    private static final int MISSING_POLL_LIMIT = 16;
    /** 启动/重试后等待新线程出生与 cgroup 放宽的上限；WorkManager 拉起比原先的 3 秒慢。 */
    private static final long BOOST_PENDING_TIMEOUT_MS = 15000L;
    private static final int ENOENT = 2;
    private static final int EINVAL = 22;

    private static final int MONITOR_UNKNOWN = 0;
    private static final int MONITOR_FOUND = 1;
    private static final int MONITOR_MISSING = 2;

    static final int MASK_SMALL = 0x0F; // cpu 0-3
    static final int MASK_BIG = 0x70;   // cpu 4-6

    private static volatile String sModulePath;
    private static boolean sLoadTried;
    private static boolean sAvailable;
    private static volatile boolean sBoosted;
    private static volatile int sBoostState = AicrProtocol.BOOST_STATE_NONE;
    private static volatile boolean sBoostFailed;
    private static HandlerThread sThread;
    private static Handler sHandler;
    private static boolean sThreadInitialized;
    /** 已加速但健康检查暂时找不到线程：短轮询计数，找到后清零。 */
    private static int sMissingPolls;
    /** 加速已请求但还没见到分析线程：期间的空闲回调只是启动中间态。 */
    private static volatile boolean sWaitingForThread;
    private static int sLastResult = Integer.MIN_VALUE;
    /** -2 = 还没见过目标线程，-1 = 已消失，>=0 = 当前 tid。 */
    private static volatile int sLastTid = -2;

    private AicrCpuAffinity() {
    }

    static void init(String modulePath) {
        sModulePath = modulePath;
    }

    /** 是否已确认绑到大核 4-6。 */
    static boolean isBoosted() {
        return sBoostState == AicrProtocol.BOOST_STATE_BOOSTED;
    }

    /** 0=0-3，1=等待绑核结果，2=已绑 4-6。 */
    static int boostState() {
        return sBoostState;
    }

    /** 最近一次加速是否失败（仅 0-3 态有意义）。 */
    static boolean boostFailed() {
        return sBoostFailed;
    }

    /** 加速已请求但还没见到分析线程：此时的空闲回调只是启动中间态。 */
    static boolean isWaitingForThread() {
        return sBoostState == AicrProtocol.BOOST_STATE_PENDING && sWaitingForThread;
    }

    /** 是否正在加速或等待加速：仅此时屏蔽 aicr 的低核限制。 */
    static boolean isBoostRequested() {
        return sBoostState != AicrProtocol.BOOST_STATE_NONE;
    }

    /** 已加速时回到 0-3。 */
    static synchronized void toggleBoost() {
        if (sBoostState == AicrProtocol.BOOST_STATE_PENDING) {
            return;
        }
        if (sBoostState == AicrProtocol.BOOST_STATE_BOOSTED) {
            unboost();
        }
    }

    /**
     * 直接进入加速：立即置 PENDING，等目标线程出现、读回与 4-6 有交集后转 BOOSTED；
     * 超时按失败回 0-3。调用方保证分析已在运行或刚刚启动。
     */
    static synchronized boolean beginStartBoost() {
        if (sBoostState != AicrProtocol.BOOST_STATE_NONE) {
            return false;
        }
        sBoosted = true;
        sBoostState = AicrProtocol.BOOST_STATE_PENDING;
        sBoostFailed = false;
        sMissingPolls = 0;
        sWaitingForThread = true;
        sLastTid = -2;
        notifyReporter();
        startRebind();
        schedulePendingTimeout(BOOST_PENDING_TIMEOUT_MS);
        return true;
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
        sBoostState = AicrProtocol.BOOST_STATE_NONE;
        sBoostFailed = false;
        sMissingPolls = 0;
        sWaitingForThread = false;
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
        sMissingPolls = 0;
        sWaitingForThread = false;
        sLastTid = -2;
        cancelCallbacks();
        postBind(MASK_SMALL);
        notifyReporter();
    }

    private static final Runnable PENDING_TIMEOUT = new Runnable() {
        @Override
        public void run() {
            if (sBoostState == AicrProtocol.BOOST_STATE_PENDING) {
                if (Logs.ENABLED) {
                    logOnce("boost pending timeout");
                }
                failBoost();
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
                sMissingPolls = 0;
                return;
            }
            int result = monitorAndRebind();
            Handler handler = sHandler;
            if (handler == null || !sBoosted) {
                return;
            }
            long delay;
            if (sBoostState == AicrProtocol.BOOST_STATE_PENDING) {
                delay = PENDING_RETRY_MS;
            } else if (result == MONITOR_MISSING && sMissingPolls < MISSING_POLL_LIMIT) {
                // 线程刚消失：短轮询等它重新出现，出现后立即绑；超限再回健康检查。
                sMissingPolls++;
                delay = PENDING_RETRY_MS;
            } else {
                sMissingPolls = 0;
                delay = healthInterval();
            }
            handler.postDelayed(this, delay);
        }
    };

    /** 屏蔽 hook 生效后不再需要 3 秒对抗，改为 60 秒健康检查；否则保持兜底重绑。 */
    private static long healthInterval() {
        return AicrCpuShieldHook.isActive() ? HEALTH_CHECK_INTERVAL_MS : REBIND_INTERVAL_MS;
    }

    /**
     * 读回掩码与 4-6（{@link #MASK_BIG}）有交集即视为已绑大核。
     * 相册前台时 cpuset 会把 0x70 与 camera-daemon 的 cpus=0-4 相交成 0x10（只剩 CPU 4），
     * 仍算加速成功；只有与 4-6 完全无交集（如仍是 0x0F）才判失败。
     */
    private static boolean hitsBoostMask(int readback) {
        return readback >= 0 && (readback & MASK_BIG) != 0;
    }

    /** 当前档位对应的 CPU 掩码。 */
    private static int targetMask() {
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
     *
     * @return {@link #MONITOR_FOUND} 线程存在；{@link #MONITOR_MISSING} 线程暂不在；
     *         {@link #MONITOR_UNKNOWN} 读取失败，维持常规检查周期
     */
    private static int monitorAndRebind() {
        if (!sBoosted) {
            return MONITOR_UNKNOWN;
        }
        if (!load()) {
            return MONITOR_UNKNOWN;
        }
        int target = targetMask();
        if (target == MASK_SMALL) {
            return MONITOR_UNKNOWN;
        }
        int[] state = new int[2];
        int rc;
        try {
            rc = nativeThreadState(TARGET_THREAD, state);
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                logOnce("thread state failed: " + t);
            }
            return MONITOR_UNKNOWN;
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
            return MONITOR_MISSING;
        }
        if (rc < 0) {
            if (Logs.ENABLED) {
                logOnce("thread state failed (errno=" + (-rc) + ")");
            }
            return MONITOR_UNKNOWN;
        }
        int tid = state[0];
        sLastTid = tid;
        sMissingPolls = 0;
        sWaitingForThread = false;

        // 进程内可能残留多个同名线程；native 会绑所有匹配线程，
        // 不能只看读回的第一个线程就跳过绑定，否则新线程仍停在原掩码。
        int applied = nativeBindThread(target, TARGET_THREAD);
        if (applied == -ENOENT) {
            // 线程暂时不在：保持 pending，由超时兜底
            return MONITOR_MISSING;
        }
        int after = -1;
        if (nativeThreadState(TARGET_THREAD, state) == 0) {
            after = state[1];
        }
        if (hitsBoostMask(after)) {
            onBindSuccess();
            return MONITOR_FOUND;
        }
        int errno = applied < 0 ? -applied : EINVAL;
        if (Logs.ENABLED) {
            logOnce(errno == EINVAL
                    ? "cpu affinity blocked by cpuset (errno=22)"
                    : "cpu affinity rebind failed (errno=" + errno + ")");
        }
        // 单次失败可能只是进程还在 /background（0-3），cgroup 放宽后重试即可；
        // 真正失败由 PENDING_TIMEOUT 统一收敛，避免启动瞬间误判。
        return MONITOR_FOUND;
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
        if (tryLoad(sModulePath)) {
            sAvailable = true;
            return true;
        }
        // LSPosed 传入的 modulePath 可能仍指向更新前的 APK；按包名重新解析一次。
        String resolved = resolveModuleApk();
        if (resolved != null && !resolved.equals(sModulePath) && tryLoad(resolved)) {
            sAvailable = true;
            return true;
        }
        if (Logs.ENABLED) {
            Logs.d("" + "cpu affinity lib unavailable");
        }
        return false;
    }

    private static boolean tryLoad(String apk) {
        if (apk == null) {
            return false;
        }
        try {
            System.load(apk + "!/lib/" + ABI + "/" + LIB_NAME);
            return true;
        } catch (Throwable t) {
            if (Logs.ENABLED) {
                Logs.d("" + "cpu affinity lib load from apk failed: " + t);
            }
        }
        File parent = new File(apk).getParentFile();
        if (parent == null) {
            return false;
        }
        // 兼容 extractNativeLibs=true 的解压目录（lib/arm64，而非 lib/arm64-v8a）。
        for (String dir : new String[]{"lib/" + ABI, "lib/arm64"}) {
            try {
                System.load(new File(parent, dir + "/" + LIB_NAME).getAbsolutePath());
                return true;
            } catch (Throwable t) {
                if (Logs.ENABLED) {
                    Logs.d("" + "cpu affinity lib load from " + dir + " failed: " + t);
                }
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
