package com.davz1337.logitfiles;

import android.content.ServiceConnection;
import android.os.RemoteException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeoutException;

import rikka.shizuku.Shizuku;

/**
 * Shell con identidad shell (uid 2000) vía UserService de Shizuku:
 * permite ver Android/data y Android/obb sin root, con identidad shell.
 * Cada comando corre en el proceso del UserService (sh -c).
 */
public final class ShizukuShell implements PrivShell {
    private IPrivService service;
    private final Shizuku.UserServiceArgs args;
    private final ServiceConnection connection;
    private volatile boolean closed = false;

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
        try {
            raw = service.exec(command, timeoutMs);
        } catch (RemoteException e) {
            closed = true;
            throw new IOException("Se perdió el servicio Shizuku", e);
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
        if (nl >= 0 && nl + 1 < raw.length()) {
            String body = raw.substring(nl + 1);
            if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
            if (!body.isEmpty()) lines.addAll(Arrays.asList(body.split("\n", -1)));
        }
        return new RootShell.Result(code, lines);
    }

    @Override
    public boolean isAlive() {
        return !closed && service != null && service.asBinder().isBinderAlive();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        service = null;
        try {
            Shizuku.unbindUserService(args, connection, true);
        } catch (Throwable ignored) {
        }
    }
}
