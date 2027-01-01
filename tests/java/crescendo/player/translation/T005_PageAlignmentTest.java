package crescendo.player.translation;

import crescendo.test.T;

import java.util.Arrays;
import java.util.List;

/** PageAlignment.java as it stands, on pages that open with a section header. */
public final class T005_PageAlignmentTest {

    private T005_PageAlignmentTest() {
    }

    public static void main(String[] args) {
        List<PageAlignment.PageLine> lines = PageAlignment.lines(
                "[Verse 1]\nHello there\nSecond line\n[Chorus]\nSing along\n");
        T.eq(3, lines.size(), "three lyric lines; the headers are not lines");
        T.eq("Hello there", lines.get(0).text, "the first line, trimmed");
        T.eq("verse 1", lines.get(0).header, "the header, lower-cased");
        T.isTrue(lines.get(0).startsSection, "the first line of a section starts it");
        T.isFalse(lines.get(1).startsSection, "the second line continues the section");
        T.eq("verse 1", lines.get(1).header, "and keeps its header");
        T.eq("Sing along", lines.get(2).text, "the chorus line");
        T.eq("chorus", lines.get(2).header, "under the chorus header");
        T.isTrue(lines.get(2).startsSection, "and it starts its own section");

        List<PageAlignment.PageLine> same = PageAlignment.lines(
                "[Verse 1]\nHello there\nSecond line\n[Chorus]\nSing along\n");
        List<int[]> identical = PageAlignment.align(lines, same);
        T.eq(3, identical.size(), "an identical page aligns line for line");
        for (int i = 0; i < 3; i++) {
            int[] step = identical.get(i);
            T.isTrue(step[0] == i && step[1] == i + 1 && step[2] == i && step[3] == i + 1,
                    "step " + i + " maps line " + i + " onto itself: " + Arrays.toString(step));
        }

        // A section the original lacks, between the two: the cost model prefers to SPLIT the
        // verse's first line over the other page's two verse lines and match the rest, rather
        // than SKIP the bridge (a split costs 2.2 against a skip's 4.5), so the extra section
        // costs no extra step at all - three moves, the first spanning two of the other page's
        // lines. (Measured against the untouched sources with a scratch probe on 2026-12-27;
        // the same shape holds for an extra line inside a section and for a two-line section.)
        List<PageAlignment.PageLine> extra = PageAlignment.lines(
                "[Verse 1]\nHello there\nSecond line\n[Bridge]\nA short bridge\n[Chorus]\nSing along\n");
        T.eq(4, extra.size(), "the page with the extra section has one line more");
        List<int[]> three = PageAlignment.align(lines, extra);
        T.eq(3, three.size(), "the extra section is absorbed by a split, never a skip");
        int[] split = three.get(0);
        T.isTrue(split[0] == 0 && split[1] == 1 && split[2] == 0 && split[3] == 2,
                "the verse's first line splits over the other page's two verse lines: "
                        + Arrays.toString(split));
        int[] mid = three.get(1);
        T.isTrue(mid[0] == 1 && mid[1] == 2 && mid[2] == 2 && mid[3] == 3,
                "the verse's second line matches the bridge line: " + Arrays.toString(mid));
        int[] last = three.get(2);
        T.isTrue(last[0] == 2 && last[1] == 3 && last[2] == 3 && last[3] == 4,
                "the chorus still maps onto its own copy: " + Arrays.toString(last));
    }
}
