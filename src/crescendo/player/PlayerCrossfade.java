package crescendo.player;

import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.util.Log;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.CastSync;
import org.telegram.ui.Components.VideoPlayer;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * Phase 77a: the crossfade. A faithful port of @zwylair's zwyCrossfade 1.0.0
 * (other-plugins/integrate/zwyCrossfade.plugin — credited in PROJECT.md per its header),
 * reimplemented in Java inside this dex instead of a second plugin the reader would keep
 * updated. Same hooks, same private fields, same constants; the {@code :NNN} markers in the
 * comments are the source file's lines.
 *
 * <p>The shape: the {@link #onPlayMessageBefore playMessage before-hook} records how long the
 * coming switch should fade — the end-of-track watcher's auto value when the watcher initiated
 * the switch, else the manual duration. The {@link #onCleanupPlayerBefore cleanupPlayer
 * before-hook} carries the load-bearing trick: it nulls the host's {@code audioPlayer} field so
 * the host's own cleanup skips its 300 ms fade-out and release, then takes the stolen player
 * over as a {@link FadeOut} job. The {@link #onPlayMessageAfter playMessage after-hook} starts a
 * {@link FadeIn} on the fresh player and restarts the watcher; the {@link #onPauseMessageAfter
 * pauseMessage after-hook} hurries fade-outs and seeds the reached volume into the host's own
 * pause fade. {@link PlayerHook#hookCrossfade} registers the three Xposed hooks.
 *
 * <p>Every hook body is gated on {@link PlayerConfig#isCrossfadeEnabled()} — the pitch hook's
 * pattern — but the gate sits on fade <i>creation</i> only: a fade already in flight runs to
 * its end after the switch goes off, and {@link #setEnabled(boolean) disabling} mid-fade runs
 * the source's own shutdown semantics (release the fade-outs, restore the fade-in, stop the
 * watcher), so a disabled plugin never leaves a half-faded volume behind.
 */
final class PlayerCrossfade {
    private static final String LOG_TAG = "Crescendo";

    // Slider stops in seconds (source :171-172); 0 turns the manual switch's transition off.
    static final int[] AUTO_DURATIONS = {1, 2, 3, 5, 8, 12};
    static final int[] MANUAL_DURATIONS = {0, 1, 2, 3, 4, 5};

    private static final long TICK_MS = 30;                    // :174
    private static final long NATIVE_FADE_MS = 300;            // :175, the host's own fade
    private static final long MIN_AUTO_FADE_MS = 500;          // :176
    private static final long FADE_IN_START_TIMEOUT_MS = 3000; // :177 (seconds there)

    // MediaController focus/repeat constants (source :180-183).
    private static final int AUDIO_NO_FOCUS_CAN_DUCK = 1;
    private static final float VOLUME_DUCK = 0.2f;
    private static final int REPEAT_MODE_NONE = 0;
    private static final int REPEAT_MODE_ONE = 2;

    // The seven private MediaController members (source MC :221-271). Resolution failures are
    // logged once; a failed read answers "not playing", the source's own fallback.
    private static Field audioPlayerField;
    private static Field audioVolumeField;
    private static Field audioVolumeAnimatorField;
    private static Field audioFocusField;
    private static Field reporterField;
    private static Field shuffledPlaylistField;
    private static Field forceLoopField;
    private static boolean fieldsResolved;

    // The crossfader (source Crossfader :434-503). pending is set while playMessage is about to
    // clean up the previous music player; taken once that player was taken over; auto is set
    // only while the watcher is switching tracks itself.
    private static volatile long autoFadeMs;
    private static volatile long pendingFadeMs;
    private static volatile long takenFadeMs;
    private static FadeIn fadeIn;
    private static final ArrayList<FadeOut> fadeOuts = new ArrayList<>();
    private static boolean ticking;
    private static boolean active = true;

    // The end-of-track watcher (source EndOfTrackWatcher :506-573): a token bumps to invalidate
    // every scheduled poll, the same shape the source's self-reposting token uses.
    private static int watcherToken;

    private PlayerCrossfade() {
    }

    // -----------------------------------------------------------------------------------------
    // Hook bodies (PlayerHook's three XC_MethodHooks delegate here, already gated on the switch)
    // -----------------------------------------------------------------------------------------

    /** playMessage before (source :580-592): how long is the coming switch allowed to fade. */
    static void onPlayMessageBefore(Object controller, Object message) {
        pendingFadeMs = 0;
        takenFadeMs = 0;
        if (!(message instanceof MessageObject) || !((MessageObject) message).isMusic()) {
            return;
        }
        MessageObject current = ((MediaController) controller).getPlayingMessageObject();
        if (current == null || !current.isMusic() || isCastActive()) {
            return;
        }
        pendingFadeMs = autoFadeMs > 0 ? autoFadeMs : getManualFadeMs();
    }

    /**
     * cleanupPlayer before (source :595-628): the takeover. Nulling {@code audioPlayer} makes
     * the host's cleanup skip its own 300 ms fade-out and release while the rest of it runs as
     * usual; a failed field write abandons the takeover and lets the host's own path run.
     */
    static void onCleanupPlayerBefore(Object controller) {
        long fadeMs = pendingFadeMs;
        pendingFadeMs = 0;
        hurryFadeOuts();
        cancelFadeIn();
        if (fadeMs <= 0) {
            return;
        }
        VideoPlayer player = audioPlayer();
        if (player == null || !player.isPlaying()) {
            return;
        }
        float startVolume = audioVolume(1.0f);
        try {
            // with no audioPlayer cleanupPlayer skips its own 300 ms fade out & release (:611)
            setAudioPlayer(null);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: failed to take over the player, offtg behavior stands: " + t);
            return;
        }
        try {
            cancelNativeVolumeAnimator();
            destroyListenReporter();
            player.allowMultipleInstances = true;
            player.setAudioVisualizerDelegate(MUTED_VISUALIZER);
            MessageObject current = ((MediaController) controller).getPlayingMessageObject();
            if (current != null) {
                Theme.unrefAudioVisualizeDrawable(current);
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: takeover side work failed: " + t);
        }
        Log.d(LOG_TAG, "crossfade: took over the player, fading out for " + fadeMs + " ms");
        addFadeOut(player, startVolume, fadeMs);
        takenFadeMs = fadeMs;
    }

    /** playMessage after (source :631-650): restart the watcher, start the fade-in. */
    static void onPlayMessageAfter(Object controller, Object message, boolean result) {
        long fadeMs = takenFadeMs;
        pendingFadeMs = 0;
        takenFadeMs = 0;

        if (message instanceof MessageObject && ((MessageObject) message).isMusic()) {
            watcherStart();
        }
        if (fadeMs <= 0) {
            return;
        }
        VideoPlayer player = audioPlayer();
        if (player == null || !result) {
            hurryFadeOuts();
            return;
        }
        cancelNativeVolumeAnimator();
        startFadeIn(player, fadeMs);
        Log.d(LOG_TAG, "crossfade: fading in for " + fadeMs + " ms");
    }

    /**
     * pauseMessage after (source :653-670): hurry the fade-outs, cancel the fade-in and seed
     * its reached volume into the host's running pause fade, so the handoff has no jump.
     */
    static void onPauseMessageAfter(boolean result) {
        if (!result) {
            return;
        }
        hurryFadeOuts();
        Float volume = cancelFadeIn();
        if (volume == null) {
            return;
        }
        ValueAnimator animator = audioVolumeAnimator();
        if (animator != null && animator.isRunning()) {
            animator.setFloatValues(new float[]{volume, 0.0f});
        }
        VideoPlayer player = audioPlayer();
        if (player != null) {
            setAudioVolume(volume);
            player.setVolume(duckFactor() * volume);
        }
    }

    // -----------------------------------------------------------------------------------------
    // The switch
    // -----------------------------------------------------------------------------------------

    /**
     * The settings switch, live. On: the watcher starts on the current track, so a track about
     * to end is crossfaded at once (the source's load-time {@code watcher.start}). Off: the
     * source's unload shutdown (source :501-503) — every fade-out released, the fade-in
     * restored to 1.0, the watcher stopped; the next switch is the host's hard one.
     */
    static void setEnabled(boolean on) {
        AndroidUtilities.runOnUIThread(() -> {
            if (on) {
                active = true;
                watcherStart();
            } else {
                active = false;
                watcherStop();
                finishAll();
            }
        });
    }

    /** {@link PlayerHook#stop}'s teardown: hooks are gone, so must the watcher and fades be. */
    static void shutdown() {
        active = false;
        watcherStop();
        AndroidUtilities.runOnUIThread(() -> {
            finishAll();
            ticking = false;
        });
    }

    // -----------------------------------------------------------------------------------------
    // The end-of-track watcher
    // -----------------------------------------------------------------------------------------

    /** The load-time start (source on_plugin_load's {@code watcher.start}, :707). */
    static void startWatcherForLoad() {
        AndroidUtilities.runOnUIThread(PlayerCrossfade::watcherStart);
    }

    private static void watcherStart() {
        watcherToken++;
        scheduleWatcher(watcherToken, 0);
    }

    private static void watcherStop() {
        watcherToken++;
    }

    private static void scheduleWatcher(final int token, long delay) {
        AndroidUtilities.runOnUIThread(() -> watcherTick(token), delay);
    }

    private static void watcherTick(int token) {
        if (token != watcherToken) {
            return;
        }
        Long delay;
        try {
            delay = watcherCheck();
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: watcher error: " + t);
            delay = 1000L;
        }
        if (delay != null) {
            scheduleWatcher(token, delay);
        }
    }

    /**
     * The poll itself (source _check :533-573). Returns the next delay, or null to stop — the
     * idle exits (no music, switch off) end the loop instead of idling, the Phase 65A rule.
     */
    private static Long watcherCheck() {
        MediaController controller = MediaController.getInstance();
        MessageObject message = controller.getPlayingMessageObject();
        if (message == null || !message.isMusic() || !PlayerConfig.isCrossfadeEnabled()) {
            return null;
        }
        if (controller.isMessagePaused() || isCastActive()) {
            return 500L;
        }
        VideoPlayer player = audioPlayer();
        if (player == null) {
            return 500L;
        }
        long duration = player.getDuration();
        long position = player.getCurrentPosition();
        if (duration <= 0 || position < 0) {
            return 250L;
        }

        float speed = Math.max(player.getPlaybackSpeed(), 0.1f);
        long remaining = (long) ((duration - position) / speed);

        // Short tracks should not be eaten by the transition completely (source :556).
        long fadeMs = Math.min(getAutoFadeMs(), (long) (duration / speed / 3f));
        if (fadeMs < MIN_AUTO_FADE_MS) {
            return 1000L;
        }

        long gap = remaining - fadeMs;
        if (gap > 0) {
            // Adaptive on the gap, clamped to the source's 40..1000 ms (source :562).
            return Math.min(Math.max(gap / 2, 40L), 1000L);
        }

        if (!canAutoAdvance(controller)) {
            return 500L;
        }
        Log.d(LOG_TAG, "crossfade: " + remaining + " ms left, starting the next track");
        autoFadeMs = Math.max(Math.min(fadeMs, remaining), NATIVE_FADE_MS);
        try {
            controller.playNextMessage();
        } finally {
            autoFadeMs = 0;
        }
        return 500L;
    }

    /**
     * Mirrors {@code playNextMessageWithoutOrder(byStop=true)} (source can_auto_advance
     * :320-342): true only if the host itself would start another track — repeat-one
     * respected, the next track must be music and available.
     */
    private static boolean canAutoAdvance(MediaController controller) {
        ArrayList<MessageObject> playlist = SharedConfig.shuffleMusic
                ? shuffledPlaylist() : controller.getPlaylist();
        if (playlist == null || playlist.size() < 2) {
            return false;
        }
        boolean forceLoop = forceLoopCurrentPlaylist(false);
        if (SharedConfig.repeatMode == REPEAT_MODE_ONE && !forceLoop) {
            return false;
        }
        int size = playlist.size();
        int currentIndex = controller.getPlayingMessageObjectNum();
        if (currentIndex < 0 || currentIndex >= size) {
            return false;
        }
        int nextIndex = currentIndex + (SharedConfig.playOrderReversed ? 1 : -1);
        if (nextIndex < 0 || nextIndex >= size) {
            if (SharedConfig.repeatMode == REPEAT_MODE_NONE && !forceLoop) {
                return false;
            }
            nextIndex = nextIndex >= size ? 0 : size - 1;
        }
        MessageObject next = playlist.get(nextIndex);
        return next != null && next.isMusic() && isTrackAvailable(next);
    }

    /** The attach path, the FileLoader path, or streamable (source :307-317). */
    private static boolean isTrackAvailable(MessageObject message) {
        if (message.messageOwner != null && message.messageOwner.attachPath != null
                && !message.messageOwner.attachPath.isEmpty()
                && new File(message.messageOwner.attachPath).exists()) {
            return true;
        }
        File path = FileLoader.getInstance(message.currentAccount)
                .getPathToMessage(message.messageOwner);
        if (path != null && path.exists()) {
            return true;
        }
        return SharedConfig.streamMedia
                && !message.shouldEncryptPhotoOrVideo()
                && !DialogObject.isEncryptedDialog(message.getDialogId());
    }

    // -----------------------------------------------------------------------------------------
    // The crossfader
    // -----------------------------------------------------------------------------------------

    private static void addFadeOut(VideoPlayer player, float startVolume, long durationMs) {
        // The curve is read at fade creation, like the source's is_equal_power() there.
        fadeOuts.add(new FadeOut(player, startVolume, durationMs, isCurveEqualPower()));
        ensureTicking();
    }

    private static void startFadeIn(VideoPlayer player, long durationMs) {
        fadeIn = new FadeIn(player, durationMs, isCurveEqualPower());
        fadeIn.apply(0.0f);
        ensureTicking();
    }

    /** The fade-in's reached volume, or null when none was running. */
    private static Float cancelFadeIn() {
        if (fadeIn == null) {
            return null;
        }
        float volume = fadeIn.volume;
        fadeIn = null;
        return volume;
    }

    private static void hurryFadeOuts() {
        for (FadeOut fadeOut : fadeOuts) {
            fadeOut.hurry();
        }
    }

    /** The source's finish (:489-499): fade-outs released, fade-in restored to 1.0. */
    private static void finishAll() {
        for (FadeOut fadeOut : fadeOuts) {
            fadeOut.release();
        }
        fadeOuts.clear();
        if (fadeIn != null) {
            try {
                fadeIn.apply(1.0f);
            } catch (Throwable t) {
                Log.w(LOG_TAG, "crossfade: failed to restore the volume: " + t);
            }
            fadeIn = null;
        }
    }

    private static void ensureTicking() {
        if (!ticking && active) {
            ticking = true;
            AndroidUtilities.runOnUIThread(CROSSFADE_TICK, TICK_MS);
        }
    }

    private static final Runnable CROSSFADE_TICK = PlayerCrossfade::crossfadeTick;

    private static void crossfadeTick() {
        if (!active) {
            ticking = false;
            return;
        }
        try {
            for (int i = fadeOuts.size() - 1; i >= 0; i--) {
                if (!fadeOuts.get(i).tick()) {
                    fadeOuts.remove(i);
                }
            }
            if (fadeIn != null && !fadeIn.tick()) {
                fadeIn = null;
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: fade error: " + t);
            finishAll();
        }
        if (!fadeOuts.isEmpty() || fadeIn != null) {
            AndroidUtilities.runOnUIThread(CROSSFADE_TICK, TICK_MS);
        } else {
            ticking = false;
        }
    }

    /** Equal power keeps the loudness even; linear makes a slight dip (source :216-218). */
    private static float fadeGain(float progress, boolean equalPower) {
        progress = Math.max(0f, Math.min(1f, progress));
        return equalPower ? (float) Math.sin(progress * Math.PI / 2) : progress;
    }

    private static boolean isCurveEqualPower() {
        return PlayerConfig.getCrossfadeCurve() == 0;
    }

    /** The stored seconds mapped to their stop (source get_duration_index :199-201). */
    static long getAutoFadeMs() {
        return AUTO_DURATIONS[durationIndex(PlayerConfig.getCrossfadeAutoSec(), AUTO_DURATIONS)]
                * 1000L;
    }

    static long getManualFadeMs() {
        return MANUAL_DURATIONS[durationIndex(PlayerConfig.getCrossfadeManualSec(), MANUAL_DURATIONS)]
                * 1000L;
    }

    private static int durationIndex(int seconds, int[] durations) {
        int best = 0;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < durations.length; i++) {
            int dist = Math.abs(durations[i] - seconds);
            if (dist < bestDist) {
                bestDist = dist;
                best = i;
            }
        }
        return best;
    }

    // -----------------------------------------------------------------------------------------
    // The host's private MediaController surface (source MC :221-271)
    // -----------------------------------------------------------------------------------------

    private static Field resolveField(String name) {
        try {
            Field f = MediaController.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: field " + name + " missing: " + t);
            return null;
        }
    }

    private static void ensureFields() {
        if (fieldsResolved) {
            return;
        }
        fieldsResolved = true;
        audioPlayerField = resolveField("audioPlayer");
        audioVolumeField = resolveField("audioVolume");
        audioVolumeAnimatorField = resolveField("audioVolumeAnimator");
        audioFocusField = resolveField("audioFocus");
        reporterField = resolveField("reporter");
        shuffledPlaylistField = resolveField("shuffledPlaylist");
        forceLoopField = resolveField("forceLoopCurrentPlaylist");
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

    /** The takeover's load-bearing write; the caller abandons it when this throws (:613-615). */
    private static void setAudioPlayer(Object value) throws Exception {
        ensureFields();
        if (audioPlayerField == null) {
            throw new IllegalStateException("audioPlayer field missing");
        }
        audioPlayerField.set(MediaController.getInstance(), value);
    }

    private static float audioVolume(float fallback) {
        ensureFields();
        try {
            return audioVolumeField == null
                    ? fallback : audioVolumeField.getFloat(MediaController.getInstance());
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** The FadeIn write; a false here aborts the fade (the source's throw → finish shape). */
    private static boolean setAudioVolume(float value) {
        ensureFields();
        try {
            if (audioVolumeField == null) {
                return false;
            }
            audioVolumeField.setFloat(MediaController.getInstance(), value);
            return true;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: audioVolume write failed: " + t);
            return false;
        }
    }

    private static ValueAnimator audioVolumeAnimator() {
        ensureFields();
        try {
            return audioVolumeAnimatorField == null
                    ? null : (ValueAnimator) audioVolumeAnimatorField.get(MediaController.getInstance());
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object reporter() {
        ensureFields();
        try {
            return reporterField == null ? null : reporterField.get(MediaController.getInstance());
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static ArrayList<MessageObject> shuffledPlaylist() {
        ensureFields();
        try {
            return shuffledPlaylistField == null
                    ? null : (ArrayList<MessageObject>) shuffledPlaylistField.get(MediaController.getInstance());
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean forceLoopCurrentPlaylist(boolean fallback) {
        ensureFields();
        try {
            return forceLoopField == null
                    ? fallback : forceLoopField.getBoolean(MediaController.getInstance());
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** 0.2 under CAN_DUCK, else 1.0 (source get_duck_factor :274-275); default is "no duck". */
    private static float duckFactor() {
        ensureFields();
        try {
            int focus = audioFocusField == null
                    ? 2 : audioFocusField.getInt(MediaController.getInstance());
            return focus == AUDIO_NO_FOCUS_CAN_DUCK ? VOLUME_DUCK : 1f;
        } catch (Throwable t) {
            return 1f;
        }
    }

    /** The host's own 300 ms pause/volume fade must not fight a fade job (:285-289). */
    private static void cancelNativeVolumeAnimator() {
        ValueAnimator animator = audioVolumeAnimator();
        if (animator != null) {
            animator.removeAllUpdateListeners();
            animator.cancel();
        }
    }

    /** Same as cleanupPlayer does: flushes the listen report of the track we leave (:292-304). */
    private static void destroyListenReporter() {
        Object reporter = reporter();
        if (reporter == null) {
            return;
        }
        try {
            Method destroy = reporter.getClass().getDeclaredMethod("destroy");
            destroy.setAccessible(true);
            destroy.invoke(reporter);
            ensureFields();
            if (reporterField != null) {
                reporterField.set(MediaController.getInstance(), null);
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: listen reporter destroy failed: " + t);
        }
    }

    private static boolean isCastActive() {
        try {
            return CastSync.isActive();
        } catch (Throwable t) {
            return false;
        }
    }

    /** The source's dynamic_proxy stands in for the interface; Java just implements it (:345). */
    private static final VideoPlayer.AudioVisualizerDelegate MUTED_VISUALIZER =
            new VideoPlayer.AudioVisualizerDelegate() {
                @Override
                public boolean needUpdate() {
                    return false;
                }

                @Override
                public void onVisualizerUpdate(boolean playing, boolean animate, float[] values) {
                }
            };

    // -----------------------------------------------------------------------------------------
    // The two fade jobs
    // -----------------------------------------------------------------------------------------

    /** The outgoing track's fall (source FadeOut :353-396); hurry collapses it to 300 ms linear. */
    private static final class FadeOut {
        final VideoPlayer player;
        boolean equalPower;
        private float startVolume;
        private long durationMs;
        private long startedAt;
        private boolean released;

        FadeOut(VideoPlayer player, float startVolume, long durationMs, boolean equalPower) {
            this.player = player;
            this.startVolume = startVolume;
            this.durationMs = durationMs;
            this.equalPower = equalPower;
            this.startedAt = SystemClock.elapsedRealtime();
        }

        private float progress() {
            return (SystemClock.elapsedRealtime() - startedAt) / (float) durationMs;
        }

        private float volume() {
            return startVolume * fadeGain(1f - progress(), equalPower);
        }

        void hurry() {
            if ((1f - progress()) * durationMs <= NATIVE_FADE_MS) {
                return;
            }
            startVolume = volume();
            durationMs = NATIVE_FADE_MS;
            equalPower = false;
            startedAt = SystemClock.elapsedRealtime();
        }

        void release() {
            if (released) {
                return;
            }
            released = true;
            try {
                player.releasePlayer(true);
            } catch (Throwable t) {
                Log.w(LOG_TAG, "crossfade: failed to release the faded-out player: " + t);
            }
        }

        boolean tick() {
            if (released) {
                return false;
            }
            if (progress() >= 1f) {
                release();
                return false;
            }
            player.setVolume(duckFactor() * volume());
            return true;
        }
    }

    /**
     * The incoming track's rise (source FadeIn :399-431). Its clock only starts once the new
     * player's position has left zero, or after the timeout — a player that takes a moment to
     * open does not spend its fade waiting.
     */
    private static final class FadeIn {
        final VideoPlayer player;
        private final boolean equalPower;
        private final long durationMs;
        private final long createdAt;
        private long startedAt;
        float volume;

        FadeIn(VideoPlayer player, long durationMs, boolean equalPower) {
            this.player = player;
            this.durationMs = durationMs;
            this.equalPower = equalPower;
            this.createdAt = SystemClock.elapsedRealtime();
        }

        private void apply(float volume) {
            this.volume = volume;
            if (!setAudioVolume(volume)) {
                // A dead audioVolume write means the host and the player would disagree on the
                // volume; the source lets the write throw and the crossfader finish everything,
                // and this is the same shape.
                throw new IllegalStateException("audioVolume write failed");
            }
            player.setVolume(duckFactor() * volume);
        }

        boolean tick() {
            VideoPlayer current = audioPlayer();
            if (current == null || current != player) {
                return false;
            }
            long now = SystemClock.elapsedRealtime();
            if (startedAt == 0) {
                if (player.getCurrentPosition() <= 0 && now - createdAt < FADE_IN_START_TIMEOUT_MS) {
                    apply(0.0f);
                    return true;
                }
                startedAt = now;
            }
            float progress = (now - startedAt) / (float) durationMs;
            if (progress >= 1f) {
                apply(1.0f);
                return false;
            }
            apply(fadeGain(progress, equalPower));
            return true;
        }
    }
}
