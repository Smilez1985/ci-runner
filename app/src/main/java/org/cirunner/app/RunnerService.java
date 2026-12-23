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
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * The foreground service that owns the runner's process tree.
 *
 * Two ways in, one job model:
 *   - MCP over HTTP (McpServer, port 8916): the tools ci_starten, ci_stand,
 *     ci_ergebnis, ci_abbrechen, ci_kapazitaet, ci_frage.
 *   - the order chain (poll of ci-auftrag): kept until the caller switches
 *     over to the MCP tools.
 *
 * Results are posted by this service under its own (send-only) name:
 *   CI <kennung>: rc=<n> / abgebrochen / gescheitert: <grund>
 */
public class RunnerService extends Service {
    public static final String ACTION_START = "org.cirunner.app.START";
    public static final String ACTION_STOP = "org.cirunner.app.STOP";

    private static final String CHANNEL = "ci-runner";
    private static final int NOTIF_ID = 1;

    public static volatile boolean laeuft = false;
    public static volatile String status = "gestoppt";
    public static volatile String meldung = "";
    public static volatile RunnerService instanz = null;

    private volatile boolean stopAsked = false;
    private Thread pollThread;
    private Thread workerThread;
    private McpServer mcp;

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
        instanz = this;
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
        if (mcp == null) {
            mcp = new McpServer(this, getFilesDir());
            mcp.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopAsked = true;
        if (mcp != null) { mcp.stop(); mcp = null; }
        Process p = laufenderProzess;
        if (p != null) p.destroyForcibly();
        synchronized (wartelock) { wartelock.notifyAll(); }
        laeuft = false;
        status = "gestoppt";
        instanz = null;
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
            bearbeiten(gw, cfg, a, von);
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

    /** Order from the poll path (kept until the caller switches to MCP). */
    private void bearbeiten(Gateway gw, RunnerConfig cfg, Auftrag a, String von) throws IOException {
        if ("ci_kapazitaet".equals(a.op)) {
            gw.senden(cfg.instanz, von, "ci_kapazitaet", kapazitaetText(cfg));
            return;
        }
        if ("ci_starten".equals(a.op)) {
            try {
                annehmen(a, von);
            } catch (IllegalArgumentException e) {
                antwortAbgelehnt(gw, cfg, von, e.getMessage());
            }
            return;
        }
        if ("ci_stand".equals(a.op)) {
            File jobdir = new File(new File(getFilesDir(), "jobs"), a.kennung);
            gw.senden(cfg.instanz, von, "CI " + a.kennung + ": stand", standText(a.kennung));
            return;
        }
        if ("ci_abbrechen".equals(a.op)) {
            gw.senden(cfg.instanz, von, "CI " + a.kennung + ": abgebrochen", abbrechenText(a.kennung));
            return;
        }
        throw new IllegalArgumentException("unbekannter Befehl " + a.op);
    }

    // ------------------------------------------------------------ MCP handlers

    /** ci_starten: validate, record the job on disk, queue it. Throws IllegalArgumentException with the reason. */
    public JSONObject ciStarten(JSONObject args, String von) throws Exception {
        String sha = args.optString("sha", "").trim().toLowerCase();
        if (!sha.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("sha ist kein 40-stelliger Hex-Wert");
        if (!args.has("nr")) throw new IllegalArgumentException("Feld fehlt: nr");
        long nr = args.optLong("nr", -1);
        if (nr <= 0) throw new IllegalArgumentException("nr muss positiv sein");
        Auftrag a = new Auftrag();
        a.op = "ci_starten";
        a.sha = sha;
        a.nr = nr;
        String k = args.optString("kennung", "").trim();
        a.kennung = k.isEmpty() ? sha.substring(0, 7) : k;
        if (!a.kennung.matches("[A-Za-z0-9._-]{1,64}")) throw new IllegalArgumentException("kennung unbrauchbar");
        a.voll = args.optBoolean("voll", false);
        String seit = args.optString("seit", "").trim().toLowerCase();
        if (!seit.isEmpty() && !seit.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("seit ist kein 40-stelliger Hex-Wert");
        a.seit = seit;
        a.datei = args.optString("datei", "").trim();
        a.groesse = args.optLong("groesse", -1);
        a.sha256 = args.optString("sha256", "").trim().toLowerCase();
        String repo = args.optString("repo", "default").trim();
        if (!repo.matches("[A-Za-z0-9._-]{1,64}")) throw new IllegalArgumentException("repo unbrauchbar");
        a.repo = repo;
        String arbeits = args.optString("arbeits_token_age", "").trim();

        File jobs = new File(getFilesDir(), "jobs");
        if (!jobs.isDirectory() && !jobs.mkdirs()) throw new IOException("jobs-Verzeichnis nicht anlegbar");
        File jobdir = new File(jobs, a.kennung);
        if (jobdir.exists()) throw new IllegalArgumentException("kennung " + a.kennung + " ist belegt");
        for (Auftrag q : warteschlange) {
            if (von.equals(vonVon(q.kennung))) {
                throw new IllegalArgumentException("fuer " + von + " laeuft schon ein Auftrag (" + q.kennung + ")");
            }
        }
        if (laufendeKennung != null && von.equals(vonVon(laufendeKennung))) {
            throw new IllegalArgumentException("fuer " + von + " laeuft schon ein Auftrag (" + laufendeKennung + ")");
        }
        if (!jobdir.mkdirs()) throw new IOException("Job-Verzeichnis nicht anlegbar");
        schreibe(new File(jobdir, "auftrag.txt"), "ci_starten " + zeileVon(a) + "\n");
        if (!arbeits.isEmpty()) {
            schreibe(new File(jobdir, "arbeits.age"), arbeits + "\n");
        }
        Map<String, String> st = new HashMap<>();
        st.put("kennung", a.kennung);
        st.put("von", von);
        st.put("zustand", "genommen");
        st.put("schritt", "eingereiht");
        st.put("start", String.valueOf(System.currentTimeMillis()));
        st.put("letzte_zeile", "");
        if (!a.seit.isEmpty()) st.put("seit", a.seit);
        stateSchreiben(jobdir, st);
        synchronized (wartelock) {
            warteschlange.add(a);
            wartelock.notifyAll();
        }
        int platz = warteschlange.size();
        JSONObject r = new JSONObject();
        r.put("kennung", a.kennung);
        r.put("zustand", platz > 1 || laufendeKennung != null ? "wartet" : "genommen");
        r.put("platz", platz);
        melden("Auftrag " + a.kennung + " genommen von " + von);
        return r;
    }

    public JSONObject ciStand(JSONObject args, String von) throws Exception {
        String k = args.optString("kennung", "").trim();
        if (k.isEmpty()) throw new IllegalArgumentException("Feld fehlt: kennung");
        JSONObject r = new JSONObject();
        r.put("kennung", k);
        File jobdir = jobDir(k);
        Map<String, String> st = stateLesen(jobdir);
        if (st.isEmpty()) { r.put("zustand", "unbekannt"); return r; }
        if (!von.equals(st.get("von"))) { r.put("zustand", "unbekannt"); return r; }
        r.put("zustand", st.getOrDefault("zustand", "unbekannt"));
        r.put("schritt", st.getOrDefault("schritt", "-"));
        long start = parseLong(st.get("start"), 0);
        long ende = parseLong(st.get("ende"), 0);
        long dauer = start > 0 ? ((ende > 0 ? ende : System.currentTimeMillis()) - start) / 1000 : 0;
        r.put("sekunden", dauer);
        r.put("letzte_zeile", st.getOrDefault("letzte_zeile", ""));
        r.put("platz", platzVon(k));
        if ("laeuft".equals(st.getOrDefault("zustand", ""))) {
            r.put("beobachtung", beobachtung(jobdir, st));
        }
        return r;
    }

    /** What a running job is doing right now — observation only, no verdict.
     *  A process that made no CPU/log progress for minutes is still alive:
     *  the state letter, the wait channel and open sockets name the reason. */
    private JSONObject beobachtung(File jobdir, Map<String, String> st) throws Exception {
        JSONObject b = new JSONObject();
        int meinUid = android.os.Process.myUid();
        int anzahl = 0;
        String zustand = "";
        String wchan = "";
        boolean synSent = false;
        File[] procs = new File("/proc").listFiles();
        if (procs != null) {
            for (File d : procs) {
                String n = d.getName();
                if (!n.matches("[0-9]+")) continue;
                try {
                    String status = new String(RunnerConfig.liesAlles(new File(d, "status")), StandardCharsets.UTF_8);
                    int uid = -1;
                    for (String z : status.split("\n")) {
                        if (z.startsWith("Uid:")) {
                            uid = Integer.parseInt(z.substring(4).trim().split("\\s+")[0]);
                            break;
                        }
                    }
                    if (uid != meinUid) continue;
                    String cmd = new String(RunnerConfig.liesAlles(new File(d, "cmdline")), StandardCharsets.UTF_8).replace('\0', ' ');
                    if (!(cmd.contains("/job/") || cmd.contains("/job ") || cmd.contains("ci-runner/rootfs")
                            || cmd.contains("ci_lauf.py") || cmd.contains("einzellauf.py") || cmd.contains("inner.sh"))) continue;
                    anzahl++;
                    String stat = new String(RunnerConfig.liesAlles(new File(d, "stat")), StandardCharsets.UTF_8);
                    int i = stat.lastIndexOf(')');
                    if (i > 0) {
                        String[] rest = stat.substring(i + 2).split(" ");
                        if (rest.length > 0 && zustand.isEmpty()) zustand = rest[0];
                    }
                    if (wchan.isEmpty()) {
                        try {
                            String w = new String(RunnerConfig.liesAlles(new File(d, "wchan")), StandardCharsets.UTF_8).trim();
                            if (!w.isEmpty() && !"0".equals(w)) wchan = w;
                        } catch (Exception ignored) { }
                    }
                    // open sockets: is something waiting for a connection?
                    File[] fds = new File(d, "fd").listFiles();
                    if (fds != null) {
                        for (File fd : fds) {
                            try {
                                String ziel = java.nio.file.Files.readSymbolicLink(fd.toPath()).toString();
                                if (ziel.startsWith("socket:[")) {
                                    String inode = ziel.substring(8, ziel.length() - 1);
                                    for (String pfad : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
                                        try {
                                            String t = new String(RunnerConfig.liesAlles(new File(pfad)), StandardCharsets.UTF_8);
                                            for (String z : t.split("\n")) {
                                                if (z.contains(" " + inode + " ") && z.contains(" 02 ")) synSent = true;
                                            }
                                        } catch (Exception ignored) { }
                                    }
                                }
                            } catch (Exception ignored) { }
                        }
                    }
                } catch (Exception ignored) { }
            }
        }
        long cpuTicks = parseLong(st.get("cpu_ticks"), 0);
        long fortschritt = parseLong(st.get("fortschritt"), parseLong(st.get("start"), 0));
        long still = Math.max(0, (System.currentTimeMillis() - fortschritt) / 1000);
        String hinweis;
        if (anzahl == 0) {
            hinweis = "kein Job-Prozess gefunden";
        } else if (synSent) {
            hinweis = "Prozess lebt, wartet auf eine ausgehende Verbindung (SYN_SENT)";
        } else if ("R".equals(zustand)) {
            hinweis = "Prozess rechnet";
        } else if ("D".equals(zustand)) {
            hinweis = "Prozess wartet auf Ein-/Ausgabe";
        } else {
            hinweis = "Prozess lebt und schlaeft (Zustand " + zustand + (wchan.isEmpty() ? "" : ", wartet auf " + wchan) + ")";
        }
        b.put("prozesse", anzahl);
        b.put("prozess_zustand", zustand);
        b.put("wartet_auf", wchan);
        b.put("cpu_sekunden", cpuTicks / 100);
        b.put("ohne_fortschritt_sekunden", still);
        b.put("hinweis", hinweis + " -- kein Abbruchgrund");
        return b;
    }

    public JSONObject ciErgebnis(JSONObject args, String von) throws Exception {
        String k = args.optString("kennung", "").trim();
        if (k.isEmpty()) throw new IllegalArgumentException("Feld fehlt: kennung");
        JSONObject r = new JSONObject();
        r.put("kennung", k);
        File jobdir = jobDir(k);
        Map<String, String> st = stateLesen(jobdir);
        if (st.isEmpty() || !von.equals(st.get("von"))) { r.put("zustand", "unbekannt"); return r; }
        r.put("zustand", st.getOrDefault("zustand", "unbekannt"));
        if (st.containsKey("rc")) r.put("rc", parseLong(st.get("rc"), -1)); else r.put("rc", JSONObject.NULL);
        long start = parseLong(st.get("start"), 0);
        long ende = parseLong(st.get("ende"), 0);
        if (start > 0 && ende > 0) r.put("dauer", (ende - start) / 1000); else r.put("dauer", JSONObject.NULL);
        File beleg = new File(jobdir, "beleg.json");
        if (beleg.isFile() && beleg.length() > 0) {
            try {
                r.put("beleg", new JSONObject(new String(RunnerConfig.liesAlles(beleg), StandardCharsets.UTF_8)));
            } catch (Exception e) {
                r.put("beleg", JSONObject.NULL);
            }
        } else {
            r.put("beleg", JSONObject.NULL);
        }
        r.put("protokoll_ende", letzteZeilen(new File(jobdir, "log.txt"), 5));
        // DAS GANZE PROTOKOLL ALS ARCHIV (23.12.2026): log.tgz ueber den
        // Dateiweg, mit nr/groesse/sha256. Fehlt es (Lauf endete vor dieser
        // Fassung oder der Upload scheiterte), wird es hier einmal nachgeholt;
        // laeuft der Job noch, gibt es noch keins.
        String zust = st.getOrDefault("zustand", "unbekannt");
        if (!"genommen".equals(zust) && !"wartet".equals(zust)
                && !"laeuft".equals(zust)) {
            try {
                String nrS = st.get("log_nr");
                if (nrS == null || nrS.isEmpty()) {
                    RunnerConfig cfg = RunnerConfig.laden(getFilesDir());
                    Gateway gw = new Gateway(cfg.urls, cfg.token);
                    File tgz = LogArchiv.pack(jobdir, k);
                    String logName = k + "-log.tgz";
                    JSONObject lup = gw.hochladen(tgz, logName, von);
                    st.put("log_datei", logName);
                    st.put("log_nr", String.valueOf(lup.optLong("nr")));
                    st.put("log_groesse", String.valueOf(lup.optLong("groesse")));
                    st.put("log_sha256", lup.optString("sha256"));
                    stateSchreiben(jobdir, st);
                }
                if (st.get("log_nr") != null && !st.get("log_nr").isEmpty()) {
                    JSONObject lo = new JSONObject();
                    lo.put("datei", st.get("log_datei"));
                    lo.put("nr", parseLong(st.get("log_nr"), -1));
                    lo.put("groesse", parseLong(st.get("log_groesse"), -1));
                    lo.put("sha256", st.get("log_sha256"));
                    lo.put("hinweis", "volle Logs als tar.gz ueber den Dateiweg: gross.sh holen --nr <nr>");
                    r.put("protokoll", lo);
                }
            } catch (Exception e) {
                r.put("protokoll", JSONObject.NULL);
            }
        }
        return r;
    }

    public JSONObject ciAbbrechen(JSONObject args, String von) throws Exception {
        String k = args.optString("kennung", "").trim();
        if (k.isEmpty()) throw new IllegalArgumentException("Feld fehlt: kennung");
        JSONObject r = new JSONObject();
        r.put("kennung", k);
        Map<String, String> st = stateLesen(jobDir(k));
        if (st.isEmpty() || !von.equals(st.get("von"))) { r.put("zustand", "unbekannt"); return r; }
        String zustand = st.get("zustand");
        if (k.equals(laufendeKennung)) {
            abbrechen = true;
            Process p = laufenderProzess;
            if (p != null) {
                prozessbaumBeenden(p);
                p.destroyForcibly();
            }
            zustand = "abgebrochen";
        }
        r.put("zustand", zustand == null ? "unbekannt" : zustand);
        return r;
    }

    public JSONObject ciKapazitaet(JSONObject args) throws Exception {
        RunnerConfig cfg = RunnerConfig.laden(getFilesDir());
        int laufend = laufendeKennung != null ? 1 : 0;
        int frei = ramFreiMb();
        JSONObject r = new JSONObject();
        r.put("kerne", Runtime.getRuntime().availableProcessors());
        r.put("ram_frei", frei);
        r.put("laufend", laufend);
        r.put("grenze", cfg.maxParallel);
        r.put("warteschlange", warteschlange.size());
        boolean moeglich = laufend < cfg.maxParallel && frei >= cfg.minRamMb;
        r.put("parallel_moeglich", moeglich);
        r.put("grund", moeglich ? "frei" : (laufend >= cfg.maxParallel ? "Slots belegt" : "zu wenig freier RAM (" + frei + " MiB < " + cfg.minRamMb + "; das ist die gemessene Untergrenze fuer einen weiteren Lauf, nicht der Lauf selbst)"));
        return r;
    }

    public JSONObject ciFrage(JSONObject args, String von) throws Exception {
        String frage = args.optString("frage", "").trim();
        if (frage.isEmpty()) throw new IllegalArgumentException("Feld fehlt: frage");
        String k = args.optString("kennung", "").trim();
        StringBuilder sb = new StringBuilder();
        if (!k.isEmpty()) {
            Map<String, String> st = stateLesen(jobDir(k));
            if (st.isEmpty() || !von.equals(st.get("von"))) {
                sb.append("Kein Auftrag ").append(k).append(" von ").append(von).append(" bekannt.");
            } else {
                sb.append("kennung=").append(k)
                  .append(" zustand=").append(st.get("zustand"))
                  .append(" schritt=").append(st.get("schritt"));
                if (st.containsKey("rc")) sb.append(" rc=").append(st.get("rc"));
                if (st.containsKey("grund")) sb.append(" grund=").append(st.get("grund"));
                sb.append('\n');
                String log = letzteZeilen(new File(jobDir(k), "log.txt"), 5);
                if (!log.isEmpty()) sb.append("protokoll_ende:\n").append(log);
            }
        } else {
            sb.append("laufend=").append(laufendeKennung == null ? "-" : laufendeKennung)
              .append(" warteschlange=").append(warteschlange.size())
              .append(" hinweis=").append("Fragen ohne kennung werden aus dem Zustand beantwortet; mit kennung aus dem Protokoll des Laufs. Kein LLM.");
        }
        JSONObject r = new JSONObject();
        r.put("antwort", sb.toString());
        return r;
    }

    private String vonVon(String kennung) {
        return stateLesen(jobDir(kennung)).get("von");
    }

    private int platzVon(String kennung) {
        int i = 1;
        for (Auftrag q : warteschlange) {
            if (kennung.equals(q.kennung)) return i + (laufendeKennung != null ? 1 : 0);
            i++;
        }
        return 0;
    }

    private File jobDir(String kennung) {
        return new File(new File(getFilesDir(), "jobs"), kennung);
    }

    // ------------------------------------------------------------ intake (both ways)

    /** Record a job on disk and queue it (called by MCP ciStarten and the poll path). */
    private void annehmen(Auftrag a, String von) throws IOException {
        File jobs = new File(getFilesDir(), "jobs");
        if (!jobs.isDirectory() && !jobs.mkdirs()) throw new IOException("jobs-Verzeichnis nicht anlegbar");
        File jobdir = new File(jobs, a.kennung);
        if (jobdir.exists()) throw new IllegalArgumentException("kennung " + a.kennung + " ist belegt");
        if (!jobdir.mkdirs()) throw new IOException("Job-Verzeichnis nicht anlegbar");
        schreibe(new File(jobdir, "auftrag.txt"), a.op + " " + zeileVon(a) + "\n");
        Map<String, String> st = new HashMap<>();
        st.put("kennung", a.kennung);
        st.put("von", von);
        st.put("zustand", "genommen");
        st.put("schritt", "eingereiht");
        st.put("start", String.valueOf(System.currentTimeMillis()));
        st.put("letzte_zeile", "");
        stateSchreiben(jobdir, st);
        synchronized (wartelock) {
            warteschlange.add(a);
            wartelock.notifyAll();
        }
        melden("Auftrag " + a.kennung + " genommen");
    }

    private String standText(String kennung) {
        Map<String, String> st = stateLesen(jobDir(kennung));
        String zustand = st.containsKey("zustand") ? st.get("zustand") : "unbekannt";
        String schritt = st.containsKey("schritt") ? st.get("schritt") : "-";
        long start = parseLong(st.get("start"), 0);
        long ende = parseLong(st.get("ende"), 0);
        long dauer = start > 0 ? ((ende > 0 ? ende : System.currentTimeMillis()) - start) / 1000 : 0;
        String letzte = st.containsKey("letzte_zeile") ? st.get("letzte_zeile") : "";
        return "ci_stand kennung=" + kennung + " zustand=" + zustand + " schritt=" + schritt
                + " sekunden=" + dauer + " letzte_zeile=" + Gateway.kurz(letzte);
    }

    private String abbrechenText(String kennung) {
        Map<String, String> st = stateLesen(jobDir(kennung));
        String zustand = st.get("zustand");
        if (kennung.equals(laufendeKennung)) {
            abbrechen = true;
            Process p = laufenderProzess;
            if (p != null) {
                prozessbaumBeenden(p);
                p.destroyForcibly();
            }
            zustand = "abgebrochen";
        }
        return "ci_abbrechen kennung=" + kennung + " zustand=" + (zustand == null ? "unbekannt" : zustand);
    }

    private String kapazitaetText(RunnerConfig cfg) {
        int laufend = laufendeKennung != null ? 1 : 0;
        return "ci_kapazitaet kerne=" + Runtime.getRuntime().availableProcessors()
                + " ram_frei=" + ramFreiMb() + " laufend=" + laufend + " grenze=" + cfg.maxParallel
                + " warteschlange=" + warteschlange.size();
    }

    private static String zeileVon(Auftrag a) {
        StringBuilder sb = new StringBuilder("kennung=" + a.kennung + " sha=" + a.sha
                + " datei=" + a.datei + " nr=" + a.nr + " groesse=" + a.groesse
                + " sha256=" + a.sha256);
        if (a.voll) sb.append(" voll=ja");
        if (a.seit != null && !a.seit.isEmpty()) sb.append(" seit=" + a.seit);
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
        File jobdir = jobDir(a.kennung);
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
            if (a.datei != null && !a.datei.isEmpty() && !a.datei.equals(m.optString("name", ""))) {
                throw new IOException("Bundle-Name weicht ab (soll " + a.datei + ", ist " + m.optString("name") + ")");
            }
            String mName = m.optString("name", "");
            long mGroesse = m.optLong("groesse", -1);
            String mSha = m.optString("sha256", "");
            if (a.groesse > 0 && a.groesse != mGroesse) throw new IOException("groesse passt nicht zu den meta");
            if (a.sha256 != null && !a.sha256.isEmpty() && !a.sha256.equalsIgnoreCase(mSha)) throw new IOException("sha256 passt nicht zu den meta");
            File bundle = new File(jobdir, "bundle.bin");
            gw.holen(a.nr, bundle, mGroesse, mSha);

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
            env.put("CI_AUFTRAGGEBER", von == null ? "" : von);
            if (a.seit != null && !a.seit.isEmpty()) env.put("BELEG_SEIT", a.seit);
            File arbeits = new File(jobdir, "arbeits.age");
            if (arbeits.isFile()) env.put("CI_ARBEITS_AGE", arbeits.getAbsolutePath());
            File ageKey = new File(getFilesDir(), "age.key");
            if (ageKey.isFile()) env.put("CI_AGE_KEY", ageKey.getAbsolutePath());
            env.put("CI_GATEWAY_URLS", String.join(" ", cfg.urls));
            env.put("CI_RUNTIME_DIR", cfg.runtimeDir);
            env.put("CI_GUEST_SHARED", cfg.guestShared);
            env.put("CI_REPO", a.repo == null || a.repo.isEmpty() ? "default" : a.repo);
            env.put("CI_HISTORY_DIR", cfg.historyDir.isEmpty()
                    ? new File(getFilesDir(), "history").getAbsolutePath() : cfg.historyDir);

            Process p = pb.start();
            laufenderProzess = p;
            int rc;
            // No wall-clock deadline: a run that needs 121 minutes is a
            // legitimate run. What is guarded is a stall (no CPU time in the
            // job's process tree and no log growth for stillstandMinuten).
            long letzterFortschritt = System.currentTimeMillis();
            String letzteSignatur = fortschrittSignatur(jobdir);
            long letzteZustandsschreibung = 0;
            while (true) {
                if (abbrechen) {
                    p.destroyForcibly();
                }
                if (p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) break;
                String sig = fortschrittSignatur(jobdir);
                if (!sig.equals(letzteSignatur)) {
                    letzteSignatur = sig;
                    letzterFortschritt = System.currentTimeMillis();
                }
                // A quiet stretch is NOT a failure: a run may wait (network,
                // lock, sleep) for minutes. No automatic kill — the state is
                // only reported, so a caller can look at it and decide.
                if (System.currentTimeMillis() - letzteZustandsschreibung > 15000) {
                    letzteZustandsschreibung = System.currentTimeMillis();
                    Map<String, String> stx = stateLesen(jobdir);
                    stx.put("cpu_ticks", sig.contains(":") ? sig.substring(0, sig.indexOf(':')) : "0");
                    stx.put("fortschritt", String.valueOf(letzterFortschritt));
                    stateSchreiben(jobdir, stx);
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
            String logTeil = "";
            // DAS GANZE PROTOKOLL (23.12.2026): nicht nur die letzten fuenf
            // Zeilen. log.txt und die Ausgabedatei(en) der Belegstufen (work/
            // *ausgabe*) werden als log.tgz gepackt und ueber den Dateiweg
            // hochgeladen, wie der Beleg. Scheitert das, bleibt der Lauf
            // gueltig -- der Grund steht in der Ergebniszeile.
            try {
                File tgz = LogArchiv.pack(jobdir, a.kennung);
                String logName = a.kennung + "-log.tgz";
                JSONObject lup = gw.hochladen(tgz, logName, von);
                st.put("log_datei", logName);
                st.put("log_nr", String.valueOf(lup.optLong("nr")));
                st.put("log_groesse", String.valueOf(lup.optLong("groesse")));
                st.put("log_sha256", lup.optString("sha256"));
                logTeil = " log=" + logName + " nr=" + lup.optLong("nr")
                        + " groesse=" + lup.optLong("groesse")
                        + " sha256=" + lup.optString("sha256");
            } catch (Exception le) {
                logTeil = " log=NICHT_HOCHGELADEN(" + Gateway.kurz(le.getMessage()) + ")";
            }
            String text = "rc=" + rc + " dauer=" + dauer + " kennung=" + a.kennung + belegTeil + logTeil;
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
            File jobdir = jobDir(a.kennung);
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

    /** Kill the whole process tree under the job process: proot and the guest
     *  children outlive the shell when only the shell is killed. Looks for the
     *  runner's own job processes by owner and command line (reflection on
     *  Process.pid() is not reliable on Android). */
    private void prozessbaumBeenden(Process p) {
        if (p != null) p.destroyForcibly();
        int meinUid = android.os.Process.myUid();
        int meinPid = android.os.Process.myPid();
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return;
        for (File d : procs) {
            String n = d.getName();
            if (!n.matches("[0-9]+")) continue;
            int pid = Integer.parseInt(n);
            if (pid == meinPid) continue;
            try {
                String status = new String(RunnerConfig.liesAlles(new File(d, "status")), StandardCharsets.UTF_8);
                int uid = -1;
                for (String z : status.split("\n")) {
                    if (z.startsWith("Uid:")) {
                        uid = Integer.parseInt(z.substring(4).trim().split("\\s+")[0]);
                        break;
                    }
                }
                if (uid != meinUid) continue;
                String cmd = new String(RunnerConfig.liesAlles(new File(d, "cmdline")), StandardCharsets.UTF_8).replace('\0', ' ');
                if (cmd.contains("/job/") || cmd.contains("/job ") || cmd.contains("ci-runner/rootfs")
                        || cmd.contains("ci_lauf.py") || cmd.contains("einzellauf.py")) {
                    android.os.Process.sendSignal(pid, 9);
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** Progress signature of a running job: CPU ticks of the job's process
     *  tree plus the bytes written to log.txt and the proof output files. */
    private String fortschrittSignatur(File jobdir) {
        long ticks = 0;
        int meinUid = android.os.Process.myUid();
        File[] procs = new File("/proc").listFiles();
        if (procs != null) {
            for (File d : procs) {
                String n = d.getName();
                if (!n.matches("[0-9]+")) continue;
                try {
                    String status = new String(RunnerConfig.liesAlles(new File(d, "status")), StandardCharsets.UTF_8);
                    int uid = -1;
                    for (String z : status.split("\n")) {
                        if (z.startsWith("Uid:")) {
                            uid = Integer.parseInt(z.substring(4).trim().split("\\s+")[0]);
                            break;
                        }
                    }
                    if (uid != meinUid) continue;
                    String cmd = new String(RunnerConfig.liesAlles(new File(d, "cmdline")), StandardCharsets.UTF_8).replace('\0', ' ');
                    if (!(cmd.contains("/job/") || cmd.contains("/job ") || cmd.contains("ci-runner/rootfs")
                            || cmd.contains("ci_lauf.py") || cmd.contains("einzellauf.py") || cmd.contains("inner.sh"))) continue;
                    String stat = new String(RunnerConfig.liesAlles(new File(d, "stat")), StandardCharsets.UTF_8);
                    int i = stat.lastIndexOf(')');
                    if (i > 0) {
                        String[] rest = stat.substring(i + 2).split(" ");
                        if (rest.length > 13) {
                            ticks += Long.parseLong(rest[11]) + Long.parseLong(rest[12]);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        long bytes = 0;
        File log = new File(jobdir, "log.txt");
        if (log.isFile()) bytes += log.length();
        File[] aus = jobdir.listFiles();
        if (aus != null) {
            for (File f : aus) {
                if (f.getName().endsWith(".ausgabe")) bytes += f.length();
            }
        }
        return ticks + ":" + bytes;
    }

    private static String letzteZeile(File log) {
        String s = letzteZeilen(log, 1);
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private static String letzteZeilen(File log, int n) {
        try {
            byte[] b = RunnerConfig.liesAlles(log);
            String s = new String(b, StandardCharsets.UTF_8);
            String[] zeilen = s.split("\n");
            List<String> raus = new ArrayList<>();
            for (int i = zeilen.length - 1; i >= 0 && raus.size() < n; i--) {
                String z = zeilen[i].trim();
                if (!z.isEmpty()) raus.add(0, z);
            }
            return String.join("\n", raus);
        } catch (IOException e) {
            return "";
        }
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

    public static long parseLong(String s, long vor) {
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
