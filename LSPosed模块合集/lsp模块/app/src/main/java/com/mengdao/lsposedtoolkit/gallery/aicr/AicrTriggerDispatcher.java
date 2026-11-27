package com.mengdao.lsposedtoolkit.gallery.aicr;

import com.mengdao.lsposedtoolkit.Logs;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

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
    private static final String CTA_METHOD = "checkCTASwitch";

    private static ClassLoader sClassLoader;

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
                // 手动启动与自动分析一致，默认 0-3；加速由 AICR_BIND_BIG 直接原地绑 4-6。
                RecentsLock.markManualRequested();
            }
            String method = start
                    ? AicrProtocol.METHOD_START_UNLIMITED
                    : AicrProtocol.METHOD_STOP;
            callProvider(context, method);
            if (startBoost) {
                // 从停止态启动：立即进入 PENDING，等新线程出现并读回 4-6 有交集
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
                // 分析停止：退出加速并绑回小核 0-3。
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

    /**
     * 切换加速：首次直接原地绑 4-6（没在跑就先启动，线程出现后绑一次）；
     * 失败重试仍原地重绑；已加速时回 0-3。
     */
    private static void toggleBoost(Context fallback, String source) {
        try {
            boolean wasBoosted = AicrCpuAffinity.isBoosted();
            if (wasBoosted) {
                AicrCpuAffinity.toggleBoost();
            } else if (AicrCpuAffinity.boostState() != AicrProtocol.BOOST_STATE_NONE) {
                return;
            } else {
                if (!ensureStarted(fallback, source)) {
                    return;
                }
                AicrCpuAffinity.beginStartBoost();
            }
                        Logs.status("aicr.dispatch:生效", "" + "aicr "
                    + (wasBoosted ? "degrade requested" : "boost requested")
                    + " (" + source + ")");
            // 状态变化由 AicrCpuAffinity 自行立即回报，设置页不必等心跳
        } catch (Throwable t) {
                        Logs.status("AicrTriggerDispatcher:137", "" + "boost toggle failed (" + source + "): " + t);
        }
    }

    /**
     * 首次加速不再停止分析：已在跑直接返回 true；没在跑就先启动。
     * CTA 关闭、上下文不可用或启动失败返回 false。
     */
    private static boolean ensureStarted(Context fallback, String source) {
        Context context = appContext(fallback);
        if (context == null) {
                        Logs.status("aicr.dispatch:不可用", "" + "aicr context unavailable, skip boost (" + source + ")");
            return false;
        }
        if (!checkCta()) {
                        Logs.status("aicr.dispatch:降级", "" + "CTA switch is off, skip boost (" + source + ")");
            return false;
        }
        if (AicrStateReporter.isRunningNow()) {
            return true;
        }
        RecentsLock.markManualRequested();
        try {
            callProvider(context, AicrProtocol.METHOD_START_UNLIMITED);
        } catch (Throwable t) {
            RecentsLock.clearManualRequested();
                        Logs.status("AicrTriggerDispatcher:159", "" + "aicr start before boost failed ("
                    + source + "): " + t);
            return false;
        }
        if (AicrStateReporter.isRunningNow()) {
            RecentsLock.onManualRunStarted(context);
        }
        return true;
    }

    private static void callProvider(Context context, String method) {
        Bundle extras = new Bundle();
        extras.putInt(AicrProtocol.EXTRA_SCOPE, AicrProtocol.SCOPE_GALLERY);
        context.getContentResolver().call(
                Uri.parse("content://" + AicrProtocol.PROVIDER_AUTHORITY),
                method, "", extras);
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
                        Logs.status("AicrTriggerDispatcher:186", "" + "CTA check failed: " + t);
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
                        Logs.status("AicrTriggerDispatcher:201", "" + "app context lookup failed: " + t);
        }
        return fallback;
    }
}
