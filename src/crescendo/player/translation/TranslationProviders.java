package crescendo.player.translation;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

import crescendo.player.LyricsHttp;
import crescendo.player.LyricsLog;

/**
 * The two translation transports, ported from the reference's HttpTranslators.kt (Google) and
 * AiTranslators.kt (Gemini and the prompt). Using either one sends the lyrics to it — the
 * settings rows in Phase 52 are the consent, so nothing here asks.
 *
 * <p>Each call answers with one entry per line sent, null where the line needs no translation,
 * plus the language the provider thought the song is in when it says. Failures are typed: a
 * {@link TranslationProviders.Busy} means the provider is limiting this connection and carries the
 * Retry-After it asked for; a {@link TranslationProviders.Failure} is something the reader can act
 * on. A transport error still throws, and the engine logs it.
 */
public final class TranslationProviders {

    private static final String TAG = "translate";

    /** The model the reference ships (GeminiModels.DEFAULT); the key's owner can afford it. */
    public static final String GEMINI_MODEL_DEFAULT = "gemini-3.5-flash-lite";

    /**
     * The model ladder (Phase 138): the reference's default first, then the fallthroughs the
     * reader's own worker bot (Lyriphon-TS) runs and proves — a refusal is per-model, so one
     * empty reply is never fatal, the next model in the ladder gets the ask. The engine's own
     * RESTS_UNTIL pacing stays the outer layer; this ladder only answers "this model would not
     * generate".
     */
    private static final String[] GEMINI_MODELS = {
            GEMINI_MODEL_DEFAULT, "gemini-3.1-flash-lite", "gemini-2.5-flash"};

    /** The reference's GOOGLE_TEXT_LIMIT: total request text past this is refused before sending. */
    public static final int GOOGLE_TEXT_LIMIT = 4999;

    /** A provider said no in a way the reader can act on (a key, a model name, a size). */
    public static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    /** The provider is limiting this connection; {@code retryAfterMs} is what it asked for, maybe. */
    public static final class Busy extends Exception {
        public final Long retryAfterMs;

        Busy(Long retryAfterMs) {
            super("the provider is limiting this connection");
            this.retryAfterMs = retryAfterMs;
        }
    }

    /** One provider answer: a translation (or null) per line sent, and what it thought the song is. */
    public static final class Answer {
        public final String[] texts;
        /** The line's own detected language, where the provider says line by line (Google). */
        public final String[] languages;
        public final String language;

        Answer(String[] texts, String[] languages, String language) {
            this.texts = texts;
            this.languages = languages;
            this.language = language;
        }
    }

    private static final String DICT_URL =
            "https://translate.googleapis.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=";
    private static final String GTX_URL =
            "https://translate.googleapis.com/translate_a/single?client=gtx&dt=t&dj=1&sl=auto&tl=";
    private static final String GEMINI_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/";

    /** The timeout passed to LyricsHttp, which clamps it to its own 8 s / 12 s budget. */
    private static final int TIMEOUT_MS = 20000;

    private TranslationProviders() {
    }

    // --- Google -------------------------------------------------------------------------------

    /**
     * Chrome's translate endpoint first, then the web one: each has its own allowance. When both
     * are limiting this connection it is a {@link Busy}, because asking again soon only lengthens
     * a block. Every line goes as its own {@code q}, so Google detects each line's own language.
     */
    public static Answer google(String[] lines, String target) throws Exception {
        Long retryAfter = null;
        try {
            return googleDict(lines, target);
        } catch (Busy busy) {
            retryAfter = maxOf(retryAfter, busy.retryAfterMs);
        }
        try {
            return googleWeb(lines, target);
        } catch (Busy busy) {
            throw new Busy(maxOf(retryAfter, busy.retryAfterMs));
        }
    }

