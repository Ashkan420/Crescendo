package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Unison, a community transcription service with its own anonymous API.
 *
 * <p>The direct endpoint answers for a title and artist; when it does not have the song a search
 * runs and its first hit is read instead. Either way the recording is checked against the query
 * before the lyrics are used, because the service matches on names alone.
 */
public final class UnisonSource implements LyricsSource {

    public static final String ID = "unison";

    private static final String BASE = "https://unison.boidu.dev";
    /** A curator id, which is what the profile path takes. */
    private static final Pattern KEY_ID = Pattern.compile("[0-9a-f]{16,128}");
    private static final Pattern LRC_TIME = Pattern.compile("\\[\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?]");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Unison";
    }

    @Override
    public int defaultPriority() {
        return 60;
    }

    @Override
    public int capabilities() {
        return CAP_WORD_SYNC | CAP_LINE_SYNC | CAP_PLAIN | CAP_CONTRIBUTOR;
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
            SourceResult direct = direct(query, timeoutMs);
            if (direct != null) {
                return direct;
            }
            SourceResult found = search(query, timeoutMs);
            return found == null ? SourceResult.miss() : found;
        } catch (IOException e) {
            return LyricsHttp.failure(e);
        } catch (Throwable e) {
            return SourceResult.unavailable(Failure.MALFORMED, e.getMessage(), false);
        }
    }

    /** The direct endpoint, or null when it has nothing (or nothing matching) for this song. */
    private SourceResult direct(LyricsQuery query, int timeoutMs) throws IOException {
        String url = BASE + "/lyrics?song=" + LyricsHttp.encode(query.title)
                + "&artist=" + LyricsHttp.encode(query.artist == null ? "" : query.artist);
        if (query.durationSec > 0) {
            url = url + "&duration=" + query.durationSec;
        }
        LyricsHttp.Response response = LyricsHttp.get(url, timeoutMs);
        if (response.code == 404) {
            return null;
        }
        if (response.code != 200) {
            return LyricsHttp.httpFailure(response.code, "Unison");
        }
        JSONObject root = LyricsHttp.json(response.body);
        JSONObject data = root == null ? null : root.optJSONObject("data");
        if (data == null || !matches(data, query)) {
            return null;
        }
        return payload(data);
    }

    /** The search endpoint, whose first matching hit is read in full. */
    private SourceResult search(LyricsQuery query, int timeoutMs) throws IOException {
        String text = (query.artist == null ? "" : query.artist + " ") + query.title;
        LyricsHttp.Response response =
                LyricsHttp.get(BASE + "/lyrics/search?q=" + LyricsHttp.encode(text.trim()), timeoutMs);
        if (response.code != 200) {
            return response.code == 404 ? null : LyricsHttp.httpFailure(response.code, "Unison");
        }
        JSONObject root = LyricsHttp.json(response.body);
        JSONArray data = root == null ? null : root.optJSONArray("data");
        if (data == null) {
            return null;
        }
        for (int i = 0; i < data.length(); i++) {
            JSONObject item = data.optJSONObject(i);
            if (item == null || !matches(item, query)) {
                continue;
            }
            String id = item.optString("id", null);
            if (TextUtils.isEmpty(id)) {
                continue;
            }
            SourceResult result = fetchById(id, timeoutMs);
            if (result != null) {
                return result;
            }
        }
        return null;
    }

    private SourceResult fetchById(String id, int timeoutMs) throws IOException {
        LyricsHttp.Response response =
                LyricsHttp.get(BASE + "/lyrics/" + LyricsHttp.encode(id), timeoutMs);
        if (response.code == 404) {
            return null;
        }
        if (response.code != 200) {
            return LyricsHttp.httpFailure(response.code, "Unison");
        }
        JSONObject root = LyricsHttp.json(response.body);
        JSONObject data = root == null ? null : root.optJSONObject("data");
        return data == null ? null : payload(data);
    }

    /**
     * Reads one answer's lyrics. The service says which format it sent, and the format is also
     * visible in the text itself, so either signal settles it. A format this reader has no lossless
     * converter for is refused rather than flattened.
     */
    private SourceResult payload(JSONObject data) {
        String lyrics = data.optString("lyrics", null);
        if (TextUtils.isEmpty(lyrics)) {
            return null;
        }
        String format = data.optString("format", "").toLowerCase(java.util.Locale.ROOT);
        LyricsDocument document;
        if ("ttml".equals(format) || looksLikeTtml(lyrics)) {
            document = LyricsParser.parseTtml(lyrics, displayName(), LyricsDocument.SOURCE_ONLINE);
        } else if ("lrc".equals(format) || LRC_TIME.matcher(lyrics).find()) {
            document = LyricsParser.parseLrc(lyrics, displayName(), LyricsDocument.SOURCE_ONLINE);
        } else if (format.isEmpty() || "plain".equals(format) || "txt".equals(format)) {
            document = LyricsParser.parsePlain(lyrics, displayName(), LyricsDocument.SOURCE_ONLINE);
        } else {
            return SourceResult.unavailable(Failure.MALFORMED,
                    "Unison sent " + format + " lyrics, which this plugin does not read", false);
        }
        if (document == null) {
            return SourceResult.unavailable(Failure.MALFORMED,
                    "Unison's lyrics could not be read", false);
        }
        return SourceResult.hit(document.withAttribution(attributionOf(data)), null);
    }

    private static boolean looksLikeTtml(String value) {
        return value.contains("<tt");
    }

    private LyricsDocument.Attribution attributionOf(JSONObject data) {
        JSONObject submitter = data.optJSONObject("submitter");
        String name = submitter == null ? null : submitter.optString("displayName", null);
        if (TextUtils.isEmpty(name)) {
            return new LyricsDocument.Attribution(displayName(), null, null, null, null, null, null);
        }
        String keyId = submitter.optString("keyId", null);
        String profile = keyId != null && KEY_ID.matcher(keyId).matches()
                ? BASE + "/curator/" + keyId
                : null;
        return new LyricsDocument.Attribution(displayName(), null, name, profile, null, null, null);
    }

    /** The service matches on names, so a hit is only used when it names this recording. */
    private static boolean matches(JSONObject item, LyricsQuery query) {
        String title = item.optString("song", null);
        if (TextUtils.isEmpty(title)) {
            title = item.optString("title", null);
        }
        String artist = item.optString("artist", null);
        if (TextUtils.isEmpty(title) || TextUtils.isEmpty(artist)) {
            return false;
        }
        if (!SpotifyCatalog.Matcher.normalize(title).equals(SpotifyCatalog.Matcher.normalize(query.title))) {
            return false;
        }
        String wanted = SpotifyCatalog.Matcher.normalize(query.artist);
        String candidate = SpotifyCatalog.Matcher.normalize(artist);
        return candidate.equals(wanted) || candidate.contains(wanted) || wanted.contains(candidate);
    }
}
