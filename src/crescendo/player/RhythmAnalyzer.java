package crescendo.player;

import java.util.Arrays;

import org.telegram.messenger.FourierTransform;

/**
 * The 13.1.1 player's beat detection, ported whole from {@code com.exteragram.messenger.player.
 * rhythm.RhythmAnalyzer} (cited as RA throughout — every constant carries the line it came
 * from, per the porting rule). 24 log bands over a 2048-sample Hann window at hop 512, a
 * spectral-flux onset envelope with both pickers, autocorrelation tempo with the 120-BPM
 * prior, a beat grid with a 4-position downbeat bar, phrase and drop detection, the intensity
 * mix, and a pending ring that emits each frame {@code delay} frames late so the beat flags
 * land at the audible moment rather than the analysis one.
 *
 * <p>Two deliberate departures from RA, both recorded in Phase 105's plan:
 * <ul>
 * <li>The FFT is the host's own {@link FourierTransform.FFT} (RA:86 verbatim, constructed at
 * 48000 — {@code getBand(i)} only reads the spectrum, so any session rate works; the band
 * edges below are index-ratio based on the real rate). Probed through {@code RhythmController}:
 * if a future host drops the class, rhythm disables itself rather than crashing the audio.</li>
 * <li>Our feed has no media timestamps ({@code AudioProcessor.queueInput} carries none —
 * the tap the reference rode did), so the {@code ptsUs} the caller passes is a sample-count
 * clock, and RA's use of it (RA:259's frame-centre math) is untouched. Nothing inside this
 * class reads wall-clock time, so the clock's origin is free.</li>
 * </ul>
 *
 * <p>Threading: every method here runs on the feeding player's playback thread. The consumer
 * side is {@link RhythmController}, which takes the emitted frames through the listener and
 * snapshots them for the UI under its own lock.
 */
final class RhythmAnalyzer {

    /** RA:9 — the lookahead the pickers work ahead of the emit point by. */
    private static final int LOOKAHEAD = 4;

    /** RA:10 — a candidate at one of these ratios of the current tempo needs 4 matches, not 2. */
    private static final float[] RELATED_TEMPO_RATIOS = {2.0f, 0.5f, 1.5f, 0.6666667f};

    /** One analyzed frame, the listener's payload (RA:95-108). */
    static final class Frame {
        float bass;
        float beat;
        float bpm;
        boolean downbeat;
        boolean drop;
        float energy;
        float hat;
        float high;
        float intensity;
        float loudnessDb;
        float mid;
        boolean phrase;
        long timeUs;
    }

    interface Listener {
        void onFrame(Frame frame);
    }

    private final float[] autocorrelation = new float[1024];        // RA:11
    private final float[] barScores = new float[4];                 // RA:12
    private int beatWindowMax;                                      // RA:13
    private float bpm;                                              // RA:14
    private float brightness;                                       // RA:15
    private float candidateBpm;                                     // RA:16
    private int candidateCount;                                     // RA:17
    private final float[] centered = new float[1024];               // RA:18
    private final float[] column = new float[256];                  // RA:19
    private float confidence;                                       // RA:20
    private final float[] currentChroma = new float[24];            // RA:21
    private int delay;                                              // RA:22
    private int downbeatCount;                                      // RA:23
    private int eventCount;                                         // RA:24
    private final long[] eventFrame = new long[128];                // RA:25
    private int eventHead;                                          // RA:26
    private final float[] eventWeight = new float[128];             // RA:27
    private float fastEnergy;                                       // RA:28
    private int filled;                                             // RA:29
    private float fps;                                              // RA:30
    private long frame;                                             // RA:31
    private long grid;                                              // RA:32
    private float gridBpm;                                          // RA:33
    private int gridFrameCount;                                     // RA:34
    private final long[] gridFrames = new long[2];                  // RA:35
    private float harmonicPeak;                                     // RA:36
    private boolean hasPreviousChroma;                              // RA:37
    private final float[] hatNovelty = new float[1024];             // RA:38
    private float hatPeak;                                          // RA:39
    private final float[] hatRaw = new float[1024];                 // RA:40
    private final float[] intensityHistory = new float[1024];       // RA:41
    private long lastDropFrame;                                     // RA:42
    private long lastHatFrame;                                      // RA:43
    private long lastOnsetFrame;                                    // RA:44
    private int lastPhraseDownbeat;                                 // RA:45
    private float lastPhraseIntensity;                              // RA:46
    private long lastTempoFrame;                                    // RA:47
    private final float[] levelPeaks = new float[4];                // RA:48
    private final Listener listener;                                // RA:49
    private boolean locked;                                         // RA:50
    private final float[] lowNovelty = new float[1024];             // RA:51
    private float lowNoveltyPeak;                                   // RA:52
    private int misses;                                             // RA:53
    private double nextBeat;                                        // RA:54
    private final float[] novelty = new float[1024];                // RA:55
    private float noveltyPeak;                                      // RA:56
    private int onsetCount;                                         // RA:57
    private final long[] onsetFrame = new long[16];                 // RA:58
    private int onsetHead;                                          // RA:59
    private final float[] onsetStrength = new float[16];            // RA:60
    private final Frame output = new Frame();                       // RA:61
    private final float[][] pastLevels = new float[2][24];          // RA:62
    private final float[] pendingBeat = new float[64];              // RA:63
    private final boolean[] pendingDownbeat = new boolean[64];      // RA:64
    private final boolean[] pendingDrop = new boolean[64];          // RA:65
    private final float[] pendingHat = new float[64];               // RA:66
    private final float[] pendingIntensity = new float[64];         // RA:67
    /**
     * The RAW loudness ring (Phase 141's percentile fix): the slew-limited dB follower's
     * value, un-normalized — the Energy stop's history wants the track's true loudness
     * distribution, which the peak-decay {@code normalize(3, …)} collapses. Silence carries
     * negative infinity so the consumer can skip it from the history and map the moment to
     * the quiet floor; reset() pre-fills the ring with it so the first emitted frames carry
     * no phantom 0 dB.
     */
    private final float[] pendingLoudness = new float[64];
    private final float[][] pendingLevels = new float[4][64];       // RA:68
    private final boolean[] pendingPhrase = new boolean[64];        // RA:69
    private final long[] pendingTime = new long[64];                // RA:70
    private int phaseDisagreements;                                 // RA:71
    private int position;                                           // RA:72
    private final float[] previousChroma = new float[24];           // RA:73
    private float rangeHigh;                                        // RA:74
    private float rangeLow;                                         // RA:75
    private final float[] rawNovelty = new float[1024];             // RA:76
    private float referenceEnergy;                                  // RA:77
    private int sampleRate;                                         // RA:78
    private float shortEnergy;                                      // RA:79

