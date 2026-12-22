package org.telegram.emotion;

import android.content.SharedPreferences;
import android.view.ViewGroup;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;

/**
 * Decides when a sticker's sound plays, and keeps it going.
 *
 * A received sticker plays its sound by itself once, the first time the user sees it; after that
 * only a tap plays it. When several arrive together only the newest one does: each chat remembers
 * the newest sticker heard there, and anything older counts as heard. The user's own sticker plays
 * its sound once while it's being sent. The chat picks which on-screen sticker that is.
 *
 * Keeping it going: The sound comes from MediaController's player, and the chat stops
 * that player whenever the playing message has no bubble on screen. A sticker being sent has none
 * for a moment, twice: while its bubble is being added, and while it's replaced once the server has
 * the message. The chat therefore waits a little before it stops a sticker.
 */
public final class EmotionStickerSound {

    /** Longer than a bubble takes to be added or replaced. */
    public static final long STOP_DELAY_MS = 300;

    private static final String PREFS_NAME = "emotion_sticker_sound";

    private static final long TEST_LENGTH_MS = 5000;
    private static final long AUTOPLAY_TEST_LENGTH_MS = 55000;
    private static final int AUTOPLAY_TEST_DELAY_S = 15;
    private static final long TEST_SAMPLE_MS = 50;
    private static final long TEST_MIN_PLAYED_MS = 1500;

    /** Set only by the "soundold" debug test, to compare with how it was before. */
    private static boolean oldBehaviour;

    /** How long after the server took the user's sticker its sound may still start by itself. */
    private static final long SENT_PLAY_WINDOW_MS = 10000;

    /** Unsent stickers whose sound already played by itself, by account, chat and local id. */
    private static final HashSet<String> playedUnsent = new HashSet<>();
    /**
     * The user's stickers the server took before their sound started, by account, chat and new id,
     * with the time. A send can finish before the chat gets to start it.
     */
    private static final HashMap<String, Long> sentUnplayed = new HashMap<>();

    private EmotionStickerSound() {
    }

    /** A received sound sticker newer than any heard in its chat. */
    public static boolean isUnheard(MessageObject message) {
        return isReceived(message) && message.getId() > getHeardUpTo(message);
    }

    /** The user's own sticker, just sent or being sent, whose sound hasn't played yet. */
    public static boolean shouldPlayUnsent(MessageObject message) {
        if (message == null || !message.isVideoStickerDisplay()) {
            return false;
        }
        if (message.scheduled || message.messageOwner.date > ConnectionsManager.getInstance(message.currentAccount).getCurrentTime() + 5) {
            return false;
        }
        if (message.isSending()) {
            return !playedUnsent.contains(unsentKey(message));
        }
        Long sentAt = sentUnplayed.get(unsentKey(message));
        return sentAt != null && System.currentTimeMillis() - sentAt < SENT_PLAY_WINDOW_MS;
    }

    /** The server took a message the user sent; its id changes from oldId to newId. */
    public static void onSent(MessageObject message, int oldId, int newId) {
        if (message == null || !message.isVideoStickerDisplay()) {
            return;
        }
        String prefix = message.currentAccount + "_" + message.getDialogId() + "_";
        if (!playedUnsent.remove(prefix + oldId)) {
            sentUnplayed.put(prefix + newId, System.currentTimeMillis());
        }
    }

    /** Plays the sound of a sticker the chat chose to play by itself, and remembers it was heard. */
    public static void autoplay(MessageObject message) {
        if (message.isSending()) {
            playedUnsent.add(unsentKey(message));
        } else if (sentUnplayed.remove(unsentKey(message)) == null) {
            markHeard(message);
        }
        FileLog.d("EmotionStickerSound: autoplay message " + message.getId());
        MediaController controller = MediaController.getInstance();
        if (!controller.isPlayingMessage(message) || controller.isMessagePaused()) {
            controller.playMessage(message);
        }
    }

    /** A tap on a sticker: turns its sound off if it's playing, otherwise plays it from the start. */
    public static void toggle(MessageObject message) {
        if (message == null) {
            return;
        }
        MediaController controller = MediaController.getInstance();
        if (controller.isPlayingMessage(message) && !controller.isMessagePaused()) {
            controller.cleanupPlayer(true, true);
            return;
        }
        markHeard(message);
        controller.playMessage(message);
    }

