package com.rjbilal.mayraai;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Path;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Parcelable;
import android.os.PowerManager;
import android.provider.ContactsContract;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.service.notification.StatusBarNotification;
import android.telephony.SmsManager;
import android.telephony.TelephonyManager;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.accessibilityservice.GestureDescription;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/* (2026-12-20) Mayra Remote — Android side. Called first for every notification (MayraNotifyService). Only WhatsApp,
   WhatsApp Business and SMS apps, only one-to-one chats. Nothing at all happens unless RemoteCore says so: a normal message,
   "#", a wrong code — Mayra stays silent, the message is not marked read and not spoken aloud.
   Inside a session the owner's words go to Gemini (his own free key) with his phone's status, recent calls and messages;
   answers go back by the notification's own Reply button (works on a locked phone). A voice answer (Mayra's voice, an audio
   file) needs WhatsApp's screen: if the phone is locked and he saved his PIN / pattern, Mayra unlocks it, sends, and locks
   it again. Everything is written to a small log he sees in the golden card. */
public final class MayraRemote {
    static final String PREFS = "mayra_remote";
    static final String[] PKGS = {"com.whatsapp", "com.whatsapp.w4b", "com.google.android.apps.messaging", "com.samsung.android.messaging",
            "com.android.mms", "com.android.messaging", "com.motorola.messaging", "com.oneplus.mms", "com.miui.mms", "com.transsion.message"};
    static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    static final Map<String, Long> SEEN = new HashMap<>();
    static final List<String> MINE = new ArrayList<>();          // what Mayra just sent (her own replies come back as updates)
    static final Map<String, Object[]> REPLY = new HashMap<>();  // chat -> {PendingIntent, RemoteInput[]} of the newest notification
    static volatile int lastCode = 0;
    static volatile String lastErr = "";   // (2026-12-21) Google's own reason when a request fails, for the log (keys hidden)

    static boolean isWa(String p) { return "com.whatsapp".equals(p) || "com.whatsapp.w4b".equals(p); }
    static boolean ours(String p) { for (String k : PKGS) if (k.equals(p)) return true; return false; }

