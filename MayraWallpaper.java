package com.rjbilal.mayraai;

import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.util.DisplayMetrics;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

// (2026-12-19) Put a Mayra theme on the phone itself:
//  setStatic  = one still picture of the theme as the Home and/or Lock screen wallpaper (no battery use).
//  setLive    = the theme video as a Live Wallpaper (MayraWallpaperService). Android shows its own "Set wallpaper"
//               screen once; the person taps it. The video plays only while the wallpaper is visible, silent.
@CapacitorPlugin(name = "MayraWallpaper")
public class MayraWallpaper extends Plugin {
    static final String PREFS = "MayraWallpaper";

    // the theme file: from a web update folder if the app runs from one, else from the APK
    private File themeFile(String src, String outName) throws Exception {
        if (src == null || !src.matches("themes/[A-Za-z0-9_.-]+\\.mp4")) throw new Exception("bad theme name");
        String base = "";
        try { base = getContext().getSharedPreferences("CapWebViewSettings", Context.MODE_PRIVATE).getString("serverBasePath", ""); } catch (Exception ignored) {}
        File out = new File(getContext().getFilesDir(), outName), tmp = new File(getContext().getFilesDir(), outName + ".tmp");
        InputStream in = null;
        if (base != null && !base.isEmpty()) { File f = new File(base, src); if (f.exists()) in = new java.io.FileInputStream(f); }
        if (in == null) in = getContext().getAssets().open("public/" + src);
        try (InputStream i = in; OutputStream o = new FileOutputStream(tmp)) {
            byte[] b = new byte[65536]; int n;
            while ((n = i.read(b)) > 0) o.write(b, 0, n);
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) throw new Exception("could not save the file");
        return out;
    }

    private boolean liveActive() {
        try {
            android.app.WallpaperInfo wi = WallpaperManager.getInstance(getContext()).getWallpaperInfo();
            return wi != null && wi.getPackageName().equals(getContext().getPackageName());
        } catch (Exception e) { return false; }
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", true); o.put("live", liveActive());
        o.put("theme", getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("src", ""));
        call.resolve(o);
    }

    @PluginMethod
    public void setStatic(PluginCall call) {
        final String src = call.getString("src", ""), which = call.getString("which", "both");
        final double at = call.getDouble("at", 2.0);
        new Thread(() -> {
            JSObject o = new JSObject();
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                File f = themeFile(src, "mayra_wp_still.mp4");
                r.setDataSource(f.getAbsolutePath());
                Bitmap fr = r.getFrameAtTime((long) (at * 1000000), MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (fr == null) throw new Exception("no picture in the video");
                DisplayMetrics dm = getContext().getResources().getDisplayMetrics();
                int W = Math.max(dm.widthPixels, 720), H = Math.max(dm.heightPixels, 1280);
                Bitmap bm = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
                float s = Math.max((float) W / fr.getWidth(), (float) H / fr.getHeight());
                int dw = Math.round(fr.getWidth() * s), dh = Math.round(fr.getHeight() * s);
                new Canvas(bm).drawBitmap(fr, null, new Rect((W - dw) / 2, (H - dh) / 2, (W - dw) / 2 + dw, (H - dh) / 2 + dh), new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
                WallpaperManager wm = WallpaperManager.getInstance(getContext());
                if (Build.VERSION.SDK_INT >= 24) {
                    int fl = which.equals("home") ? WallpaperManager.FLAG_SYSTEM : which.equals("lock") ? WallpaperManager.FLAG_LOCK : (WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK);
                    wm.setBitmap(bm, null, true, fl);
                } else wm.setBitmap(bm);
                fr.recycle(); bm.recycle();
                o.put("ok", true); o.put("which", which);
            } catch (SecurityException e) { o.put("ok", false); o.put("error", "permission SET_WALLPAPER missing in this app build"); }
            catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); }
            finally { try { r.release(); } catch (Exception ignored) {} }
            call.resolve(o);
        }).start();
    }

    @PluginMethod
    public void setLive(PluginCall call) {
        final String src = call.getString("src", "");
        new Thread(() -> {
            JSObject o = new JSObject();
            try {
                File f = themeFile(src, "mayra_wp_live.mp4");
                SharedPreferences p = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                p.edit().putString("src", src).putString("path", f.getAbsolutePath()).putLong("ver", System.currentTimeMillis()).commit();
                if (liveActive()) { o.put("ok", true); o.put("already", true); call.resolve(o); return; }   // the service picks up the new video when shown next
                Intent i = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
                i.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, new ComponentName(getContext(), MayraWallpaperService.class));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { getContext().startActivity(i); o.put("ok", true); o.put("picker", true); }
                catch (Exception e) {
                    Intent j = new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER); j.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    getContext().startActivity(j); o.put("ok", true); o.put("chooser", true);
                }
            } catch (Exception e) { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); }
            call.resolve(o);
        }).start();
    }
}
