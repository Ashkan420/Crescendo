package crescendo.player;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.core.content.ContextCompat;

import com.exteragram.messenger.preferences.BasePreferencesActivity;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The source manager, shaped after the host's own pill-stack page
 * ({@code PillStackPreferencesActivity}): an Active section and a Hidden section, a click moves a
 * source between them, the active rows drag to reorder, and an action-bar reset item appears while
 * the layout deviates from the default. This is Phase 11's drag-to-reorder, finally as it should
 * have shipped.
 *
 * <p>The mechanics are the host's verbatim: a section is wrapped in
 * {@code adapter.whiteSectionStart/End} (the card look) and its rows in
 * {@code adapter.reorderSectionStart/End}, and the drag handle is nothing more than the
 * {@code list_reorder} drawable on {@code UItem.object2}, which the adapter tints and draws on
 * the row. One deliberate divergence from the host: only the Active section is a reorder section,
 * so hidden rows show without the handle and only active rows drag — the host wraps both.
 *
 * <p>Storage is our two-key model, not the host's two-list model: one stored order that keeps
 * every id in place, disabled or not, plus the disabled set. Re-enabling a hidden source therefore
 * restores its old slot, which the host cannot do (it appends). A finished drag splices the
 * disabled ids back into their slots so hiding something and later reordering never evicts it.
 * The Reset row at the foot of the page is the one way back to the shipped arrangement - it
 * replaced an action-bar item that only showed while the layout deviated and was easy to miss.
 */
public class PlayerSourcesOrganizer extends BasePreferencesActivity {

    /** The open page, so {@code PlayerHook.stop()} can close it on unload. */
    static PlayerSourcesOrganizer instance;

    /** Row id → source id, rebuilt on every fill; the UItem ids must be stable across fills. */
    private final Map<Integer, String> rowSourceIds = new HashMap<>();
    /** Source id → row id, assigned once; row ids start at 100 so they never collide with 0 or the host's 1000. */
    private final Map<String, Integer> sourceRowIds = new HashMap<>();

    /** The page-head rows: the online switch above the Spicy key, ids no source row can take. */
    private static final int ROW_ONLINE = 1;
    private static final int ROW_KEY = 2;
    private static final int ROW_RESET = 3;

    private android.graphics.drawable.Drawable reorderIcon;
    private int activeSectionId = -1;

    public PlayerSourcesOrganizer() {
        int next = 100;
        for (String id : LyricsSources.defaultOrder()) {
            sourceRowIds.put(id, next++);
        }
    }

    @Override
    public View createView(Context context) {
        instance = this;
        View view = super.createView(context);

        UniversalRecyclerView listView = getListView$TMessagesProj();
        if (listView != null) {
            listView.allowReorder(true);
            listView.listenReorder((sectionId, items) -> updateConfigFromReorder(sectionId, items));
        }
        return view;
    }

    @Override
    public void onFragmentDestroy() {
        if (instance == this) {
            instance = null;
        }
        super.onFragmentDestroy();
    }

    @Override
    public String getTitle() {
        return PlayerStrings.get("sources_organizer_title");
    }

    @Override
    public void fillItems(ArrayList<UItem> list, UniversalAdapter adapter) {
        if (reorderIcon == null) {
            reorderIcon = ContextCompat.getDrawable(getContext(), R.drawable.list_reorder);
        }
        rowSourceIds.clear();

        List<String> order = LyricsSources.normalizeOrder(PlayerConfig.getLyricsSourceOrder());
        Set<String> off = LyricsSources.disabled(PlayerConfig.getLyricsSourcesDisabled());
        ArrayList<String> active = new ArrayList<>();
        ArrayList<String> hidden = new ArrayList<>();
        for (String id : order) {
            (off.contains(id) ? hidden : active).add(id);
        }

        // The page head: the online switch first - on exactly when something is active, its off
        // state being every source hidden - then the Spicy key row, then the explainers.
        UItem online = UItem.asSwitch(ROW_ONLINE, PlayerStrings.get("sources_online"));
        online.setChecked(!active.isEmpty());
        list.add(online);
        list.add(UItem.asButton(ROW_KEY, PlayerStrings.get("sources_key")));
        list.add(UItem.asShadow(PlayerStrings.get("sources_online_info")));

        // The cascade explainer used to live on the Python sub-page this page replaced.
        list.add(UItem.asShadow(PlayerStrings.get("sources_intro")));

        activeSectionId = -1;
        if (!active.isEmpty()) {
            adapter.whiteSectionStart();
            list.add(UItem.asHeader(PlayerStrings.get("sources_active")));
            activeSectionId = adapter.reorderSectionStart();
            for (String id : active) {
                list.add(sourceRow(id, true));
            }
            adapter.reorderSectionEnd();
            adapter.whiteSectionEnd();
            list.add(UItem.asShadow(PlayerStrings.get("sources_info")));
        }
        if (!hidden.isEmpty()) {
            adapter.whiteSectionStart();
            list.add(UItem.asHeader(PlayerStrings.get("sources_hidden")));
            for (String id : hidden) {
                list.add(sourceRow(id, false));
            }
            adapter.whiteSectionEnd();
            list.add(UItem.asShadow(PlayerStrings.get("sources_hidden_info")));
        }

        list.add(UItem.asButton(ROW_RESET, PlayerStrings.get("sources_reset")));
    }

