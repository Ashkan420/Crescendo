package crescendo.player.translation;

import crescendo.test.T;

import java.util.List;

/** A Genius page that opens without a section header carries a null header, as the reference's
 *  PageLine does; the alignment must still work for it. */
public final class T010_PageAlignmentNullHeaderTest {

    private T010_PageAlignmentNullHeaderTest() {
    }

    public static void main(String[] args) {
        List<PageAlignment.PageLine> ours = PageAlignment.lines("Plain opening line\nSecond line\n");
        T.isTrue(ours.get(0).header == null, "a page that opens without a section header has a null header");
        T.isTrue(ours.get(0).startsSection, "and its first line still starts a section");

        List<PageAlignment.PageLine> theirs = PageAlignment.lines("Eerste regel\nTweede regel\n");
        List<int[]> steps = PageAlignment.align(ours, theirs);
        T.eq(2, steps.size(), "it still aligns line for line");
        int[] first = steps.get(0);
        T.isTrue(first[0] == 0 && first[1] == 1 && first[2] == 0 && first[3] == 1,
                "the first pair maps onto each other");
    }
}
