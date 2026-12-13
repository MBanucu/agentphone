package dev.agentphone;

import android.app.Activity;
import android.graphics.Color;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

/** Keyboard page: swaps the default IME between Gboard and the no-op NullIme. */
class KeyboardPage {
    private static final String IME_NULL = "dev.agentphone/.NullIme";
    private static final String IME_GBOARD =
            "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME";

    private final Activity activity;
    private final View root;
    private final TextView kbStatus;
    private final Button kbToggle;
    private final EditText kbField;

    KeyboardPage(Activity activity, View root) {
        this.activity = activity;
        this.root = root;
        kbStatus = (TextView) root.findViewById(R.id.kb_status);
        kbToggle = (Button) root.findViewById(R.id.btn_toggle_keyboard);
        kbField = (EditText) root.findViewById(R.id.kb_test_field);

        kbToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleKeyboard();
            }
        });
        kbField.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus && !keyboardHidden()) {
                    showKeyboard();
                }
            }
        });
    }

    /** Called when the page becomes visible. */
    void onShown() {
        refreshKeyboard();
    }

    private String currentIme() {
        return Settings.Secure.getString(activity.getContentResolver(),
                Settings.Secure.DEFAULT_INPUT_METHOD);
    }

    private boolean keyboardHidden() {
        String ime = currentIme();
        return ime == null || ime.startsWith("dev.agentphone/");
    }

    private void showKeyboard() {
        InputMethodManager imm =
                (InputMethodManager) activity.getSystemService(Activity.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(kbField, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm =
                (InputMethodManager) activity.getSystemService(Activity.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(kbField.getWindowToken(), 0);
        }
    }

    void refreshKeyboard() {
        boolean hidden = keyboardHidden();
        kbToggle.setText(hidden ? "Show keyboard" : "Hide keyboard");
        kbStatus.setTextColor(hidden ? Color.parseColor("#FFB300") : Color.parseColor("#4CAF50"));
        kbStatus.setText(hidden
                ? "Keyboard is hidden (NullIme). Taps still work; typing via adb still works."
                : "Keyboard is enabled (Gboard). Tap the text field to type.");
        root.findViewById(R.id.kb_permission_hint).setVisibility(
                canWriteSecureSettings() ? View.GONE : View.VISIBLE);
    }

    private boolean canWriteSecureSettings() {
        try {
            Settings.Secure.putString(activity.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD, currentIme());
            return true;
        } catch (SecurityException se) {
            return false;
        }
    }

    private void toggleKeyboard() {
        boolean hidden = keyboardHidden();
        String next = hidden ? IME_GBOARD : IME_NULL;
        try {
            Settings.Secure.putString(activity.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD, next);
        } catch (SecurityException se) {
            kbStatus.setTextColor(Color.parseColor("#F44336"));
            kbStatus.setText("Missing permission. Run: adb shell pm grant "
                    + activity.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS");
            return;
        }
        if (!hidden) {
            hideKeyboard();
            kbField.clearFocus();
        }
        refreshKeyboard();
    }
}