    /** The loudness follower's slew limits (Phase 141 walk r4), dB per second: sections move
     * at a bounded rate — a chorus's sustained step swells over ~2-3 s, a verse boundary
     * lands in ~1.7 s (falls run twice the rise: the walk r2 reader felt the slow-downs
     * later than the speed-ups) — while a transient (an s-sound, a tad-louder syllable, a
     * phrase gap) can climb only ~2 dB before it is gone. */
    private static final float LOUD_RISE_DB_PER_S = 6f;
    private static final float LOUD_FALL_DB_PER_S = 12f;

    /** The loudness sample's slew-limited follower, dB; primed from the first frame's rms
     * (updateSections' frame-0 block), frozen in silence, reset to the floor. */
    private float loudnessDbFollower = -80.0f;
    private int sinceHop;                                           // RA:80
    private float slowEnergy;                                       // RA:81
    private final double[] tempoScores = new double[1024];          // RA:82
    private final float[] window = new float[2048];                 // RA:83
    private final float[] samples = new float[2048];                // RA:84
    private final float[] frameSamples = new float[2048];           // RA:85

    /**
     * RA:86 verbatim — 48000 fixed. The FFT's rate parameter feeds only its freq↔index
     * helpers, which nothing here calls; {@code getBand(i)} reads the spectrum, and the band
     * edges are computed from the session's real rate in {@link #reset}.
     */
    private final FourierTransform.FFT fft = new FourierTransform.FFT(2048, 48000.0f);

    private final int[] bandFrom = new int[24];                     // RA:87
    private final int[] bandTo = new int[24];                       // RA:88
    private final float[] bandWeight = new float[24];               // RA:89
    private final int[] bandKind = new int[24];                     // RA:90
    private final boolean[] bandHat = new boolean[24];              // RA:91
    private final float[] bandHistory = new float[24576];           // RA:92 — 1024 frames × 24 bands
    private final float[] bandLevel = new float[24];                // RA:93

    RhythmAnalyzer(Listener listener) {
        this.listener = listener;
        for (int i = 0; i < 2048; i++) {
            // RA:151 — the Hann window, 0.5 − 0.5·cos(2πi/2047).
            window[i] = (float) (0.5d - (Math.cos(((double) i) * 6.283185307179586d / 2047.0d) * 0.5d));
        }
        reset(0);
    }

