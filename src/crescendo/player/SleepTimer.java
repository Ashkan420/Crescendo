package crescendo.player;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;

/**
 * The sleep timer — player_skins' own SleepTimer class (the Phase 143 reference) ported as a
 * static, plugin-global control: a timer set from the sheet must keep ticking and fire after
 * the sheet is closed, so the state lives outside any view. Session-only by design (the
 * reference's too): no prefs, nothing survives the process — the menu row is the feature,
 * the Phase 42 quick-settings idiom.
 *
 * <p>The reference's three modes, ported verbatim:
 * <ul>
 * <li><b>time</b> — fires when now reaches the end moment;</li>
 * <li><b>track</b> ("End of track") — fires when the playing message's key
 * (dialogId:id) differs from the tracked one, or when the track sits inside its last
 * 0.8 s — pausing before the queue advances. The exact 0.8 edge is float noise in
 * both implementations (180.0 - 179.2 rounds above 0.8); the 500 ms poll means the
 * condition reads true within a beat of the crossing, which is what the boundary
 * is for;</li>
 * <li>off.</li>
 * </ul>
 *
 * <p>The tick is a self-rescheduling {@link AndroidUtilities#runOnUIThread(Runnable, long)}
 * chain every 500 ms (the reference's cadence). The reference polls a daemon thread and hops
 * to the UI thread to fire, which is why its fire carries a generation-token guard
 * ({@code ev is self.ev}): here set() and the tick both run on the UI thread and cannot
 * interleave, so the guard has no window to guard — cancelRunOnUIThread in set()/fire()
 * kills the pending post outright.
 */
public final class SleepTimer {

    /** The reference's preset table verbatim. */
    public static final int[] MINUTES = {5, 10, 15, 30, 45, 60};

    private static final int MODE_OFF = 0;
    private static final int MODE_TIME = 1;
    private static final int MODE_TRACK = 2;
    /** The reference's track boundary: fire inside the last 0.8 s of a longer-than-1 s track. */
    private static final double TRACK_END_S = 0.8;
    /** The reference's poll cadence. */
    private static final long TICK_MS = 500;

    private static int mode = MODE_OFF;
    private static long endAtMs;
    private static long trackedDialogId;
    private static int trackedMessageId;

    private SleepTimer() {
    }

    private static final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (mode == MODE_OFF) {
                return;
            }
            boolean fired = false;
            // The reference wraps its loop body too: a read hiccup skips this beat and the
            // chain re-posts, instead of crashing a 500 ms UI-thread loop.
            try {
                if (mode == MODE_TIME) {
                    fired = System.currentTimeMillis() >= endAtMs;
                } else if (mode == MODE_TRACK) {
                    fired = trackShouldFire();
                }
            } catch (Exception ignored) {
            }
            if (fired) {
                fire();
                return;
            }
            AndroidUtilities.runOnUIThread(this, TICK_MS);
        }
    };

    public static boolean isActive() {
        return mode != MODE_OFF;
    }

    /**
     * The reference's remaining(): "End of track" in track mode; in time mode the minutes
     * left, counting the whole first minute as the full value (max(1, ceil)) and never
     * reading 0 even when overdue. Null when off — the menu picks the subtext overload.
     */
    public static String remainingLabel() {
        if (mode == MODE_TRACK) {
            return PlayerStrings.get("timer_track");
        }
        if (mode == MODE_TIME) {
            return PlayerStrings.format("timer_left", remainingMinutes());
        }
        return null;
    }

    private static int remainingMinutes() {
        long leftMs = endAtMs - System.currentTimeMillis();
        return (int) Math.max(1L, (long) Math.ceil(leftMs / 60000.0));
    }

    /** The reference's label(): "1 hour" for 60, "%d min" for the rest. */
    public static String label(int minutes) {
        return minutes == 60 ? PlayerStrings.get("timer_hour")
                : PlayerStrings.format("timer_min", minutes);
    }

    /**
     * The reference's set(): 0 turns off, −1 arms end-of-track, > 0 arms the minutes.
     * Arming end-of-track with nothing playing is the reference's silent no-op — no timer,
     * no bulletin; the callers answer with a bulletin only when {@link #isActive()} says it
     * armed.
     */
    public static void set(int minutes) {
        AndroidUtilities.cancelRunOnUIThread(tick);
        mode = MODE_OFF;
        if (minutes == 0) {
            return;
        }
        if (minutes < 0) {
            MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
            if (mo == null) {
                return;
            }
            mode = MODE_TRACK;
            trackedDialogId = mo.getDialogId();
            trackedMessageId = mo.getId();
        } else {
            mode = MODE_TIME;
            endAtMs = System.currentTimeMillis() + minutes * 60000L;
        }
        AndroidUtilities.runOnUIThread(tick, TICK_MS);
    }

    /**
     * The reference's _fire(): pause the playing message unless it already sits paused,
     * stop the timer, then let the open sheet say so — a closed sheet pauses silently (the
     * mini shows the pause); the reference notifies always, we cannot post on a closed
     * sheet (the recorded divergence).
     */
    private static void fire() {
        mode = MODE_OFF;
        AndroidUtilities.cancelRunOnUIThread(tick);
        MediaController mc = MediaController.getInstance();
        MessageObject mo = mc.getPlayingMessageObject();
        if (mo != null && !mc.isMessagePaused()) {
            mc.pauseMessage(mo);
        }
        PlayerSheet sheet = PlayerSheet.instance;
        if (sheet != null) {
            sheet.onSleepTimerFired();
        }
    }

    /**
     * The reference's track-mode loop body: the key change fires outright; otherwise the
     * boundary reads the position (getProgressMs when it answers, the audioProgress
     * fraction otherwise) and fires inside the last {@link #TRACK_END_S}. Nothing playing
     * keeps waiting — whatever plays next is the fire, the reference's {@code continue}.
     */
    private static boolean trackShouldFire() {
        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
        if (mo == null) {
            return false;
        }
        if (mo.getDialogId() != trackedDialogId || mo.getId() != trackedMessageId) {
            return true;
        }
        double duration = mo.getDuration();
        double position = positionSec(mo);
        return duration > 1.0 && duration - position <= TRACK_END_S;
    }

    /** The reference's position_ms(mo) / 1000: getProgressMs wins when it answers (≥ 0). */
    private static double positionSec(MessageObject mo) {
        long ms = MediaController.getInstance().getProgressMs(mo);
        if (ms >= 0) {
            return ms / 1000.0;
        }
        return mo.audioProgress * mo.getDuration();
    }
}
