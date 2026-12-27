package com.davz1337.logitfiles;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sesión persistente de superusuario (`su`) para el modo root de solo
 * lectura. Un solo proceso reutilizado: cada comando se cierra con un
 * marcador único que trae su código de salida, y hay timeout por comando
 * (si vence, la sesión se mata para no dejarla colgada).
 *
 * Solo se usa cuando el usuario entra a propósito en «Carpeta raíz (root)»;
 * nunca al arrancar la app. Sin `su` o con el permiso denegado, start/exec
 * lanzan IOException y la UI vuelve al explorador normal.
 */
public final class RootShell implements PrivShell {
    private static final Object EOF = new Object();

    private final String shellCommand;
    private volatile Process process;
    private BufferedWriter stdin;
    private final BlockingQueue<Object> stdoutLines = new LinkedBlockingQueue<>();
    private int counter = 0;
    private volatile boolean closed = false;
    // Grupo de procesos del execLong en curso (0 = ninguno).
    private static final String PID_TAG = "__LOGITFILES_PID_";
    private volatile int group = 0;
    private volatile AtomicBoolean longCancel = null;

    public RootShell() {
        this("su");
    }

    /** Visible para pruebas en host con "sh". */
    RootShell(String shellCommand) {
        this.shellCommand = shellCommand;
    }

    public static final class Result {
        public final int code;
        public final List<String> lines;

        Result(int code, List<String> lines) {
            this.code = code;
            this.lines = lines;
        }
    }

    /** Un elemento de un listado root, ya parseado. */
    public static final class Item {
        public String name;
        public String path;
        /** 'd' carpeta, 'f' archivo, 'l' enlace a archivo, 'L' enlace a carpeta, 'o' especial. */
        public char kind;
        public long size;
        public long modified; // segundos epoch
        public String perms;  // octal, p. ej. "755"
        public String owner;
    }

