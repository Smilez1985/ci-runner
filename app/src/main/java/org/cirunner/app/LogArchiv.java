package org.cirunner.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/**
 * Packs the log files of a finished job into one .tgz.
 *
 * Why (23.12.2026): ci_ergebnis returned only the last five lines of log.txt
 * ("protokoll_ende"). A proof run produces several logs with thousands of
 * lines — the job log (log.txt) and the proof's own output file(s) named
 * ...ausgabe... in the job's work directory. The caller needs them whole to
 * see which test or which probe was red and why.
 *
 * Contents: log.txt and every top-level file in work/ whose name contains
 * "ausgabe" or ends with ".log". Not the checkout, not the bundle, not the
 * proof JSON. One deterministic tar (ustar) inside gzip; the same name
 * "log.tgz" is reused if it already exists.
 */
public final class LogArchiv {

    private LogArchiv() {}

    public static File pack(File jobdir, String kennung) throws IOException {
        File ziel = new File(jobdir, "log.tgz");
        if (ziel.isFile() && ziel.length() > 0) return ziel;
        List<File> dateien = new ArrayList<>();
        File log = new File(jobdir, "log.txt");
        if (log.isFile()) dateien.add(log);
        File work = new File(jobdir, "work");
        if (work.isDirectory()) {
            File[] ws = work.listFiles();
            if (ws != null) {
                Arrays.sort(ws, new Comparator<File>() {
                    public int compare(File a, File b) {
                        return a.getName().compareTo(b.getName());
                    }
                });
                for (File f : ws) {
                    if (!f.isFile()) continue;
                    String n = f.getName();
                    if (n.contains("ausgabe") || n.endsWith(".log")) dateien.add(f);
                }
            }
        }
        File tmp = new File(jobdir, "log.tgz.teil");
        long mtime = System.currentTimeMillis() / 1000L;
        try (GZIPOutputStream gz = new GZIPOutputStream(new FileOutputStream(tmp))) {
            byte[] nullen = new byte[512];
            for (File f : dateien) {
                String name = f.getAbsolutePath().substring(
                        jobdir.getAbsolutePath().length() + 1)
                        .replace(File.separatorChar, '/');
                long groesse = f.length();
                kopf(gz, name, groesse, mtime);
                try (InputStream in = new FileInputStream(f)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) gz.write(buf, 0, n);
                }
                int rest = (int) ((512 - (groesse % 512)) % 512);
                if (rest > 0) gz.write(nullen, 0, rest);
            }
            gz.write(nullen, 0, 512);
            gz.write(nullen, 0, 512);
        }
        if (!tmp.renameTo(ziel)) {
            tmp.delete();
            throw new IOException("log.tgz nicht schreibbar: " + ziel);
        }
        return ziel;
    }

    private static void kopf(GZIPOutputStream gz, String name, long groesse,
                             long mtime) throws IOException {
        byte[] h = new byte[512];
        feld(h, 0, 100, name);
        feld(h, 100, 8, oktal(0644, 7));
        feld(h, 108, 8, oktal(0, 7));
        feld(h, 116, 8, oktal(0, 7));
        feld(h, 124, 12, oktal(groesse, 11));
        feld(h, 136, 12, oktal(mtime, 11));
        h[156] = '0';                                  // regular file
        feld(h, 257, 6, "ustar");                      // magic "ustar\0"
        feld(h, 263, 2, "00");
        feld(h, 329, 8, oktal(0, 7));
        feld(h, 337, 8, oktal(0, 7));
        for (int i = 148; i < 156; i++) h[i] = ' ';
        int summe = 0;
        for (byte b : h) summe += (b & 0xff);
        feld(h, 148, 8, String.format("%06o\0 ", summe));
        gz.write(h);
    }

    private static String oktal(long wert, int stellen) {
        return String.format("%0" + stellen + "o", wert);
    }

    private static void feld(byte[] h, int ab, int laenge, String s) {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int n = Math.min(b.length, laenge);
        System.arraycopy(b, 0, h, ab, n);
    }
}
