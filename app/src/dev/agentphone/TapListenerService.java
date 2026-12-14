package dev.agentphone;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Rect;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/** Records where the user last tapped, using accessibility click events. */
public class TapListenerService extends AccessibilityService {
    /** Last tapped point in screen pixels, -1 when unknown. */
    static volatile int x = -1;
    static volatile int y = -1;
    /** Increments on every accepted tap. */
    static volatile int seq = 0;
    private static volatile TapListenerService instance;
    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        android.util.Log.i("AgentCursor", "accessibility service connected");
        CursorService.onAccessibilityChanged();
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
        CursorService.onAccessibilityChanged();
    }

    /**
     * Presses a key. Navigation and system keys go through accessibility global actions;
     * editing keys go through the NullIme, which must be the selected input method.
     */
    static boolean pressKey(String name) {
        TapListenerService service = instance;
        if (service == null || name == null) {
            return false;
        }
        String key = name.trim().toUpperCase(java.util.Locale.US).replace(' ', '_');
        int global = globalActionFor(key);
        boolean ok;
        if (global != 0) {
            ok = service.performGlobalAction(global);
        } else if (key.equals("ENTER") || key.equals("RETURN")) {
            ok = imeEnter(service);
        } else {
            int keyCode = keyCodeFor(key);
            ok = keyCode > 0 && NullIme.sendKey(keyCode);
            if (keyCode > 0 && !ok) {
                android.util.Log.w("AgentInput", "key " + key
                        + ": NullIme is not the active input method");
            }
        }
        android.util.Log.i("AgentInput", "key " + key + " ok=" + ok);
        return ok;
    }

    /** Presses the enter action of the focused field, through accessibility. */
    private static boolean imeEnter(TapListenerService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) {
            return false;
        }
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        boolean ok = focus != null && focus.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        if (focus != null) {
            focus.recycle();
        }
        root.recycle();
        return ok;
    }

    /** Accessibility global action for a key name, or 0 when it is not one. */
    private static int globalActionFor(String key) {
        if (key.equals("BACK")) {
            return GLOBAL_ACTION_BACK;
        } else if (key.equals("HOME")) {
            return GLOBAL_ACTION_HOME;
        } else if (key.equals("RECENTS") || key.equals("APP_SWITCH")) {
            return GLOBAL_ACTION_RECENTS;
        } else if (key.equals("NOTIFICATIONS") || key.equals("NOTIFICATION_SHADE")) {
            return GLOBAL_ACTION_NOTIFICATIONS;
        } else if (key.equals("QUICK_SETTINGS")) {
            return GLOBAL_ACTION_QUICK_SETTINGS;
        } else if (key.equals("POWER") || key.equals("POWER_DIALOG")) {
            return GLOBAL_ACTION_POWER_DIALOG;
        } else if (key.equals("LOCK") && android.os.Build.VERSION.SDK_INT >= 28) {
            return GLOBAL_ACTION_LOCK_SCREEN;
        } else if (key.equals("SCREENSHOT") && android.os.Build.VERSION.SDK_INT >= 28) {
            return GLOBAL_ACTION_TAKE_SCREENSHOT;
        }
        return 0;
    }

    /** Android key code for an editing key name (or a raw number), else -1. */
    private static int keyCodeFor(String key) {
        if (key.equals("ENTER") || key.equals("RETURN")) {
            return android.view.KeyEvent.KEYCODE_ENTER;
        } else if (key.equals("TAB")) {
            return android.view.KeyEvent.KEYCODE_TAB;
        } else if (key.equals("SPACE")) {
            return android.view.KeyEvent.KEYCODE_SPACE;
        } else if (key.equals("DEL") || key.equals("DELETE") || key.equals("FORWARD_DEL")) {
            return android.view.KeyEvent.KEYCODE_FORWARD_DEL;
        } else if (key.equals("BACKSPACE")) {
            return android.view.KeyEvent.KEYCODE_DEL;
        } else if (key.equals("ESCAPE") || key.equals("ESC")) {
            return android.view.KeyEvent.KEYCODE_ESCAPE;
        } else if (key.equals("UP")) {
            return android.view.KeyEvent.KEYCODE_DPAD_UP;
        } else if (key.equals("DOWN")) {
            return android.view.KeyEvent.KEYCODE_DPAD_DOWN;
        } else if (key.equals("LEFT")) {
            return android.view.KeyEvent.KEYCODE_DPAD_LEFT;
        } else if (key.equals("RIGHT")) {
            return android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
        }
        try {
            int raw = Integer.parseInt(key);
            return raw > 0 ? raw : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Drags across the app underneath from one screen point to another, as one
     * accessibility gesture. Returns false when the service is not connected.
     */
    static boolean swipeAt(final int x1, final int y1, final int x2, final int y2,
                           final int durationMs) {
        final TapListenerService service = instance;
        if (service == null) {
            return false;
        }
        Runnable job = new Runnable() {
            @Override
            public void run() {
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(x1, y1);
                path.lineTo(x2, y2);
                android.accessibilityservice.GestureDescription gesture =
                        new android.accessibilityservice.GestureDescription.Builder()
                                .addStroke(new android.accessibilityservice.GestureDescription
                                        .StrokeDescription(path, 0, durationMs))
                                .build();
                boolean ok = service.dispatchGesture(gesture,
                        new android.accessibilityservice.AccessibilityService
                                .GestureResultCallback() {
                            @Override
                            public void onCompleted(android.accessibilityservice
                                    .GestureDescription gestureDescription) {
                                android.util.Log.i("AgentInput", "swipe " + x1 + "," + y1
                                        + " -> " + x2 + "," + y2 + " completed");
                            }

                            @Override
                            public void onCancelled(android.accessibilityservice
                                    .GestureDescription gestureDescription) {
                                android.util.Log.i("AgentInput", "swipe " + x1 + "," + y1
                                        + " -> " + x2 + "," + y2 + " cancelled");
                            }
                        }, null);
                android.util.Log.i("AgentInput", "swipe " + x1 + "," + y1 + " -> "
                        + x2 + "," + y2 + " dispatched=" + ok);
            }
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            job.run();
        } else {
            MAIN.post(job);
        }
        return true;
    }

    /**
     * Types into the focused editable field of the foreground app.
     * Returns false when the service is not connected or no field accepted the text.
     */
    static boolean typeText(String text) {
        TapListenerService service = instance;
        if (service == null) {
            return false;
        }
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) {
            android.util.Log.i("AgentInput", "type: no active window");
            return false;
        }
        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null) {
            target = findEditable(root);
        }
        boolean ok = false;
        if (target != null) {
            android.os.Bundle args = new android.os.Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            target.recycle();
        }
        root.recycle();
        android.util.Log.i("AgentInput", "type " + text.length() + " chars ok=" + ok);
        return ok;
    }

    /** First visible editable node in the tree, as an owned copy. */
    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node) {
        if (node.isEditable() && node.isVisibleToUser()) {
            return AccessibilityNodeInfo.obtain(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            AccessibilityNodeInfo found = findEditable(child);
            child.recycle();
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Taps the app underneath at a screen point, by injecting an accessibility gesture.
     * Returns false when the service is not connected or the gesture was refused.
     */
    static boolean clickAt(final int px, final int py) {
        final TapListenerService service = instance;
        if (service == null) {
            return false;
        }
        final boolean[] dispatched = new boolean[1];
        Runnable job = new Runnable() {
            @Override
            public void run() {
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(px, py);
                android.accessibilityservice.GestureDescription gesture =
                        new android.accessibilityservice.GestureDescription.Builder()
                                .addStroke(new android.accessibilityservice.GestureDescription
                                        .StrokeDescription(path, 0, 60))
                                .build();
                dispatched[0] = service.dispatchGesture(gesture,
                        new android.accessibilityservice.AccessibilityService
                                .GestureResultCallback() {
                            @Override
                            public void onCompleted(android.accessibilityservice
                                    .GestureDescription gestureDescription) {
                                android.util.Log.i("AgentInput", "click " + px + "," + py
                                        + " completed");
                            }

                            @Override
                            public void onCancelled(android.accessibilityservice
                                    .GestureDescription gestureDescription) {
                                android.util.Log.i("AgentInput", "click " + px + "," + py
                                        + " cancelled");
                            }
                        }, null);
                android.util.Log.i("AgentInput", "click " + px + "," + py
                        + " dispatched=" + dispatched[0]);
            }
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            job.run();
        } else {
            MAIN.post(job);
        }
        return true;
    }

    /**
     * WindowManager of the live accessibility service, needed for a trusted
     * TYPE_ACCESSIBILITY_OVERLAY window; null while the service is not connected.
     */
    static android.view.WindowManager overlayWindowManager() {
        TapListenerService service = instance;
        return service == null ? null
                : (android.view.WindowManager) service.getSystemService(WINDOW_SERVICE);
    }

    /**
     * Writes one line per event that carries a payload, so a test outside the
     * app can wait for the UI to change instead of polling the view tree:
     *
     *   AgentEvent: TYPE_VIEW_TEXT_CHANGED pkg=dev.agentphone cls=android.widget.EditText text=hello
     *
     * Events without text, content description or a window state change are
     * dropped: a reader looking for a specific string gains nothing from them.
     */
    private static void logEvent(AccessibilityEvent event, int type) {
        String text = eventText(event);
        if (text == null && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        StringBuilder line = new StringBuilder(AccessibilityEvent.eventTypeToString(type));
        line.append(" pkg=").append(event.getPackageName());
        CharSequence cls = event.getClassName();
        if (cls != null) {
            line.append(" cls=").append(cls);
        }
        if (text != null) {
            line.append(" text=").append(text);
        }
        android.util.Log.i("AgentEvent", line.toString());
    }

    /** Event text (or content description when it has none), one line, bounded. */
    private static String eventText(AccessibilityEvent event) {
        StringBuilder out = new StringBuilder();
        for (CharSequence piece : event.getText()) {
            if (piece == null || piece.length() == 0) {
                continue;
            }
            if (out.length() > 0) {
                out.append(" | ");
            }
            out.append(piece);
        }
        CharSequence description = event.getContentDescription();
        if (out.length() == 0 && description != null) {
            out.append(description);
        }
        if (out.length() == 0) {
            return null;
        }
        String clean = out.toString().replace('\n', ' ').replace('\r', ' ').trim();
        return clean.length() > 80 ? clean.substring(0, 80) : clean;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        int type = event.getEventType();
        logEvent(event, type);
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED
                && type != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
                && type != AccessibilityEvent.TYPE_VIEW_SELECTED) {
            return;
        }
        AccessibilityNodeInfo node = event.getSource();
        if (node == null) {
            return;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        node.recycle();
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            return;
        }
        x = bounds.centerX();
        y = bounds.centerY();
        seq++;
    }

    @Override
    public void onInterrupt() {
    }

    /** True when this service is listed in the enabled accessibility services. */
    static boolean isEnabled(Context context) {
        String enabled = Settings.Secure.getString(context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return enabled != null && enabled.contains(context.getPackageName()
                + "/" + TapListenerService.class.getName());
    }
}
