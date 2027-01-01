package crescendo.player.translation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import crescendo.player.LyricsDocument;
import crescendo.player.LyricsLog;
import crescendo.player.PlayerConfig;

/**
 * The translation engine, ported from the reference's TranslationEngine.kt with its batching and
 * its provider manners: lines go in verse-sized requests, a busy provider is waited out briefly
 * and put to rest when it insists, a reply with the wrong line count is asked again verse by
 * verse, and a failed Gemini pass falls back to one full Google pass whose answer is shown but
 * not kept.
 *
 * <p>All of it runs on one background thread of its own — a translation is inherently serial and
 * the pacing constants below assume it — and every step logs under the {@code translate} tag so
 * the Logs page tells the reader what happened. A generation ticket (TranslationSession in the
 * reference) invalidates an in-flight pass the moment the track or the translation settings move.
 */
public final class TranslationEngine {

    /** One callback per request, on the engine thread; {@code perLine} is null when nothing came. */
    public interface Callback {
        /**
         * @param perLine one translation per document line, null where the line needs none;
         *                null itself when the pass answered nothing
         * @param stale   true when the pass finished after the track or settings changed and its
         *                answer was thrown away — the caller may want to ask again
         * @param origin  which provider actually made these rows — "google", "gemini" or
         *                "genius" (a Genius-covered answer); null when no rows answer. A
         *                fallback's rows are Google's even when Gemini was asked, and the
         *                session hold stamps this so a provider switch re-asks instead of
         *                replaying another provider's rows.
         */
        void onResult(String[] perLine, boolean stale, String origin);
    }

    /**
     * The reference's QUICK_HUMAN_MS: how long the Genius lookup gets before the machine
     * translation goes ahead without it. One already on hand (usually from cache) decides
     * before any machine request; a slow one never holds the machine rows back.
     */
    private static final long QUICK_HUMAN_MS = 300;
    /** The reference's PACE_MS: the pause between two requests to the same provider. */
    private static final long PACE_MS = 300;
    private static final int BUSY_RETRIES = 2;
    private static final long BUSY_WAIT_MS = 2000;
    /** The longest a busy provider is waited out in place; one asking for longer is left to rest. */
    private static final long MAX_WAIT_MS = 10000;
    private static final long MIN_REST_MS = 60000;
    private static final long MAX_REST_MS = 30 * 60000;
    /**
     * Google's limit is a block on the connection that asking again only lengthens, so it is never
     * retried at once: a busy Google goes straight to rest for this long (TranslationEngine.kt:351).
     */
    private static final long GOOGLE_REST_MS = 10 * 60000;
    /** A gap this wide between two sung lines ends a verse, like a blank line does. */
    private static final long VERSE_GAP_MS = 3000;

