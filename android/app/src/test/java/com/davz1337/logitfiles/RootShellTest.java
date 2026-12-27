package com.davz1337.logitfiles;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** Prueba de RootShell en Linux con bash en lugar de su (necesita setsid). */
public final class RootShellTest {
    public static void main(String[] args) throws Exception {
        RootShell shell = new RootShell("bash");
        shell.start();
        check(shell.exec("(exit 3)", 5000).code == 3);
        AtomicBoolean cancel = new AtomicBoolean(false);
        RootShell.Result r = shell.execLong("echo 'it'\\''s'; echo dos", cancel);
        check(r.code == 0 && r.lines.equals(Arrays.asList("it's", "dos")));

        // Cancelar mata el comando y a sus hijos, y la sesión sigue viva.
        later(700, () -> {
            cancel.set(true);
            shell.cancel();
        });
        long start = System.nanoTime();
        r = shell.execLong("sleep 20; echo no", cancel);
        check(r.code != 0 && r.lines.isEmpty() && seconds(start) < 10);
        check(shell.exec("echo ok", 5000).lines.equals(Arrays.asList("ok")));

        // Cerrar libera enseguida al comando que estuviera esperando.
        later(500, shell::close);
        start = System.nanoTime();
        boolean closed = false;
        try {
            shell.exec("sleep 20", 30000);
        } catch (IOException e) {
            closed = true;
        }
        check(closed && seconds(start) < 10);
        System.out.println("RootShellTest: todo correcto");
        System.exit(0);
    }

    private static void later(long ms, Runnable action) {
        new Thread(() -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
            }
            action.run();
        }).start();
    }

    private static long seconds(long start) {
        return (System.nanoTime() - start) / 1_000_000_000L;
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Fallo en " + new Throwable().getStackTrace()[1]);
    }
}
