package crescendo.player;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.audiofx.LoudnessEnhancer;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.Components.VideoPlayer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Phase 77b: the volume normalizer. A faithful port of @zwylair's zwyVolumeNormalizer 1.0.0
 * (other-plugins/integrate/zwyVolumeNormalizer.plugin — credited in PROJECT.md per its header),
 * reimplemented in Java inside this dex like {@link PlayerCrossfade}; the {@code :NNN} markers
 * in the comments are the source file's lines.
 *
 * <p>The shape: an analyzer thread decodes the track file with {@link MediaExtractor} +
 * {@link MediaCodec} into half-second blocks of RMS level and peak (dB), quantized one byte per
 * block into {@code cache/loudness.json} (≈1 KB per track, 200 entries) so a replay answers from
 * the cache. {@link #buildCurve} turns the blocks into a gain curve against the −14 dB reference —
 * one static gain when leveling is off, a slewed per-block curve when on, each block's ceiling
 * never above −3 dB minus its own window peak. The application tick (50 ms playing, 250 ms
 * paused) slews {@code appliedDb} toward the curve's value at the play position and pushes it:
 * the negative part scales the {@code VideoPlayer.setVolume} float from a before-hook (volume is
 * applied by the platform <i>after</i> every in-app and session effect, so this path sits
 * post-EQ and post-karaoke and composes multiplicatively with the crossfade's fades), the
 * positive part rides the EQ's DynamicsProcessing input-gain stage when an effect is live — the
 * chain's <i>first</i> stop, so the EQ stacks on it and the E3b limiter guards the whole sum —
 * and a {@link LoudnessEnhancer} on the captured session otherwise. The source applies the boost
 * through an enhancer only; here that chains after the EQ's effect, outside every guard, and
 * clipped unsupervised once the EQ's own boost stacked on it (the violin report's crackle) — the
 * ride-along is this port's one structural divergence, everything else is ported verbatim.
 *
 * <p>Every hook body is gated on {@link PlayerConfig#isNormalizerEnabled()} (the crossfade's
 * pattern), and the master is off by default — the source was on by being installed. Reflection
 * failures read as "not playing" / no-op and are logged once; a failed cache write costs a
 * re-analysis, never playback; an unanalyzable track answers a NaN gain, which the tick takes as
 * "the offset alone" — no code path here can crash or mute a track.
 */
final class PlayerNormalizer {
    private static final String LOG_TAG = "Crescendo";

    // -----------------------------------------------------------------------------------------
    // Constants — ported verbatim, each commented to its source line (source :176-211)
    // -----------------------------------------------------------------------------------------

    /** Slider stops in dB (source :176); the offset is stored raw and mapped to its stop at read. */
    static final int[] OFFSETS_DB = {-6, -4, -2, 0, 2, 4, 6};

    private static final float TARGET_LOUDNESS_DB = -14.0f;   // :178
    private static final float MIN_GAIN_DB = -24.0f;          // :179
    private static final float MAX_GAIN_DB = 16.0f;           // :180
    private static final float PEAK_CEILING_DB = -3.0f;       // :181
    private static final float LEVEL_DEADBAND_DB = 2.0f;      // :182
    private static final float GAIN_RISE_DB_PER_SEC = 40.0f;  // :183
    private static final float GAIN_FALL_DB_PER_SEC = 40.0f;  // :184
    private static final float ABSOLUTE_GATE_DB = -65.0f;     // :185
    private static final float RELATIVE_GATE_DB = -10.0f;     // :186
    private static final float SILENT_LEVEL_DB = -120.0f;     // :187
    private static final float BOOST_EPSILON_DB = 0.05f;      // :188

    private static final float BLOCK_SECONDS = 0.5f;          // :190
    private static final int FRAME_SAMPLES = 4;               // :191
    private static final int SAMPLE_PHASE_STEP = 37;          // :192
    private static final int CURVE_UPDATE_BLOCKS = 8;         // :193
    private static final int STOP_CHECK_FRAMES = 32;          // :194
    private static final int MAX_ANALYSIS_SECONDS = 900;      // :195, truncated rather than failed
    private static final long ANALYSIS_STALL_TIMEOUT_MS = 5000; // :196 (5.0 s there)
    private static final int CODEC_TIMEOUT_US = 5000;         // :197
    private static final int PCM_ENCODING_FLOAT = 4;          // :198
    private static final int QUANT_STEPS_PER_DB = 2;          // :199
    /**
     * 3: the peak is every sample's now — v2 caches under-report transients (bow attacks), so
     * their ceilings clip them (the violin report); stale entries re-analyze (:725-729's gate).
     */
    private static final int ANALYSIS_VERSION = 3;            // :200 was 2, stale versions re-analyze

    private static final long TICK_MS = 50;                   // :202
    private static final long PAUSED_TICK_MS = 250;           // :203
    private static final float GAIN_SLEW_DB_PER_TICK = 2.0f;  // :204
    private static final float PUSH_EPSILON_DB = 0.05f;       // :205
    private static final long NEXT_TRACK_RETRY_MS = 2000;     // :206 (2.0 s there)
    private static final float LOG_GAIN_STEP_DB = 3.0f;       // :207

    private static final int MAX_STORED_TRACKS = 200;         // :209
    private static final int MAX_LOADED_TRACKS = 32;          // :210
    private static final int MAX_TRACKED_PLAYERS = 8;         // :211

    // -----------------------------------------------------------------------------------------
    // State
    // -----------------------------------------------------------------------------------------

    private static final PlayerNormalizer INSTANCE = new PlayerNormalizer();

    static PlayerNormalizer get() {
        return INSTANCE;
    }

    /** Analyzed or cached timelines, keyed {@code d<documentId>} / {@code p<path>}; source :670. */
    private final LinkedHashMap<String, Timeline> timelines =
            new LinkedHashMap<String, Timeline>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Timeline> eldest) {
                    return size() > MAX_LOADED_TRACKS;
                }
            };

    /** The last volume scale each player left with; the current player only ever writes (:799-809). */
    private final LinkedHashMap<Object, Float> playerScales =
            new LinkedHashMap<Object, Float>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Object, Float> eldest) {
                    return size() > MAX_TRACKED_PLAYERS;
                }
            };

    private final Booster booster = new Booster();
    private final Analyzer analyzer = new Analyzer();
    private final Object storeGate = new Object();

    /** The track the tick follows; null for other media and when the switch is off (:676). */
    private volatile Timeline timeline;
    /** The gain being applied, slewing toward the curve at GAIN_SLEW_DB_PER_TICK (:677-678). */
    private volatile float appliedDb;
    private volatile boolean appliedSet;
    private volatile float pushedDb;
    private volatile boolean pushedSet;
    /** The offset and leveling answer, synced from {@link PlayerConfig}; version invalidates curves (:679-681). */
    private volatile int offsetDb;
    private volatile boolean leveling = true;
    private volatile int settingsVersion;
    /** UI-thread tick state: the pre-analysis retry clock, the gain log step, the loop latch (:682-684). */
    private long lastNextCheckMs;
    private float loggedDb;
    private boolean ticking;
    /** The master switch, live; every loop and hook body consults it (:685). */
    private volatile boolean active;

    /** The loudness cache, read lazily and written atomically (source's JsonCacheFile :674). */
    private JSONObject storeRoot;
    private boolean storeLoaded;
    private File storeFile;

    /** The host's private MediaController surface (source MC :235-258) — the two members this port needs. */
    private static Field audioPlayerField;
    private static Field shuffledPlaylistField;
    private static boolean fieldsResolved;
    private static Method setPlayerVolumeMethod;
    /** Set once a refresh invoke failed: the push never retries a broken surface, it would only spam. */
    private boolean volumeRefreshBroken;

    private PlayerNormalizer() {
    }

    // -----------------------------------------------------------------------------------------
    // Hook bodies (PlayerHook's two XC_MethodHooks delegate here, already gated on the switch)
    // -----------------------------------------------------------------------------------------

    /** playMessage before (source :908-916): the coming track gets its timeline, others clear. */
    void onTrack(Object message) {
        if (!(message instanceof MessageObject)) {
            return;
        }
        final MessageObject track = (MessageObject) message;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                onTrackInternal(track);
            }
        });
    }

    private void onTrackInternal(MessageObject message) {
        String path = trackPath(message);
        String key = trackKey(message, path);
        Timeline next = key != null ? timelineFor(key, path, true) : null;
        // The same track played again keeps its state (source :781-782) — resume, retry, replay.
        if (next != null && next == timeline && appliedSet) {
            return;
        }
        timeline = next;
        appliedDb = targetDb(next, 0L);
        appliedSet = true;
        pushedSet = false;
        lastNextCheckMs = 0;
    }

    /** playMessage before, a non-music message (source :916): everything clears, booster dies. */
    void onOtherMedia() {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                timeline = null;
                appliedSet = false;
                pushedSet = false;
                booster.release();
                PlayerEqEngine.setNormalizerGain(0f);
            }
        });
    }

    /** playMessage after (source :919-922): the tick restarts on the fresh track. */
    void onTrackStarted() {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                lastNextCheckMs = 0;
                ensureTicking();
            }
        });
    }

    /**
     * The {@code setVolume(float)} before-hook's argument scale (source :900-905): the current
     * player's argument is scaled by {@code 10^(applied/20)}, older players keep their last scale.
     * Writes the boxed argument back in place; answers 1.0 (never NaN) when nothing applies, so
     * {@code scale >= 1.0f} is the hook's whole early-out.
     */
    void scaleVolumeArgs(Object player, Object[] args) {
        if (player == null || args == null || args.length == 0 || !(args[0] instanceof Float)) {
            return;
        }
        float scale = scaleFor(player);
        if (scale >= 1.0f) {
            return;
        }
        args[0] = Float.valueOf(((Float) args[0]).floatValue() * scale);
    }

    private float scaleFor(Object player) {
        VideoPlayer current = audioPlayer();
        if (current == null || current != player) {
            // A fade-out's player keeps the scale it left with (source :801-802); a player we
            // never tracked has none — 1.0, its own setVolume writes stand.
            Float stored;
            synchronized (playerScales) {
                stored = playerScales.get(player);
            }
            return stored == null ? 1f : stored;
        }
        float scale = appliedSet
                ? (float) Math.pow(10.0, Math.min(appliedDb, 0f) / 20.0) : 1f;
        synchronized (playerScales) {
            playerScales.put(player, scale); // access-order: the put refreshes the entry
        }
        return scale;
    }

    // -----------------------------------------------------------------------------------------
    // The switch and its setters
    // -----------------------------------------------------------------------------------------

    /**
     * The settings switch, live. On: the current track is picked up at once — the source's
     * {@code init_current} (source :960-966), so mid-playback installs normalize immediately.
     * Off: the source's unload shutdown (source :882-894) — the tick dies, the analyzer stops,
     * the enhancer releases and the current player's volume re-derives un-scaled on the next
     * {@code setPlayerVolume}; the cache survives and answers when re-enabled.
     */
    static void setEnabled(boolean on) {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                if (on) {
                    INSTANCE.active = true;
                    syncFromConfig();
                    initCurrent();
                } else {
                    shutdown();
                }
            }
        });
    }

    /** {@link PlayerHook#stop}'s teardown: the hooks are gone, so must the tick and booster be. */
    static void shutdownForStop() {
        shutdown();
    }

    private static void shutdown() {
        INSTANCE.active = false;
        INSTANCE.analyzer.stop();
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                // Whatever tick is still queued must not run after this restore.
                AndroidUtilities.cancelRunOnUIThread(TICK);
                INSTANCE.timeline = null;
                INSTANCE.appliedSet = false;
                INSTANCE.pushedSet = false;
                synchronized (INSTANCE.playerScales) {
                    INSTANCE.playerScales.clear();
                }
                try {
                    INSTANCE.booster.release();
                    PlayerEqEngine.setNormalizerGain(0f);
                    VideoPlayer player = audioPlayer();
                    if (player != null) {
                        refreshPlayerVolume();
                    }
                } catch (Throwable t) {
                    Log.w(LOG_TAG, "normalizer: failed to restore the volume: " + t);
                }
                INSTANCE.ticking = false;
            }
        });
    }

    /**
     * The offset and leveling answer, from {@link PlayerConfig} (source load_settings :687-690).
     * Every sync bumps {@code settingsVersion} so cached curves rebuild on the next target read
     * (the source's own setters do exactly that, :692-698).
     */
    static void syncFromConfig() {
        INSTANCE.offsetDb = clampOffset(PlayerConfig.getNormalizerOffsetDb());
        INSTANCE.leveling = PlayerConfig.isNormalizerLeveling();
        INSTANCE.settingsVersion++;
    }

    /** The offset slider (source set_offset :692-694); the value is mapped to its stop at read. */
    void setOffset(int db) {
        offsetDb = clampOffset(db);
        settingsVersion++;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                ensureTicking();
            }
        });
    }

    /** The leveling switch (source set_leveling :696-698); the bump rebuilds curves lazily. */
    void setLeveling(boolean on) {
        leveling = on;
        settingsVersion++;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                ensureTicking();
            }
        });
    }

    private static int clampOffset(int db) {
        int best = OFFSETS_DB[0];
        int bestDist = Integer.MAX_VALUE;
        for (int stop : OFFSETS_DB) {
            int dist = Math.abs(stop - db);
            if (dist < bestDist) {
                bestDist = dist;
                best = stop;
            }
        }
        return best;
    }

    /** The load-time seed (source on_plugin_load's {@code init_current}, :960-966). */
    static void startForLoad() {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                initCurrent();
            }
        });
    }

    private static void initCurrent() {
        try {
            MessageObject message = MediaController.getInstance().getPlayingMessageObject();
            if (message != null && message.isMusic()) {
                INSTANCE.onTrack(message);
                INSTANCE.onTrackStarted();
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: init current failed: " + t);
        }
    }

    // -----------------------------------------------------------------------------------------
    // The curve — pure, harness-verified against the source's own build_curve
    // -----------------------------------------------------------------------------------------

    private static double dbToPower(float db) {
        return Math.pow(10.0, db / 10.0);
    }

    /** The built curve and its beyond-the-end answer; an empty curve answers NaN everywhere. */
    static final class Curve {
        static final Curve EMPTY = new Curve(new float[0], 0f, false, -1);

        final float[] points;
        final float tail;
        final boolean hasTail;
        final int version;

        Curve(float[] points, float tail, boolean hasTail, int version) {
            this.points = points;
            this.tail = tail;
            this.hasTail = hasTail;
            this.version = version;
        }
    }

    /**
     * The loudness curve (source build_curve :265-310). The reference is the mean power of the
     * audible blocks (above the −65 dB absolute gate) that sit above the −10 dB relative gate;
     * the static gain wants −14 dB + the offset, clamped to the −24/+16 window and never above
     * −3 dB minus the track's own peak. Leveling wants each block at the reference within a
     * ±2 dB deadband, clamps every block to its own window's peak ceiling, fills the silent
     * gaps from the last audible block and slews both directions at 40 dB per second — 20 dB
     * per half-second block.
     */
    static Curve buildCurve(float[] level, float[] peak, int offsetDb, boolean leveling,
                            int version) {
        int count = level.length;
        double audibleSum = 0;
        int audibleCount = 0;
        for (int i = 0; i < count; i++) {
            if (level[i] > ABSOLUTE_GATE_DB) {
                audibleSum += dbToPower(level[i]);
                audibleCount++;
            }
        }
        if (audibleCount == 0) {
            return new Curve(new float[0], 0f, false, version);
        }

        double mean = audibleSum / audibleCount;
        double loudGate = mean * dbToPower(RELATIVE_GATE_DB);
        double loudSum = 0;
        int loudCount = 0;
        for (int i = 0; i < count; i++) {
            if (level[i] > ABSOLUTE_GATE_DB) {
                double power = dbToPower(level[i]);
                if (power >= loudGate) {
                    loudSum += power;
                    loudCount++;
                }
            }
        }
        double reference = 10.0 * Math.log10(loudSum / loudCount);

        float trackPeak = Float.NEGATIVE_INFINITY;
        for (float p : peak) {
            trackPeak = Math.max(trackPeak, p);
        }
        float trackCeiling = Math.min(MAX_GAIN_DB, Math.max(PEAK_CEILING_DB - trackPeak, 0f));
        float staticGain = Math.max(MIN_GAIN_DB,
                Math.min(trackCeiling, TARGET_LOUDNESS_DB - (float) reference + offsetDb));
        if (!leveling) {
            float[] points = new float[count];
            Arrays.fill(points, staticGain);
            return new Curve(points, staticGain, true, version);
        }

        float[] gains = new float[count];
        for (int i = 0; i < count; i++) {
            float value = level[i];
            if (value <= ABSOLUTE_GATE_DB) {
                gains[i] = Float.NaN;
                continue;
            }
            // The block's peak window: itself and the neighbours either side, clamped (:290).
            float windowPeak = Float.NEGATIVE_INFINITY;
            for (int j = Math.max(i - 1, 0); j <= Math.min(i + 1, count - 1); j++) {
                windowPeak = Math.max(windowPeak, peak[j]);
            }
            float ceiling = Math.min(MAX_GAIN_DB, Math.max(PEAK_CEILING_DB - windowPeak, 0f));
            float deviation = Math.max(-LEVEL_DEADBAND_DB,
                    Math.min(LEVEL_DEADBAND_DB, value - (float) reference));
            float wanted = TARGET_LOUDNESS_DB + offsetDb - value + deviation;
            gains[i] = Math.max(MIN_GAIN_DB, Math.min(ceiling, wanted));
        }

        // Silent gaps inherit the last audible block's gain; leading gaps the first audible
        // one's. Audible non-empty guarantees a first audible block (:296-301).
        float last = Float.NaN;
        for (int i = 0; i < count; i++) {
            if (!Float.isNaN(gains[i])) {
                last = gains[i];
                break;
            }
        }
        for (int i = 0; i < count; i++) {
            if (Float.isNaN(gains[i])) {
                gains[i] = last;
            } else {
                last = gains[i];
            }
        }

        float rise = GAIN_RISE_DB_PER_SEC * BLOCK_SECONDS;
        float fall = GAIN_FALL_DB_PER_SEC * BLOCK_SECONDS;
        for (int i = 1; i < count; i++) {
            gains[i] = Math.min(gains[i], gains[i - 1] + rise);
        }
        for (int i = count - 2; i >= 0; i--) {
            gains[i] = Math.min(gains[i], gains[i + 1] + fall);
        }
        return new Curve(gains, staticGain, true, version);
    }

    /** The per-track block lists and their built curve; the lists are worker-owned, the curve volatile. */
    static final class Timeline {
        final ArrayList<Float> level = new ArrayList<>();
        final ArrayList<Float> peak = new ArrayList<>();
        /** Set by the analyzer thread once the decode ended (done, failed) or hit the cap (truncated). */
        volatile boolean done;
        volatile boolean truncated;
        volatile boolean failed;
        volatile Curve curve = Curve.EMPTY;

        /** The preemption path (source Timeline.reset :330-335): back to empty, curves invalidated. */
        void reset() {
            synchronized (this) {
                level.clear();
                peak.clear();
                curve = Curve.EMPTY;
            }
        }

        /** Rebuilds the curve from the blocks; safe against the analyzer's concurrent appends. */
        void rebuild(int offsetDb, boolean leveling, int version) {
            Curve built;
            synchronized (this) {
                int count = Math.min(level.size(), peak.size());
                float[] lv = new float[count];
                float[] pk = new float[count];
                for (int i = 0; i < count; i++) {
                    lv[i] = level.get(i);
                    pk[i] = peak.get(i);
                }
                built = buildCurve(lv, pk, offsetDb, leveling, version);
            }
            curve = built;
        }

        /** The interpolated gain at the play position (source gain_at :342-357); NaN when none. */
        float gainAt(long positionMs) {
            Curve curve = this.curve;
            float[] points = curve.points;
            if (points.length == 0) {
                return Float.NaN;
            }
            float x = positionMs / (BLOCK_SECONDS * 1000f) - 0.5f;
            if (x <= 0f) {
                return points[0];
            }
            int index = (int) x;
            if (index >= points.length - 1) {
                // Past a still-growing or truncated analysis the static gain answers; a finished
                // one holds its last block (:353-356).
                if (!done || truncated) {
                    return curve.hasTail ? curve.tail : Float.NaN;
                }
                return points[points.length - 1];
            }
            return points[index] + (points[index + 1] - points[index]) * (x - index);
        }
    }

    /** One quantized dB = two bytes of the byte stored; silent blocks share −120 dB (:706-708). */
    private static String encodeBlocks(Timeline timeline, boolean level) {
        ArrayList<Float> values = level ? timeline.level : timeline.peak;
        byte[] bytes = new byte[values.size()];
        for (int i = 0; i < bytes.length; i++) {
            // Python's round() is banker's rounding; Math.round is half-up — a 0.5 dB
            // quantization difference on exact halves only, invisible and cache-local.
            int quantized = Math.round(-values.get(i) * QUANT_STEPS_PER_DB);
            bytes[i] = (byte) Math.max(0, Math.min(255, quantized));
        }
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    // -----------------------------------------------------------------------------------------
    // The analyzer (source Analyzer :512-590)
    // -----------------------------------------------------------------------------------------

    private static final class Job {
        final String key;
        final String path;
        final Timeline timeline;
        boolean urgent;

        Job(String key, String path, Timeline timeline, boolean urgent) {
            this.key = key;
            this.path = path;
            this.timeline = timeline;
            this.urgent = urgent;
        }
    }

    /**
     * The single decode thread and its queue. The current track submits urgent (the queue clears,
     * the newer key preempts the older one's decode through the queue-head check); the next track
     * submits background. A worker that dies with the switch off is replaced on the next submit —
     * the source's stop is permanent, the settings switch is not.
     */
    private static final class Analyzer {
        private final Object gate = new Object();
        private LinkedHashMap<String, Job> queue = new LinkedHashMap<>();
        private Thread worker;
        private boolean stopped;

        Timeline submit(String key, String path, Timeline timeline, boolean urgent) {
            synchronized (gate) {
                Job entry = queue.get(key);
                if (entry == null) {
                    entry = new Job(key, path, timeline, urgent);
                } else if (urgent && !entry.urgent) {
                    entry.urgent = true;
                }
                if (urgent) {
                    queue.clear();
                }
                queue.put(key, entry);
                stopped = false;
                if (worker == null || !worker.isAlive()) {
                    worker = new Thread(this::run, "crescendo-normalizer");
                    worker.setDaemon(true);
                    worker.start();
                }
                gate.notifyAll();
                return entry.timeline;
            }
        }

        void stop() {
            synchronized (gate) {
                stopped = true;
                queue.clear();
                gate.notifyAll();
            }
        }

        /** True when this key lost the queue head — the decode's own stop check (source :544-546). */
        private boolean shouldStop(String key) {
            synchronized (gate) {
                if (stopped || !queue.containsKey(key)) {
                    return true;
                }
                return !queue.keySet().iterator().next().equals(key);
            }
        }

        private void run() {
            while (true) {
                Job job;
                synchronized (gate) {
                    while (queue.isEmpty() && !stopped) {
                        try {
                            gate.wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (stopped) {
                        return;
                    }
                    job = queue.get(queue.keySet().iterator().next());
                }
                if (process(job)) {
                    synchronized (gate) {
                        queue.remove(job.key);
                    }
                }
            }
        }

        private boolean process(Job job) {
            long started = SystemClock.elapsedRealtime();
            Timeline timeline = job.timeline;
            boolean completed;
            try {
                completed = decodeLevels(job.path, timeline, new BooleanSupplier() {
                    @Override
                    public boolean getAsBoolean() {
                        return shouldStop(job.key);
                    }
                });
            } catch (Throwable t) {
                Log.w(LOG_TAG, "normalizer: failed to analyze '" + job.path + "': " + t);
                timeline.failed = true;
                completed = true;
            }
            if (!completed) {
                Log.d(LOG_TAG, "normalizer: analysis of '" + job.key + "' was preempted");
                timeline.reset();
                return false;
            }
            timeline.done = true;
            if (!timeline.level.isEmpty() && !timeline.failed) {
                // The partial curve the tick already followed is rebuilt finished, then stored
                // (source :583-589).
                timeline.rebuild(INSTANCE.offsetDb, INSTANCE.leveling, INSTANCE.settingsVersion);
                INSTANCE.saveAnalysis(job.key, timeline);
                float seconds = timeline.level.size() * BLOCK_SECONDS;
                Log.d(LOG_TAG, String.format(Locale.US,
                        "normalizer: analyzed '%s': %.0f s of audio in %.2f s",
                        job.key, seconds, (SystemClock.elapsedRealtime() - started) / 1000f));
            }
            return true;
        }
    }

    private interface BooleanSupplier {
        boolean getAsBoolean();
    }

    // -----------------------------------------------------------------------------------------
    // The decoder (source decode_levels :366-509)
    // -----------------------------------------------------------------------------------------

    /**
     * Decodes the file into the timeline's half-second blocks. Returns false when preempted
     * (the timeline was reset, nothing saved); a truncated decode or a bad track answers true —
     * truncated rather than failed (source :195-196, :495-497), an unanalyzable one failed.
     */
    private static boolean decodeLevels(String path, final Timeline timeline,
                                        BooleanSupplier shouldStop) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(path);

            MediaFormat format = null;
            int trackCount = extractor.getTrackCount();
            for (int i = 0; i < trackCount; i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    format = candidate;
                    break;
                }
            }
            if (format == null) {
                timeline.failed = true;
                return true;
            }

            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            java.nio.ByteOrder nativeOrder = java.nio.ByteOrder.nativeOrder();
            int maxBlocks = (int) (MAX_ANALYSIS_SECONDS / BLOCK_SECONDS);

            int bytesPerSample = 2;
            boolean isFloat = false;
            int blockFrames = 0;
            int blockTarget = Math.max((int) (BLOCK_SECONDS * sampleRate), 1);
            double squareSum = 0;
            int sampleCount = 0;
            float peak = 0;
            int frameCounter = 0;
            boolean inputDone = false;
            boolean finished = false;
            long lastOutput = SystemClock.elapsedRealtime();

            while (!finished) {
                if (!inputDone) {
                    int index = codec.dequeueInputBuffer(0);
                    while (index >= 0) {
                        int size = extractor.readSampleData(codec.getInputBuffer(index), 0);
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                            break;
                        }
                        codec.queueInputBuffer(index, 0, size, 0, 0);
                        extractor.advance();
                        index = codec.dequeueInputBuffer(0);
                    }
                }

                int index = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US);
                while (true) {
                    if (index >= 0) {
                        lastOutput = SystemClock.elapsedRealtime();
                        int size = info.size;
                        if (size > 0) {
                            java.nio.ByteBuffer buffer = codec.getOutputBuffer(index);
                            buffer.order(nativeOrder);
                            int offset = info.offset;
                            int count = size / bytesPerSample;
                            int step = Math.max(count / FRAME_SAMPLES, 1);
                            int begin = (int) ((frameCounter * (long) SAMPLE_PHASE_STEP) % step);
                            frameCounter++;

                            // The peak is every sample's — the source's 4-per-buffer scan misses
                            // a bow attack between the sampled positions, the ceiling then
                            // trusts the under-report and the true transient clips (the violin
                            // report). Loudness (the RMS) keeps the source's 4 phase-stepped
                            // samples (:440-452); statistics are enough for it, not for a peak.
                            if (isFloat) {
                                for (int i = 0; i < count; i++) {
                                    peak = Math.max(peak, Math.abs(buffer.getFloat(offset + i * 4)));
                                }
                            } else {
                                for (int i = 0; i < count; i++) {
                                    peak = Math.max(peak, Math.abs(buffer.getShort(offset + i * 2) / 32768f));
                                }
                            }
                            for (int i = 0; i < FRAME_SAMPLES; i++) {
                                int position = begin + i * step;
                                if (position >= count) {
                                    break;
                                }
                                float value = isFloat
                                        ? buffer.getFloat(offset + position * 4)
                                        : buffer.getShort(offset + position * 2) / 32768f;
                                squareSum += value * value;
                                sampleCount++;
                            }

                            blockFrames += count / channels;
                        }

                        boolean ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        codec.releaseOutputBuffer(index, false);

                        if (blockFrames >= blockTarget) {
                            appendBlock(timeline, squareSum, sampleCount, peak);
                            blockFrames -= blockTarget;
                            squareSum = 0;
                            sampleCount = 0;
                            peak = 0;

                            // The tick follows the partial curve while the decode runs (:465-467).
                            int blocks = timeline.level.size();
                            if (blocks % CURVE_UPDATE_BLOCKS == 0) {
                                timeline.rebuild(INSTANCE.offsetDb, INSTANCE.leveling,
                                        INSTANCE.settingsVersion);
                            }
                            if (blocks >= maxBlocks) {
                                timeline.truncated = true;
                                ended = true;
                            }
                        }

                        if (frameCounter % STOP_CHECK_FRAMES == 0 && shouldStop.getAsBoolean()) {
                            return false;
                        }
                        if (ended) {
                            finished = true;
                            break;
                        }
                    } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat outFormat = codec.getOutputFormat();
                        isFloat = outFormat.containsKey("pcm-encoding")
                                && outFormat.getInteger("pcm-encoding") == PCM_ENCODING_FLOAT;
                        bytesPerSample = isFloat ? 4 : 2;
                        if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = Math.max(outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT), 1);
                        }
                        if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                            blockTarget = Math.max((int) (BLOCK_SECONDS * sampleRate), 1);
                        }
                    } else if (index != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                        break;
                    }

                    index = codec.dequeueOutputBuffer(info, 0);
                }

                if (!finished && SystemClock.elapsedRealtime() - lastOutput > ANALYSIS_STALL_TIMEOUT_MS) {
                    timeline.truncated = true;
                    break;
                }
            }

            if (sampleCount > 0) {
                appendBlock(timeline, squareSum, sampleCount, peak);
            }
            return true;
        } finally {
            try {
                if (codec != null) {
                    codec.stop();
                    codec.release();
                }
            } catch (Throwable ignored) {
            }
            try {
                extractor.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** One half-second block of RMS level and peak in dB (source append_block :360-363). */
    private static void appendBlock(Timeline timeline, double squareSum, int sampleCount, float peak) {
        double mean = sampleCount > 0 ? squareSum / sampleCount : 0.0;
        timeline.level.add(mean > 1e-12 ? (float) (10.0 * Math.log10(mean)) : SILENT_LEVEL_DB);
        timeline.peak.add(peak > 1e-6f ? (float) (20.0 * Math.log10(peak)) : SILENT_LEVEL_DB);
    }

    // -----------------------------------------------------------------------------------------
    // The loudness store (source _on_finished :703-723, _load_stored :731-742)
    // -----------------------------------------------------------------------------------------

    private File storeFile() {
        if (storeFile == null) {
            File cache = null;
            try {
                cache = ApplicationLoader.applicationContext.getCacheDir();
            } catch (Throwable ignored) {
            }
            storeFile = cache == null ? null : new File(cache, "loudness.json");
        }
        return storeFile;
    }

    /** The cache root, read lazily and once; a broken file costs the same as an empty one. */
    private JSONObject store() {
        synchronized (storeGate) {
            if (storeLoaded) {
                return storeRoot;
            }
            storeLoaded = true;
            storeRoot = new JSONObject();
            File file = storeFile();
            if (file == null || !file.isFile()) {
                return storeRoot;
            }
            try {
                storeRoot = new JSONObject(readText(file));
            } catch (Throwable t) {
                Log.w(LOG_TAG, "normalizer: loudness cache unreadable, tracks re-analyze: " + t);
                storeRoot = new JSONObject();
            }
            return storeRoot;
        }
    }

    /** The stored entry for {@code key}, or null — stale versions re-analyze (source :725-729). */
    private JSONObject storedEntry(String key) {
        JSONObject entry = store().optJSONObject(key);
        if (entry != null && entry.optInt("v", 0) == ANALYSIS_VERSION) {
            return entry;
        }
        return null;
    }

    /** The finished decode lands in the cache; every write is wrapped — disk-full costs a re-analysis. */
    private void saveAnalysis(String key, Timeline timeline) {
        try {
            final String encodedLevel;
            final String encodedPeak;
            synchronized (timeline) {
                encodedLevel = encodeBlocks(timeline, true);
                encodedPeak = encodeBlocks(timeline, false);
            }
            synchronized (storeGate) {
                JSONObject content = store();
                content.remove(key);
                JSONObject entry = new JSONObject();
                entry.put("v", ANALYSIS_VERSION);
                entry.put("l", encodedLevel);
                entry.put("p", encodedPeak);
                entry.put("t", timeline.truncated);
                content.put(key, entry);
                // The oldest key leaves while above the cap (source :719-720); Android's
                // JSONObject keeps insertion order, so the refreshed key moved to the end above.
                while (content.length() > MAX_STORED_TRACKS) {
                    Iterator<String> keys = content.keys();
                    if (!keys.hasNext()) {
                        break;
                    }
                    content.remove(keys.next());
                }
                writeStore(content);
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: failed to save the analysis: " + t);
        }
    }

    private Timeline loadStored(String key) {
        JSONObject entry = storedEntry(key);
        if (entry == null) {
            return null;
        }
        try {
            byte[] levelBytes = Base64.decode(entry.getString("l"), Base64.DEFAULT);
            byte[] peakBytes = Base64.decode(entry.getString("p"), Base64.DEFAULT);
            Timeline timeline = new Timeline();
            for (byte b : levelBytes) {
                timeline.level.add(-(b & 0xFF) / (float) QUANT_STEPS_PER_DB);
            }
            for (byte b : peakBytes) {
                timeline.peak.add(-(b & 0xFF) / (float) QUANT_STEPS_PER_DB);
            }
            timeline.done = true;
            timeline.truncated = entry.optBoolean("t", false);
            return timeline;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: failed to read the stored analysis of '" + key + "': " + t);
            return null;
        }
    }

    private static String readText(File file) throws Exception {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    /** The atomic write, the lyrics store's tmp+rename shape (LyricsStore.java:175-180). */
    private void writeStore(JSONObject content) throws Exception {
        File target = storeFile();
        if (target == null) {
            return;
        }
        File temp = new File(target.getParentFile(), target.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(temp);
        try {
            out.write(content.toString().getBytes("UTF-8"));
            out.flush();
        } finally {
            out.close();
        }
        if (!temp.renameTo(target)) {
            // A rename onto an existing file fails on some filesystems; replace it by hand.
            target.delete();
            if (!temp.renameTo(target)) {
                temp.delete();
                throw new IllegalStateException("loudness.json rename failed");
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // The timeline cache and the next-track pre-analysis (source :744-763, :862-877)
    // -----------------------------------------------------------------------------------------

    /** The track's timeline: cached, stored, or submitted to the analyzer (:744-763). */
    private Timeline timelineFor(String key, String path, boolean urgent) {
        Timeline timeline = timelines.get(key);
        if (timeline == null) {
            timeline = loadStored(key);
            if (timeline == null) {
                if (path == null) {
                    return null;
                }
                timeline = new Timeline();
                Log.d(LOG_TAG, "normalizer: analyzing '" + key + "' (urgent: " + urgent + ")");
            }
        }
        if (!timeline.done && path != null) {
            timeline = analyzer.submit(key, path, timeline, urgent);
        }
        timelines.put(key, timeline); // access-order: the put refreshes, the cap evicts the eldest
        return timeline;
    }

    private void preanalyzeNext(MediaController controller) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastNextCheckMs < NEXT_TRACK_RETRY_MS) {
            return;
        }
        lastNextCheckMs = now;
        MessageObject message = nextMessage(controller);
        if (message == null) {
            return;
        }
        String path = trackPath(message);
        String key = trackKey(message, path);
        if (key == null || path == null || storedEntry(key) != null) {
            return;
        }
        timelineFor(key, path, false);
    }

    // -----------------------------------------------------------------------------------------
    // The application tick (source ensure_ticking :811-829, _update :831-855, _push :857-860)
    // -----------------------------------------------------------------------------------------

    private void ensureTicking() {
        if (ticking || !active) {
            return;
        }
        ticking = true;
        AndroidUtilities.runOnUIThread(TICK);
    }

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            INSTANCE.tick();
        }
    };

    private void tick() {
        // The idle gate runs BEFORE the update: a tick already queued when shutdown() ran used
        // to push its gain once more over the restored one, and the boost then stayed in the
        // EQ's input gain until the normalizer next ran.
        if (!active) {
            ticking = false;
            return;
        }
        long delay;
        try {
            delay = update();
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: gain update error: " + t);
            delay = PAUSED_TICK_MS;
        }
        if (!active || delay < 0) {
            // The idle exits (no music, switch off) end the loop instead of idling — the Phase
            // 65A rule. Paused keeps polling at 250 ms, because a resume that never went through
            // playMessage would otherwise never restart the gain.
            ticking = false;
            return;
        }
        AndroidUtilities.runOnUIThread(TICK, delay);
    }

    /** The poll itself; the negative-delay answer stops the loop (the source's None). */
    private long update() {
        MediaController controller = MediaController.getInstance();
        MessageObject message = controller.getPlayingMessageObject();
        if (message == null || !message.isMusic()) {
            return -1;
        }
        VideoPlayer player = audioPlayer();
        if (player == null || controller.isMessagePaused()) {
            return PAUSED_TICK_MS;
        }

        float target = targetDb(timeline, player.getCurrentPosition());
        if (!appliedSet) {
            appliedDb = target;
            appliedSet = true;
        } else {
            float delta = Math.max(-GAIN_SLEW_DB_PER_TICK,
                    Math.min(GAIN_SLEW_DB_PER_TICK, target - appliedDb));
            appliedDb += delta;
        }

        if (!pushedSet || Math.abs(appliedDb - pushedDb) >= PUSH_EPSILON_DB) {
            push(player);
            if (Math.abs(appliedDb - loggedDb) >= LOG_GAIN_STEP_DB) {
                loggedDb = appliedDb;
                Log.d(LOG_TAG, String.format(Locale.US, "normalizer: gain %+.1f dB at %.1f s",
                        appliedDb, player.getCurrentPosition() / 1000f));
            }
        }

        preanalyzeNext(controller);
        return TICK_MS;
    }

    /** The curve's answer at the play position, or the offset alone when there is none (:765-774). */
    private float targetDb(Timeline timeline, long positionMs) {
        if (timeline != null) {
            if (timeline.curve.version != settingsVersion) {
                timeline.rebuild(offsetDb, leveling, settingsVersion);
            }
            float gain = timeline.gainAt(positionMs);
            if (!Float.isNaN(gain)) {
                return gain;
            }
        }
        return Math.max(MIN_GAIN_DB, Math.min(MAX_GAIN_DB, offsetDb));
    }

    private void push(VideoPlayer player) {
        pushedDb = appliedDb;
        pushedSet = true;
        float boost = Math.max(appliedDb, 0f);
        if (PlayerEqEngine.isAlive()) {
            // The EQ's DynamicsProcessing owns the guarded chain, and its stage order is fixed
            // by the framework: input gain → EQ bands → limiter. The boost rides the input gain
            // — the first stop, the EQ stacks on it — so the Limit pill guards the whole sum.
            // A LoudnessEnhancer here would chain AFTER the effect, outside every guard: the
            // U-shape's treble plus this boost then clip unsupervised (the violin report).
            booster.release();
            PlayerEqEngine.setNormalizerGain(boost);
        } else {
            PlayerEqEngine.setNormalizerGain(0f);
            booster.apply(player, boost, PlayerHook.getEqAudioSessionId());
        }
        refreshPlayerVolume();
    }

    // -----------------------------------------------------------------------------------------
    // The booster (source Booster :631-665), riding the captured session id
    // -----------------------------------------------------------------------------------------

    private static final class Booster {
        private VideoPlayer player;
        private LoudnessEnhancer enhancer;

        void release() {
            if (enhancer != null) {
                try {
                    enhancer.release();
                } catch (Throwable t) {
                    Log.w(LOG_TAG, "normalizer: enhancer release failed: " + t);
                }
            }
            enhancer = null;
            player = null;
        }

        void apply(VideoPlayer player, float boostDb, int sessionId) {
            if (this.player != null && this.player != player) {
                release();
            }
            if (enhancer == null && boostDb <= BOOST_EPSILON_DB) {
                return;
            }
            if (sessionId <= 0) {
                return;
            }
            try {
                if (enhancer == null) {
                    enhancer = new LoudnessEnhancer(sessionId);
                    enhancer.setEnabled(true);
                    this.player = player;
                }
                enhancer.setTargetGain(Math.round(boostDb * 100)); // centibels (:662)
            } catch (Throwable t) {
                // A vendor throw costs the boost only; the negative path keeps carrying the gain.
                Log.w(LOG_TAG, "normalizer: failed to apply the boost: " + t);
                release();
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // The host's private MediaController surface (source MC :235-258)
    // -----------------------------------------------------------------------------------------

    private static Field resolveField(String name) {
        try {
            Field f = MediaController.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: field " + name + " missing: " + t);
            return null;
        }
    }

    private static void ensureFields() {
        if (fieldsResolved) {
            return;
        }
        fieldsResolved = true;
        audioPlayerField = resolveField("audioPlayer");
        shuffledPlaylistField = resolveField("shuffledPlaylist");
    }

    private static VideoPlayer audioPlayer() {
        ensureFields();
        try {
            return audioPlayerField == null
                    ? null : (VideoPlayer) audioPlayerField.get(MediaController.getInstance());
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static ArrayList<MessageObject> shuffledPlaylist() {
        ensureFields();
        try {
            return shuffledPlaylistField == null
                    ? null
                    : (ArrayList<MessageObject>) shuffledPlaylistField.get(
                            MediaController.getInstance());
        } catch (Throwable t) {
            return null;
        }
    }

    /** The private no-arg {@code setPlayerVolume} (source :252-258); broken once, silent after. */
    private static void refreshPlayerVolume() {
        if (INSTANCE.volumeRefreshBroken) {
            return;
        }
        try {
            if (setPlayerVolumeMethod == null) {
                Method m = MediaController.class.getDeclaredMethod("setPlayerVolume");
                m.setAccessible(true);
                setPlayerVolumeMethod = m;
            }
            setPlayerVolumeMethod.invoke(MediaController.getInstance());
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: setPlayerVolume invoke failed, no retry: " + t);
            INSTANCE.volumeRefreshBroken = true;
        }
    }

    // -----------------------------------------------------------------------------------------
    // Track helpers (source get_track_path :593-601, get_track_key :604-608, get_next_message :611-628)
    // -----------------------------------------------------------------------------------------

    private static String trackPath(MessageObject message) {
        try {
            if (message.messageOwner != null && message.messageOwner.attachPath != null
                    && !message.messageOwner.attachPath.isEmpty()
                    && new File(message.messageOwner.attachPath).exists()) {
                return message.messageOwner.attachPath;
            }
            File path = FileLoader.getInstance(message.currentAccount)
                    .getPathToMessage(message.messageOwner);
            if (path != null && path.exists()) {
                return path.getAbsolutePath();
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: track path read failed: " + t);
        }
        return null;
    }

    private static String trackKey(MessageObject message, String path) {
        try {
            // The source's f"d{document.id}" (:604-608); the chain never names the document
            // type, so no import is needed and the compat pass still guards the field.
            if (message.getDocument() != null) {
                return "d" + message.getDocument().id;
            }
        } catch (Throwable ignored) {
        }
        return path != null ? "p" + path : null;
    }

    /** The track the playlist's order answers next (source :611-628, repeat mode left to the host). */
    private static MessageObject nextMessage(MediaController controller) {
        ArrayList<MessageObject> playlist = SharedConfig.shuffleMusic
                ? shuffledPlaylist() : controller.getPlaylist();
        if (playlist == null || playlist.size() < 2) {
            return null;
        }
        int size = playlist.size();
        int current = controller.getPlayingMessageObjectNum();
        if (current < 0 || current >= size) {
            return null;
        }
        int index = current + (SharedConfig.playOrderReversed ? 1 : -1);
        if (index >= size) {
            index = 0;
        } else if (index < 0) {
            index = size - 1;
        }
        MessageObject message = playlist.get(index);
        return message != null && message.isMusic() ? message : null;
    }
}
