package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LRCMux, an aggregator that answers with word timing when the record it found carries one.
 *
 * <p>It matches on title and length alone, so a remix of the same duration can answer for the
 * original, and a short title can pull in a different song entirely; the track it reports is
 * checked for a version note the query does not name and for being the queried song at all, and
 * the answer is dropped when either fails. Its numbers are either milliseconds or seconds
 * depending on the record, and the whole answer uses one scale, which is decided once here:
 * judged value by value, a line in the first ten seconds of a song reads as seconds and lands an
 * hour later.
 */
public final class LrcMuxSource implements LyricsSource {

    public static final String ID = "lrcmux";

    private static final String BASE = "https://api.lrcmux.dev";

    /** A version note in a title, which the query has to name too. */
    private static final Pattern VERSION = Pattern.compile(
            "\\b(?:ver(?:sion)?\\b\\.?|remix|live|acoustic|instrumental|inst\\.|sped up|slowed|tv size|demo)",
            Pattern.CASE_INSENSITIVE);
    /** Notes that keep the recording: a deluxe edition is still the same song. */
    private static final Pattern SAME_RECORDING = Pattern.compile(
            "deluxe|expanded|edition|taylor|explicit|clean|remaster|anniversary|original|album|single",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BRACKETED = Pattern.compile("[(\\[{].*?[)\\]}]");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "LRCMux";
    }

    @Override
    public int defaultPriority() {
        return 120;
    }

