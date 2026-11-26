package com.mengdao.lsposedtoolkit.hook.systemserver;

import com.mengdao.lsposedtoolkit.Logs;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 超级岛临时保护：岛内应用在 killOnce 前跳过。
 *
 * <p>数据源是 system_server 的 {@code com.android.server.wm.DynamicIslandService}：
 * SystemUI 在岛 add/remove 时经 {@code dynamic_island} binder 回写 {@code mIslandApp}。
 * 本类 hook 其 listener 的 {@code notifyIslandInfoAdd/Del} 事件，维护 {@code pkg@userId}
 * 集合，不缓存、不轮询；读不到时 fail-open，交回原有 kill 逻辑。</p>
 *
 * <p>该数据源是「所有进入超级岛的应用」；焦点通知若以岛展示也会经过同一服务，
 * 因此也会被覆盖，不另做焦点通知识别。</p>
 */
public final class IslandProtection {

    private static final String SERVICE_CLASS = "com.android.server.wm.DynamicIslandService";
    private static final String LISTENER_CLASS = SERVICE_CLASS + "$1";

    private static final AtomicBoolean sErrorLogged = new AtomicBoolean();
    private static final Set<String> sIslandApps = ConcurrentHashMap.newKeySet();

    private static volatile ClassLoader sClassLoader;
    private static volatile Class<?> sServiceClass;
    private static volatile boolean sSeeded;

    private IslandProtection() {
    }

    public static void install(ClassLoader classLoader) {
        sClassLoader = classLoader;
        boolean listenerHooked = false;
        try {
            Class<?> listener = XposedHelpers.findClass(LISTENER_CLASS, classLoader);
            XposedBridge.hookAllMethods(listener, "notifyIslandInfoAdd", new AddHook());
            XposedBridge.hookAllMethods(listener, "notifyIslandInfoDel", new DelHook());
            listenerHooked = true;
        } catch (Throwable t) {
            logOnce("listener hook failed", t);
        }
        try {
            Class<?> service = XposedHelpers.findClass(SERVICE_CLASS, classLoader);
            sServiceClass = service;
            XposedBridge.hookAllMethods(service, "clearDynamicIslandInfo", new ClearHook());
        } catch (Throwable t) {
            logOnce("service hook failed", t);
        }
        if (listenerHooked) {
            Logs.status("IslandProtection:installed", "island protection installed");
        }
    }

    /** killOnce 前调用；读不到时返回 false（fail-open）。 */
    public static boolean isProtected(String packageName, int userId) {
        if (packageName == null) {
            return false;
        }
        try {
            seedOnce();
            return sIslandApps.contains(key(packageName, userId));
        } catch (Throwable t) {
            logOnce("isProtected failed", t);
            return false;
        }
    }

    private static String key(String packageName, int userId) {
        return packageName + "@" + userId;
    }

    /** 首次查询时从 mIslandApp 补一次历史状态；失败不影响后续事件驱动。 */
    private static void seedOnce() {
        if (sSeeded) {
            return;
        }
        synchronized (IslandProtection.class) {
            if (sSeeded) {
                return;
            }
            try {
                Class<?> service = sServiceClass;
                if (service == null) {
                    service = XposedHelpers.findClass(SERVICE_CLASS, sClassLoader);
                    sServiceClass = service;
                }
                Object instance = XposedHelpers.getStaticObjectField(service, "sInstance");
                if (instance == null) {
                    return; // 服务尚未启动，下次再试
                }
                Object map = XposedHelpers.getObjectField(instance, "mIslandApp");
                if (map instanceof Map) {
                    for (Object data : ((Map<?, ?>) map).values()) {
                        add(data);
                    }
                }
                sSeeded = true;
            } catch (Throwable t) {
                logOnce("seed failed", t);
                sSeeded = true; // 不再重试；事件驱动仍可工作
            }
        }
    }

    private static void add(Object data) {
        String packageName = packageNameOf(data);
        if (packageName != null) {
            sIslandApps.add(key(packageName, userIdOf(data)));
        }
    }

    private static void remove(Object data) {
        String packageName = packageNameOf(data);
        if (packageName != null) {
            sIslandApps.remove(key(packageName, userIdOf(data)));
        }
    }

    private static String packageNameOf(Object data) {
        if (data == null) {
            return null;
        }
        try {
            Object value = XposedHelpers.callMethod(data, "getPackageName");
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int userIdOf(Object data) {
        try {
            Object value = XposedHelpers.callMethod(data, "getUserId");
            return value instanceof Integer ? (Integer) value : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void logOnce(String message, Throwable t) {
        if (sErrorLogged.compareAndSet(false, true)) {
            Logs.status("IslandProtection:" + message, "island protection " + message + ": " + t);
        }
    }

    private static final class AddHook extends XC_MethodHook {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            if (param.getThrowable() == null && param.args.length > 0) {
                add(param.args[0]);
            }
        }
    }

    private static final class DelHook extends XC_MethodHook {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            if (param.getThrowable() == null && param.args.length > 0) {
                remove(param.args[0]);
            }
        }
    }

    private static final class ClearHook extends XC_MethodHook {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            if (param.getThrowable() == null) {
                sIslandApps.clear();
            }
        }
    }
}
