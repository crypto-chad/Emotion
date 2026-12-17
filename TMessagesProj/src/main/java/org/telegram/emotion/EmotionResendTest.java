package org.telegram.emotion;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.util.Locale;

/**
 * Debug test "resend": sends a sticker to Saved Messages with a prepared copy Telegram will refuse,
 * the way it refuses an expired one. It passes if the sticker still goes out, as a newly prepared
 * copy rather than as an upload of the original video.
 */
final class EmotionResendTest {

    private static final String NAME = "resend";
    private static final long TIMEOUT_MS = 20 * 1000;

    private EmotionResendTest() {
    }

    static void run(int account) {
        String hash = null;
        String path = null;
        TLRPC.Document prepared = null;
        for (String candidate : EmotionStickers.getAllUploadedHashes()) {
            prepared = EmotionStickerRefs.get(account, candidate);
            path = prepared != null ? EmotionStickers.findUploadedPath(candidate) : null;
            if (path != null) {
                hash = candidate;
                break;
            }
        }
        if (hash == null || prepared.file_reference == null || prepared.file_reference.length == 0) {
            EmotionTestLog.result(NAME, "FAIL", "no prepared sticker with a file on this phone");
            return;
        }

        byte[] broken = prepared.file_reference.clone();
        for (int i = broken.length / 2; i < broken.length; i++) {
            broken[i] ^= 0x55;
        }
        prepared.file_reference = broken;
        EmotionStickerRefs.store(account, hash, prepared);

        final String sentHash = hash;
        final long selfId = UserConfig.getInstance(account).getClientUserId();
        final long start = System.currentTimeMillis();
        final boolean[] finished = new boolean[1];
        final NotificationCenter center = NotificationCenter.getInstance(account);
        final NotificationCenter.NotificationCenterDelegate observer = new NotificationCenter.NotificationCenterDelegate() {
            @Override
            public void didReceivedNotification(int id, int notificationAccount, Object... args) {
                if (finished[0] || !(args[2] instanceof TLRPC.Message)) {
                    return;
                }
                TLRPC.Message message = (TLRPC.Message) args[2];
                TLRPC.Document sent = message.media != null ? message.media.document : null;
                if (message.dialog_id != selfId || !sentHash.equals(EmotionStickers.getHash(sent))) {
                    return;
                }
                finished[0] = true;
                center.removeObserver(this, NotificationCenter.messageReceivedByServer);
                TLRPC.Document renewed = EmotionStickerRefs.get(account, sentHash);
                boolean renewedCopy = renewed != null && renewed.id == sent.id && !java.util.Arrays.equals(renewed.file_reference, broken);
                EmotionTestLog.result(NAME, renewedCopy ? "PASS" : "FAIL", String.format(Locale.US,
                        "sticker %s sent in %d ms, %d KB, %s", sentHash.substring(0, 8), System.currentTimeMillis() - start, sent.size / 1024,
                        renewedCopy ? "with a renewed copy" : "but not with a renewed copy"));
            }
        };
        center.addObserver(observer, NotificationCenter.messageReceivedByServer);
        AndroidUtilities.runOnUIThread(() -> {
            if (!finished[0]) {
                finished[0] = true;
                center.removeObserver(observer, NotificationCenter.messageReceivedByServer);
                EmotionTestLog.result(NAME, "FAIL", "sticker " + sentHash.substring(0, 8) + " not sent in " + TIMEOUT_MS / 1000 + " s");
            }
        }, TIMEOUT_MS);

        SendMessagesHelper.prepareSendingVideoSticker(AccountInstance.getInstance(account), path, null, null, null, selfId,
                null, null, null, null, null, 0, null, true, 0, false, false, null, null, 0, 0, 0, 0, null);
    }
}