    @Override
    public int capabilities() {
        return CAP_WORD_SYNC | CAP_LINE_SYNC | CAP_PLAIN;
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
            StringBuilder url = new StringBuilder(BASE)
                    .append("/get?artist=").append(LyricsHttp.encode(orEmpty(query.artist)))
                    .append("&title=").append(LyricsHttp.encode(query.title))
                    .append("&format=json&level=word");
            if (query.durationSec > 0) {
                url.append("&duration=").append(query.durationSec);
            }
            LyricsHttp.Response response = LyricsHttp.get(url.toString(), timeoutMs);
            if (response.code == 404) {
                return SourceResult.miss();
            }
            if (response.code != 200) {
                return LyricsHttp.httpFailure(response.code, "LRCMux");
            }
            JSONObject root = LyricsHttp.json(response.body);
            if (root == null) {
                return SourceResult.unavailable(Failure.MALFORMED,
                        "LRCMux sent an unreadable answer", false);
            }
            if (otherVersion(theirs(root), query)) {
                return SourceResult.miss();
            }
            if (!namesTheQueriedSong(root, query)) {
                return SourceResult.miss();
            }
            return parse(root);
        } catch (IOException e) {
            return LyricsHttp.failure(e);
        } catch (Throwable e) {
            return SourceResult.unavailable(Failure.MALFORMED, e.getMessage(), false);
        }
    }

    /** What LRCMux says it found, title and album, as one string to look for a version note in. */
    private static String theirs(JSONObject root) {
        JSONObject track = root.optJSONObject("track");
        if (track == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        appendField(sb, track.optString("title", null));
        appendField(sb, track.optString("album", null));
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String value) {
        if (TextUtils.isEmpty(value)) {
            return;
        }
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(value);
    }

    /**
     * True when the answer names a version — remix, live take, sped-up cut — that the query does
     * not. Bracketed notes and a dashed suffix are the two places these services write them.
     */
    static boolean otherVersion(String theirs, LyricsQuery query) {
        if (TextUtils.isEmpty(theirs)) {
            return false;
        }
        String ours = (orEmpty(query.title) + " " + orEmpty(query.album))
                .toLowerCase(Locale.ROOT);
        ArrayList<String> extras = new ArrayList<>();
        Matcher bracketed = BRACKETED.matcher(theirs);
        while (bracketed.find()) {
            extras.add(bracketed.group());
        }
        int dash = theirs.indexOf(" - ");
        if (dash >= 0) {
            String tail = theirs.substring(dash + 3);
            if (!tail.isEmpty()) {
                extras.add(tail);
            }
        }
        for (String extra : extras) {
            if (SAME_RECORDING.matcher(extra).find()) {
                continue;
            }
            Matcher version = VERSION.matcher(extra);
            while (version.find()) {
                if (!ours.contains(version.group().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether the record LRCMux chose is the song that was asked for. LRCMux matches fuzzily on
     * title and length — a "Die" query for Lady Gaga brought back her "Disease", word-synced —
     * and the reference stops at the version scan (LrcMuxLyricsProvider.fetch, :45), so the app
     * takes that answer as found. This gate goes one step further on purpose: the title LRCMux
     * names has to be the query's title or contain it whole ("die" inside "die with a smile",
     * never inside "disease"), and an artist it names has to be one of the query's. A record
     * LRCMux does not name is not guessed at.
     */
    static boolean namesTheQueriedSong(JSONObject root, LyricsQuery query) {
        JSONObject track = root.optJSONObject("track");
        if (track == null) {
            return true;
        }
        String title = track.optString("title", null);
        if (!TextUtils.isEmpty(title)
                && !SpotifyCatalog.Matcher.titlesRelated(title, query.title)) {
            return false;
        }
        String artist = track.optString("artist", null);
        if (!TextUtils.isEmpty(artist) && !TextUtils.isEmpty(query.artist)
                && SpotifyCatalog.Matcher.artistSimilarity(
                        query.artist, Collections.singletonList(artist))
                        < SpotifyCatalog.Matcher.MINIMUM_ARTIST_SIMILARITY) {
            return false;
        }
        return true;
    }

    /**
     * Reads the answer: line records carrying word lists, each word with its own window. A record
     * without words still carries a line start, so it becomes line-synced LRC; text alone is plain.
     */
    private SourceResult parse(JSONObject root) {
        JSONArray lines = root.optJSONArray("lines");
        if (lines == null || lines.length() == 0) {
            return SourceResult.miss();
        }
        double scale = scaleOf(lines);
        LyricsDocument.Attribution attribution = attributionOf(root);

        String ttml = wordTtml(lines, scale);
        if (ttml != null) {
            LyricsDocument document = LyricsParser.parseTtml(ttml, displayName(),
                    LyricsDocument.SOURCE_ONLINE);
            if (document == null) {
                return SourceResult.unavailable(Failure.MALFORMED,
                        "LRCMux's word timing could not be read", false);
            }
            return SourceResult.hit(document.withAttribution(attribution), originOf(root));
        }

        String synced = lineLrc(lines, scale);
        if (synced != null) {
            LyricsDocument document = LyricsParser.parseLrc(synced, displayName(),
                    LyricsDocument.SOURCE_ONLINE);
            if (document != null) {
                return SourceResult.hit(document.withAttribution(attribution), originOf(root));
            }
        }

        String plain = plainLines(lines);
        if (plain != null) {
            LyricsDocument document = LyricsParser.parsePlain(plain, displayName(),
                    LyricsDocument.SOURCE_ONLINE);
            if (document != null) {
                return SourceResult.hit(document.withAttribution(attribution), originOf(root));
            }
        }
        return SourceResult.miss();
    }

    /**
     * Milliseconds or seconds, decided once for the answer. No lyric document runs past 1000
     * seconds, and no song has a word after 1000 milliseconds, so the largest number settles it.
     */
    private static double scaleOf(JSONArray lines) {
        double max = 0.0;
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.optJSONObject(i);
            if (line == null) {
                continue;
            }
            max = Math.max(max, number(line, "start"));
            max = Math.max(max, number(line, "end"));
            JSONArray words = line.optJSONArray("words");
            if (words == null) {
                continue;
            }
            for (int j = 0; j < words.length(); j++) {
                JSONObject word = words.optJSONObject(j);
                if (word == null) {
                    continue;
                }
                max = Math.max(max, number(word, "start"));
                max = Math.max(max, number(word, "end"));
            }
        }
        return max > 1000.0 ? 1000.0 : 1.0;
    }

    /** The word timing as TTML, or null when the answer carries no word lists at all. */
    private static String wordTtml(JSONArray lines, double scale) {
        StringBuilder body = new StringBuilder();
        int paragraphs = 0;
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.optJSONObject(i);
            if (line == null) {
                continue;
            }
            JSONArray words = line.optJSONArray("words");
            if (words == null || words.length() == 0) {
                continue;
            }
            StringBuilder spans = new StringBuilder();
            int spanCount = 0;
            for (int j = 0; j < words.length(); j++) {
                JSONObject word = words.optJSONObject(j);
                if (word == null) {
                    continue;
                }
                String text = word.optString("text", null);
                Double start = numberOrNull(word, "start");
                Double end = numberOrNull(word, "end");
                if (text == null || start == null || end == null) {
                    continue;
                }
                // A leading space inside each span is how the aggregates write word separators,
                // and the shared TTML reader preserves it as the join between the two syllables.
                spans.append("<span begin=\"").append(seconds(start / scale))
                        .append("\" end=\"").append(seconds(end / scale))
                        .append("\"> ").append(xml(text)).append("</span>");
                spanCount++;
            }
            if (spanCount == 0) {
                continue;
            }
            Double start = numberOrNull(line, "start");
            if (start == null) {
                start = numberOrNull(words.optJSONObject(0), "start");
            }
            Double end = numberOrNull(line, "end");
            if (end == null) {
                end = numberOrNull(words.optJSONObject(words.length() - 1), "end");
            }
            if (start == null || end == null) {
                continue;
            }
            body.append("<p begin=\"").append(seconds(start / scale))
                    .append("\" end=\"").append(seconds(end / scale))
                    .append("\">").append(spans).append("</p>");
            paragraphs++;
        }
        if (paragraphs == 0) {
            return null;
        }
        return "<tt xmlns=\"http://www.w3.org/ns/ttml\""
                + " xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\""
                + " itunes:timing=\"word\"><body><div>" + body + "</div></body></tt>";
    }

    /** Line starts as LRC, for a record whose words are missing but whose lines are timed. */
    private static String lineLrc(JSONArray lines, double scale) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.optJSONObject(i);
            if (line == null) {
                continue;
            }
            String text = line.optString("text", null);
            Double start = numberOrNull(line, "start");
            if (TextUtils.isEmpty(text) || start == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append('[').append(clock(start / scale)).append(']').append(text);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String plainLines(JSONArray lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.optJSONObject(i);
            String text = line == null ? null : line.optString("text", null);
            if (TextUtils.isEmpty(text)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(text);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** The record LRCMux drew on — KuGou, LRCLIB, Genius — which the footer can name. */
    private LyricsDocument.Attribution attributionOf(JSONObject root) {
        return new LyricsDocument.Attribution(displayName(), originOf(root),
                null, null, null, null, new ArrayList<String>());
    }

    private static String originOf(JSONObject root) {
        JSONObject meta = root.optJSONObject("meta");
        JSONObject source = meta == null ? null : meta.optJSONObject("source");
        String name = source == null ? null : source.optString("name", null);
        return TextUtils.isEmpty(name) ? null : name.trim();
    }

    private static double number(JSONObject object, String key) {
        Double value = numberOrNull(object, key);
        return value == null ? 0.0 : value;
    }

    private static Double numberOrNull(JSONObject object, String key) {
        if (object == null) {
            return null;
        }
        Object raw = object.opt(key);
        if (!(raw instanceof Number)) {
            return null;
        }
        double value = ((Number) raw).doubleValue();
        return Double.isNaN(value) || Double.isInfinite(value) ? null : value;
    }

    /** Offset time, which {@link LyricsParser#seconds} reads with its {@code s} unit. */
    private static String seconds(double value) {
        return String.format(Locale.ROOT, "%.3fs", Math.max(0.0, value));
    }

    private static String clock(double value) {
        double clamped = Math.max(0.0, value);
        return String.format(Locale.ROOT, "%02d:%05.2f", (int) (clamped / 60.0), clamped % 60.0);
    }

    private static String xml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
