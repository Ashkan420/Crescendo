package crescendo.player;

import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.util.Log;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;

/**
 * The equalizer's audio side: one {@link DynamicsProcessing} attached to the music player's
 * audio session, and nothing else.
 *
 * <p>The engine never touches views and holds no state of its own — every band gain, the tone
 * pair and the limiter switch live in {@link PlayerConfig} and are baked into the effect's
 * {@link DynamicsProcessing.Config} each time an effect is created. That is what makes
 * re-attaching per track free: Telegram hands out a new audio session for every track (verified
 * on device in E0), so {@link #onSession} runs constantly and a fresh effect always comes up
 * already carrying the reader's curve.
 *
 * <p>The stage layout is the one locked in PHASES E1: preEQ carries the two wide tone bands
 * (bass and treble), postEQ carries the ten graphic bands, MBC is absent, and the limiter is a
 * whole stage that is switched by rebuilding it — DynamicsProcessing stages have no enabled
 * toggle of their own that survives construction, so the switch is expressed as the enabled
 * flag inside a fresh {@link DynamicsProcessing.Limiter}.
 *
 * <p>Vendor DynamicsProcessing implementations misbehave on some devices (the reference app
 * itself ships a Pixel 9 workaround), so every effect call is guarded: a throw releases the
 * effect and marks the engine dead until the next attach, and the sheet is expected to read
 * {@link #isAlive()} and grey its controls rather than keep calling a corpse.
 */
public final class PlayerEqEngine {

    /** The tag the device loop greps for, the same one {@link PlayerHook} logs under. */
    private static final String LOG_TAG = "Crescendo";

    /**
     * The ten graphic bands' centers, in Hz — the nominal 10-band graphic EQ set from PHASES E1.
     * The centers are set explicitly per band, so the device's own default band layout never
     * enters into it.
     */
    public static final float[] BAND_HZ = {32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f};

    /** How far any band or tone gain goes, either way (PHASES E1: ±15 dB). */
    public static final float MAX_GAIN_DB = 15f;

    /** The tone stage's bass corner (PHASES E1: Bass ≈ 100 Hz). EqBand has no Q, so "wide" is the platform's own shaping. */
    public static final float TONE_BASS_HZ = 100f;
    /** The tone stage's treble corner (PHASES E1: Treble ≈ 8 kHz). */
    public static final float TONE_TREBLE_HZ = 8000f;
    /** The tone stage's band count; fixed by the two corners above. */
    private static final int TONE_BANDS = 2;

    /** The effect processes stereo output; a mono source is up-mixed by the pipeline before it. */
    private static final int CHANNELS = 2;

    /**
     * The limiter's shape, retuned for "prevent clipping, barely touch the audio" (Phase E3b,
     * 2026-11-11): threshold -1.5 dB means only would-be-clip peaks are caught at all, ratio
     * 10:1 lands a 0 dBFS peak at ≈ -1.35 dB — below clipping, and the rest of the audio is
     * untouched — release 150 ms keeps sustained strings from pumping, and attack stays 1 ms
     * because DynamicsProcessing has no look-ahead; 1 ms is the fastest the stage offers and
     * the -1.5 dB margin absorbs the slip. The AOSP-default quartet it replaces (attack 1 ms,
     * release 60 ms, ratio 4:1, threshold -6 dB) is the documented fallback shape if the A/B
     * hears pumping: at -6 dB / 4:1 a 0 dBFS peak rode down to ≈ -4.5 dB, an audible level
     * drop on loud masters.
     */
    private static final float LIMITER_ATTACK_MS = 1f;
    private static final float LIMITER_RELEASE_MS = 150f;
    private static final float LIMITER_RATIO = 10f;
    private static final float LIMITER_THRESHOLD_DB = -1.5f;

