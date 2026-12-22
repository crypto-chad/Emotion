package org.telegram.emotion;

import android.content.Intent;
import android.net.Uri;
import android.os.Parcelable;

import org.telegram.messenger.FileLog;

/**
 * The "Make sticker" entry in Android's share menu. It is a second name (activity-alias) for
 * LaunchActivity, so a shared video arrives there like any other share; the name it was opened by
 * is what tells the two apart.
 */
public final class EmotionShare {

    private static final String ALIAS = "org.telegram.emotion.MakeSticker";

    private EmotionShare() {
    }

    public static boolean isMakeSticker(Intent intent) {
        return intent != null && Intent.ACTION_SEND.equals(intent.getAction())
                && intent.getComponent() != null && ALIAS.equals(intent.getComponent().getClassName());
    }

    /** The shared video, or null if there isn't one. */
    public static Uri getVideo(Intent intent) {
        try {
            Parcelable stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            return stream instanceof Uri ? (Uri) stream : null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }
}
