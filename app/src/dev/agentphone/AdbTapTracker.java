package dev.agentphone;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads raw touch events from the digitizer using an in-app adb client.
 */
class AdbTapTracker {
    private static final String HOST = "127.0.0.1";
    private static final String TOUCH_DEVICE = "/dev/input/event4";
    /** Port range Android hands out to adbd's wireless debugging listener. */
    private static final int SCAN_FIRST = 32768;
    private static final int SCAN_LAST = 60999;
    /** Native panel range of this digitizer. */
    private static final int ABS_MAX_X = 1439;
    private static final int ABS_MAX_Y = 3199;

    private static final Pattern ABS_X = Pattern.compile("ABS_MT_POSITION_X\\s+([0-9a-fA-F]+)");
    private static final Pattern ABS_Y = Pattern.compile("ABS_MT_POSITION_Y\\s+([0-9a-fA-F]+)");
    private static final Pattern SYN = Pattern.compile("SYN_REPORT");
    private static final Pattern UP = Pattern.compile("ABS_MT_TRACKING_ID\\s+[0-9a-fA-F]{8}");
    private static final Pattern BTN_UP = Pattern.compile("BTN_TOUCH\\s+00000000");

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private volatile int tapX = -1;
    private volatile int tapY = -1;
    private volatile int tapSeq = 0;
    private volatile boolean down = false;
    private volatile List<float[]> trail = new ArrayList<>();

    private volatile boolean connected = false;
    private volatile String lastError = "";
    private volatile int portInUse;
    private volatile boolean running = true;
    private AdbClient client;
    private AdbClient.ShellStream stream;

    AdbTapTracker(Context context) {
        this.context = context.getApplicationContext();
    }

    boolean isConnected() {
        return connected;
    }

    String lastError() {
        return lastError;
    }

    int tapX() {
        return tapX;
    }

    int tapY() {
        return tapY;
    }

    int tapSeq() {
        return tapSeq;
    }

    boolean isDown() {
        return down;
    }

    List<float[]> snapshotTrail() {
        return trail;
    }

    void stop() {
        running = false;
        connected = false;
        if (stream != null) {
            try {
                stream.close();
            } catch (Exception ignored) {
            }
        }
        if (client != null) {
            client.close();
        }
    }

    void start() {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        connectAndRead();
                    } catch (Exception e) {
                        connected = false;
                        lastError = e.getClass().getSimpleName() + ": " + e.getMessage();

                        Log.w("AgentAdb", "connect failed: " + lastError);
                    }
                    if (!running) {
                        return;
                    }
                    try {
                        Thread.sleep(lastError.contains("no adb port") ? 60000 : 3000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "adb-tap-tracker");
        thread.setDaemon(true);
        thread.start();
    }

