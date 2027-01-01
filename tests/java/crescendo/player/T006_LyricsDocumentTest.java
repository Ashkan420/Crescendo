package crescendo.player;

import crescendo.test.T;

import java.util.ArrayList;

/** LyricsDocument.java as it stands: the builder's groups, the time order, withTranslations. */
public final class T006_LyricsDocumentTest {

    private T006_LyricsDocumentTest() {
    }

    public static void main(String[] args) {
        ArrayList<LyricsDocument.LyricsWord> noWords = new ArrayList<>();
        LyricsDocument.Builder builder = new LyricsDocument.Builder();
        int first = builder.addLead(1000L, 2000L, "First line", noWords, false, null, null);
        builder.addBackground(first, 1500L, 2500L, "(harmony)", noWords, null);
        int second = builder.addLead(3000L, 4000L, "Second line", noWords, true, null, null);
        LyricsDocument document = builder.build(
                LyricsDocument.LINE, "test", LyricsDocument.SOURCE_ONLINE, null, false);

        T.eq(0, first, "the first lead is group 0");
        T.eq(1, second, "the second lead is group 1");
        T.eq(3, document.lines.size(), "two leads and one background vocal");
        T.eq(LyricsDocument.LINE, document.syncType, "the sync type rides through");
        T.isFalse(document.lines.get(0).isBackground, "time order: the first lead comes first");
        T.isTrue(document.lines.get(1).isBackground, "then the vocal that starts between them");
        T.eq(0, document.lines.get(1).groupId, "still filed under its lead's group");
        T.isTrue(document.lines.get(2).isDuetRight, "the duet flag rides through");

        LyricsDocument translated = document.withTranslations(
                new String[]{"Erste Zeile", null, "Zweite Zeile"});
        T.eq(3, translated.lines.size(), "withTranslations keeps the line count");
        T.eq("Erste Zeile", translated.lines.get(0).translation, "the first lead's translation");
        T.eq(null, translated.lines.get(1).translation, "the vocal keeps none");
        T.eq("Zweite Zeile", translated.lines.get(2).translation, "the second lead's translation");
        T.eq(null, document.lines.get(0).translation, "the original document is left untouched");
    }
}
