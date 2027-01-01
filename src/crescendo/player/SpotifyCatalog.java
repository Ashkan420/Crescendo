package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Finds a Spotify track id for a query, without a Spotify account.
 *
 * <p>The web player's embed page ships a bearer token in its {@code __NEXT_DATA__}; that token is
 * used against the partner API's search persisted query. The token is cached until shortly before
 * it expires, and refreshed once if a call comes back unauthorized.
 *
 * <p>{@link #Matcher} ranks the results: a Spotify id is only useful for Spicy Lyrics if it names
 * the same recording, so title, artist and length are scored and a confidence floor plus a winner
 * margin are required before anything is returned.
 */
public final class SpotifyCatalog {

    /** A resolved track. */
    public static final class Track {

        public final String id;
        public final String name;
        public final String artists;
        public final String album;
        public final long durationMs;
        /** Ids of other pressings of the same recording, best first. */
        public final List<String> alternateIds;

        Track(String id, String name, String artists, String album, long durationMs, List<String> alternateIds) {
            this.id = id;
            this.name = name;
            this.artists = artists;
            this.album = album;
            this.durationMs = durationMs;
            this.alternateIds = alternateIds == null ? Collections.<String>emptyList() : alternateIds;
        }
    }

    private static final String EMBED_URL = "https://open.spotify.com/embed/track/4uLU6hMCjMI75M1A2tKUQC";
    private static final String SEARCH_URL = "https://api-partner.spotify.com/pathfinder/v1/query";
    private static final String SEARCH_HASH =
            "eff59fa0a3d026b88b56fddbcf4bdfa16a186b8175a5c1a358c072e053c2e5b0";
    private static final Pattern NEXT_DATA = Pattern.compile(
            "<script id=\"__NEXT_DATA__\" type=\"application/json\">(.*?)</script>", Pattern.DOTALL);

    /** Refresh a little before the token actually dies. */
    private static final long TOKEN_MARGIN_MS = 60_000L;
    private static final int SEARCH_LIMIT = 20;
    /**
     * A failed bootstrap rests before it is asked again: 10 s after the first failure, doubling per
     * consecutive failure up to 60 s, the reference's own shape - it has no gate at all, and one
     * cheap failed page fetch never silenced this cascade for the two minutes a flat cooldown once
     * did ("no match" in 20 ms, matched minutes later with nothing changed).
     */
    private static final long TOKEN_FAILURE_REST_MS = 10_000L;
    private static final long TOKEN_FAILURE_REST_MAX_MS = 60_000L;

    // --- The AudioAnalysis fetch (Phase 86) ------------------------------------------------------

    /**
     * Spotify's audio-analysis endpoint — the reference's own URL and the probe's green GET
     * (SpotifyTrackExtras.kt:127). The document feeds the Energy stop's exact envelope, the
     * exact tempo, and the replay cache; the live analyzer chain stays the fallback for
     * unmatched tracks, local files, offline and the pre-fetch window.
     */
    private static final String ANALYSIS_URL =
            "https://spclient.wg.spotify.com/audio-attributes/v1/audio-analysis/";
    /** The analysis fetch rides the Spicy deadline (LyricsRepository.SOURCE_TIMEOUT_MS). */
    private static final int ANALYSIS_TIMEOUT_MS = 15_000;

    /**
     * The session's resolved ids, keyed by the query the match answered, persisted to
     * <code>&lt;cacheDir&gt;/spotify/resolved.json</code>. The replay consult reads this:
     * MEMORY/store-served lookups never reach {@link #resolve}, so without the map a settled
     * replay could never find its id and would keep the live chain — the record's own CP7
     * ("a replay of the same track answers from disk") needs it. The persistence is what
     * makes the consult survive a restart; the walk round 1 finding: a session-RAM map only
     * fills at resolve, and a store-served replay never resolves, so after every app start
     * the map was empty and the consult was a silent no-op.
     */
    private static final java.util.Map<String, String> RESOLVED_IDS =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, String>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) {
                            return size() > RESOLVED_CAP;
                        }
                    });

    /** The map's entry cap (LRU via the access-order eviction above). */
    private static final int RESOLVED_CAP = 64;

    /** Set once the persisted map has been read; the load is lazy, under the class lock. */
    private static boolean resolvedLoaded;

    /** The analysis GETs currently out; a track re-resolving while one flies must not stack them. */
    private static final java.util.HashSet<String> ANALYSIS_IN_FLIGHT = new java.util.HashSet<>();

    private static final Object LOCK = new Object();
    private static String token;
    private static long tokenExpiresAt;
    private static long tokenFailedAt;
    private static int tokenFailures;
    /** A bootstrap is out; its network fetch runs outside the LOCK (Phase 155 Part B). */
    private static boolean tokenBootstrapOut;
    /** Bumped when a bootstrap completes; joiners wait for the next completion. */
    private static long tokenEpoch;

    private SpotifyCatalog() {
    }

    /**
     * Resolves the query to a Spotify track, or null when nothing is confident enough. On a
     * match the track's AudioAnalysis fetch is fired from here (Phase 86 Part B) — the one
     * choke point where an id becomes known. The wrapper exists because the search below has
     * an early return: a SpicyTrackSearch hit never reaches the tail, and the fetch must fire
     * for every match, whichever path resolved it.
     */
    public static Track resolve(LyricsSource.LyricsQuery query, int timeoutMs) {
        Track track = resolveMatching(query, timeoutMs);
        if (track != null) {
            fetchAnalysisFor(query, track);
        }
        return track;
    }

    /** The search this class always did, unchanged — renamed so the wrapper can fire the fetch. */
    private static Track resolveMatching(LyricsSource.LyricsQuery query, int timeoutMs) {
        if (query == null || TextUtils.isEmpty(query.title)) {
            return null;
        }
        // The Spicy API's own track search is asked first (the reference's SpotifyTrackResolver
        // asks SpicyTrackSearch before its catalog walk): the API answers Spotify ids itself, so
        // an exact verdict is a match without touching Spotify at all — the shape that keeps a
        // refused searchDesktop from turning the whole lookup into a clean miss. Anything else —
        // a weaker tier, no artist, a refusal, any throw — is a null, and the catalog walk below
        // runs exactly as it always did.
        Track searched = searchShared(query, timeoutMs);
        if (searched != null) {
            return searched;
        }
        // The album query runs alongside the artist query (AnonymousSpotifyCatalogSearch.search,
        // :33-56): an artist search often fills its page with near-misses the matcher rejects, and
        // waiting for that before asking the album question costs a whole round trip on exactly
        // the songs that are already slow. A confident answer from the first search abandons the
        // second, so clean hits keep their latency.
        String album = TextUtils.isEmpty(query.album) ? null : query.album;
        java.util.concurrent.Future<List<Candidate>> byAlbum = null;
        if (album != null && !Matcher.normalize(album).isEmpty()
                && !Matcher.normalize(album).equals(Matcher.normalize(query.artist))) {
            byAlbum = LyricsRepository.POOL.submit(
                    () -> parseCandidates(search(query.title, album, timeoutMs)));
        }
        List<Candidate> candidates = parseCandidates(search(query.title, query.artist, timeoutMs));
        if (candidates.isEmpty()) {
            LyricsLog.debug("spotify", "no candidates from the artist search");
        }
        Track track = candidates.isEmpty() ? null : Matcher.match(query, candidates);
        if (track != null || byAlbum == null) {
            if (byAlbum != null) {
                byAlbum.cancel(true);
            }
            return track;
        }
        List<Candidate> fromAlbum = awaitCandidates(byAlbum, timeoutMs);
        if (!fromAlbum.isEmpty()) {
            // The artist batch is merged first, so where an id appears in both searches its
            // artist-listed copy is the one kept (the reference merges first + byAlbum, distinct
            // by id, :53); equal scores are then broken inside the matcher by length and id, the
            // reference's own tiebreaks.
            ArrayList<Candidate> union = new ArrayList<>(candidates);
            for (Candidate candidate : fromAlbum) {
                if (!containsId(union, candidate.id)) {
                    union.add(candidate);
                }
            }
            track = Matcher.match(query, union);
        }
        return track;
    }

    // ---------------------------------------------------------------------------------------
    // The AudioAnalysis fetch (Phase 86)
    // ---------------------------------------------------------------------------------------

    /**
     * The fetch trigger, fired on every successful resolve (Part B): the map is written (the
     * replay consult's lookup, now persisted), then the shared disk-consult → fetch tail runs.
     * Gated on the warp existing: below API 33 nothing consumes the document, so it is never
     * fetched (the record's Compatibility note, the one-line call).
     */
    private static void fetchAnalysisFor(final LyricsSource.LyricsQuery query, final Track track) {
        if (query == null || TextUtils.isEmpty(track.id) || !KawarpField.isSupported()) {
            return;
        }
        rememberResolved(query.key(), track.id);
        // The stale-track guard's trigger half: the key this resolve answered for (the
        // CoverImage A1 lesson — a late answer must never install for a track that already
        // passed). Advisory here, off the UI thread; the install re-checks on the UI thread
        // and the background view's artKey guard is the last word (Part C).
        consultOrFetch(track.id, PlayerSheet.currentTrackKey());
    }

    /**
     * The shared tail of both triggers (Part B and the replay consult): a fresh disk copy
     * installs with no network, a cached {@code none} stops the track from ever re-asking, and
     * only a real miss schedules the deduped GET. The disk read runs on the caller's
     * background pool thread — never the UI thread. Phase 155 (Part A): the GET's post lands
     * on {@link LyricsRepository#POOL} — the unbounded cached pool accepts a hung fetch at the
     * cost of one daemon thread, where the shared {@code globalQueue} once held the album
     * blur behind it (the captured 7.1 s stall).
     */
    private static void consultOrFetch(final String id, final String forKey) {
        if (TextUtils.isEmpty(id) || TextUtils.isEmpty(forKey)) {
            return;
        }
        try {
            Object hit = SpotifyAnalysis.cached(id);
            if (hit == SpotifyAnalysis.NONE) {
                return;
            }
            if (hit instanceof SpotifyAnalysis) {
                LyricsLog.info("spotify", "analysis: cache hit for " + id);
                installAnalysis((SpotifyAnalysis) hit, forKey);
                return;
            }
        } catch (Throwable ignored) {
            // A cache read failure is a cache miss; the fetch below answers.
        }
        synchronized (SpotifyCatalog.class) {
            if (!ANALYSIS_IN_FLIGHT.add(id)) {
                return;
            }
        }
        LyricsLog.info("spotify", "analysis: fetching " + id);
        LyricsRepository.POOL.execute(new Runnable() {
            @Override
            public void run() {
                fetchAnalysisBody(id, forKey);
            }
        });
    }

    /**
     * The GET itself, on the repository pool (Phase 155 Part A — the shared global queue is
     * the album blur's thread and must never wait out a hung network GET; here a hang costs
     * the unbounded pool one daemon thread and nothing downstream). 404 caches the {@code none} answer (a track Spotify
     * has no analysis for never re-asks); a transport failure, a refusal or a malformed body
     * caches nothing, so the track's next appearance retries (the reference caches only
     * Missing/analysis, SpotifyTrackExtras.kt:144-146). 401/403 → {@link #invalidateToken} and
     * one retry, the search's own refusal pair (:223). Timeout 15 s, the Spicy deadline.
     */
    private static void fetchAnalysisBody(final String id, final String forKey) {
        try {
            int code = 0;
            String body = null;
            try {
                String bearer = bearer(ANALYSIS_TIMEOUT_MS);
                if (bearer != null) {
                    LyricsHttp.Response response = requestAnalysisWith(bearer, id);
                    if (response.code == 401 || response.code == 403) {
                        invalidateToken();
                        String refreshed = bearer(ANALYSIS_TIMEOUT_MS);
                        if (refreshed != null) {
                            response = requestAnalysisWith(refreshed, id);
                        }
                    }
                    code = response.code;
                    body = response.body;
                }
            } catch (Throwable e) {
                LyricsLog.debug("spotify", "analysis: " + e);
            }
            if (code == 404) {
                LyricsLog.info("spotify", "analysis: none for " + id + " (cached)");
                SpotifyAnalysis.store(id, null);
                return;
            }
            if (code < 200 || code >= 300 || TextUtils.isEmpty(body)) {
                return;
            }
            SpotifyAnalysis analysis = SpotifyAnalysis.fromSpotify(body);
            if (analysis == null) {
                LyricsLog.debug("spotify", "analysis: the document is malformed, not cached");
                return;
            }
            SpotifyAnalysis.store(id, analysis);
            LyricsLog.info("spotify", "analysis: stored " + id + " — tempo "
                    + String.format(java.util.Locale.ROOT, "%.3f", analysis.tempo)
                    + ", " + analysis.segmentCount() + " segments");
            installAnalysis(analysis, forKey);
        } finally {
            synchronized (SpotifyCatalog.class) {
                ANALYSIS_IN_FLIGHT.remove(id);
            }
        }
    }

    /**
     * The reference's exact header pair (SpotifyTrackExtras.kt:126-130) — the probe's green
     * pair. The bare bearer route ({@code LyricsHttp.get(url, timeout, bearer)}) attaches only
     * the Authorization header, so the pair rides {@link LyricsHttp#getWithHeaders} like the
     * search's own headers do: the shared funnel with its headers intact (the 1.12.84 lesson).
     */
    private static LyricsHttp.Response requestAnalysisWith(String bearer, String id)
            throws java.io.IOException {
        return LyricsHttp.getWithHeaders(ANALYSIS_URL + id + "?format=json", ANALYSIS_TIMEOUT_MS,
                "Authorization", "Bearer " + bearer,
                "app-platform", "WebPlayer");
    }

    /**
     * The replay consult (the record's CP7), self-sufficient after walk round 1: MEMORY and
     * the store serve settled replays without ever reaching {@link #resolve}, so the consult
     * learns the id itself when the map misses — it asks {@link SpicyTrackSearch#match}, the
     * resolve's own first step with its own backoff ladder, the shape upstream runs
     * (SpotifyTrackExtras.trackIds resolves per track appearance). Gated on the Spicy source
     * being enabled: with Spicy deactivated the record's stated limitation stands and the
     * track keeps the live chain. The sheet's bind calls this with the query it is about to
     * look up; {@code forKey} is captured on the UI thread at call time, and the background
     * view's artKey guard re-checks it at install.
     */
    public static void consultAnalysis(final LyricsSource.LyricsQuery query, final String forKey) {
        if (query == null || TextUtils.isEmpty(forKey) || !KawarpField.isSupported()) {
            return;
        }
        // Phase 155 (Part A): the whole consult — the map lookup and, on a miss, the blocking
        // SpicyTrackSearch.match — runs on the repository pool now, off the shared global
        // queue whose other tenant is the album blur (the captured stall's shape).
        LyricsRepository.POOL.execute(new Runnable() {
            @Override
            public void run() {
                String id = resolvedIdFor(query.key());
                if (TextUtils.isEmpty(id)) {
                    if (!spicySourceEnabled()) {
                        return;
                    }
                    Track track = searchShared(query, ANALYSIS_TIMEOUT_MS);
                    if (track == null || TextUtils.isEmpty(track.id)) {
                        LyricsLog.debug("spotify",
                                "analysis: no replay id for \"" + query.title + "\"");
                        return;
                    }
                    LyricsLog.debug("spotify",
                            "analysis: replay id " + track.id + " for \"" + query.title + "\"");
                    id = track.id;
                    rememberResolved(query.key(), id);
                }
                consultOrFetch(id, forKey);
            }
        });
    }

    /** Whether the Spicy source is switched on — the consult's search fallback rides it, so a
     * deactivated Spicy keeps the live chain (the record's stated limitation). */
    private static boolean spicySourceEnabled() {
        for (LyricsSource source : LyricsSources.enabled()) {
            if (SpicyLyricsSource.ID.equals(source.id())) {
                return true;
            }
        }
        return false;
    }

    /** The session map's lookup, loading the persisted copy on first use. Package-visible:
     * CanvasFinder's consult reads the same map (Phase 68a) — one resolution serves both.
     * §BH (F17): the MAP READ runs OUTSIDE the class lock (the wrapper's own monitor guards
     * the access-order mutation) — the reader's canvas asks sat for minutes on this lock
     * while some other holder kept it, and WYK's memo hit beside them. */
    static String resolvedIdFor(String queryKey) {
        synchronized (SpotifyCatalog.class) {
            loadResolved();
        }
        return RESOLVED_IDS.get(queryKey);
    }

    /** The session map's write, persisted at once (a tiny JSON, capped by the LRU eviction).
     * Package-visible: CanvasFinder's consult records through here too (Phase 68a). */
    static void rememberResolved(String queryKey, String id) {
        if (TextUtils.isEmpty(queryKey) || TextUtils.isEmpty(id)) {
            return;
        }
        synchronized (SpotifyCatalog.class) {
            loadResolved();
            RESOLVED_IDS.put(queryKey, id);
            persistResolved();
        }
    }

    /** §BH: the Debugging row's canvas clear — the resolved-id map (in memory + its JSON).
     * A stale or garbage entry re-resolves through the search on the next ask. */
    static void clearResolved() {
        synchronized (SpotifyCatalog.class) {
            loadResolved();
            RESOLVED_IDS.clear();
            persistResolved();
        }
    }

    /**
     * The in-flight tier-1 searches, keyed by the query key: the one-search-per-track rule
     * (the Phase 68a follow-up). Three consumers ask the same Spicy track search — the lyrics
     * resolve's first tier, the replay consult's fallback, and the canvas ask — and on a
     * brand-new track they can reach the resolved-id map in the same second, each firing its
     * own identical request (the reader's log showed a track searched twice in one second).
     * The second and third caller await the first's answer instead: one search leaves the
     * phone, and every consumer reads the SAME Track.
     *
     * <p>Quality parity is the acceptance bar (the reader's constraint): the shared call is
     * the verbatim search each consumer would have run alone — same request, same internal
     * verdict gates, the same Track with its alternates — so the lyrics resolve receives
     * exactly what its own solo search would have answered, and a shared null is still a
     * null (the catalog walk below runs untouched). The search's own 5 s deadline governs
     * its length, under every caller's budget, so a joiner cannot time out earlier than a
     * solo search would have made it wait. F9a's raw-GET dedupe inside SpicyTrackSearch.match
     * composes with this: the shared call shares the whole match (id resolution included),
     * F9a dedupes the raw GET across all call sites — both stay.
     */
    private static final java.util.HashMap<String, java.util.concurrent.FutureTask<Track>>
            SEARCHES_IN_FLIGHT = new java.util.HashMap<>();

    /** The tier-1 search, shared: the leader runs it on its own thread, joiners await it
     * bounded by their own budget. Package-visible — CanvasFinder's ask rides it too. */
    static Track searchShared(final LyricsSource.LyricsQuery query, final int timeoutMs) {
        final String key = query == null ? null : query.key();
        if (key == null) {
            // Unkeyed queries cannot share; behave exactly as a solo search.
            return SpicyTrackSearch.match(query, timeoutMs);
        }
        java.util.concurrent.FutureTask<Track> task;
        boolean leader;
        synchronized (SpotifyCatalog.class) {
            java.util.concurrent.FutureTask<Track> running = SEARCHES_IN_FLIGHT.get(key);
            if (running == null) {
                task = new java.util.concurrent.FutureTask<>(new java.util.concurrent.Callable<Track>() {
                    @Override
                    public Track call() {
                        return SpicyTrackSearch.match(query, timeoutMs);
                    }
                });
                SEARCHES_IN_FLIGHT.put(key, task);
                leader = true;
            } else {
                task = running;
                leader = false;
            }
        }
        try {
            if (leader) {
                task.run();
                try {
                    return task.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    // The leader's own search failed: the same as a failed solo search.
                    return null;
                }
            }
            try {
                return task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                // The joiner's own budget ran out: the same answer a solo search over it
                // would have given.
                return null;
            } catch (java.util.concurrent.ExecutionException e) {
                // The leader's search failed: the same as a failed own search.
                return null;
            }
        } catch (InterruptedException e) {
            return null;
        } finally {
            if (leader) {
                synchronized (SpotifyCatalog.class) {
                    // Identity check: a finished leader's slot may already have been taken
                    // over by a fresh registration (a joiner still holding the old task
                    // reference completes against it at once either way).
                    if (SEARCHES_IN_FLIGHT.get(key) == task) {
                        SEARCHES_IN_FLIGHT.remove(key);
                    }
                }
            }
        }
    }

    private static File resolvedFile() {
        try {
            File cache = ApplicationLoader.applicationContext.getCacheDir();
            return cache == null ? null : new File(cache, "spotify/resolved.json");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Caller holds the class lock. A bad copy reads as empty and is rewritten at the next write. */
    private static void loadResolved() {
        if (resolvedLoaded) {
            return;
        }
        resolvedLoaded = true;
        File file = resolvedFile();
        if (file == null || !file.isFile()) {
            return;
        }
        try {
            JSONObject root = new JSONObject(readText(file));
            JSONArray names = root.names();
            if (names == null) {
                return;
            }
            for (int i = 0; i < names.length() && RESOLVED_IDS.size() < RESOLVED_CAP; i++) {
                String key = names.optString(i, null);
                String id = key == null ? null : root.optString(key, null);
                if (!TextUtils.isEmpty(key) && !TextUtils.isEmpty(id)) {
                    RESOLVED_IDS.put(key, id);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Caller holds the class lock. A failed write leaves the session map in memory only. */
    private static void persistResolved() {
        File file = resolvedFile();
        if (file == null) {
            return;
        }
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory()) {
                dir.mkdirs();
            }
            File temp = new File(dir, file.getName() + ".tmp");
            writeText(temp, new JSONObject(RESOLVED_IDS).toString());
            if (!temp.renameTo(file)) {
                file.delete();
                temp.renameTo(file);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String readText(File file) throws Exception {
        InputStream in = new FileInputStream(file);
        try {
            byte[] buffer = new byte[(int) Math.min(Integer.MAX_VALUE, file.length())];
            int read = 0;
            while (read < buffer.length) {
                int count = in.read(buffer, read, buffer.length - read);
                if (count <= 0) {
                    break;
                }
                read += count;
            }
            return new String(buffer, 0, read, StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void writeText(File file, String text) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** The UI hop both install paths share: the sheet forwards to the panel, whose background
     * view runs the artKey guard (Part C). A closed sheet drops the install — the disk cache
     * holds the document and the track's next bind consult re-seats it. */
    private static void installAnalysis(final SpotifyAnalysis analysis, final String forKey) {
        if (analysis == null || TextUtils.isEmpty(forKey)) {
            return;
        }
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                PlayerSheet.installMotionAnalysis(analysis, forKey);
            }
        });
    }

    /** The search page's items, reduced to candidates; a page that failed to load is empty. */
    private static List<Candidate> parseCandidates(JSONArray items) {
        List<Candidate> out = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                Candidate candidate = candidate(items.optJSONObject(i));
                if (candidate != null) {
                    out.add(candidate);
                }
            }
        }
        return out;
    }

    /** Whether the union already carries this id; the two searches overlap on popular tracks. */
    private static boolean containsId(List<Candidate> candidates, String id) {
        for (Candidate candidate : candidates) {
            if (candidate.id.equals(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The album search's answer, or an empty list when it failed, was interrupted or took too
     * long - it is a second chance, never a reason to fail the lookup (the reference wraps its
     * album query the same way, AnonymousSpotifyCatalogSearch.search :44-47). The cascade's own
     * source timeout fires before this bound does; the generous wait just keeps the future from
     * outliving the lookup.
     */
    private static List<Candidate> awaitCandidates(java.util.concurrent.Future<List<Candidate>> future,
                                                   int timeoutMs) {
        try {
            return future.get(timeoutMs * 2L + 1000L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
        } catch (java.util.concurrent.ExecutionException e) {
            // The album search fails soft on its own; nothing to add.
        }
        return new ArrayList<>();
    }

    /** Searches with the accountless bearer token, refreshing it once if it has gone stale. */
    private static JSONArray search(String title, String artist, int timeoutMs) {
        String bearer = bearer(timeoutMs);
        if (bearer == null) {
            return null;
        }
        JSONArray items = searchWith(bearer, title, artist, timeoutMs);
        if (items == null) {
            // The token can be rejected early; one forced refresh is worth trying.
            invalidateToken();
            String refreshed = bearer(timeoutMs);
            if (refreshed != null) {
                items = searchWith(refreshed, title, artist, timeoutMs);
            }
        }
        return items;
    }

    private static JSONArray searchWith(String bearer, String title, String artist, int timeoutMs) {
        String term = TextUtils.isEmpty(artist) ? title : title + " " + artist;
        // Pre-releases are asked for (the reference's own value): without it a track released this
        // week is invisible to the search that has to find it.
        String variables = "{\"searchTerm\":\"" + escape(term) + "\",\"offset\":0,\"limit\":"
                + SEARCH_LIMIT + ",\"numberOfTopResults\":5,\"includeAudiobooks\":false,"
                + "\"includeArtistHasConcertsField\":false,\"includePreReleases\":true,"
                + "\"includeLocalConcertsField\":false,\"includeAuthors\":false}";
        String extensions = "{\"persistedQuery\":{\"version\":1,\"sha256Hash\":\"" + SEARCH_HASH + "\"}}";
        String url = SEARCH_URL + "?operationName=searchDesktop"
                + "&variables=" + LyricsHttp.encode(variables)
                + "&extensions=" + LyricsHttp.encode(extensions);
        try {
            // The two raw HttpURLConnection blocks this file carried funnel through LyricsHttp
            // now, so both calls ride the shared keep-alive pool and the 8 s/12 s clamp instead of
            // asking the full lookup timeout for connect and read each. The header pairs keep the
            // exact set the search went out with before; the browser User-Agent must override
            // LyricsHttp's own, which the generic request sets first.
            LyricsHttp.Response response = LyricsHttp.getWithHeaders(url, timeoutMs,
                    "User-Agent", USER_AGENT,
                    "Accept", "application/json",
                    "Authorization", "Bearer " + bearer,
                    "app-platform", "WebPlayer",
                    "content-type", "application/json;charset=UTF-8");
            int code = response.code;
            if (code == 401 || code == 403) {
                LyricsLog.debug("spotify", "search: HTTP " + code + ", the token was refused");
                return null;
            }
            if (code < 200 || code >= 300) {
                LyricsLog.debug("spotify", "search: HTTP " + code);
                return null;
            }
            JSONObject root = LyricsHttp.json(response.body);
            if (root == null) {
                LyricsLog.debug("spotify", "search: the answer is not JSON");
                return null;
            }
            JSONObject data = root.optJSONObject("data");
            if (data == null || data.optJSONObject("searchV2") == null) {
                // A rotated persisted-query hash answers without a data block at all.
                LyricsLog.debug("spotify", "search: the answer's shape changed");
                return null;
            }
            JSONObject search = data.optJSONObject("searchV2");
            JSONObject tracks = search.optJSONObject("tracksV2");
            JSONArray items = tracks == null ? null : tracks.optJSONArray("items");
            if (items == null) {
                LyricsLog.debug("spotify", "search: the answer's shape changed");
                return null;
            }
            return items;
        } catch (Throwable e) {
            LyricsLog.debug("spotify", "search: " + e);
            return null;
        }
    }

    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Mobile Safari/537.36";

    /**
     * The accountless bearer token: a cache read under the LOCK when one is good or the ladder
     * is resting, otherwise a bootstrap. Phase 155 (Part B): the bootstrap's embed-page GET no
     * longer runs inside the LOCK — the captured stall had warmUp's hung bootstrap holding it
     * for 7.7 s while four waiters (the lyrics cascade among them) queued on this monitor. The
     * fetch runs outside; a caller that arrives during a bootstrap joins it bounded by its own
     * timeout, past which the cached/rest answer stands (the same soft-null the callers already
     * handle — a failed fetch caches nothing and the ladder still rests). The shape is the
     * /tmp/p155 harness's 12-check machine verbatim; the field names carry the file's token
     * prefix where the harness's locals did not.
     */
    private static String bearer(int timeoutMs) {
        final long deadline = android.os.SystemClock.elapsedRealtime() + Math.max(1, timeoutMs);
        long joinedEpoch = -1;
        while (true) {
            boolean own = false;
            synchronized (LOCK) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (token != null && now < tokenExpiresAt - TOKEN_MARGIN_MS) {
                    return token;
                }
                // The ladder rest: 10 s after the first failure, doubling per consecutive failure to
                // 60 s at most. A still-valid token is served through the rest, as it always was.
                if (tokenFailures > 0 && now - tokenFailedAt < tokenRestMs(tokenFailures)) {
                    return token;
                }
                if (!tokenBootstrapOut) {
                    tokenBootstrapOut = true;
                    own = true;
                } else {
                    joinedEpoch = tokenEpoch;
                }
            }
            if (!own) {
                // Join the out bootstrap bounded by this caller's own timeout — never queue on
                // the LOCK monitor behind its full network hang (the captured 7.1 s wait,
                // four waiters deep). Wait/release rides the epoch so a spurious wakeup or a
                // completion between this read and the wait cannot strand the joiner.
                synchronized (LOCK) {
                    long remaining;
                    while ((remaining = deadline - android.os.SystemClock.elapsedRealtime()) > 0
                            && tokenEpoch == joinedEpoch) {
                        try {
                            LOCK.wait(remaining);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return token;
                        }
                    }
                    if (tokenEpoch == joinedEpoch) {
                        return token;
                    }
                }
                continue; // A bootstrap completed: re-read the state it left behind.
            }
            // This caller owns the bootstrap. The embed-page GET runs OUTSIDE the LOCK — a hung
            // fetch must not serialize every other bearer caller behind it (the capture).
            String fresh = null;
            Throwable thrown = null;
            try {
                fresh = fetchToken(timeoutMs);
            } catch (Throwable t) {
                thrown = t; // fetchToken already catches Throwable — belt-and-braces only
            }
            synchronized (LOCK) {
                try {
                    if (thrown != null || fresh == null) {
                        long now = android.os.SystemClock.elapsedRealtime();
                        tokenFailedAt = now;
                        tokenFailures++;
                        LyricsLog.warn("spotify", "token: resting "
                                + tokenRestMs(tokenFailures) / 1000 + " s (consecutive failure "
                                + tokenFailures + ") before asking again");
                        return token;
                    }
                    tokenFailedAt = 0;
                    tokenFailures = 0;
                    return fresh;
                } finally {
                    // The failure bookkeeping above is written before this notify: a joiner
                    // waking on the epoch bump always reads the settled state (no retry storm —
                    // the rest gate answers until it expires). The gate clears even on the
                    // belt-and-braces throw path, so a dead fetch can never wedge it.
                    tokenBootstrapOut = false;
                    tokenEpoch++;
                    LOCK.notifyAll();
                }
            }
        }
    }

    /** The rest the ladder prescribes after this many consecutive bootstrap failures. */
    private static long tokenRestMs(int failures) {
        return Math.min(TOKEN_FAILURE_REST_MS << Math.min(failures - 1, 5), TOKEN_FAILURE_REST_MAX_MS);
    }

    private static void invalidateToken() {
        synchronized (LOCK) {
            token = null;
            tokenExpiresAt = 0;
        }
    }

    /**
     * Fetches the token before any lookup needs it (the reference's warmUp, which the Spicy
     * provider calls when its session starts). Without it the first song after an app start pays
     * for the embed-page round trip inside its own lookup timeout. Cheap when the token is
     * already good: the call just checks the cache under the lock and comes back.
     */
    public static void warmUp() {
        LyricsRepository.POOL.execute(() -> bearer(10_000));
    }

    private static String fetchToken(int timeoutMs) {
        try {
            // Through the shared client like the search; the embed page only needs the browser
            // User-Agent and its HTML accept (LyricsHttp sets the browser pair last, so it wins).
            LyricsHttp.Response response = LyricsHttp.getWithHeaders(EMBED_URL, timeoutMs,
                    "User-Agent", USER_AGENT,
                    "Accept", "text/html");
            int code = response.code;
            if (code != 200) {
                LyricsLog.warn("spotify", "token: the embed page answered HTTP " + code);
                return null;
            }
            String html = response.body;
            if (TextUtils.isEmpty(html)) {
                LyricsLog.warn("spotify", "token: the embed page carried no body");
                return null;
            }
            java.util.regex.Matcher matcher = NEXT_DATA.matcher(html);
            if (!matcher.find()) {
                LyricsLog.warn("spotify", "token: the embed page has no __NEXT_DATA__");
                return null;
            }
            JSONObject next = LyricsHttp.json(matcher.group(1));
            if (next == null) {
                LyricsLog.warn("spotify", "token: the embed page's __NEXT_DATA__ is not JSON");
                return null;
            }
            JSONObject props = next.optJSONObject("props");
            JSONObject pageProps = props == null ? null : props.optJSONObject("pageProps");
            JSONObject state = pageProps == null ? null : pageProps.optJSONObject("state");
            JSONObject settings = state == null ? null : state.optJSONObject("settings");
            JSONObject session = settings == null ? null : settings.optJSONObject("session");
            if (session == null) {
                LyricsLog.warn("spotify", "token: the embed page's session is gone");
                return null;
            }
            String accessToken = session.optString("accessToken", null);
            if (TextUtils.isEmpty(accessToken)) {
                LyricsLog.warn("spotify", "token: the session carries no access token");
                return null;
            }
            long expiresAt = session.optLong("accessTokenExpirationTimestampMs", 0L);
            synchronized (LOCK) {
                token = accessToken;
                tokenExpiresAt = expiresAt > 0
                        ? android.os.SystemClock.elapsedRealtime()
                            + Math.max(0L, expiresAt - System.currentTimeMillis())
                        : android.os.SystemClock.elapsedRealtime() + 30 * 60_000L;
            }
            return accessToken;
        } catch (Throwable e) {
            LyricsLog.warn("spotify", "token: " + e);
            return null;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Matching
    // ---------------------------------------------------------------------------------------

    /** One search hit, reduced to what the matcher scores. */
    static final class Candidate {
        final String id;
        final String uri;
        final String name;
        final List<String> artists;
        final String album;
        final long durationMs;

        Candidate(String id, String uri, String name, List<String> artists, String album, long durationMs) {
            this.id = id;
            this.uri = uri;
            this.name = name;
            this.artists = artists;
            this.album = album;
            this.durationMs = durationMs;
        }
    }

    private static Candidate candidate(JSONObject item) {
        if (item == null) {
            return null;
        }
        JSONObject wrapper = item.optJSONObject("item");
        JSONObject data = wrapper == null ? item.optJSONObject("data") : wrapper.optJSONObject("data");
        if (data == null) {
            data = wrapper;
        }
        if (data == null) {
            return null;
        }
        if (data.has("data")) {
            JSONObject inner = data.optJSONObject("data");
            if (inner != null) {
                data = inner;
            }
        }
        String uri = data.optString("uri", null);
        String id = data.optString("id", null);
        if (TextUtils.isEmpty(id) && !TextUtils.isEmpty(uri) && uri.startsWith("spotify:track:")) {
            id = uri.substring("spotify:track:".length());
        }
        if (TextUtils.isEmpty(id)) {
            return null;
        }
        String name = data.optString("name", "");
        JSONObject artistsNode = data.optJSONObject("artists");
        ArrayList<String> artists = new ArrayList<>();
        if (artistsNode != null) {
            JSONArray items = artistsNode.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject artist = items.optJSONObject(i);
                    if (artist == null) {
                        continue;
                    }
                    JSONObject profile = artist.optJSONObject("profile");
                    String artistName = profile != null ? profile.optString("name", null) : null;
                    if (TextUtils.isEmpty(artistName)) {
                        artistName = artist.optJSONObject("data") != null
                                ? artist.optJSONObject("data").optJSONObject("profile") != null
                                    ? artist.optJSONObject("data").optJSONObject("profile").optString("name", null)
                                    : null
                                : null;
                    }
                    if (!TextUtils.isEmpty(artistName)) {
                        artists.add(artistName);
                    }
                }
            }
        }
        JSONObject album = data.optJSONObject("albumOfTrack");
        String albumName = album == null ? null : album.optString("name", null);
        long duration = 0L;
        JSONObject durationNode = data.optJSONObject("duration");
        if (durationNode != null) {
            duration = durationNode.optLong("totalMilliseconds", 0L);
        }
        if (duration <= 0L && data.has("duration_ms")) {
            duration = data.optLong("duration_ms", 0L);
        }
        return new Candidate(id, uri, name, artists, albumName, duration);
    }

    /**
     * Scores the candidates against the query and returns the winner, or null when none clears the
     * floor or the top two are too close to call.
     */
    public static final class Matcher {

        static final int MINIMUM_SCORE = 82;
        static final double MINIMUM_TITLE_SIMILARITY = 0.78;
        static final double MINIMUM_ARTIST_SIMILARITY = 0.55;
        static final long MAXIMUM_DURATION_DELTA_MS = 8000L;
        static final int MINIMUM_WINNER_MARGIN = 4;
        static final double DURATION_SCORE_WINDOW_MS = 15000.0;
        static final long SAME_RECORDING_DURATION_MS = 2000L;
        static final int MAXIMUM_ALTERNATES = 3;

        private static final double TITLE_WEIGHT = 55.0;
        private static final double ARTIST_WEIGHT = 30.0;
        private static final double DURATION_WEIGHT = 15.0;
        private static final double UNEXPLAINED_PART_PENALTY = 10.0;

        /**
         * Words that mark a different recording of the same song, the reference's own list verbatim
         * (SpotifyTrackMatcher.versionTerms, :65). Language versions are different recordings
         * (Mesmerizer's "Official English Version"), which is why "english" and "japanese" are
         * here; the wider list this port once carried (deluxe, anniversary, mono, stereo, edit,
         * radio…) is the reference's to widen, not ours - a deluxe edition is still the same song.
         */
        private static final HashSet<String> VERSION_TERMS = new HashSet<>(Arrays.asList(
                "acoustic", "cover", "demo", "english", "inst", "japanese", "extended",
                "instrumental", "karaoke", "live", "mix", "remaster", "remastered", "remix",
                "slowed", "sped"));

        /** Where a title splits into parts, for {@link #titleParts}. */
        private static final Pattern TITLE_SPLIT = Pattern.compile(
                "\\s+[-\\u2013\\u2014|/]\\s+|[\\uFF0F\\uFF5C()\\[\\]\\uFF08\\uFF09\\u3010\\u3011\\u300C\\u300D]");
        /** A part that is only a credit ("feat. X", "prod. Y") is not a title. */
        private static final Pattern CREDIT_PART = Pattern.compile("(feat|featuring|ft|with|prod)\\b.*");

        private Matcher() {
        }

        static Track match(LyricsSource.LyricsQuery query, List<Candidate> candidates) {
            // One recording can appear twice on a page (a single and a compilation); the reference
            // deduplicates before ranking, so a repeated id cannot manufacture a tie
            // (SpotifyTrackMatcher.resolve, :91).
            ArrayList<Candidate> unique = new ArrayList<>(candidates.size());
            for (Candidate candidate : candidates) {
                if (!containsId(unique, candidate.id)) {
                    unique.add(candidate);
                }
            }

            ArrayList<Scored> scored = new ArrayList<>();
            for (Candidate candidate : unique) {
                Scored value = score(query, candidate);
                if (value != null) {
                    scored.add(value);
                }
            }
            if (scored.isEmpty()) {
                LyricsLog.debug("spotify", "scored none of " + candidates.size()
                        + ": every candidate off-length, a different version or unnamed");
                return null;
            }
            // The reference's own order: score, then the smaller length difference, then the id
            // (SpotifyTrackMatcher.resolve, :94). Equal scores are broken by length and id rather
            // than by whichever search listed the candidate first.
            Collections.sort(scored, new java.util.Comparator<Scored>() {
                @Override
                public int compare(Scored a, Scored b) {
                    int byScore = Long.compare(b.score, a.score);
                    if (byScore != 0) {
                        return byScore;
                    }
                    int byDelta = Long.compare(a.durationDeltaMs, b.durationDeltaMs);
                    if (byDelta != 0) {
                        return byDelta;
                    }
                    return a.candidate.id.compareTo(b.candidate.id);
                }
            });
            Scored best = scored.get(0);
            if (best.score < MINIMUM_SCORE
                    || best.titleSimilarity < MINIMUM_TITLE_SIMILARITY
                    || best.artistSimilarity < MINIMUM_ARTIST_SIMILARITY) {
                LyricsLog.debug("spotify", "best \"" + best.candidate.name + "\" scored "
                        + best.score + "/100 (title " + two(best.titleSimilarity)
                        + ", artist " + two(best.artistSimilarity) + ") — below the floor");
                return null;
            }
            if (scored.size() > 1 && best.score - scored.get(1).score < MINIMUM_WINNER_MARGIN) {
                // Spotify lists one recording as a single, an album track and a compilation, often
                // with only one of them carrying the community upload. A unique exact album match
                // picks which to ask first; a tie with no unique album match still resolves when
                // every tied candidate is that one recording, and only genuinely different songs
                // stay unresolved (SpotifyTrackMatcher.resolve, :106-114). Giving up on the whole
                // tie, as this once did, is what sent The Chain to the catalogue copy with its
                // line timing and Teenage Dirtbag to no match at all.
                ArrayList<Scored> tied = new ArrayList<>();
                for (Scored other : scored) {
                    if (best.score - other.score >= MINIMUM_WINNER_MARGIN) {
                        break;
                    }
                    tied.add(other);
                }
                String sourceAlbum = normalize(query.album == null ? "" : query.album);
                Scored albumMatch = null;
                if (!sourceAlbum.isEmpty()) {
                    for (Scored other : tied) {
                        if (!sourceAlbum.equals(normalize(other.candidate.album))) {
                            continue;
                        }
                        if (albumMatch == null) {
                            albumMatch = other;
                        } else {
                            // More than one pressing carries the source album, so none of them
                            // is the unique pick. The reference's singleOrNull lands here too
                            // (SpotifyTrackMatcher.resolve, :108) and falls through to the
                            // same-recording check rather than giving up - which is what still
                            // resolved Teenage Dirtbag's eight pressings in the app.
                            albumMatch = null;
                            break;
                        }
                    }
                }
                if (albumMatch != null) {
                    best = albumMatch;
                } else if (!allSameRecording(best, tied)) {
                    LyricsLog.debug("spotify", "tie of " + tied.size()
                            + ": different recordings — \"" + best.candidate.name + "\" vs \""
                            + tied.get(1).candidate.name + "\"");
                    return null;
                } else {
                    LyricsLog.debug("spotify", "tie of " + tied.size()
                            + " resolved: one recording, the best-ranked wins");
                }
            }
            ArrayList<String> alternates = new ArrayList<>();
            for (int i = 0; i < scored.size() && alternates.size() < MAXIMUM_ALTERNATES; i++) {
                Scored other = scored.get(i);
                // Another pressing of the winner itself - the same song, byline and length
                // (SpotifyTrackMatcher's alternates, :119) - not merely another candidate that
                // resembles the query. The winner is skipped wherever the tie-break left it.
                if (!other.candidate.id.equals(best.candidate.id)
                        && sameRecording(best.candidate, other.candidate)) {
                    alternates.add(other.candidate.id);
                }
            }
            String artists = TextUtils.join(", ", best.candidate.artists);
            return new Track(best.candidate.id, best.candidate.name, artists,
                    best.candidate.album, best.candidate.durationMs, alternates);
        }

        /** Whether every candidate inside the winner margin is the winner's own recording. */
        private static boolean allSameRecording(Scored best, ArrayList<Scored> tied) {
            for (Scored other : tied) {
                if (!sameRecording(best.candidate, other.candidate)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Whether two candidates are the same recording listed twice - a single, an album track
         * and a compilation of one song. Loose on purpose: only near-tied, already-plausible
         * candidates get here, and remixes and language versions have already been scored out.
         * Spotify lists one recording as "YARARARA" by one artist and "YARARARA" with a featured
         * artist added (SpotifyTrackMatcher.sameRecording, :128-131).
         */
        private static boolean sameRecording(Candidate a, Candidate b) {
            return !Collections.disjoint(titleParts(a.name), titleParts(b.name))
                    && !Collections.disjoint(normalizedArtists(a), normalizedArtists(b))
                    && Math.abs(a.durationMs - b.durationMs) <= SAME_RECORDING_DURATION_MS;
        }

        private static List<String> normalizedArtists(Candidate candidate) {
            ArrayList<String> out = new ArrayList<>();
            for (String artist : candidate.artists) {
                String normalized = normalize(artist);
                if (!normalized.isEmpty()) {
                    out.add(normalized);
                }
            }
            return out;
        }

        /**
         * The whole title plus its pieces around " - ", "/", "|" and the CJK brackets
         * (SpotifyTrackMatcher.titleParts, :196). A credit like "(feat. X)" is not a title: two
         * songs sharing one are not the same song, so a part that is only a credit is dropped.
         */
        private static List<String> titleParts(String title) {
            ArrayList<String> out = new ArrayList<>();
            if (title == null) {
                return out;
            }
            ArrayList<String> pieces = new ArrayList<>();
            pieces.add(title);
            Collections.addAll(pieces, TITLE_SPLIT.split(title));
            for (String piece : pieces) {
                String normalized = normalize(piece.trim());
                if (normalized.isEmpty() || CREDIT_PART.matcher(normalized).matches()) {
                    continue;
                }
                if (!out.contains(normalized)) {
                    out.add(normalized);
                }
            }
            return out;
        }

        private static final class Scored {
            final Candidate candidate;
            /** Rounded to a whole point and clamped to 0..100, the reference's scale. */
            final long score;
            final double titleSimilarity;
            final double artistSimilarity;
            final long durationDeltaMs;

            Scored(Candidate candidate, long score, double titleSimilarity, double artistSimilarity,
                   long durationDeltaMs) {
                this.candidate = candidate;
                this.score = score;
                this.titleSimilarity = titleSimilarity;
                this.artistSimilarity = artistSimilarity;
                this.durationDeltaMs = durationDeltaMs;
            }
        }

        private static String two(double value) {
            return String.format(java.util.Locale.ROOT, "%.2f", value);
        }

        /**
         * One candidate against the query, the reference's scoring (SpotifyTrackMatcher.score,
         * :133). A candidate that is off-length or carries a version word the query does not name
         * is not a weak candidate but no candidate at all - the reference filters both out before
         * anything is ranked (isPlausible, :226), where this port once let a version conflict buy
         * its way back in with points to spare.
         */
        private static Scored score(LyricsSource.LyricsQuery query, Candidate candidate) {
            // Players often show "イガク - Medicine" or "Artist - Title"; the parts are compared
            // too, and the best pair of parts is the similarity (SpotifyTrackMatcher.score, :135).
            List<String> localParts = titleParts(query.title);
            List<String> remoteParts = titleParts(candidate.name);
            if (localParts.isEmpty() || remoteParts.isEmpty()) {
                return null;
            }
            double titleSimilarity = 0.0;
            for (String local : localParts) {
                for (String remote : remoteParts) {
                    double similarity = dice(local, remote);
                    if (similarity > titleSimilarity) {
                        titleSimilarity = similarity;
                    }
                }
            }

            // Extra words only the Spotify title has mark another release ("（テスト盤-実演盤-）");
            // extra words only the player has are normal (bilingual titles), so they cost nothing.
            // Only the bracketed and dashed pieces count - the whole remote title is parts[0] and
            // is dropped here (SpotifyTrackMatcher.score, :140). This port once penalised every
            // remote word the query never mentioned, which took thirty points off "Building Steam
            // With a Grain of Salt" for the words after it.
            int unexplainedParts = 0;
            for (int i = 1; i < remoteParts.size(); i++) {
                boolean explained = false;
                for (String local : localParts) {
                    if (dice(local, remoteParts.get(i)) >= 0.5) {
                        explained = true;
                        break;
                    }
                }
                if (!explained) {
                    unexplainedParts++;
                }
            }

            double artistSimilarity = artistSimilarity(query.artist, candidate.artists);

            // Unknown length is not held against anyone: a player that sends the length after the
            // title has none, and taken as zero it would rule out every song
            // (SpotifyTrackMatcher.score, :145 - "unknown length from a queue entry still matches").
            long durationDeltaMs = query.durationSec <= 0
                    ? 0L
                    : Math.abs(candidate.durationMs - query.durationSec * 1000L);
            if (durationDeltaMs > MAXIMUM_DURATION_DELTA_MS) {
                return null;
            }
            double durationScore = Math.max(0.0, 1.0 - durationDeltaMs / DURATION_SCORE_WINDOW_MS);

            // A version word on one side only means a different recording, outright.
            if (!versionTerms(query.title).equals(versionTerms(candidate.name))) {
                return null;
            }

            long score = Math.round(titleSimilarity * TITLE_WEIGHT
                    + artistSimilarity * ARTIST_WEIGHT
                    + durationScore * DURATION_WEIGHT
                    - UNEXPLAINED_PART_PENALTY * unexplainedParts);
            if (score < 0L) {
                score = 0L;
            } else if (score > 100L) {
                score = 100L;
            }
            return new Scored(candidate, score, titleSimilarity, artistSimilarity, durationDeltaMs);
        }

        /**
         * The best pair between the query's artist names and the candidate's, each side split on
         * its joins (SpotifyTrackMatcher.artistSimilarity, :203). A player reports one artist
         * string - "Lotus Juice, Azumi Takahashi, ATLUS Sound Team, ATLUS GAME MUSIC" - and any
         * one of its names matching one of Spotify's is a match; scoring the whole string against
         * each Spotify artist is what once read this track's artist at 0.40 and refused Spicy the
         * id. An empty side scores zero, which is also the reference's rule: no artist, no match.
         */
        static double artistSimilarity(String queryArtist, List<String> candidateArtists) {
            List<String> localParts = splitArtists(queryArtist);
            ArrayList<String> remoteParts = new ArrayList<>();
            for (String artist : candidateArtists) {
                remoteParts.addAll(splitArtists(artist));
            }
            if (localParts.isEmpty() || remoteParts.isEmpty()) {
                return 0.0;
            }
            double best = 0.0;
            for (String local : localParts) {
                for (String remote : remoteParts) {
                    double similarity = dice(local, remote);
                    if (similarity > best) {
                        best = similarity;
                    }
                }
            }
            return best;
        }

        private static final Pattern ARTIST_SPLIT = Pattern.compile(
                "\\s+(?:feat(?:uring)?|ft|with|x)\\.?\\s+|\\s+&\\s+|[,;/]", Pattern.CASE_INSENSITIVE);

        /**
         * The whole name plus its pieces around joins - "feat", "ft", "with", "x", "&", commas and
         * slashes. The whole name stays in because "&" is both a join (YouTube Music's "Beyoncé &
         * JAY-Z", which Spotify lists as two artists) and part of a name ("Simon & Garfunkel")
         * (SpotifyTrackMatcher.splitArtists, :215).
         */
        static List<String> splitArtists(String value) {
            ArrayList<String> out = new ArrayList<>();
            if (value == null) {
                return out;
            }
            addArtistPart(out, value);
            for (String piece : ARTIST_SPLIT.split(value)) {
                addArtistPart(out, piece);
            }
            return out;
        }

        private static void addArtistPart(List<String> out, String piece) {
            String normalized = normalize(piece == null ? "" : piece.trim());
            if (!normalized.isEmpty() && !out.contains(normalized)) {
                out.add(normalized);
            }
        }

        /** How close two written titles must be to pass {@link #titlesRelated} on dice alone. */
        static final double RELATED_TITLE_SIMILARITY = 0.5;

        /**
         * Whether a provider's own track title can be the queried one: close as written, or the
         * query's title whole, word for word, inside it. For the providers that answer with a
         * record they chose themselves - LRCMux's fuzzy match brought back "Disease" for a "Die"
         * query - where a different song must not pass as the answer however well its length fits.
         */
        static boolean titlesRelated(String theirs, String ours) {
            String left = normalize(theirs);
            String right = normalize(ours);
            if (left.isEmpty() || right.isEmpty()) {
                return true;
            }
            if (dice(left, right) >= RELATED_TITLE_SIMILARITY) {
                return true;
            }
            for (String word : right.split(" ")) {
                if (word.length() >= 3 && !containsToken(left, word)) {
                    return false;
                }
            }
            return true;
        }

        private static HashSet<String> versionTerms(String title) {
            HashSet<String> out = new HashSet<>();
            for (String part : normalize(title).split(" ")) {
                if (VERSION_TERMS.contains(part)) {
                    out.add(part);
                }
            }
            return out;
        }

        private static boolean containsToken(String haystack, String token) {
            int index = 0;
            while ((index = haystack.indexOf(token, index)) >= 0) {
                boolean leftOk = index == 0 || haystack.charAt(index - 1) == ' ';
                int after = index + token.length();
                boolean rightOk = after >= haystack.length() || haystack.charAt(after) == ' ';
                if (leftOk && rightOk) {
                    return true;
                }
                index = after;
            }
            return false;
        }

        /**
         * NFKD, folded to lowercase ASCII letters and digits, single-spaced. "&" folds to " and "
         * rather than to a space (SpotifyTrackMatcher.normalize, :169), so "Beyoncé & JAY-Z"
         * matches Spotify's "Beyoncé and Jay-Z" while {@link #splitArtists} still separates the
         * pieces.
         */
        public static String normalize(String value) {
            if (value == null) {
                return "";
            }
            String decomposed = Normalizer.normalize(value, Normalizer.Form.NFKD);
            StringBuilder sb = new StringBuilder(decomposed.length());
            boolean lastSpace = true;
            for (int i = 0; i < decomposed.length(); i++) {
                char c = decomposed.charAt(i);
                if (Character.getType(c) == Character.NON_SPACING_MARK) {
                    continue;
                }
                if (c == '&') {
                    if (!lastSpace) {
                        sb.append(' ');
                    }
                    sb.append("and");
                    lastSpace = false;
                    continue;
                }
                char lower = Character.toLowerCase(c);
                if (Character.isLetterOrDigit(lower)) {
                    sb.append(lower);
                    lastSpace = false;
                } else if (!lastSpace) {
                    sb.append(' ');
                    lastSpace = true;
                }
            }
            int length = sb.length();
            if (length > 0 && sb.charAt(length - 1) == ' ') {
                sb.setLength(length - 1);
            }
            return sb.toString();
        }

        /** Sørensen-Dice over character bigrams. */
        public static double dice(String a, String b) {
            if (a.equals(b)) {
                return 1.0;
            }
            if (a.isEmpty() || b.isEmpty()) {
                return 0.0;
            }
            if (a.length() < 2 || b.length() < 2) {
                return 0.0;
            }
            int[] countsA = new int[65536];
            for (int i = 0; i + 1 < a.length(); i++) {
                countsA[bigram(a, i)]++;
            }
            int overlap = 0;
            int totalB = 0;
            for (int i = 0; i + 1 < b.length(); i++) {
                int gram = bigram(b, i);
                totalB++;
                if (countsA[gram] > 0) {
                    countsA[gram]--;
                    overlap++;
                }
            }
            int totalA = a.length() - 1;
            return 2.0 * overlap / (totalA + totalB);
        }

        private static int bigram(String value, int index) {
            return (value.charAt(index) << 8 | value.charAt(index + 1)) & 0xFFFF;
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }
}