    /** The live effect and the session it belongs to; null/0 when detached. */
    private static DynamicsProcessing effect;
    private static int effectSession;
    /**
     * Set when the effect threw: nothing will work on that session, so every call no-ops until
     * a fresh attach arrives with the next track's session.
     */
    private static boolean dead;
    /**
     * The architecture the device's DynamicsProcessing actually accepted, once probed. The first
     * attach tries our own stage plan; a device that refuses it (Xiaomi's libdynproc rejects a
     * postEq band-count change, "PostEqBandCount changed from 0 to 10") is probed for its default
     * architecture and every later attach builds straight against that.
     */
    private static int devicePreEqBands = -1;
    private static int devicePostEqBands = -1;
    private static boolean devicePreEqInUse;
    private static boolean devicePostEqInUse;
    private static boolean deviceLimiterInUse;
    private static int deviceChannels = CHANNELS;
    /**
     * The highest ladder rung that produced a working effect on this device, so later attaches
     * skip the rungs already known to fail. 1 = our full config accepted as-is; 2 = the device's
     * own architecture accepted as a config; 3 = a bare default effect steered through the live
     * setters, because the config path tripped the vendor's band-count bookkeeping; 0 = nothing
     * has worked yet, walk from the top.
     */
    private static int rungOk;
    /**
     * Whether this device's DynamicsProcessing has accepted a limiter stage write. Optimistic
     * until proven otherwise: true at every attach, false the first time the stage write is
     * refused — Phase E3b attempts the write regardless of what the attach probe reported
     * (the E1 refusal was the band-count bookkeeping, not the limiter stage), so the vendor's
     * own answer is the only truth. Refusals are permanent on a device, so the flag survives
     * detach; the sheet greys the Limit pill on it.
     */
    private static volatile boolean limiterOk = true;
    /**
     * The normalizer's positive gain (Phase 77b): it rides the stage chain's input gain — the
     * first stage — so the EQ's tone and curve stack on it and the limiter, the final stage,
     * guards the whole sum. A LoudnessEnhancer on the same session chains AFTER this effect,
     * outside every guard, which is what the violin report heard as crackle; while an effect
     * lives, the normalizer never uses the enhancer. The value is stored even while no effect
     * exists and survives until the normalizer rewrites it (its first push lands within one
     * tick of play) or zeroes it (path change, shutdown).
     */
    private static float normalizerGainDb;

    private PlayerEqEngine() {
    }

    /** True while an effect exists that has not declared itself dead — what the sheet greys on. */
    public static boolean isAlive() {
        return effect != null && !dead;
    }

    /** The session the live effect is attached to; 0 when there is none. */
    public static int session() {
        return effectSession;
    }

    /**
     * The auto path's release is debounced (Phase 149 F6): a track start's fresh player reads
     * session 0/-1 and today that released the live effect on the UI thread mid bind, then the
     * +300 ms retry created a new one — a release+create pair of audioserver binder calls
     * inside the switch window. The clear now schedules the release {@link #DETACH_DEBOUNCE_MS}
     * out; a real id inside the window cancels it and the attach folds the one release into
     * itself. A genuinely dead session keeps its effect one window longer — harmless, the
     * session id no longer routes audio. The reader's power switch (setEnabled(false)) detaches
     * at once as before; this debounce rides only onSession's auto path.
     *
     * <p>The window is 350 ms, not the plan's ~250 sketch: the retry is scheduled at +300 ms
     * (PlayerHook's ensureEqSession post), and a 250 window would fire the release 50 ms before
     * the retry — reintroducing the very pair the fix exists to collapse. The captures at +0
     * and +80 ms cancel inside either window.
     */
    private static final int DETACH_DEBOUNCE_MS = 350;
    private static Runnable pendingDetach;
    /** Bumped on every attach, so a debounce body that already left the handler queue (the
     * cancel lost the race to the run) still recognizes it is stale and stands down. */
    private static int detachEpoch;