    private static Answer googleDict(String[] lines, String target) throws Exception {
        int total = 0;
        for (String line : lines) {
            total += line.length();
        }
        if (total + lines.length - 1 > GOOGLE_TEXT_LIMIT) {
            throw new Failure("This request exceeds Google's text limit.");
        }
        StringBuilder form = new StringBuilder();
        for (String line : lines) {
            if (form.length() > 0) {
                form.append('&');
            }
            form.append("q=").append(LyricsHttp.encode(line));
        }
        LyricsHttp.Response response = LyricsHttp.post(DICT_URL + LyricsHttp.encode(TranslationLanguages.googleCode(target)),
                form.toString(), false, TIMEOUT_MS);
        if (response.code == 429 || response.code == 503) {
            throw new Busy(retryAfterOf(response));
        }
        if (response.code < 200 || response.code >= 300) {
            throw new java.io.IOException("Translation is unavailable (HTTP " + response.code + ").");
        }
        JSONArray items = array(response.body);
        if (items == null) {
            throw new java.io.IOException("Google returned an invalid response.");
        }
        String[] texts = new String[lines.length];
        String[] languages = new String[lines.length];
        Map<String, Integer> weights = new HashMap<>();
        for (int i = 0; i < items.length() && i < lines.length; i++) {
            String text = null;
            String language = null;
            Object item = items.opt(i);
            if (item instanceof JSONArray) {
                JSONArray pair = (JSONArray) item;
                text = pair.optString(0, null);
                language = pair.optString(1, null);
            } else if (item instanceof String) {
                text = (String) item;
            }
            text = text != null && !text.trim().isEmpty() ? text : null;
            texts[i] = text;
            languages[i] = TranslationLanguages.code(language);
            if (languages[i] != null) {
                Integer count = weights.get(languages[i]);
                weights.put(languages[i], count == null ? 1 : count + 1);
            }
        }
        return new Answer(texts, languages, mainLanguage(weights));
    }

    /** The gtx web endpoint: one {@code q} of the lines joined by newlines, split back after. */
    private static Answer googleWeb(String[] lines, String target) throws Exception {
        StringBuilder joined = new StringBuilder();
        for (String line : lines) {
            if (joined.length() > 0) {
                joined.append('\n');
            }
            joined.append(line);
        }
        if (joined.length() > GOOGLE_TEXT_LIMIT) {
            throw new Failure("This request exceeds Google's text limit.");
        }
        LyricsHttp.Response response = LyricsHttp.post(
                GTX_URL + LyricsHttp.encode(TranslationLanguages.googleCode(target)),
                "q=" + LyricsHttp.encode(joined.toString()), false, TIMEOUT_MS);
        if (response.code == 429 || response.code == 503) {
            throw new Busy(retryAfterOf(response));
        }
        if (response.code < 200 || response.code >= 300) {
            throw new java.io.IOException("Translation is unavailable (HTTP " + response.code + ").");
        }
        JSONObject root = LyricsHttp.json(response.body);
        JSONArray sentences = root == null ? null : root.optJSONArray("sentences");
        if (sentences == null) {
            throw new java.io.IOException("Google returned an invalid response.");
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < sentences.length(); i++) {
            String trans = sentences.optJSONObject(i) == null ? null : sentences.getJSONObject(i).optString("trans", null);
            if (trans == null) {
                throw new java.io.IOException("Google returned an invalid sentence.");
            }
            text.append(trans);
        }
        String[] texts = text.toString().replace("\r\n", "\n").split("\n", -1);
        String[] out = new String[lines.length];
        for (int i = 0; i < out.length; i++) {
            String value = i < texts.length ? texts[i] : null;
            out[i] = value != null && !value.trim().isEmpty() ? value : null;
        }
        return new Answer(out, new String[lines.length], TranslationLanguages.code(root.optString("src", null)));
    }

    // --- Gemini -------------------------------------------------------------------------------

    /** Google's Gemini API, with the reader's key from AI Studio. The prompt is a contract. */
    /**
     * The Gemini ask over the model ladder (Phase 138): each model gets one attempt; a model
     * that answers but refuses to generate — the empty-candidate reply the reader was seeing on
     * nearly every song — falls through to the next, and only a ladder-wide refusal surfaces as
     * the failure the engine falls back from. Busy and Failure keep their meanings and are
     * never laddered: a quota is the key's, not one model's, and a key/model rejection is the
     * reader's to fix — hiding it behind other models would only blur it.
     */
    public static Answer gemini(String[] lines, String target, String context, String key) throws Exception {
        if (key == null || key.trim().isEmpty()) {
            throw new Failure("Add your Gemini API key in Translation settings.");
        }
        java.io.IOException refused = null;
        for (int i = 0; i < GEMINI_MODELS.length; i++) {
            try {
                return geminiOnce(GEMINI_MODELS[i], lines, target, context, key);
            } catch (Refused e) {
                refused = e;
                if (i < GEMINI_MODELS.length - 1) {
                    LyricsLog.warn(TAG, e.getMessage() + " Trying the next model in the ladder.");
                }
            }
        }
        throw refused;
    }

