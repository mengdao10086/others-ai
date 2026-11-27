package com.mengdao.lsposedtoolkit.gallery;

import com.mengdao.lsposedtoolkit.Logs;
import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 设置页「其他设置」分类里追加一行「AI 内容分析」。
 *
 * 模块类与相册类分属不同 ClassLoader，不能直接继承 androidx.preference.Preference；
 * 这里用相册自己的 Preference 类创建实例，再 hook Preference.onBindViewHolder，
 * 在 android.R.id.widget_frame 里动态放「启动」「停止」两个按钮。
 * widget_frame 不可用时降级为 itemView 上的单个切换按钮；再不行则退化为行点击切换。
 */
final class SettingsHook {

    private static final String TAG = "GalleryAnalyze";
    private static final String KEY = "mengdao_ai_content_analyze";
    private static final String CONTROLS_TAG = "mengdao_gallery_analyze_controls";
    private static final int BUTTON_HEIGHT_DP = 32;
    private static final int BUTTON_GAP_DP = 6;
    /** 0-3 时「加速」用蓝色；绑核失败用红色；4-6 的「降级」用主题默认色。 */
    private static final int BOOST_COLOR_ACCELERATE = 0xFF2196F3;
    private static final int BOOST_COLOR_FAILED = 0xFFF44336;
    /** 等待绑核结果时按钮压暗。 */
    private static final float PENDING_ALPHA = 0.5f;
    /** 「启动」点击后的等待时长：窗口内再次点击即启动并加速到 4-6。 */
    private static final long START_DELAY_MS = 1000L;
    /** 启动加速后等待 aicr 接管的上限；超时按未加速回落。 */
    private static final long BOOST_START_UI_TIMEOUT_MS = 10000L;
    /** 圆角半径是高度的一半，文本两侧各留半个高度后语义上就贴住圆角。 */
    private static final int BUTTON_TEXT_SLACK_DP = 2;
    private static final String FRAGMENT_CLASS = "com.miui.gallery.ui.GallerySettingsFragment";
    private static final String[] PREFERENCE_CLASSES = {
            "miuix.preference.BasePreference",
            "androidx.preference.Preference"
    };

    /** 主题默认文字色，用于从蓝色「加速」恢复「启动 / 降级」；按按钮弱引用保存。 */
    private static final Map<Button, ColorStateList> sButtonTextColors =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static ClassLoader sClassLoader;
    private static WeakReference<Object> sPreference = new WeakReference<>(null);
    private static WeakReference<View> sItemView = new WeakReference<>(null);
    private static Handler sHandler;
    private static volatile boolean sPolling;
    private static volatile boolean sStartPending;
    /** 已点击「加速」启动，等 aicr 接管：期间按钮压暗不可点。 */
    private static volatile boolean sStartBoostPending;

    private static final Runnable POLL = new Runnable() {
        @Override
        public void run() {
            if (!sPolling) {
                return;
            }
            try {
                refreshStatus();
            } catch (Throwable t) {
                                Logs.status("SettingsHook:62", "" + "poll refresh failed: " + t);
            }
            Handler handler = sHandler;
            if (sPolling && handler != null) {
                handler.postDelayed(this, 2000L);
            }
        }
    };

    private static final Runnable REFRESH_ON_STATE = new Runnable() {
        @Override
        public void run() {
            if (!sPolling) {
                return;
            }
            try {
                refreshStatus();
            } catch (Throwable t) {
                                Logs.status("SettingsHook:onAnalyzeStateChanged", "" + "refresh failed: " + t);
            }
        }
    };

    /** 收到 aicr 状态广播后立即刷新，避免 pending/失败要等 2 秒轮询。 */
    static void onAnalyzeStateChanged() {
        Handler handler = sHandler;
        if (sPolling && handler != null) {
            handler.post(REFRESH_ON_STATE);
        }
    }

    /** 1 秒等待结束：窗口内未再点击，按正常启动（0-3）。 */
    private static final Runnable START_DELAY_TIMEOUT = new Runnable() {
        @Override
        public void run() {
            if (!sStartPending) {
                return;
            }
            sStartPending = false;
            AnalyzeControl.start();
            refreshNow();
        }
    };

