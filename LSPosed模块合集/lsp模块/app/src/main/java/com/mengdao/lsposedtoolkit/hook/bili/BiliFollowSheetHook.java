package com.mengdao.lsposedtoolkit.hook.bili;

import android.app.Dialog;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import com.mengdao.lsposedtoolkit.Logs;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 修复 B 站 8.89.0「已关注」底部选项弹层只显示一行的问题。
 *
 * 弹层实现为 rm1.e（AppCompatDialog），布局
 * bili_app_dialog_bottom_option_sheet 里的 RecyclerView 在 XML 中是 0dp，
 * 高度由 rm1.e.onStart() 运行时用 ConstraintSet 设为 wrap + 60% 屏高；
 * 而 adapter/数据在 onCreate 的 Handler.post(v) 里才挂上，约束先作用于空列表，
 * 最终列表视口约一行，只能下滑看其余项。
 *
 * 修法：在 onStart 返回后把列表高度改成 wrap_content（长列表上限 80% 屏高），
 * 并重设窗口高度为 wrap_content。纯运行时修正，不改 APK。
 */
public final class BiliFollowSheetHook {

    /** 弹层类；8.89.0 的混淆名，升级版本可能变化。 */
    private static final String SHEET_CLASS = "rm1.e";

    /** 布局 bili_app_dialog_bottom_option_sheet 中列表的 id 名。 */
    private static final String ID_RECYCLERVIEW = "recyclerview";

    private static final String PKG_BILI = "tv.danmaku.bili";

    /** 长列表时保留的上限：屏高 80%。 */
    private static final float MAX_HEIGHT_RATIO = 0.8f;

    /** 数据可能晚于 onStart 到达；最多重试 2 次。 */
    private static final int MAX_ATTEMPTS = 2;

    private BiliFollowSheetHook() {
    }

    public static void install(ClassLoader classLoader) {
        Class<?> sheetClass = XposedHelpers.findClassIfExists(SHEET_CLASS, classLoader);
        if (sheetClass == null) {
            log("class not found: " + SHEET_CLASS);
            return;
        }
        Method onStart = XposedHelpers.findMethodExactIfExists(sheetClass, "onStart");
        if (onStart == null) {
            log("method not found: " + SHEET_CLASS + "#onStart");
            return;
        }
        XposedBridge.hookMethod(onStart, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!(param.thisObject instanceof Dialog)) {
                    return;
                }
                Dialog dialog = (Dialog) param.thisObject;
                View recycler = findRecycler(dialog);
                if (recycler == null) {
                    log("recyclerview not found");
                    return;
                }
                recycler.post(() -> applyFix(dialog, recycler, 0));
            }
        });
        log("hooked " + SHEET_CLASS + "#onStart");
    }

    private static void applyFix(Dialog dialog, View recycler, int attempt) {
        try {
            if (!dialog.isShowing()) {
                return;
            }
            int unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
            recycler.measure(unspecified, unspecified);
            int contentHeight = recycler.getMeasuredHeight();

            if (contentHeight <= 0 && attempt < MAX_ATTEMPTS) {
                recycler.postDelayed(() -> applyFix(dialog, recycler, attempt + 1), 48L);
                return;
            }

            ViewGroup.LayoutParams lp = recycler.getLayoutParams();
            if (lp == null) {
                return;
            }
            int maxHeight = (int) (displayHeight(dialog) * MAX_HEIGHT_RATIO);
            lp.height = contentHeight > 0
                    ? Math.min(contentHeight, maxHeight)
                    : ViewGroup.LayoutParams.WRAP_CONTENT;
            recycler.setLayoutParams(lp);

            Window window = dialog.getWindow();
            if (window != null) {
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            recycler.requestLayout();
            View decor = window == null ? null : window.getDecorView();
            if (decor != null) {
                decor.requestLayout();
            }
            log("fixed height=" + lp.height + " content=" + contentHeight + " max=" + maxHeight);
        } catch (Throwable t) {
            log("applyFix failed: " + t);
        }
    }

    private static View findRecycler(Dialog dialog) {
        int id = dialog.getContext().getResources()
                .getIdentifier(ID_RECYCLERVIEW, "id", PKG_BILI);
        if (id != 0) {
            View byId = dialog.findViewById(id);
            if (byId != null) {
                return byId;
            }
        }
        Window window = dialog.getWindow();
        View decor = window == null ? null : window.getDecorView();
        return decor == null ? null : findRecyclerByClass(decor);
    }

    private static View findRecyclerByClass(View view) {
        if (isRecyclerView(view)) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findRecyclerByClass(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isRecyclerView(View view) {
        for (Class<?> c = view.getClass(); c != null; c = c.getSuperclass()) {
            String name = c.getName();
            if (name.equals("androidx.recyclerview.widget.RecyclerView")
                    || name.equals("tv.danmaku.bili.widget.RecyclerView")) {
                return true;
            }
        }
        return false;
    }

    private static int displayHeight(Dialog dialog) {
        DisplayMetrics dm = dialog.getContext().getResources().getDisplayMetrics();
        return dm == null ? 0 : dm.heightPixels;
    }

    private static void log(String message) {
        Logs.status("BiliFollowSheetHook:1", "" + message);
    }
}
