package dev.agentphone.tester;

import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * The smoke test, running on the phone.
 *
 * Everything a host-side test does over adb it does in-process here: it observes
 * the app under test through accessibility events and the view tree, acts
 * through the app's broadcast API, and reads pixels from an accessibility
 * screenshot. A whole run therefore costs two adb calls, one broadcast to start
 * it and one logcat read for the verdict, instead of one per step.
 *
 * The checks mirror scripts/emulator_smoke.py: a blank surface behind the
 * cursor, MOVE, TRAIL, OPACITY, CLICK and BACK on the drawer, TEXT into the
 * keyboard page, and the Display page reading the device over the app's own adb.
 */
class Runner {
    private static final String TAG = "Tester";
    private static final String APP = "dev.agentphone";
    private static final String MESSAGE = "hello tester";

    private static final int TOLERANCE = 6;
    private static final String BLANK_COLOR = "#ff101010";
    private static final int BLANK = 0x101010;
    private static final int CURSOR = 0xFF2D55;

    private static final AtomicBoolean RUNNING = new AtomicBoolean();

    private final Context context;
    private int failures;

    private int width;
    private int height;
    private int[] screen;

    private Runner(Context context) {
        this.context = context;
    }

    /** Runs the checks on their own thread; a second request while one runs is dropped. */
    static void start(final Context context) {
        if (!RUNNING.compareAndSet(false, true)) {
            Log.i(TAG, "a run is already in progress");
            return;
        }
        final Context app = context.getApplicationContext();
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                int failed;
                try {
                    failed = new Runner(app).run();
                } catch (Throwable error) {
                    Log.e(TAG, "FAILED: the run did not finish: " + error, error);
                    failed = 1;
                } finally {
                    RUNNING.set(false);
                }
                Log.i(TAG, failed == 0 ? "SELF-TEST OK"
                        : "SELF-TEST FAILED (" + failed + " check(s))");
            }
        }, "self-test");
        thread.setDaemon(true);
        thread.start();
    }

    private int run() {
        if (TesterService.current() == null) {
            Log.i(TAG, "FAILED: the tester's accessibility service is not enabled");
            return 1;
        }

        check("the pixel checks run on a blank surface", new Body() {
            @Override
            public void run() {
                blankSurface();
            }
        });
        check("MOVE puts an opaque cursor on the exact point", new Body() {
            @Override
            public void run() {
                moveCursor();
            }
        });
        check("TRAIL draws and clears", new Body() {
            @Override
            public void run() {
                trail();
            }
        });
        check("OPACITY changes how solid the cursor looks", new Body() {
            @Override
            public void run() {
                opacity();
            }
        });
        check("CLICK opens the drawer, KEY BACK closes it", new Body() {
            @Override
            public void run() {
                drawer();
            }
        });
        check("TEXT types into the test field", new Body() {
            @Override
            public void run() {
                typing();
            }
        });
        check("the Display page reads the device over the app's own adb", new Body() {
            @Override
            public void run() {
                display();
            }
        });
        return failures;
    }

    // -- checks ------------------------------------------------------------

    private void blankSurface() {
        openBlank();
        await("the blank surface to paint", 15000, new Condition() {
            @Override
            public boolean holds() {
                return capture() && near(pixel(width / 8, height / 8), BLANK);
            }
        });
        int[][] samples = {
                {width / 8, height / 8}, {width / 2, height / 8}, {7 * width / 8, height / 8},
                {width / 8, height / 2}, {7 * width / 8, height / 2},
                {width / 8, 7 * height / 8}, {width / 2, 7 * height / 8},
                {7 * width / 8, 7 * height / 8}};
        for (int[] sample : samples) {
            int got = pixel(sample[0], sample[1]);
            if (!near(got, BLANK)) {
                throw new IllegalStateException(String.format(
                        "the surface is not one colour: %d,%d is #%06X", sample[0], sample[1],
                        got & 0xFFFFFF));
            }
        }
        Log.i(TAG, "   blank #" + String.format("%06X", BLANK) + " on " + width + "x" + height);
    }

    private void moveCursor() {
        fill(100);
        final int x = width / 2;
        final int y = height / 2;
        // The first move can land before the cursor service has drawn anything,
        // and the position is idempotent, so say it twice.
        send(new Intent(APP + ".MOVE").putExtra("x", x).putExtra("y", y));
        sleep(1000);
        send(new Intent(APP + ".MOVE").putExtra("x", x).putExtra("y", y));
        await("the cursor at " + x + "," + y, 15000, new Condition() {
            @Override
            public boolean holds() {
                return capture() && near(pixel(x, y), CURSOR);
            }
        });
        Log.i(TAG, "   pixel(" + x + "," + y + ")=" + rgb(pixel(x, y)));
    }

    private void trail() {
        ensureBlank();
        final int x = width / 2;
        final int y = height / 4;
        Intent trail = new Intent(APP + ".TRAIL")
                .putExtra("points", (width / 2) + "," + (height / 2) + ";" + x + "," + y);
        send(trail);
        await("the trail at " + x + "," + y, 8000, new Condition() {
            @Override
            public boolean holds() {
                return capture() && !near(pixel(x, y), BLANK);
            }
        });
        int drawn = pixel(x, y);
        // A broadcast can be lost while the app is busy, and the clear is what
        // this check is about; ask twice before failing on a stale pixel.
        for (int attempt = 1; ; attempt++) {
            send(new Intent(APP + ".TRAIL").putExtra("points", ""));
            try {
                await("the trail to clear", 8000, new Condition() {
                    @Override
                    public boolean holds() {
                        return capture() && near(pixel(x, y), BLANK);
                    }
                });
                break;
            } catch (IllegalStateException stale) {
                if (attempt == 2) {
                    throw new IllegalStateException("the trail stayed at " + rgb(pixel(x, y))
                            + " after being cleared twice");
                }
            }
        }
        Log.i(TAG, "   trail pixel " + rgb(drawn) + " -> " + rgb(BLANK));
    }

    private void opacity() {
        ensureBlank();
        final int x = width / 2;
        final int y = height / 2;
        send(new Intent(APP + ".OPACITY").putExtra("opacity", 40));
        await("the cursor at 40%", 8000, new Condition() {
            @Override
            public boolean holds() {
                return capture() && red(pixel(x, y)) < red(CURSOR) - 30;
            }
        });
        int faded = pixel(x, y);
        fill(100);
        await("the cursor back at 100%", 8000, new Condition() {
            @Override
            public boolean holds() {
                return capture() && near(pixel(x, y), CURSOR);
            }
        });
        Log.i(TAG, "   100%: " + rgb(CURSOR) + "   40%: " + rgb(faded));
    }

    private void drawer() {
        openApp();
        AccessibilityNodeInfo menu = require(awaitNodeById("the menu button", 15000, "btn_menu"),
                "the menu button");
        int since = service().mark();
        click(menu);
        if (service().expect(Pattern.compile("TYPE_VIEW_CLICKED .*text=☰"), since, 5000) == null) {
            throw new IllegalStateException("the menu click produced no accessibility event");
        }
        if (awaitNodeById("the drawer", 3000, "nav_display") == null) {
            click(menu);        // a gesture that lands while the window settles is lost
        }
        require(awaitNodeById("the drawer", 5000, "nav_display"), "the drawer");
        send(new Intent(APP + ".KEY").putExtra("key", "BACK"));
        awaitNodeGoneById("the drawer to close", 5000, "nav_display");
        Log.i(TAG, "   opened by click, closed by BACK");
    }

    private void typing() {
        openApp();
        AccessibilityNodeInfo menu = require(awaitNodeById("the menu button", 15000, "btn_menu"),
                "the menu button");
        if (awaitNodeById("the drawer", 2000, "nav_keyboard") == null) {
            click(menu);
        }
        AccessibilityNodeInfo entry = require(
                awaitNodeById("the keyboard page entry", 5000, "nav_keyboard"),
                "the keyboard page entry");
        int since = service().mark();
        click(entry);
        if (service().expect(Pattern.compile("TYPE_VIEW_CLICKED .*text=keyboard",
                Pattern.CASE_INSENSITIVE), since, 5000) == null) {
            throw new IllegalStateException("the KEYBOARD click produced no accessibility event");
        }
        AccessibilityNodeInfo field = awaitNodeById("the test field", 15000, "kb_test_field");
        click(require(field != null ? field : awaitField(), "the test field"));
        send(new Intent(APP + ".TEXT").putExtra("text", MESSAGE));
        require(awaitNode("the typed text", 8000, MESSAGE), "the typed text");
        Log.i(TAG, "   typed: " + MESSAGE);
    }

    private void display() {
        openApp();
        AccessibilityNodeInfo menu = require(awaitNodeById("the menu button", 15000, "btn_menu"),
                "the menu button");
        if (awaitNodeById("the drawer", 2000, "nav_display") == null) {
            click(menu);
        }
        AccessibilityNodeInfo entry = require(
                awaitNodeById("the display page entry", 5000, "nav_display"),
                "the display page entry");
        click(entry);
        AccessibilityNodeInfo state = require(
                awaitNode("the Display page state", 25000, "Resolution:"),
                "the Display page state");
        Log.i(TAG, "   state: " + nodeText(state));
    }

    // -- acting ------------------------------------------------------------

    /** The tester's own surface: no test-only activity ships in the app. */
    private void openBlank() {
        context.startActivity(new Intent(context, BlankActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("color", BLANK_COLOR));
        awaitWindow("dev.agentphone.tester");
    }

    private void openApp() {
        context.startActivity(new Intent().setClassName(APP, APP + ".MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        awaitWindow(APP);
        sleep(250);            // let the first frame settle before a click lands on it
    }

    /**
     * Makes sure the tester's surface is the thing on screen.
     *
     * The app under test has windows of its own and the system can bring its task
     * forward; a trail or opacity check compares against the surface's colour, so
     * its precondition is that the surface is what is showing.
     */
    private void ensureBlank() {
        for (int attempt = 1; ; attempt++) {
            if (capture() && near(pixel(width / 8, height / 8), BLANK)) {
                return;
            }
            if (attempt > 3) {
                throw new IllegalStateException("the surface would not come back to the front");
            }
            openBlank();
            try {
                await("the blank surface", 8000, new Condition() {
                    @Override
                    public boolean holds() {
                        return capture() && near(pixel(width / 8, height / 8), BLANK);
                    }
                });
                return;
            } catch (IllegalStateException stillCovered) {
                sleep(500);
            }
        }
    }

    /** Waits until the active window belongs to `packageName`, not the caller's. */
    private void awaitWindow(final String packageName) {
        await("the " + packageName + " window", 15000, new Condition() {
            @Override
            public boolean holds() {
                AccessibilityNodeInfo root = root();
                return root != null && packageName.contentEquals(root.getPackageName());
            }
        });
    }

    private void fill(int percent) {
        send(new Intent(APP + ".OPACITY").putExtra("opacity", percent));
    }

    private void send(Intent intent) {
        context.sendBroadcast(intent.setPackage(APP));
    }

    private void click(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        Intent click = new Intent(APP + ".CLICK")
                .putExtra("x", bounds.centerX())
                .putExtra("y", bounds.centerY());
        send(click);
        sleep(120);            // the click is a gesture; let it land before the next one
    }

    // -- observing ---------------------------------------------------------

    private TesterService service() {
        TesterService service = TesterService.current();
        if (service == null) {
            throw new IllegalStateException("the accessibility service disconnected");
        }
        return service;
    }

    private AccessibilityNodeInfo root() {
        return service().getRootInActiveWindow();
    }

    /** The node once it shows up, or null when it never does. */
    private AccessibilityNodeInfo awaitNode(String what, long timeoutMs, final String text) {
        final AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
        try {
            await(what, timeoutMs, new Condition() {
                @Override
                public boolean holds() {
                    found[0] = findByText(text);
                    return found[0] != null;
                }
            });
        } catch (IllegalStateException timedOut) {
            return null;
        }
        return found[0];
    }

    private static AccessibilityNodeInfo require(AccessibilityNodeInfo node, String what) {
        if (node == null) {
            throw new IllegalStateException("could not find " + what);
        }
        return node;
    }

    private void awaitNodeGoneById(String what, long timeoutMs, final String id) {
        await(what, timeoutMs, new Condition() {
            @Override
            public boolean holds() {
                return findById(id) == null;
            }
        });
    }

    /** The node with that view id once it shows up, or null when it never does. */
    private AccessibilityNodeInfo awaitNodeById(String what, long timeoutMs, final String id) {
        final AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
        try {
            await(what, timeoutMs, new Condition() {
                @Override
                public boolean holds() {
                    found[0] = findById(id);
                    return found[0] != null;
                }
            });
        } catch (IllegalStateException timedOut) {
            return null;
        }
        return found[0];
    }

    private AccessibilityNodeInfo findById(String id) {
        AccessibilityNodeInfo root = root();
        return root == null ? null : searchById(root, APP + ":id/" + id);
    }

    /** First visible node carrying exactly that view id. */
    private static AccessibilityNodeInfo searchById(AccessibilityNodeInfo node, String id) {
        if (node.isVisibleToUser() && id.equals(node.getViewIdResourceName())) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            AccessibilityNodeInfo found = searchById(child, id);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo awaitField() {
        final AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
        try {
            await("the text field", 15000, new Condition() {
                @Override
                public boolean holds() {
                    found[0] = findByClass("android.widget.EditText");
                    return found[0] != null;
                }
            });
        } catch (IllegalStateException timedOut) {
            return null;
        }
        return found[0];
    }

    private AccessibilityNodeInfo findByText(String text) {
        AccessibilityNodeInfo root = root();
        return root == null ? null : search(root, text, null);
    }

    private AccessibilityNodeInfo findByClass(String className) {
        AccessibilityNodeInfo root = root();
        return root == null ? null : search(root, null, className);
    }

    /** First node whose text contains `text`, or whose class is `className`. */
    private static AccessibilityNodeInfo search(AccessibilityNodeInfo node, String text,
                                                String className) {
        // A closed drawer keeps its items in the tree, so only nodes the user can
        // actually see count as present.
        if (node.isVisibleToUser()) {
            if (text != null) {
                CharSequence own = node.getText();
                if (own != null && own.toString().contains(text)) {
                    return node;
                }
                CharSequence description = node.getContentDescription();
                if (description != null && description.toString().contains(text)) {
                    return node;
                }
            }
            if (className != null && node.getClassName() != null
                    && className.contentEquals(node.getClassName())) {
                return node;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            AccessibilityNodeInfo found = search(child, text, className);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String nodeText(AccessibilityNodeInfo node) {
        StringBuilder out = new StringBuilder();
        collect(node, out);
        return out.toString().trim();
    }

    private static void collect(AccessibilityNodeInfo node, StringBuilder out) {
        CharSequence own = node.getText();
        if (own != null && own.length() > 0) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(own);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collect(child, out);
            }
        }
    }

    /** True when a fresh screenshot is in `screen`; false when one is unavailable. */
    private boolean capture() {
        int[] size = new int[2];
        int[] pixels = service().screenshot(size);
        if (pixels == null) {
            return false;
        }
        width = size[0];
        height = size[1];
        screen = pixels;
        return true;
    }

    private int pixel(int x, int y) {
        return screen[y * width + x];
    }

    private static boolean near(int argb, int rgb) {
        return Math.abs(red(argb) - red(rgb)) <= TOLERANCE
                && Math.abs(green(argb) - green(rgb)) <= TOLERANCE
                && Math.abs(blue(argb) - blue(rgb)) <= TOLERANCE;
    }

    private static int red(int argb) {
        return (argb >> 16) & 0xFF;
    }

    private static int green(int argb) {
        return (argb >> 8) & 0xFF;
    }

    private static int blue(int argb) {
        return argb & 0xFF;
    }

    private static String rgb(int argb) {
        return "(" + red(argb) + ", " + green(argb) + ", " + blue(argb) + ")";
    }

    // -- plumbing ----------------------------------------------------------

    private interface Body {
        void run();
    }

    private interface Condition {
        boolean holds();
    }

    private void check(String name, Body body) {
        try {
            body.run();
            Log.i(TAG, "ok: " + name);
        } catch (Throwable error) {
            failures++;
            Log.i(TAG, "FAILED: " + name + ": " + error.getMessage());
        }
    }

    private static void await(String what, long timeoutMs, Condition condition) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.holds()) {
                return;
            }
            sleep(50);
        }
        throw new IllegalStateException("timed out waiting for " + what);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
