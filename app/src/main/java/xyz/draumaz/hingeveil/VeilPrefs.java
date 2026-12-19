package xyz.draumaz.hingeveil;

import android.content.Context;
import android.content.SharedPreferences;

public final class VeilPrefs {
    private static final String PREFS_NAME = "hinge_veil_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_MAX_BLUR_PX = "max_blur_px_v2";
    private static final String KEY_STOP_TIMEOUT_MS = "stop_timeout_ms";
    private static final String KEY_FINISH_FADE_MS = "finish_fade_ms";
    private static final String KEY_POWER_KEY_ENABLED = "power_key_enabled";

    public static final int DEFAULT_MAX_BLUR_PX = 300;
    public static final int DEFAULT_STOP_TIMEOUT_MS = 600;
    public static final int DEFAULT_FINISH_FADE_MS = 260;

    private final SharedPreferences prefs;

    public VeilPrefs(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isEnabled() {
        return prefs.getBoolean(KEY_ENABLED, true);
    }

    public void setEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public int getMaxBlurPx() {
        return prefs.getInt(KEY_MAX_BLUR_PX, DEFAULT_MAX_BLUR_PX);
    }

    public void setMaxBlurPx(int px) {
        prefs.edit().putInt(KEY_MAX_BLUR_PX, Math.max(20, Math.min(500, px))).apply();
    }

    public int getStopTimeoutMs() {
        return prefs.getInt(KEY_STOP_TIMEOUT_MS, DEFAULT_STOP_TIMEOUT_MS);
    }

    public void setStopTimeoutMs(int ms) {
        prefs.edit().putInt(KEY_STOP_TIMEOUT_MS, Math.max(120, Math.min(1200, ms))).apply();
    }

    public boolean isPowerKeyEnabled() {
        return prefs.getBoolean(KEY_POWER_KEY_ENABLED, true);
    }

    public void setPowerKeyEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_POWER_KEY_ENABLED, enabled).apply();
    }

    public int getFinishFadeMs() {
        return prefs.getInt(KEY_FINISH_FADE_MS, DEFAULT_FINISH_FADE_MS);
    }

    public void setFinishFadeMs(int ms) {
        prefs.edit().putInt(KEY_FINISH_FADE_MS, Math.max(80, Math.min(800, ms))).apply();
    }
}
