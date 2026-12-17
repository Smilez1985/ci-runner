package org.cirunner.app;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * The only wire: the message gateway. Two HTTP shapes on the same base URL
 * and the same participant token:
 *
 *   /gross      raw file path (order files, bundles, proofs)
 *   /           MCP over HTTP, tools/call briefkasten_senden (our own posts)
 *
 * Every call tries the configured URLs in order until one answers; the first
 * HTTP answer wins (an answer is not a transport failure).
 */
public final class Gateway {
    private final List<String> urls;
    private final String token;

    public static class Fehler extends IOException {
        public Fehler(String m) { super(m); }
    }

    private interface Aufruf<T> {
        T tu(HttpURLConnection c) throws IOException;
    }

    public Gateway(List<String> urls, String token) {
        this.urls = urls;
        this.token = token;
    }

    private <T> T ruf(String pfad, String methode, int fristMs, Aufruf<T> a) throws IOException {
        String letzter = "keine Adresse konfiguriert";
        for (String u : urls) {
            String basis = u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
            HttpURLConnection c;
            try {
                c = (HttpURLConnection) new URL(basis + pfad).openConnection();
                c.setRequestMethod(methode);
                c.setConnectTimeout(5000);
                c.setReadTimeout(fristMs);
                c.setRequestProperty("Authorization", "Bearer " + token);
            } catch (IOException e) {
                letzter = u + " -> " + e.getMessage();
                continue;
            }
            try {
                return a.tu(c);
            } catch (Fehler f) {
                throw f;                       // an HTTP answer: no next URL
            } catch (IOException e) {
                letzter = u + " -> " + e.getMessage();
            } finally {
                c.disconnect();
            }
        }
        throw new Fehler("kein Gateway erreichbar: " + letzter);
    }

