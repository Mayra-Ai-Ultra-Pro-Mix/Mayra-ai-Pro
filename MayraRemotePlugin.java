package com.rjbilal.mayraai;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;

/* (2026-12-20) the golden "Only For Developer — RJ Bilal" card talks to Mayra Remote through this.
   Nothing works before the developer password is proven on this phone. His code and his phone PIN / pattern never leave
   the phone: the code is kept only as a salted hash, the PIN / pattern locked in the Android Keystore. */
@CapacitorPlugin(name = "MayraRemote")
public class MayraRemotePlugin extends Plugin {
    private SharedPreferences sp() { return MayraRemote.sp(getContext()); }
    private boolean dev() { return "1".equals(sp().getString("rm_dev", "")); }

    @PluginMethod
    public void devCheck(PluginCall call) {
        boolean ok = RemoteCore.devOk(call.getString("pw", ""));
        if (ok) sp().edit().putString("rm_dev", "1").apply();
        JSObject o = new JSObject(); o.put("ok", ok); call.resolve(o);
    }

    @PluginMethod
    public void setCode(PluginCall call) {
        if (!dev()) { call.reject("developer only"); return; }
        String code = call.getString("code", "");
        String bad = RemoteCore.codeProblem(code);
        JSObject o = new JSObject();
        if (bad != null) { o.put("ok", false); o.put("error", bad); call.resolve(o); return; }
        RemoteCore.setCode(MayraRemote.store(getContext()), code);
        o.put("ok", true); call.resolve(o);
    }

    @PluginMethod
    public void setLock(PluginCall call) {
        if (!dev()) { call.reject("developer only"); return; }
        String kind = call.getString("kind", ""), secret = call.getString("secret", "");
        JSObject o = new JSObject();
        try {
            if ("none".equals(kind) || secret.isEmpty()) { sp().edit().remove("rm_lockKind").remove("rm_lockSecret").apply(); o.put("ok", true); call.resolve(o); return; }
            if ("pin".equals(kind) && !secret.matches("\\d{4,16}")) { o.put("ok", false); o.put("error", "PIN Sirf Number (4-16)"); call.resolve(o); return; }
            if ("pattern".equals(kind) && !secret.matches("[1-9]{4,9}")) { o.put("ok", false); o.put("error", "Pattern 1-9 Ke Number (Kam Az Kam 4)"); call.resolve(o); return; }
            sp().edit().putString("rm_lockKind", kind).putString("rm_lockSecret", MayraRemote.encrypt(secret)).apply();
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); }
        call.resolve(o);
    }

    @PluginMethod
    public void setOptions(PluginCall call) {
        if (!dev()) { call.reject("developer only"); return; }
        SharedPreferences.Editor ed = sp().edit();
        if (call.getData().has("on")) ed.putString("rm_on", Boolean.TRUE.equals(call.getBoolean("on", false)) && RemoteCore.hasCode(MayraRemote.store(getContext())) ? "1" : "");
        if (call.getData().has("voice")) ed.putString("rm_voice", Boolean.TRUE.equals(call.getBoolean("voice", false)) ? "1" : "");
        ed.apply();
        if (Boolean.TRUE.equals(call.getBoolean("unlock", false))) RemoteCore.unlockAll(MayraRemote.store(getContext()));
        status(call);
    }

    @PluginMethod
    public void status(PluginCall call) {
        SharedPreferences p = sp();
        JSObject o = new JSObject();
        o.put("dev", dev()); o.put("hasCode", RemoteCore.hasCode(MayraRemote.store(getContext())));
        o.put("on", "1".equals(p.getString("rm_on", ""))); o.put("voice", "1".equals(p.getString("rm_voice", "")));
        o.put("lockKind", p.getString("rm_lockKind", "")); o.put("hard", !p.getString("rm_hard", "").isEmpty());
        o.put("lockUntil", p.getLong("rm_lockUntil", 0));
        o.put("files", Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager());
        o.put("sms", getContext().checkSelfPermission(android.Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED);
        o.put("contacts", getContext().checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED);
        o.put("access", MayraAccessService.instance != null);
        o.put("notif", MayraNotifyService.inst != null);
        boolean loc = getContext().checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        o.put("location", loc);
        o.put("locAlways", loc && (Build.VERSION.SDK_INT < 29 || getContext().checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED));
        try { o.put("log", new JSArray(p.getString("rm_log", "[]"))); } catch (Exception e) { o.put("log", new JSArray()); }
        call.resolve(o);
    }

    @PluginMethod
    public void askPerms(PluginCall call) {
        try {
            if (getActivity() != null) getActivity().requestPermissions(new String[]{android.Manifest.permission.SEND_SMS, android.Manifest.permission.READ_CONTACTS}, 7311);
        } catch (Exception ignored) {}
        call.resolve();
    }

    // (2026-12-20) location for "#M ... location bhejo": first the normal ask, then Android's own page for "Allow all the time"
    @PluginMethod
    public void askLocation(PluginCall call) {
        try {
            boolean fine = getContext().checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            if (!fine) { if (getActivity() != null) getActivity().requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION}, 7312); }
            else {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS); i.setData(Uri.parse("package:" + getContext().getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(i);
            }
        } catch (Exception ignored) {}
        call.resolve();
    }

    // (2026-12-20) the same phone actions for Mayra in the app (any user): location, ring, lock, dnd_on / dnd_off, power_off.
    // power_off comes here only after he said yes by voice (the app asks first).
    @PluginMethod
    public void phoneAct(final PluginCall call) {
        final String what = call.getString("do", "");
        final android.content.Context c = getContext();
        new Thread(new Runnable() { @Override public void run() {
            JSObject o = new JSObject();
            try {
                String r;
                if ("power_off".equals(what)) { String e = MayraRemote.powerOff(c); r = e == null ? "ok" : e; o.put("ok", e == null); }
                else { r = MayraRemote.act2(c, what, new org.json.JSONObject(), ""); o.put("ok", r != null && !r.startsWith("❌") && !r.startsWith("📍 Location Ki") && !r.startsWith("📍 Phone Mein") && !r.startsWith("📍 Abhi") && !r.startsWith("📍 Location Nahi")); }
                o.put("text", r == null ? "" : r);
            } catch (Throwable e) { o.put("ok", false); o.put("text", String.valueOf(e.getMessage())); }
            call.resolve(o);
        }}).start();
    }

    @PluginMethod
    public void openFiles(PluginCall call) {
        try {
            Intent i;
            if (Build.VERSION.SDK_INT >= 30) { i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION); i.setData(Uri.parse("package:" + getContext().getPackageName())); }
            else { i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS); i.setData(Uri.parse("package:" + getContext().getPackageName())); }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(i);
        } catch (Exception e) {
            try { Intent j = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION); j.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(j); } catch (Exception ignored) {}
        }
        call.resolve();
    }

    @PluginMethod
    public void reset(PluginCall call) {
        sp().edit().clear().apply();
        synchronized (RemoteCore.SESS) { RemoteCore.SESS.clear(); }
        call.resolve();
    }
}
