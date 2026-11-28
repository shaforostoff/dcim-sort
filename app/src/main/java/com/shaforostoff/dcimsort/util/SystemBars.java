package com.shaforostoff.dcimsort.util;

import android.app.Activity;
import android.graphics.Insets;
import android.view.View;
import android.view.WindowInsets;

/**
 * System-bar inset handling, shared by every Activity (edge-to-edge is mandatory from API 35, so
 * each screen has to pad itself out from under the status and navigation bars).
 */
public final class SystemBars {
    private SystemBars() {}

    /** Pads the activity's content view out from under the system bars and the display cutout. */
    public static void padContent(Activity activity) {
        View root = activity.findViewById(android.R.id.content);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Sdk.atLeastR()) {
                // systemBars() leaves out the cutout, and from API 35 the window always draws under
                // it, so a side cutout in landscape would cover content.
                Insets i = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        root.requestApplyInsets();
    }

    public static int top(WindowInsets insets) {
        return Sdk.atLeastR()
                ? insets.getInsets(WindowInsets.Type.systemBars()).top
                : insets.getSystemWindowInsetTop();
    }

    public static int bottom(WindowInsets insets) {
        return Sdk.atLeastR()
                ? insets.getInsets(WindowInsets.Type.systemBars()).bottom
                : insets.getSystemWindowInsetBottom();
    }
}
