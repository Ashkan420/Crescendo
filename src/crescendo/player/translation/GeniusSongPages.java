package crescendo.player.translation;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import crescendo.player.LyricsHttp;
import crescendo.player.SpotifyCatalog;

/**
 * Shared Genius song search, record lookup and lyric page parsing, ported from the reference's
 * GeniusSongPages.kt (the translation half only — the romanization queries join when that work
 * comes back). What Genius answered is kept for a while and a request already out is waited for,
 * so lookups about the same song at the same moment share their searches, records and pages
 * instead of multiplying the burst Genius limits.
 */
public final class GeniusSongPages {

    private static final class Answer {
        final long at;
        final Object value;

        Answer(long at, Object value) {
            this.at = at;
            this.value = value;
        }
    }

    /** The remembered answers, least-recently-used first; failures are not kept. */
    private static final Map<String, Answer> ANSWERS =
            Collections.synchronizedMap(new LinkedHashMap<String, Answer>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Answer> eldest) {
                    return size() > MAX_ANSWERS;
                }
            });
    /** One lock per key, so a request already out is waited for instead of repeated. */
    private static final Map<String, Object> ASKING =
            Collections.synchronizedMap(new LinkedHashMap<String, Object>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
                    return size() > MAX_ANSWERS;
                }
            });

    /** Forgets every answer, so clearing a cache or trying again really asks Genius again. */
    public static void clear() {
        synchronized (ANSWERS) {
            ANSWERS.clear();
        }
    }

    /**
     * The answer for {@code key}, from a recent one or a request already out. Genius's own
     * answers (search, record, page) live this way; a lookup that failed throws and stays out.
     */
    private static <T> T remembered(String key, Fetch<T> fetch) throws Exception {
        Object lock;
        synchronized (ASKING) {
            lock = ASKING.get(key);
            if (lock == null) {
                lock = new Object();
                ASKING.put(key, lock);
            }
        }
        synchronized (lock) {
            synchronized (ANSWERS) {
                Answer kept = ANSWERS.get(key);
                if (kept != null && System.currentTimeMillis() - kept.at < ANSWER_MS) {
                    @SuppressWarnings("unchecked")
                    T value = (T) kept.value;
                    return value;
                }
            }
            T value = fetch.get();
            synchronized (ANSWERS) {
                ANSWERS.put(key, new Answer(System.currentTimeMillis(), value));
            }
            return value;
        }
    }

    private interface Fetch<T> {
        T get() throws Exception;
    }

    // --- Search --------------------------------------------------------------------------------

    /**
     * The songs Genius's multi-search finds for the track, deduplicated, romanization pages
     * last. A search where every query failed throws instead of answering "no hits", so an
     * outage is never read as a missing translation.
     */
    public static List<JSONObject> search(String title, String artist) throws Exception {
        String cleanTitle = title.replaceAll(BRACKETED.pattern(), "").trim();
        String cleanArtist = artist.replaceAll(BRACKETED.pattern(), "").trim();
        // Several credited artists ("ROSÉ, Bruno Mars") can bury the song under its translation
        // pages; the first artist alone finds it.
        String firstArtist = null;
        for (String piece : artist.split(ARTIST_SEPARATOR)) {
            piece = piece.trim();
            if (!piece.isEmpty() && !piece.equals(artist.trim())) {
                firstArtist = piece;
                break;
            }
        }
        // A title's other name in brackets ("ヤラララ(YARARARA)"): Genius's search may find the
        // song by it alone when the whole title finds nothing.
        String otherName = null;
        List<String> alternates = alternateTitles(title);
        if (!alternates.isEmpty()) {
            otherName = alternates.get(0) + " " + (firstArtist != null ? firstArtist : cleanArtist);
        }
        List<String> queries = new ArrayList<>();
        queries.add(title + " " + artist);
        queries.add(cleanTitle + " " + cleanArtist);
        if (firstArtist != null) {
            queries.add(cleanTitle + " " + firstArtist);
        }
        if (otherName != null && !otherName.trim().isEmpty()) {
            queries.add(otherName);
        }
        List<JSONObject> hits = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        Exception failure = null;
        for (String query : queries) {
            if (query.trim().isEmpty()) {
                continue;
            }
            try {
                String url = "https://genius.com/api/search/multi?q=" + LyricsHttp.encode(query.trim());
                JSONObject body = getJson(url);
                JSONArray sections = body == null ? null : body.optJSONObject("response") == null
                        ? null : body.optJSONObject("response").optJSONArray("sections");
                if (sections != null) {
                    for (int s = 0; s < sections.length(); s++) {
                        JSONObject section = sections.optJSONObject(s);
                        if (section == null) {
                            continue;
                        }
                        String type = str(section, "type");
                        if (!"top_hit".equals(type) && !"song".equals(type)) {
                            continue;
                        }
                        JSONArray sectionHits = section.optJSONArray("hits");
                        if (sectionHits == null) {
                            continue;
                        }
                        for (int h = 0; h < sectionHits.length(); h++) {
                            JSONObject hit = sectionHits.optJSONObject(h);
                            if (hit == null || hit.optJSONObject("result") == null) {
                                continue;
                            }
                            JSONObject result = hit.optJSONObject("result");
                            long id = result.optLong("id", -1);
                            if (id < 0 || !isSong(result) || !seen.add(id)) {
                                continue;
                            }
                            hits.add(result);
                        }
                    }
                }
            } catch (Exception e) {
                failure = e;
            }
            // The song itself is all a translation lookup needs: no more queries once found.
            boolean found = false;
            for (JSONObject hit : hits) {
                if (!isRomanization(hit) && ours(hit, title, artist)) {
                    found = true;
                    break;
                }
            }
            if (found) {
                break;
            }
        }
        if (hits.isEmpty() && failure != null) {
            throw failure;
        }
        hits.sort((p, q) -> Boolean.compare(isRomanization(p), isRomanization(q)));
        return hits;
    }

    /**
     * The search hits that are the song itself (not a romanization, translation or another
     * song), best first: a title that matches outright before one that only holds the other
     * ("Lemon" before "Lemon (Remix)").
     */
    public static List<JSONObject> originals(List<JSONObject> hits, String title, String artist) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        int aliasLookups = 0;
        for (JSONObject hit : hits) {
            if (isRomanization(hit) || !sameTitle(hit, title)) {
                continue;
            }
            if (sameArtist(hit, artist)) {
                out.add(hit);
                continue;
            }
            // The artist may be filed under another name: Genius's "Official髭男dism" is the
            // player's "Official HIGE DANdism". Its record lists the others; asked of a few hits only.
            if (aliasLookups++ < MAX_ALIAS_LOOKUPS && aliasOf(hit, artist)) {
                out.add(hit);
            }
        }
        out.sort((p, q) -> Boolean.compare(exactTitle(q, title), exactTitle(p, title)));
        return out;
    }

    /** The song's own page record from a search, or null when Genius has none that's ours. */
    public static JSONObject original(String title, String artist) throws Exception {
        List<JSONObject> found = originals(search(title, artist), title, artist);
        return found.isEmpty() ? null : found.get(0);
    }

    /** The song's record (its translation_songs among the fields), or null; failures throw. */
    public static JSONObject record(long songId) throws Exception {
        JSONObject body = getJson("https://genius.com/api/songs/" + songId);
        return body == null || body.optJSONObject("response") == null
                ? null : body.optJSONObject("response").optJSONObject("song");
    }

    /**
     * A page's lyrics as text, section headers ("[Chorus]") kept. A page that couldn't be read
     * (limited, server error, no connection) throws; a missing page is null.
     */
    public static String textAt(String url) throws Exception {
        if (url == null || url.trim().isEmpty()) {
            return null;
        }
        String text = remembered("page:" + url, () -> {
            LyricsHttp.Response response = LyricsHttp.getWithHeaders(url, PAGE_TIMEOUT_MS,
                    "User-Agent", BROWSER_UA);
            if (response.code != 200 && response.code != 404) {
                throw new IOException("Genius returned HTTP " + response.code);
            }
            String html = response.code == 200 && response.body != null ? response.body : "";
            String lyrics = geniusLyricsText(html);
            return lyrics.isEmpty() ? null : lyrics;
        });
        return text == null || text.trim().isEmpty() ? null : text;
    }

    // --- Hit judgement -------------------------------------------------------------------------

    /** A song, not an album: an album's id is a different id space and would fetch another song. */
    private static boolean isSong(JSONObject hit) {
        String type = str(hit, "_type").isEmpty() ? str(hit, "type") : str(hit, "_type");
        return type.isEmpty() || "song".equals(type);
    }

    /** Only entries that claim to be romanizations: the original-script page is no use. */
    static boolean isRomanization(JSONObject hit) {
        String language = str(hit, "language").toLowerCase(java.util.Locale.ROOT);
        if (ROMAN_LANGUAGES.contains(language)) {
            return true;
        }
        String[] fields = {str(hit, "title"), str(hit, "full_title"), str(hit, "title_with_featured"), artistOf(hit)};
        for (String field : fields) {
            if (field != null && ROMAN_HINT.matcher(field).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a search hit is the song that was asked for. One title holds the other, whole or
     * with their bracketed parts (featured credits, alternate titles) set aside. Any one of our
     * credited artists in Genius's credits, featured ones included, is enough: a producer can be
     * filed under another name (the player's "32ki" is Genius's "サツキ (Satsuki)").
     */
    static boolean ours(JSONObject hit, String title, String artist) {
        return sameTitle(hit, title) && sameArtist(hit, artist);
    }

    /**
     * One title holds the other, whole or without their bracketed parts, and the hit isn't
     * another version of the song ("Spring Day (Japanese Ver.)", "Pretender - Acoustic Ver"):
     * one has lines of its own, which neither pair nor time with the song's.
     */
    private static boolean sameTitle(JSONObject hit, String title) {
        String theirTitle = str(hit, "title");
        boolean held = holds(norm(theirTitle), norm(title))
                || holds(norm(stripBrackets(theirTitle)), norm(stripBrackets(title)));
        // Or the two share a name in brackets outright: "ヤラララ(YARARARA)" and "やラララ (YARARARA)".
        boolean named = !held;
        if (named) {
            named = false;
            for (String ours : alternateTitles(title)) {
                String oursNorm = norm(ours);
                if (oursNorm.isEmpty()) {
                    continue;
                }
                for (String theirs : alternateTitles(theirTitle)) {
                    if (theirs.contains(oursNorm)) {
                        named = true;
                        break;
                    }
                }
                if (named) {
                    break;
                }
            }
        }
        return (held || named) && !otherVersion(theirTitle, title);
    }

    private static boolean holds(String a, String b) {
        return !a.isEmpty() && !b.isEmpty() && (a.equals(b) || a.contains(b) || b.contains(a));
    }

    private static boolean exactTitle(JSONObject hit, String title) {
        String theirs = str(hit, "title");
        return norm(theirs).equals(norm(title)) || norm(stripBrackets(theirs)).equals(norm(stripBrackets(title)));
    }

    /** A title's other names in brackets; not featured credits or version notes. */
    private static List<String> alternateTitles(String title) {
        List<String> out = new ArrayList<>();
        Matcher matcher = BRACKETED.matcher(title);
        while (matcher.find()) {
            String inner = title.substring(matcher.start() + 1, matcher.end() - 1).trim();
            if (inner.length() >= 2 && !CREDIT.matcher(inner).find() && !VERSION.matcher(inner).find()) {
                out.add(inner);
            }
        }
        return out;
    }

    private static boolean sameArtist(JSONObject hit, String artist) {
        String who = norm(artistOf(hit));
        String asked = norm(artist);
        if (asked.isEmpty() || who.isEmpty() || asked.contains(who) || who.contains(asked)) {
            return true;
        }
        String credits = str(hit, "artist_names").isEmpty() ? artistOf(hit) : str(hit, "artist_names");
        for (String piece : artist.split(ARTIST_SEPARATOR)) {
            String norm = norm(piece);
            if (norm.length() >= 2 && credits.contains(norm)) {
                return true;
            }
        }
        return false;
    }

    /** Whether one of {@code artist}'s names is among the hit's primary artist's alternate names on Genius. */
    private static boolean aliasOf(JSONObject hit, String artist) throws Exception {
        JSONObject primary = hit.optJSONObject("primary_artist");
        long id = primary == null ? -1 : primary.optLong("id", -1);
        if (id < 0) {
            return false;
        }
        JSONObject body;
        try {
            body = getJson("https://genius.com/api/artists/" + id);
        } catch (Exception e) {
            return false;
        }
        if (body == null || body.optJSONObject("response") == null
                || body.optJSONObject("response").optJSONObject("artist") == null) {
            return false;
        }
        JSONArray aliases = body.optJSONObject("response").optJSONObject("artist").optJSONArray("alternate_names");
        if (aliases == null) {
            return false;
        }
        List<String> names = new ArrayList<>();
        for (int i = 0; i < aliases.length(); i++) {
            if (aliases.isNull(i)) {
                continue;
            }
            String alias = norm(aliases.optString(i, ""));
            if (alias.length() >= 2) {
                names.add(alias);
            }
        }
        for (String piece : artist.split(ARTIST_SEPARATOR)) {
            String name = norm(piece);
            if (name.length() < 2) {
                continue;
            }
            for (String alias : names) {
                if (alias.equals(name) || alias.contains(name) || name.contains(alias)) {
                    return true;
                }
            }
        }
        return false;
    }

    // --- Page text -----------------------------------------------------------------------------

    /**
     * The lyrics on a Genius song page: the text of every {@code data-lyrics-container} div,
     * which nest divs of their own (a header with a translations menu, annotations). Parts marked
     * {@code data-exclude-from-selection} are page furniture, not lyrics, and are skipped.
     */
    private static String geniusLyricsText(String html) {
        StringBuilder out = new StringBuilder();
        Pattern open = Pattern.compile("<div[^>]*data-lyrics-container=[\"']true[\"'][^>]*>",
                Pattern.CASE_INSENSITIVE);
        Pattern tag = Pattern.compile("<(/?)([a-zA-Z0-9]+)([^>]*)>");
        Matcher opener = open.matcher(html);
        int from = 0;
        while (opener.find(from)) {
            int at = opener.end();
            int depth = 1;
            int excludedAt = -1;
            while (depth > 0) {
                Matcher next = tag.matcher(html);
                if (!next.find(at)) {
                    break;
                }
                int start = next.start();
                if (excludedAt < 0) {
                    out.append(html, at, start);
                }
                at = next.end();
                String name = next.group(2).toLowerCase(java.util.Locale.ROOT);
                boolean closing = "/".equals(next.group(1));
                if ("br".equals(name)) {
                    if (excludedAt < 0) {
                        out.append('\n');
                    }
                    continue;
                }
                if (!NESTING_TAGS.contains(name) || next.group(3).trim().endsWith("/")) {
                    continue;
                }
                if (closing) {
                    depth--;
                    if (depth == excludedAt) {
                        excludedAt = -1;
                    }
                } else {
                    if (excludedAt < 0 && next.group(3).contains("data-exclude-from-selection=\"true\"")) {
                        excludedAt = depth;
                    }
                    depth++;
                }
            }
            out.append('\n');
            from = at;
            if (from >= html.length()) {
                break;
            }
        }
        String text = out.toString()
                .replace("&amp;", "&").replace("&#x27;", "'").replace("&#39;", "'").replace("&quot;", "\"");
        String[] lines = text.split("\n", -1);
        StringBuilder joined = new StringBuilder();
        int blanks = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                blanks++;
                continue;
            }
            if (joined.length() > 0) {
                for (int i = 0; i < Math.min(2, blanks + 1); i++) {
                    joined.append('\n');
                }
            }
            blanks = 0;
            joined.append(trimmed);
        }
        return joined.toString();
    }

    /** Tags that open and close around content; void and inline tags don't change the nesting that matters. */
    private static final Set<String> NESTING_TAGS = new HashSet<>(java.util.Arrays.asList(
            "div", "span", "a", "i", "b", "em", "strong", "p", "button", "ul", "li", "svg",
            "path", "label", "section"));

    // --- Plumbing ------------------------------------------------------------------------------

    /**
     * Genius's front answers our plugin User-Agent with HTTP 401, so the JSON endpoints carry
     * Genius's own referer and a browser one. A missing page is null; any other refusal (rate
     * limit, server error) throws, so it isn't taken for a missing page.
     */
    private static JSONObject getJson(String url) throws Exception {
        return remembered("json:" + url, () -> {
            LyricsHttp.Response response = LyricsHttp.getWithHeaders(url, PAGE_TIMEOUT_MS,
                    "Referer", "https://genius.com/", "User-Agent", BROWSER_UA);
            if (response.code == 404) {
                return null;
            }
            if (response.code < 200 || response.code >= 300) {
                throw new IOException("Genius returned HTTP " + response.code);
            }
            return LyricsHttp.json(response.body);
        });
    }

    private static String artistOf(JSONObject hit) {
        JSONObject primary = hit.optJSONObject("primary_artist");
        return primary == null ? "" : str(primary, "name");
    }

    /**
     * The reference's GeniusSongPages.norm: the matcher's normalize, spaces folded away, hiragana
     * folded into katakana — a title is written either way ("ヤラララ", Genius's "やラララ").
     */
    private static String norm(String s) {
        String normalized = SpotifyCatalog.Matcher.normalize(s == null ? "" : s).replace(" ", "");
        StringBuilder out = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            out.append(c >= 'ぁ' && c <= 'ゖ' ? (char) (c + 0x60) : c);
        }
        return out.toString();
    }

    private static String stripBrackets(String title) {
        return title == null ? "" : title.replaceAll(BRACKETED.pattern(), "");
    }

    private static String str(JSONObject object, String name) {
        if (object == null || object.isNull(name)) {
            return "";
        }
        String value = object.optString(name, "");
        return value == null ? "" : value;
    }

    /** Whether {@code theirs} names a version (in brackets or after a dash) that {@code ours} doesn't. */
    static boolean otherVersion(String theirs, String ours) {
        List<String> extras = new ArrayList<>();
        Matcher matcher = BRACKETED.matcher(theirs == null ? "" : theirs);
        while (matcher.find()) {
            extras.add(matcher.group());
        }
        String after = theirs == null ? "" : theirs;
        int dash = after.indexOf(" - ");
        if (dash >= 0 && !after.substring(dash + 3).isEmpty()) {
            extras.add(after.substring(dash + 3));
        }
        String lower = ours == null ? "" : ours.toLowerCase(java.util.Locale.ROOT);
        for (String extra : extras) {
            if (SAME_RECORDING.matcher(extra).find()) {
                continue;
            }
            Matcher versions = VERSION.matcher(extra);
            while (versions.find()) {
                if (!lower.contains(versions.group().toLowerCase(java.util.Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    // --- Constants (GeniusSongPages.kt companion) ----------------------------------------------

    /** Long enough for one song's lookups to share; short enough that an edited page shows up. */
    private static final long ANSWER_MS = 10 * 60_000L;
    private static final int MAX_ANSWERS = 64;
    /** Artist records asked for alternate names per lookup: the first title matches are the likely ones. */
    private static final int MAX_ALIAS_LOOKUPS = 2;
    /** A credit in a title's brackets, not another name for it. */
    private static final Pattern CREDIT =
            Pattern.compile("^(?:feat\\.?|ft\\.?|with|prod\\.?|from)\\b", Pattern.CASE_INSENSITIVE);
    /** What names another version of a song in its title. */
    private static final Pattern VERSION = Pattern.compile(
            "\\b(?:ver(?:sion)?\\b\\.?|remix|live|acoustic|instrumental|inst\\.|sped up|slowed|tv size|demo)",
            Pattern.CASE_INSENSITIVE);
    /** Version notes that keep the recording: "(Deluxe Version)", "(Taylor's Version)", "(2015 Remaster)". */
    private static final Pattern SAME_RECORDING = Pattern.compile(
            "deluxe|expanded|edition|taylor|explicit|clean|remaster|anniversary|original|album|single",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ROMAN_HINT =
            Pattern.compile("romani[sz]ed|romani[sz]ation|\\bromaji\\b", Pattern.CASE_INSENSITIVE);
    private static final Set<String> ROMAN_LANGUAGES =
            new HashSet<>(java.util.Arrays.asList("romanization", "romanized"));
    private static final Pattern BRACKETED = Pattern.compile("[(\\[{].*?[)\\]}]");
    /** Between the names in a player's artist credit: "32ki, Hatsune Miku & 重音テト". */
    private static final String ARTIST_SEPARATOR = "\\s*(?:,|&|、|/|×|\\bfeat\\.?|\\bft\\.?|\\bx\\b)\\s*";
    /** Genius's front answers a non-browser agent with HTTP 401; this is the reference's UA. */
    private static final String BROWSER_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36";
    /** The reference's OkHttp default budget, the same one the providers ride. */
    private static final int PAGE_TIMEOUT_MS = 12000;

    private GeniusSongPages() {
    }
}
