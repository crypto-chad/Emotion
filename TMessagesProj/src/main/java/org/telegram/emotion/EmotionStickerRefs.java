package org.telegram.emotion;

import android.content.SharedPreferences;
import android.util.Base64;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Each account's own Telegram copy of our stickers, so a sticker can be sent at once, as a
 * document Telegram already has, with nothing to upload when it's tapped.
 *
 * Telegram only lets an account send a document it got itself (another account's reference is
 * refused with MEDIA_EMPTY), so every account uploads its own copy: the backend's small
 * compressed file, via messages.uploadMedia, which stores it without sending a message. That
 * happens in the background ("preparing"), after an upload and when the sticker panel shows a
 * sticker that isn't prepared yet. The result is kept per account, keyed by the sticker's hash.
 *
 * Telegram expires these references (refused after three days in testing; the exact limit isn't
 * known), so old ones are uploaded again in the background, and a refused send is retried with a
 * new one (renewForSend).
 *
 * Methods run on the UI thread unless noted.
 */
public final class EmotionStickerRefs {

    /** The backend compresses an upload a few seconds after it arrives; wait for that this long. */
    private static final int MAX_NOT_ON_BACKEND_ATTEMPTS = 12;
    private static final long NOT_ON_BACKEND_RETRY_MS = 10 * 1000;
    private static final long FAILURE_BACKOFF_MS = 5 * 60 * 1000;
    /** A copy older than this is uploaded again when the panel shows it, before it can expire. */
    private static final long RENEW_AFTER_MS = 20 * 60 * 60 * 1000;
    /** How long a refused send waits for a new copy before falling back to a normal upload. */
    private static final long RENEW_FOR_SEND_TIMEOUT_MS = 10 * 1000;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final HashMap<String, TLRPC.Document> loaded = new HashMap<>();
    private static final HashSet<String> preparing = new HashSet<>();
    private static final HashMap<String, Long> failedAt = new HashMap<>();
    private static final HashMap<String, String> lastErrors = new HashMap<>();
    private static final HashMap<String, ArrayList<Utilities.Callback<TLRPC.Document>>> waiters = new HashMap<>();

    private EmotionStickerRefs() {
    }

    private static String key(int account, String hash) {
        return account + "_" + hash;
    }

    private static SharedPreferences prefs(int account) {
        return ApplicationLoader.applicationContext.getSharedPreferences("emotion_sticker_refs_" + account, 0);
    }

    /** When each copy was made. Kept apart from prefs(), whose keys are all sticker hashes. */
    private static SharedPreferences times(int account) {
        return ApplicationLoader.applicationContext.getSharedPreferences("emotion_sticker_ref_times_" + account, 0);
    }

    private static boolean isOld(int account, String hash) {
        long age = System.currentTimeMillis() - times(account).getLong(hash, 0);
        return age < 0 || age > RENEW_AFTER_MS;
    }

    /** This account's own Telegram copy of the sticker, or null if it isn't prepared yet. Any thread. */
    public static TLRPC.Document get(int account, String hash) {
        if (hash == null) {
            return null;
        }
        synchronized (loaded) {
            TLRPC.Document cached = loaded.get(key(account, hash));
            if (cached != null) {
                return cached;
            }
        }
        String serialized = prefs(account).getString(hash, null);
        if (serialized == null) {
            return null;
        }
        try {
            SerializedData data = new SerializedData(Base64.decode(serialized, Base64.NO_WRAP));
            TLRPC.Document document = TLRPC.Document.TLdeserialize(data, data.readInt32(true), true);
            data.cleanup();
            synchronized (loaded) {
                loaded.put(key(account, hash), document);
            }
            return document;
        } catch (Exception e) {
            FileLog.e("EmotionStickerRefs: couldn't read the prepared copy of " + hash, e);
            prefs(account).edit().remove(hash).apply();
            return null;
        }
    }

