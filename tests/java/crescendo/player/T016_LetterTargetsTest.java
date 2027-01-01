package crescendo.player;

import crescendo.test.T;

/** A held word's letters, each on its own timing (upstream 0742e0c and 20d5d86). */
public final class T016_LetterTargetsTest {

    private T016_LetterTargetsTest() {
    }

    public static void main(String[] args) {
        float[] pose = new float[2];
        LyricsMotion.letterPoseAt(0f, pose);
        T.near(0.95f, pose[0], 0.0001f, "a letter rests 5% small before it is sung");
        T.near(0.01f, pose[1], 0.0001f, "and a hair low");
        LyricsMotion.letterPoseAt(0.7f, pose);
        T.near(1.175f, pose[0], 0.001f, "it swells to its own peak at 70% of its own time");
        LyricsMotion.letterPoseAt(0.9f, pose);
        T.near(-1f / 56f, pose[1], 0.0001f, "and lifts most at 90%");
        LyricsMotion.letterPoseAt(1f, pose);
        T.near(1f, pose[0], 0.0001f, "and is back at its size once sung");
        T.near(0f, pose[1], 0.0001f, "and back on the line");
        LyricsMotion.letterPoseAt(5f, pose);
        T.near(1f, pose[0], 0.0001f, "past its end it stays there");
        LyricsMotion.letterPoseAt(-3f, pose);
        T.near(0.95f, pose[0], 0.0001f, "and before its start it stays at rest");

        T.near(0f, LyricsMotion.letterGlowTarget(0f, 0f), 0.0001f, "a letter not yet sung has no halo");
        T.near(0.5f, LyricsMotion.letterGlowTarget(0.075f, 0.02f), 0.0001f,
                "half risen, half way through the rise");
        T.near(1f, LyricsMotion.letterGlowTarget(0.15f, 0.05f), 0.0001f,
                "full 15% into the letter: at the letter's start, however long the word runs on");
        T.near(2f / 3f, LyricsMotion.letterGlowTarget(0.1f, 0.3f), 0.0001f,
                "a letter a tenth in is two thirds lit");
        T.near(1f, LyricsMotion.letterGlowTarget(1f, 0.6f), 0.0001f,
                "the halo holds to 60% of the span to the word's end");
        T.near(0.5f, LyricsMotion.letterGlowTarget(1f, 0.8f), 0.001f,
                "and fades over the rest of the span - the word glow curve is straight from its "
                        + "hold to its end");
        T.near(0.25f, LyricsMotion.letterGlowTarget(1f, 0.9f), 0.001f, "a quarter left at 90% of the span");
        T.near(0f, LyricsMotion.letterGlowTarget(1f, 1f), 0.0001f, "gone at the word's end");
        T.near(0.8f, LyricsMotion.LETTER_GLOW_ALPHA, 0.0001f, "the letter halo draws at 80%");
        T.near(8f, LyricsMotion.LETTER_GLOW_SPAN_CSS_PX, 0.0001f, "over a blur of 4 + 8 * glow CSS px");
    }
}
