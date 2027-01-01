package crescendo.player;

import android.util.Log;

import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.AudioProcessorChain;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;

import java.lang.reflect.Field;
import java.util.HashMap;

/**
 * Gets the karaoke processor into the host player's audio output (probe 71a): the EQ's
 * DynamicsProcessing cannot do phase inversion, so the processor rides the audio sink's
 * {@code AudioProcessorChain} instead — wrapped once per sink, delegated everywhere, appended
 * to the list every pipeline rebuild consults. After that, on/off/strength are in-processor
 * state and this class idles.
 *
 * <p>The wrap is redone on every track bind rather than once, because Telegram's player does
 * not outlive a track: the audio session changes per song, and with it the sink and its
 * unwrapped chain (the 1.12.142–144 cuts kept a one-time wrap and lost it at the first track
 * change). A bind fires before the codec opens, so the wrap lands ahead of the configure that
 * builds the track's pipeline.
 *
 * <p>Nothing here ever mutates a running sink's state. The 2026-10-28 audio-path audit
 * (media3 1.8.1 sources, {@code DefaultAudioSink} + {@code AudioProcessingPipeline}) closed the
 * question the 1.12.131–1.12.146 cuts left open: the chain's processor list is read in exactly
 * one place — {@code DefaultAudioSink.configure} — so there is no notified mid-stream route, and
 * every hand-driven reconfigure, promote and sink replacement was never going to be the answer.
 * The wrapper simply has to be in place before the pipeline is built, which the bind hook
 * guarantees, and activation is then a plain field write the playback thread reads. The freeze
 * and the buzz those cuts saw were not the path: {@code KaraokeProcessor.queueInput} shipped
 * without flipping its output buffer, so the pipeline read the stage as permanently empty and
 * a zero-byte drive re-armed the previous fill as stale output — the sink looped the last
 * ~20 ms or swallowed the track whole. Fixing the flip surfaced the second processor bug: an
 * empty drive on a never-filled processor handed the pipeline the shared EMPTY_BUFFER static
 * back as output, and the next drive put from it into itself — an IllegalArgumentException on
 * the playback thread, the player errored and released (1.12.147's frozen song). Both are
 * in-processor contract bugs, fixed in 1.12.147 and 1.12.148; the bind-time wrap itself was
 * sound from the start.
 *
 * <p>The host is androidx.media3, R8-stripped: the field names below survive on this build,
 * and every step degrades to "not wrapped this time" rather than throwing.
 */
final class KaraokeController {

    /** The tag the device loop greps for; {@link LyricsLog} keeps the Logs-page twin. */
    private static final String LOG_TAG = "Crescendo";

    /**
     * The latest wrapped sink's processor. One instance per sink — never a singleton: the
     * previous track's sink is torn down asynchronously (its pipeline reset wipes its
     * processors' formats) while the new track's pipeline is already configuring, and with a
     * shared instance the teardown zeroed the format the new pipeline had just applied. The
     * next queueInput then divided the slew by sampleRate −1, k ran away to −4.9M (40 per
     * frame, 123264 frames — the exact number the probes caught), and with k stuck far below
     * zero the output was (L − k·high)/(1+k) ≈ −high: the inverted high band at full scale —
     * a "boost" that ignored the toggle, because k could never climb back to the passthrough
     * gate at 0.0009 per frame (34 hours). Per-sink instances make the teardown race somebody
     * else's state; the NOT_SET guard in the processor backs it up.
     */
    private static volatile KaraokeProcessor current;

    /** The popup's pending mono hook, carried onto whichever processor is current. */
    private static volatile Runnable monoListener;

    /** The wrap that just seated a fresh sink's processor makes it the one the UI drives. */
    private static void becameCurrent(KaraokeProcessor processor) {
        current = processor;
        Runnable listener = monoListener;
        if (listener != null) {
            processor.setMonoObserver(onUiThread(listener));
        }
    }

    /**
     * The popup's hook always lands on the UI thread. The processor notifies from the playback
     * thread (onConfigure), and a view driven from there throws inside the audio pipeline.
     */
    private static Runnable onUiThread(Runnable listener) {
        return () -> AndroidUtilities.runOnUIThread(listener);
    }

    /**
     * Whether a processor is the current sink's own — the rhythm feed's gate (Phase 105): only
     * the sink actually playing feeds the analyzer, so a crossfade's outgoing player neither
     * interleaves a second track into the analysis nor wipes the new one's tempo history with
     * its terminal flush. One volatile compare on the playback thread.
     */
    static boolean isCurrent(KaraokeProcessor processor) {
        return current == processor;
    }

    /** The popup registers itself while on screen and clears on detach. */
    static void setMonoListener(Runnable listener) {
        monoListener = listener;
        KaraokeProcessor processor = current;
        if (processor != null) {
            processor.setMonoObserver(listener == null ? null : onUiThread(listener));
        }
    }

