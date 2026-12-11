package org.telegram.emotion;

import android.util.Log;

import org.telegram.messenger.BuildVars;

/**
 * Debug builds only: writes each test result as one line in the device log, so it can be read
 * over adb (`adb logcat -s EmotionTest`) as well as in Saved Messages.
 *
 * Line format: {@code EMOTION_TEST test=<name> status=<PASS|FAIL|DONE|START> | <details on one line>}
 */
public final class EmotionTestLog {

    public static final String TAG = "EmotionTest";

    private EmotionTestLog() {
    }

    public static void result(String test, String status, String text) {
        if (!BuildVars.DEBUG_VERSION) {
            return;
        }
        String details = text == null ? "" : text.replace('\n', ';').replace('\r', ' ');
        Log.i(TAG, "EMOTION_TEST test=" + test + " status=" + status + " | " + details);
    }
}