    /**
     * 启动按钮点击：未运行时先进入 1 秒等待态，窗口内再点则立即启动并请求绑 4-6；
     * 运行中保持原行为（0-3 / 4-6 切换）。
     */
    private static void onStartButtonClick() {
        DozeWhitelist.markManualStart();
        if (sStartPending) {
            cancelStartDelay();
            beginStartBoostUi();
            AnalyzeControl.startBoost();
            refreshNow();
            return;
        }
        if (AnalyzeControl.isRunning()) {
            AnalyzeControl.start();
            refreshNow();
            return;
        }
        beginStartDelay();
    }

    /** 进入 1 秒启动等待态；按钮立即变蓝「加速」。 */
    private static void beginStartDelay() {
        Handler handler = sHandler;
        if (handler == null) {
            // 没有 UI 线程可用（理论上不会发生）：退化为立即启动
            AnalyzeControl.start();
            return;
        }
        sStartPending = true;
        handler.removeCallbacks(START_DELAY_TIMEOUT);
        handler.postDelayed(START_DELAY_TIMEOUT, START_DELAY_MS);
        refreshNow();
    }

    /** 取消启动等待（离开页面、停止或窗口内已点击加速）。 */
    private static void cancelStartDelay() {
        sStartPending = false;
        Handler handler = sHandler;
        if (handler != null) {
            handler.removeCallbacks(START_DELAY_TIMEOUT);
        }
    }

    /** 启动加速已发出但 aicr 尚未接管超时：回落为未加速态。 */
    private static final Runnable START_BOOST_UI_TIMEOUT = new Runnable() {
        @Override
        public void run() {
            if (sStartBoostPending) {
                sStartBoostPending = false;
                refreshNow();
            }
        }
    };

    /** 点击「加速」启动后进入压暗等待，直到 aicr 接管或超时。 */
    private static void beginStartBoostUi() {
        sStartBoostPending = true;
        Handler handler = sHandler;
        if (handler != null) {
            handler.removeCallbacks(START_BOOST_UI_TIMEOUT);
            handler.postDelayed(START_BOOST_UI_TIMEOUT, BOOST_START_UI_TIMEOUT_MS);
        }
    }

    private static void clearStartBoostUi() {
        sStartBoostPending = false;
        Handler handler = sHandler;
        if (handler != null) {
            handler.removeCallbacks(START_BOOST_UI_TIMEOUT);
        }
    }

    private static void refreshNow() {
        try {
            refreshStatus();
        } catch (Throwable t) {
            Logs.status("SettingsHook:refreshNow", "" + "refresh failed: " + t);
        }
    }

    private SettingsHook() {
    }

    static void install(ClassLoader classLoader) {
        sClassLoader = classLoader;
        hookCreatePreferences(classLoader);
        hookBindViewHolder(classLoader);
        hookResumePause(classLoader);
    }

    // ------------------------------------------------------------------
    // 1. 在 onCreatePreferences 之后追加一行
    // ------------------------------------------------------------------

