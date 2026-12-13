package dev.agentphone;

import android.content.Context;

import org.json.JSONObject;

/**
 * Device control over the app's own adb connection: display size/density and the
 * developer-option toggles shown on the Display and Debug pages.
 */
class DeviceCommands {
    static final String UNAVAILABLE = "adb not reachable - is wireless debugging on?";

    /** Runs the command for a display/debug path and returns a JSON reply (or an error). */
    static String call(Context context, String path) {
        try {
            if (path.equals("/state")) {
                String size = AdbShell.run(context, "wm size");
                String density = AdbShell.run(context, "wm density");
                if (size == null || density == null) {
                    return UNAVAILABLE;
                }
                return new JSONObject().put("size", size).put("density", density).toString();
            }
            if (path.startsWith("/apply?")) {
                return apply(context, path);
            }
            if (path.equals("/reset")) {
                String size = AdbShell.run(context, "wm size reset");
                String density = AdbShell.run(context, "wm density reset");
                boolean ok = size != null && density != null;
                return new JSONObject().put("ok", ok)
                        .put("detail", ok ? "reset to native size and density" : UNAVAILABLE)
                        .toString();
            }
            if (path.equals("/debug")) {
                String pointer = AdbShell.run(context, "settings get system pointer_location");
                String taps = AdbShell.run(context, "settings get system show_touches");
                String policy = AdbShell.run(context, "settings get global policy_control");
                if (pointer == null || taps == null || policy == null) {
                    return UNAVAILABLE;
                }
                return new JSONObject()
                        .put("pointer", numberOrZero(pointer))
                        .put("taps", numberOrZero(taps))
                        .put("statusbar", policy.contains("immersive") ? 1 : 0)
                        .toString();
            }
            if (path.startsWith("/debug-setting?")) {
                String key = param(path, "key");
                boolean value = "1".equals(param(path, "value"));
                if (!key.equals("pointer_location") && !key.equals("show_touches")) {
                    return new JSONObject().put("ok", false)
                            .put("detail", "key not allowed").toString();
                }
                String out = AdbShell.run(context,
                        "settings put system " + key + " " + (value ? 1 : 0));
                boolean ok = out != null;
                return new JSONObject().put("ok", ok)
                        .put("detail", ok ? key + " = " + (value ? 1 : 0) : UNAVAILABLE)
                        .toString();
            }
            if (path.startsWith("/statusbar?")) {
                boolean hide = "1".equals(param(path, "value"));
                String out = hide
                        ? AdbShell.run(context,
                                "settings put global policy_control 'immersive.status=*'")
                        : AdbShell.run(context, "settings delete global policy_control");
                boolean ok = out != null;
                return new JSONObject().put("ok", ok)
                        .put("detail", ok ? (hide ? "status bar hidden" : "status bar shown")
                                : UNAVAILABLE)
                        .toString();
            }
        } catch (Exception e) {
            return "error: " + e;
        }
        return "unknown command: " + path;
    }

    private static String apply(Context context, String path) {
        int width = numberOrZero(param(path, "w"));
        int height = numberOrZero(param(path, "h"));
        int density = numberOrZero(param(path, "d"));
        StringBuilder detail = new StringBuilder();
        boolean ok = true;
        if (width > 0 && height > 0) {
            String out = AdbShell.run(context, "wm size " + width + "x" + height);
            ok &= out != null;
            detail.append(out == null ? UNAVAILABLE : out);
        }
        if (density > 0) {
            String out = AdbShell.run(context, "wm density " + density);
            ok &= out != null;
            if (detail.length() > 0) {
                detail.append(" | ");
            }
            detail.append(out == null ? UNAVAILABLE : out);
        }
        String text = detail.length() == 0 ? "nothing to apply" : detail.toString().trim();
        try {
            return new JSONObject().put("ok", ok).put("detail", text).toString();
        } catch (Exception e) {
            return "error: " + e;
        }
    }

    private static String param(String path, String name) {
        int at = path.indexOf('?');
        if (at < 0) {
            return "";
        }
        for (String pair : path.substring(at + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return "";
    }

    private static int numberOrZero(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
