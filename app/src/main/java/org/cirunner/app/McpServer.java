package org.cirunner.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * MCP over HTTP on port 8916: the tool interface of the runner.
 *
 * JSON-RPC 2.0: initialize, ping, tools/list, tools/call.
 * Auth: Authorization: Bearer <participant token>; the name is the one the
 * gateway knows for that token (sha256 against the local copy of the gateway
 * participant list). Send-only participants cannot call.
 *
 * Tools: ci_starten, ci_stand, ci_ergebnis, ci_abbrechen, ci_kapazitaet,
 * ci_frage.
 */
public final class McpServer {
    public static final int PORT = 8916;
    private static final String VERSION = "0.2.0";

    private final RunnerService dienst;
    private final File filesDir;
    private volatile boolean laeuft = false;
    private ServerSocket ss;
    private Thread thread;

    public McpServer(RunnerService dienst, File filesDir) {
        this.dienst = dienst;
        this.filesDir = filesDir;
    }

    public void start() {
        if (laeuft) return;
        laeuft = true;
        thread = new Thread(new Runnable() {
            public void run() { schleife(); }
        }, "ci-mcp");
        thread.start();
    }

    public void stop() {
        laeuft = false;
        try {
            if (ss != null) ss.close();
        } catch (IOException ignored) {
        }
    }

