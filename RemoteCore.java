package com.rjbilal.mayraai;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/* (2026-12-20) Mayra Remote — the owner (developer RJ Bilal) controls his own phone from a friend's WhatsApp / SMS.
   Pure Java (no Android), so the rules can be tested anywhere:
   - nothing happens unless the message starts with "#M <his code>" (or a session is open in that same chat);
   - wrong codes are answered with silence; 3 wrong in an hour = 1 hour lock, 5 wrong in a day = locked until he turns it on
     again on the phone itself;
   - a session lasts 10 minutes in that one chat only, then it closes by itself; "#M Band" closes it at once. */
public final class RemoteCore {
    public static final String DEV_HASH = "f4a550d89caaf386d0d5e6a04ce8d0ff7207c6a7db1b5f21cc0685b81c900954";
    public static final long SESSION_MS = 10 * 60000L;

    public interface Store {
        String get(String k, String d);
        long getL(String k, long d);
        void put(String k, String v);
        void putL(String k, long v);
    }

    public static final class Decision {
        public static final int IGNORE = 0, START = 1, END = 2, CMD = 3;
        public final int kind; public final String command; public final long until;
        Decision(int k, String c, long u) { kind = k; command = c == null ? "" : c; until = u; }
        public String toString() { return new String[]{"IGNORE", "START", "END", "CMD"}[kind] + (command.isEmpty() ? "" : ":" + command); }
    }

    static final Map<String, Long> SESS = new HashMap<>();

