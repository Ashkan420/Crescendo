package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SoundEffectConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.MediaActionDrawable;
import org.telegram.ui.Components.RecyclerListView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;

import android.text.SpannableString;
import android.text.Spanned;
import android.view.ViewTreeObserver;

/**
 * The up-next panel inside the player sheet's stage (Phase 107) — the app's PlayerQueueView
 * (13.1.1's {@code player/ui/PlayerQueueView.java}) ported onto our queue model with the
 * reader's revisions: the rows carry no buttons at all (the duration and the playing bars sit
 * on the right where the app had its grip and options button), and the press is our ripple.
 * The current row's frosted band left with the Phase 150 walk (the reader's call) — the row
 * reads by its cover glyph, its equalizer bars and the cover morph alone. The old
 * {@link PlayerQueueSheet} stays for the landscape look; this panel is portrait-only.
 *
 * <p>Data rides the old sheet's model verbatim — {@code getQueueList/direct/itemAt/currentItem}
 * read the host's {@link MediaController} exactly as the sheet always has, so both surfaces
 * agree on the list and its order. The adapter reads the list backwards for the reversed
 * order (the app's own isDirectOrder model, no setReverseLayout).
 *
 * <p>Phase 150 re-adds the icon layer the Phase 107 port dropped: the app's PlayerQueueCell
 * implements DownloadController.FileDownloadProgressListener and runs its download/play state
 * machine on every row — the ~30% cover dim + play/pause glyph, the download badge (arrow →
 * stop glyph + filling ring → gone once the file exists), the streaming-off big download
 * arrow, and tap-to-download/cancel inside the badge's dp(18) circle. The walk revised the
 * look the same day: the play/pause glyph — and the dim it needs for contrast — belong to
 * the row we are on alone; other streaming rows draw nothing on their cover, while the
 * badge (and the streaming-off arrow, where no badge exists) stay per-row.
 */
public class PlayerQueueView extends FrameLayout {

    public interface Delegate {
        /** The search field's focus moved; the sheet fades its bottom chrome to match. */
        void onQueueSearchFocus(boolean focused);

        /** A row's hold resolved: the sheet presents that song's menu (the app's showTrackOptions). */
        void onQueueRowMenu(View anchor, MessageObject mo);
    }

    private final PlayerColors colors;
    private final Delegate delegate;
    /** The app's applySideInset(20dp) (PQV:94) — the queue's own inset language, not the stage's 24. */
    private final int sideInset = dp(20);

    private final LinearLayout header;
    private final FrameLayout searchField;
    private final GradientDrawable pillBackground = new GradientDrawable();
    /**
     * The pill's glass fill (Phase 121 Part A): the shared backdrop sampled under the search
     * field's shape. Null until the sheet attaches the backdrop; null — or an effective MD3
     * style — keeps the flat {@link #pillBackground} as today.
     */
    private GlassFillDrawable pillGlass;
    private final EditTextBoldCursor searchEditText;
    private final PlayerIcon searchIcon;
    private final PlayerIcon clearIcon;
    private final View clearButton;
    private final PlayerIcon addIcon;
    private final ImageView addButton;
    private final PlayerIcon orderIcon;
    private final ImageView reverseButton;
    private final ExpressiveStateDrawable reverseBackground;
    private final RecyclerListView list;
    private final LinearLayoutManager layoutManager;
    private final Adapter adapter = new Adapter();
    private final TextView emptyView;

    private ArrayList<MessageObject> playlist = new ArrayList<>();
    private String searchQuery;
    private boolean searchWas;
    private ArrayList<MessageObject> searchResult;

    // Phase 150: pauseAndStopLoading is 13.1.1-only (the compat pass caught the direct call —
    // the 12.x jar lacks it); probed once per process and reflected where it exists. 12.x
    // falls back to pauseMessage — the same pause without the player-side load stop (the
    // cancelLoadFile right after still cancels the FileLoader-side operation).
    private static boolean pauseStopProbed;
    private static Method pauseAndStopLoadingMethod;