    private static void hookCreatePreferences(ClassLoader classLoader) {
        try {
            Class<?> fragmentClass = XposedHelpers.findClass(FRAGMENT_CLASS, classLoader);
            XposedHelpers.findAndHookMethod(fragmentClass, "onCreatePreferences",
                    Bundle.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                addRow(param.thisObject);
                            } catch (Throwable t) {
                                                                Logs.status("SettingsHook:95", "" + "add settings row failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
                        Logs.status("SettingsHook:100", "" + "onCreatePreferences hook failed: " + t);
        }
    }

    private static void addRow(Object fragment) throws Exception {
        ClassLoader cl = sClassLoader;
        Class<?> preferenceClass = XposedHelpers.findClass("androidx.preference.Preference", cl);
        Class<?> categoryClass = XposedHelpers.findClass("androidx.preference.PreferenceCategory", cl);

        // 「其他设置」分类 key = others；找不到就整块跳过
        Method findPreference = Reflect.findMethod(
                fragment.getClass(), "findPreference", CharSequence.class);
        Object category = findPreference.invoke(fragment, "others");
        if (category == null) {
                        Logs.status("gallery.settings:不可用", "" + "category 'others' not found, skip");
            return;
        }

        Method categoryFind = Reflect.findMethod(
                category.getClass(), "findPreference", CharSequence.class);
        if (categoryFind.invoke(category, KEY) != null) {
            return;
        }

        Context context = null;
        try {
            context = (Context) XposedHelpers.callMethod(fragment, "getContext");
        } catch (Throwable ignored) {
        }
        if (context == null) {
            try {
                context = (Context) XposedHelpers.callMethod(fragment, "getActivity");
            } catch (Throwable ignored) {
            }
        }
        if (context == null) {
                        Logs.status("gallery.settings:降级", "" + "no context, skip settings row");
            return;
        }

        Object preference = createPreference(cl, context);
        Class<?> rowClass = preference.getClass();
        Reflect.findMethod(rowClass, "setKey", String.class).invoke(preference, KEY);
        setTitle(preference, "AI 内容分析");
        setSummary(preference, summaryText());
        Reflect.findMethod(rowClass, "setPersistent", boolean.class).invoke(preference, false);
        setSelectable(preference, true);

        // 行点击兜底：启动/停止切换（按钮可用时会改由 itemView 承接，见 injectControls）
        setOnPreferenceClickListener(preference, createRowClickListener(cl));

        Reflect.findMethod(category.getClass(), "addPreference", preferenceClass)
                .invoke(category, preference);
        sPreference = new WeakReference<>(preference);
    }

    /** 优先用 miuix 的通用行，外观与相册其他条目一致；不可用时退回 androidx 的 Preference。 */
    private static Object createPreference(ClassLoader classLoader, Context context) throws Exception {
        Throwable last = null;
        for (String className : PREFERENCE_CLASSES) {
            try {
                Class<?> clazz = XposedHelpers.findClass(className, classLoader);
                return XposedHelpers.findConstructorExact(clazz, Context.class).newInstance(context);
            } catch (Throwable t) {
                last = t;
            }
        }
        throw new IllegalStateException("no Preference class available", last);
    }

    // ------------------------------------------------------------------
    // 2. 绑定时把按钮塞进 widget_frame
    // ------------------------------------------------------------------

    private static void hookBindViewHolder(ClassLoader classLoader) {
        try {
            Class<?> preferenceClass = XposedHelpers.findClass(
                    "androidx.preference.Preference", classLoader);
            Class<?> holderClass = XposedHelpers.findClass(
                    "androidx.preference.PreferenceViewHolder", classLoader);
            XposedHelpers.findAndHookMethod(preferenceClass, "onBindViewHolder",
                    holderClass, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                onPreferenceBound(param.thisObject, param.args[0]);
                            } catch (Throwable t) {
                                                                Logs.status("SettingsHook:187", "" + "preference bind failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
                        Logs.status("SettingsHook:192", "" + "onBindViewHolder hook failed: " + t);
        }
    }

    private static void onPreferenceBound(Object preference, Object holder) throws Exception {
        Object key = XposedHelpers.callMethod(preference, "getKey");
        Object itemViewObject = XposedHelpers.getObjectField(holder, "itemView");
        if (!(itemViewObject instanceof View)) {
            return;
        }
        View itemView = (View) itemViewObject;
        if (!KEY.equals(key)) {
            removeControls(itemView);
            return;
        }
        sPreference = new WeakReference<>(preference);
        sItemView = new WeakReference<>(itemView);
        injectControls(itemView, preference);
    }

    private static void injectControls(View itemView, Object preference) throws Exception {
        Context context = itemView.getContext();
        if (context == null) {
            return;
        }

        View widgetFrame = itemView.findViewById(android.R.id.widget_frame);
        if (widgetFrame instanceof ViewGroup) {
            ViewGroup frame = (ViewGroup) widgetFrame;
            frame.removeAllViews();
            frame.setVisibility(View.VISIBLE);

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setTag(CONTROLS_TAG);

            Button start = makeButton(context, "启动");
            Button stop = makeButton(context, "停止");
            start.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onStartButtonClick();
                }
            });
            stop.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    cancelStartDelay();
                    clearStartBoostUi();
                    DozeWhitelist.onManualStopRequested();
                    AnalyzeControl.stop();
                }
            });

            int buttonHeight = dp(context, BUTTON_HEIGHT_DP);
            row.addView(start, new LinearLayout.LayoutParams(
                    measureButtonWidth(context, start, "启动"), buttonHeight));
            LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(
                    measureButtonWidth(context, stop, "停止"), buttonHeight);
            stopParams.setMargins(dp(context, BUTTON_GAP_DP), 0, 0, 0);
            row.addView(stop, stopParams);