    /**
     * The plugin's stop or retire. The processor stays in the host's sink chain - the host owns
     * that chain until the next track rebuilds it - so it is sent to passthrough, and nothing
     * of this generation keeps a reference to it. Without this, disabling the plugin with
     * karaoke on left the removal running with no UI left to turn it off.
     */
    static void shutdownForStop() {
        clearForNewTrack();
        KaraokeProcessor processor = current;
        if (processor != null) {
            processor.setMonoObserver(null);
        }
        current = null;
        monoListener = null;
    }

    private KaraokeController() {
    }

    /**
     * Applies the per-song state the PlayerHook statics hold. Called on the UI thread. If the
     * sink is not wrapped yet, this binds one on — a track whose pipeline was already built
     * without the processor misses the effect until the next track; every track after the
     * bind hears it.
     */
    static void apply(boolean on, int strength) {
        // With the bind-time wrap in place the current sink's processor sits in that track's
        // pipeline from its first configure, so activation is exactly this: a target write the
        // playback thread reads on the next queued buffer. Nothing here touches reflection or
        // the sink.
        KaraokeProcessor processor = current;
        if (processor != null) {
            processor.setTarget(on ? strength / 100f : 0f);
        }
    }

    /** The Lite pill: the gentler two-pole crossover for this song, per-song like the switch. */
    static void applyLite(boolean lite) {
        KaraokeProcessor processor = current;
        if (processor != null) {
            processor.setLite(lite);
        }
    }

    /**
     * The cutoff slider (82a): which shape's low-pass boundary moved and its new value,
     * per-song like everything here. A plain volatile write on the processor — the playback
     * thread picks it up at the next buffer, nothing touches the sink.
     */
    static void applyLowHz(boolean lite, int hz) {
        KaraokeProcessor processor = current;
        if (processor != null) {
            processor.setLowHz(lite, hz);
        }
    }

    /** A new track arrived: the effect is per-song, so it always goes quiet. Strength resets on the PlayerHook side. */
    static void clearForNewTrack() {
        KaraokeProcessor processor = current;
        if (processor != null) {
            processor.setTarget(0f);
            // A sink that survived into the next song (the wrap is idempotent) must not carry
            // its filter shape over — the fresh-sink case is born lite-off anyway.
            processor.setLite(false);
            // The cutoffs are per-song too (82a): back to the defaults for both shapes, so a
            // surviving sink's processor matches the fresh-sink and fresh-static state.
            processor.setLowHz(false, KaraokeProcessor.AGGRESSIVE_CROSSOVER_HZ);
            processor.setLowHz(true, KaraokeProcessor.LITE_CROSSOVER_HZ);
        }
    }

    /**
     * The track-bind hook, from PlayerHook's {@code messagePlayingDidStart} observer: wraps
     * the (possibly fresh) player's sink before its codec opens and builds the track's
     * pipeline. Cheap and idempotent — an already-wrapped sink costs one field read.
     */
    static void ensureWrappedForBind() {
        ensureWrapped(resolveExoPlayer());
    }

    /**
     * The prepare-time wrap (the 2026-11-05 crossfade follow-up), from PlayerHook's
     * {@code preparePlayer} hook: 13.1.1's crossfade prepares the next track's player while
     * the old one fades, so by the time the bind notification fires the fresh sink's
     * processing pipeline is already built — the bind-time wrap landed after it and the
     * track's pipeline carried no processor at all (the reader's "random but persists until
     * restart": crossfaded transitions lose the race, cold starts win it, and the EQ survives
     * because DynamicsProcessing attaches to the session, not the pipeline). {@code
     * preparePlayer}'s return is the sanctioned moment one step earlier — the sink exists but
     * no configure has consulted its chain yet. The bind-time wrap stays as the fallback;
     * idempotent per sink, so a double pass is free.
     */
    static void ensureWrappedForPlayer(Object exoPlayer) {
        ensureWrapped(exoPlayer);
    }

    /** Whether the open stream is mono; unknown until a configure reached the processor reads as capable. */
    static boolean isMono() {
        KaraokeProcessor processor = current;
        return processor != null && processor.isMono();
    }

    /** The shared music player's ExoPlayer, by the same walk the EQ and the speed hooks use. */
    private static Object resolveExoPlayer() {
        try {
            MediaController mc = MediaController.getInstance();
            MessageObject mo = mc.getPlayingMessageObject();
            if (mo == null || !mo.isMusic()) {
                return null;
            }
            Field audioPlayerField = MediaController.class.getDeclaredField("audioPlayer");
            audioPlayerField.setAccessible(true);
            Object videoPlayer = audioPlayerField.get(mc);
            if (videoPlayer == null) {
                return null;
            }
            Field playerField = videoPlayer.getClass().getDeclaredField("player");
            playerField.setAccessible(true);
            return playerField.get(videoPlayer);
        } catch (Throwable t) {
            Log.d(LOG_TAG, "karaoke: player resolve failed: " + t);
            return null;
        }
    }

