package crescendo.player;

import crescendo.test.T;

/** LyricsParser.seconds: clock times, including the four-part form with SMPTE frames. */
public final class T013_ClockTimeTest {

    private T013_ClockTimeTest() {
    }

    public static void main(String[] args) {
        T.eq(3723.0, LyricsParser.seconds("01:02:03:12"), "hh:mm:ss:ff keeps the hours, drops the frames");
        T.eq(3723.0, LyricsParser.seconds("01:02:03"), "hh:mm:ss");
        T.eq(62.5, LyricsParser.seconds("00:01:02.500"), "hh:mm:ss.fraction");
        T.eq(1.0, LyricsParser.seconds("00:01.000"), "mm:ss.mmm");
        T.eq(12.5, LyricsParser.seconds("12.5s"), "an offset time");
        T.eq(null, LyricsParser.seconds("nope"), "not a time");
    }
}
