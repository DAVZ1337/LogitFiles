package com.davz1337.logitfiles;

/** Progreso que llega desde Rust, en el hilo de trabajo (no el de la UI). */
public interface ProgressCallback {
    void onProgress(long done, long total, String name);
}