            if (frame instanceof FrameLayout) {
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
                frame.addView(row, lp);
            } else {
                frame.addView(row, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            // 按钮可用时去掉 Preference 级点击：miuix 的 isArrowRightVisible 据此隐藏行尾箭头；
            // 行点击改由 itemView 承接，启动/停止切换行为不变。
            setOnPreferenceClickListener(preference, null);
            itemView.setOnClickListener(v -> toggleAnalyze());
            updateControls(itemView, preference);
            return;
        }

        // 降级 1：单个按钮，按状态切换文案
        removeControls(itemView);
        if (itemView instanceof ViewGroup) {
            ViewGroup root = (ViewGroup) itemView;
            Button single = makeButton(context, "启动");
            single.setTag(CONTROLS_TAG);
            single.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleAnalyze();
                }
            });
            root.addView(single, new ViewGroup.LayoutParams(
                    measureButtonWidth(context, single, "启动"),
                    dp(context, BUTTON_HEIGHT_DP)));
            setOnPreferenceClickListener(preference, createRowClickListener(sClassLoader));
            updateControls(itemView, preference);
            return;
        }

        // 降级 2：行点击切换，summary 提示（selectable 已在 addRow 里设好，绑定期不能再动）
        setOnPreferenceClickListener(preference, createRowClickListener(sClassLoader));
        setSummary(preference, summaryText() + "（点按切换）");
    }

    private static Button makeButton(Context context, String text) {
        Button button = new Button(context);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        button.setGravity(Gravity.CENTER);
        button.setIncludeFontPadding(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(0, 0, 0, 0);
        sButtonTextColors.put(button, button.getTextColors());
        return button;
    }

    /**
     * 宽度 = 文本宽 + 高度：胶囊两端的圆角各占半个高度，文本正好夹在两个圆角之间。
     * 不再用固定 72dp，避免左右各多出十几 dp 的空白；高度保持 32dp，点击区域不变。
     */
    private static int measureButtonWidth(Context context, Button button, String text) {
        int height = dp(context, BUTTON_HEIGHT_DP);
        int textWidth = (int) Math.ceil(button.getPaint().measureText(text));
        return Math.max(height, textWidth + height + dp(context, BUTTON_TEXT_SLACK_DP));
    }

    private static void setButtonText(Button button, String text) {
        CharSequence current = button.getText();
        if (current != null && text.contentEquals(current)) {
            return;
        }
        button.setText(text);
        ViewGroup.LayoutParams params = button.getLayoutParams();
        if (params != null) {
            params.width = measureButtonWidth(button.getContext(), button, text);
            button.setLayoutParams(params);
        }
    }

    private static void toggleAnalyze() {
        if (AnalyzeControl.isRunning()) {
            cancelStartDelay();
            clearStartBoostUi();
            DozeWhitelist.onManualStopRequested();
            AnalyzeControl.stop();
        } else if (sStartPending) {
            cancelStartDelay();
            beginStartBoostUi();
            AnalyzeControl.startBoost();
            refreshNow();
        } else {
            DozeWhitelist.markManualStart();
            beginStartDelay();
        }
    }

    private static Object createRowClickListener(ClassLoader classLoader) {
        Class<?> listenerClass = XposedHelpers.findClass(
                "androidx.preference.Preference$OnPreferenceClickListener", classLoader);
        return Proxy.newProxyInstance(classLoader, new Class[]{listenerClass},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("onPreferenceClick".equals(name)) {
                            toggleAnalyze();
                            return true;
                        }
                        if ("toString".equals(name)) {
                            return "MengdaoGalleryAnalyzeClick";
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(name)) {
                            return proxy == (args != null && args.length > 0 ? args[0] : null);
                        }
                        return null;
                    }
                });
    }

    private static void setOnPreferenceClickListener(Object preference, Object listener) {
        try {
            Class<?> listenerClass = XposedHelpers.findClass(
                    "androidx.preference.Preference$OnPreferenceClickListener", sClassLoader);
            Reflect.findMethod(preference.getClass(),
                    "setOnPreferenceClickListener", listenerClass)
                    .invoke(preference, new Object[]{listener});
        } catch (Throwable t) {
                        Logs.status("SettingsHook:380", "" + "set row click listener failed: " + t);
        }
    }

    private static int dp(Context context, int value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
    }

    // ------------------------------------------------------------------
    // 3. 状态轮询与控件刷新
    // ------------------------------------------------------------------

    /**
     * onResume / onPause 不在 GallerySettingsFragment 里声明（继承自 Fragment），
     * 只能在声明处 hook，再按实例类型过滤。
     */
    private static void hookResumePause(ClassLoader classLoader) {
        try {
            final Class<?> fragmentClass = XposedHelpers.findClass(FRAGMENT_CLASS, classLoader);
            hookLifecycle(fragmentClass, "onResume", true);
            hookLifecycle(fragmentClass, "onPause", false);
        } catch (Throwable t) {
                        Logs.status("SettingsHook:402", "" + "resume/pause hook failed: " + t);
        }
    }

    private static void hookLifecycle(final Class<?> fragmentClass, String methodName,
                                      final boolean start) {
        Method method = Reflect.findMethod(fragmentClass, methodName);
        XposedBridge.hookMethod(method, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!fragmentClass.isInstance(param.thisObject)) {
                    return;
                }
                if (start) {
                    startPolling();
                } else {
                    stopPolling();
                }
            }
        });
    }

    private static void startPolling() {
        if (sHandler == null) {
            sHandler = new Handler(Looper.getMainLooper());
        }
        sPolling = true;
        sHandler.removeCallbacks(POLL);
        sHandler.post(POLL);
    }

    private static void stopPolling() {
        sPolling = false;
        if (sHandler != null) {
            sHandler.removeCallbacks(POLL);
        }
        cancelStartDelay();
        clearStartBoostUi();
    }

    private static void refreshStatus() throws Exception {
        Object preference = sPreference.get();
        if (preference == null) {
            return;
        }
        View itemView = sItemView.get();
        if (itemView != null) {
            updateControls(itemView, preference);
        } else {
            setSummary(preference, summaryText());
        }
    }

    private static void updateControls(View itemView, Object preference) throws Exception {
        boolean running = AnalyzeControl.isRunning();
        boolean canceled = running && AnalyzeControl.isCanceled();
        int boostState = running ? AnalyzeControl.boostState() : AicrProtocol.BOOST_STATE_NONE;
        boolean boostFailed = running && AnalyzeControl.boostFailed();
        if (running && sStartPending) {
            // 分析已起来：清掉可能残留的等待态
            cancelStartDelay();
        }
        if (sStartBoostPending
                && (boostState != AicrProtocol.BOOST_STATE_NONE || boostFailed || canceled)) {
            // aicr 已接管加速状态（或已失败/正在停止）：交回普通渲染
            clearStartBoostUi();
        }
        setSummary(preference, summaryText());

        View controls = itemView.findViewWithTag(CONTROLS_TAG);
        if (controls instanceof LinearLayout) {
            LinearLayout row = (LinearLayout) controls;
            if (row.getChildCount() >= 2) {
                View first = row.getChildAt(0);
                View second = row.getChildAt(1);
                if (first instanceof Button) {
                    updateBoostButton((Button) first, running, canceled, boostState, boostFailed);
                }
                if (second instanceof Button) {
                    setButtonText((Button) second, canceled ? "停止中" : "停止");
                    // 启动等待窗口内也允许点「停止」取消计时
                    ((Button) second).setEnabled(
                            (running && !canceled) || sStartPending || sStartBoostPending);
                }
            }
        } else if (controls instanceof Button) {
            Button single = (Button) controls;
            if (sStartBoostPending) {
                setButtonText(single, "加速");
                setButtonTextColor(single, BOOST_COLOR_ACCELERATE);
                setButtonAlpha(single, PENDING_ALPHA);
                single.setEnabled(false);
            } else if (running) {
                setButtonAlpha(single, 1f);
                setButtonText(single, canceled ? "停止中" : "停止");
                restoreButtonTextColor(single);
                single.setEnabled(!canceled);
            } else if (sStartPending) {
                setButtonAlpha(single, 1f);
                setButtonText(single, "加速");
                setButtonTextColor(single, BOOST_COLOR_ACCELERATE);
                single.setEnabled(true);
            } else {
                setButtonAlpha(single, 1f);
                setButtonText(single, "启动");
                restoreButtonTextColor(single);
                single.setEnabled(true);
            }
        }
    }

    /**
     * 启动按钮同时承担加速开关：未运行=启动（1 秒等待窗口内为蓝色「加速」），
     * 0-3=蓝「加速」，等待结果=压暗不可点，失败=红「加速」，4-6=默认色「降级」。
     */
    private static void updateBoostButton(Button button, boolean running, boolean canceled,
                                          int boostState, boolean boostFailed) {
        if (sStartBoostPending) {
            // 已点「加速」启动，等 aicr 接管：压暗不可点
            setButtonText(button, "加速");
            setButtonTextColor(button, BOOST_COLOR_ACCELERATE);
            setButtonAlpha(button, PENDING_ALPHA);
            button.setEnabled(false);
            return;
        }
        if (!running) {
            if (sStartPending) {
                // 1 秒等待窗口：蓝色「加速」可点，再点即启动并请求绑 4-6
                setButtonText(button, "加速");
                setButtonTextColor(button, BOOST_COLOR_ACCELERATE);
                setButtonAlpha(button, 1f);
                button.setEnabled(true);
                return;
            }
            setButtonText(button, "启动");
            restoreButtonTextColor(button);
            setButtonAlpha(button, 1f);
            button.setEnabled(true);
            return;
        }
        if (canceled) {
            setButtonText(button, "启动");
            restoreButtonTextColor(button);
            setButtonAlpha(button, 1f);
            button.setEnabled(false);
            return;
        }
        if (boostState == AicrProtocol.BOOST_STATE_PENDING) {
            setButtonText(button, "加速");
            setButtonTextColor(button, BOOST_COLOR_ACCELERATE);
            setButtonAlpha(button, PENDING_ALPHA);
            button.setEnabled(false);
            return;
        }
        if (boostState == AicrProtocol.BOOST_STATE_BOOSTED) {
            setButtonText(button, "降级");
            restoreButtonTextColor(button);
            setButtonAlpha(button, 1f);
            button.setEnabled(true);
            return;
        }
        setButtonText(button, "加速");
        setButtonTextColor(button, boostFailed ? BOOST_COLOR_FAILED : BOOST_COLOR_ACCELERATE);
        setButtonAlpha(button, 1f);
        button.setEnabled(true);
    }

    private static void setButtonAlpha(Button button, float alpha) {
        if (button.getAlpha() != alpha) {
            button.setAlpha(alpha);
        }
    }

    private static void setButtonTextColor(Button button, int color) {
        if (button.getCurrentTextColor() != color) {
            button.setTextColor(color);
        }
    }

    private static void restoreButtonTextColor(Button button) {
        ColorStateList colors = sButtonTextColors.get(button);
        if (colors != null && button.getTextColors() != colors) {
            button.setTextColor(colors);
        }
    }

    private static void removeControls(View itemView) {
        View controls = itemView.findViewWithTag(CONTROLS_TAG);
        if (controls != null && controls.getParent() instanceof ViewGroup) {
            ((ViewGroup) controls.getParent()).removeView(controls);
        }
    }

    // ------------------------------------------------------------------
    // 反射小工具
    // ------------------------------------------------------------------

    private static void setTitle(Object preference, String text) {
        try {
            Reflect.findMethod(preference.getClass(), "setTitle", CharSequence.class)
                    .invoke(preference, text);
        } catch (Throwable t) {
                        Logs.status("SettingsHook:504", "" + "setTitle failed: " + t);
        }
    }

    private static String summaryText() {
        String text = AnalyzeControl.statusText();
        if (DozeWhitelist.failureSuffix().length() > 0 || AicrStateReceiver.whitelistFailed()) {
            text += "（白名单未生效）";
        }
        return text;
    }

    private static void setSummary(Object preference, String text) {
        try {
            Method getSummary = Reflect.findMethodOrNull(preference.getClass(), "getSummary");
            if (getSummary != null) {
                Object current = getSummary.invoke(preference);
                if (current instanceof CharSequence
                        && text.contentEquals((CharSequence) current)) {
                    return;
                }
            }
            Reflect.findMethod(preference.getClass(), "setSummary", CharSequence.class)
                    .invoke(preference, text);
        } catch (Throwable t) {
                        Logs.status("SettingsHook:529", "" + "setSummary failed: " + t);
        }
    }

    private static void setSelectable(Object preference, boolean selectable) {
        try {
            Reflect.findMethod(preference.getClass(), "setSelectable", boolean.class)
                    .invoke(preference, selectable);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
                        Logs.status("SettingsHook:539", "" + "setSelectable failed: " + cause);
        }
    }
}