    /**
     * A sticker someone else sent, delivered to this chat. In debug builds a sticker this phone
     * scheduled into its own Saved Messages counts too, so one phone can test it.
     */
    private static boolean isReceived(MessageObject message) {
        if (message == null || !message.isVideoStickerDisplay() || message.scheduled || message.getId() <= 0) {
            return false;
        }
        return !message.isOut() || EmotionStickers.isSelfTest(message) && message.messageOwner.from_scheduled;
    }

    private static void markHeard(MessageObject message) {
        if (isReceived(message) && message.getId() > getHeardUpTo(message)) {
            prefs().edit().putInt(chatKey(message), message.getId()).apply();
        }
    }

    private static int getHeardUpTo(MessageObject message) {
        return prefs().getInt(chatKey(message), 0);
    }

    private static String chatKey(MessageObject message) {
        return message.currentAccount + "_" + message.getDialogId();
    }

    private static String unsentKey(MessageObject message) {
        return message.currentAccount + "_" + message.getDialogId() + "_" + message.getId();
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, 0);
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
        String path = findTestStickerPath(account);
        String hash = EmotionStickers.getUploadedHash(path);
        if (hash == null) {
            EmotionTestLog.result(name, "FAIL", "no sticker with sound kept on this phone");
            return;
        }
        oldBehaviour = old;
        MediaController.getInstance().cleanupPlayer(true, true);
        SendMessagesHelper.prepareSendingVideoSticker(AccountInstance.getInstance(account), path, null, null, null, selfId,
                null, null, null, null, null, 0, null, true, 0, false, false, null, null, 0, 0, 0, 0, null);
        sample(name, hash, System.currentTimeMillis(), new TestState());
    }

    /** A sticker kept on the phone that has sound: one without is shown as a GIF, not a sticker. */
    private static String findTestStickerPath(int account) {
        for (EmotionSavedPacks.PackPaths pack : EmotionSavedPacks.getPackPaths(account)) {
            for (String path : pack.paths) {
                if (hasSound(path)) {
                    return path;
                }
            }
        }
        for (String hash : EmotionStickers.getAllUploadedHashes()) {
            String path = EmotionStickers.findUploadedPath(hash);
            if (path != null && hasSound(path)) {
                return path;
            }
        }
        return null;
    }

    private static boolean hasSound(String path) {
        android.media.MediaExtractor extractor = new android.media.MediaExtractor();
        try {
            extractor.setDataSource(path);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    return true;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            extractor.release();
        }
        return false;
    }

    /**
     * Debug test "autoplay": with this account's Saved Messages open, schedules two stickers to
     * arrive there together, as if received, and checks that only the newer one plays its sound,
     * and only once.
     */
    static void runAutoplayTest(int account, String name) {
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (account != UserConfig.selectedAccount || !MessagesController.getInstance(account).isDialogVisible(selfId, false)) {
            EmotionTestLog.result(name, "FAIL", "open this account's Saved Messages first");
            return;
        }
        String path = findTestStickerPath(account);
        if (EmotionStickers.getUploadedHash(path) == null) {
            EmotionTestLog.result(name, "FAIL", "no sticker with sound kept on this phone");
            return;
        }
        MediaController.getInstance().cleanupPlayer(true, true);
        int date = ConnectionsManager.getInstance(account).getCurrentTime() + AUTOPLAY_TEST_DELAY_S;
        for (int i = 0; i < 2; i++) {
            SendMessagesHelper.prepareSendingVideoSticker(AccountInstance.getInstance(account), path, null, null, null, selfId,
                    null, null, null, null, null, 0, null, true, date, false, false, null, null, 0, 0, 0, 0, null);
        }
        runningAutoplayTest = new AutoplayState();
        // Scheduling opens the chat's scheduled messages on top; close it so the chat sees the stickers arrive.
        AndroidUtilities.runOnUIThread(() -> {
            BaseFragment top = LaunchActivity.getLastFragment();
            if (top instanceof ChatActivity && ((ChatActivity) top).getChatMode() == ChatActivity.MODE_SCHEDULED) {
                top.finishFragment();
            }
        }, 2000);
        sampleAutoplay(name, account, selfId, System.currentTimeMillis(), runningAutoplayTest);
    }

    /**
     * Debug test "volume": with a chat open that shows a sound sticker, does what the volume buttons
     * do and checks the sticker stays silent, then starts its sound halfway and checks it doesn't repeat.
     */
    static void runVolumeTest(String name) {
        BaseFragment top = LaunchActivity.getLastFragment();
        MessageObject sticker = null;
        if (top instanceof ChatActivity && ((ChatActivity) top).getChatListView() != null) {
            ViewGroup list = ((ChatActivity) top).getChatListView();
            for (int i = 0; i < list.getChildCount() && sticker == null; i++) {
                if (list.getChildAt(i) instanceof ChatMessageCell && ((ChatMessageCell) list.getChildAt(i)).isEmotionStickerReady()) {
                    sticker = ((ChatMessageCell) list.getChildAt(i)).getMessageObject();
                }
            }
        }
        if (sticker == null) {
            EmotionTestLog.result(name, "FAIL", "open a chat with a sound sticker on screen first");
            return;
        }
        MediaController controller = MediaController.getInstance();
        controller.cleanupPlayer(true, true);
        ((ChatActivity) top).maybePlayVisibleVideo();
        MessageObject playing = controller.getPlayingMessageObject();
        boolean startedByVolume = playing != null && playing.isVideoStickerDisplay();
        controller.cleanupPlayer(true, true);

        final MessageObject message = sticker;
        message.audioProgress = 0.5f;
        controller.playMessage(message);
        boolean started = controller.isPlayingMessage(message);
        long wait = (long) (message.getDuration() * 1000) + 1500;
        AndroidUtilities.runOnUIThread(() -> {
            boolean repeats = controller.isPlayingMessage(message);
            controller.cleanupPlayer(true, true);
            EmotionTestLog.result(name, !startedByVolume && started && !repeats ? "PASS" : "FAIL",
                    "volume button " + (startedByVolume ? "started a sticker" : "left stickers silent") + "; sound started halfway "
                            + (!started ? "didn't play" : repeats ? "was still playing" : "had ended") + " after " + wait + " ms");
        }, wait);
    }

    private static class AutoplayState {
        final ArrayList<Integer> starts = new ArrayList<>();
        final ArrayList<Integer> arrived = new ArrayList<>();
        final ArrayList<MessageObject> arrivedMessages = new ArrayList<>();
        int playingId;
    }

    /** Debug builds: what the chat saw the last time it looked for a sticker to play, for the autoplay test. */
    public static String lastCheckInDebug = "never checked";

    /** Debug builds: how this message counts for playing by itself. */
    public static String describeInDebug(MessageObject message) {
        return message.getId() + " (out " + message.isOut() + ", from_scheduled " + message.messageOwner.from_scheduled
                + ", self test " + EmotionStickers.isSelfTest(message) + ", received " + isReceived(message)
                + ", heard up to " + getHeardUpTo(message) + ")";
    }

    private static AutoplayState runningAutoplayTest;

    /** Messages that just arrived, so the "autoplay" test knows which stickers were delivered. */
    static void onMessageReceived(MessageObject message) {
        if (runningAutoplayTest != null && isReceived(message) && !runningAutoplayTest.arrived.contains(message.getId())) {
            runningAutoplayTest.arrived.add(message.getId());
            runningAutoplayTest.arrivedMessages.add(message);
        }
    }

    private static void sampleAutoplay(String name, int account, long selfId, long start, AutoplayState state) {
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        int id = playing != null && playing.isVideoStickerDisplay() && playing.getDialogId() == selfId && MediaController.getInstance().getVideoPlayer() != null ? playing.getId() : 0;
        if (id != state.playingId) {
            if (id != 0) {
                state.starts.add(id);
            }
            state.playingId = id;
        }
        if (System.currentTimeMillis() - start < AUTOPLAY_TEST_LENGTH_MS) {
            AndroidUtilities.runOnUIThread(() -> sampleAutoplay(name, account, selfId, start, state), TEST_SAMPLE_MS);
            return;
        }
        runningAutoplayTest = null;
        int newest = 0;
        for (int arrivedId : state.arrived) {
            newest = Math.max(newest, arrivedId);
        }
        boolean pass = state.arrived.size() == 2 && state.starts.size() == 1 && state.starts.get(0) == newest;
        StringBuilder details = new StringBuilder();
        for (MessageObject message : state.arrivedMessages) {
            details.append("; ").append(describeInDebug(message));
        }
        EmotionTestLog.result(name, pass ? "PASS" : "FAIL", "stickers arrived " + state.arrived + ", sound started for " + state.starts
                + details + "; last check: " + lastCheckInDebug);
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
