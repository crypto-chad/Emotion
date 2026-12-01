package org.telegram.emotion;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;

/**
 * Debug builds only: records what happens after a phone number is submitted on the login screen
 * (Telegram's answer, and any reCAPTCHA or Play Integrity check it asks for) and posts it to an
 * already logged-in account's Saved Messages. Adding a second account stalls after the phone
 * number in our build, and the phone has no other way to show why.
 *
 * A report is posted when the login gets an answer, or after {@link #TIMEOUT_MS} if it is still
 * waiting, and again if an answer arrives after that. Thread-safe; posts from the UI thread.
 */
public final class EmotionLoginReport {

    private static final long TIMEOUT_MS = 30000;

    private static StringBuilder lines;
    private static long startTime;
    private static int loginAccount = -1;
    private static int attempt;
    private static boolean posted;

    private EmotionLoginReport() {
    }

    /** The phone number was submitted and auth.sendCode is about to go out. */
    public static synchronized void start(int account) {
        if (!BuildVars.DEBUG_VERSION) {
            return;
        }
        attempt++;
        lines = new StringBuilder();
        startTime = System.currentTimeMillis();
        loginAccount = account;
        posted = false;
        note("sendCode sent (account slot " + account + ")");
        final int thisAttempt = attempt;
        AndroidUtilities.runOnUIThread(() -> {
            synchronized (EmotionLoginReport.class) {
                if (attempt == thisAttempt && !posted) {
                    note("still waiting after " + (TIMEOUT_MS / 1000) + " s");
                    post();
                }
            }
        }, TIMEOUT_MS);
    }

    public static synchronized void note(String line) {
        if (!BuildVars.DEBUG_VERSION || lines == null) {
            return;
        }
        long ms = System.currentTimeMillis() - startTime;
        lines.append('\n').append(ms).append(" ms: ").append(line);
        FileLog.d("EmotionLoginReport: " + line);
    }

    /** The login got a final answer for this step: posts the report now. */
    public static synchronized void finish(String line) {
        if (!BuildVars.DEBUG_VERSION || lines == null) {
            return;
        }
        note(line);
        posted = false;
        post();
    }

    private static void post() {
        if (posted || lines == null) {
            return;
        }
        posted = true;
        int target = -1;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (a != loginAccount && UserConfig.getInstance(a).isClientActivated()) {
                target = a;
                break;
            }
        }
        String text = "Login report, attempt " + attempt + lines;
        if (target < 0) {
            FileLog.d("EmotionLoginReport: no logged-in account to post to: " + text.replace('\n', ' '));
            return;
        }
        final int account = target;
        AndroidUtilities.runOnUIThread(() -> {
            long selfDialogId = UserConfig.getInstance(account).getClientUserId();
            SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(text, selfDialogId, null, null, null, false, null, null, null, true, 0, null, false));
        });
    }
}
