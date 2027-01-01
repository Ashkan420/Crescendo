package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.regex.Pattern;

/**
 * The AMLL TTML DB, a community library of word-synced Apple-format documents.
 *
 * <p>Search is by title and artist, and a hit is only used when the names match outright: the
 * database carries many pressings of the same song and there is no duration to tell them apart, so
 * anything less than an exact title plus a contained artist is left alone. The document's author is
 * a GitHub account, which gives the footer a profile to credit.
 */
public final class AmllSource implements LyricsSource {

    public static final String ID = "amll_ttml_db";

    private static final String BASE = "https://api.amll.dev";
    private static final Pattern GITHUB_LOGIN = Pattern.compile("[A-Za-z0-9-]{1,39}");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "AMLL TTML DB";
    }

    @Override
    public int defaultPriority() {
        return 20;
    }

    @Override
    public int capabilities() {
        return CAP_WORD_SYNC | CAP_LINE_SYNC | CAP_TRANSLATION | CAP_TRANSLITERATION | CAP_CONTRIBUTOR;
    }

    @Override
    public boolean isConfigured() {
        return true;
    }

    @Override
    public String configurationProblem() {
        return null;
    }

    @Override
    public SourceResult fetch(LyricsQuery query, int timeoutMs) {
        if (query == null || !query.valid()) {
            return SourceResult.miss();
        }
        try {
            String url = BASE + "/v1/lyrics/search?trackName=" + LyricsHttp.encode(query.title)
                    + "&artistName=" + LyricsHttp.encode(query.artist == null ? "" : query.artist);
            LyricsHttp.Response response = LyricsHttp.get(url, timeoutMs);
            if (response.code == 404) {
                return SourceResult.miss();
            }
            if (response.code != 200) {
                return LyricsHttp.httpFailure(response.code, "AMLL");
            }
            JSONObject root = LyricsHttp.json(response.body);
            JSONObject data = root == null ? null : root.optJSONObject("data");
            JSONArray items = data == null ? null : data.optJSONArray("items");
            if (items == null) {
                return SourceResult.miss();
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null || !matches(item, query)) {
                    continue;
                }
                String id = item.optString("id", null);
                if (TextUtils.isEmpty(id)) {
                    continue;
                }
                SourceResult result = fetchById(id, authorOf(item), timeoutMs);
                if (result.isHit()) {
                    return result;
                }
                if (result.isUnavailable()) {
                    return result;
                }
            }
            return SourceResult.miss();
        } catch (IOException e) {
            return LyricsHttp.failure(e);
        } catch (Throwable e) {
            return SourceResult.unavailable(Failure.MALFORMED, e.getMessage(), false);
        }
    }

    private SourceResult fetchById(String id, LyricsDocument.Attribution attribution, int timeoutMs)
            throws IOException {
        LyricsHttp.Response response =
                LyricsHttp.get(BASE + "/v1/lyrics/get?id=" + LyricsHttp.encode(id), timeoutMs);
        if (response.code == 404) {
            return SourceResult.miss();
        }
        if (response.code != 200) {
            return LyricsHttp.httpFailure(response.code, "AMLL");
        }
        JSONObject root = LyricsHttp.json(response.body);
        if (root == null) {
            return malformed("AMLL sent an unreadable answer");
        }
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            data = root;
        }
        String ttml = firstTtml(data, "lyrics", "ttml", "content");
        if (ttml == null) {
            return malformed("AMLL sent no TTML document");
        }
        LyricsDocument document = LyricsParser.parseTtml(ttml, displayName(), LyricsDocument.SOURCE_ONLINE);
        if (document == null) {
            return malformed("AMLL's document could not be read");
        }
        return SourceResult.hit(document.withAttribution(attribution), "AMLL TTML DB");
    }

    /** The first of the candidate fields that actually carries a TTML document. */
    private static String firstTtml(JSONObject data, String... keys) {
        for (String key : keys) {
            String value = data.optString(key, null);
            if (!TextUtils.isEmpty(value) && value.contains("<tt")) {
                return value;
            }
        }
        return null;
    }

    /**
     * Titles must match outright; artists may be contained in one another because the database
     * writes collaborations differently from the player.
     */
    private static boolean matches(JSONObject item, LyricsQuery query) {
        String title = SpotifyCatalog.Matcher.normalize(query.title);
        String artist = SpotifyCatalog.Matcher.normalize(query.artist);
        JSONArray titles = item.optJSONArray("musicNames");
        if (titles == null) {
            return false;
        }
        boolean titleMatches = false;
        for (int i = 0; i < titles.length(); i++) {
            String candidate = titles.optString(i, null);
            if (candidate != null && SpotifyCatalog.Matcher.normalize(candidate).equals(title)) {
                titleMatches = true;
                break;
            }
        }
        if (!titleMatches) {
            return false;
        }
        JSONArray artists = item.optJSONArray("artistNames");
        if (artists == null) {
            return false;
        }
        for (int i = 0; i < artists.length(); i++) {
            String candidate = artists.optString(i, null);
            if (candidate == null) {
                continue;
            }
            String normalized = SpotifyCatalog.Matcher.normalize(candidate);
            if (normalized.equals(artist) || normalized.contains(artist) || artist.contains(normalized)) {
                return true;
            }
        }
        return false;
    }

    /** AMLL files a document by GitHub account, which gives the footer a profile and an avatar. */
    private LyricsDocument.Attribution authorOf(JSONObject item) {
        JSONArray names = item.optJSONArray("authorUsernames");
        String login = names == null ? null : names.optString(0, null);
        if (TextUtils.isEmpty(login) || !GITHUB_LOGIN.matcher(login).matches()) {
            return new LyricsDocument.Attribution(displayName(), "AMLL TTML DB",
                    null, null, null, null, new ArrayList<String>());
        }
        return new LyricsDocument.Attribution(displayName(), "AMLL TTML DB",
                null, null, login, "https://github.com/" + login, new ArrayList<String>());
    }

    private static SourceResult malformed(String message) {
        return SourceResult.unavailable(Failure.MALFORMED, message, false);
    }
}
