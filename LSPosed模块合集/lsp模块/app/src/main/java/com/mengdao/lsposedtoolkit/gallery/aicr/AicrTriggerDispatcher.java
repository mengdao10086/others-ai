package com.mengdao.lsposedtoolkit.gallery.aicr;

import com.mengdao.lsposedtoolkit.Logs;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.mengdao.lsposedtoolkit.gallery.AicrProtocol;

import de.robv.android.xposed.XposedHelpers;

/**
 * 把模块的启动/停止请求转成 aicr 内部 provider call。
 *
 * 两条入口（保活服务的 onStartCommand、备用广播的 onReceive）共用这一份逻辑，
 * 保证 CTA 只读校验、scope、失败日志完全一致。
 * provider 虽为 exported=false，但调用方与它同在 :searchDataService 进程，同进程调用不受限制。
 */
final class AicrTriggerDispatcher {

    private static final String CONTEXT_UTIL_CLASS = "com.xiaomi.aicr.common.ContextUtil";
    private static final String PERMISSION_UTILS_CLASS =
            "com.xiaomi.aicr.common.permission.CommonPermissionUtils";
    private static final String OPERATION_CLASS =
            "com.xiaomi.aicr.searchpro.operation.AISearchOperation";
    private static final String CTA_METHOD = "checkCTASwitch";
    private static final String RESTART_THREAD_NAME = "mengdao-aicr-restart";
    /** 停止后轮询空闲与旧协程退出的间隔。 */
    private static final long RESTART_POLL_MS = 100L;
    /** 发出停止后等待分析退出的上限。 */
    private static final long RESTART_STOP_TIMEOUT_MS = 5000L;
    /** 旧分析退出后再等一会儿重新开始，避免与 aicr 自己的收尾交叉。 */
    private static final long RESTART_SETTLE_MS = 500L;
    /** 重新开始后确认运行态稳定的时间；被旧任务改回空闲则再启一次。 */
    private static final long RESTART_CONFIRM_MS = 1000L;
    private static final int RESTART_START_ATTEMPTS = 2;

    private static ClassLoader sClassLoader;
    private static HandlerThread sRestartThread;
    private static Handler sRestartHandler;
    /** 本轮原地重启是否已发出 STOP / START；用于中止时判断是否该补偿启动，避免重复启动。 */
    private static volatile boolean sRestartStopIssued;
    private static volatile boolean sRestartStartIssued;

    private AicrTriggerDispatcher() {
    }

    static void init(ClassLoader classLoader) {
        sClassLoader = classLoader;
    }

    static boolean isTriggerAction(String action) {
        return AicrProtocol.ACTION_START.equals(action)
                || AicrProtocol.ACTION_STOP.equals(action)
                || AicrProtocol.ACTION_QUERY.equals(action)
                || AicrProtocol.ACTION_BIND_BIG.equals(action)
                || AicrProtocol.ACTION_START_BOOST.equals(action);
    }

    static void dispatch(Context fallback, String action, String source) {
        if (AicrProtocol.ACTION_BIND_BIG.equals(action)) {
            toggleBoost(fallback, source);
            return;
        }
        if (AicrProtocol.ACTION_QUERY.equals(action)) {
            Context context = appContext(fallback);
            if (context != null) {
                RecentsLock.recoverIfIdle(context);
            }
            AicrStateReporter.reportNow();
            return;
        }
        boolean start = AicrProtocol.ACTION_START.equals(action)
                || AicrProtocol.ACTION_START_BOOST.equals(action);
        boolean startBoost = AicrProtocol.ACTION_START_BOOST.equals(action);
        try {
            Context context = appContext(fallback);
            if (context == null) {
                                Logs.status("aicr.dispatch:不可用", "" + "aicr context unavailable, skip " + action
                        + " from " + source);
                return;
            }
            if (start && !checkCta()) {
                                Logs.status("aicr.dispatch:降级", "" + "CTA switch is off, skip aicr start (" + source + ")");
                return;
            }
            if (start) {
                // 手动启动与自动分析一致，默认 0-3；加速由 AICR_BIND_BIG 停止→重起后再绑 4-6。
                RecentsLock.markManualRequested();
            }
            String method = start
                    ? AicrProtocol.METHOD_START_UNLIMITED
                    : AicrProtocol.METHOD_STOP;
            callProvider(context, method);
            if (startBoost) {
                // 从停止态启动：立即进入 PENDING，等新线程出现并读回 0x70
                AicrCpuAffinity.beginStartBoost();
            }
            if (start && AicrStateReporter.isRunningNow()) {
                // 用户点启动时分析本来就在跑，不会再走 IDLE→运行，直接补一次锁。
                RecentsLock.onManualRunStarted(context);
            }
        } catch (Throwable t) {
            if (start) {
                RecentsLock.clearManualRequested();
            }
                        Logs.status("AicrTriggerDispatcher:90", "" + "aicr provider call failed (" + action
                    + " from " + source + "): " + t);
        } finally {
            if (!start) {
                // 分析停止：退出加速并绑回小核 0-3；重启期间的停止也在这里收尾。
                AicrCpuAffinity.stopBoost();
                if (!AicrStateReporter.isRunningNow()) {
                    Context context = appContext(fallback);
                    if (context != null) {
                        RecentsLock.onRunStopped(context);
                    }
                }
            }
        }
    }

