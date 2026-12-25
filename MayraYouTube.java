package com.rjbilal.mayraai;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.android.gms.auth.GoogleAuthUtil;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.Scope;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/* (2026-12-25) YouTube Automation (Premium): Mayra works on the user's own YouTube channel in the background, through
   Google's official YouTube Data API. No screen sharing, no taps.
   - The permission is Google's own window. Mayra never sees the Google password.
   - The access token stays in this class: it is never given to the page, never logged, never saved.
   - No key or secret is in this file: Google knows the app by its package name and signing certificate. */
@CapacitorPlugin(name = "MayraYouTube")
public class MayraYouTube extends Plugin {
    private static final String SCOPE = "https://www.googleapis.com/auth/youtube.force-ssl";
    private static final long TOKEN_MS = 40 * 60 * 1000L;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private ActivityResultLauncher<IntentSenderRequest> asker;
    private PluginCall waiting;
    private volatile String token;
    private volatile long tokenAt;

    interface TokenBack { void ok(String t); void no(String code, String why); }

    private SharedPreferences sp() { return getContext().getSharedPreferences("mayra_youtube", Context.MODE_PRIVATE); }

    @Override
    public void load() {
        // must be registered while the activity is being created
        try {
            asker = getActivity().registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), res -> {
                PluginCall c = waiting; waiting = null;
                if (c == null) return;
                if (res.getResultCode() != Activity.RESULT_OK && res.getData() == null) { fail(c, "cancelled", "he closed the Google window"); return; }
                try {
                    AuthorizationResult r = Identity.getAuthorizationClient(getActivity()).getAuthorizationResultFromIntent(res.getData());
                    granted(c, r);
                } catch (ApiException e) { fail(c, codeOf(e), "Google answered " + e.getStatusCode()); }
                catch (Exception e) { fail(c, "error", String.valueOf(e.getMessage())); }
            });
        } catch (Exception e) { asker = null; }
    }

    private static String codeOf(Exception e) {
        if (e instanceof ApiException) {
            int s = ((ApiException) e).getStatusCode();
            if (s == 10) return "not_registered";     // the app is not registered in Google Cloud yet
            if (s == 16 || s == 12501) return "cancelled";
            if (s == 7 || s == 15) return "network";
        }
        return "error";
    }

    private static void fail(PluginCall c, String code, String why) {
        JSObject o = new JSObject(); o.put("ok", false); o.put("reason", code); o.put("why", why); c.resolve(o);
    }

    private static boolean hasScope(AuthorizationResult r) {
        return r.getGrantedScopes() == null || r.getGrantedScopes().isEmpty() || r.getGrantedScopes().contains(SCOPE);
    }

    private void granted(PluginCall c, AuthorizationResult r) {
        if (r.getAccessToken() == null || !hasScope(r)) { fail(c, "not_allowed", "the YouTube permission was not ticked"); return; }
        token = r.getAccessToken(); tokenAt = System.currentTimeMillis();
        sp().edit().putBoolean("on", true).apply();
        JSObject o = new JSObject(); o.put("ok", true); c.resolve(o);
    }

    private static AuthorizationRequest request() {
        return AuthorizationRequest.builder().setRequestedScopes(Collections.singletonList(new Scope(SCOPE))).build();
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject o = new JSObject(); o.put("ok", true); o.put("connected", sp().getBoolean("on", false)); call.resolve(o);
    }

    /* opens Google's own permission window */
    @PluginMethod
    public void connect(PluginCall call) {
        if (waiting != null) { fail(waiting, "cancelled", "asked again"); waiting = null; }
        getActivity().runOnUiThread(() -> {
            try {
                Identity.getAuthorizationClient(getActivity()).authorize(request())
                    .addOnSuccessListener(r -> {
                        if (!r.hasResolution()) { granted(call, r); return; }
                        PendingIntent pi = r.getPendingIntent();
                        if (pi == null || asker == null) { fail(call, "error", "the Google window could not open"); return; }
                        waiting = call;
                        try { asker.launch(new IntentSenderRequest.Builder(pi.getIntentSender()).build()); }
                        catch (Exception e) { waiting = null; fail(call, "error", String.valueOf(e.getMessage())); }
                    })
                    .addOnFailureListener(e -> fail(call, codeOf(e), String.valueOf(e.getMessage())));
            } catch (Exception e) { fail(call, "error", String.valueOf(e.getMessage())); }
        });
    }

    /* a token without any window (he already gave the permission) */
    private void quiet(TokenBack b) {
        String t = token;
        if (t != null && System.currentTimeMillis() - tokenAt < TOKEN_MS) { b.ok(t); return; }
        if (!sp().getBoolean("on", false)) { b.no("not_connected", "not connected"); return; }
        try {
            Identity.getAuthorizationClient(getContext()).authorize(request())
                .addOnSuccessListener(r -> {
                    if (r.hasResolution() || r.getAccessToken() == null || !hasScope(r)) { b.no("reconnect", "Google wants the permission again"); return; }
                    token = r.getAccessToken(); tokenAt = System.currentTimeMillis(); b.ok(token);
                })
                .addOnFailureListener(e -> b.no(codeOf(e), String.valueOf(e.getMessage())));
        } catch (Exception e) { b.no("error", String.valueOf(e.getMessage())); }
    }

    private void forget(String t) {
        token = null;
        try { GoogleAuthUtil.clearToken(getContext(), t); } catch (Exception ignored) { }
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        quiet(new TokenBack() {
            public void ok(String t) { io.execute(() -> {
                boolean gone = false;
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL("https://oauth2.googleapis.com/revoke").openConnection();
                    c.setRequestMethod("POST"); c.setConnectTimeout(12000); c.setReadTimeout(12000); c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    try (OutputStream o = c.getOutputStream()) { o.write(("token=" + Uri.encode(t)).getBytes("UTF-8")); }
                    gone = c.getResponseCode() == 200; c.disconnect();
                } catch (Exception ignored) { }
                forget(t); end(gone);
            }); }
            public void no(String code, String why) { end(false); }
            private void end(boolean gone) {
                token = null; sp().edit().putBoolean("on", false).apply();
                JSObject o = new JSObject(); o.put("ok", true); o.put("revoked", gone); call.resolve(o);
            }
        });
    }

    /* one YouTube request: { method, path, query:{}, body:"json" , image:"base64", mime }  →  { ok, code, body } */
    @PluginMethod
    public void api(PluginCall call) {
        final String method = call.getString("method", "GET"), path = call.getString("path", "");
        if (!okRequest(method, path)) { fail(call, "bad_request", "not allowed: " + method + " " + path); return; }
        final String image = call.getString("image", null);
        final StringBuilder q = new StringBuilder(image != null ? "https://www.googleapis.com/upload/youtube/v3/" : "https://www.googleapis.com/youtube/v3/").append(path).append('?');
        JSObject qs = call.getObject("query", new JSObject());
        for (Iterator<String> it = qs.keys(); it.hasNext(); ) { String k = it.next(); q.append(Uri.encode(k)).append('=').append(Uri.encode(String.valueOf(qs.opt(k)))).append('&'); }
        if (image != null) q.append("uploadType=media");
        final String url = q.toString(), body = call.getString("body", null), mime = call.getString("mime", "image/jpeg");
        send(call, method, url, body, image, mime, true);
    }

    static boolean okRequest(String method, String path) {
        return method != null && method.matches("GET|POST|PUT|DELETE")
            && path != null && path.matches("(videos|channels|playlists|playlistItems|commentThreads|comments|comments/setModerationStatus|thumbnails/set|channelBanners/insert)");
    }

    private void send(PluginCall call, String method, String url, String body, String image, String mime, boolean again) {
        quiet(new TokenBack() {
            public void no(String code, String why) { fail(call, code, why); }
            public void ok(String t) { io.execute(() -> {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setInstanceFollowRedirects(false);
                    c.setRequestMethod(method); c.setConnectTimeout(20000); c.setReadTimeout(image != null ? 60000 : 30000);
                    c.setRequestProperty("Authorization", "Bearer " + t); c.setRequestProperty("Accept", "application/json");
                    byte[] out = image != null ? Base64.decode(image, Base64.DEFAULT) : body != null ? body.getBytes("UTF-8") : null;
                    if (out == null && "POST".equals(method)) out = new byte[0];
                    if (out != null) {
                        c.setDoOutput(true); c.setFixedLengthStreamingMode(out.length);
                        c.setRequestProperty("Content-Type", image != null ? mime : "application/json; charset=utf-8");
                        try (OutputStream o = c.getOutputStream()) { o.write(out); }
                    }
                    int code = c.getResponseCode();
                    if (code == 401 && again) { forget(t); send(call, method, url, body, image, mime, false); return; }
                    String text = read(code >= 400 ? c.getErrorStream() : c.getInputStream());
                    JSObject o = new JSObject(); o.put("ok", code < 400); o.put("code", code); o.put("body", text); call.resolve(o);
                } catch (Exception e) { fail(call, "network", e.getClass().getSimpleName()); }
                finally { if (c != null) c.disconnect(); }
            }); }
        });
    }

    private static String read(InputStream in) throws java.io.IOException {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[16384]; int n;
        try (InputStream s = in) { while ((n = s.read(buf)) > 0) b.write(buf, 0, n); }
        return b.toString("UTF-8");
    }

    @Override
    protected void handleOnDestroy() { token = null; io.shutdown(); }
}
