package crescendo.player;

import crescendo.test.T;

/** A Spicy Static upload end to end: JSON in, a plain-text document out. */
public final class T009_SpicyStaticAnswerTest {

    private T009_SpicyStaticAnswerTest() {
    }

    public static void main(String[] args) {
        // The shape the source's own comment says the plain fallback reads: Lines[].Text, no Content.
        String json = "{\"Status\":200,\"Body\":{\"Type\":\"Static\","
                + "\"Lines\":[{\"Text\":\"First line\"},{\"Text\":\"Second line\"}]}}";
        String ttml = LyricsParser.spicyJsonToTtml(json);
        T.isTrue(ttml != null, "the converter answers");
        T.isTrue(ttml.contains("itunes:timing=\"none\""), "a static body is declared untimed");
        LyricsDocument document = LyricsParser.parseTtml(ttml, "test", LyricsDocument.SOURCE_ONLINE);
        T.isTrue(document != null, "the generated TTML parses");
        T.eq(LyricsDocument.PLAIN, document.syncType,
                "a static answer is plain text - rank 1, not a line-synced document at 0 ms");
        T.eq(2, document.lines.size(), "one line per Lines[] entry");
    }
}
