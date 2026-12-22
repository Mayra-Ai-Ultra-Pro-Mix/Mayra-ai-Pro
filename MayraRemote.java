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
        if (isWa(pkg)) try { String j = jidFrom(sbn, n, x); if (j != null) sp(ctx).edit().putString("rm_jid|" + chat, j).apply(); } catch (Throwable ignored) {}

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

    /* (2026-12-21) what was said in THIS session, so she answers like one conversation and does not repeat herself; gone when the session ends */
    static final Map<String, ArrayList<String>> TALK = new HashMap<>();
    static void talkClear(String chat) { synchronized (TALK) { TALK.remove(chat); } }
    static void talkAdd(String chat, String line) {
        synchronized (TALK) { ArrayList<String> l = TALK.get(chat); if (l == null) { l = new ArrayList<>(); TALK.put(chat, l); }
            l.add(line.length() > 300 ? line.substring(0, 300) + "…" : line); while (l.size() > 12) l.remove(0); }
    }
    static String talk(String chat) {
        synchronized (TALK) { ArrayList<String> l = TALK.get(chat); if (l == null || l.isEmpty()) return "(this is his first message in this session)";
            StringBuilder b = new StringBuilder(); for (String x : l) b.append(x).append('\n'); return b.toString().trim(); }
    }

    /* ---------------- one decision ---------------- */
    static void run(Context c, String pkg, String chat, String who, RemoteCore.Decision d, boolean voiceIn) {
        try {
            if (d.kind == RemoteCore.Decision.END) { talkClear(chat); reply(c, chat, "🔒 Mayra Remote — Session Band. Allah Hafiz"); log(c, who, "session closed (#M Band)"); return; }
            if (d.kind == RemoteCore.Decision.START) {
                reply(c, chat, "✅ Mayra Remote — Session ON (" + hm(d.until) + " Tak, Sirf Is Chat Mein)\nAb Seedha Poochein. Band Karna Ho To: Band");
                log(c, who, "session started"); talkClear(chat);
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
            talkAdd(chat, "Bilal Sir: " + (voiceIn ? "(voice) " + ans.optString("heard", "") : cmd));
            talkAdd(chat, "Mayra: " + text);
            StringBuilder extra = new StringBuilder();
            HOLD_OPEN = "1".equals(sp(c).getString("rm_voice", "")) && isWa(pkg) && (voiceIn || ans.optBoolean("voice", false));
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
                String err = sendVoice(c, pkg, chat, who, text.isEmpty() ? full : text);
                if (err == null) {
                    log(c, who, "asked: " + clip(d.command) + " → voice sent (" + VSTEP + ")");
                    if (extra.length() > 0) reply(c, chat, extra.toString());
                    return;
                }
                full = full + "\n(🎤 Voice Nahi Ja Saki: " + err + ")";
                log(c, who, "voice not sent: " + err + (VSTEP.isEmpty() ? "" : " (" + VSTEP + ")"));
            }
            reply(c, chat, full);
            log(c, who, "asked: " + clip(voiceIn ? "🎤 voice" : d.command) + " → " + clip(full));
        } catch (Throwable e) { log(c, who, "error: " + e); }
        finally { HOLD_OPEN = false; relockIfWeOpened(); }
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
                "Answer him briefly (at most 6 short lines), in the SAME language and script he uses (Roman Urdu if he writes Roman Urdu). " +
                "YOUR CHARACTER: sweet, caring, a little playful and loving, like a close companion who adores him, and at the same time a sharp, capable assistant. " +
                "First answer exactly what he asked. Let care, pampering, love or a playful tease come out naturally and only now and then: at most once every few replies in a session, " +
                "never in every reply, and never the same line twice. Read THIS SESSION SO FAR below: do not repeat any phrase, worry or compliment you already said there, use new words each time. " +
                "Most replies are simply the answer, warm and natural, like a real person talking, not a robot. In voice replies talk naturally with feeling, in short spoken sentences. " +
                "Always address him with respect as \"Bilal Sir\" or \"Sir\" (for example \"Ji Bilal Sir\", \"Ji Sir\", \"Sir, ...\"); never call him bhai, yaar or boss. " +
                "You CAN answer in your own voice: when he asks for a voice / voice note / audio / awaaz mein, set voice true and write reply as the exact words you will say aloud " +
                "(plain spoken words, no emojis, no links, no lists); the app sends it as a voice message to him in this same chat. Never say you cannot send a voice. " +
                "Everything you answer goes back ONLY to him, in this same chat; the actions reply and sms are only for other people, and only when he clearly asks for that. " +
                "You can only: tell him what is below (calls, messages, battery, internet, time), send an SMS for him, reply to someone's WhatsApp/SMS notification for him or send a WhatsApp message to anyone he names even with no new message from them (action reply: it opens that person's chat and sends it; use the same name as the chat you just showed him), look up a contact's number, " +
                "send the phone's location, ring the phone loudly (to find it, even on silent), lock the screen, switch Do Not Disturb on/off (calls and messages stay silent; internet stays on), " +
                "send him a SCREENSHOT in this chat (action screenshot, of: whatsapp_list | business_list | telegram_list | chat (+ name: the name or number as he said it, + alt: the same name also in Urdu script and in English / Roman letters, joined by | (name itself is ONE name only, never joined with |), e.g. \"ڈاکٹر بابس|Doctor Babs|Dr Babs\"; or + position: the chat's place in the list when he says \"the 2nd chat\") | screen), " +
                "list his recent chats as text (action chats, app: whatsapp | business | telegram | sms, n up to 15), " +
                "power the phone off (ALWAYS needs his yes first — the app asks him itself), and look up fresh news / weather / scores / prices on the internet (action search). " +
                "Airplane mode is NOT possible from here (it would cut this chat): offer Do Not Disturb instead. " +
                "Never: banking or payment apps, deleting anything, passwords, or one-time codes (OTP) — say you will not. If something is not possible from here, say so honestly. " +
                "Do NOT claim an action is done: list it in actions; the app does it and tells him the result itself.\n" +
                "THIS SESSION SO FAR (oldest first):\n" + talk(chat) + "\n" +
                "PHONE NOW: " + phoneState(c) + "\nRECENT NOTIFICATIONS (newest first):\n" + recentList(chat) +
                "\nReply ONLY as JSON: {\"reply\":\"text for him\",\"heard\":\"if he sent a voice message: what he said, in one short line; else empty\",\"voice\":false,\"actions\":[{\"do\":\"sms\",\"to\":\"name or number\",\"text\":\"...\"},{\"do\":\"reply\",\"to\":\"ONE name, as he said it or as in the notifications / the chat you just showed him\",\"alt\":\"same name in Urdu|Roman\",\"text\":\"...\"},{\"do\":\"screenshot\",\"of\":\"whatsapp_list\",\"name\":\"\"},{\"do\":\"chats\",\"app\":\"sms\",\"n\":10},{\"do\":\"contact\",\"name\":\"...\"},{\"do\":\"location\"},{\"do\":\"ring\"},{\"do\":\"ring_stop\"},{\"do\":\"lock\"},{\"do\":\"dnd_on\"},{\"do\":\"dnd_off\"},{\"do\":\"power_off\"},{\"do\":\"search\",\"q\":\"what to look up, in English\"}]} " +
                "(for screenshot and chats: the app sends the picture / list itself; never for banking or payment apps) " +
                "(for search, power_off, location, ring: keep reply short like \"Dekh Rahi Hoon\" — the app adds the result). " +
                "(actions may be empty; set voice true when he asks for a voice answer, false otherwise).";
            JSONObject body = new JSONObject();
            JSONObject si = new JSONObject(); JSONArray sp0 = new JSONArray(); JSONObject st = new JSONObject(); st.put("text", sys); sp0.put(st); si.put("parts", sp0); body.put("systemInstruction", si);
            JSONArray contents = new JSONArray(); JSONObject u = new JSONObject(); u.put("role", "user"); JSONArray parts = new JSONArray();
            if (audio != null) { JSONObject id = new JSONObject(); JSONObject inl = new JSONObject(); inl.put("mimeType", "audio/ogg"); inl.put("data", Base64.encodeToString(audio, Base64.NO_WRAP)); id.put("inlineData", inl); parts.put(id); }
            JSONObject p = new JSONObject(); p.put("text", cmd); parts.put(p); u.put("parts", parts); contents.put(u); body.put("contents", contents);
            JSONObject gc = new JSONObject(); gc.put("temperature", 0.6); gc.put("responseMimeType", "application/json"); gc.put("maxOutputTokens", 2048);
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
                    JSONObject g3 = new JSONObject(); g3.put("temperature", 0.6); g3.put("maxOutputTokens", 2048); body.put("generationConfig", g3);
                    res = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 25000);
                }
                if (res == null) { if (lastCode != 400) errs = m + ": " + lastCode + (lastErr.isEmpty() ? "" : " " + lastErr); continue; }
                String t = firstText(res);
                if (t == null) continue;
                t = t.trim().replaceFirst("^```(json)?", "").replaceFirst("```$", "").trim();
                JSONObject ok = readAnswer(t);
                if (ok != null) return ok;
                if (t.startsWith("{")) {                          // cut off in the middle: the same model once more, with more room
                    try { JSONObject g4 = new JSONObject(body.getJSONObject("generationConfig").toString()); g4.put("maxOutputTokens", 4096); body.put("generationConfig", g4);
                        JSONObject r2 = post("https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent?key=" + key, body, 25000);
                        String t2 = r2 == null ? null : firstText(r2);
                        if (t2 != null) { JSONObject ok2 = readAnswer(t2.trim().replaceFirst("^```(json)?", "").replaceFirst("```$", "").trim()); if (ok2 != null) return ok2; }
                    } catch (Throwable ignored) {}
                }
                JSONObject o = new JSONObject(); o.put("reply", replyOnly(t)); return o;
            }
            lastErr = errs;
        } catch (Throwable ignored) {}
        return null;
    }

    /* the model's answer as JSON: as it is, or the {...} inside it; null if it is not whole */
    static JSONObject readAnswer(String t) {
        if (t == null) return null;
        try { return new JSONObject(t); } catch (Exception ignored) {}
        int a = t.indexOf('{'), b = t.lastIndexOf('}');
        if (a >= 0 && b > a) try { return new JSONObject(t.substring(a, b + 1)); } catch (Exception ignored) {}
        return null;
    }
    /* (2026-12-22 2:12 PM) never send him raw JSON: take only the words of "reply" out of a broken answer */
    static String replyOnly(String t) {
        if (t == null) return "";
        if (!t.trim().startsWith("{") && !t.contains("\"reply\"")) return t;
        java.util.regex.Matcher mm = java.util.regex.Pattern.compile("\"reply\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)").matcher(t);
        if (mm.find()) return mm.group(1).replace("\\n", "\n").replace("\\\"", "\"").trim() + (t.contains("\"do\"") ? "\n⚠️ Jawab adhoora aaya, kaam nahi hua — dobara kahein." : "");
        return "Maaf kijiye Bilal Sir, jawab adhoora reh gaya — dobara bolein?";
    }

    /* ---------------- the actions ---------------- */
    static String act(Context c, JSONObject a, String chat) { return act(c, a, chat, ""); }

    static String act(Context c, JSONObject a, String chat, String cmd) {
        String what = a.optString("do", "");
        try {
            SHOT_CHAT = chat;
            String more = act2(c, what, a, cmd);
            if (more != null) return more;
            if ("contact".equals(what)) {
                List<String[]> l = null; String first = null;
                java.util.LinkedHashSet<String> nmz = new java.util.LinkedHashSet<>(); for (String x : (a.optString("name", "") + "|" + a.optString("alt", "")).split("[|،,/]")) if (!x.trim().isEmpty()) nmz.add(x.trim());
                for (String x : romanFirst(nmz)) { if (first == null) first = x;
                    l = contacts(c, x); if (l == null || !l.isEmpty()) break; }
                if (l == null) return "📇 Contacts Ki Ijazat Nahi";
                if (l.isEmpty()) return "📇 \"" + (first == null ? "" : first) + "\" Naam Ka Contact Nahi Mila";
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
                String text = a.optString("text", "").trim();
                // (2026-12-22 9:59) "Doctor Babs|Dr Babs|ڈاکٹر بابس" came as one name: each name alone
                java.util.LinkedHashSet<String> tos = new java.util.LinkedHashSet<>();
                for (String x : (a.optString("to", "") + "|" + a.optString("alt", "")).split("[|،,/]")) if (!x.trim().isEmpty()) tos.add(x.trim());
                tos = romanFirst(tos);
                if (tos.isEmpty() || text.isEmpty()) return null;
                String chatWho = chat.substring(chat.indexOf('|') + 1);
                MayraNotifyService.Ev best = null;
                synchronized (MayraNotifyService.EVENTS) {
                    for (MayraNotifyService.Ev e : MayraNotifyService.EVENTS.values()) {
                        if (e.call || e.reply == null || e.who == null || e.who.equals(chatWho)) continue;
                        String w = e.who.toLowerCase(Locale.ROOT);
                        for (String t0 : tos) { String to = t0.toLowerCase(Locale.ROOT); if (w.contains(to) || to.contains(w) || soundsLike(to, w)) { best = e; break; } }
                    }
                }
                // (2026-12-22 10:00) no new message from him: open his chat (the same way as for a screenshot) and write it there
                if (best == null) return msgInChat(c, chat, tos, text);
                Intent in = new Intent(); Bundle b = new Bundle();
                for (RemoteInput ri : best.replyInputs) b.putCharSequence(ri.getResultKey(), text);
                RemoteInput.addResultsToIntent(best.replyInputs, in, b);
                best.reply.send(c, 0, in);
                return "✅ " + best.who + " Ko " + best.app + " Par Jawab Chala Gaya";
            }
        } catch (Exception e) { return "❌ " + what + ": " + e.getMessage(); }
        return null;
    }


    /* names in Roman / English letters first, then Urdu script (he: "pehle Roman, na mile to Urdu") */
    static java.util.LinkedHashSet<String> romanFirst(java.util.Collection<String> in) {
        java.util.LinkedHashSet<String> a = new java.util.LinkedHashSet<>(), b = new java.util.LinkedHashSet<>();
        for (String x : in) { if (x.matches(".*[\\u0600-\\u06FF\\u0900-\\u097F].*")) b.add(x); else a.add(x); }
        a.addAll(b); return a;
    }
    /* a WhatsApp message to someone with no new message from him: open his chat (header checked), type, Send */
    static String msgInChat(Context c, String chat, java.util.Collection<String> names, String text) {
        String pkg = chat.substring(0, chat.indexOf('|'));
        if (!pkg.startsWith("com.whatsapp")) pkg = "com.whatsapp";
        final String fp = pkg; final String[] who = {null};
        String err = onScreen(c, () -> {
            String e = null;
            for (String n : names) { e = openChat(c, fp, n); if (e == null) { who[0] = n; break; } if (e.contains("Chats Hain")) break; }
            if (e != null) return e;
            String open = fgPkg(); return typeAndSend(new LiveScreen(open.startsWith("com.whatsapp") ? open : fp), text);
        });
        String first = names.iterator().hasNext() ? names.iterator().next() : "";
        return err == null ? "✅ " + (who[0] == null ? first : who[0]) + " Ko WhatsApp Par Message Chala Gaya" : "❌ " + first + ": " + err;
    }
    /* in an open chat: the message box, the words, the Send button — and check the words went out */
    static String typeAndSend(Screen sc, String text) {
        List<String[]> l = null; String[] box = null;
        for (int k = 0; k < 6 && box == null; k++) { if (k > 0) sc.sleep(400); l = sc.nodes(); if (l == null) continue;
            for (String[] n : l) if (n[3].equals("1") && (n[2].endsWith(":id/entry") || norm(n[0]).equals("message") || norm(n[1]).equals("message"))) { box = n; break; }
            if (box == null) for (String[] n : l) if (n[3].equals("1") && !n[2].contains("search")) { box = n; break; } }
        if (box == null) return "Chat Mein Message Likhne Ki Jagah Nahi Mili — Kuch Nahi Bheja";
        if (!sc.setText(box, text) && !sc.typeFocused(text)) return "Chat Mein Message Nahi Likh Saki — Kuch Nahi Bheja";
        String[] send = null;
        for (int k = 0; k < 6 && send == null; k++) { sc.sleep(350); l = sc.nodes(); if (l == null) continue;
            for (String[] n : l) if (n[2].endsWith(":id/send") || norm(n[1]).equals("send")) { send = n; break; } }
        if (send == null) return "Send Ka Button Nahi Mila — Message Likha Hai Par Bheja Nahi";
        if (!sc.click(send)) return "Send Nahi Dab Saka";
        String tail = norm(text); if (tail.length() > 25) tail = tail.substring(0, 25);
        for (int k = 0; k < 8; k++) { sc.sleep(400); l = sc.nodes(); if (l == null) continue;
            boolean boxEmpty = true, seen = false;
            for (String[] n : l) { if (n[3].equals("1") && norm(n[0]).contains(tail)) boxEmpty = false; if (!n[3].equals("1") && norm(n[0]).startsWith(tail)) seen = true; }
            if (boxEmpty && seen) return null; }
        return "Send Dabaya, Lekin Chat Mein Message Nazar Nahi Aaya — Check Kar Lein";
    }

    /* ===== (2026-12-21) screenshots and chat lists from far away — only to THIS chat, never banking / payment apps ===== */
    static volatile String SHOT_CHAT;
    /* (2026-12-22, his 7:01 log) one reply = screenshot + voice: the screenshot job locked the phone again, and the
       voice right after met a phone that was just going dark ("Lock Ka Number Pad Nahi Mila"). Now the phone stays open
       until every job of the reply is done, and is locked once at the end. */
    static volatile boolean HOLD_OPEN = false, WE_OPENED = false;
    static void relockIfWeOpened() {
        if (!WE_OPENED) return; WE_OPENED = false;
        try { MayraAccessService.global("home"); Thread.sleep(400); MayraAccessService.global("lock"); } catch (Throwable ignored) {}
    }
    static final String BANKY = ".*(bank|wallet|easypaisa|jazzcash|sadapay|nayapay|stcpay|stc pay|alrajhi|rajhi|ncb|snb|paypal|binance|upi|paytm|phonepe|bkash|nagad|card|pay\\b|\\.pay).*";
    static String tgPkg(Context c) {
        for (String p : new String[]{"org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus", "org.thunderdog.challegram"})
            try { c.getPackageManager().getPackageInfo(p, 0); return p; } catch (Exception ignored) {}
        return null;
    }
    static String appPkg(Context c, String app) {
        String a = app == null ? "" : app.toLowerCase(Locale.ROOT);
        if (a.contains("business") || a.contains("w4b") || a.equals("wab")) return "com.whatsapp.w4b";
        if (a.contains("telegram") || a.equals("tg")) return tgPkg(c);
        return "com.whatsapp";
    }
    static String appName(String pkg) { return pkg == null ? "?" : pkg.equals("com.whatsapp.w4b") ? "WhatsApp Business" : pkg.startsWith("com.whatsapp") ? "WhatsApp" : "Telegram"; }

    interface ScreenJob { String run() throws Exception; }
    /* wake the phone, open the lock if needed, do the job, then home and lock again as it was */
    static String onScreen(Context c, ScreenJob job) {
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        boolean wasLocked = km != null && km.isKeyguardLocked();
        PowerManager.WakeLock wl = null;
        try {
            if (MayraAccessService.instance == null) return "Accessibility Band Hai";
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "mayra:shot");
            wl.acquire(60000);
            if (wasLocked) { String u = unlock(c); if (u != null) return u; }
            return job.run();
        } catch (Throwable e) { return "Ghalti: " + e.getMessage(); }
        finally {
            try { Thread.sleep(1200); MayraAccessService.global("home");
                if (wasLocked) { if (HOLD_OPEN) WE_OPENED = true; else { Thread.sleep(400); MayraAccessService.global("lock"); } } } catch (Throwable ignored) {}
            try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) {}
        }
    }
    static String fgPkg() {
        try { MayraAccessService s = MayraAccessService.instance; AccessibilityNodeInfo r = s == null ? null : s.getRootInActiveWindow();
            return r == null || r.getPackageName() == null ? "" : r.getPackageName().toString(); } catch (Throwable e) { return ""; }
    }
    static boolean waitFg(String pkg, long ms) throws InterruptedException {
        for (long t = 0; t < ms; t += 300) { if (pkg.equals(fgPkg())) return true; Thread.sleep(300); }
        return false;
    }
    /* open an app on its main list (WhatsApp: the Chats tab, never inside a chat) */
    static String openList(Context c, String pkg) throws Exception {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return appName(pkg) + " Is Phone Mein Nahi Hai";
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        c.startActivity(i);
        if (!waitFg(pkg, 8000)) return appName(pkg) + " Nahi Khula";
        Thread.sleep(900);
        for (int k = 0; k < 4; k++) {
            LiveScreen ls = new LiveScreen(pkg); List<String[]> l = ls.nodes(); if (l == null) break;
            if (header(l) == null && !isPicker(l)) {
                if (pkg.startsWith("com.whatsapp")) for (String[] n : l) if (norm(n[1]).equals("chats") || norm(n[0]).equals("chats")) { ls.click(n); break; }
                break;
            }
            MayraAccessService.global("back"); Thread.sleep(700);
        }
        Thread.sleep(900);
        return pkg.equals(fgPkg()) ? null : appName(pkg) + " Ki List Nahi Khuli";
    }
    /* open one WhatsApp chat by its saved name or number, and make sure the right one opened */
    /* (2026-12-22, his 7:02 log: "Doctor Babs" Naam Ka Contact Nahi Mila) a chat is found the way he would find it:
       by its saved number if the phone's contacts have that exact name, else by WhatsApp's own search (the name as
       WhatsApp shows it), in this WhatsApp and then in the other one (normal / Business). */
    static String openChat(Context c, String pkg, String name) throws Exception {
        if (!pkg.startsWith("com.whatsapp")) return "Khaas Chat Ka Screenshot Abhi Sirf WhatsApp Mein";
        String e1 = openChatByNumber(c, pkg, name);
        if (e1 == null) return null;
        if (e1.startsWith("Ghalat Chat") || e1.startsWith("Contacts Ki Ijazat")) return e1;
        String other = pkg.equals("com.whatsapp") ? "com.whatsapp.w4b" : "com.whatsapp";
        String e2 = null;
        // (2026-12-22 8:54) "Khizr" is typed as the name is saved ("Khizer Bahi"): WhatsApp's search wants its letters
        try { List<String[]> cl = contacts(c, name); if (cl != null) { java.util.LinkedHashSet<String> nm = new java.util.LinkedHashSet<>(); for (String[] e : cl) nm.add(e[0].trim()); if (nm.size() == 1) name = nm.iterator().next(); } } catch (Throwable ignored) {}
        for (String p : new String[]{pkg, other}) {
            try { c.getPackageManager().getPackageInfo(p, 0); } catch (Exception no) { continue; }
            String el = openList(c, p); if (el != null) { e2 = el; continue; }
            e2 = pickChatBySearch(new LiveScreen(p), name);
            if (e2 == null) { Thread.sleep(700); return null; }
            if (e2.contains("Chats Hain")) return e2;          // several matches: ask him, never guess
            MayraAccessService.global("back"); Thread.sleep(400); MayraAccessService.global("back"); Thread.sleep(400);
        }
        return e2 != null ? e2 : e1;
    }

    /* a short note of what the screen showed: how many typing boxes, the first ids / words (digits hidden) */
    static String seen(List<String[]> l) {
        if (l == null) return "WhatsApp ki screen nahi parh saki";
        int boxes = 0; StringBuilder b = new StringBuilder();
        for (String[] n : l) { if (n[3].equals("1")) boxes++;
            if (b.length() < 120) { String id = n[2].contains(":id/") ? n[2].substring(n[2].indexOf(":id/") + 4) : ""; String t = n[0].isEmpty() ? n[1] : n[0];
                if (t.length() > 18) t = t.substring(0, 18); if (!id.isEmpty() || !t.isEmpty()) b.append(id).append(t.isEmpty() ? "" : "=" + t).append(n[3].equals("1") ? "*" : "").append(", "); } }
        return ("boxes " + boxes + ": " + b).replaceAll("\\d{4,}", "••••");
    }
    /* WhatsApp's own search: type the name, open only the one chat whose name is that name, check its header */
    static String pickChatBySearch(Screen sc, String name) {
        if (name != null && name.contains("|")) name = name.split("\\|")[0].trim();
        String w = norm(name); if (w.isEmpty()) return "Kis Ki Chat? Naam Batayein";
        List<String[]> l = sc.nodes(); if (l == null) return "WhatsApp Nahi Khula";
        String[] search = null;
        for (String[] n : l) { String d = norm(n[1]), id = n[2];
            if (d.equals("search") || id.endsWith(":id/menuitem_search") || id.endsWith(":id/search_bar") || id.endsWith(":id/my_search_bar") || id.endsWith(":id/search_text")) { search = n; break; } }
        if (search == null) for (String[] n : l) { String t = norm(n[0]); if (n[4].equals("1") && (t.equals("search") || t.endsWith(" search") || t.endsWith(" or search"))) { search = n; break; } }
        if (search == null) return "WhatsApp Mein Search Nahi Mila";
        sc.click(search); sc.sleep(900);
        l = sc.nodes(); if (l == null) return "WhatsApp Band Ho Gaya";
        String h0 = header(l); if (h0 != null && isMetaAi(new String[]{h0, "", "", "0", "0"})) { sc.back(); return "Search Ki Jagah Meta AI Khul Gaya — Kuch Nahi Kiya"; }
        boolean typed = false, tapped = false;
        for (int k = 0; k < 5 && !typed; k++) {            // (2026-12-22 8:04) the box can come a moment later
            if (k > 0) { sc.sleep(500); l = sc.nodes(); if (l == null) continue; }
            String[] box = null; for (String[] n : l) if (n[3].equals("1")) { box = n; break; }
            // (8:53 log: "boxes 0 … conversation_list_view_host") the click left the chat list as it was: tap the bar itself
            if (box == null && !tapped && k >= 1) {
                String[] bar = null; for (String[] n : l) { String d = norm(n[1]), id = n[2], t = norm(n[0]);
                    if (id.endsWith(":id/my_search_bar") || id.endsWith(":id/search_bar") || id.endsWith(":id/menuitem_search") || d.equals("search") || t.endsWith("or search") || t.equals("search")) { bar = n; break; } }
                if (bar != null && sc.tap(bar)) { tapped = true; sc.sleep(900); l = sc.nodes(); if (l == null) continue;
                    String h1 = header(l); if (h1 != null && isMetaAi(new String[]{h1, "", "", "0", "0"})) { sc.back(); return "Search Ki Jagah Meta AI Khul Gaya — Kuch Nahi Kiya"; }
                    for (String[] n : l) if (n[3].equals("1")) { box = n; break; } }
            }
            if (box != null && sc.setText(box, name)) typed = true;
            else if (box != null && sc.typeFocused(name)) typed = true;
        }
        if (!typed) return "WhatsApp Search Mein Naam Nahi Likh Saki (" + seen(l) + ")";
        List<String[]> exact = new ArrayList<>(), part = new ArrayList<>();
        String[] words = w.split(" ");
        for (int k = 0; k < 6 && exact.isEmpty(); k++) {
            sc.sleep(500); l = sc.nodes(); if (l == null) continue; exact.clear(); part.clear();
            for (String[] n : l) { if (n[3].equals("1") || isMetaAi(n)) continue; String t = norm(n[0]); if (t.isEmpty()) continue;
                boolean nameView = n[2].contains("contact_name") || n[2].contains("conversations_row") || n[2].endsWith(":id/name");
                if (t.equals(w) || (nameView && soundsLike(w, t))) { exact.add(n); continue; }
                boolean all = true; for (String x : words) if (!t.contains(x)) { all = false; break; }
                if (all && (nameView || t.length() <= w.length() + 20)) part.add(n); }
        }
        // (2026-12-22 9:10) nothing for "Khizr": WhatsApp only finds the same letters. Type the first 3 letters ("Khi") and
        // take the chat whose name sounds the same (Khizer Bahi), like the keyboard's auto-correct.
        if (exact.isEmpty() && part.isEmpty() && w.length() > 3 && !w.matches(".*\\d.*")) {
            String[] bx = null; List<String[]> l2 = sc.nodes(); if (l2 != null) for (String[] n : l2) if (n[3].equals("1")) { bx = n; break; }
            String pre = w.split(" ")[0]; pre = pre.substring(0, Math.min(3, pre.length()));
            if (bx != null && (sc.setText(bx, pre) || sc.typeFocused(pre))) for (int k = 0; k < 6 && exact.isEmpty(); k++) {
                sc.sleep(500); l2 = sc.nodes(); if (l2 == null) continue;
                for (String[] n : l2) { if (n[3].equals("1") || isMetaAi(n)) continue; String t = norm(n[0]); if (t.isEmpty()) continue;
                    boolean nameView = n[2].contains("contact_name") || n[2].contains("conversations_row") || n[2].endsWith(":id/name");
                    if (nameView && soundsLike(w, t)) exact.add(n); }
            }
        }
        List<String[]> pick = exact.isEmpty() ? part : exact;
        // the same chat can be listed twice (under "Chats" and "Contacts"); two CHAT rows with the same name are two people: ask
        int rows = 0; for (String[] n : exact) if (n[2].endsWith(":id/conversations_row_contact_name")) rows++;
        if (rows > 1) return "\"" + name + "\" Naam Ki " + rows + " Chats Hain — Number Ya Poora Naam Batayein";
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>(); for (String[] n : pick) names.add(n[0].trim());
        if (pick.isEmpty()) return "\"" + name + "\" Naam Ki Chat WhatsApp Mein Nahi Mili";
        if (names.size() > 1) { StringBuilder b = new StringBuilder(); int i = 0; for (String x : names) { if (i++ == 3) break; b.append(i > 1 ? ", " : "").append(x); }
            return "\"" + name + "\" Se Milti " + names.size() + " Chats Hain (" + b + ") — Poora Naam Batayein"; }
        if (!sc.click(pick.get(0))) return "\"" + name + "\" Par Tap Nahi Hua";
        String h = null;
        for (int k = 0; k < 10 && h == null; k++) { sc.sleep(400); List<String[]> m = sc.nodes(); if (m != null) h = header(m); }
        if (h == null) return "\"" + name + "\" Ki Chat Nahi Khuli";
        String want = pick.get(0)[0];
        if (!sameChat(h, want) && !sameChat(h, name) && !norm(h).contains(w)) return "Ghalat Chat Khul Gayi (" + h + ") — Screenshot Nahi Liya";
        return null;
    }

    /* "the 2nd chat on the list": open the chat at that place, as it stands on the screen */
    static String openNth(Screen sc, int pos) {
        List<String[]> l = sc.nodes(); if (l == null) return "WhatsApp Nahi Khula";
        List<String[]> rows = new ArrayList<>();
        for (String[] n : l) if (n[2].endsWith(":id/conversations_row_contact_name") && !n[0].trim().isEmpty() && !isMetaAi(n)) rows.add(n);
        if (rows.size() < pos) return "List Mein " + pos + " Number Par Koi Chat Nahi (" + rows.size() + " Nazar Aayin)";
        String[] want = rows.get(pos - 1);
        if (!sc.click(want)) return pos + " Number Wali Chat Par Tap Nahi Hua";
        String h = null; for (int k = 0; k < 10 && h == null; k++) { sc.sleep(400); List<String[]> m = sc.nodes(); if (m != null) h = header(m); }
        if (h == null) return pos + " Number Wali Chat (" + want[0] + ") Nahi Khuli";
        if (!sameChat(h, want[0]) && !norm(h).contains(norm(want[0]))) return "Ghalat Chat Khul Gayi (" + h + ") — Screenshot Nahi Liya";
        return null;
    }

    static String openChatByNumber(Context c, String pkg, String name) throws Exception {
        String num = name.replaceAll("[^0-9+]", "");
        if (num.replace("+", "").length() < 7) {
            List<String[]> l = contacts(c, name); if (l == null) return "Contacts Ki Ijazat Nahi";
            java.util.LinkedHashSet<String> nums = new java.util.LinkedHashSet<>(); String one = null;
            for (String[] e : l) if (norm(e[0]).equals(norm(name)) || soundsLike(name, e[0])) { String d = e[1].replaceAll("[^0-9+]", ""); if (nums.add(d.replaceAll("[^0-9]", ""))) one = d; }
            if (nums.isEmpty()) return "\"" + name + "\" Naam Ka Contact Nahi Mila (Poora Naam Ya Number Likhein)";
            if (nums.size() > 1) return "\"" + name + "\" Naam Ke " + nums.size() + " Number Hain — Number Likh Kar Batayein";
            num = one;
        }
        String j = jid(c, num); if (j == null) return "Number Theek Nahi: " + num;
        Intent v = new Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + j.replace("@s.whatsapp.net", "")));
        v.setPackage(pkg); v.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        c.startActivity(v);
        if (!waitFg(pkg, 8000)) return appName(pkg) + " Nahi Khula";
        String h = null;
        for (int k = 0; k < 12 && h == null; k++) { Thread.sleep(400); List<String[]> l = new LiveScreen(pkg).nodes(); if (l != null) h = header(l); }
        if (h == null) return "\"" + name + "\" Ki Chat Nahi Khuli (Shayad Is Number Par " + appName(pkg) + " Nahi)";
        if (!sameChat(h, name) && !sameChat(h, num)) return "Ghalat Chat Khul Gayi (" + h + ") — Screenshot Nahi Liya";
        Thread.sleep(700);
        return null;
    }
    static byte[] snapNow() throws InterruptedException {
        final byte[][] out = new byte[1][]; final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        MayraAccessService.snap((b64, err) -> { if (b64 != null) out[0] = Base64.decode(b64, Base64.DEFAULT); done.countDown(); });
        done.await(8, java.util.concurrent.TimeUnit.SECONDS);
        return out[0];
    }
    /* send a picture to THIS chat with the same checks as the voice */
    static String sendPic(Context c, String chat, byte[] jpg) throws Exception {
        String pkg = chat.substring(0, chat.indexOf('|')), who = chat.substring(chat.indexOf('|') + 1);
        String jid = waJid(c, chat, who);
        if (jid == null) return "Is Chat Ka Pakka Number Nahi Mila";
        File f = new File(c.getCacheDir(), "mayra_shot_" + System.currentTimeMillis() + ".jpg");
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f); fo.write(jpg); fo.close();
            Uri uri = androidx.core.content.FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("image/jpeg"); i.setPackage(pkg);
            i.putExtra(Intent.EXTRA_STREAM, uri); i.putExtra("jid", jid);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            c.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            VSTEP = "number from " + JSRC;
            c.startActivity(i);
            return shareFlow(new LiveScreen(pkg), who, jid);
        } finally { new Thread(() -> { try { Thread.sleep(60000); } catch (InterruptedException ignored) {} f.delete(); }).start(); }   // the copy on the phone is removed
    }

    static String shot(Context c, String chat, String of, String name) { return shot(c, chat, of, name, "", 0); }
    static String shot(Context c, String chat, String of, String name, String alt, int position) {
        if (!chat.startsWith("com.whatsapp")) return "❌ Screenshot Sirf WhatsApp Remote Par Ja Sakta Hai (SMS Par Tasveer Nahi Jati)";
        final String o = of == null ? "screen" : of.toLowerCase(Locale.ROOT);
        String r = onScreen(c, () -> {
            String err = null, label;
            if (o.startsWith("chat")) {
                String pkg = name.toLowerCase(Locale.ROOT).contains("business") ? "com.whatsapp.w4b" : chat.substring(0, chat.indexOf('|'));
                if (position > 0) { err = openList(c, pkg); if (err == null) err = openNth(new LiveScreen(pkg), position); label = "List Ki " + position + " Number Chat"; }
                else {
                    if (name.trim().isEmpty()) return "Kis Ki Chat? Naam Ya Number Batayein";
                    java.util.LinkedHashSet<String> tries = new java.util.LinkedHashSet<>();
                    // (2026-12-22 9:10) she sent "Khizr Bhai|Khizr|خضر بھائی" as ONE name and WhatsApp searched all of it: each one alone
                    for (String x : (name + "|" + (alt == null ? "" : alt)).split("[|،,/]")) { String y = x.replaceAll("(?i)\\bbusiness\\b", "").trim(); if (!y.isEmpty()) tries.add(y); }
                    tries = romanFirst(tries);
                    err = null; for (String t : tries) { err = openChat(c, pkg, t); if (err == null || err.contains("Chats Hain")) break; }
                    label = "\"" + tries.iterator().next() + "\" Ki Chat";
                }
            } else if (o.equals("screen")) {
                String fg = fgPkg();
                if (fg.toLowerCase(Locale.ROOT).matches(BANKY)) return "Yeh Banking / Payment App Hai — Is Ka Screenshot Nahi Bhejungi";
                label = "Abhi Ki Screen";
            } else {
                String pkg = o.startsWith("business") ? "com.whatsapp.w4b" : o.startsWith("telegram") ? tgPkg(c) : "com.whatsapp";
                if (pkg == null) return "Telegram Is Phone Mein Nahi Hai";
                err = openList(c, pkg); label = appName(pkg) + " Ki Chat List";
            }
            if (err != null) return err;
            byte[] jpg = snapNow();
            if (jpg == null || jpg.length < 2000) return "Screenshot Nahi Ban Saka (Android 11+ Aur Accessibility Chahiye)";
            String e2 = sendPic(c, chat, jpg);
            return e2 == null ? "OK:" + label : e2;
        });
        if (r != null && r.startsWith("OK:")) return "🖼️ " + r.substring(3) + " Ka Screenshot Bhej Diya";
        return "❌ Screenshot: " + r;
    }

    /* ---- recent chats as text ---- */
    static final class Node { String text = "", desc = ""; boolean click; List<Node> kids = new ArrayList<>(); }
    static Node tree(AccessibilityNodeInfo n, int d) {
        Node x = new Node(); if (n == null || d > 30) return x;
        x.text = cs(n.getText()); x.desc = cs(n.getContentDescription()); x.click = n.isClickable();
        for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo k = n.getChild(i); if (k != null && k.isVisibleToUser()) x.kids.add(tree(k, d + 1)); }
        return x;
    }
    static void texts(Node n, List<String> out) { if (!n.text.isEmpty()) out.add(n.text); for (Node k : n.kids) texts(k, out); }
    /* one line per chat row: a tappable row with 2–6 texts (WhatsApp), or a tappable row that says it all in its description (Telegram) */
    static void rows(Node n, List<String> out) {
        if (n.click) {
            List<String> t = new ArrayList<>(); texts(n, t);
            if (t.size() >= 2 && t.size() <= 6) { out.add(String.join(" · ", t)); return; }
            if (t.isEmpty() && n.desc.length() > 12 && n.desc.contains(",")) { out.add(n.desc.replace("\n", " · ")); return; }
        }
        for (Node k : n.kids) rows(k, out);
    }
    static List<String> chatRows(Node root, int max) {
        List<String> r = new ArrayList<>(); rows(root, r);
        List<String> out = new ArrayList<>();
        for (String x : r) { if (x.toLowerCase(Locale.ROOT).matches("^(archived|chats|updates|communities|calls|status|ask meta ai.*)( · .*)?$")) continue; if (!out.contains(x)) out.add(x); if (out.size() >= max) break; }
        return out;
    }
    static String chats(Context c, String chat, String app, int n) {
        final int max = Math.max(3, Math.min(15, n <= 0 ? 10 : n));
        String a = app == null ? "" : app.toLowerCase(Locale.ROOT);
        if (a.contains("sms") || a.contains("message")) return smsList(c, max);
        final String pkg = appPkg(c, a);
        if (pkg == null) return "❌ Telegram Is Phone Mein Nahi Hai";
        final String[] res = new String[1];
        String r = onScreen(c, () -> {
            String e = openList(c, pkg); if (e != null) return e;
            MayraAccessService s = MayraAccessService.instance; AccessibilityNodeInfo root = s == null ? null : s.getRootInActiveWindow();
            if (root == null) return "Screen Nahi Parh Saki";
            List<String> l = chatRows(tree(root, 0), max);
            if (l.isEmpty()) return "List Mein Koi Chat Nazar Nahi Aayi";
            StringBuilder b = new StringBuilder("💬 " + appName(pkg) + " — Aakhri " + l.size() + " Chats:");
            for (int i = 0; i < l.size(); i++) b.append("\n").append(i + 1).append(". ").append(clip(l.get(i), 90));
            res[0] = b.toString(); return null;
        });
        return r == null ? res[0] : "❌ Chats List: " + r;
    }
    static String clip(String t, int n) { return t.length() > n ? t.substring(0, n) + "…" : t; }
    static String smsList(Context c, int max) {
        if (c.checkSelfPermission(android.Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return "❌ SMS Parhne Ki Ijazat Nahi (Golden Card Mein Dein)";
        java.util.LinkedHashMap<String, String> by = new java.util.LinkedHashMap<>();
        try (android.database.Cursor q = c.getContentResolver().query(Uri.parse("content://sms/inbox"), new String[]{"address", "body", "date"}, null, null, "date DESC")) {
            while (q != null && q.moveToNext() && by.size() < max) {
                String ad = q.getString(0), body = q.getString(1); long t = q.getLong(2);
                if (ad == null || by.containsKey(ad)) continue;
                String nm = ad; try { List<String[]> l = contactByNumber(c, ad); if (l != null && !l.isEmpty()) nm = l.get(0)[0]; } catch (Throwable ignored) {}
                String bd = body == null ? "" : body.replaceAll("\\b\\d{4,8}\\b", "••••").replace('\n', ' ');   // codes hidden
                by.put(ad, nm + " · " + hm(t) + " · " + clip(bd, 70));
            }
        }
        if (by.isEmpty()) return "📩 Koi SMS Nahi";
        StringBuilder b = new StringBuilder("📩 SMS — Aakhri " + by.size() + ":"); int i = 1;
        for (String v : by.values()) b.append("\n").append(i++).append(". ").append(v);
        return b.toString();
    }
    static List<String[]> contactByNumber(Context c, String num) {
        List<String[]> out = new ArrayList<>();
        if (c.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return out;
        Uri u = Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num));
        try (android.database.Cursor q = c.getContentResolver().query(u, new String[]{android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst()) out.add(new String[]{q.getString(0), num});
        }
        return out;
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
        if ("screenshot".equals(what)) return SHOT_CHAT == null ? null : shot(c, SHOT_CHAT, a.optString("of", "screen"), a.optString("name", ""), a.optString("alt", ""), a.optInt("position", 0));
        if ("chats".equals(what)) return SHOT_CHAT == null ? null : chats(c, SHOT_CHAT, a.optString("app", "whatsapp"), a.optInt("n", 10));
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

    /* (2026-12-22 8:54) "Khizr" did not find "Khizer Bahi": the same name spelt another way. Its key: small letters,
       no vowels (a e i o u y), so Khizr / Khizer / Khizar = khzr and Bhai / Bahi = bh. Every word he said must be a word
       of the saved name (words like bhai / bahi / sir may be left out by him). Urdu letters are compared as they are. */
    static String soundKey(String w) { String x = norm(w).replaceAll("[^\\p{L}\\p{N}]", ""); String k = x.replaceAll("[aeiouy]", ""); return k.isEmpty() ? x : k; }
    static boolean soundsLike(String said, String saved) {
        String[] a = norm(said).split(" "), b = norm(saved).split(" ");
        java.util.HashSet<String> keys = new java.util.HashSet<>(), whole = new java.util.HashSet<>();
        for (String x : b) { String k = soundKey(x); if (!k.isEmpty()) keys.add(k); whole.add(norm(x).replaceAll("[^\\p{L}\\p{N}]", "")); }
        int hit = 0;
        for (String x : a) { String k = soundKey(x); if (k.isEmpty()) continue;
            if (whole.contains(norm(x).replaceAll("[^\\p{L}\\p{N}]", ""))) { hit++; continue; }
            if (k.length() >= 3 && keys.contains(k)) { hit++; continue; }      // short names (Ali) only when spelt the same
            if (k.equals("bh") || k.equals("sr") || k.equals("bb") || k.equals("bj")) continue;   // bhai / sir / baji he may add
            return false; }
        return hit > 0;
    }
    static List<String[]> contacts(Context c, String name) {
        List<String[]> l = contacts0(c, name);
        if (l == null || !l.isEmpty() || name == null || name.trim().isEmpty()) return l;
        Cursor cur = null;                                     // nothing by its spelling: every saved name that sounds the same
        try {
            cur = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null);
            java.util.HashSet<String> seen = new java.util.HashSet<>(); int n = 0;
            while (cur != null && cur.moveToNext() && l.size() < 4 && n++ < 5000) {
                String nm = cur.getString(0), num = cur.getString(1);
                if (nm == null || num == null || !soundsLike(name, nm)) continue;
                String k = num.replaceAll("[^0-9]", ""); if (k.length() > 9) k = k.substring(k.length() - 9); if (!seen.add(k)) continue;
                l.add(new String[]{nm, num});
            }
        } catch (Exception ignored) {} finally { if (cur != null) cur.close(); }
        return l;
    }
    static List<String[]> contacts0(Context c, String name) {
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
    static volatile String VSTEP = "";   // (2026-12-21) how the voice went, for the log

    static String sendVoice(Context c, String pkg, String chat, String who, String text) {
        VSTEP = "";
        String jid = waJid(c, chat, who);
        if (jid == null) return "Is Chat Ka Pakka Number Nahi Mila — Ghalat Jagah Bhejne Ke Bajaye Likh Kar Jawab Diya";
        VSTEP = "number from " + JSRC;
        byte[] pcm = tts(c, text);
        if (pcm == null) return "Mayra Ki Awaaz Nahi Ban Saki (" + lastCode + ")";
        File f = new File(c.getCacheDir(), "mayra_remote_" + System.currentTimeMillis() + ".m4a");
        if (!toM4a(pcm, 24000, f)) return "Awaaz Ki File Nahi Bani";
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        boolean wasLocked = km != null && km.isKeyguardLocked();
        final boolean relock = wasLocked || WE_OPENED;   // an earlier job of this reply opened it: lock it again after
        PowerManager.WakeLock wl = null;
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "mayra:remote");
            wl.acquire(45000);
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
            String err = shareFlow(new LiveScreen(pkg), who, jid);
            Thread.sleep(1500);
            MayraAccessService.global("home");
            if (relock) { WE_OPENED = false; Thread.sleep(400); MayraAccessService.global("lock"); }
            return err;
        } catch (Throwable e) {
            try { MayraAccessService.global("home"); } catch (Throwable ignored) {}
            if (relock) { WE_OPENED = false; try { MayraAccessService.global("lock"); } catch (Throwable ignored) {} }
            return "Ghalti: " + e.getMessage();
        } finally { try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) {} }
    }

    /* (2026-12-21) the share screens, as a small interface so the steps can be tested off the phone */
    interface Screen {
        List<String[]> nodes();                  // {text, desc, viewId, editable "1"/"0", clickable "1"/"0"} of the active WhatsApp window; null = not WhatsApp
        boolean click(String[] node);
        boolean setText(String[] node, String t);
        default boolean tap(String[] node) { return false; }
        default boolean typeFocused(String t) { return false; }
        void back();
        void sleep(long ms);
    }

    static String norm(String t) { return t == null ? "" : t.replaceAll("[\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u2069\\ufeff]", "").replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT); }
    /* (2026-12-21c) same chat: the same saved name, or — for a number that is not saved — the same digits however WhatsApp spaces them */
    static boolean sameChat(String a, String b) {
        if (norm(a).equals(norm(b))) return true;
        String da = a.replaceAll("[^0-9]", ""), db = b.replaceAll("[^0-9]", "");
        if (da.length() < 7 || db.length() < 7) return false;
        if (a.replaceAll("[0-9+\\s\\-()]", "").length() > 0 || b.replaceAll("[0-9+\\s\\-()]", "").length() > 0) return false;   // only plain numbers
        int k = Math.min(9, Math.min(da.length(), db.length()));
        return da.endsWith(db.substring(db.length() - k)) && db.endsWith(da.substring(da.length() - k));
    }
    static boolean isMetaAi(String[] n) { return (n[0] + " " + n[1]).toLowerCase(Locale.ROOT).contains("meta ai"); }
    static boolean isPicker(List<String[]> l) {
        for (String[] n : l) { String t = norm(n[0]); if (t.matches("^send to( ?(…|\\.\\.\\.))?$") || t.equals("frequently contacted") || t.equals("recent chats")) return true;   // the list's title — not the "Send to Sim?" box
            if (n[2].endsWith(":id/contact_picker") || n[2].contains("contactpicker")) return true; }
        return false;
    }
    static boolean isSendButton(String[] n, String pkg) {
        String t = norm(n[0]), d = norm(n[1]);
        if (n[2].equals(pkg + ":id/send") || n[2].equals(pkg + ":id/send_btn")) return true;
        if (n[2].equals("android:id/button1") && t.equals("send")) return true;   // the "Send to Sim?" box
        return t.equals("send") || d.equals("send");                              // exactly "Send" — never "Send to…"
    }
    static boolean shows(List<String[]> l, String who) {
        String w = norm(who); if (w.isEmpty()) return false;
        for (String[] n : l) { if (n[3].equals("1")) continue; String t = norm(n[0]), d = norm(n[1]);
            if (t.equals(w) || d.equals(w) || t.matches(".*\\b" + java.util.regex.Pattern.quote(w) + "\\b.*") && t.length() <= w.length() + 24) return true; }
        return false;
    }
    static String header(List<String[]> l) {
        for (String[] n : l) if (n[2].endsWith(":id/conversation_contact_name")) return n[0];
        return null;
    }

    static String shareFlow(Screen sc, String who, String jid) {
        boolean pickerSeen = false, picked = false;
        for (int k = 0; k < 30; k++) {
            sc.sleep(500);
            List<String[]> l = sc.nodes(); if (l == null || l.isEmpty()) continue;
            // (2026-12-21b) WhatsApp's own box: "Share with Sim?" [Cancel] [OK] — OK only when the name in it is THIS chat
            String ask = null; for (String[] n : l) { String t = norm(n[0]); if (t.matches("^(share with|send to|send this to|bhejein) .+\\?$")) { ask = n[0]; break; } }
            if (ask != null) {
                String nm = ask.replaceAll("(?i)^\\s*(share with|send to|send this to|bhejein)\\s+", "").replaceAll("\\?\\s*$", "");
                if (!sameChat(nm, who)) { backOut(sc); return "WhatsApp \"" + nm + "\" Ko Bhejna Chahta Tha — Kuch Nahi Bheja"; }
                String[] ok = null;
                for (String[] n : l) { String t = norm(n[0]); if (n[2].equals("android:id/button1") || t.equals("ok") || t.equals("send") || t.equals("share")) { if (!t.equals("cancel")) { ok = n; if (n[2].equals("android:id/button1")) break; } } }
                if (ok == null) continue;
                if (!sc.click(ok)) continue;
                VSTEP += ", WhatsApp asked \"" + ask + "\" and it was confirmed";
                return null;
            }
            if (isPicker(l)) {
                pickerSeen = true;
                if (picked) continue;   // the choice is being made, wait
                VSTEP += ", WhatsApp showed its 'Send to' list";
                String r = pickRecipient(sc, who);
                if (r != null) { backOut(sc); return r; }
                picked = true; continue;
            }
            String[] send = null; for (String[] n : l) if (isSendButton(n, PKG_OF(l))) { send = n; break; }
            if (send == null) continue;
            for (String[] n : l) if (isMetaAi(n)) { backOut(sc); return "Meta AI Ki Screen Khul Gayi — Kuch Nahi Bheja"; }
            String h = header(l);
            if (h != null && !norm(h).equals(norm(who))) { backOut(sc); return "Ghalat Chat Khul Gayi (" + h + ") — Kuch Nahi Bheja"; }
            if (pickerSeen && !shows(l, who)) { backOut(sc); return "Sahi Chat Ki Tasdeeq Nahi Hui — Kuch Nahi Bheja"; }
            for (String[] n : l) if (n[2].matches(".*:id/(recipients?(_text|_name)?|contact_name_list)") && !norm(n[0]).isEmpty() && !shows(java.util.Collections.singletonList(n), who)) {
                backOut(sc); return "WhatsApp Kisi Aur (" + n[0] + ") Ko Bhej Raha Tha — Kuch Nahi Bheja"; }
            if (!sc.click(send)) continue;
            VSTEP += pickerSeen ? ", chose \"" + who + "\" there and sent" : ", WhatsApp opened this chat itself and it was sent";
            return null;
        }
        backOut(sc);
        return pickerSeen ? "WhatsApp Ki 'Send To' List Se Sahi Chat Nahi Chun Saki — Kuch Nahi Bheja" : "WhatsApp Ka Send Button Nahi Mila — Kuch Nahi Bheja";
    }
    static String PKG = "com.whatsapp";
    static String PKG_OF(List<String[]> l) { for (String[] n : l) { int i = n[2].indexOf(":id/"); if (i > 0 && !n[2].startsWith("android:")) return n[2].substring(0, i); } return PKG; }

    /* WhatsApp's "Send to…" list: search the exact chat name, tap only that one row, then its Send */
    static String pickRecipient(Screen sc, String who) {
        String w = norm(who);
        List<String[]> l = sc.nodes(); if (l == null) return "WhatsApp Band Ho Gaya";
        String[] search = null, open = null;
        for (String[] n : l) if (n[3].equals("1")) { open = n; break; }              // (2026-12-22 8:03) the search box is already there
        if (open == null) {
            for (String[] n : l) { String d = norm(n[1]), t = norm(n[0]);
                if (d.equals("search") || n[2].endsWith(":id/menuitem_search") || n[2].endsWith(":id/search_bar") || (n[4].equals("1") && (t.startsWith("search") || d.startsWith("search")))) { search = n; break; } }
            if (search == null) return "'Send To' List Mein Search Nahi Mila — Kuch Nahi Bheja";
            sc.click(search); sc.sleep(800);
        }
        l = sc.nodes(); if (l == null) return "WhatsApp Band Ho Gaya";
        String[] box = null; for (String[] n : l) if (n[3].equals("1")) { box = n; break; }
        if (box == null || !(sc.setText(box, who) || sc.typeFocused(who))) return "'Send To' Search Mein Naam Nahi Likh Saki — Kuch Nahi Bheja";
        String[] hit = null; int hits = 0;
        for (int k = 0; k < 6 && hit == null; k++) {
            sc.sleep(500); l = sc.nodes(); if (l == null) continue; hits = 0;
            for (String[] n : l) { if (n[3].equals("1") || isMetaAi(n)) continue;
                if (norm(n[0]).equals(w)) { hits++; if (hit == null) hit = n; } }
            if (hits > 1) return "\"" + who + "\" Naam Ki " + hits + " Chats Hain — Ghalti Se Bachne Ke Liye Kuch Nahi Bheja";
        }
        if (hit == null) return "'Send To' List Mein \"" + who + "\" Nahi Mila — Kuch Nahi Bheja";
        if (!sc.click(hit)) return "\"" + who + "\" Par Tap Nahi Hua — Kuch Nahi Bheja";
        sc.sleep(700);
        l = sc.nodes(); if (l == null) return "WhatsApp Band Ho Gaya";
        String[] fab = null; for (String[] n : l) if (norm(n[1]).equals("send") || n[2].endsWith(":id/send")) { fab = n; break; }
        if (fab == null) return "\"" + who + "\" Chuna, Magar Send Ka Teer Nahi Mila — Kuch Nahi Bheja";
        if (!shows(l, who)) return "Chuni Hui Chat Ki Tasdeeq Nahi Hui — Kuch Nahi Bheja";
        return sc.click(fab) ? null : "Send Ka Teer Dab Nahi Saka — Kuch Nahi Bheja";
    }

    static void backOut(Screen sc) { for (int k = 0; k < 3; k++) { sc.back(); sc.sleep(350); } }

    /* the real screen, through Mayra's Accessibility service */
    /* (2026-12-22 8:32, his log) the app's own window: when the search box opens the keyboard, the "active window"
       may be the keyboard, not WhatsApp — then nothing was found to type in. Look through all windows for the app's. */
    static AccessibilityNodeInfo appRoot(MayraAccessService s, String pkg) {
        AccessibilityNodeInfo a = s.getRootInActiveWindow();
        if (a != null && a.getPackageName() != null && pkg.equals(a.getPackageName().toString())) return a;
        try { for (AccessibilityWindowInfo w : s.getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null && pkg.equals(r.getPackageName().toString())) return r; } } catch (Throwable ignored) {}
        return null;
    }
    static final class LiveScreen implements Screen {
        final String pkg; List<AccessibilityNodeInfo> live = new ArrayList<>(); List<String[]> out = new ArrayList<>();
        LiveScreen(String pkg) { this.pkg = pkg; PKG = pkg; }
        public List<String[]> nodes() {
            live = new ArrayList<>(); out = new ArrayList<>();
            MayraAccessService s = MayraAccessService.instance; if (s == null) return null;
            AccessibilityNodeInfo root = appRoot(s, pkg); if (root == null) return null;
            walk(root, 0); return out;
        }
        void walk(AccessibilityNodeInfo n, int depth) {
            if (n == null || depth > 40 || out.size() > 600) return;
            if (n.isVisibleToUser()) {
                live.add(n);
                out.add(new String[]{cs(n.getText()), cs(n.getContentDescription()), n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName(),
                        n.isEditable() ? "1" : "0", n.isClickable() ? "1" : "0"});
            }
            for (int i = 0; i < n.getChildCount(); i++) walk(n.getChild(i), depth + 1);
        }
        AccessibilityNodeInfo at(String[] node) { for (int i = 0; i < out.size(); i++) if (out.get(i) == node) return live.get(i); return null; }
        public boolean click(String[] node) {
            AccessibilityNodeInfo t = at(node);
            for (int k = 0; t != null && !t.isClickable() && k < 4; k++) t = t.getParent();
            return t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        /* (2026-12-22 8:53) a finger tap at the node's place — WhatsApp's top search bar ignored the plain click */
        public boolean tap(String[] node) {
            AccessibilityNodeInfo t = at(node); MayraAccessService s = MayraAccessService.instance; if (t == null || s == null) return false;
            Rect r = new Rect(); t.getBoundsInScreen(r); if (r.width() <= 0 || r.height() <= 0) return false;
            Path p = new Path(); p.moveTo(r.exactCenterX(), r.exactCenterY());
            return s.dispatchGesture(new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null);
        }
        public boolean setText(String[] node, String txt) {
            AccessibilityNodeInfo t = at(node); if (t == null) return false;
            t.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            Bundle b = new Bundle(); b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, txt);
            return t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        }
        /* (2026-12-22 8:04) the second way, when SET_TEXT is refused: tap the box, look again, type again; last, paste */
        public boolean typeFocused(String t) {
            try {
                MayraAccessService s = MayraAccessService.instance; if (s == null) return false;
                AccessibilityNodeInfo box = editableNow(); if (box == null) return false;
                box.performAction(AccessibilityNodeInfo.ACTION_CLICK); box.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                sleep(350);
                box = editableNow(); if (box == null) return false;
                Bundle b = new Bundle(); b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t);
                if (box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true;
                android.content.ClipboardManager cm = (android.content.ClipboardManager) s.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return false;
                android.content.ClipData old = null; try { old = cm.getPrimaryClip(); } catch (Throwable ignored) {}
                cm.setPrimaryClip(android.content.ClipData.newPlainText("mayra", t));
                boolean ok = box.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                sleep(300);
                try { if (old != null) cm.setPrimaryClip(old); } catch (Throwable ignored) {}   // his clipboard back as it was
                return ok;
            } catch (Throwable e) { return false; }
        }
        /* the box with the cursor, else the first visible box you can type in — search boxes too (this is for search) */
        AccessibilityNodeInfo editableNow() {
            MayraAccessService s = MayraAccessService.instance; if (s == null) return null;
            AccessibilityNodeInfo root = appRoot(s, pkg); if (root == null) return null;
            AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null && f.isEditable()) return f;
            java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>(); q.add(root); int n = 0;
            while (!q.isEmpty() && n++ < 600) { AccessibilityNodeInfo x = q.poll(); if (x == null) continue;
                if (x.isEditable() && x.isVisibleToUser()) return x;
                for (int i = 0; i < x.getChildCount(); i++) q.add(x.getChild(i)); }
            return null;
        }
        public void back() { MayraAccessService.global("back"); }
        public void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }
    }

    /* the WhatsApp number of THIS chat: the one WhatsApp put in its own notification, else one exact saved contact */
    static volatile String JSRC = "";
    static final java.util.regex.Pattern JID = java.util.regex.Pattern.compile("(\\d{8,15})@s\\.whatsapp\\.net");
    static String jidIn(Object o) {
        if (o == null) return null; java.util.regex.Matcher m = JID.matcher(o.toString());
        return m.find() ? m.group(1) + "@s.whatsapp.net" : null;
    }
    static String jidFrom(StatusBarNotification sbn, Notification n, Bundle x) {
        String j = jidIn(sbn.getTag()); if (j != null) return j;
        if (Build.VERSION.SDK_INT >= 26) { j = jidIn(n.getShortcutId()); if (j != null) return j; }
        try {
            Parcelable[] msgs = x.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (msgs != null) for (int i = msgs.length - 1; i >= 0; i--) if (msgs[i] instanceof Bundle) {
                Bundle m = (Bundle) msgs[i]; Object pe = m.get("sender_person");
                if (pe instanceof android.app.Person) {
                    android.app.Person p = (android.app.Person) pe;
                    j = jidIn(p.getKey()); if (j == null) j = jidIn(p.getUri());
                    if (j == null && p.getUri() != null && p.getUri().startsWith("tel:")) { String d = p.getUri().replaceAll("[^0-9]", ""); if (d.length() >= 8) j = d + "@s.whatsapp.net"; }
                    if (j != null) return j;
                }
            }
        } catch (Throwable ignored) {}
        return jidIn(sbn.getKey());
    }
    static String waJid(Context c, String chat, String who) {
        String s = sp(c).getString("rm_jid|" + chat, "");
        if (!s.isEmpty()) { JSRC = "WhatsApp's own notification"; return s; }
        String d = who.replaceAll("[^0-9]", "");
        if (d.length() < 7) {
            List<String[]> l = contacts(c, who); if (l == null) return null;
            java.util.HashSet<String> nums = new java.util.HashSet<>(); String one = null;
            for (String[] e : l) if (norm(e[0]).equals(norm(who))) { String k = e[1].replaceAll("[^0-9+]", ""); if (nums.add(k.replaceAll("[^0-9]", ""))) one = k; }
            if (nums.size() != 1) return null;        // none, or two numbers saved under this name: never guess
            d = one; JSRC = "the one contact saved as \"" + who + "\"";
        } else JSRC = "the chat's own number";
        return jid(c, d);
    }
    static String jid(Context c, String num) {
        String d = num.replace("+", "").replaceAll("[^0-9]", "");
        if (num.trim().startsWith("00")) d = d.substring(2);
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
        // (2026-12-22 8:06 log) the middle-bottom swipe starts on the moto g84's under-screen fingerprint circle and
        // often does nothing. (8:31 log) Android's "show the PIN pad" request put an invisible screen of ours OVER the lock
        // screen, and the swipes landed on it — removed. He says: a swipe up from the LEFT or RIGHT of the circle
        // brings the PIN pad at once. So: wait until the screen is really on, then swipe left of the circle, then right
        // of it, a little higher, then once more each — and stop the moment the PIN pad is up. Never swipe over the pad.
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        for (int k = 0; k < 12 && pm != null && !pm.isInteractive(); k++) Thread.sleep(200);
        Thread.sleep(700);
        if (!km.isKeyguardLocked()) return null;
        String k1 = (secret != null && !secret.isEmpty() && "pin".equals(kind)) ? secret.substring(0, 1) : "5";
        float[][] tries = {{0.25f, 0.80f, 0.30f}, {0.75f, 0.80f, 0.30f}, {0.25f, 0.70f, 0.20f}, {0.75f, 0.70f, 0.20f}};
        boolean pad = false; UNLOCK_STEP = "";
        for (int t = 0; t < tries.length && !pad && km.isKeyguardLocked(); t++) {
            // only the real keys count as "the pad is up" (7:46 log: "Use fingerprint instead" was on the screen without any keys)
            if (bouncerShown(s)) for (int k = 0; k < 6 && !pad; k++) { Thread.sleep(250); pad = hasKey(s, k1) || findPattern(s) != null; }
            if (pad || hasKey(s, k1) || findPattern(s) != null) { pad = true; break; }
            swipe(s, w * tries[t][0], h * tries[t][1], w * tries[t][0], h * tries[t][2], 300);
            for (int k = 0; k < 10 && !pad; k++) { Thread.sleep(250); pad = !km.isKeyguardLocked() || hasKey(s, k1) || findPattern(s) != null; }
            UNLOCK_STEP = "swipe " + (t + 1) + (tries[t][0] < 0.5f ? " left" : " right") + (pad ? " ok" : "");
        }
        if (!km.isKeyguardLocked()) return null;
        if (!km.isKeyguardSecure()) { Thread.sleep(600); return km.isKeyguardLocked() ? "Lock Nahi Khula" : null; }
        if (secret == null || secret.isEmpty() || kind.isEmpty()) return "Phone Locked Hai Aur Golden Card Mein PIN / Pattern Nahi Rakha";
        if ("pin".equals(kind)) {
            for (int k = 0; k < 8 && !hasKey(s, k1); k++) Thread.sleep(250);   // the PIN screen is up, its keys may come a moment later
            for (char ch : secret.toCharArray()) { if (!tapKey(s, String.valueOf(ch))) { String why = screenSays(s); unlockDone(); return "Lock Ka Number Pad Nahi Mila (" + (UNLOCK_STEP.isEmpty() ? "" : UNLOCK_STEP + "; ") + why + ")"; } Thread.sleep(160); }
            Thread.sleep(500);
            if (km.isKeyguardLocked()) { tapKey(s, "Enter"); Thread.sleep(400); tapKey(s, "OK"); }
        } else {
            Rect r = findPattern(s);
            if (r == null) { unlockDone(); return "Pattern Wala Khana Nahi Mila" + (UNLOCK_STEP.isEmpty() ? "" : " (" + UNLOCK_STEP + ")"); }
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
        unlockDone();
        return km.isKeyguardLocked() ? "Lock Nahi Khula (PIN / Pattern Ghalat Ya Phone Ne Rok Diya)" : null;
    }

    /* the PIN / pattern screen is up (its own words), even if its keys are not readable yet */
    static boolean bouncerShown(MayraAccessService s) {
        for (AccessibilityNodeInfo r : roots(s)) { java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>(); q.add(r); int n = 0;
            while (!q.isEmpty() && n++ < 400) { AccessibilityNodeInfo x = q.poll(); if (x == null) continue;
                String t = (cs(x.getText()) + " " + cs(x.getContentDescription())).toLowerCase(Locale.ROOT);
                String id = x.getViewIdResourceName() == null ? "" : x.getViewIdResourceName();
                if (t.contains("enter pin") || t.contains("enter your pin") || t.contains("draw pattern") || t.contains("draw your pattern") || t.contains("use fingerprint instead")
                        || id.endsWith(":id/pinEntry") || id.endsWith(":id/keyguard_pin_view") || id.endsWith(":id/lockPatternView")) return true;
                for (int i = 0; i < x.getChildCount(); i++) q.add(x.getChild(i)); } }
        return false;
    }
    static volatile String UNLOCK_STEP = "";
    static void unlockDone() { }

    static boolean hasKey(MayraAccessService s, String label) {
        for (AccessibilityNodeInfo r : roots(s)) { List<AccessibilityNodeInfo> f = new ArrayList<>(); findKeys(r, label, 0, f); for (AccessibilityNodeInfo x : f) if (keyScore(x, label) > 0) return true; }
        return false;
    }
    /* a few words of what is on the lock screen, so the log shows why the pad was not found */
    static String screenSays(MayraAccessService s) {
        StringBuilder b = new StringBuilder();
        try { for (AccessibilityNodeInfo r : roots(s)) { if (b.length() > 0) b.append(" | ");
                b.append(r.getPackageName() == null ? "?" : r.getPackageName().toString().replace("com.android.", "")).append(": ");
                java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>(); q.add(r); int n = 0;
                while (!q.isEmpty() && n < 6) { AccessibilityNodeInfo x = q.poll(); if (x == null) continue;
                    String t = cs(x.getText()); if (t.isEmpty()) t = cs(x.getContentDescription());
                    if (!t.isEmpty() && t.length() < 30) { b.append(t).append(", "); n++; }
                    for (int i = 0; i < x.getChildCount(); i++) q.add(x.getChild(i)); }
                if (b.length() > 160) break; } } catch (Throwable e) { b.append("?"); }
        String r = b.toString().replaceAll("\\d{4,}", "••••");
        return r.length() > 170 ? r.substring(0, 170) + "…" : (r.isEmpty() ? "screen empty" : r);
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

    /* (2026-12-22 2:10 PM, his log "Path bounds must not be negative") at 2:10 the lock screen's clock "2:10" was taken for
       the key "2": it typed the 1st digit, then tried to tap the clock (off the screen) and stopped. That is why it worked
       at some hours and not at others. Now: only a real key (its id / its exact label, like "2" or "2 ABC"), on the screen. */
    static boolean tapKey(MayraAccessService s, String label) {
        AccessibilityNodeInfo best = null; int bestScore = 0;
        for (AccessibilityNodeInfo r : roots(s)) {
            List<AccessibilityNodeInfo> found = new ArrayList<>(); findKeys(r, label, 0, found);
            for (AccessibilityNodeInfo n : found) { int sc = keyScore(n, label); if (sc > bestScore) { bestScore = sc; best = n; } }
        }
        if (best == null) return false;
        if (best.isClickable() && best.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        Rect b = new Rect(); best.getBoundsInScreen(b);
        if (b.left < 0 || b.top < 0 || b.width() <= 0 || b.height() <= 0) return false;
        Path p = new Path(); p.moveTo(b.exactCenterX(), b.exactCenterY());
        try { return s.dispatchGesture(new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, 50)).build(), null, null); }
        catch (Throwable e) { return false; }
    }
    /* how sure we are this node is the key: 0 = not a key */
    static int keyScore(AccessibilityNodeInfo n, String label) {
        Rect b = new Rect(); n.getBoundsInScreen(b);
        if (b.left < 0 || b.top < 0 || b.width() <= 0 || b.height() <= 0) return 0;
        try { if (!n.isVisibleToUser()) return 0; } catch (Throwable ignored) {}
        return keyScore(cs(n.getText()), cs(n.getContentDescription()), n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName(), label);
    }
    static int keyScore(String t, String d, String id, String label) {
        String il = id.toLowerCase(Locale.ROOT);
        boolean digit = label.length() == 1 && Character.isDigit(label.charAt(0));
        if (!digit) return (t.equalsIgnoreCase(label) || d.equalsIgnoreCase(label) || il.endsWith("key_enter")) ? 2 : 0;
        if (il.endsWith("key" + label) || il.endsWith("digit" + label) || il.endsWith("key_" + label)) return 4;
        if (d.equals(label)) return 3;
        if (t.equals(label)) return 3;
        if (t.matches(java.util.regex.Pattern.quote(label) + "\\s+[A-Za-z+]{1,5}")) return 2;   // "2 ABC" on some pads
        return 0;                                                       // "2:10", "20%", "2 notifications" — never
    }
    static void findKeys(AccessibilityNodeInfo n, String label, int depth, List<AccessibilityNodeInfo> out) {
        if (n == null || depth > 25 || out.size() > 20) return;
        String t = cs(n.getText()), d = cs(n.getContentDescription()); String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
        if (keyScore(t, d, id, label) > 0) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) findKeys(n.getChild(i), label, depth + 1, out);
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
            p.put("text", line.replaceAll("https?://\\S+", "").replaceAll("[\\p{So}\\p{Cn}]", "").trim());   // (2026-12-21) only the words: a style line in front was read aloud in English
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
