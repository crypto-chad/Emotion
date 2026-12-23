package org.telegram.emotion;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.UserConfig;

/**
 * Debug builds only: starts the debug-menu tests from adb, so they can run without tapping
 * through the app. Declared only in the debug manifests, and guarded by the DUMP permission,
 * which adb's shell holds and ordinary apps can't get.
 *
 * adb shell am broadcast -n org.telegram.messenger.beta/org.telegram.emotion.EmotionTestReceiver
 *     -a org.telegram.emotion.TEST --es test auth [--ei account 0]
 *
 * Tests: accounts, auth, prepared, ref, savedpacks, browse, newpack, resend, sound, soundold, autoplay, volume, cut. Results: adb logcat -s EmotionTest
 */
public class EmotionTestReceiver extends BroadcastReceiver {

    public static final String ACTION = "org.telegram.emotion.TEST";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!BuildVars.DEBUG_VERSION || intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        String test = intent.getStringExtra("test");
        int account = intent.getIntExtra("account", UserConfig.selectedAccount);
        ApplicationLoader.postInitApplication();
        AndroidUtilities.runOnUIThread(() -> run(test == null ? "" : test, account));
    }

    private static void run(String test, int account) {
        if (test.equals("accounts")) {
            StringBuilder sb = new StringBuilder("selected account " + UserConfig.selectedAccount);
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) {
                    sb.append("\naccount ").append(a).append(": user ").append(UserConfig.getInstance(a).getClientUserId());
                }
            }
            EmotionTestLog.result("accounts", "DONE", sb.toString());
            return;
        }
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT || !UserConfig.getInstance(account).isClientActivated()) {
            EmotionTestLog.result(test, "FAIL", "account " + account + " is not logged in");
            return;
        }
        EmotionTestLog.result(test, "START", "account " + account);
        switch (test) {
            case "auth":
                EmotionAuthTest.run(account);
                break;
            case "prepared":
                EmotionStickerRefs.runDebugReport(account);
                break;
            case "ref":
                EmotionRefTest.run(account);
                break;
            case "savedpacks":
                EmotionSavedPacks.runDebugTest(account);
                break;
            case "browse":
                EmotionSavedPacks.runBrowseTest(account);
                break;
            case "newpack":
                EmotionPackPicker.runDebugTest(test);
                break;
            case "resend":
                EmotionResendTest.run(account);
                break;
            case "sound":
            case "soundold":
                EmotionStickerSound.runDebugTest(account, test, test.equals("soundold"));
                break;
            case "autoplay":
                EmotionStickerSound.runAutoplayTest(account, test);
                break;
            case "volume":
                EmotionStickerSound.runVolumeTest(test);
                break;
            case "cut":
                EmotionCutTest.run(test);
                break;
            default:
                EmotionTestLog.result(test, "FAIL", "unknown test; use accounts, auth, prepared, ref, savedpacks, browse, newpack, resend, sound, soundold, autoplay, volume or cut");
        }
    }
}
