package org.cirunner.app;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * One line of key=value tokens: first token is the operation.
 * Unknown operation, unknown field, missing required field or a value that
 * does not parse: IllegalArgumentException with the reason (the caller is
 * answered "CI abgelehnt: <grund>" and nothing starts).
 */
public final class Auftrag {
    public String op = "";
    public String kennung = "";
    public String sha = "";
    public String datei = "";
    public long nr = -1;
    public long groesse = -1;
    public String sha256 = "";
    public boolean voll = false;
    public String seit = "";
    public String repo = "";

    private static Set<String> felder(String op) {
        Set<String> s = new HashSet<>();
        if ("ci_starten".equals(op)) {
            s.add("kennung"); s.add("sha"); s.add("datei"); s.add("nr");
            s.add("groesse"); s.add("sha256"); s.add("voll"); s.add("seit");
        } else if ("ci_stand".equals(op) || "ci_abbrechen".equals(op)) {
            s.add("kennung");
        } else if ("ci_kapazitaet".equals(op)) {
            // no fields
        } else {
            return null;
        }
        return s;
    }

    public static Auftrag parsen(String zeile) {
        Auftrag a = new Auftrag();
        if (zeile == null) throw new IllegalArgumentException("leere Zeile");
        String z = zeile.trim();
        if (z.isEmpty() || z.indexOf('\n') >= 0) throw new IllegalArgumentException("Auftrag muss eine Zeile sein");
        String[] tok = z.split("\\s+");
        a.op = tok[0];
        Set<String> erlaubt = felder(a.op);
        if (erlaubt == null) throw new IllegalArgumentException("unbekannter Befehl " + a.op);
        Map<String, String> kv = new HashMap<>();
        for (int i = 1; i < tok.length; i++) {
            String t = tok[i];
            int eq = t.indexOf('=');
            if (eq <= 0) throw new IllegalArgumentException("Feld ohne Wert: " + t);
            String k = t.substring(0, eq), v = t.substring(eq + 1);
            if (!erlaubt.contains(k)) throw new IllegalArgumentException("unbekanntes Feld " + k);
            if (kv.containsKey(k)) throw new IllegalArgumentException("Feld doppelt: " + k);
            kv.put(k, v);
        }
        if ("ci_kapazitaet".equals(a.op)) {
            if (!kv.isEmpty()) throw new IllegalArgumentException("ci_kapazitaet nimmt keine Felder");
            return a;
        }
        a.kennung = pflicht(kv, "kennung");
        if (!a.kennung.matches("[A-Za-z0-9._-]{1,64}"))
            throw new IllegalArgumentException("kennung unbrauchbar: " + a.kennung);
        if ("ci_stand".equals(a.op) || "ci_abbrechen".equals(a.op)) return a;

        a.sha = pflicht(kv, "sha");
        if (!a.sha.matches("[0-9a-f]{40}"))
            throw new IllegalArgumentException("sha ist kein 40-stelliger Hex-Wert");
        a.datei = pflicht(kv, "datei");
        if (!a.datei.matches("[A-Za-z0-9._-]{1,64}"))
            throw new IllegalArgumentException("datei unbrauchbar: " + a.datei);
        a.nr = zahl(pflicht(kv, "nr"), "nr");
        a.groesse = zahl(pflicht(kv, "groesse"), "groesse");
        a.sha256 = pflicht(kv, "sha256");
        if (!a.sha256.matches("[0-9a-fA-F]{64}"))
            throw new IllegalArgumentException("sha256 ist kein 64-stelliger Hex-Wert");
        if (a.groesse <= 0) throw new IllegalArgumentException("groesse muss positiv sein");
        String seit = kv.get("seit");
        if (seit != null) {
            if (!seit.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("seit ist kein 40-stelliger Hex-Wert");
            a.seit = seit;
        }
        String voll = kv.get("voll");
        if (voll != null) {
            if ("ja".equals(voll)) a.voll = true;
            else if ("nein".equals(voll)) a.voll = false;
            else throw new IllegalArgumentException("voll muss ja oder nein sein");
        }
        return a;
    }

    private static String pflicht(Map<String, String> kv, String k) {
        String v = kv.get(k);
        if (v == null || v.isEmpty()) throw new IllegalArgumentException("Feld fehlt: " + k);
        return v;
    }

    private static long zahl(String v, String name) {
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " ist keine Zahl");
        }
    }
}
