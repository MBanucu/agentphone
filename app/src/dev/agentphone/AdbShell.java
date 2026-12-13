package dev.agentphone;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Runs one-shot shell commands through the app's own adb connection, so the app
 * does not need an external helper to reach the shell.
 */
class AdbShell {
    private static final String HOST = "127.0.0.1";
    private static final long READ_BUDGET_MS = 8000;

    /** Combined stdout of the command, or null when adb is not reachable. */
    static String run(Context context, String command) {
        String out = runOnce(context, command);
        if (out != null) {
            return out;
        }
        // Nothing reachable yet: this call came from a page the user opened, so
        // it is the right moment to ask the phone to authorise the app's key.
        if (AdbTapTracker.authorizePlaintextPort(context)) {
            return runOnce(context, command);
        }
        return null;
    }

    private static String runOnce(Context context, String command) {
        AdbClient client = null;
        try {
            int port = AdbTapTracker.resolvePort(context);
            if (port <= 0) {
                return null;
            }
            String[] key = AdbTapTracker.loadOrCreateKey(context);
            client = new AdbClient(HOST, port, key[0], key[1]);
            AdbClient.ShellStream stream = client.shell(command);
            StringBuilder out = new StringBuilder();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, "UTF-8"));
            long deadline = System.currentTimeMillis() + READ_BUDGET_MS;
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
                if (System.currentTimeMillis() > deadline) {
                    break;
                }
            }
            return out.toString().trim();
        } catch (Exception e) {
            Log.w("AgentAdb", "shell failed: " + e);
            return null;
        } finally {
            if (client != null) {
                client.close();
            }
        }
    }

    /** True when the adb key is already stored, i.e. a connection can authenticate. */
    static boolean hasKey(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(MainActivity.PREFS,
                Context.MODE_PRIVATE);
        return prefs.getString("adb_key_priv", null) != null;
    }
}
