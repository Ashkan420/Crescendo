package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * LRCLIB, the community lyric database with line timing and plain text.
 *
 * <p>The exact lookup is asked first and the search asked when it answers 404 or hands back a
 * record too thin to be a song. Records are open to editing, so one of them may have been
 * overwritten with a fragment; the search is what offers a fuller copy of the same recording. The
 * search endpoint is also the far less loaded of the two, which is why a server error on the exact
 * lookup is still worth a search before it is reported.
 */
public final class LrclibSource implements LyricsSource {

    public static final String ID = "lrclib";

    private static final String BASE = "https://lrclib.net/api/";

    /** A duration this far from the query's is another recording, not another pressing. */
    private static final int DURATION_TOLERANCE_SEC = 8;
    /** Short tracks are allowed to be sparse; a chorus-only entry is not a mistake. */
    private static final int SHORT_TRACK_SEC = 60;
    /** Under this many lines and words, a record is a stub rather than a song. */
    private static final int THIN_LINES = 3;
    private static final int THIN_WORDS = 8;

    /** A timestamp, so a line count is of lyrics and not of marks. */
    private static final Pattern STAMPS = Pattern.compile("\\[[^\\]]*]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "LRCLIB";
    }

    @Override
    public int defaultPriority() {
        return 100;
    }

