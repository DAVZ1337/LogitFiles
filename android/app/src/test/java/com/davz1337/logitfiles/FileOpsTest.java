package com.davz1337.logitfiles;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pruebas de FileOps en el PC, sin Android ni JUnit:
 * javac -d /tmp/t FileOps.java FileOpsTest.java
 * java -cp /tmp/t com.davz1337.logitfiles.FileOpsTest
 */
public final class FileOpsTest {
    private static final AtomicBoolean NO = new AtomicBoolean(false);
    private static File base;

    public static void main(String[] args) throws Exception {
        base = Files.createTempDirectory("fileops").toFile();
        try {
            moverCarpetaAnidada();
            fusionarCarpetas();
            origenDesaparecido();
            copiaFallidaConservaDestino();
            archivoSobreCarpeta();
            carpetaDentroDeSiMisma();
            renombrarMayusculas();
            adjuntoMismoTamano();
            borrarNoSigueEnlaces();
            conservaFecha();
        } finally {
            FileOps.deleteRecursive(base, NO);
        }
        System.out.println("FileOpsTest: todo correcto");
    }

    private static void moverCarpetaAnidada() throws Exception {
        File d = dir("anidada");
        put(d, "foto/foto/a.jpg", "a");
        put(d, "foto/otra.jpg", "b");
        check(FileOps.paste(new File(d, "foto/foto"), d, FileOps.OVERWRITE, true, NO)
                == FileOps.Outcome.DONE);
        check(get(d, "foto/a.jpg").equals("a") && get(d, "foto/otra.jpg").equals("b"));
        check(!new File(d, "foto/foto").exists());

        put(d, "x/x/x/dentro.txt", "c"); // tres niveles con el mismo nombre
        FileOps.paste(new File(d, "x/x"), d, FileOps.OVERWRITE, true, NO);
        check(new File(d, "x/x/dentro.txt").exists() || new File(d, "x/x/x/dentro.txt").exists());
    }

    private static void fusionarCarpetas() throws Exception {
        File d = dir("fusion");
        put(d, "src/DCIM/igual.jpg", "nuevo");
        put(d, "dst/DCIM/igual.jpg", "viejo");
        put(d, "dst/DCIM/solo.jpg", "solo");
        check(FileOps.paste(new File(d, "src/DCIM"), new File(d, "dst"),
                FileOps.OVERWRITE, false, NO) == FileOps.Outcome.DONE);
        check(get(d, "dst/DCIM/igual.jpg").equals("nuevo"));
        check(get(d, "dst/DCIM/solo.jpg").equals("solo"));
        check(new File(d, "src/DCIM/igual.jpg").exists());
    }

    private static void origenDesaparecido() throws Exception {
        File d = dir("desaparecido");
        put(d, "dst/doc.txt", "original");
        check(FileOps.paste(new File(d, "src/doc.txt"), new File(d, "dst"),
                FileOps.OVERWRITE, false, NO) == FileOps.Outcome.FAILED);
        check(get(d, "dst/doc.txt").equals("original"));
    }

    private static void copiaFallidaConservaDestino() throws Exception {
        File d = dir("fallida");
        put(d, "doc.txt", "original");
        InputStream bad = new InputStream() {
            private int n;
            @Override public int read() throws IOException {
                if (n++ > 10) throw new IOException("corte");
                return 'x';
            }
        };
        boolean failed = false;
        try {
            FileOps.write(bad, new File(d, "doc.txt"), 0, NO);
            FileOps.write(bad, new File(d, "doc.txt"), 0, NO);
        } catch (IOException e) {
            failed = true;
        }
        check(failed);
        check(d.list().length == 1); // sin temporales
        put(d, "src/doc.txt", "nuevo");
        put(d, "dst/doc.txt", "original");
        check(FileOps.paste(new File(d, "src/doc.txt"), new File(d, "dst"),
                FileOps.OVERWRITE, true, new AtomicBoolean(true)) == FileOps.Outcome.FAILED);
        check(get(d, "dst/doc.txt").equals("original") && get(d, "src/doc.txt").equals("nuevo"));
    }

    private static void archivoSobreCarpeta() throws Exception {
        File d = dir("tipos");
        put(d, "src/cosa", "archivo");
        put(d, "dst/cosa/dentro.txt", "dentro");
        check(FileOps.paste(new File(d, "src/cosa"), new File(d, "dst"),
                FileOps.OVERWRITE, true, NO) == FileOps.Outcome.FAILED);
        check(get(d, "dst/cosa/dentro.txt").equals("dentro") && get(d, "src/cosa").equals("archivo"));
    }

    private static void carpetaDentroDeSiMisma() throws Exception {
        File d = dir("simisma");
        put(d, "a/b/c.txt", "c");
        check(FileOps.paste(new File(d, "a"), new File(d, "a/b"), FileOps.OVERWRITE, false, NO)
                == FileOps.Outcome.FAILED);
        check(FileOps.paste(new File(d, "a"), d, FileOps.OVERWRITE, true, NO)
                == FileOps.Outcome.SKIPPED);
        check(get(d, "a/b/c.txt").equals("c"));
    }

    private static void renombrarMayusculas() throws Exception {
        File d = dir("mayus");
        put(d, "foto.jpg", "f");
        check(FileOps.rename(new File(d, "foto.jpg"), new File(d, "Foto.jpg")));
        check(d.list().length == 1 && d.list()[0].equals("Foto.jpg"));
        put(d, "otro.jpg", "o");
        check(!FileOps.rename(new File(d, "Foto.jpg"), new File(d, "otro.jpg")));
        check(get(d, "otro.jpg").equals("o"));
    }

    private static void adjuntoMismoTamano() throws Exception {
        File d = dir("adjunto");
        File a = FileOps.saveIncoming(stream("uno"), d, "f.pdf");
        File b = FileOps.saveIncoming(stream("dos"), d, "f.pdf");
        File c = FileOps.saveIncoming(stream("uno"), d, "f.pdf");
        check(!a.equals(b) && a.equals(c));
        check(get(d, b.getName()).equals("dos") && d.list().length == 2);
    }

    private static void borrarNoSigueEnlaces() throws Exception {
        File d = dir("enlaces");
        put(d, "real/foto.jpg", "f");
        dir("enlaces/cache");
        try {
            Files.createSymbolicLink(new File(d, "cache/sdcard").toPath(),
                    new File(d, "real").toPath());
        } catch (IOException | UnsupportedOperationException e) {
            System.out.println("  (enlaces: sin permiso para crearlos, prueba omitida)");
            return;
        }
        check(FileOps.deleteRecursive(new File(d, "cache"), NO));
        check(!new File(d, "cache").exists() && get(d, "real/foto.jpg").equals("f"));
    }

    private static void conservaFecha() throws Exception {
        File d = dir("fecha");
        put(d, "src/a.txt", "a");
        new File(d, "src/a.txt").setLastModified(1_600_000_000_000L);
        dir("fecha/dst");
        FileOps.paste(new File(d, "src/a.txt"), new File(d, "dst"), FileOps.SKIP, false, NO);
        check(new File(d, "dst/a.txt").lastModified() == 1_600_000_000_000L);
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes());
    }

    private static File dir(String name) {
        File d = new File(base, name);
        d.mkdirs();
        return d;
    }

    private static void put(File d, String path, String text) throws IOException {
        File f = new File(d, path);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes());
    }

    private static String get(File d, String path) throws IOException {
        return new String(Files.readAllBytes(new File(d, path).toPath()));
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Fallo en " + new Throwable().getStackTrace()[1]);
    }
}
