package xyz.draumaz.hingeveil;

import android.os.IBinder;
import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Shizuku UserService process (shell/root uid, inherits AID_INPUT) that runs the bundled
 * arm64 hvkeyd evdev helper and proxies its line protocol over Binder.
 */
public final class KeyDaemonService extends IKeyDaemonService.Stub {
    private static final String DEFAULT_PATH = "/data/local/tmp/hingeveil-keyd";

    private Process proc;

    @Override
    public void destroy() {
        stop();
        System.exit(0);
    }

    @Override
    public void start(byte[] binary, String path, IKeyDaemonCallback callback) {
        stop();
        try {
            File file = new File(path != null && !path.isEmpty() ? path : DEFAULT_PATH);
            File tmp = new File(file.getAbsolutePath() + ".new");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(binary);
            }
            if (!tmp.setExecutable(true, false)) {
                Runtime.getRuntime().exec(new String[]{"chmod", "755", tmp.getAbsolutePath()}).waitFor();
            }
            if (!tmp.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                if (!tmp.renameTo(file)) {
                    throw new IllegalStateException("cannot install " + file);
                }
            }
            // If the app dies while the daemon is running, stop it so EVIOCGRAB is released.
            try {
                callback.asBinder().linkToDeath(() -> stop(), 0);
            } catch (RemoteException ignored) {
            }
            ProcessBuilder pb = new ProcessBuilder(file.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            proc = p;
            Thread pump = new Thread(() -> {
                int code = 0;
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        try {
                            callback.onLine(line);
                        } catch (RemoteException ignored) {
                        }
                    }
                } catch (Exception ignored) {
                }
                try {
                    code = p.waitFor();
                } catch (Exception ignored) {
                }
                try {
                    callback.onExit(code);
                } catch (RemoteException ignored) {
                }
            }, "hvkeyd-pump");
            pump.setDaemon(true);
            pump.start();
        } catch (Throwable t) {
            try {
                callback.onExit(-1);
            } catch (RemoteException ignored) {
            }
        }
    }

    @Override
    public void sendLine(String line) {
        Process p = proc;
        if (p == null) return;
        try {
            OutputStream os = p.getOutputStream();
            os.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void stop() {
        Process p = proc;
        proc = null;
        if (p != null) {
            p.destroy();
        }
    }
}
