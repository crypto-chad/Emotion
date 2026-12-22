package org.telegram.emotion;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.ui.AspectRatioFrameLayout;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.Forum.ForumUtilities;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.io.File;
import java.util.ArrayList;
import java.util.Locale;

/**
 * "Make sticker": plays a video in a loop, lets the user pick the best few seconds and a pack, then
 * cuts that piece out, uploads it and adds it to the sticker panel. Opened when adding a video from
 * a chat, and by the "Make sticker" entry of Android's share menu.
 */
public class EmotionTrimActivity extends BaseFragment {

    /** Selected to begin with when the video is longer than a sticker can be. */
    private static final long DEFAULT_SELECTION_MS = 5 * 1000;
    private static final long MAX_SHARED_FILE_BYTES = 500L * 1024 * 1024;
    private static final long PREVIEW_SEEK_INTERVAL_MS = 80;
    /** The panel keeps this many of the user's own stickers (see EmojiView). */
    private static final int MAX_PANEL_STICKERS = 100;
    private static final String PANEL_KEY = "local_video_stickers_paths";

    private String path;
    private final Uri sharedUri;
    private long initialStartMs = -1;
    private long initialEndMs = -1;

    private FrameLayout content;
    private RadialProgressView loadingView;
    private AspectRatioFrameLayout videoFrame;
    private EmotionTrimView trimView;
    private TextView rangeView;
    private VideoPlayer player;
    private boolean userPaused;
    private boolean resumed;
    private boolean working;
    private boolean destroyed;
    private long lastPreviewSeek;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (player == null || !resumed) {
                return;
            }
            if (!trimView.isDragging()) {
                long position = player.getCurrentPosition();
                if (position >= trimView.getEndMs() || player.getPlaybackState() == ExoPlayer.STATE_ENDED) {
                    player.seekTo(trimView.getStartMs());
                } else {
                    trimView.setPlayPosition(position);
                }
            }
            AndroidUtilities.runOnUIThread(this, 16);
        }
    };

    /** For a file on this phone. The times, in ms, are the piece to select first, or -1. */
    public EmotionTrimActivity(String path, long startMs, long endMs) {
        this.path = path;
        this.sharedUri = null;
        this.initialStartMs = startMs;
        this.initialEndMs = endMs;
    }

    /** For a video another app shared with us. */
    public EmotionTrimActivity(Uri sharedUri) {
        this.sharedUri = sharedUri;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackgroundColor(0xff000000);
        actionBar.setItemsColor(0xffffffff, false);
        actionBar.setItemsBackgroundColor(0x33ffffff, false);
        actionBar.setTitleColor(0xffffffff);
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setCastShadows(false);
        actionBar.setTitle("Make sticker");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        content = new FrameLayout(context);
        content.setBackgroundColor(0xff000000);
        fragmentView = content;

        loadingView = new RadialProgressView(context);
        loadingView.setProgressColor(0xffffffff);
        content.addView(loadingView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        if (path != null) {
            openVideo();
        } else {
            copySharedVideo();
        }
        return fragmentView;
    }

    private void copySharedVideo() {
        Utilities.globalQueue.postRunnable(() -> {
            String copy = AndroidUtilities.isInternalUri(sharedUri) ? null : MediaController.copyFileToCache(sharedUri, "mp4", MAX_SHARED_FILE_BYTES);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) {
                    deleteFile(copy);
                    return;
                }
                if (copy == null) {
                    fail();
                    return;
                }
                path = copy;
                openVideo();
            });
        });
    }

    private void openVideo() {
        String videoPath = path;
        Utilities.globalQueue.postRunnable(() -> {
            EmotionUploadApi.VideoMetadata metadata = null;
            try {
                metadata = EmotionUploadApi.readVideoMetadata(new File(videoPath));
            } catch (Exception e) {
                FileLog.e(e);
            }
            EmotionUploadApi.VideoMetadata result = metadata;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) {
                    return;
                }
                if (result == null || result.width <= 0 || result.height <= 0) {
                    fail();
                } else {
                    showVideo(result);
                }
            });
        });
    }

    private void fail() {
        if (getParentActivity() != null) {
            Toast.makeText(getParentActivity(), "Couldn't open this video", Toast.LENGTH_LONG).show();
        }
        finishFragment();
    }

    private void showVideo(EmotionUploadApi.VideoMetadata metadata) {
        Context context = content.getContext();
        content.removeView(loadingView);

        long duration = metadata.durationMs;
        long start = Math.max(0, initialStartMs);
        long end = initialEndMs > start ? Math.min(initialEndMs, duration) : duration;
        if (end - start < EmotionTrimView.MIN_SELECTION_MS) {
            start = 0;
            end = duration;
        }
        if (end - start > EmotionTrimView.MAX_SELECTION_MS) {
            end = start + (initialEndMs > 0 ? EmotionTrimView.MAX_SELECTION_MS : DEFAULT_SELECTION_MS);
        }

        videoFrame = new AspectRatioFrameLayout(context);
        videoFrame.setAspectRatio(metadata.width / (float) metadata.height, 0);
        TextureView textureView = new TextureView(context);
        videoFrame.addView(textureView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        videoFrame.setOnClickListener(v -> {
            userPaused = !userPaused;
            updatePlaying();
        });
        FrameLayout videoArea = new FrameLayout(context);
        videoArea.addView(videoFrame, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER));
        content.addView(videoArea, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 0, 0, 176));

        LinearLayout controls = new LinearLayout(context);
        controls.setOrientation(LinearLayout.VERTICAL);
        content.addView(controls, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 176, Gravity.BOTTOM));

        rangeView = new TextView(context);
        rangeView.setTextColor(0xffffffff);
        rangeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        rangeView.setGravity(Gravity.CENTER);
        controls.addView(rangeView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36));

        trimView = new EmotionTrimView(context, path, duration, start, end, new EmotionTrimView.Delegate() {
            @Override
            public void onSelectionChanged(long previewMs) {
                updateRange();
                long now = System.currentTimeMillis();
                if (player != null && now - lastPreviewSeek >= PREVIEW_SEEK_INTERVAL_MS) {
                    lastPreviewSeek = now;
                    player.seekTo(previewMs);
                }
            }

            @Override
            public void onDragStarted() {
                updatePlaying();
            }

            @Override
            public void onDragFinished() {
                if (player != null) {
                    player.seekTo(trimView.getStartMs());
                }
                updatePlaying();
            }
        });
        controls.addView(trimView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 56));

        ButtonWithCounterView next = new ButtonWithCounterView(context, getResourceProvider());
        next.setText("Next", false);
        next.setOnClickListener(v -> choosePack());
        controls.addView(next, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 20, 16, 16));

        updateRange();

        player = new VideoPlayer();
        player.setDelegate(new VideoPlayer.VideoPlayerDelegate() {
            @Override
            public void onStateChanged(boolean playWhenReady, int playbackState) {
            }

            @Override
            public void onError(VideoPlayer player, Exception e) {
                FileLog.e(e);
            }

            @Override
            public void onVideoSizeChanged(int width, int height, int unappliedRotationDegrees, float pixelWidthHeightRatio) {
            }

            @Override
            public void onRenderedFirstFrame() {
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {
            }

            @Override
            public boolean onSurfaceDestroyed(SurfaceTexture surfaceTexture) {
                return false;
            }
        });
        player.setTextureView(textureView);
        player.preparePlayer(Uri.fromFile(new File(path)), "other");
        player.seekTo(start);
        updatePlaying();
        AndroidUtilities.runOnUIThread(tick);
    }

    private void updateRange() {
        long start = trimView.getStartMs();
        long end = trimView.getEndMs();
        rangeView.setText(String.format(Locale.US, "%s – %s  ·  %.1f s", time(start), time(end), (end - start) / 1000f));
    }

    private static String time(long ms) {
        long tenths = Math.round(ms / 100.0);
        return String.format(Locale.US, "%d:%04.1f", tenths / 600, tenths % 600 / 10f);
    }

    private void updatePlaying() {
        if (player != null) {
            player.setPlayWhenReady(resumed && !userPaused && !working && !trimView.isDragging());
        }
    }

    // --- Making the sticker ---

    private void choosePack() {
        if (working || getParentActivity() == null) {
            return;
        }
        EmotionPackPicker.show(this, this::makeSticker);
    }

    private void makeSticker(String packId) {
        if (working || destroyed || getParentActivity() == null) {
            return;
        }
        working = true;
        updatePlaying();
        AlertDialog progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        progress.show();

        EmotionVideoCutter.cut(path, trimView.getStartMs(), trimView.getEndMs(), new EmotionVideoCutter.Callback() {
            @Override
            public void onSuccess(File file) {
                upload(file, packId, progress);
            }

            @Override
            public void onError(Exception error) {
                stopWorking(progress, "Couldn't make the sticker: " + error.getMessage());
            }
        });
    }

    private void upload(File file, String packId, AlertDialog progress) {
        int account = getCurrentAccount();
        EmotionUploadApi.uploadSticker(getUserConfig().getClientUserId(), file, "video/mp4", packId, new EmotionUploadApi.UploadCallback() {
            @Override
            public void onSuccess(String objectKey) {
                addToPanel(account, file.getPath());
                dismissQuietly(progress);
                working = false;
                if (destroyed) {
                    deleteSharedCopy();
                } else {
                    finishFragment();
                }
                // Shown on the screen underneath, once this one has moved away.
                AndroidUtilities.runOnUIThread(() -> showAdded(account, file.getPath(), sharedUri != null), 350);
            }

            @Override
            public void onError(Exception error) {
                file.delete();
                stopWorking(progress, "Upload failed: " + error.getMessage());
            }
        });
    }

    private void stopWorking(AlertDialog progress, String message) {
        dismissQuietly(progress);
        working = false;
        if (destroyed) {
            deleteSharedCopy();
            return;
        }
        if (getParentActivity() == null) {
            return;
        }
        updatePlaying();
        BulletinFactory.of(this).createErrorBulletin(message).show();
    }

    private static void dismissQuietly(AlertDialog dialog) {
        try {
            dialog.dismiss();
        } catch (Exception ignore) {
        }
    }

    /** Puts a sticker first among the user's own in the panel, and refreshes panels that are open. */
    private static void addToPanel(int account, String path) {
        SharedPreferences prefs = MessagesController.getEmojiSettings(account);
        ArrayList<String> paths = new ArrayList<>();
        paths.add(path);
        for (String other : prefs.getString(PANEL_KEY, "").split("\\n")) {
            if (!TextUtils.isEmpty(other) && !other.equals(path) && paths.size() < MAX_PANEL_STICKERS) {
                paths.add(other);
            }
        }
        prefs.edit().putString(PANEL_KEY, TextUtils.join("\n", paths)).apply();
        EmotionSavedPacks.notifyPanels();
    }

    private static void showAdded(int account, String path, boolean offerToSend) {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        if (offerToSend) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, "Sticker added", "Send to chat", 5000, () -> chooseChat(account, path)).show();
        } else {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, "Sticker added").show();
        }
    }

    // --- Send to chat ---

    private static void chooseChat(int account, String path) {
        BaseFragment current = LaunchActivity.getSafeLastFragment();
        if (current == null || current.getCurrentAccount() != account) {
            return;
        }
        Bundle args = new Bundle();
        args.putBoolean("onlySelect", true);
        args.putBoolean("canSelectTopics", true);
        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_FORWARD);
        args.putString("selectAlertString", LocaleController.getString(R.string.SendMessagesToText));
        args.putString("selectAlertStringGroup", LocaleController.getString(R.string.SendMessagesToGroupText));
        DialogsActivity dialogs = new DialogsActivity(args);
        dialogs.setDelegate((fragment, dids, message, param, notify, scheduleDate, topicsFragment) -> {
            for (MessagesStorage.TopicKey did : dids) {
                if (AlertsCreator.checkSlowMode(fragment.getParentActivity(), account, did.dialogId, false)) {
                    return false;
                }
            }
            AlertsCreator.ensurePaidMessagesMultiConfirmationTopicKeys(account, dids, 1, prices -> {
                if (topicsFragment != null) {
                    topicsFragment.removeSelfFromStack();
                }
                for (MessagesStorage.TopicKey did : dids) {
                    Long stars = prices.get(did.dialogId);
                    send(account, path, did, notify, scheduleDate, stars == null ? 0 : stars);
                }
                if (dids.size() == 1) {
                    openChat(fragment, account, dids.get(0));
                } else {
                    fragment.finishFragment();
                }
            });
            return true;
        });
        current.presentFragment(dialogs);
    }

    private static void send(int account, String path, MessagesStorage.TopicKey did, boolean notify, int scheduleDate, long stars) {
        AccountInstance accountInstance = AccountInstance.getInstance(account);
        MessageObject topicMessage = null;
        if (did.topicId != 0) {
            TLRPC.TL_forumTopic topic = accountInstance.getMessagesController().getTopicsController().findTopic(-did.dialogId, did.topicId);
            if (topic != null && topic.topicStartMessage != null) {
                topicMessage = new MessageObject(account, topic.topicStartMessage, false, false);
                topicMessage.isTopicMainMessage = true;
            }
        }
        EmotionStickers.warmEdgeForSend(path);
        SendMessagesHelper.prepareSendingVideoSticker(accountInstance, path, null, null, null, did.dialogId,
                topicMessage, topicMessage, null, null, null, 0, null, notify, scheduleDate, false, false, null, null, 0, 0, stars, 0, null);
    }

    private static void openChat(DialogsActivity dialogs, int account, MessagesStorage.TopicKey did) {
        Bundle args = new Bundle();
        args.putBoolean("scrollToTopOnResume", true);
        if (DialogObject.isEncryptedDialog(did.dialogId)) {
            args.putInt("enc_id", DialogObject.getEncryptedChatId(did.dialogId));
        } else if (DialogObject.isUserDialog(did.dialogId)) {
            args.putLong("user_id", did.dialogId);
        } else {
            args.putLong("chat_id", -did.dialogId);
        }
        if (!MessagesController.getInstance(account).checkCanOpenChat(args, dialogs)) {
            return;
        }
        ChatActivity chat = new ChatActivity(args);
        ForumUtilities.applyTopic(chat, did);
        dialogs.presentFragment(chat, true);
    }

    // --- Screen ---

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        updatePlaying();
        AndroidUtilities.cancelRunOnUIThread(tick);
        AndroidUtilities.runOnUIThread(tick);
    }

    @Override
    public void onPause() {
        super.onPause();
        resumed = false;
        AndroidUtilities.cancelRunOnUIThread(tick);
        updatePlaying();
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        destroyed = true;
        AndroidUtilities.cancelRunOnUIThread(tick);
        if (player != null) {
            player.releasePlayer(true);
            player = null;
        }
        if (trimView != null) {
            trimView.release();
        }
        if (!working) {
            deleteSharedCopy();
        }
    }

    private void deleteSharedCopy() {
        if (sharedUri != null) {
            deleteFile(path);
        }
    }

    private static void deleteFile(String path) {
        if (path != null) {
            new File(path).delete();
        }
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        // It would fight with dragging the film strip.
        return false;
    }

    @Override
    public boolean isLightStatusBar() {
        return false;
    }

    @Override
    public int getNavigationBarColor() {
        return 0xff000000;
    }
}