    static void store(int account, String hash, TLRPC.Document document) {
        SerializedData data = new SerializedData(document.getObjectSize());
        document.serializeToStream(data);
        String serialized = Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP);
        data.cleanup();
        prefs(account).edit().putString(hash, serialized).apply();
        times(account).edit().putLong(hash, System.currentTimeMillis()).apply();
        synchronized (loaded) {
            loaded.put(key(account, hash), document);
        }
    }

    /**
     * Telegram refused a send of this document. Forgets any prepared copy it came from, so the
     * next tap uploads a new one instead of failing the same way. Any thread.
     */
    public static void onDocumentRefused(int account, TLRPC.InputDocument refused, String error) {
        SharedPreferences prefs = prefs(account);
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            TLRPC.Document document = get(account, entry.getKey());
            // The reference too, so a copy renewed while this send was under way is kept.
            if (document != null && document.id == refused.id && Arrays.equals(document.file_reference, refused.file_reference)) {
                FileLog.d("EmotionStickerRefs: Telegram refused the prepared copy of " + entry.getKey() + " (" + error + "), forgetting it");
                prefs.edit().remove(entry.getKey()).apply();
                synchronized (loaded) {
                    loaded.remove(key(account, entry.getKey()));
                }
                AndroidUtilities.runOnUIThread(() -> lastErrors.put(key(account, entry.getKey()), "refused on send: " + error));
            }
        }
    }

    /**
     * Telegram refused this sticker's copy on a send. Hands back a working one, uploading the small
     * backend file again if needed, or null if that fails or takes too long.
     */
    public static void renewForSend(int account, String hash, Utilities.Callback<TLRPC.Document> done) {
        // The refused copy is already forgotten, so one that is here was renewed meanwhile.
        TLRPC.Document current = get(account, hash);
        if (current != null) {
            done.run(current);
            return;
        }
        String key = key(account, hash);
        boolean[] finished = new boolean[1];
        Utilities.Callback<TLRPC.Document> once = document -> {
            if (!finished[0]) {
                finished[0] = true;
                done.run(document);
            }
        };
        ArrayList<Utilities.Callback<TLRPC.Document>> list = waiters.get(key);
        if (list == null) {
            waiters.put(key, list = new ArrayList<>());
        }
        list.add(once);
        AndroidUtilities.runOnUIThread(() -> once.run(null), RENEW_FOR_SEND_TIMEOUT_MS);
        if (preparing.add(key)) {
            download(account, hash, MAX_NOT_ON_BACKEND_ATTEMPTS);
        }
    }

    private static void notifyWaiters(String key, TLRPC.Document document) {
        ArrayList<Utilities.Callback<TLRPC.Document>> list = waiters.remove(key);
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                list.get(i).run(document);
            }
        }
    }

    /** Prepares this account's copy of each sticker that doesn't have one yet, or has an old one. */
    public static void ensurePrepared(int account, ArrayList<String> hashes) {
        for (int i = 0; i < hashes.size(); i++) {
            ensurePrepared(account, hashes.get(i));
        }
    }

    public static void ensurePrepared(int account, String hash) {
        if (hash == null || !UserConfig.getInstance(account).isClientActivated() || get(account, hash) != null && !isOld(account, hash)) {
            return;
        }
        String key = key(account, hash);
        Long failed = failedAt.get(key);
        if (preparing.contains(key) || failed != null && System.currentTimeMillis() - failed < FAILURE_BACKOFF_MS) {
            return;
        }
        preparing.add(key);
        download(account, hash, 1);
    }

    private static void download(int account, String hash, int attempt) {
        executor.execute(() -> {
            try {
                File file = EmotionStickers.getOrDownloadFile(hash);
                if (file == null) {
                    if (attempt < MAX_NOT_ON_BACKEND_ATTEMPTS) {
                        AndroidUtilities.runOnUIThread(() -> download(account, hash, attempt + 1), NOT_ON_BACKEND_RETRY_MS);
                    } else {
                        AndroidUtilities.runOnUIThread(() -> fail(account, hash, "not on the backend"));
                    }
                    return;
                }
                EmotionUploadApi.VideoMetadata metadata = EmotionUploadApi.readVideoMetadata(file);
                AndroidUtilities.runOnUIThread(() -> upload(account, hash, file, metadata));
            } catch (Exception e) {
                FileLog.e("EmotionStickerRefs: couldn't get " + hash + " from the backend", e);
                AndroidUtilities.runOnUIThread(() -> fail(account, hash, "download: " + e.getMessage()));
            }
        });
    }

    private static void upload(int account, String hash, File file, EmotionUploadApi.VideoMetadata metadata) {
        // A path of its own, so FileLoader doesn't take it for an upload already running.
        String path = file.getAbsolutePath();
        long start = System.currentTimeMillis();
        FileLoader.getInstance(account).uploadFile(path, inputFile -> {
            if (inputFile == null) {
                fail(account, hash, "file upload to Telegram failed");
                return;
            }
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.supports_streaming = true;
            video.w = metadata.width;
            video.h = metadata.height;
            video.duration = metadata.durationMs / 1000.0;

            TLRPC.TL_inputMediaUploadedDocument media = new TLRPC.TL_inputMediaUploadedDocument();
            media.file = inputFile;
            media.mime_type = "video/mp4";
            media.attributes.add(video);
            media.attributes.add(EmotionStickers.createFileNameAttribute(hash));

            TLRPC.TL_messages_uploadMedia req = new TLRPC.TL_messages_uploadMedia();
            req.peer = new TLRPC.TL_inputPeerSelf();
            req.media = media;
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (response instanceof TLRPC.TL_messageMediaDocument && ((TLRPC.TL_messageMediaDocument) response).document instanceof TLRPC.TL_document) {
                    TLRPC.Document document = ((TLRPC.TL_messageMediaDocument) response).document;
                    store(account, hash, document);
                    preparing.remove(key(account, hash));
                    failedAt.remove(key(account, hash));
                    lastErrors.remove(key(account, hash));
                    FileLog.d("EmotionStickerRefs: prepared " + hash + " in " + (System.currentTimeMillis() - start) + " ms, " + document.thumbs.size() + " thumbs");
                    notifyWaiters(key(account, hash), document);
                } else {
                    fail(account, hash, "uploadMedia: " + (error != null ? error.code + " " + error.text : String.valueOf(response)));
                }
            }));
        });
    }

    private static void fail(int account, String hash, String reason) {
        FileLog.e("EmotionStickerRefs: couldn't prepare " + hash + ": " + reason);
        String key = key(account, hash);
        preparing.remove(key);
        failedAt.put(key, System.currentTimeMillis());
        lastErrors.put(key, reason);
        notifyWaiters(key, null);
    }

    public static String getMenuTitle() {
        return org.telegram.messenger.BuildVars.DEBUG_VERSION ? "Emotion: prepared stickers" : null;
    }

    /** Debug menu: reports what's prepared on this account to its Saved Messages, and prepares the rest. */
    public static void runDebugReport(int account) {
        ArrayList<String> hashes = EmotionStickers.getAllUploadedHashes();
        String text = "Prepared stickers\n" + describe(account, hashes);
        ensurePrepared(account, hashes);
        EmotionTestLog.result("prepared", "DONE", text);
        android.widget.Toast.makeText(ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show();
        long selfDialogId = UserConfig.getInstance(account).getClientUserId();
        org.telegram.messenger.SendMessagesHelper.getInstance(account).sendMessage(org.telegram.messenger.SendMessagesHelper.SendMessageParams.of(text, selfDialogId, null, null, null, false, null, null, null, true, 0, null, false));
    }

    /** For the debug menu: what's prepared for these stickers on this account. */
    public static String describe(int account, ArrayList<String> hashes) {
        int prepared = 0;
        StringBuilder details = new StringBuilder();
        for (int i = 0; i < hashes.size(); i++) {
            String hash = hashes.get(i);
            TLRPC.Document document = get(account, hash);
            String key = key(account, hash);
            String state;
            if (document != null) {
                prepared++;
                state = "prepared, " + (document.size / 1024) + " KB, " + document.thumbs.size() + " thumbs";
            } else if (preparing.contains(key)) {
                state = "preparing";
            } else {
                String error = lastErrors.get(key);
                state = error != null ? "failed: " + error : "not prepared";
            }
            details.append('\n').append(hash.substring(0, 8)).append(": ").append(state);
        }
        return prepared + " of " + hashes.size() + " stickers prepared on this account" + details;
    }
}