    static SharedPreferences sp(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static RemoteCore.Store store(final Context c) {
        final SharedPreferences p = sp(c);
        return new RemoteCore.Store() {
            public String get(String k, String d) { return p.getString(k, d); }
            public long getL(String k, long d) { return p.getLong(k, d); }
            public void put(String k, String v) { p.edit().putString(k, v).commit(); }
            public void putL(String k, long v) { p.edit().putLong(k, v).commit(); }
        };
    }

    static String cs(CharSequence s) { return s == null ? "" : s.toString().trim(); }

    static void log(Context c, String chat, String what) {
        try {
            SharedPreferences p = sp(c);
            JSONArray a = new JSONArray(p.getString("rm_log", "[]")), b = new JSONArray();
            JSONObject o = new JSONObject(); o.put("t", System.currentTimeMillis()); o.put("chat", chat); o.put("what", what.length() > 220 ? what.substring(0, 220) : what);
            b.put(o); for (int i = 0; i < a.length() && i < 49; i++) b.put(a.get(i));
            p.edit().putString("rm_log", b.toString()).apply();
        } catch (Exception ignored) {}
    }

    /* returns true when this notification belongs to Remote (so it is not spoken aloud or listed anywhere) */
    static boolean onPosted(final Context ctx, StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (pkg == null || !ours(pkg)) return false;
        if (!"1".equals(sp(ctx).getString("rm_on", ""))) return false;
        Notification n = sbn.getNotification(); if (n == null) return false;
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return false;
        Bundle x = n.extras; if (x == null) return false;
        if (x.getBoolean("android.isGroupConversation", false)) return false;        // groups are never used
        String title = cs(x.getCharSequence(Notification.EXTRA_TITLE));
        String conv = cs(x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        if (!conv.isEmpty() && !conv.equals(title)) return false;
        String text = cs(x.getCharSequence(Notification.EXTRA_TEXT)), sender = null; long msgTime = 0;
        try {
            Parcelable[] msgs = x.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (msgs != null && msgs.length > 0 && msgs[msgs.length - 1] instanceof Bundle) {
                Bundle m = (Bundle) msgs[msgs.length - 1];
                text = cs(m.getCharSequence("text")); sender = cs(m.getCharSequence("sender")); msgTime = m.getLong("time", 0);
                if (sender.isEmpty()) return isMine(text);              // his own (or Mayra's) message in the chat
            }
        } catch (Throwable ignored) {}
        text = RemoteCore.clean(text);                                  // (2026-12-21) hidden marks / other digits out
        if (text.isEmpty() || title.isEmpty()) return false;
        if (isMine(text)) return true;
        long now = System.currentTimeMillis();
        if (msgTime > 0 && now - msgTime > 3 * 60000) return false;     // an old message shown again
        final String chat = (isWa(pkg) ? pkg : "sms") + "|" + title;
        String dk = chat + "|" + text + "|" + msgTime;
        synchronized (SEEN) { if (SEEN.containsKey(dk)) return RemoteCore.sessionUntil(chat, now) > 0 || text.matches("(?is)^#\\s*m([\\s:;\\-–—.,=>].*|$)"); SEEN.put(dk, now); if (SEEN.size() > 400) SEEN.clear(); }

        PendingIntent rep = null; RemoteInput[] ris = null;
        if (n.actions != null) for (Notification.Action a : n.actions) {
            if (a == null) continue; RemoteInput[] r = a.getRemoteInputs();
            if (r != null && r.length > 0) { rep = a.actionIntent; ris = r; break; }
        }
        if (rep != null) synchronized (REPLY) { REPLY.put(chat, new Object[]{rep, ris}); }

        RemoteCore.Decision d = RemoteCore.decide(store(ctx), chat, text, now);
        if (d.kind == RemoteCore.Decision.IGNORE) {
            boolean tagged = text.matches("(?is)^#\\s*m([\\s:;\\-–—.,=>].*|$)");
            if (tagged) log(ctx, title, "ignored: " + (RemoteCore.why.isEmpty() ? "a #M message without the right code" : RemoteCore.why));
            return tagged;                                              // a wrong "#M …" is hidden too, never spoken aloud
        }
        final String who = title, fpkg = pkg; final boolean voiceIn = isVoiceNote(text);
        final RemoteCore.Decision fd = d;
        WORK.execute(() -> run(ctx, fpkg, chat, who, fd, voiceIn));
        return true;
    }

    static boolean isVoiceNote(String t) { return t.matches("(?is).*(🎤|voice message|audio|وائس|آڈیو|ভয়েস|वॉइस|صوتية).*") && t.length() < 40; }

    static boolean isMine(String t) {
        synchronized (MINE) { for (String m : MINE) if (m.equals(t) || (t.length() > 12 && m.startsWith(t.replace("…", "")))) return true; }
        return false;
    }

    static boolean reply(Context c, String chat, String text) {
        Object[] r; synchronized (REPLY) { r = REPLY.get(chat); }
        if (r == null) return false;
        try {
            PendingIntent pi = (PendingIntent) r[0]; RemoteInput[] ris = (RemoteInput[]) r[1];
            Intent in = new Intent(); Bundle b = new Bundle();
            for (RemoteInput ri : ris) b.putCharSequence(ri.getResultKey(), text);
            RemoteInput.addResultsToIntent(ris, in, b);
            synchronized (MINE) { MINE.add(0, text); while (MINE.size() > 20) MINE.remove(MINE.size() - 1); }
            pi.send(c, 0, in);
            return true;
        } catch (Exception e) { return false; }
    }

    static String hm(long t) { return new SimpleDateFormat("h:mm a", Locale.US).format(new Date(t)); }

    /* ---------------- one decision ---------------- */
    static void run(Context c, String pkg, String chat, String who, RemoteCore.Decision d, boolean voiceIn) {
        try {
            if (d.kind == RemoteCore.Decision.END) { reply(c, chat, "🔒 Mayra Remote — Session Band. Allah Hafiz"); log(c, who, "session closed (#M Band)"); return; }
            if (d.kind == RemoteCore.Decision.START) {
                reply(c, chat, "✅ Mayra Remote — Session ON (" + hm(d.until) + " Tak, Sirf Is Chat Mein)\nAb Seedha Poochein. Band Karna Ho To: Band");
                log(c, who, "session started");
                if (d.command.isEmpty()) return;
            }
            String cmd = d.command;
            byte[] audio = null;
            if (voiceIn) {
                audio = newestVoiceNote(pkg);
                if (audio == null) { reply(c, chat, "🎤 Voice Nahi Sun Saki — Phone Mein Mayra Ke Liye \"All Files Access\" Band Hai. Likh Kar Bhejein."); log(c, who, "voice note: no file access"); return; }
                cmd = "(he sent a voice message — listen to it)";
            }
            if (!voiceIn && powerPending(c) && YES.matcher(cmd.trim()).find()) {
                String r = act2(c, "power_off", new JSONObject(), cmd);
                reply(c, chat, r); log(c, who, "power off: " + clip(r)); return;
            }
            JSONObject ans = ask(c, cmd, audio, chat);
            if (ans == null) {
                String why = lastErr == null ? "" : lastErr;
                if (keys(c).isEmpty()) why = "no Gemini key — open Mayra once (Settings: Gemini key)";
                reply(c, chat, "⚠️ Mayra Ka Dimaagh (Gemini) Abhi Nahi Mila (" + lastCode + "). Thori Dair Baad Dobara Poochein." + (why.isEmpty() ? "" : "\n(" + why + ")"));
                log(c, who, "gemini failed " + lastCode + (why.isEmpty() ? "" : " — " + why)); return;
            }
            String text = ans.optString("reply", "").trim();
            StringBuilder extra = new StringBuilder();
            JSONArray acts = ans.optJSONArray("actions");
            if (acts != null) for (int i = 0; i < acts.length() && i < 4; i++) {
                JSONObject a = acts.optJSONObject(i); if (a == null) continue;
                String r = act(c, a, chat, cmd);
                if (r != null && !r.isEmpty()) extra.append(extra.length() > 0 ? "\n" : "").append(r);
            }
            String full = text + (extra.length() > 0 ? (text.isEmpty() ? "" : "\n") + extra : "");
            if (full.trim().isEmpty()) full = "👍";
            boolean wantVoice = "1".equals(sp(c).getString("rm_voice", "")) && isWa(pkg) && (voiceIn || ans.optBoolean("voice", false));
            if (wantVoice) {
                String err = sendVoice(c, pkg, who, text.isEmpty() ? full : text);
                if (err == null) {
                    log(c, who, "asked: " + clip(d.command) + " → voice sent");
                    if (extra.length() > 0) reply(c, chat, extra.toString());
                    return;
                }
                full = full + "\n(🎤 Voice Nahi Ja Saki: " + err + ")";
            }
            reply(c, chat, full);
            log(c, who, "asked: " + clip(voiceIn ? "🎤 voice" : d.command) + " → " + clip(full));
        } catch (Throwable e) { log(c, who, "error: " + e); }
    }

    static String clip(String s) { return s == null ? "" : s.length() > 70 ? s.substring(0, 70) + "…" : s; }

    /* ---------------- what Mayra knows: battery, net, calls, messages ---------------- */
    static String phoneState(Context c) {
        StringBuilder b = new StringBuilder();
        try {
            Intent bi = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int lv = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100), stt = bi.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                b.append("battery ").append(lv * 100 / Math.max(1, sc)).append("%, ").append(stt == BatteryManager.BATTERY_STATUS_CHARGING || stt == BatteryManager.BATTERY_STATUS_FULL ? "charging" : "not charging").append("; ");
            }
        } catch (Exception ignored) {}
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities nc = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
            b.append("internet: ").append(nc == null ? "off" : nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "mobile data" : "on").append("; ");
        } catch (Exception ignored) {}
        try { KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE); b.append(km != null && km.isKeyguardLocked() ? "screen locked" : "screen not locked").append("; "); } catch (Exception ignored) {}
        b.append("time now ").append(new SimpleDateFormat("EEE d MMM, h:mm a", Locale.US).format(new Date()));
        return b.toString();
    }

    static String recentList(String chat) {
        StringBuilder b = new StringBuilder();
        try {
            JSONArray all = MayraNotifyService.allRecent();
            String chatWho = chat.substring(chat.indexOf('|') + 1);
            int k = 0;
            for (int i = 0; i < all.length() && k < 25; i++) {
                JSONObject o = all.getJSONObject(i);
                if (chatWho.equals(o.optString("title"))) continue;
                String app = o.optString("app");
                if (app.toLowerCase(Locale.ROOT).matches(".*(bank|wallet|easypaisa|jazzcash|pay|binance).*")) continue;
                b.append("- ").append(app).append(" · ").append(o.optString("title")).append(": ")
                 .append(RemoteCore.maskSecrets(o.optString("text"))).append(" (").append(hm(o.optLong("t"))).append(")\n");
                k++;
            }
        } catch (Exception ignored) {}
        try {
            synchronized (MayraNotifyService.EVENTS) {
                for (MayraNotifyService.Ev e : MayraNotifyService.EVENTS.values())
                    if (e.call) b.append("- CALL ").append(e.app).append(" · ").append(e.who).append(" (").append(hm(e.t)).append(", ").append(MayraNotifyService.repeats(e)).append(" times)\n");
            }
        } catch (Exception ignored) {}
        return b.length() == 0 ? "(nothing seen since the app started — notification access must be on)" : b.toString();
    }

    static List<String> keys(Context c) {
        SharedPreferences n = MayraNotifyService.prefs(c); List<String> l = new ArrayList<>();
        for (String k : new String[]{"key", "key2", "key3", "key4", "key5"}) { String v = n.getString(k, ""); if (v != null && !v.trim().isEmpty() && !l.contains(v.trim())) l.add(v.trim()); }
        return l;
    }

    static JSONObject ask(Context c, String cmd, byte[] audio, String chat) {
        try {
            SharedPreferences n = MayraNotifyService.prefs(c);
            String uname = n.getString("uname", "");
            String sys = "You are Mayra, the AI on the phone of your developer and owner RJ Bilal" + (uname.isEmpty() ? "" : " (" + uname + ")") + ". " +
                "His phone is at home. He is away and writes to you from a friend's WhatsApp / SMS, inside a private session he opened with his secret code. " +
                "Answer him briefly (at most 6 short lines), warmly, in the SAME language and script he uses (Roman Urdu if he writes Roman Urdu). " +
                "You can only: tell him what is below (calls, messages, battery, internet, time), send an SMS for him, reply to someone's WhatsApp/SMS notification for him, look up a contact's number, " +
                "send the phone's location, ring the phone loudly (to find it, even on silent), lock the screen, switch Do Not Disturb on/off (calls and messages stay silent; internet stays on), " +
                "power the phone off (ALWAYS needs his yes first — the app asks him itself), and look up fresh news / weather / scores / prices on the internet (action search). " +
                "Airplane mode is NOT possible from here (it would cut this chat): offer Do Not Disturb instead. " +
                "Never: banking or payment apps, deleting anything, passwords, or one-time codes (OTP) — say you will not. If something is not possible from here, say so honestly. " +
                "Do NOT claim an action is done: list it in actions; the app does it and tells him the result itself.\n" +
                "PHONE NOW: " + phoneState(c) + "\nRECENT NOTIFICATIONS (newest first):\n" + recentList(chat) +
                "\nReply ONLY as JSON: {\"reply\":\"text for him\",\"voice\":false,\"actions\":[{\"do\":\"sms\",\"to\":\"name or number\",\"text\":\"...\"},{\"do\":\"reply\",\"to\":\"person name as in the notifications\",\"text\":\"...\"},{\"do\":\"contact\",\"name\":\"...\"},{\"do\":\"location\"},{\"do\":\"ring\"},{\"do\":\"ring_stop\"},{\"do\":\"lock\"},{\"do\":\"dnd_on\"},{\"do\":\"dnd_off\"},{\"do\":\"power_off\"},{\"do\":\"search\",\"q\":\"what to look up, in English\"}]} " +
                "(for search, power_off, location, ring: keep reply short like \"Dekh Rahi Hoon\" — the app adds the result). " +
                "(actions may be empty; set voice true only if he asks for a voice answer).";
            JSONObject body = new JSONObject();
            JSONObject si = new JSONObject(); JSONArray sp0 = new JSONArray(); JSONObject st = new JSONObject(); st.put("text", sys); sp0.put(st); si.put("parts", sp0); body.put("systemInstruction", si);
            JSONArray contents = new JSONArray(); JSONObject u = new JSONObject(); u.put("role", "user"); JSONArray parts = new JSONArray();
            if (audio != null) { JSONObject id = new JSONObject(); JSONObject inl = new JSONObject(); inl.put("mimeType", "audio/ogg"); inl.put("data", Base64.encodeToString(audio, Base64.NO_WRAP)); id.put("inlineData", inl); parts.put(id); }
            JSONObject p = new JSONObject(); p.put("text", cmd); parts.put(p); u.put("parts", parts); contents.put(u); body.put("contents", contents);
            JSONObject gc = new JSONObject(); gc.put("temperature", 0.6); gc.put("responseMimeType", "application/json"); gc.put("maxOutputTokens", 700);
            body.put("generationConfig", gc);
            /* (2026-12-21) his Remote got "400": the 2.5 models are kept only for old projects and the newer 3.x models refuse
               "thinkingBudget 0". Now the newest free models first, each with the settings it accepts, and on a 400 the same
               model once more with the plainest request. */
            String[] models = {"gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-flash-latest", "gemini-flash-lite-latest", "gemini-2.5-flash", "gemini-2.5-flash-lite"};
            String errs = "";
            for (String key : keys(c)) for (String m : models) {
                JSONObject g2 = new JSONObject(gc.toString());
                if (m.startsWith("gemini-2.5")) { JSONObject th = new JSONObject(); th.put("thinkingBudget", 0); g2.put("thinkingConfig", th); }
                body.put("generationConfig", g2);
                JSONObject res = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 25000);
                if (res == null && lastCode == 400) {
                    errs = m + ": " + lastErr;
                    JSONObject g3 = new JSONObject(); g3.put("temperature", 0.6); g3.put("maxOutputTokens", 700); body.put("generationConfig", g3);
                    res = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 25000);
                }
                if (res == null) { if (lastCode != 400) errs = m + ": " + lastCode + (lastErr.isEmpty() ? "" : " " + lastErr); continue; }
                String t = firstText(res);
                if (t == null) continue;
                t = t.trim().replaceFirst("^```(json)?", "").replaceFirst("```$", "").trim();
                try { return new JSONObject(t); } catch (Exception e) { JSONObject o = new JSONObject(); o.put("reply", t); return o; }
            }
            lastErr = errs;
        } catch (Throwable ignored) {}
        return null;
    }

    /* ---------------- the actions ---------------- */
    static String act(Context c, JSONObject a, String chat) { return act(c, a, chat, ""); }

    static String act(Context c, JSONObject a, String chat, String cmd) {
        String what = a.optString("do", "");
        try {
            String more = act2(c, what, a, cmd);
            if (more != null) return more;
            if ("contact".equals(what)) {
                List<String[]> l = contacts(c, a.optString("name", ""));
                if (l == null) return "📇 Contacts Ki Ijazat Nahi";
                if (l.isEmpty()) return "📇 \"" + a.optString("name") + "\" Naam Ka Contact Nahi Mila";
                StringBuilder b = new StringBuilder(); for (String[] x : l) b.append(b.length() > 0 ? "\n" : "").append("📇 ").append(x[0]).append(": ").append(x[1]);
                return b.toString();
            }
            if ("sms".equals(what)) {
                String to = a.optString("to", ""), text = a.optString("text", "").trim();
                if (text.isEmpty()) return null;
                String num = to.replaceAll("[^0-9+]", "");
                String name = to;
                if (num.replace("+", "").length() < 7) { List<String[]> l = contacts(c, to); if (l == null) return "❌ SMS: Contacts Ki Ijazat Nahi"; if (l.isEmpty()) return "❌ SMS: \"" + to + "\" Nahi Mila"; num = l.get(0)[1].replaceAll("[^0-9+]", ""); name = l.get(0)[0]; }
                if (c.checkSelfPermission(android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return "❌ SMS Ki Ijazat Nahi (Golden Card Mein Dein)";
                SmsManager sm = Build.VERSION.SDK_INT >= 31 ? c.getSystemService(SmsManager.class) : SmsManager.getDefault();
                ArrayList<String> partsL = sm.divideMessage(text);
                sm.sendMultipartTextMessage(num, null, partsL, null, null);
                return "✅ SMS Chala Gaya → " + name;
            }
            if ("reply".equals(what)) {
                String to = a.optString("to", "").toLowerCase(Locale.ROOT), text = a.optString("text", "").trim();
                if (to.isEmpty() || text.isEmpty()) return null;
                String chatWho = chat.substring(chat.indexOf('|') + 1);
                MayraNotifyService.Ev best = null;
                synchronized (MayraNotifyService.EVENTS) {
                    for (MayraNotifyService.Ev e : MayraNotifyService.EVENTS.values()) {
                        if (e.call || e.reply == null || e.who == null || e.who.equals(chatWho)) continue;
                        String w = e.who.toLowerCase(Locale.ROOT);
                        if (w.contains(to) || to.contains(w)) best = e;
                    }
                }
                if (best == null) return "❌ " + a.optString("to") + " Ka Koi Naya Message Nahi Jis Ka Jawab Diya Ja Sake";
                Intent in = new Intent(); Bundle b = new Bundle();
                for (RemoteInput ri : best.replyInputs) b.putCharSequence(ri.getResultKey(), text);
                RemoteInput.addResultsToIntent(best.replyInputs, in, b);
                best.reply.send(c, 0, in);
                return "✅ " + best.who + " Ko " + best.app + " Par Jawab Chala Gaya";
            }
        } catch (Exception e) { return "❌ " + what + ": " + e.getMessage(); }
        return null;
    }

    /* ===== (2026-12-20) location, ring, lock, Do Not Disturb, power off, internet search ===== */
    static final java.util.regex.Pattern YES = java.util.regex.Pattern.compile("(?iu)^(haan|han|haa|yes|ji|jee|pakka|confirm|ok|ہاں|جی|ہا|پکا|हाँ|हां|জি|হ্যাঁ|نعم)([\\s,!.]+.*(band|off|بند|बंद|বন্ধ|إيقاف).*|[\\s!.]*)$");
    static boolean powerPending(Context c) { return System.currentTimeMillis() - sp(c).getLong("rm_pwAsk", 0) < 90000; }

    static String act2(Context c, String what, JSONObject a, String cmd) throws Exception {
        if ("location".equals(what)) return location(c);
        if ("ring".equals(what)) return ring(c, true);
        if ("ring_stop".equals(what)) return ring(c, false);
        if ("lock".equals(what)) {
            if (MayraAccessService.instance == null) return "❌ Lock: Accessibility Band Hai";
            return MayraAccessService.global("lock") ? "🔒 Phone Lock Ho Gaya" : "❌ Phone Lock Nahi Hua";
        }
        if ("dnd_on".equals(what) || "dnd_off".equals(what)) { String e = setDnd(c, "dnd_on".equals(what)); return e == null ? ("dnd_on".equals(what) ? "🔕 Do Not Disturb ON — Calls / Messages Ki Awaaz Band (Internet Chal Raha Hai)" : "🔔 Do Not Disturb OFF — Awaaz Wapas") : "❌ Do Not Disturb: " + e; }
        if ("power_off".equals(what)) {
            if (!powerPending(c) || !YES.matcher(cmd == null ? "" : cmd.trim()).find()) {
                sp(c).edit().putLong("rm_pwAsk", System.currentTimeMillis()).apply();
                return "⚠️ Pakka Phone Band Karun? Band Hone Ke Baad Remote Bhi Band Ho Jaye Ga Aur Phone Door Se On Nahi Hoga.\nHaan Ho To 1 Minute Mein Likhein: Haan Band Karo";
            }
            sp(c).edit().putLong("rm_pwAsk", 0).apply();
            String e = powerOff(c);
            return e == null ? "📴 Phone Band Ho Raha Hai. Allah Hafiz" : "❌ Phone Band Nahi Hua: " + e;
        }
        if ("search".equals(what)) { String r = search(c, a.optString("q", "")); return r == null ? "❌ Internet Se Abhi Kuch Nahi Mila (" + lastCode + ")" : "🔎 " + r; }
        return null;
    }

    // the phone's place: the newest fix (last 10 minutes), or a fresh one (up to 20 s)
    static String location(Context c) {
        if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && c.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            return "📍 Location Ki Ijazat Nahi (Golden Card Mein \"Location — Hamesha\" Dein)";
        try {
            final android.location.LocationManager lm = (android.location.LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return "📍 Location Nahi Mili";
            if (Build.VERSION.SDK_INT >= 28 && !lm.isLocationEnabled()) return "📍 Phone Mein Location (GPS) Band Hai";
            android.location.Location best = null;
            for (String p : lm.getProviders(true)) {
                android.location.Location l = null; try { l = lm.getLastKnownLocation(p); } catch (SecurityException ignored) {}
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            if ((best == null || System.currentTimeMillis() - best.getTime() > 10 * 60000) && Build.VERSION.SDK_INT >= 30) {
                final android.location.Location[] got = {null};
                final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                String prov = lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ? android.location.LocationManager.GPS_PROVIDER : android.location.LocationManager.NETWORK_PROVIDER;
                lm.getCurrentLocation(prov, null, Executors.newSingleThreadExecutor(), new java.util.function.Consumer<android.location.Location>() {
                    @Override public void accept(android.location.Location l) { got[0] = l; done.countDown(); } });
                done.await(20, java.util.concurrent.TimeUnit.SECONDS);
                if (got[0] != null) best = got[0];
            }
            if (best == null) return "📍 Abhi Location Nahi Mil Saki (GPS Signal?)";
            String ll = String.format(Locale.US, "%.6f,%.6f", best.getLatitude(), best.getLongitude());
            long age = (System.currentTimeMillis() - best.getTime()) / 60000;
            return "📍 https://maps.google.com/?q=" + ll + "\n(±" + Math.round(best.getAccuracy()) + " m, " + (age < 1 ? "Abhi" : age + " Minute Pehle") + ")";
        } catch (SecurityException e) { return "📍 Location Ki Ijazat Nahi (\"Hamesha\" Wali Ijazat Chahiye)"; }
        catch (Exception e) { return "📍 Location Nahi Mili: " + e.getMessage(); }
    }

    // ring loudly for 45 s on the alarm sound, even when the phone is on silent
    static android.media.MediaPlayer RING; static int RING_VOL = -1;
    static String ring(Context c, boolean on) {
        try {
            android.media.AudioManager am = (android.media.AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            synchronized (MayraRemote.class) {
                if (RING != null) { try { RING.stop(); RING.release(); } catch (Exception ignored) {} RING = null;
                    if (RING_VOL >= 0) try { am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, RING_VOL, 0); } catch (Exception ignored) {} RING_VOL = -1; }
                if (!on) return "🔕 Phone Ka Bajna Band";
                RING_VOL = am.getStreamVolume(android.media.AudioManager.STREAM_ALARM);
                am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, am.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM), 0);
                Uri u = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM);
                if (u == null) u = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE);
                final android.media.MediaPlayer mp = new android.media.MediaPlayer();
                mp.setAudioAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                mp.setDataSource(c, u); mp.setLooping(true); mp.prepare(); mp.start(); RING = mp;
                final Context app = c.getApplicationContext();
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() { @Override public void run() { if (RING == mp) ring(app, false); } }, 45000);
            }
            return "🔔 Phone 45 Second Tak Poori Awaaz Se Baj Raha Hai (Rokna Ho To: Bajna Band Karo)";
        } catch (Exception e) { return "❌ Phone Nahi Baja: " + e.getMessage(); }
    }

    // Do Not Disturb: through the notification listener (needs no extra permission), or Android's DND access
    static String setDnd(Context c, boolean on) {
        int f = on ? android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS : android.app.NotificationManager.INTERRUPTION_FILTER_ALL;
        try {
            MayraNotifyService n = MayraNotifyService.inst;
            if (n != null) { n.requestInterruptionFilter(f); Thread.sleep(600); if (n.getCurrentInterruptionFilter() == f) return null; }
            android.app.NotificationManager nm = (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) { nm.setInterruptionFilter(f); return null; }
            return n == null ? "Notification Access Band Hai" : "Phone Ne Nahi Maana";
        } catch (Exception e) { return e.getMessage(); }
    }

    // power off: the phone's power menu (accessibility), then its "Power off" button (some phones ask a second time)
    static String powerOff(Context c) throws Exception {
        if (MayraAccessService.instance == null) return "Accessibility Band Hai";
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked() && !sp(c).getString("rm_lockKind", "").isEmpty()) { try { unlock(c); } catch (Exception ignored) {} }
        if (!MayraAccessService.global("power")) return "Power Menu Nahi Khula";
        String[] words = {"Power off", "Turn off", "Shut down", "Switch off", "پاور آف", "بند کریں", "बंद करें", "পাওয়ার বন্ধ", "إيقاف التشغيل"};
        boolean first = false;
        for (int k = 0; k < 8 && !first; k++) { Thread.sleep(500); for (String w : words) if (MayraAccessService.clickLabel(w)) { first = true; break; } }
        if (!first) { MayraAccessService.global("back"); return "Power Off Ka Button Nahi Mila"; }
        for (int k = 0; k < 4; k++) { Thread.sleep(700); for (String w : words) if (MayraAccessService.clickLabel(w)) return null; }
        return null;
    }

    // fresh facts from the internet: Gemini with Google Search (free tier), a short answer in his language
    static String search(Context c, String q) {
        if (q == null || q.trim().isEmpty()) return null;
        try {
            JSONObject body = new JSONObject();
            JSONArray tools = new JSONArray(); JSONObject gs = new JSONObject(); gs.put("google_search", new JSONObject()); tools.put(gs); body.put("tools", tools);
            JSONArray contents = new JSONArray(); JSONObject u = new JSONObject(); u.put("role", "user"); JSONArray parts = new JSONArray(); JSONObject p = new JSONObject();
            p.put("text", "Search the internet now and answer in at most 6 short lines, plain text, no links, newest facts with their date. In the language of this request if it names one, else Roman Urdu. Request: " + q);
            parts.put(p); u.put("parts", parts); contents.put(u); body.put("contents", contents);
            JSONObject gc = new JSONObject(); gc.put("temperature", 0.3); gc.put("maxOutputTokens", 600); body.put("generationConfig", gc);
            for (String key : keys(c)) for (String m : new String[]{"gemini-3.8-flash", "gemini-flash-latest", "gemini-2.5-flash"}) {
                JSONObject res = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 30000);
                String t = res == null ? null : firstText(res);
                if (t != null && !t.trim().isEmpty()) return t.trim();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static List<String[]> contacts(Context c, String name) {
        if (c.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null;
        List<String[]> l = new ArrayList<>();
        if (name == null || name.trim().isEmpty()) return l;
        Cursor cur = null;
        try {
            Uri u = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(name.trim()));
            cur = c.getContentResolver().query(u, new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null);
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            while (cur != null && cur.moveToNext() && l.size() < 3) {
                String nm = cur.getString(0), num = cur.getString(1);
                if (num == null) continue;
                String k = num.replaceAll("[^0-9]", ""); if (!seen.add(k)) continue;
                l.add(new String[]{nm, num});
            }
        } catch (Exception ignored) {} finally { if (cur != null) cur.close(); }
        return l;
    }

    /* ---------------- his voice note: WhatsApp keeps it as a file ---------------- */
    static byte[] newestVoiceNote(String pkg) {
        try {
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) return null;
            File base = Environment.getExternalStorageDirectory();
            File[] roots = "com.whatsapp.w4b".equals(pkg)
                ? new File[]{new File(base, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Voice Notes"), new File(base, "WhatsApp Business/Media/WhatsApp Business Voice Notes")}
                : new File[]{new File(base, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"), new File(base, "WhatsApp/Media/WhatsApp Voice Notes")};
            File best = null;
            for (int wait = 0; wait < 8 && best == null; wait++) {
                for (File r : roots) best = newer(best, newest(r, 0));
                if (best != null && System.currentTimeMillis() - best.lastModified() > 180000) best = null;
                if (best == null) Thread.sleep(1500);          // the download may still be running
            }
            if (best == null || best.length() > 4_000_000) return null;
            InputStream is = new FileInputStream(best); ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[16384]; int k;
            while ((k = is.read(buf)) > 0) bo.write(buf, 0, k); is.close();
            return bo.toByteArray();
        } catch (Exception e) { return null; }
    }
    static File newer(File a, File b) { if (a == null) return b; if (b == null) return a; return b.lastModified() > a.lastModified() ? b : a; }
    static File newest(File d, int depth) {
        if (d == null || !d.exists() || depth > 2) return null;
        File best = null; File[] fs = d.listFiles(); if (fs == null) return null;
        for (File f : fs) { if (f.isDirectory()) best = newer(best, newest(f, depth + 1)); else if (f.getName().endsWith(".opus")) best = newer(best, f); }
        return best;
    }

    /* ---------------- her answer as a voice (an audio file in her own voice) ---------------- */
    static String sendVoice(Context c, String pkg, String who, String text) {
        byte[] pcm = tts(c, text);
        if (pcm == null) return "Mayra Ki Awaaz Nahi Ban Saki (" + lastCode + ")";
        File f = new File(c.getCacheDir(), "mayra_remote_" + System.currentTimeMillis() + ".m4a");
        if (!toM4a(pcm, 24000, f)) return "Awaaz Ki File Nahi Bani";
        String jid = jid(c, who);
        if (jid == null) return "Is Chat Ka Number Nahi Mila";
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        boolean wasLocked = km != null && km.isKeyguardLocked();
        PowerManager.WakeLock wl = null;
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "mayra:remote");
            wl.acquire(40000);
            if (MayraAccessService.instance == null) return "Accessibility Band Hai";
            if (wasLocked) {
                String u = unlock(c);
                if (u != null) return u;
            }
            Uri uri = androidx.core.content.FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("audio/mp4"); i.setPackage(pkg);
            i.putExtra(Intent.EXTRA_STREAM, uri); i.putExtra("jid", jid);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            c.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            c.startActivity(i);
            boolean sent = false;
            for (int k = 0; k < 24 && !sent; k++) { Thread.sleep(500); sent = clickSend(pkg); }
            Thread.sleep(1500);
            MayraAccessService.global("home");
            if (wasLocked) { Thread.sleep(400); MayraAccessService.global("lock"); }
            return sent ? null : "WhatsApp Ka Send Button Nahi Mila";
        } catch (Throwable e) {
            if (wasLocked) try { MayraAccessService.global("lock"); } catch (Throwable ignored) {}
            return "Ghalti: " + e.getMessage();
        } finally { try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) {} }
    }

    static String jid(Context c, String who) {
        String d = who.replaceAll("[^0-9]", "");
        if (d.length() < 7) { List<String[]> l = contacts(c, who); if (l == null || l.isEmpty()) return null; d = l.get(0)[1].replaceAll("[^0-9+]", ""); }
        d = d.replace("+", "");
        if (d.startsWith("00")) d = d.substring(2);
        else if (d.startsWith("0")) {
            String iso = "";
            try { TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE); iso = tm.getSimCountryIso().toLowerCase(Locale.ROOT); } catch (Exception ignored) {}
            String cc = "pk".equals(iso) ? "92" : "sa".equals(iso) ? "966" : "in".equals(iso) ? "91" : "bd".equals(iso) ? "880" : "np".equals(iso) ? "977" : "ae".equals(iso) ? "971" : "92";
            d = cc + d.substring(1);
        }
        return d.length() < 8 ? null : d + "@s.whatsapp.net";
    }

    static boolean clickSend(String pkg) {
        MayraAccessService s = MayraAccessService.instance; if (s == null) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow(); if (root == null) return false;
        CharSequence rp = root.getPackageName(); if (rp == null || !pkg.equals(rp.toString())) return false;
        List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(pkg + ":id/send");
        if (l == null || l.isEmpty()) l = root.findAccessibilityNodeInfosByText("Send");
        if (l != null) for (AccessibilityNodeInfo n : l) {
            AccessibilityNodeInfo t = n; for (int k = 0; t != null && !t.isClickable() && k < 3; k++) t = t.getParent();
            if (t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return false;
    }

    /* ---------------- unlocking his phone with his saved PIN / pattern ---------------- */
    static String unlock(Context c) throws Exception {
        String kind = sp(c).getString("rm_lockKind", "");
        String secret = decrypt(sp(c).getString("rm_lockSecret", ""));
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        MayraAccessService s = MayraAccessService.instance;
        DisplayMetrics dm = s.getResources().getDisplayMetrics();
        float w = dm.widthPixels, h = dm.heightPixels;
        Thread.sleep(700);
        swipe(s, w / 2, h * 0.85f, w / 2, h * 0.3f, 280);            // open the PIN / pattern pad
        Thread.sleep(900);
        if (!km.isKeyguardLocked()) return null;
        if (!km.isKeyguardSecure()) { Thread.sleep(600); return km.isKeyguardLocked() ? "Lock Nahi Khula" : null; }
        if (secret == null || secret.isEmpty() || kind.isEmpty()) return "Phone Locked Hai Aur Golden Card Mein PIN / Pattern Nahi Rakha";
        if ("pin".equals(kind)) {
            for (char ch : secret.toCharArray()) { if (!tapKey(s, String.valueOf(ch))) return "Lock Ka Number Pad Nahi Mila"; Thread.sleep(160); }
            Thread.sleep(500);
            if (km.isKeyguardLocked()) { tapKey(s, "Enter"); Thread.sleep(400); tapKey(s, "OK"); }
        } else {
            Rect r = findPattern(s);
            if (r == null) return "Pattern Wala Khana Nahi Mila";
            Path p = new Path(); boolean first = true;
            for (char ch : secret.toCharArray()) {
                int k = ch - '1'; if (k < 0 || k > 8) continue;
                float x = r.left + r.width() * (k % 3 * 2 + 1) / 6f, y = r.top + r.height() * (k / 3 * 2 + 1) / 6f;
                if (first) { p.moveTo(x, y); first = false; } else p.lineTo(x, y);
            }
            GestureDescription g = new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, 160L * secret.length())).build();
            s.dispatchGesture(g, null, null);
        }
        for (int k = 0; k < 10 && km.isKeyguardLocked(); k++) Thread.sleep(300);
        return km.isKeyguardLocked() ? "Lock Nahi Khula (PIN / Pattern Ghalat Ya Phone Ne Rok Diya)" : null;
    }

    static void swipe(MayraAccessService s, float x1, float y1, float x2, float y2, long ms) {
        Path p = new Path(); p.moveTo(x1, y1); p.lineTo(x2, y2);
        s.dispatchGesture(new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, ms)).build(), null, null);
    }

    static List<AccessibilityNodeInfo> roots(MayraAccessService s) {
        List<AccessibilityNodeInfo> l = new ArrayList<>();
        try { for (AccessibilityWindowInfo w : s.getWindows()) { AccessibilityNodeInfo r = w.getRoot(); if (r != null) l.add(r); } } catch (Exception ignored) {}
        AccessibilityNodeInfo a = s.getRootInActiveWindow(); if (a != null) l.add(a);
        return l;
    }

    static boolean tapKey(MayraAccessService s, String label) {
        for (AccessibilityNodeInfo r : roots(s)) {
            AccessibilityNodeInfo hit = findKey(r, label, 0);
            if (hit != null) {
                if (hit.isClickable() && hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                Rect b = new Rect(); hit.getBoundsInScreen(b);
                Path p = new Path(); p.moveTo(b.exactCenterX(), b.exactCenterY());
                return s.dispatchGesture(new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, 50)).build(), null, null);
            }
        }
        return false;
    }

    static AccessibilityNodeInfo findKey(AccessibilityNodeInfo n, String label, int depth) {
        if (n == null || depth > 25) return null;
        String t = cs(n.getText()), d = cs(n.getContentDescription());
        String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
        boolean digit = label.length() == 1 && Character.isDigit(label.charAt(0));
        if (digit ? (t.startsWith(label) && (t.length() == 1 || !Character.isDigit(t.charAt(1))) || d.equals(label) || id.endsWith("key" + label))
                  : (t.equalsIgnoreCase(label) || d.equalsIgnoreCase(label) || id.toLowerCase(Locale.ROOT).endsWith("key_enter"))) return n;
        for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo r = findKey(n.getChild(i), label, depth + 1); if (r != null) return r; }
        return null;
    }

    static Rect findPattern(MayraAccessService s) {
        for (AccessibilityNodeInfo r : roots(s)) {
            AccessibilityNodeInfo n = findPatternNode(r, 0);
            if (n != null) { Rect b = new Rect(); n.getBoundsInScreen(b); if (b.width() > 100) return b; }
        }
        return null;
    }
    static AccessibilityNodeInfo findPatternNode(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 25) return null;
        String cl = n.getClassName() == null ? "" : n.getClassName().toString(), id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
        if (cl.contains("LockPatternView") || id.toLowerCase(Locale.ROOT).contains("lockpatternview")) return n;
        for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo r = findPatternNode(n.getChild(i), depth + 1); if (r != null) return r; }
        return null;
    }

    /* ---------------- her PIN / pattern is kept locked in the Android Keystore ---------------- */
    static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null);
        if (ks.containsAlias("mayra_remote_lock")) return ((KeyStore.SecretKeyEntry) ks.getEntry("mayra_remote_lock", null)).getSecretKey();
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder("mayra_remote_lock", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return kg.generateKey();
    }
    static String encrypt(String plain) throws Exception {
        Cipher ci = Cipher.getInstance("AES/GCM/NoPadding"); ci.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = ci.getIV(), ct = ci.doFinal(plain.getBytes("UTF-8"));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }
    static String decrypt(String s) {
        try {
            if (s == null || !s.contains(":")) return null;
            String[] p = s.split(":");
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP)));
            return new String(ci.doFinal(Base64.decode(p[1], Base64.NO_WRAP)), "UTF-8");
        } catch (Exception e) { return null; }
    }

    /* ---------------- Gemini helpers ---------------- */
    static byte[] tts(Context c, String line) {
        try {
            SharedPreferences n = MayraNotifyService.prefs(c);
            JSONObject body = new JSONObject();
            JSONArray contents = new JSONArray(); JSONObject cc = new JSONObject(); JSONArray parts = new JSONArray(); JSONObject p = new JSONObject();
            p.put("text", "Say this in a sweet, warm, natural young woman's voice, like a caring friend: " + line);
            parts.put(p); cc.put("parts", parts); contents.put(cc); body.put("contents", contents);
            JSONObject gc = new JSONObject(); JSONArray mod = new JSONArray(); mod.put("AUDIO"); gc.put("responseModalities", mod);
            JSONObject spc = new JSONObject(); JSONObject vc = new JSONObject(); JSONObject pv = new JSONObject();
            String voice = n.getString("voice", "Leda"); pv.put("voiceName", voice == null || voice.isEmpty() ? "Leda" : voice);
            vc.put("prebuiltVoiceConfig", pv); spc.put("voiceConfig", vc); gc.put("speechConfig", spc); body.put("generationConfig", gc);
            String[] models = {n.getString("ttsModel", ""), "gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-2.5-flash-preview-tts", "gemini-3.1-flash-tts-preview", "gemini-2.5-flash-tts"};
            for (String key : keys(c)) for (String m : models) {
                if (m == null || m.isEmpty()) continue;
                JSONObject res = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 30000);
                if (res == null) continue;
                JSONArray ps = res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts");
                for (int i = 0; i < ps.length(); i++) if (ps.getJSONObject(i).has("inlineData")) return Base64.decode(ps.getJSONObject(i).getJSONObject("inlineData").getString("data"), Base64.DEFAULT);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /* 16-bit mono PCM -> AAC in an .m4a file (WhatsApp plays it as an audio message) */
    static boolean toM4a(byte[] pcm, int rate, File out) {
        MediaCodec enc = null; MediaMuxer mux = null;
        try {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 64000); f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start();
            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int track = -1, pos = 0; boolean inDone = false, muxing = false;
            long t0 = System.currentTimeMillis();
            while (System.currentTimeMillis() - t0 < 20000) {
                if (!inDone) {
                    int ii = enc.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer b = enc.getInputBuffer(ii); b.clear();
                        int n = Math.min(b.remaining(), pcm.length - pos); n -= n % 2;
                        long us = (long) (pos / 2) * 1000000L / rate;
                        if (n <= 0) { enc.queueInputBuffer(ii, 0, 0, us, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
                        else { b.put(pcm, pos, n); pos += n; enc.queueInputBuffer(ii, 0, n, us, 0); }
                    }
                }
                int oi = enc.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = mux.addTrack(enc.getOutputFormat()); mux.start(); muxing = true; }
                else if (oi >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(oi);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && muxing) { ob.position(info.offset); ob.limit(info.offset + info.size); mux.writeSampleData(track, ob, info); }
                    enc.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            return muxing && out.length() > 1000;
        } catch (Throwable e) { return false; }
        finally {
            try { if (enc != null) { enc.stop(); enc.release(); } } catch (Exception ignored) {}
            try { if (mux != null) { mux.stop(); mux.release(); } } catch (Exception ignored) {}
        }
    }

    static JSONObject post(String url, JSONObject body, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs); c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST"); c.setDoOutput(true); c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream(); os.write(body.toString().getBytes("UTF-8")); os.close();
            int code = c.getResponseCode(); lastCode = code;
            if (code != 200) {
                lastErr = "";
                try { InputStream es = c.getErrorStream(); if (es != null) { ByteArrayOutputStream eb = new ByteArrayOutputStream(); byte[] b2 = new byte[4096]; int q;
                    while ((q = es.read(b2)) > 0 && eb.size() < 8000) eb.write(b2, 0, q); es.close();
                    String m = new JSONObject(eb.toString("UTF-8")).optJSONObject("error") != null ? new JSONObject(eb.toString("UTF-8")).getJSONObject("error").optString("message", "") : "";
                    lastErr = m.replaceAll("AIza[0-9A-Za-z_\\-]{20,}", "•••").replaceAll("\\s+", " ");
                    if (lastErr.length() > 140) lastErr = lastErr.substring(0, 140); } } catch (Throwable ignored) {}
                return null;
            }
            InputStream is = c.getInputStream(); ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[16384]; int k;
            while ((k = is.read(buf)) > 0) bo.write(buf, 0, k); is.close();
            return new JSONObject(bo.toString("UTF-8"));
        } catch (Throwable ex) { lastCode = -1; return null; }
        finally { if (c != null) try { c.disconnect(); } catch (Exception ignored) {} }
    }

    static String firstText(JSONObject r) {
        try {
            JSONArray parts = r.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) { JSONObject p = parts.getJSONObject(i); if (p.has("text") && !p.optBoolean("thought", false)) sb.append(p.getString("text")); }
            return sb.toString();
        } catch (Exception ex) { return null; }
    }
}
