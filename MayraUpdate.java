package com.rjbilal.mayraai;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// (2026-12-17) In-app "Software Update".
//  Small update: the page files (index.html, themes/, guide/) are downloaded from the app's own GitHub repo into
//  a new folder in the app's private storage, checked against GitHub's own file fingerprint (git blob SHA-1),
//  and the app then runs from that folder (Capacitor's standard "server base path"). Old data stays (same origin).
//  Safety: if the new page does not report "I started fine" (confirm) within 3 app starts, the app goes back to the
//  previous page by itself. A new APK always starts from its own built-in page again (Capacitor does this too).
//  Big update: the signed APK from the repo's latest Release is downloaded (SHA-256 checked) and Android's own
//  installer is opened; it installs over the old app (same key), the user's data stays.
@CapacitorPlugin(name = "MayraUpdate")
public class MayraUpdate extends Plugin {

    private static final String CAP_PREFS = "CapWebViewSettings";   // Capacitor's own settings (com.getcapacitor.plugin.WebView)
    private static final String CAP_PATH = "serverBasePath";
    private static final String MY = "MayraUpdate";
    private static final Pattern MIN_APK = Pattern.compile("name=\"mayra-min-apk\"\\s+content=\"(\\d+)\"");
    private volatile boolean busy = false;
    private long lastEv = 0;

    private SharedPreferences cap() { return getContext().getSharedPreferences(CAP_PREFS, Context.MODE_PRIVATE); }
    private SharedPreferences my() { return getContext().getSharedPreferences(MY, Context.MODE_PRIVATE); }