    /** RA:156-232. A real rate arms the bands and the timing; 0 leaves the analyzer inert. */
    void reset(int rate) {
        sampleRate = rate;
        fps = rate > 0 ? rate / 512.0f : 0.0f;                      // RA:158 — hop 512
        sinceHop = 0;
        filled = 0;
        position = 0;
        frame = 0L;
        harmonicPeak = 1.0E-4f;
        hatPeak = 1.0E-4f;
        lowNoveltyPeak = 1.0E-4f;
        noveltyPeak = 1.0E-4f;
        Arrays.fill(levelPeaks, 1.0E-4f);
        for (float[] levels : pastLevels) {
            Arrays.fill(levels, 0.0f);
        }
        Arrays.fill(novelty, 0.0f);
        Arrays.fill(rawNovelty, 0.0f);
        Arrays.fill(lowNovelty, 0.0f);
        Arrays.fill(hatNovelty, 0.0f);
        Arrays.fill(hatRaw, 0.0f);
        Arrays.fill(intensityHistory, 0.0f);
        Arrays.fill(pendingLoudness, Float.NEGATIVE_INFINITY);
        Arrays.fill(bandHistory, 0.0f);
        Arrays.fill(barScores, 0.0f);
        eventHead = 0;
        eventCount = 0;
        onsetHead = 0;
        onsetCount = 0;
        lastDropFrame = -4611686018427387904L;                      // RA:183 — Long.MIN_VALUE/2
        lastHatFrame = -4611686018427387904L;
        lastOnsetFrame = -4611686018427387904L;
        gridFrameCount = 0;
        hasPreviousChroma = false;
        grid = 0L;
        gridBpm = 0.0f;
        downbeatCount = 0;
        lastPhraseDownbeat = -16;                                   // RA:191
        lastPhraseIntensity = 0.0f;
        brightness = 0.0f;
        referenceEnergy = 0.0f;
        slowEnergy = 0.0f;
        fastEnergy = 0.0f;
        shortEnergy = 0.0f;
        loudnessDbFollower = -80.0f;
        rangeHigh = -1.0f;
        rangeLow = -1.0f;
        candidateBpm = 0.0f;
        confidence = 0.0f;
        bpm = 0.0f;
        candidateCount = 0;
        lastTempoFrame = 0L;
        locked = false;
        phaseDisagreements = 0;
        misses = 0;
        if (rate <= 0) {
            return;
        }
        int windowMax = Math.max(2, Math.round(fps * 0.05f));       // RA:211 — the 50 ms refractory
        beatWindowMax = windowMax;
        delay = Math.min(63, LOOKAHEAD + (windowMax * 2) + 2);      // RA:213 — ≈16 frames ≈ 170 ms @48k
        float binWidth = rate / 2048.0f;                            // RA:214
        double bandRatio = Math.pow(400.0d, 0.041666666666666664d); // RA:215 — 400^(1/24)
        int minBin = 1;
        for (int band = 0; band < 24; band++) {
            double low = Math.pow(bandRatio, band) * 30.0d;         // RA:218 — from 30 Hz
            double high = low * bandRatio;
            int from = Math.max(minBin, (int) Math.floor(low / binWidth));
            minBin = Math.min(1023, Math.max(from + 1, (int) Math.ceil(high / binWidth)));
            bandFrom[band] = from;
            bandTo[band] = minBin;
            double centre = Math.sqrt(low * high);                  // RA:225 — geometric mean
            int kind = centre < 150.0d ? 0 : centre < 2000.0d ? 1 : 2;  // RA:227
            bandKind[band] = kind;
            bandWeight[band] = kind == 0 ? 1.0f : kind == 1 ? 0.6f : 0.4f;  // RA:229
            bandHat[band] = centre > 5000.0d;                       // RA:230
        }
    }

    /** RA:234-239 — 0 until the tempo locks. */
    float getBpm() {
        return locked ? bpm : 0.0f;
    }

    /** The analyzer's current rate; the feed re-primes on a change. */
    int getRate() {
        return sampleRate;
    }

    /**
     * The flush path's reset (a seek, a pipeline rebuild): everything position-dependent dies
     * — the sample clock, the rings, the grid and its phase, the intensity history — but the
     * SONG'S tempo knowledge survives, because a seek lands in the same song at the same
     * tempo. With bpm and confidence kept, the tracker goes straight back to the locked path
     * on the first strong onset instead of warming up from zero — the walk's r3 finding: a
     * full re-prime made a replayed 2 s clip emit nothing at all (the harness reproduced it
     * 5/5; a fresh analyzer needs seconds of history before its first beat).
     */
    void softReset() {
        float keepBpm = bpm;
        float keepConfidence = confidence;
        float keepCandidateBpm = candidateBpm;
        int keepCandidateCount = candidateCount;
        reset(sampleRate);
        bpm = keepBpm;
        confidence = keepConfidence;
        candidateBpm = keepCandidateBpm;
        candidateCount = keepCandidateCount;
    }

    /**
     * RA:241-262. Feeds one chunk of mono PCM; every 512 samples with the window full, one
     * {@code analyze} runs, timestamped at the frame's centre (RA:259 — the last consumed
     * sample's time minus 1024 samples).
     */
    void process(float[] mono, int count, long ptsUs) {
        if (sampleRate <= 0) {
            return;
        }
        for (int i = 0; i < count; i++) {
            samples[position] = mono[i];
            position = (position + 1) & 2047;
            if (filled < 2048) {
                filled++;
            }
            sinceHop++;
            if (sinceHop >= 512 && filled == 2048) {
                sinceHop = 0;
                analyze((((((long) (i + 1)) * 1000000) / ((long) sampleRate)) + ptsUs)
                        - (1024000000 / ((long) sampleRate)));
            }
        }
    }

