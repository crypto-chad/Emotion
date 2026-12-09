package org.telegram.emotion;

import android.net.Uri;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.net.HttpURLConnection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Proves to emotion-backend which Telegram user is calling.
 *
 * Telegram hands out signed Mini App data (initData) for our bot's Mini App to the logged-in
 * account, the same data a Mini App would get when opened. It is fetched without showing
 * anything and sent as {@code Authorization: tma <initData>}; the backend checks Telegram's
 * signature on it. The backend accepts it for an hour, so it is refetched well before that.
 */
public final class EmotionAuth {

    private static final long REFRESH_AFTER_MS = 50 * 60 * 1000;
    private static final long FETCH_TIMEOUT_MS = 10000;

    private static final String[] cachedInitData = new String[UserConfig.MAX_ACCOUNT_COUNT];
    private static final long[] fetchedAt = new long[UserConfig.MAX_ACCOUNT_COUNT];

    private EmotionAuth() {
    }

    /**
     * Adds the Authorization header for the account of this Telegram user. Background threads
     * only: it may wait for Telegram. If no signed data can be had, the request goes without it
     * and the backend answers 401 (or, during the transition, falls back to the user id).
     */
    public static void authorize(HttpURLConnection connection, long telegramUserId) {
        int account = accountFor(telegramUserId);
        if (account < 0) {
            return;
        }
        String initData = getInitData(account);
        if (initData != null) {
            connection.setRequestProperty("Authorization", "tma " + initData);
        }
    }

    private static int accountFor(long telegramUserId) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() && UserConfig.getInstance(a).getClientUserId() == telegramUserId) {
                return a;
            }
        }
        return -1;
    }

    private static String getInitData(int account) {
        synchronized (EmotionAuth.class) {
            if (cachedInitData[account] != null && SystemClock.elapsedRealtime() - fetchedAt[account] < REFRESH_AFTER_MS) {
                return cachedInitData[account];
            }
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        AndroidUtilities.runOnUIThread(() -> fetchInitData(account, initData -> {
            result.set(initData);
            latch.countDown();
        }));
        try {
            latch.await(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String initData = result.get();
        if (initData != null) {
            synchronized (EmotionAuth.class) {
                cachedInitData[account] = initData;
                fetchedAt[account] = SystemClock.elapsedRealtime();
            }
        }
        return initData;
    }

    /** Asks Telegram for our Mini App's URL and hands back its signed data, or null. UI thread. */
    private static void fetchInitData(int account, Utilities.Callback<String> done) {
        MessagesController.getInstance(account).getUserNameResolver().resolve(EmotionAuthTest.BOT_USERNAME, peerId -> {
            TLRPC.User bot = peerId != null ? MessagesController.getInstance(account).getUser(peerId) : null;
            if (bot == null) {
                FileLog.e("EmotionAuth: couldn't find @" + EmotionAuthTest.BOT_USERNAME);
                done.run(null);
                return;
            }
            TLRPC.TL_inputBotAppShortName app = new TLRPC.TL_inputBotAppShortName();
            app.bot_id = MessagesController.getInstance(account).getInputUser(bot);
            app.short_name = EmotionAuthTest.APP_SHORT_NAME;
            TLRPC.TL_messages_requestAppWebView req = new TLRPC.TL_messages_requestAppWebView();
            req.app = app;
            req.peer = MessagesController.getInputPeer(bot);
            req.platform = "android";
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                String initData = null;
                if (response instanceof TLRPC.TL_webViewResultUrl) {
                    initData = extractInitData(((TLRPC.TL_webViewResultUrl) response).url);
                }
                if (initData == null) {
                    FileLog.e("EmotionAuth: no init data" + (error != null ? ": " + error.code + " " + error.text : ""));
                }
                done.run(initData);
            });
        });
    }

    /**
     * The URL fragment carries {@code tgWebAppData=<encoded init data>}. Decoding it once gives the
     * same string a Mini App reads as Telegram.WebApp.initData, which is what gets verified.
     */
    static String extractInitData(String url) {
        if (url == null) {
            return null;
        }
        String fragment = Uri.parse(url).getEncodedFragment();
        if (fragment == null) {
            return null;
        }
        for (String part : fragment.split("&")) {
            if (part.startsWith("tgWebAppData=")) {
                return Uri.decode(part.substring("tgWebAppData=".length()));
            }
        }
        return null;
    }
}
