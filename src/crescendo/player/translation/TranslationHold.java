package crescendo.player.translation;

import crescendo.player.LyricsDocument;
import crescendo.player.PlayerConfig;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The session hold (Phase 133): the last translated answer per track, kept so the same song's
 * sheet round trip — down-arrow to the mini player, back up — comes back already translated.
 * The rows swap in before the view is ever handed a document: no engine pass, no disk-cache
 * read, no JSON parse, no "Translating…" note. Session-only on purpose: it dies with the
 * process, and the engine's disk cache stays the cold path after an app restart (fast, no
 * network).
 *
 * <p>The hold carries the translated CONTENT only. The per-song toggle's clear-on-track-change
 * rule (Phase 73) and the per-song override's close/reopen survival (Phase 81) are untouched —
 * this is not a settings store. A track's entry serves only when the arriving document hashes
 * to the same text the pass translated (the engine's own {@code documentKey} on both sides — a
 * re-fetch that returned different lines falls through to the normal path) and the translation
 * target and provider are still the ones the rows were made for — a provider switch re-asks,
 * it never replays the old provider's rows. Any doubt answers null and the normal path
 * runs; the hold is a fast path, never a new way to show a wrong answer.
 */
public final class TranslationHold {

    /**
     * One track's recorded answer: the document hash, the target, the provider that made the
     * rows, and the rows themselves. Named Held rather than Entry — an anonymous LinkedHashMap
     * subclass inherits Map.Entry into scope, and that inherited name shadows a nested Entry
     * here, breaking the override below.
     */
    private static final class Held {
        final String documentHash;
        final String target;
        final String provider;
        final String[] perLine;

        Held(String documentHash, String target, String provider, String[] perLine) {
            this.documentHash = documentHash;
            this.target = target;
            this.provider = provider;
            this.perLine = perLine;
        }
    }

    /** Access-order LRU, cap 12 — the practical song count for one sitting. */
    private static final int CAP = 12;
    private static final LinkedHashMap<String, Held> HOLD =
            new LinkedHashMap<String, Held>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Held> eldest) {
                    return size() > CAP;
                }
            };

    private TranslationHold() {
    }

    /**
     * Records a pass's answer for this track. An all-null row set — the song is already in the
     * target language — is deliberately not held: the engine's disk cache answers those warm and
     * network-free on the next arrival, and that pass's postcondition (the panel stays as it
     * is) has no rows to replay. The origin is who actually made the rows (the delivery carries
     * it — a fallback's rows are Google's even when Gemini was asked), because a provider
     * switch must re-ask: a held Google answer never serves a Gemini ask (the reader's own
     * rule — Gemini is retried every arrival). A null origin stores nothing.
     */
    public static void put(String trackKey, LyricsDocument document, String origin, String[] perLine) {
        if (trackKey == null || document == null || origin == null
                || perLine == null || perLine.length == 0) {
            return;
        }
        boolean any = false;
        for (String line : perLine) {
            if (line != null) {
                any = true;
                break;
            }
        }
        if (!any) {
            return;
        }
        try {
            synchronized (HOLD) {
                HOLD.put(trackKey, new Held(TranslationEngine.documentKey(document),
                        PlayerConfig.getTranslationTarget(), origin, perLine.clone()));
            }
        } catch (Throwable ignored) {
            // The hold is a fast path only — a failure here just means the normal path runs.
        }
    }

    /**
     * The recorded rows for this track, but only when the arriving document is the same text the
     * pass translated, the target and the provider are unchanged, and the rows cover the
     * document's lines. Any doubt answers null — the engine pass (disk cache first) runs instead.
     */
    public static String[] get(String trackKey, LyricsDocument document) {
        if (trackKey == null || document == null) {
            return null;
        }
        try {
            synchronized (HOLD) {
                Held entry = HOLD.get(trackKey);
                if (entry == null || entry.perLine.length < document.lines.size()) {
                    return null;
                }
                if (!PlayerConfig.getTranslationTarget().equals(entry.target)) {
                    // The rows are in another language now — a stale answer, not a warm one.
                    return null;
                }
                if (!PlayerConfig.getTranslationProvider().equals(entry.provider)) {
                    // The reader picked another provider: it must be asked, not replayed over.
                    return null;
                }
                if (!TranslationEngine.documentKey(document).equals(entry.documentHash)) {
                    // The source returned different lines than the pass translated.
                    return null;
                }
                return entry.perLine;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The Clear-translation-cache row's wipe — the hold is a stored translation like the rest. */
    public static int clear() {
        synchronized (HOLD) {
            int held = HOLD.size();
            HOLD.clear();
            return held;
        }
    }
}
