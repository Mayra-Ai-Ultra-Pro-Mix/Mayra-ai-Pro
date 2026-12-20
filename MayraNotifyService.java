package com.rjbilal.mayraai;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.speech.tts.TextToSpeech;
import android.telecom.TelecomManager;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/*
 * Mayra "Call & message alerts".
 * Android runs this listener itself (the app can be closed). When a call or a message arrives in
 * WhatsApp / WhatsApp Business / Messenger / Instagram / Snapchat / Telegram / IMO / SMS / the phone dialer
 * (or any app that marks its notification as a call or a message), Mayra says who it is:
 *   - if the app is open and Mayra is in a live talk, the event goes to the page and Mayra says it herself;
 *   - otherwise a fresh sentence is written by Gemini and spoken in Mayra's chosen Gemini voice
 *     (if the internet or the quota fails: the phone's own voice, with a varied sentence made here).
 * Answer / decline / reply use the buttons that the other app put on its own notification
 * (for SIM calls: the phone's call service). Nothing runs while the switch in the side menu is off.
 */
public class MayraNotifyService extends NotificationListenerService {

    static final String PREFS = "mayra_notify";
    static volatile MayraNotifyService inst;

    /* recent events that can still be answered / declined / replied to */
    static final LinkedHashMap<Integer, Ev> EVENTS = new LinkedHashMap<>();
    static int seq = 0;

