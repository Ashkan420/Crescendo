package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Spicy Lyrics' own API, the catalogue this renderer is modelled on.
 *
 * <p>The endpoint is addressed by Spotify track id, so a query is resolved through
 * {@link SpotifyCatalog} first and every alternate pressing of the same recording is tried in turn.
 * The credential is a publishable {@code sl_pk_…} key. One is built in — the same publishable key
 * Spicy Lyrics Mobile ships for its own requests — so the source works out of the box; the setting
 * is an override for anyone who has their own application key from the developer catalogue. Rate
 * limits are per IP address rather than per key, so the built-in one behaves here as it does there.
 */
public final class SpicyLyricsSource implements LyricsSource {

    public static final String ID = "spicy_lyrics";

    private static final String BASE = "https://api.spicylyrics.org/v1/lyrics/";

    /**
     * The publishable key Spicy Lyrics Mobile embeds in its own builds. It is meant to ship inside
     * client apps; the {@code sl_sk_} counterpart is a server secret and must never appear here.
     */
    private static final String DEFAULT_KEY = "sl_pk_DCWmYCN9Jwjn8eW8X8gxZ53IBOGniGt7q5C0zmviPMw";

    /** Publishing this prefix in a client is fine; the {@code sl_sk_} one is not. */
    private static final String PUBLISHABLE_PREFIX = "sl_pk_";
    private static final String SECRET_PREFIX = "sl_sk_";

    /** The same shape the mobile app's {@code SpicyLyricsKey} accepts. */
    private static final java.util.regex.Pattern CLIENT_KEY =
            java.util.regex.Pattern.compile(PUBLISHABLE_PREFIX + "[A-Za-z0-9_-]{8,}");