    private static String antwortText(HttpURLConnection c) throws IOException {
        InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Metadata of the newest file of a chain addressed to us, or null (404). */
    public JSONObject meta(String kette) throws IOException {
        final String q = URLEncoder.encode(kette, "UTF-8");
        return ruf("/gross?name=" + q + "&meta=1", "GET", 15000, new Aufruf<JSONObject>() {
            public JSONObject tu(HttpURLConnection c) throws IOException {
                int code = c.getResponseCode();
                String t = antwortText(c);
                if (code == 404) return null;
                if (code != 200) throw new Fehler("meta HTTP " + code + ": " + kurz(t));
                try {
                    return new JSONObject(t);
                } catch (org.json.JSONException e) {
                    throw new Fehler("meta keine JSON-Antwort");
                }
            }
        });
    }

    /** Metadata of one file by number (the caller must be sender or recipient). */
    public JSONObject metaNr(long nr) throws IOException {
        return ruf("/gross?nr=" + nr + "&meta=1", "GET", 15000, new Aufruf<JSONObject>() {
            public JSONObject tu(HttpURLConnection c) throws IOException {
                int code = c.getResponseCode();
                String t = antwortText(c);
                if (code == 404) return null;
                if (code != 200) throw new Fehler("meta nr HTTP " + code + ": " + kurz(t));
                try {
                    return new JSONObject(t);
                } catch (org.json.JSONException e) {
                    throw new Fehler("meta keine JSON-Antwort");
                }
            }
        });
    }

    /** Download a file by number, verify size and sha256, write destination. */
    public void holen(long nr, File ziel, long sollGroesse, String sollSha) throws IOException {
        ruf("/gross?nr=" + nr, "GET", 600000, new Aufruf<Void>() {
            public Void tu(HttpURLConnection c) throws IOException {
                int code = c.getResponseCode();
                if (code != 200) throw new Fehler("holen nr=" + nr + " HTTP " + code + ": " + kurz(antwortText(c)));
                File tmp = new File(ziel.getParentFile(), ziel.getName() + ".teil");
                MessageDigest md;
                try {
                    md = MessageDigest.getInstance("SHA-256");
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new Fehler("SHA-256 nicht verfuegbar");
                }
                long n = 0;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536];
                    int k;
                    while ((k = in.read(buf)) > 0) {
                        out.write(buf, 0, k);
                        md.update(buf, 0, k);
                        n += k;
                    }
                }
                if (sollGroesse >= 0 && n != sollGroesse) {
                    tmp.delete();
                    throw new Fehler("Groesse weicht ab (soll " + sollGroesse + ", ist " + n + ")");
                }
                String sha = hex(md.digest());
                if (sollSha != null && !sollSha.isEmpty() && !sha.equalsIgnoreCase(sollSha)) {
                    tmp.delete();
                    throw new Fehler("sha256 weicht ab (soll " + sollSha + ", ist " + sha + ")");
                }
                if (!tmp.renameTo(ziel)) {
                    tmp.delete();
                    throw new Fehler("Datei nicht schreibbar: " + ziel);
                }
                return null;
            }
        });
    }

    /** Upload a file through the gateway's file path. Returns the JSON answer (nr, ...). */
    public JSONObject hochladen(File datei, String name, String an) throws IOException {
        final String sha = Gateway.sha256(datei);
        final String pfad = "/gross?name=" + URLEncoder.encode(name, "UTF-8")
                + "&an=" + URLEncoder.encode(an, "UTF-8");
        return ruf(pfad, "POST", 600000, new Aufruf<JSONObject>() {
            public JSONObject tu(HttpURLConnection c) throws IOException {
                c.setDoOutput(true);
                c.setRequestProperty("X-Sha256", sha);
                c.setRequestProperty("Content-Type", "application/octet-stream");
                c.setFixedLengthStreamingMode((int) datei.length());
                try (InputStream in = new FileInputStream(datei); OutputStream out = c.getOutputStream()) {
                    byte[] buf = new byte[65536];
                    int k;
                    while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                }
                int code = c.getResponseCode();
                String t = antwortText(c);
                if (code != 200) throw new Fehler("hochladen HTTP " + code + ": " + kurz(t));
                try {
                    return new JSONObject(t);
                } catch (org.json.JSONException e) {
                    throw new Fehler("hochladen keine JSON-Antwort");
                }
            }
        });
    }

    /** briefkasten_senden through the gateway's MCP endpoint (JSON-RPC). */
    public void senden(String von, String an, String betreff, String text) throws IOException {
        final JSONObject rumpf = new JSONObject();
        try {
            JSONObject arg = new JSONObject();
            arg.put("von", von);
            arg.put("an", an);
            arg.put("betreff", betreff);
            arg.put("text", text);
            JSONObject meta = new JSONObject();
            meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
            JSONObject params = new JSONObject();
            params.put("name", "briefkasten_senden");
            params.put("arguments", arg);
            params.put("_meta", meta);
            rumpf.put("jsonrpc", "2.0");
            rumpf.put("id", 1);
            rumpf.put("method", "tools/call");
            rumpf.put("params", params);
        } catch (org.json.JSONException e) {
            throw new Fehler("senden: " + e.getMessage());
        }
        final byte[] bytes = rumpf.toString().getBytes(StandardCharsets.UTF_8);
        ruf("/", "POST", 30000, new Aufruf<Void>() {
            public Void tu(HttpURLConnection c) throws IOException {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("Accept", "application/json, text/event-stream");
                c.setRequestProperty("Mcp-Method", "tools/call");
                c.setRequestProperty("MCP-Protocol-Version", "2026-07-28");
                c.setRequestProperty("Mcp-Name", "briefkasten_senden");
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(bytes);
                }
                int code = c.getResponseCode();
                String t = antwortText(c);
                if (code != 200) throw new Fehler("senden HTTP " + code + ": " + kurz(t));
                try {
                    JSONObject r = new JSONObject(t);
                    if (r.has("error")) {
                        throw new Fehler("senden JSON-RPC: " + r.getJSONObject("error").optString("message"));
                    }
                } catch (org.json.JSONException e) {
                    throw new Fehler("senden keine JSON-Antwort");
                }
                return null;
            }
        });
    }

    static String kurz(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    static String sha256(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return hex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new Fehler("SHA-256 nicht verfuegbar");
        }
    }
}
