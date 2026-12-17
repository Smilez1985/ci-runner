package org.cirunner.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * The foreground service that owns the runner's process tree.
 *
 * It is a send-only participant at the message gateway: it polls the order
 * chain (GET /gross?name=ci-auftrag&meta=1), downloads a new order file and
 * a new bundle through the gateway's file path, runs the job through the
 * configured executor script, and posts the result under its own name.
 *
 * Nothing here depends on a chat turn or a session.
 */
public class RunnerService extends Service {
    public static final String ACTION_START = "org.cirunner.app.START";
    public static final String ACTION_STOP = "org.cirunner.app.STOP";

    private static final String CHANNEL = "ci-runner";
    private static final int NOTIF_ID = 1;

    public static volatile boolean laeuft = false;
    public static volatile String status = "gestoppt";
    public static volatile String meldung = "";

    private volatile boolean stopAsked = false;
    private Thread pollThread;
    private Thread workerThread;

    private final Object wartelock = new Object();
    private final ArrayDeque<Auftrag> warteschlange = new ArrayDeque<>();
    private volatile String laufendeKennung = null;
    private volatile boolean abbrechen = false;
    private volatile Process laufenderProzess = null;
    private volatile long laufstart = 0;

    // ------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        kanalAnlegen();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopAsked = true;
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(notifId(), notifikation("ci-runner laeuft"));
        if (!laeuft) startLoops();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopAsked = true;
        Process p = laufenderProzess;
        if (p != null) p.destroyForcibly();
        synchronized (wartelock) { wartelock.notifyAll(); }
        laeuft = false;
        status = "gestoppt";
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ threads

    private void startLoops() {
        laeuft = true;
        stopAsked = false;
        pollThread = new Thread(new Runnable() {
            public void run() { pollSchleife(); }
        }, "ci-poll");
        workerThread = new Thread(new Runnable() {
            public void run() { arbeiterSchleife(); }
        }, "ci-jobs");
        pollThread.start();
        workerThread.start();
    }

    private void melden(String s) {
        status = s;
        meldung = s;
        android.util.Log.i("ci-runner", s);
        try {
            schreibe(new File(getFilesDir(), "status.txt"),
                    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
                            .format(new java.util.Date()) + " " + s + "\n");
        } catch (IOException e) {
            // status file is diagnostics only
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, notifikation(s));
    }

