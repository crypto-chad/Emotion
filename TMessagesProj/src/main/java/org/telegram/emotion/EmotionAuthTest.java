package org.telegram.emotion;

import android.net.Uri;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

/**
 * Debug builds only: checks that the client can get Telegram-signed Mini App data (initData)
 * without showing anything. The backend would verify that data to know which Telegram user is
 * calling, instead of trusting the user id the app sends today.
 *
 * Asks Telegram for the URL of our bot's Mini App, as opening it would, and reports what the
 * returned URL carries: the user id, its age, and whether the signature fields are present. The
 * signed data itself is not posted, since it works as a login while it is fresh.
 */
public final class EmotionAuthTest {

    static final String BOT_USERNAME = "emotion_videosticker_bot";
    static final String APP_SHORT_NAME = "emotion";

    private EmotionAuthTest() {
    }

    public static String getMenuTitle() {
        return BuildVars.DEBUG_VERSION ? "Emotion: test Mini App sign-in data" : null;
    }

    public static void run(int account) {
        toast("Asking Telegram for signed Mini App data…");
        MessagesController.getInstance(account).getUserNameResolver().resolve(BOT_USERNAME, peerId -> {
            TLRPC.User bot = peerId != null ? MessagesController.getInstance(account).getUser(peerId) : null;
            if (bot == null) {
                report(account, "couldn't find @" + BOT_USERNAME);
                return;
            }
            TLRPC.TL_inputBotAppShortName app = new TLRPC.TL_inputBotAppShortName();
            app.bot_id = MessagesController.getInstance(account).getInputUser(bot);
            app.short_name = APP_SHORT_NAME;
            TLRPC.TL_messages_requestAppWebView req = new TLRPC.TL_messages_requestAppWebView();
            req.app = app;
            req.peer = MessagesController.getInputPeer(bot);
            req.platform = "android";
            long start = System.currentTimeMillis();
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                long ms = System.currentTimeMillis() - start;
                if (error != null) {
                    report(account, "FAILED " + error.code + " " + error.text + " (" + ms + " ms)");
                } else if (response instanceof TLRPC.TL_webViewResultUrl) {
                    report(account, "answer in " + ms + " ms\n" + describe(((TLRPC.TL_webViewResultUrl) response).url));
                } else {
                    report(account, "unexpected answer " + (response != null ? response.getClass().getSimpleName() : "null"));
                }
            }));
        });
    }

    /** Reads tgWebAppData out of the URL fragment, without repeating the signatures themselves. */
    private static String describe(String url) {
        if (TextUtils.isEmpty(url)) {
            return "empty URL";
        }
        Uri uri = Uri.parse(url);
        StringBuilder sb = new StringBuilder("URL: ").append(uri.getScheme()).append("://").append(uri.getHost()).append(uri.getPath());
        String fragment = uri.getEncodedFragment();
        String initData = null;
        if (fragment != null) {
            for (String part : fragment.split("&")) {
                if (part.startsWith("tgWebAppData=")) {
                    initData = Uri.decode(part.substring("tgWebAppData=".length()));
                }
            }
        }
        if (initData == null) {
            return sb.append("\nno tgWebAppData in the URL").toString();
        }
        Uri data = Uri.parse("?" + initData);
        sb.append("\ntgWebAppData: ").append(initData.length()).append(" chars, fields ").append(TextUtils.join(", ", data.getQueryParameterNames()));
        try {
            String userJson = data.getQueryParameter("user");
            if (userJson != null) {
                sb.append("\nuser id: ").append(new JSONObject(userJson).optLong("id"));
            }
        } catch (Exception e) {
            sb.append("\nuser: couldn't read (").append(e.getMessage()).append(")");
        }
        String authDate = data.getQueryParameter("auth_date");
        if (authDate != null) {
            try {
                long ageS = System.currentTimeMillis() / 1000 - Long.parseLong(authDate);
                sb.append("\nauth_date: ").append(ageS).append(" s ago");
            } catch (NumberFormatException ignore) {
            }
        }
        sb.append("\nhash: ").append(data.getQueryParameter("hash") != null ? "present" : "missing");
        sb.append("\nsignature: ").append(data.getQueryParameter("signature") != null ? "present" : "missing");
        return sb.toString();
    }

    private static void report(int account, String result) {
        String text = "Mini App sign-in test\nthis account: " + UserConfig.getInstance(account).getClientUserId() + "\n" + result;
        FileLog.d("EmotionAuthTest: " + text.replace('\n', ' '));
        boolean passed = result.contains("hash: present") && result.contains("signature: present");
        EmotionTestLog.result("auth", passed ? "PASS" : "FAIL", text);
        toast(text);
        long selfDialogId = UserConfig.getInstance(account).getClientUserId();
        SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(text, selfDialogId, null, null, null, false, null, null, null, true, 0, null, false));
    }

    private static void toast(String text) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                android.widget.Toast.makeText(ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }
}
