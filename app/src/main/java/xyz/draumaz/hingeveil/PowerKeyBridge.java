package xyz.draumaz.hingeveil;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import rikka.shizuku.Shizuku;

/**
 * Launches and talks to the hvkeyd evdev helper so HingeVeil can intercept short power-button
 * presses while the display is interactive, play its own screen-off animation, then inject sleep.
 * Works through root (su) or Shizuku (daemon UserService). While the screen is off the helper is
 * ungrabbed so the physical power key wakes the device normally (covered by the dormant veil).
 */
public final class PowerKeyBridge {
    private static final String TAG = "HingeVeilPower";
    private static final String DAEMON_PATH = "/data/local/tmp/hingeveil-keyd";
    private static final String ASSET_NAME = "hvkeyd";

    public interface Listener {
        void onPowerShortPress();

        void onPowerLongPress();

        void onPowerChord();
    }

    private interface LineCallback {
        void onLine(String line);
    }

    private interface ExitCallback {
        void onExit(int code);
    }

    private interface Transport {
        String name();

        void connect(byte[] binary, LineCallback lineCb, ExitCallback exitCb) throws Exception;

        void send(String line) throws Exception;

        void close();
    }

    private final Context context;
    private final Listener listener;
    private final BooleanSupplier enabledCheck;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hv-power-bridge");
        t.setDaemon(true);
        return t;
    });
    private final Object writeLock = new Object();
    private final AtomicBoolean starting = new AtomicBoolean(false);

    private volatile Transport transport;
    private volatile boolean active = false;
    private volatile boolean stopped = false;
    private volatile String status = "INACTIVE (not started)";
    private volatile long lastAttemptMs = 0L;

    public PowerKeyBridge(Context context, Listener listener, BooleanSupplier enabledCheck) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.enabledCheck = enabledCheck;
    }

    public String getStatus() {
        return status;
    }

    public boolean isActive() {
        return active;
    }

    /** Start the privileged helper if possible (off the main thread). Safe to call repeatedly. */
    public void start() {
        if (stopped || !enabledCheck.getAsBoolean()) return;
        if (active) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastAttemptMs < 2500L) return;
        if (!starting.compareAndSet(false, true)) return;
        lastAttemptMs = now;
        executor.execute(() -> {
            try {
                if (stopped || active) return;
                byte[] binary = readAsset();
                Transport t;
                if (RootHelper.hasRoot()) {
                    RootTransport rt = new RootTransport();
                    rt.connect(binary, this::onDaemonLine, this::onDaemonExit);
                    t = rt;
                } else if (!stopped && ShizukuHelper.isAvailable() && ShizukuHelper.hasPermission()) {
                    ShizukuTransport st = new ShizukuTransport(context);
                    st.connect(binary, this::onDaemonLine, this::onDaemonExit);
                    t = st;
                } else {
                    active = false;
                    status = ShizukuHelper.isAvailable()
                            ? "INACTIVE (grant Shizuku permission or provide root)"
                            : "INACTIVE (root or Shizuku required)";
                    Log.d(TAG, "Power-key daemon unavailable: " + status);
                    return;
                }
                if (stopped) {
                    t.close();
                    return;
                }
                transport = t;
                active = true;
                status = "ACTIVE (" + t.name() + ")";
                sendLineInternal("LONGPRESS_TIMEOUT " + getLongPressTimeoutMs());
                if (enabledCheck.getAsBoolean() && isInteractive()) {
                    sendLineInternal("GRAB");
                }
                Log.i(TAG, "Power-key daemon started via " + t.name());
            } catch (Throwable e) {
                Log.w(TAG, "Power-key daemon failed", e);
                active = false;
                status = "INACTIVE (" + shortMessage(e) + ")";
            } finally {
                starting.set(false);
            }
        });
    }

    public void stop() {
        stopped = true;
        executor.execute(() -> {
            Transport t = transport;
            transport = null;
            active = false;
            status = "INACTIVE (stopped)";
            if (t != null) {
                try {
                    t.close();
                } catch (Throwable ignored) {
                }
            }
        });
        executor.shutdown();
    }

    public void onScreenOn() {
        if (!enabledCheck.getAsBoolean()) return;
        if (!active) {
            start();
            return;
        }
        sendLine("GRAB");
    }

    public void onScreenOff() {
        if (active) {
            sendLine("UNGRAB");
        }
    }

    public void refreshGrabState() {
        if (!active) {
            start();
            return;
        }
        if (enabledCheck.getAsBoolean() && isInteractive()) {
            sendLine("GRAB");
        } else {
            sendLine("UNGRAB");
        }
    }

    /** Ask the helper to inject KEYCODE_SLEEP. Returns false if the helper is gone. */
    public boolean requestSleep() {
        if (!active) return false;
        return sendLine("SLEEP");
    }

    public boolean replayShortPress() {
        if (!active) return false;
        return sendLine("REPLAY");
    }

    public boolean requestDoubleTapReplay() {
        if (!active) return false;
        return sendLine("DOUBLETAP");
    }

    private boolean isInteractive() {
        PowerManager pm = context.getSystemService(PowerManager.class);
        return pm != null && pm.isInteractive();
    }

    private long getLongPressTimeoutMs() {
        try {
            long v = Settings.Global.getLong(context.getContentResolver(),
                    "power_button_long_press_duration_ms", 500L);
            return Math.max(150L, Math.min(5000L, v));
        } catch (Throwable t) {
            return 500L;
        }
    }

    private byte[] readAsset() throws IOException {
        try (InputStream is = context.getAssets().open(ASSET_NAME);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private boolean sendLine(String line) {
        boolean ok = sendLineInternal(line);
        if (!ok) {
            Log.w(TAG, "sendLine failed: " + line);
        }
        return ok;
    }

    private boolean sendLineInternal(String line) {
        Transport t = transport;
        if (t == null) return false;
        synchronized (writeLock) {
            try {
                t.send(line);
                return true;
            } catch (Throwable e) {
                Log.w(TAG, "Daemon write failed: " + line, e);
                return false;
            }
        }
    }

    private void onDaemonLine(String line) {
        if (line == null) return;
        Log.d(TAG, "< " + line);
        if (line.startsWith("ERR grab")) {
            // A previous helper may still be releasing its EVIOCGRAB; retry shortly.
            Log.w(TAG, "Grab failed, will retry: " + line);
            mainHandler.postDelayed(() -> {
                if (active && enabledCheck.getAsBoolean() && isInteractive()) {
                    sendLine("GRAB");
                }
            }, 1500L);
        } else if (line.startsWith("PWR_UP ")) {
            mainHandler.post(listener::onPowerShortPress);
        } else if (line.startsWith("PWR_LONG")) {
            mainHandler.post(listener::onPowerLongPress);
        } else if (line.startsWith("CHORD")) {
            mainHandler.post(listener::onPowerChord);
        }
    }

    private void onDaemonExit(int code) {
        if (stopped) return;
        Log.w(TAG, "Power-key daemon exited code=" + code);
        active = false;
        transport = null;
        status = "INACTIVE (daemon exited " + code + ")";
    }

    private static String shortMessage(Throwable t) {
        String m = t.getMessage();
        return m != null && !m.isEmpty() ? m : t.getClass().getSimpleName();
    }

    // ---------------------------------------------------------------------------------------

    private static final class RootTransport implements Transport {
        private Process proc;

        @Override
        public String name() {
            return "root";
        }

        @Override
        public void connect(byte[] binary, LineCallback lineCb, ExitCallback exitCb) throws Exception {
            String newPath = DAEMON_PATH + ".new";
            Process stage = new ProcessBuilder("su", "-c",
                    "cat > " + newPath + " && chmod 755 " + newPath
                            + " && mv -f " + newPath + " " + DAEMON_PATH)
                    .redirectErrorStream(true)
                    .start();
            try (OutputStream os = stage.getOutputStream()) {
                os.write(binary);
            }
            String stageOut = readAll(stage.getInputStream());
            boolean finished = stage.waitFor(10, TimeUnit.SECONDS);
            if (!finished || stage.exitValue() != 0) {
                if (!finished) stage.destroy();
                throw new IOException("staging failed: " + stageOut.trim());
            }
            Process p = new ProcessBuilder("su", "-c", "exec " + DAEMON_PATH)
                    .redirectErrorStream(true)
                    .start();
            proc = p;
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        lineCb.onLine(line);
                    }
                } catch (Exception ignored) {
                }
                int code = 0;
                try {
                    code = p.waitFor();
                } catch (Exception ignored) {
                }
                exitCb.onExit(code);
            }, "hvkeyd-root-reader");
            reader.setDaemon(true);
            reader.start();
        }

        @Override
        public void send(String line) throws Exception {
            Process p = proc;
            if (p == null) throw new IOException("daemon not running");
            OutputStream os = p.getOutputStream();
            os.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        }

        @Override
        public void close() {
            Process p = proc;
            proc = null;
            if (p != null) p.destroy();
        }

        private static String readAll(InputStream is) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static final class ShizukuTransport implements Transport {
        private final Context context;
        private final CountDownLatch connected = new CountDownLatch(1);
        private volatile IKeyDaemonService service;
        private Shizuku.UserServiceArgs args;
        private ServiceConnection conn;

        ShizukuTransport(Context context) {
            this.context = context;
        }

        @Override
        public String name() {
            return "Shizuku";
        }

        @Override
        public void connect(byte[] binary, LineCallback lineCb, ExitCallback exitCb) throws Exception {
            args = new Shizuku.UserServiceArgs(
                    new ComponentName(context.getPackageName(), KeyDaemonService.class.getName()))
                    .daemon(true)
                    .processNameSuffix("keyd")
                    .debuggable(false)
                    .version(1);
            conn = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    service = IKeyDaemonService.Stub.asInterface(binder);
                    connected.countDown();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    connected.countDown();
                }
            };
            Shizuku.bindUserService(args, conn);
            if (!connected.await(6, TimeUnit.SECONDS)) {
                throw new IOException("Shizuku UserService bind timeout");
            }
            IKeyDaemonService svc = service;
            if (svc == null) {
                throw new IOException("Shizuku UserService not connected");
            }
            IKeyDaemonCallback.Stub cb = new IKeyDaemonCallback.Stub() {
                @Override
                public void onLine(String line) {
                    lineCb.onLine(line);
                }

                @Override
                public void onExit(int code) {
                    exitCb.onExit(code);
                }
            };
            svc.start(binary, DAEMON_PATH, cb);
        }

        @Override
        public void send(String line) throws Exception {
            IKeyDaemonService svc = service;
            if (svc == null) throw new IOException("daemon not connected");
            svc.sendLine(line);
        }

        @Override
        public void close() {
            IKeyDaemonService svc = service;
            service = null;
            try {
                if (svc != null) {
                    svc.stop();
                }
            } catch (RemoteException ignored) {
            }
            try {
                if (args != null && conn != null) {
                    Shizuku.unbindUserService(args, conn, true);
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
