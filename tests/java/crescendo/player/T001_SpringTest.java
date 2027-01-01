package crescendo.player;

import crescendo.test.T;

/** Spring.java as it stands: a critically damped follower that settles on its target. */
public final class T001_SpringTest {

    private T001_SpringTest() {
    }

    public static void main(String[] args) {
        Spring spring = new Spring(0f, 100f, 1f, 0.01f);
        T.isTrue(spring.settled(), "a spring at rest starts settled");

        spring.target = 10f;
        T.isFalse(spring.settled(), "moving the target unsettles it");
        T.isTrue(spring.step(0.016f), "a step while unsettled asks for the next frame");

        int frames = 0;
        while (spring.step(0.016f) && frames < 10000) {
            frames++;
        }
        T.isTrue(frames < 10000, "the spring settles (it did not in 10000 frames)");
        T.near(10f, spring.value, 0.01f, "and it settles on its target");
        T.isFalse(spring.step(0.016f), "a settled spring asks for no frame");
        T.eq(10f, spring.value, "and a settled step pins the value exactly");

        // A dt past 0.064 s is clamped: one long step equals one 0.064 s step.
        Spring clamped = new Spring(0f, 100f, 1f, 0.000001f);
        clamped.target = 100f;
        clamped.step(1.0f);
        Spring shortStep = new Spring(0f, 100f, 1f, 0.000001f);
        shortStep.target = 100f;
        shortStep.step(0.064f);
        T.eq(shortStep.value, clamped.value, "dt past 0.064 s is clamped to 0.064 s");
    }
}
