package org.telegram.emotion;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

/**
 * "Browse packs" in the sound sticker panel: approved packs by other people, most saved first,
 * with a title search and a few previews per pack. Tapping a pack opens its sheet, where it can
 * be saved like one found through "View pack".
 */
public final class EmotionPackBrowser {

    private static final long SEARCH_DELAY_MS = 400;
    private static final int PREVIEW_SIZE_DP = 56;

    private final BaseFragment fragment;
    private final int account;
    private final Context context;
    private final LinearLayout list;
    private final TextView status;
    private final TextView more;
    private final Runnable searchLater = this::reload;

    private String query = "";
    private Integer nextOffset;
    /** Bumped by every new search, so an answer to an older one is ignored. */
    private int generation;
    private boolean loading;

    public static void show(BaseFragment fragment) {
        show(fragment, null);
    }

    /** Opens the list searching for {@code query} (may be null), as typed in the panel's search bar. */
    public static void show(BaseFragment fragment, String query) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        EmotionPackBrowser browser = new EmotionPackBrowser(fragment);
        browser.query = query == null ? "" : query.trim();
        browser.open();
    }

    private EmotionPackBrowser(BaseFragment fragment) {
        this.fragment = fragment;
        this.account = fragment.getCurrentAccount();
        this.context = fragment.getParentActivity();
        list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(context);
        more = new TextView(context);
    }

    private void open() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);

        EditTextBoldCursor search = new EditTextBoldCursor(context);
        search.setBackground(null);
        search.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
        search.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        search.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        search.setHint("Search packs");
        search.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        search.setCursorSize(dp(20));
        search.setCursorWidth(1.5f);
        if (!query.isEmpty()) {
            search.setText(query);
            search.setSelection(query.length());
        }
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                String text = s.toString().trim();
                if (!text.equals(query)) {
                    query = text;
                    AndroidUtilities.cancelRunOnUIThread(searchLater);
                    AndroidUtilities.runOnUIThread(searchLater, SEARCH_DELAY_MS);
                }
            }
        });
        layout.addView(search, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36, 24, 4, 24, 8));

        status.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        status.setTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(24), dp(24), dp(24), dp(24));

        more.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        more.setTextColor(Theme.getColor(Theme.key_dialogTextBlue2));
        more.setGravity(Gravity.CENTER);
        more.setPadding(0, dp(14), 0, dp(14));
        more.setText("Show more");
        more.setBackground(Theme.getSelectorDrawable(false));
        more.setOnClickListener(v -> loadMore());

        ScrollView scroll = new ScrollView(context);
        scroll.addView(list, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        int height = Math.max(260, Math.min(480, (int) (AndroidUtilities.displaySize.y / AndroidUtilities.density) - 260));
        layout.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, height));

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Browse packs");
        builder.setView(layout);
        builder.setNegativeButton(LocaleController.getString(R.string.Close), null);
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> {
            AndroidUtilities.cancelRunOnUIThread(searchLater);
            generation++;
        });
        fragment.showDialog(dialog);
        reload();
    }

    private void reload() {
        AndroidUtilities.cancelRunOnUIThread(searchLater);
        generation++;
        loading = false;
        nextOffset = 0;
        list.removeAllViews();
        showStatus("Loading…");
        loadMore();
    }

    private void loadMore() {
        if (loading || nextOffset == null) {
            return;
        }
        loading = true;
        int request = generation;
        int offset = nextOffset;
        more.setEnabled(false);
        EmotionSavedPacks.browse(account, query, offset, new EmotionPacksApi.Callback<EmotionSavedPacks.BrowsePage>() {
            @Override
            public void onSuccess(EmotionSavedPacks.BrowsePage page) {
                if (request != generation) {
                    return;
                }
                loading = false;
                more.setEnabled(true);
                list.removeView(status);
                list.removeView(more);
                for (EmotionSavedPacks.BrowsePack pack : page.packs) {
                    if (pack != null && pack.id != null) {
                        list.addView(makeRow(pack), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                    }
                }
                nextOffset = page.nextOffset;
                if (list.getChildCount() == 0) {
                    showStatus(query.isEmpty() ? "No packs to browse yet." : "No packs match \"" + query + "\".");
                } else if (nextOffset != null) {
                    list.addView(more, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                }
            }

            @Override
            public void onError(Exception error) {
                if (request != generation) {
                    return;
                }
                loading = false;
                more.setEnabled(true);
                if (offset == 0) {
                    showStatus("Couldn't load packs: " + error.getMessage());
                } else {
                    more.setText("Couldn't load more. Tap to try again");
                }
            }
        });
    }

    private void showStatus(String text) {
        list.removeView(status);
        status.setText(text);
        list.addView(status, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private View makeRow(EmotionSavedPacks.BrowsePack pack) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(24), dp(10), dp(24), dp(10));
        row.setBackground(Theme.getSelectorDrawable(false));

        TextView title = new TextView(context);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        title.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        title.setTypeface(AndroidUtilities.bold());
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setText(pack.title);
        row.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView info = new TextView(context);
        info.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        info.setTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        info.setSingleLine(true);
        info.setEllipsize(TextUtils.TruncateAt.END);
        info.setText(describe(pack));
        row.addView(info, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 6));

        LinearLayout previews = new LinearLayout(context);
        previews.setOrientation(LinearLayout.HORIZONTAL);
        if (pack.previews != null) {
            for (EmotionSavedPacks.Sticker sticker : pack.previews) {
                BackupImageView image = new BackupImageView(context);
                image.setRoundRadius(dp(8));
                image.setImageDrawable(Theme.chat_attachEmptyDrawable);
                previews.addView(image, LayoutHelper.createLinear(PREVIEW_SIZE_DP, PREVIEW_SIZE_DP, 0, 0, 6, 0));
                EmotionPackSheet.loadPreview(image, sticker.hash);
            }
        }
        row.addView(previews, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        row.setOnClickListener(v -> EmotionPackSheet.showById(fragment, pack.id, () -> {
            // Saved or removed in the sheet: show the new state here.
            pack.isSaved = !pack.isSaved;
            info.setText(describe(pack));
        }));
        return row;
    }

    private static String describe(EmotionSavedPacks.BrowsePack pack) {
        StringBuilder text = new StringBuilder();
        text.append(pack.stickerCount).append(pack.stickerCount == 1 ? " sticker" : " stickers");
        if (!TextUtils.isEmpty(pack.creatorName)) {
            text.append(" · by ").append(pack.creatorName);
        }
        if (pack.isSaved) {
            text.append(" · Saved");
        }
        return text.toString();
    }
}