    /**
     * Each id's ask gets a thread the moment it needs one, like the repository's cached pool: a
     * fixed pool of four let a stale lookup hold every thread for a full connect+read cycle while
     * the next track's ids queued behind it and were cancelled at the deadline without starting.
     * The invokeAll timeout still bounds the batch.
     */
    private static final java.util.concurrent.ExecutorService ID_POOL =
            java.util.concurrent.Executors.newCachedThreadPool(
                    new java.util.concurrent.ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable runnable) {
                            Thread thread = new Thread(runnable, "crescendo-spicy-id");
                            thread.setDaemon(true);
                            thread.setPriority(Thread.NORM_PRIORITY - 1);
                            return thread;
                        }
                    });

    /**
     * The endpoint's own breaker, the reference's {@code SpicyLyricsProvider.backoff}: two refused
     * statuses or transport failures in a row and the source rests before asking again. Rate
     * limits are per IP, so the ladder keys on nothing per key.
     */
    private static final BackoffLadder BACKOFF = new BackoffLadder();

    /** What the last refusal said, repeated when a resting lookup reports itself. */
    private static volatile String restReason = null;

    /** Statuses that mean the server (or the edge in front of it) refused us, not that nothing is there. */
    private static final java.util.Set<Integer> REFUSED_STATUSES = new java.util.HashSet<>(
            java.util.Arrays.asList(403, 408, 425, 429, 500, 502, 503, 504));

    private static final int RANK_PLAIN = 0;
    private static final int RANK_LINE = 1;
    private static final int RANK_WORD = 2;

    /** A maker or uploader the API credits. */
    private static final class Contributor {
        final String name;
        final String url;
        /** Profile avatar, https-only (the reference's parse, SpicyLyricsProvider.kt:242). */
        final String avatar;

        Contributor(String name, String url) {
            this(name, url, null);
        }

        Contributor(String name, String url, String avatar) {
            this.name = name;
            this.url = url;
            this.avatar = avatar;
        }
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Spicy Lyrics";
    }

    @Override
    public int defaultPriority() {
        return 10;
    }

    @Override
    public int capabilities() {
        return CAP_WORD_SYNC | CAP_LINE_SYNC | CAP_PLAIN
                | CAP_TRANSLATION | CAP_TRANSLITERATION | CAP_CONTRIBUTOR;
    }

    @Override
    public boolean isConfigured() {
        return configurationProblem() == null;
    }

    @Override
    public String configurationProblem() {
        String key = PlayerConfig.getSpicyKey();
        if (TextUtils.isEmpty(key)) {
            // Blank means "use the built-in key", exactly as it does in Spicy Lyrics Mobile.
            return TextUtils.isEmpty(DEFAULT_KEY)
                    ? "no Spicy Lyrics key set (a publishable sl_pk_… key is required)"
                    : null;
        }
        if (key.startsWith(SECRET_PREFIX)) {
            return "that is a secret sl_sk_… key; a publishable sl_pk_… key is required";
        }
        if (!CLIENT_KEY.matcher(key).matches()) {
            return "that does not look like a client key (sl_pk_…)";
        }
        return null;
    }

    /**
     * The key a request is signed with: the reader's own when they set one, else the built-in.
     * Package-visible so the track search signs its asks with the same key
     * ({@link SpicyTrackSearch#match}).
     */
    static String effectiveKey() {
        String key = PlayerConfig.getSpicyKey();
        return TextUtils.isEmpty(key) ? DEFAULT_KEY : key;
    }

    @Override
    public SourceResult fetch(LyricsQuery query, int timeoutMs) {
        if (query == null || !query.valid()) {
            return SourceResult.miss();
        }
        String problem = configurationProblem();
        if (problem != null) {
            return SourceResult.unavailable(Failure.CLIENT_REQUEST, problem, false);
        }
        try {
            SpotifyCatalog.Track track = SpotifyCatalog.resolve(query, timeoutMs);
            if (track == null) {
                return SourceResult.miss();
            }
            ArrayList<String> ids = new ArrayList<>(1 + track.alternateIds.size());
            ids.add(track.id);
            ids.addAll(track.alternateIds);

            // Every id is asked at once, which is what SpicyLyricsProvider.fetch does (:111): a
            // community upload lives on one Spotify id, and the catalogue copy of the same song
            // often answers with line timing instead. Asking them one after another cost eight
            // seconds on The Chain and still lost the word-synced upload to its deadline.
            ArrayList<java.util.concurrent.Callable<SourceResult>> tasks = new ArrayList<>(ids.size());
            for (final String spotifyId : ids) {
                tasks.add(new java.util.concurrent.Callable<SourceResult>() {
                    @Override
                    public SourceResult call() {
                        try {
                            return fetchId(spotifyId, timeoutMs);
                        } catch (IOException e) {
                            // Timeouts included: an overloaded server usually stalls rather than
                            // refuses, so a transport failure counts on the ladder the same way
                            // (SpicyLyricsProvider.fetchId's IOException branch).
                            String reason = e.getMessage() == null
                                    ? e.getClass().getSimpleName() : e.getMessage();
                            restReason = reason;
                            Long openUntil = BACKOFF.failure(System.currentTimeMillis(), null);
                            return openUntil != null ? cooling(openUntil) : LyricsHttp.failure(e);
                        } catch (Throwable e) {
                            return LyricsHttp.failure(e);
                        }
                    }
                });
            }
            SourceResult best = null;
            SourceResult failure = null;
            java.util.List<java.util.concurrent.Future<SourceResult>> futures;
            try {
                futures = ID_POOL.invokeAll(tasks, timeoutMs,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return SourceResult.unavailable(Failure.NETWORK, "interrupted", true);
            }
            for (java.util.concurrent.Future<SourceResult> future : futures) {
                SourceResult result;
                try {
                    result = future.isCancelled() ? null : future.get();
                } catch (Throwable e) {
                    result = null;
                }
                if (result == null) {
                    continue;
                }
                if (result.isHit()) {
                    if (best == null || rank(result) > rank(best)) {
                        best = result;
                    }
                } else if (result.isUnavailable() && failure == null) {
                    failure = result;
                }
            }
            if (best != null) {
                return best;
            }
            return failure != null ? failure : SourceResult.miss();
        } catch (Throwable e) {
            // The per-id calls carry their own failures now, so anything reaching here is the
            // Spotify match or the pool itself.
            return SourceResult.unavailable(Failure.MALFORMED, e.getMessage(), false);
        }
    }

    /** How good a hit is, by the timing it carries; uploads break ties in the caller's favour. */
    private static int rank(SourceResult result) {
        if (result.document == null) {
            return RANK_PLAIN;
        }
        if (LyricsDocument.SYLLABLE.equals(result.document.syncType)) {
            return RANK_WORD;
        }
        return LyricsDocument.LINE.equals(result.document.syncType) ? RANK_LINE : RANK_PLAIN;
    }

    private SourceResult fetchId(String spotifyId, int timeoutMs) throws IOException {
        // The breaker is checked per request, as the reference does in fetchId: a lookup that
        // lands while the source rests reports that instead of walking into another refusal.
        Long openUntil = BACKOFF.openUntil(System.currentTimeMillis());
        if (openUntil != null) {
            return cooling(openUntil);
        }
        LyricsHttp.Response response =
                LyricsHttp.get(BASE + LyricsHttp.encode(spotifyId), timeoutMs, effectiveKey());
        if (response.code == 404) {
            BACKOFF.success();
            return SourceResult.miss();
        }
        if (response.code == 200) {
            BACKOFF.success();
            return parseHit(response.body);
        }
        return statusFailure(response);
    }

    /**
     * Turns a refusal into something the diagnostics list can explain, feeding the endpoint's
     * ladder on the way: the server's statuses of refusal count toward resting, and a refusal
     * that opens the breaker is reported as cooling rather than retried blind. An auth problem or
     * another 4xx of ours is not the server refusing it, so those end the failure run instead.
     */
    private static SourceResult statusFailure(LyricsHttp.Response response) {
        String detail = apiError(response.body);
        String message = "Spicy Lyrics returned HTTP " + response.code
                + (TextUtils.isEmpty(detail) ? "" : ": " + detail);
        long now = System.currentTimeMillis();
        if (REFUSED_STATUSES.contains(response.code)) {
            restReason = message;
            Long retryAfterMs = TextUtils.isEmpty(response.retryAfter)
                    ? null : retryAfterDeadline(response.retryAfter, now);
            Long openUntil = BACKOFF.failure(now, retryAfterMs);
            if (openUntil != null) {
                return cooling(openUntil);
            }
            // Not resting yet: the refusal reports as before, and the next one opens the breaker.
        } else {
            BACKOFF.success();
        }
        if (response.code == 401 || response.code == 403) {
            return SourceResult.unavailable(Failure.CLIENT_REQUEST,
                    message + " (check the sl_pk_… key)", false);
        }
        if (response.code == 429) {
            return SourceResult.unavailable(Failure.CLIENT_REQUEST,
                    message + " (the request window is spent)", true);
        }
        return LyricsHttp.httpFailure(response.code, "Spicy Lyrics");
    }

    /** What a resting lookup reports, with the reason the last refusal gave. */
    private static SourceResult cooling(long openUntilMs) {
        String reason = restReason;
        String when = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
                .format(new java.util.Date(openUntilMs));
        String message = "until " + when + (TextUtils.isEmpty(reason) ? "" : " (" + reason + ")");
        return SourceResult.unavailable(Failure.COOLING, message, true);
    }

    /**
     * The reference's {@code RetryAfterParser}: a server deadline from a {@code Retry-After} or
     * {@code RateLimit-Reset} value — RFC delta-seconds or an RFC 1123 HTTP date — clamped to
     * 1 s…24 h, an absent or unparseable value falling back to a minute.
     */
    /** Package-visible: the track search's ladder parses the same server deadlines. */
    static long retryAfterDeadline(String value, long nowMs) {
        long delayMs;
        if (TextUtils.isEmpty(value)) {
            delayMs = 60_000L;
        } else {
            String trimmed = value.trim();
            boolean numeric = !trimmed.isEmpty();
            for (int i = 0; numeric && i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c < '0' || c > '9') {
                    numeric = false;
                }
            }
            if (numeric) {
                // Digits only, so the value is non-negative; clamp before the multiply so a
                // nonsense magnitude cannot wrap. Past Long's range the number cannot be parsed
                // at all: that is the minute default below, not an exception out of a 429.
                try {
                    delayMs = Math.min(Long.parseLong(trimmed), 86_400L) * 1000L;
                } catch (NumberFormatException tooLong) {
                    delayMs = -1L;
                }
            } else {
                delayMs = -1L;
                try {
                    java.text.SimpleDateFormat format =
                            new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                    format.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
                    java.util.Date at = format.parse(trimmed);
                    if (at != null) {
                        delayMs = Math.max(0L, at.getTime() - nowMs);
                    }
                } catch (java.text.ParseException ignored) {
                    // The reference falls back to its default delay on an unparseable value.
                }
            }
            if (delayMs < 0) {
                delayMs = 60_000L;
            }
        }
        return nowMs + Math.max(1_000L, Math.min(delayMs, 24L * 3_600_000L));
    }

    /** The message the API puts in a refusal body, when the body is one of its errors. */
    private static String apiError(String body) {
        JSONObject root = LyricsHttp.json(body);
        if (root == null) {
            return null;
        }
        JSONObject error = root.optJSONObject("Body");
        if (error == null) {
            return null;
        }
        String value = error.optString("message", null);
        if (TextUtils.isEmpty(value)) {
            value = error.optString("error", null);
        }
        return TextUtils.isEmpty(value) ? null : value.trim();
    }

    /**
     * Reads a {@code 200} answer. Syllable and line responses carry {@code Content}; a static one
     * carries only {@code Lines[].Text}, which is what the fallback below reads.
     */
    private SourceResult parseHit(String body) {
        JSONObject root = LyricsHttp.json(body);
        if (root == null) {
            return malformed("the answer was not JSON");
        }
        if (root.optInt("Status", 0) != 200) {
            return SourceResult.miss();
        }
        JSONObject payload = root.optJSONObject("Body");
        if (payload == null) {
            return malformed("the answer carried no Body");
        }

        String ttml = LyricsParser.spicyJsonToTtml(body);
        LyricsDocument document = ttml == null
                ? null
                : LyricsParser.parseTtml(ttml, displayName(), LyricsDocument.SOURCE_ONLINE);
        if (document == null) {
            String plain = plainLines(payload.optJSONArray("Lines"));
            if (plain != null) {
                document = LyricsParser.parsePlain(plain, displayName(), LyricsDocument.SOURCE_ONLINE);
            }
        }
        if (document == null) {
            return malformed("the answer carried no usable lyrics");
        }
        return SourceResult.hit(document.withAttribution(attributionOf(payload)), originOf(payload));
    }

    private static String plainLines(JSONArray lines) {
        if (lines == null || lines.length() == 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.optJSONObject(i);
            if (line == null) {
                continue;
            }
            String text = line.optString("Text", null);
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

    private LyricsDocument.Attribution attributionOf(JSONObject payload) {
        JSONObject upload = payload.optJSONObject("UploadAttribution");
        Contributor maker = upload == null ? null : contributor(upload, "Maker");
        Contributor uploader = upload == null ? null : contributor(upload, "Uploader");

        ArrayList<String> writers = new ArrayList<>();
        JSONArray source = payload.optJSONArray("SongWriters");
        if (source != null) {
            for (int i = 0; i < source.length(); i++) {
                String name = source.optString(i, null);
                if (!TextUtils.isEmpty(name)) {
                    writers.add(name);
                }
            }
        }
        return new LyricsDocument.Attribution(displayName(), originOf(payload),
                uploader == null ? null : uploader.name,
                uploader == null ? null : uploader.url,
                uploader == null ? null : uploader.avatar,
                maker == null ? null : maker.name,
                maker == null ? null : maker.url,
                maker == null ? null : maker.avatar,
                writers);
    }

    /**
     * A maker or uploader, which the API writes either as a bare handle or as an object carrying one
     * alongside a profile link.
     */
    private static Contributor contributor(JSONObject upload, String key) {
        if (!upload.has(key) || upload.isNull(key)) {
            return null;
        }
        Object raw = upload.opt(key);
        if (raw instanceof String) {
            String name = ((String) raw).trim();
            return name.isEmpty() ? null : new Contributor(name, null);
        }
        JSONObject item = upload.optJSONObject(key);
        if (item == null) {
            return null;
        }
        String name = firstString(item, "username", "Username", "name", "Name");
        if (TextUtils.isEmpty(name)) {
            return null;
        }
        String url = firstString(item, "url", "Url", "profileUrl", "ProfileUrl");
        if (url != null && !url.startsWith("https://")) {
            url = null;
        }
        String avatar = firstString(item, "avatar", "Avatar");
        if (avatar != null && !avatar.startsWith("https://")) {
            avatar = null;
        }
        return new Contributor(name, url, avatar);
    }

    private static String firstString(JSONObject object, String... keys) {
        for (String key : keys) {
            String value = object.optString(key, null);
            if (!TextUtils.isEmpty(value)) {
                return value.trim();
            }
        }
        return null;
    }

    /** Where the API says the lyrics came from in turn. */
    private static String originOf(JSONObject payload) {
        String raw = payload.optString("source", null);
        String normalized = raw == null ? null
                : raw.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        if (normalized == null || normalized.isEmpty()) {
            return "Spicy Lyrics";
        }
        switch (normalized) {
            case "apple":
            case "apple_music":
            case "am":
            case "aml":
                return "Apple Music";
            case "spotify":
            case "spotify_lyrics":
            case "spt":
                return "Spotify";
            case "spicy":
            case "spicy_lyrics":
            case "community":
            case "spl":
                return "Spicy Lyrics Community";
            default:
                return raw.trim();
        }
    }

    private static SourceResult malformed(String message) {
        return SourceResult.unavailable(Failure.MALFORMED, message, false);
    }
}
