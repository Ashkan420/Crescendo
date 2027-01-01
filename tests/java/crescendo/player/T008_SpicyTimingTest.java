package crescendo.player;

import crescendo.test.T;

/** The converter's timing decision, which is what decides how a Spicy answer ranks. */
public final class T008_SpicyTimingTest {

    private T008_SpicyTimingTest() {
    }

    public static void main(String[] args) {
        T.eq("Word", LyricsParser.spicyTiming(true, true), "word-timed content is Word");
        T.eq("Line", LyricsParser.spicyTiming(false, true), "timed content without syllables is Line");
        T.eq("none", LyricsParser.spicyTiming(false, false),
                "a static upload (Lines only, no Content) is plain text, not line-synced at 0 ms");
    }
}
