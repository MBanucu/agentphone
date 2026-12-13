package dev.agentphone;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import org.json.JSONObject;

/** Display page: applies size/density over the app's own adb connection. */
class DisplayPage {
    private final Activity activity;
    private final View root;
    private final TextView displayStatus;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean visible;

    DisplayPage(Activity activity, View root) {
        this.activity = activity;
        this.root = root;
        displayStatus = (TextView) root.findViewById(R.id.display_status);

        root.findViewById(R.id.btn_display_refresh).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
            }
        });
        displaySize(R.id.btn_size_native, 0, 0);
        displaySize(R.id.btn_size_compact, 1280, 2844);
        displaySize(R.id.btn_size_small, 1080, 2400);
        displaySize(R.id.btn_size_wide, 1600, 720);
        displayDensity(R.id.btn_d_640, 640);
        displayDensity(R.id.btn_d_520, 520);
        displayDensity(R.id.btn_d_440, 440);
        displayDensity(R.id.btn_d_360, 360);
        displayDensity(R.id.btn_d_320, 320);
        root.findViewById(R.id.btn_display_reset).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                displayCall("/reset", "Reset to physical size and density");
            }
        });
    }

    /** Called when the page becomes visible. */
    void onShown() {
        visible = true;
        refresh();
    }

    /** Called when the page is no longer visible. */
    void onHidden() {
        visible = false;
    }

    void refresh() {
        displayCall("/state", null);
    }

    private void displaySize(int id, final int w, final int h) {
        root.findViewById(id).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (w == 0) {
                    displayCall("/reset", "Resetting to native resolution");
                } else {
                    displayCall("/apply?w=" + w + "&h=" + h, "Applying " + w + "x" + h);
                }
            }
        });
    }

    private void displayDensity(int id, final int d) {
        root.findViewById(id).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                displayCall("/apply?d=" + d, "Applying density " + d);
            }
        });
    }

    private void displayCall(final String path, final String note) {
        if (note != null) {
            displayStatus.setTextColor(0xFFFFB300);
            displayStatus.setText(note + "…");
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String result = formatDisplay(path, DeviceCommands.call(activity, path));
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        displayStatus.setText(result);
                        displayStatus.setTextColor(0xFF4CAF50);
                        if (!path.equals("/state")) {
                            handler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    if (visible) {
                                        displayCall("/state", null);
                                    }
                                }
                            }, 900);
                        }
                    }
                });
            }
        }).start();
    }

    private String formatDisplay(String path, String raw) {
        try {
            JSONObject o = new JSONObject(raw);
            if (path.equals("/state")) {
                return "Resolution: " + o.optString("size", "?").replace("Physical size: ", "")
                        + "\nDensity: " + o.optString("density", "?")
                        .replace("Physical density: ", "")
                        .replace("Override density: ", "override ");
            }
            String detail = o.optString("detail", "");
            String shown = detail.equals("nothing to apply") ? "applied" : detail;
            return (o.optBoolean("ok", true) ? "Done" : "Failed")
                    + (shown.isEmpty() ? "" : "  ·  " + shown);
        } catch (Exception ignored) {
            return raw;
        }
    }
}
