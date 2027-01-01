package crescendo.player;

import crescendo.test.T;

/** The reference's v0.20.1 spring tuning (upstream 0742e0c, "port stable's calmer Spring"). */
public final class T015_SpringTuningTest {

    private T015_SpringTuningTest() {
    }

    public static void main(String[] args) {
        T.near(1.04f, LyricsMotion.WORD_SCALE.at(0.7f), 0.001f,
                "a sung word swells to 1.04, no longer 1.0505");
        T.near(0.95f, LyricsMotion.WORD_SCALE.at(0f), 0.0001f, "and still starts 5% small");
        T.near(1f, LyricsMotion.WORD_SCALE.at(1f), 0.0001f, "and still settles at its size");
        T.near(0.52f, LyricsMotion.WORD_Y_OFFSET_DAMPING, 0.0001f, "the word lift's damping");
        T.near(0.75f, LyricsMotion.LETTER_Y_OFFSET_DAMPING, 0.0001f, "a letter lift's damping");
        T.near(0.8f, LyricsMotion.LETTER_SCALE_DAMPING, 0.0001f, "a letter scale's damping");
    }
}
