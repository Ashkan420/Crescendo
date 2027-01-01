package crescendo.player;

import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The source list as the settings leaves it: which sources there are, the order they are asked in,
 * and which of them are switched off.
 *
 * <p>A stored order keeps the user's moves and slots a source added later into the default order,
 * next to its nearest neighbour, rather than moving it to the end: see
 * {@code LyricsSourcePreferenceNormalizer.order} in the mobile project, which this follows.
 */
final class LyricsSources {

    private LyricsSources() {
    }

    /** Every source the plugin ships, in default priority order. */
    static List<LyricsSource> all() {
        ArrayList<LyricsSource> list = new ArrayList<>(7);
        list.add(new SpicyLyricsSource());
        list.add(new LrcRedSource());
        list.add(new AmllSource());
        list.add(new UnisonSource());
        list.add(new LrcMuxSource());
        list.add(new LrclibSource());
        Collections.sort(list, new Comparator<LyricsSource>() {
            @Override
            public int compare(LyricsSource a, LyricsSource b) {
                if (a.defaultPriority() != b.defaultPriority()) {
                    return a.defaultPriority() < b.defaultPriority() ? -1 : 1;
                }
                return a.id().compareTo(b.id());
            }
        });
        return list;
    }

    /** The default order's ids, which is what an empty stored order means. */
    static List<String> defaultOrder() {
        List<LyricsSource> list = all();
        ArrayList<String> ids = new ArrayList<>(list.size());
        for (LyricsSource source : list) {
            ids.add(source.id());
        }
        return ids;
    }

    /**
     * The stored order brought up to date with the sources there are now: unknown ids and repeats
     * dropped, and every known id the order lacks inserted after its nearest default neighbour
     * above it (first when it has none).
     */
    static List<String> normalizeOrder(String stored) {
        List<String> defaults = defaultOrder();
        List<String> parsed = parse(stored);
        if (parsed.isEmpty()) {
            return defaults;
        }
        Set<String> known = new HashSet<>(defaults);
        ArrayList<String> order = new ArrayList<>();
        for (String id : parsed) {
            if (known.contains(id) && !order.contains(id)) {
                order.add(id);
            }
        }
        for (int i = 0; i < defaults.size(); i++) {
            String id = defaults.get(i);
            if (order.contains(id)) {
                continue;
            }
            String preceding = null;
            for (int j = i - 1; j >= 0; j--) {
                if (order.contains(defaults.get(j))) {
                    preceding = defaults.get(j);
                    break;
                }
            }
            order.add(preceding == null ? 0 : order.indexOf(preceding) + 1, id);
        }
        return order;
    }

    /** The ids the user switched off, with unknown ones dropped. */
    static Set<String> disabled(String stored) {
        List<String> parsed = parse(stored);
        Set<String> known = new HashSet<>(defaultOrder());
        Set<String> out = new HashSet<>();
        for (String id : parsed) {
            if (known.contains(id)) {
                out.add(id);
            }
        }
        return out;
    }

    /** The order as the settings would show it, which is what a stored lookup is keyed on. */
    static String signature() {
        return join(normalizeOrder(PlayerConfig.getLyricsSourceOrder()))
                + "|" + join(disabled(PlayerConfig.getLyricsSourcesDisabled()));
    }

    /** The sources to ask, in the user's order, with every switch already applied. */
    static List<LyricsSource> enabled() {
        List<String> order = normalizeOrder(PlayerConfig.getLyricsSourceOrder());
        Set<String> off = disabled(PlayerConfig.getLyricsSourcesDisabled());
        HashMap<String, LyricsSource> byId = new HashMap<>();
        for (LyricsSource source : all()) {
            byId.put(source.id(), source);
        }
        ArrayList<LyricsSource> out = new ArrayList<>(order.size());
        for (String id : order) {
            LyricsSource source = byId.get(id);
            if (source != null && !off.contains(id)) {
                out.add(source);
            }
        }
        return out;
    }

    /**
     * Whether any source would be asked at all - what the source page's online switch shows:
     * the switch is on exactly when something here is active, and its off state is every
     * source hidden.
     */
    static boolean anyEnabled() {
        return !enabled().isEmpty();
    }

    /**
     * Whether the Spicy source is switched on. SpotifyCatalog's warm-up is its only consumer
     * (LrcRed matches on lrc.red's own endpoint), so gating the warm-up here is upstream
     * 0273be9's warm-up filter: a reader with Spicy off never pays an embed-page GET per session
     * for a token their ranking would not ask.
     */
    static boolean spicyEnabled() {
        for (LyricsSource source : enabled()) {
            if (SpicyLyricsSource.ID.equals(source.id())) {
                return true;
            }
        }
        return false;
    }

    /** Moves one id one place earlier in {@code order}; returns the new order. */
    static List<String> moveUp(List<String> order, String id) {
        ArrayList<String> out = new ArrayList<>(order);
        int index = out.indexOf(id);
        if (index > 0) {
            Collections.swap(out, index, index - 1);
        }
        return out;
    }

    /** Moves one id one place later in {@code order}; returns the new order. */
    static List<String> moveDown(List<String> order, String id) {
        ArrayList<String> out = new ArrayList<>(order);
        int index = out.indexOf(id);
        if (index >= 0 && index < out.size() - 1) {
            Collections.swap(out, index, index + 1);
        }
        return out;
    }

    static String join(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(id);
        }
        return sb.toString();
    }

    static String join(Set<String> ids) {
        ArrayList<String> sorted = new ArrayList<>(ids);
        Collections.sort(sorted);
        return join(sorted);
    }

    private static List<String> parse(String stored) {
        ArrayList<String> out = new ArrayList<>();
        if (TextUtils.isEmpty(stored)) {
            return out;
        }
        for (String piece : stored.split(",")) {
            String id = piece.trim().toLowerCase(Locale.ROOT);
            if (!id.isEmpty()) {
                out.add(id);
            }
        }
        return out;
    }

}
