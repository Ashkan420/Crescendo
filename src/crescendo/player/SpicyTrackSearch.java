package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Finds a track's Spotify ids through the Spicy Lyrics API's own search, asked BEFORE the
 * anonymous Spotify catalog walk — the reference's {@code SpotifyTrackResolver} shape (v0.20's
 * {@code 47f0f75}). The API answers Spotify ids itself, so a clean match no longer depends on
 * Spotify's searchDesktop surviving: a rotated persisted-query hash there made every Spicy lookup
 * answer a clean miss before the Spicy API was ever contacted (the catalog-failure gap).
 *
 * <p>Only a top result the API stamps tier {@code exact} is trusted — another version of a song
 * has other timings — and a weaker tier, no results, a refusal or any failure is a null that
 * sends the caller to the catalog walk below, byte-identical. The winner's {@code variants[]}
 * plus any other same-length exact result become the alternate pressings the source asks all at
 * once; each one costs a lyric request, so they are capped.
 *
 * <p>Everything here fails soft: the walk below is the fallback and this class must never break
 * it, so the whole match is wrapped and answers null on anything unexpected.
 */
final class SpicyTrackSearch {

    private static final String URL = "https://api.spicylyrics.org/v1/tracks/search";

    /**
     * The fallback waits behind this search, so a stalled one is dropped sooner than a lyric
     * request would be — the reference's dedicated deadline client ({@code DEADLINE_S = 5}).
     */
    private static final int DEADLINE_MS = 5_000;

    /** A player title can carry a whole subtitle line; the fields are capped regardless. */
    private static final int MAX_FIELD = 200;

    /** Other exact copies of the winner count as the same recording at this tolerance. */
    private static final long SAME_RECORDING_DURATION_MS = 2_000L;

    /** Each alternate costs a lyric request when the lookup asks them all at once. */
    private static final int MAXIMUM_ALTERNATES = 3;

    /**
     * The search's own breaker, a separate instance from the lyrics endpoint's: a refused search
     * must never rest the lyric fetches (and vice versa) — while the search rests, the catalog
     * walk still answers.
     */
    private static final BackoffLadder LADDER = new BackoffLadder();

    private SpicyTrackSearch() {
    }

    /**
     * The searches out right now, keyed by the fields the request URL is built from (Phase 149
     * F9): every first play ran the identical search twice — the consult's map-miss fallback
     * (SpotifyCatalog.consultAnalysis) and the cascade's own Spicy source ask the same query on
     * their own pool threads. The GeniusSongPages ASKING shape: the first caller runs the GET,
     * the second joins its future and shares the answer (or the miss). A joiner whose budget
     * outlives the runner's own deadline answers null and its walk takes over, exactly as a
     * miss did.
     */
    private static final Map<String, FutureTask<SpotifyCatalog.Track>> SEARCH_IN_FLIGHT =
            new ConcurrentHashMap<>();

