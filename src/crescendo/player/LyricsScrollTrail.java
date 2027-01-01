package crescendo.player;

import java.util.Arrays;

/**
 * The scroll's recent positions, so a row can follow the same move a little later: the staggered
 * scroll (Phase 128) sets each row past the sung one off {@link LyricsMotion#STAGGER_S} after the
 * one before it, up to {@link LyricsMotion#STAGGER_STEPS} rows, like a CSS transition delay. The
 * port of the reference's ScrollTrail.kt, with its two fixes built in rather than shipped after:
 * the fold-shift sampling (b4d37cd) and the direction kernel (d3c4e70).
 *
 * <p>The rows' own shifts (a background vocal folding, an interlude opening) are kept with each
 * position: a fold above the sung line moves every row below it while the scroll makes up for it,
 * so a late row has to take both from the same moment or it jumps ahead and back. The arrays are
 * the per-row {@code top - drawTop} totals the surface publishes each frame, lines first then dot
 * blocks - the caller owns that mapping, and a published array is never mutated in place, so the
 * ring holds references, not copies.
 *
 * <p>The style-agnostic scope is ours alone (the reader's call, 2026-11-10): upstream samples its
 * trail only inside the Apple Music style, ours records whenever the switch is on and the
 * document is timed, under Glide and Smooth too, so the peel inherits whichever style's motion is
 * selected.
 */
final class LyricsScrollTrail {
    private final long[] times = new long[CAPACITY];
    private final float[] positions = new float[CAPACITY];
    /** Each frame's row shifts; the published arrays never change, so these are shared, not copied. */
    private final float[][] shifts = new float[CAPACITY][];
    /** When the row shifts last changed, so the late rows are known to still be catching up. */
    private long shiftsChangedNanos = -1L;
    private int count;
    private int head;

    /**
     * Which way the view is going: -1 as the lyrics go up (forward), 1 as they come back down. Set
     * by the row scrolled to when it changes; a scroll to a later row can still back up for a
     * moment (making up for a background vocal folding above it), and flipping the delays to the
     * rows above then would snap the late rows below to the view and back - d3c4e70, whose test
     * is the harness's backing-up case.
     */
    private int direction = -1;

    /** The row the moves are measured from: the one scrolled to. */
    private int reference;
    private boolean referenceChanged;
    /** When the row scrolled to last changed; until the scroll there has settled, it sets the direction. */
    private long referenceChangedNanos = -1L;
    /**
     * The reference's place, eased toward where the scrolled-to row actually sits (walk r5): a
     * reference change recomputes every row's delay at once, and at a break the place jumps two
     * rows - a moving list would step the late rows by the movement over the changed delay. It
     * snaps on the first record after a {@link #clear()} (a seek or a new document leaves no
     * lag to glide out of) and eases at {@link LyricsMotion#TRAIL_REFERENCE_RATE} otherwise.
     */
    private float smoothedPlace;

    /** Each row's place in the stagger: background vocals move with their lead, not a step after it. */
    private int[] places = new int[0];

    void setPlaces(int[] value) {
        places = value;
    }

    int[] places() {
        return places;
    }

    int direction() {
        return direction;
    }

    int reference() {
        return reference;
    }

    void setReference(int value) {
        if (value != reference) {
            direction = value > reference ? -1 : 1;
            referenceChanged = true;
        }
        reference = value;
    }

    void record(long timeNanos, float y, float[] rowShifts) {
        if (referenceChanged) {
            referenceChanged = false;
            referenceChangedNanos = timeNanos;
        }
        // The reference place eases toward the scrolled-to row's place (walk r5); with no history
        // there is no lag to glide out of, so it snaps instead - a seek or a new document starts
        // the delays honest.
        float targetPlace = reference < places.length ? places[reference] : reference;
        if (count == 0) {
            smoothedPlace = targetPlace;
        } else {
            int previous = (head - 1 + CAPACITY) % CAPACITY;
            float dt = Math.min(1f, (timeNanos - times[previous]) / 1e9f
                    * LyricsMotion.TRAIL_REFERENCE_RATE);
            smoothedPlace += (targetPlace - smoothedPlace) * dt;
            // The exponential never lands exactly; two percent of a row is about a
            // millisecond of delay, so the ease finishes there and the delays settle true.
            if (Math.abs(targetPlace - smoothedPlace) < 0.02f) {
                smoothedPlace = targetPlace;
            }
            float last = positions[previous];
            // A move of the view's own (a drag) says which way once the scroll to a row has settled.
            boolean settled = referenceChangedNanos == -1L
                    || timeNanos - referenceChangedNanos > settleNanos();
            if (settled && Math.abs(y - last) > 0.01f) {
                direction = y < last ? -1 : 1;
            }
            if (shifts[previous] != rowShifts) {
                shiftsChangedNanos = timeNanos;
            }
        }
        times[head] = timeNanos;
        positions[head] = y;
        shifts[head] = rowShifts;
        head = (head + 1) % CAPACITY;
        if (count < CAPACITY) {
            count++;
        }
    }