    private void ruhe(long ms) {
        long ende = System.currentTimeMillis() + ms;
        while (!stopAsked && System.currentTimeMillis() < ende) {
            try {
                Thread.sleep(Math.min(500, Math.max(1, ende - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void pollSchleife() {
        while (!stopAsked) {
            int sek = 15;
            try {
                RunnerConfig cfg = RunnerConfig.laden(getFilesDir());
                sek = cfg.pollSekunden;
                pollOnce(cfg);
            } catch (Exception e) {
                melden("Fehler: " + Gateway.kurz(e.getMessage()));
            }
            ruhe(sek * 1000L);
        }
    }

    /** One poll: read the newest order file of the chain, act if it is new. */
    private void pollOnce(RunnerConfig cfg) throws IOException {
        if (cfg.urls.isEmpty() || cfg.token.isEmpty()) {
            melden("Konfiguration fehlt (urls/token)");
            return;
        }
        Gateway gw = new Gateway(cfg.urls, cfg.token);
        JSONObject meta = gw.meta(cfg.kette);
        if (meta == null) {
            melden("bereit -- keine Auftragsdatei");
            return;
        }
        long nr = meta.optLong("nr", -1);
        String von = meta.optString("von", "");
        long letzte = letzteNr(cfg.kette);
        if (nr <= letzte) {
            melden("bereit -- zuletzt nr=" + letzte);
            return;
        }
        File tmp = new File(getFilesDir(), "auftrag-" + nr + ".tmp");
        gw.holen(nr, tmp, meta.optLong("groesse", -1), meta.optString("sha256", null));
        String zeile = new String(RunnerConfig.liesAlles(tmp), StandardCharsets.UTF_8).trim();
        tmp.delete();

        if (!cfg.erlaubt(von)) {
            antwortAbgelehnt(gw, cfg, von, "Absender " + von + " nicht auf der Positivliste");
            merkeNr(cfg.kette, nr);
            return;
        }
        Auftrag a;
        try {
            a = Auftrag.parsen(zeile);
        } catch (IllegalArgumentException e) {
            antwortAbgelehnt(gw, cfg, von, e.getMessage());
            merkeNr(cfg.kette, nr);
            return;
        }
        try {
            bearbeiten(gw, cfg, a, von, nr);
        } catch (Exception e) {
            antwortAbgelehnt(gw, cfg, von, "Auftrag nicht angenommen: " + Gateway.kurz(e.getMessage()));
        }
        merkeNr(cfg.kette, nr);
    }

    private void antwortAbgelehnt(Gateway gw, RunnerConfig cfg, String an, String grund) {
        try {
            gw.senden(cfg.instanz, an, "CI abgelehnt: " + grund,
                    "CI abgelehnt: " + grund + " kennung=none");
        } catch (IOException e) {
            melden("Antwort nicht sendbar: " + Gateway.kurz(e.getMessage()));
        }
    }

    private void bearbeiten(Gateway gw, RunnerConfig cfg, Auftrag a, String von, long nr) throws IOException {
        if ("ci_kapazitaet".equals(a.op)) {
            int laufend = laufendeKennung != null ? 1 : 0;
            String text = "ci_kapazitaet kerne=" + Runtime.getRuntime().availableProcessors()
                    + " ram_frei=" + ramFreiMb() + " laufend=" + laufend + " grenze=" + cfg.maxJobs;
            gw.senden(cfg.instanz, von, "ci_kapazitaet", text);
            return;
        }
        File jobs = new File(getFilesDir(), "jobs");
        if (!jobs.isDirectory() && !jobs.mkdirs()) throw new IOException("jobs-Verzeichnis nicht anlegbar");
        File jobdir = new File(jobs, a.kennung);

        if ("ci_starten".equals(a.op)) {
            if (jobdir.exists()) {
                antwortAbgelehnt(gw, cfg, von, "kennung " + a.kennung + " ist belegt");
                return;
            }
            if (!jobdir.mkdirs()) throw new IOException("Job-Verzeichnis nicht anlegbar");
            schreibe(new File(jobdir, "auftrag.txt"), a.op + " " + zeileVon(a) + "\n");
            Map<String, String> st = new HashMap<>();
            st.put("kennung", a.kennung);
            st.put("von", von);
            st.put("zustand", "genommen");
            st.put("schritt", "empfangen");
            st.put("start", String.valueOf(System.currentTimeMillis()));
            st.put("letzte_zeile", "");
            stateSchreiben(jobdir, st);
            synchronized (wartelock) {
                warteschlange.add(a);
                wartelock.notifyAll();
            }
            melden("Auftrag " + a.kennung + " genommen");
            return;
        }
        if ("ci_stand".equals(a.op)) {
            Map<String, String> st = stateLesen(jobdir);
            String zustand = st.containsKey("zustand") ? st.get("zustand") : "unbekannt";
            String schritt = st.containsKey("schritt") ? st.get("schritt") : "-";
            long start = parseLong(st.get("start"), 0);
            long ende = parseLong(st.get("ende"), 0);
            long dauer = start > 0 ? ((ende > 0 ? ende : System.currentTimeMillis()) - start) / 1000 : 0;
            String letzte = st.containsKey("letzte_zeile") ? st.get("letzte_zeile") : "";
            String text = "ci_stand kennung=" + a.kennung + " zustand=" + zustand + " schritt=" + schritt
                    + " sekunden=" + dauer + " letzte_zeile=" + Gateway.kurz(letzte);
            gw.senden(cfg.instanz, von, "CI " + a.kennung + ": stand", text);
            return;
        }
        if ("ci_abbrechen".equals(a.op)) {
            String zustand = stateLesen(jobdir).get("zustand");
            if (a.kennung.equals(laufendeKennung)) {
                abbrechen = true;
                Process p = laufenderProzess;
                if (p != null) p.destroyForcibly();
                zustand = "abgebrochen";
            } else if (zustand == null) {
                zustand = "unbekannt";
            }
            gw.senden(cfg.instanz, von, "CI " + a.kennung + ": abgebrochen",
                    "ci_abbrechen kennung=" + a.kennung + " zustand="
                            + ("abgebrochen".equals(zustand) ? "abgebrochen" : zustand));
            return;
        }
        throw new IllegalArgumentException("unbekannter Befehl " + a.op);
    }

    private static String zeileVon(Auftrag a) {
        StringBuilder sb = new StringBuilder("kennung=" + a.kennung + " sha=" + a.sha
                + " datei=" + a.datei + " nr=" + a.nr + " groesse=" + a.groesse
                + " sha256=" + a.sha256);
        if (a.voll) sb.append(" voll=ja");
        return sb.toString();
    }

    // ------------------------------------------------------------ worker

    private void arbeiterSchleife() {
        while (!stopAsked) {
            Auftrag a;
            synchronized (wartelock) {
                while (warteschlange.isEmpty() && !stopAsked) {
                    try {
                        wartelock.wait(1000);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                if (stopAsked) break;
                a = warteschlange.pollFirst();
            }
            if (a == null) continue;
            try {
                jobAusfuehren(a);
            } catch (Exception e) {
                jobScheitern(a, "unerwartet: " + Gateway.kurz(e.getMessage()));
            }
        }
    }

    private void jobAusfuehren(Auftrag a) throws IOException {
        RunnerConfig cfg = RunnerConfig.laden(getFilesDir());
        Gateway gw = new Gateway(cfg.urls, cfg.token);
        File jobdir = new File(new File(getFilesDir(), "jobs"), a.kennung);
        Map<String, String> st = stateLesen(jobdir);
        String von = st.get("von");
        laufendeKennung = a.kennung;
        abbrechen = false;
        laufstart = System.currentTimeMillis();
        st.put("zustand", "laeuft");
        st.put("schritt", "bundle_holen");
        stateSchreiben(jobdir, st);

        try {
            JSONObject m = gw.metaNr(a.nr);
            if (m == null) throw new IOException("Bundle nr=" + a.nr + " nicht gefunden");
            if (!a.datei.equals(m.optString("name", ""))) {
                throw new IOException("Bundle-Name weicht ab (soll " + a.datei + ", ist " + m.optString("name") + ")");
            }
            File bundle = new File(jobdir, "bundle.bin");
            gw.holen(a.nr, bundle, a.groesse, a.sha256);

            if (cfg.executor.isEmpty() || !new File(cfg.executor).isFile()) {
                jobScheitern(a, "kein Executor konfiguriert");
                return;
            }
            st = stateLesen(jobdir);
            st.put("schritt", "laeuft");
            stateSchreiben(jobdir, st);

            File log = new File(jobdir, "log.txt");
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", cfg.executor,
                    jobdir.getAbsolutePath(), a.kennung, a.sha, a.voll ? "1" : "0");
            pb.directory(jobdir);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.put("CI_ART", "ci-runner");
            env.put("CI_INSTANZ", cfg.instanz);
            env.put("CI_RECHNER", cfg.rechner);
            env.put("CI_OS_FASSUNG", Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
            env.put("CI_KERNEL", System.getProperty("os.version", ""));
            env.put("CI_ARCH", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
            env.put("CI_KERNE", String.valueOf(Runtime.getRuntime().availableProcessors()));
            env.put("CI_KENNUNG", a.kennung);
            env.put("CI_SHA", a.sha);
            env.put("CI_VOLL", a.voll ? "1" : "0");
            env.put("CI_BUNDLE", bundle.getAbsolutePath());

            Process p = pb.start();
            laufenderProzess = p;
            int rc;
            long frist = cfg.fristMinuten * 60000L;
            while (true) {
                if (abbrechen) {
                    p.destroyForcibly();
                }
                if (p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) break;
                if (System.currentTimeMillis() - laufstart > frist) {
                    p.destroyForcibly();
                    jobScheitern(a, "Zeitgrenze " + cfg.fristMinuten + " min ueberschritten");
                    return;
                }
                if (stopAsked) {
                    p.destroyForcibly();
                    jobScheitern(a, "Dienst gestoppt");
                    return;
                }
            }
            laufenderProzess = null;
            rc = p.exitValue();
            long dauer = (System.currentTimeMillis() - laufstart) / 1000;
            st = stateLesen(jobdir);
            st.put("ende", String.valueOf(System.currentTimeMillis()));
            st.put("rc", String.valueOf(rc));
            st.put("letzte_zeile", letzteZeile(log));

            String belegTeil = "";
            File beleg = new File(jobdir, "beleg.json");
            if (beleg.isFile() && beleg.length() > 0) {
                String kette = a.kennung + "-beleg.json";
                JSONObject up = gw.hochladen(beleg, kette, von);
                belegTeil = " beleg=" + kette + " nr=" + up.optLong("nr")
                        + " groesse=" + up.optLong("groesse") + " sha256=" + up.optString("sha256");
            }
            String text = "rc=" + rc + " dauer=" + dauer + " kennung=" + a.kennung + belegTeil;
            if (abbrechen) {
                st.put("zustand", "abgebrochen");
                gw.senden(cfg.instanz, von, "CI " + a.kennung + ": abgebrochen", text);
            } else {
                st.put("zustand", "fertig");
                gw.senden(cfg.instanz, von, "CI " + a.kennung + ": rc=" + rc, text);
            }
            stateSchreiben(jobdir, st);
            melden("fertig " + a.kennung + " rc=" + rc);
        } catch (IOException | InterruptedException e) {
            jobScheitern(a, Gateway.kurz(e.getMessage()));
        } finally {
            laufendeKennung = null;
            laufenderProzess = null;
        }
    }

    private void jobScheitern(Auftrag a, String grund) {
        try {
            RunnerConfig cfg = RunnerConfig.laden(getFilesDir());
            Gateway gw = new Gateway(cfg.urls, cfg.token);
            File jobdir = new File(new File(getFilesDir(), "jobs"), a.kennung);
            Map<String, String> st = stateLesen(jobdir);
            String von = st.get("von");
            st.put("zustand", "gescheitert");
            st.put("grund", grund);
            st.put("ende", String.valueOf(System.currentTimeMillis()));
            stateSchreiben(jobdir, st);
            gw.senden(cfg.instanz, von, "CI " + a.kennung + ": gescheitert: " + grund,
                    "kennung=" + a.kennung + " grund=" + grund);
            melden("gescheitert " + a.kennung + ": " + grund);
        } catch (Exception e) {
            melden("gescheitert " + a.kennung + " (Meldung nicht sendbar)");
        }
    }

    private static String letzteZeile(File log) {
        try {
            byte[] b = RunnerConfig.liesAlles(log);
            String s = new String(b, StandardCharsets.UTF_8);
            String[] zeilen = s.split("\n");
            for (int i = zeilen.length - 1; i >= 0; i--) {
                String z = zeilen[i].trim();
                if (!z.isEmpty()) return z.length() > 200 ? z.substring(0, 200) : z;
            }
        } catch (IOException e) {
            // no log yet
        }
        return "";
    }

    // ------------------------------------------------------------ files

    private long letzteNr(String kette) {
        try {
            Properties p = new Properties();
            File f = new File(getFilesDir(), "state.properties");
            if (f.isFile()) {
                try (FileInputStream in = new FileInputStream(f)) { p.load(in); }
            }
            return parseLong(p.getProperty("last_nr_" + kette), 0);
        } catch (IOException e) {
            return 0;
        }
    }

    private void merkeNr(String kette, long nr) {
        try {
            Properties p = new Properties();
            File f = new File(getFilesDir(), "state.properties");
            if (f.isFile()) {
                try (FileInputStream in = new FileInputStream(f)) { p.load(in); }
            }
            p.setProperty("last_nr_" + kette, String.valueOf(nr));
            try (FileOutputStream out = new FileOutputStream(f)) {
                p.store(out, "ci-runner");
            }
        } catch (IOException e) {
            melden("Zustand nicht schreibbar: " + Gateway.kurz(e.getMessage()));
        }
    }

    private static Map<String, String> stateLesen(File dir) {
        Map<String, String> m = new HashMap<>();
        File f = new File(dir, "state.properties");
        if (!f.isFile()) return m;
        try {
            for (String z : new String(RunnerConfig.liesAlles(f), StandardCharsets.UTF_8).split("\n")) {
                int i = z.indexOf('=');
                if (i > 0) m.put(z.substring(0, i), z.substring(i + 1));
            }
        } catch (IOException e) {
            // treat as empty
        }
        return m;
    }

    private static void stateSchreiben(File dir, Map<String, String> m) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : m.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue() == null ? "" : e.getValue().replace('\n', ' ')).append('\n');
            }
            schreibe(new File(dir, "state.properties"), sb.toString());
        } catch (IOException e) {
            // state is best effort; the next poll retries
        }
    }

    private static void schreibe(File f, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static long parseLong(String s, long vor) {
        if (s == null) return vor;
        try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return vor; }
    }

    private int ramFreiMb() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return 0;
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return (int) (mi.availMem / (1024 * 1024));
        } catch (Exception e) {
            return 0;
        }
    }

    // ------------------------------------------------------------ notification

    private void kanalAnlegen() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "ci-runner",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("CI-Runner Dienst");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private int notifId() { return NOTIF_ID; }

    private Notification.Builder bauen(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("ci-runner").setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync).setOngoing(true);
    }

    private Notification notifikation(String text) {
        return bauen(text).build();
    }
}
