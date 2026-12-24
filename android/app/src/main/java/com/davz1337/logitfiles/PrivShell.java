package com.davz1337.logitfiles;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

/**
 * Shell privilegiada de solo lectura para el explorador: sesión `su`
 * (root) o UserService de Shizuku (identidad shell, sin root).
 * La UI solo usa exec/isAlive/close y no distingue la vía.
 */
public interface PrivShell {
    RootShell.Result exec(String command, long timeoutMs)
            throws IOException, TimeoutException;

    boolean isAlive();

    void close();
}
