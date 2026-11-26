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
                || AicrProtocol.ACTION_BIND_MAX.equals(action);
    }

    static void dispatch(Context fallback, String action, String source) {
        if (AicrProtocol.ACTION_BIND_BIG.equals(action)) {
            toggleBoost(source);
            return;
        }
        if (AicrProtocol.ACTION_BIND_MAX.equals(action)) {
            activateMax(source);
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
        boolean start = AicrProtocol.ACTION_START.equals(action);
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
                // 手动启动与自动分析一致，默认 0-3；加速由 AICR_BIND_BIG 在 0-3/4-6 之间切换。
                RecentsLock.markManualRequested();
            }
            String method = start
                    ? AicrProtocol.METHOD_START_UNLIMITED
                    : AicrProtocol.METHOD_STOP;
            Bundle extras = new Bundle();
            extras.putInt(AicrProtocol.EXTRA_SCOPE, AicrProtocol.SCOPE_GALLERY);
            context.getContentResolver().call(
                    Uri.parse("content://" + AicrProtocol.PROVIDER_AUTHORITY),
                    method, "", extras);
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
            }
        }
    }

    /** 运行中切换加速：只调亲和性，不重启分析、不改 RunningStatus。 */
    private static void toggleBoost(String source) {
        try {
            if (!AicrStateReporter.isRunningNow()) {
                                Logs.status("aicr.dispatch:降级", "" + "boost toggle ignored, analysis not running ("
                        + source + ")");
                return;
            }
            boolean wasBoosted = AicrCpuAffinity.isBoosted();
            AicrCpuAffinity.toggleBoost();
                        Logs.status("aicr.dispatch:生效", "" + "aicr "
                    + (wasBoosted ? "degrade requested" : "boost requested")
                    + " (" + source + ")");
            // 状态变化由 AicrCpuAffinity 自行立即回报，设置页不必等心跳
        } catch (Throwable t) {
                        Logs.status("AicrTriggerDispatcher:113", "" + "boost toggle failed (" + source + "): " + t);
        }
    }

    /** 隐藏手势：从 4-6 激活 4-7；失败由 AicrCpuAffinity 静默回 4-6。 */
    private static void activateMax(String source) {
        try {
            if (!AicrStateReporter.isRunningNow()) {
                                Logs.status("aicr.dispatch:降级", "" + "max activate ignored, analysis not running ("
                        + source + ")");
                return;
            }
            AicrCpuAffinity.activateMax();
                        Logs.status("aicr.dispatch:生效", "" + "aicr max activate requested ("
                    + source + ")");
        } catch (Throwable t) {
                        Logs.status("AicrTriggerDispatcher:activateMax", "" + "max activate failed ("
                    + source + "): " + t);
        }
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
