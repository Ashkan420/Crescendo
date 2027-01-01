package crescendo.player.translation;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The human translation of one song from Genius, ported from the reference's
 * GeniusTranslationSource.kt: the song's own page is found by search, the pages Genius links to
 * it in the target language are read out of the record's {@code translation_songs}, and the
 * first translation page that pairs with the original's lines wins. A lookup that couldn't
 * finish (Genius limiting or unreachable) throws, so it is never remembered as missing.
 */
public final class GeniusTranslationSource {

    private GeniusTranslationSource() {
    }

    /** The song's translation into {@code target}, or null when Genius has none that pairs. */
    public static GeniusTranslationPair find(String title, String artist, String target) throws Exception {
        List<JSONObject> hits = GeniusSongPages.search(title, artist);
        for (JSONObject hit : GeniusSongPages.originals(hits, title, artist)) {
            long id = hit.optLong("id", -1);
            if (id < 0) {
                continue;
            }
            JSONObject song = GeniusSongPages.record(id);
            if (song == null) {
                continue;
            }
            List<JSONObject> linked = linkedTranslations(song, target);
            if (linked.isEmpty()) {
                continue;
            }
            String songUrl = song.optString("url", "");
            String original = songUrl.isEmpty() ? null : GeniusSongPages.textAt(songUrl);
            if (original == null) {
                continue;
            }
            // The first page that pairs with the original; a sung cover in the same language has
            // its own lines and pairs with little or nothing.
            for (JSONObject page : linked) {
                String pageUrl = page.optString("url", "");
                String translated = pageUrl.isEmpty() ? null : GeniusSongPages.textAt(pageUrl);
                if (translated == null) {
                    continue;
                }
                GeniusTranslationPair pair = GeniusTranslationPair.fromText(
                        original, translated, song.optString("language", null));
                if (pair != null) {
                    return pair;
                }
            }
        }
        return null;
    }

    /**
     * The pages linked to the song in the target language. Their language field decides which
     * are in it; ones titled as a translation go first, and a sung "official English version" or
     * cover, which has lyrics of its own rather than a translation, is left out.
     */
    static List<JSONObject> linkedTranslations(JSONObject song, String target) {
        List<JSONObject> out = new ArrayList<>();
        org.json.JSONArray linked = song.optJSONArray("translation_songs");
        if (linked == null) {
            return out;
        }
        List<JSONObject> candidates = new ArrayList<>();
        for (int i = 0; i < linked.length(); i++) {
            JSONObject page = linked.optJSONObject(i);
            if (page == null) {
                continue;
            }
            String pageTitle = page.optString("title", "");
            if (COVER.matcher(pageTitle).find()) {
                continue;
            }
            String language = page.optString("language", "");
            // Genius files the language by name ("English") as often as by code; the common map
            // takes the name, the code normaliser takes the rest.
            String code = null;
            for (java.util.Map.Entry<String, String> entry : TranslationLanguages.COMMON.entrySet()) {
                if (entry.getValue().equalsIgnoreCase(language)) {
                    code = entry.getKey();
                    break;
                }
            }
            if (code == null) {
                code = TranslationLanguages.code(language);
            }
            String wanted = TranslationLanguages.code(target);
            if (code == null || wanted == null || !code.equals(wanted)) {
                continue;
            }
            candidates.add(page);
        }
        // Ones titled as a translation go first.
        candidates.sort((p, q) -> Boolean.compare(
                q.optString("title", "").toLowerCase(java.util.Locale.ROOT).contains("translat"),
                p.optString("title", "").toLowerCase(java.util.Locale.ROOT).contains("translat")));
        out.addAll(candidates);
        return out;
    }

    /** "Version" and "cover" in a linked page's title: a sung page, not a translation. */
    private static final Pattern COVER = Pattern.compile("\\b(version|cover)\\b",
            Pattern.CASE_INSENSITIVE);
}
