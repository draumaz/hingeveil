package xyz.draumaz.hingeveil;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import rikka.shizuku.Shizuku;

public final class ShizukuHelper {
    public static final int REQUEST_CODE_SHIZUKU = 1001;

    private ShizukuHelper() {}

    public static boolean isAvailable() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean hasPermission() {
        try {
            return Shizuku.pingBinder()
                    && !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void requestPermission() {
        try {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
                Shizuku.requestPermission(REQUEST_CODE_SHIZUKU);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Binds ShellUserService via Shizuku, applies HingeVeil setup commands, and unbinds cleanly.
     * Must be called off the main thread.
     */
    public static RootHelper.Result setupWithShizuku(Context context) {
        Log.d("HingeVeilShizuku", "setupWithShizuku starting");
        if (!isAvailable()) {
            return new RootHelper.Result(false, "Shizuku is not running");
        }
        if (!hasPermission()) {
            return new RootHelper.Result(false, "Shizuku permission not granted");
        }

        String command = RootHelper.buildSetupCommand(context);
        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                new ComponentName(context.getPackageName(), ShellUserService.class.getName()))
                .daemon(false)
                .processNameSuffix("shizuku_setup")
                .debuggable(false)
                .version(1);

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<RootHelper.Result> resultRef = new AtomicReference<>(
                new RootHelper.Result(false, "Timed out waiting for Shizuku UserService"));

        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                try {
                    IShellService svc = IShellService.Stub.asInterface(binder);
                    String out = svc.runCommand(command);
                    boolean ok = out != null && out.startsWith("EXIT=0") && out.contains("OK");
                    resultRef.set(new RootHelper.Result(
                            ok,
                            ok ? "Shizuku setup applied (Accessibility overlay + blurs enabled)" : out
                    ));
                } catch (Throwable t) {
                    resultRef.set(new RootHelper.Result(false, "Shizuku call failed: " + t.getMessage()));
                } finally {
                    latch.countDown();
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                latch.countDown();
            }
        };

        try {
            Log.d("HingeVeilShizuku", "binding ShellUserService");
            Shizuku.bindUserService(args, connection);
            boolean done = latch.await(10, TimeUnit.SECONDS);
            Log.d("HingeVeilShizuku", "bind result done=" + done + " msg=" + resultRef.get().message);
        } catch (Throwable t) {
            Log.w("HingeVeilShizuku", "setup threw", t);
            return new RootHelper.Result(false, "Shizuku bind failed: " + t.getMessage());
        } finally {
            try {
                Shizuku.unbindUserService(args, connection, true);
            } catch (Throwable ignored) {
            }
        }

        return resultRef.get();
    }
}
