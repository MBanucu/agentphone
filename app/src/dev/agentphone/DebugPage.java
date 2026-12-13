package dev.agentphone;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

/** Debug page: toggles Developer options touch overlays and the status bar. */
class DebugPage {
    /** Lets the page ask the activity to hide or show its own status bar. */
    interface Host {
        void setImmersive(boolean hide);
    }

    private static final String KEY_POINTER = "pointer_location";
    private static final String KEY_TAPS = "show_touches";

    private final Activity activity;
    private final View root;
    private final Host host;
    private final TextView status;
    private final Switch swPointer;
    private final Switch swTaps;
    private final Switch swStatusbar;
    private final Switch swTrail;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean visible;
    private boolean suppressListener;

    DebugPage(Activity activity, View root, Host host) {
        this.activity = activity;
        this.root = root;
        this.host = host;
        status = (TextView) root.findViewById(R.id.dbg_status);
        swPointer = (Switch) root.findViewById(R.id.sw_pointer);
        swTaps = (Switch) root.findViewById(R.id.sw_taps);
        swStatusbar = (Switch) root.findViewById(R.id.sw_statusbar);
        swTrail = (Switch) root.findViewById(R.id.sw_trail);
        swTrail.setChecked(activity.getSharedPreferences(MainActivity.PREFS, Activity.MODE_PRIVATE)
                .getBoolean("trail", true));
        swTrail.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activity.getSharedPreferences(MainActivity.PREFS, Activity.MODE_PRIVATE)
                        .edit().putBoolean("trail", swTrail.isChecked()).apply();
            }
        });

        swPointer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!suppressListener) {
                    setting(KEY_POINTER, swPointer.isChecked(), "Pointer location");
                }
            }
        });
        swTaps.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!suppressListener) {
                    setting(KEY_TAPS, swTaps.isChecked(), "Show taps");
                }
            }
        });
        swStatusbar.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!suppressListener) {
                    statusbar(swStatusbar.isChecked());
                }
            }
        });
        root.findViewById(R.id.btn_debug_refresh).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
            }
        });
        root.findViewById(R.id.btn_access_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });
    }

    /** Called when the page becomes visible. */
    void onShown() {
        visible = true;
        updateAccessStatus();
        refresh();
    }

    private void updateAccessStatus() {
        TextView access = (TextView) root.findViewById(R.id.dbg_access_status);
        boolean enabled = TapListenerService.isEnabled(activity);
        access.setTextColor(enabled ? 0xFF4CAF50 : 0xFFFFB300);
        access.setText(enabled
                ? "Accessibility service: on — cursor follows your taps"
                : "Accessibility service: off (enable it to follow taps)");
    }

    /** Called when the page is no longer visible. */
    void onHidden() {
        visible = false;
    }

    private void refresh() {
        updateAccessStatus();
        status.setTextColor(0xFF9E9E9E);
        status.setText("Reading settings…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String raw = DeviceCommands.call(activity, "/debug");
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (visible) {
                            applyState(raw);
                        }
                    }
                });
            }
        }).start();
    }

    private void setting(final String key, final boolean value, final String label) {
        status.setTextColor(0xFFFFB300);
        status.setText(label + (value ? " on…" : " off…"));
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String raw = DeviceCommands.call(activity,
                        "/debug-setting?key=" + key + "&value=" + (value ? "1" : "0"));
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!visible) {
                            return;
                        }
                        boolean ok = false;
                        try {
                            ok = new JSONObject(raw).optBoolean("ok", false);
                        } catch (Exception ignored) {
                        }
                        if (ok) {
                            status.setTextColor(0xFF4CAF50);
                            status.setText(label + " " + (value ? "on" : "off"));
                        } else {
                            status.setTextColor(0xFFF44336);
                            status.setText(raw);
                        }
                        refresh();
                    }
                });
            }
        }).start();
    }

    private void statusbar(final boolean hide) {
        host.setImmersive(hide);
        status.setTextColor(0xFFFFB300);
        status.setText(hide ? "Hiding status bar…" : "Showing status bar…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String raw = DeviceCommands.call(activity,
                        "/statusbar?value=" + (hide ? "1" : "0"));
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!visible) {
                            return;
                        }
                        boolean ok = false;
                        try {
                            ok = new JSONObject(raw).optBoolean("ok", false);
                        } catch (Exception ignored) {
                        }
                        if (ok) {
                            status.setTextColor(0xFF4CAF50);
                            status.setText(hide ? "Status bar hidden" : "Status bar shown");
                        } else {
                            status.setTextColor(0xFFF44336);
                            status.setText(raw);
                        }
                        refresh();
                    }
                });
            }
        }).start();
    }

    private void applyState(String raw) {
        try {
            JSONObject o = new JSONObject(raw);
            boolean pointer = o.optInt("pointer", 0) != 0;
            boolean taps = o.optInt("taps", 0) != 0;
            boolean statusbar = o.optInt("statusbar", 0) != 0;
            suppressListener = true;
            swPointer.setChecked(pointer);
            swTaps.setChecked(taps);
            swStatusbar.setChecked(statusbar);
            suppressListener = false;
            status.setTextColor(0xFF4CAF50);
            status.setText("Pointer location: " + onOff(pointer)
                    + "  ·  Show taps: " + onOff(taps)
                    + "  ·  Status bar: " + (statusbar ? "hidden" : "shown"));
        } catch (Exception ignored) {
            status.setTextColor(0xFFF44336);
            status.setText(raw);
        }
    }

    private String onOff(boolean on) {
        return on ? "on" : "off";
    }
}
