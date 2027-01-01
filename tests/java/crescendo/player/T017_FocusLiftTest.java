package crescendo.player;

import crescendo.test.T;

/** LyricsScroll.focusLift: the reference's four cases (its FocusLiftTest.kt), and the aim through it. */
public final class T017_FocusLiftTest {

    private T017_FocusLiftTest() {
    }

    public static void main(String[] args) {
        // A phone: focus point 1000 px down, the fade from 1500 px, 40 px line gap. Less room
        // below the focus (460 px) than above it (960 px).
        T.near(100f, LyricsScroll.focusLift(200f, 1000f, 1500f, 40f), 0.01f,
                "a line that fits is centred on the focus point");
        // Centred, a 1200 px line would end at 1600 px, in the fade: 1000 - lift + 1200 = 1460.
        T.near(1460f, 1000f - LyricsScroll.focusLift(1200f, 1000f, 1500f, 40f) + 1200f, 0.01f,
                "a long wrapped line is lifted until its bottom clears the fade");
        T.near(740f, LyricsScroll.focusLift(1200f, 1000f, 1500f, 40f), 0.01f, "the lift itself");
        T.near(960f, LyricsScroll.focusLift(3000f, 1000f, 1500f, 40f), 0.01f,
                "a line taller than the view keeps its start in view");
        T.near(60f, LyricsScroll.focusLift(400f, 100f, 900f, 40f), 0.01f,
                "a line too tall for the room above keeps its top in view");

        // Through the aim: the offset is the lifted centre negated, floored at 0.
        T.near(-5740f, LyricsScroll.restTopY(1000f, 1500f, 5000f, 1200f, 40f), 0.01f,
                "the long line's aim: 5000 + 740");
        T.near(-150f, LyricsScroll.restTopY(1000f, 1500f, 50f, 200f, 40f), 0.01f,
                "a short line's aim is its centre: 50 + 100");
    }
}
