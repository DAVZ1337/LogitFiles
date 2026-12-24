package com.davz1337.logitfiles;

/** Puente con el núcleo Rust (liblogitfiles_core.so). */
public final class NativeCore {
    static {
        System.loadLibrary("logitfiles_core");
    }

    private NativeCore() {}

    /** Devuelve "OK|archivos|bytes|saltados" o "ERROR|mensaje". */
    public static native String nativeCompress(String[] paths, String output, int level,
                                               ProgressCallback callback);

    /** mode: 0 saltar existentes, 1 sobrescribir, 2 renombrar. */
    public static native String nativeExtract(String zipPath, String dest, int mode,
                                              ProgressCallback callback);

    /**
     * Lista el contenido sin descomprimir (solo directorio central).
     * Devuelve "OK" + una línea por entrada:
     * nombre(escapado %09/%0A/%0D/%25) TAB tamaño TAB comprimido TAB carpeta(0/1),
     * o "ERROR|mensaje".
     */
    public static native String nativeListZip(String zipPath);

    /** Extrae solo un archivo o carpeta interna (prefix) del ZIP. */
    public static native String nativeExtractEntry(String zipPath, String dest, String prefix,
                                                   int mode, ProgressCallback callback);

    public static native void nativeCancel();
}
