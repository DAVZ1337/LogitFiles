package com.davz1337.logitfiles;

import android.content.ServiceConnection;
import android.os.RemoteException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.shizuku.Shizuku;

/**
 * Shell con identidad shell (uid 2000) vía UserService de Shizuku:
 * permite ver Android/data y Android/obb sin root, con identidad shell.
 * Cada comando corre en el proceso del UserService (sh -c).
 */
public final class ShizukuShell implements PrivShell {
    private final IPrivService service;
    private final Shizuku.UserServiceArgs args;
    private final ServiceConnection connection;
    private volatile boolean closed = false;
    private volatile boolean busy = false;
    private volatile int sequence = 0; // qué comando está en curso

    public ShizukuShell(IPrivService service, Shizuku.UserServiceArgs args,
                        ServiceConnection connection) {
        this.service = service;
        this.args = args;
        this.connection = connection;
    }

    @Override
    public synchronized RootShell.Result exec(String command, long timeoutMs)
            throws IOException, TimeoutException {
        if (!isAlive()) throw new IOException("Servicio Shizuku cerrado");
        String raw;
        StringBuilder output = new StringBuilder();
        sequence++;
        busy = true;
        try {
            raw = service.exec(command, timeoutMs);
            int nl = raw == null ? -1 : raw.indexOf('\n');
            int total = nl < 0 ? 0 : Integer.parseInt(raw.substring(nl + 1).trim());
            while (output.length() < total) {
                String chunk = service.readOutput(output.length());
                if (chunk == null || chunk.isEmpty()) {
                    throw new IOException("Respuesta incompleta de Shizuku");
                }
                output.append(chunk);
            }
        } catch (NumberFormatException e) {
            throw new IOException("Respuesta no válida de Shizuku", e);
        } catch (RemoteException e) {
            closed = true;
            throw new IOException("Se perdió el servicio Shizuku", e);
        } finally {
            busy = false;
        }
        if (raw == null) throw new IOException("Respuesta vacía de Shizuku");
        int nl = raw.indexOf('\n');
        String first = nl >= 0 ? raw.substring(0, nl) : raw;
        int code;
        try {
            code = Integer.parseInt(first.trim());
        } catch (NumberFormatException e) {
            code = -1;
        }
        if (code == -999) {
            throw new TimeoutException("El comando tardó demasiado");
        }
        List<String> lines = new ArrayList<>();
        if (output.length() > 0) {
            String body = output.toString();
            if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
            if (!body.isEmpty()) lines.addAll(Arrays.asList(body.split("\n", -1)));
        }
        return new RootShell.Result(code, lines);
    }

    @Override
    public RootShell.Result execLong(String command, AtomicBoolean cancel)
            throws IOException, TimeoutException {
        if (cancel.get()) throw new IOException("Cancelado");
        return exec(command, LONG_TIMEOUT_MS);
    }

    @Override
    public void cancel() {
        // Se repite por si el comando aún estaba arrancando, pero sin tocar
        // el siguiente (la limpieza tras cancelar).
        final int target = sequence;
        new Thread(() -> {
            try {
                while (busy && sequence == target && isAlive()) {
                    service.cancel();
                    Thread.sleep(300);
                }
            } catch (RemoteException | InterruptedException ignored) {
            }
        }).start();
    }

    @Override
    public boolean isAlive() {
        return !closed && service.asBinder().isBinderAlive();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            Shizuku.unbindUserService(args, connection, true);
        } catch (Throwable ignored) {
        }
    }
}
