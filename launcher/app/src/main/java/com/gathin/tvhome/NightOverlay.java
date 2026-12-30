package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * Night light on TVs without colour settings this can use: a warm tint over everything, drawn by the helper service.
 * It takes no focus and no key, so nothing under it notices. A tint can only add its colour to black, so it is
 * capped: at most {@link #MOST} of it, in a dark amber, whatever the warmth.
 */
final class NightOverlay {
    /** A dark amber: with {@link #MOST} of it, black becomes about (25, 12, 0) and white loses about 30 % of its light. */
    static final int COLOUR = 0xFF401F00;
    static final float MOST = 0.39f, LEAST = 0.12f;

    private final AccessibilityService service;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private View view;
    private WindowManager.LayoutParams at;

    NightOverlay(AccessibilityService service) {
        this.service = service;
    }

    /** How much of the tint a warmth asks for: 500 the most, 900 the least. */
    static float strength(int warmth) {
        float t = (NightPlan.MILDEST - warmth) / (float) (NightPlan.MILDEST - NightPlan.WARMEST);
        return LEAST + (MOST - LEAST) * Math.max(0, Math.min(1, t));
    }

    /** From any thread. 0 takes the window away, so nothing is kept in memory while it's off. */
    void show(float strength) {
        ui.post(() -> apply(Math.max(0, Math.min(MOST, strength))));
    }

    private void apply(float alpha) {
        WindowManager windows = service.getSystemService(WindowManager.class);
        try {
            if (alpha <= 0) {
                if (view != null) windows.removeViewImmediate(view);
                view = null;
                return;
            }
            if (view != null) {
                at.alpha = alpha;   // the window's own strength: the picture under it isn't drawn again
                windows.updateViewLayout(view, at);
                return;
            }
            View v = new View(service);
            v.setBackgroundColor(COLOUR);
            v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            at = new WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            at.gravity = Gravity.TOP | Gravity.START;
            at.alpha = alpha;
            at.setTitle("Night light");
            windows.addView(v, at);
            view = v;
        } catch (RuntimeException gone) {
            view = null;   // the service was unbound in between
        }
    }
}
