package dev.agentphone;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.TextView;

/** Hosts the three pages and the drawer that switches between them. */
public class MainActivity extends Activity implements DebugPage.Host {
    static final String PREFS = "cursor";
    private static final String[] PAGE_NAMES = {"Cursor", "Keyboard", "Display", "Debug"};

    private final View[] pages = new View[4];
    private TextView pageName;
    private View drawer;
    private View scrim;
    private GestureDetector gestures;

    private CursorPage cursorPage;
    private KeyboardPage keyboardPage;
    private DisplayPage displayPage;
    private DebugPage debugPage;

    private boolean animating;
    private boolean drawerOpen;
    private boolean onSlider;
    private android.content.BroadcastReceiver opacityReceiver;
    private int tab = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);

        pages[0] = findViewById(R.id.page_cursor);
        pages[1] = findViewById(R.id.page_keyboard);
        pages[2] = findViewById(R.id.page_display);
        pages[3] = findViewById(R.id.page_debug);
        for (View page : pages) {
            page.setVisibility(View.GONE);
        }

        cursorPage = new CursorPage(this, pages[0], dm.widthPixels, dm.heightPixels);
        keyboardPage = new KeyboardPage(this, pages[1]);
        displayPage = new DisplayPage(this, pages[2]);
        debugPage = new DebugPage(this, pages[3], this);

        setupNavigation();
        setImmersive(getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("hide_statusbar", false));
        setPage(getSharedPreferences(PREFS, MODE_PRIVATE).getInt("tab", 0), false);
        startCursorIfEnabled();
    }

    /**
     * Brings the cursor up on launch so an agent that starts the app can control the
     * phone straight away, instead of having to open the Cursor page first. Stays off
     * after HIDE on the Cursor page until SHOW CURSOR is pressed again.
     */
    private void startCursorIfEnabled() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean("cursor_on", true) || !Settings.canDrawOverlays(this)) {
            return;
        }
        Intent service = new Intent(this, CursorService.class)
                .putExtra("x", prefs.getInt("x", 0))
                .putExtra("y", prefs.getInt("y", 0))
                .putExtra("opacity", prefs.getInt("opacity", 100));
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(service);
        } else {
            startService(service);
        }
    }

    @Override
    public void setImmersive(boolean hide) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean("hide_statusbar", hide).apply();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                if (hide) {
                    c.hide(WindowInsets.Type.statusBars());
                    c.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(WindowInsets.Type.statusBars());
                }
            }
        } else {
            View decor = getWindow().getDecorView();
            if (hide) {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            } else {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
        }
    }

    private void setupNavigation() {
        pageName = (TextView) findViewById(R.id.page_name);
        drawer = findViewById(R.id.drawer);
        scrim = findViewById(R.id.scrim);

        findViewById(R.id.btn_menu).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (drawerOpen) {
                    closeDrawer();
                } else {
                    openDrawer();
                }
            }
        });
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeDrawer();
            }
        });

        int[] navIds = {R.id.nav_cursor, R.id.nav_keyboard, R.id.nav_display, R.id.nav_debug};
        for (int i = 0; i < navIds.length; i++) {
            final int index = i;
            findViewById(navIds[i]).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setPage(index, true);
                    closeDrawer();
                }
            });
        }

        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) {
                    return false;
                }
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) > 130 && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    if (dx < 0) {
                        setPage(Math.min(PAGE_NAMES.length - 1, tab + 1), true);
                    } else {
                        setPage(Math.max(0, tab - 1), true);
                    }
                    return true;
                }
                return false;
            }
        });
    }

    private View pageAt(int index) {
        return pages[index];
    }

    private void setPage(int index, boolean animate) {
        index = Math.max(0, Math.min(PAGE_NAMES.length - 1, index));
        if (index == tab) {
            for (int i = 0; i < pages.length; i++) {
                pages[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
                pages[i].setTranslationX(0f);
            }
            updateNav();
            onPageShown(index);
            return;
        }
        if (animating) {
            return;
        }
        View in = pageAt(index);
        View out = pageAt(tab);
        final int direction = index > tab ? 1 : -1;

        if (animate) {
            animating = true;
            int width = getWindow().getDecorView().getWidth();
            if (width <= 0) {
                width = 1080;
            }
            in.setVisibility(View.VISIBLE);
            in.setTranslationX(direction * width);
            in.animate().translationX(0f).setDuration(220).start();
            final View leaving = out;
            out.animate().translationX(-direction * width).setDuration(220)
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            leaving.setVisibility(View.GONE);
                            leaving.setTranslationX(0f);
                            animating = false;
                        }
                    }).start();
        } else {
            for (int i = 0; i < pages.length; i++) {
                pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
                pages[i].setTranslationX(0f);
            }
        }

        if (tab == 2) {
            displayPage.onHidden();
        }
        if (tab == 3) {
            debugPage.onHidden();
        }
        tab = index;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("tab", index).apply();
        updateNav();
        onPageShown(index);
    }

    private void onPageShown(int index) {
        if (index == 0) {
            cursorPage.onShown();
        } else if (index == 1) {
            keyboardPage.onShown();
        } else if (index == 2) {
            displayPage.onShown();
        } else {
            debugPage.onShown();
        }
    }

    private void updateNav() {
        pageName.setText(PAGE_NAMES[tab]);
    }

    private void openDrawer() {
        if (drawerOpen) {
            return;
        }
        drawerOpen = true;
        scrim.setVisibility(View.VISIBLE);
        scrim.setAlpha(1f);
        scrim.bringToFront();
        drawer.bringToFront();
        drawer.animate().translationX(0f).setDuration(220).start();
    }

    private void closeDrawer() {
        if (!drawerOpen) {
            return;
        }
        drawerOpen = false;
        drawer.animate().translationX(-drawer.getWidth() - 40).setDuration(200).start();
        scrim.setVisibility(View.GONE);
    }

    @Override
    public void onBackPressed() {
        if (drawerOpen) {
            closeDrawer();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            onSlider = touchesSlider(ev.getRawX(), ev.getRawY());
        }
        // A drag that starts on a slider is a drag, not a page fling.
        if (gestures != null && !onSlider) {
            gestures.onTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    private boolean touchesSlider(float screenX, float screenY) {
        View page = pages[tab];
        if (page == null) {
            return false;
        }
        int[] location = new int[2];
        java.util.ArrayList<View> pending = new java.util.ArrayList<>();
        pending.add(page);
        while (!pending.isEmpty()) {
            View view = pending.remove(pending.size() - 1);
            if (view instanceof android.widget.SeekBar && view.isShown()) {
                view.getLocationOnScreen(location);
                if (screenX >= location[0] && screenX <= location[0] + view.getWidth()
                        && screenY >= location[1] && screenY <= location[1] + view.getHeight()) {
                    return true;
                }
            }
            if (view instanceof android.view.ViewGroup) {
                android.view.ViewGroup group = (android.view.ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    pending.add(group.getChildAt(i));
                }
            }
        }
        return false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (tab == 0) {
            cursorPage.onShown();
        }
        if (opacityReceiver == null) {
            opacityReceiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context context, android.content.Intent intent) {
                    if (intent != null && intent.hasExtra("opacity")) {
                        cursorPage.setOpacity(intent.getIntExtra("opacity", 100));
                    }
                }
            };
            registerReceiver(opacityReceiver,
                    new android.content.IntentFilter(ControlReceiver.ACTION_OPACITY));
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (opacityReceiver != null) {
            unregisterReceiver(opacityReceiver);
            opacityReceiver = null;
        }
    }
}