    /** A model answered but produced no parts — the safety/recitation refusal, with its reason. */
    private static final class Refused extends java.io.IOException {
        Refused(String model, String finishReason) {
            super("Gemini returned no translation from " + model
                    + (finishReason != null && !finishReason.isEmpty()
                            ? " (finishReason: " + finishReason + ")" : "")
                    + " (it may have blocked these lyrics).");
        }
    }

    /** One model's ask: the reference's body shape plus the reader's bot's proven generation config. */
    private static Answer geminiOnce(String model, String[] lines, String target, String context,
                                     String key) throws Exception {
        String url = GEMINI_URL + model + ":generateContent";
        String system = promptSystem(target);
        String user = promptUser(lines, context);

        JSONObject body = new JSONObject();
        body.put("systemInstruction", new JSONObject()
                .put("parts", new JSONArray().put(new JSONObject().put("text", system))));
        body.put("contents", new JSONArray().put(new JSONObject()
                .put("role", "user")
                .put("parts", new JSONArray().put(new JSONObject().put("text", user)))));
        // The generation config is the reader's bot's (Lyriphon-TS gemini.ts), proven against
        // these refusals: a forced responseSchema locks the reply into our JSON shape — the
        // nullable items keep the per-line null contract intact (parseAiReply maps empty
        // strings to null too), and the tighter sampling is what the working shape ships. Our
        // prompt (the reference's AiPrompt, a contract) is untouched — the bot's longer one
        // serves its own line-by-line contract, not a synced-lyrics one.
        JSONObject schema = new JSONObject()
                .put("type", "OBJECT")
                .put("properties", new JSONObject()
                        .put("language", new JSONObject().put("type", "STRING"))
                        .put("lines", new JSONObject()
                                .put("type", "ARRAY")
                                .put("items", new JSONObject()
                                        .put("type", "STRING")
                                        .put("nullable", true))))
                .put("required", new JSONArray().put("lines"));
        body.put("generationConfig", new JSONObject()
                .put("temperature", 0.1)
                .put("topP", 0.6)
                .put("topK", 10)
                .put("responseMimeType", "application/json")
                .put("responseSchema", schema));

        LyricsHttp.Response response = LyricsHttp.post(url, body.toString(), true, TIMEOUT_MS,
                "x-goog-api-key", key.trim());
        if (response.code == 429) {
            throw new Busy(retryAfterOf(response));
        }
        if (response.code >= 500 && response.code <= 599) {
            throw new Busy(retryAfterOf(response));
        }
        if (response.code == 401 || response.code == 403) {
            throw new Failure("Gemini didn't accept your API key. Check it in Translation settings.");
        }
        if (response.code == 404) {
            throw new Failure("Gemini has no model called \"" + model + "\".");
        }
        if (response.code < 200 || response.code >= 300) {
            throw new java.io.IOException("Gemini couldn't translate these lyrics (HTTP " + response.code + ")"
                    + errorDetail(response.body) + ".");
        }

        JSONObject root = LyricsHttp.json(response.body);
        String reply = null;
        String finishReason = null;
        if (root != null) {
            JSONArray candidates = root.optJSONArray("candidates");
            JSONObject candidate = candidates != null && candidates.length() > 0
                    ? candidates.optJSONObject(0) : null;
            JSONObject content = candidate == null ? null : candidate.optJSONObject("content");
            JSONArray parts = content == null ? null : content.optJSONArray("parts");
            if (parts != null) {
                StringBuilder joined = new StringBuilder();
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject part = parts.optJSONObject(i);
                    if (part != null) {
                        joined.append(part.optString("text", ""));
                    }
                }
                reply = joined.toString();
            }
            if (candidate != null) {
                finishReason = candidate.optString("finishReason", null);
            }
        }
        if (reply == null) {
            // The refusal now names itself — SAFETY, RECITATION or whatever the model said.
            throw new Refused(model, finishReason);
        }
        return parseAiReply(reply);
    }

    // --- The AI prompt (AiTranslators.kt AiPrompt, verbatim — a contract, not prose) ----------

    static String promptSystem(String target) {
        String language = TranslationLanguages.name(target) + " (" + TranslationLanguages.code(target) + ")";
        return "You translate song lyrics into " + language + ". You are given the song's lines as a JSON array of strings. "
                + "Translate each line on its own so it stays lined up with its original, keeping its meaning, tone and imagery "
                + "natural in " + language + ". Don't add, merge, split, explain or censor lines. A line that is already in " + language + ", "
                + "or has nothing to translate, is null. Reply with only a JSON object, no code fence: "
                + "{\"language\": \"<ISO 639-1 code of the song's main language>\", \"lines\": [<one string or null per line, in order>]}. "
                + "\"lines\" has exactly as many items as the array you were given.";
    }

    /** The user turn: the whole song for meaning (when there is one), then the lines to translate. */
    static String promptUser(String[] lines, String context) {
        StringBuilder out = new StringBuilder();
        if (context != null && !context.trim().isEmpty()) {
            out.append("The whole song, for meaning:\n").append(context).append("\n\n");
        }
        out.append("Lines to translate (").append(lines.length).append("):\n");
        JSONArray array = new JSONArray();
        for (String line : lines) {
            array.put(line);
        }
        out.append(array);
        return out.toString();
    }

    /**
     * The model's answer: the JSON object, wherever it sits in the reply (models wrap it in a
     * fence or a sentence regardless); a bare {@code [...]} array is taken as the lines alone.
     */
    static Answer parseAiReply(String reply) throws Exception {
        String text = reply.replaceAll("(?s)<think>.*?</think>", "").trim();
        JSONObject root = null;
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                root = new JSONObject(text.substring(start, end + 1));
            } catch (Exception ignored) {
            }
        }
        JSONArray linesArray = root == null ? null : root.optJSONArray("lines");
        if (linesArray == null) {
            int from = text.indexOf('[');
            int to = text.lastIndexOf(']');
            if (from >= 0 && to > from) {
                try {
                    linesArray = new JSONArray(text.substring(from, to + 1));
                } catch (Exception ignored) {
                }
            }
        }
        if (linesArray == null) {
            String said = text.trim().isEmpty() ? "(it replied with nothing)"
                    : "(it said: \"" + text.substring(0, Math.min(120, text.length())).replace('\n', ' ') + "\")";
            throw new java.io.IOException("The AI didn't reply with translations " + said + ".");
        }
        String[] texts = new String[linesArray.length()];
        for (int i = 0; i < linesArray.length(); i++) {
            String value = linesArray.isNull(i) ? null : linesArray.optString(i, null);
            value = value != null ? value.trim() : null;
            texts[i] = value != null && !value.isEmpty() ? value : null;
        }
        return new Answer(texts, new String[texts.length],
                TranslationLanguages.code(root == null ? null : root.optString("language", null)));
    }

    // --- Shared helpers -----------------------------------------------------------------------

    /** How long a 429 or 503 asked to be left alone, in seconds or as a date; null when it didn't say. */
    static Long retryAfterOf(LyricsHttp.Response response) {
        String value = response.retryAfter;
        if (value == null) {
            return null;
        }
        value = value.trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            return Math.max(0L, Long.parseLong(value)) * 1000L;
        } catch (NumberFormatException notSeconds) {
            try {
                java.text.SimpleDateFormat format = new java.text.SimpleDateFormat(
                        "EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US);
                format.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
                long at = format.parse(value).getTime();
                return Math.max(0L, at - System.currentTimeMillis());
            } catch (Exception notDate) {
                return null;
            }
        }
    }

    /** The message in an AI service's error body ({"error": {"message": …}}), cut short. */
    private static String errorDetail(String body) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        try {
            JSONObject root = new JSONObject(body);
            String message = root.optJSONObject("error") == null
                    ? null : root.getJSONObject("error").optString("message", null);
            if (message != null && !message.trim().isEmpty()) {
                message = message.trim();
                return ": " + (message.length() > 200 ? message.substring(0, 200) + "…" : message);
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** The language most of the per-line answers were in; the song's main language. */
    private static String mainLanguage(Map<String, Integer> weights) {
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> entry : weights.entrySet()) {
            if (entry.getValue() > bestCount) {
                best = entry.getKey();
                bestCount = entry.getValue();
            }
        }
        return best;
    }

    private static Long maxOf(Long a, Long b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a > b ? a : b;
    }

    private static JSONArray array(String body) {
        if (body == null) {
            return null;
        }
        try {
            return new JSONArray(body);
        } catch (Exception e) {
            return null;
        }
    }
}
