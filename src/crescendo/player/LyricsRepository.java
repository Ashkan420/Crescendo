package crescendo.player;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;

import org.telegram.messenger.FileLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The lookup cascade: every configured source is asked, the best answer wins, and the answer that
 * is showing can be walked back through the ranked list with the footer's source chip.
 *
 * <p>The schedule follows the mobile app's {@code RemoteLyricsSource}: the highest-ranked source
 * leads alone, since one request usually settles a song, and the rest fan out only if it misses or
 * is slower than {@link #LEAD_HOLD_MS}. The walk stops as soon as a word-synced answer has nothing
 * ranked above it still out, because word timing is the ceiling.
 *
 * <p>An answer ranks at its source's place in the user's order, never by whichever server replied
 * first: two sources tied on timing are separated by that order alone.
 */
final class LyricsRepository {

    /** How long the lead source is asked alone before every other source is asked too. */
    static final long LEAD_HOLD_MS = 1000L;
    /**
     * The deadline inside one source; the provider's own HTTP timeouts are set below this. It used
     * to be 3500 ms, which is shorter than a cold TLS handshake on mobile data: every provider
     * timed out on the phone and the panel never filled. The mobile app's own Spicy client allows
     * 15 s (SpicyLyricsProvider.kt:65), so the deadline follows it.
     */
    static final int SOURCE_TIMEOUT_MS = 15000;
    /** How often the walk looks at its outstanding calls while waiting for one to land. */
    private static final long POLL_MS = 20L;

    /**
     * How long the walk may hold the panel empty while a better-placed source is still out. The
     * waiting rule above is what keeps a fallback answer from being swapped away a second later, but
     * a lead whose Spotify match hangs must not leave the reader on the skeleton for its whole
     * deadline either, so after this the best answer so far goes up regardless.
     */
    private static final long SHOW_ANYWAY_MS = 6000L;

    private static final int MEMORY_ENTRIES = 24;

    /** One ranked answer. */
    static final class Result {
        final LyricsSource source;
        final LyricsSource.SourceResult outcome;
        final LyricsDocument document;

        Result(LyricsSource source, LyricsSource.SourceResult outcome) {
            this.source = source;
            this.outcome = outcome;
            this.document = outcome == null ? null : outcome.document;
        }

        /** A document with lines, or a provider's statement that the track has none. */
        boolean isHit() {
            return document != null && (document.instrumental || !document.isEmpty());
        }

        String syncType() {
            return document == null ? null : document.syncType;
        }

        /** Word timing beats line timing beats text, which is how the cascade settles. */
        int rank() {
            if (document == null) {
                return 0;
            }
            if (document.instrumental) {
                return 2;
            }
            if (LyricsDocument.SYLLABLE.equals(document.syncType)) {
                return 3;
            }
            return LyricsDocument.LINE.equals(document.syncType) ? 2 : 1;
        }
    }

    /** Everything one lookup produced: the ranked answers, every attempt, and how it ended. */
    static final class Lookup {
        static final int FOUND = 0;
        static final int NOT_FOUND = 1;
        static final int UNAVAILABLE = 2;

        final int state;
        final List<Result> ranked;
        final List<LyricsSource.Attempt> attempts;
        /** Index into {@link #ranked} of the answer showing, or -1. */
        int selected;
        final LyricsSource.LyricsQuery query;
        /** True when a source ranked above the pick failed, so the pick is only provisional. */
        final boolean provisional;

        Lookup(int state, List<Result> ranked, List<LyricsSource.Attempt> attempts, int selected,
               LyricsSource.LyricsQuery query, boolean provisional) {
            this.state = state;
            this.ranked = ranked;
            this.attempts = attempts;
            this.selected = selected;
            this.query = query;
            this.provisional = provisional;
        }

        LyricsDocument document() {
            return selected < 0 || selected >= ranked.size() ? null : ranked.get(selected).document;
        }

        LyricsSource source() {
            return selected < 0 || selected >= ranked.size() ? null : ranked.get(selected).source;
        }

        /** What the footer credits, e.g. "Spicy Lyrics • Uploaded by @someone". */
        String attributionLine() {
            LyricsDocument document = document();
            if (document == null) {
                return null;
            }
            LyricsDocument.Attribution attribution = document.attribution();
            StringBuilder sb = new StringBuilder();
            append(sb, value(attribution.provider, document.source));
            if (!TextUtils.isEmpty(attribution.origin)) {
                append(sb, attribution.origin);
            }
            if (!TextUtils.isEmpty(attribution.uploader)) {
                append(sb, "Uploaded by @" + attribution.uploader);
            } else if (!TextUtils.isEmpty(attribution.maker)) {
                append(sb, "Synced by @" + attribution.maker);
            }
            return sb.length() == 0 ? null : sb.toString();
        }

        private static String value(String primary, String fallback) {
            if (!TextUtils.isEmpty(primary)) {
                return primary;
            }
            return TextUtils.isEmpty(fallback) ? null : fallback;
        }

        private static void append(StringBuilder sb, String value) {
            if (TextUtils.isEmpty(value)) {
                return;
            }
            if (sb.length() > 0) {
                sb.append(" • ");
            }
            sb.append(value);
        }

        /** What Last Lookup Debug Info shows. */
        String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append(query == null ? "no track" : query.title);
            if (query != null && !TextUtils.isEmpty(query.artist)) {
                sb.append(" — ").append(query.artist);
            }
            sb.append('\n');
            if (query != null) {
                // The parameters the lookup was built from, the same lines the Logs page shows
                // above the per-provider ones, so the two surfaces cannot disagree.
                sb.append("Search: ").append(query.describeSearch()).append('\n');
                sb.append("Search ").append(query.describeNormalised()).append('\n');
            }
            if (state == FOUND) {
                sb.append("Found: ").append(ranked.get(selected).source.displayName());
                if (ranked.size() > 1) {
                    sb.append(" (").append(ranked.size()).append(" answers)");
                }
            } else if (state == NOT_FOUND) {
                sb.append("Not found");
            } else {
                sb.append("Sources temporarily unavailable");
            }
            for (LyricsSource.Attempt attempt : attempts) {
                sb.append('\n').append(attempt.describe());
            }
            return sb.toString();
        }
    }

    /** Called on the UI thread with an answer, or with null when nothing could be fetched. */
    interface Callback {
        void onResult(Lookup lookup);
    }

    static final ExecutorService POOL;

    static {
        // Every source runs at once, so the pool is unbounded; the threads are daemons because a
        // lookup may still be out when the player goes away. SpotifyCatalog's album search runs
        // here too, submitted from a source thread that then blocks on it - an unbounded pool
        // always accepts that work, where a fixed one could queue it behind the very fetches the
        // source is waiting for.
        POOL = Executors.newCachedThreadPool(new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger();

            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "crescendo-lyrics-" + counter.incrementAndGet());
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            }
        });
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Lookup> MEMORY = new LruCache<>(MEMORY_ENTRIES);

    /**
     * Query keys with one background re-ask out (Part A): the guard that keeps reopen after
     * reopen from stacking walks on the same song while its stale pick is being improved.
     */
    private static final Set<String> REFRESH_IN_FLIGHT =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /**
     * Source ids a walk is out for (Part B): the picker reads them as "Still checking…" — asked
     * again right now beats whatever their last attempt row said (the reader's call on the plan's
     * fork; upstream 0826279 reads pending the same way). Global, like {@link #last}, whose rows
     * the picker shows anyway.
     */
    private static final Set<String> IN_FLIGHT =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static volatile String debug;
    /** The lookup the diagnostics and the settings page read; null before the first one. */
    private static volatile Lookup last;

    private LyricsRepository() {
    }

    /**
     * Forgets every answer, in memory and on disk. Returns the number of stored entries that went,
     * which the settings page reports; the memory cache is not counted because the reader never
     * sees it.
     */
    static int clear() {
        MEMORY.evictAll();
        last = null;
        debug = null;
        int removed = 0;
        try {
            removed = new LyricsStore("").clear();
        } catch (Throwable ignored) {
        }
        return removed;
    }

    /** The Last Lookup Debug Info text, or null before anything was looked up. */
    static String lastDebug() {
        return debug;
    }

    /** The lookup that produced {@link #lastDebug()}, for the per-source status list. */
    static Lookup lastLookup() {
        return last;
    }

    /** Every provider's result on the last lookup, in the user's order; never null. */
    static List<LyricsSource.Attempt> lastAttempts() {
        Lookup lookup = last;
        return lookup == null ? Collections.<LyricsSource.Attempt>emptyList() : lookup.attempts;
    }

    /**
     * Whether a walk is out for {@code id} right now (Part B): the picker reads the source as
     * "Still checking…", beating its last attempt row, until the walk records a fresh one.
     */
    static boolean isSourceInFlight(String id) {
        return id != null && IN_FLIGHT.contains(id);
    }

    /**
     * The initial loads out right now per key (Phase 149 F9): a late musicDidLoad/fileLoaded
     * re-runs loadLyrics while the first walk is still out — a second full cascade for the same
     * key (MEMORY only populates at walk end), and rapid switching multiplies the whole network
     * burst. The second load registers as a waiter and the walk's first delivery flushes it;
     * the join window is the walk's first stretch, which is where the duplicate loads land.
     * A load arriving after a delivery has drained the list walks fresh, exactly as today.
     * {@link #refresh} stays outside this on purpose: Retry and the source chip must re-ask
     * even while a walk is out.
     */
    private static final ConcurrentHashMap<String, List<Callback>> LOAD_WAITERS =
            new ConcurrentHashMap<>();

    /**
     * Resolves {@code query} from memory or the disk cache when either has it, and asks the
     * sources otherwise. The callback runs on the UI thread.
     */
    static void load(LyricsSource.LyricsQuery query, Callback callback) {
        if (query == null || !query.valid() || !LyricsSources.anyEnabled()) {
            deliver(callback, null);
            return;
        }
        String key = query.key();
        Lookup memory = MEMORY.get(key);
        if (memory != null && pinServed(memory)) {
            if (memory.state == Lookup.UNAVAILABLE) {
                // A song coming back asks its failed sources again (upstream 0.16.0, c04da6a): a
                // settled UNAVAILABLE answer kept here would serve the failure on every reopen
                // until 24 other tracks evicted it. Drop it and walk; a source still resting
                // waits out its BackoffLadder's COOLING on the way.
                MEMORY.remove(key);
            } else {
                last = memory;
                deliver(callback, memory);
                if (memory.provisional) {
                    // A provisional FOUND pick — something ranked above it failed — serves now
                    // and is asked again behind it (Part A): it must not hold the song for good,
                    // in memory or (after a restart) on disk.
                    scheduleRefresh(query, callback, memory);
                }
                return;
            }
        }
        // Phase 149 F9: the single-flight. The owner's wrapper drains the waiter list on the
        // walk's first delivery and removes it, so a joiner registered before that delivery
        // shares the owner's document and a later load owns its own walk. The drain runs under
        // the map's lock against the joins; the deliveries post outside it.
        final List<Callback> waiters = new ArrayList<>();
        final List<Callback> existing = LOAD_WAITERS.putIfAbsent(key, waiters);
        if (existing != null) {
            synchronized (LOAD_WAITERS) {
                existing.add(callback);
            }
            return;
        }
        run(query, new Callback() {
            @Override
            public void onResult(LyricsRepository.Lookup lookup) {
                deliver(callback, lookup);
                List<Callback> batch;
                synchronized (LOAD_WAITERS) {
                    batch = waiters.isEmpty() ? null : new ArrayList<>(waiters);
                    LOAD_WAITERS.remove(key);
                }
                if (batch != null) {
                    for (Callback waiter : batch) {
                        deliver(waiter, lookup);
                    }
                }
            }
        }, true);
    }

    /** Asks the sources, ignoring what is cached. Used by Retry and by the source chip. */
    static void refresh(LyricsSource.LyricsQuery query, Callback callback) {
        if (query == null || !query.valid() || !LyricsSources.anyEnabled()) {
            deliver(callback, null);
            return;
        }
        run(query, callback, false);
    }

    private static void run(final LyricsSource.LyricsQuery query, final Callback callback,
                            final boolean allowCache) {
        run(query, callback, allowCache, null);
    }

    /**
     * Asks the sources. {@code stale} non-null marks the background re-ask a stale answer
     * scheduled (Part A): the caller's callback is wrapped so only a better final reaches the
     * panel, and the MEMORY entry — with the diagnostics and the store write inside
     * {@link #resolve} — keeps the stale pick unless the new final beats it. A worse or empty
     * refresh must never clobber what is showing.
     */
    private static void run(final LyricsSource.LyricsQuery query, final Callback callback,
                            final boolean allowCache, final Lookup stale) {
        final List<String> marked = markInFlight();
        final Callback ui = stale == null ? callback : gated(callback, stale);
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Lookup lookup;
                    try {
                        lookup = resolve(query, allowCache, ui, stale);
                    } catch (Throwable e) {
                        FileLog.e(e);
                        lookup = null;
                    }
                    if (lookup != null && (stale == null || beats(lookup, stale))) {
                        MEMORY.put(query.key(), lookup);
                        last = lookup;
                        debug = lookup.describe();
                    }
                    deliver(ui, lookup);
                } finally {
                    unmarkInFlight(marked);
                    if (stale != null) {
                        REFRESH_IN_FLIGHT.remove(query.key());
                    }
                }
            }
        });
    }

    /**
     * One background re-ask per song at a time (Part A): reopen after reopen keeps serving the
     * same stale pick and must not stack walks on its key. {@code stale} is the pick being
     * improved — the gate compares against it.
     */
    private static void scheduleRefresh(LyricsSource.LyricsQuery query, Callback callback,
                                        Lookup stale) {
        if (!REFRESH_IN_FLIGHT.add(query.key())) {
            return;
        }
        run(query, callback, false, stale);
    }

    /**
     * Wraps a background re-ask's callback: only a final that beats the stale pick reaches the
     * panel, so a refresh that came back empty or worse cannot blank or downgrade a showing
     * answer. The refresh's attempts still reach the LyricsLog stream — resolve logs them on the
     * way through — while the picker keeps describing the answer that is showing.
     */
    private static Callback gated(final Callback callback, final Lookup stale) {
        return new Callback() {
            @Override
            public void onResult(LyricsRepository.Lookup lookup) {
                if (callback != null && beats(lookup, stale)) {
                    callback.onResult(lookup);
                }
            }
        };
    }

    /**
     * Whether a refresh's pick replaces the stale one: a FOUND pick with better timing, or equal
     * timing from a better place in the reader's order — the same comparator the cascade sorts
     * by. An equal pick changes nothing worth a swap, and NOT_FOUND / UNAVAILABLE never replace
     * what is showing: upstream's per-source cache keeps a definitive no-answer beside a cached
     * hit too (c04da6a drops only the no-answer kinds), and here a "no lyrics" would blank a
     * panel that is showing words.
     */
    private static boolean beats(Lookup candidate, Lookup stale) {
        if (candidate == null || stale == null
                || candidate.state != Lookup.FOUND || candidate.document() == null
                || stale.state != Lookup.FOUND || stale.document() == null) {
            return false;
        }
        Result a = candidate.ranked.get(candidate.selected);
        Result b = stale.ranked.get(stale.selected);
        int byRank = a.rank() - b.rank();
        if (byRank != 0) {
            return byRank > 0;
        }
        return placeOf(a.source) < placeOf(b.source);
    }

    /**
     * Marks every enabled source out for a walk; the returned ids are exactly what
     * {@link #unmarkInFlight} clears. Called before the pool hop, so the picker's rows read
     * "Still checking…" from the ask's first moment, not after the dispatch.
     */
    private static List<String> markInFlight() {
        ArrayList<String> marked = new ArrayList<>();
        for (LyricsSource source : LyricsSources.enabled()) {
            String id = source.id();
            if (IN_FLIGHT.add(id)) {
                marked.add(id);
            }
        }
        return marked;
    }

    /**
     * Clears one walk's marks. Overlapping walks share the ids: the second's add found them
     * marked, so it holds none, and the first's clear may drop a mark the second still wanted —
     * the rows fall back to their attempt rows until that walk's next delivery, which is where
     * they stood before this phase.
     */
    private static void unmarkInFlight(List<String> marked) {
        for (String id : marked) {
            IN_FLIGHT.remove(id);
        }
    }

    /**
     * The lookup as it happened, for the Logs page: one line per provider in the order they
     * answered, then the answer. {@code lastDebug()} is the same information arranged per source,
     * which is the right shape for the debug dialog and the wrong one for a running log.
     */
    private static void logLookup(Lookup lookup) {
        for (LyricsSource.Attempt attempt : lookup.attempts) {
            LyricsLog.add(levelOf(attempt), attempt.displayName, attempt.describe());
        }
        if (lookup.document() == null) {
            LyricsLog.warn("lookup", "no lyrics");
            return;
        }
        LyricsLog.info("lookup", "picked " + lookup.source().displayName()
                + " (" + lookup.document().syncType.toLowerCase(java.util.Locale.ROOT) + ")");
    }

    /** A hit is news, a miss is detail, and a provider that was off or broken is a warning. */
    private static int levelOf(LyricsSource.Attempt attempt) {
        switch (attempt.outcome) {
            case LyricsSource.Attempt.OUTCOME_MISS:
            case LyricsSource.Attempt.OUTCOME_SKIPPED:
                return LyricsLog.LEVEL_DEBUG;
            case LyricsSource.Attempt.OUTCOME_DISABLED:
                return LyricsLog.LEVEL_WARN;
            case LyricsSource.Attempt.OUTCOME_HIT:
                return LyricsLog.LEVEL_INFO;
            default:
                return LyricsLog.LEVEL_ERROR;
        }
    }

    private static void deliver(final Callback callback, final Lookup lookup) {
        if (callback == null) {
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                callback.onResult(lookup);
            }
        });
    }

    /**
     * The whole cascade. Runs on a pool thread; every source call is bounded by
     * {@link #SOURCE_TIMEOUT_MS}, so the walk cannot hang on one slow service. {@code stale} is
     * the pick a background re-ask is trying to beat, or null for a walk that owns the panel.
     */
    private static Lookup resolve(LyricsSource.LyricsQuery query, boolean allowCache,
                                  Callback progress, Lookup stale) {
        List<LyricsSource> sources = LyricsSources.enabled();
        // What the request was built from, and the normalised forms the Spotify matcher scores:
        // one line each, before any provider is asked, so a scoring miss can be reproduced from
        // the log text alone. The same two lines are in Lookup.describe() for the debug dialog.
        LyricsLog.info("search", query.describeSearch());
        LyricsLog.info("search", query.describeNormalised());
        ArrayList<LyricsSource.Attempt> attempts = new ArrayList<>();
        if (sources.isEmpty()) {
            return new Lookup(Lookup.NOT_FOUND, new ArrayList<Result>(), attempts, -1, query, false);
        }

        LyricsStore store = new LyricsStore(LyricsSources.signature());
        if (allowCache) {
            Lookup stored = fromStore(store.read(query.key()), query);
            if (stored != null && pinServed(stored)) {
                debug = stored.describe();
                LyricsLog.info("cache", "answered from the store: " + stored.describe().split("\n")[0]);
                if (stored.provisional) {
                    // The disk half of "ask failed sources again" (Part A) — the restart case,
                    // where MEMORY holds nothing: the stale pick is served and the re-ask runs
                    // behind it through the caller's own callback, so the sheet's track guard
                    // decides whether a better final still belongs on screen. This is the only
                    // place a walk schedules a walk: the refresh asks alone (allowCache=false)
                    // and can never come back here. The outer run's MEMORY put can only win its
                    // race against this walk's first network answer by microseconds; a real
                    // refresh takes seconds.
                    scheduleRefresh(query, progress, stored);
                }
                return stored;
            }
        }

        // The pin's own ask: a pinned source is asked first and alone — the app's resolveFrom
        // shape ("asked now if it wasn't yet"). Its answer is the final pick when it has one, and
        // a miss, a failure or a timeout falls through to the usual walk with the attempt already
        // recorded, which is exactly the app's fallback. The pin-only answer is not written to the
        // store: the full pick stays there for when the pin is gone, like the app's override
        // branch, while run() still MEMORY-puts it so a re-open serves it without a network ask.
        String pinned = PlayerHook.pinnedLyricsSource();
        if (!TextUtils.isEmpty(pinned)) {
            LyricsSource pinnedSource = null;
            for (LyricsSource source : sources) {
                if (pinned.equals(source.id())) {
                    pinnedSource = source;
                    break;
                }
            }
            if (pinnedSource != null) {
                if (!pinnedSource.isConfigured()) {
                    attempts.add(new LyricsSource.Attempt(pinnedSource.id(),
                            pinnedSource.displayName(), LyricsSource.Attempt.OUTCOME_DISABLED,
                            pinnedSource.configurationProblem(), 0L, null));
                } else {
                    LyricsLog.info("pin", "asking " + pinnedSource.displayName()
                            + " first and alone");
                    long started = System.currentTimeMillis();
                    Future<Result> future = POOL.submit(callable(pinnedSource, query));
                    Result pinnedResult;
                    try {
                        pinnedResult = future.get(SOURCE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    } catch (Throwable e) {
                        future.cancel(true);
                        pinnedResult = null;
                    }
                    IN_FLIGHT.remove(pinnedSource.id());
                    long took = Math.max(0L, System.currentTimeMillis() - started);
                    if (pinnedResult != null && pinnedResult.outcome != null
                            && pinnedResult.outcome.isUnavailable()) {
                        attempts.add(new LyricsSource.Attempt(pinnedSource.id(),
                                pinnedSource.displayName(), LyricsSource.Attempt.OUTCOME_FAILED,
                                pinnedResult.outcome.failure == null ? null
                                        : pinnedResult.outcome.failure.describe(), took, null));
                        pinnedResult = null;
                    } else if (pinnedResult == null) {
                        attempts.add(new LyricsSource.Attempt(pinnedSource.id(),
                                pinnedSource.displayName(), LyricsSource.Attempt.OUTCOME_TIMEOUT,
                                "no answer within " + SOURCE_TIMEOUT_MS + " ms", took, null));
                    } else if (!pinnedResult.isHit()) {
                        attempts.add(new LyricsSource.Attempt(pinnedSource.id(),
                                pinnedSource.displayName(), LyricsSource.Attempt.OUTCOME_MISS,
                                null, took, null));
                    } else {
                        attempts.add(new LyricsSource.Attempt(pinnedSource.id(),
                                pinnedSource.displayName(), LyricsSource.Attempt.OUTCOME_HIT,
                                null, took, pinnedResult.syncType()));
                        Lookup lookup = new Lookup(Lookup.FOUND,
                                new ArrayList<>(Collections.singletonList(pinnedResult)), attempts,
                                0, query, false);
                        debug = lookup.describe();
                        logLookup(lookup);
                        return lookup;
                    }
                }
            }
            // A pin naming a source that is no longer enabled found nothing above: the walk runs
            // with nothing to ask it, and its own records say what happened.
        }

        ArrayList<Result> hits = new ArrayList<>();
        ArrayList<Future<Result>> futures = new ArrayList<>();
        ArrayList<LyricsSource> pending = new ArrayList<>();
        ArrayList<Long> deadlines = new ArrayList<>();
        boolean anyFailure = false;
        boolean anythingAnswered = false;
        String shownId = null;

        long lookupStart = System.currentTimeMillis();
        long leadStart = lookupStart;
        LyricsSource lead = sources.get(0);
        if (lead.isConfigured()) {
            submit(lead, query, futures, pending, deadlines);
        } else {
            attempts.add(new LyricsSource.Attempt(lead.id(), lead.displayName(),
                    LyricsSource.Attempt.OUTCOME_DISABLED, lead.configurationProblem(), 0L, null));
        }

        int next = 1;
        boolean fannedOut = sources.size() <= 1;

        while (true) {
            long now = System.currentTimeMillis();

            int index = pollDone(futures);
            if (index < 0) {
                index = pollExpired(deadlines, now);
            }
            if (index >= 0) {
                LyricsSource source = pending.remove(index);
                Future<Result> future = futures.remove(index);
                long deadline = deadlines.remove(index);
                long took = Math.max(0L, now - (deadline - SOURCE_TIMEOUT_MS));
                // Its attempt is about to be recorded — whichever outcome the branches below
                // reach — so the row stops reading "Still checking…" and shows the attempt.
                IN_FLIGHT.remove(source.id());

                if (!future.isDone()) {
                    future.cancel(true);
                    attempts.add(new LyricsSource.Attempt(source.id(), source.displayName(),
                            LyricsSource.Attempt.OUTCOME_TIMEOUT,
                            "no answer within " + SOURCE_TIMEOUT_MS + " ms", took, null));
                    anyFailure = true;
                    continue;
                }
                Result result;
                try {
                    result = future.get();
                } catch (Throwable e) {
                    result = null;
                }
                anythingAnswered = true;
                if (result == null) {
                    attempts.add(new LyricsSource.Attempt(source.id(), source.displayName(),
                            LyricsSource.Attempt.OUTCOME_TIMEOUT,
                            "no answer within " + SOURCE_TIMEOUT_MS + " ms", took, null));
                    anyFailure = true;
                    continue;
                }
                if (result.outcome != null && result.outcome.isUnavailable()) {
                    anyFailure = true;
                    attempts.add(new LyricsSource.Attempt(source.id(), source.displayName(),
                            LyricsSource.Attempt.OUTCOME_FAILED,
                            result.outcome.failure == null ? null : result.outcome.failure.describe(),
                            took, null));
                    continue;
                }
                if (!result.isHit()) {
                    attempts.add(new LyricsSource.Attempt(source.id(), source.displayName(),
                            LyricsSource.Attempt.OUTCOME_MISS, null, took, null));
                    continue;
                }
                hits.add(result);
                attempts.add(new LyricsSource.Attempt(source.id(), source.displayName(),
                        LyricsSource.Attempt.OUTCOME_HIT, null, took, result.syncType()));
                // The reference streams its resolution as answers land (RemoteLyricsSource's
                // onUpdate), so the panel fills with the first hit instead of staying empty until
                // the walk settles. Only a change of the answer itself is delivered; the final
                // lookup goes out below as it always did.
                if (progress != null) {
                    Collections.sort(hits, byQuality(sources));
                    Result top = hits.get(0);
                    // Nothing is shown while a better-placed source is still out. That is what makes
                    // the panel read like the app's: the lead (Spicy, normally) is asked first, and
                    // although its Spotify match can take several seconds, the answer shown is its
                    // own rather than a fallback's that a second later would be swapped away. It is
                    // also the rule the walk itself stops on, so "shown" and "settled" agree.
                    boolean waited = System.currentTimeMillis() - lookupStart >= SHOW_ANYWAY_MS;
                    if (!undisputed(top, sources, pending) && !waited) {
                        continue;
                    }
                    if (shownId != null && shownId.equals(top.source.id())) {
                        continue;
                    }
                    shownId = top.source.id();
                    deliver(progress, new Lookup(Lookup.FOUND, new ArrayList<>(hits),
                            new ArrayList<>(attempts), 0, query, true));
                }
                continue;
            }

            Result best = best(hits);
            if (settled(best, sources, pending)) {
                break;
            }
            // The lead holds the field on its own until it answers or the hold runs out, which is
            // also what happens when it was never asked at all (an unconfigured provider).
            if (!fannedOut) {
                boolean leadOut = !pending.isEmpty() && pending.get(0) == lead;
                if (!leadOut || now - leadStart >= LEAD_HOLD_MS) {
                    while (next < sources.size()) {
                        LyricsSource source = sources.get(next++);
                        if (!source.isConfigured()) {
                            attempts.add(new LyricsSource.Attempt(source.id(), source.displayName(),
                                    LyricsSource.Attempt.OUTCOME_DISABLED,
                                    source.configurationProblem(), 0L, null));
                            continue;
                        }
                        submit(source, query, futures, pending, deadlines);
                    }
                    fannedOut = true;
                    continue;
                }
            }
            if (pending.isEmpty()) {
                break;
            }
            sleepUntilNextDeadlineOrHold(deadlines, fannedOut ? Long.MAX_VALUE : leadStart + LEAD_HOLD_MS);
        }

        // Anything still out when the walk settled is cancelled, and said so in the diagnostics.
        for (int i = 0; i < pending.size(); i++) {
            futures.get(i).cancel(true);
            LyricsSource source = pending.get(i);
            IN_FLIGHT.remove(source.id());
            attempts.add(new LyricsSource.Attempt(source.id(), source.displayName(),
                    LyricsSource.Attempt.OUTCOME_SKIPPED,
                    hits.isEmpty() ? "cancelled" : "a better answer arrived first", 0L, null));
        }

        Collections.sort(hits, byQuality(sources));

        int state;
        if (hits.isEmpty()) {
            state = anyFailure || !anythingAnswered ? Lookup.UNAVAILABLE : Lookup.NOT_FOUND;
        } else {
            state = Lookup.FOUND;
        }
        boolean provisional = (state == Lookup.FOUND && anyFailure && hits.get(0).rank() < 3)
                || (state == Lookup.UNAVAILABLE);

        Lookup lookup = new Lookup(state, hits, attempts, hits.isEmpty() ? -1 : 0, query, provisional);
        logLookup(lookup);
        // A record with no hits that is not "there are no lyrics" can never be read back
        // (LyricsStore.read answers null for it), so it is not written: a failed lookup used to
        // leave one junk file behind on a phone with no disk to spare.
        boolean worthStoring = !hits.isEmpty() || state == Lookup.NOT_FOUND;
        if (worthStoring && (stale == null || beats(lookup, stale))) {
            store.write(query.key(), new LyricsStore.Entry(toStored(hits), attempts,
                    state == Lookup.NOT_FOUND, !provisional));
        }
        // The diagnostics ride run()'s gate, not here: a background re-ask that came back worse
        // or empty leaves MEMORY, last and debug describing the answer that is showing, so the
        // picker and the debug dialog stay coherent with the panel. The refresh's attempts are
        // still on record — logLookup put them in the LyricsLog stream above.
        return lookup;
    }

    private static void submit(LyricsSource source, LyricsSource.LyricsQuery query,
                               List<Future<Result>> futures, List<LyricsSource> pending,
                               List<Long> deadlines) {
        futures.add(POOL.submit(callable(source, query)));
        pending.add(source);
        deadlines.add(System.currentTimeMillis() + SOURCE_TIMEOUT_MS);
    }

    private static Callable<Result> callable(final LyricsSource source,
                                             final LyricsSource.LyricsQuery query) {
        return new Callable<Result>() {
            @Override
            public Result call() {
                try {
                    return new Result(source, source.fetch(query, SOURCE_TIMEOUT_MS));
                } catch (Throwable e) {
                    return new Result(source, LyricsSource.SourceResult.unavailable(
                            LyricsSource.Failure.NETWORK, e.getMessage(), true));
                }
            }
        };
    }

    private static int pollDone(List<Future<Result>> futures) {
        for (int i = 0; i < futures.size(); i++) {
            if (futures.get(i).isDone()) {
                return i;
            }
        }
        return -1;
    }

    private static int pollExpired(List<Long> deadlines, long now) {
        for (int i = 0; i < deadlines.size(); i++) {
            if (deadlines.get(i) <= now) {
                return i;
            }
        }
        return -1;
    }

    /** Sleeps until the next call could land, the hold ends, or the poll interval passes. */
    private static void sleepUntilNextDeadlineOrHold(List<Long> deadlines, long holdUntil) {
        long now = System.currentTimeMillis();
        long earliest = holdUntil;
        for (Long deadline : deadlines) {
            if (deadline < earliest) {
                earliest = deadline;
            }
        }
        long wait = earliest == Long.MAX_VALUE ? POLL_MS : Math.min(POLL_MS, Math.max(0L, earliest - now));
        if (wait <= 0L) {
            wait = 1L;
        }
        try {
            Thread.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    /**
     * The order answers are offered in: better timing first, the user's source order only as a
     * tiebreak. This is `select()` in RemoteLyricsSource.kt (:317, where a strict
     * `quality.rank > best.quality.rank` keeps the highest-placed source among equals). It has to
     * apply to cached lookups too: `fromStore` used to re-sort place-first, so reopening a track
     * silently undid the rule the live lookup had just applied — the "it gave me lrclib lyrics"
     * report came back after a restart for exactly that reason.
     */
    private static Comparator<Result> byQuality(final List<LyricsSource> sources) {
        return new Comparator<Result>() {
            @Override
            public int compare(Result a, Result b) {
                int byRank = b.rank() - a.rank();
                if (byRank != 0) {
                    return byRank;
                }
                int left = indexOf(sources, a.source);
                int right = indexOf(sources, b.source);
                return left == right ? 0 : (left < right ? -1 : 1);
            }
        };
    }

    /**
     * Where {@code source} sits in the reader's order, or {@code Integer.MAX_VALUE} when it is not
     * one of the enabled sources. A better place wins an equal-rank tie, which is the same rule
     * {@link #byQuality} sorts by, so the panel can let a Spicy answer take over from an equally
     * timed one that only arrived first.
     */
    static int placeOf(LyricsSource source) {
        if (source == null) {
            return Integer.MAX_VALUE;
        }
        return indexOf(LyricsSources.enabled(), source);
    }

    private static int indexOf(List<LyricsSource> sources, LyricsSource source) {
        for (int i = 0; i < sources.size(); i++) {
            if (sources.get(i).id().equals(source.id())) {
                return i;
            }
        }
        return sources.size();
    }

    /**
     * Whether nothing still out is ranked above the pick, so no better-placed answer can still land
     * and take the panel over. Used both to stop the walk and to decide what may be shown early.
     */
    private static boolean undisputed(Result top, List<LyricsSource> sources,
                                      List<LyricsSource> pending) {
        if (top == null) {
            return false;
        }
        int place = indexOf(sources, top.source);
        for (LyricsSource source : pending) {
            if (indexOf(sources, source) < place) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether nothing still out could replace the current pick: a word-synced answer is only
     * settled when every source ranked above it has answered.
     */
    private static boolean settled(Result best, List<LyricsSource> sources, List<LyricsSource> pending) {
        if (best == null || best.rank() < 3) {
            return false;
        }
        int place = indexOf(sources, best.source);
        for (LyricsSource source : pending) {
            if (indexOf(sources, source) < place) {
                return false;
            }
        }
        return true;
    }

    private static Result best(List<Result> hits) {
        Result best = null;
        for (Result result : hits) {
            if (best == null || result.rank() > best.rank()) {
                best = result;
            }
        }
        return best;
    }

    /**
     * Whether a cached answer may be served for the current pin: the pin is empty, or the pinned
     * source's own answer is in the lookup. A stored pick that lacks the pin's own answer does not
     * speak for it, so the pin is asked instead — that is what makes a sheet reopen on a pinned
     * song re-ask when the store holds only the cascade's pick. The pin never reorders: what a
     * cache serves is still the cascade's own ranking, and showing the pin's answer stays
     * {@code PlayerSheet.applyPinnedSource}'s business.
     */
    private static boolean pinServed(Lookup lookup) {
        String pinned = PlayerHook.pinnedLyricsSource();
        if (TextUtils.isEmpty(pinned)) {
            return true;
        }
        if (lookup == null) {
            return false;
        }
        for (Result result : lookup.ranked) {
            if (pinned.equals(result.source.id())) {
                return true;
            }
        }
        return false;
    }

    private static List<LyricsStore.StoredHit> toStored(List<Result> ranked) {
        ArrayList<LyricsStore.StoredHit> out = new ArrayList<>(ranked.size());
        for (Result result : ranked) {
            out.add(new LyricsStore.StoredHit(result.source.id(), result.source.displayName(),
                    result.outcome == null ? null : result.outcome.origin, result.document));
        }
        return out;
    }

    /**
     * A stored lookup as a live one. The sources it names are looked up in the current list, so a
     * source dropped from the build simply stops being offered.
     */
    private static Lookup fromStore(LyricsStore.Entry entry, LyricsSource.LyricsQuery query) {
        if (entry == null) {
            return null;
        }
        final List<LyricsSource> current = LyricsSources.enabled();
        ArrayList<Result> ranked = new ArrayList<>();
        for (LyricsStore.StoredHit hit : entry.hits) {
            for (LyricsSource source : current) {
                if (source.id().equals(hit.sourceId)) {
                    ranked.add(new Result(source,
                            LyricsSource.SourceResult.hit(hit.document, hit.origin)));
                    break;
                }
            }
        }
        if (ranked.isEmpty() && !entry.missing) {
            return null;
        }
        Collections.sort(ranked, byQuality(current));
        int state = ranked.isEmpty() ? Lookup.NOT_FOUND : Lookup.FOUND;
        return new Lookup(state, ranked, entry.attempts, ranked.isEmpty() ? -1 : 0, query,
                !entry.settled);
    }
}
