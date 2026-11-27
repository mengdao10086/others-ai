package com.mengdao.lsposedtoolkit.gallery.aicr;

import com.mengdao.lsposedtoolkit.Logs;

import java.io.BufferedReader;
import java.io.FileReader;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 屏蔽 aicr 对分析线程的低核限制。
 *
 * 两个 native 方法都只作用于传入的 tid：
 * - {@code shieldCPU(int,int)}：startWork 开头把 AISearchWorkThr 钉到 0..n-1（小核）；
 * - {@code bindCPU(int,int[])}：运行期每 60 秒把同一线程再钉回小核。
 * 只在加速请求/加速期间拦截，且只拦 comm 以 {@link #TARGET_THREAD_PREFIX}
 * 开头的线程；默认分析仍由 aicr 自己钉小核，其余线程原样放行。
 */
final class AicrCpuShieldHook {

    /** 没有设置页，先用常量；关闭时不让重绑放宽到 60 秒。 */
    private static final boolean ENABLED = true;

    private static final String HANDLER_UTILS = "com.xiaomi.aicr.common.HandlerUtils";
    private static final String TARGET_THREAD_PREFIX = "AISearchWorkThr";
    /** Linux comm 上限 15 字符，线程名 AISearchWorkThread 会被截断到这个前缀。 */
    private static final int COMM_MAX_LEN = 15;

    private static volatile boolean sShieldCpuHooked;
    private static volatile boolean sBindCpuHooked;

    private AicrCpuShieldHook() {
    }

    /** 两个 hook 都装成功才允许把重绑放宽到 60 秒。 */
    static boolean isActive() {
        return ENABLED && sShieldCpuHooked && sBindCpuHooked;
    }

    static void install(ClassLoader classLoader) {
        if (!ENABLED) {
            return;
        }
        Class<?> utils;
        try {
            utils = XposedHelpers.findClass(HANDLER_UTILS, classLoader);
        } catch (Throwable t) {
            Logs.status("aicr.shield:不可用", "HandlerUtils not found, keep 3s rebind: " + t);
            return;
        }
        sShieldCpuHooked = hookShieldCpu(utils);
        sBindCpuHooked = hookBindCpu(utils);
        Logs.status("aicr.shield:生效",
                "shieldCPU=" + sShieldCpuHooked + ", bindCPU=" + sBindCpuHooked);
    }

    private static boolean hookShieldCpu(Class<?> utils) {
        try {
            return XposedBridge.hookMethod(
                    utils.getDeclaredMethod("shieldCPU", int.class, int.class),
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!AicrCpuAffinity.isBoostRequested()) {
                                return;
                            }
                            int tid = ((Number) param.args[0]).intValue();
                            String comm = readComm(tid);
                            // 读不到时按命中处理：shieldCPU 只有分析线程一个调用方。
                            if (comm == null || isTargetThread(comm)) {
                                param.setResult(0);
                            }
                        }
                    }) != null;
        } catch (Throwable t) {
            Logs.status("aicr.shield:shieldCPU失败", "shieldCPU hook failed: " + t);
            return false;
        }
    }

    private static boolean hookBindCpu(Class<?> utils) {
        try {
            return XposedBridge.hookMethod(
                    utils.getDeclaredMethod("bindCPU", int.class, int[].class),
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!AicrCpuAffinity.isBoostRequested()) {
                                return;
                            }
                            int tid = ((Number) param.args[0]).intValue();
                            // 读不到时放行：bindCPU 还服务其它重负载线程。
                            if (isTargetThread(readComm(tid))) {
                                param.setResult(0);
                            }
                        }
                    }) != null;
        } catch (Throwable t) {
            Logs.status("aicr.shield:bindCPU失败", "bindCPU hook failed: " + t);
            return false;
        }
    }

    private static boolean isTargetThread(String comm) {
        return comm != null && comm.startsWith(TARGET_THREAD_PREFIX);
    }

    /** 读 /proc/self/task/<tid>/comm；线程已退出或读取失败返回 null。 */
    private static String readComm(int tid) {
        try (BufferedReader reader = new BufferedReader(
                new FileReader("/proc/self/task/" + tid + "/comm"))) {
            String line = reader.readLine();
            if (line == null) {
                return null;
            }
            return line.length() > COMM_MAX_LEN ? line.substring(0, COMM_MAX_LEN) : line;
        } catch (Throwable t) {
            return null;
        }
    }
}
