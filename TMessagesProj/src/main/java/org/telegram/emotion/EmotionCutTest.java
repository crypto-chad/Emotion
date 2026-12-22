package org.telegram.emotion;

import android.media.MediaExtractor;
import android.media.MediaFormat;

import org.telegram.messenger.Utilities;

import java.io.File;
import java.util.Locale;

/**
 * Debug test "cut": cuts a piece out of the middle of a sticker kept on this phone, the way the
 * trim screen does, and checks the length of its picture and sound. Nothing is uploaded, and the
 * new file is deleted.
 */
final class EmotionCutTest {

    private static final long START_MS = 700;
    private static final long END_MS = 1900;
    private static final long TOLERANCE_MS = 150;

    private EmotionCutTest() {
    }

    static void run(String test) {
        Utilities.globalQueue.postRunnable(() -> {
            String source = null;
            for (String hash : EmotionStickers.getAllUploadedHashes()) {
                String path = EmotionStickers.findUploadedPath(hash);
                // One with sound, so the cut's sound can be checked.
                if (path != null && trackMs(path, "video/") > END_MS && trackMs(path, "audio/") > END_MS) {
                    source = path;
                    break;
                }
            }
            if (source == null) {
                EmotionTestLog.result(test, "FAIL", "no sticker with sound longer than " + END_MS + " ms on this phone");
                return;
            }
            long began = System.currentTimeMillis();
            EmotionVideoCutter.cut(source, START_MS, END_MS, new EmotionVideoCutter.Callback() {
                @Override
                public void onSuccess(File file) {
                    long took = System.currentTimeMillis() - began;
                    Utilities.globalQueue.postRunnable(() -> check(test, file, took));
                }

                @Override
                public void onError(Exception error) {
                    EmotionTestLog.result(test, "FAIL", String.valueOf(error.getMessage()));
                }
            });
        });
    }

    private static void check(String test, File file, long took) {
        long wanted = END_MS - START_MS;
        long video = trackMs(file.getPath(), "video/");
        long audio = trackMs(file.getPath(), "audio/");
        String size = "?";
        try {
            EmotionUploadApi.VideoMetadata metadata = EmotionUploadApi.readVideoMetadata(file);
            size = metadata.width + "x" + metadata.height;
        } catch (Exception ignore) {
        }
        boolean ok = Math.abs(video - wanted) <= TOLERANCE_MS && Math.abs(audio - wanted) <= TOLERANCE_MS;
        EmotionTestLog.result(test, ok ? "PASS" : "FAIL", String.format(Locale.US,
                "wanted %d ms, video %d ms, sound %d ms, %s, %d KB, cut in %d ms", wanted, video, audio, size, file.length() / 1024, took));
        file.delete();
    }

    /** The time between a track's first and last sample, or -1 if the file has no such track. */
    private static long trackMs(String path, String mimePrefix) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(path);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith(mimePrefix)) {
                    continue;
                }
                extractor.selectTrack(i);
                long first = Long.MAX_VALUE;
                long last = -1;
                while (extractor.getSampleTime() >= 0) {
                    first = Math.min(first, extractor.getSampleTime());
                    last = Math.max(last, extractor.getSampleTime());
                    extractor.advance();
                }
                return last < 0 ? -1 : (last - first) / 1000;
            }
        } catch (Exception ignore) {
        } finally {
            extractor.release();
        }
        return -1;
    }
}