    /**
     * The capture path's single entry point: a new session id to attach to, or 0 to let go. A
     * session of 0 is the global output mix and is refused outright — the equalizer may only
     * ever touch the one session {@link PlayerHook} captured off the shared music player, and
     * that capture only runs while a music message is the one playing, which is what keeps
     * voices (same player, different message type) and videos (different player entirely) out.
     */
    public static void onSession(int sessionId) {
        synchronized (PlayerEqEngine.class) {
            if (sessionId <= 0) {
                // Nothing to release: detachLocked is a no-op there, so the debounce has
                // nothing to debounce either.
                if (effect == null && effectSession == 0) {
                    return;
                }
                if (pendingDetach == null) {
                    final int epoch = detachEpoch;
                    pendingDetach = () -> {
                        synchronized (PlayerEqEngine.class) {
                            pendingDetach = null;
                            if (epoch != detachEpoch) {
                                // A real id arrived inside the window and attached: the fold
                                // already released the old effect; this stale body stands down.
                                return;
                            }
                            detachLocked();
                        }
                    };
                    AndroidUtilities.runOnUIThread(pendingDetach, DETACH_DEBOUNCE_MS);
                }
                return;
            }
            if (pendingDetach != null) {
                AndroidUtilities.cancelRunOnUIThread(pendingDetach);
                pendingDetach = null;
            }
            detachEpoch++;
            if (effect != null && !dead && effectSession == sessionId) {
                ensureEnabledLocked();
                return;
            }
            detachLocked();
            if (!PlayerConfig.isEqEnabled()) {
                // The power switch is off: nothing is created, so nothing colors the audio.
                return;
            }
            try {
                // Optimistic again until this attach's own write answers — the reset the
                // sheet's Limit pill relies on when a new effect comes up (Phase E3b).
                limiterOk = true;
                DynamicsProcessing dp = createEffect(sessionId);
                effect = dp;
                effectSession = sessionId;
                dead = false;
                // Built disabled, state already baked in, enabled as the last step — the order
                // PHASES E1 asks for, so the curve is in place before the effect goes live.
                dp.setEnabled(true);
                Log.d(LOG_TAG, "eq: attach " + sessionId + " on (rung " + rungOk + ", "
                        + graphicBandCount() + " bands)");
            } catch (Throwable t) {
                dead = true;
                releaseEffect();
                Log.d(LOG_TAG, "eq: dead on attach: " + t);
            }
        }
    }

    /**
     * Walks the construction ladder and returns a live, configured effect.
     *
     * <p>Rung 1 is our own stage plan (tone preEq + ten-band postEq + limiter), which
     * stock-compliant libraries accept. A vendor library with a fixed architecture refuses it —
     * Xiaomi's libdynproc throws {@code PostEqBandCount changed from 0 to 10} — and is probed
     * for its default layout. Rung 2 builds a config that matches that layout exactly; the same
     * bookkeeping that refused rung 1 refuses this too on such devices, because the constructor
     * validates against a count it never initialized. Rung 3 gives up on configs entirely: a
     * bare effect comes up with the device's own stages (the probe reads them back), and the
     * live per-band setters steer it — those do not re-validate the architecture.
     */
    private static DynamicsProcessing createEffect(int sessionId) {
        if (rungOk == 0 || rungOk == 1) {
            try {
                DynamicsProcessing dp = new DynamicsProcessing(0, sessionId, buildConfig());
                rungOk = 1;
                return dp;
            } catch (IllegalArgumentException e) {
                if (devicePostEqBands < 0) {
                    probeDeviceArchitecture(sessionId);
                }
            }
        }
        if (rungOk <= 2 && devicePostEqBands >= 0) {
            try {
                DynamicsProcessing dp = new DynamicsProcessing(0, sessionId, buildAdaptedConfig());
                rungOk = 2;
                return dp;
            } catch (IllegalArgumentException e) {
                Log.d(LOG_TAG, "eq: device config refused, falling to bare effect: " + e);
            }
        }
        return attachBareLive(sessionId);
    }

