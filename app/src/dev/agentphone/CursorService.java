package dev.agentphone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.os.Build;
import android.util.Log;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.List;

public class CursorService extends Service {
    private WindowManager wm;
    private CursorView view;
    private int x = 200;
    private int y = 200;
    private String label = "";
    /** Visible cursor opacity in percent. */
    private int opacity = 100;
    /** True when the cursor lives in a trusted accessibility overlay (no 0.8 alpha cap). */
    private boolean trustedOverlay;
    private boolean attaching;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean watching = true;
    private Thread tapWatcher;
    private AdbTapTracker adbTracker;
    private ControlReceiver control;
    private static volatile CursorService live;

    @Override
    public void onCreate() {
        super.onCreate();
        live = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        view = new CursorView(this);
        view.setPosition(x, y, label);
        opacity = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).getInt("opacity", 100);
        // Android 12+ silently rewrites LayoutParams.alpha to 0.8 for an untrusted,
        // pass-through TYPE_APPLICATION_OVERLAY window (so touches still reach the app
        // below). An accessibility overlay is a trusted window and keeps the requested
        // alpha, so use one while the accessibility service is available.
        WindowManager a11yWm = TapListenerService.overlayWindowManager();
        try {
            if (a11yWm == null) {
                throw new IllegalStateException("accessibility service not connected");
            }
            a11yWm.addView(view, buildParams(
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY));
            trustedOverlay = true;
        } catch (Throwable t) {
            Log.w("AgentCursor", "accessibility overlay unavailable: " + t);
            wm.addView(view, buildParams(
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY));
            trustedOverlay = false;
        }
        view.setAlpha(alphaFor(opacity));

