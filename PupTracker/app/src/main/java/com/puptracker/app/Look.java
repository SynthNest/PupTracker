package com.puptracker.app;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.webkit.WebView;

import org.json.JSONObject;

/**
 * Profile → Look on the Android side (2.17): the bar colours and text size that go with the chosen background, and
 * which launcher icon is shown. The page decides; this only remembers the last choice so the next start opens in the
 * right colours, and checks every value it gets.
 */
final class Look {
    private Look() { }

    private static final String PREFS = "pup_look";
    static final String[] ICONS = {"paw", "heart", "bone", "collar", "discreet"};
    private static final String[] ALIASES = {".MainActivity", ".IconHeart", ".IconBone", ".IconCollar", ".IconDiscreet"};
    private static final int DEFAULT_BG = 0xFF17111F;

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** Remember a look sent by the page: {bg: "#rrggbb", light: bool, size: 90|100|115|130}. False when it isn't one. */
    static boolean save(Context c, String json) {
        try {
            JSONObject o = new JSONObject(json);
            String bg = o.optString("bg", "");
            if (!bg.matches("#[0-9a-fA-F]{6}")) return false;
            int size = o.optInt("size", 100);
            if (size != 90 && size != 100 && size != 115 && size != 130) size = 100;
            prefs(c).edit().putInt("bg", Color.parseColor(bg)).putBoolean("light", o.optBoolean("light", false)).putInt("size", size).apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Put the remembered look on the window: bar colours (light icons on dark, dark on light) and the text size. */
    @SuppressWarnings("deprecation")
    static void apply(Activity a, View root, WebView web) {
        SharedPreferences p = prefs(a);
        int bg = p.getInt("bg", DEFAULT_BG);
        boolean light = p.getBoolean("light", false);
        root.setBackgroundColor(bg);
        if (web != null) {
            web.setBackgroundColor(bg);
            web.getSettings().setTextZoom(p.getInt("size", 100));
        }
        Window w = a.getWindow();
        w.setStatusBarColor(bg);
        w.setNavigationBarColor(bg);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ic = w.getInsetsController();
            if (ic != null) {
                int both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ic.setSystemBarsAppearance(light ? both : 0, both);
            }
        } else {
            View d = w.getDecorView();
            int f = d.getSystemUiVisibility();
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
            d.setSystemUiVisibility(light ? (f | flags) : (f & ~flags));
        }
    }

    /** The launcher icon in use (the first alias that's switched on). */
    static String icon(Context c) {
        PackageManager pm = c.getPackageManager();
        for (int i = 0; i < ICONS.length; i++) {
            int s = pm.getComponentEnabledSetting(new ComponentName(c, c.getPackageName() + ALIASES[i]));
            boolean on = s == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || (s == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && i == 0);
            if (on) return ICONS[i];
        }
        return ICONS[0];
    }

    /** Show another launcher icon: switch its alias on first, then the others off, so there's always one. */
    static boolean setIcon(Context c, String id) {
        int want = -1;
        for (int i = 0; i < ICONS.length; i++) if (ICONS[i].equals(id)) want = i;
        if (want < 0) return false;
        PackageManager pm = c.getPackageManager();
        String pkg = c.getPackageName();
        try {
            pm.setComponentEnabledSetting(new ComponentName(c, pkg + ALIASES[want]),
                    want == 0 ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT : PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
            for (int i = 0; i < ICONS.length; i++) {
                if (i == want) continue;
                pm.setComponentEnabledSetting(new ComponentName(c, pkg + ALIASES[i]), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
