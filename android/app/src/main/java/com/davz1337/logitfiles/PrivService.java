package com.davz1337.logitfiles;

import android.content.Context;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * UserService de Shizuku: corre en un proceso con identidad shell
 * (uid 2000, o root si Shizuku se arrancó con root) y ejecuta los comandos
 * que listan, copian y modifican Android/data y Android/obb.
 */
public class PrivService extends IPrivService.Stub {
    // Cada carácter ocupa 2 bytes en Binder: 200.000 son 400 KB.
    private static final int CHUNK = 200_000;
    private static final int MAX_OUTPUT = 32_000_000;

    // Con sesión propia el pid es también el grupo: se mata con sus hijos.
    // La primera línea que imprime es ese pid.
    private static final String WRAPPER =
            "if command -v setsid >/dev/null 2>&1; then exec setsid sh -c \"$1\"; "
                    + "else exec sh -c \"$1\"; fi";

    private volatile int group = 0;
    private volatile String output = "";

    public PrivService() {
    }

    public PrivService(Context context) {
    }

    @Override
    public void destroy() {
        System.exit(0);
    }

    @Override
    public String readOutput(int offset) {
        String text = output;
        if (offset < 0 || offset >= text.length()) return "";
        return text.substring(offset, Math.min(text.length(), offset + CHUNK));
    }

    @Override
    public void cancel() {
        int pgid = group;
        if (pgid <= 1) return;
        try {
            Os.kill(-pgid, OsConstants.SIGKILL);
        } catch (Exception ignored) {
        }
    }

    /** Devuelve "código\nlongitud"; código -999 si vence el timeout. */
    @Override
    public String exec(String command, long timeoutMs) {
        Process process = null;
        output = "";
        try {
            process = new ProcessBuilder("sh", "-c", WRAPPER, "sh", "echo $$; " + command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder out = new StringBuilder();
            Process p = process;
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        p.getInputStream(), StandardCharsets.UTF_8))) {
                    String pid = r.readLine();
                    if (pid != null) group = Integer.parseInt(pid.trim());
                    char[] buf = new char[8192];
                    int read;
                    while ((read = r.read(buf)) > 0) {
                        synchronized (out) {
                            if (out.length() < MAX_OUTPUT) out.append(buf, 0, read);
                        }
                    }
                } catch (Exception ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            boolean done = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                cancel();
                process.destroyForcibly();
                return "-999\n0";
            }
            reader.join(5000);
            synchronized (out) {
                output = out.toString();
            }
            return process.exitValue() + "\n" + output.length();
        } catch (Exception e) {
            if (process != null) process.destroyForcibly();
            output = String.valueOf(e.getMessage());
            return "-1\n" + output.length();
        } finally {
            group = 0;
        }
    }
}
