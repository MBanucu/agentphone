package dev.agentphone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

/**
 * Remote control surface, so adb can drive the app:
 *
 * adb shell am broadcast -a dev.agentphone.OPACITY --ei opacity 30
 * adb shell am broadcast -a dev.agentphone.MOVE --ei x 300 --ei y 900
 * adb shell am broadcast -a dev.agentphone.TRAIL --es points "300,900;420,980;540,1060"
 * adb shell am broadcast -a dev.agentphone.TRAIL --es points ""      (clears the trail)
 * adb shell am broadcast -a dev.agentphone.CLICK --ei x 300 --ei y 900
 * adb shell am broadcast -a dev.agentphone.TEXT --es text "hello"
 * adb shell am broadcast -a dev.agentphone.SWIPE --ei x 1200 --ei y 1900 \
 *     --ei x2 200 --ei y2 1900 --ei duration 250
 * adb shell am broadcast -a dev.agentphone.KEY --es key BACK
 *
 * MOVE and TRAIL only drive the cursor. CLICK, SWIPE, TEXT and KEY also act on the app
 * underneath, through accessibility.
 */
public class ControlReceiver extends BroadcastReceiver {
    static final String ACTION_OPACITY = "dev.agentphone.OPACITY";
    static final String ACTION_MOVE = "dev.agentphone.MOVE";
    static final String ACTION_TRAIL = "dev.agentphone.TRAIL";
    static final String ACTION_CLICK = "dev.agentphone.CLICK";
    static final String ACTION_TEXT = "dev.agentphone.TEXT";
    static final String ACTION_SWIPE = "dev.agentphone.SWIPE";
    static final String ACTION_KEY = "dev.agentphone.KEY";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (ACTION_OPACITY.equals(action)) {
            applyOpacity(context, intent);
        } else if (ACTION_MOVE.equals(action)) {
            applyMove(context, intent);
        } else if (ACTION_TRAIL.equals(action)) {
            CursorService.setRemoteTrail(parsePoints(intent.getStringExtra("points")));
        } else if (ACTION_CLICK.equals(action)) {
            applyClick(context, intent);
        } else if (ACTION_TEXT.equals(action)) {
            String text = intent.getStringExtra("text");
            if (text != null) {
                TapListenerService.typeText(text);
            }
        } else if (ACTION_SWIPE.equals(action)) {
            applySwipe(context, intent);
        } else if (ACTION_KEY.equals(action)) {
            String key = intent.getStringExtra("key");
            if (key != null) {
                TapListenerService.pressKey(key);
            }
        }
    }

    private void applyOpacity(Context context, Intent intent) {
        if (!intent.hasExtra("opacity")) {
            return;
        }
        int percent = Math.max(0, Math.min(100, intent.getIntExtra("opacity", 100)));
        SharedPreferences prefs = context.getSharedPreferences(MainActivity.PREFS,
                Context.MODE_PRIVATE);
        prefs.edit().putInt("opacity", percent).apply();
        startService(context, new Intent(context, CursorService.class)
                .putExtra("opacity", percent));
    }

    private void applyMove(Context context, Intent intent) {
        int x = intent.getIntExtra("x", -1);
        int y = intent.getIntExtra("y", -1);
        if (x < 0 || y < 0) {
            return;
        }
        if (CursorService.moveRemote(x, y)) {
            return;
        }
        // Not running yet: start it with the requested position.
        startService(context, new Intent(context, CursorService.class)
                .putExtra("x", x)
                .putExtra("y", y));
    }

    private void applyClick(Context context, Intent intent) {
        int x = intent.getIntExtra("x", -1);
        int y = intent.getIntExtra("y", -1);
        if (x < 0 || y < 0) {
            return;
        }
        if (!CursorService.moveRemote(x, y)) {
            startService(context, new Intent(context, CursorService.class)
                    .putExtra("x", x)
                    .putExtra("y", y));
        }
        TapListenerService.clickAt(x, y);
    }

    private void applySwipe(Context context, Intent intent) {
        int x1 = intent.getIntExtra("x", -1);
        int y1 = intent.getIntExtra("y", -1);
        int x2 = intent.getIntExtra("x2", -1);
        int y2 = intent.getIntExtra("y2", -1);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            return;
        }
        int duration = Math.max(50, Math.min(2000, intent.getIntExtra("duration", 300)));
        if (!CursorService.moveRemote(x1, y1)) {
            startService(context, new Intent(context, CursorService.class)
                    .putExtra("x", x1)
                    .putExtra("y", y1));
        }
        CursorService.followRemoteSwipe(x1, y1, x2, y2, duration);
        TapListenerService.swipeAt(x1, y1, x2, y2, duration);
    }

    private static void startService(Context context, Intent service) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(service);
            } else {
                context.startService(service);
            }
        } catch (Exception e) {
            // Background start limits; the cursor simply stays where it is.
            android.util.Log.w("AgentInput", "cursor service not started: " + e);
        }
    }

    /** Parses "x,y;x,y;..." into points; an empty spec means "clear the trail". */
    static List<float[]> parsePoints(String spec) {
        List<float[]> points = new ArrayList<>();
        if (spec == null || spec.trim().isEmpty()) {
            return points;
        }
        for (String pair : spec.split("[;|]")) {
            String[] xy = pair.trim().split(",");
            if (xy.length < 2) {
                continue;
            }
            try {
                points.add(new float[]{Float.parseFloat(xy[0].trim()),
                        Float.parseFloat(xy[1].trim())});
            } catch (NumberFormatException ignored) {
            }
        }
        return points;
    }
}
