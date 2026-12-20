package xyz.draumaz.hingeveil;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity implements SensorEventListener {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean shizukuSetupRunning = new AtomicBoolean(false);
    private final Shizuku.OnBinderReceivedListener shizukuReceivedListener = () -> runOnUiThread(this::refreshStatus);
    private final Shizuku.OnBinderDeadListener shizukuDeadListener = () -> runOnUiThread(this::refreshStatus);
    private final Shizuku.OnRequestPermissionResultListener shizukuPermListener = (requestCode, grantResult) -> {
        if (requestCode == ShizukuHelper.REQUEST_CODE_SHIZUKU) {
            runOnUiThread(() -> {
                refreshStatus();
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    executeShizukuSetup();
                } else {
                    Toast.makeText(this, "Shizuku permission denied", Toast.LENGTH_SHORT).show();
                }
            });
        }
    };

    private VeilPrefs prefs;
    private SensorManager sensorManager;
    private Sensor hingeSensor;
    private VeilOverlayController fallbackDemoController;
    private Button shizukuButton;

    private TextView statusText;
    private TextView angleText;
    private TextView blurLabel;
    private TextView stopLabel;
    private TextView fadeLabel;

    private volatile boolean rootAvailable = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new VeilPrefs(this);
        sensorManager = getSystemService(SensorManager.class);
        if (sensorManager != null) {
            hingeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE, false);
            if (hingeSensor == null) {
                hingeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE);
            }
        }
        fallbackDemoController = new VeilOverlayController(this, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);

        setContentView(buildUi());
        Shizuku.addBinderReceivedListenerSticky(shizukuReceivedListener);
        Shizuku.addBinderDeadListener(shizukuDeadListener);
        Shizuku.addRequestPermissionResultListener(shizukuPermListener);
        checkRootAsync();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (sensorManager != null && hingeSensor != null) {
            sensorManager.registerListener(this, hingeSensor, SensorManager.SENSOR_DELAY_UI);
        }
        refreshStatus();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
        }
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(shizukuReceivedListener);
        Shizuku.removeBinderDeadListener(shizukuDeadListener);
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener);
        fallbackDemoController.destroy();
        executor.shutdownNow();
        super.onDestroy();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0D0F12);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(44), pad, dp(32));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("HingeVeil");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("0° ↔ 180° black-to-glassy Gaussian veil (open & close)");
        subtitle.setTextColor(0xFF9AA4B2);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setPadding(0, dp(4), 0, dp(18));
        root.addView(subtitle);

        // Status card
        LinearLayout statusCard = makeCard();
        statusText = new TextView(this);
        statusText.setTextColor(0xFFD8DEE9);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusText.setTypeface(Typeface.MONOSPACE);
        statusCard.addView(statusText);

        angleText = new TextView(this);
        angleText.setText("Hinge: --.-°");
        angleText.setTextColor(0xFF88C0D0);
        angleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        angleText.setTypeface(Typeface.MONOSPACE);
        angleText.setPadding(0, dp(8), 0, 0);
        statusCard.addView(angleText);
        root.addView(statusCard, cardParams());

        // Controls card
        LinearLayout controlCard = makeCard();

        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView toggleLabel = new TextView(this);
        toggleLabel.setText("Enable Veil on Display Wake");
        toggleLabel.setTextColor(Color.WHITE);
        toggleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        toggleRow.addView(toggleLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch enableSwitch = new Switch(this);
        enableSwitch.setChecked(prefs.isEnabled());
        enableSwitch.setOnCheckedChangeListener((btn, checked) -> {
            prefs.setEnabled(checked);
            HingeVeilAccessibilityService svc = HingeVeilAccessibilityService.getInstance();
            if (svc != null) svc.refreshFromPrefs();
            refreshStatus();
        });
        toggleRow.addView(enableSwitch);
        controlCard.addView(toggleRow);

        LinearLayout powerRow = new LinearLayout(this);
        powerRow.setOrientation(LinearLayout.HORIZONTAL);
        powerRow.setGravity(Gravity.CENTER_VERTICAL);
        powerRow.setPadding(0, dp(12), 0, 0);
        TextView powerLabel = new TextView(this);
        powerLabel.setText("Take Over Power Button (Off/On)");
        powerLabel.setTextColor(Color.WHITE);
        powerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        powerRow.addView(powerLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch powerSwitch = new Switch(this);
        powerSwitch.setChecked(prefs.isPowerKeyEnabled());
        powerSwitch.setOnCheckedChangeListener((btn, checked) -> {
            prefs.setPowerKeyEnabled(checked);
            HingeVeilAccessibilityService svc = HingeVeilAccessibilityService.getInstance();
            if (svc != null) svc.refreshFromPrefs();
            refreshStatus();
        });
        powerRow.addView(powerSwitch);
        controlCard.addView(powerRow);

        // Max Blur slider (20..500 px)
        blurLabel = makeSliderLabel();
        controlCard.addView(blurLabel);
        SeekBar blurSeek = new SeekBar(this);
        blurSeek.setMax(480);
        blurSeek.setProgress(prefs.getMaxBlurPx() - 20);
        updateBlurLabel(prefs.getMaxBlurPx());
        blurSeek.setOnSeekBarChangeListener(simpleSeekListener(p -> {
            int val = p + 20;
            prefs.setMaxBlurPx(val);
            updateBlurLabel(val);
        }));
        controlCard.addView(blurSeek);

        // Stop-motion delay slider (150..1000 ms)
        stopLabel = makeSliderLabel();
        controlCard.addView(stopLabel);
        SeekBar stopSeek = new SeekBar(this);
        stopSeek.setMax(850);
        stopSeek.setProgress(prefs.getStopTimeoutMs() - 150);
        updateStopLabel(prefs.getStopTimeoutMs());
        stopSeek.setOnSeekBarChangeListener(simpleSeekListener(p -> {
            int val = p + 150;
            prefs.setStopTimeoutMs(val);
            updateStopLabel(val);
        }));
        controlCard.addView(stopSeek);

        // Finish fade duration slider (100..600 ms)
        fadeLabel = makeSliderLabel();
        controlCard.addView(fadeLabel);
        SeekBar fadeSeek = new SeekBar(this);
        fadeSeek.setMax(500);
        fadeSeek.setProgress(prefs.getFinishFadeMs() - 100);
        updateFadeLabel(prefs.getFinishFadeMs());
        fadeSeek.setOnSeekBarChangeListener(simpleSeekListener(p -> {
            int val = p + 100;
            prefs.setFinishFadeMs(val);
            updateFadeLabel(val);
        }));
        controlCard.addView(fadeSeek);

        root.addView(controlCard, cardParams());

        // Action buttons
        shizukuButton = makeButton("Setup with Shizuku (Auto-Enable Service)", 0xFF5E5CE6);
        shizukuButton.setOnClickListener(v -> runShizukuSetup());
        root.addView(shizukuButton, buttonParams());

        Button rootBtn = makeButton("Setup with Root (su)", 0xFF2E6CE6);
        rootBtn.setOnClickListener(v -> runRootSetup());
        root.addView(rootBtn, buttonParams());

        Button testBtn = makeButton("Test Veil Animation (0° → 180°)", 0xFF2B8A6E);
        testBtn.setOnClickListener(v -> triggerDemo());
        root.addView(testBtn, buttonParams());

        Button powerTestBtn = makeButton("Test Power-Off Animation (3D Fold)", 0xFF1F6F5C);
        powerTestBtn.setOnClickListener(v -> triggerPowerClosePreview());
        root.addView(powerTestBtn, buttonParams());

        Button curlTestBtn = makeButton("Test Panel Curl Animation (Fold-Back)", 0xFF6B4E9E);
        curlTestBtn.setOnClickListener(v -> triggerCurlPreview());
        root.addView(curlTestBtn, buttonParams());

        Button a11yBtn = makeButton("Open Accessibility Settings (Manual)", 0xFF2A2F38);
        a11yBtn.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(a11yBtn, buttonParams());

        return scroll;
    }

    private void checkRootAsync() {
        executor.execute(() -> {
            rootAvailable = RootHelper.hasRoot();
            runOnUiThread(this::refreshStatus);
        });
    }

    private void runShizukuSetup() {
        if (!ShizukuHelper.isAvailable()) {
            Toast.makeText(this, "Shizuku is not running — start Shizuku first", Toast.LENGTH_LONG).show();
            refreshStatus();
            return;
        }
        if (!ShizukuHelper.hasPermission()) {
            ShizukuHelper.requestPermission();
            return;
        }
        executeShizukuSetup();
    }

    private void executeShizukuSetup() {
        if (!shizukuSetupRunning.compareAndSet(false, true)) {
            Toast.makeText(this, "Shizuku setup already running…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (shizukuButton != null) {
            shizukuButton.setEnabled(false);
        }
        Toast.makeText(this, "Running Shizuku setup…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            RootHelper.Result res = ShizukuHelper.setupWithShizuku(this);
            shizukuSetupRunning.set(false);
            runOnUiThread(() -> {
                if (shizukuButton != null) {
                    shizukuButton.setEnabled(true);
                }
                Toast.makeText(this, res.message, Toast.LENGTH_LONG).show();
                refreshStatus();
            });
        });
    }

    private void runRootSetup() {
        Toast.makeText(this, "Running root setup…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            RootHelper.Result res = RootHelper.setupWithRoot(this);
            rootAvailable = res.success || RootHelper.hasRoot();
            runOnUiThread(() -> {
                Toast.makeText(this, res.message, Toast.LENGTH_LONG).show();
                refreshStatus();
            });
        });
    }

    private void triggerDemo() {
        HingeVeilAccessibilityService svc = HingeVeilAccessibilityService.getInstance();
        if (svc != null) {
            svc.playDemo();
            return;
        }
        if (Settings.canDrawOverlays(this)) {
            fallbackDemoController.playDemo();
        } else {
            Toast.makeText(this, "Enable via Root or Accessibility Settings first", Toast.LENGTH_LONG).show();
        }
    }

    private void triggerPowerClosePreview() {
        HingeVeilAccessibilityService svc = HingeVeilAccessibilityService.getInstance();
        if (svc != null) {
            svc.playPowerClosePreview();
            return;
        }
        if (Settings.canDrawOverlays(this)) {
            fallbackDemoController.playPowerClosePreview();
        } else {
            Toast.makeText(this, "Enable via Root or Accessibility Settings first", Toast.LENGTH_LONG).show();
        }
    }

    private void triggerCurlPreview() {
        HingeVeilAccessibilityService svc = HingeVeilAccessibilityService.getInstance();
        if (svc != null) {
            svc.playCurlPreview();
            return;
        }
        if (Settings.canDrawOverlays(this)) {
            fallbackDemoController.playCurlPreview();
        } else {
            Toast.makeText(this, "Enable via Root or Accessibility Settings first", Toast.LENGTH_LONG).show();
        }
    }

    private void refreshStatus() {
        WindowManager wm = getSystemService(WindowManager.class);
        boolean blurSupported = wm != null && wm.isCrossWindowBlurEnabled();
        boolean svcRunning = HingeVeilAccessibilityService.isRunning();
        boolean hasHinge = hingeSensor != null;
        String shizukuState = !ShizukuHelper.isAvailable()
                ? "NOT RUNNING"
                : (ShizukuHelper.hasPermission() ? "READY (granted)" : "RUNNING (tap to grant)");

        String summary = String.format(Locale.US,
                "Shizuku:        %s\n" +
                "Root (su):      %s\n" +
                "Veil Service:   %s\n" +
                "Hinge Sensor:   %s\n" +
                "Window Blur:    %s\n" +
                "Veil Active:    %s\n" +
                "Power Button:   %s",
                shizukuState,
                rootAvailable ? "YES" : "NO",
                svcRunning ? "RUNNING (above lockscreen)" : "NOT ENABLED",
                hasHinge ? hingeSensor.getName() : "MISSING",
                blurSupported ? "ENABLED" : "OFF (enable blurs in system)",
                prefs.isEnabled() ? "ON" : "OFF",
                (svcRunning ? HingeVeilAccessibilityService.getInstance().getPowerKeyStatus()
                        : "INACTIVE (service not enabled)")
                        + (prefs.isPowerKeyEnabled() ? "" : " [disabled]")
        );
        statusText.setText(summary);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() == Sensor.TYPE_HINGE_ANGLE && event.values.length > 0) {
            angleText.setText(String.format(Locale.US, "Hinge: %.1f°", event.values[0]));
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void updateBlurLabel(int px) {
        blurLabel.setText("Max Gaussian Blur Radius: " + px + " px");
    }

    private void updateStopLabel(int ms) {
        stopLabel.setText("Dismiss After Hinge Stops: " + ms + " ms");
    }

    private void updateFadeLabel(int ms) {
        fadeLabel.setText("Final Clear Fade Duration: " + ms + " ms");
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        card.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF171B22);
        bg.setCornerRadius(dp(14));
        card.setBackground(bg);
        return card;
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        return lp;
    }

    private Button makeButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(12));
        b.setBackground(bg);
        int v = dp(12);
        b.setPadding(dp(16), v, dp(16), v);
        return b;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        return lp;
    }

    private TextView makeSliderLabel() {
        TextView tv = new TextView(this);
        tv.setTextColor(0xFFCBD5E1);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setPadding(0, dp(16), 0, dp(4));
        return tv;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private interface IntConsumer {
        void accept(int value);
    }

    private static SeekBar.OnSeekBarChangeListener simpleSeekListener(IntConsumer onProgress) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) onProgress.accept(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        };
    }
}
