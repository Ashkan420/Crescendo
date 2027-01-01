package crescendo.player;

import crescendo.test.T;

import java.util.ArrayList;

/** withTranslations on a document whose leads were added out of time order. */
public final class T011_WithTranslationsGroupsTest {

    private T011_WithTranslationsGroupsTest() {
    }

    public static void main(String[] args) {
        ArrayList<LyricsDocument.LyricsWord> noWords = new ArrayList<>();
        LyricsDocument.Builder builder = new LyricsDocument.Builder();
        int late = builder.addLead(3000L, 4000L, "Late lead", noWords, false, null, null);
        builder.addBackground(late, 3100L, 3300L, "(late harmony)", noWords, null);
        builder.addLead(1000L, 2000L, "Early lead", noWords, false, null, null);
        LyricsDocument document = builder.build(
                LyricsDocument.SYLLABLE, "test", LyricsDocument.SOURCE_ONLINE, null, false);

        LyricsDocument translated = document.withTranslations(
                new String[]{"A", "B", "C"});

        LyricsDocument.LyricsLine lateLead = null;
        LyricsDocument.LyricsLine harmony = null;
        for (LyricsDocument.LyricsLine line : translated.lines) {
            if ("Late lead".equals(line.text)) {
                lateLead = line;
            }
            if (line.isBackground) {
                harmony = line;
            }
        }
        T.isTrue(lateLead != null && harmony != null, "both lines survive the rebuild");
        T.eq(lateLead.groupId, harmony.groupId,
                "a background vocal stays under its own lead after withTranslations");
    }
}
