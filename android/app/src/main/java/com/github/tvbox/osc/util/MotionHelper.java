package com.github.tvbox.osc.util;

import android.view.View;
import android.view.animation.Interpolator;

import androidx.core.view.ViewCompat;
import androidx.core.view.animation.PathInterpolatorCompat;

import com.orhanobut.hawk.Hawk;

/**
 * 统一的 Android TV 焦点动效与减少动态（REDUCE_MOTION）管理工具。
 *
 * <p>对齐 {@code docs/ui-audit/2026-08-10/materials/motion-spec.json}：
 * <ul>
 *   <li>进入焦点：120ms, scale 1.06, cubic-bezier(0.2, 0.0, 0.0, 1.0)</li>
 *   <li>离开焦点：100ms, scale 1.00, cubic-bezier(0.2, 0.0, 0.0, 1.0)</li>
 *   <li>减少动态模式：scale 固定 1.00，时长 0ms</li>
 * </ul>
 */
public final class MotionHelper {
    public static final float FOCUS_SCALE = 1.06f;
    public static final long FOCUS_ENTER_MS = 120L;
    public static final long FOCUS_EXIT_MS = 100L;
    private static final float FOCUS_TRANSLATION_Z = 8f;

    private static volatile Boolean cachedReduceMotion;
    private static Interpolator focusInterpolator;

    private MotionHelper() {
    }

    public static float focusScaleFor(boolean focused, boolean reduceMotion) {
        return (focused && !reduceMotion) ? FOCUS_SCALE : 1.0f;
    }

    public static long focusDurationFor(boolean focused, boolean reduceMotion) {
        if (reduceMotion) return 0L;
        return focused ? FOCUS_ENTER_MS : FOCUS_EXIT_MS;
    }

    public static boolean isReduceMotion() {
        Boolean cached = cachedReduceMotion;
        if (cached != null) return cached;
        boolean value = false;
        try {
            value = Hawk.get(HawkConfig.REDUCE_MOTION, false);
        } catch (Throwable ignored) {
        }
        cachedReduceMotion = value;
        return value;
    }

    public static void setReduceMotion(boolean enabled) {
        cachedReduceMotion = enabled;
    }

    public static boolean refreshReduceMotion() {
        cachedReduceMotion = null;
        return isReduceMotion();
    }

    private static Interpolator getFocusInterpolator() {
        if (focusInterpolator == null) {
            focusInterpolator = PathInterpolatorCompat.create(0.2f, 0.0f, 0.0f, 1.0f);
        }
        return focusInterpolator;
    }

    public static void applyFocusScale(View view, boolean focused) {
        if (view == null) return;
        view.animate().cancel();
        boolean reduce = isReduceMotion();
        float targetScale = focusScaleFor(focused, reduce);
        ViewCompat.setTranslationZ(view, focused ? FOCUS_TRANSLATION_Z : 0f);
        if (reduce) {
            view.setScaleX(1.0f);
            view.setScaleY(1.0f);
            return;
        }
        view.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(focusDurationFor(focused, false))
                .setInterpolator(getFocusInterpolator())
                .start();
    }

    public static void resetFocusScale(View view) {
        if (view == null) return;
        view.animate().cancel();
        view.setScaleX(1.0f);
        view.setScaleY(1.0f);
        ViewCompat.setTranslationZ(view, 0f);
    }
}