    /**
     * Rung 3: the bare, default-constructed effect plus live setters. Every step is guarded
     * separately and logs what it lost, because on these libraries the stage-level calls can
     * trip the same count validation while the band-level ones still go through. The graphic
     * bands are the point of the engine — if not even one band lands, there is nothing to
     * attach and the caller marks the engine dead.
     */
    private static DynamicsProcessing attachBareLive(int sessionId) {
        DynamicsProcessing dp = new DynamicsProcessing(sessionId);
        int bands = graphicBandCount();
        float[] gains = PlayerConfig.getEqGains();
        int landed = 0;
        for (int i = 0; i < bands; i++) {
            int ours = mapDeviceBandToOurs(i, bands);
            try {
                dp.setPostEqBandAllChannelsTo(i, new DynamicsProcessing.EqBand(true, BAND_HZ[ours], gains[ours]));
                landed++;
            } catch (IllegalArgumentException e) {
                Log.d(LOG_TAG, "eq: bare postEq band " + i + " refused: " + e);
            }
        }
        if (landed == 0) {
            try {
                dp.release();
            } catch (Throwable ignored) {
            }
            throw new IllegalStateException("no graphic band would set on the bare effect");
        }
        if (devicePreEqInUse && devicePreEqBands >= TONE_BANDS) {
            try {
                dp.setPreEqBandAllChannelsTo(0, new DynamicsProcessing.EqBand(true, TONE_BASS_HZ, PlayerConfig.getEqBassDb()));
                dp.setPreEqBandAllChannelsTo(1, new DynamicsProcessing.EqBand(true, TONE_TREBLE_HZ, PlayerConfig.getEqTrebleDb()));
            } catch (IllegalArgumentException e) {
                Log.d(LOG_TAG, "eq: bare tone bands refused: " + e);
            }
        }
        // Phase E3b dropped the deviceLimiterInUse guard: the probe reads the bare config's
        // default stages, not what the stage setters can do, and whether the write lands is
        // the vendor's answer — a refusal greys the sheet's pill instead of pre-empting it.
        // Phase 145 carries the switch on both Limiter flags — the contract on
        // applyLimiterLocked; off under either vendor reading of the pair.
        boolean limiterOn = PlayerConfig.isEqLimiter();
        try {
            dp.setLimiterAllChannelsTo(
                    new DynamicsProcessing.Limiter(limiterOn, limiterOn, 0, LIMITER_ATTACK_MS, LIMITER_RELEASE_MS,
                            LIMITER_RATIO, LIMITER_THRESHOLD_DB, 0f));
        } catch (IllegalArgumentException e) {
            limiterOk = false;
            Log.d(LOG_TAG, "eq: bare limiter refused: " + e);
        }
        try {
            dp.setInputGainAllChannelsTo(PlayerConfig.getEqPreampDb());
        } catch (IllegalArgumentException e) {
            Log.d(LOG_TAG, "eq: bare preamp refused: " + e);
        }
        rungOk = 3;
        Log.d(LOG_TAG, "eq: bare effect, " + landed + "/" + bands + " bands live");
        return dp;
    }

    /** The reader's power switch. Off releases the effect at once, so bypass is instant. */
    public static void setEnabled(boolean enabled) {
        synchronized (PlayerEqEngine.class) {
            PlayerConfig.setEqEnabled(enabled);
            if (!enabled) {
                detachLocked();
                return;
            }
            if (effect == null || dead) {
                // Turning on with no live effect: attach to whatever session is captured now,
                // but only if music is the message playing on it — the sheet can be opened with
                // a voice message mid-playback.
                if (musicPlaying()) {
                    onSession(PlayerHook.getEqAudioSessionId());
                }
                return;
            }
            ensureEnabledLocked();
        }
    }

