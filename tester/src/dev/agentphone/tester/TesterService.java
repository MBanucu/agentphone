package dev.agentphone.tester;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * What the tester observes with: the app under test's accessibility events, its
 * view tree, and the composited screen.
 *
 * The screen comes from AccessibilityService.takeScreenshot, which the platform
 * composites on the GPU, so a pixel check costs no adb call and no process on
 * the other side of a socket.
 */
public class TesterService extends AccessibilityService {
    private static final String TAG = "Tester";
    private static final int KEEP = 200;

    private static volatile TesterService instance;

    /** Event lines, oldest first; guarded by this. */
    private final List<String> events = new ArrayList<>();

    static TesterService current() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "accessibility service connected");
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        String line = line(event);
        synchronized (this) {
            events.add(line);
            if (events.size() > KEEP) {
                events.remove(0);
            }
            notifyAll();
        }
    }

    /** "TYPE_VIEW_CLICKED pkg=… text=…", one line, so a wait can match it. */
    private static String line(AccessibilityEvent event) {
        StringBuilder out = new StringBuilder(
                AccessibilityEvent.eventTypeToString(event.getEventType()));
        out.append(" pkg=").append(event.getPackageName());
        int count = event.getText().size();
        for (int i = 0; i < count; i++) {
            CharSequence piece = event.getText().get(i);
            if (piece == null || piece.length() == 0) {
                continue;
            }
            out.append(i == 0 ? " text=" : " | ").append(piece);
        }
        CharSequence description = event.getContentDescription();
        if (count == 0 && description != null && description.length() > 0) {
            out.append(" text=").append(description);
        }
        CharSequence cls = event.getClassName();
        if (cls != null) {
            out.append(" cls=").append(cls);
        }
        return out.toString().replace('\n', ' ').replace('\r', ' ');
    }

    /** Index just past the newest event, to wait for events that follow it. */
    synchronized int mark() {
        return events.size();
    }

    /** The first event at or after `since` matching `pattern`, or null on timeout. */
    String expect(Pattern pattern, int since, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int index = since;
        synchronized (this) {
            while (true) {
                while (index < events.size()) {
                    String line = events.get(index++);
                    if (pattern.matcher(line).find()) {
                        return line;
                    }
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                try {
                    wait(Math.min(left, 100));
                } catch (InterruptedException e) {
                    return null;
                }
            }
        }
    }

    /**
     * The screen as row-major ARGB pixels, with {width, height} written into
     * `size`; null when the platform refuses the screenshot.
     */
    int[] screenshot(int[] size) {
        // The platform rate-limits screenshots (error 3, interval too short), so
        // a refused request is retried after the minimum spacing rather than
        // failing the check that asked for it.
        for (int attempt = 1; ; attempt++) {
            int[] pixels = attemptScreenshot(size);
            if (pixels != null || attempt >= 4) {
                return pixels;
            }
            try {
                Thread.sleep(350);
            } catch (InterruptedException e) {
                return null;
            }
        }
    }

    /** One screenshot attempt; null when the platform refuses it. */
    private int[] attemptScreenshot(final int[] size) {
        final CountDownLatch done = new CountDownLatch(1);
        final int[][] pixels = new int[1][];
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(),
                new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult result) {
                        android.hardware.HardwareBuffer buffer = result.getHardwareBuffer();
                        try {
                            Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer,
                                    result.getColorSpace());
                            if (hardware != null) {
                                // getPixels() is refused on Config#HARDWARE, so copy
                                // to a software bitmap the checker can read.
                                Bitmap readable = hardware.copy(Bitmap.Config.ARGB_8888, false);
                                if (readable != null) {
                                    size[0] = readable.getWidth();
                                    size[1] = readable.getHeight();
                                    int[] out = new int[size[0] * size[1]];
                                    readable.getPixels(out, 0, size[0], 0, 0, size[0], size[1]);
                                    readable.recycle();
                                    pixels[0] = out;
                                }
                            }
                        } catch (Throwable error) {
                            Log.w(TAG, "screenshot read failed: " + error);
                        } finally {
                            buffer.close();
                            done.countDown();
                        }
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        // Mostly error 3, "interval time short": retried above.
                        done.countDown();
                    }
                });
        try {
            if (!done.await(4, TimeUnit.SECONDS)) {
                return null;
            }
        } catch (InterruptedException e) {
            return null;
        }
        return pixels[0];
    }

    @Override
    public void onInterrupt() {
    }
}