    private static final String TAG = "translate";
    private static final String GOOGLE_LABEL = "Google Translate";
    private static final String GEMINI_LABEL = "Gemini";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "crescendo-translation");
        thread.setDaemon(true);
        return thread;
    });
    /**
     * The Genius lookup runs here, not on the engine thread: a page chain (search, record, two
     * page reads) takes seconds, and the machine pass must never wait on it behind the 300 ms
     * quick-wait window. One thread of its own — the lookups are naturally serial.
     */
    private static final ExecutorService GENIUS_EXECUTOR = Executors.newSingleThreadExecutor(
            runnable -> {
                Thread thread = new Thread(runnable, "crescendo-genius");
                thread.setDaemon(true);
                return thread;
            });
    private static final AtomicLong GENERATION = new AtomicLong();
    /** Until when each provider is left alone after it asked to be (wall clock). */
    private static final Map<String, Long> RESTS_UNTIL = new ConcurrentHashMap<>();

    private TranslationEngine() {
    }

    /**
     * Asks for the document's translation under the current settings; answers once, later —
     * twice when the Genius rows land after the machine ones (the sheet's fill path swaps
     * whatever it is handed, so the human phrasing rides in when it arrives). The track's names
     * come along because Genius files its pages by them.
     */
    public static void request(LyricsDocument document, String title, String artist, Callback callback) {
        if (document == null || document.instrumental) {
            callback.onResult(null, false, null);
            return;
        }
        long ticket = GENERATION.incrementAndGet();
        try {
            EXECUTOR.execute(() -> run(ticket, document, title, artist, callback));
        } catch (Throwable rejected) {
            // A shut-down executor must not take the sheet down with it.
            LyricsLog.warn(TAG, "could not queue the translation: " + rejected);
            callback.onResult(null, false, null);
        }
    }

    /** Drops whatever pass is in flight: its answer is discarded when it lands. */
    public static void invalidate() {
        GENERATION.incrementAndGet();
    }

    // --- The pass -----------------------------------------------------------------------------

    private static void run(long ticket, LyricsDocument document, String title, String artist, Callback callback) {
        try {
            runGuarded(ticket, document, title, artist, callback);
        } catch (Throwable t) {
            LyricsLog.error(TAG, "the pass crashed: " + t);
            deliver(ticket, null, callback, null);
        }
    }

    private static void runGuarded(long ticket, LyricsDocument document, String title, String artist,
                                   Callback callback) throws Exception {
        // Fast skipping queues one pass per skipped song on the single engine thread; one that
        // sat in that queue behind older ones must not start asking for a song that is gone.
        if (superseded(ticket)) {
            LyricsLog.info(TAG, "the pass was superseded before it started - nothing asked");
            deliver(ticket, null, callback, null);
            return;
        }
        String target = TranslationLanguages.code(PlayerConfig.getTranslationTarget());
        if (target == null) {
            target = "en";
        }
        boolean gemini = "gemini".equals(PlayerConfig.getTranslationProvider());
        String label = gemini ? GEMINI_LABEL : GOOGLE_LABEL;
        String askOrigin = gemini ? "gemini" : "google";
        String key = PlayerConfig.getGeminiKey();
        if (gemini && key.trim().isEmpty()) {
            LyricsLog.warn(TAG, "Gemini is picked but the key field is empty");
            deliver(ticket, null, callback, null);
            return;
        }

        int lineCount = document.lines.size();
        List<Integer> translatable = new ArrayList<>();
        for (int i = 0; i < lineCount; i++) {
            if (isContent(document.lines.get(i).displayText())) {
                translatable.add(i);
            }
        }
        if (translatable.isEmpty()) {
            LyricsLog.info(TAG, "no lines to translate");
            deliver(ticket, null, callback, null);
            return;
        }

        // Genius rides over the machine pass only when the switch is on and there is a song for
        // the lookup to be filed under. Its rows sit in the cache key too: a cached answer that
        // carries Genius rows serves as it is, and one asked with the switch off never does.
        boolean humanOn = PlayerConfig.isHumanTranslation() && isNamed(title) && isNamed(artist);
        String cacheKey = documentKey(document) + "|" + target + "|"
                + (gemini ? "gemini " + TranslationProviders.GEMINI_MODEL_DEFAULT : "google")
                + (humanOn ? "|human" : "");
        String[] cached = TranslationCache.read(cacheKey, lineCount);
        if (cached != null) {
            LyricsLog.info(TAG, "answered from the cache: "
                    + countNonNull(cached) + " of " + translatable.size() + " lines");
            deliver(ticket, cached, callback, askOrigin);
            return;
        }

        // The Genius lookup starts now, in parallel with everything below (the reference's
        // async { human() }): the human rows ride over the machine's, and a lookup that failed
        // is shown-but-not-kept, so the next play asks Genius again.
        AtomicBoolean humanFailed = new AtomicBoolean(false);
        Future<GeniusTranslationPair> lookup = null;
        final String humanTarget = target;
        if (humanOn) {
            lookup = GENIUS_EXECUTOR.submit(() -> {
                try {
                    return GeniusTranslationCache.find(title, artist, humanTarget,
                            () -> GeniusTranslationSource.find(title, artist, humanTarget));
                } catch (Throwable failed) {
                    humanFailed.set(true);
                    LyricsLog.warn(TAG, "Genius failed: " + messageOf(failed));
                    return null;
                }
            });
        }
        GeniusTranslationPair quick = null;
        if (lookup != null) {
            try {
                quick = lookup.get(QUICK_HUMAN_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException stillOut) {
                // The machine pass goes ahead; the human rows land when they land.
            } catch (ExecutionException alreadyLogged) {
                // The lookup logged its own failure inside.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        String[] human = quick != null ? HumanTranslation.align(document, quick) : null;
        if (quick != null) {
            traceHuman(quick, human, target);
            if (covers(translatable, human)) {
                // Every line Genius covers: nothing is sent to the machine provider at all.
                if (!humanFailed.get()) {
                    writeIfCurrent(ticket, cacheKey, human);
                }
                LyricsLog.info(TAG, "filled by Genius " + countNonNull(human)
                        + " of " + translatable.size() + " lines");
                deliver(ticket, human, callback, "genius");
                return;
            }
        }

        StringBuilder context = new StringBuilder();
        for (int index : translatable) {
            if (context.length() > 0) {
                context.append('\n');
            }
            context.append(document.lines.get(index).displayText());
        }

        List<List<Piece>> batches = batches(document, gemini);
        if (batches.isEmpty()) {
            LyricsLog.info(TAG, "nothing to send");
            deliver(ticket, null, callback, null);
            return;
        }

        Pass pass;
        boolean failed = false;
        try {
            pass = machine(gemini, target, key, context.toString(), document, batches, ticket);
        } catch (Superseded superseded) {
            LyricsLog.info(TAG, "the pass was superseded - stopped asking");
            deliver(ticket, null, callback, null);
            return;
        } catch (TranslationProviders.Failure e) {
            // A refusal (a key, a model name) is the reader's to fix; no fallback hides it.
            LyricsLog.warn(TAG, label + " refused the request: " + e.getMessage());
            deliver(ticket, null, callback, null);
            return;
        } catch (Exception e) {
            LyricsLog.warn(TAG, label + " failed: " + messageOf(e));
            if (!gemini) {
                deliver(ticket, null, callback, null);
                return;
            }
            LyricsLog.info(TAG, "asking Google instead");
            // Phase 133B, the reader's rule: the Google fallback is cached under Google's own
            // machine-only key (no |human — the fallback rows are pure machine), so a failed
            // Gemini stops costing a re-request. Gemini is still asked first on every arrival
            // and its own key stays empty on failures — that IS the retry rule; a recovered
            // Gemini succeeds, caches under its key and takes over from then on. This
            // deliberately diverges from the reference's shown-but-not-kept fallback (a failed
            // Gemini pass falls back to one full Google pass whose answer is shown but not
            // kept) on the reader's explicit spec.
            String fallbackKey = documentKey(document) + "|" + target + "|google";
            String[] backed = TranslationCache.read(fallbackKey, lineCount);
            if (backed != null) {
                LyricsLog.info(TAG, "answered from the cached Google fallback: "
                        + countNonNull(backed) + " of " + translatable.size() + " lines");
                pass = new Pass(backed, null, true);
                failed = true;
            } else {
                try {
                    pass = machine(false, target, null, context.toString(), document, batches, ticket);
                    failed = true;
                    // The pre-combine machine rows — Genius's, when they land, ride over at the
                    // combine below and never enter Google's machine-only key. The zero-answer
                    // case (the song is in the target language) caches here too, so even that
                    // answer is known the next time.
                    writeIfCurrent(ticket, fallbackKey, pass.texts);
                } catch (Superseded superseded) {
                    LyricsLog.info(TAG, "the pass was superseded - stopped asking");
                    deliver(ticket, null, callback, null);
                    return;
                } catch (Exception backupError) {
                    LyricsLog.warn(TAG, "Google failed too: " + messageOf(backupError));
                    deliver(ticket, null, callback, null);
                    return;
                }
            }
        }

        // The rows in hand are the asking provider's — unless the fallback served, and then
        // they are Google's whatever was asked. The delivery carries this so the session hold
        // stamps the truth: a Gemini ask never replays Google rows from the hold, it retries.
        String rowsOrigin = failed ? "google" : askOrigin;
        String[] texts = pass.texts;
        // A slow Genius is waited for here, after the machine rows exist: they are shown as
        // they are while the lookup is out (the sheet's fill path swaps again on the next
        // delivery), then the combined rows replace them.
        if (lookup != null && quick == null && countNonNull(texts) > 0) {
            deliver(ticket, texts, callback, rowsOrigin);
        }
        if (lookup != null && quick == null) {
            GeniusTranslationPair pair = await(ticket, lookup);
            if (pair != null) {
                human = HumanTranslation.align(document, pair);
                traceHuman(pair, human, target);
            } else if (!humanFailed.get()) {
                LyricsLog.info(TAG, "Genius: no " + TranslationLanguages.name(target) + " translation");
            }
        }
        texts = combine(human, texts);

        int translated = countNonNull(texts);
        if (translated == 0) {
            if (failed) {
                deliver(ticket, null, callback, null);
                return;
            }
            if (!pass.complete) {
                LyricsLog.warn(TAG, "couldn't translate these lyrics - the answers came back incomplete");
                deliver(ticket, null, callback, null);
                return;
            }
            // Every line answered and none needed translating: the song is in the target
            // language (or ones the provider skips). Kept, so it is known the next time the
            // song plays - unless Genius is still owed a try, in which case nothing is kept.
            if (!humanFailed.get()) {
                writeIfCurrent(ticket, cacheKey, texts);
            }
            LyricsLog.info(TAG, "the song is already in "
                    + (pass.language != null ? TranslationLanguages.name(pass.language) : "the target language")
                    + " - nothing to show");
            deliver(ticket, texts, callback, rowsOrigin);
            return;
        }
        if (failed) {
            // The fallback's own rows were written under Google's machine-only key the moment
            // they existed (Phase 133B) — nothing more to keep, and the old "not cached: …
            // failed" log dies with the divergence it recorded.
        } else if (humanFailed.get()) {
            LyricsLog.info(TAG, "not cached: Genius gets asked again next time");
        } else {
            writeIfCurrent(ticket, cacheKey, texts);
        }
        // The fill readout, per origin - "Genius 50, Google Translate 7" is who wrote what. A
        // fallback read names Google — the rows are Google's even though Gemini was asked.
        String filledBy = failed ? GOOGLE_LABEL : label;
        int fromHuman = 0;
        if (human != null) {
            for (String line : human) {
                if (line != null) {
                    fromHuman++;
                }
            }
        }
        StringBuilder done = new StringBuilder("filled by");
        if (fromHuman > 0) {
            done.append(" Genius ").append(fromHuman);
        }
        if (translated > fromHuman) {
            if (fromHuman > 0) {
                done.append(',');
            }
            done.append(' ').append(filledBy).append(' ').append(translated - fromHuman);
        }
        done.append(" of ").append(translatable.size()).append(" lines");
        LyricsLog.info(TAG, done.toString());
        deliver(ticket, texts, callback, rowsOrigin);
    }

    /** Whether the track carries a usable name for Genius's search. */
    private static boolean isNamed(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** Whether every translatable line already has a human row, so the machine pass is unneeded. */
    private static boolean covers(List<Integer> translatable, String[] human) {
        if (human == null) {
            return false;
        }
        for (int index : translatable) {
            if (human[index] == null) {
                return false;
            }
        }
        return true;
    }

    /** The pass's track or settings moved while it was still asking: it stops at once. */
    private static final class Superseded extends Exception {
        Superseded() {
            super("the pass was superseded");
        }
    }

    /** Whether the pass {@code ticket} still describes what is on screen. */
    private static boolean superseded(long ticket) {
        return ticket != GENERATION.get();
    }

    /**
     * The lookup's answer, however long the CURRENT pass can wait. A superseded one gives up
     * within a second instead of holding the single engine thread for the whole Genius chain
     * (12 s a request, several a page) for a song that is gone.
     */
    private static GeniusTranslationPair await(long ticket, Future<GeniusTranslationPair> lookup) {
        while (true) {
            try {
                return lookup.get(1L, TimeUnit.SECONDS);
            } catch (TimeoutException stillOut) {
                if (superseded(ticket)) {
                    return null;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException failed) {
                return null;
            }
        }
    }

    /** What the Genius lookup did, in the log's own words (the reference's traceHuman). */
    private static void traceHuman(GeniusTranslationPair pair, String[] human, String target) {
        if (pair == null) {
            LyricsLog.info(TAG, "Genius: no " + TranslationLanguages.name(target) + " translation");
            return;
        }
        LyricsLog.info(TAG, "Genius: " + countNonNull(human) + " lines matched of "
                + pair.originals.size() + " on the page");
    }

    /** The human rows over the machine's, line by line - the reference's own > Genius > machine. */
    private static String[] combine(String[] human, String[] machine) {
        if (human == null) {
            return machine;
        }
        String[] out = new String[machine.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = human[i] != null && !human[i].trim().isEmpty() ? human[i] : machine[i];
        }
        return out;
    }
    /** One provider's answer for the whole song. */
    private static final class Pass {
        final String[] texts;
        final String language;
        /** Every request was answered with the lines it asked for. */
        final boolean complete;

        Pass(String[] texts, String language, boolean complete) {
            this.texts = texts;
            this.language = language;
            this.complete = complete;
        }
    }

    /** Where one line sits in a request: its document index, its part, and the verse it belongs to. */
    private static final class Piece {
        final int lineIndex;
        final int part;
        final String text;
        final int verse;

        Piece(int lineIndex, int part, String text, int verse) {
            this.lineIndex = lineIndex;
            this.part = part;
            this.text = text;
            this.verse = verse;
        }

        long key() {
            return ((long) lineIndex << 32) | part;
        }
    }

    private static Pass machine(boolean gemini, String target, String key, String context,
                                LyricsDocument document, List<List<Piece>> batches, long ticket)
            throws Exception {
        String label = gemini ? GEMINI_LABEL : GOOGLE_LABEL;
        Map<Long, String> aligned = new HashMap<>();
        Map<Integer, String> lineLanguages = new HashMap<>();
        Map<String, Integer> weights = new HashMap<>();
        boolean[] complete = {true};
        int[] requests = {0};

        // A batch whose line count came back wrong splits into its verses to ask again; a single
        // verse is not split further — a line-by-line burst of requests is what earns the block.
        class Sender {
            void send(List<Piece> batch) throws Exception {
                if (requests[0]++ > 0) {
                    sleep(PACE_MS);
                }
                String[] lines = new String[batch.size()];
                for (int i = 0; i < batch.size(); i++) {
                    lines[i] = batch.get(i).text;
                }
                TranslationProviders.Answer answer = ask(gemini, target, key, context, lines, ticket);
                if (answer.texts.length != batch.size()) {
                    LyricsLog.info(TAG, "asked " + batch.size() + " lines, "
                            + answer.texts.length + " came back");
                    List<List<Piece>> verses = versesOf(batch);
                    if (verses.size() > 1) {
                        for (List<Piece> verse : verses) {
                            send(verse);
                        }
                    } else {
                        complete[0] = false;
                    }
                    return;
                }
                Map<String, Integer> batchWeights = new HashMap<>();
                for (int position = 0; position < batch.size(); position++) {
                    Piece piece = batch.get(position);
                    String language = answer.languages[position] != null
                            ? TranslationLanguages.code(answer.languages[position]) : null;
                    if (language != null && piece.part == 0) {
                        lineLanguages.put(piece.lineIndex, language);
                    }
                    if (piece.part != 0) {
                        continue;
                    }
                    String weight = language != null ? language
                            : TranslationLanguages.code(answer.language);
                    if (weight != null) {
                        // By lines, not characters: a line of Hangul is far shorter than its English.
                        Integer count = batchWeights.get(weight);
                        batchWeights.put(weight, count == null ? 1 : count + 1);
                    }
                }
                for (Map.Entry<String, Integer> entry : batchWeights.entrySet()) {
                    Integer count = weights.get(entry.getKey());
                    weights.put(entry.getKey(), (count == null ? 0 : count) + entry.getValue());
                }
                for (int position = 0; position < batch.size(); position++) {
                    Piece piece = batch.get(position);
                    String text = answer.texts[position];
                    if (text == null) {
                        continue;
                    }
                    text = trimStrayPunctuation(text, piece.text);
                    String language = answer.languages[position] != null
                            ? TranslationLanguages.code(answer.languages[position]) : null;
                    // A line in the target language already — a mixed song's own-language lines —
                    // or one that came back as it went out, gets no translation under it.
                    boolean keep = text.trim().isEmpty() || (language != null && language.equals(target))
                            || sameText(text, piece.text);
                    aligned.put(piece.key(), keep ? null : text);
                }
                StringBuilder step = new StringBuilder(label).append(": ").append(batch.size()).append(" lines");
                if (!batchWeights.isEmpty()) {
                    step.append(", in ");
                    boolean first = true;
                    for (Map.Entry<String, Integer> entry : batchWeights.entrySet()) {
                        if (!first) {
                            step.append(' ');
                        }
                        first = false;
                        step.append(entry.getKey()).append('x').append(entry.getValue());
                    }
                }
                LyricsLog.info(TAG, step.toString());
            }
        }
        Sender sender = new Sender();
        for (List<Piece> batch : batches) {
            if (superseded(ticket)) {
                throw new Superseded();
            }
            sender.send(batch);
        }

        Map<Integer, List<Piece>> byLine = new HashMap<>();
        for (List<Piece> batch : batches) {
            for (Piece piece : batch) {
                List<Piece> parts = byLine.get(piece.lineIndex);
                if (parts == null) {
                    parts = new ArrayList<>();
                    byLine.put(piece.lineIndex, parts);
                }
                parts.add(piece);
            }
        }
        String[] texts = new String[document.lines.size()];
        for (Map.Entry<Integer, List<Piece>> entry : byLine.entrySet()) {
            List<Piece> parts = entry.getValue();
            StringBuilder joined = new StringBuilder();
            for (Piece part : parts) {
                if (!aligned.containsKey(part.key())) {
                    // A missing chunk leaves the entire original line intact.
                    joined = null;
                    break;
                }
                String value = aligned.get(part.key());
                if (value != null) {
                    if (joined.length() > 0) {
                        joined.append(' ');
                    }
                    joined.append(value);
                }
            }
            if (joined != null && joined.length() > 0) {
                texts[entry.getKey()] = joined.toString();
            }
        }
        // The song's language is the one most of its lines are in.
        String language = null;
        int best = 0;
        for (Map.Entry<String, Integer> entry : weights.entrySet()) {
            if (entry.getValue() > best) {
                best = entry.getValue();
                language = entry.getKey();
            }
        }
        return new Pass(texts, language, complete[0]);
    }

    /**
     * One request to a provider, waiting out a busy one briefly. One that asks for longer, or
     * stays busy, is left alone until then — and Google is never waited on at all, because its
     * limit is a connection block that asking again only lengthens.
     */
    private static TranslationProviders.Answer ask(boolean gemini, String target, String key,
                                                   String context, String[] lines, long ticket)
            throws Exception {
        String label = gemini ? GEMINI_LABEL : GOOGLE_LABEL;
        Long resting = RESTS_UNTIL.get(label);
        if (resting != null && System.currentTimeMillis() < resting) {
            throw new Resting(label, resting);
        }
        int attempt = 0;
        while (true) {
            // Checked at the top of every turn: the turn after a busy-wait's sleep belongs to
            // the current song or to nobody.
            if (superseded(ticket)) {
                throw new Superseded();
            }
            try {
                return gemini
                        ? TranslationProviders.gemini(lines, target, context, key)
                        : TranslationProviders.google(lines, target);
            } catch (TranslationProviders.Busy busy) {
                Long asked = busy.retryAfterMs;
                if (!gemini || attempt >= BUSY_RETRIES || (asked != null && asked > MAX_WAIT_MS)) {
                    long rest = asked != null
                            ? Math.max(MIN_REST_MS, Math.min(MAX_REST_MS, asked))
                            : (!gemini ? GOOGLE_REST_MS : MIN_REST_MS);
                    long until = System.currentTimeMillis() + rest;
                    RESTS_UNTIL.put(label, until);
                    LyricsLog.warn(TAG, label + " is limiting (retry after: "
                            + (asked != null ? (asked / 1000) + " s" : "not given")
                            + "), left alone for " + (rest / 1000) + " s");
                    throw new Resting(label, until);
                }
                long wait = asked != null ? Math.max(1000L, asked) : BUSY_WAIT_MS * (attempt + 1);
                LyricsLog.info(TAG, label + " is busy, asking again in " + (wait / 1000) + " s");
                sleep(wait);
                attempt++;
            }
        }
    }

    /** The provider said to leave it alone until {@code untilMs}; its message is the reader's log. */
    private static final class Resting extends Exception {
        Resting(String provider, long untilMs) {
            super(provider + " is limiting translations on this connection. Trying again in "
                    + waitWords(untilMs - System.currentTimeMillis()) + ".");
        }
    }

    private static String waitWords(long ms) {
        long minutes = Math.max(0L, ms + 59999L) / 60000L;
        return minutes <= 1 ? "a minute" : minutes + " minutes";
    }

    // --- Batching -----------------------------------------------------------------------------

    /**
     * Verse-sized requests: a blank or marker line ends a verse, and so does a gap of
     * {@link #VERSE_GAP_MS} between two sung lines; the verses are then packed under the
     * provider's text limit, an oversized line split at word boundaries (Google only — a model
     * reads a long line whole).
     */
    static List<List<Piece>> batches(LyricsDocument document, boolean gemini) {
        int limit = gemini ? 4000 : TranslationProviders.GOOGLE_TEXT_LIMIT;
        List<List<Piece>> verses = new ArrayList<>();
        List<Piece> verse = new ArrayList<>();
        long previousEndMs = Long.MIN_VALUE;
        for (int i = 0; i < document.lines.size(); i++) {
            LyricsDocument.LyricsLine line = document.lines.get(i);
            String text = line.displayText().trim();
            if (!isContent(text)) {
                if (!verse.isEmpty()) {
                    verses.add(verse);
                    verse = new ArrayList<>();
                }
                continue;
            }
            boolean timed = line.startMs >= 0 && previousEndMs != Long.MIN_VALUE;
            if (timed && line.startMs - previousEndMs >= VERSE_GAP_MS) {
                if (!verse.isEmpty()) {
                    verses.add(verse);
                    verse = new ArrayList<>();
                }
            }
            List<String> parts;
            if (gemini) {
                parts = new ArrayList<>(1);
                parts.add(text);
            } else {
                parts = splitLongLine(text);
            }
            for (int part = 0; part < parts.size(); part++) {
                verse.add(new Piece(i, part, parts.get(part), verses.size()));
            }
            long end = line.endMs > line.startMs ? line.endMs : line.startMs;
            if (end > previousEndMs) {
                previousEndMs = end;
            }
        }
        if (!verse.isEmpty()) {
            verses.add(verse);
        }
        List<List<Piece>> batches = new ArrayList<>();
        List<Piece> batch = new ArrayList<>();
        for (List<Piece> block : verses) {
            if (size(batch) + size(block) > limit && !batch.isEmpty()) {
                batches.add(batch);
                batch = new ArrayList<>();
            }
            for (Piece piece : block) {
                if (size(batch) + size(piece) > limit && !batch.isEmpty()) {
                    batches.add(batch);
                    batch = new ArrayList<>();
                }
                batch.add(piece);
            }
        }
        if (!batch.isEmpty()) {
            batches.add(batch);
        }
        return batches;
    }

    /** The verses inside one batch, for the wrong-count retry: a single verse stays as it is. */
    private static List<List<Piece>> versesOf(List<Piece> batch) {
        Map<Integer, List<Piece>> grouped = new HashMap<>();
        List<Integer> order = new ArrayList<>();
        for (Piece piece : batch) {
            List<Piece> verse = grouped.get(piece.verse);
            if (verse == null) {
                verse = new ArrayList<>();
                grouped.put(piece.verse, verse);
                order.add(piece.verse);
            }
            verse.add(piece);
        }
        List<List<Piece>> verses = new ArrayList<>();
        for (int key : order) {
            verses.add(grouped.get(key));
        }
        return verses;
    }

    /** A line longer than the limit is split at the last space before it, never inside a letter. */
    private static List<String> splitLongLine(String text) {
        List<String> parts = new ArrayList<>();
        String remaining = text;
        while (remaining.length() > TranslationProviders.GOOGLE_TEXT_LIMIT) {
            int end = remaining.lastIndexOf(' ', TranslationProviders.GOOGLE_TEXT_LIMIT);
            if (end <= 0) {
                end = TranslationProviders.GOOGLE_TEXT_LIMIT;
            }
            if (Character.isHighSurrogate(remaining.charAt(end - 1))) {
                end--;
            }
            parts.add(remaining.substring(0, end));
            remaining = remaining.substring(end).trim();
        }
        if (!remaining.isEmpty()) {
            parts.add(remaining);
        }
        return parts;
    }

    private static int size(List<Piece> pieces) {
        int total = 0;
        for (Piece piece : pieces) {
            total += piece.text.length();
        }
        return total + Math.max(0, pieces.size() - 1);
    }

    private static int size(Piece piece) {
        return piece.text.length();
    }

    // --- Line judgement -----------------------------------------------------------------------

    /**
     * A translator reading a line as part of a longer sentence ends it with the comma or dash that
     * sentence carries on with: dropped unless the original line ends with one of its own.
     */
    static String trimStrayPunctuation(String translation, String original) {
        String trimmed = original.trim();
        if (!trimmed.isEmpty() && TRAILING.indexOf(trimmed.charAt(trimmed.length() - 1)) >= 0) {
            return translation.trim();
        }
        return translation.trim().replaceAll("[,;:\\u3001\\uFF0C\\uFF1B\\uFF1A\\u2014\\u2013-]+$", "").trim();
    }

    private static final String TRAILING = ",;:、，；：—–-";

    /** The same words, whatever the case, spacing and punctuation: a "translation" that changed nothing. */
    static boolean sameText(String a, String b) {
        String keyA = key(a);
        return !keyA.isEmpty() && keyA.equals(key(b));
    }

    private static String key(String text) {
        StringBuilder out = new StringBuilder(text.length());
        String normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** A line of lyrics to send: anything with letters that is not an instrumental marker. */
    static boolean isContent(String text) {
        if (text == null) {
            return false;
        }
        boolean hasLetters = false;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                hasLetters = true;
                break;
            }
        }
        if (!hasLetters) {
            return false;
        }
        String trimmed = text.trim().toLowerCase(Locale.ROOT);
        return !trimmed.matches("\\[(instrumental|interlude|music)]|\\((instrumental|interlude|music)\\)");
    }

    // --- Plumbing -----------------------------------------------------------------------------

    /**
     * The document's own words, hashed so a re-upload of the same lyrics keeps its cache entry.
     * Package-visible so the session hold (Phase 133) can hash an arriving document with the same
     * function the pass used — a held answer only serves a document that hashes equal.
     */
    static String documentKey(LyricsDocument document) {
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < document.lines.size(); i++) {
            if (joined.length() > 0) {
                joined.append('\n');
            }
            joined.append(document.lines.get(i).displayText());
        }
        try {
            java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = sha.digest(joined.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (Throwable e) {
            return Integer.toHexString(joined.toString().hashCode());
        }
    }

    private static void deliver(long ticket, String[] perLine, Callback callback, String origin) {
        boolean stale = ticket != GENERATION.get();
        if (stale && perLine != null) {
            LyricsLog.info(TAG, "the pass finished after the track or settings moved — answer dropped");
        }
        callback.onResult(stale ? null : perLine, stale, origin);
    }

    /**
     * Writes the pass's answer, but only while its ticket is still current. The write sites sit
     * after long network work, and nothing else gated them on staleness — a pass whose track or
     * settings moved (or whose cache the reader emptied mid-flight) would repopulate the store
     * with an answer the panel is dropping.
     */
    private static void writeIfCurrent(long ticket, String cacheKey, String[] texts) {
        if (ticket == GENERATION.get()) {
            TranslationCache.write(cacheKey, texts);
        } else {
            LyricsLog.info(TAG, "not cached: the pass finished after the track or settings moved");
        }
    }

    private static int countNonNull(String[] values) {
        int count = 0;
        for (String value : values) {
            if (value != null) {
                count++;
            }
        }
        return count;
    }

    private static String messageOf(Throwable error) {
        String message = error.getMessage();
        return message != null && !message.isEmpty() ? message : error.toString();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
