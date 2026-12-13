package dev.agentphone;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

/** Cursor page: sliders, D-pad, label and overlay control. */
class CursorPage {
    private static final int[] STEPS = {10, 40, 100, 250};
    private static final String[] LABELS = {
            "(no label)", "tap: Connect", "tap: Next", "tap: Send", "tap: Open", "note"
    };

    private final Activity activity;
    private final View root;
    private final int screenW;
    private final int screenH;

    private final SeekBar sx;
    private final SeekBar sy;
    private final SeekBar so;
    private final TextView tx;
    private final TextView ty;
    private final TextView to;
    private final TextView status;
    private final Spinner labelSpinner;
    private final Spinner stepSpinner;

    CursorPage(Activity activity, View root, int screenW, int screenH) {
        this.activity = activity;
        this.root = root;
        this.screenW = screenW;
        this.screenH = screenH;

        sx = (SeekBar) root.findViewById(R.id.sx);
        sy = (SeekBar) root.findViewById(R.id.sy);
        so = (SeekBar) root.findViewById(R.id.so);
        tx = (TextView) root.findViewById(R.id.tx);
        ty = (TextView) root.findViewById(R.id.ty);
        to = (TextView) root.findViewById(R.id.to);
        status = (TextView) root.findViewById(R.id.status);
        labelSpinner = (Spinner) root.findViewById(R.id.label_spinner);
        stepSpinner = (Spinner) root.findViewById(R.id.step_spinner);

        sx.setMax(Math.max(1, screenW - 1));
        sy.setMax(Math.max(1, screenH - 1));
        so.setMax(100);

        labelSpinner.setAdapter(new ArrayAdapter<>(
                activity, android.R.layout.simple_spinner_dropdown_item, LABELS));
        stepSpinner.setAdapter(new ArrayAdapter<>(
                activity, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"10 px", "40 px", "100 px", "250 px"}));

        SharedPreferences p = prefs();
        sx.setProgress(p.getInt("x", screenW / 2));
        sy.setProgress(p.getInt("y", screenH / 2));
        so.setProgress(p.getInt("opacity", 100));
        labelSpinner.setSelection(p.getInt("label", 0));
        stepSpinner.setSelection(p.getInt("step", 1));

        SeekBar.OnSeekBarChangeListener listener = new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int value, boolean fromUser) {
                updateReadout();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                apply();
            }
        };
        sx.setOnSeekBarChangeListener(listener);
        sy.setOnSeekBarChangeListener(listener);
        so.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int value, boolean fromUser) {
                updateOpacityReadout();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                apply();
            }
        });

        labelSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        root.findViewById(R.id.btn_apply).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                apply();
            }
        });
        root.findViewById(R.id.btn_center).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sx.setProgress(screenW / 2);
                sy.setProgress(screenH / 2);
                apply();
            }
        });
        root.findViewById(R.id.btn_hide).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs().edit().putBoolean("cursor_on", false).apply();
                activity.stopService(new Intent(activity, CursorService.class));
                status.setText("Cursor hidden");
            }
        });
        root.findViewById(R.id.btn_permission).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + activity.getPackageName())));
            }
        });

        repeat(R.id.btn_left, -1, 0);
        repeat(R.id.btn_right, 1, 0);
        repeat(R.id.btn_up, 0, -1);
        repeat(R.id.btn_down, 0, 1);

        updateReadout();
        updateOpacityReadout();
    }

    /** Mirrors an opacity set elsewhere (adb broadcast) into the slider. */
    void setOpacity(int percent) {
        int value = Math.max(0, Math.min(100, percent));
        if (so.getProgress() != value) {
            so.setProgress(value);
        }
        updateOpacityReadout();
    }

    /** Re-reads the stored opacity so the slider is never stale. */
    void refreshOpacity() {
        setOpacity(prefs().getInt("opacity", 100));
    }

    /** Called when the page becomes visible. */
    void onShown() {
        refreshOpacity();
        boolean allowed = Settings.canDrawOverlays(activity);
        root.findViewById(R.id.btn_permission).setVisibility(allowed ? View.GONE : View.VISIBLE);
        if (!allowed) {
            status.setText("Overlay permission required");
            status.setTextColor(Color.parseColor("#FFB300"));
        }
    }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(MainActivity.PREFS, Activity.MODE_PRIVATE);
    }

    private int step() {
        int pos = stepSpinner.getSelectedItemPosition();
        return STEPS[pos < 0 || pos >= STEPS.length ? 1 : pos];
    }

    private int clamp(int value, int max) {
        return Math.max(0, Math.min(max, value));
    }

    private void move(int dirX, int dirY) {
        int d = step();
        sx.setProgress(clamp(sx.getProgress() + dirX * d, screenW - 1));
        sy.setProgress(clamp(sy.getProgress() + dirY * d, screenH - 1));
        apply();
    }

    private void repeat(int id, final int dirX, final int dirY) {
        root.findViewById(id).setOnTouchListener(new View.OnTouchListener() {
            private final Handler repeatHandler = new Handler(Looper.getMainLooper());
            private final Runnable tick = new Runnable() {
                @Override
                public void run() {
                    move(dirX, dirY);
                    repeatHandler.postDelayed(this, 90);
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    v.setPressed(true);
                    move(dirX, dirY);
                    repeatHandler.postDelayed(tick, 400);
                    return true;
                }
                if (event.getAction() == MotionEvent.ACTION_UP
                        || event.getAction() == MotionEvent.ACTION_CANCEL) {
                    v.setPressed(false);
                    repeatHandler.removeCallbacks(tick);
                    return true;
                }
                return false;
            }
        });
    }

    private String currentLabel() {
        int pos = labelSpinner.getSelectedItemPosition();
        return pos <= 0 ? "" : LABELS[pos];
    }

    private void updateReadout() {
        tx.setText("X " + sx.getProgress() + " / " + (screenW - 1));
        ty.setText("Y " + sy.getProgress() + " / " + (screenH - 1));
    }

    private void updateOpacityReadout() {
        to.setText("Opacity " + so.getProgress() + "%");
    }

    private void apply() {
        SharedPreferences.Editor e = prefs().edit();
        e.putInt("x", sx.getProgress());
        e.putInt("y", sy.getProgress());
        e.putInt("label", labelSpinner.getSelectedItemPosition());
        e.putInt("step", stepSpinner.getSelectedItemPosition());
        e.putInt("opacity", so.getProgress());
        e.putBoolean("cursor_on", true);
        e.apply();

        boolean allowed = Settings.canDrawOverlays(activity);
        root.findViewById(R.id.btn_permission).setVisibility(allowed ? View.GONE : View.VISIBLE);
        if (!allowed) {
            status.setText("Overlay permission required");
            status.setTextColor(Color.parseColor("#FFB300"));
            return;
        }

        Intent i = new Intent(activity, CursorService.class);
        i.putExtra("x", sx.getProgress());
        i.putExtra("y", sy.getProgress());
        i.putExtra("label", currentLabel());
        i.putExtra("opacity", so.getProgress());
        if (Build.VERSION.SDK_INT >= 26) {
            activity.startForegroundService(i);
        } else {
            activity.startService(i);
        }
        status.setTextColor(Color.parseColor("#4CAF50"));
        status.setText("Cursor at " + sx.getProgress() + "," + sy.getProgress()
                + (currentLabel().isEmpty() ? "" : "  ·  " + currentLabel()));
    }
}