    public static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format("%02x", x & 0xff));
            return b.toString();
        } catch (Exception e) { return ""; }
    }

    public static boolean devOk(String pw) { return pw != null && DEV_HASH.equals(sha("mayra-dev-v1:" + pw)); }

    /* (2026-12-21) his right code was refused: WhatsApp / the keyboard had added hidden marks or other digits. Now the text is
       cleaned first: hidden direction marks and zero-width signs go, special spaces become normal spaces, Urdu / Arabic /
       Hindi / Bangla digits become 0-9, and : - . " ' * around the code go. A code saved before this still works. */
    static String clean(String t) {
        if (t == null) return "";
        StringBuilder b = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if ((ch >= '\u200B' && ch <= '\u200F') || (ch >= '\u202A' && ch <= '\u202E') || (ch >= '\u2060' && ch <= '\u2069') || ch == '\uFEFF' || ch == '\u00AD' || ch == '\u061C') { hidden = true; continue; }
            if (ch == '\u00A0' || ch == '\u2007' || ch == '\u202F' || ch == '\u3000' || (ch >= '\u2000' && ch <= '\u200A')) { b.append(' '); continue; }
            if (ch >= '\u0660' && ch <= '\u0669') { b.append((char) ('0' + ch - '\u0660')); digits = true; continue; }
            if (ch >= '\u06F0' && ch <= '\u06F9') { b.append((char) ('0' + ch - '\u06F0')); digits = true; continue; }
            if (ch >= '\u0966' && ch <= '\u096F') { b.append((char) ('0' + ch - '\u0966')); digits = true; continue; }
            if (ch >= '\u09E6' && ch <= '\u09EF') { b.append((char) ('0' + ch - '\u09E6')); digits = true; continue; }
            if (ch == '\uFF03') { b.append('#'); continue; }
            b.append(ch);
        }
        return b.toString();
    }
    static boolean hidden, digits, spaced;   // for the log only (what was cleaned in the last message)
    public static String why = "";   // for the log only: why the last "#M" message was not taken (never the code itself)

    static String norm(String code) {
        String c = clean(code).trim().toLowerCase(Locale.ROOT);
        c = c.replaceAll("^[\\s:;\\-–—.,'\"`*_~=>]+", "").replaceAll("[\\s:;\\-–—.,'\"`*_~!?]+$", "");
        return c;
    }

    /* a code he can remember: at least 6, letters and numbers */
    public static String codeProblem(String code) {
        String c = norm(code);
        if (c.length() < 6) return "Kam Az Kam 6 Huroof";
        if (!c.matches(".*[0-9].*") || !c.matches(".*[a-z\\p{L}].*")) return "Huroof Aur Number Dono Hon";
        if (c.contains(" ")) return "Code Mein Space Na Ho";
        if (c.matches("(?i)(123456|abc123|bilal123|password1|qwerty1)")) return "Ye Code Bohat Aasaan Hai";
        return null;
    }

    public static void setCode(Store st, String code) {
        byte[] r = new byte[16]; new SecureRandom().nextBytes(r);
        StringBuilder salt = new StringBuilder(); for (byte x : r) salt.append(String.format("%02x", x & 0xff));
        st.put("rm_salt", salt.toString());
        st.put("rm_hash", sha("mayra-rm-v1:" + salt + ":" + norm(code)));
        st.put("rm_len", String.valueOf(norm(code).length()));
        unlockAll(st);
        synchronized (SESS) { SESS.clear(); }
    }

    public static boolean hasCode(Store st) { return !st.get("rm_hash", "").isEmpty(); }

    public static boolean codeOk(Store st, String code) {
        String h = st.get("rm_hash", ""), s = st.get("rm_salt", "");
        if (h.isEmpty() || code == null || code.isEmpty()) return false;
        return h.equals(sha("mayra-rm-v1:" + s + ":" + norm(code)));
    }

    public static void unlockAll(Store st) { st.put("rm_fails", ""); st.putL("rm_lockUntil", 0); st.put("rm_hard", ""); }

    static void fail(Store st, long now) {
        StringBuilder keep = new StringBuilder(); int hour = 0, day = 0;
        for (String x : st.get("rm_fails", "").split(",")) {
            if (x.isEmpty()) continue;
            long t; try { t = Long.parseLong(x); } catch (Exception e) { continue; }
            if (now - t > 24L * 3600000) continue;
            day++; if (now - t < 3600000) hour++;
            keep.append(t).append(',');
        }
        keep.append(now); day++; hour++;
        st.put("rm_fails", keep.toString());
        if (day >= 5) st.put("rm_hard", "1");
        else if (hour >= 3) st.putL("rm_lockUntil", now + 3600000);
    }

    public static boolean locked(Store st, long now) { return !st.get("rm_hard", "").isEmpty() || now < st.getL("rm_lockUntil", 0); }

    public static long sessionUntil(String chat, long now) {
        synchronized (SESS) { Long u = SESS.get(chat); if (u == null) return 0; if (u <= now) { SESS.remove(chat); return 0; } return u; }
    }

    public static void endSession(String chat) { synchronized (SESS) { SESS.remove(chat); } }

    static boolean isEnd(String s) { return s.matches("(?is)^(band|bnd|off|stop|end|close|khatam|بند|ختم|بس)\\b.*") || s.matches("(?is)^(band|بند)$"); }

    /* the heart of it: what to do with one incoming message of one chat */
    public static Decision decide(Store st, String chat, String text, long now) {
        if (!"1".equals(st.get("rm_on", "")) || !hasCode(st) || text == null) return new Decision(Decision.IGNORE, null, 0);
        hidden = false; digits = false; spaced = false; why = "";
        String t = clean(text).trim();
        /* (2026-12-21) "#Mcode" without the space: taken only when the code right after "#M" is really his code, so other
           people's hashtags (#music, #mood ...) never count as wrong codes */
        if (t.matches("(?is)^#\\s*m[^\\s:;\\-–—.,=>].*")) {
            String r2 = t.replaceFirst("(?is)^#\\s*m", ""); String f2 = r2.split("\\s+")[0];
            if (codeOk(st, f2)) t = "#M " + r2;
        }
        boolean tagged = t.matches("(?is)^#\\s*m([\\s:;\\-–—.,=>].*|$)");
        long until = sessionUntil(chat, now);
        if (!tagged) {
            if (until > 0) {
                if (isEnd(t)) { endSession(chat); return new Decision(Decision.END, null, 0); }
                return new Decision(Decision.CMD, t, until);
            }
            return new Decision(Decision.IGNORE, null, 0);
        }
        String rest = t.replaceFirst("(?is)^#\\s*m\\s*", "").replaceFirst("^[:;\\-–—.,=>]+\\s*", "").trim();
        String first = rest.isEmpty() ? "" : rest.split("\\s+")[0];
        String after = rest.length() > first.length() ? rest.substring(first.length()).trim() : "";
        /* (2026-12-21) the keyboard split his code with a space ("Mayra" + the rest, 5 letters of 17): the first 1..6 words are
           also tried joined together; whatever follows is his question */
        if (!codeOk(st, first)) {
            String[] w = rest.split("\\s+"); StringBuilder j = new StringBuilder();
            for (int k = 0; k < w.length && k < 6; k++) {
                j.append(w[k]);
                if (k > 0 && codeOk(st, j.toString())) {
                    first = j.toString(); StringBuilder af = new StringBuilder();
                    for (int q = k + 1; q < w.length; q++) af.append(af.length() > 0 ? " " : "").append(w[q]);
                    after = af.toString(); spaced = true; break;
                }
            }
        }
        if (until > 0) {
            if (isEnd(rest)) { endSession(chat); return new Decision(Decision.END, null, 0); }
            if (codeOk(st, first)) return after.isEmpty() ? new Decision(Decision.START, null, until) : new Decision(Decision.CMD, after, until);
            return new Decision(Decision.CMD, rest, until);
        }
        if (locked(st, now)) {
            boolean ok = codeOk(st, first); if (!ok) fail(st, now);
            why = !st.get("rm_hard", "").isEmpty() ? "remote is locked after 5 wrong codes today — open the golden card and tap Dobara Chalu Karo"
                : "remote is locked for 1 hour after 3 wrong codes" + (ok ? " (this code was right)" : "") + " — or tap Dobara Chalu Karo in the golden card";
            return new Decision(Decision.IGNORE, null, 0);
        }   // still counted, still silent
        if (codeOk(st, first)) {
            long u = now + SESSION_MS;
            synchronized (SESS) { SESS.put(chat, u); }
            st.put("rm_fails", "");
            return new Decision(Decision.START, after, u);
        }
        fail(st, now);
        String want = st.get("rm_len", "");
        why = "wrong code (" + norm(first).length() + " letters" + (rest.split("\\s+").length > 1 ? ", " + rest.split("\\s+").length + " words after #M" : "") + (want.isEmpty() ? "" : ", the saved code has " + want) + (hidden ? "; hidden marks were removed" : "") + (digits ? "; Urdu/Hindi digits were changed to 0-9" : "") + ")";
        return new Decision(Decision.IGNORE, null, 0);
    }

    /* never pass on one-time codes or passwords, whoever asks */
    public static String maskSecrets(String s) {
        if (s == null) return "";
        if (s.matches("(?is).*(otp|one.?time|verification|verify|code|pin|password|passcode|کوڈ|پاس ?ورڈ|रमज़|कोड|কোড|رمز|تحقق).*") && s.matches("(?s).*\\d[\\d\\- ]{2,}\\d.*"))
            return s.replaceAll("\\d", "•") + " [code chhupa diya]";
        return s;
    }
}
