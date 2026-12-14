package dev.agentphone;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;

/**
 * A plain, full-screen surface for pixel checks: one colour edge to edge, no
 * title, no status bar, no navigation bar. The cursor overlay draws on top of
 * it, so a screenshot has exactly one background colour and whatever the test
 * asked the cursor to draw.
 *
 *   adb shell am start -n dev.agentphone/.BlankActivity --es color "#ff101010"
 *
 * `color` takes "#rrggbb" or "#aarrggbb"; an unreadable value falls back to the
 * default. This activity exists for tests and does nothing else.
 */
public class BlankActivity extends Activity {
    static final int DEFAULT_COLOR = 0xff101010;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        View surface = new View(this);
        surface.setBackgroundColor(parseColor(getIntent().getStringExtra("color")));
        setContentView(surface);
    }

    /** "#rrggbb" or "#aarrggbb", or DEFAULT_COLOR when it does not parse. */
    static int parseColor(String value) {
        if (value == null) {
            return DEFAULT_COLOR;
        }
        try {
            return Color.parseColor(value.trim());
        } catch (IllegalArgumentException e) {
            return DEFAULT_COLOR;
        }
    }
}
