package crescendo.player;

import crescendo.test.T;

/** SpicyLyricsSource.retryAfterDeadline: the server deadline and its fallbacks. */
public final class T014_RetryAfterDeadlineTest {

    private T014_RetryAfterDeadlineTest() {
    }

    public static void main(String[] args) {
        long now = 1_000L;
        T.eq(61_000L, SpicyLyricsSource.retryAfterDeadline(null, now), "no header: the minute default");
        T.eq(61_000L, SpicyLyricsSource.retryAfterDeadline("later", now),
                "an unparseable header: the minute default");
        T.eq(121_000L, SpicyLyricsSource.retryAfterDeadline("120", now), "delta-seconds");
        T.eq(61_000L, SpicyLyricsSource.retryAfterDeadline("99999999999999999999", now),
                "a number past Long's range is simply unparseable: the minute default");
    }
}