    private UItem sourceRow(String sourceId, boolean draggable) {
        int rowId = sourceRowIds.get(sourceId);
        rowSourceIds.put(rowId, sourceId);
        UItem item = UItem.asButton(rowId, PlayerHook.lyricsSourceName(sourceId));
        // The handle is just the drawable on object2; hidden rows leave it out.
        if (draggable) {
            item.object2 = reorderIcon;
        }
        return item;
    }

    @Override
    public void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ROW_ONLINE) {
            toggleOnline(item);
            return;
        }
        if (item.id == ROW_KEY) {
            showKeyDialog();
            return;
        }
        if (item.id == ROW_RESET) {
            resetToDefault();
            return;
        }
        String sourceId = rowSourceIds.get(item.id);
        if (sourceId == null) {
            return;
        }
        Set<String> off = LyricsSources.disabled(PlayerConfig.getLyricsSourcesDisabled());
        if (off.contains(sourceId)) {
            off.remove(sourceId);
            // A hand-pulled source while everything was hidden is the reader restoring things
            // themselves - the arrangement the hide-all remembered no longer describes anything.
            PlayerConfig.clearSourcesSnapshot();
        } else {
            off.add(sourceId);
        }
        PlayerConfig.setLyricsSourcesDisabled(LyricsSources.join(off));
        saveAndRefresh();
    }

    /**
     * The online switch: off remembers the arrangement and hides every source, on puts the
     * remembered one back. The switch's checked state is never stored - it is whatever the
     * zones show, so a manual hide of the last source reads as off without any extra write.
     */
    private void toggleOnline(UItem item) {
        List<String> order = LyricsSources.normalizeOrder(PlayerConfig.getLyricsSourceOrder());
        Set<String> off = LyricsSources.disabled(PlayerConfig.getLyricsSourcesDisabled());
        boolean anyActive = order.size() > off.size();
        if (anyActive) {
            PlayerConfig.snapshotSourcesDisabled();
            PlayerConfig.setLyricsSourcesDisabled(LyricsSources.join(order));
        } else {
            PlayerConfig.restoreSourcesDisabled();
        }
        // The cell's own flip for the frame before the rebuild lands the config's truth.
        item.checked = !anyActive;
        saveAndRefresh();
    }

    /** The Spicy key: one input dialog, saved straight into the config the source reads. */
    private void showKeyDialog() {
        Context activity = getParentActivity();
        if (activity == null) {
            return;
        }
        final EditText input = new EditText(activity);
        input.setText(PlayerConfig.getSpicyKey());
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine(true);
        LinearLayout wrap = new LinearLayout(activity);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8),
                AndroidUtilities.dp(24), AndroidUtilities.dp(0));
        wrap.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(PlayerStrings.get("sources_key"));
        builder.setMessage(PlayerStrings.get("sources_key_hint"));
        builder.setView(wrap);
        builder.setPositiveButton(LocaleController.getString(R.string.Save), (d, w) ->
                PlayerConfig.setSpicyKey(input.getText() == null ? "" : input.getText().toString()));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.show();
    }

    /** A finished drag in the Active section: write the new order back, disabled ids in place. */
    private void updateConfigFromReorder(Integer sectionId, ArrayList<UItem> items) {
        if (sectionId == null || activeSectionId < 0 || sectionId != activeSectionId) {
            return;
        }
        ArrayList<String> dragged = new ArrayList<>(items.size());
        for (UItem item : items) {
            String sourceId = rowSourceIds.get(item.id);
            if (sourceId != null) {
                dragged.add(sourceId);
            }
        }
        List<String> order = LyricsSources.normalizeOrder(PlayerConfig.getLyricsSourceOrder());
        Set<String> off = LyricsSources.disabled(PlayerConfig.getLyricsSourcesDisabled());
        // The drag only ever reorders the active rows, so the delivered list must carry every
        // active id; anything else means the sections drifted and the fill has to run first.
        if (dragged.size() != order.size() - off.size()) {
            return;
        }
        // Disabled ids keep the slots they had: walk the stored order and lay the dragged ids
        // over the active ones in the new sequence.
        ArrayList<String> out = new ArrayList<>(order.size());
        int index = 0;
        for (String id : order) {
            out.add(off.contains(id) ? id : dragged.get(index++));
        }
        PlayerConfig.setLyricsSourceOrder(LyricsSources.join(out));
        saveAndRefresh();
    }

    private void resetToDefault() {
        // An empty order IS the default as far as the normalizer is concerned, and an empty
        // disabled set re-enables everything - which is also the reset's promise, so a hide-all
        // arrangement the online switch remembered is voided with it.
        PlayerConfig.setLyricsSourceOrder("");
        PlayerConfig.setLyricsSourcesDisabled("");
        PlayerConfig.clearSourcesSnapshot();
        saveAndRefresh();
    }

    private void saveAndRefresh() {
        PlayerHook.refreshLyricsSettings();
        UniversalRecyclerView listView = getListView$TMessagesProj();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }
}
