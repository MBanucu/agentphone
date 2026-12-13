package dev.agentphone;

import android.inputmethodservice.InputMethodService;
import android.view.View;

/**
 * A do-nothing input method. Selecting it means no soft keyboard is ever shown,
 * while adb's `input text` still injects characters into the focused field.
 */
public class NullIme extends InputMethodService {
    private static volatile NullIme instance;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    /**
     * Sends a key press through this input method. Only works while it is the
     * selected IME, since the events go through its input connection.
     */
    static boolean sendKey(int keyCode) {
        NullIme ime = instance;
        if (ime == null || ime.getCurrentInputConnection() == null) {
            return false;
        }
        ime.sendDownUpKeyEvents(keyCode);
        return true;
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        return false;
    }

    @Override
    public View onCreateInputView() {
        return null;
    }

    @Override
    public View onCreateCandidatesView() {
        return null;
    }
}