    /** RA:264-415 — one analysis frame: window, FFT, bands, flux, pickers, tempo, emit. */
    private void analyze(long ptsUs) {
        double tailEnergy = 0.0d;
        for (int i = 0; i < 2048; i++) {
            float sample = samples[(position + i) & 2047];
            if (i >= 1536) {
                // RA:271-272 — the window's last quarter carries the frame's loudness.
                tailEnergy += (double) (sample * sample);
            }
            frameSamples[i] = sample * window[i];
        }
        fft.forward(frameSamples);                                  // RA:276
        float rms = (float) Math.sqrt(tailEnergy / 512.0d);         // RA:277
        boolean silence = rms < 1.0E-4f;                            // RA:278
        float[] previous = pastLevels[(int) (frame % 2)];           // RA:280-281
        int historyIndex = (int) (frame & 1023);                    // RA:282
        int bassCount = 0;
        int midCount = 0;
        int highCount = 0;
        float bassLevelSum = 0.0f;
        int hatCount = 0;
        float midLevelSum = 0.0f;
        float highLevelSum = 0.0f;
        float hatFluxSum = 0.0f;
        float fluxSum = 0.0f;
        float fluxWeight = 0.0f;
        float bassFluxSum = 0.0f;
        for (int band = 0; band < 24; band++) {
            float level = 0.0f;
            int to = bandTo[band];
            for (int bin = bandFrom[band]; bin < to; bin++) {
                level += fft.getBand(bin);                          // RA:304
            }
            float logLevel = silence ? 0.0f
                    : (float) Math.log1p(((level * 1000.0f) * 0.001953125f) / (to - bandFrom[band]));  // RA:307
            bandLevel[band] = logLevel;
            bandHistory[(historyIndex * 24) + band] = logLevel;     // RA:309
            float neighbourMax = previous[band];                    // RA:310 — flux with neighbour max
            if (band > 0) {
                neighbourMax = Math.max(neighbourMax, previous[band - 1]);
            }
            if (band < 23) {
                neighbourMax = Math.max(neighbourMax, previous[band + 1]);
            }
            float flux = Math.max(0.0f, logLevel - neighbourMax);   // RA:317 — positive part
            float weight = bandWeight[band];
            fluxSum += weight * flux;                               // RA:319
            fluxWeight += weight;
            int kind = bandKind[band];
            if (kind == 0) {
                bassFluxSum += flux;                                // RA:323
                bassCount++;
            }
            if (bandHat[band]) {
                hatFluxSum += flux;                                 // RA:327
                hatCount++;
            }
            if (kind == 0) {
                bassLevelSum += logLevel;                           // RA:331
            } else if (kind == 1) {
                midLevelSum += logLevel;
                midCount++;
            } else {
                highLevelSum += logLevel;
                highCount++;
            }
        }
        System.arraycopy(bandLevel, 0, previous, 0, 24);            // RA:345
        float flux = fluxSum / fluxWeight;                          // RA:346
        int ringIndex = (int) (frame & 1023);
        rawNovelty[ringIndex] = flux;
        float peak = Math.max(flux, noveltyPeak * 0.998f);          // RA:349 — the peak decays 0.2%/frame
        noveltyPeak = peak;
        novelty[ringIndex] = silence ? 0.0f : flux / Math.max(peak, 1.0E-4f);   // RA:351
        float bassFlux = bassFluxSum / Math.max(1, bassCount);      // RA:352
        float bassPeak = Math.max(bassFlux, lowNoveltyPeak * 0.998f);
        lowNoveltyPeak = bassPeak;
        lowNovelty[ringIndex] = silence ? 0.0f : bassFlux / Math.max(bassPeak, 1.0E-4f);
        float hatFlux = hatFluxSum / Math.max(1, hatCount);         // RA:356
        hatRaw[ringIndex] = hatFlux;
        float hatPeakValue = Math.max(hatFlux, hatPeak * 0.998f);
        hatPeak = hatPeakValue;
        hatNovelty[ringIndex] = silence ? 0.0f : hatFlux / Math.max(hatPeakValue, 1.0E-4f);
        int pendingIndex = (int) (frame % 64);                      // RA:361
        pendingTime[pendingIndex] = ptsUs;
        pendingBeat[pendingIndex] = 0.0f;
        pendingHat[pendingIndex] = 0.0f;
        pendingDrop[pendingIndex] = false;
        pendingPhrase[pendingIndex] = false;
        pendingDownbeat[pendingIndex] = false;
        pendingLevels[0][pendingIndex] = silence ? 0.0f
                : square(normalize(0, bassLevelSum / Math.max(1, bassCount)));          // RA:376
        pendingLevels[1][pendingIndex] = silence ? 0.0f
                : square(normalize(1, midLevelSum / Math.max(1, midCount)));            // RA:379
        pendingLevels[2][pendingIndex] = silence ? 0.0f
                : square(normalize(2, highLevelSum / Math.max(1, highCount)));          // RA:380
        pendingLevels[3][pendingIndex] = silence ? 0.0f : normalize(3, rms);        // RA:381
        updateSections(rms, silence ? 0.0f : highLevelSum / Math.max(1, highCount), pendingIndex);  // RA:382
        long lookaheadFrame = frame - ((long) LOOKAHEAD);           // RA:383
        if (lookaheadFrame >= 10) {
            pickOnset(lookaheadFrame);
            pickHat(lookaheadFrame);
            if (frame - lastTempoFrame >= Math.round(fps * 0.5f)    // RA:387 — every 0.5 s, after 3 s of history
                    && frame >= Math.round(fps * 3.0f)) {
                lastTempoFrame = frame;
                updateTempo();
                checkPhase(lookaheadFrame);
            }
            track(lookaheadFrame);                                  // RA:392
        }
        long emitFrame = frame - ((long) delay);                    // RA:394 — the audible-time emit
        if (emitFrame >= 0) {
            int emitIndex = (int) (emitFrame % 64);
            Frame out = output;
            out.timeUs = pendingTime[emitIndex];
            out.bass = pendingLevels[0][emitIndex];
            out.mid = pendingLevels[1][emitIndex];
            out.high = pendingLevels[2][emitIndex];
            out.energy = pendingLevels[3][emitIndex];
            out.loudnessDb = pendingLoudness[emitIndex];
            out.beat = pendingBeat[emitIndex];
            out.bpm = getBpm();
            out.hat = pendingHat[emitIndex];
            out.intensity = pendingIntensity[emitIndex];
            out.downbeat = pendingDownbeat[emitIndex];
            out.phrase = pendingPhrase[emitIndex];
            out.drop = pendingDrop[emitIndex];
            listener.onFrame(out);
        }
        frame++;
    }