    public synchronized void start() throws IOException {
        if (process != null && process.isAlive()) return;
        if (closed) throw new IOException("Sesión cancelada");
        process = new ProcessBuilder(shellCommand)
                .redirectErrorStream(false)
                .start();
        stdin = new BufferedWriter(new OutputStreamWriter(
                process.getOutputStream(), StandardCharsets.UTF_8));
        BufferedReader stdout = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8));
        Thread reader = new Thread(() -> {
            try {
                String line;
                while ((line = stdout.readLine()) != null) {
                    stdoutLines.offer(line);
                }
            } catch (IOException ignored) {
            } finally {
                stdoutLines.offer(EOF);
            }
        });
        reader.setDaemon(true);
        reader.start();
        // Drena stderr para que el proceso no se bloquee si escribe mucho.
        BufferedReader stderr = new BufferedReader(new InputStreamReader(
                process.getErrorStream(), StandardCharsets.UTF_8));
        Thread drain = new Thread(() -> {
            try {
                char[] buf = new char[1024];
                while (stderr.read(buf) > 0) {
                    // se descarta: los errores se detectan por código de salida
                }
            } catch (IOException ignored) {
            }
        });
        drain.setDaemon(true);
        drain.start();
    }

    public boolean isAlive() {
        Process p = process;
        return p != null && p.isAlive() && !closed;
    }

    /**
     * Ejecuta un comando y espera su marcador de fin. Lanza IOException si
     * la sesión murió y TimeoutException si vence el plazo (la sesión queda
     * cerrada en ese caso, porque ya no se sabe en qué estado está).
     */
    public synchronized Result exec(String command, long timeoutMs)
            throws IOException, TimeoutException {
        if (!isAlive()) throw new IOException("Sesión root cerrada");
        String marker = "__LOGITFILES_END_" + (++counter) + "__";
        try {
            stdin.write(command);
            stdin.write("\necho ");
            stdin.write(marker);
            stdin.write(":$?\n");
            stdin.flush();
        } catch (IOException e) {
            close();
            throw new IOException("No se pudo hablar con su", e);
        }
        List<String> lines = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) {
                close();
                throw new TimeoutException("El comando root tardó demasiado");
            }
            Object item;
            try {
                item = stdoutLines.poll(remainingMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                close();
                throw new IOException("Interrumpido", e);
            }
            if (item == null) {
                close();
                throw new TimeoutException("El comando root tardó demasiado");
            }
            if (item == EOF) {
                close();
                throw new IOException("La sesión root se cerró");
            }
            String line = (String) item;
            if (line.startsWith(marker + ":")) {
                int code;
                try {
                    code = Integer.parseInt(line.substring(marker.length() + 1).trim());
                } catch (NumberFormatException e) {
                    code = -1;
                }
                return new Result(code, lines);
            }
            if (longCancel != null && line.startsWith(PID_TAG)) {
                try {
                    group = Integer.parseInt(line.substring(PID_TAG.length()).trim());
                } catch (NumberFormatException ignored) {
                }
                if (longCancel.get()) cancel(); // se canceló mientras arrancaba
                continue;
            }
            lines.add(line);
        }
    }

    /** En su propio grupo de procesos, para poder matarlo sin cerrar `su`. */
    public synchronized Result execLong(String command, AtomicBoolean cancel)
            throws IOException, TimeoutException {
        if (cancel.get()) throw new IOException("Cancelado");
        longCancel = cancel;
        try {
            String script = quote("echo " + PID_TAG + "$$; " + command);
            return exec("if command -v setsid >/dev/null 2>&1; then setsid sh -c " + script
                    + " </dev/null; else sh -c " + script + " </dev/null; fi", LONG_TIMEOUT_MS);
        } finally {
            longCancel = null;
            group = 0;
        }
    }

    public void cancel() {
        int pgid = group;
        if (pgid <= 1) return;
        new Thread(() -> {
            Process killer = null;
            try {
                killer = new ProcessBuilder(shellCommand).redirectErrorStream(true).start();
                try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                        killer.getOutputStream(), StandardCharsets.UTF_8))) {
                    w.write("kill -9 -- -" + pgid + "\nexit\n");
                }
                killer.waitFor(10, TimeUnit.SECONDS);
            } catch (IOException | InterruptedException ignored) {
            } finally {
                if (killer != null) killer.destroy();
            }
        }).start();
    }

    /** Sin synchronized: se llama desde la UI con un exec quizá en curso. */
    public void close() {
        closed = true;
        Process p = process;
        process = null;
        if (p != null) p.destroy();
        stdoutLines.offer(EOF); // libera ya al exec que estuviera esperando
    }

    /** Comillas simples robustas para shell: ' -> '\'' */
    public static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * Comando de listado en un solo lote: por cada hijo imprime
     * tipo TAB tamaño TAB mtime TAB permisos TAB dueño TAB ruta.
     * Si la carpeta no existe o no se puede leer, imprime un marcador.
     * Nombres con salto de línea o tabulador pueden parsearse mal (límite
     * conocido y documentado).
     */
    public static String buildListCommand(String dir, boolean showHidden) {
        String base = dir.equals("/") ? "" : dir;
        String patterns = quote(base) + "/*";
        if (showHidden) {
            patterns += " " + quote(base) + "/.[!.]* " + quote(base) + "/..?*";
        }
        String q = quote(dir);
        return "if [ ! -d " + q + " ]; then echo __LF_NODIR__; "
                + "elif [ ! -r " + q + " ] || [ ! -x " + q + " ]; then echo __LF_NOPERM__; "
                + "else for p in " + patterns + "; do "
                + "[ -e \"$p\" ] || [ -L \"$p\" ] || continue; "
                + "if [ -L \"$p\" ]; then if [ -d \"$p\" ]; then k=L; else k=l; fi; "
                + "elif [ -d \"$p\" ]; then k=d; "
                + "elif [ -f \"$p\" ]; then k=f; else k=o; fi; "
                + "printf '%s\\t' \"$k\"; "
                // Tabuladores reales: stat no interpreta la secuencia \t.
                + "stat -c '%s\t%Y\t%a\t%U\t%n' -- \"$p\" 2>/dev/null "
                + "|| printf '0\\t0\\t0\\t?\\t%s\\n' \"$p\"; "
                + "done; fi; true";
    }

    /** Parsea las líneas del listado; ignora líneas que no encajan. */
    public static List<Item> parseListing(List<String> lines) {
        List<Item> out = new ArrayList<>();
        for (String line : lines) {
            if (line.isEmpty() || line.startsWith("__LF_")) continue;
            String[] f = line.split("\t", 6);
            if (f.length < 6 || f[0].length() != 1) continue;
            Item item = new Item();
            item.kind = f[0].charAt(0);
            item.size = parseLong(f[1]);
            item.modified = parseLong(f[2]);
            item.perms = f[3];
            item.owner = f[4];
            item.path = normalizePath(f[5]);
            int slash = item.path.lastIndexOf('/');
            item.name = slash >= 0 ? item.path.substring(slash + 1) : item.path;
            if (item.name.isEmpty()) continue;
            out.add(item);
        }
        return out;
    }

    /** Quita barras duplicadas (listar "/" produce "//etc"). */
    public static String normalizePath(String path) {
        String p = path.replaceAll("/+", "/");
        if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.isEmpty() ? "/" : p;
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
