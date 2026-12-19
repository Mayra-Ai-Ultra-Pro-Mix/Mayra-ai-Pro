package com.rjbilal.mayraai;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import android.service.wallpaper.WallpaperService;
import android.view.SurfaceHolder;
import java.io.File;

// (2026-12-19) Mayra theme as a Live Wallpaper. It plays only while the wallpaper is really visible (screen on, Home or
// Lock screen in front); any other time it is paused, so it costs almost no battery. Always silent.
public class MayraWallpaperService extends WallpaperService {
    @Override
    public Engine onCreateEngine() { return new VideoEngine(); }

    class VideoEngine extends Engine {
        private MediaPlayer mp;
        private SurfaceHolder holder;
        private boolean visible = false, ready = false;
        private long ver = -1;

        private SharedPreferences prefs() { return getSharedPreferences(MayraWallpaper.PREFS, Context.MODE_PRIVATE); }

        private void release() {
            ready = false;
            if (mp != null) { try { mp.release(); } catch (Exception ignored) {} mp = null; }
        }

        private void open() {
            release();
            if (holder == null) return;
            String path = prefs().getString("path", "");
            ver = prefs().getLong("ver", 0);
            if (path.isEmpty() || !new File(path).exists()) return;
            try {
                mp = new MediaPlayer();
                mp.setSurface(holder.getSurface());
                mp.setDataSource(path);
                mp.setLooping(true);
                mp.setVolume(0f, 0f);
                mp.setOnPreparedListener(p -> {
                    ready = true;
                    try { p.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING); } catch (Exception ignored) {}
                    if (visible) p.start();
                });
                mp.setOnErrorListener((p, w, e) -> { release(); return true; });
                mp.prepareAsync();
            } catch (Exception e) { release(); }
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder h) { super.onSurfaceCreated(h); holder = h; open(); }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder h) { release(); holder = null; super.onSurfaceDestroyed(h); }

        @Override
        public void onVisibilityChanged(boolean v) {
            visible = v;
            if (v) {
                if (mp == null || prefs().getLong("ver", 0) != ver) { open(); return; }   // a new theme was chosen in Mayra
                if (ready) try { mp.start(); } catch (Exception ignored) {}
            } else if (mp != null && ready) { try { mp.pause(); } catch (Exception ignored) {} }
        }

        @Override
        public void onDestroy() { release(); super.onDestroy(); }
    }
}