    /** 运行中切换加速：首次未加速时先停止再重新开始并绑 4-6；失败重试则原地重绑；已加速时回 0-3。 */
    private static void toggleBoost(Context fallback, String source) {
        try {
            if (!AicrStateReporter.isRunningNow()) {
                                Logs.status("aicr.dispatch:降级", "" + "boost toggle ignored, analysis not running ("
                        + source + ")");
                return;
            }
            boolean wasBoosted = AicrCpuAffinity.isBoosted();
            if (wasBoosted) {
                AicrCpuAffinity.toggleBoost();
            } else if (AicrCpuAffinity.boostState() != AicrProtocol.BOOST_STATE_NONE) {
                return;
            } else if (AicrCpuAffinity.boostFailed()) {
                // 失败重试：分析仍在跑、线程已是重启后的新线程，原地重绑即可，不再停止→重启
                AicrCpuAffinity.beginStartBoost();
            } else {
                restartAndBoost(fallback);
            }
                        Logs.status("aicr.dispatch:生效", "" + "aicr "
                    + (wasBoosted ? "degrade requested" : "boost requested")
                    + " (" + source + ")");
            // 状态变化由 AicrCpuAffinity 自行立即回报，设置页不必等心跳
        } catch (Throwable t) {
                        Logs.status("AicrTriggerDispatcher:113", "" + "boost toggle failed (" + source + "): " + t);
        }
    }

    /** 加速前的原地重启：停止 → 确认分析退出 → 重新开始；期间保持 PENDING。 */
    private static void restartAndBoost(Context fallback) {
        if (!AicrCpuAffinity.beginRestartBoost()) {
            return;
        }
        sRestartStopIssued = false;
        sRestartStartIssued = false;
        Context context = appContext(fallback);
        Handler handler = restartHandler();
        if (context == null || handler == null) {
            abortRestart(context);
            return;
        }
        final Context restartContext = context;
        final Handler restartHandler = handler;
        handler.post(new Runnable() {
            @Override
            public void run() {
                stopForRestart(restartContext, restartHandler);
            }
        });
    }

    private static void stopForRestart(final Context context, final Handler handler) {
        if (!AicrCpuAffinity.isRestartingBoost()) {
            return;
        }
        try {
            sRestartStopIssued = true;
            callProvider(context, AicrProtocol.METHOD_STOP);
        } catch (Throwable t) {
            abortRestart(context);
            return;
        }
        pollIdle(context, handler, SystemClock.elapsedRealtime() + RESTART_STOP_TIMEOUT_MS);
    }

