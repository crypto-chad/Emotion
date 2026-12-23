package org.telegram.emotion;

import android.content.SharedPreferences;
import android.text.TextUtils;

import com.google.gson.Gson;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Other people's packs this account saved, so their stickers can be sent like the user's own.
 *
 * The saved list lives on emotion-backend (GET /api/me/packs) and a copy is kept per account for
 * offline use. Each saved sticker's small backend file is kept in app storage and registered under
 * its hash (EmotionStickers.rememberUploaded), so the sticker panel lists it like a local sticker
 * and the send path finds this account's prepared Telegram copy (EmotionStickerRefs) by that hash.
 * Saving prepares every sticker of the pack at once.
 *
 * Methods run on the UI thread unless noted.
 */
public final class EmotionSavedPacks {

    private static final String SAVED_DIR_NAME = "emotion_saved_stickers";
    private static final long REFRESH_INTERVAL_MS = 10 * 60 * 1000;

    private static final Gson gson = new Gson();
    private static final ExecutorService fileExecutor = Executors.newSingleThreadExecutor();
    private static final long[] lastRefresh = new long[UserConfig.MAX_ACCOUNT_COUNT];
    private static final ArrayList<WeakReference<Runnable>> listeners = new ArrayList<>();

    public static class Sticker {
        public String hash;
        public Integer width;
        public Integer height;
        public long durationMs;
        public Long size;
    }

    public static class Pack {
        public String id;
        public String title;
        public String status;
        public boolean isPublic;
        public String creatorName;
        public boolean isOwn;
        public boolean isSaved;
        public boolean canSave;
        public Sticker[] stickers;

        public int stickerCount() {
            return stickers != null ? stickers.length : 0;
        }

        public long totalBytes() {
            long total = 0;
            if (stickers != null) {
                for (Sticker sticker : stickers) {
                    total += sticker.size != null ? sticker.size : 0;
                }
            }
            return total;
        }
    }

    private static class PackList {
        Pack[] packs;
    }

    private static class StickerLookup {
        String packId;
    }

    /** An HTTP answer other than 2xx; the status lets callers tell "not found" from a failure. */
    public static class HttpException extends IOException {
        public final int status;

        HttpException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private EmotionSavedPacks() {
    }

    // --- Backend calls ---

    /** The pack a sticker belongs to, with its stickers and whether this account saved it. */
    public static void loadPackOfSticker(int account, String hash, EmotionPacksApi.Callback<Pack> callback) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        run(callback, () -> {
            StickerLookup lookup = gson.fromJson(send("GET", "/api/stickers/" + hash, userId), StickerLookup.class);
            if (lookup == null || lookup.packId == null) {
                throw new IOException("Malformed sticker lookup");
            }
            return parsePack(send("GET", "/api/packs/" + lookup.packId, userId));
        });
    }

