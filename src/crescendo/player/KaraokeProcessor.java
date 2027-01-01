package crescendo.player;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The karaoke DSP, riding the audio sink's processor chain (probe 71a): centre-channel
 * cancellation, pure DSP, no model. Anything panned dead-center — where lead vocals almost
 * always live — cancels out of the stereo pair, while the bass band of that same centre image
 * always passes, because a karaoke without bass sounds broken:
 *
 * <pre>
 * M      = (L + R) / 2                  // the centre image
 * M_low  = LP(M, lowHz)                 // the protected bass band; two or three one-poles
 * M_high = M − M_low                    // the part we are allowed to cancel
 * L'     = L − k · M_high               // k = strength/100; 0 passthrough, 1 full karaoke
 * R'     = R − k · M_high
 *        then a soft peak limiter (below) catches what the cancellation pushes toward clipping.
 * </pre>
 *
 * <p>The loop is the band-selective form {@code M' = M − k · (LP_high − LP_low)} with the upper
 * boundary left at Nyquist — LP_high is the identity, so the shipped math is unchanged and
 * Phase 82a made the low boundary a value, not new filtering. That cutoff is the popup's
 * slider: per song and per shape (aggressive remembers its own, Lite its own — no shared
 * default reproduces both presets), 60–400 Hz, defaulted to the constants below. Direction,
 * recorded so UI copy can never contradict the math: at k=1 a centred tone's kept output IS
 * the cascade response, which rises at every frequency as the cutoff rises — lowering the
 * cutoff extends cancellation down into the kick and bass; raising it preserves more bass and
 * never strengthens removal anywhere (what it re-introduces reads as low-mid mud, not the
 * singer).
 *
 * <p>The limiter replaced the first cut's fixed 1/(1+k) headroom halving: that halving kept the
 * worst case at unity but left every song −6 dB — the reader asked for the instruments back.
 * The limiter is a per-frame envelope follower on the cancelled pair: the gain drops within a
 * few milliseconds when a peak approaches the ceiling and eases back over ~120 ms, so typical
 * material plays at full loudness and only genuine peaks are shaved — bounded by construction,
 * where the fixed divisor bounded by flattening. k=0 stays bit-faithful (the passthrough branch
 * never reaches the limiter).
 *
 * <p>Known limits, accepted by the "cheap karaoke" framing: wide reverb tails and hard-panned
 * doubling leak through, and the output leans mono-ish at full strength. On a mono track the
 * centre image is the whole mix, so {@link #mono} pins the processor to passthrough and the
 * popup's switch greys out instead — cancellation there would mute everything.
 *
 * <p>On/off and strength are in-processor state: once injected, nothing touches reflection or
 * the sink again. The target eases in inside the buffer loop at a fixed slew so slider sweeps
 * do not zipper; the passthrough path (k at zero and staying there, mono, unconfigured, or an
 * unsupported encoding) is a straight copy. No allocation per buffer — the codebase rule that
 * beats everything.
 */
public final class KaraokeProcessor extends BaseAudioProcessor {

    /**
     * The two filter shapes the reader A/B-ed, both reachable from the popup: the aggressive
     * default (three poles at 120 Hz, 18 dB/oct — a 250 Hz vocal fundamental leaks ~8% into the
     * kept band, a 60 Hz kick keeps ~71%, the 100 Hz body ~45%) and the **lite** shape the
     * reader kept alongside it (two poles at 150 Hz, 12 dB/oct — the 1.12.153 tuning: a softer
     * kick and a more audible vocal residue, for people who prefer the gentler version). The
     * Lite pill flips between them per song; a fresh song always starts aggressive. Since 82a
     * these are the defaults of the per-song cutoff memory: the PlayerHook statics start here
     * and the cutoff slider moves each shape's own value inside {@link #MIN_LOW_HZ}..
     * {@link #MAX_LOW_HZ} — untouched, both presets are bit-identical to the pre-82a build.
     */
    public static final int AGGRESSIVE_CROSSOVER_HZ = 120;
    public static final int LITE_CROSSOVER_HZ = 150;

    /**
     * The cutoff slider's range (82a), logarithmic. 60 Hz is the bottom of the kick
     * fundamentals — below it removal eats audible bass; 400 Hz is above the male fundamental
     * band, where the effect degenerates into mud without gain. Female fundamentals
     * (165–255 Hz) stay inside the range at every setting.
     */
    public static final int MIN_LOW_HZ = 60;
    public static final int MAX_LOW_HZ = 400;

    /** k travels at most this far per second of audio; 0 → 1 in 25 ms, well under a zipper. */
    static final float K_SLEW_PER_SECOND = 40f;

    /**
     * The limiter's ceiling, −1 dBFS: the loudest the cancelled pair may get, whichever the
     * strength slider says.
     */
    static final float LIMITER_CEILING = 0.89f;

    /** The limiter's gain ducks within this many milliseconds of an over-ceiling peak. */
    static final float LIMITER_ATTACK_MS = 3f;

    /** ...and eases back over this many, so quiet passages stay quiet instead of pumping. */
    static final float LIMITER_RELEASE_MS = 120f;

    /** The strength the slider asked for, 0..1; volatile — written on the UI thread. */
    private volatile float targetK;

    /** The k actually applied, eased toward {@link #targetK}; touched only on the playback thread. */
    private float k;

    /** The first pole's running mean of the centre image; playback thread only. */
    private float lp1State;

    /** The second and third poles, cascaded for the 18 dB/oct skirt; playback thread only. */
    private float lp2State;
    private float lp3State;

    /**
     * The two update gains (one per shape, recomputed from the live sample rate whenever
     * {@link #lowDirty} fires — a cutoff move or a configure): {@code 1 − exp(−2π·fc/fs)} via
     * {@link #alphaFor}. The first cut used {@code exp(−2π·fc/fs)} (0.983) as the gain, which
     * is a filter above Nyquist — a wire: M_low tracked M one-to-one, M_high sat at ~0, and
     * the subtraction removed nothing while the 1/(1+k) headroom still halved the output (the
     * reader's "lowers volume and bass but vocals still very hearable", 1.12.150).
     */
    private float lpAlpha;
    private float lpAlphaLite;

    /**
     * This song's per-shape cutoffs (82a), 60..400 Hz — the aggressive shape's and the Lite
     * shape's own, written by the UI thread through {@link #setLowHz}. The plan's single
     * targetLowHz realized per mode: holding both and recomputing both alphas on a change
     * leaves no buffer where a pill flip can run with the other shape's alpha — each alpha is
     * always current for its own stored cutoff, whichever order the flip's two writes land in
     * (a shape's cutoff cannot move while that shape is inactive, so the between-write buffer
     * reads an alpha that is already right).
     */
    private volatile int lowHz = AGGRESSIVE_CROSSOVER_HZ;
    private volatile int lowHzLite = LITE_CROSSOVER_HZ;

    /**
     * Set by a cutoff write or a configure; the playback thread recomputes both one-pole gains
     * at the next buffer that reaches the loop — the {@link #modeDirty} handoff's pattern, so
     * the two threads never touch the same filter state, and the Math.exp work runs once per
     * change, never per frame. True at construction: the first DSP buffer seeds the alphas
     * from the live rate, which also covers a surviving sink's reconfigure to a new rate.
     */
    private volatile boolean lowDirty = true;

    /**
     * The filter shape this song rides — the Lite pill's per-song state, volatile: written on
     * the UI thread. A flip only moves a flag; the crossover states reset on the playback
     * thread at the next buffer (the modeDirty handoff), so the two threads never touch the
     * same filter state.
     */
    private volatile boolean lite;
    private volatile boolean modeDirty;

    /** The limiter's smoothed gain, 1 = untouched; playback thread only; reset on flush. */
    private float limiterGain = 1f;

    /** Per-frame smoothing coefficients for {@link #limiterGain}, rebuilt in {@link #onConfigure}. */
    private float limiterAttackAlpha;
    private float limiterReleaseAlpha;

    /** True once the open stream turned out single-channel; passthrough wins over everything. */
    private volatile boolean mono;

    /**
     * True when the open stream is a PCM encoding this processor does not parse (the float and
     * 16-bit pair the host's sink hands over). UnhandledAudioFormatException is a checked
     * exception, but this build's R8-stripped {@code BaseAudioProcessor.onConfigure} carries no
     * throws clause, so the override cannot declare one — instead the processor rides its own
     * passthrough path, bit-faithful, and reports nothing to the popup.
     */
    private volatile boolean unsupported;

    /** Notified on the playback thread whenever a configure reports a mono stream. */
    private volatile Runnable monoObserver;


    public KaraokeProcessor() {
        targetK = 0f;
        k = 0f;
    }

    /** The UI thread's write: 0 is off, {@code strength/100f} is the live removal amount. */
    public void setTarget(float target) {
        targetK = Math.max(0f, Math.min(1f, target));
    }

    /** The UI thread's write: the lite (two-pole, 150 Hz) shape against the aggressive default. */
    public void setLite(boolean next) {
        if (lite != next) {
            lite = next;
            modeDirty = true;
        }
    }

    /**
     * The UI thread's write (82a): which shape's cutoff moved and its new value, clamped to
     * the slider's range. A real change only marks {@link #lowDirty}; the playback thread does
     * the Math.exp work at the next buffer, on its own side of the volatile handoff.
     */
    public void setLowHz(boolean forLite, int hz) {
        int clamped = Math.max(MIN_LOW_HZ, Math.min(MAX_LOW_HZ, hz));
        if (forLite) {
            if (clamped != lowHzLite) {
                lowHzLite = clamped;
                lowDirty = true;
            }
        } else if (clamped != lowHz) {
            lowHz = clamped;
            lowDirty = true;
        }
    }

    /** Whether the open stream is mono (or nothing is open yet — that reads as stereo-capable). */
    public boolean isMono() {
        return mono;
    }

    /** The popup's mono hook, posted on by {@link #onConfigure}; may be null. */
    public void setMonoObserver(Runnable observer) {
        monoObserver = observer;
    }


    @Override
    public AudioProcessor.AudioFormat onConfigure(AudioProcessor.AudioFormat inputAudioFormat) {
        // media3's AudioFormat.encoding carries the platform values; C's own constants are
        // R8-stripped off this host build, so the platform names are what compiles.
        unsupported = inputAudioFormat.encoding != android.media.AudioFormat.ENCODING_PCM_FLOAT
                && inputAudioFormat.encoding != android.media.AudioFormat.ENCODING_PCM_16BIT;
        mono = inputAudioFormat.channelCount != 2;
        if (mono && monoObserver != null) {
            // The observer is the controller's posted runnable; it must never be able to take
            // the audio pipeline down with it.
            try {
                monoObserver.run();
            } catch (Throwable ignored) {
            }
        }
        if (!mono) {
            // The low-pass alphas are the cutoff's business now (82a): rate-derived state, so
            // a configure invalidates them and the first buffer that reaches the loop rebuilds
            // them from the live rate through the lowDirty handoff. The limiter's alphas have
            // no user-facing value and stay computed here.
            lowDirty = true;
            limiterAttackAlpha = 1f - (float) Math.exp(-1000.0 / (LIMITER_ATTACK_MS * inputAudioFormat.sampleRate));
            limiterReleaseAlpha = 1f - (float) Math.exp(-1000.0 / (LIMITER_RELEASE_MS * inputAudioFormat.sampleRate));
        }
        return inputAudioFormat;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        inputBuffer.order(ByteOrder.nativeOrder());

        // The empty drive: processData constantly feeds the stage EMPTY_BUFFER to drain pending
        // output and at end-of-stream, and on a never-filled processor (buffer still the
        // zero-capacity EMPTY_BUFFER) replaceOutputBuffer(0) would return that shared static —
        // the next drive's put would then be a ByteBuffer put from itself, which throws on the
        // playback thread, errors the player and leaves the song stuck at its first frame (the
        // 1.12.147 freeze). An empty drive leaves the output buffer as it is: empty, nothing
        // pending. The reference TeeAudioProcessor does exactly this.
        if (inputBuffer.remaining() == 0) {
            return;
        }

        // The rhythm feed (Phase 105): a read-only copy of the pre-DSP mix for the background's
        // beat detection, riding this processor's own input — no second AudioProcessor exists
        // and the one-processor-per-sink rule stands literally. It runs for every state of the
        // karaoke itself (off, mono, passthrough all still feed — the common case is rhythm on
        // with the karaoke off), it never consumes or repositions the buffer (the downmix
        // reads through a duplicate with absolute gets), and every step inside degrades to
        // "not fed this time": a rhythm bug must never take the karaoke's audio down.
        if (inputAudioFormat != AudioProcessor.AudioFormat.NOT_SET) {
            RhythmController.feed(this, inputBuffer, inputAudioFormat.channelCount,
                    inputAudioFormat.encoding, inputAudioFormat.sampleRate);
        }

        ByteBuffer output = replaceOutputBuffer(inputBuffer.remaining());
        output.order(ByteOrder.nativeOrder());

        // Off and settled, a mono track, an encoding we do not parse, or a stream the pipeline
        // has not (re)configured yet — the previous sink's asynchronous teardown resets this
        // class's format to NOT_SET and its stale active list can still drive us with real
        // buffers: the original mix, bit-faithful, straight copy. The NOT_SET case must never
        // reach the DSP loop: the slew divides by sampleRate, and NOT_SET carries −1.
        if (mono || unsupported || inputAudioFormat == AudioProcessor.AudioFormat.NOT_SET
                || (k == 0f && targetK == 0f)) {
            output.put(inputBuffer).flip();
            return;
        }

        if (modeDirty) {
            // A Lite flip changes the crossover and the pole count: the running means of the
            // old shape are the wrong memory for the new one. Reset here, on the playback
            // thread, instead of in the setter.
            modeDirty = false;
            lp1State = 0f;
            lp2State = 0f;
            lp3State = 0f;
        }
        if (lowDirty) {
            // A cutoff move (82a) or a fresh configure: the one-pole gains are rate-derived,
            // so both are rebuilt here on the playback thread — the same two-thread separation
            // as the modeDirty handoff above, two Math.exp calls per change, nothing per frame.
            lowDirty = false;
            lpAlpha = alphaFor(lowHz, inputAudioFormat.sampleRate);
            lpAlphaLite = alphaFor(lowHzLite, inputAudioFormat.sampleRate);
        }
        boolean liteMode = lite;
        float alpha = liteMode ? lpAlphaLite : lpAlpha;
        boolean thirdPole = !liteMode;
        float frameK = k;
        float slew = K_SLEW_PER_SECOND / inputAudioFormat.sampleRate;
        if (inputAudioFormat.encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            int frames = inputBuffer.remaining() / 8;
            for (int i = 0; i < frames; i++) {
                frameK = ramp(frameK, slew);
                float l = inputBuffer.getFloat();
                float r = inputBuffer.getFloat();
                float m = 0.5f * (l + r);
                lp1State += alpha * (m - lp1State);
                lp2State += alpha * (lp1State - lp2State);
                float low = lp2State;
                if (thirdPole) {
                    lp3State += alpha * (lp2State - lp3State);
                    low = lp3State;
                }
                float high = m - low;
                l -= frameK * high;
                r -= frameK * high;
                float peak = Math.max(Math.abs(l), Math.abs(r));
                float targetGain = peak > LIMITER_CEILING ? LIMITER_CEILING / peak : 1f;
                limiterGain += (targetGain - limiterGain)
                        * (targetGain < limiterGain ? limiterAttackAlpha : limiterReleaseAlpha);
                output.putFloat(l * limiterGain);
                output.putFloat(r * limiterGain);
            }
        } else {
            int frames = inputBuffer.remaining() / 4;
            for (int i = 0; i < frames; i++) {
                frameK = ramp(frameK, slew);
                float l = inputBuffer.getShort() / 32768f;
                float r = inputBuffer.getShort() / 32768f;
                float m = 0.5f * (l + r);
                lp1State += alpha * (m - lp1State);
                lp2State += alpha * (lp1State - lp2State);
                float low = lp2State;
                if (thirdPole) {
                    lp3State += alpha * (lp2State - lp3State);
                    low = lp3State;
                }
                float high = m - low;
                l -= frameK * high;
                r -= frameK * high;
                float peak = Math.max(Math.abs(l), Math.abs(r));
                float targetGain = peak > LIMITER_CEILING ? LIMITER_CEILING / peak : 1f;
                limiterGain += (targetGain - limiterGain)
                        * (targetGain < limiterGain ? limiterAttackAlpha : limiterReleaseAlpha);
                output.putShort((short) Math.max(-32768, Math.min(32767, Math.round(l * limiterGain * 32767f))));
                output.putShort((short) Math.max(-32768, Math.min(32767, Math.round(r * limiterGain * 32767f))));
            }
        }
        k = frameK;
        // The output contract (BaseAudioProcessor.replaceOutputBuffer): the buffer arrives
        // positioned for writing — position 0, limit capacity — and must be flipped before the
        // pipeline reads it through getOutput(). Every filled buffer handed out unflipped is
        // still positioned for writing (position == limit, zero remaining), so the pipeline
        // reads this stage as permanently empty and the decoded audio is swallowed; and a
        // zero-byte drive re-arms the previous fill through the buffer's clear() (limit back at
        // capacity), which the sink then re-writes to the AudioTrack forever. 1.12.131–1.12.145
        // shipped without this flip: that is the whole story of the looping ~20 ms buzz and of
        // the 1.12.145 silence with frozen progress — not the injection route, not the DSP.
        output.flip();
    }

    /** One frame of the ease toward {@link #targetK} at the fixed slew; k never leaves [0, 1]. */
    private float ramp(float current, float slew) {
        float target = targetK;
        if (current < target) {
            return Math.min(1f, Math.max(0f, Math.min(target, current + slew)));
        }
        if (current > target) {
            return Math.max(0f, Math.min(target, current - slew));
        }
        return current;
    }

    /**
     * The one-pole update gain for a cutoff at a sample rate: {@code 1 − exp(−2π·fc/fs)} — the
     * standard first-order low-pass alpha, and the exact expression {@link #onConfigure} used
     * to compute the defaults before 82a, so the seeded values stay bit-identical.
     */
    private static float alphaFor(int hz, int sampleRate) {
        return 1f - (float) Math.exp(-2.0 * Math.PI * hz / sampleRate);
    }

    /**
     * Always active once configured: the pipeline holds this processor from the one injection
     * configure onward, and the passthrough branch inside {@link #queueInput} is what off and
     * mono cost — a copy, nothing more. isActive flipping would want a reconfigure we do not do.
     */
    @Override
    public boolean isActive() {
        return inputAudioFormat != AudioProcessor.AudioFormat.NOT_SET;
    }

    @Override
    public void onFlush() {
        // A seek keeps the effect (per-song state), but the crossover's running means of a
        // half-second-old centre image must not bleed into the new position, and the limiter's
        // envelope belongs to the old position's level too.
        lp1State = 0f;
        lp2State = 0f;
        lp3State = 0f;
        limiterGain = 1f;
        // The rhythm analyzer re-primes from the next fed buffer (a seek re-locks its tempo in
        // a few seconds rather than reading a stale grid against a jumped position). The
        // current-sink gate inside keeps a crossfade's outgoing player from wiping the new
        // track's history — RhythmController decides.
        RhythmController.onFlush(this);
    }

    @Override
    public void onReset() {
        lp1State = 0f;
        lp2State = 0f;
        lp3State = 0f;
        limiterGain = 1f;
        // A reset is a dead stream's teardown: the next one starts silent regardless of what
        // the slider said, and the applied format is gone until the next flush anyway.
        k = 0f;
        // The analyzer's teardown twin (same gate): a released sink leaves nothing behind.
        RhythmController.onFlush(this);
    }
}