    /** 等运行态与旧分析协程都退出，再重新开始；否则新任务可能被旧协程挡住。 */
    private static void pollIdle(final Context context, final Handler handler,
                                 final long deadline) {
        if (!AicrCpuAffinity.isRestartingBoost()) {
            return;
        }
        if (!AicrStateReporter.isRunningNow() && !algoRunning()) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    startForRestart(context, handler, RESTART_START_ATTEMPTS);
                }
            }, RESTART_SETTLE_MS);
            return;
        }
        if (SystemClock.elapsedRealtime() >= deadline) {
            abortRestart(context);
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pollIdle(context, handler, deadline);
            }
        }, RESTART_POLL_MS);
    }

    private static void startForRestart(final Context context, final Handler handler,
                                        final int attempts) {
        if (!AicrCpuAffinity.isRestartingBoost()) {
            return;
        }
        if (AicrStateReporter.isRunningNow()) {
            // 等待期间又进入运行态：不再重复启动，只确认稳定
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    confirmRunning(context, handler, attempts);
                }
            }, RESTART_CONFIRM_MS);
            return;
        }
        if (!checkCta()) {
            // 用户已关闭 AI 搜索开关：不再重新开始，保持停止
            abortRestart(context);
            return;
        }
        try {
            sRestartStartIssued = true;
            callProvider(context, AicrProtocol.METHOD_START_UNLIMITED);
        } catch (Throwable t) {
            retryOrAbort(context, handler, attempts);
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                confirmRunning(context, handler, attempts);
            }
        }, RESTART_CONFIRM_MS);
    }

    private static void confirmRunning(final Context context, final Handler handler,
                                       final int attempts) {
        if (!AicrCpuAffinity.isRestartingBoost()) {
            return;
        }
        if (AicrStateReporter.isRunningNow()) {
            AicrCpuAffinity.finishRestart();
            return;
        }
        // 旧任务收尾可能晚一步把状态改回空闲：再启动一次，仍不成立才上报失败
        retryOrAbort(context, handler, attempts);
    }

    private static void retryOrAbort(final Context context, final Handler handler,
                                     final int attempts) {
        if (attempts > 1) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    startForRestart(context, handler, attempts - 1);
                }
            }, RESTART_SETTLE_MS);
            return;
        }
        abortRestart(context);
    }

    /**
     * 重启中断或失败：退出 PENDING；分析已停时顺带释放本轮的最近任务锁。
     * 若本轮确实发出过 STOP 却从未发出 START（如 poll 超时、STOP 异常），且 CTA 允许，
     * 则补发一次启动，避免把正在跑的分析留在停止态；已发过 START 的路径不再补发，避免重复启动。
     */
    private static void abortRestart(Context context) {
        boolean idle = !AicrStateReporter.isRunningNow();
        boolean compensate = idle && sRestartStopIssued && !sRestartStartIssued
                && context != null && checkCta();
        AicrCpuAffinity.failRestart();
        if (compensate) {
            try {
                callProvider(context, AicrProtocol.METHOD_START_UNLIMITED);
            } catch (Throwable ignored) {
                // 补偿为 best-effort，失败不阻断收尾
            }
        }
        if (idle && context != null) {
            RecentsLock.onRunStopped(context);
        }
        sRestartStopIssued = false;
        sRestartStartIssued = false;
    }

    /** 旧分析协程是否还在跑；读不到按已退出处理，避免阻塞重启。 */
    private static boolean algoRunning() {
        try {
            Class<?> operation = XposedHelpers.findClassIfExists(OPERATION_CLASS, sClassLoader);
            if (operation == null) {
                return false;
            }
            Object instance = XposedHelpers.getStaticObjectField(operation, "INSTANCE");
            return Boolean.TRUE.equals(XposedHelpers.callMethod(instance, "isAlgoRunning"));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void callProvider(Context context, String method) {
        Bundle extras = new Bundle();
        extras.putInt(AicrProtocol.EXTRA_SCOPE, AicrProtocol.SCOPE_GALLERY);
        context.getContentResolver().call(
                Uri.parse("content://" + AicrProtocol.PROVIDER_AUTHORITY),
                method, "", extras);
    }

    private static synchronized Handler restartHandler() {
        if (sRestartThread != null) {
            return sRestartHandler;
        }
        try {
            HandlerThread thread = new HandlerThread(RESTART_THREAD_NAME);
            thread.setDaemon(true);
            thread.start();
            sRestartThread = thread;
            sRestartHandler = new Handler(thread.getLooper());
        } catch (Throwable t) {
            sRestartThread = null;
            sRestartHandler = null;
        }
        return sRestartHandler;
    }

    /** 只读检查，不得把 false 伪造成 true；类或调用缺失一律按未授权处理。 */
    private static boolean checkCta() {
        try {
            Class<?> utils = XposedHelpers.findClassIfExists(PERMISSION_UTILS_CLASS, sClassLoader);
            if (utils == null) {
                return false;
            }
            Object allowed = XposedHelpers.callStaticMethod(
                    utils, CTA_METHOD, AicrProtocol.CTA_CAPABILITY);
            return Boolean.TRUE.equals(allowed);
        } catch (Throwable t) {
                        Logs.status("AicrTriggerDispatcher:128", "" + "CTA check failed: " + t);
            return false;
        }
    }

    private static Context appContext(Context fallback) {
        try {
            Class<?> util = XposedHelpers.findClassIfExists(CONTEXT_UTIL_CLASS, sClassLoader);
            if (util != null) {
                Object context = XposedHelpers.callStaticMethod(util, "getApplicationContext");
                if (context instanceof Context) {
                    return (Context) context;
                }
            }
        } catch (Throwable t) {
                        Logs.status("AicrTriggerDispatcher:143", "" + "app context lookup failed: " + t);
        }
        return fallback;
    }
}
