package org.telegram.emotion;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.Components.VideoPlayer;

import java.io.File;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Keeps a sticker's sound going. The sound comes from MediaController's player, and the chat stops
 * that player whenever the playing message has no bubble on screen. A sticker being sent has none
 * for a moment, twice: while its bubble is being added, and while it's replaced once the server has
 * the message. The chat therefore waits a little before it stops a sticker.
 */
public final class EmotionStickerSound {

    /** Longer than a bubble takes to be added or replaced. */
    public static final long STOP_DELAY_MS = 300;

    private static final long TEST_LENGTH_MS = 5000;
    private static final long TEST_SAMPLE_MS = 50;
    private static final long TEST_MIN_PLAYED_MS = 1500;

    /** Set only by the "soundold" debug test, to compare with how it was before. */
    private static boolean oldBehaviour;

    private EmotionStickerSound() {
    }

    /** Whether the chat should check again after STOP_DELAY_MS instead of stopping this message now. */
    public static boolean shouldDelayStop(MessageObject playing) {
        return !oldBehaviour && playing != null && playing.isVideoStickerDisplay();
    }

    /** Our copy of this sticker on the phone, so its sound needs nothing from Telegram; null if there's none. */
    public static File getLocalFile(MessageObject message) {
        return oldBehaviour ? null : EmotionStickers.getCachedFile(message);
    }

    /**
     * Debug tests "sound" and "soundold": with this account's Saved Messages open, sends a sticker
     * there at once and checks that its sound keeps playing while the message is sent.
     */
    static void runDebugTest(int account, String name, boolean old) {
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (account != UserConfig.selectedAccount || !MessagesController.getInstance(account).isDialogVisible(selfId, false)) {
            EmotionTestLog.result(name, "FAIL", "open this account's Saved Messages first");
            return;
        }
        String path = null;
        ArrayList<EmotionSavedPacks.PackPaths> saved = EmotionSavedPacks.getPackPaths(account);
        if (!saved.isEmpty()) {
            path = saved.get(0).paths.get(0);
        } else {
            for (String hash : EmotionStickers.getAllUploadedHashes()) {
                path = EmotionStickers.findUploadedPath(hash);
                if (path != null) {
                    break;
                }
            }
        }
        String hash = EmotionStickers.getUploadedHash(path);
        if (hash == null) {
            EmotionTestLog.result(name, "FAIL", "no sticker with a file on this phone");
            return;
        }
        oldBehaviour = old;
        MediaController.getInstance().cleanupPlayer(true, true);
        SendMessagesHelper.prepareSendingVideoSticker(AccountInstance.getInstance(account), path, null, null, null, selfId,
                null, null, null, null, null, 0, null, true, 0, false, false, null, null, 0, 0, 0, 0, null);
        sample(name, hash, System.currentTimeMillis(), new TestState());
    }

    private static class TestState {
        VideoPlayer player;
        int players;
        long played;
        long stoppedAt = -1;
        boolean sent;
    }

    private static void sample(String name, String hash, long start, TestState state) {
        long now = System.currentTimeMillis() - start;
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        VideoPlayer player = MediaController.getInstance().getVideoPlayer();
        if (player != null && playing != null && hash.equals(EmotionStickers.getHash(playing))) {
            if (player != state.player) {
                state.player = player;
                state.players++;
            }
            state.played = Math.max(state.played, player.getCurrentPosition());
            state.sent |= playing.getId() > 0;
            state.stoppedAt = -1;
        } else if (state.player != null && state.stoppedAt < 0) {
            state.stoppedAt = now;
        }
        if (now < TEST_LENGTH_MS) {
            AndroidUtilities.runOnUIThread(() -> sample(name, hash, start, state), TEST_SAMPLE_MS);
            return;
        }
        oldBehaviour = false;
        EmotionTestLog.result(name, state.played >= TEST_MIN_PLAYED_MS ? "PASS" : "FAIL", String.format(Locale.US,
                "sticker %s: sound played up to %d ms, %d players, %s, %s", hash.substring(0, 8), state.played, state.players,
                state.stoppedAt < 0 ? "still playing at the end" : "stopped " + state.stoppedAt + " ms after the tap",
                state.sent ? "still playing after it was sent" : "not playing once it was sent"));
        FileLog.d("EmotionStickerSound: test " + name + " done");
    }
}