    private void connectAndRead() throws Exception {
        String[] key = loadOrCreateKey(context);
        int port = resolvePort(context);
        if (port <= 0) {
            throw new java.io.IOException("no adb port (wireless debugging off, adbd 5555 unreachable?)");
        }
        portInUse = port;
        client = new AdbClient(HOST, port, key[0], key[1]);
        stream = client.shell("getevent -lt " + TOUCH_DEVICE);
        connected = true;
        portInUse = 0;
        lastError = "";
        Log.i("AgentAdb", "connected, reading " + TOUCH_DEVICE);

        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, "UTF-8"));
        boolean gotX = false;
        boolean gotY = false;
        int rawX = 0;
        int rawY = 0;
        List<float[]> points = new ArrayList<>();

        String line;
        while (running && !stream.isClosed() && (line = reader.readLine()) != null) {
            if (ABS_X.matcher(line).find()) {
                Matcher m = ABS_X.matcher(line);
                if (m.find()) {
                    rawX = Integer.parseInt(m.group(1), 16);
                    if (!down) {
                        beginStroke(points);
                        gotX = false;
                        gotY = false;
                    }
                    gotX = true;
                }
            } else if (ABS_Y.matcher(line).find()) {
                Matcher m = ABS_Y.matcher(line);
                if (m.find()) {
                    rawY = Integer.parseInt(m.group(1), 16);
                    if (!down) {
                        beginStroke(points);
                        gotX = false;
                        gotY = false;
                    }
                    gotY = true;
                }
            } else if (SYN.matcher(line).find()) {
                if (down && gotX && gotY) {
                    addPoint(points, rawX, rawY);
                }
            } else if (UP.matcher(line).find() || BTN_UP.matcher(line).find()) {
                if (down) {
                    down = false;
                    tapSeq++;
                    Log.i("AgentAdb", "stroke end at " + tapX + "," + tapY
                            + " points=" + points.size());
                    trail = new ArrayList<>(points);
                }
            }
        }
        connected = false;
        stream.close();
        client.close();
    }

    private int screenW = 1440;
    private int screenH = 3200;
    private int screenRot = 0;

    private void beginStroke(List<float[]> points) {
        down = true;
        points.clear();
        trail = new ArrayList<>();
        Point size = screenSize();
        screenW = size.x;
        screenH = size.y;
        screenRot = rotation();
    }

    private void addPoint(List<float[]> points, int rawX, int rawY) {
        int x;
        int y;
        float nx = Math.min(1f, Math.max(0f, rawX / (float) ABS_MAX_X));
        float ny = Math.min(1f, Math.max(0f, rawY / (float) ABS_MAX_Y));
        switch (screenRot) {
            case 1:
                x = Math.round(ny * screenW);
                y = Math.round((1 - nx) * screenH);
                break;
            case 2:
                x = Math.round((1 - nx) * screenW);
                y = Math.round((1 - ny) * screenH);
                break;
            case 3:
                x = Math.round((1 - ny) * screenW);
                y = Math.round(nx * screenH);
                break;
            default:
                x = Math.round(nx * screenW);
                y = Math.round(ny * screenH);
                break;
        }
        tapX = x;
        tapY = y;
        float[] last = points.isEmpty() ? null : points.get(points.size() - 1);
        if (last == null || Math.abs(last[0] - x) + Math.abs(last[1] - y) > 2) {
            points.add(new float[]{x, y});
            if (points.size() > 400) {
                points.remove(0);
            }
        }
        trail = new ArrayList<>(points);
    }

    private Point screenSize() {
        WindowManager wm = (WindowManager) context.getSystemService(Activity.WINDOW_SERVICE);
        Point size = new Point();
        wm.getDefaultDisplay().getRealSize(size);
        return size;
    }

    private int rotation() {
        WindowManager wm = (WindowManager) context.getSystemService(Activity.WINDOW_SERVICE);
        Display display = wm.getDefaultDisplay();
        return display.getRotation() == android.view.Surface.ROTATION_90 ? 1
                : display.getRotation() == android.view.Surface.ROTATION_180 ? 2
                : display.getRotation() == android.view.Surface.ROTATION_270 ? 3 : 0;
    }

    /** Cached wireless debugging port, re-discovered by probing when stale. */
    /**
     * Port adbd falls back to when the device has no USB endpoint, as on an
     * emulator. It is plaintext and, on images without adb key checks, free to use.
     */
    private static final int LEGACY_PORT = 5555;

    static int resolvePort(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(MainActivity.PREFS,
                Context.MODE_PRIVATE);
        int cached = prefs.getInt("adb_wifi_port", 0);
        if (cached > 0) {
            if (AdbClient.isTlsPort(HOST, cached, 1500)) {
                return cached;
            }
            prefs.edit().remove("adb_wifi_port").apply();
        }
        // The plaintext port needs the phone to authorise our key, which means one
        // dialog. Ask at most once per process so a refused prompt cannot turn into
        // a dialog loop, and remember it once the phone has accepted the key.
        boolean allowed = prefs.getBoolean("adb_5555_ok", false);
        if ((allowed || !triedPlaintext) && AdbClient.isAdbPort(HOST, LEGACY_PORT, 700)) {
            triedPlaintext = true;
            Log.i("AgentAdb", "using plaintext adbd on " + LEGACY_PORT);
            return LEGACY_PORT;
        }
        int found = scanForTlsPort();
        if (found > 0) {
            prefs.edit().putInt("adb_wifi_port", found).apply();
            Log.i("AgentAdb", "discovered adb tls port " + found);
        }
        return found;
    }

    /**
     * Tries the plaintext port once, letting the phone ask the user to authorise
     * this app's key. Called when a page needs the shell, not by the tap reader,
     * so a refused prompt cannot turn into a dialog loop.
     */
    static boolean authorizePlaintextPort(Context context) {
        try {
            String[] key = loadOrCreateKey(context);
            AdbClient client = new AdbClient(HOST, LEGACY_PORT, key[0], key[1], 60000);
            client.close();
            context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("adb_5555_ok", true).apply();
            triedPlaintext = true;
            Log.i("AgentAdb", "plaintext port " + LEGACY_PORT + " authorised");
            return true;
        } catch (Exception e) {
            Log.w("AgentAdb", "plaintext port " + LEGACY_PORT + " not authorised: " + e);
            return false;
        }
    }

    /** Probes the ephemeral port range in parallel for the port that offers STLS. */
    private static int scanForTlsPort() {
        final java.util.concurrent.atomic.AtomicInteger found =
                new java.util.concurrent.atomic.AtomicInteger(0);
        int workers = 32;
        int step = (SCAN_LAST - SCAN_FIRST) / workers;
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            final int from = SCAN_FIRST + w * step;
            final int to = (w == workers - 1) ? SCAN_LAST : from + step;
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    for (int port = from; port <= to && found.get() == 0; port++) {
                        if (AdbClient.isTlsPort(HOST, port, 120)) {
                            found.compareAndSet(0, port);
                            return;
                        }
                    }
                }
            }, "adb-port-scan");
            thread.setDaemon(true);
            thread.start();
            threads.add(thread);
        }
        long deadline = System.currentTimeMillis() + 20000;
        for (Thread thread : threads) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                break;
            }
            try {
                thread.join(left);
            } catch (InterruptedException e) {
                return found.get();
            }
        }
        return found.get();
    }

    private static final Object KEY_LOCK = new Object();
    private static boolean triedPlaintext;

    static String[] loadOrCreateKey(Context context) throws Exception {
        // Several threads ask for the key at once (tap reader and shell calls).
        // Generating one each time made every connection a new, unauthorised key,
        // which floods the phone with "Allow USB debugging?" dialogs.
        synchronized (KEY_LOCK) {
        SharedPreferences prefs = context.getSharedPreferences(MainActivity.PREFS,
                Context.MODE_PRIVATE);
        String priv = prefs.getString("adb_key_priv", null);
        String pub = prefs.getString("adb_key_pub", null);
            if (priv == null || pub == null) {
                String[] keys = AdbClient.generateKey();
                prefs.edit().putString("adb_key_priv", keys[0])
                        .putString("adb_key_pub", keys[1]).commit();
                Log.i("AgentAdb", "generated adb key " + AdbClient.fingerprint(keys[1]));
                return keys;
            }
            Log.i("AgentAdb", "stored adb key " + AdbClient.fingerprint(pub) + " blob " + pub.substring(0, 8) + "… len " + pub.length());
            return new String[]{priv, pub};
        }
    }
}
