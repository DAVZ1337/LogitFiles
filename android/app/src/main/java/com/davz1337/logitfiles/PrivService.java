package com.davz1337.logitfiles;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * UserService de Shizuku: corre en un proceso con identidad shell
 * (uid 2000, o root si Shizuku se arrancó con root) y ejecuta comandos
 * de solo lectura para listar/copiar fuera Android/data y Android/obb.
 * La UI nunca escribe dentro de esas carpetas.
 */
public class PrivService extends IPrivService.Stub {
    public PrivService() {
    }

    public PrivService(Context context) {
    }

    @Override
    public void destroy() {
        System.exit(0);
    }

    /** Devuelve "código\nsalida"; código -999 si vence el timeout. */
    @Override
    public String exec(String command, long timeoutMs) {
        Process process = null;
        try {
            process = new ProcessBuilder("sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder out = new StringBuilder();
            Process p = process;
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        p.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[8192];
                    int read;
                    while ((read = r.read(buf)) > 0) {
                        synchronized (out) {
                            // Tope para no pasar el límite de transacción Binder.
                            if (out.length() < 900000) {
                                out.append(buf, 0, Math.min(read,
                                        900000 - out.length()));
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            boolean done = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                process.destroyForcibly();
                return "-999\n";
            }
            reader.join(2000);
            synchronized (out) {
                return process.exitValue() + "\n" + out;
            }
        } catch (Exception e) {
            if (process != null) process.destroyForcibly();
            return "-1\n" + e.getMessage();
        }
    }
}