        startForeground(1, buildNotification());
        // Implicit broadcasts no longer reach manifest receivers, so listen here too.
        control = new ControlReceiver();
        IntentFilter controlFilter = new IntentFilter();
        controlFilter.addAction(ControlReceiver.ACTION_OPACITY);
        controlFilter.addAction(ControlReceiver.ACTION_MOVE);
        controlFilter.addAction(ControlReceiver.ACTION_TRAIL);
        controlFilter.addAction(ControlReceiver.ACTION_CLICK);
        controlFilter.addAction(ControlReceiver.ACTION_TEXT);
        controlFilter.addAction(ControlReceiver.ACTION_SWIPE);
        controlFilter.addAction(ControlReceiver.ACTION_KEY);
        registerReceiver(control, controlFilter);
        if (getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                .getBoolean("adb_direct", true)) {
            adbTracker = new AdbTapTracker(this);
            adbTracker.start();
        }
        startTapWatcher();
    }

    /** Moves the cursor from an adb control broadcast; false when the service is not up. */
    static boolean moveRemote(int tx, int ty) {
        CursorService service = live;
        if (service == null) {
            return false;
        }
        Log.i("AgentInput", "move " + tx + "," + ty);
        service.moveTo(tx, ty);
        return true;
    }

    /** Walks the cursor along a remote swipe, so it tracks the gesture as it happens. */
    static void followRemoteSwipe(int x1, int y1, int x2, int y2, int durationMs) {
        final CursorService service = live;
        if (service == null) {
            return;
        }
        final int steps = 12;
        for (int i = 1; i <= steps; i++) {
            final int tx = x1 + (x2 - x1) * i / steps;
            final int ty = y1 + (y2 - y1) * i / steps;
            service.handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    service.moveTo(tx, ty);
                }
            }, (long) durationMs * i / steps);
        }
    }

    /** Draws (or, with an empty list, clears) the trail from an adb control broadcast. */
    static void setRemoteTrail(List<float[]> points) {
        final CursorService service = live;
        if (service == null) {
            return;
        }
        final List<float[]> copy = new ArrayList<>(points);
        service.handler.post(new Runnable() {
            @Override
            public void run() {
                if (service.view == null) {
                    return;
                }
                if (copy.isEmpty()) {
                    service.view.clearTrail();
                } else {
                    service.view.setTrail(copy);
                }
                Log.i("AgentInput", "trail points=" + copy.size());
            }
        });
    }

    private WindowManager.LayoutParams buildParams(int type) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.alpha = 1f;
        if (Build.VERSION.SDK_INT >= 30) {
            // Cover the whole display, including the status bar strip, so screen
            // coordinates map 1:1 to canvas coordinates.
            lp.setFitInsetsTypes(0);
            lp.setFitInsetsSides(0);
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }
        return lp;
    }

    /**
     * Follows taps. Prefers exact points from the digitizer, read through the app's own
     * adb connection, and falls back to accessibility element centres when that is not
     * connected.
     */
    private void startTapWatcher() {
        tapWatcher = new Thread(new Runnable() {
            @Override
            public void run() {
                int seenA11y = TapListenerService.seq;
                int seenAdbTap = -1;
                long adbClearAt = 0;
                List<float[]> lastAdbTrail = null;
                while (watching) {
                    if (view != null && !attaching && !view.isAttachedToWindow()) {
                        // An accessibility overlay dies with its accessibility connection;
                        // put the cursor back on screen whenever it goes missing.
                        attaching = true;
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                attachOverlay();
                            }
                        });
                    }
                    if (!trustedOverlay && TapListenerService.overlayWindowManager() != null) {
                        // Accessibility service came up after us: retry the trusted window.
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                ensureTrustedOverlay();
                            }
                        });
                    }
                    if (adbTracker != null && adbTracker.isConnected()) {
                        int seq = adbTracker.tapSeq();
                        if (seq != seenAdbTap) {
                            seenAdbTap = seq;
                            int tx = adbTracker.tapX();
                            int ty = adbTracker.tapY();
                            if (tx >= 0 && ty >= 0) {
                                Log.i("AgentTap", "adb " + tx + "," + ty);
                                moveTo(tx, ty);
                            }
                        }
                        List<float[]> pts = adbTracker.snapshotTrail();
                        if (pts != lastAdbTrail) {
                            lastAdbTrail = pts;
                            if (trailEnabled()) {
                                final List<float[]> copy = new ArrayList<>(pts);
                                handler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (view != null) {
                                            view.setTrail(copy);
                                        }
                                    }
                                });
                            }
                        }
                        if (adbTracker.isDown()) {
                            adbClearAt = 0;
                        } else if (lastAdbTrail != null && !lastAdbTrail.isEmpty()) {
                            if (adbClearAt == 0) {
                                adbClearAt = System.currentTimeMillis();
                            } else if (System.currentTimeMillis() - adbClearAt > 800) {
                                adbClearAt = 0;
                                handler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (view != null) {
                                            view.clearTrail();
                                        }
                                    }
                                });
                            }
                        }
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException e) {
                            return;
                        }
                        continue;
                    }
                    if (TapListenerService.seq != seenA11y) {
                        seenA11y = TapListenerService.seq;
                        final int tx = TapListenerService.x;
                        final int ty = TapListenerService.y;
                        if (tx >= 0 && ty >= 0) {
                            Log.i("AgentTap", "a11y " + tx + "," + ty);
                            moveTo(tx, ty);
                        }
                    }
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "tap-watcher");
        tapWatcher.start();
    }

    /**
     * Untrusted pass-through overlays are capped at 0.8 alpha by the platform, so a
     * fallback window has to be over-driven to look the same; a trusted overlay is exact.
     */
    private float alphaFor(int percent) {
        float p = Math.max(0, Math.min(100, percent)) / 100f;
        return trustedOverlay ? p : Math.min(1f, p / 0.8f);
    }

    /** Adds the cursor window, preferring the trusted accessibility overlay type. */
    private void attachOverlay() {
        if (view == null) {
            attaching = false;
            return;
        }
        if (view.isAttachedToWindow()) {
            attaching = false;
            return;
        }
        WindowManager a11yWm = TapListenerService.overlayWindowManager();
        if (a11yWm != null) {
            try {
                a11yWm.addView(view, buildParams(
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY));
                trustedOverlay = true;
                view.setAlpha(alphaFor(opacity));
                attaching = false;
                Log.i("AgentCursor", "cursor window attached (accessibility overlay)");
                return;
            } catch (Throwable t) {
                Log.w("AgentCursor", "accessibility overlay failed: " + t);
            }
        }
        try {
            wm.addView(view, buildParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY));
            trustedOverlay = false;
            view.setAlpha(alphaFor(opacity));
            Log.i("AgentCursor", "cursor window attached (application overlay)");
        } catch (Throwable t) {
            Log.w("AgentCursor", "cursor window attach failed: " + t);
        }
        attaching = false;
    }

    /**
     * Called by the accessibility service when its connection comes or goes: the overlay
     * window belongs to that connection, so the cursor has to be rebuilt either way.
     */
    static void onAccessibilityChanged() {
        final CursorService service = live;
        if (service == null) {
            return;
        }
        service.handler.post(new Runnable() {
            @Override
            public void run() {
                service.rebuildOverlay();
            }
        });
    }

    /** Throws away the cursor window and adds a fresh one of the best available type. */
    private void rebuildOverlay() {
        if (view != null && view.isAttachedToWindow()) {
            try {
                wm.removeViewImmediate(view);
            } catch (Throwable ignored) {
            }
        }
        view = new CursorView(this);
        view.setPosition(x, y, label);
        view.setAlpha(alphaFor(opacity));
        trustedOverlay = false;
        attachOverlay();
    }

    /** Re-adds the cursor window as a trusted accessibility overlay once that is possible. */
    private void ensureTrustedOverlay() {
        if (trustedOverlay || view == null) {
            return;
        }
        WindowManager a11yWm = TapListenerService.overlayWindowManager();
        if (a11yWm == null) {
            return;
        }
        try {
            if (view.isAttachedToWindow()) {
                wm.removeViewImmediate(view);
            }
            a11yWm.addView(view, buildParams(
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY));
            trustedOverlay = true;
            view.setAlpha(alphaFor(opacity));
            Log.i("AgentCursor", "cursor window upgraded to accessibility overlay");
        } catch (Throwable t) {
            Log.w("AgentCursor", "accessibility overlay retry failed: " + t);
            if (!view.isAttachedToWindow()) {
                try {
                    wm.addView(view, buildParams(
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void setOpacity(int percent) {
        opacity = Math.max(0, Math.min(100, percent));
        android.util.Log.i("AgentCursor", "opacity " + opacity);
        if (view != null) {
            view.setAlpha(alphaFor(opacity));
            view.invalidate();
        }
    }

    private boolean trailEnabled() {
        return getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).getBoolean("trail", true);
    }

    private void moveTo(final int tx, final int ty) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                x = tx;
                y = ty;
                if (view != null) {
                    view.setPosition(x, y, label);
                    view.invalidate();
                }
            }
        });
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    "cursor", "Cursor", NotificationManager.IMPORTANCE_MIN);
            nm.createNotificationChannel(ch);
            return new Notification.Builder(this, "cursor")
                    .setContentTitle("Agent Phone")
                    .setContentText("Overlay active")
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                    .build();
        }
        return new Notification.Builder(this)
                .setContentTitle("Agent Phone")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            x = intent.getIntExtra("x", x);
            y = intent.getIntExtra("y", y);
            label = intent.getStringExtra("label");
            if (label == null) {
                label = "";
            }
            if (intent.hasExtra("opacity")) {
                setOpacity(intent.getIntExtra("opacity", opacity));
            }
            if (view != null) {
                view.setPosition(x, y, label);
                view.invalidate();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        live = null;
        watching = false;
        if (control != null) {
            try {
                unregisterReceiver(control);
            } catch (Exception ignored) {
            }
            control = null;
        }
        if (tapWatcher != null) {
            tapWatcher.interrupt();
        }
        if (adbTracker != null) {
            adbTracker.stop();
        }
        if (view != null && wm != null) {
            try {
                wm.removeView(view);
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