    private void schleife() {
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", PORT));
        } catch (IOException e) {
            android.util.Log.e("ci-runner", "MCP: Port " + PORT + " nicht belegbar: " + e.getMessage());
            laeuft = false;
            return;
        }
        android.util.Log.i("ci-runner", "MCP lauscht auf Port " + PORT);
        while (laeuft) {
            try {
                final Socket s = ss.accept();
                try {
                    bearbeite(s);
                } catch (Exception e) {
                    android.util.Log.w("ci-runner", "MCP: " + e);
                } finally {
                    try { s.close(); } catch (IOException ignored) { }
                }
            } catch (IOException e) {
                if (!laeuft) break;
            }
        }
    }

    // ------------------------------------------------------------ HTTP

    private void bearbeite(Socket s) throws IOException {
        s.setSoTimeout(20000);
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();

        StringBuilder kopf = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            kopf.append((char) b);
            int n = kopf.length();
            if (n >= 4 && kopf.charAt(n - 4) == '\r' && kopf.charAt(n - 3) == '\n'
                    && kopf.charAt(n - 2) == '\r' && kopf.charAt(n - 1) == '\n') break;
            if (n > 65536) break;
        }
        if (kopf.length() == 0) return;
        String[] zeilen = kopf.toString().split("\r\n");
        String[] start = zeilen[0].split(" ");
        String methode = start.length > 0 ? start[0] : "";
        String pfad = start.length > 1 ? start[1] : "/";
        int contentLength = 0;
        String auth = "";
        String mcpMethod = "";
        String protocol = "";
        for (int i = 1; i < zeilen.length; i++) {
            int dp = zeilen[i].indexOf(':');
            if (dp <= 0) continue;
            String k = zeilen[i].substring(0, dp).trim().toLowerCase();
            String v = zeilen[i].substring(dp + 1).trim();
            if (k.equals("content-length")) {
                try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) { }
            } else if (k.equals("authorization")) auth = v;
            else if (k.equals("mcp-method")) mcpMethod = v;
            else if (k.equals("mcp-protocol-version")) protocol = v;
        }

        if (!"POST".equalsIgnoreCase(methode)) {
            if (pfad.startsWith("/health") || pfad.equals("/")) {
                JSONObject h = new JSONObject();
                try {
                    h.put("instanz", "ci-runner");
                    h.put("laeuft", RunnerService.laeuft);
                    h.put("status", RunnerService.status);
                    h.put("port", PORT);
                } catch (Exception ignored) { }
                antwort(out, 200, h.toString());
            } else {
                antwort(out, 404, "{\"error\":\"not found\"}");
            }
            return;
        }
        if (contentLength <= 0 || contentLength > 4 * 1024 * 1024) {
            antwort(out, 411, "{\"error\":\"Content-Length fehlt oder zu gross\"}");
            return;
        }
        byte[] rumpf = new byte[contentLength];
        int gelesen = 0;
        while (gelesen < contentLength) {
            int n = in.read(rumpf, gelesen, contentLength - gelesen);
            if (n < 0) break;
            gelesen += n;
        }
        String text = new String(rumpf, 0, gelesen, StandardCharsets.UTF_8);

        String token = auth.startsWith("Bearer ") ? auth.substring(7).trim() : "";
        String wer = teilnehmerName(token);
        if (wer == null) {
            antwort(out, 401, "{\"error\":\"Token fehlt, falsch oder send-only\"}");
            return;
        }

        JSONObject req;
        try {
            req = new JSONObject(text);
        } catch (Exception e) {
            antwort(out, 400, "{\"error\":\"kein JSON\"}");
            return;
        }
        Object id = req.opt("id");
        boolean notification = id == null || id == JSONObject.NULL;
        JSONObject antwort = new JSONObject();
        try {
            antwort.put("jsonrpc", "2.0");
            if (!notification) antwort.put("id", id);
            JSONObject r = rpc(req, wer);
            if (!notification) antwort.put("result", r);
        } catch (RpcFehler f) {
            try {
                antwort.put("error", new JSONObject().put("code", f.code).put("message", f.getMessage()));
            } catch (Exception ignored) { }
        } catch (Exception e) {
            try {
                antwort.put("error", new JSONObject().put("code", -32603).put("message", String.valueOf(e.getMessage())));
            } catch (Exception ignored) { }
        }
        if (notification) {
            antwort(out, 202, "");
        } else {
            antwort(out, 200, antwort.toString());
        }
    }

    private static class RpcFehler extends Exception {
        final int code;
        RpcFehler(int code, String m) { super(m); this.code = code; }
    }

    private void antwort(OutputStream out, int code, String body) throws IOException {
        byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String grund = code == 200 ? "OK" : code == 202 ? "Accepted" : code == 400 ? "Bad Request"
                : code == 401 ? "Unauthorized" : code == 404 ? "Not Found" : "Error";
        String kopf = "HTTP/1.1 " + code + " " + grund + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(kopf.getBytes(StandardCharsets.UTF_8));
        if (b.length > 0) out.write(b);
        out.flush();
    }

    // ------------------------------------------------------------ JSON-RPC

    private JSONObject rpc(JSONObject req, String wer) throws Exception {
        String method = req.optString("method", "");
        JSONObject params = req.optJSONObject("params");
        if (params == null) params = new JSONObject();
        if ("initialize".equals(method)) {
            JSONObject r = new JSONObject();
            r.put("protocolVersion", params.optString("protocolVersion", "2026-07-28"));
            r.put("capabilities", new JSONObject().put("tools", new JSONObject()));
            r.put("serverInfo", new JSONObject().put("name", "ci-runner").put("version", VERSION));
            return r;
        }
        if ("ping".equals(method)) return new JSONObject();
        if ("tools/list".equals(method)) {
            return new JSONObject().put("tools", werkzeuge());
        }
        if ("tools/call".equals(method)) {
            String name = params.optString("name", "");
            JSONObject args = params.optJSONObject("arguments");
            if (args == null) args = new JSONObject();
            JSONObject r = new JSONObject();
            try {
                JSONObject out = rufe(name, args, wer);
                r.put("content", new JSONArray().put(
                        new JSONObject().put("type", "text").put("text", out.toString())));
                r.put("structuredContent", out);
                r.put("isError", false);
            } catch (Exception e) {
                r.put("content", new JSONArray().put(
                        new JSONObject().put("type", "text").put("text", String.valueOf(e.getMessage()))));
                r.put("isError", true);
            }
            return r;
        }
        throw new RpcFehler(-32601, "unbekannte Methode: " + method);
    }

    private JSONObject rufe(String name, JSONObject args, String wer) throws Exception {
        if ("ci_starten".equals(name)) return dienst.ciStarten(args, wer);
        if ("ci_stand".equals(name)) return dienst.ciStand(args, wer);
        if ("ci_ergebnis".equals(name)) return dienst.ciErgebnis(args, wer);
        if ("ci_abbrechen".equals(name)) return dienst.ciAbbrechen(args, wer);
        if ("ci_kapazitaet".equals(name)) return dienst.ciKapazitaet(args);
        if ("ci_frage".equals(name)) return dienst.ciFrage(args, wer);
        throw new IllegalArgumentException("unbekanntes Werkzeug: " + name);
    }

    private JSONArray werkzeuge() throws Exception {
        JSONArray a = new JSONArray();

        JSONObject start = schema("ci_starten",
                "Start a CI job on the runner. The caller uploads the git bundle to the gateway's"
                + " file path for ci-runner first (gross.sh senden <bundle> ci-runner) and passes its"
                + " nr here. Returns kennung and zustand (genommen|wartet).");
        prop(start, "sha", "string", "40-hex commit to check out", true);
        prop(start, "nr", "integer", "/gross number of the bundle uploaded for ci-runner", true);
        prop(start, "kennung", "string", "job id ([A-Za-z0-9._-]{1,64}); default = sha[0:7]", false);
        prop(start, "voll", "boolean", "full run (BELEG_VOLL=1); default false", false);
        prop(start, "seit", "string", "40-hex commit for BELEG_SEIT (incremental selection)", false);
        prop(start, "repo", "string",
                "repository name for the persistent history (proofs + mutation cache); default: default", false);
        prop(start, "datei", "string", "expected bundle chain name (checked against /gross meta)", false);
        prop(start, "groesse", "integer", "expected bundle size in bytes", false);
        prop(start, "sha256", "string", "expected bundle sha256 (hex)", false);
        prop(start, "arbeits_token_age", "string",
                "age-armored (X25519) ciphertext of the caller's participant token, used only for"
                + " the publish/install step of that job and deleted afterwards", false);
        a.put(start);

        JSONObject stand = schema("ci_stand", "State of a job of the calling participant.");
        prop(stand, "kennung", "string", "job id", true);
        a.put(stand);

        JSONObject erg = schema("ci_ergebnis",
                "Result of a job: rc, duration, the proof JSON object, the full logs as"
                + " log.tgz (protokoll: datei, nr, groesse, sha256 — fetch with gross.sh holen --nr),"
                + " and the last lines of the log.");
        prop(erg, "kennung", "string", "job id", true);
        a.put(erg);

        JSONObject ab = schema("ci_abbrechen", "Stop a running job.");
        prop(ab, "kennung", "string", "job id", true);
        a.put(ab);

        a.put(schema("ci_kapazitaet",
                "Capacity right now: cores, free RAM, running jobs, limit, queue, whether another"
                + " parallel job fits."));

        JSONObject fr = schema("ci_frage",
                "Ask the runner a question about a job (or the general state). The answer is built"
                + " from the stored job state and the end of its log - there is no LLM.");
        prop(fr, "frage", "string", "the question, free text", true);
        prop(fr, "kennung", "string", "job id the question is about", false);
        a.put(fr);
        return a;
    }

    private static JSONObject schema(String name, String desc) throws Exception {
        return new JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("inputSchema", new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject())
                        .put("additionalProperties", false));
    }

    private static void prop(JSONObject schema, String name, String typ, String desc, boolean pflicht) throws Exception {
        JSONObject is = schema.getJSONObject("inputSchema");
        JSONObject props = is.getJSONObject("properties");
        props.put(name, new JSONObject().put("type", typ).put("description", desc));
        if (pflicht) {
            JSONArray req = is.optJSONArray("required");
            if (req == null) { req = new JSONArray(); is.put("required", req); }
            req.put(name);
        }
    }

    // ------------------------------------------------------------ auth

    private String teilnehmerName(String token) {
        if (token == null || token.isEmpty()) return null;
        String h = sha256hex(token);
        File f = new File(filesDir, "teilnehmer");
        try {
            String roh = new String(RunnerConfig.liesAlles(f), StandardCharsets.UTF_8);
            for (String z : roh.split("\n")) {
                String[] t = z.trim().split("\\s+");
                if (t.length >= 2 && t[1].equalsIgnoreCase(h)) {
                    if (t.length >= 3 && (t[2].equals("senden") || t[2].equals("nur-senden") || t[2].equals("send"))) {
                        return null;
                    }
                    return t[0];
                }
            }
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    private static String sha256hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