    /** RA:417-451 — the onset picker: floor, refractory, ±3 local max, mean(15) + 0.07. */
    private void pickOnset(long at) {
        int index = (int) (at & 1023);
        float value = novelty[index];
        if (rawNovelty[index] < 0.02f || at - lastOnsetFrame < Math.round(fps * 0.05f)) {
            return;
        }
        for (long around = at - 3; around <= at + 3; around++) {
            float other = novelty[(int) (around & 1023)];
            if (around < at && other >= value) {
                return;
            }
            if (around > at && other > value) {
                return;
            }
        }
        float mean = 0.0f;
        for (long around = at - 10; around <= at + 4; around++) {
            mean += novelty[(int) (around & 1023)];
        }
        if (value < (mean / 15.0f) + 0.07f) {                       // RA:436 — the adaptive threshold
            return;
        }
        lastOnsetFrame = at;
        int slot = (onsetHead + onsetCount) % 16;
        if (onsetCount == 16) {
            onsetHead = (onsetHead + 1) % 16;
        } else {
            onsetCount++;
        }
        onsetFrame[slot] = at;
        onsetStrength[slot] = Math.min(1.0f, value);
        addEvent(at, 1.0f);                                         // RA:450
    }

    /**
     * RA:453-494 — the hat picker, refractory 60 ms, ±2 local max, mean(11) + 0.12. RA's tap
     * had a read-side bug here (RT:250 re-read the ring's head slot instead of the popping
     * frame); this port reads each popped frame's own hat, which is what the artifact's fix
     * records as the intent — the per-frame slot RA writes at RA:478-480 is already correct.
     */
    private void pickHat(long at) {
        int index = (int) (at & 1023);
        float value = hatNovelty[index];
        if (hatRaw[index] < 0.02f || at - lastHatFrame < Math.round(fps * 0.06f)) {
            return;
        }
        for (long around = at - 2; around <= at + 2; around++) {
            float other = hatNovelty[(int) (around & 1023)];
            if (around < at && other >= value) {
                return;
            }
            if (around > at && other > value) {
                return;
            }
        }
        float mean = 0.0f;
        for (long around = at - 8; around <= at + 2; around++) {
            mean += hatNovelty[(int) (around & 1023)];
        }
        if (value < (mean / 11.0f) + 0.12f) {                       // RA:472
            return;
        }
        lastHatFrame = at;
        if (at > frame - ((long) delay)) {                          // RA:476
            int slot = (int) (at % 64);
            pendingHat[slot] = Math.max(pendingHat[slot], Math.min(1.0f, value));
        }
        addEvent(at, 0.5f);                                         // RA:481 — the 0.5 hat weight
    }

    /** RA:496-507 — the transient-event ring the intensity mix counts. */
    private void addEvent(long at, float weight) {
        int slot = (eventHead + eventCount) % 128;
        if (eventCount == 128) {
            eventHead = (eventHead + 1) % 128;
        } else {
            eventCount++;
        }
        eventFrame[slot] = at;
        eventWeight[slot] = weight;
    }

    /** RA:509-568 — the energy sections, the intensity mix and the drop detector. */
    private void updateSections(float rms, float highLevel, int pendingIndex) {
        if (frame == 0) {
            slowEnergy = rms;
            fastEnergy = rms;
            shortEnergy = rms;
            loudnessDbFollower = decibels(rms);
        }
        shortEnergy += (rms - shortEnergy) * smoothing(2.0f);       // RA:516 — 2 s
        fastEnergy += (rms - fastEnergy) * smoothing(0.25f);        // RA:518 — 250 ms
        slowEnergy += (rms - slowEnergy) * smoothing(4.0f);         // RA:520 — 4 s
        // The loudness follower (Phase 141 walk r4): a slew-limited dB follower instead of a
        // linear EMA. The r3 0.5 s EMA still passed quiet-verse transients straight through
        // (the reader's s-sound jumps), and the r2 2 s EMA measured every boundary 3-5 s
        // late; the slew rate is the discriminator — sections are sustained and arrive
        // smoothly, transients are short and cannot climb far. Frozen in silence (the ring
        // carries -inf there; freezing means the map resumes where the silence found it).
        float rawLoudnessDb = decibels(rms);
        if (rms >= 1.0E-4f) {
            if (loudnessDbFollower < rawLoudnessDb) {
                loudnessDbFollower = Math.min(rawLoudnessDb,
                        loudnessDbFollower + LOUD_RISE_DB_PER_S / fps);
            } else {
                loudnessDbFollower = Math.max(rawLoudnessDb,
                        loudnessDbFollower - LOUD_FALL_DB_PER_S / fps);
            }
        }
        brightness += (highLevel - brightness) * smoothing(2.0f);   // RA:522
        referenceEnergy = Math.max(shortEnergy, referenceEnergy * 0.99995f);    // RA:523
        long cutoff = frame - ((long) Math.round(fps * 2.0f));      // RA:524 — events older than 2 s leave
        while (eventCount > 0 && eventFrame[eventHead] < cutoff) {
            eventHead = (eventHead + 1) % 128;
            eventCount--;
        }
        float eventWeightSum = 0.0f;
        for (int i = 0; i < eventCount; i++) {
            eventWeightSum += eventWeight[(eventHead + i) % 128];
        }
        float raw = (clamp01((decibels(shortEnergy) - (-30.0f)) / 22.0f) * 0.45f)   // RA:542
                + (clamp01((eventWeightSum / 2.0f) / 8.0f) * 0.35f)
                + (clamp01(brightness / 3.0f) * 0.2f);
        if (rangeLow < 0.0f) {
            rangeHigh = raw;
            rangeLow = raw;
        }
        rangeHigh = raw > rangeHigh ? raw : rangeHigh - 1.2E-4f;    // RA:548 — the adaptive stretch
        rangeLow = raw < rangeLow ? raw : rangeLow + 1.2E-4f;
        float stretched = rangeHigh - rangeLow > 0.12f
                ? (raw - rangeLow) / (rangeHigh - rangeLow) : 0.5f;
        float intensity = frame < ((long) Math.round(fps * 3.0f)) ? 0.5f        // RA:553 — the opening floor
                : clamp01((raw * 0.45f) + (stretched * 0.55f));
        intensityHistory[(int) (frame & 1023)] = intensity;
        pendingIntensity[pendingIndex] = intensity;
        // The loudness sample (Phase 141's percentile fix): the slew-limited follower as dB.
        // Silence is the same 1e-4 gate as RA:305's; -inf means "skip from the history, map
        // the moment to the floor".
        pendingLoudness[pendingIndex] = rms < 1.0E-4f ? Float.NEGATIVE_INFINITY
                : loudnessDbFollower;
        long twoSecondsAgo = frame - ((long) Math.round(fps * 2.0f));
        if (frame - lastDropFrame <= Math.round(fps * 6.0f)         // RA:559 — the 6 s cooldown
                || frame <= Math.round(fps * 3.0f)) {
            return;
        }
        if (fastEnergy <= slowEnergy * 1.8f                         // RA:563 — the three drop conditions
                || intensityHistory[(int) (twoSecondsAgo & 1023)] >= 0.45f
                || fastEnergy <= referenceEnergy * 0.5f) {
            return;
        }
        lastDropFrame = frame;
        pendingDrop[pendingIndex] = true;
    }