    void clear() {
        count = 0;
        head = 0;
        Arrays.fill(shifts, null);
        shiftsChangedNanos = -1L;
        referenceChangedNanos = -1L;
    }

    /** Where the view was at {@code timeNanos}, between the frames recorded around it. */
    float at(long timeNanos) {
        if (count == 0) {
            return 0f;
        }
        int newer = (head - 1 + CAPACITY) % CAPACITY;
        if (timeNanos >= times[newer]) {
            return positions[newer];
        }
        for (int i = 1; i < count; i++) {
            int older = (newer - 1 + CAPACITY) % CAPACITY;
            if (timeNanos >= times[older]) {
                float span = Math.max(times[newer] - times[older], 1L);
                float f = (timeNanos - times[older]) / span;
                return positions[older] + (positions[newer] - positions[older]) * f;
            }
            newer = older;
        }
        return positions[newer];
    }

    /** Row {@code index}'s shift at {@code timeNanos}, or {@code now} when no frame then knows that row. */
    float shiftAt(long timeNanos, int index, float now) {
        if (count == 0) {
            return now;
        }
        int newer = (head - 1 + CAPACITY) % CAPACITY;
        if (timeNanos >= times[newer]) {
            return shiftIn(newer, index, now);
        }
        for (int i = 1; i < count; i++) {
            int older = (newer - 1 + CAPACITY) % CAPACITY;
            if (timeNanos >= times[older]) {
                // The reference's sample lambda returns {@code now} outright when the frame it
                // looks at predates the row, so the blend never mixes a known shift with an
                // unknown one - a relayout that shrank the array answers the current value.
                if (!knows(older, index) || !knows(newer, index)) {
                    return now;
                }
                float span = Math.max(times[newer] - times[older], 1L);
                float f = (timeNanos - times[older]) / span;
                float from = shifts[older][index];
                return from + (shifts[newer][index] - from) * f;
            }
            newer = older;
        }
        return shiftIn(newer, index, now);
    }

    /** Whether the frame in {@code slot} knows {@code index}'s shift at all. */
    private boolean knows(int slot, int index) {
        float[] row = shifts[slot];
        return row != null && index < row.length;
    }

    /** Row {@code index}'s shift in the given slot, or {@code now} when that slot predates the row. */
    private float shiftIn(int slot, int index, float now) {
        return knows(slot, index) ? shifts[slot][index] : now;
    }

    /** How long after the view row {@code lineIndex} moves. The steps run against the eased
     *  reference place (walk r5), so a reference change glides the delays instead of stepping
     *  them; the fraction left by the ease is what makes the sample time move smoothly. */
    long delayNanos(int lineIndex) {
        int line = lineIndex < places.length ? places[lineIndex] : lineIndex;
        float steps = direction < 0 ? line - smoothedPlace : smoothedPlace - line;
        if (steps < 0f) {
            steps = 0f;
        } else if (steps > LyricsMotion.STAGGER_STEPS) {
            steps = LyricsMotion.STAGGER_STEPS;
        }
        return (long) (steps * stepNanos());
    }

    /** True while a row that follows late is still behind the view. */
    boolean catchingUp(long nowNanos) {
        if (count == 0) {
            return false;
        }
        if (shiftsChangedNanos != -1L && nowNanos - shiftsChangedNanos < maxDelayNanos()) {
            return true;
        }
        float y = at(nowNanos);
        return Math.abs(at(nowNanos - maxDelayNanos()) - y) > LyricsMotion.TRAIL_CATCHUP_PX;
    }

    private static long stepNanos() {
        return (long) (LyricsMotion.STAGGER_S * 1e9f);
    }

    private static long maxDelayNanos() {
        return (long) (LyricsMotion.STAGGER_STEPS * LyricsMotion.STAGGER_S * 1e9f);
    }

    private static long settleNanos() {
        return (long) (LyricsMotion.TRAIL_SETTLE_S * 1e9f);
    }

    /** Enough frames for the longest delay at 120 fps (ScrollTrail.kt's CAPACITY). */
    private static final int CAPACITY = 64;
}
