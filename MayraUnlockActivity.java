package com.rjbilal.mayraai;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/*
 * (2026-12-22) Mayra Remote: an invisible screen that asks Android itself to show the PIN / pattern pad
 * (KeyguardManager.requestDismissKeyguard), so Mayra no longer has to swipe up the lock screen —
 * on his moto g84 that swipe started on the under-screen fingerprint circle and often did nothing.
 * It types nothing and knows no PIN; MayraRemote.unlock() taps the keys once the pad is up, then closes this screen.
 */
public class MayraUnlockActivity extends Activity {
    static volatile MayraUnlockActivity CUR;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        CUR = this;
        try { if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); } } catch (Throwable ignored) {}
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && km != null && km.isKeyguardLocked()) {
                km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                    @Override public void onDismissSucceeded() { done(); }
                    @Override public void onDismissCancelled() { done(); }
                    @Override public void onDismissError() { done(); }
                });
            } else done();
        } catch (Throwable e) { done(); }
        new Handler(Looper.getMainLooper()).postDelayed(this::done, 20000);   // never stays longer than 20 s
    }

    void done() {
        try { if (!isFinishing()) { finish(); overridePendingTransition(0, 0); } } catch (Throwable ignored) {}
        if (CUR == this) CUR = null;
    }

    @Override protected void onDestroy() { if (CUR == this) CUR = null; super.onDestroy(); }

    static void closeIt() {
        try { MayraUnlockActivity a = CUR; if (a != null) a.runOnUiThread(a::done); } catch (Throwable ignored) {}
    }
}