    /**
     * The query's track through the Spicy search, or null when it is not answered exact — in
     * which case the caller falls to the catalog walk. Never throws.
     */
    static SpotifyCatalog.Track match(LyricsSource.LyricsQuery query, int timeoutMs) {
        try {
            String key = SpicyLyricsSource.effectiveKey();
            // Blank is never asked, the reference's own rule; with the built-in publishable key
            // this only guards a future build without one.
            if (key == null || key.isEmpty() || query == null
                    || TextUtils.isEmpty(query.title) || TextUtils.isEmpty(query.artist)) {
                return null;
            }
            Long openUntil = LADDER.openUntil(System.currentTimeMillis());
            if (openUntil != null) {
                LyricsLog.debug("spotify", "track search: resting, the walk answers instead");
                return null;
            }

            String flightKey = cap(query.title) + "|" + cap(query.artist) + "|"
                    + (TextUtils.isEmpty(query.album) ? "" : cap(query.album)) + "|" + query.durationSec;
            FutureTask<SpotifyCatalog.Track> mine = new FutureTask<>(() -> searchOnce(query, key, timeoutMs));
            FutureTask<SpotifyCatalog.Track> running = SEARCH_IN_FLIGHT.putIfAbsent(flightKey, mine);
            if (running == null) {
                try {
                    mine.run();
                } finally {
                    SEARCH_IN_FLIGHT.remove(flightKey, mine);
                }
                try {
                    return mine.get();
                } catch (ExecutionException e) {
                    // searchOnce answers null on its own failures; only its FutureTask
                    // machinery throwing lands here — the same answer as a miss.
                    return null;
                }
            }
            try {
                return running.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                return null;
            } catch (TimeoutException e) {
                LyricsLog.debug("spotify", "track search: joined a search that outlived the budget");
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable e) {
            // The walk below is the fallback; a surprise here must never break the lookup.
            LyricsLog.debug("spotify", "track search: " + e);
            return null;
        }
    }

    /** The one GET the flight runs: the request and its ladder bookkeeping, verbatim. */
    private static SpotifyCatalog.Track searchOnce(LyricsSource.LyricsQuery query, String key,
                                                   int timeoutMs) {
        LyricsHttp.Response response;
        try {
            response = request(query, key, timeoutMs);
        } catch (IOException e) {
            // A transport failure counts on the ladder the same way a refusal does
            // (the reference's IOException branch); the walk below answers this lookup.
            LADDER.failure(System.currentTimeMillis(), null);
            LyricsLog.debug("spotify", "track search: failed: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }

        int code = response.code;
        if (code == 400) {
            // A 400 is about this song's fields, not about the service — no ladder touch
            // (the reference's own carve-out), and the walk below answers.
            LyricsLog.debug("spotify", "track search: HTTP 400 for this song's fields");
            return null;
        }
        if (code < 200 || code >= 300) {
            long now = System.currentTimeMillis();
            Long retryAfterMs = TextUtils.isEmpty(response.retryAfter)
                    ? null : SpicyLyricsSource.retryAfterDeadline(response.retryAfter, now);
            LADDER.failure(now, retryAfterMs);
            LyricsLog.debug("spotify", "track search: HTTP " + code);
            return null;
        }
        LADDER.success();
        return pick(query, response.body);
    }

    /** The GET the reference's request builds: title/artist[/album][/duration], Bearer key.
     * §BH (F19): the canvas fallback asks WITHOUT the duration — the canvas doesn't care
     * about the recording's length, and the duration-param ranking is what put the
     * canvasless 4:29 album cut first for the reader's HotRS. */
    private static LyricsHttp.Response request(LyricsSource.LyricsQuery query, String key,
                                               int timeoutMs) throws IOException {
        return request(query, key, timeoutMs, true);
    }

    private static LyricsHttp.Response request(LyricsSource.LyricsQuery query, String key,
                                               int timeoutMs, boolean withDuration) throws IOException {
        StringBuilder url = new StringBuilder(URL);
        url.append("?title=").append(LyricsHttp.encode(cap(query.title)));
        url.append("&artist=").append(LyricsHttp.encode(cap(query.artist)));
        if (!TextUtils.isEmpty(query.album)) {
            url.append("&album=").append(LyricsHttp.encode(cap(query.album)));
        }
        if (withDuration && query.durationSec > 0) {
            // The query carries whole seconds — no sub-second precision to divide in (a recorded
            // divergence from the reference's durationMs / 1000.0); the decimal shape is the
            // server's own unit.
            url.append("&duration=").append(query.durationSec).append(".0");
        }
        return LyricsHttp.get(url.toString(), Math.min(timeoutMs, DEADLINE_MS), key);
    }

    /**
     * §BH (F19): the canvas fallback's candidate list — EVERY exact-tier search result, asked
     * WITHOUT the duration param (the server's length-precise ranking is exactly what put the
     * canvasless album cut first; the canvas may live on any lengthed recording of the same
     * song). The full Tracks ride back (the artist field is the scan's quality guard — an
     * unrelated song's canvas must not play under this track). Null on any failure, never
     * throws.
     */
    static java.util.ArrayList<SpotifyCatalog.Track> exactIds(LyricsSource.LyricsQuery query, int timeoutMs) {
        try {
            String key = SpicyLyricsSource.effectiveKey();
            if (key == null || key.isEmpty() || query == null
                    || TextUtils.isEmpty(query.title) || TextUtils.isEmpty(query.artist)) {
                return null;
            }
            Long openUntil = LADDER.openUntil(System.currentTimeMillis());
            if (openUntil != null) {
                return null;
            }
            LyricsHttp.Response response = request(query, key, timeoutMs, false);
            if (response.code < 200 || response.code >= 300) {
                return null;
            }
            JSONObject root = LyricsHttp.json(response.body);
            JSONObject payload = root == null ? null : root.optJSONObject("Body");
            JSONArray results = payload == null ? null : payload.optJSONArray("results");
            if (results == null || results.length() == 0) {
                return null;
            }
            ArrayList<SpotifyCatalog.Track> tracks = new ArrayList<>();
            for (int i = 0; i < results.length() && tracks.size() <= CANVAS_CANDIDATE_CAP; i++) {
                JSONObject item = results.optJSONObject(i);
                Candidate c = item == null ? null : candidate(item, query.title);
                if (c == null || TextUtils.isEmpty(c.id)) {
                    continue;
                }
                SpotifyCatalog.Track existing = null;
                for (SpotifyCatalog.Track seen : tracks) {
                    if (seen.id.equals(c.id)) {
                        existing = seen;
                        break;
                    }
                }
                if (existing == null) {
                    tracks.add(new SpotifyCatalog.Track(c.id, c.name,
                            TextUtils.join(", ", c.artists), c.album, c.durationMs, null));
                }
            }
            LyricsLog.debug("spotify", "canvas fallback: " + tracks.size() + " candidate(s)");
            return tracks;
        } catch (Throwable t) {
            LyricsLog.debug("spotify", "canvas fallback: " + t);
            return null;
        }
    }

    /** §BH (F19): the canvas fallback's own candidate cap — deeper than the lyrics'
     * alternates (3): the canvas may live on any release of the song, and the reader's
     * HotRS canvas sits several ranks deep in the duration-less search's results. */
    private static final int CANVAS_CANDIDATE_CAP = 8;

    /** The reference's {@code take(MAX_FIELD)}. */
    private static String cap(String value) {
        return value.length() <= MAX_FIELD ? value : value.substring(0, MAX_FIELD);
    }

    /**
     * Reads a {@code 200} answer: {@code Body.results[]} with the top result the winner when its
     * tier is {@code exact}. No matcher scoring — the tier is the trust, the reference's own
     * {@code trusted} (score 100, similarity 1.0); the walk's scoring lives below this path only.
     */
    private static SpotifyCatalog.Track pick(LyricsSource.LyricsQuery query, String body) {
        JSONObject root = LyricsHttp.json(body);
        JSONObject payload = root == null ? null : root.optJSONObject("Body");
        JSONArray results = payload == null ? null : payload.optJSONArray("results");
        if (results == null || results.length() == 0) {
            LyricsLog.debug("spotify", "track search: the answer carried no results");
            return null;
        }
        JSONObject best = results.optJSONObject(0);
        if (best == null || !"exact".equals(text(best, "tier"))) {
            LyricsLog.debug("spotify", "track search: " + results.length()
                    + " result(s), none of them tier exact");
            return null;
        }
        Candidate winner = candidate(best, query.title);
        if (winner == null) {
            LyricsLog.debug("spotify", "track search: the exact result carries no id");
            return null;
        }

        // Lyrics are uploaded per id. variants[] are the API's own merged releases; it can also
        // leave a copy unmerged as a second exact result, which counts only at the winner's
        // length (the reference's pick). Both become ids the source asks alongside the winner.
        ArrayList<String> alternates = new ArrayList<>();
        JSONArray variants = best.optJSONArray("variants");
        if (variants != null) {
            for (int i = 0; i < variants.length() && alternates.size() < MAXIMUM_ALTERNATES; i++) {
                JSONObject variant = variants.optJSONObject(i);
                String id = variant == null ? null : text(variant, "id");
                if (id != null && !id.equals(winner.id) && !alternates.contains(id)) {
                    alternates.add(id);
                }
            }
        }
        for (int i = 1; i < results.length() && alternates.size() < MAXIMUM_ALTERNATES; i++) {
            JSONObject other = results.optJSONObject(i);
            Candidate copy = other == null ? null : candidate(other, query.title);
            if (copy == null || !"exact".equals(text(other, "tier"))) {
                continue;
            }
            if (Math.abs(copy.durationMs - winner.durationMs) > SAME_RECORDING_DURATION_MS) {
                continue;
            }
            if (!copy.id.equals(winner.id) && !alternates.contains(copy.id)) {
                alternates.add(copy.id);
            }
        }
        LyricsLog.debug("spotify", "track search: exact " + winner.id
                + " +" + alternates.size() + " alternate(s)");
        return new SpotifyCatalog.Track(winner.id, winner.name,
                TextUtils.join(", ", winner.artists), winner.album, winner.durationMs, alternates);
    }

    /** One search hit, reduced to what a Track carries. */
    private static final class Candidate {
        final String id;
        final String name;
        final List<String> artists;
        final String album;
        final long durationMs;

        Candidate(String id, String name, List<String> artists, String album, long durationMs) {
            this.id = id;
            this.name = name;
            this.artists = artists;
            this.album = album;
            this.durationMs = durationMs;
        }
    }

    /**
     * A result object as a candidate: the id is the one required field, the title falls back to
     * the query's (the reference's {@code candidate}), the artists are the array's strings, the
     * duration is seconds — the request's own unit — times a thousand into the Track's ms.
     */
    private static Candidate candidate(JSONObject item, String fallbackTitle) {
        String id = text(item, "id");
        if (id == null) {
            return null;
        }
        String name = text(item, "title");
        if (name == null) {
            name = fallbackTitle;
        }
        List<String> artists = new ArrayList<>();
        JSONArray artistsNode = item.optJSONArray("artists");
        if (artistsNode != null) {
            for (int i = 0; i < artistsNode.length(); i++) {
                Object raw = artistsNode.opt(i);
                if (raw instanceof String && !TextUtils.isEmpty((String) raw)) {
                    artists.add((String) raw);
                }
            }
        }
        String album = item.optString("album", "");
        return new Candidate(id, name, artists, album, seconds(item));
    }

    private static long seconds(JSONObject item) {
        double value = item.optDouble("duration", Double.NaN);
        return Double.isNaN(value) ? 0L : (long) (value * 1000.0);
    }

    /** A non-blank string field, the reference's {@code JsonObject.text}. */
    private static String text(JSONObject item, String key) {
        String value = item.optString(key, null);
        return value != null && !value.trim().isEmpty() ? value : null;
    }
}
