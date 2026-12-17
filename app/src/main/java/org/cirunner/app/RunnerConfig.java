package org.cirunner.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Runtime configuration of the runner, read from {@code config.properties}
 * in the app's files directory. Everything that names the world (URLs, token,
 * positive list, executor path) is configuration, not code.
 *
 * Keys:
 *   urls=<space separated gateway base URLs>
 *   instanz=ci-runner
 *   kette=ci-auftrag
 *   poll_sekunden=15
 *   erlaubt=s25               (space separated participant names)
 *   executor=/path/job.sh     (empty: a job fails with a named reason)
 *   rechner=<host label>      (CI_RECHNER)
 */
public final class RunnerConfig {
    public final List<String> urls = new ArrayList<>();
    public String instanz = "ci-runner";
    public String kette = "ci-auftrag";
    public int pollSekunden = 15;
    public final List<String> erlaubt = new ArrayList<>();
    public String executor = "";
    public String runtimeDir = "";
    public String guestShared = "";
    public String historyDir = "";
    public String rechner = "";
    public String token = "";
    public int fristMinuten = 0;
    public int stillstandMinuten = 30;
    public int maxJobs = 1;
    public int maxParallel = 1;
    public int minRamMb = 1024;

    public static RunnerConfig laden(File dir) throws IOException {
        RunnerConfig c = new RunnerConfig();
        File f = new File(dir, "config.properties");
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(f)) {
            p.load(in);
        }
        for (String u : p.getProperty("urls", "").trim().split("\\s+")) {
            if (!u.isEmpty()) c.urls.add(u);
        }
        c.instanz = p.getProperty("instanz", c.instanz).trim();
        c.kette = p.getProperty("kette", c.kette).trim();
        try {
            c.pollSekunden = Integer.parseInt(p.getProperty("poll_sekunden", "15").trim());
        } catch (NumberFormatException e) {
            c.pollSekunden = 15;
        }
        if (c.pollSekunden < 1) c.pollSekunden = 1;
        for (String n : p.getProperty("erlaubt", "").trim().split("\\s+")) {
            if (!n.isEmpty()) c.erlaubt.add(n);
        }
        c.executor = p.getProperty("executor", "").trim();
        c.runtimeDir = p.getProperty("runtime_dir", "").trim();
        c.guestShared = p.getProperty("guest_shared", "").trim();
        c.historyDir = p.getProperty("history_dir", "").trim();
        c.rechner = p.getProperty("rechner", "").trim();
        try {
            c.fristMinuten = Integer.parseInt(p.getProperty("frist_minuten", "0").trim());
        } catch (NumberFormatException e) {
            c.fristMinuten = 0;
        }
        try {
            c.stillstandMinuten = Integer.parseInt(p.getProperty("stillstand_minuten", "30").trim());
        } catch (NumberFormatException e) {
            c.stillstandMinuten = 30;
        }
        try {
            c.maxJobs = Integer.parseInt(p.getProperty("max_jobs", "1").trim());
        } catch (NumberFormatException e) {
            c.maxJobs = 1;
        }
        try {
            c.maxParallel = Integer.parseInt(p.getProperty("max_parallel", "1").trim());
        } catch (NumberFormatException e) {
            c.maxParallel = 1;
        }
        try {
            c.minRamMb = Integer.parseInt(p.getProperty("min_ram_mb", "1024").trim());
        } catch (NumberFormatException e) {
            c.minRamMb = 1024;
        }
        File tf = new File(dir, "token");
        if (tf.isFile()) {
            c.token = new String(liesAlles(tf), java.nio.charset.StandardCharsets.UTF_8).trim();
        }
        return c;
    }

    static byte[] liesAlles(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    public boolean erlaubt(String von) {
        return von != null && erlaubt.contains(von);
    }
}