    public PlayerQueueView(Context context, PlayerColors playerColors, Delegate del) {
        super(context);
        colors = playerColors;
        delegate = del;
        // The card slot above (the hoisted small row, 68 dp) + the app's 8 dp gap before the
        // header: the panel's content starts beneath the pinned card.
        setPadding(0, dp(76), 0, dp(8));

        header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        // The 13.1.1 audit (2026-11-08): the installed app measures 40 dp pill at 20 dp
        // insets, 56 dp rows — its own decompile byte for byte; the earlier "35/21" was a
        // ruler artifact. The margins here are RAW dp floats because LayoutHelper's float
        // margins are dp already — wrapping them in dp() double-scales them (the r3/r4 bug
        // that pushed the row to 58 dp of inset).
        addView(header, LayoutHelper.createFrame(-1, 40, Gravity.TOP, 20, 0, 20, 0));

        pillBackground.setCornerRadius(dp(20));
        // The reader's tint call: the pill wears the tonal container tone — the same muted
        // tinted color the reverse button's background takes when it is active.
        pillBackground.setColor(colors.tonal);
        searchField = new FrameLayout(context);
        searchField.setBackground(pillBackground);
        header.addView(searchField, LayoutHelper.createLinear(0, 40, 1f));

        // The app draws its icons at their intrinsic size (ScaleType.CENTER, 24 dp
        // drawables in the 40 dp boxes) — the default fit-center upscaled ours 2.2x, the
        // "ours look bigger" of the audit walk. 22 here puts the magnifier's glyph at the
        // app's measured 17 dp.
        searchIcon = PlayerIcon.stroke(PlayerIcon.SEARCH, 22);
        ImageView iconView = new ImageView(context);
        iconView.setImageDrawable(searchIcon);
        iconView.setScaleType(ImageView.ScaleType.CENTER);
        searchField.addView(iconView, LayoutHelper.createFrame(40, 40, Gravity.LEFT | Gravity.CENTER_VERTICAL));

        searchEditText = new EditTextBoldCursor(context);
        searchEditText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        searchEditText.setBackground(null);
        searchEditText.setSingleLine(true);
        searchEditText.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        searchEditText.setHint(PlayerStrings.get("queue_search"));
        searchEditText.setCursorSize(dp(18));
        searchEditText.setCursorWidth(1.5f);
        searchEditText.setTypeface(AndroidUtilities.regular());
        searchEditText.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        searchEditText.setOnFocusChangeListener((v, hasFocus) -> {
            if (delegate != null) {
                delegate.onQueueSearchFocus(hasFocus);
            }
        });
        searchEditText.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                boolean empty = TextUtils.isEmpty(s);
                clearButton.setVisibility(empty ? View.GONE : View.VISIBLE);
                search(empty ? null : s.toString());
            }
        });
        searchField.addView(searchEditText, LayoutHelper.createFrame(-1, 40, Gravity.LEFT | Gravity.CENTER_VERTICAL, 40, 0, 40, 0));

        clearIcon = PlayerIcon.stroke(PlayerIcon.CLOSE, 24);
        ExpressiveStateDrawable clearBackground = new ExpressiveStateDrawable(10f);
        ImageView clearView = new ImageView(context);
        clearView.setImageDrawable(clearIcon);
        clearView.setScaleType(ImageView.ScaleType.CENTER);
        clearView.setBackground(clearBackground);
        clearView.setContentDescription(LocaleController.getString(R.string.ClearButton));
        clearView.setVisibility(View.GONE);
        clearView.setOnClickListener(v -> searchEditText.setText(""));
        searchField.addView(clearView, LayoutHelper.createFrame(32, 32, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 4, 0));
        clearButton = clearView;

        addIcon = PlayerIcon.stroke(PlayerIcon.ADD, 24);
        addButton = new ImageView(context);
        addButton.setImageDrawable(addIcon);
        addButton.setScaleType(ImageView.ScaleType.CENTER);
        addButton.setBackground(new ExpressiveStateDrawable(8f).setSelectedRadius(12f));
        addButton.setContentDescription(PlayerStrings.get("queue_add"));
        addButton.setVisibility(View.GONE);
        header.addView(addButton, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

        orderIcon = PlayerIcon.stroke(PlayerIcon.ORDER, 24);
        reverseBackground = new ExpressiveStateDrawable(8f).setSelectedRadius(12f);
        reverseButton = new ImageView(context);
        reverseButton.setImageDrawable(orderIcon);
        reverseButton.setScaleType(ImageView.ScaleType.CENTER);
        reverseButton.setBackground(reverseBackground);
        reverseButton.setContentDescription(LocaleController.getString(R.string.ReverseOrder));
        reverseButton.setOnClickListener(v -> {
            MediaController.getInstance().setPlaybackOrderType(SharedConfig.playOrderReversed ? 0 : 1);
            reverseOrder();
            applyHeaderTint(true);
            PlayerSheet.onModesChanged();
        });
        header.addView(reverseButton, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

        emptyView = new TextView(context);
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(View.GONE);
        // The app's empty view insets itself with padding (applySideInset) and sits 48 dp
        // below the header — the list's own top margin too.
        emptyView.setPadding(sideInset, dp(14), sideInset, dp(14));
        addView(emptyView, LayoutHelper.createFrame(-1, -2, Gravity.TOP, 0, 48, 0, 0));

        list = new RecyclerListView(context);
        list.setVerticalScrollBarEnabled(false);
        list.setVerticalFadingEdgeEnabled(true);
        list.setFadingEdgeLength(dp(16));
        list.setSelectorDrawableColor(0);
        list.setClipToPadding(false);
        list.setLayoutManager(layoutManager = new LinearLayoutManager(context));
        list.setAdapter(adapter);
        list.setOnItemClickListener((view, position) -> onItemClick(position));
        list.setOnItemLongClickListener((view, position) -> {
            // The hold opens that song's menu (decision 7). The app's trigger gate minus its
            // own-list clause — there the app puts its drag handle, ours opens the menu (the
            // recorded divergence; noforwards rows still answer through the item-level gates
            // inside, exactly like the app's menu).
            if (!(view instanceof Row)) {
                return false;
            }
            Row row = (Row) view;
            MessageObject mo = row.message;
            if (mo == null || mo.getId() <= 0 || mo.isVoice() || delegate == null) {
                return false;
            }
            delegate.onQueueRowMenu(row, mo);
            return true;
        });
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    AndroidUtilities.hideKeyboard(searchEditText);
                }
            }

            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                // The app's thresholds (PQV:235-252): the reversed order pages when the first
                // row nears the top, the forward order when the last nears the bottom, ten
                // rows of slack; a search result pages nothing.
                if (searchWas) {
                    return;
                }
                int first = layoutManager.findFirstVisibleItemPosition();
                int last = layoutManager.findLastVisibleItemPosition();
                int count = adapter.getItemCount();
                if (first == -1) {
                    return;
                }
                if (SharedConfig.playOrderReversed) {
                    if (first < 10) {
                        MediaController.getInstance().loadMoreMusic();
                    }
                } else if (last > count - 10) {
                    MediaController.getInstance().loadMoreMusic();
                }
            }
        });
        addView(list, LayoutHelper.createFrame(-1, -1, Gravity.TOP, 0, 48, 0, 0));

        update();
        syncHeaderButtons();
        applyHeaderTint(false);
    }

    private int appliedEdgeShift = -1;

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        // The sheet's root carries the Phase 121 no-limits window and measures wider than
        // the screen (17 px of rounded-corner inset per side on this device). This panel is
        // a wrap-content child, so it inherits the overhang and everything inside would land
        // 17 px wide of the screen; the host's queue is measured from the screen edge. The
        // horizontal padding pushes the content back so the header's 20 dp insets and the
        // rows' sideInset are true screen distances.
        int shift = Math.max(0, (getMeasuredWidth() - AndroidUtilities.displaySize.x) / 2);
        if (shift != appliedEdgeShift) {
            appliedEdgeShift = shift;
            setPadding(shift, dp(76), shift, dp(8));
        }
    }

    /** The header buttons' visibility: the add opens the audio picker on our own list only. */
    private void syncHeaderButtons() {
        addButton.setVisibility(isMyList() ? View.VISIBLE : View.GONE);
    }

    // ===== The queue's data model — the old sheet's, verbatim =====

    private static ArrayList<MessageObject> getQueueList() {
        MediaController mc = MediaController.getInstance();
        if (mc.currentSavedMusicList != null && mc.currentSavedMusicList.list != null && !mc.currentSavedMusicList.list.isEmpty()) {
            return mc.currentSavedMusicList.list;
        }
        return mc.getPlaylist();
    }

    private static boolean direct() {
        return MediaController.getInstance().currentSavedMusicList != null ? !SharedConfig.playOrderReversed : SharedConfig.playOrderReversed;
    }

    private static MessageObject itemAt(int position) {
        ArrayList<MessageObject> playlist = getQueueList();
        if (position < 0 || position >= playlist.size()) {
            return null;
        }
        return direct() ? playlist.get(position) : playlist.get(playlist.size() - 1 - position);
    }

    private static MessageObject currentItem() {
        MediaController mc = MediaController.getInstance();
        MessageObject playing = mc.getPlayingMessageObject();
        if (playing == null) {
            return null;
        }
        ArrayList<MessageObject> playlist = getQueueList();
        for (int i = 0; i < playlist.size(); i++) {
            if (playlist.get(i) == playing) {
                return playing;
            }
        }
        for (int i = 0; i < playlist.size(); i++) {
            MessageObject mo = playlist.get(i);
            if (mo.getDialogId() == playing.getDialogId() && mo.getId() == playing.getId()) {
                return mo;
            }
        }
        String key = PlayerArt.key(playing);
        for (int i = 0; i < playlist.size(); i++) {
            MessageObject mo = playlist.get(i);
            if (key.equals(PlayerArt.key(mo))) {
                return mo;
            }
        }
        return null;
    }

    /** The app's isMyList (MusicPlayerSheet :1070-1073): the profile's own saved-music list. */
    public boolean isMyList() {
        MediaController mc = MediaController.getInstance();
        return mc.currentSavedMusicList != null
                && mc.currentSavedMusicList.dialogId == UserConfig.getInstance(UserConfig.selectedAccount).clientUserId;
    }

    // ===== List behaviour =====

    /** Rebinds to the host's list; every entry and every didLoad lands here. */
    public void update() {
        playlist = getQueueList();
        adapter.notifyDataSetChanged();
        syncHeaderButtons();
    }

    /** Per-visible-cell state refresh: play state, the current marker, the bars. */
    public void updateCells() {
        // Phase 149 F12: the playing row resolved once per pass — per-row currentItem() walked
        // the playlist up to three scans (identity, dialogId+id, art key with a string build
        // per item) for every visible row on every play-state notification. The anchor rides
        // the pass; callers outside a pass keep their own single resolve.
        MessageObject anchor = currentItem();
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child instanceof Row) {
                ((Row) child).updateState(true, anchor);
            }
        }
    }

    /** The dismissal gate reads the list directly: a scrollable list holds the swipe. */
    public boolean canScrollUp() {
        return list != null && list.canScrollVertically(-1);
    }

    // ===== Search (the app's PQV:609-706) =====

    private Runnable searchRunnable;

    /** True while the search pill holds the focus — the sheet's chrome fade reads it. */
    public boolean isSearchFocused() {
        return searchEditText.isFocused();
    }

    /**
     * Drops the focus while keeping the query: the IME went away (a back press, an outside
     * tap, IME action) and the controls must come back — but the typed filter and its
     * results stay until the reader clears them.
     */
    public void releaseSearchFocus() {
        if (searchEditText.isFocused()) {
            searchEditText.clearFocus();
        }
    }

    /** The back chain's first stop: empty the query, drop the focus, hide the keyboard. */
    public void clearSearch() {
        if (searchEditText.length() > 0) {
            searchEditText.setText("");
        }
        searchEditText.clearFocus();
        AndroidUtilities.hideKeyboard(searchEditText);
    }

    /** The 300 ms debounced filter on the plugin's own queue (the host's searchQueue changed
     * type in 13.2.2); null clears. */
    private void search(String query) {
        CrescendoQueue.QUEUE.cancelRunnable(searchRunnable);
        if (query == null) {
            searchRunnable = null;
            searchWas = false;
            searchQuery = null;
            searchResult = new ArrayList<>();
            adapter.notifyDataSetChanged();
            // Phase 140: the clear glides the full queue to the playing row at the reopen
            // spot (the entry path's dp(56) * 2 landing). The app's own clear does no scroll
            // at all — ours is the recorded divergence, reader-driven, gated strictly to this
            // branch; the results path keeps its jump-to-top. Started on the next frame so it
            // runs after the rebind's layout; the silent returns inside scrollToCurrent
            // (nothing playing, or a foreign track) leave the rebind's own anchor — the
            // fallback, effectively the top for a results list that starts at 0.
            list.post(() -> scrollToCurrent(true));
            updateEmpty();
            return;
        }
        final String q = query;
        final ArrayList<MessageObject> source = new ArrayList<>(playlist);
        // The staleness ticket: a newer search cancels this one before its UI hop, and the
        // hop compares the field against this run's own ticket (a self-reference inside the
        // initializer is illegal, hence the holder).
        final Runnable[] ticket = new Runnable[1];
        Runnable runnable = new Runnable() {
            @Override
            public void run() {
                String needle = q.trim().toLowerCase(Locale.getDefault());
                String translit = LocaleController.getInstance().getTranslitString(needle);
                if (translit != null && translit.equals(needle)) {
                    translit = null;
                }
                String[] needles = translit != null ? new String[]{needle, translit} : new String[]{needle};
                ArrayList<MessageObject> found = new ArrayList<>();
                for (int i = 0; i < source.size(); i++) {
                    MessageObject mo = source.get(i);
                    if (matches(mo, needles)) {
                        found.add(mo);
                    }
                }
                final ArrayList<MessageObject> result = found;
                AndroidUtilities.runOnUIThread(() -> {
                    if (searchRunnable != ticket[0]) {
                        return;
                    }
                    searchWas = true;
                    searchQuery = q;
                    searchResult = result;
                    adapter.notifyDataSetChanged();
                    layoutManager.scrollToPosition(0);
                    updateEmpty();
                });
            }
        };
        ticket[0] = runnable;
        searchRunnable = runnable;
        CrescendoQueue.QUEUE.postRunnable(runnable, 300);
    }

    /** Lowercase-contains over the file name or the audio attributes' performer and title. */
    private static boolean matches(MessageObject mo, String[] needles) {
        for (String needle : needles) {
            boolean hit = false;
            String name = mo.getDocumentName();
            if (name != null && name.toLowerCase().contains(needle)) {
                hit = true;
            }
            if (!hit && mo.getDocument() != null) {
                for (int k = 0; k < mo.getDocument().attributes.size(); k++) {
                    TLRPC.DocumentAttribute attr = mo.getDocument().attributes.get(k);
                    if (attr instanceof TLRPC.TL_documentAttributeAudio) {
                        TLRPC.TL_documentAttributeAudio audio = (TLRPC.TL_documentAttributeAudio) attr;
                        hit = (audio.performer != null && audio.performer.toLowerCase().contains(needle))
                                || (audio.title != null && audio.title.toLowerCase().contains(needle));
                        break;
                    }
                }
            }
            if (hit) {
                return true;
            }
        }
        return false;
    }

    /** The app's updateEmpty (:600-607): the formatted sentence with the query, replaceTags'd. */
    private void updateEmpty() {
        boolean empty = searchWas && searchResult != null && searchResult.isEmpty();
        emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            emptyView.setText(AndroidUtilities.replaceTags(
                    LocaleController.formatString(R.string.NoAudioFoundPlayerInfo, searchQuery)));
        }
    }

    // ===== The reverse flip (the app's PQV:477-546) =====

    /**
     * The queue's signature move: capture the visible rows' Y per track, rebind in the flipped
     * order with the anchor (the playing row, else the cell nearest the list's centre) put
     * back at its old top, then glide every captured row's translationY to 0 and fade the new
     * arrivals in — 420 ms of EASE_OUT_QUINT each.
     */
    private void reverseOrder() {
        if (searchWas || list.getChildCount() == 0 || list.getWidth() == 0) {
            update();
            scrollToCurrent(false);
            return;
        }
        HashMap<MessageObject, Float> captured = new HashMap<>();
        MessageObject anchor = currentItem();
        Row anchorRow = null;
        float centerY = list.getHeight() / 2f;
        float bestDistance = Float.MAX_VALUE;
        Row nearest = null;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (!(child instanceof Row)) {
                continue;
            }
            Row row = (Row) child;
            if (row.message != null) {
                captured.put(row.message, row.getY());
                if (anchor != null && row.message == anchor) {
                    anchorRow = row;
                }
            }
            float d = Math.abs(row.getY() + row.getHeight() / 2f - centerY);
            if (d < bestDistance) {
                bestDistance = d;
                nearest = row;
            }
        }
        if (anchorRow == null) {
            anchorRow = nearest;
        }
        if (anchorRow == null || anchorRow.message == null) {
            update();
            scrollToCurrent(false);
            return;
        }
        int top = anchorRow.getTop();
        MessageObject anchorTrack = anchorRow.message;
        update();
        int newPos = positionOf(anchorTrack);
        if (newPos < 0) {
            scrollToCurrent(false);
            return;
        }
        layoutManager.scrollToPositionWithOffset(newPos, top - list.getPaddingTop());
        list.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                list.getViewTreeObserver().removeOnPreDrawListener(this);
                for (int i = 0; i < list.getChildCount(); i++) {
                    View child = list.getChildAt(i);
                    if (!(child instanceof Row)) {
                        continue;
                    }
                    Row row = (Row) child;
                    Float from = row.message != null ? captured.get(row.message) : null;
                    if (from != null) {
                        row.setTranslationY(from - row.getTop());
                        row.animate().translationY(0f).setDuration(420L)
                                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start();
                    } else {
                        row.setAlpha(0f);
                        row.animate().alpha(1f).setDuration(420L)
                                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start();
                    }
                }
                return true;
            }
        });
    }

    /** The app's scrollToCurrent (PQV:576-586): the playing row two row-heights from the top. */
    public void scrollToCurrent(boolean smooth) {
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        if (playing == null) {
            return;
        }
        int position = positionOf(playing);
        if (position < 0) {
            return;
        }
        if (smooth) {
            // Phase 140: the smooth branch lands the playing row's top at the same fixed
            // offset the entry path uses (dp(56) * 2 below the list's start), instead of the
            // app's bare smoothScrollToPosition which stops wherever visibility dictates —
            // the reader picked the reopen SPOT, so the offset-landing scroller is the
            // recorded divergence; the glide speed stays the scroller default. The dt mirrors
            // scrollToPositionWithOffset's landing (startAfterPadding + offset), identical
            // today with the list's zero padding and robust if padding ever appears.
            LinearSmoothScroller scroller = new LinearSmoothScroller(list.getContext()) {
                @Override
                // public in this host's recyclerview (protected in upstream androidx) —
                // the first cut's protected override failed the build's javac gate.
                public int calculateDtToFit(int viewStart, int viewEnd, int boxStart, int boxEnd, int snapPreference) {
                    return (boxStart + dp(56) * 2) - viewStart;
                }
            };
            scroller.setTargetPosition(position);
            layoutManager.startSmoothScroll(scroller);
        } else {
            layoutManager.scrollToPositionWithOffset(position, dp(56) * 2);
        }
    }

    /** The display position of a track: the search result's own, else the direct/reversed index. */
    private int positionOf(MessageObject mo) {
        if (searchWas && searchResult != null) {
            return searchResult.indexOf(mo);
        }
        int index = playlist.indexOf(mo);
        if (index < 0) {
            return -1;
        }
        return direct() ? index : (playlist.size() - index) - 1;
    }

    private void onItemClick(int position) {
        MessageObject mo;
        if (searchWas && searchResult != null) {
            mo = position >= 0 && position < searchResult.size() ? searchResult.get(position) : null;
        } else {
            mo = itemAt(position);
        }
        if (mo == null) {
            return;
        }
        MediaController mc = MediaController.getInstance();
        if (mc.isPlayingMessage(mo)) {
            if (mc.isMessagePaused()) {
                mc.playMessage(mo);
            } else {
                mc.pauseMessage(mo);
            }
        } else {
            // A different track by intent: the sheet's canvas pre-drop fires here too (the
            // reader's r10 rule — the previous song's canvas steps aside at the intent).
            if (onTrackSwitchIntent != null) {
                onTrackSwitchIntent.run();
            }
            mc.findMessageInPlaylistAndPlay(mo);
        }
    }

    /** The sheet's song-change-intent hook (the canvas pre-drop); a resume never fires it. */
    public Runnable onTrackSwitchIntent;

    /** The sheet forwards its notifications; only the queue's own ids answer. */
    public void onNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.musicDidLoad || id == NotificationCenter.moreMusicDidLoad) {
            update();
            return;
        }
        if (id == NotificationCenter.messagePlayingDidStart
                || id == NotificationCenter.messagePlayingPlayStateChanged
                || id == NotificationCenter.messagePlayingDidReset) {
            updateCells();
        }
    }

    // ===== Colors =====

    /**
     * Re-inks the header and the rows from a new palette (the sheet's applyColors). The
     * sheet's palette glide calls this per animation frame, so this must never broadcast a
     * dataset change: the 1.12.473 walk traced the reader's "covers blank and fade back on
     * every song change" here — each {@code notifyDataSetChanged} scraps and re-lays the
     * rows, the cover receivers detach, re-request from the mem cache and force-crossfade
     * from empty, fourteen times per track change. The rows read {@code colors} live, so
     * the visible ones re-ink directly and scrolled-off rows rebind on scroll.
     */
    public void setColors(PlayerColors c) {
        pillBackground.setColor(c.tonal);
        applyPillGlass();
        searchEditText.setTextColor(c.text);
        searchEditText.setHintTextColor(c.textSecondary);
        searchEditText.setCursorColor(c.accent);
        searchIcon.setColor(c.textSecondary);
        clearIcon.setColor(c.textSecondary);
        addIcon.setColor(c.icon);
        // Phase 121: the header treatments' capsules wear the tonal family like every other
        // glass surface (the walk's call — the icon colours read as white pills).
        ((ExpressiveStateDrawable) clearButton.getBackground()).setGlassTint(c.tonal, 0);
        ((ExpressiveStateDrawable) addButton.getBackground()).setGlassTint(c.tonal, 0);
        // Phase 140: the empty "no matches" sentence wears the palette like every other ink
        // on the panel — the app's own construction line (PQV:436) that the port's first cut
        // dropped, leaving it the host context's default black; setColors re-runs on every
        // palette pass, so theme and cover flips re-ink it for free.
        emptyView.setTextColor(c.textSecondary);
        applyHeaderTint(false);
        // The same per-pass anchor as updateCells (Phase 149 F12): setColors re-runs on every
        // palette glide frame, and a per-row resolve here walked the playlist for each visible
        // row ~27 times per switch.
        MessageObject anchor = currentItem();
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child instanceof Row) {
                Row row = (Row) child;
                row.refreshSelector();
                row.applyHighlights();
                row.updateState(false, anchor);
            }
        }
    }

    /** The reverse toggle's two states: tonal/onTonal selected, the plain icon otherwise. */
    private void applyHeaderTint(boolean animated) {
        boolean selected = SharedConfig.playOrderReversed;
        reverseBackground.setSelected(selected, animated);
        reverseButton.setSelected(selected);
        orderIcon.setColor(selected ? colors.onTonal : colors.icon);
        reverseBackground.setColors(selected ? colors.onTonal : colors.icon, selected ? colors.tonal : 0);
        // Phase 121: the capsule holds the tonal family in both states — the selected state
        // reads through the icon's onTonal flip, and the flat look's tonal container is the
        // same colour the glass tint already carries.
        reverseBackground.setGlassTint(colors.tonal, 0);
    }

    /**
     * Phase 121 Part A: the sheet hands the queue its shared glass backdrop. The pill becomes
     * the first glass surface — smallest and isolated — so the walk proves the engine before
     * the rest of the buttons wear it. The flat {@link #pillBackground} stays the background
     * whenever the effective style lands MD3 (or no backdrop exists), byte-identical to today.
     */
    public void attachGlass(GlassBackdrop backdrop) {
        pillGlass = new GlassFillDrawable(backdrop);
        pillGlass.attachTo(searchField, dp(20), dp(20));
        backdrop.add(pillGlass);
        // §AQ: the queue pills keep their tint under the canvas drop — the reader's locked
        // scope (the bar + the transport/header buttons only). Explicitly exempting this
        // fill leaves the drop's switch read untouched here.
        pillGlass.setTintDropExempt(true);
        // The header's three ES treatments join the pill: their tints follow the icon colours
        // (setColors) and the reverse flip (applyHeaderTint).
        ((ExpressiveStateDrawable) clearButton.getBackground()).setGlass(backdrop);
        ((ExpressiveStateDrawable) addButton.getBackground()).setGlass(backdrop);
        ((ExpressiveStateDrawable) reverseButton.getBackground()).setGlass(backdrop);
        applyPillGlass();
        applyHeaderTint(false);
    }

    /** The pill's effective look: glass fills at the tonal tint, MD3 keeps the flat gradient. */
    private void applyPillGlass() {
        if (pillGlass == null) {
            return;
        }
        int style = PlayerConfig.effectiveGlassStyle();
        boolean glass = style != PlayerConfig.GLASS_MD3;
        pillGlass.setLiquidStyle(style == PlayerConfig.GLASS_LIQUID);
        if (glass) {
            pillGlass.setTint(colors.tonal, GlassFillDrawable.TINT_ALPHA);
        }
        // The two backgrounds swap by identity: setBackground on every palette pass would
        // re-trigger the view's own padding/bounds pass for nothing.
        if (glass && searchField.getBackground() != pillGlass) {
            searchField.setBackground(pillGlass);
        } else if (!glass && searchField.getBackground() != pillBackground) {
            searchField.setBackground(pillBackground);
        }
        searchField.invalidate();
    }

    /** Phase 121: the glass surfaces re-ink after a style flip (the draws read the style live). */
    public void invalidateGlass() {
        searchField.invalidate();
        clearButton.invalidate();
        addButton.invalidate();
        reverseButton.invalidate();
    }

    // ===== Adapter =====

    private class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            Row row = new Row(parent.getContext());
            row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
            return new RecyclerListView.Holder(row);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            Row row = (Row) holder.itemView;
            // A recycled row arrives carrying the reverse flip's pose — dropped, the app's own
            // bind-time reset (PQV:774-776).
            row.animate().cancel();
            row.setTranslationY(0f);
            row.setAlpha(1f);
            // The search result binds from searchResult itself — binding itemAt here (the full
            // playlist's display index) was the reader's "only the song I'm on and maybe the
            // next one": the hit count drew rows of the UNFILTERED order.
            MessageObject mo;
            if (searchWas && searchResult != null) {
                mo = position >= 0 && position < searchResult.size() ? searchResult.get(position) : null;
            } else {
                mo = itemAt(position);
            }
            row.setQuery(searchWas ? searchQuery : null);
            row.bind(mo);
        }

        @Override
        public int getItemCount() {
            if (searchWas && searchResult != null) {
                return searchResult.size();
            }
            return playlist.size();
        }
    }

    // ===== The row =====

    private class Row extends FrameLayout implements DownloadController.FileDownloadProgressListener {

        private final CoverImage cover;
        private final TextView title;
        private final TextView artist;
        private final TextView duration;
        private final Equalizer equalizer;
        private final GradientDrawable bg = new GradientDrawable();
        /**
         * The current row's cover morph (the app's currentSpring, PlayerQueueCell :144):
         * circle 22 dp at rest, 12 dp squircle when current, the 0.6/800 spring between.
         */
        private final Spring coverSpring = new Spring(0f, 800f, 0.6f, 0.002f);
        private boolean springRunning;
        private long springLastFrame;
        private int lastRippleColor;
        private String highlightQuery;
        private MessageObject message;

        // ===== Phase 150: the app's download + play layer (PlayerQueueCell) =====

        /**
         * The cover button's state, the app's exact codes: 0 play, 1 pause, 2 download arrow
         * (streaming off, not downloaded), 4 cancel-loading — getIconForCurrentState maps
         * them onto MediaActionDrawable's ids (0 play, 1 pause, 2 arrow, 3 stop, 4 none).
         */
        private int buttonState;
        /** The badge: &lt;0 none, 0 arrow (not downloading), 1 stop glyph + progress ring. */
        private int miniButtonState = -1;
        /** 0 streaming off (the badge never draws), 1 streaming + downloaded, 2 streaming + not. */
        private int hasMiniProgress;
        private boolean drawMini;
        private boolean miniButtonPressed;
        /** One observer tag per row, paired with the listener's getObserverTag (the app's ctor). */
        private final int observerTag;
        /** The cover-sized play/pause/download glyph (the app's iconDrawable). */
        private final MediaActionDrawable iconDrawable;
        /** The badge's own drawable in its mini form (the app's miniDrawable). */
        private final MediaActionDrawable miniDrawable;
        /** One paint for the dim and the badge's two circles — nothing allocated in draw (§8). */
        private final Paint layerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Row(Context context) {
            super(context);
            bg.setCornerRadius(dp(20));
            setBackground(bg);
            // The revision's press: our ripple masked to the row's rounded-20 shape — the
            // jar's selector mode 7 (verified on both versions), the list-level selector
            // stays 0 so the effects never stack. The foreground keeps the selection
            // GradientDrawable underneath intact.
            refreshSelector();
            setPadding(sideInset, 0, dp(16), 0);
            cover = new CoverImage(context, 20);
            cover.setRadius(dp(22));
            cover.setColors(colors.tonal, colors.onTonal);
            addView(cover, LayoutHelper.createFrame(44, 44, Gravity.LEFT | Gravity.CENTER_VERTICAL));
            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);
            title = new TextView(context);
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            title.setTypeface(AndroidUtilities.bold());
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(title, LayoutHelper.createLinear(-1, -2));
            artist = new TextView(context);
            artist.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            artist.setSingleLine(true);
            artist.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(artist, LayoutHelper.createLinear(-1, -2, 0, 2, 0, 0));
            addView(texts, LayoutHelper.createFrame(-1, -2, Gravity.LEFT | Gravity.CENTER_VERTICAL, 60, 0, 40, 0));
            duration = new TextView(context);
            duration.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            duration.setFontFeatureSettings("tnum");
            addView(duration, LayoutHelper.createFrame(-2, -2, Gravity.RIGHT | Gravity.CENTER_VERTICAL));
            equalizer = new Equalizer(context);
            addView(equalizer, LayoutHelper.createFrame(22, 20, Gravity.RIGHT | Gravity.CENTER_VERTICAL));
            // Phase 150: the download + play machinery — one observer tag per row, the
            // cover-sized glyph and the badge's mini drawable (the app's ctor :113-132).
            // DownloadController.addLoadingFileObserver drops the listener's previous
            // registration first, so one tag always watches exactly one file and the app's
            // add-at-bind shape is leak-free verbatim.
            observerTag = DownloadController.getInstance(UserConfig.selectedAccount).generateObserverTag();
            iconDrawable = new MediaActionDrawable();
            iconDrawable.setDelegate(this::invalidate);
            miniDrawable = new MediaActionDrawable();
            miniDrawable.setMini(true);
            miniDrawable.setIcon(4, false);
            miniDrawable.setDelegate(this::invalidate);
        }

        /** Rebuilds the rounded-20 ripple when the palette moved (bind-time check, not per frame). */
        void refreshSelector() {
            int ripple = colors.ripple();
            if (ripple == lastRippleColor) {
                return;
            }
            lastRippleColor = ripple;
            setForeground(Theme.createSelectorDrawable(ripple, 7, 20));
        }

        /** The search words this row highlights (applied at bind, after the fresh setText). */
        void setQuery(String query) {
            highlightQuery = TextUtils.isEmpty(query) ? null : query;
        }

        void bind(MessageObject mo) {
            message = mo;
            if (mo == null) {
                // The adapter can bind null only if a position escaped its list's size
                // (practically never) — the machine's own guards would keep the previous
                // track's registration alive under a null message, so drop it here.
                DownloadController.getInstance(UserConfig.selectedAccount).removeLoadingFileObserver(this);
                return;
            }
            refreshSelector();
            cover.setMessage(mo);
            title.setText(mo.getMusicTitle());
            artist.setText(mo.getMusicAuthor());
            int d = (int) Math.round(mo.getDuration());
            duration.setText(String.format(Locale.US, "%d:%02d", d / 60, d % 60));
            applyHighlights();
            // Phase 150: the icon layer seeds instant at bind — the app's setMessageObject
            // calls updateButtonState(false, false); appearing rows must not cross-fade from
            // the recycled row's previous glyph.
            updateState(false);
        }

        /**
         * The highlight is ours end to end: the query splits on whitespace and every word is
         * painted the accent by our own CharacterStyle (the app's AccentSpan is a private
         * inner class no plugin can reach). The host's MessageObject.setQuery was dropped —
         * its incremental fast-path kept the previous query's words on the SHARED
         * MessageObject, so the current song kept highlighting the older letters (the
         * reader's stuck 's'). Spans allocate at bind only.
         */
        private void applyHighlights() {
            if (highlightQuery == null || message == null) {
                return;
            }
            String[] words = highlightQuery.toLowerCase(Locale.getDefault()).split("\\s+");
            highlight(title, words);
            highlight(artist, words);
        }

        private void highlight(TextView view, String[] words) {
            CharSequence text = view.getText();
            String lower = text.toString().toLowerCase(Locale.getDefault());
            SpannableString span = new SpannableString(text);
            boolean any = false;
            for (String w : words) {
                if (w == null || w.length() == 0) {
                    continue;
                }
                int idx = 0;
                while ((idx = lower.indexOf(w, idx)) >= 0) {
                    span.setSpan(new AccentSpan(colors.accent), idx,
                            Math.min(idx + w.length(), text.length()), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    idx += w.length();
                    any = true;
                }
            }
            if (any) {
                view.setText(span);
            }
        }

        void updateState(boolean animated) {
            updateState(animated, currentItem());
        }

        void updateState(boolean animated, MessageObject currentAnchor) {
            boolean current = message != null && message == currentAnchor;
            // The Phase 150 walk removed the current row's frosted band at the reader's call —
            // the row reads by its cover glyph, the equalizer bars and the cover morph alone,
            // so the texts wear the plain palette in every row (onTonal was the band's ink).
            title.setTextColor(colors.text);
            artist.setTextColor(colors.textSecondary);
            duration.setTextColor(colors.icon);
            duration.setVisibility(current ? GONE : VISIBLE);
            equalizer.setVisibility(current ? VISIBLE : GONE);
            equalizer.setPlaying(current && !MediaController.getInstance().isMessagePaused());
            // The cover's circle→squircle morph (the app's setCurrent :218-235): animate only
            // when attached, snap+draw otherwise.
            float target = current ? 1f : 0f;
            if (coverSpring.target != target) {
                coverSpring.target = target;
                if (isAttachedToWindow()) {
                    kickCoverSpring();
                } else {
                    coverSpring.snap(target);
                    applyCoverRadius();
                }
            }
            // Phase 150: the download + play layer re-runs on every state pass — the app's
            // updateCells calls updateButtonState(false, true), bind seeds it instant; ours
            // rides this flag.
            updateButtonState(false, animated, currentAnchor);
        }

        // ===== Phase 150: the download + play state machine — the app's PlayerQueueCell =====
        // ported verbatim (updateButtonState :488-548, didPressedMiniButton :593-610,
        // isInMiniButton :612-617, onTouchEvent :621-643, detach :654-657, callbacks
        // :666-692). The channel is DownloadController's push, keyed by the file's attach
        // name: a download started anywhere — this badge, the chat, another row — moves every
        // row showing that file, and the currently-playing row's stream fill arrives through
        // the same channel, so it works for every row, not only the current one.

        /**
         * The app's updateButtonState: streaming rows carry the badge (arrow → stop glyph +
         * filling ring → retired once the file exists), streaming-off rows carry the big
         * download arrow on the cover instead. {@code checkState} skips a redundant icon
         * write; {@code animated} drives the drawables' own cross-fades.
         */
        void updateButtonState(boolean checkState, boolean animated) {
            updateButtonState(checkState, animated, currentItem());
        }

        void updateButtonState(boolean checkState, boolean animated, MessageObject currentAnchor) {
            MessageObject mo = message;
            if (mo == null) {
                return;
            }
            String fileName = mo.getFileName();
            if (TextUtils.isEmpty(fileName)) {
                return;
            }
            int account = UserConfig.selectedAccount;
            boolean downloaded = PlayerActions.getLocalFile(mo).exists();
            if (SharedConfig.streamMedia && mo.getDialogId() != 0
                    && !DialogObject.isEncryptedDialog(mo.getDialogId())) {
                hasMiniProgress = downloaded ? 1 : 2;
            } else {
                hasMiniProgress = 0;
                miniButtonState = -1;
            }
            MediaController mc = MediaController.getInstance();
            int state = (!mc.isPlayingMessage(mo) || mc.isMessagePaused()) ? 0 : 1;
            // The Phase 150 walk: the play/pause glyph belongs to the row we are on alone.
            boolean current = mo == currentAnchor;
            if (hasMiniProgress != 0) {
                buttonState = state;
                // Every other streaming row draws nothing on its cover — the badge carries
                // the download states there.
                setIcon(current ? getIconForCurrentState() : 4, checkState, animated);
                if (hasMiniProgress == 1) {
                    // Downloaded while streaming: the badge's machinery leaves with it — the
                    // reader's "songs that are fully downloaded dont have the icon".
                    DownloadController.getInstance(account).removeLoadingFileObserver(this);
                    miniButtonState = -1;
                    setMiniIcon(getMiniIconForCurrentState(), checkState, animated);
                    return;
                }
                DownloadController.getInstance(account).addLoadingFileObserver(fileName, mo, this);
                if (!FileLoader.getInstance(account).isLoadingFile(fileName)) {
                    miniButtonState = 0;
                    setMiniIcon(getMiniIconForCurrentState(), checkState, animated);
                    return;
                }
                miniButtonState = 1;
                setMiniIcon(getMiniIconForCurrentState(), checkState, animated);
                Float progress = ImageLoader.getInstance().getFileProgress(fileName);
                setProgress(progress != null ? progress.floatValue() : 0.0f, animated);
                return;
            }
            if (downloaded) {
                DownloadController.getInstance(account).removeLoadingFileObserver(this);
                buttonState = state;
                setProgress(1.0f, animated);
                setIcon(current ? getIconForCurrentState() : 4, checkState, animated);
                return;
            }
            DownloadController.getInstance(account).addLoadingFileObserver(fileName, this);
            if (!FileLoader.getInstance(account).isLoadingFile(fileName)) {
                buttonState = 2;
            } else {
                buttonState = 4;
                Float progress = ImageLoader.getInstance().getFileProgress(fileName);
                setProgress(progress != null ? progress.floatValue() : 0.0f, animated);
            }
            // Streaming off: the badge does not exist in this mode, so the arrow/cancel stays
            // the per-row download affordance on every not-downloaded row (app-exact) — it is
            // not the play button, and outside the walk's current-row rule.
            setIcon(getIconForCurrentState(), checkState, animated);
        }

        /** Badge tap: start the download, or cancel the running one (the app's :593-610). */
        private void didPressedMiniButton() {
            if (miniButtonState == 0) {
                miniButtonState = 1;
                setProgress(0.0f, false);
                FileLoader.getInstance(UserConfig.selectedAccount).loadFile(message.getDocument(), message, 3, 0);
                setMiniIcon(getMiniIconForCurrentState(), false, true);
                return;
            }
            if (miniButtonState == 1) {
                if (MediaController.getInstance().isPlayingMessage(message)) {
                    pauseAndStopLoadingCompat();
                }
                miniButtonState = 0;
                FileLoader.getInstance(UserConfig.selectedAccount).cancelLoadFile(message.getDocument());
                setMiniIcon(getMiniIconForCurrentState(), false, true);
            }
        }

        /**
         * The cancel-badge's pause: pauseAndStopLoading on the hosts that have it (13.1.1+),
         * pauseMessage as the 12.x fallback — see the static field note above.
         */
        private void pauseAndStopLoadingCompat() {
            if (!pauseStopProbed) {
                pauseStopProbed = true;
                try {
                    pauseAndStopLoadingMethod = MediaController.class.getMethod("pauseAndStopLoading", MessageObject.class);
                } catch (Throwable t) {
                    pauseAndStopLoadingMethod = null;
                }
            }
            if (pauseAndStopLoadingMethod != null) {
                try {
                    pauseAndStopLoadingMethod.invoke(MediaController.getInstance(), message);
                    return;
                } catch (Throwable t) {
                    // The probe answered but the surface lied — fall through to the plain pause.
                }
            }
            MediaController.getInstance().pauseMessage(message);
        }

        /** The dp(18) circle around the badge, judged before the row's own tap (the app's :612-617). */
        private boolean isInMiniButton(float x, float y) {
            if (miniButtonState < 0) {
                return false;
            }
            return Math.abs(x - (sideInset + dp(44) / 2f + dp(16))) <= dp(18)
                    && Math.abs(y - (getHeight() / 2f + dp(16))) <= dp(18);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (message == null) {
                return super.onTouchEvent(event);
            }
            int action = event.getAction();
            boolean inMini = isInMiniButton(event.getX(), event.getY());
            if (action == MotionEvent.ACTION_DOWN) {
                if (inMini) {
                    miniButtonPressed = true;
                    return true;
                }
            } else if (miniButtonPressed) {
                if (action == MotionEvent.ACTION_UP) {
                    miniButtonPressed = false;
                    playSoundEffect(SoundEffectConstants.CLICK);
                    didPressedMiniButton();
                } else if (action == MotionEvent.ACTION_CANCEL
                        || (action == MotionEvent.ACTION_MOVE && !inMini)) {
                    miniButtonPressed = false;
                }
                return miniButtonPressed || action == MotionEvent.ACTION_UP;
            }
            return false;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            // The recycler's view cache can re-attach a row without rebinding it — the machine
            // re-run re-registers the download observer (removed on detach) and is idempotent
            // for every field it writes.
            updateButtonState(false, false);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            // The app's :654-657: a scrolled-off row stops receiving download pushes; a rebind
            // — or the re-attach above — re-registers through the machine.
            DownloadController.getInstance(UserConfig.selectedAccount).removeLoadingFileObserver(this);
        }

        @Override
        public void onFailedDownload(String fileName, boolean cancelled) {
            updateButtonState(true, cancelled);
        }

        @Override
        public void onSuccessDownload(String fileName) {
            setProgress(1.0f, true);
            // The file now exists, so the machine retires the badge on its own (CP5).
            updateButtonState(false, true);
        }

        @Override
        public void onProgressDownload(String fileName, long downloaded, long total) {
            // The app's own total<=0 guard. (jadx prints its `j / j2` without the float cast
            // — long division would jump 0 → 1; the fraction is what the ring expects.)
            setProgress(total > 0 ? Math.min(1.0f, downloaded / (float) total) : 0.0f, true);
            if (hasMiniProgress != 0) {
                if (miniButtonState != 1) {
                    // A load can start or stop outside our tap — re-judge the machine.
                    updateButtonState(false, true);
                }
            } else if (buttonState != 4) {
                updateButtonState(false, true);
            }
        }

        @Override
        public void onProgressUpload(String fileName, long uploaded, long total, boolean animated) {
            // Uploads are not our surface (the app's cell is a no-op here too).
        }

        @Override
        public int getObserverTag() {
            return observerTag;
        }

        private void setIcon(int icon, boolean checkState, boolean animated) {
            if (checkState && icon == iconDrawable.getCurrentIcon()) {
                return;
            }
            iconDrawable.setIcon(icon, animated);
            invalidate();
        }

        private void setMiniIcon(int icon, boolean checkState, boolean animated) {
            if (checkState && icon == miniDrawable.getCurrentIcon()) {
                return;
            }
            miniDrawable.setIcon(icon, animated);
            // Icon 4 draws nothing — drawMini stays true only through its exit transition.
            drawMini = icon != 4 || miniDrawable.getTransitionProgress() < 1.0f;
            invalidate();
        }

        /** The progress ring rides whichever drawable is active (the app's :460-467). */
        private void setProgress(float progress, boolean animated) {
            if (drawMini) {
                miniDrawable.setProgress(progress, animated);
            } else {
                iconDrawable.setProgress(progress, animated);
            }
            invalidate();
        }

        private int getIconForCurrentState() {
            if (buttonState == 1) {
                return 1;
            }
            if (buttonState == 2) {
                return 2;
            }
            return buttonState == 4 ? 3 : 0;
        }

        private int getMiniIconForCurrentState() {
            if (miniButtonState < 0) {
                return 4;
            }
            return miniButtonState == 0 ? 2 : 3;
        }

        /**
         * Phase 150's visual layer: the dim + glyph + badge draw OVER the children (the cover
         * is a child view, so a ViewGroup's onDraw would run under it) and under the ripple
         * foreground, which View.draw paints after dispatchDraw. The cover rect is the app's
         * constants — sideInset + dp(44), vertically centred — the same numbers
         * {@link #isInMiniButton} judges.
         */
        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (message == null) {
                return;
            }
            float coverSize = dp(44);
            float left = sideInset;
            float top = (getHeight() - coverSize) / 2f;
            boolean hasArt = cover.getImageReceiver().hasBitmapImage();
            // The app scales the dim and the glyph's colour by the cover's cross-fade alpha,
            // because its cell re-binds the art every track change and the dim rides that
            // fade in. Ours dedupes and rarely re-sets — but the receiver's backup/restore
            // on every scrap-and-reattach cycle re-arms its crossfade, and a row scrolled
            // off and back then read mid-fade alphas forever: no dim veil, glyph tinted.
            // The walk's call: draw the settled state — dim and white glyph whenever art
            // exists, onTonal over the drawable's own backdrop when it doesn't.
            // The app's art-absent tonal placeholder step is skipped on purpose — its cover
            // is a bare ImageReceiver that needed it; ours is CoverImage, which owns the
            // placeholder, and the glyph's own back-colour circle covers the rest.
            float artAlpha = hasArt ? 1.0f : 0.0f;
            // The dim rides the glyph (the walk's rule): it exists for the cover-drawn
            // state's contrast, so a bare row (icon 4) keeps its cover untouched.
            if (hasArt && iconDrawable.getCurrentIcon() != 4) {
                layerPaint.setColor(0xFF000000);
                layerPaint.setAlpha((int) (77f * artAlpha));
                float radius = cover.getRadius();
                canvas.drawRoundRect(left, top, left + coverSize, top + coverSize, radius, radius, layerPaint);
            }
            iconDrawable.setColor(androidx.core.graphics.ColorUtils.blendARGB(colors.onTonal, 0xFFFFFFFF, artAlpha));
            iconDrawable.setBackColor(colors.tonal);
            iconDrawable.setHasOverlayImage(hasArt);
            iconDrawable.setBounds((int) left, (int) top, (int) (left + coverSize), (int) (top + coverSize));
            iconDrawable.draw(canvas);
            if (drawMini) {
                float transition = miniDrawable.getCurrentIcon() == 4
                        ? 1f - miniDrawable.getTransitionProgress() : 1f;
                if (transition <= 0f) {
                    drawMini = false;
                } else {
                    float cx = left + coverSize / 2f + dp(16);
                    float cy = top + coverSize / 2f + dp(16);
                    // Straight colors.background — the app blends toward its lifted composite
                    // by lift progress, a state our rows never hold; this is its rest value.
                    layerPaint.setColor(colors.background);
                    canvas.drawCircle(cx, cy, dp(12) * transition, layerPaint);
                    layerPaint.setColor(colors.accent);
                    canvas.drawCircle(cx, cy, dp(10) * transition, layerPaint);
                    int r = (int) (dp(10) * transition);
                    miniDrawable.setColor(colors.onAccent);
                    miniDrawable.setBounds((int) cx - r, (int) cy - r, (int) cx + r, (int) cy + r);
                    miniDrawable.draw(canvas);
                }
            }
        }

        private void kickCoverSpring() {
            if (springRunning) {
                return;
            }
            springRunning = true;
            springLastFrame = 0L;
            postOnAnimation(springFrame);
        }

        private final Runnable springFrame = new Runnable() {
            @Override
            public void run() {
                long now = SystemClock.elapsedRealtime();
                float dt = springLastFrame == 0L ? 0.016f : Math.min(0.064f, (now - springLastFrame) / 1000f);
                springLastFrame = now;
                boolean moved = coverSpring.step(dt);
                applyCoverRadius();
                if (moved && isAttachedToWindow()) {
                    postOnAnimation(this);
                } else {
                    springRunning = false;
                    springLastFrame = 0L;
                }
            }
        };

        private void applyCoverRadius() {
            float p = Math.max(0f, Math.min(1f, coverSpring.value));
            int r = Math.round(dp(22) + (dp(12) - dp(22)) * p);
            if (cover.getRadius() != r) {
                cover.setRadius(r);
            }
        }
    }

    /** The search-hit paint: the app's AccentSpan is a private inner class, ours rides the accent. */
    private static class AccentSpan extends android.text.style.CharacterStyle {

        private final int color;

        AccentSpan(int accentColor) {
            color = accentColor;
        }

        @Override
        public void updateDrawState(android.text.TextPaint tp) {
            tp.setColor(color);
        }
    }

    /** The old sheet's three-bar playing icon; the phase speed rides the track's BPM (Part C). */
    private class Equalizer extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private boolean playing;
        private float phase;
        private long lastFrame;

        Equalizer(Context context) {
            super(context);
        }

        void setPlaying(boolean value) {
            if (playing != value) {
                playing = value;
                lastFrame = 0;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            long now = SystemClock.elapsedRealtime();
            float dt = lastFrame == 0 ? 0.016f : Math.min(0.05f, (now - lastFrame) / 1000f);
            lastFrame = now;
            if (playing) {
                // The bars ride the track's tempo (decision 8): the wavy bar's own factor —
                // the audible BPM normalized to 120 and clamped to half–double (Phase 105's
                // RhythmController.barBpmFactor), 1.0 while nothing is published. The base
                // sits at 4.5 rad/s: the reader's r4 call — the old fixed-6 base ran even
                // slow songs fast, so the whole ladder stepped down a quarter.
                phase += 4.5f * RhythmController.barBpmFactor() * dt;
            }
            paint.setColor(colors.accent);
            float[] still = {6, 11, 8};
            float barW = dp(4);
            float gap = dp(3);
            float total = barW * 3 + gap * 2;
            float x = (getWidth() - total) / 2f;
            float bottom = getHeight();
            for (int k = 0; k < 3; k++) {
                float h = playing ? dp(5 + Math.abs((float) Math.sin(phase * 1.6f + k * 2.1f)) * 13) : dp(still[k]);
                rect.set(x, bottom - h, x + barW, bottom);
                canvas.drawRoundRect(rect, dp(2), dp(2), paint);
                x += barW + gap;
            }
            if (playing) {
                postInvalidateOnAnimation();
            } else {
                lastFrame = 0;
            }
        }
    }
}
