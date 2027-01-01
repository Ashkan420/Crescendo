package crescendo.player;

import crescendo.test.T;

/**
 * BackoffLadder.java as it stands: the second failure in a row trips the breaker, each trip
 * climbs one rung of a jittered ladder, a server deadline wins when it is longer, an hour
 * without a trip starts over, and the last rung repeats. The jitter is random in 0.5x-1.5x,
 * so every pause is asserted as the band it must fall in.
 */
public final class T002_BackoffLadderTest {

    private T002_BackoffLadderTest() {
    }

    public static void main(String[] args) {
        long now = 1_000_000L;
        BackoffLadder ladder = new BackoffLadder();
        T.eq(null, ladder.openUntil(now), "a fresh ladder is open");
        T.eq(null, ladder.failure(now, null), "the first failure does not trip the breaker");

        long tripAt = now + 1_000L;
        Long open = ladder.failure(tripAt, null);
        T.isTrue(open != null, "the second failure trips the breaker");
        T.inRange(open, tripAt + 15_000L, tripAt + 44_999L,
                "the first rung rests about 30 s");
        T.eq(open, ladder.openUntil(tripAt), "openUntil reports the deadline while it rests");
        T.eq(null, ladder.openUntil(open), "and the ladder is open again at the deadline");

        // A success ends the run of failures but not the ladder: the next trip is rung 1,
        // still a 30 s step.
        ladder.success();
        T.eq(null, ladder.failure(tripAt + 60_000L, null), "a success ends the failure run");
        Long second = ladder.failure(tripAt + 61_000L, null);
        T.inRange(second, tripAt + 61_000L + 15_000L, tripAt + 61_000L + 44_999L,
                "the second rung still rests about 30 s");

        // A server deadline longer than the rung wins.
        long later = tripAt + 120_000L;
        ladder.failure(later, null);
        Long forced = ladder.failure(later + 1L, later + 7_200_000L);
        T.eq(later + 7_200_000L, forced, "a longer Retry-After wins over the rung");

        // Five trips climb to rung 5 (a 120 s step); a trip an hour later starts over at 30 s.
        BackoffLadder decay = new BackoffLadder();
        long t = 5_000_000L;
        for (int i = 0; i < 5; i++) {
            decay.failure(t, null);
            decay.failure(t, null);
            t += 1_000L;
        }
        decay.failure(t + 3_600_001L, null);
        Long afterHour = decay.failure(t + 3_600_002L, null);
        T.inRange(afterHour, t + 3_600_002L + 15_000L, t + 3_600_002L + 44_999L,
                "an hour without a trip starts the ladder over");

        // The last rung repeats: about five minutes.
        BackoffLadder capped = new BackoffLadder();
        long c = 9_000_000L;
        Long last = null;
        for (int i = 0; i < 20; i++) {
            capped.failure(c, null);
            last = capped.failure(c, null);
            c += 1_000L;
        }
        T.inRange(last, c - 1_000L + 150_000L, c - 1_000L + 449_999L,
                "the last rung repeats at about five minutes");
    }
}
