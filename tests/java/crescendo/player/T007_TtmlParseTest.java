package crescendo.player;

import crescendo.test.T;

/** LyricsParser.parseTtml as it stands: the line-timed and the untimed branch. */
public final class T007_TtmlParseTest {

    private T007_TtmlParseTest() {
    }

    public static void main(String[] args) {
        String head = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<tt xmlns=\"http://www.w3.org/ns/ttml\""
                + " xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\""
                + " xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\"";

        LyricsDocument line = LyricsParser.parseTtml(head + " itunes:timing=\"Line\"><body><div>"
                + "<p begin=\"00:01.000\" end=\"00:02.000\">First line</p>"
                + "<p begin=\"00:03.000\" end=\"00:04.000\">Second line</p>"
                + "</div></body></tt>", "test", LyricsDocument.SOURCE_ONLINE);
        T.isTrue(line != null, "a line-timed TTML document parses");
        T.eq(LyricsDocument.LINE, line.syncType, "itunes:timing=Line reads as line-synced");
        T.eq(2, line.lines.size(), "one document line per <p>");
        T.eq(1000L, line.lines.get(0).startMs, "the first begin time, in ms");
        T.eq(2000L, line.lines.get(0).endMs, "the first end time, in ms");
        T.eq(3000L, line.lines.get(1).startMs, "the second begin time, in ms");

        LyricsDocument plain = LyricsParser.parseTtml(head + " itunes:timing=\"none\"><body><div>"
                + "<p>First line</p><p>Second line</p>"
                + "</div></body></tt>", "test", LyricsDocument.SOURCE_ONLINE);
        T.isTrue(plain != null, "an untimed TTML document parses");
        T.eq(LyricsDocument.PLAIN, plain.syncType, "itunes:timing=none reads as plain text");
        T.eq(2, plain.lines.size(), "one document line per <p>");
        T.eq(0L, plain.lines.get(0).startMs, "a plain line carries no time");
    }
}