    static class Ev {
        int id; String key; String pkg; String app; String who; String group; String text; boolean call; long t;
        PendingIntent answer, decline, reply; RemoteInput[] replyInputs;
        JSONObject json() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id); o.put("app", app); o.put("pkg", pkg); o.put("who", who); o.put("group", group == null ? "" : group);
                o.put("text", text == null ? "" : text); o.put("kind", call ? "call" : "message");
                o.put("canAnswer", call && (answer != null || isDialer(pkg))); o.put("canDecline", call && (decline != null || isDialer(pkg)));
                o.put("canReply", reply != null); o.put("repeat", repeats(this)); o.put("t", t);
            } catch (Exception ignored) {}
            return o;
        }
    }

    static final String[] KNOWN = {
        "com.whatsapp", "com.whatsapp.w4b", "com.facebook.orca", "com.facebook.mlite", "com.facebook.katana", "com.facebook.lite",
        "com.instagram.android", "com.instagram.lite", "com.snapchat.android", "org.telegram.messenger", "org.telegram.messenger.web",
        "org.thunderdog.challegram", "com.imo.android.imoim", "com.imo.android.imous", "com.viber.voip", "com.skype.raider",
        "com.microsoft.teams", "com.discord", "jp.naver.line.android", "com.google.android.apps.tachyon", "us.zoom.videomeetings",
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.twitter.android", "com.google.android.apps.messaging",
        "com.samsung.android.messaging", "com.android.mms", "com.android.messaging", "com.google.android.dialer", "com.android.dialer",
        "com.samsung.android.incallui", "com.android.incallui", "com.android.server.telecom", "com.android.phone",
        "com.google.android.gm", "com.botim.paltalk", "im.thebot.messenger", "com.tencent.mm", "com.kakao.talk", "com.vivo.incallui",
        "com.coloros.incallui", "com.oplus.incallui", "com.miui.voip", "com.android.contacts", "com.transsion.phone", "com.hihonor.contacts"
    };
    static boolean known(String p) { for (String k : KNOWN) if (k.equals(p)) return true; return false; }
    static boolean isDialer(String p) {
        return p != null && (p.contains("dialer") || p.contains("incallui") || p.contains("telecom") || p.equals("com.android.phone") || p.equals("com.miui.voip") || p.equals("com.android.contacts") || p.equals("com.transsion.phone") || p.equals("com.hihonor.contacts"));
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Long> seen = new HashMap<>();
    static final Map<String, ArrayList<Long>> CALLS = new HashMap<>();
    private TextToSpeech tts; private boolean ttsReady = false;
    private volatile AudioTrack track;
    private final Random rnd = new Random();

    @Override public void onListenerConnected() { inst = this; }
    @Override public void onListenerDisconnected() { if (inst == this) inst = null; }
    @Override public void onDestroy() { if (inst == this) inst = null; try { if (tts != null) tts.shutdown(); } catch (Exception ignored) {} super.onDestroy(); }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try { ping(sbn); } catch (Throwable ignored) {}
        // (2026-12-20) Mayra Remote first: its messages are never spoken aloud or listed
        try { if (MayraRemote.onPosted(this, sbn)) return; } catch (Throwable ignored) {}
        try { handle(sbn); } catch (Throwable ignored) {}
    }

    /* (2026-12-07) any app's notification that may make a sound: tell the page at once, so a beep that reaches the mic
       while Mayra speaks does not stop her. Silent updates (ongoing, progress, "alert only once" repeats) are skipped. */
    private final java.util.Set<String> pinged = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private void ping(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName(); if (pkg == null || pkg.equals(getPackageName())) return;
        Notification n = sbn.getNotification(); if (n == null) return;
        if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0 && !Notification.CATEGORY_CALL.equals(n.category)) return;
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        String key = sbn.getKey();
        boolean seen = key != null && !pinged.add(key);
        if (pinged.size() > 300) pinged.clear();
        if (seen && (n.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0) return;
        // a silent notification (low importance: VPN speed, music, downloads…) makes no sound: no need to hold the mic
        try {
            if (Build.VERSION.SDK_INT >= 26 && key != null) {
                Ranking rk = new Ranking();
                RankingMap rm = getCurrentRanking();
                if (rm != null && rm.getRanking(key, rk) && rk.getImportance() < android.app.NotificationManager.IMPORTANCE_DEFAULT) return;
            }
        } catch (Throwable ignored) {}
        try { fxFire(pkg, n); } catch (Throwable ignored) {}
        try { JSONObject o = new JSONObject(); o.put("pkg", pkg); MayraNotifyPlugin.ping(o); } catch (Throwable ignored) {}
    }

    /* (2026-12-08) Notification Effect: its own ON/OFF, independent of Mayra's call & message alerts.
       The light is drawn by the Accessibility service (reached by reflection so a build without it still compiles). */
    private static long fxLast = 0;
    private void fxFire(String pkg, Notification n) throws Exception {
        SharedPreferences fx = getSharedPreferences("mayra_fx", 0);
        if (!fx.getBoolean("on", false)) return;
        long now = System.currentTimeMillis();
        if (now - fxLast < 1200) return;   // a burst of updates = one light
        fxLast = now;
        String label = "";
        try {
            CharSequence app = getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0));
            CharSequence who = n.extras != null ? n.extras.getCharSequence(Notification.EXTRA_TITLE) : null;
            label = (app == null ? "" : app.toString()) + (who != null && who.length() > 0 ? " · " + who : "");
        } catch (Throwable ignored) {}
        Class<?> c = Class.forName(MayraNotifyService.class.getPackage().getName() + ".MayraAccessService");
        c.getMethod("edgeFx", android.content.Context.class, String.class, String.class).invoke(null, this, pkg, label);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        try {
            synchronized (EVENTS) {
                Iterator<Map.Entry<Integer, Ev>> it = EVENTS.entrySet().iterator();
                while (it.hasNext()) { Ev e = it.next().getValue(); if (e.call && sbn.getKey().equals(e.key)) { it.remove(); stopVoiceIfCall(); } }
            }
        } catch (Throwable ignored) {}
    }

    /* (2026-12-06) the last notifications of ANY app (kept only in memory, never sent anywhere), so Mayra can say
       which app or site a notification just came from when he asks */
    static final java.util.LinkedList<JSONObject> ALL = new java.util.LinkedList<>();
    static JSONArray allRecent() { JSONArray a = new JSONArray(); synchronized (ALL) { for (JSONObject o : ALL) a.put(o); } return a; }
    private void logAny(StatusBarNotification sbn) {
        try {
            String pkg = sbn.getPackageName(); if (pkg == null || pkg.equals(getPackageName())) return;
            Notification n = sbn.getNotification(); if (n == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
            if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0 && !Notification.CATEGORY_CALL.equals(n.category)) return;
            Bundle x = n.extras; if (x == null) return;
            String title = cs(x.getCharSequence(Notification.EXTRA_TITLE)), text = cs(x.getCharSequence(Notification.EXTRA_TEXT));
            if (title.isEmpty() && text.isEmpty()) return;
            JSONObject o = new JSONObject();
            o.put("app", appLabel(pkg)); o.put("pkg", pkg); o.put("title", title.length() > 80 ? title.substring(0, 80) : title);
            o.put("text", text.length() > 160 ? text.substring(0, 160) : text); o.put("t", System.currentTimeMillis());
            synchronized (ALL) {
                Iterator<JSONObject> it = ALL.iterator();   // the same notification updated again: keep only the newest
                while (it.hasNext()) { JSONObject y = it.next(); if (pkg.equals(y.optString("pkg")) && title.equals(y.optString("title"))) it.remove(); }
                ALL.addFirst(o); while (ALL.size() > 30) ALL.removeLast();
            }
        } catch (Throwable ignored) {}
    }

    private void handle(StatusBarNotification sbn) {
        logAny(sbn);
        SharedPreferences sp = prefs(this);
        if (!sp.getBoolean("on", false)) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        Bundle x = n.extras; if (x == null) x = new Bundle();
        String cat = n.category == null ? "" : n.category;

        PendingIntent ans = null, dec = null, rep = null; RemoteInput[] ris = null;
        if (n.actions != null) for (Notification.Action a : n.actions) {
            if (a == null) continue;
            String t = a.title == null ? "" : a.title.toString().toLowerCase(Locale.ROOT);
            RemoteInput[] r = a.getRemoteInputs();
            if (r != null && r.length > 0 && rep == null) { rep = a.actionIntent; ris = r; continue; }
            if (t.matches(".*(answer|accept|pick ?up|join|جواب|قبول|उठा|उत्तर|গ্রহণ|উত্তর|رد على|قبول|ریسیو).*")) { if (ans == null) ans = a.actionIntent; }
            else if (t.matches(".*(decline|reject|dismiss|hang ?up|end call|ignore|cancel|کاٹ|مسترد|रद्द|अस्वीकार|প্রত্যাখ্যান|رفض|إنهاء|بند).*")) { if (dec == null) dec = a.actionIntent; }
        }

        String title = cs(x.getCharSequence(Notification.EXTRA_TITLE));
        String text = cs(x.getCharSequence(Notification.EXTRA_TEXT));
        String big = cs(x.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String conv = cs(x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        String sender = null; long msgTime = 0;
        try {
            Parcelable[] msgs = x.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (msgs != null && msgs.length > 0 && msgs[msgs.length - 1] instanceof Bundle) {
                Bundle m = (Bundle) msgs[msgs.length - 1];
                String mt = cs(m.getCharSequence("text")); if (!mt.isEmpty()) text = mt;
                String ms = cs(m.getCharSequence("sender")); if (!ms.isEmpty()) sender = ms;
                msgTime = m.getLong("time", 0);
            }
        } catch (Throwable ignored) {}
        if (text.isEmpty() && !big.isEmpty()) text = big;

        String low = (title + " " + text).toLowerCase(Locale.ROOT);
        boolean callish = Notification.CATEGORY_CALL.equals(cat) || low.matches(".*(incoming (voice |video )?call|is calling|calling you|calling…|calling\\.\\.\\.|ringing|video call|voice call|incoming call|آنے والی کال|کال آ رہی|इनकमिंग|কল আসছে|مكالمة واردة).*");
        boolean isCall = callish && (ans != null || isDialer(pkg)) && !low.matches(".*(missed|ongoing|on call|call ended|مسڈ|छूटी|মিসড|فائتة).*");
        boolean isMsg = !isCall && (Notification.CATEGORY_MESSAGE.equals(cat) || x.containsKey(Notification.EXTRA_MESSAGES) || rep != null || known(pkg));
        if (!isCall && !isMsg) return;
        if (!isCall && (sbn.isOngoing() || Notification.CATEGORY_SERVICE.equals(cat) || Notification.CATEGORY_PROGRESS.equals(cat))) return;
        if (isMsg && !known(pkg) && !Notification.CATEGORY_MESSAGE.equals(cat) && !x.containsKey(Notification.EXTRA_MESSAGES)) return;
        if (isMsg && !sp.getBoolean("msgs", true)) return;

        String who = sender != null ? sender : title;
        String group = null;
        if (!conv.isEmpty() && !conv.equals(who)) group = conv;
        if (who == null || who.trim().isEmpty()) who = "";
        if (isMsg && who.isEmpty() && text.toLowerCase(Locale.ROOT).matches(".*(new message|messages from|checking for|نئے پیغام|नए संदेश).*")) return;
        if (isMsg && text.isEmpty()) return;

        String dk = pkg + "|" + who + "|" + (isCall ? "call" : text);
        long now = System.currentTimeMillis();
        // (2026-12-07) a message is told ONCE. WhatsApp re-posts the older notifications (same last message) when a new
        // message from someone else comes, and again later: those are not new, so they are not told again.
        // Only a NEW message (new text) from that person is told. Calls: once per ring (25 s).
        if (!isCall && msgTime > 0 && now - msgTime > 3 * 60000) return;     // the newest message in it is old: a re-post
        Long last = seen.get(dk);
        if (last != null && now - last < (isCall ? 25000 : 24L * 3600000)) return;
        seen.put(dk, now);
        if (seen.size() > 600) {   // forget only what is older than a day
            long cut = now - 24L * 3600000;
            java.util.Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator();
            while (it.hasNext()) { if (it.next().getValue() < cut) it.remove(); }
            if (seen.size() > 900) seen.clear();
        }

        Ev e = new Ev();
        e.id = ++seq; e.key = sbn.getKey(); e.pkg = pkg; e.app = appLabel(pkg); e.who = who; e.group = group;
        e.text = text.length() > 400 ? text.substring(0, 400) : text; e.call = isCall; e.t = now;
        e.answer = ans; e.decline = dec; e.reply = rep; e.replyInputs = ris;
        synchronized (EVENTS) {
            EVENTS.put(e.id, e);
            while (EVENTS.size() > 25) { Integer k = EVENTS.keySet().iterator().next(); EVENTS.remove(k); }
        }
        if (isCall) {
            String ck = pkg + "|" + who;
            ArrayList<Long> l = CALLS.get(ck); if (l == null) { l = new ArrayList<>(); CALLS.put(ck, l); }
            l.add(now); while (!l.isEmpty() && now - l.get(0) > 15 * 60000) l.remove(0);
        }

        /* Mayra is talking live in the app: she says it herself */
        boolean pageLive = sp.getBoolean("live", false) && now - sp.getLong("liveAt", 0) < 20000;
        boolean emitted = MayraNotifyPlugin.emit(e.json());
        if (pageLive && emitted) return;

        /* silent / vibrate mode, or the phone is already in a call: no voice */
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            if (am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) return;
            int mode = am.getMode();
            if (!isCall && (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION)) return;
        }
        if (!isCall && quietHour(sp)) return;
        final Ev fe = e;
        worker.execute(() -> speakEvent(fe));
    }

    static int repeats(Ev e) {
        if (!e.call) return 0;
        ArrayList<Long> l = CALLS.get(e.pkg + "|" + e.who);
        return l == null ? 1 : l.size();
    }

    private boolean quietHour(SharedPreferences sp) {
        if (!sp.getBoolean("nightQuiet", true)) return false;
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return h >= 0 && h < 6;
    }

    private String appLabel(String pkg) {
        switch (pkg) {
            case "com.whatsapp": return "WhatsApp";
            case "com.whatsapp.w4b": return "WhatsApp Business";
            case "com.facebook.orca": case "com.facebook.mlite": return "Messenger";
            case "com.instagram.android": case "com.instagram.lite": return "Instagram";
            case "com.snapchat.android": return "Snapchat";
            case "org.telegram.messenger": case "org.telegram.messenger.web": case "org.thunderdog.challegram": return "Telegram";
            case "com.imo.android.imoim": case "com.imo.android.imous": return "IMO";
            case "com.google.android.apps.messaging": case "com.samsung.android.messaging": case "com.android.mms": case "com.android.messaging": return "SMS";
        }
        if (isDialer(pkg)) return "phone";
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return String.valueOf(pm.getApplicationLabel(ai));
        } catch (Exception ex) { return pkg; }
    }

    static String cs(CharSequence c) { return c == null ? "" : c.toString().trim(); }

    /* ---------------- actions (from the page, or from Mayra's tool) ---------------- */

    static Ev pick(int id, boolean wantCall) {
        synchronized (EVENTS) {
            if (id > 0 && EVENTS.containsKey(id)) return EVENTS.get(id);
            Ev best = null;
            for (Ev e : EVENTS.values()) if (!wantCall || e.call) best = e;
            return best;
        }
    }

    static JSONObject act(Context c, int id, String action, String text) {
        JSONObject r = new JSONObject();
        try {
            boolean wantCall = "answer".equals(action) || "decline".equals(action);
            Ev e = pick(id, wantCall);
            if (e == null) { r.put("ok", false); r.put("error", "nothing to " + action); return r; }
            r.put("who", e.who); r.put("app", e.app);
            if (inst != null) inst.stopVoice();
            if ("answer".equals(action)) {
                if (e.answer != null) { e.answer.send(); r.put("ok", true); return r; }
                if (Build.VERSION.SDK_INT >= 26) {
                    TelecomManager tm = (TelecomManager) c.getSystemService(Context.TELECOM_SERVICE);
                    if (tm != null && c.checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) { tm.acceptRingingCall(); r.put("ok", true); return r; }
                    r.put("ok", false); r.put("error", "allow 'answer calls' for Mayra in the side menu"); return r;
                }
                r.put("ok", false); r.put("error", "this call cannot be answered from Mayra on this phone"); return r;
            }
            if ("decline".equals(action)) {
                if (e.decline != null) { e.decline.send(); r.put("ok", true); return r; }
                if (Build.VERSION.SDK_INT >= 28) {
                    TelecomManager tm = (TelecomManager) c.getSystemService(Context.TELECOM_SERVICE);
                    if (tm != null && c.checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) { boolean ok = tm.endCall(); r.put("ok", ok); return r; }
                    r.put("ok", false); r.put("error", "allow 'answer calls' for Mayra in the side menu"); return r;
                }
                r.put("ok", false); r.put("error", "this call cannot be declined from Mayra on this phone"); return r;
            }
            if ("reply".equals(action)) {
                if (e.reply == null || e.replyInputs == null) { r.put("ok", false); r.put("error", e.app + " gave no reply button for this"); return r; }
                Intent in = new Intent(); Bundle b = new Bundle();
                for (RemoteInput ri : e.replyInputs) b.putCharSequence(ri.getResultKey(), text == null ? "" : text);
                RemoteInput.addResultsToIntent(e.replyInputs, in, b);
                e.reply.send(c, 0, in);
                r.put("ok", true); return r;
            }
            r.put("ok", false); r.put("error", "unknown action");
        } catch (Exception ex) {
            try { r.put("ok", false); r.put("error", String.valueOf(ex.getMessage())); } catch (Exception ignored) {}
        }
        return r;
    }

    static JSONArray recent() {
        JSONArray a = new JSONArray();
        synchronized (EVENTS) { for (Ev e : EVENTS.values()) a.put(e.json()); }
        return a;
    }

    /* ---------------- speaking when Mayra is not in a live talk ---------------- */

    private void speakEvent(Ev e) {
        try {
            if (System.currentTimeMillis() - e.t > (e.call ? 30000 : 45000)) return;
            synchronized (EVENTS) { if (e.call && !EVENTS.containsKey(e.id)) return; }
            SharedPreferences sp = prefs(this);
            String key = sp.getString("key", "");
            String lang = sp.getString("lang", "ur");
            String line = null;
            if (!key.isEmpty()) line = writeLine(key, e, sp);
            if (line == null) for (String k2 : backupKeys(sp)) { line = writeLine(k2, e, sp); if (line != null) break; }   // (2026-12-07) her own key may be used up for today
            if (line == null || line.trim().isEmpty()) line = localLine(e, lang, sp.getString("uname", ""));
            if (e.call) { synchronized (EVENTS) { if (!EVENTS.containsKey(e.id)) return; } }
            boolean spoken = false;
            if (!key.isEmpty() && sp.getBoolean("geminiVoice", true)) spoken = geminiSpeak(key, line, sp.getString("voice", "Leda"), sp);
            if (!spoken && sp.getBoolean("geminiVoice", true)) for (String k2 : backupKeys(sp)) { spoken = geminiSpeak(k2, line, sp.getString("voice", "Leda"), sp); if (spoken) break; }
            // (2026-12-08) Google's per-minute limit for her voice is small: wait a little and try once more before the phone's own voice
            if (!spoken && sp.getBoolean("geminiVoice", true) && lastCode == 429 && System.currentTimeMillis() - e.t < (e.call ? 12000 : 30000)) {
                try { Thread.sleep(e.call ? 4000 : 16000); } catch (InterruptedException ignored) {}
                if (e.call) { synchronized (EVENTS) { if (!EVENTS.containsKey(e.id)) return; } }
                java.util.List<String> all = new java.util.ArrayList<>(); if (!key.isEmpty()) all.add(key); all.addAll(backupKeys(sp));
                for (String k3 : all) { spoken = geminiSpeak(k3, line, sp.getString("voice", "Leda"), sp); if (spoken) break; }
            }
            sp.edit().putString("voiceLast", (spoken ? "Mayra voice" : "phone voice (last Google answer " + lastCode + ")") + " at " + System.currentTimeMillis()).apply();
            if (!spoken) phoneSpeak(line, lang);
        } catch (Throwable ignored) {}
    }

    private String langName(String l) {
        switch (l) {
            case "hi": return "Hindi (everyday Hindustani)";
            case "bn": return "Bangla";
            case "ne": return "Nepali";
            case "ar": return "Arabic";
            case "en": return "English";
            default: return "natural Pakistani Urdu (Urdu script)";
        }
    }

    private String writeLine(String key, Ev e, SharedPreferences sp) {
        try {
            int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            String tod = h < 5 ? "late night" : h < 12 ? "morning" : h < 17 ? "afternoon" : h < 21 ? "evening" : "night";
            String uname = sp.getString("uname", "");
            int rep = repeats(e);
            StringBuilder ctx = new StringBuilder();
            ctx.append(e.call ? "Incoming " + ("phone".equals(e.app) ? "phone (SIM) call" : e.app + " call") : "New " + e.app + " message")
               .append(" from \"").append(e.who.isEmpty() ? "an unknown number" : e.who).append("\"");
            if (e.group != null) ctx.append(" in the group \"").append(e.group).append("\"");
            if (!e.call && isStatusReact(e.text)) ctx.append(". This is NOT a message: \"").append(e.who == null ? "someone" : e.who).append("\" liked (reacted to) his WhatsApp status. Say exactly that, like: <name> ne aapka WhatsApp status like kiya hai");
            else if (!e.call && e.text != null && !e.text.isEmpty()) ctx.append(". Message: \"").append(e.text.length() > 220 ? e.text.substring(0, 220) : e.text).append("\"");
            if (rep >= 2) ctx.append(". This person has called ").append(rep).append(" times in the last few minutes");
            ctx.append(". Time of day: ").append(tod).append(".");
            String prompt = "You are Mayra, a warm, lively female AI companion on " + (uname.isEmpty() ? "his" : uname + "'s") + " phone. " +
                "Write ONE short spoken line (at most 20 words) in " + langName(sp.getString("lang", "ur")) + " to tell him about this: " + ctx +
                " Say who it is naturally (a phone number: say it digit by digit, or just 'an unknown number'). " +
                (e.call ? "Ask, in your own way, whether he wants to pick it up. " : "Give the gist of the message in a few words (do not read a long message word by word); for a short message you may say it. ") +
                (rep >= 2 ? "Since it is repeated, gently say it might be important. " : "") +
                "Fresh wording every time, warm and real like a person, never a fixed formula, no emojis, no quotes, no name of the app if it is a normal phone call. Output only the line.";
            JSONObject body = new JSONObject();
            JSONArray contents = new JSONArray();
            JSONObject c = new JSONObject(); JSONArray parts = new JSONArray(); JSONObject p = new JSONObject();
            p.put("text", prompt); parts.put(p); c.put("parts", parts); contents.put(c); body.put("contents", contents);
            JSONObject gc = new JSONObject(); gc.put("temperature", 1.1); gc.put("maxOutputTokens", 80);
            JSONObject th = new JSONObject(); th.put("thinkingBudget", 0); gc.put("thinkingConfig", th);
            body.put("generationConfig", gc);
            String[] models = {sp.getString("textModel", ""), "gemini-flash-lite-latest", "gemini-flash-latest", "gemini-2.5-flash-lite", "gemini-2.5-flash"};
            for (String m : models) {
                if (m == null || m.isEmpty()) continue;
                JSONObject res = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 4500);
                if (res == null) continue;
                String t = firstText(res);
                if (t != null && !t.trim().isEmpty()) {
                    sp.edit().putString("textModel", m).apply();
                    return t.replace("\"", "").replace("*", "").trim();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private boolean geminiSpeak(String key, String line, String voice, SharedPreferences sp) {
        try {
            JSONObject body = new JSONObject();
            JSONArray contents = new JSONArray(); JSONObject c = new JSONObject(); JSONArray parts = new JSONArray(); JSONObject p = new JSONObject();
            p.put("text", "Say this warmly and naturally, like a caring friend speaking softly: " + line);
            parts.put(p); c.put("parts", parts); contents.put(c); body.put("contents", contents);
            JSONObject gc = new JSONObject(); JSONArray mod = new JSONArray(); mod.put("AUDIO"); gc.put("responseModalities", mod);
            JSONObject spc = new JSONObject(); JSONObject vc = new JSONObject(); JSONObject pv = new JSONObject();
            pv.put("voiceName", voice == null || voice.isEmpty() ? "Leda" : voice); vc.put("prebuiltVoiceConfig", pv); spc.put("voiceConfig", vc);
            gc.put("speechConfig", spc); body.put("generationConfig", gc);
            // each voice model has its own free limit, so a "429" on one still lets the next one try (2026-12-08)
            String[] models = {sp.getString("ttsModel", ""), "gemini-2.5-flash-preview-tts", "gemini-3.1-flash-tts-preview", "gemini-2.5-flash-tts", "gemini-flash-tts-latest"};
            java.util.HashSet<String> tried = new java.util.HashSet<>(); int worst = 0;
            for (String m : models) {
                if (m == null || m.isEmpty() || !tried.add(m)) continue;
                JSONObject res = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 14000);
                if (res == null) { if (lastCode == 429) worst = 429; sp.edit().putString("ttsErr", m + " -> HTTP " + lastCode + " at " + System.currentTimeMillis()).apply(); if (lastCode == 400 || lastCode == 403) break; continue; }
                String b64 = firstAudio(res);
                if (b64 == null) continue;
                sp.edit().putString("ttsModel", m).apply();
                byte[] pcm = Base64.decode(b64, Base64.DEFAULT);
                return playPcm(pcm, 24000);
            }
            if (worst == 429) lastCode = 429;
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean playPcm(byte[] pcm, int rate) {
        try {
            stopVoice();
            AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.length).build();
            t.write(pcm, 0, pcm.length);
            track = t;
            t.play();
            long ms = (long) (pcm.length / 2.0 / rate * 1000) + 300;
            Thread.sleep(Math.min(ms, 15000));
            if (track == t) { try { t.stop(); } catch (Exception ignored) {} t.release(); track = null; }
            return true;
        } catch (Throwable ex) { return false; }
    }

    void stopVoice() {
        AudioTrack t = track; track = null;
        if (t != null) { try { t.stop(); } catch (Exception ignored) {} try { t.release(); } catch (Exception ignored) {} }
        try { if (tts != null) tts.stop(); } catch (Exception ignored) {}
    }
    private void stopVoiceIfCall() { stopVoice(); }

    private void phoneSpeak(final String line, final String lang) {
        try {
            if (tts == null) {
                final Object lock = new Object();
                tts = new TextToSpeech(getApplicationContext(), st -> { ttsReady = st == TextToSpeech.SUCCESS; synchronized (lock) { lock.notifyAll(); } });
                synchronized (lock) { lock.wait(3000); }
            }
            if (!ttsReady) return;
            Locale loc = "hi".equals(lang) ? new Locale("hi", "IN") : "bn".equals(lang) ? new Locale("bn", "BD") : "ne".equals(lang) ? new Locale("ne", "NP")
                : "ar".equals(lang) ? new Locale("ar") : "en".equals(lang) ? Locale.US : new Locale("ur", "PK");
            int ok = tts.setLanguage(loc);
            if (ok < 0 && "ur".equals(lang)) { loc = new Locale("hi", "IN"); tts.setLanguage(loc); }
            // (2026-12-07) only when her Gemini voice cannot be reached: pick the most natural installed voice for this
            // language (the "network" / high-quality ones sound far less robotic), and a natural pitch
            try {
                android.speech.tts.Voice best = null; int bs = -1;
                java.util.Set<android.speech.tts.Voice> vs = tts.getVoices();
                if (vs != null) for (android.speech.tts.Voice v : vs) {
                    if (v.getLocale() == null || !v.getLocale().getLanguage().equals(loc.getLanguage())) continue;
                    if (v.getFeatures() != null && v.getFeatures().contains("notInstalled")) continue;
                    int sc = v.getQuality() + (v.isNetworkConnectionRequired() ? 150 : 0) - v.getLatency();
                    if (sc > bs) { bs = sc; best = v; }
                }
                if (best != null) tts.setVoice(best);
            } catch (Throwable ignored) {}
            tts.setSpeechRate(0.95f); tts.setPitch(1.0f);
            tts.speak(line, TextToSpeech.QUEUE_FLUSH, null, "mayra-alert");
        } catch (Throwable ignored) {}
    }

    /* varied lines made here, only when Gemini cannot be reached */
    /* (2026-12-07) "X liked / reacted to your status" is not a message */
    static boolean isStatusReact(String t) {
        if (t == null) return false;
        String x = t.toLowerCase();
        return x.matches("(?s).*(liked your status|reacted .{0,20}to your status|to your status|your status update|نے آپ کا (اسٹیٹس|سٹیٹس)|آپ کے (اسٹیٹس|سٹیٹس)|स्टेटस को पसंद|আপনার স্ট্যাটাস).*");
    }

    private String localLine(Ev e, String lang, String uname) {
        String who = e.who == null || e.who.isEmpty() ? null : e.who;
        if (!e.call && isStatusReact(e.text)) {
            boolean en0 = "en".equals(lang) || "bn".equals(lang) || "ne".equals(lang) || "ar".equals(lang);
            String w = who == null ? (en0 ? "Someone" : "کسی") : who;
            if (en0) return (uname.isEmpty() ? "" : uname + ", ") + w + " liked your WhatsApp status.";
            if ("hi".equals(lang)) return (uname.isEmpty() ? "" : uname + ", ") + w + " ने आपका व्हाट्सएप स्टेटस लाइक किया है।";
            return (uname.isEmpty() ? "" : uname + "، ") + w + " نے آپ کا واٹس ایپ اسٹیٹس لائک کیا ہے۔";
        }
        boolean en = "en".equals(lang) || "bn".equals(lang) || "ne".equals(lang) || "ar".equals(lang);
        boolean hi = "hi".equals(lang);
        String app = "phone".equals(e.app) ? "" : e.app;
        int rep = repeats(e);
        if (en) {
            String[] open = {"Hey", "Listen", "Psst", "Look"};
            String o = open[rnd.nextInt(open.length)] + (uname.isEmpty() ? "" : " " + uname) + ", ";
            if (e.call) {
                String[] a = {(who == null ? "someone" : who) + " is calling you" + (app.isEmpty() ? "" : " on " + app),
                              "there's a call from " + (who == null ? "an unknown number" : who) + (app.isEmpty() ? "" : " on " + app),
                              (who == null ? "an unknown number" : who) + (app.isEmpty() ? " is ringing" : " is ringing on " + app)};
                String[] q = {" — want to pick up?", ". Shall I answer it?", ". Pick up or let it go?"};
                return o + a[rnd.nextInt(a.length)] + (rep >= 2 ? ", again — might be important" : "") + q[rnd.nextInt(q.length)];
            }
            String[] m = {"a message from " + who + (app.isEmpty() ? "" : " on " + app), who + " just texted you" + (app.isEmpty() ? "" : " on " + app), "new " + (app.isEmpty() ? "" : app + " ") + "message, from " + who};
            return o + m[rnd.nextInt(m.length)] + (e.text != null && e.text.length() <= 60 ? ": " + e.text : ".");
        }
        String w = who == null ? (hi ? "किसी अनजान नंबर" : "کسی انجان نمبر") : who;
        if (hi) {
            String[] o = {"सुनो", "अरे", "सुनिए", "देखो"};
            String op = o[rnd.nextInt(o.length)] + (uname.isEmpty() ? "" : " " + uname) + ", ";
            if (e.call) {
                String[] a = {w + " की कॉल आ रही है" + (app.isEmpty() ? "" : ", " + app + " पर"), w + " आपको कॉल कर रहे हैं" + (app.isEmpty() ? "" : " " + app + " पर"), app.isEmpty() ? w + " की कॉल है" : app + " पर " + w + " की कॉल है"};
                String[] q = {"। उठा लूँ?", "। बात करनी है?", "। उठाऊँ या रहने दूँ?"};
                return op + a[rnd.nextInt(a.length)] + (rep >= 2 ? ", फिर से, शायद ज़रूरी है" : "") + q[rnd.nextInt(q.length)];
            }
            String[] m = {w + " का मैसेज आया है" + (app.isEmpty() ? "" : " " + app + " पर"), (app.isEmpty() ? "" : app + " पर ") + w + " ने कुछ लिखा है"};
            return op + m[rnd.nextInt(m.length)] + (e.text != null && e.text.length() <= 60 ? ": " + e.text : "।");
        }
        String[] o = {"سنو", "ارے سنو", "سنیں", "دیکھو"};
        String op = o[rnd.nextInt(o.length)] + (uname.isEmpty() ? "" : " " + uname) + "، ";
        if (e.call) {
            String[] a = {w + " کی کال آ رہی ہے" + (app.isEmpty() ? "" : "، " + app + " پر"), w + " آپ کو کال کر رہے ہیں" + (app.isEmpty() ? "" : " " + app + " پر"), app.isEmpty() ? w + " کی کال ہے" : app + " پر " + w + " کی کال ہے"};
            String[] q = {"۔ اٹھا لوں؟", "۔ بات کرنی ہے؟", "۔ اٹھاؤں یا رہنے دوں؟", "، کیا کہتے ہو؟"};
            return op + a[rnd.nextInt(a.length)] + (rep >= 2 ? "، دوبارہ، شاید کوئی ضروری بات ہے" : "") + q[rnd.nextInt(q.length)];
        }
        String[] m = {w + " کا میسج آیا ہے" + (app.isEmpty() ? "" : " " + app + " پر"), (app.isEmpty() ? "" : app + " پر ") + w + " نے کچھ لکھا ہے", w + " نے یاد کیا ہے" + (app.isEmpty() ? "" : "، " + app + " پر")};
        return op + m[rnd.nextInt(m.length)] + (e.text != null && e.text.length() <= 60 ? ": " + e.text : "۔");
    }

    /* ---------------- small HTTP helpers ---------------- */

    static volatile int lastCode = 0;
    private static java.util.List<String> backupKeys(SharedPreferences sp) {
        java.util.List<String> l = new java.util.ArrayList<>(); String main = sp.getString("key", "");
        for (String n : new String[]{"key2", "key3", "key4", "key5"}) { String k = sp.getString(n, ""); if (k != null && !k.trim().isEmpty() && !k.equals(main) && !l.contains(k.trim())) l.add(k.trim()); }
        return l;
    }

    private static JSONObject post(String url, JSONObject body, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs); c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] out = body.toString().getBytes("UTF-8");
            OutputStream os = c.getOutputStream(); os.write(out); os.close();
            int code = c.getResponseCode();
            lastCode = code;
            if (code != 200) return null;
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[16384]; int k;
            while ((k = is.read(buf)) > 0) bo.write(buf, 0, k);
            is.close();
            return new JSONObject(bo.toString("UTF-8"));
        } catch (Throwable ex) { lastCode = -1; return null; }
        finally { if (c != null) try { c.disconnect(); } catch (Exception ignored) {} }
    }

    private static String firstText(JSONObject r) {
        try {
            JSONArray parts = r.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) { JSONObject p = parts.getJSONObject(i); if (p.has("text") && !p.optBoolean("thought", false)) sb.append(p.getString("text")); }
            return sb.toString();
        } catch (Exception ex) { return null; }
    }

    private static String firstAudio(JSONObject r) {
        try {
            JSONArray parts = r.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts");
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                if (p.has("inlineData")) return p.getJSONObject("inlineData").getString("data");
            }
        } catch (Exception ignored) {}
        return null;
    }
}
