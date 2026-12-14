package dev.agentphone.tester;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * adb shell am broadcast -a dev.agentphone.tester.RUN
 *
 * One broadcast starts the whole run; the verdict is one logcat line
 * ("Tester: SELF-TEST OK" or "SELF-TEST FAILED (n check(s))").
 */
public class TesterReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        Runner.start(context);
    }
}
