package com.davz1337.logitfiles;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Operaciones de archivos sin pérdida de datos y sin dependencias de Android
 * (se prueban en el PC con FileOpsTest). Reglas:
 * - Un archivo nuevo se escribe en un temporal y se renombra al final: si
 *   falla o se cancela, el que había queda intacto y no quedan a medias.
 * - Sobrescribir una carpeta la fusiona; nunca borra lo que solo está allí.
 * - Al mover, cada origen se borra solo después de copiarse entero.
 * - Borrar nunca sigue enlaces simbólicos.
 */
final class FileOps {
    static final int SKIP = 0;
    static final int RENAME = 1;
    static final int OVERWRITE = 2;

    enum Outcome { DONE, SKIPPED, FAILED }

    private static final AtomicLong NEXT_TMP = new AtomicLong();

    private FileOps() {}

    /** Ante la duda (ruta no representable) se trata como enlace: no se entra. */
    static boolean isLink(File f) {
        try {
            return Files.isSymbolicLink(f.toPath());
        } catch (RuntimeException e) {
            return true;
        }
    }

    static boolean deleteRecursive(File f, AtomicBoolean cancel) {
        if (cancel.get()) return false;
        boolean link = isLink(f);
        boolean ok = true;
        if (!link && f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursive(child, cancel)) ok = false;
                }
            }
        }
        if ((link || f.exists()) && !f.delete()) ok = false;
        return ok;
    }

    static Outcome paste(File src, File destDir, int policy, boolean cut,
                         AtomicBoolean cancel) {
        try {
            File dest = new File(destDir, src.getName());
            String from = src.getCanonicalPath();
            String to = dest.getCanonicalPath();
            if (from.equals(to)) return Outcome.SKIPPED;
            // Una carpeta no cabe dentro de sí misma.
            if (src.isDirectory() && to.startsWith(from + File.separator)) {
                return Outcome.FAILED;
            }
            if (dest.exists()) {
                if (policy == SKIP) return Outcome.SKIPPED;
                if (policy == RENAME) dest = uniqueFile(dest);
            }
            transfer(src, dest, cut, cancel);
            return Outcome.DONE;
        } catch (IOException | RuntimeException e) {
            return Outcome.FAILED;
        }
    }

    private static void transfer(File src, File dest, boolean cut, AtomicBoolean cancel)
            throws IOException {
        if (cancel.get()) throw new IOException("Cancelado");
        boolean exists = dest.exists();
        if (exists && Files.isSameFile(src.toPath(), dest.toPath())) {
            throw new IOException("Origen y destino son el mismo");
        }
        if (cut && !exists && src.renameTo(dest)) return;
        if (isLink(src)) throw new IOException("Los enlaces no se copian");
        if (src.isDirectory()) {
            if (exists ? !dest.isDirectory() : !dest.mkdirs()) {
                throw new IOException("No se pudo crear la carpeta");
            }
            File[] children = src.listFiles();
            if (children == null) throw new IOException("No se pudo leer la carpeta");
            long modified = src.lastModified();
            IOException first = null;
            for (File child : children) {
                try {
                    transfer(child, new File(dest, child.getName()), cut, cancel);
                } catch (IOException e) {
                    if (first == null) first = e;
                    if (cancel.get()) break;
                }
            }
            if (first != null) throw first;
            if (!exists && modified > 0) dest.setLastModified(modified);
            // delete() solo borra carpetas vacías: aquí no se pierde nada.
            // Si al fusionar algo acabó dentro de src, no está vacía: es correcto.
            if (cut && !src.delete()) {
                String[] left = src.list();
                if (left == null || left.length == 0) {
                    throw new IOException("No se pudo quitar el origen");
                }
            }
        } else {
            if (dest.isDirectory()) throw new IOException("El destino es una carpeta");
            try (InputStream in = new FileInputStream(src)) {
                write(in, dest, src.lastModified(), cancel);
            }
            if (cut && !src.delete()) throw new IOException("No se pudo quitar el origen");
        }
    }

    /** Escribe el flujo en `dest` pasando por un temporal de la misma carpeta. */
    static void write(InputStream in, File dest, long modified, AtomicBoolean cancel)
            throws IOException {
        File tmp = tempIn(dest.getParentFile());
        try {
            copyTo(in, tmp, cancel);
            if (modified > 0) tmp.setLastModified(modified);
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            tmp.delete(); // si se renombró, ya no existe
        }
    }

    /**
     * Guarda un adjunto sin sobrescribir. Solo reutiliza uno que ya estuviera
     * si el contenido es idéntico; si no, «nombre (1).ext», etc.
     */
    static File saveIncoming(InputStream in, File dir, String name) throws IOException {
        if (in == null) throw new IOException("Sin flujo de entrada");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Sin carpeta de destino");
        File tmp = tempIn(dir);
        try {
            copyTo(in, tmp, new AtomicBoolean(false));
            String stem = stripExtension(name);
            String ext = name.substring(stem.length());
            for (int i = 0; i < 10000; i++) {
                File dest = new File(dir, i == 0 ? name : stem + " (" + i + ")" + ext);
                if (!dest.exists()) {
                    if (tmp.renameTo(dest)) return dest;
                    throw new IOException("No se pudo guardar el archivo");
                }
                if (dest.isFile() && sameContent(dest, tmp)) return dest;
            }
            throw new IOException("Demasiados archivos con ese nombre");
        } finally {
            tmp.delete();
        }
    }

    /** Renombra también cuando solo cambian mayúsculas (foto -> Foto). */
    static boolean rename(File file, File dest) {
        if (file.getPath().equals(dest.getPath())) return true;
        if (!dest.exists()) return file.renameTo(dest);
        if (!onlyCaseChanges(file, dest)) return false;
        // El almacenamiento no distingue mayúsculas: se pasa por otro nombre.
        File tmp = tempIn(file.getParentFile());
        if (!file.renameTo(tmp)) return false;
        if (!dest.exists() && tmp.renameTo(dest)) return true;
        tmp.renameTo(file);
        return false;
    }

    /** `dest` «existe» solo porque es el propio `file` con otras mayúsculas. */
    static boolean onlyCaseChanges(File file, File dest) {
        if (!file.getName().equalsIgnoreCase(dest.getName())) return false;
        String[] names = file.getParentFile() == null ? null : file.getParentFile().list();
        return names != null && !Arrays.asList(names).contains(dest.getName());
    }

    /** Borra de `dir` lo que lleve más de `maxAgeMs` sin tocarse. */
    static void deleteOld(File dir, long maxAgeMs) {
        File[] children = dir.listFiles();
        if (children == null) return;
        long limit = System.currentTimeMillis() - maxAgeMs;
        for (File child : children) {
            if (child.lastModified() < limit) {
                deleteRecursive(child, new AtomicBoolean(false));
            }
        }
    }

    static File uniqueFile(File file) {
        if (!file.exists()) return file;
        String name = file.getName();
        String stem = file.isDirectory() ? name : stripExtension(name);
        String ext = name.substring(stem.length());
        for (int i = 2; i < 10000; i++) {
            File cand = new File(file.getParentFile(), stem + " (" + i + ")" + ext);
            if (!cand.exists()) return cand;
        }
        return new File(file.getParentFile(), stem + " " + System.currentTimeMillis() + ext);
    }

    static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static File tempIn(File dir) {
        return new File(dir, ".logitfiles-tmp-" + System.nanoTime()
                + "-" + NEXT_TMP.incrementAndGet());
    }

    private static void copyTo(InputStream in, File dest, AtomicBoolean cancel)
            throws IOException {
        byte[] buf = new byte[256 * 1024];
        try (OutputStream out = new FileOutputStream(dest)) {
            int read;
            while ((read = in.read(buf)) != -1) {
                if (cancel.get()) throw new IOException("Cancelado");
                out.write(buf, 0, read);
            }
        }
    }

    private static boolean sameContent(File a, File b) throws IOException {
        if (a.length() != b.length()) return false;
        try (InputStream x = new BufferedInputStream(new FileInputStream(a), 64 * 1024);
             InputStream y = new BufferedInputStream(new FileInputStream(b), 64 * 1024)) {
            int c;
            while ((c = x.read()) != -1) {
                if (c != y.read()) return false;
            }
            return y.read() == -1;
        }
    }
}
