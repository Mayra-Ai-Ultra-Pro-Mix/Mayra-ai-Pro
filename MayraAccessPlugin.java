package com.rjbilal.mayra;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Build;
import android.util.Base64;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

@CapacitorPlugin(
        name = "MayraAccess",
        permissions = {@Permission(strings = {Manifest.permission.READ_CONTACTS}, alias = "contacts")}
)
public class MayraAccessPlugin extends Plugin {

    @PluginMethod
    public void isEnabled(PluginCall call) {
        JSObject o = new JSObject();
        o.put("enabled", MayraAccessService.instance != null);
        call.resolve(o);
    }

    @PluginMethod
    public void openSettings(PluginCall call) {
        Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(i);
        call.resolve();
    }

    @PluginMethod
    public void arm(PluginCall call) {
        String t = call.getString("task", "send");
        MayraAccessService.arm(t);
        call.resolve();
    }

    @PluginMethod
    public void uiRead(PluginCall call) {
        org.json.JSONArray a = MayraAccessService.readScreen();
        if (a == null) { call.reject("not enabled"); return; }
        JSObject o = new JSObject();
        o.put("items", a);
        call.resolve(o);
    }

    @PluginMethod
    public void uiClick(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.clickLabel(call.getString("label", "")));
        call.resolve(o);
    }

    @PluginMethod
    public void uiSwipe(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.swipe(call.getString("dir", "up")));
        call.resolve(o);
    }

    @PluginMethod
    public void uiType(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.typeText(call.getString("text", "")));
        call.resolve(o);
    }

    // (2026-12-08) Notification Effect: its own settings, saved where the notification service can read them
    @PluginMethod
    public void fxSet(PluginCall call) {
        android.content.SharedPreferences.Editor e = getContext().getSharedPreferences("mayra_fx", 0).edit();
        e.putBoolean("on", Boolean.TRUE.equals(call.getBoolean("on", false)));
        e.putString("style", call.getString("style", "flow"));
        e.putString("colors", call.getString("colors", ""));
        e.putInt("speed", call.getInt("speed", 3));
        e.putInt("dur", call.getInt("dur", 4));
        e.putInt("width", call.getInt("width", 4));
        e.putBoolean("wake", !Boolean.FALSE.equals(call.getBoolean("wake", true)));
        e.putBoolean("pill", !Boolean.FALSE.equals(call.getBoolean("pill", true)));
        e.putBoolean("offedge", !Boolean.FALSE.equals(call.getBoolean("offEdge", true)));   // screen off: edge light too (true) or only the name pill
        e.putString("apps", call.getString("apps", "all"));
        e.apply();
        JSObject o = new JSObject(); o.put("ok", true); o.put("access", MayraAccessService.instance != null);
        call.resolve(o);
    }

    @PluginMethod
    public void fxTest(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.fxTest(getContext()));
        o.put("access", MayraAccessService.instance != null);
        call.resolve(o);
    }

    @PluginMethod
    public void uiGlobal(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.global(call.getString("action", "back")));
        call.resolve(o);
    }

    @PluginMethod
    public void disarm(PluginCall call) {
        MayraAccessService.task = null;
        call.resolve();
    }

    @PluginMethod
    public void torch(PluginCall call) {
        JSObject o = new JSObject();
        try {
            android.hardware.camera2.CameraManager cm = (android.hardware.camera2.CameraManager) getContext().getSystemService(android.content.Context.CAMERA_SERVICE);
            cm.setTorchMode(cm.getCameraIdList()[0], Boolean.TRUE.equals(call.getBoolean("on", true)));
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); }
        call.resolve(o);
    }

    /* (2026-12-09) which app is really in front (Mayra's bubble / screen sharing keep her page "visible" inside other apps) */
    /* (2026-12-11) while Mayra talks (and a few seconds after, when he answers) another app's music / video is turned
       down by Android ("ducked"), the way phone assistants do it — she is heard clearly and his voice is not lost in the
       music. on=false gives the sound back to that app. */
    private android.media.AudioFocusRequest vfReq;
    @PluginMethod
    public void voiceFocus(PluginCall call) {
        boolean on = Boolean.TRUE.equals(call.getBoolean("on", true));
        JSObject o = new JSObject();
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            o.put("music", am != null && am.isMusicActive());
            if (am != null && Build.VERSION.SDK_INT >= 26) {
                if (on) {
                    if (vfReq == null) vfReq = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            .setOnAudioFocusChangeListener(fc -> { })
                            .build();
                    o.put("granted", am.requestAudioFocus(vfReq) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
                } else {
                    if (vfReq != null) am.abandonAudioFocusRequest(vfReq);
                    o.put("granted", false);
                }
            }
        } catch (Throwable t) { o.put("error", String.valueOf(t)); }
        call.resolve(o);
    }

    @PluginMethod
    public void frontApp(PluginCall call) {
        JSObject o = new JSObject();
        String app = "";
        try {
            MayraAccessService s = MayraAccessService.instance;
            if (s != null) {
                try {
                    for (android.view.accessibility.AccessibilityWindowInfo w : s.getWindows()) {
                        if (w.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                        if (!(w.isActive() || w.isFocused())) continue;
                        android.view.accessibility.AccessibilityNodeInfo r = w.getRoot();
                        if (r != null && r.getPackageName() != null) { app = r.getPackageName().toString(); break; }
                    }
                } catch (Throwable ignored) { }
                if (app.isEmpty()) {
                    android.view.accessibility.AccessibilityNodeInfo r = s.getRootInActiveWindow();
                    if (r != null && r.getPackageName() != null) app = r.getPackageName().toString();
                }
            }
        } catch (Throwable ignored) { }
        o.put("app", app);
        call.resolve(o);
    }

    /* (2026-12-09) the media volume now, 0-100 (so a voice note can turn it up and put it back after) */
    /* (2026-12-10) live phone vitals for the persona screens: battery, temperature, RAM, storage, network */
    @PluginMethod
    public void phoneVitals(PluginCall call) {
        JSObject o = new JSObject();
        android.content.Context c = getContext();
        try {
            android.content.Intent b = c.registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int lv = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                if (lv >= 0 && sc > 0) o.put("battery", Math.round(lv * 100f / sc));
                int st = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                o.put("charging", st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL);
                int t = b.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (t != Integer.MIN_VALUE) o.put("temp", t / 10.0);
            }
        } catch (Exception e) { }
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) c.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            if (mi.totalMem > 0) {
                o.put("ram", Math.round((mi.totalMem - mi.availMem) * 100f / mi.totalMem));
                o.put("ramTotalGb", Math.round(mi.totalMem / 1073741824.0 * 10) / 10.0);
            }
        } catch (Exception e) { }
        try {
            android.os.StatFs fs = new android.os.StatFs(android.os.Environment.getDataDirectory().getPath());
            long tot = fs.getTotalBytes(), free = fs.getAvailableBytes();
            if (tot > 0) {
                o.put("storage", Math.round((tot - free) * 100f / tot));
                o.put("storageTotalGb", Math.round(tot / 1073741824.0));
            }
        } catch (Exception e) { }
        try {
            o.put("rx", android.net.TrafficStats.getTotalRxBytes());
            o.put("tx", android.net.TrafficStats.getTotalTxBytes());
            String net = "none";
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) c.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (Build.VERSION.SDK_INT >= 23) {
                android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
                if (nc != null) {
                    if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) net = "wifi";
                    else if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) net = "mobile";
                    else net = "other";
                }
            }
            o.put("net", net);
        } catch (Exception e) { }
        try { o.put("cores", Runtime.getRuntime().availableProcessors()); } catch (Exception e) { }
        try { o.put("uptimeMin", android.os.SystemClock.elapsedRealtime() / 60000); } catch (Exception e) { }
        o.put("ok", true);
        call.resolve(o);
    }

    @PluginMethod
    public void getVolume(PluginCall call) {
        JSObject o = new JSObject();
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            int max = Math.max(1, am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
            o.put("level", Math.round(am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) * 100f / max));
            int maxC = Math.max(1, am.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL));
            o.put("call", Math.round(am.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL) * 100f / maxC));
            o.put("mode", am.getMode());
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); }
        call.resolve(o);
    }

    /* (2026-12-09) WhatsApp refused to record ("Can't record voice messages during a phone call") because the talk had put
       the phone in call mode. This puts the phone back in normal mode just before the voice note. */
    @PluginMethod
    public void audioNormal(PluginCall call) {
        JSObject o = new JSObject();
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            int before = am.getMode();
            if (before != android.media.AudioManager.MODE_NORMAL) am.setMode(android.media.AudioManager.MODE_NORMAL);
            o.put("before", before);
            o.put("mode", am.getMode());
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e)); }
        call.resolve(o);
    }

    /* (2026-12-22 17:13, his words) with Mayra closed, his own WhatsApp voice notes had cuts and scratches: the talk had
       left the phone in call mode with "sound on the loudspeaker" chosen, and Mayra's own mic could stay on. This lets the
       phone's sound go completely: our mic off, the speaker choice cleared, normal mode. Called when a talk ends, when the
       app is left with no talk on, and by itself when the app is closed. */
    private org.json.JSONObject releaseSound() {
        org.json.JSONObject o = new org.json.JSONObject();
        micOn = false;
        try { if (micRec != null) { micRec.stop(); micRec.release(); } } catch (Exception ignored) {}
        try { if (micAec != null) micAec.release(); } catch (Exception ignored) {}
        micRec = null; micAec = null; micAecSet = -999;
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            int before = am.getMode();
            o.put("before", before);
            if (android.os.Build.VERSION.SDK_INT >= 31) { try { am.clearCommunicationDevice(); } catch (Exception ignored) {} }
            try { if (am.isSpeakerphoneOn()) am.setSpeakerphoneOn(false); } catch (Exception ignored) {}
            if (before == android.media.AudioManager.MODE_IN_COMMUNICATION) am.setMode(android.media.AudioManager.MODE_NORMAL);   // never touches a real phone call
            o.put("mode", am.getMode());
            o.put("ok", true);
        } catch (Exception e) { try { o.put("ok", false); o.put("error", String.valueOf(e)); } catch (Exception ignored) {} }
        return o;
    }

    @PluginMethod
    public void audioReset(PluginCall call) {
        org.json.JSONObject r = releaseSound();
        JSObject o = new JSObject();
        try { o.put("ok", r.optBoolean("ok", false)); o.put("before", r.optInt("before", -1)); o.put("mode", r.optInt("mode", -1)); } catch (Exception ignored) {}
        call.resolve(o);
    }

    @Override
    protected void handleOnDestroy() {
        try { releaseSound(); } catch (Throwable ignored) {}
        super.handleOnDestroy();
    }

    /* (2026-12-21) after a voice note the phone stayed in NORMAL mode: Android then plays her voice on BOTH speakers and the
       phone's echo canceller does not work, so her own voice came back into the mic and stopped her again and again.
       This puts the sound back the way it was before the voice note (call mode, one loudspeaker, echo cancel working). */
    @PluginMethod
    public void audioMode(PluginCall call) {
        JSObject o = new JSObject();
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            int before = am.getMode();
            Integer want = call.getInt("mode", android.media.AudioManager.MODE_IN_COMMUNICATION);
            int m = want == null ? android.media.AudioManager.MODE_IN_COMMUNICATION : want;
            if (m != android.media.AudioManager.MODE_NORMAL && m != android.media.AudioManager.MODE_IN_COMMUNICATION) m = android.media.AudioManager.MODE_IN_COMMUNICATION;   // never ringtone / real call modes
            if (before != m) am.setMode(m);
            boolean speaker = !Boolean.FALSE.equals(call.getBoolean("speaker", true));
            String dev = "";
            if (m == android.media.AudioManager.MODE_IN_COMMUNICATION) {
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    android.media.AudioDeviceInfo pick = null;
                    for (android.media.AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                        int t = d.getType();
                        if (speaker && t == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) { pick = d; break; }
                        if (!speaker && t == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) { pick = d; break; }
                    }
                    // a headset / Bluetooth earphone that is connected wins over the loudspeaker
                    for (android.media.AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                        int t = d.getType();
                        if (t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                                || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET) { pick = d; break; }
                    }
                    if (pick != null) { o.put("set", am.setCommunicationDevice(pick)); dev = String.valueOf(pick.getType()); }
                } else {
                    am.setSpeakerphoneOn(speaker);
                    dev = speaker ? "speaker" : "earpiece";
                }
            }
            o.put("before", before);
            o.put("mode", am.getMode());
            o.put("device", dev);
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e)); }
        call.resolve(o);
    }

    /* (2026-12-09) Awareness: learn from his own taps (see MayraAccessService WATCH) */
    @PluginMethod
    public void watchSet(PluginCall call) {
        MayraAccessService.watchSetOn(getContext(), Boolean.TRUE.equals(call.getBoolean("on", false)));
        JSObject o = new JSObject(); o.put("ok", true); o.put("on", MayraAccessService.watching); call.resolve(o);
    }
    @PluginMethod
    public void watchGet(PluginCall call) {
        JSObject o = new JSObject();
        try {
            MayraAccessService.watchSave(getContext(), true);
            Integer mx = call.getInt("max", 25);
            o.put("items", new com.getcapacitor.JSArray(MayraAccessService.watchTop(getContext(), call.getString("pkg", ""), mx == null ? 25 : mx).toString()));
            String pk = call.getString("pkg", "");
            if (pk != null && !pk.isEmpty()) o.put("routes", new com.getcapacitor.JSArray(MayraAccessService.routesFor(getContext(), pk, 8).toString()));
            if (Boolean.TRUE.equals(call.getBoolean("keyboard", false))) o.put("keyboard", new com.getcapacitor.JSArray(MayraAccessService.watchTop(getContext(), "keyboard", 12).toString()));
            o.put("total", MayraAccessService.watchMap == null ? 0 : MayraAccessService.watchMap.length());
            o.put("on", MayraAccessService.watching);
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); }
        call.resolve(o);
    }
    @PluginMethod
    public void watchClear(PluginCall call) {
        MayraAccessService.watchClear(getContext());
        JSObject o = new JSObject(); o.put("ok", true); call.resolve(o);
    }

    /* (2026-12-09) open any Android settings page straight away (Wi-Fi, Bluetooth, hotspot, display, battery, storage, apps…) */
    @PluginMethod
    public void openSystemPage(PluginCall call) {
        String p = String.valueOf(call.getString("page", "settings")).toLowerCase().trim();
        String pkg = call.getString("pkg", "");
        java.util.Map<String, String> m = new java.util.HashMap<>();
        m.put("settings", Settings.ACTION_SETTINGS); m.put("wifi", Settings.ACTION_WIFI_SETTINGS); m.put("bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS);
        m.put("hotspot", "android.settings.TETHER_SETTINGS"); m.put("network", Settings.ACTION_WIRELESS_SETTINGS); m.put("mobile_data", Settings.ACTION_DATA_ROAMING_SETTINGS);
        m.put("data_usage", "android.settings.DATA_USAGE_SETTINGS"); m.put("airplane", Settings.ACTION_AIRPLANE_MODE_SETTINGS); m.put("nfc", Settings.ACTION_NFC_SETTINGS);
        m.put("display", Settings.ACTION_DISPLAY_SETTINGS); m.put("brightness", Settings.ACTION_DISPLAY_SETTINGS); m.put("dark_mode", "android.settings.DARK_THEME_SETTINGS");
        m.put("night_light", "android.settings.NIGHT_DISPLAY_SETTINGS"); m.put("sound", Settings.ACTION_SOUND_SETTINGS); m.put("dnd", "android.settings.ZEN_MODE_SETTINGS");
        m.put("battery", "android.intent.action.POWER_USAGE_SUMMARY"); m.put("battery_saver", Settings.ACTION_BATTERY_SAVER_SETTINGS); m.put("storage", Settings.ACTION_INTERNAL_STORAGE_SETTINGS);
        m.put("apps", Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS); m.put("default_apps", Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS); m.put("location", Settings.ACTION_LOCATION_SOURCE_SETTINGS);
        m.put("security", Settings.ACTION_SECURITY_SETTINGS); m.put("privacy", Settings.ACTION_PRIVACY_SETTINGS); m.put("date_time", Settings.ACTION_DATE_SETTINGS);
        m.put("language", Settings.ACTION_LOCALE_SETTINGS); m.put("keyboard", Settings.ACTION_INPUT_METHOD_SETTINGS); m.put("accessibility", Settings.ACTION_ACCESSIBILITY_SETTINGS);
        m.put("accounts", Settings.ACTION_SYNC_SETTINGS); m.put("about_phone", Settings.ACTION_DEVICE_INFO_SETTINGS); m.put("developer", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        m.put("vpn", "android.settings.VPN_SETTINGS"); m.put("cast", "android.settings.CAST_SETTINGS"); m.put("notifications", "android.settings.NOTIFICATION_SETTINGS");
        m.put("internet_panel", "android.settings.panel.action.INTERNET_CONNECTIVITY"); m.put("volume_panel", "android.settings.panel.action.VOLUME");
        m.put("wifi_panel", "android.settings.panel.action.WIFI"); m.put("system_update", "android.settings.SYSTEM_UPDATE_SETTINGS"); m.put("sim", "android.settings.MANAGE_ALL_SIM_PROFILES_SETTINGS");
        JSObject o = new JSObject();
        try {
            Intent i;
            if ("app_info".equals(p) && pkg != null && !pkg.isEmpty()) i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
            else if ("app_notifications".equals(p) && pkg != null && !pkg.isEmpty()) { i = new Intent("android.settings.APP_NOTIFICATION_SETTINGS"); i.putExtra("android.provider.extra.APP_PACKAGE", pkg); }
            else if ("wallpaper".equals(p)) i = Intent.createChooser(new Intent(Intent.ACTION_SET_WALLPAPER), "Wallpaper");
            else { String a = m.get(p); if (a == null) a = Settings.ACTION_SETTINGS; i = new Intent(a); }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { getContext().startActivity(i); o.put("ok", true); }
            catch (Exception e1) { Intent f = new Intent(Settings.ACTION_SETTINGS); f.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(f); o.put("ok", true); o.put("fallback", "main settings (this page is not on this phone)"); }
        } catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e)); }
        call.resolve(o);
    }

    @PluginMethod
    public void setVolume(PluginCall call) {
        JSObject o = new JSObject();
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            Integer lv = call.getInt("level", 50);
            int l = lv == null ? 50 : lv;
            /* (2026-12-09) "stream": music (default) | call | both. During a talk Mayra's voice plays on the CALL volume
               (call mode), so "volume full" must raise that one too, or she stays quiet however often he asks. */
            String st = String.valueOf(call.getString("stream", "music"));
            if (!"call".equals(st)) {
                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, Math.round(max * l / 100f))), 0);
            }
            if ("call".equals(st) || "both".equals(st)) {
                int maxC = am.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL);
                am.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, Math.max(1, Math.min(maxC, Math.round(maxC * l / 100f))), 0);
            }
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); }
        call.resolve(o);
    }

    @PluginMethod
    public void getContacts(PluginCall call) {
        if (getPermissionState("contacts") != PermissionState.GRANTED) {
            requestPermissionForAlias("contacts", call, "contactsResult");
            return;
        }
        doContacts(call);
    }

    @PermissionCallback
    private void contactsResult(PluginCall call) {
        if (getPermissionState("contacts") != PermissionState.GRANTED) {
            call.reject("Contacts permission denied");
            return;
        }
        doContacts(call);
    }

    private void doContacts(PluginCall call) {
        JSArray arr = new JSArray();
        Cursor c = null;
        try {
            c = getContext().getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC");
            if (c != null) {
                while (c.moveToNext()) {
                    String n = c.getString(0);
                    String p = c.getString(1);
                    if (n == null || p == null) continue;
                    JSObject o = new JSObject();
                    o.put("n", n);
                    o.put("p", p);
                    arr.put(o);
                }
            }
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
            return;
        } finally {
            if (c != null) c.close();
        }
        JSObject res = new JSObject();
        res.put("contacts", arr);
        call.resolve(res);
    }

    @PluginMethod
    public void openUri(PluginCall call) {
        String uri = call.getString("uri", "");
        String pkg = call.getString("pkg", "");
        JSObject o = new JSObject();
        // (2026-12-11) optional "action": opens an app page by its intent action (e.g. the Play Store's own "My apps" page)
        String action = call.getString("action", "");
        String[] pkgs = pkg.isEmpty() ? new String[]{""} : pkg.split(",");
        for (String p : pkgs) {
            Intent i;
            if (action != null && !action.isEmpty()) {
                i = new Intent(action);
                if (!uri.isEmpty()) i.setData(Uri.parse(uri));
                if (!p.isEmpty()) i.setPackage(p);
            } else i = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            if (!p.isEmpty()) i.setPackage(p);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (startAny(i)) { o.put("ok", true); call.resolve(o); return; }
        }
        o.put("ok", false);
        call.resolve(o);
    }

    // (2026-12-02) every app on the phone that has an icon: name + package, so any app can be opened by its name
    @PluginMethod
    public void apps(PluginCall call) {
        JSObject o = new JSObject();
        JSArray arr = new JSArray();
        try {
            PackageManager pm = getContext().getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            java.util.List<android.content.pm.ResolveInfo> list = pm.queryIntentActivities(main, 0);
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (android.content.pm.ResolveInfo ri : list) {
                String p = ri.activityInfo.packageName;
                if (!seen.add(p)) continue;
                JSObject a = new JSObject();
                a.put("name", String.valueOf(ri.loadLabel(pm)));
                a.put("pkg", p);
                arr.put(a);
            }
        } catch (Exception ignored) {}
        o.put("apps", arr);
        call.resolve(o);
    }

    // (2026-12-18) icons and pictures with no words (ChatGPT's picture and its Download arrow)
    @PluginMethod
    public void uiIcons(PluginCall call) {
        org.json.JSONObject m = MayraAccessService.screenIcons();
        if (m == null) { call.reject("not enabled"); return; }
        try { call.resolve(JSObject.fromJSONObject(m)); } catch (Exception e) { call.reject(String.valueOf(e.getMessage())); }
    }

    // (2026-12-18) the last toast ("Image saved" …) and how long ago it showed
    @PluginMethod
    public void lastToast(PluginCall call) {
        JSObject o = new JSObject();
        long at = MayraAccessService.lastToastAt;
        o.put("text", MayraAccessService.lastToast);
        o.put("pkg", MayraAccessService.lastToastPkg);
        o.put("ago", (Object) Long.valueOf(at == 0 ? -1 : System.currentTimeMillis() - at));
        call.resolve(o);
    }

    // (2026-12-17) Sultan's system scan: the real icons of the given apps, as small PNG pictures (base64), so they can circle on screen
    @PluginMethod
    public void appIcons(PluginCall call) {
        JSObject o = new JSObject();
        JSObject map = new JSObject();
        try {
            PackageManager pm = getContext().getPackageManager();
            int sz = Math.max(24, Math.min(144, call.getInt("size", 72)));
            JSArray arr = call.getArray("pkgs");
            if (arr != null) {
                for (int i = 0; i < arr.length() && i < 60; i++) {
                    try {
                        String p = arr.getString(i);
                        android.graphics.drawable.Drawable d = pm.getApplicationIcon(p);
                        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(sz, sz, android.graphics.Bitmap.Config.ARGB_8888);
                        android.graphics.Canvas c = new android.graphics.Canvas(b);
                        d.setBounds(0, 0, sz, sz);
                        d.draw(c);
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bo);
                        map.put(p, Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                        b.recycle();
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
        o.put("icons", map);
        call.resolve(o);
    }

    @PluginMethod
    public void openApp(PluginCall call) {
        JSObject o = new JSObject();
        for (String p : call.getString("pkg", "").split(",")) {
            if (p.isEmpty()) continue;
            Intent i = getContext().getPackageManager().getLaunchIntentForPackage(p);
            if (i == null) continue;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (startAny(i)) { o.put("ok", true); call.resolve(o); return; }
        }
        o.put("ok", false);
        call.resolve(o);
    }

    /* ===== (2026-12-13) REAL CLOCK ALARM: the old set_alarm only made a notification, so no alarm showed in the Clock app.
       This asks the phone's own Clock app to make a real alarm (Android's standard AlarmClock intent, quietly, no screen). ===== */
    @PluginMethod
    public void setClockAlarm(PluginCall call) {
        JSObject o = new JSObject();
        Integer h = call.getInt("hour"), m = call.getInt("minute", 0);
        if (h == null || h < 0 || h > 23 || m == null || m < 0 || m > 59) { o.put("ok", false); o.put("error", "bad time"); call.resolve(o); return; }
        try {
            Intent i = new Intent(android.provider.AlarmClock.ACTION_SET_ALARM);
            i.putExtra(android.provider.AlarmClock.EXTRA_HOUR, h.intValue());
            i.putExtra(android.provider.AlarmClock.EXTRA_MINUTES, m.intValue());
            String label = call.getString("label", "");
            if (label != null && !label.isEmpty()) i.putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label);
            JSArray days = call.getArray("days", null);
            if (days != null && days.length() > 0) {
                java.util.ArrayList<Integer> d = new java.util.ArrayList<>();
                for (int k = 0; k < days.length(); k++) { int v = days.getInt(k); if (v >= 1 && v <= 7) d.add(v); }   // Calendar.SUNDAY=1 … SATURDAY=7
                if (!d.isEmpty()) i.putExtra(android.provider.AlarmClock.EXTRA_DAYS, d);
            }
            i.putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, Boolean.TRUE.equals(call.getBoolean("skipUi", true)));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            o.put("ok", true);
        } catch (android.content.ActivityNotFoundException e) { o.put("ok", false); o.put("error", "no clock app answers alarm requests on this phone"); }
        catch (SecurityException e) { o.put("ok", false); o.put("error", "permission SET_ALARM missing in this app build"); }
        catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); }
        call.resolve(o);
    }

    /* ===== (2026-12-20) "which alarms are set?": opening the Clock app's alarm list so she can read every alarm on the screen
       (the phone's next alarm comes from nextAlarm below) ===== */
    @PluginMethod
    public void showClockAlarms(PluginCall call) {
        JSObject o = new JSObject();
        try {
            Intent i = new Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            o.put("ok", startAny(i));
        } catch (android.content.ActivityNotFoundException e) { o.put("ok", false); o.put("error", "no clock app opens its alarm list on this phone"); }
        catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); }
        call.resolve(o);
    }

    /* ===== (2026-12-19) TURN AN ALARM OFF: he said "alarm khatam karo" and she only claimed it. Android's standard
       AlarmClock DISMISS intent asks the phone's Clock app to dismiss the ringing alarm, or turn off the alarm at a time / with
       a label / all of them. (Some Clock apps show their own small list to pick from: then he taps it himself.) ===== */
    @PluginMethod
    public void dismissClockAlarm(PluginCall call) {
        JSObject o = new JSObject();
        try {
            Intent i = new Intent(android.provider.AlarmClock.ACTION_DISMISS_ALARM);
            Integer h = call.getInt("hour"), m = call.getInt("minute");
            String label = call.getString("label", "");
            boolean all = Boolean.TRUE.equals(call.getBoolean("all", false));
            String mode;
            if (all) mode = android.provider.AlarmClock.ALARM_SEARCH_MODE_ALL;
            else if (h != null && h >= 0 && h <= 23) {
                mode = android.provider.AlarmClock.ALARM_SEARCH_MODE_TIME;
                i.putExtra(android.provider.AlarmClock.EXTRA_HOUR, h.intValue());
                i.putExtra(android.provider.AlarmClock.EXTRA_MINUTES, m == null ? 0 : m.intValue());
                i.putExtra(android.provider.AlarmClock.EXTRA_IS_PM, h >= 12);
            } else if (label != null && !label.isEmpty()) {
                mode = android.provider.AlarmClock.ALARM_SEARCH_MODE_LABEL;
                i.putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label);
            } else mode = android.provider.AlarmClock.ALARM_SEARCH_MODE_NEXT;   // the ringing one, or else the next one
            i.putExtra(android.provider.AlarmClock.EXTRA_ALARM_SEARCH_MODE, mode);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            o.put("ok", true); o.put("mode", mode);
        } catch (android.content.ActivityNotFoundException e) { o.put("ok", false); o.put("error", "no clock app answers dismiss requests on this phone"); }
        catch (SecurityException e) { o.put("ok", false); o.put("error", "permission SET_ALARM missing in this app build"); }
        catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); }
        call.resolve(o);
    }

    /* the next alarm the phone will ring (any clock app), to check that the alarm really exists */
    @PluginMethod
    public void nextAlarm(PluginCall call) {
        JSObject o = new JSObject();
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) getContext().getSystemService(android.content.Context.ALARM_SERVICE);
            android.app.AlarmManager.AlarmClockInfo n = am == null ? null : am.getNextAlarmClock();
            o.put("ok", true);
            if (n != null) o.put("at", n.getTriggerTime()); else o.put("none", true);
        } catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); }
        call.resolve(o);
    }

    private boolean startAny(Intent i) {
        MayraAccessService s = MayraAccessService.instance;
        if (s != null) { try { s.startActivity(i); return true; } catch (Exception ignored) {} }
        try { getContext().startActivity(i); return true; } catch (Exception e) { return false; }
    }

    @PluginMethod
    public void whatsappCall(PluginCall call) {
        String number = call.getString("number", "");
        boolean video = Boolean.TRUE.equals(call.getBoolean("video", false));
        if (getContext().checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            call.reject("no contacts permission");
            return;
        }
        String digits = number.replaceAll("\\D", "");
        if (digits.length() > 10) digits = digits.substring(digits.length() - 10);
        String mime = video
                ? "vnd.android.cursor.item/vnd.com.whatsapp.video.call"
                : "vnd.android.cursor.item/vnd.com.whatsapp.voip.call";
        long id = -1;
        Cursor c = null;
        try {
            c = getContext().getContentResolver().query(
                    ContactsContract.Data.CONTENT_URI,
                    new String[]{ContactsContract.Data._ID, ContactsContract.Data.DATA1},
                    ContactsContract.Data.MIMETYPE + "=?",
                    new String[]{mime}, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String d = c.getString(1);
                    if (d != null && d.contains(digits)) { id = c.getLong(0); break; }
                }
            }
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
            return;
        } finally {
            if (c != null) c.close();
        }
        if (id < 0) { call.reject("contact not found in WhatsApp"); return; }
        if (MayraAccessService.instance != null) MayraAccessService.arm("confirm");
        String lastErr = "WhatsApp not installed";
        for (String pkg : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse("content://com.android.contacts/data/" + id), mime);
            i.setPackage(pkg);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                getContext().startActivity(i);
                call.resolve();
                return;
            } catch (Exception e) {
                lastErr = String.valueOf(e.getMessage());
            }
        }
        call.reject(lastErr);
    }

    // ---------- (2026-11-27) WhatsApp voice note ----------
    @PluginMethod
    public void waVoiceFind(PluginCall call) {
        JSObject o = new JSObject();
        float[] b = MayraAccessService.findWaVoiceButton();
        o.put("ok", b != null);
        if (b != null) { o.put("x", b[0]); o.put("y", b[1]); o.put("byId", b[2] > 0); }
        call.resolve(o);
    }

    @PluginMethod
    public void waVoiceStart(PluginCall call) {
        JSObject o = new JSObject();
        float[] b = MayraAccessService.findWaVoiceButton();
        if (b == null) { o.put("ok", false); o.put("error", "WhatsApp mic button not found"); call.resolve(o); return; }
        o.put("ok", MayraAccessService.voiceHoldStart(b[0], b[1]));
        call.resolve(o);
    }

    @PluginMethod
    public void waVoiceLockNow(PluginCall call) {
        JSObject o = new JSObject();
        float[] b = MayraAccessService.findWaVoiceButton();
        if (b == null) { o.put("ok", false); o.put("error", "WhatsApp mic button not found"); call.resolve(o); return; }
        Double dy = call.getDouble("dy", 0.0);
        o.put("ok", MayraAccessService.voiceLockGesture(b[0], b[1], dy == null ? 0f : dy.floatValue()));
        call.resolve(o);
    }

    @PluginMethod
    public void waVoiceCancel(PluginCall call) {
        JSObject o = new JSObject();
        float[] b = MayraAccessService.findWaVoiceButton();
        if (b == null) { o.put("ok", false); call.resolve(o); return; }
        o.put("ok", MayraAccessService.voiceCancelGesture(b[0], b[1]));
        call.resolve(o);
    }

    // (2026-12-02) restored: these 9 were in the 11-22 build and got lost later — Mayra's eyes (uiMap), typing (uiKeyboard), taps by place, scroll, screenshot
    @PluginMethod
    public void uiMap(PluginCall call) {
        org.json.JSONObject m = MayraAccessService.screenMap();
        if (m == null) { call.reject("not enabled"); return; }
        try { call.resolve(JSObject.fromJSONObject(m)); } catch (Exception e) { call.reject(String.valueOf(e.getMessage())); }
    }

    /* (2026-12-11) press and hold at x,y (percent) until waVoiceStop — for TikTok voice comments */
    @PluginMethod
    public void holdAt(PluginCall call) {
        JSObject o = new JSObject();
        Double x = call.getDouble("x", 50.0), y = call.getDouble("y", 50.0);
        o.put("ok", MayraAccessService.holdPercent(x == null ? 50f : x.floatValue(), y == null ? 50f : y.floatValue()));
        call.resolve(o);
    }

    @PluginMethod
    public void uiTapAt(PluginCall call) {
        JSObject o = new JSObject();
        Double x = call.getDouble("x", 50.0), y = call.getDouble("y", 50.0);
        o.put("ok", MayraAccessService.tapPercent(x == null ? 50f : x.floatValue(), y == null ? 50f : y.floatValue()));
        call.resolve(o);
    }

    @PluginMethod
    public void uiKeyboard(PluginCall call) {
        JSObject o = new JSObject();
        String mode = call.getString("mode", "replace");
        if ("read".equals(mode)) {
            String t = MayraAccessService.imeRead();
            o.put("ok", t != null);
            if (t != null) o.put("text", t);
        } else {
            boolean ok = MayraAccessService.imeWrite(call.getString("text", ""), mode);
            o.put("ok", ok);
            String t = ok ? MayraAccessService.imeRead() : null;
            if (t != null) o.put("text", t);
        }
        o.put("ready", MayraAccessService.imeReady());
        call.resolve(o);
    }

    @PluginMethod
    public void uiScroll(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.scroll(call.getString("dir", "down")));
        call.resolve(o);
    }

    @PluginMethod
    public void uiSnap(final PluginCall call) {
        MayraAccessService.snap(new MayraAccessService.SnapResult() {
            @Override
            public void done(String b64, String error) {
                JSObject o = new JSObject();
                o.put("ok", b64 != null);
                if (b64 != null) o.put("data", b64);
                if (error != null) o.put("error", error);
                call.resolve(o);
            }
        });
    }

    @PluginMethod
    public void uiSubmit(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.submit());
        call.resolve(o);
    }

    @PluginMethod
    public void uiFill(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.fillField(call.getString("label", ""), call.getString("text", "")));
        call.resolve(o);
    }

    @PluginMethod
    public void uiEnter(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.imeEnter());
        call.resolve(o);
    }

    @PluginMethod
    public void uiDoubleTap(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.doubleTap());
        call.resolve(o);
    }

    // ===== (2026-12-03) Game Buddy mic: listen with the VOICE_RECOGNITION source from the app that owns Mayra's
    // accessibility service. Android's compatibility rules (CDD 5.4.5) let an accessibility service capture this way
    // at the same time as another app — even one using a private VOICE_COMMUNICATION mic like PUBG voice chat.
    // And it never takes the mic away from PUBG. Each 40 ms of 16 kHz PCM goes to the page as an "a11yMic" event;
    // "silent" tells the page when Android is giving us only silence (this phone does not share).
    private volatile AudioRecord micRec;
    private volatile long micSamples = 0;   // (2026-12-16) samples read since the mic started
    private volatile Thread micThread;
    private volatile boolean micOn = false;
    private volatile long micFrames = 0, micZero = 0;
    private AcousticEchoCanceler micAec;
    private volatile int micAecSet = -999;   // (2026-12-12 diag) what setEnabled(true) answered: 0 = SUCCESS; -999 = no echo canceller made

    @PluginMethod
    public void a11yMicStart(PluginCall call) {
        JSObject o = new JSObject();
        if (micOn) { o.put("ok", true); o.put("already", true); call.resolve(o); return; }
        try {
            final int rate = 16000;
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord r;
            if (Build.VERSION.SDK_INT >= 30) {
                r = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(min, rate))
                        .setPrivacySensitive(false)   // shareable: we must never take the mic from PUBG
                        .build();
            } else {
                r = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, rate));
            }
            if (r.getState() != AudioRecord.STATE_INITIALIZED) { r.release(); o.put("ok", false); o.put("error", "mic could not start"); call.resolve(o); return; }
            boolean aec = false;
            try { if (AcousticEchoCanceler.isAvailable()) { micAec = AcousticEchoCanceler.create(r.getAudioSessionId()); if (micAec != null) { micAecSet = micAec.setEnabled(true); aec = true; } } } catch (Exception ignored) {}
            r.startRecording();
            micRec = r; micOn = true; micFrames = 0; micZero = 0; micSamples = 0;
            micThread = new Thread(new Runnable() { public void run() {
                short[] buf = new short[640];   // 40 ms
                byte[] bytes = new byte[1280];
                while (micOn && micRec != null) {
                    int n;
                    try { n = micRec.read(buf, 0, buf.length); } catch (Exception e) { break; }
                    if (n <= 0) continue;
                    long sum = 0; int peak = 0;
                    for (int i = 0; i < n; i++) { int v = buf[i]; bytes[2 * i] = (byte) (v & 0xff); bytes[2 * i + 1] = (byte) ((v >> 8) & 0xff); int a = Math.abs(v); sum += a; if (a > peak) peak = a; }
                    micFrames++;
                    if (peak == 0) micZero++; else micZero = 0;   // Android gives exact zeros when it silences an app
                    JSObject e = new JSObject();
                    e.put("d", Base64.encodeToString(bytes, 0, n * 2, Base64.NO_WRAP));
                    e.put("silent", micZero > 25);               // ~1 s of pure zeros
                    e.put("s", micSamples);                      // (2026-12-16) number of the first sample of this piece: the echo shield times the mic exactly with it
                    e.put("t", System.currentTimeMillis());
                    micSamples += n;
                    notifyListeners("a11yMic", e);
                }
            }}, "MayraA11yMic");
            micThread.start();
            o.put("ok", true); o.put("aec", aec); o.put("source", "VOICE_RECOGNITION");
            try { o.put("diag", audioDiag()); } catch (Exception ignored) {}   // (2026-12-12) read-only facts for the log
        } catch (SecurityException se) { o.put("ok", false); o.put("error", "microphone permission"); }
        catch (Exception ex) { o.put("ok", false); o.put("error", String.valueOf(ex.getMessage())); }
        call.resolve(o);
    }

    /* ===== (2026-12-12) AUDIO DIAG — read only. It only READS the phone's audio state and the echo canceller's real state
       for the log. It does not start, stop, route or change anything. ===== */
    @PluginMethod
    public void a11yMicDiag(PluginCall call) {
        JSObject o;
        try { o = audioDiag(); } catch (Exception e) { o = new JSObject(); o.put("error", String.valueOf(e)); }
        o.put("ok", true);
        call.resolve(o);
    }

    private static String devType(int t) {
        switch (t) {
            case 1: return "earpiece";
            case 2: return "speaker";
            case 3: return "wired headset";
            case 4: return "wired headphones";
            case 7: return "bluetooth call";
            case 8: return "bluetooth media";
            case 11: return "usb";
            case 15: return "built-in mic";
            case 22: return "usb headset";
            case 24: return "speaker (safe)";
            case 26: return "bluetooth LE headset";
            case 27: return "bluetooth LE speaker";
            default: return "type " + t;
        }
    }

    private static String devList(java.util.List<android.media.AudioDeviceInfo> l) {
        if (l == null || l.isEmpty()) return "none";
        StringBuilder b = new StringBuilder();
        for (android.media.AudioDeviceInfo d : l) { if (b.length() > 0) b.append(" + "); b.append(devType(d.getType())); }
        return b.toString();
    }

    private JSObject audioDiag() {
        JSObject o = new JSObject();
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            int m = am.getMode();
            o.put("mode", m);
            o.put("modeName", m == 0 ? "NORMAL" : m == 1 ? "RINGTONE" : m == 2 ? "IN_CALL" : m == 3 ? "IN_COMMUNICATION" : m == 4 ? "CALL_SCREENING" : ("MODE " + m));
            o.put("speakerphone", am.isSpeakerphoneOn());
            if (Build.VERSION.SDK_INT >= 33) {
                o.put("outMedia", devList(am.getAudioDevicesForAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())));
                o.put("outCall", devList(am.getAudioDevicesForAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION).build())));
            }
            if (Build.VERSION.SDK_INT >= 31) {
                android.media.AudioDeviceInfo c = am.getCommunicationDevice();
                o.put("commDevice", c == null ? "none" : devType(c.getType()));
            }
        } catch (Exception e) { o.put("audioError", String.valueOf(e.getMessage())); }
        AudioRecord r = micRec;
        o.put("micOn", micOn);
        if (r != null) {
            try { o.put("session", r.getAudioSessionId()); } catch (Exception ignored) {}
            try { o.put("recording", r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING); } catch (Exception ignored) {}
            try { if (Build.VERSION.SDK_INT >= 24) { android.media.AudioDeviceInfo d = r.getRoutedDevice(); o.put("micDevice", d == null ? "unknown" : devType(d.getType())); } } catch (Exception ignored) {}
            try { if (Build.VERSION.SDK_INT >= 29) { android.media.AudioRecordingConfiguration c = r.getActiveRecordingConfiguration(); if (c != null) o.put("micSilenced", c.isClientSilenced()); } } catch (Exception ignored) {}
        }
        try { o.put("aecAvailable", AcousticEchoCanceler.isAvailable()); } catch (Exception ignored) {}
        AcousticEchoCanceler a = micAec;
        o.put("aecMade", a != null);
        o.put("aecSetResult", micAecSet);
        if (a != null) {
            try { o.put("aecEnabled", a.getEnabled()); } catch (Exception e) { o.put("aecEnabled", "error: " + e.getMessage()); }
            try { o.put("aecControl", a.hasControl()); } catch (Exception ignored) {}
            try { o.put("aecName", a.getDescriptor().name); o.put("aecBy", a.getDescriptor().implementor); } catch (Exception ignored) {}
        }
        return o;
    }

    @PluginMethod
    public void a11yMicStop(PluginCall call) {
        micOn = false;
        try { if (micRec != null) { micRec.stop(); micRec.release(); } } catch (Exception ignored) {}
        try { if (micAec != null) micAec.release(); } catch (Exception ignored) {}
        micRec = null; micAec = null; micAecSet = -999;
        JSObject o = new JSObject(); o.put("ok", true); call.resolve(o);
    }

    @PluginMethod
    public void a11yMicState(PluginCall call) {
        JSObject o = new JSObject(); o.put("on", micOn); o.put("frames", micFrames); o.put("silent", micZero > 25); call.resolve(o);
    }

    @PluginMethod
    public void learnStart(PluginCall call) {
        MayraAccessService.learnStart();
        JSObject o = new JSObject(); o.put("ok", MayraAccessService.instance != null); call.resolve(o);
    }

    @PluginMethod
    public void learnStop(PluginCall call) {
        JSObject o = new JSObject();
        try { o.put("steps", new JSArray(MayraAccessService.learnStop().toString())); } catch (Exception e) { o.put("steps", new JSArray()); }
        call.resolve(o);
    }

    @PluginMethod
    public void learnState(PluginCall call) {
        JSObject o = new JSObject(); o.put("learning", MayraAccessService.learning); o.put("count", MayraAccessService.learnCount()); call.resolve(o);
    }

    @PluginMethod
    public void nodeAct(PluginCall call) {
        JSObject o = new JSObject();
        String r = MayraAccessService.nodeAct(call.getString("id", ""), call.getString("text", ""), call.getString("desc", ""), Boolean.TRUE.equals(call.getBoolean("long", false)));
        o.put("ok", "ok".equals(r)); o.put("result", r); call.resolve(o);
    }

    @PluginMethod
    public void waVoiceStop(PluginCall call) {
        MayraAccessService.voiceHoldStop();
        JSObject o = new JSObject();
        o.put("ok", true);
        call.resolve(o);
    }

    @PluginMethod
    public void waVoiceLock(PluginCall call) {
        JSObject o = new JSObject();
        Double dy = call.getDouble("dy", 0.0);
        o.put("ok", MayraAccessService.voiceLock(dy == null ? 0f : dy.floatValue()));
        call.resolve(o);
    }

    @PluginMethod
    public void ttWatch(PluginCall call) {
        Double ms = call.getDouble("ms", 300000.0);
        MayraAccessService.ttStart(call.getString("handle", "mayra.ai.pro"), ms == null ? 300000L : ms.longValue());
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.instance != null);
        call.resolve(o);
    }

    @PluginMethod
    public void ttState(PluginCall call) {
        JSObject o = new JSObject();
        o.put("sawProfile", MayraAccessService.ttSawProfile);
        o.put("following", MayraAccessService.ttFollowing);
        o.put("sawFollowButton", MayraAccessService.ttSawFollowBtn);
        call.resolve(o);
    }

    @PluginMethod
    public void waVoiceState(PluginCall call) {
        JSObject o = new JSObject();
        o.put("holding", MayraAccessService.holding);
        o.put("locked", MayraAccessService.locked);
        call.resolve(o);
    }

    @PluginMethod
    public void hideKeyboard(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", MayraAccessService.hideKeyboard());
        call.resolve(o);
    }

    @PluginMethod
    public void waInstalled(PluginCall call) {
        JSObject o = new JSObject();
        PackageManager pm = getContext().getPackageManager();
        o.put("normal", pm.getLaunchIntentForPackage("com.whatsapp") != null);
        o.put("business", pm.getLaunchIntentForPackage("com.whatsapp.w4b") != null);
        call.resolve(o);
    }
}