    @Override
    public int capabilities() {
        return CAP_LINE_SYNC | CAP_PLAIN;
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
            SourceResult exact = exact(query, timeoutMs);
            if (exact.isHit() && !thinDocument(exact.document, query.durationSec)) {
                return exact;
            }
            SourceResult found = search(query, timeoutMs);
            if (found != null) {
                return found;
            }
            return exact;
        } catch (IOException e) {
            return LyricsHttp.failure(e);
        } catch (Throwable e) {
            return SourceResult.unavailable(Failure.MALFORMED, e.getMessage(), false);
        }
    }

    /**
     * The exact lookup. A 404 is the normal way to say "not in the database", so it becomes a miss
     * and the search takes over; a record too thin to be a song is treated the same way.
     */
    private SourceResult exact(LyricsQuery query, int timeoutMs) throws IOException {
        StringBuilder url = new StringBuilder(BASE)
                .append("get?artist_name=").append(LyricsHttp.encode(orEmpty(query.artist)))
                .append("&track_name=").append(LyricsHttp.encode(query.title));
        if (!TextUtils.isEmpty(query.album)) {
            url.append("&album_name=").append(LyricsHttp.encode(query.album));
        }
        // LRCLIB rejects a duration of zero, so an unknown length is simply left out.
        if (query.durationSec > 0) {
            url.append("&duration=").append(query.durationSec);
        }
        LyricsHttp.Response response = LyricsHttp.get(url.toString(), timeoutMs);
        if (response.code == 404) {
            return SourceResult.miss();
        }
        if (response.code != 200) {
            return LyricsHttp.httpFailure(response.code, "LRCLIB");
        }
        return record(LyricsHttp.json(response.body), query.durationSec);
    }

    /** Reads one record: line-synced lyrics, plain text, or an instrumental with neither. */
    private SourceResult record(JSONObject record, int durationSec) {
        if (record == null) {
            return SourceResult.unavailable(Failure.MALFORMED,
                    "LRCLIB sent an unreadable answer", false);
        }
        String synced = record.optString("syncedLyrics", null);
        String plain = record.optString("plainLyrics", null);
        if (TextUtils.isEmpty(synced) && TextUtils.isEmpty(plain)) {
            // A record that calls itself instrumental and carries no text is a complete answer.
            if (record.optBoolean("instrumental", false)) {
                return SourceResult.hit(LyricsDocument.instrumental(displayName()), null);
            }
            return SourceResult.miss();
        }
        if (thin(plain, synced, durationSec)) {
            return SourceResult.miss();
        }
        return lyricsOf(synced, plain);
    }

    /** The search endpoint, whose best candidate is read in full. */
    private SourceResult search(LyricsQuery query, int timeoutMs) throws IOException {
        StringBuilder url = new StringBuilder(BASE)
                .append("search?artist_name=").append(LyricsHttp.encode(orEmpty(query.artist)))
                .append("&track_name=").append(LyricsHttp.encode(query.title));
        LyricsHttp.Response response = LyricsHttp.get(url.toString(), timeoutMs);
        if (response.code == 404) {
            return null;
        }
        if (response.code != 200) {
            return LyricsHttp.httpFailure(response.code, "LRCLIB");
        }
        JSONObject best = choose(query, LyricsHttp.array(response.body));
        if (best == null) {
            return null;
        }
        return lyricsOf(best.optString("syncedLyrics", null), best.optString("plainLyrics", null));
    }

    /**
     * The one search candidate that names this recording: an exact title and artist, a length
     * within a few seconds, lyrics inside it, and enough of them to be a song. Ties go to the
     * candidate from the same album, then to the closest length.
     */
    private static JSONObject choose(LyricsQuery query, JSONArray candidates) {
        if (candidates == null) {
            return null;
        }
        String title = SpotifyCatalog.Matcher.normalize(query.title);
        String artist = SpotifyCatalog.Matcher.normalize(query.artist);
        String album = SpotifyCatalog.Matcher.normalize(query.album);

        JSONObject best = null;
        boolean bestAlbum = false;
        double bestDelta = Double.MAX_VALUE;
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject item = candidates.optJSONObject(i);
            if (item == null) {
                continue;
            }
            if (!SpotifyCatalog.Matcher.normalize(item.optString("trackName", "")).equals(title)) {
                continue;
            }
            if (!SpotifyCatalog.Matcher.normalize(item.optString("artistName", "")).equals(artist)) {
                continue;
            }
            String synced = item.optString("syncedLyrics", null);
            String plain = item.optString("plainLyrics", null);
            if (TextUtils.isEmpty(synced) && TextUtils.isEmpty(plain)) {
                continue;
            }
            if (thin(plain, synced, query.durationSec)) {
                continue;
            }
            double delta = 0.0;
            if (!item.isNull("duration")) {
                double duration = item.optDouble("duration", -1.0);
                if (duration < 0.0) {
                    continue;
                }
                if (query.durationSec > 0) {
                    delta = Math.abs(duration - query.durationSec);
                    if (delta > DURATION_TOLERANCE_SEC) {
                        continue;
                    }
                }
            } else if (query.durationSec > 0) {
                // A record with no length cannot be shown to be this recording.
                continue;
            }
            boolean sameAlbum = !album.isEmpty()
                    && SpotifyCatalog.Matcher.normalize(item.optString("albumName", "")).equals(album);
            if (best == null || (sameAlbum && !bestAlbum)
                    || (sameAlbum == bestAlbum && delta < bestDelta)) {
                best = item;
                bestAlbum = sameAlbum;
                bestDelta = delta;
            }
        }
        return best;
    }

    /**
     * A record too empty to be a song's lyrics: under three lines and eight words, on a track
     * longer than a minute. Shorter tracks keep their sparse entries, which are usually right.
     */
    static boolean thin(String plain, String synced, int durationSec) {
        if (durationSec > 0 && durationSec <= SHORT_TRACK_SEC) {
            return false;
        }
        String text = TextUtils.isEmpty(synced) ? plain : synced;
        if (TextUtils.isEmpty(text)) {
            return false;
        }
        int lines = 0;
        int words = 0;
        for (String row : text.split("\n")) {
            String cleaned = STAMPS.matcher(row).replaceAll("").trim();
            if (cleaned.isEmpty()) {
                continue;
            }
            lines++;
            for (String word : WHITESPACE.split(cleaned)) {
                if (!word.isEmpty()) {
                    words++;
                }
            }
        }
        return lines < THIN_LINES && words < THIN_WORDS;
    }

    /**
     * The same thinness test applied to a document the exact lookup already parsed. It rebuilds
     * the text because the record was built from both fields and the raw strings are gone by then.
     */
    private static boolean thinDocument(LyricsDocument document, int durationSec) {
        if (document == null || document.instrumental) {
            return false;
        }
        boolean synced = !LyricsDocument.PLAIN.equals(document.syncType);
        StringBuilder sb = new StringBuilder();
        for (LyricsDocument.LyricsLine line : document.lines) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(line.displayText());
        }
        String text = sb.toString();
        return synced ? thin(null, text, durationSec) : thin(text, null, durationSec);
    }

    /** Turns a record's two fields into a document, preferring the timed one. */
    private SourceResult lyricsOf(String synced, String plain) {
        if (!TextUtils.isEmpty(synced)) {
            LyricsDocument document = LyricsParser.parseLrc(synced, displayName(),
                    LyricsDocument.SOURCE_ONLINE);
            if (document != null) {
                return SourceResult.hit(document, null);
            }
        }
        if (!TextUtils.isEmpty(plain)) {
            LyricsDocument document = LyricsParser.parsePlain(plain, displayName(),
                    LyricsDocument.SOURCE_ONLINE);
            if (document != null) {
                return SourceResult.hit(document, null);
            }
        }
        return SourceResult.miss();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