    private static synchronized void ensureWrapped(Object exoPlayer) {
        try {
            if (exoPlayer == null) {
                return;
            }
            Object sink = PlayerHook.audioSinkForPlayer(exoPlayer);
            if (sink == null) {
                return;
            }
            Field chainField = findChainField(sink);
            if (chainField == null) {
                Log.d(LOG_TAG, "karaoke: no chain field on " + sink.getClass().getName());
                return;
            }
            Object original = chainField.get(sink);
            if (!(original instanceof AudioProcessorChain)) {
                Log.d(LOG_TAG, "karaoke: chain value is not an AudioProcessorChain");
                return;
            }
            if (!(original instanceof Chain)) {
                chainField.set(sink, new Chain((AudioProcessorChain) original));
                Log.d(LOG_TAG, "karaoke: chain wrapped");
            }
        } catch (Throwable t) {
            Log.d(LOG_TAG, "karaoke: wrap failed: " + t);
        }
    }

    // The named chain-field resolution per sink class (Phase 149 F11): findChainField runs per
    // wrap attempt and the sink walk's hasChainField asks it per candidate, so the named route
    // resolves once per class. The shape fallback below stays per call on purpose — its pick
    // reads the field's VALUE (an interface instance), which a fresh sink may not hold yet.
    private static final HashMap<String, Field> NAMED_CHAIN_FIELDS = new HashMap<>();

    /**
     * The sink's chain field: by name first — {@code audioProcessorChain} on this build — and
     * by shape second, a field whose value implements the interface, in case a build renames it.
     */
    private static Field findChainField(Object sink) {
        String owner = sink.getClass().getName();
        if (NAMED_CHAIN_FIELDS.containsKey(owner)) {
            Field named = NAMED_CHAIN_FIELDS.get(owner);
            if (named != null) {
                return named;
            }
        } else {
            Field found = null;
            try {
                for (Class<?> c = sink.getClass(); c != null; c = c.getSuperclass()) {
                    try {
                        Field f = c.getDeclaredField("audioProcessorChain");
                        f.setAccessible(true);
                        found = f;
                        break;
                    } catch (NoSuchFieldException ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            NAMED_CHAIN_FIELDS.put(owner, found);
            if (found != null) {
                return found;
            }
        }
        for (Class<?> c = sink.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    if (f.get(sink) instanceof AudioProcessorChain) {
                        return f;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /**
     * Whether the sink carries the processor chain the wrap needs — the full
     * {@link #findChainField} logic (named field or interface-valued field). Phase 112's sink
     * walk asks this to tell a chain-bearing sink from a chain-less forwarder, so the two
     * classes share one definition of "chain-bearing" instead of drifting.
     */
    static boolean hasChainField(Object sink) {
        return findChainField(sink) != null;
    }

    /** The same named-field read PlayerHook's session walk uses, kept local so the two stay decoupled. */
    private static Object readField(Object target, String name) {
        try {
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(target);
                } catch (NoSuchFieldException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * The wrapper that rides the {@code audioProcessorChain} field: delegates all five methods
     * to the original chain — speed changes keep working because sonic lives inside the
     * original chain's processor list, the same instances every pipeline holds — and appends
     * <em>its own</em> karaoke processor to the list the sink builds its pipelines from. One
     * instance per sink: the previous track's asynchronous teardown resets its own pipeline's
     * processors and must not reach this track's.
     */
    private static final class Chain implements AudioProcessorChain {

        private final AudioProcessorChain original;

        /** This sink's own DSP; {@link #becameCurrent} hands it the UI when the wrap lands. */
        private final KaraokeProcessor processor = new KaraokeProcessor();

        Chain(AudioProcessorChain original) {
            this.original = original;
            KaraokeController.becameCurrent(processor);
        }

        @Override
        public PlaybackParameters applyPlaybackParameters(PlaybackParameters playbackParameters) {
            return original.applyPlaybackParameters(playbackParameters);
        }

        @Override
        public boolean applySkipSilenceEnabled(boolean skipSilenceEnabled) {
            return original.applySkipSilenceEnabled(skipSilenceEnabled);
        }

        @Override
        public AudioProcessor[] getAudioProcessors() {
            AudioProcessor[] processors = original.getAudioProcessors();
            AudioProcessor[] withKaraoke = new AudioProcessor[processors.length + 1];
            System.arraycopy(processors, 0, withKaraoke, 0, processors.length);
            withKaraoke[processors.length] = processor;
            return withKaraoke;
        }

        @Override
        public long getMediaDuration(long playoutDuration) {
            return original.getMediaDuration(playoutDuration);
        }

        @Override
        public long getSkippedOutputFrameCount() {
            return original.getSkippedOutputFrameCount();
        }
    }
}
