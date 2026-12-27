package com.davz1337.logitfiles;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shell privilegiada para el explorador: sesión `su` (root) o UserService
 * de Shizuku (identidad shell, sin root). La UI no distingue la vía.
 */
public interface PrivShell {
    /** Copias grandes: el límite real es el botón Cancelar. */
    long LONG_TIMEOUT_MS = 12 * 60 * 60 * 1000L;

    RootShell.Result exec(String command, long timeoutMs)
            throws IOException, TimeoutException;

    /** Comando largo: al activar `cancel` y llamar a cancel() se mata. */
    RootShell.Result execLong(String command, AtomicBoolean cancel)
            throws IOException, TimeoutException;

    /** Corta el execLong en curso sin cerrar la sesión. No bloquea. */
    void cancel();

    boolean isAlive();

    /** No bloquea aunque haya un comando en curso. */
    void close();
}
