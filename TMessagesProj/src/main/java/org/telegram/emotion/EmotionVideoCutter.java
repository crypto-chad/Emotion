package org.telegram.emotion;

import android.media.MediaMetadataRetriever;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.VideoEditedInfo;
import org.telegram.messenger.video.MediaCodecVideoConvertor;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/**
 * Cuts a piece out of a video and saves it as a small mp4 of its own, using Telegram's converter.
 * The result is kept in the app's private storage, so the sticker survives the original being
 * deleted from the gallery.
 */
final class EmotionVideoCutter {

    /** The backend shrinks stickers to 512 px; a little more than that keeps its second pass sharp. */
    private static final int MAX_EDGE_PX = 720;
    private static final int BITRATE = 2500 * 1000;
    private static final int FRAMERATE = 30;
    /**
     * Any volume other than 1 makes the converter re-encode the sound, which cuts it at the exact
     * start. Copying it instead (what it does at 1) starts at the previous video key frame, up to
     * several seconds early. The difference in loudness can't be heard.
     */
    private static final float REENCODE_VOLUME = 0.998f;
    private static final String DIR_NAME = "emotion_own_stickers";

    interface Callback {
        void onSuccess(File file);
        void onError(Exception error);
    }

    private EmotionVideoCutter() {
    }

    /** Calls back on the UI thread. */
    static void cut(String sourcePath, long startMs, long endMs, Callback callback) {
        // A plain thread: the converter waits for frames that are announced on the thread's own
        // looper if it has one, so on a looper thread (a DispatchQueue) it would wait for itself.
        new Thread(() -> {
            try {
                File file = cutNow(sourcePath, startMs, endMs);
                AndroidUtilities.runOnUIThread(() -> callback.onSuccess(file));
            } catch (Exception e) {
                FileLog.e("EmotionVideoCutter: couldn't cut the video", e);
                AndroidUtilities.runOnUIThread(() -> callback.onError(e));
            }
        }, "EmotionVideoCutter").start();
    }

    private static File cutNow(String sourcePath, long startMs, long endMs) throws IOException {
        int width;
        int height;
        int rotation;
        int bitrate;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(sourcePath);
            width = readInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            height = readInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            rotation = readInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            bitrate = readInt(retriever, MediaMetadataRetriever.METADATA_KEY_BITRATE);
        } catch (RuntimeException e) {
            throw new IOException("can't read this video", e);
        } finally {
            try {
                retriever.release();
            } catch (Exception ignore) {
            }
        }
        if (width <= 0 || height <= 0 || endMs <= startMs) {
            throw new IOException("can't read this video");
        }

        float scale = Math.min(1f, MAX_EDGE_PX / (float) Math.max(width, height));
        int resultWidth = Math.max(2, Math.round(width * scale / 2) * 2);
        int resultHeight = Math.max(2, Math.round(height * scale / 2) * 2);
        if (rotation == 90 || rotation == 270) {
            int swap = resultWidth;
            resultWidth = resultHeight;
            resultHeight = swap;
        }

        File dir = new File(ApplicationLoader.applicationContext.getFilesDir(), DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("no space for the sticker");
        }
        File result = new File(dir, UUID.randomUUID() + ".mp4");

        VideoEditedInfo info = new VideoEditedInfo();
        info.volume = REENCODE_VOLUME;
        long startUs = startMs * 1000;
        long endUs = endMs * 1000;
        MediaCodecVideoConvertor.ConvertVideoParams params = MediaCodecVideoConvertor.ConvertVideoParams.of(
                sourcePath, result, rotation, false, width, height, resultWidth, resultHeight,
                FRAMERATE, BITRATE, bitrate, startUs, endUs, -1, true, endUs - startUs,
                new MediaController.VideoConvertorListener() {
                    @Override
                    public boolean checkConversionCanceled() {
                        return false;
                    }

                    @Override
                    public void didWriteData(long availableSize, float progress) {
                    }
                }, info);
        boolean error = new MediaCodecVideoConvertor().convertVideo(params);
        if (error || result.length() == 0) {
            result.delete();
            throw new IOException("this phone couldn't convert the video");
        }
        return result;
    }

    private static int readInt(MediaMetadataRetriever retriever, int key) {
        String value = retriever.extractMetadata(key);
        try {
            return value == null ? 0 : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
