package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * lrc.red, which serves Apple Music's lyric TTML by ISRC.
 *
 * <p>Its site search finds recordings by title and artist; those hits go through the same
 * {@link SpotifyCatalog} matcher the Spicy source uses, so a live take or a remix of the song is
 * refused rather than answered with the studio version's lyrics. The recordings it has are then
 * read one by one, and the song's own {@code song.json} says whose sync it is: Apple's, or lrc.red's
 * own model, which is credited to lrc.red rather than to Apple.
 */
public final class LrcRedSource implements LyricsSource {

    public static final String ID = "lrc_red";

    private static final String BASE = "https://lrc.red";

    /** lrc.red's in-house syncs are credited to lrc.red, not to Apple. */
    private static final String MODEL_ORIGIN = "lrc.red AI";
    private static final String APPLE_ORIGIN = "Apple Music";

    /** The document renames Apple's {@code itunes:} attributes, which the parser reads by name. */
    private static final Pattern RENAMED_ATTRIBUTE = Pattern.compile("(?<=\\s)lrc:(?=[A-Za-z]+=)");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "lrc.red";
    }

    @Override
    public int defaultPriority() {
        return 45;
    }

    @Override
    public int capabilities() {
        return CAP_WORD_SYNC | CAP_LINE_SYNC | CAP_PLAIN | CAP_TRANSLITERATION;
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
            List<SpotifyCatalog.Candidate> candidates = search(query, timeoutMs);
            if (candidates.isEmpty()) {
                return SourceResult.miss();
            }
            SpotifyCatalog.Track match = SpotifyCatalog.Matcher.match(query, candidates);
            if (match == null) {
                return SourceResult.miss();
            }

            ArrayList<String> isrcs = new ArrayList<>(1 + match.alternateIds.size());
            isrcs.add(match.id);
            isrcs.addAll(match.alternateIds);

            SourceResult failure = null;
            for (String isrc : isrcs) {
                LyricsHttp.Response response = LyricsHttp.get(songUrl(isrc), timeoutMs);
                if (response.code == 404) {
                    continue;
                }
                if (response.code != 200) {
                    if (failure == null) {
                        failure = LyricsHttp.httpFailure(response.code, "lrc.red");
                    }
                    continue;
                }
                SourceResult result = parseSong(LyricsHttp.json(response.body));
                if (result != null) {
                    if (result.isHit()) {
                        return result;
                    }
                    if (failure == null) {
                        failure = result;
                    }
                }
            }
            return failure != null ? failure : SourceResult.miss();
        } catch (IOException e) {
            return LyricsHttp.failure(e);
        } catch (Throwable e) {
            return SourceResult.unavailable(Failure.MALFORMED, e.getMessage(), false);
        }
    }

    private static String songUrl(String isrc) {
        return BASE + "/s/" + LyricsHttp.encode(isrc) + ".song.json";
    }

    /**
     * The recordings lrc.red has for this query. Its match endpoint is asked first and its site
     * search second; both answer with the same hit list, and either may be the one that exists.
     */
    private List<SpotifyCatalog.Candidate> search(LyricsQuery query, int timeoutMs) throws IOException {
        String text = query.title + " " + (query.artist == null ? "" : query.artist);
        String encoded = LyricsHttp.encode(text.trim());
        JSONArray fromMatch = hits(LyricsHttp.get(BASE + "/match.json?q=" + encoded, timeoutMs));
        if (fromMatch != null) {
            return candidates(fromMatch);
        }
        return candidates(hits(LyricsHttp.get(BASE + "/search.json?q=" + encoded, timeoutMs)));
    }

    private static JSONArray hits(LyricsHttp.Response response) {
        if (response.code != 200) {
            return null;
        }
        JSONObject root = LyricsHttp.json(response.body);
        if (root == null) {
            return null;
        }
        JSONArray hits = root.optJSONArray("hits");
        return hits == null || hits.length() == 0 ? null : hits;
    }

    private static List<SpotifyCatalog.Candidate> candidates(JSONArray array) {
        ArrayList<SpotifyCatalog.Candidate> out = new ArrayList<>();
        if (array == null) {
            return out;
        }
        for (int i = 0; i < array.length(); i++) {
            JSONObject hit = array.optJSONObject(i);
            if (hit == null) {
                continue;
            }
            String isrc = hit.optString("isrc", null);
            String title = hit.optString("title", null);
            if (TextUtils.isEmpty(isrc) || TextUtils.isEmpty(title)) {
                continue;
            }
            ArrayList<String> artists = new ArrayList<>(1);
            String artist = hit.optString("artist", null);
            if (!TextUtils.isEmpty(artist)) {
                artists.add(artist);
            }
            long durationMs = (long) (hit.optDouble("duration", 0.0) * 1000.0);
            out.add(new SpotifyCatalog.Candidate(isrc, null, title, artists,
                    hit.optString("album", ""), durationMs));
        }
        return out;
    }

    /**
     * A {@code song.json} as lyrics. The TTML lives under {@code source}; {@code byModel} says
     * whether it is Apple's sync or lrc.red's model, which the document itself cannot tell.
     */
    private SourceResult parseSong(JSONObject song) {
        if (song == null) {
            return null;
        }
        String ttml = song.optString("source", null);
        if (TextUtils.isEmpty(ttml)) {
            return null;
        }
        boolean byModel = song.optBoolean("byModel", false);
        String origin = byModel ? MODEL_ORIGIN : APPLE_ORIGIN;
        LyricsDocument document = LyricsParser.parseTtml(appleTtml(ttml), displayName(),
                LyricsDocument.SOURCE_ONLINE);
        if (document == null) {
            return SourceResult.unavailable(Failure.MALFORMED,
                    "lrc.red sent a document that could not be read", false);
        }
        LyricsDocument.Attribution attribution = new LyricsDocument.Attribution(
                displayName(), origin, null, null, null, null, null);
        return SourceResult.hit(document.withAttribution(attribution), origin);
    }

    /** Puts Apple's attribute names back, which is how the shared TTML reader addresses them. */
    static String appleTtml(String ttml) {
        return ttml.replace("xmlns:lrc=", "xmlns:itunes=")
                .replaceAll(RENAMED_ATTRIBUTE.pattern(), "itunes:")
                .replace("<sourceMetadata", "<iTunesMetadata")
                .replace("</sourceMetadata>", "</iTunesMetadata>");
    }
}