    private long apkCode() {
        try {
            PackageInfo pi = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) return pi.getLongVersionCode();
            return pi.versionCode;
        } catch (Exception e) { return 0; }
    }

    private String apkName() {
        try {
            PackageInfo pi = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Exception e) { return ""; }
    }

    // Runs when the app starts, BEFORE Capacitor picks the page folder (plugins are registered before loadWebView).
    @Override
    public void load() {
        try {
            SharedPreferences c = cap(), m = my();
            String path = c.getString(CAP_PATH, "");
            if (path == null || path.isEmpty()) return;
            boolean drop = false;
            if (!new File(path).isDirectory()) drop = true;                       // folder gone
            else if (m.getLong("apk", -1) != apkCode()) drop = true;               // a new APK: use its own page
            if (drop) {
                c.edit().putString(CAP_PATH, "").commit();
                m.edit().putBoolean("pending", false).putInt("tries", 0).commit();
                return;
            }
            if (m.getBoolean("pending", false)) {
                int t = m.getInt("tries", 0) + 1;
                if (t >= 3) {
                    // the new page never said "started fine" -> go back to the one before it
                    String prev = m.getString("prev", "");
                    if (prev == null || !new File(prev).isDirectory() || m.getLong("prevApk", -1) != apkCode()) prev = "";
                    c.edit().putString(CAP_PATH, prev).commit();
                    m.edit().putBoolean("pending", false).putInt("tries", 0)
                        .putString("bad", m.getString("cur", "")).putBoolean("rolled", true).commit();
                } else {
                    m.edit().putInt("tries", t).commit();
                }
            }
        } catch (Exception ignored) { }
    }

    @PluginMethod
    public void state(PluginCall call) {
        SharedPreferences m = my();
        JSObject r = new JSObject();
        r.put("apkCode", apkCode());
        r.put("apkName", apkName());
        String path = cap().getString(CAP_PATH, "");
        r.put("active", path == null ? "" : path);
        r.put("pending", m.getBoolean("pending", false));
        r.put("tries", m.getInt("tries", 0));
        r.put("bad", m.getString("bad", ""));
        r.put("rolled", m.getBoolean("rolled", false));
        r.put("sdk", Build.VERSION.SDK_INT);
        r.put("canInstall", canInstall());
        r.put("busy", busy);
        if (m.getBoolean("rolled", false)) m.edit().putBoolean("rolled", false).apply();
        call.resolve(r);
    }

    private boolean canInstall() {
        try {
            if (Build.VERSION.SDK_INT >= 26) return getContext().getPackageManager().canRequestPackageInstalls();
            return true;
        } catch (Exception e) { return false; }
    }

    // A small text download (GitHub API answers, apk.json) without the browser's cross-site limits.
    @PluginMethod
    public void httpGet(PluginCall call) {
        final String url = call.getString("url", "");
        final String accept = call.getString("accept", "");
        if (!url.startsWith("https://")) { call.reject("only https"); return; }
        new Thread(() -> {
            HttpURLConnection h = null;
            try {
                h = open(url, accept);
                int code = h.getResponseCode();
                InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                if (in != null) {
                    byte[] b = new byte[16384];
                    int n, tot = 0;
                    while ((n = in.read(b)) > 0) {
                        bo.write(b, 0, n);
                        tot += n;
                        if (tot > 4 * 1024 * 1024) break;
                    }
                    in.close();
                }
                JSObject r = new JSObject();
                r.put("status", code);
                r.put("text", bo.toString("UTF-8"));
                call.resolve(r);
            } catch (Exception e) {
                call.reject("network: " + e.getMessage());
            } finally {
                if (h != null) h.disconnect();
            }
        }).start();
    }

    private HttpURLConnection open(String url, String accept) throws Exception {
        String u = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection h = (HttpURLConnection) new URL(u).openConnection();
            h.setConnectTimeout(20000);
            h.setReadTimeout(60000);
            h.setInstanceFollowRedirects(false);
            h.setRequestProperty("User-Agent", "MayraAI-Updater");
            if (accept != null && !accept.isEmpty()) h.setRequestProperty("Accept", accept);
            int code = h.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = h.getHeaderField("Location");
                h.disconnect();
                if (loc == null) throw new Exception("redirect without address");
                u = new URL(new URL(u), loc).toString();
                if (!u.startsWith("https://")) throw new Exception("not https");
                continue;
            }
            return h;
        }
        throw new Exception("too many redirects");
    }

    private void progress(String phase, String file, long done, long total, int i, int n, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastEv < 250) return;
        lastEv = now;
        JSObject e = new JSObject();
        e.put("phase", phase);
        e.put("file", file);
        e.put("done", done);
        e.put("total", total);
        e.put("i", i);
        e.put("n", n);
        notifyListeners("updProgress", e);
    }

    private static boolean safePath(String p) {
        if (p == null || p.isEmpty() || p.contains("..") || p.startsWith("/") || p.contains("\\")) return false;
        return p.equals("index.html") || p.startsWith("themes/") || p.startsWith("guide/");
    }

    // Downloads one file into "to"; returns the git blob SHA-1 of what arrived.
    private String fetchTo(String url, File to, String file, int i, int n) throws Exception {
        HttpURLConnection h = open(url, "");
        try {
            int code = h.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code + " for " + file);
            long total = h.getContentLengthLong();
            File part = new File(to.getPath() + ".part");
            if (part.getParentFile() != null) part.getParentFile().mkdirs();
            long done = 0;
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                byte[] b = new byte[65536];
                int k;
                while ((k = in.read(b)) > 0) {
                    out.write(b, 0, k);
                    done += k;
                    progress("download", file, done, total, i, n, false);
                }
            }
            if (to.exists()) to.delete();
            if (!part.renameTo(to)) throw new Exception("cannot save " + file);
            return blobSha(to);
        } finally {
            h.disconnect();
        }
    }

    private static String hex(byte[] d) {
        StringBuilder s = new StringBuilder();
        for (byte x : d) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    private static String blobSha(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        md.update(("blob " + f.length() + "\0").getBytes("UTF-8"));
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[65536];
            int k;
            while ((k = in.read(b)) > 0) md.update(b, 0, k);
        }
        return hex(md.digest());
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[65536];
            int k;
            while ((k = in.read(b)) > 0) md.update(b, 0, k);
        }
        return hex(md.digest());
    }

    private void copyAssets(AssetManager am, String from, File to) throws Exception {
        String[] list = am.list(from);
        if (list != null && list.length > 0) {
            to.mkdirs();
            for (String s : list) copyAssets(am, from + "/" + s, new File(to, s));
        } else {
            if (to.getParentFile() != null) to.getParentFile().mkdirs();
            InputStream in;
            try { in = am.open(from); } catch (java.io.FileNotFoundException e) { to.mkdirs(); return; }   // an empty folder
            try (InputStream src = in; OutputStream out = new FileOutputStream(to)) {
                byte[] b = new byte[65536];
                int k;
                while ((k = src.read(b)) > 0) out.write(b, 0, k);
            }
        }
    }

    private void copyDir(File from, File to) throws Exception {
        if (from.isDirectory()) {
            to.mkdirs();
            File[] list = from.listFiles();
            if (list != null) for (File f : list) copyDir(f, new File(to, f.getName()));
        } else {
            try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
                byte[] b = new byte[65536];
                int k;
                while ((k = in.read(b)) > 0) out.write(b, 0, k);
            }
        }
    }

    private static void delTree(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File x : list) delTree(x);
        f.delete();
    }

    private File webRoot() { return new File(getContext().getFilesDir(), "mayra_web"); }

    private void cleanup(String keep1, String keep2) {
        File[] list = webRoot().listFiles();
        if (list == null) return;
        for (File d : list) {
            String p = d.getPath();
            if (p.equals(keep1) || p.equals(keep2)) continue;
            delTree(d);
        }
    }

    // files: [{path, url, sha, alt}]   manifest: text for mayra-build.json in the new folder   id: what is installed
    @PluginMethod
    public void applyWeb(PluginCall call) {
        if (busy) { call.reject("busy"); return; }
        final JSArray files = call.getArray("files");
        final String manifest = call.getString("manifest", "");
        final String id = call.getString("id", "");
        if (files == null || files.length() == 0) { call.reject("no files"); return; }
        busy = true;
        new Thread(() -> {
            File tmp = null;
            try {
                long code = apkCode();
                String active = cap().getString(CAP_PATH, "");
                if (active == null) active = "";
                File root = webRoot();
                root.mkdirs();
                String stamp = "w" + System.currentTimeMillis();
                tmp = new File(root, stamp + "_tmp");
                delTree(tmp);
                progress("prepare", "", 0, 0, 0, files.length(), true);
                if (!active.isEmpty() && new File(active).isDirectory()) copyDir(new File(active), tmp);
                else copyAssets(getContext().getAssets(), "public", tmp);
                int n = files.length();
                for (int i = 0; i < n; i++) {
                    JSONObject f = files.getJSONObject(i);
                    String path = f.optString("path", "");
                    String url = f.optString("url", "");
                    String sha = f.optString("sha", "");
                    String alt = f.optString("alt", "");
                    if (!safePath(path)) throw new Exception("bad file name: " + path);
                    if (!url.startsWith("https://")) throw new Exception("bad address for " + path);
                    File to = new File(tmp, path);
                    String got = fetchTo(url, to, path, i, n);
                    if (!sha.isEmpty() && !sha.equalsIgnoreCase(got) && alt.startsWith("https://")) got = fetchTo(alt, to, path, i, n);
                    if (!sha.isEmpty() && !sha.equalsIgnoreCase(got)) throw new Exception("check failed for " + path + " (file changed while downloading, try again)");
                    progress("download", path, 1, 1, i + 1, n, true);
                }
                File idx = new File(tmp, "index.html");
                if (!idx.isFile() || idx.length() < 1000) throw new Exception("index.html missing");
                byte[] head = new byte[(int) Math.min(idx.length(), 400000)];
                try (InputStream in = new FileInputStream(idx)) {
                    int off = 0, k;
                    while (off < head.length && (k = in.read(head, off, head.length - off)) > 0) off += k;
                }
                Matcher mt = MIN_APK.matcher(new String(head, "UTF-8"));
                if (mt.find()) {
                    long need = Long.parseLong(mt.group(1));
                    if (need > code) {
                        delTree(tmp);
                        JSObject r = new JSObject();
                        r.put("ok", false);
                        r.put("needApk", need);
                        busy = false;
                        call.resolve(r);
                        return;
                    }
                }
                if (!manifest.isEmpty()) {
                    try (OutputStream out = new FileOutputStream(new File(tmp, "mayra-build.json"))) { out.write(manifest.getBytes("UTF-8")); }
                }
                File dir = new File(root, stamp);
                if (!tmp.renameTo(dir)) throw new Exception("cannot finish the folder");
                tmp = null;
                final String dirPath = dir.getPath();
                SharedPreferences m = my();
                m.edit().putString("prev", active).putLong("prevApk", m.getLong("apk", -1))
                    .putLong("apk", code).putBoolean("pending", true).putInt("tries", 0)
                    .putString("cur", id).commit();
                cap().edit().putString(CAP_PATH, dirPath).commit();
                cleanup(dirPath, active);
                progress("done", "", 1, 1, n, n, true);
                JSObject r = new JSObject();
                r.put("ok", true);
                r.put("dir", dirPath);
                busy = false;
                call.resolve(r);
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try { getBridge().setServerBasePath(dirPath); } catch (Exception ignored) { }
                }, 700);
            } catch (Exception e) {
                if (tmp != null) delTree(tmp);
                busy = false;
                call.reject(e.getMessage() == null ? "update failed" : e.getMessage());
            }
        }).start();
    }

    // The new page calls this once it has started properly.
    @PluginMethod
    public void confirm(PluginCall call) {
        SharedPreferences m = my();
        boolean was = m.getBoolean("pending", false);
        m.edit().putBoolean("pending", false).putInt("tries", 0).apply();
        String active = cap().getString(CAP_PATH, "");
        if (was) cleanup(active == null ? "" : active, m.getString("prev", ""));
        JSObject r = new JSObject();
        r.put("ok", true);
        r.put("was", was);
        call.resolve(r);
    }

    // Back to the page that came inside the APK.
    @PluginMethod
    public void rollback(PluginCall call) {
        cap().edit().putString(CAP_PATH, "").commit();
        my().edit().putBoolean("pending", false).putInt("tries", 0).putString("cur", "").commit();
        JSObject r = new JSObject();
        r.put("ok", true);
        call.resolve(r);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { getBridge().setServerAssetPath("public"); } catch (Exception ignored) { }
            cleanup("", "");
        }, 500);
    }

    private File apkFile() {
        File d = new File(getContext().getCacheDir(), "upd");
        d.mkdirs();
        return new File(d, "Mayra-AI.apk");
    }

    @PluginMethod
    public void downloadApk(PluginCall call) {
        if (busy) { call.reject("busy"); return; }
        final String url = call.getString("url", "");
        final String want = call.getString("sha256", "");
        if (!url.startsWith("https://")) { call.reject("bad address"); return; }
        busy = true;
        new Thread(() -> {
            try {
                File f = apkFile();
                progress("apk", "Mayra-AI.apk", 0, 0, 0, 1, true);
                fetchTo(url, f, "Mayra-AI.apk", 0, 1);
                if (f.length() < 100000) throw new Exception("the file is too small");
                if (!want.isEmpty()) {
                    String got = sha256(f);
                    if (!want.equalsIgnoreCase(got)) { f.delete(); throw new Exception("check failed (the file is damaged, try again)"); }
                }
                progress("apkdone", "Mayra-AI.apk", f.length(), f.length(), 1, 1, true);
                JSObject r = new JSObject();
                r.put("ok", true);
                r.put("bytes", f.length());
                busy = false;
                call.resolve(r);
            } catch (Exception e) {
                busy = false;
                call.reject(e.getMessage() == null ? "download failed" : e.getMessage());
            }
        }).start();
    }

    @PluginMethod
    public void installApk(PluginCall call) {
        try {
            File f = apkFile();
            if (!f.isFile()) { call.reject("download first"); return; }
            JSObject r = new JSObject();
            if (!canInstall()) {
                Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getContext().getPackageName()));
                s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(s);
                r.put("needPermission", true);
                call.resolve(r);
                return;
            }
            Uri u = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            r.put("started", true);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("install: " + e.getMessage());
        }
    }
}