    /** True while the message playing is music — voices share the audio player and are not ours. */
    private static boolean musicPlaying() {
        try {
            MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
            return mo != null && mo.isMusic();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Applies the ten graphic band gains, clamped to ±{@link #MAX_GAIN_DB}. The gains are stored
     * in {@link PlayerConfig} even with no live effect, so the next attach picks them up.
     */
    /**
     * Applies the ten graphic band gains to a live effect, clamped to ±{@link #MAX_GAIN_DB}.
     * A drag calls this per step, so it touches no storage — {@link #saveGains} is what a
     * release calls. With no live effect the call is a no-op and the next attach reads whatever
     * was last saved.
     */
    public static void setBandGains(float[] gainsDb) {
        float[] clamped = clampGains(gainsDb);
        synchronized (PlayerEqEngine.class) {
            if (effect == null || dead) {
                return;
            }
            int bands = graphicBandCount();
            for (int i = 0; i < bands; i++) {
                int ours = mapDeviceBandToOurs(i, bands);
                try {
                    effect.setPostEqBandAllChannelsTo(i, new DynamicsProcessing.EqBand(true, BAND_HZ[ours], clamped[ours]));
                } catch (IllegalArgumentException e) {
                    // The vendor count bookkeeping, the same one the ladder dodges at attach.
                    // One line per distinct refusal is enough; the drag keeps the other bands.
                    degradeOnce("band " + i + ": " + e.getMessage());
                } catch (Throwable t) {
                    markDead(t);
                    return;
                }
            }
        }
    }

    /** Persists what a drag settled on — release, not every step, so the prefs file is spared. */
    public static void saveGains(float[] gainsDb) {
        PlayerConfig.setEqGains(clampGains(gainsDb));
    }

    /**
     * The preamp, live while the slider moves: the stage chain's input gain, so it scales
     * everything ahead of the ten bands the way the reference app's preamp does.
     */
    public static void setPreamp(float preampDb) {
        float clamped = clampGain(preampDb);
        synchronized (PlayerEqEngine.class) {
            if (effect == null || dead) {
                return;
            }
            try {
                effect.setInputGainAllChannelsTo(clamped + normalizerGainDb);
            } catch (IllegalArgumentException e) {
                degradeOnce("preamp: " + e.getMessage());
            } catch (Throwable t) {
                markDead(t);
            }
        }
    }

    /** The preamp's release-time save, mirroring {@link #saveGains}. */
    public static void savePreamp(float preampDb) {
        PlayerConfig.setEqPreampDb(clampGain(preampDb));
    }

    /**
     * The normalizer's positive gain, live on the stage chain's input gain — the preamp's own
     * stage, the first one — so the EQ acts on the boosted signal and the limiter guards the
     * whole sum; {@link #setPreamp} writes the same sum while its slider moves. No effect is
     * fine: the value waits for the next attach, and the normalizer's first push lands it
     * within one tick of play.
     */
    public static void setNormalizerGain(float db) {
        synchronized (PlayerEqEngine.class) {
            normalizerGainDb = db;
            if (effect == null || dead) {
                return;
            }
            try {
                effect.setInputGainAllChannelsTo(PlayerConfig.getEqPreampDb() + normalizerGainDb);
            } catch (IllegalArgumentException e) {
                degradeOnce("normalizer gain: " + e.getMessage());
            } catch (Throwable t) {
                markDead(t);
            }
        }
    }

    /** The tone pair in dB; when {@code enabled} is false the stage is switched off but keeps its shape. */
    public static void setTone(float bassDb, float trebleDb, boolean enabled) {
        float bass = clampGain(bassDb);
        float treble = clampGain(trebleDb);
        PlayerConfig.setEqTone(bass, treble, enabled);
        synchronized (PlayerEqEngine.class) {
            applyToneLocked(bass, treble, enabled);
        }
    }

    private static void applyToneLocked(float bass, float treble, boolean enabled) {
        if (effect == null || dead || !toneAvailable()) {
            return;
        }
        try {
            // Stage level can trip the vendor count check on a bare effect; the band writes
            // below still carry the corners, so refuse only the switch, not the shape.
            effect.setPreEqAllChannelsTo(new DynamicsProcessing.Eq(true, enabled, TONE_BANDS));
        } catch (IllegalArgumentException e) {
            degradeOnce("tone stage: " + e.getMessage());
        }
        try {
            effect.setPreEqBandAllChannelsTo(0, new DynamicsProcessing.EqBand(true, TONE_BASS_HZ, bass));
            effect.setPreEqBandAllChannelsTo(1, new DynamicsProcessing.EqBand(true, TONE_TREBLE_HZ, treble));
        } catch (IllegalArgumentException e) {
            degradeOnce("tone bands: " + e.getMessage());
        } catch (Throwable t) {
            markDead(t);
        }
    }

    /** The limiter switch — a fresh Limiter with the enabled flag, per the stage model above. */
    public static void setLimiterEnabled(boolean enabled) {
        PlayerConfig.setEqLimiter(enabled);
        synchronized (PlayerEqEngine.class) {
            applyLimiterLocked(enabled);
        }
    }

    /**
     * The stage write behind the Limit pill. The E1 gate on the probe's stage report is gone
     * (Phase E3b, the reader's try-anyway call): the probe reads what the bare config comes up
     * with, not what a stage write can do, so the write is attempted on every toggle and the
     * vendor's refusal — not a pre-empted call — is what greys the pill.
     *
     * <p>Phase 145 carries the switch on BOTH Limiter flags. The AOSP contract makes
     * {@code inUse} an initialization-time allocation — a stage not inUse at construction is
     * never available later — while {@code enabled} is the documented runtime gate ("true if
     * this stage is currently used to process sound"); a runtime write ships both only as
     * PARAM_LIMITER data, the Java side never rebuilds the architecture. E3b wrote
     * {@code enabled=true} at every site, so "off" rode on inUse alone — on a vendor that
     * ignores runtime inUse (this phone's libdynproc has the stage allocated, E1: limiter yes)
     * the limiter stayed on and the pill was a placebo. Both flags carrying the switch is off
     * under either reading: a vendor honoring runtime inUse keeps the old behavior, one
     * honoring only enabled now gets a real off, and one refusing the write trips
     * {@code limiterOk} — the pill greys visibly instead of silently staying on.
     */
    private static void applyLimiterLocked(boolean enabled) {
        if (effect == null || dead) {
            return;
        }
        try {
            effect.setLimiterAllChannelsTo(
                    new DynamicsProcessing.Limiter(enabled, enabled, 0, LIMITER_ATTACK_MS, LIMITER_RELEASE_MS,
                            LIMITER_RATIO, LIMITER_THRESHOLD_DB, 0f));
        } catch (IllegalArgumentException e) {
            limiterOk = false;
            degradeOnce("limiter: " + e.getMessage());
        } catch (Throwable t) {
            markDead(t);
            return;
        }
        // Phase 145's read-back diagnostic (temporary, strips when the phase closes): whether
        // the engine's own stored config reflects the flip is the cheapest signal below the
        // ear. The write just landed, so a read-back throw only logs.
        try {
            DynamicsProcessing.Config cfg = effect.getConfig();
            DynamicsProcessing.Limiter stored = cfg.getLimiterByChannelIndex(0);
            Log.d(LOG_TAG, "eq: limiter " + (enabled ? "on" : "off") + " landed, readback inUse="
                    + cfg.isLimiterInUse() + " enabled=" + (stored != null && stored.isEnabled()));
        } catch (Throwable t) {
            Log.d(LOG_TAG, "eq: limiter readback failed: " + t);
        }
    }

    /** Enables the effect when the reader's switch says on; used after attach and idempotent attaches. */
    private static void ensureEnabledLocked() {
        if (effect == null || dead) {
            return;
        }
        try {
            if (PlayerConfig.isEqEnabled() && !effect.getEnabled()) {
                effect.setEnabled(true);
                Log.d(LOG_TAG, "eq: enabled " + effectSession);
            }
        } catch (Throwable t) {
            markDead(t);
        }
    }

    /**
     * One {@link DynamicsProcessing.Config} carrying everything {@link PlayerConfig} holds: the
     * tone stage (preEQ, two bands, switched by the stored tone flag), the ten graphic bands
     * (postEQ), no MBC, and the limiter stage built in the stored switch state. Frequency
     * resolution is the variant an equalizer wants — the time-resolution variant trades filter
     * steepness for impulse response, which matters for compression, not for a curve.
     */
    private static DynamicsProcessing.Config buildConfig() {
        float[] gains = PlayerConfig.getEqGains();
        DynamicsProcessing.Config.Builder builder = new DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                CHANNELS,
                true, TONE_BANDS,
                true, BAND_HZ.length,
                false, 0,
                true);
        builder.setInputGainAllChannelsTo(PlayerConfig.getEqPreampDb());
        builder.setPreEqAllChannelsTo(new DynamicsProcessing.Eq(true, PlayerConfig.isEqToneEnabled(), TONE_BANDS));
        builder.setPostEqAllChannelsTo(new DynamicsProcessing.Eq(true, true, BAND_HZ.length));
        // Both flags carry the switch (Phase 145, the contract on applyLimiterLocked); the
        // Builder's limiterInUse topology argument above stays true — the stage stays declared,
        // enabled=false is the documented runtime gate that bypasses it.
        boolean limiterOn = PlayerConfig.isEqLimiter();
        builder.setLimiterAllChannelsTo(
                new DynamicsProcessing.Limiter(limiterOn, limiterOn, 0, LIMITER_ATTACK_MS, LIMITER_RELEASE_MS,
                        LIMITER_RATIO, LIMITER_THRESHOLD_DB, 0f));
        // The Builder takes whole stages only; the per-band EqBands are set on the built Config,
        // which carries the same AllChannelsTo setters the live effect has.
        DynamicsProcessing.Config config = builder.build();
        config.setPreEqBandAllChannelsTo(0, new DynamicsProcessing.EqBand(true, TONE_BASS_HZ, PlayerConfig.getEqBassDb()));
        config.setPreEqBandAllChannelsTo(1, new DynamicsProcessing.EqBand(true, TONE_TREBLE_HZ, PlayerConfig.getEqTrebleDb()));
        for (int i = 0; i < BAND_HZ.length; i++) {
            config.setPostEqBandAllChannelsTo(i, new DynamicsProcessing.EqBand(true, BAND_HZ[i], gains[i]));
        }
        return config;
    }

    /**
     * Learns the architecture this device's DynamicsProcessing natively comes up with, by
     * creating the effect with no config and reading its own defaults back. Vendor libs fix
     * their stage layout at creation (the Xiaomi libdynproc among them), so whatever this
     * reports is what every later attach must be built against.
     */
    private static void probeDeviceArchitecture(int sessionId) {
        DynamicsProcessing probe = null;
        try {
            probe = new DynamicsProcessing(sessionId);
            DynamicsProcessing.Config c = probe.getConfig();
            devicePreEqInUse = c.isPreEqInUse();
            devicePreEqBands = c.getPreEqBandCount();
            devicePostEqInUse = c.isPostEqInUse();
            devicePostEqBands = c.getPostEqBandCount();
            deviceLimiterInUse = c.isLimiterInUse();
            deviceChannels = Math.max(1, probe.getChannelCount());
            Log.d(LOG_TAG, "eq: device dp variant " + c.getVariant()
                    + "; preEq " + (devicePreEqInUse ? devicePreEqBands + " bands" : "off")
                    + "; postEq " + (devicePostEqInUse ? devicePostEqBands + " bands" : "off")
                    + "; limiter " + (deviceLimiterInUse ? "yes" : "no")
                    + "; channels " + deviceChannels);
        } catch (Throwable t) {
            Log.d(LOG_TAG, "eq: device probe failed: " + t);
        } finally {
            if (probe != null) {
                try {
                    probe.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * A config built on the device's own stage flags and band counts: same stages as the probe
     * reported, with our tone corners on the preEq stage when it has room for two bands and the
     * ten-band curve spread across the postEq stage at whatever resolution the device allows.
     * The band cutoffs stay ours — the count is fixed by the engine, the frequencies are not.
     */
    private static DynamicsProcessing.Config buildAdaptedConfig() {
        float[] gains = PlayerConfig.getEqGains();
        int toneBands = devicePreEqInUse ? Math.max(0, devicePreEqBands) : 0;
        int graphicBands = devicePostEqInUse ? Math.max(0, devicePostEqBands) : 0;
        DynamicsProcessing.Config.Builder builder = new DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                deviceChannels,
                toneBands > 0, toneBands,
                graphicBands > 0, graphicBands,
                false, 0,
                deviceLimiterInUse);
        builder.setInputGainAllChannelsTo(PlayerConfig.getEqPreampDb());
        builder.setPreEqAllChannelsTo(new DynamicsProcessing.Eq(true, PlayerConfig.isEqToneEnabled(), toneBands));
        builder.setPostEqAllChannelsTo(new DynamicsProcessing.Eq(true, true, graphicBands));
        // Both flags carry the switch (Phase 145, the contract on applyLimiterLocked); the
        // Builder's deviceLimiterInUse topology argument above stays as probed.
        boolean limiterOn = PlayerConfig.isEqLimiter();
        builder.setLimiterAllChannelsTo(
                new DynamicsProcessing.Limiter(limiterOn, limiterOn, 0, LIMITER_ATTACK_MS, LIMITER_RELEASE_MS,
                        LIMITER_RATIO, LIMITER_THRESHOLD_DB, 0f));
        DynamicsProcessing.Config config = builder.build();
        if (toneBands >= TONE_BANDS) {
            config.setPreEqBandAllChannelsTo(0, new DynamicsProcessing.EqBand(true, TONE_BASS_HZ, PlayerConfig.getEqBassDb()));
            config.setPreEqBandAllChannelsTo(1, new DynamicsProcessing.EqBand(true, TONE_TREBLE_HZ, PlayerConfig.getEqTrebleDb()));
        }
        for (int i = 0; i < graphicBands; i++) {
            int ours = mapDeviceBandToOurs(i, graphicBands);
            config.setPostEqBandAllChannelsTo(i, new DynamicsProcessing.EqBand(true, BAND_HZ[ours], gains[ours]));
        }
        return config;
    }

    /** Maps device band {@code i} of {@code count} onto one of our ten, evenly across the range. */
    private static int mapDeviceBandToOurs(int deviceIndex, int deviceCount) {
        if (deviceCount <= 1) {
            return (BAND_HZ.length - 1) / 2;
        }
        float scaled = deviceIndex * (BAND_HZ.length - 1) / (float) (deviceCount - 1);
        return Math.max(0, Math.min(BAND_HZ.length - 1, Math.round(scaled)));
    }

    /** How many graphic bands the live effect carries — ours by plan, the device's when adapted. */
    private static int graphicBandCount() {
        if (devicePostEqBands < 0) {
            return BAND_HZ.length;
        }
        return devicePostEqInUse ? Math.max(0, devicePostEqBands) : 0;
    }

    /** The tone knobs are only wired when some stage can carry them. */
    public static boolean toneAvailable() {
        return devicePostEqBands < 0 || (devicePreEqInUse && devicePreEqBands >= TONE_BANDS);
    }

    /**
     * True unless this device refused a limiter stage write — what the sheet greys the Limit
     * pill on. Optimistic (true) until a refusal; true again on every fresh attach.
     */
    public static boolean limiterAvailable() {
        return limiterOk;
    }

    private static void detachLocked() {
        if (effect == null && effectSession == 0) {
            return;
        }
        int wasSession = effectSession;
        releaseEffect();
        effectSession = 0;
        dead = false;
        Log.d(LOG_TAG, "eq: detach " + wasSession);
    }

    private static void releaseEffect() {
        if (effect == null) {
            return;
        }
        try {
            effect.setEnabled(false);
        } catch (Throwable ignored) {
        }
        try {
            effect.release();
        } catch (Throwable ignored) {
        }
        effect = null;
    }

    /**
     * A throw means the session died under us (track changed) or the vendor effect misbehaved;
     * either way this effect is finished. The next onSession builds a fresh one.
     */
    private static void markDead(Throwable t) {
        dead = true;
        Log.d(LOG_TAG, "eq: dead: " + t);
    }

    /** The last vendor refusal already logged, so a repeated one costs no more lines. */
    private static String lastDegradation;

    /** Logs a feature the vendor library refused once per distinct message; the engine lives on. */
    private static void degradeOnce(String message) {
        if (message == null ? lastDegradation != null : !message.equals(lastDegradation)) {
            lastDegradation = message;
            Log.d(LOG_TAG, "eq: unavailable on this device: " + message);
        }
    }

    private static float clampGain(float gainDb) {
        return Math.max(-MAX_GAIN_DB, Math.min(MAX_GAIN_DB, gainDb));
    }

    private static float[] clampGains(float[] gainsDb) {
        float[] out = new float[BAND_HZ.length];
        for (int i = 0; i < BAND_HZ.length; i++) {
            out[i] = clampGain(gainsDb == null || i >= gainsDb.length ? 0f : gainsDb[i]);
        }
        return out;
    }
}
