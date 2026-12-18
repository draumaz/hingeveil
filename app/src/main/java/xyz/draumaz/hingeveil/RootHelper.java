package xyz.draumaz.hingeveil;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public final class RootHelper {
    public static final class Result {
        public final boolean success;
        public final String message;

        public Result(boolean success, String message) {
            this.success = success;
            this.message = message;
        }
    }

    private RootHelper() {}

    public static boolean hasRoot() {
        Result r = runSu("id");
        return r.success && r.message.contains("uid=0");
    }

    public static String buildSetupCommand(Context context) {
        String pkg = context.getPackageName();
        String component = pkg + "/" + HingeVeilAccessibilityService.class.getName();

        // Append our accessibility service without clobbering existing ones, grant overlay + blur + idle whitelist.
        return "cur=$(settings get secure enabled_accessibility_services); " +
                "if [ \"$cur\" = \"null\" ] || [ -z \"$cur\" ]; then " +
                "  settings put secure enabled_accessibility_services '" + component + "'; " +
                "elif ! echo \"$cur\" | grep -q '" + component + "'; then " +
                "  settings put secure enabled_accessibility_services \"$cur:" + component + "\"; " +
                "fi; " +
                "settings put secure accessibility_enabled 1; " +
                "appops set " + pkg + " SYSTEM_ALERT_WINDOW allow; " +
                "dumpsys deviceidle whitelist +" + pkg + " >/dev/null 2>&1 || true; " +
                "settings put global disable_window_blurs 0; " +
                "echo OK";
    }

    public static Result setupWithRoot(Context context) {
        Result r = runSu(buildSetupCommand(context));
        if (r.success && r.message.contains("OK")) {
            return new Result(true, "Root setup applied (Accessibility overlay + blurs enabled)");
        }
        return new Result(false, r.message.isEmpty() ? "su failed or denied" : r.message);
    }

    private static Result runSu(String command) {
        Process proc = null;
        try {
            proc = new ProcessBuilder("su", "-c", command)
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
            return new Result(code == 0, sb.toString().trim());
        } catch (Exception e) {
            return new Result(false, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            if (proc != null) {
                proc.destroy();
            }
        }
    }
}