    /** RA:570-572 — the per-second EMA step for a τ in seconds at the analysis fps. */
    private float smoothing(float seconds) {
        return 1.0f - ((float) Math.exp((-1.0d) / ((double) (fps * seconds))));
    }

    private static float decibels(float value) {
        return ((float) Math.log10(Math.max(value, 1.0E-6f))) * 20.0f;
    }

    private static float clamp01(float value) {
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    private static float square(float value) {
        return value * value;
    }

    /**
     * RA:582-667 — one beat-grid step: the bar's EMA of the local bass novelty, the chroma
     * stability term every two grid positions, and the downbeat/phrase emission on the best
     * bar once the grid is eight steps deep.
     */
    private void gridStep(long at, float strength) {
        int bar = (int) (grid % 4);
        float localMax = 0.0f;
        for (long around = at - 1; around <= at + 1; around++) {
            localMax = Math.max(localMax, lowNovelty[(int) (1023 & around)]);
        }
        barScores[bar] = (barScores[bar] * 0.85f) + (localMax * 0.07499999f);   // RA:591
        gridBpm = bpm;
        if (gridFrameCount == 2) {
            gridFrames[0] = gridFrames[1];
            gridFrames[1] = at;
        } else {
            gridFrames[gridFrameCount] = at;
            gridFrameCount++;
        }
        if (gridFrameCount == 2) {
            long from = gridFrames[0];
            long to = gridFrames[1];
            if (to - from >= 4) {
                intervalChroma(from, to);                           // RA:609
                if (hasPreviousChroma) {
                    float drift = 0.0f;
                    int count = 0;
                    for (int band = 0; band < 24; band++) {
                        if (bandKind[band] != 2) {
                            drift += Math.abs(currentChroma[band] - previousChroma[band]);
                            count++;
                        }
                    }
                    float driftMean = drift / Math.max(1, count);   // RA:619
                    float driftPeak = Math.max(driftMean, harmonicPeak * 0.99f);
                    harmonicPeak = driftPeak;
                    int stabilityBar = (int) ((grid + 3) % 4);      // RA:622 — the bar BEFORE this one
                    barScores[stabilityBar] = (barScores[stabilityBar] * 0.85f)
                            + ((driftMean * 0.14999998f) / Math.max(driftPeak, 1.0E-4f));
                }
                System.arraycopy(currentChroma, 0, previousChroma, 0, 24);
                hasPreviousChroma = true;
            }
        }
        grid++;
        int bestBar = 0;
        for (int bar2 = 1; bar2 < 4; bar2++) {
            if (barScores[bar2] > barScores[bestBar]) {
                bestBar = bar2;
            }
        }
        float secondBest = 0.0f;
        for (int bar2 = 0; bar2 < 4; bar2++) {
            if (bar2 != bestBar) {
                secondBest = Math.max(secondBest, barScores[bar2]);
            }
        }
        if (at <= frame - ((long) delay) || at > frame) {           // RA:648
            return;
        }
        int slot = (int) (at % 64);
        if (grid >= 8 && barScores[bestBar] > secondBest * 1.12f && bar == bestBar) {   // RA:652
            pendingDownbeat[slot] = strength > 0.0f;
            downbeatCount++;
            float intensityAt = intensityHistory[(int) (at & 1023)];
            int sincePhrase = downbeatCount - lastPhraseDownbeat;
            if (strength > 0.0f && sincePhrase >= 4
                    && (sincePhrase >= 8 || Math.abs(intensityAt - lastPhraseIntensity) > 0.3f)) {  // RA:658
                pendingPhrase[slot] = true;
                lastPhraseDownbeat = downbeatCount;
                lastPhraseIntensity = intensityAt;
            }
        }
        if (strength > 0.0f) {
            emitBeat(at, strength);                                 // RA:665
        }
    }

    /** RA:669-689 — the median band level over one bar interval, the chroma-stability input. */
    private void intervalChroma(long from, long to) {
        int count = (int) Math.min(256L, to - from);
        for (int band = 0; band < 24; band++) {
            if (bandKind[band] == 2) {
                currentChroma[band] = 0.0f;
            } else {
                for (int i = 0; i < count; i++) {
                    column[i] = bandHistory[(((int) ((((long) i) + from) & 1023)) * 24) + band];
                }
                Arrays.sort(column, 0, count);
                currentChroma[band] = column[count / 2];
            }
        }
    }

    /** RA:691-750 — the beat tracker: acquire on a strong onset, then follow the grid. */
    private void track(long at) {
        if (!locked) {
            int found = findOnset(at, at);
            if (found < 0) {
                return;
            }
            float strength = onsetStrength[found];
            if (bpm <= 0.0f || confidence < 0.1f) {                 // RA:698 — no tempo yet
                if (strength >= 0.35f) {
                    emitBeat(at, strength * 0.8f);                  // RA:700 — the provisional beat
                }
                return;
            }
            locked = true;
            phaseDisagreements = 0;
            misses = 0;
            double period = period();
            double gridStart = bestGrid(at);
            boolean aligned = Math.abs(gridStart - (double) at) <= ((double) beatWindow(period));
            double start = aligned ? (double) at : gridStart + period;
            realignGrid(start);
            nextBeat = gridStart + period;
            if (aligned) {
                gridStep(at, (strength * 0.6f) + 0.4f);             // RA:718
            }
            return;
        }
        double period = period();
        int window = beatWindow(period);
        while (locked) {
            if ((double) at < ((double) window) + nextBeat) {
                return;
            }
            long expected = Math.round(nextBeat);
            int found = findOnset(expected - window, expected + window);
            if (found >= 0) {
                gridStep(onsetFrame[found], (onsetStrength[found] * 0.6f) + 0.4f);
                nextBeat = (double) onsetFrame[found] + period;
                misses = 0;
            } else {
                gridStep(expected, (maxNovelty(expected - window, expected + window) >= 0.12f
                        || energyAt(expected) >= 0.35f) ? 0.3f : 0.0f);             // RA:741
                nextBeat += period;
                misses++;
                if (misses > 4) {                                   // RA:745 — unlock and re-acquire
                    locked = false;
                }
            }
        }
    }

    /** RA:752-754 — ≈12% of a beat, clamped to the refractory-derived window. */
    private int beatWindow(double period) {
        return Math.max(2, Math.min(beatWindowMax, (int) Math.round(period * 0.11999999731779099d)));
    }

    /** RA:756-800 — the phase search: the offset over one period that maximizes novelty. */
    private double bestGrid(long at) {
        double period = period();
        int laps = Math.max(2, (int) (((double) (fps * 4.0f)) / period));
        double bestOffset = at;
        double bestScore = -1.0d;
        int offset = 0;
        while (offset < ((int) Math.ceil(period))) {
            double score = 0.0d;
            for (int lap = 0; lap < laps; lap++) {
                long candidate = Math.round((at - ((long) offset)) - (((double) lap) * period));
                if (candidate >= 1 && candidate <= frame) {
                    float localMax = 0.0f;
                    for (long around = candidate - 1; around <= Math.min(candidate + 1, frame); around++) {
                        int index = (int) (1023 & around);
                        localMax = Math.max(localMax, novelty[index] + (lowNovelty[index] * 1.5f));  // RA:780
                    }
                    score += (double) localMax;
                }
            }
            if (score > bestScore) {
                bestOffset = at - ((long) offset);
                bestScore = score;
            }
            offset++;
        }
        return bestOffset;
    }

    /** RA:802-823 — the twice-per-second phase audit while locked. */
    private void checkPhase(long at) {
        if (!locked) {
            return;
        }
        double period = period();
        double gridStart = bestGrid(at);
        double delta = (nextBeat - gridStart) % period;
        if (delta < 0.0d) {
            delta += period;
        }
        if (Math.min(delta, period - delta) <= beatWindow(period)) {
            phaseDisagreements = 0;
            return;
        }
        phaseDisagreements++;
        if (phaseDisagreements >= 2) {
            phaseDisagreements = 0;
            double start = gridStart + period;
            nextBeat = start;
            realignGrid(start);
        }
    }

    /** RA:826-846 — keeps the downbeat bar's phase through a tempo-only drift. */
    private void realignGrid(double start) {
        if (gridFrameCount == 0) {
            return;
        }
        long shift = Math.round((start - gridFrames[gridFrameCount - 1]) / period()) - 1;
        if (shift >= -1 && shift <= 16) {
            if (gridBpm > 0.0f && Math.abs(bpm - gridBpm) / gridBpm < 0.05f) {
                grid = Math.max(0L, grid + shift);
            } else {
                grid = 0L;
                Arrays.fill(barScores, 0.0f);
            }
        } else {
            grid = 0L;
            Arrays.fill(barScores, 0.0f);
        }
        gridFrameCount = 0;
        hasPreviousChroma = false;
    }

    /** RA:849-866 — the strongest onset inside a frame range. */
    private int findOnset(long from, long to) {
        int best = -1;
        for (int i = 0; i < onsetCount; i++) {
            int slot = (onsetHead + i) % 16;
            long at = onsetFrame[slot];
            if (at >= from && at <= to) {
                if (best < 0 || onsetStrength[slot] > onsetStrength[best]) {
                    best = slot;
                }
            }
        }
        return best;
    }

    /** RA:868-874 — the pending energy at a frame, 0 outside the emit window. */
    private float energyAt(long at) {
        if (at <= frame - ((long) delay) || at > frame) {
            return 0.0f;
        }
        return pendingLevels[3][(int) (at % 64)];
    }

    /** RA:876-882 */
    private float maxNovelty(long from, long to) {
        float max = 0.0f;
        for (long at = Math.max(0L, from); at <= to && at <= frame; at++) {
            max = Math.max(max, novelty[(int) (1023 & at)]);
        }
        return max;
    }

    /** RA:884-892 — writes a beat's strength into its pending slot. */
    private void emitBeat(long at, float strength) {
        if (at <= frame - ((long) delay) || at > frame) {
            return;
        }
        int slot = (int) (at % 64);
        pendingBeat[slot] = Math.max(pendingBeat[slot], Math.min(1.0f, strength));
    }

    /** RA:894-896 — the beat period in analysis frames. */
    private double period() {
        return (((double) fps) * 60.0d) / ((double) bpm);
    }

    /** RA:898-993 — the autocorrelation tempo, the 120-BPM prior and the adoption rules. */
    private void updateTempo() {
        int history = (int) Math.min(Math.min(frame, 1024L), Math.round(fps * 6.0f));   // RA:900 — the 6 s window
        int lagFloor = (int) Math.floor((fps * 60.0f) / 200.0f);        // RA:901 — 200 BPM
        int lagCeil = (int) Math.ceil((fps * 60.0f) / 60.0f);           // RA:902 — 60 BPM
        int lagTop = lagCeil + 1;
        int doubleTop = lagTop * 2;
        if (history <= doubleTop + 1) {
            return;
        }
        double sum = 0.0d;
        for (int i = 0; i < history; i++) {
            sum += (double) novelty[(int) (((frame - ((long) history)) + ((long) i)) & 1023)];
        }
        double mean = sum / ((double) history);
        for (int i = 0; i < history; i++) {
            centered[i] = (float) (((double) novelty[(int) (((frame - ((long) history)) + ((long) i)) & 1023)]) - mean);
        }
        for (int lag = 0; lag <= doubleTop; lag++) {
            double acc = 0.0d;
            for (int i = lag; i < history; i++) {
                acc += (double) (centered[i] * centered[i - lag]);
            }
            autocorrelation[lag] = (float) (acc / ((double) (history - lag)));
        }
        float zero = autocorrelation[0];
        if (zero <= 0.0f) {
            return;
        }
        int bestLag = -1;
        double bestScore = 0.0d;
        for (int lag = Math.max(1, lagFloor - 1); lag <= lagTop; lag++) {   // RA:932-954
            double logRatio = (Math.log(((((double) fps) * 60.0d) / ((double) lag)) / 120.0d)
                    / Math.log(2.0d)) / 1.0d;
            double score = Math.exp(logRatio * (-0.5d) * logRatio)
                    * (((double) Math.max(0.0f, autocorrelation[lag]))
                    + (((double) Math.max(0.0f, autocorrelation[lag * 2])) * 0.5d));    // RA:943 — the prior + harmonic
            tempoScores[lag] = score;
            if (lag >= lagFloor && lag <= lagCeil && score > bestScore) {
                bestLag = lag;
                bestScore = score;
            }
        }
        if (bestLag < 0) {
            return;
        }
        double refined = bestLag;
        double left = tempoScores[bestLag - 1];
        double right = tempoScores[bestLag + 1];
        double curvature = left - (bestScore * 2.0d) + right;
        if (curvature < 0.0d) {
            refined += Math.max(-0.5d, Math.min(0.5d, ((left - right) * 0.5d) / curvature));    // RA:965
        }
        float candidate = (float) ((((double) fps) * 60.0d) / refined);
        confidence = Math.max(0.0f, autocorrelation[bestLag]) / zero;   // RA:968
        if (bpm <= 0.0f || Math.abs(candidate - bpm) / bpm < 0.05f) {
            if (bpm > 0.0f) {
                candidate = ((candidate - bpm) * 0.2f) + bpm;       // RA:973 — the 20% blend
            }
            bpm = candidate;
            candidateCount = 0;
            return;
        }
        if (candidateBpm > 0.0f && Math.abs(candidate - candidateBpm) / candidateBpm < 0.05f) {
            candidateCount++;
            if (candidateCount >= (isRelatedTempo(candidate) ? 4 : 2)) {    // RA:983
                bpm = candidate;
                candidateCount = 0;
                locked = false;                                     // RA:986 — re-acquire on the new tempo
                return;
            }
            return;
        }
        candidateBpm = candidate;
        candidateCount = 1;                                         // RA:992
    }

    /** RA:995-1002 */
    private boolean isRelatedTempo(float candidate) {
        for (float ratio : RELATED_TEMPO_RATIOS) {
            if (Math.abs(candidate - (bpm * ratio)) / (bpm * ratio) < 0.05f) {
                return true;
            }
        }
        return false;
    }

    /** RA:1004-1008 — the per-kind peak normalizer, its peak decaying 0.1%/frame. */
    private float normalize(int kind, float value) {
        levelPeaks[kind] = Math.max(value, levelPeaks[kind] * 0.999f);
        return value / Math.max(levelPeaks[kind], 1.0E-4f);
    }
}
