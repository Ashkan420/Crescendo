package crescendo.player;

import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The one door between the audio path and the background's beat reaction (Phase 105). The
 * analyzer rides the karaoke wrap: {@link KaraokeProcessor#queueInput} hands its pre-DSP
 * input here (a read-only copy — the mix before the karaoke's own removal DSP, and before the
 * host's silence-skip and sonic stages, the same tap position the reference app's
 * {@code RhythmTap} occupied), so no second AudioProcessor exists anywhere and the
 * one-processor-per-sink rule stands literally.
 *
 * <p>Gates, cheapest first: the mode (Off costs one volatile read), the listening flag (the
 * background view's loop lifecycle — nothing listens while the player is closed), and the
 * source being the current sink's processor (a crossfade's outgoing player stops feeding the
 * moment the fresh sink wraps, so the analyzer never sees two tracks interleaved and the old
 * player's terminal flush cannot wipe the new track's tempo history).
 *
 * <p>Every feed step degrades to "not fed this time" rather than throwing — the karaoke
 * wrap's own guard rule, because a throw out of {@code queueInput} errors the whole player
 * (the 1.12.147 lesson). A repeated failure self-disables the analysis with one Logs line;
 * the audio and the karaoke are untouched either way.
 *
 * <p>The reference tap read with a playback-clock target (+40 ms lookahead, a 300 ms merge
 * window, flags burned on read); ours drains every frame the analyzer has emitted, because
 * the analyzer's pending ring already delays emission to the audible moment and the caller
 * reads once per frame. Levels take the last emitted frame's values; transients max/OR over
 * everything emitted since the previous read — the reference's merge without the window.
 */
final class RhythmController implements RhythmAnalyzer.Listener {

    /** The Effects-group Background rhythm stops: 0 off, 1 the tempo orbit, 2 the pulse,
     * 3 the energy flow (Phase 141). */
    static final int MODE_OFF = 0;
    static final int MODE_SPEED = 1;
    static final int MODE_BRIGHTNESS = 2;
    static final int MODE_ENERGY = 3;

    /**
     * How many feed failures one session may spend before the analysis stands down for good —
     * a broken FFT or a corrupt analyzer would otherwise retry at 93 throws a second. One
     * Logs line marks it; a plugin reload re-arms (a fresh process, fresh statics).
     */
    private static final int FEED_FAILURE_LIMIT = 64;

    private static final String LOG_TAG = "Crescendo";

    /** The Effects-group stop; written by the UI thread through {@link #setMode}. */
    private static volatile int mode = MODE_OFF;

    /**
     * The tempo-follow checkbox (the walk's r2): the warp's base speed rides bpm/120 even
     * with the selector Off — which means the analyzer must still be fed when only this
     * wants data, and the feed's gate below keeps that door open.
     */
    private static volatile boolean speedFollowsBpm;

    /**
     * Whether anyone wants frames — the background view's frame loop, on while the field
     * animates on screen. The mode gate lives in {@link #feed} itself, so a settings flip
     * needs no round trip through the view.
     */
    private static volatile boolean listening;

    /** The session's playback speed, for the bpm correction (see {@link #read}); UI-thread writes. */
    private static volatile float playbackSpeed = 1f;

    /**
     * The analyzer, created on the first fed buffer and re-created after every flush or
     * clear — the reference tap's {@code analyzerReady} pattern (its flush re-primed from the
     * next buffer, tempo included). Null until then; all uses re-check.
     */
    private static volatile RhythmAnalyzer analyzer;

    /** Has the analysis stood down over repeated failures (one Logs line, then silence)? */
    private static boolean disabled;

    private static int failures;

    /**
     * Samples fed since the analyzer's last (re)prime — the playback thread's own clock, the
     * buffer timestamps the reference tap derived from the sink's media time. Under the class
     * lock with the analyzer and the scratch: only the current sink's playback thread feeds,
     * but the lock makes a crossfade handover between two threads safe by construction.
     */
    private static long fedFrames;

    /** The downmix scratch, grow-only, under the same lock as {@link #fedFrames}. */
    private static float[] scratch = new float[0];

    /** The state lock: the listener writes (playback thread), the UI's read drains. */
    private static final Object lock = new Object();

    // The latest emitted frame's levels (RT:242-247 overwrite-per-pop, collapsed to "last").
    private static float stBass;
    private static float stMid;
    private static float stHigh;
    private static float stEnergy;
    private static float stIntensity = 0.5f;
    /** Volatile: {@link #barBpmFactor} reads it on the UI thread without taking the lock. */
    private static volatile float stBpm;
    /**
     * Sticky: true from the analyzer's first emitted frame until the next track's wipe. The
     * Energy stop's flow fallback (Phase 141) keys on it — the other levels read their last
     * values across a track change (stale by design, the tempo's own warm-up), but the flow
     * clock must start every track from its fallback, not from the previous song's loudness.
     */
    private static boolean stFrames;
    // Transients accumulated since the last read (RT:248-256's merge, without the window).
    private static float accBeat;
    private static float accHat;
    private static boolean accDownbeat;
    private static boolean accDrop;
    private static int accPhrases;

    // --- The Energy stop's loudness mapping (Phase 141's percentile fix) ------------------------
    //
    // The probe build proved the analyzer's own Frame.energy unusable for the flow: its
    // normalize(3, …) is a peak normalizer decaying ~9%/s, so a loud hit SPIKES the peak and
    // energy dips, while any sustained passage's peak melts down to meet it and energy
    // saturates towards 1 — inverted transients, no verse/chorus span. The fix is upstream's
    // own shape (BackgroundMotionTuning): keep the track's raw loudness (the analyzer now
    // publishes dB per frame) and map each moment against the track's own percentiles, so a
    // chorus reads ~1 for as long as it lasts and a verse ~0. Uniform-time sampling IS
    // upstream's duration weighting (every moment counts once).

    /** Percentiles of the track's loudness-so-far that map to energy 0 and 1. */
    private static final float LOUD_PERCENTILE_LOW = 0.1f;
    private static final float LOUD_PERCENTILE_HIGH = 0.95f;
    /** Narrowest loudness window used for the mapping, so a flat track's jitter stays noise (dB). */
    private static final float LOUD_MIN_RANGE_DB = 6f;
    /** Samples before the distribution is trusted; until then the flow sits at the seed. */
    private static final int LOUD_MIN_SAMPLES = 16;
    /** Samples before a track's window is worth caching for its replays (~10 s of audio). */
    private static final int LOUD_CACHE_MIN_SAMPLES = 120;
    /** History decimation: one sample every N analyzer frames (~93 fps → ~12 Hz, uniform in time). */
    private static final int LOUD_SAMPLE_EVERY = 8;
    /** The mapping's stand-in until the distribution exists — the flow seed's own value. */
    private static final float LOUD_NEUTRAL = 0.35f;

    /** The track's raw loudness so far, dB, grow-only, under {@link #lock}. */
    private static float[] loudHistory = new float[512];
    private static int loudCount;
    private static int loudSampleSkip;
    private static float[] loudScratch = new float[512];
    /** Valid once a recompute ran on this track's history; guards the per-frame mapping. */
    private static boolean loudWindowValid;
    private static float stQuietDb;
    private static float stLoudDb;
    /** The current moment mapped through the track's own window, 0..1 — the flow's target. */
    private static float stTrackEnergy = LOUD_NEUTRAL;
    private static long loudLastRecomputeUs = Long.MIN_VALUE / 2;

    /**
     * The per-song converged loudness windows (Phase 141 walk r6): a replay starts from the
     * song's learned window instead of re-learning from scratch — the r5 walk's start jumped
     * because every pass re-learned the song (the reader's own "is the map not cached?"),
     * and upstream's whole-track analysis is cached per track by construction. Session RAM,
     * LRU-capped; each entry is {quietDb, loudDb}, and a window only ever WIDENS across
     * passes (the recompute unions with the cached one), so a partial listen can never
     * shrink what a full pass learned.
     */
    private static final Map<String, float[]> LOUD_WINDOWS =
            new LinkedHashMap<String, float[]>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > 12;
                }
            };

    /** The key of the track the current window belongs to (null: no cache involvement). */
    private static String loudKey;

    // --- The Spotify document (Phase 86) ---------------------------------------------------------

    /**
     * The installed AudioAnalysis document, when the current track has one: the Energy stop
     * reads its exact whole-track envelope at position + lead (no learning window, the 0.6 s
     * lead finally portable), State.bpm reads Spotify's own tempo, and the live percentile
     * mapping above merely idles — its frames keep flowing, its answer only serves the flow
     * when no document is installed (Part D's one {@code if}). Written on the UI thread
     * through {@link #setAnalysis} (from the background view's keyed install — the fetch's
     * artKey guard has already matched), cleared per track in {@link #clearForNewTrack}, the
     * same boundary that wipes the analyzer, so a document never outlives its song. Volatile:
     * {@link #barBpmFactor} reads it from draw paths.
     */
    private static volatile SpotifyAnalysis analysis;

    /**
     * How far ahead of the position the document's envelope is read (BackgroundMotion.kt:40's
     * ENERGY_LEAD — the constant Phase 141 recorded as unportable live; the document makes it
     * portable for the first time, so the swell lands on the change, not ~3 s after it).
     */
    private static final float DOCUMENT_ENERGY_LEAD = 0.6f;

    /** The keyed install (Part C): the background view's artKey guard has already matched. */
    static void setAnalysis(SpotifyAnalysis document) {
        analysis = document;
    }

    private RhythmController() {
    }

    /** The UI thread's write, from the bridge setter; also what a fresh default load re-asserts. */
    static void setMode(int next) {
        mode = next == MODE_SPEED || next == MODE_BRIGHTNESS || next == MODE_ENERGY
                ? next : MODE_OFF;
    }

    /** The UI thread's write, from the checkbox bridge; also what {@code start()} seeds. */
    static void setSpeedFollowsBpm(boolean on) {
        speedFollowsBpm = on;
    }

    /** The background view's loop lifecycle: true only while the field animates on screen. */
    static void setListening(boolean value) {
        listening = value;
    }

    /** The session's playback speed, from the sheet's {@code updateSpeed} — the bpm correction. */
    static void setPlaybackSpeed(float speed) {
        playbackSpeed = Math.max(0.1f, speed);
    }

    /**
     * The wavy bar's tempo factor (Phase 102's deferred hook): the audible tempo normalized to
     * 120 BPM and clamped to half–double, 1.0 while nothing is published — the bar's wave
     * reads exactly like today until the analyzer locks, then rides the song's beat. With a
     * document installed the tempo is Spotify's own from the document's first frame (Phase 86
     * Part E): no octave hunt, no warm-up — this method reads the raw analyzer bpm, not
     * State.bpm, so the document needs its own check here.
     */
    static float barBpmFactor() {
        SpotifyAnalysis document = analysis;
        float bpm = document != null ? document.tempo : stBpm;
        if (bpm <= 0.0f) {
            return 1.0f;
        }
        float audible = bpm * playbackSpeed;
        return Math.max(0.5f, Math.min(2.0f, audible / 120.0f));
    }

    /**
     * The feed, from {@link KaraokeProcessor#queueInput}'s top — the pre-DSP input, never
     * consumed (the downmix reads through a duplicate with absolute gets, the reference tap's
     * shape). Returns without touching anything unless every gate stands and the encoding is
     * one the analyzer parses.
     */
    static void feed(KaraokeProcessor source, ByteBuffer input, int channels, int encoding,
                     int sampleRate) {
        if ((mode == MODE_OFF && !speedFollowsBpm) || !listening || disabled
                || !KaraokeController.isCurrent(source)) {
            return;
        }
        int bytesPerFrame;
        if (encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            bytesPerFrame = 4;                                      // RT:151 — float
        } else if (encoding == android.media.AudioFormat.ENCODING_PCM_16BIT) {
            bytesPerFrame = 2;                                      // RT:155 — 16-bit
        } else {
            return;                                                 // RT:156 — unknown encodings skip
        }
        if (channels <= 0 || sampleRate <= 0 || input.remaining() <= 0) {
            return;
        }
        synchronized (RhythmController.class) {
            if (disabled) {
                return;
            }
            try {
                RhythmAnalyzer ready = analyzer;
                if (ready == null) {
                    ready = new RhythmAnalyzer(new RhythmController());
                    ready.reset(sampleRate);
                    analyzer = ready;
                    fedFrames = 0;
                } else if (ready.getRate() != sampleRate) {
                    // A format change is a new stream: full reset, tempo included (the rare
                    // case — a rate change within one song's pipeline does not happen).
                    ready.reset(sampleRate);
                    fedFrames = 0;
                }
                int frames = input.remaining() / (channels * bytesPerFrame);
                if (scratch.length < frames) {
                    scratch = new float[Math.max(frames, 2048)];
                }
                ByteBuffer ordered = input.duplicate().order(ByteOrder.nativeOrder());  // RT:174
                int base = ordered.position();
                float divide = 1.0f / channels;                     // RT:179 — channel average
                for (int i = 0; i < frames; i++) {
                    float sum = 0.0f;
                    for (int channel = 0; channel < channels; channel++) {
                        int offset = base + (((channels * i) + channel) * bytesPerFrame);   // RT:186
                        sum += bytesPerFrame == 2
                                ? ordered.getShort(offset) / 32768.0f
                                : ordered.getFloat(offset);
                    }
                    scratch[i] = sum * divide;
                }
                ready.process(scratch, frames, (fedFrames * 1000000) / ((long) sampleRate));
                fedFrames += frames;
            } catch (Throwable t) {
                failures++;
                if (failures >= FEED_FAILURE_LIMIT) {
                    disabled = true;
                    analyzer = null;
                    LyricsLog.warn("rhythm", "feed failed " + failures + "x - analysis disabled (" + t + ")");
                } else if (failures == 1) {
                    LyricsLog.warn("rhythm", "feed failed once - " + t);
                }
            }
        }
    }

    /**
     * A pipeline flush on the current sink — a seek, or the track's own reconfiguration. The
     * analyzer soft-resets (RT:122's clear, minus the tempo: the reference's own flush wiped
     * everything, and the walk's r3 harness showed what that costs — a replayed 2 s clip
     * emitted nothing at all, 5/5, because a fresh analyzer warms up for seconds before its
     * first beat; the soft reset keeps the song's bpm so the tracker re-locks on the first
     * kick). A crossfade's outgoing player flushes too, but it stopped being current when
     * the fresh sink wrapped, so it cannot touch the new track's history.
     */
    static void onFlush(KaraokeProcessor source) {
        if (!KaraokeController.isCurrent(source)) {
            return;
        }
        synchronized (RhythmController.class) {
            RhythmAnalyzer ready = analyzer;
            if (ready != null) {
                ready.softReset();
            }
            fedFrames = 0;
        }
        clearAccumulated();
    }

    /** The per-song reset, from the same PlayerHook site that clears the karaoke, carrying
     * the track's key for the loudness-window handover: the outgoing window is cached under
     * its song (once enough of it played to be a distribution at all), the incoming song
     * seeds from its own cached window when one exists. */
    static void clearForNewTrack(String key) {
        synchronized (RhythmController.class) {
            analyzer = null;
            fedFrames = 0;
            // The document dies with its track too (Phase 86 Part C): the install is keyed by
            // the background view's artKey guard, so without this a previous song's document
            // would serve a track that never resolved one. The next track's fetch (or its
            // bind consult) re-seats it.
            analysis = null;
        }
        // The frame flag dies with the track, under the state lock beside its writer — but
        // NOT inside clearAccumulated(): a seek flushes too, and the flow clock must not
        // fall back to its no-analysis rate on every seek. The loudness history dies with
        // the track (a seek keeps it); the WINDOW hands over per song (walk r6).
        synchronized (lock) {
            boolean hadWindow = loudWindowValid && loudCount >= LOUD_CACHE_MIN_SAMPLES;
            float oldQuiet = stQuietDb;
            float oldLoud = stLoudDb;
            String oldKey = loudKey;
            stFrames = false;
            loudCount = 0;
            loudSampleSkip = 0;
            stTrackEnergy = LOUD_NEUTRAL;
            loudLastRecomputeUs = Long.MIN_VALUE / 2;
            if (oldKey != null && hadWindow) {
                LOUD_WINDOWS.put(oldKey, new float[]{oldQuiet, oldLoud});
            }
            loudKey = key;
            float[] seeded = key == null ? null : LOUD_WINDOWS.get(key);
            loudWindowValid = seeded != null;
            if (seeded != null) {
                stQuietDb = seeded[0];
                stLoudDb = seeded[1];
            }
        }
        clearAccumulated();
    }

    private static void clearAccumulated() {
        synchronized (lock) {
            accBeat = 0.0f;
            accHat = 0.0f;
            accDownbeat = false;
            accDrop = false;
            accPhrases = 0;
        }
    }

    /** The consumer's per-frame snapshot — levels, the speed-corrected bpm, and the transients. */
    static final class State {
        public float bass;
        public float mid;
        public float high;
        public float energy;
        public float intensity = 0.5f;
        public float bpm;
        public float beat;
        public float hat;
        public boolean downbeat;
        public boolean drop;
        public int phrases;
        /** True when the Brightness stop owns the modulation (Speed keeps today's clock). */
        public boolean brightnessMode;
        /** True when the Energy stop owns the clock (the flow rides the loudness envelope). */
        public boolean energyMode;
        /** True from the analyzer's first frame of THIS track — the flow fallback keys on it. */
        public boolean framesEmitted;
        /**
         * The current moment's energy, 0..1 — the Energy flow's target. With a document
         * installed ({@link #documentDriven}) this is the document's exact envelope read at
         * position + lead (Phase 86); without one it is the live percentile mapping (the seed
         * until the track's distribution exists, 0 in silence). The normalized {@link #energy}
         * stays the Brightness swell's and the beat machinery's feed; this is the signal the
         * peak-normalizer collapse disqualified.
         */
        public float trackEnergy;
        /**
         * True while the installed Spotify document drives the flow (Phase 86 Part D): the
         * attack runs the document's 1.1 s (its envelope is pre-smoothed at segment scale)
         * instead of the live fallback's 3.0 s, and the Energy arm's RATE_UNANALYZED fallback
         * no longer gates — the pre-fetch window is the fallback's, not the document's.
         */
        public boolean documentDriven;
        /** True when a selector stop is picked and the beat reactions may show at all. */
        public boolean effectsOn;
        /** The tempo-follow checkbox: the base speed rides bpm/120 whatever the selector says. */
        public boolean speedFollowsBpm;
    }

    /**
     * Drains the accumulated frames into {@code out} and burns the transients (RT's read).
     * {@code positionSeconds} is the frame loop's extrapolated playback position (Phase 86
     * Part C): with a document installed the Energy flow reads the document's exact envelope
     * at position + lead, and the bpm is Spotify's own — the live percentile mapping and the
     * hunted bpm serve the flow only while no document is installed.
     */
    static void read(State out, float positionSeconds) {
        synchronized (lock) {
            out.bass = stBass;
            out.mid = stMid;
            out.high = stHigh;
            out.energy = stEnergy;
            out.intensity = stIntensity;
            out.beat = accBeat;
            out.hat = accHat;
            out.downbeat = accDownbeat;
            out.drop = accDrop;
            out.phrases = accPhrases;
            out.brightnessMode = mode == MODE_BRIGHTNESS;
            out.energyMode = mode == MODE_ENERGY;
            out.framesEmitted = stFrames;
            out.effectsOn = mode != MODE_OFF;
            out.speedFollowsBpm = speedFollowsBpm;
            SpotifyAnalysis document = analysis;
            if (document != null) {
                // The document's exact envelope (Phase 86 Part C): the whole track is known,
                // so the intro needs no learning window and the 0.6 s lead lands the swell on
                // the change. Called only from the UI thread's frame loop, so the envelope
                // cursors inside the document are single-threaded.
                out.trackEnergy = document.energyAt(positionSeconds + DOCUMENT_ENERGY_LEAD);
                out.documentDriven = true;
                // The exact tempo (Part E) — Spotify's own, with the playback-speed correction
                // the live read applies (RT:246's own rule: the analyzer hears pre-sonic
                // audio, so its bpm is corrected; the document's tempo is the track's).
                out.bpm = document.tempo * playbackSpeed;
            } else {
                out.trackEnergy = stTrackEnergy;
                out.documentDriven = false;
                // RT:246 — the analyzer hears pre-sonic audio (our processor precedes the
                // chain's sonic in the pipeline, byte-verified), so bpm is corrected by the
                // playback speed exactly like the reference tap corrected its own
                // pre-sonic measurement.
                out.bpm = stBpm * playbackSpeed;
            }
            accBeat = 0.0f;
            accHat = 0.0f;
            accDownbeat = false;
            accDrop = false;
            accPhrases = 0;
        }
    }

    /** The analyzer's callback, on the feeding playback thread; the frame is reused, so copy. */
    @Override
    public void onFrame(RhythmAnalyzer.Frame frame) {
        try {
            synchronized (lock) {
                stFrames = true;
                stBass = frame.bass;
                stMid = frame.mid;
                stHigh = frame.high;
                stEnergy = frame.energy;
                stIntensity = frame.intensity;
                stBpm = frame.bpm;
                accBeat = Math.max(accBeat, frame.beat);
                accHat = Math.max(accHat, frame.hat);
                accDownbeat |= frame.downbeat;
                accDrop |= frame.drop;
                if (frame.phrase) {
                    accPhrases++;
                }
                sampleLoudness(frame);
            }
        } catch (Throwable ignored) {
            // The listener must never break the feeding thread's buffer loop.
        }
    }

    /**
     * The percentile feed (Phase 141's fix): decimate the frame's raw dB into the track's
     * history, recompute the quiet/loud window about once a second, and map the moment
     * through it. Silence samples nothing and maps to the floor — a break in the song slows
     * the flow towards the quiet stop, which is the read the stop exists for.
     */
    private static void sampleLoudness(RhythmAnalyzer.Frame frame) {
        if (frame.loudnessDb == Float.NEGATIVE_INFINITY) {
            stTrackEnergy = 0f;
            return;
        }
        if (++loudSampleSkip >= LOUD_SAMPLE_EVERY) {
            loudSampleSkip = 0;
            if (loudCount == loudHistory.length) {
                float[] grown = new float[loudCount * 2];
                System.arraycopy(loudHistory, 0, grown, 0, loudCount);
                loudHistory = grown;
            }
            loudHistory[loudCount++] = frame.loudnessDb;
        }
        if (loudLastRecomputeUs == Long.MIN_VALUE / 2) {
            loudLastRecomputeUs = frame.timeUs;
        } else if (frame.timeUs - loudLastRecomputeUs >= 1000000L) {
            loudLastRecomputeUs = frame.timeUs;
            recomputeLoudnessWindow();
        }
        stTrackEnergy = loudWindowValid
                ? Math.max(0f, Math.min(1f,
                        (frame.loudnessDb - stQuietDb) / (stLoudDb - stQuietDb)))
                : LOUD_NEUTRAL;
    }

    /**
     * Upstream's TrackMotion init, over the history so far instead of the whole song
     * (upstream analyses offline; ours is the track up to now, which converges within a
     * chorus): the 10th/95th percentiles, then the min-window re-centered around their mid,
     * so a flat track's spread never turns jitter into motion.
     */
    private static void recomputeLoudnessWindow() {
        int count = loudCount;
        if (count < LOUD_MIN_SAMPLES) {
            return;
        }
        if (loudScratch.length < count) {
            loudScratch = new float[count];
        }
        System.arraycopy(loudHistory, 0, loudScratch, 0, count);
        Arrays.sort(loudScratch, 0, count);
        float low = loudScratch[(int) (LOUD_PERCENTILE_LOW * (count - 1))];
        float high = loudScratch[(int) (LOUD_PERCENTILE_HIGH * (count - 1))];
        float mid = (low + high) * 0.5f;
        float half = Math.max(high - low, LOUD_MIN_RANGE_DB) * 0.5f;
        float newQuiet = mid - half;
        float newLoud = mid + half;
        // A cached window only ever widens (walk r6): the seed is the song's learned
        // distribution, and a pass that never reached the song's extremes must not shrink
        // it. The reader's cache-poisoning worry cuts the other way — the SCALE is the
        // stable part being cached, never the moment-to-moment values; the jumps were the
        // flow's word response, damped at the flow itself.
        if (loudKey != null) {
            float[] cached = LOUD_WINDOWS.get(loudKey);
            if (cached != null) {
                newQuiet = Math.min(newQuiet, cached[0]);
                newLoud = Math.max(newLoud, cached[1]);
            }
        }
        stQuietDb = newQuiet;
        stLoudDb = newLoud;
        loudWindowValid = true;
    }
}
