package crescendo.player;

import org.telegram.messenger.BuildVars;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
// okhttp3.Response is deliberately NOT imported: the plain name Response here is the nested
// LyricsHttp.Response every provider consumes, and the import would take it over.

/**
 * The one place lyrics providers talk to the network.
 *
 * <p>Every call is bounded: a connect and read timeout the repository passes down, a hard cap on
 * the body, and a descriptive {@code User-Agent} because several of these services ask for one.
 * Nothing here throws for an HTTP status; only a transport failure raises, and the caller turns it
 * into a typed {@link LyricsSource.Failure}.
 *
 * <p>Everything rides one shared {@link OkHttpClient} built on the host's own okhttp3 — the same
 * library the app bundles for its web traffic, resolved through the host's classloader. That buys
 * pooled keep-alive sockets, TLS session resumption and HTTP/2, which is the main difference the
 * reference's fetch path has over the old per-request {@code HttpURLConnection}: its single client
 * (NextLyricsBackend.kt:42, SharedSpotify.kt:15) lets the four parallel lyric GETs of a Spicy
 * lookup multiplex over one warm connection, while ours paid up to seven cold TCP+TLS handshakes
 * per lookup — and one of them stalling past the connect budget was exactly the TIMEOUT row the
 * reader kept seeing. Gzip is negotiated by okhttp itself, so bodies arrive decompressed.
 */
public final class LyricsHttp {

    /** Bodies larger than this are cut off; no lyric document is anywhere near it. */
    private static final int MAX_BODY = 4 * 1024 * 1024;
    /**
     * The reference's client budgets (SharedSpotify.kt: connect 8 s, read 12 s). The repository's
     * deadline is passed down too and wins when it is smaller; the old 3.5 s cap timed out every
     * provider on a phone, where a cold TLS handshake alone can take that long.
     */
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 12000;

    private static final String USER_AGENT =
            "crescendo/" + BuildVars.BUILD_VERSION_STRING + " (Telegram lyrics plugin)";

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=UTF-8");
    private static final MediaType FORM_MEDIA =
            MediaType.get("application/x-www-form-urlencoded; charset=UTF-8");

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build();

    private LyricsHttp() {
    }

    /** A response body and status, or null when the server answered 404. */
    public static final class Response {
        public final int code;
        public final String body;
        /** The server's Retry-After header, when it sent one (a rate limit's own words). */
        public final String retryAfter;

        Response(int code, String body, String retryAfter) {
            this.code = code;
            this.body = body;
            this.retryAfter = retryAfter;
        }
    }

    public static Response get(String url, int timeoutMs) throws IOException {
        return get(url, timeoutMs, null);
    }

    public static Response get(String url, int timeoutMs, String bearer) throws IOException {
        // The translation refactor routed get() through request() and dropped the bearer on the
        // way — every Spicy fetch went out headerless and 401'd. Only attach the header when a
        // key exists, so the keyless providers never send a bare "Bearer null".
        String[] headers = android.text.TextUtils.isEmpty(bearer)
                ? new String[0] : new String[]{"Authorization", "Bearer " + bearer};
        return request("GET", url, timeoutMs, null, null, headers);
    }

    /**
     * A GET with whole headers of our own (name/value pairs): the Genius front answers the
     * plugin's User-Agent with HTTP 401, so its endpoints carry a browser one and its referer.
     * Headers set here are set after the defaults in {@link #request}, so a {@code User-Agent}
     * pair overrides the plugin's own.
     */
    public static Response getWithHeaders(String url, int timeoutMs, String... headers) throws IOException {
        return request("GET", url, timeoutMs, null, null, headers);
    }

    /**
     * A POST with a ready-made body: {@code json} marks it {@code application/json}, otherwise it
     * goes out as a urlencoded form. {@code headers} is name/value pairs ({@code x-goog-api-key}
     * and its like). Same clamps and caps as {@link #get}: the translation endpoints this carries
     * answer within the same budget the providers do.
     */
    public static Response post(String url, String body, boolean json, int timeoutMs, String... headers)
            throws IOException {
        return request("POST", url, timeoutMs, body, json ? "application/json; charset=UTF-8"
                : "application/x-www-form-urlencoded; charset=UTF-8", headers);
    }

