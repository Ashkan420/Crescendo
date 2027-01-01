package crescendo.player;

import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.Utilities;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * The Spotify Canvas finder: a track's short portrait video loop, as an MP4 URL, asked by Spotify
 * track id from Spicy Lyrics' Canvas service — no key, no bearer, one {@code Accept} header
 * (Phase 68a; the port of the reference's {@code SpotifyCanvasFinder.kt} at v0.19.0 with the
 * audit addendum's §B corrections).
 *
 * <p>Canvas is decoration, so all of it is best effort: any failure is no URL, and whatever
 * consumes it falls back to what it would show otherwise. Answers are memoised per track id in
 * memory and on disk beside the lyrics store (<code>&lt;cacheDir&gt;/canvas/known.json</code>),
 * misses included, since about two tracks in three have no canvas — a hit is remembered for good
 * (a canvas does not un-exist), a miss is trusted for {@link #MISS_TTL_MS} in case one was added.
 * The reference's own memo file is at known-v2.json because its v1 predates the failures-not-misses
 * split; ours starts at the corrected shape, so the version rides the name.
 *
 * <p>A failed lookup (network, timeout, server error, a body without a usable answer) is never a
 * miss and is never remembered: it is asked once more after {@link #RETRY_DELAY_MS}, and then
 * nothing is asked for a pause that starts at {@link #FAILURE_PAUSE_MS} and doubles with each
 * failure in a row up to {@link #MAX_FAILURE_PAUSE_MS} — or for as long as the service's
 * {@code Retry-After} says when that is longer (§B: it replaces the ladder where it is longer,
 * still capped). A service that is down is not asked on every song; one that blipped is back soon.
 *
 * <p>Two divergences the port could not keep, both forced by our architecture:
 * <ul>
 * <li>The reference holds its coroutine mutex through the whole ask. Ours runs the ask
 * <em>outside</em> the lock — a two-call ask can take 12 s, and holding our lock that long
 * would block {@link #forget} (which 68b calls from the playback surface) behind it. The
 * caller's skip-settle already serializes tracks, so a duplicate concurrent ask is a rare
 * one-request cost, never a correctness problem.</li>
 * <li>{@code Retry-After} is read through {@link LyricsHttp}'s response record, which captures
 * it on 429 and 503 (the Spicy edge's own wording); the reference reads it on every failing
 * status. A 5xx with a Retry-After falls to the plain ladder — rare, and the ladder lands in
 * the same place.</li>
 * </ul>
 */
public final class CanvasFinder {

    private static final String TAG = "canvas";

    /** Spicy Lyrics' Canvas service, asked as {@code <BASE_URL>/provider/canvaslist/<id>}. */
    private static final String BASE_URL = "https://regional.canvasstore.slnode.spicylyrics.org";

    /** How long a miss is trusted before the track is asked about again: a day, so a stretch
     * where the service wrongly answered "none" doesn't cost canvases for long. */
    static final long MISS_TTL_MS = 24L * 60 * 60 * 1000;

    /** How long nothing is asked after a first failed lookup; it doubles with each one after. */
    static final long FAILURE_PAUSE_MS = 60L * 1000;

    /** The longest pause after failed lookups in a row. */
    static final long MAX_FAILURE_PAUSE_MS = 30L * 60 * 1000;

    /** The wait before asking a second time after a failure. */
    static final long RETRY_DELAY_MS = 1500L;

    /** The reference's own per-call budget for the canvas list (§B, SharedSpotify.kt:34-44). */
    private static final int LOOKUP_TIMEOUT_MS = 6000;

    /** The track search that resolves the id rides the same budget. */
    private static final int SEARCH_TIMEOUT_MS = 6000;

    /** §C: "skipping through songs, only the one that stays is looked up" — the bind's ask waits
     * this long, and a newer bind's consult cancels the pending one. */
    static final long TRACK_SETTLE_MS = 700L;

    private static final Object LOCK = new Object();

    /** The in-memory layer in front of the disk file, loaded once on first use. */
    private static final HashMap<String, MemoEntry> MEMO = new HashMap<>();
    private static boolean memoLoaded;

    /** When the last failure landed, and how long nothing is asked after it. Both under LOCK. */
    private static long failedAt = Long.MIN_VALUE / 2;
    private static long pauseMs;

    /** The consult's generation: a newer bind bumps it and cancels the pending settle. */
    private static int consultGeneration;

    private CanvasFinder() {
    }

    /**
     * The canvas MP4's URL, or null when the track has none, the lookup failed or the finder is
     * resting. Blocking — background threads only (the consult pool).
     */
    public static String find(String trackId) {
        if (!isTrackId(trackId)) {
            // §BH: this gate used to be silent — a caller's malformed id read as a miss with
            // no trace (every other find() path logs).
            LyricsLog.debug(TAG, "not a track id: " + trackId);
            return null;
        }
        final long now = System.currentTimeMillis();
        synchronized (LOCK) {
            loadMemo();
            MemoEntry known = MEMO.get(trackId);
            if (known != null) {
                if (!known.url.isEmpty()) {
                    LyricsLog.debug(TAG, trackId + " → hit (memo) " + known.url);
                    return known.url;
                }
                if (now - known.at < MISS_TTL_MS) {
                    // §BH: this return used to be silent — a memoised miss (a genuine empty
                    // answer, held 24 h) read as an ask that never ran: the reader's cleared
                    // memo re-memoised an empty answer and every subsequent ask went silent
                    // for a day. The silence dies here.
                    LyricsLog.debug(TAG, trackId + " → memoised miss, "
                            + (MISS_TTL_MS - (now - known.at)) / 60000 + " min left");
                    return null;
                }
            }
            if (now - failedAt < pauseMs) {
                LyricsLog.debug(TAG, trackId + " → resting "
                        + (pauseMs - (now - failedAt)) / 1000 + " s");
                return null;
            }
        }
        Answer answer;
        try {
            answer = askTwice(trackId);
        } catch (RetryLater later) {
            synchronized (LOCK) {
                pauseMs = Math.max(nextPauseMs(pauseMs), Math.min(later.afterMs, MAX_FAILURE_PAUSE_MS));
                failedAt = System.currentTimeMillis();
                LyricsLog.warn(TAG, trackId + " → Retry-After " + later.afterMs / 1000
                        + " s, resting " + pauseMs / 1000 + " s");
            }
            return null;
        }
        synchronized (LOCK) {
            if (answer == null) {
                pauseMs = nextPauseMs(pauseMs);
                failedAt = System.currentTimeMillis();
                LyricsLog.warn(TAG, trackId + " → failed twice, resting " + pauseMs / 1000 + " s");
                return null;
            }
            pauseMs = 0L;
            MEMO.put(trackId, new MemoEntry(answer.url == null ? "" : answer.url,
                    System.currentTimeMillis()));
            saveMemo();
        }
        if (answer.url != null) {
            LyricsLog.info(TAG, trackId + " → hit " + answer.url);
        } else {
            LyricsLog.info(TAG, trackId + " → miss (memoised " + MISS_TTL_MS / 3600000 + " h)");
        }
        return answer.url;
    }

    /** Drops a remembered canvas that failed to play (68b's stream failure), so the next ask
     * looks the track up again. Safe from any thread; never blocks on an in-flight ask. */
    public static void forget(String trackId) {
        if (TextUtils.isEmpty(trackId)) {
            return;
        }
        synchronized (LOCK) {
            if (MEMO.remove(trackId) != null) {
                saveMemo();
            }
        }
    }

    /** §BH (F19): whether the track's memo entry is an empty answer inside its TTL — the
     * gate that keeps the fallback scan from re-running on every ask after an all-miss. */
    static boolean memoisedMiss(String trackId) {
        if (!isTrackId(trackId)) {
            return false;
        }
        synchronized (LOCK) {
            loadMemo();
            MemoEntry known = MEMO.get(trackId);
            return known != null && known.url.isEmpty()
                    && System.currentTimeMillis() - known.at < MISS_TTL_MS;
        }
    }

    /** §BH (F19): the memoised miss's arm time, or -1 — the scan marker's pairing key (a
     * NEW miss re-arms the scan; the same miss scans once). */
    static long memoisedMissAt(String trackId) {
        if (!isTrackId(trackId)) {
            return -1L;
        }
        synchronized (LOCK) {
            loadMemo();
            MemoEntry known = MEMO.get(trackId);
            if (known != null && known.url.isEmpty()
                    && System.currentTimeMillis() - known.at < MISS_TTL_MS) {
                return known.at;
            }
            return -1L;
        }
    }

    /** §BH (F19): the per-track fallback-scan markers — the scan runs once per miss-arm
     * (or per 30 min), not per ask. Guarded by {@link #LOCK}. */
    private static final HashMap<String, Long> SCAN_DONE = new HashMap<>();

    /** §BH: the Debugging row's canvas clear — the in-memory memo and its disk file, the
     * service's rest ladder, the scan markers, and any pending consult (the generation
     * bump). The MP4 cache and the resolved-id map clear through their own statics
     * (PlayerHook assembles them). */
    public static void clearMemo() {
        synchronized (LOCK) {
            MEMO.clear();
            SCAN_DONE.clear();
            pauseMs = 0L;
            failedAt = 0L;
            saveMemo();
        }
        consultGeneration++;
    }

    /** §BH (F19): records a canvas FOUND FOR ANOTHER RECORDING under the asking track's id —
     * the loose fallback's adoption, so the next ask for this track is a memo hit. */
    static void adopt(String trackId, String url) {
        if (!isTrackId(trackId) || TextUtils.isEmpty(url)) {
            return;
        }
        synchronized (LOCK) {
            MEMO.put(trackId, new MemoEntry(url, System.currentTimeMillis()));
            saveMemo();
        }
    }

    /**
     * The canvas's landing: a hit's MP4 URL — and, since the §O revamp's glow-keeping, a
     * MISS — on the main thread, only for the consult that is still the latest one. The
     * sheet keeps the ambient's last glow alive across a track change (the reader's walk r3:
     * the field's album fluid flashed in the lookup window), and the miss is what tells it
     * the wait is over — the reference's unmount-with-url, said explicitly.
     */
    public interface CanvasResult {
        void onCanvas(String url);

        /** The lookup resolved empty (a genuine miss, a memoised miss, a rest or a
         *  failure): the sheet stops holding the glow. */
        void onMiss();
    }

    /**
     * The bind's ask, called from {@code PlayerSheet.bind} beside the replay consult. Settles
     * {@link #TRACK_SETTLE_MS} first (a skip cancels the pending ask by generation), then
     * resolves the Spotify id the way Phase 86's consult does — the session's resolved-id map
     * first, the track search as the fallback — and asks the canvas service. The master switch
     * is checked twice: here for the cheap early-out, and again at network time, since off
     * means no lookup is ever made.
     *
     * <p>The consult's own rule (a deactivated Spicy keeps the live chain) is a lyrics rule;
     * canvas has its own master switch, so the search fallback runs whenever canvas is on.
     */
    public static void consult(final LyricsSource.LyricsQuery query, final CanvasResult callback) {
        if (query == null || !query.valid() || !PlayerConfig.isCanvasEnabled()) {
            // §BH: this early-out used to be silent — the sheet's canvasConsultKey stayed
            // armed forever and every later re-ask gated off it, so no song seated a canvas
            // again until the plugin reloaded. The delivery contract is absolute: the
            // callback always fires.
            LyricsLog.debug("BH", "TEMP consult early-out qNull=" + (query == null)
                    + " valid=" + (query != null && query.valid())
                    + " master=" + PlayerConfig.isCanvasEnabled());
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    if (callback != null) {
                        callback.onMiss();
                    }
                }
            });
            return;
        }
        final int gen = ++consultGeneration;
        // §BH: the settle moved off CrescendoQueue — the serial queue also carries the art
        // file-probes (PlayerArt) and the quality probes, and one slow probe starved every
        // queued settle behind it: the ask never started, never logged (find() logs on every
        // path), and the canvas stayed down for every song. The UI thread's delayed post
        // cannot be starved by background work; the generation guard keeps the skip-cancel.
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                // TEMP §BH probe (stripped at green): the settle is the last silent hop —
                // a newer bind's generation cancels the pending ask without a trace, and the
                // reader's rapid next-cycling never let one song's ask through.
                LyricsLog.debug("BH", "TEMP consult settle gen=" + gen
                        + " cur=" + consultGeneration);
                if (gen != consultGeneration) {
                    return;
                }
                LyricsRepository.POOL.execute(new Runnable() {
                    @Override
                    public void run() {
                        ask(query, gen, callback);
                    }
                });
            }
        }, TRACK_SETTLE_MS);
    }

    /** The background body of {@link #consult}: resolve the id, ask, log, deliver. Runs off
     * main; the callback lands on it. */
    private static void ask(final LyricsSource.LyricsQuery query, final int gen,
                            final CanvasResult callback) {
        // TEMP §BH probe (stripped at green): the ask's start — with the settle line above,
        // a missing pair names the hop that ate the consult. The master rides the line: the
        // reader's instant misses (no poll, no find) were the master's own head-check.
        LyricsLog.debug("BH", "TEMP ask master=" + PlayerConfig.isCanvasEnabled()
                + " title=\"" + query.title + "\" gen=" + gen);
        if (!PlayerConfig.isCanvasEnabled()) {
            deliverMiss(gen, callback);
            return;
        }
        try {
            String id = SpotifyCatalog.resolvedIdFor(query.key());
            // TEMP §BH probe (stripped at green): the map's answer, bracketed — the silent
            // spans die one line at a time.
            LyricsLog.debug("BH", "TEMP ask map id=" + (id == null ? "null"
                    : id.substring(0, Math.min(6, id.length()))));
            if (!isTrackId(id)) {
                // §BH (F13): the session map's entry is not a track id (a legacy/garbage
                // write) — the old path handed it straight to find(), whose shape gate
                // returned null silently. Treat it as unresolved.
                id = null;
            }
            if (id == null) {
                // §BH (F16): the ask loses the resolution race on a fresh track — the lyrics
                // pipeline resolves the SAME query a beat later (its search provably succeeds
                // where ours re-searched through a dead token and blocked) and writes the same
                // map. Poll briefly before ever searching: the canvas rides the resolution
                // that is already in flight, one search per track, the rule's own shape.
                for (int i = 0; i < 8 && id == null; i++) {
                    try {
                        Thread.sleep(1000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (gen != consultGeneration) {
                        // A newer bind superseded this ask: stop, rather than run the search and the
                        // fallback scan for a song that is gone - calls that can trip the canvas
                        // service's Retry-After ladder for the track that stayed.
                        LyricsLog.debug(TAG, "consult superseded - stopped");
                        return;
                    }
                    id = SpotifyCatalog.resolvedIdFor(query.key());
                    LyricsLog.debug("BH", "TEMP ask poll " + (i + 1)
                            + " id=" + (id == null ? "null" : "ok"));
                }
            }
            if (!isTrackId(id)) {
                // §BH (F13): still nothing resolvable — the search is the last resort (its
                // token may be resting; the miss frees the glow either way).
                LyricsLog.debug(TAG, "no map id for \"" + query.title
                        + "\", searching (the canvas fallback)");
                if (gen != consultGeneration) {
                    // A newer bind superseded this ask: stop, rather than run the search and the
                    // fallback scan for a song that is gone - calls that can trip the canvas
                    // service's Retry-After ladder for the track that stayed.
                    LyricsLog.debug(TAG, "consult superseded - stopped");
                    return;
                }
                SpotifyCatalog.Track track = SpotifyCatalog.searchShared(query, SEARCH_TIMEOUT_MS);
                LyricsLog.debug("BH", "TEMP ask search=" + (track == null ? "null" : track.id));
                if (track == null || TextUtils.isEmpty(track.id)) {
                    LyricsLog.debug(TAG, "no Spotify id for \"" + query.title + "\"");
                    deliverMiss(gen, callback);
                    return;
                }
                id = track.id;
                SpotifyCatalog.rememberResolved(query.key(), id);
            }
            // TEMP §BH probe (stripped at green): the pre-find state — the id the memo reads.
            LyricsLog.debug("BH", "TEMP ask pre-find id=" + (id == null ? "null"
                    : id.substring(0, Math.min(6, id.length()))));
            if (gen != consultGeneration) {
                // A newer bind superseded this ask: stop, rather than run the search and the
                // fallback scan for a song that is gone - calls that can trip the canvas
                // service's Retry-After ladder for the track that stayed.
                LyricsLog.debug(TAG, "consult superseded - stopped");
                return;
            }
            String url = find(id);
            LyricsLog.debug("BH", "TEMP ask find returned " + (url == null ? "null" : "url"));
            if (url == null && !TextUtils.isEmpty(id)) {
                // §BH (F19): the exact recording has no canvas — the loose fallback: the
                // search's candidates (asked WITHOUT the duration param — the server's
                // length-precise ranking is what put the canvasless album cut first) until
                // one carries a canvas. The reader's HotRS: the duration-exact 4:29 album
                // cut has none; the 4:04 single does. The adopted canvas memoises under the
                // map's id — the next ask is a memo hit. §BH: the scan runs ONCE PER
                // MISS-ARM (the miss's arm time pairs with the marker) or per 30 min — the
                // first gate skipped the scan whenever find() had memoised its own miss,
                // which is always, so the scan never ran at all.
                if (gen != consultGeneration) {
                    // A newer bind superseded this ask: stop, rather than run the search and the
                    // fallback scan for a song that is gone - calls that can trip the canvas
                    // service's Retry-After ladder for the track that stayed.
                    LyricsLog.debug(TAG, "consult superseded - stopped");
                    return;
                }
                long missAt = memoisedMissAt(id);
                long scanNow = System.currentTimeMillis();
                boolean alreadyScanned;
                // Under LOCK, as the field's own comment promises: the asks run on a pool.
                synchronized (LOCK) {
                    Long lastScan = SCAN_DONE.get(id);
                    alreadyScanned = lastScan != null
                            && (missAt < 0 ? scanNow - lastScan < 30 * 60 * 1000L
                                    : missAt <= lastScan);
                    if (!alreadyScanned) {
                        SCAN_DONE.put(id, scanNow);
                    }
                }
                if (!alreadyScanned) {
                LyricsLog.debug(TAG, "canvas fallback: the exact id has none");
                ArrayList<SpotifyCatalog.Track> alts = SpicyTrackSearch.exactIds(query, SEARCH_TIMEOUT_MS);
                if (alts != null) {
                    for (SpotifyCatalog.Track cand : alts) {
                        if (cand == null || TextUtils.isEmpty(cand.id) || cand.id.equals(id)
                                || !isTrackId(cand.id)) {
                            continue;
                        }
                        // §BH: the artist guard — an unrelated song's canvas (the covers by
                        // other artists rank high on the duration-less search) must not play
                        // under this track; the query's artist has to appear in the
                        // candidate's own artist line.
                        if (!TextUtils.isEmpty(cand.artists) && !TextUtils.isEmpty(query.artist)
                                && !cand.artists.toLowerCase().contains(query.artist.toLowerCase())) {
                            LyricsLog.debug(TAG, "canvas fallback: " + cand.id
                                    + " skipped (the artist mismatch)");
                            continue;
                        }
                        String altUrl = null;
                        try {
                            Answer altAnswer = lookup(cand.id);
                            altUrl = altAnswer == null ? null : altAnswer.url;
                        } catch (RetryLater later) {
                            LyricsLog.debug(TAG, "canvas fallback: " + cand.id
                                    + " → Retry-After, skipped");
                        } catch (Throwable ignored) {
                            // A candidate's transport failure skips it; the scan answers.
                        }
                        if (altUrl != null) {
                            LyricsLog.debug(TAG, "canvas fallback: " + cand.id + " carries it");
                            adopt(id, altUrl);
                            url = altUrl;
                            break;
                        }
                    }
                }
                }
            }
            LyricsLog.debug("BH", "TEMP ask find returned " + (url == null ? "null" : "url"));
            // §BH: the fallback reassigns url, so the delivery's inner class captures a
            // final snapshot instead.
            final String delivered = url;
            if (delivered != null && callback != null && gen == consultGeneration) {
                AndroidUtilities.runOnUIThread(new Runnable() {
                    @Override
                    public void run() {
                        callback.onCanvas(delivered);
                    }
                });
            } else if (delivered == null) {
                // Every empty shape — a genuine miss, the memoised miss, a rest, a Retry-After,
                // a double failure — is said the same way (the glow's wait is over).
                deliverMiss(gen, callback);
            }
        } catch (Throwable t) {
            // §BH: a dying pool task never delivered — the same stuck-key shape as the
            // silent early-out. The contract is absolute.
            LyricsLog.warn(TAG, "consult ask failed: " + t);
            deliverMiss(gen, callback);
        }
    }

    /** The miss's main-thread delivery, under the same generation guard as the hit's. */
    private static void deliverMiss(final int gen, final CanvasResult callback) {
        if (callback == null || gen != consultGeneration) {
            return;
        }
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                callback.onMiss();
            }
        });
    }

    /**
     * The service's readable answer, asking a second time after {@link #RETRY_DELAY_MS} if the
     * first try failed; null when both failed. Throws {@link RetryLater} when the service named
     * a time to come back.
     */
    private static Answer askTwice(String trackId) throws RetryLater {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(RETRY_DELAY_MS);
                } catch (InterruptedException e) {
                    return null;
                }
            }
            try {
                Answer answer = lookup(trackId);
                if (answer != null) {
                    return answer;
                }
            } catch (RetryLater later) {
                throw later;
            } catch (Throwable ignored) {
                // Transport failure, malformed body: both count as a failed attempt.
            }
        }
        return null;
    }

    /** What the service said, or null when it couldn't be asked or answered with an error. */
    private static Answer lookup(String trackId) throws IOException, RetryLater {
        String url = BASE_URL + "/provider/canvaslist/" + trackId;
        LyricsHttp.Response response = LyricsHttp.getWithHeaders(url, LOOKUP_TIMEOUT_MS,
                "Accept", "application/json");
        if (response.code >= 200 && response.code < 300) {
            return parse(response.body, trackId);
        }
        // Refused as not a track id: this one will never have an answer, so it is a miss.
        if (response.code == 400) {
            LyricsLog.info(TAG, trackId + " → miss (HTTP 400, not a track id)");
            return Answer.NONE;
        }
        // Rate limited or over its lookup budget: it may say how long to stay away. Our capture
        // is 429/503 only — the documented divergence in the class javadoc.
        String retryAfter = response.retryAfter;
        if (!TextUtils.isEmpty(retryAfter)) {
            try {
                long seconds = Long.parseLong(retryAfter.trim());
                if (seconds > 0) {
                    throw new RetryLater(seconds * 1000);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        throw new IOException("HTTP " + response.code);
    }

    /** The service asked not to be asked again for {@code afterMs}. */
    private static final class RetryLater extends IOException {
        final long afterMs;

        RetryLater(long afterMs) {
            super("Retry after " + afterMs + " ms");
            this.afterMs = afterMs;
        }
    }

    /** The doubling ladder's next step: the first failure rests {@link #FAILURE_PAUSE_MS}, each
     * further one doubles it, capped at {@link #MAX_FAILURE_PAUSE_MS} (the reference's coerceIn). */
    static long nextPauseMs(long pauseMs) {
        return Math.max(FAILURE_PAUSE_MS, Math.min(pauseMs * 2, MAX_FAILURE_PAUSE_MS));
    }

    /** A Spotify track id: 22 base-62 characters — the check runs before any ask. */
    static boolean isTrackId(String id) {
        if (id == null || id.length() != 22) {
            return false;
        }
        for (int i = 0; i < 22; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reads the service's answer: {@code {…,"data":{"<trackId>":{"url":"…mp4",…}}}}, or
     * {@code "<trackId>":null} when the track has none. Only an HTTPS MP4 counts as found —
     * image canvases are {@link Answer#NONE}, which the still cover already covers. A body
     * without {@code data}, without the asked track id in it, or with an {@code {"error":…}}
     * entry for it is null, a failure rather than a miss (§B) — so a service hiccup never
     * plants a 24-hour "none" for a track that has a canvas.
     *
     * @return the answer, or null for a failure
     */
    static Answer parse(String json, String trackId) {
        if (json == null) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(json);
            JSONObject data = root.optJSONObject("data");
            if (data == null) {
                return null;
            }
            if (!data.has(trackId)) {
                return null;
            }
            Object entry = data.get(trackId);
            if (entry == null || entry == JSONObject.NULL) {
                return Answer.NONE;
            }
            JSONObject canvas = (JSONObject) entry;
            if (canvas.has("error")) {
                return null;
            }
            String url = canvas.isNull("url") ? null : canvas.optString("url", null);
            if (url != null && isVideoUrl(url)) {
                return Answer.found(url);
            }
            return Answer.NONE;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Only an HTTPS MP4: some canvases are still images, which the cover stage already has. */
    static boolean isVideoUrl(String url) {
        if (url == null || !url.startsWith("https://")) {
            return false;
        }
        int query = url.indexOf('?');
        String base = query >= 0 ? url.substring(0, query) : url;
        return base.length() >= 4 && base.regionMatches(true, base.length() - 4, ".mp4", 0, 4);
    }

    /** A readable answer from the service: {@link #NONE} is a miss, null is a failure. */
    static final class Answer {
        static final Answer NONE = new Answer(null);
        final String url;

        private Answer(String url) {
            this.url = url;
        }

        static Answer found(String url) {
            return new Answer(url);
        }
    }

    // --- The memo: the reference's hand-built JSON, on our LyricsStore's disk --------------------

    private static File memoFile() {
        try {
            File cache = ApplicationLoader.applicationContext.getCacheDir();
            return cache == null ? null : new File(cache, "canvas/known.json");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Caller holds LOCK. A bad copy reads as empty and is rewritten at the next save. */
    private static void loadMemo() {
        if (memoLoaded) {
            return;
        }
        memoLoaded = true;
        File file = memoFile();
        if (file == null || !file.isFile()) {
            return;
        }
        try {
            JSONObject root = new JSONObject(readText(file));
            org.json.JSONArray names = root.names();
            if (names == null) {
                return;
            }
            for (int i = 0; i < names.length(); i++) {
                String key = names.optString(i, null);
                JSONObject entry = key == null ? null : root.optJSONObject(key);
                if (entry != null) {
                    MEMO.put(key, new MemoEntry(entry.optString("url", ""),
                            entry.optLong("at", 0L)));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Caller holds LOCK. A failed write leaves the session map in memory only; the write is
     * atomic (tmp + rename with a delete-retry), the reference's own shape. */
    private static void saveMemo() {
        File file = memoFile();
        if (file == null) {
            return;
        }
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory()) {
                dir.mkdirs();
            }
            JSONObject root = new JSONObject();
            for (HashMap.Entry<String, MemoEntry> e : MEMO.entrySet()) {
                root.put(e.getKey(), new JSONObject()
                        .put("url", e.getValue().url)
                        .put("at", e.getValue().at));
            }
            File temp = new File(dir, file.getName() + ".tmp");
            writeText(temp, root.toString());
            if (!temp.renameTo(file)) {
                file.delete();
                temp.renameTo(file);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String readText(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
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
            } catch (IOException ignored) {
            }
        }
    }

    private static void writeText(File file, String text) throws IOException {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class MemoEntry {
        /** Empty for a miss, the MP4's URL for a hit. */
        final String url;
        final long at;

        MemoEntry(String url, long at) {
            this.url = url;
            this.at = at;
        }
    }
}
