package xyz.draumaz.hingeveil;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Runs inside Shizuku's privileged process (shell/root) to apply HingeVeil setup commands.
 */
public final class ShellUserService extends IShellService.Stub {

    @Override
    public void destroy() {
        System.exit(0);
    }

    @Override
    public String runCommand(String command) {
        Process proc = null;
        try {
            proc = new ProcessBuilder("sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            int code = proc.waitFor();
            return "EXIT=" + code + "\n" + sb.toString().trim();
        } catch (Exception e) {
            return "EXIT=-1\n" + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            if (proc != null) {
                proc.destroy();
            }
        }
    }
}
