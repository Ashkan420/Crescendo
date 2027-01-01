package crescendo.player;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Makes a client quieter while a server refuses it. After two failures in a row the source rests
 * for the next rung of the ladder (jittered 0.5×–1.5×, the last rung repeating), or for as long as
 * the server asked if that is longer. A success ends the run of failures but not the rung; an hour
 * without a trip starts the ladder over.
 *
 * <p>A verbatim port of the reference's {@code BackoffLadder.kt}
 * (spicy-lyrics-mobile core, network/data) — the constants, the order and the rung/decay rules are
 * the reference's own, per the standing rule that ported numbers are not improved on. Used for the
 * Spicy endpoint (rate limits are per IP, so the ladder keys on nothing per key).
 */
final class BackoffLadder {

    /** A blip costs half a minute; a real outage settles at five minutes between tries. */
    private static final long[] DEFAULT_LADDER_MS = {
            30_000L, 30_000L, 30_000L,
            60_000L,
            120_000L, 120_000L, 120_000L, 120_000L, 120_000L, 120_000L, 120_000L, 120_000L,
            300_000L,
    };

    private static final int THRESHOLD = 2;
    private static final long DECAY_MS = 3_600_000L;

    private int failures = 0;
    private int rung = 0;
    private long lastTripAt = Long.MIN_VALUE / 2;
    private long openUntil = 0L;

    /** When requests may go out again, or null while they may now. */
    synchronized Long openUntil(long nowMs) {
        return openUntil > nowMs ? openUntil : null;
    }

    synchronized void success() {
        failures = 0;
    }

    /**
     * Counts a refusal. {@code retryAfterMs} is the server's own deadline, if it sent one.
     *
     * @return when requests may go out again, if this failure opened the breaker.
     */
    synchronized Long failure(long nowMs, Long retryAfterMs) {
        failures++;
        if (failures < THRESHOLD) {
            return null;
        }
        failures = 0;
        if (nowMs - lastTripAt > DECAY_MS) {
            rung = 0;
        }
        long pause = (long) (DEFAULT_LADDER_MS[rung] * ThreadLocalRandom.current().nextDouble(0.5, 1.5));
        rung = Math.min(rung + 1, DEFAULT_LADDER_MS.length - 1);
        lastTripAt = nowMs;
        openUntil = Math.max(nowMs + pause, retryAfterMs == null ? 0L : retryAfterMs);
        return openUntil;
    }
}