    /** Saves the pack on the backend, then keeps and prepares all of its stickers on this account. */
    public static void save(int account, String packId, EmotionPacksApi.Callback<Pack> callback) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        run(new EmotionPacksApi.Callback<Pack>() {
            @Override
            public void onSuccess(Pack pack) {
                ArrayList<Pack> saved = getSaved(account);
                removeById(saved, pack.id);
                saved.add(0, pack);
                store(account, saved);
                syncFiles(account, null);
                callback.onSuccess(pack);
            }

            @Override
            public void onError(Exception error) {
                callback.onError(error);
            }
        }, () -> parsePack(send("POST", "/api/packs/" + packId + "/save", userId)));
    }

    public static void unsave(int account, String packId, EmotionPacksApi.Callback<Void> callback) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        run(new EmotionPacksApi.Callback<Void>() {
            @Override
            public void onSuccess(Void result) {
                ArrayList<Pack> saved = getSaved(account);
                removeById(saved, packId);
                store(account, saved);
                notifyChanged();
                callback.onSuccess(null);
            }

            @Override
            public void onError(Exception error) {
                callback.onError(error);
            }
        }, () -> {
            send("DELETE", "/api/packs/" + packId + "/save", userId);
            return null;
        });
    }

    /**
     * Brings the local copy of the saved list up to date with the backend, at most every few
     * minutes, and fetches stickers that aren't kept yet. Called when the sticker panel opens.
     */
    public static void refreshIfStale(int account) {
        if (!UserConfig.getInstance(account).isClientActivated()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastRefresh[account] < REFRESH_INTERVAL_MS) {
            return;
        }
        lastRefresh[account] = now;
        refresh(account, null);
    }

    /**
     * Fetches the saved list now. {@code done} (may be null) gets null once the files are synced,
     * or the error if the list couldn't be fetched, in which case the local list is kept.
     */
    public static void refresh(int account, Utilities.Callback<Exception> done) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        run(new EmotionPacksApi.Callback<ArrayList<Pack>>() {
            @Override
            public void onSuccess(ArrayList<Pack> saved) {
                store(account, saved);
                notifyChanged();
                syncFiles(account, done == null ? null : () -> done.run(null));
            }

            @Override
            public void onError(Exception error) {
                // Keep the local list; the next panel opening after the interval tries again.
                FileLog.e("EmotionSavedPacks: refresh failed", error);
                if (done != null) {
                    done.run(error);
                }
            }
        }, () -> {
            PackList list = gson.fromJson(send("GET", "/api/me/packs", userId), PackList.class);
            ArrayList<Pack> saved = new ArrayList<>();
            ArrayList<Pack> own = new ArrayList<>();
            if (list != null && list.packs != null) {
                for (Pack pack : list.packs) {
                    if (pack == null || pack.id == null) {
                        continue;
                    }
                    if (pack.isOwn) {
                        own.add(pack);
                    } else if (pack.isSaved) {
                        saved.add(pack);
                    }
                }
            }
            AndroidUtilities.runOnUIThread(() -> storeOwn(account, own));
            return saved;
        });
    }

    /** A pack by someone else, with its stickers, for the pack sheet. */
    public static void loadPack(int account, String packId, EmotionPacksApi.Callback<Pack> callback) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        run(callback, () -> parsePack(send("GET", "/api/packs/" + packId, userId)));
    }

    // --- Browsing ---

    /** A pack in the browse list: its first few stickers only. */
    public static class BrowsePack {
        public String id;
        public String title;
        public String creatorName;
        public int stickerCount;
        public int saveCount;
        public boolean isSaved;
        public Sticker[] previews;
    }

    public static class BrowsePage {
        public BrowsePack[] packs;
        /** Where the next page starts, or null on the last page. */
        public Integer nextOffset;
    }

    /** A page of approved packs by other people, most saved first; {@code query} (may be empty) filters by title. */
    public static void browse(int account, String query, int offset, EmotionPacksApi.Callback<BrowsePage> callback) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        String q = query == null ? "" : query.trim();
        run(callback, () -> {
            String path = "/api/packs/browse?offset=" + offset + (q.isEmpty() ? "" : "&q=" + java.net.URLEncoder.encode(q, "UTF-8"));
            BrowsePage page = gson.fromJson(send("GET", path, userId), BrowsePage.class);
            if (page == null) {
                page = new BrowsePage();
            }
            if (page.packs == null) {
                page.packs = new BrowsePack[0];
            }
            return page;
        });
    }

    // --- The user's own packs ---

    /**
     * Remembers the user's own packs and their titles, from the backend list or the pack picker.
     * A pack's stickers, when given, also say which pack each sticker belongs to.
     */
    public static void storeOwn(int account, java.util.List<Pack> own) {
        PackList list = new PackList();
        list.packs = own.toArray(new Pack[0]);
        SharedPreferences.Editor editor = prefs(account).edit().putString("own", gson.toJson(list));
        com.google.gson.JsonObject map = ownStickerMap(account);
        for (Pack pack : own) {
            if (pack.stickers != null) {
                for (Sticker sticker : pack.stickers) {
                    if (sticker.hash != null) {
                        map.addProperty(sticker.hash, pack.id);
                    }
                }
            }
        }
        editor.putString("own_stickers", map.toString()).apply();
        notifyChanged();
    }

    /** Remembers the titles of the user's own packs, as the pack picker lists them, keeping known stickers. */
    public static void storeOwnTitles(int account, java.util.List<EmotionPacksApi.Pack> packs) {
        ArrayList<Pack> known = getOwn(account);
        ArrayList<Pack> own = new ArrayList<>();
        for (EmotionPacksApi.Pack summary : packs) {
            if (summary == null || summary.id == null) {
                continue;
            }
            Pack pack = null;
            for (Pack old : known) {
                if (old.id.equals(summary.id)) {
                    pack = old;
                }
            }
            if (pack == null) {
                pack = new Pack();
                pack.id = summary.id;
                pack.isOwn = true;
            }
            pack.title = summary.title;
            pack.status = summary.status;
            pack.isPublic = summary.isPublic;
            own.add(pack);
        }
        storeOwn(account, own);
    }

    /** Remembers a pack the user just created, first among their own. */
    public static void addOwnPack(int account, EmotionPacksApi.Pack created) {
        if (created == null || created.id == null) {
            return;
        }
        ArrayList<Pack> own = getOwn(account);
        for (int i = own.size() - 1; i >= 0; i--) {
            if (own.get(i).id.equals(created.id)) {
                own.remove(i);
            }
        }
        Pack pack = new Pack();
        pack.id = created.id;
        pack.title = created.title;
        pack.status = created.status;
        pack.isPublic = created.isPublic;
        pack.isOwn = true;
        own.add(0, pack);
        storeOwn(account, own);
    }

    /** Remembers which of the user's packs an uploaded sticker went into, so the panel files it there at once. */
    public static void rememberOwnSticker(int account, String hash, String packId) {
        if (account < 0 || hash == null || packId == null) {
            return;
        }
        com.google.gson.JsonObject map = ownStickerMap(account);
        map.addProperty(hash, packId);
        prefs(account).edit().putString("own_stickers", map.toString()).apply();
    }

    /** Panel files already hashed by matchUnknownFile in this run of the app. */
    private static final HashSet<String> checkedFiles = new HashSet<>();

    /**
     * Stickers uploaded before the app recorded which file has which hash have no hash on the
     * phone, so they can't be filed under their pack. Hashes such a file once, off the UI thread,
     * and records it if the hash is one of the user's own pack stickers.
     */
    private static void matchUnknownFile(int account, String path, com.google.gson.JsonObject ownStickers) {
        // Checked again once more of the user's stickers are known, such as after a refresh.
        if (path == null || ownStickers.size() == 0 || !checkedFiles.add(path + "|" + ownStickers.size())) {
            return;
        }
        HashSet<String> known = new HashSet<>(ownStickers.keySet());
        fileExecutor.execute(() -> {
            try {
                File file = new File(path);
                if (!file.isFile()) {
                    return;
                }
                String hash = EmotionStickers.sha256Hex(file);
                if (known.contains(hash)) {
                    EmotionStickers.rememberUploaded(path, hash);
                    AndroidUtilities.runOnUIThread(() -> {
                        EmotionStickerRefs.ensurePrepared(account, hash);
                        notifyChanged();
                    });
                }
            } catch (Exception e) {
                FileLog.e("EmotionSavedPacks: couldn't hash " + path, e);
            }
        });
    }

    private static ArrayList<Pack> getOwn(int account) {
        ArrayList<Pack> result = new ArrayList<>();
        String json = prefs(account).getString("own", null);
        if (json != null) {
            try {
                PackList list = gson.fromJson(json, PackList.class);
                if (list != null && list.packs != null) {
                    for (Pack pack : list.packs) {
                        if (pack != null && pack.id != null) {
                            result.add(pack);
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e("EmotionSavedPacks: couldn't read the own packs", e);
            }
        }
        return result;
    }

    private static com.google.gson.JsonObject ownStickerMap(int account) {
        try {
            com.google.gson.JsonObject map = gson.fromJson(prefs(account).getString("own_stickers", "{}"), com.google.gson.JsonObject.class);
            if (map != null) {
                return map;
            }
        } catch (Exception e) {
            FileLog.e("EmotionSavedPacks: couldn't read the own sticker map", e);
        }
        return new com.google.gson.JsonObject();
    }

    /**
     * Files the user's own panel stickers under their packs, in the backend's pack order (newest
     * activity first) and the panel's sticker order. Stickers whose pack isn't known stay in
     * {@code localPaths}, which this method trims down to them. Packs with no sticker here are left out.
     */
    public static ArrayList<PackPaths> takeOwnPackPaths(int account, ArrayList<String> localPaths) {
        ArrayList<PackPaths> result = new ArrayList<>();
        ArrayList<Pack> own = getOwn(account);
        if (own.isEmpty() || localPaths.isEmpty()) {
            return result;
        }
        com.google.gson.JsonObject map = ownStickerMap(account);
        java.util.HashMap<String, PackPaths> byId = new java.util.HashMap<>();
        for (Pack pack : own) {
            if (!TextUtils.isEmpty(pack.title)) {
                PackPaths entry = new PackPaths(pack);
                byId.put(pack.id, entry);
                result.add(entry);
            }
        }
        for (int i = 0; i < localPaths.size(); i++) {
            String path = localPaths.get(i);
            String hash = EmotionStickers.getUploadedHash(path);
            if (hash == null) {
                matchUnknownFile(account, path, map);
            }
            com.google.gson.JsonElement packId = hash != null ? map.get(hash) : null;
            PackPaths entry = packId != null && packId.isJsonPrimitive() ? byId.get(packId.getAsString()) : null;
            if (entry != null) {
                entry.paths.add(path);
                localPaths.remove(i);
                i--;
            }
        }
        for (int i = result.size() - 1; i >= 0; i--) {
            if (result.get(i).paths.isEmpty()) {
                result.remove(i);
            }
        }
        return result;
    }

    // --- Local state ---

    /** The saved packs as last seen, newest first. */
    public static ArrayList<Pack> getSaved(int account) {
        String json = prefs(account).getString("packs", null);
        ArrayList<Pack> result = new ArrayList<>();
        if (json != null) {
            try {
                PackList list = gson.fromJson(json, PackList.class);
                if (list != null && list.packs != null) {
                    for (Pack pack : list.packs) {
                        if (pack != null && pack.id != null) {
                            result.add(pack);
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e("EmotionSavedPacks: couldn't read the saved list", e);
            }
        }
        return result;
    }

    public static boolean isSaved(int account, String packId) {
        for (Pack pack : getSaved(account)) {
            if (pack.id.equals(packId)) {
                return true;
            }
        }
        return false;
    }

    /** A saved pack and the files of its stickers already kept on this phone, in pack order. */
    public static class PackPaths {
        public final Pack pack;
        public final ArrayList<String> paths = new ArrayList<>();

        PackPaths(Pack pack) {
            this.pack = pack;
        }
    }

    /** The saved packs, newest first, each with its kept sticker files. Packs with none kept yet are left out. */
    public static ArrayList<PackPaths> getPackPaths(int account) {
        ArrayList<PackPaths> result = new ArrayList<>();
        File dir = savedDir();
        if (dir == null) {
            return result;
        }
        for (Pack pack : getSaved(account)) {
            if (pack.stickers == null) {
                continue;
            }
            PackPaths entry = new PackPaths(pack);
            for (Sticker sticker : pack.stickers) {
                File file = new File(dir, sticker.hash + ".mp4");
                if (file.length() > 0 && !entry.paths.contains(file.getAbsolutePath())) {
                    entry.paths.add(file.getAbsolutePath());
                }
            }
            if (!entry.paths.isEmpty()) {
                result.add(entry);
            }
        }
        return result;
    }

    /** The saved pack a panel sticker file came from, or null if it's not from a saved pack. */
    public static Pack getPackOfPath(int account, String path) {
        String hash = EmotionStickers.getUploadedHash(path);
        if (hash == null || path == null || !path.startsWith(savedDirPath())) {
            return null;
        }
        for (Pack pack : getSaved(account)) {
            if (pack.stickers == null) {
                continue;
            }
            for (Sticker sticker : pack.stickers) {
                if (hash.equals(sticker.hash)) {
                    return pack;
                }
            }
        }
        return null;
    }

    /** Called with no arguments, on the UI thread, whenever the saved stickers change. Held weakly. */
    public static void addListener(Runnable listener) {
        listeners.add(new WeakReference<>(listener));
    }

    /** Has open sticker panels show their stickers again, also after the user's own ones changed. */
    static void notifyPanels() {
        notifyChanged();
    }

    private static void notifyChanged() {
        for (int i = listeners.size() - 1; i >= 0; i--) {
            Runnable listener = listeners.get(i).get();
            if (listener == null) {
                listeners.remove(i);
            } else {
                listener.run();
            }
        }
    }

    private static void store(int account, ArrayList<Pack> saved) {
        PackList list = new PackList();
        list.packs = saved.toArray(new Pack[0]);
        prefs(account).edit().putString("packs", gson.toJson(list)).apply();
    }

    private static void removeById(ArrayList<Pack> packs, String packId) {
        for (int i = packs.size() - 1; i >= 0; i--) {
            if (packs.get(i).id.equals(packId)) {
                packs.remove(i);
            }
        }
    }

    private static SharedPreferences prefs(int account) {
        return ApplicationLoader.applicationContext.getSharedPreferences("emotion_saved_packs_" + account, 0);
    }

    // --- Sticker files ---

    private static File savedDir() {
        File dir = new File(ApplicationLoader.applicationContext.getFilesDir(), SAVED_DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return null;
        }
        return dir;
    }

    private static String savedDirPath() {
        return new File(ApplicationLoader.applicationContext.getFilesDir(), SAVED_DIR_NAME).getAbsolutePath();
    }

    /**
     * Keeps a file for every sticker of this account's saved packs and prepares this account's
     * Telegram copy of each. Files no saved pack of any account needs any more are deleted.
     */
    private static void syncFiles(int account, Runnable done) {
        ArrayList<String> wanted = new ArrayList<>();
        for (Pack pack : getSaved(account)) {
            if (pack.stickers != null) {
                for (Sticker sticker : pack.stickers) {
                    if (sticker.hash != null && sticker.hash.matches("[0-9a-f]{64}") && !wanted.contains(sticker.hash)) {
                        wanted.add(sticker.hash);
                    }
                }
            }
        }
        HashSet<String> keep = new HashSet<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                for (Pack pack : getSaved(a)) {
                    if (pack.stickers != null) {
                        for (Sticker sticker : pack.stickers) {
                            keep.add(sticker.hash + ".mp4");
                        }
                    }
                }
            }
        }
        fileExecutor.execute(() -> {
            File dir = savedDir();
            if (dir == null) {
                return;
            }
            File[] existing = dir.listFiles();
            if (existing != null) {
                for (File file : existing) {
                    if (!keep.contains(file.getName())) {
                        file.delete();
                    }
                }
            }
            boolean changed = false;
            for (String hash : wanted) {
                File target = new File(dir, hash + ".mp4");
                if (target.length() == 0) {
                    try {
                        File source = EmotionStickers.getOrDownloadFile(hash);
                        if (source == null) {
                            FileLog.e("EmotionSavedPacks: " + hash + " is not on the backend");
                            continue;
                        }
                        copy(source, target);
                        changed = true;
                    } catch (Exception e) {
                        FileLog.e("EmotionSavedPacks: couldn't keep " + hash, e);
                        target.delete();
                        continue;
                    }
                }
                String path = target.getAbsolutePath();
                if (!hash.equals(EmotionStickers.getUploadedHash(path))) {
                    EmotionStickers.rememberUploaded(path, hash);
                }
            }
            boolean notify = changed;
            AndroidUtilities.runOnUIThread(() -> {
                EmotionStickerRefs.ensurePrepared(account, wanted);
                if (notify) {
                    notifyChanged();
                }
                if (done != null) {
                    done.run();
                }
            });
        });
    }

    /**
     * Debug test "savedpacks": fetches the saved list now, then reports each saved pack with how
     * many of its stickers are kept on the phone and prepared on this account. Preparing runs in
     * the background, so the report is repeated until everything is prepared or time runs out.
     */
    public static void runDebugTest(int account) {
        refresh(account, error -> {
            if (error != null) {
                EmotionTestLog.result("savedpacks", "FAIL", "couldn't fetch the saved list: " + error.getMessage());
                return;
            }
            reportWhenPrepared(account, 0);
        });
    }

    /**
     * Debug test "browse": fetches the first page of the browse list, then reports how the
     * account's own panel stickers are split into its packs after a fresh saved-list refresh.
     * PASS once the browse list answered.
     */
    public static void runBrowseTest(int account) {
        browse(account, "", 0, new EmotionPacksApi.Callback<BrowsePage>() {
            @Override
            public void onSuccess(BrowsePage page) {
                StringBuilder text = new StringBuilder();
                text.append(page.packs.length).append(" packs on the first page, more: ").append(page.nextOffset != null);
                for (BrowsePack pack : page.packs) {
                    text.append('\n').append(pack.title).append(": ").append(pack.stickerCount).append(" stickers, ")
                            .append(pack.saveCount).append(" saves, ").append(pack.previews != null ? pack.previews.length : 0).append(" previews")
                            .append(pack.isSaved ? ", saved" : "");
                }
                refresh(account, error -> {
                    ArrayList<String> paths = new ArrayList<>();
                    String value = org.telegram.messenger.MessagesController.getEmojiSettings(account).getString("local_video_stickers_paths", "");
                    for (String path : value.split("\\n")) {
                        if (!TextUtils.isEmpty(path)) {
                            paths.add(path);
                        }
                    }
                    int total = paths.size();
                    ArrayList<PackPaths> own = takeOwnPackPaths(account, paths);
                    text.append("\nown panel stickers: ").append(total).append(", not in a known pack: ").append(paths.size());
                    for (PackPaths entry : own) {
                        text.append('\n').append("own pack ").append(entry.pack.title).append(": ").append(entry.paths.size());
                    }
                    if (error != null) {
                        text.append("\n(saved list refresh failed: ").append(error.getMessage()).append(')');
                    }
                    EmotionTestLog.result("browse", "PASS", text.toString());
                });
            }

            @Override
            public void onError(Exception error) {
                EmotionTestLog.result("browse", "FAIL", "browse request failed: " + error.getMessage());
            }
        });
    }

    private static void reportWhenPrepared(int account, int attempt) {
        ArrayList<Pack> saved = getSaved(account);
        File dir = savedDir();
        int total = 0;
        int kept = 0;
        int prepared = 0;
        StringBuilder details = new StringBuilder();
        for (Pack pack : saved) {
            int packKept = 0;
            int packPrepared = 0;
            int count = pack.stickerCount();
            for (int i = 0; i < count; i++) {
                String hash = pack.stickers[i].hash;
                if (dir != null && new File(dir, hash + ".mp4").length() > 0) {
                    packKept++;
                }
                if (EmotionStickerRefs.get(account, hash) != null) {
                    packPrepared++;
                }
            }
            total += count;
            kept += packKept;
            prepared += packPrepared;
            details.append('\n').append(pack.title).append(" (").append(pack.status).append("): ")
                    .append(count).append(" stickers, ").append(packKept).append(" kept, ").append(packPrepared).append(" prepared");
        }
        boolean complete = kept == total && prepared == total;
        if (!complete && attempt < 5) {
            AndroidUtilities.runOnUIThread(() -> reportWhenPrepared(account, attempt + 1), 4000);
            return;
        }
        String text = saved.size() + " saved packs, " + total + " stickers, " + kept + " kept, " + prepared + " prepared"
                + ", panel shows " + getPackPaths(account).size() + " pack tabs" + details;
        EmotionTestLog.result("savedpacks", complete ? "PASS" : "FAIL", text);
    }

    private static void copy(File source, File target) throws IOException {
        File temp = new File(target.getPath() + ".tmp");
        try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(temp)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
        if (!temp.renameTo(target)) {
            temp.delete();
            throw new IOException("Could not store " + target.getName());
        }
    }

    // --- Plumbing ---

    private interface Request<T> {
        T run() throws Exception;
    }

    private static <T> void run(EmotionPacksApi.Callback<T> callback, Request<T> request) {
        Utilities.globalQueue.postRunnable(() -> {
            try {
                T result = request.run();
                AndroidUtilities.runOnUIThread(() -> callback.onSuccess(result));
            } catch (Exception e) {
                FileLog.e("EmotionSavedPacks: request failed", e);
                AndroidUtilities.runOnUIThread(() -> callback.onError(e));
            }
        });
    }

    private static String send(String method, String path, long userId) throws IOException {
        try {
            return EmotionPacksApi.send(method, path, null, userId);
        } catch (IOException e) {
            // EmotionPacksApi reports "Request failed (<status>): <body>".
            String message = e.getMessage();
            if (message != null && message.startsWith("Request failed (")) {
                int end = message.indexOf(')');
                try {
                    int status = Integer.parseInt(message.substring("Request failed (".length(), end));
                    throw new HttpException(status, errorText(message.substring(Math.min(message.length(), end + 3))));
                } catch (NumberFormatException ignored) {
                }
            }
            throw e;
        }
    }

    /** The backend's {"error": "..."} text, or the raw body. */
    private static String errorText(String body) {
        try {
            com.google.gson.JsonObject object = gson.fromJson(body, com.google.gson.JsonObject.class);
            if (object != null && object.has("error")) {
                return object.get("error").getAsString();
            }
        } catch (Exception ignored) {
        }
        return TextUtils.isEmpty(body) ? "Request failed" : body;
    }

    private static Pack parsePack(String json) throws IOException {
        Pack pack = gson.fromJson(json, Pack.class);
        if (pack == null || pack.id == null) {
            throw new IOException("Malformed pack: " + json);
        }
        return pack;
    }
}
