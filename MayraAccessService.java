package com.rjbilal.mayra;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.InputMethod;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

public class MayraAccessService extends AccessibilityService {
    static volatile MayraAccessService instance;
    static volatile String task = null;
    static volatile long until = 0;
    static volatile long lastClick = 0;

    static void arm(String t) {
        task = t;
        until = System.currentTimeMillis() + 25000;
    }

    @Override
    protected void onServiceConnected() { instance = this; }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    // ---------- armed WhatsApp tasks (auto Send / auto Call) ----------
    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try { frontNote(event); } catch (Exception ignored) {}
        try { ttWatchEvent(event); } catch (Exception ignored) {}
        try { learnEvent(event); } catch (Exception ignored) {}
        try { watchEvent(event); } catch (Exception ignored) {}
        try { toastNote(event); } catch (Exception ignored) {}
        String t = task;
        if (t == null) return;
        long now = System.currentTimeMillis();
        if (now > until) { task = null; return; }
        CharSequence pk = event.getPackageName();
        if (pk == null || !pk.toString().startsWith("com.whatsapp")) return;
        if (now - lastClick < 700) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        if ("send".equals(t)) {
            boolean ok = clickById(root, new String[]{"com.whatsapp:id/send", "com.whatsapp.w4b:id/send"})
                    || clickByLabel(root, new String[]{"Send", "بھیجیں"});
            if (ok) { lastClick = now; task = null; }
        } else if ("confirm".equals(t)) {
            if (clickByLabel(root, new String[]{"Call", "CALL", "کال"})) { lastClick = now; task = null; }
        } else if ("call_voice".equals(t) || "call_video".equals(t)) {
            if (clickByLabel(root, new String[]{"Call", "CALL"})) { lastClick = now; task = null; return; }
            String[] labels = "call_video".equals(t)
                    ? new String[]{"Video call", "ویڈیو کال"}
                    : new String[]{"Voice call", "Audio call", "آڈیو کال", "وائس کال"};
            if (clickByLabel(root, labels)) { lastClick = now; task = "confirm"; until = now + 8000; }
        }
    }

    private boolean clickById(AccessibilityNodeInfo root, String[] ids) {
        for (String id : ids) {
            List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByViewId(id);
            if (list == null) continue;
            for (AccessibilityNodeInfo n : list) { if (clickNode(n)) return true; }
        }
        return false;
    }

    private boolean clickByLabel(AccessibilityNodeInfo root, String[] labels) {
        for (String l : labels) {
            List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByText(l);
            if (list == null) continue;
            for (AccessibilityNodeInfo n : list) {
                CharSequence d = n.getContentDescription();
                CharSequence tx = n.getText();
                if ((d != null && d.toString().equalsIgnoreCase(l)) || (tx != null && tx.toString().equalsIgnoreCase(l))) {
                    if (clickNode(n)) return true;
                }
            }
        }
        return false;
    }

    // ---------- general phone control (used by Mayra's ui_* tools) ----------
    static boolean clickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo c = node;
        while (c != null) {
            if (c.isClickable() && c.isEnabled()) return c.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            c = c.getParent();
        }
        return false;
    }

    private static String cut(CharSequence s) {
        String x = s.toString().trim();
        return x.length() > 80 ? x.substring(0, 80) : x;
    }

    static JSONArray readScreen() {
        MayraAccessService s = instance;
        if (s == null) return null;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        JSONArray out = new JSONArray();
        if (root == null) return out;
        ArrayList<AccessibilityNodeInfo> queue = new ArrayList<>();
        queue.add(root);
        int i = 0;
        while (i < queue.size() && out.length() < 90) {
            AccessibilityNodeInfo n = queue.get(i++);
            if (n == null) continue;
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            boolean hasT = t != null && t.length() > 0;
            boolean hasD = d != null && d.length() > 0;
            if ((hasT || hasD) && n.isVisibleToUser()) {
                try {
                    JSONObject o = new JSONObject();
                    if (hasT) o.put("text", cut(t));
                    if (hasD) o.put("desc", cut(d));
                    o.put("clickable", n.isClickable());
                    o.put("editable", n.isEditable());
                    Rect r = new Rect();
                    n.getBoundsInScreen(r);
                    int hh = Math.max(1, realMetrics(s).heightPixels);
                    float cy = r.centerY() / (float) hh;
                    o.put("at", cy < 0.15f ? "top" : (cy > 0.85f ? "bottom" : "middle"));
                    out.put(o);
                } catch (Exception ignored) {}
            }
            for (int k = 0; k < n.getChildCount(); k++) queue.add(n.getChild(k));
        }
        return out;
    }

    static boolean clickLabel(String label) { return smartClick(label, "") != null; }

    // ---------- smart tap: the best match wins, not the first one ----------
    // exact text > starts with > whole word > part of a word; long texts (other people's names,
    // captions) lose points; "where" = bottom / top prefers the bottom navigation bar or the top bar.
    private static final String[] NAV_WORDS = {"profile", "home", "you", "shorts", "subscriptions", "library",
            "inbox", "friends", "reels", "create", "me", "search", "discover", "notifications", "menu", "video", "watch"};

    private static int score(String s, String l) {
        if (s == null || s.isEmpty()) return 0;
        if (s.equals(l)) return 100;
        int extra = Math.max(0, s.length() - l.length());
        if (s.startsWith(l)) {
            boolean wordEnd = l.length() >= s.length() || !Character.isLetterOrDigit(s.charAt(l.length()));
            return (wordEnd ? 80 : 50) - Math.min(30, extra);
        }
        int i = s.indexOf(l);
        if (i < 0) return 0;
        boolean wordStart = i == 0 || !Character.isLetterOrDigit(s.charAt(i - 1));
        boolean wordEnd = i + l.length() >= s.length() || !Character.isLetterOrDigit(s.charAt(i + l.length()));
        int base = (wordStart && wordEnd) ? 55 : 25;
        return Math.max(4, base - Math.min(40, extra));
    }

    static String smartClick(String label, String where) {
        MayraAccessService s = instance;
        if (s == null || label == null) return null;
        String l = label.trim().toLowerCase();
        if (l.isEmpty()) return null;
        int h = Math.max(1, realMetrics(s).heightPixels);
        String w = where == null ? "" : where.trim().toLowerCase();
        boolean nav = false;
        for (String x : NAV_WORDS) if (x.equals(l)) { nav = true; break; }
        List<AccessibilityNodeInfo> nodes = screenNodes();
        if (nodes.isEmpty()) return null;
        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        String bestText = null;
        Rect bestR = null;
        for (AccessibilityNodeInfo n : nodes) {
            if (n == null || !n.isVisibleToUser()) continue;
            String t = n.getText() == null ? "" : n.getText().toString().trim();
            String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim();
            int st = score(t.toLowerCase(), l), sd = score(d.toLowerCase(), l);
            int sc = Math.max(st, sd);
            if (sc <= 0) continue;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (r.width() <= 0 || r.height() <= 0) continue;
            float cy = r.centerY() / (float) h;
            if ("bottom".equals(w)) sc += cy > 0.8f ? 45 : -25;
            else if ("top".equals(w)) sc += cy < 0.2f ? 45 : -25;
            else if (nav && cy > 0.85f) sc += 25;
            if (n.isClickable()) sc += 5;
            if (sc > bestScore) { bestScore = sc; best = n; bestR = r; bestText = st >= sd ? t : d; }
        }
        if (best == null) return null;
        if (clickNode(best)) return bestText;
        if (bestR != null && tapAt(bestR.exactCenterX(), bestR.exactCenterY())) return bestText;
        return null;
    }

    static boolean tapAt(float x, float y) {
        MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 24) return false;
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build();
        return s.dispatchGesture(g, null, null);
    }

    // ---------- scroll the main list (forms, settings, upload screens) without changing a video ----------
    static boolean scroll(String dir) {
        MayraAccessService s = instance;
        if (s == null) return false;
        List<AccessibilityNodeInfo> nodes = screenNodes();
        if (nodes.isEmpty()) return false;
        AccessibilityNodeInfo best = null;
        long bestArea = 0;
        for (AccessibilityNodeInfo n : nodes) {
            if (n == null || !n.isScrollable() || !n.isVisibleToUser()) continue;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            long a = (long) r.width() * r.height();
            if (a > bestArea) { bestArea = a; best = n; }
        }
        boolean up = "up".equals(dir);
        if (best != null && best.performAction(up ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true;
        if (Build.VERSION.SDK_INT < 24) return false;
        DisplayMetrics dm = s.getResources().getDisplayMetrics();
        float x = dm.widthPixels / 2f, h = dm.heightPixels;
        Path p = new Path();
        p.moveTo(x, up ? h * 0.35f : h * 0.7f);
        p.lineTo(x, up ? h * 0.7f : h * 0.35f);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 400)).build();
        return s.dispatchGesture(g, null, null);
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo n) {
        if (n == null) return null;
        if (n.isEditable()) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findEditable(n.getChild(i));
            if (r != null) return r;
        }
        return null;
    }

    // a search bar is never used as a fallback box (typing a title there and pressing Enter would search)
    static boolean isSearchBox(AccessibilityNodeInfo n) {
        if (n == null) return false;
        String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName().toLowerCase();
        String w = words(n);
        return id.contains("search") || id.contains("query") || w.contains("search") || w.contains("تلاش") || w.contains("سرچ") || w.contains("खोज");
    }

    static AccessibilityNodeInfo focusedBox() {
        for (AccessibilityNodeInfo r : roots()) {
            AccessibilityNodeInfo f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null && f.isEditable()) return f;
        }
        return null;
    }

    private static AccessibilityNodeInfo findEditableNotSearch(AccessibilityNodeInfo n) {
        List<AccessibilityNodeInfo> nodes = screenNodes();
        for (AccessibilityNodeInfo x : nodes) if (x != null && x.isEditable() && x.isVisibleToUser() && !isSearchBox(x)) return x;
        return null;
    }

    static boolean typeText(String text) {
        MayraAccessService s = instance;
        if (s == null) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo f = focusedBox();
        if (f == null) f = findEditableNotSearch(root);
        if (f == null) return false;
        f.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    static boolean swipe(String dir) {
        MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 24) return false;
        DisplayMetrics dm = s.getResources().getDisplayMetrics();
        float w = dm.widthPixels, h = dm.heightPixels;
        float x1 = w / 2, y1 = h / 2, x2 = x1, y2 = y1;
        if ("left".equals(dir)) { x1 = w * 0.8f; x2 = w * 0.2f; }
        else if ("right".equals(dir)) { x1 = w * 0.2f; x2 = w * 0.8f; }
        else if ("up".equals(dir)) { y1 = h * 0.75f; y2 = h * 0.25f; }
        else if ("down".equals(dir)) { y1 = h * 0.25f; y2 = h * 0.75f; }
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 350)).build();
        return s.dispatchGesture(g, null, null);
    }

    static boolean global(String action) {
        MayraAccessService s = instance;
        if (s == null) return false;
        int a;
        if ("home".equals(action)) a = GLOBAL_ACTION_HOME;
        else if ("recents".equals(action)) a = GLOBAL_ACTION_RECENTS;
        else if ("notifications".equals(action)) a = GLOBAL_ACTION_NOTIFICATIONS;
        else if ("quick_settings".equals(action)) a = GLOBAL_ACTION_QUICK_SETTINGS;
        else if ("back".equals(action)) a = GLOBAL_ACTION_BACK;
        else if ("screenshot".equals(action) && Build.VERSION.SDK_INT >= 28) a = 9;    // GLOBAL_ACTION_TAKE_SCREENSHOT (2026-12-02)
        else if ("lock".equals(action) && Build.VERSION.SDK_INT >= 28) a = 8;          // GLOBAL_ACTION_LOCK_SCREEN: screen off
        else if ("power".equals(action)) a = 6;                                         // (2026-12-09) the power menu (restart / power off / emergency)
        else if ("split_screen".equals(action) && Build.VERSION.SDK_INT >= 24) a = 7;  // two apps side by side
        else if ("close_panel".equals(action) && Build.VERSION.SDK_INT >= 31) a = 15;  // close the notification / quick settings panel
        else if ("all_apps".equals(action) && Build.VERSION.SDK_INT >= 31) a = 14;     // the accessibility "all apps" list
        else return false;
        return s.performGlobalAction(a);
    }

    // ---------- Send / Post the text that was just typed (comment boxes, chats) ----------
    // 1) a button near the text box whose text or description means send/post
    // 2) otherwise the tappable icon on the right side of the text box (most send arrows have no label)
    // 3) otherwise the keyboard's own "send / done" key
    private static final String[] SEND_WORDS = {"send", "post", "publish", "reply", "comment", "submit", "done", "share",
            "بھیج", "ارسال", "شائع", "پوسٹ", "سینڈ", "إرسال", "نشر", "envoyer", "enviar", "gönder", "kirim"};

    private static boolean sendLike(AccessibilityNodeInfo n) {
        CharSequence t = n.getText(), d = n.getContentDescription();
        String s = ((t == null ? "" : t.toString()) + " " + (d == null ? "" : d.toString())).toLowerCase();
        if (s.trim().isEmpty()) return false;
        if (s.length() > 40) return false;                       // long texts are other comments, not a button
        for (String w : SEND_WORDS) if (s.contains(w)) return true;
        return false;
    }

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 6 || out.size() > 200) return;
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out, depth + 1);
    }

    static boolean submit() {
        MayraAccessService s = instance;
        if (s == null) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo edit = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (edit == null || !edit.isEditable()) edit = findEditable(root);
        if (edit == null) return false;
        Rect er = new Rect();
        edit.getBoundsInScreen(er);

        // look in the text box's surroundings: its parent, grandparent and great-grandparent
        AccessibilityNodeInfo area = edit;
        for (int up = 0; up < 3 && area.getParent() != null; up++) area = area.getParent();
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        collect(area, nodes, 0);

        // 1) labelled send / post button
        for (AccessibilityNodeInfo n : nodes) {
            if (n == null || n.isEditable() || !n.isEnabled()) continue;
            if (sendLike(n) && clickNode(n)) return true;
        }
        // 2) icon button to the right of the text box, on the same line
        AccessibilityNodeInfo best = null;
        int bestLeft = Integer.MAX_VALUE;
        for (AccessibilityNodeInfo n : nodes) {
            if (n == null || n.isEditable() || !n.isClickable() || !n.isEnabled()) continue;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            boolean sameLine = r.centerY() >= er.top - 40 && r.centerY() <= er.bottom + 40;
            boolean right = r.left >= er.right - 30;
            boolean small = r.width() < er.width();
            if (sameLine && right && small && r.left < bestLeft) { best = n; bestLeft = r.left; }
        }
        if (best != null && best.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        // 3) the keyboard's send / enter key (Android 11+)
        if (Build.VERSION.SDK_INT >= 30) {
            return edit.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        }
        return false;
    }

    // ---------- double tap in the middle of the screen (like a reel / TikTok / Instagram video) ----------
    static boolean doubleTap() {
        MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 24) return false;
        DisplayMetrics dm = s.getResources().getDisplayMetrics();
        float x = dm.widthPixels / 2f, y = dm.heightPixels * 0.45f;
        Path p1 = new Path();
        p1.moveTo(x, y);
        Path p2 = new Path();
        p2.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p1, 0, 40))
                .addStroke(new GestureDescription.StrokeDescription(p2, 140, 40)).build();
        return s.dispatchGesture(g, null, null);
    }

    // ---------- fill a named text box (upload screens: title, description, caption, tags) ----------
    // walks the screen; hidden parts (old pages an app keeps in memory) are skipped, so the visible page is always reached
    private static void all(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out) {
        if (n == null || out.size() > 3000) return;
        if (!out.isEmpty() && !n.isVisibleToUser()) return;
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) all(n.getChild(i), out);
    }

    // the screen = the active window, plus the other app/system windows on top (dialogs, bottom sheets)
    static List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> r = new ArrayList<>();
        MayraAccessService s = instance;
        if (s == null) return r;
        AccessibilityNodeInfo a = s.getRootInActiveWindow();
        if (a != null) r.add(a);
        try {
            List<android.view.accessibility.AccessibilityWindowInfo> ws = s.getWindows();
            if (ws != null) for (android.view.accessibility.AccessibilityWindowInfo w : ws) {
                int t = w.getType();
                if (t != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
                        && t != android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                AccessibilityNodeInfo x = w.getRoot();
                if (x == null) continue;
                CharSequence pk = x.getPackageName();
                if (pk != null && pk.toString().startsWith("com.rjbilal") && a != null && a.getPackageName() != null
                        && !a.getPackageName().toString().startsWith("com.rjbilal")) continue;   // Mayra's own window behind another app
                boolean dup = false;
                for (AccessibilityNodeInfo y : r) if (y.equals(x)) { dup = true; break; }
                if (!dup) r.add(x);
            }
        } catch (Exception ignored) {}
        return r;
    }

    private static List<AccessibilityNodeInfo> screenNodes() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots()) {
            List<AccessibilityNodeInfo> part = new ArrayList<>();
            all(r, part);
            out.addAll(part);
        }
        return out;
    }

    private static String words(AccessibilityNodeInfo n) {
        StringBuilder b = new StringBuilder();
        CharSequence t = n.getText(), d = n.getContentDescription();
        if (t != null) b.append(t).append(' ');
        if (d != null) b.append(d).append(' ');
        if (Build.VERSION.SDK_INT >= 26) { CharSequence h = n.getHintText(); if (h != null) b.append(h); }
        return b.toString().toLowerCase();
    }

    static boolean fillField(String label, String text) {
        MayraAccessService s = instance;
        if (s == null || text == null) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        String l = label == null ? "" : label.trim().toLowerCase();
        List<AccessibilityNodeInfo> nodes = screenNodes();
        AccessibilityNodeInfo target = null;
        if (!l.isEmpty()) {
            for (AccessibilityNodeInfo n : nodes) {                  // the box itself shows the label (hint)
                if (n != null && n.isEditable() && words(n).contains(l)) { target = n; break; }
            }
            if (target == null) {                                     // a label written next to the box
                for (AccessibilityNodeInfo n : nodes) {
                    if (n == null || n.isEditable() || !words(n).contains(l)) continue;
                    AccessibilityNodeInfo p = n.getParent();
                    for (int up = 0; up < 2 && p != null && target == null; up++) {
                        List<AccessibilityNodeInfo> near = new ArrayList<>();
                        all(p, near);
                        for (AccessibilityNodeInfo m : near) { if (m != null && m.isEditable()) { target = m; break; } }
                        p = p.getParent();
                    }
                    if (target != null) break;
                }
            }
        } else {
            target = focusedBox();
            if (target == null) target = findEditableNotSearch(root);
        }
        if (target == null) return false;
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    // ---------- full screen map: every visible box, button and list with its hint, id and place ----------
    // lets Mayra reason about any phone (any language, layout, browser or app version) instead of fixed labels
    // (2026-12-18) the last toast on the screen ("Image saved" …) — so Mayra knows a picture was really saved
    static volatile String lastToast = "";
    static volatile String lastToastPkg = "";
    static volatile long lastToastAt = 0;
    private void toastNote(AccessibilityEvent e) {
        if (e == null || e.getEventType() != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return;
        if (e.getParcelableData() instanceof android.app.Notification) return;
        StringBuilder b = new StringBuilder();
        for (CharSequence c : e.getText()) if (c != null) b.append(c).append(' ');
        String t = b.toString().trim();
        if (t.isEmpty()) return;
        lastToast = t.length() > 200 ? t.substring(0, 200) : t;
        lastToastPkg = e.getPackageName() == null ? "" : e.getPackageName().toString();
        lastToastAt = System.currentTimeMillis();
    }

    // (2026-12-18) things you can tap that have no words at all (ChatGPT's picture, its Download arrow): where and how big
    static JSONObject screenIcons() {
        MayraAccessService s = instance;
        if (s == null) return null;
        JSONObject res = new JSONObject();
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return res;
        DisplayMetrics dm = realMetrics(s);
        float W = Math.max(1, dm.widthPixels), H = Math.max(1, dm.heightPixels);
        JSONArray out = new JSONArray();
        try {
            res.put("app", root.getPackageName() == null ? "" : root.getPackageName().toString());
            for (AccessibilityNodeInfo n : screenNodes()) {
                if (n == null || !n.isVisibleToUser() || !n.isClickable() || out.length() >= 80) continue;
                CharSequence t = n.getText(), d = n.getContentDescription();
                if ((t != null && t.length() > 0) || (d != null && d.length() > 0)) continue;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 0) continue;
                JSONObject o = new JSONObject();
                String id = n.getViewIdResourceName();
                if (id != null) o.put("id", id.substring(id.indexOf('/') + 1));
                CharSequence c = n.getClassName();
                if (c != null) { String cs = c.toString(); o.put("cls", cs.substring(cs.lastIndexOf('.') + 1)); }
                o.put("x", Math.round(r.centerX() * 100 / W));
                o.put("y", Math.round(r.centerY() * 100 / H));
                o.put("w", Math.round(r.width() * 100 / W));
                o.put("h", Math.round(r.height() * 100 / H));
                out.put(o);
            }
            res.put("items", out);
        } catch (Exception ignored) {}
        return res;
    }

    static JSONObject screenMap() {
        MayraAccessService s = instance;
        if (s == null) return null;
        JSONObject res = new JSONObject();
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return res;
        DisplayMetrics dm = realMetrics(s);
        float W = Math.max(1, dm.widthPixels), H = Math.max(1, dm.heightPixels);
        JSONArray out = new JSONArray();
        List<AccessibilityNodeInfo> nodes = screenNodes();
        try {
            res.put("app", root.getPackageName() == null ? "" : root.getPackageName().toString());
            for (AccessibilityNodeInfo n : nodes) {
                if (n == null || !n.isVisibleToUser() || out.length() >= 220) continue;
                CharSequence t = n.getText(), d = n.getContentDescription();
                CharSequence h = Build.VERSION.SDK_INT >= 26 ? n.getHintText() : null;
                String id = n.getViewIdResourceName();
                boolean edit = n.isEditable(), click = n.isClickable(), scr = n.isScrollable();
                boolean words = (t != null && t.length() > 0) || (d != null && d.length() > 0) || (h != null && h.length() > 0);
                if (!words && !edit && !scr) continue;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 0) continue;
                JSONObject o = new JSONObject();
                if (t != null && t.length() > 0) o.put("text", cut(t));
                if (d != null && d.length() > 0) o.put("desc", cut(d));
                if (h != null && h.length() > 0) o.put("hint", cut(h));
                if (id != null) o.put("id", id.substring(id.indexOf('/') + 1));
                if (edit) o.put("box", true);
                if (edit && n.isFocused()) o.put("focused", true);
                if (edit && isSearchBox(n)) o.put("search", true);
                if (click) o.put("tap", true);
                if (scr) o.put("scroll", true);
                if (n.isChecked()) o.put("on", true);
                o.put("x", Math.round(r.centerX() * 100 / W));
                o.put("y", Math.round(r.centerY() * 100 / H));
                out.put(o);
            }
            res.put("items", out);
        } catch (Exception ignored) {}
        return res;
    }

    // tap a point given in percent of the screen (for icons that have no text at all)
    /* (2026-12-11) press and keep holding at a place given in percent (TikTok's voice-comment mic, any "hold to record"
       button). The same chained hold as WhatsApp's mic; voiceHoldStop() lets go. */
    static boolean holdPercent(float px, float py) {
        MayraAccessService s = instance;
        if (s == null) return false;
        DisplayMetrics dm = realMetrics(s);
        return voiceHoldStart(dm.widthPixels * px / 100f, dm.heightPixels * py / 100f);
    }

    static boolean tapPercent(float px, float py) {
        MayraAccessService s = instance;
        if (s == null) return false;
        DisplayMetrics dm = realMetrics(s);
        return tapAt(dm.widthPixels * px / 100f, dm.heightPixels * py / 100f);
    }

    // the keyboard's Enter on the box that has focus (turns a typed tag into a tag chip); never taps any button
    static boolean imeEnter() {
        MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 30) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo f = focusedBox();
        if (f == null) return false;
        return f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
    }

    // ---------- see the screen without MediaProjection (Android 11+, needs canTakeScreenshot in the config) ----------
    interface SnapResult { void done(String base64Jpeg, String error); }

    static void snap(final SnapResult cb) {
        final MayraAccessService s = instance;
        if (s == null) { cb.done(null, "accessibility off"); return; }
        if (Build.VERSION.SDK_INT < 30) { cb.done(null, "android older than 11"); return; }
        try {
            s.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, s.getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult r) {
                    try {
                        android.hardware.HardwareBuffer hb = r.getHardwareBuffer();
                        android.graphics.Bitmap hw = android.graphics.Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                        if (hw == null) { hb.close(); cb.done(null, "no bitmap"); return; }
                        float scale = 720f / Math.min(hw.getWidth(), hw.getHeight());   // (2026-12-08) sharper: small chat text stays readable
                        int w = Math.max(2, Math.round(hw.getWidth() * scale)), h = Math.max(2, Math.round(hw.getHeight() * scale));
                        android.graphics.Bitmap sw = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
                        hw.recycle();
                        hb.close();
                        android.graphics.Bitmap small = android.graphics.Bitmap.createScaledBitmap(sw, w, h, true);
                        if (small != sw) sw.recycle();
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                        small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 68, out);
                        small.recycle();
                        cb.done(android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP), null);
                    } catch (Throwable e) { cb.done(null, "convert: " + e); }
                }
                @Override
                public void onFailure(int code) { cb.done(null, "screenshot error " + code); }
            });
        } catch (Throwable e) { cb.done(null, String.valueOf(e)); }
    }

    // ---------- real screen size (with status and navigation bars), the same size as the screenshot ----------
    static DisplayMetrics realMetrics(MayraAccessService s) {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            android.view.WindowManager wm = (android.view.WindowManager) s.getSystemService(android.content.Context.WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(dm);
            if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm;
        } catch (Throwable ignored) {}
        return s.getResources().getDisplayMetrics();
    }

    // ---------- Mayra as a keyboard (Android 13+): types into the box that has the cursor, even when the app
    // hides its boxes from Accessibility (like YouTube's Edit video page), and reads back what the box holds ----------
    private static InputMethod.AccessibilityInputConnection ic() {
        MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 33) return null;
        try {
            InputMethod im = s.getInputMethod();
            return im == null ? null : im.getCurrentInputConnection();
        } catch (Throwable e) { return null; }
    }

    static boolean imeReady() { return ic() != null; }

    // mode: replace (select all, then write), add (write at the cursor), clear
    static boolean imeWrite(String text, String mode) {
        InputMethod.AccessibilityInputConnection c = ic();
        if (c == null) return false;
        try {
            if (!"add".equals(mode)) c.performContextMenuAction(android.R.id.selectAll);
            if ("clear".equals(mode)) { c.commitText("", 1, null); return true; }
            c.commitText(text == null ? "" : text, 1, null);
            return true;
        } catch (Throwable e) { return false; }
    }

    static String imeRead() {
        InputMethod.AccessibilityInputConnection c = ic();
        if (c == null) return null;
        try {
            android.view.inputmethod.SurroundingText t = c.getSurroundingText(5000, 5000, 0);
            return t == null || t.getText() == null ? "" : t.getText().toString();
        } catch (Throwable e) { return null; }
    }

    // ---------- (2026-11-27) WhatsApp voice note: find WhatsApp's OWN mic button and hold it down ----------
    // Only a node inside the WhatsApp / WhatsApp Business window counts (never the keyboard's mic, which lives in
    // the keyboard app's window). The press is kept down with continued strokes until voiceHoldStop() is called.
    static volatile boolean holding = false;
    static volatile long holdStartedAt = 0;
    static float holdX, holdY;
    static GestureDescription.StrokeDescription holdStroke;

    // (2026-12-02) free try: while the user is on TikTok, check that he really follows Mayra's account.
    // It reads only TikTok's screen, only for the few minutes after he taps "Free try", and keeps nothing but two yes/no flags.
    static volatile long ttUntil = 0, ttLastScan = 0;
    static volatile boolean ttSawProfile = false, ttFollowing = false, ttSawFollowBtn = false;
    static volatile String ttHandle = "mayra.ai.pro";
    static void ttStart(String handle, long ms) {
        ttHandle = handle == null || handle.isEmpty() ? "mayra.ai.pro" : handle.toLowerCase();
        ttSawProfile = false; ttFollowing = false; ttSawFollowBtn = false;
        ttUntil = System.currentTimeMillis() + Math.max(30000, ms);
    }
    private void ttWatchEvent(AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        if (now > ttUntil || ttFollowing) return;
        CharSequence pk = event.getPackageName();
        if (pk == null) return;
        String p = pk.toString();
        if (!(p.startsWith("com.zhiliaoapp.musically") || p.startsWith("com.ss.android.ugc") || p.contains("tiktok"))) return;
        if (now - ttLastScan < 500) return;
        ttLastScan = now;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        all(root, nodes);
        Rect rr = new Rect();
        root.getBoundsInScreen(rr);
        int header = rr.top + Math.round(rr.height() * 0.55f);   // the profile's own buttons sit in the upper half;
        boolean profile = false, follow = false, following = false;   // "suggested accounts" below have their own Follow buttons
        for (AccessibilityNodeInfo n : nodes) {
            if (n == null) continue;
            String tx = n.getText() == null ? "" : n.getText().toString().trim();
            String ds = n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim();
            String both = (tx + " | " + ds).toLowerCase();
            if (both.contains(ttHandle)) profile = true;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (r.centerY() > header) continue;
            String cls = n.getClassName() == null ? "" : n.getClassName().toString();
            boolean button = cls.contains("Button") || n.isClickable();
            for (String v : new String[]{tx.toLowerCase(), ds.toLowerCase()}) {
                if (v.isEmpty()) continue;
                if (v.equals("follow") || v.equals("follow back") || v.equals("متابعة") || v.equals("فالو کریں") || v.equals("फ़ॉलो करें") || v.equals("ফলো করুন")) follow = true;
                if (v.equals("friends") || v.equals("message") || v.equals("unfollow") || v.equals("أصدقاء") || v.equals("رسالة") || v.equals("پیغام") || v.equals("मैसेज") || v.equals("মেসেজ")
                        || (button && cls.contains("Button") && (v.equals("following") || v.equals("تتم المتابعة") || v.equals("फ़ॉलो कर रहे हैं") || v.equals("ফলো করছেন")))) following = true;
            }
        }
        if (profile) {
            ttSawProfile = true;
            if (follow) ttSawFollowBtn = true;
            if (following && !follow) ttFollowing = true;
        }
    }

    // ===== (2026-12-02) Train Mayra: while "learning" is on, each tap / long-press / typing / scroll he does is noted
    // as WHAT was used (the button's name, id and type), not where it was — so the lesson works on any screen size.
    // Only these small notes are kept; no picture, no video. Mayra's own app and keyboards are ignored.
    /* ==== WATCH (2026-12-09, "Awareness"): while it is on, Mayra quietly learns where things are in his apps from HIS OWN
       taps — which button he taps for emoji, like, delete, mention, voice, send … (its name, id and place on the screen).
       Never kept: anything he types, text he deletes, passwords, message text, keyboard keys, and nothing at all in
       banking / payment apps. Kept on the phone only (not sent anywhere), and it stays until he clears it. ==== */
    static volatile boolean watching = false;
    static JSONObject watchMap = null;          // "pkg|label" -> {pkg,label,id,x,y,n,at,long}
    static int watchDirty = 0; static long watchSavedAt = 0;
    static final String WATCH_PREFS = "mayra_watch";
    static final java.util.regex.Pattern WATCH_SKIP_PKG = java.util.regex.Pattern.compile(
            "(?i).*(bank|pay|wallet|binance|easypaisa|jazzcash|sadapay|nayapay|stcpay|alrajhi|meezan|hbl|ubl|finance|crypto|authenticator|password|vault).*");
    static final java.util.regex.Pattern WATCH_KB_PKG = java.util.regex.Pattern.compile("(?i).*(keyboard|inputmethod|honeyboard|swiftkey).*");
    /* on the keyboard only these named keys are kept (never letters, numbers or what he writes) */
    static final java.util.regex.Pattern WATCH_KB_KEY = java.util.regex.Pattern.compile("(?i)^(emoji.*|.*emoji|delete|backspace|shift|caps.*|symbols?|\\?123|abc|language.*|switch.*language.*|.*input method.*|globe|space|enter|done|search|go|next|send|clipboard.*|paste|copy|cut|select all|voice.*|mic.*|microphone|settings|gif|stickers?|translate|undo|redo|more|.*keyboard.*|اردو|english|urdu)$");
    static JSONObject watchRoutes = null;   // pkg -> [{s:[steps], n, at}]
    static String routePkg = ""; static long routeAt = 0; static final ArrayList<String> routeSteps = new ArrayList<>();
    static void watchLoad(android.content.Context c) {
        if (watchMap != null) return;
        try {
            android.content.SharedPreferences p = c.getSharedPreferences(WATCH_PREFS, 0);
            watching = p.getBoolean("on", false);
            watchMap = new JSONObject(p.getString("map", "{}"));
            watchRoutes = new JSONObject(p.getString("routes", "{}"));
        } catch (Exception e) { watchMap = new JSONObject(); watchRoutes = new JSONObject(); }
    }
    static void watchSave(android.content.Context c, boolean force) {
        if (watchMap == null || c == null) return;
        long now = System.currentTimeMillis();
        if (!force && watchDirty < 15 && now - watchSavedAt < 30000) return;
        try {
            // full: drop the least used (and oldest) 10% — only when there are more than 1500 places
            if (watchMap.length() > 1500) {
                java.util.List<String> keys = new java.util.ArrayList<>();
                java.util.Iterator<String> it = watchMap.keys(); while (it.hasNext()) keys.add(it.next());
                java.util.Collections.sort(keys, (a, b) -> {
                    JSONObject x = watchMap.optJSONObject(a), y = watchMap.optJSONObject(b);
                    int c1 = Integer.compare(x == null ? 0 : x.optInt("n"), y == null ? 0 : y.optInt("n"));
                    return c1 != 0 ? c1 : Long.compare(x == null ? 0 : x.optLong("at"), y == null ? 0 : y.optLong("at"));
                });
                for (int i = 0; i < 150 && i < keys.size(); i++) watchMap.remove(keys.get(i));
            }
            c.getSharedPreferences(WATCH_PREFS, 0).edit().putString("map", watchMap.toString())
                    .putString("routes", watchRoutes == null ? "{}" : watchRoutes.toString()).apply();
            watchDirty = 0; watchSavedAt = now;
        } catch (Exception ignored) { }
    }
    static void watchSetOn(android.content.Context c, boolean on) {
        watchLoad(c); watching = on;
        try { c.getSharedPreferences(WATCH_PREFS, 0).edit().putBoolean("on", on).apply(); } catch (Exception ignored) { }
        if (!on) watchSave(c, true);
    }
    static void watchClear(android.content.Context c) {
        watchMap = new JSONObject(); watchRoutes = new JSONObject(); synchronized (routeSteps) { routeSteps.clear(); }
        try { c.getSharedPreferences(WATCH_PREFS, 0).edit().putString("map", "{}").putString("routes", "{}").apply(); } catch (Exception ignored) { }
    }
    /* the places he uses most in one app (or in all apps when pkg is empty) */
    static JSONArray watchTop(android.content.Context c, String pkg, int max) {
        watchLoad(c);
        java.util.List<JSONObject> l = new java.util.ArrayList<>();
        java.util.Iterator<String> it = watchMap.keys();
        while (it.hasNext()) { JSONObject o = watchMap.optJSONObject(it.next()); if (o != null && (pkg == null || pkg.isEmpty() || pkg.equals(o.optString("pkg")))) l.add(o); }
        java.util.Collections.sort(l, (a, b) -> Integer.compare(b.optInt("n"), a.optInt("n")));
        JSONArray a = new JSONArray(); for (int i = 0; i < l.size() && i < max; i++) a.put(l.get(i));
        return a;
    }
    /* ROUTES: the steps he takes one after another inside one app (tap names + the screens they lead to), so Mayra learns
       HOW he does a whole job (Play Store: Search → Install; profile → Manage apps → Update all; TikTok: + → Sounds → Post) */
    static void routeClose() {
        synchronized (routeSteps) {
            try {
                if (routeSteps.size() >= 2 && !routePkg.isEmpty() && watchRoutes != null) {
                    JSONArray steps = new JSONArray(); for (String x : routeSteps) steps.put(x);
                    String sig = steps.toString();
                    JSONArray list = watchRoutes.optJSONArray(routePkg); if (list == null) list = new JSONArray();
                    boolean found = false;
                    for (int i = 0; i < list.length(); i++) { JSONObject r = list.optJSONObject(i); if (r != null && sig.equals(String.valueOf(r.optJSONArray("s")))) { r.put("n", r.optInt("n") + 1); r.put("at", System.currentTimeMillis()); found = true; break; } }
                    if (!found) { JSONObject r = new JSONObject(); r.put("s", steps); r.put("n", 1); r.put("at", System.currentTimeMillis()); list.put(r); }
                    // at most 40 ways per app: the least used, oldest one makes room
                    while (list.length() > 40) {
                        int worst = 0; for (int i = 1; i < list.length(); i++) { JSONObject a = list.optJSONObject(i), b = list.optJSONObject(worst);
                            if (a.optInt("n") < b.optInt("n") || (a.optInt("n") == b.optInt("n") && a.optLong("at") < b.optLong("at"))) worst = i; }
                        list.remove(worst);
                    }
                    watchRoutes.put(routePkg, list); watchDirty += 3;
                }
            } catch (Exception ignored) { }
            routeSteps.clear(); routePkg = "";
        }
    }
    static void routeStep(String pkg, String step) {
        long now = System.currentTimeMillis();
        synchronized (routeSteps) {
            if (!pkg.equals(routePkg) || now - routeAt > 150000 || routeSteps.size() >= 30) { routeClose(); routePkg = pkg; }   // (2026-12-09) uploads take minutes (song, cut, caption): up to 2.5 min between taps, 30 steps
            if (routeSteps.isEmpty() || !routeSteps.get(routeSteps.size() - 1).equals(step)) routeSteps.add(step);
            routeAt = now;
        }
    }
    static JSONArray routesFor(android.content.Context c, String pkg, int max) {
        watchLoad(c);
        java.util.List<JSONObject> l = new java.util.ArrayList<>();
        JSONArray a = watchRoutes == null ? null : watchRoutes.optJSONArray(pkg);
        if (a != null) for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null) l.add(o); }
        java.util.Collections.sort(l, (x, y) -> { int c1 = Integer.compare(y.optInt("n"), x.optInt("n")); return c1 != 0 ? c1 : Long.compare(y.optLong("at"), x.optLong("at")); });
        JSONArray out = new JSONArray(); for (int i = 0; i < l.size() && i < max; i++) out.put(l.get(i));
        return out;
    }
    /* (2026-12-11) the app in front is written to a tiny file when it changes, so the "Hi Mayra" listener (it runs in its
       own process) knows when WhatsApp is open and keeps off the mic — his voice notes then record clean */
    private static String frontLast = "";
    private void frontNote(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pc = e.getPackageName(); if (pc == null) return;
        String pk = pc.toString();
        if (pk.isEmpty() || pk.equals("android") || pk.equals("com.android.systemui") || pk.contains("inputmethod") || pk.contains("keyboard")) return;
        if (pk.equals(frontLast)) return;
        frontLast = pk;
        try (java.io.FileOutputStream f = new java.io.FileOutputStream(new java.io.File(getFilesDir(), "mayra_front"))) { f.write(pk.getBytes("UTF-8")); } catch (Exception ignored) { }
    }

    private void watchEvent(AccessibilityEvent e) {
        if (watchMap == null) watchLoad(this);
        if (!watching) return;
        int t = e.getEventType();
        CharSequence pkc = e.getPackageName(); String pk = pkc == null ? "" : pkc.toString();
        if (pk.isEmpty() || pk.equals(getPackageName()) || WATCH_SKIP_PKG.matcher(pk).matches()) return;
        boolean kb = WATCH_KB_PKG.matcher(pk).matches();
        boolean sysui = pk.equals("com.android.systemui");
        if (sysui) {   // quick settings tiles and the panel are learned, but NEVER the lock screen (PIN / pattern pad)
            try { android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE); if (km != null && km.isKeyguardLocked()) return; } catch (Throwable ig) { return; }
        }
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {   // a new screen inside the same job: its title is a step too
            if (kb) return;
            java.util.List<CharSequence> tl = e.getText();
            String title = (tl != null && !tl.isEmpty() && tl.get(0) != null) ? tl.get(0).toString().trim() : "";
            if (!title.isEmpty() && title.length() <= 40 && !title.matches(".*\\d{5,}.*") && pk.equals(routePkg)) routeStep(pk, "[screen: " + title + "]");
            return;
        }
        if (t != AccessibilityEvent.TYPE_VIEW_CLICKED && t != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) return;   // taps only, never typing
        if (learning) return;   // "teach Mayra" recording is on: that has its own steps
        AccessibilityNodeInfo n = e.getSource();
        if (n == null || n.isEditable() || n.isPassword()) return;   // a text box: nothing kept
        String text = n.getText() == null ? "" : n.getText().toString().trim();
        String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim();
        String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
        AccessibilityNodeInfo p = n;
        for (int i = 0; i < 3 && desc.isEmpty() && p != null; i++) {
            p = p.getParent(); if (p == null) break;
            if (p.getContentDescription() != null) desc = p.getContentDescription().toString().trim();
            if (id.isEmpty() && p.getViewIdResourceName() != null) id = p.getViewIdResourceName();
        }
        // a button's name is short; long text is a message / post / a person's chat row: never kept
        if (text.length() > 28 || text.matches(".*\\d{5,}.*")) text = "";
        if (desc.length() > 40 || desc.matches(".*\\d{5,}.*")) desc = "";
        String label = !desc.isEmpty() ? desc : text;
        String shortId = id.contains("/") ? id.substring(id.indexOf('/') + 1) : id;
        if (sysui && (label.length() < 3 || label.matches(".*\\d.*") || shortId.matches("(?i).*(pin|key|digit|password|lock|pattern).*"))) return;
        if (kb) {   // keyboard: only named function keys (emoji, language, delete, paste, mic…), never letters or numbers
            if (label.length() < 2 || !WATCH_KB_KEY.matcher(label).matches()) return;
            pk = "keyboard";
        }
        if (label.isEmpty() && shortId.isEmpty()) return;
        if (label.isEmpty()) label = "#" + shortId;
        if (!kb) routeStep(pk, (t == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ? "long-press " : "tap ") + "\"" + label + "\"");
        try {
            Rect r = new Rect(); n.getBoundsInScreen(r);
            DisplayMetrics dm = realMetrics(this);
            String key = pk + "|" + label.toLowerCase();
            JSONObject o = watchMap.optJSONObject(key);
            if (o == null) { o = new JSONObject(); o.put("pkg", pk); o.put("label", label); o.put("n", 0); }
            o.put("id", shortId);
            o.put("x", Math.round(100f * r.exactCenterX() / Math.max(1, dm.widthPixels)));
            o.put("y", Math.round(100f * r.exactCenterY() / Math.max(1, dm.heightPixels)));
            o.put("n", o.optInt("n") + 1);
            o.put("at", System.currentTimeMillis());
            if (t == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) o.put("long", true);
            watchMap.put(key, o);
            watchDirty++;
            watchSave(this, false);
        } catch (Exception ignored) { }
    }

    static volatile boolean learning = false;
    static final ArrayList<JSONObject> learnSteps = new ArrayList<>();
    static void learnStart() { synchronized (learnSteps) { learnSteps.clear(); } learning = true; }
    static JSONArray learnStop() { learning = false; synchronized (learnSteps) { JSONArray a = new JSONArray(); for (JSONObject o : learnSteps) a.put(o); return a; } }
    static int learnCount() { synchronized (learnSteps) { return learnSteps.size(); } }
    private void learnEvent(AccessibilityEvent e) {
        if (!learning) return;
        int t = e.getEventType();
        if (t != AccessibilityEvent.TYPE_VIEW_CLICKED && t != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
                && t != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && t != AccessibilityEvent.TYPE_VIEW_SCROLLED
                && t != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkc = e.getPackageName();
        String pk = pkc == null ? "" : pkc.toString();
        if (pk.isEmpty() || pk.equals(getPackageName()) || pk.contains("inputmethod") || pk.contains("keyboard") || pk.equals("com.android.systemui")) return;
        try {
            JSONObject o = new JSONObject();
            o.put("pkg", pk);
            o.put("at", System.currentTimeMillis());
            AccessibilityNodeInfo n = e.getSource();
            String text = "", desc = "", id = "", cls = e.getClassName() == null ? "" : e.getClassName().toString();
            if (n != null) {
                text = n.getText() == null ? "" : n.getText().toString();
                desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
                id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
                if (n.getClassName() != null) cls = n.getClassName().toString();
                // a tap on an icon inside a button: borrow the name of the nearest named parent
                AccessibilityNodeInfo p = n;
                for (int i = 0; i < 3 && text.isEmpty() && desc.isEmpty() && p != null; i++) {
                    p = p.getParent();
                    if (p == null) break;
                    if (p.getContentDescription() != null) desc = p.getContentDescription().toString();
                    if (id.isEmpty() && p.getViewIdResourceName() != null) id = p.getViewIdResourceName();
                }
                Rect r = new Rect(); n.getBoundsInScreen(r);
                DisplayMetrics dm = realMetrics(this);
                o.put("x", Math.round(100f * r.exactCenterX() / Math.max(1, dm.widthPixels)));
                o.put("y", Math.round(100f * r.exactCenterY() / Math.max(1, dm.heightPixels)));
            }
            if (t == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                List<CharSequence> tl = e.getText();
                text = (tl != null && !tl.isEmpty() && tl.get(0) != null) ? tl.get(0).toString() : text;
                o.put("type", "type");
            } else if (t == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) o.put("type", "long");
            else if (t == AccessibilityEvent.TYPE_VIEW_SCROLLED) o.put("type", "scroll");
            else if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) { o.put("type", "screen"); List<CharSequence> tl = e.getText(); if (tl != null && !tl.isEmpty() && tl.get(0) != null) text = tl.get(0).toString(); }
            else o.put("type", "tap");
            o.put("text", text.length() > 120 ? text.substring(0, 120) : text);
            o.put("desc", desc.length() > 120 ? desc.substring(0, 120) : desc);
            o.put("id", id);
            o.put("cls", cls);
            synchronized (learnSteps) {
                int last = learnSteps.size() - 1;
                if (last >= 0) {
                    JSONObject prev = learnSteps.get(last);
                    String pt = prev.optString("type");
                    // typing: one step per box (its final text); scrolling and screens: no repeats in a row
                    if (("type".equals(pt) && "type".equals(o.optString("type")) && prev.optString("id").equals(id) && prev.optString("pkg").equals(pk))
                            || ("scroll".equals(pt) && "scroll".equals(o.optString("type")))
                            || ("screen".equals(pt) && "screen".equals(o.optString("type")))) { learnSteps.set(last, o); return; }
                }
                if (learnSteps.size() < 80) learnSteps.add(o);
            }
        } catch (Exception ignored) {}
    }

    // do one learned step: find the element by its id, then its name, on the screen as it is NOW; tap or long-press it
    static String nodeAct(String id, String text, String desc, boolean longPress) {
        MayraAccessService s = instance;
        if (s == null) return "no-service";
        for (AccessibilityNodeInfo root : roots()) {
            if (root == null) continue;
            AccessibilityNodeInfo hit = null;
            if (id != null && !id.isEmpty()) {
                List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(id);
                if (l != null) for (AccessibilityNodeInfo n : l) {
                    if (n == null || !n.isVisibleToUser()) continue;
                    String nt = n.getText() == null ? "" : n.getText().toString(), nd = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
                    // the same id can repeat (a list): prefer the one with the same name, else the first visible
                    if (hit == null) hit = n;
                    if ((!text.isEmpty() && text.equals(nt)) || (!desc.isEmpty() && desc.equals(nd))) { hit = n; break; }
                }
            }
            if (hit == null) {
                List<AccessibilityNodeInfo> all = new ArrayList<>();
                all(root, all);
                for (AccessibilityNodeInfo n : all) {
                    if (n == null || !n.isVisibleToUser()) continue;
                    String nt = n.getText() == null ? "" : n.getText().toString(), nd = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
                    if ((!desc.isEmpty() && desc.equalsIgnoreCase(nd)) || (!text.isEmpty() && text.equalsIgnoreCase(nt))) { hit = n; break; }
                }
            }
            if (hit == null) continue;
            AccessibilityNodeInfo t = hit;
            int act = longPress ? AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK;
            for (int i = 0; i < 4 && t != null; i++) {
                if ((longPress ? t.isLongClickable() : t.isClickable()) && t.performAction(act)) return "ok";
                t = t.getParent();
            }
            // nothing clickable said yes: press the element's own spot with a finger gesture
            Rect r = new Rect(); hit.getBoundsInScreen(r);
            if (Build.VERSION.SDK_INT >= 24 && r.width() > 0) {
                Path pth = new Path(); pth.moveTo(r.exactCenterX(), r.exactCenterY());
                boolean ok = s.dispatchGesture(new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(pth, 0, longPress ? 700 : 60)).build(), null, null);
                return ok ? "ok" : "gesture-failed";
            }
            return "not-clickable";
        }
        return "not-found";
    }

    static float[] findWaVoiceButton() {
        // (2026-12-02) the chat's own voice messages are also described as "Voice message, 0:27" — pressing one of
        // those selected the message instead of recording. Now: WhatsApp's mic button by its id first; otherwise only a
        // described button with no digits in its description, and the lowest one on the screen. The mic sits at the bottom,
        // or just above the keyboard when the keyboard is open — it is still the lowest such button either way.
        float[] best = null;
        for (AccessibilityNodeInfo root : roots()) {
            if (root == null || root.getPackageName() == null) continue;
            String pk = root.getPackageName().toString();
            if (!pk.equals("com.whatsapp") && !pk.equals("com.whatsapp.w4b") && !pk.startsWith("org.telegram.")) continue;   // (2026-12-16) Telegram's "Voice message" mic is found the same way
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            all(root, all);
            for (AccessibilityNodeInfo n : all) {
                if (n == null || !n.isVisibleToUser()) continue;
                String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
                String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString().toLowerCase();
                boolean byId = id.endsWith(":id/voice_note_btn");
                boolean byDesc = (d.contains("voice message") || d.contains("voice note") || d.contains("record voice"))
                        && !d.contains("play") && !d.matches(".*\\d.*") && !id.contains("conversation_row") && !id.contains("message");
                if (!byId && !byDesc) continue;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 0) continue;
                if (byId) return new float[]{r.exactCenterX(), r.exactCenterY(), 1};
                if (best == null || r.exactCenterY() > best[1]) best = new float[]{r.exactCenterX(), r.exactCenterY(), 0};
            }
        }
        return best;
    }

    private static void holdNext(final boolean keep) {
        final MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 26 || holdStroke == null) { holding = false; return; }
        if (lockPending && keep) {                 // (2026-12-02) slide up to WhatsApp's lock, then lift: recording goes on by itself
            lockPending = false;
            try {
                Path up = new Path();
                up.moveTo(holdX, holdY);
                up.lineTo(holdX, Math.max(1f, holdY - lockDy));
                holdStroke = holdStroke.continueStroke(up, 0, 650, false);
                GestureDescription g = new GestureDescription.Builder().addStroke(holdStroke).build();
                s.dispatchGesture(g, new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription d) { holding = false; holdStroke = null; locked = true; }
                    @Override public void onCancelled(GestureDescription d) { holding = false; holdStroke = null; }
                }, null);
            } catch (Exception e) { holding = false; holdStroke = null; }
            return;
        }
        Path p = new Path();
        p.moveTo(holdX, holdY);
        try {
            holdStroke = holdStroke.continueStroke(p, 0, keep ? 400 : 40, keep);
            GestureDescription g = new GestureDescription.Builder().addStroke(holdStroke).build();
            s.dispatchGesture(g, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription d) {
                    if (!keep) { holding = false; holdStroke = null; return; }
                    if (System.currentTimeMillis() - holdStartedAt > 58000) holding = false;   // WhatsApp limit for this trick
                    holdNext(holding);
                }
                @Override public void onCancelled(GestureDescription d) { holding = false; holdStroke = null; }
            }, null);
        } catch (Exception e) { holding = false; holdStroke = null; }
    }

    static boolean voiceHoldStart(float x, float y) {
        final MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 26 || holding) return false;
        holdX = x; holdY = y; lockPending = false; locked = false;
        Path p = new Path();
        p.moveTo(x, y);
        holdStroke = new GestureDescription.StrokeDescription(p, 0, 400, true);
        holding = true;
        holdStartedAt = System.currentTimeMillis();
        boolean ok = s.dispatchGesture(new GestureDescription.Builder().addStroke(holdStroke).build(), new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { holdNext(holding); }
            @Override public void onCancelled(GestureDescription d) { holding = false; holdStroke = null; }
        }, null);
        if (!ok) { holding = false; holdStroke = null; }
        return ok;
    }

    // the next continued stroke lifts the finger, and WhatsApp sends the recording
    static void voiceHoldStop() { holding = false; }

    // (2026-12-02) the whole "press, wait, slide up onto the lock, let go" as ONE gesture chain inside Android,
    // so nothing from the page can delay it or cut it in the middle. After it, WhatsApp records on its own.
    static boolean voiceLockGesture(final float x, final float y, float dy) {
        final MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 26) return false;
        if (dy <= 0) dy = Math.max(200f, realMetrics(s).heightPixels * 0.22f);
        final float up = dy;
        holding = false; holdStroke = null; lockPending = false; locked = false;
        try {
            Path p1 = new Path();
            p1.moveTo(x, y);
            final GestureDescription.StrokeDescription s1 = new GestureDescription.StrokeDescription(p1, 0, 550, true);
            return s.dispatchGesture(new GestureDescription.Builder().addStroke(s1).build(), new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription d) {
                    try {
                        Path p2 = new Path();
                        p2.moveTo(x, y);
                        p2.lineTo(x, Math.max(1f, y - up));
                        GestureDescription.StrokeDescription s2 = s1.continueStroke(p2, 0, 600, false);
                        s.dispatchGesture(new GestureDescription.Builder().addStroke(s2).build(), new GestureResultCallback() {
                            @Override public void onCompleted(GestureDescription d2) { locked = true; }
                            @Override public void onCancelled(GestureDescription d2) { locked = false; }
                        }, null);
                    } catch (Exception e) { locked = false; }
                }
                @Override public void onCancelled(GestureDescription d) { locked = false; }
            }, null);
        } catch (Exception e) { return false; }
    }

    // (2026-12-02) throw a recording away the WhatsApp way: press the mic and slide left ("slide to cancel")
    static boolean voiceCancelGesture(float x, float y) {
        MayraAccessService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 24) return false;
        try {
            Path p = new Path();
            p.moveTo(x, y);
            p.lineTo(Math.max(1f, x - realMetrics(s).widthPixels * 0.6f), y);
            return s.dispatchGesture(new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, 700)).build(), null, null);
        } catch (Exception e) { return false; }
    }

    // (2026-12-02) lock the recording: the held finger slides up by dy pixels onto WhatsApp's lock and lifts.
    // Then the recording keeps going without a held finger, and it is sent with WhatsApp's own Send button.
    static volatile boolean lockPending = false, locked = false;
    static volatile float lockDy = 0;
    static boolean voiceLock(float dy) {
        MayraAccessService s = instance;
        if (s == null || !holding || holdStroke == null) return false;
        if (dy <= 0) dy = Math.max(200f, realMetrics(s).heightPixels * 0.22f);
        lockDy = dy; locked = false; lockPending = true;
        return true;
    }

    static boolean hideKeyboard() {
        MayraAccessService s = instance;
        if (s == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                return s.getSoftKeyboardController().setShowMode(AccessibilityService.SHOW_MODE_HIDDEN)
                        && s.getSoftKeyboardController().setShowMode(AccessibilityService.SHOW_MODE_AUTO);
            }
        } catch (Exception ignored) {}
        return false;
    }

    // ==================== NOTIFICATION EFFECT (2026-12-08) ====================
    // A light runs around the screen edges when a notification comes. It has its own ON/OFF (prefs "mayra_fx"),
    // works with Mayra closed and without internet. If the screen is off, it wakes the screen on a black background,
    // shows the light, and turns the screen off again (only if the phone is still locked).
    static final String FX_PREFS = "mayra_fx";
    private static android.view.View fxView;
    private static android.os.PowerManager.WakeLock fxWl;
    private static Runnable fxEnd;
    private static final android.os.Handler FXH = new android.os.Handler(android.os.Looper.getMainLooper());

    // called by MayraNotifyService through reflection (a build without this service still compiles)
    public static void edgeFx(android.content.Context ctx, String pkg, String label) {
        try {
            android.content.SharedPreferences sp = ctx.getSharedPreferences(FX_PREFS, 0);
            if (!sp.getBoolean("on", false)) return;
            if ("chat".equals(sp.getString("apps", "all")) && !fxChatPkg(pkg)) return;
            fxPost(sp, label, false);
        } catch (Throwable ignored) {}
    }

    static boolean fxTest(android.content.Context ctx) {
        return fxPost(ctx.getSharedPreferences(FX_PREFS, 0), "Mayra · Notification Effect", true);
    }

    static boolean fxChatPkg(String p) {
        p = p == null ? "" : p.toLowerCase();
        String[] k = {"whatsapp", "orca", "instagram", "telegram", "snapchat", "messaging", "mms", "sms", "dialer", "telecom",
                "incallui", "imo", "viber", "signal", "musically", "skype", "messenger", "line", "wechat", "botim"};
        for (String x : k) if (p.contains(x)) return true;
        return false;
    }

    private static boolean fxPost(final android.content.SharedPreferences sp, final String label, final boolean test) {
        final MayraAccessService s = instance;
        if (s == null) return false;
        FXH.post(() -> { try { s.fxShow(sp, label, test); } catch (Throwable ignored) {} });
        return true;
    }

    private static int[] fxColors(String csv) {
        java.util.ArrayList<Integer> l = new java.util.ArrayList<>();
        for (String c : (csv == null ? "" : csv).split(",")) {
            try { if (!c.trim().isEmpty()) l.add(android.graphics.Color.parseColor(c.trim())); } catch (Throwable ignored) {}
            if (l.size() >= 3) break;
        }
        if (l.isEmpty()) { l.add(0xFFFF004C); l.add(0xFF00C3FF); l.add(0xFF7C4DFF); }
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    private void fxShow(android.content.SharedPreferences sp, String label, boolean test) {
        android.view.WindowManager wm = (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        int dur = Math.max(2, Math.min(10, sp.getInt("dur", 4))) * 1000;
        boolean screenOn = pm == null || pm.isInteractive();
        boolean woke = false;
        // (2026-12-10) screen off: a fully black screen with the edge light and the name pill ("offedge" on, the default),
        // or only the small name pill. The black layer is put up BEFORE the screen wakes, so the lock screen never flashes.
        final boolean offEdge = sp.getBoolean("offedge", true);
        if (!screenOn) {
            if (!sp.getBoolean("wake", true)) return;
            if (!offEdge && (!sp.getBoolean("pill", true) || label == null || label.isEmpty())) return;
        }
        // a new notification while the light is still on: start it again
        if (fxEnd != null) FXH.removeCallbacks(fxEnd);
        if (fxView != null) { try { wm.removeView(fxView); } catch (Throwable ignored) {} fxView = null; }

        float d = getResources().getDisplayMetrics().density;
        float radius = 30 * d;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                android.view.RoundedCorner rc = wm.getCurrentWindowMetrics().getWindowInsets().getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT);
                if (rc != null && rc.getRadius() > 0) radius = rc.getRadius();
            }
        } catch (Throwable ignored) {}
        FxView v = new FxView(this, fxColors(sp.getString("colors", "")), sp.getString("style", "flow"),
                Math.max(1, Math.min(5, sp.getInt("speed", 3))), Math.max(2, Math.min(10, sp.getInt("width", 4))) * d,
                radius, dur, !screenOn, sp.getBoolean("pill", true) ? label : null, d);
        v.edgeInDark = offEdge;
        android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                android.graphics.PixelFormat.TRANSLUCENT);
        if (Build.VERSION.SDK_INT >= 28) lp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0);
        if (!screenOn) lp.screenBrightness = 0.08f;   // dim: only the pill needs to be seen
        try { wm.addView(v, lp); fxView = v; } catch (Throwable e) { return; }
        if (!screenOn) {
            try {
                @SuppressWarnings("deprecation")
                android.os.PowerManager.WakeLock wl = pm.newWakeLock(android.os.PowerManager.SCREEN_DIM_WAKE_LOCK
                        | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "mayra:fx");
                wl.acquire(dur + 1500L);
                if (fxWl != null && fxWl.isHeld()) try { fxWl.release(); } catch (Throwable ignored) {}
                fxWl = wl; woke = true;
            } catch (Throwable ignored) {}
        }
        final boolean wokeF = woke;
        fxEnd = () -> {
            boolean lockNow = false;
            if (wokeF) {
                try { if (fxWl != null && fxWl.isHeld()) fxWl.release(); } catch (Throwable ignored) {}
                // the screen was off: if nobody unlocked the phone meanwhile, turn it off again while the black layer is still up
                try { if (km != null && km.isKeyguardLocked() && Build.VERSION.SDK_INT >= 28) lockNow = performGlobalAction(8); } catch (Throwable ignored) {}
            }
            final android.view.View gone = fxView;
            Runnable rm = () -> { try { if (gone != null) wm.removeView(gone); } catch (Throwable ignored) {} if (fxView == gone) fxView = null; };
            if (lockNow) FXH.postDelayed(rm, 700); else rm.run();
        };
        FXH.postDelayed(fxEnd, dur);
    }

    static class FxView extends android.view.View {
        final int[] cols; final String style; final int speed; final float w, radius, d; final long dur, t0; final boolean dark; final String label;
        boolean edgeInDark = true;
        final android.graphics.Paint line = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Paint glow = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Paint pill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Paint txt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.RectF r = new android.graphics.RectF();
        final android.graphics.Matrix m = new android.graphics.Matrix();
        android.graphics.Shader sh; int shW = 0, shH = 0;

        FxView(android.content.Context c, int[] cols, String style, int speed, float w, float radius, long dur, boolean dark, String label, float d) {
            super(c);
            this.cols = cols; this.style = style == null ? "flow" : style; this.speed = speed; this.w = w; this.radius = radius;
            this.dur = dur; this.dark = dark; this.label = label; this.d = d; this.t0 = android.os.SystemClock.uptimeMillis();
            line.setStyle(android.graphics.Paint.Style.STROKE); line.setStrokeWidth(w); line.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            glow.setStyle(android.graphics.Paint.Style.STROKE); glow.setStrokeWidth(w * 3.2f);
            pill.setColor(0xF2FFFFFF);
            txt.setColor(0xFF1B1B22); txt.setTextSize(13 * d); txt.setTextAlign(android.graphics.Paint.Align.CENTER);
            txt.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        }

        private android.graphics.Shader makeShader(float cx, float cy) {
            int n = cols.length;
            if ("chase".equals(style)) {
                // bright "comets" of each colour with dark gaps between them
                int k = Math.max(2, n) * 2;
                int[] cs = new int[k * 3 + 1]; float[] ps = new float[k * 3 + 1];
                for (int i = 0; i < k; i++) {
                    int col = cols[i % n];
                    float a = (float) i / k, b = (float) (i + 1) / k;
                    cs[i * 3] = col & 0x00FFFFFF; ps[i * 3] = a;
                    cs[i * 3 + 1] = col; ps[i * 3 + 1] = a + (b - a) * 0.45f;
                    cs[i * 3 + 2] = col & 0x00FFFFFF; ps[i * 3 + 2] = a + (b - a) * 0.75f;
                }
                cs[k * 3] = cs[0]; ps[k * 3] = 1f;
                return new android.graphics.SweepGradient(cx, cy, cs, ps);
            }
            // flow / pulse: the chosen colours blend all the way round (twice), closing the circle
            int[] cs = new int[n * 2 + 1];
            for (int i = 0; i < n * 2; i++) cs[i] = cols[i % n];
            cs[n * 2] = cols[0];
            if (n == 1) { cs = new int[]{cols[0], blend(cols[0], 0xFFFFFFFF, 0.45f), cols[0], blend(cols[0], 0xFFFFFFFF, 0.45f), cols[0]}; }
            return new android.graphics.SweepGradient(cx, cy, cs, null);
        }

        private static int blend(int a, int b, float t) {
            int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
            return 0xFF000000 | ((int) (ar + (br - ar) * t) << 16) | ((int) (ag + (bg - ag) * t) << 8) | (int) (ab + (bb - ab) * t);
        }

        @Override protected void onDraw(android.graphics.Canvas c) {
            int W = getWidth(), H = getHeight();
            if (W == 0 || H == 0) return;
            long t = android.os.SystemClock.uptimeMillis() - t0;
            float env = Math.min(1f, t / 300f) * Math.min(1f, Math.max(0f, (dur - t) / 500f));
            if (dark) c.drawColor(android.graphics.Color.BLACK);
            if (sh == null || shW != W || shH != H) { sh = makeShader(W / 2f, H / 2f); shW = W; shH = H; }
            float deg = (t / 1000f) * (40f + speed * 45f);
            m.setRotate(deg % 360f, W / 2f, H / 2f); sh.setLocalMatrix(m);
            float a = env;
            if ("pulse".equals(style)) a *= 0.35f + 0.65f * (float) (0.5 + 0.5 * Math.sin(t / 1000.0 * Math.PI * (0.8 + speed * 0.35)));
            line.setShader(sh); glow.setShader(sh);
            line.setAlpha((int) (255 * a)); glow.setAlpha((int) (90 * a));
            float in = w / 2f;
            r.set(in, in, W - in, H - in);
            float rad = Math.max(0, radius - in);
            if (!dark || edgeInDark) { c.drawRoundRect(r, rad, rad, glow); c.drawRoundRect(r, rad, rad, line); }
            if (label != null && !label.isEmpty()) {
                String s = label.length() > 34 ? label.substring(0, 33) + "…" : label;
                float tw = txt.measureText(s) + 28 * d, ph = 30 * d, top = 34 * d;
                float slide = Math.min(1f, t / 350f) * Math.min(1f, Math.max(0f, (dur - t) / 350f));
                float y = top - (1 - slide) * (ph + top);
                pill.setAlpha((int) (242 * slide)); txt.setAlpha((int) (255 * slide));
                r.set(W / 2f - tw / 2, y, W / 2f + tw / 2, y + ph);
                if (dark && !edgeInDark) {   // screen was off, pill only: a thin ring of the chosen colours around the pill, nothing else on screen
                    android.graphics.RectF g = new android.graphics.RectF(r.left - 2.5f * d, r.top - 2.5f * d, r.right + 2.5f * d, r.bottom + 2.5f * d);
                    line.setStrokeWidth(2.2f * d); line.setAlpha((int) (255 * slide));
                    m.setRotate(deg % 360f, g.centerX(), g.centerY());
                    android.graphics.Shader ps = makeShader(g.centerX(), g.centerY()); ps.setLocalMatrix(m); line.setShader(ps);
                    c.drawRoundRect(g, g.height() / 2, g.height() / 2, line); line.setStrokeWidth(w);
                }
                c.drawRoundRect(r, ph / 2, ph / 2, pill);
                c.drawText(s, W / 2f, y + ph / 2 - (txt.descent() + txt.ascent()) / 2, txt);
            }
            if (t < dur) postInvalidateOnAnimation();
        }
    }
}

