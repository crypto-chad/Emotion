package org.telegram.emotion;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.util.TypedValue;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "View pack" on a received sound sticker: shows the pack it belongs to, with a preview of every
 * sticker, and lets the user save it (approved packs only) or remove it from their saved packs.
 */
public final class EmotionPackSheet {

    private static final int COLUMNS = 4;
    private static final ExecutorService previewExecutor = Executors.newFixedThreadPool(2);

    private EmotionPackSheet() {
    }

    /** Opens a pack from the browse list. {@code onChanged} (may be null) runs after the pack is saved or removed. */
    public static void showById(BaseFragment fragment, String packId, Runnable onChanged) {
        if (fragment == null || fragment.getParentActivity() == null || packId == null) {
            return;
        }
        int account = fragment.getCurrentAccount();
        AlertDialog progress = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        progress.showDelayed(300);
        EmotionSavedPacks.loadPack(account, packId, new EmotionPacksApi.Callback<EmotionSavedPacks.Pack>() {
            @Override
            public void onSuccess(EmotionSavedPacks.Pack pack) {
                dismissQuietly(progress);
                if (fragment.getParentActivity() != null) {
                    showPack(fragment, account, pack, onChanged);
                }
            }

            @Override
            public void onError(Exception error) {
                dismissQuietly(progress);
                if (fragment.getParentActivity() != null) {
                    BulletinFactory.of(fragment).createErrorBulletin("Couldn't load the pack: " + error.getMessage()).show();
                }
            }
        });
    }

    public static void show(BaseFragment fragment, String hash) {
        if (fragment == null || fragment.getParentActivity() == null || hash == null) {
            return;
        }
        int account = fragment.getCurrentAccount();
        AlertDialog progress = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        progress.showDelayed(300);

        EmotionSavedPacks.loadPackOfSticker(account, hash, new EmotionPacksApi.Callback<EmotionSavedPacks.Pack>() {
            @Override
            public void onSuccess(EmotionSavedPacks.Pack pack) {
                dismissQuietly(progress);
                if (fragment.getParentActivity() != null) {
                    showPack(fragment, account, pack, null);
                }
            }

            @Override
            public void onError(Exception error) {
                dismissQuietly(progress);
                if (fragment.getParentActivity() == null) {
                    return;
                }
                String text = error instanceof EmotionSavedPacks.HttpException && ((EmotionSavedPacks.HttpException) error).status == 404
                        ? "This sticker isn't in a pack you can view"
                        : "Couldn't load the pack: " + error.getMessage();
                BulletinFactory.of(fragment).createErrorBulletin(text).show();
            }
        });
    }

    private static void showPack(BaseFragment fragment, int account, EmotionSavedPacks.Pack pack, Runnable onChanged) {
        Context context = fragment.getParentActivity();

        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);

        TextView info = new TextView(context);
        info.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        info.setTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        info.setText(describe(pack));
        layout.addView(info, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 4, 24, 8));

        GridLayout grid = new GridLayout(context);
        grid.setColumnCount(COLUMNS);
        int cell = dp(68);
        if (pack.stickers != null) {
            for (EmotionSavedPacks.Sticker sticker : pack.stickers) {
                BackupImageView image = new BackupImageView(context);
                image.setRoundRadius(dp(8));
                image.setImageDrawable(Theme.chat_attachEmptyDrawable);
                FrameLayout frame = new FrameLayout(context);
                frame.addView(image, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, 0, 2, 2, 2, 2));
                GridLayout.LayoutParams params = new GridLayout.LayoutParams();
                params.width = cell;
                params.height = cell;
                grid.addView(frame, params);
                loadPreview(image, sticker.hash);
            }
        }
        ScrollView scroll = new ScrollView(context);
        FrameLayout gridHolder = new FrameLayout(context);
        gridHolder.addView(grid, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, android.view.Gravity.CENTER_HORIZONTAL));
        scroll.addView(gridHolder);
        layout.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, Math.min(4, rows(pack)) * 68 + 8, 16, 0, 16, 0));

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(pack.title);
        builder.setView(layout);
        builder.setNegativeButton(LocaleController.getString(R.string.Close), null);
        boolean saved = pack.isSaved || EmotionSavedPacks.isSaved(account, pack.id);
        if (!pack.isOwn && saved) {
            builder.setPositiveButton("Remove pack", (dialog, which) -> EmotionSavedPacks.unsave(account, pack.id, new EmotionPacksApi.Callback<Void>() {
                @Override
                public void onSuccess(Void result) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.done, "Removed " + pack.title).show();
                    if (onChanged != null) {
                        onChanged.run();
                    }
                }

                @Override
                public void onError(Exception error) {
                    BulletinFactory.of(fragment).createErrorBulletin("Couldn't remove the pack: " + error.getMessage()).show();
                }
            }));
        } else if (pack.canSave && pack.stickerCount() > 0) {
            builder.setPositiveButton("Save pack", (dialog, which) -> EmotionSavedPacks.save(account, pack.id, new EmotionPacksApi.Callback<EmotionSavedPacks.Pack>() {
                @Override
                public void onSuccess(EmotionSavedPacks.Pack result) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.done, "Saved " + result.title + ". Its stickers are in your sound sticker panel.").show();
                    if (onChanged != null) {
                        onChanged.run();
                    }
                }

                @Override
                public void onError(Exception error) {
                    BulletinFactory.of(fragment).createErrorBulletin("Couldn't save the pack: " + error.getMessage()).show();
                }
            }));
        }
        if (onChanged != null) {
            // Opened from the browse list: stack on top of it, so closing the pack goes back there.
            // (showDialog would close the list first.)
            builder.show();
        } else {
            fragment.showDialog(builder.create());
        }
    }

    private static String describe(EmotionSavedPacks.Pack pack) {
        StringBuilder text = new StringBuilder();
        int count = pack.stickerCount();
        text.append(count).append(count == 1 ? " sticker" : " stickers");
        long bytes = pack.totalBytes();
        if (bytes > 0) {
            text.append(String.format(Locale.US, ", %.1f MB", bytes / (1024f * 1024f)));
        }
        if (pack.isOwn) {
            text.append(pack.isPublic ? "\nThis is your public pack." : "\nThis is your private pack: it isn't listed in Browse packs.");
        } else if (pack.creatorName != null) {
            text.append("\nBy ").append(pack.creatorName);
        }
        if (!pack.isOwn && !"approved".equals(pack.status)) {
            text.append("\nThis pack is waiting for moderation and can't be saved yet.");
        }
        return text.toString();
    }

    private static int rows(EmotionSavedPacks.Pack pack) {
        return Math.max(1, (pack.stickerCount() + COLUMNS - 1) / COLUMNS);
    }

    static void loadPreview(BackupImageView image, String hash) {
        if (hash == null) {
            return;
        }
        previewExecutor.execute(() -> {
            try {
                File file = EmotionStickers.getOrDownloadFile(hash);
                if (file != null) {
                    String path = file.getAbsolutePath();
                    AndroidUtilities.runOnUIThread(() -> image.setImage(ImageLocation.getForPath(path), "68_68_pframe", null, null, Theme.chat_attachEmptyDrawable, 0));
                }
            } catch (Exception e) {
                FileLog.e("EmotionPackSheet: no preview for " + hash, e);
            }
        });
    }

    private static void dismissQuietly(AlertDialog dialog) {
        try {
            dialog.dismiss();
        } catch (Exception ignore) {
        }
    }
}