    /** The request shape every call shares: the plugin's User-Agent and Accept, then the caller's headers. */
    private static Request.Builder builder(String method, String url, String body,
                                            String contentType, String... headers) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        // header() replaces an earlier value, so a caller's pair overrides a default — the same
        // precedence the old setRequestProperty had, and what lets SpotifyCatalog's browser
        // User-Agent and the Genius endpoints' headers win over the plugin's own.
        builder.header("User-Agent", USER_AGENT);
        builder.header("Accept", "application/json, text/plain, */*");
        for (int i = 0; headers != null && i + 1 < headers.length; i += 2) {
            if (!android.text.TextUtils.isEmpty(headers[i]) && !android.text.TextUtils.isEmpty(headers[i + 1])) {
                builder.header(headers[i], headers[i + 1]);
            }
        }
        RequestBody requestBody = null;
        if (body != null) {
            requestBody = RequestBody.create(body.getBytes("UTF-8"), MediaType.get(contentType));
        }
        builder.method(method, requestBody);
        return builder;
    }

    private static Response request(String method, String url, int timeoutMs, String body,
                                    String contentType, String... headers) throws IOException {
        Request.Builder builder = builder(method, url, body, contentType, headers);

        // Per-call budgets ride a derived client that shares the shared pool and dispatcher; a
        // callTimeout caps the whole call (DNS through body) the way the reference's
        // deadlineClient does, so a stalled read ends at the deadline instead of draining the
        // connect and read budgets one after the other.
        OkHttpClient client = CLIENT.newBuilder()
                .connectTimeout(Math.min(timeoutMs, CONNECT_TIMEOUT_MS), TimeUnit.MILLISECONDS)
                .readTimeout(Math.min(timeoutMs, READ_TIMEOUT_MS), TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build();
        okhttp3.Response response = null;
        try {
            response = client.newCall(builder.build()).execute();
            int code = response.code();
            if (code == 404 && body == null) {
                return new Response(404, null, null);
            }
            okhttp3.ResponseBody responseBody = response.body();
            String text = responseBody == null ? null : read(responseBody.byteStream());
            return new Response(code, text, retryAfter(response, code));
        } finally {
            // Closing releases the connection back to the pool — the whole point of this client.
            // The 404 return above leans on this too, so its unread body never pins a socket.
            if (response != null) {
                response.close();
            }
        }
    }

    /** The header the server told us to come back at: {@code Retry-After}, or a 429's {@code
     *  RateLimit-Reset} (seconds, the Spicy edge's own wording) when the first is absent. */
    private static String retryAfter(okhttp3.Response response, int code) {
        if (code != 429 && code != 503) {
            return null;
        }
        String value = response.header("Retry-After");
        if (value == null && code == 429) {
            value = response.header("RateLimit-Reset");
        }
        return value;
    }

    /** Parses a JSON body; null when it is missing or malformed. */
    public static org.json.JSONObject json(String body) {
        if (body == null) {
            return null;
        }
        try {
            return new org.json.JSONObject(body);
        } catch (Throwable e) {
            return null;
        }
    }

    public static org.json.JSONArray array(String body) {
        if (body == null) {
            return null;
        }
        try {
            return new org.json.JSONArray(body);
        } catch (Throwable e) {
            return null;
        }
    }

    public static String encode(String value) {
        if (value == null) {
            return "";
        }
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return value;
        }
    }

    private static String read(InputStream stream) throws IOException {
        return new String(readBytes(stream), "UTF-8");
    }

    /** The capped body read behind {@link #read}, handing back the raw bytes for an image. */
    private static byte[] readBytes(InputStream stream) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = stream.read(buffer)) > 0) {
                total += count;
                if (total > MAX_BODY) {
                    out.write(buffer, 0, count - (total - MAX_BODY));
                    break;
                }
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * A GET that hands back the raw body bytes — the footer's avatars are images, and running one
     * through the text path would decode it as UTF-8 and corrupt it. Same shared client and
     * budgets as {@link #get}; null when the server answers 404 or sends no body.
     */
    public static byte[] download(String url, int timeoutMs) throws IOException {
        OkHttpClient client = CLIENT.newBuilder()
                .connectTimeout(Math.min(timeoutMs, CONNECT_TIMEOUT_MS), TimeUnit.MILLISECONDS)
                .readTimeout(Math.min(timeoutMs, READ_TIMEOUT_MS), TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build();
        okhttp3.Response response = null;
        try {
            response = client.newCall(builder("GET", url, null, null).build()).execute();
            okhttp3.ResponseBody responseBody = response.body();
            if (response.code() == 404 || responseBody == null) {
                return null;
            }
            return readBytes(responseBody.byteStream());
        } finally {
            // Closing releases the connection back to the pool — the whole point of this client.
            if (response != null) {
                response.close();
            }
        }
    }

    /** Maps a transport failure onto the category the diagnostics panel shows. */
    public static LyricsSource.SourceResult failure(Throwable error) {
        // The failure text ends up in the attempt, but the log needs to say it when it happened:
        // a timeout that is later outvoted by another provider would otherwise leave no trace.
        LyricsLog.warn("http", error == null ? "no answer" : error.toString());
        if (error instanceof java.net.SocketTimeoutException) {
            return LyricsSource.SourceResult.unavailable(LyricsSource.Failure.TIMEOUT,
                    "no answer in time", true);
        }
        if (error instanceof IOException) {
            return LyricsSource.SourceResult.unavailable(LyricsSource.Failure.NETWORK,
                    error.getMessage(), true);
        }
        return LyricsSource.SourceResult.unavailable(LyricsSource.Failure.MALFORMED,
                error.getMessage(), false);
    }

    /** Maps a non-2xx status onto a failure; a 404 is the caller's business, handled before this. */
    public static LyricsSource.SourceResult httpFailure(int code, String name) {
        LyricsLog.warn("http", name + " returned HTTP " + code);
        boolean client = code >= 400 && code < 500;
        return LyricsSource.SourceResult.unavailable(
                client ? LyricsSource.Failure.CLIENT_REQUEST : LyricsSource.Failure.SERVER,
                name + " returned HTTP " + code, code >= 500);
    }
}
