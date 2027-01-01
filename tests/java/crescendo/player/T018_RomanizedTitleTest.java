package crescendo.player;

import crescendo.test.T;

/** LyricsQueryBuilder.withoutRomanizedTitle: the reference's cases (its TrackNameCleanerTest.kt). */
public final class T018_RomanizedTitleTest {

    private T018_RomanizedTitleTest() {
    }

    public static void main(String[] args) {
        // YouTube Music puts the romanized title after the original (the reference's issue #115).
        String yoru = "\u591C\u306B\u99C6\u3051\u308B";
        T.eq(yoru, LyricsQueryBuilder.withoutRomanizedTitle(yoru + " (Yoru ni Kakeru)"),
                "a romanized copy in round brackets is left out");
        T.eq("\u7FA4\u9752", LyricsQueryBuilder.withoutRomanizedTitle("\u7FA4\u9752 [Gunjou]"),
                "and in square ones");
        T.eq("\u6B8B\u9177\u306A\u5929\u4F7F\u306E\u30C6\u30FC\u30BC",
                LyricsQueryBuilder.withoutRomanizedTitle(
                        "\u6B8B\u9177\u306A\u5929\u4F7F\u306E\u30C6\u30FC\u30BC"
                                + "\uFF08Zankoku na Tenshi no Thesis\uFF09"),
                "and in the fullwidth ones");
        T.eq("\uC544\uB85C\uD558", LyricsQueryBuilder.withoutRomanizedTitle("\uC544\uB85C\uD558 (Aloha)"),
                "Korean titles too");

        T.eq(yoru, LyricsQueryBuilder.clean(yoru + " (Yoru ni Kakeru)", "YOASOBI").title,
                "clean() asks the providers for the original alone");
        T.eq("YOASOBI", LyricsQueryBuilder.clean(yoru + " (Yoru ni Kakeru)", "YOASOBI").artist,
                "and leaves the artist alone");

        String[] kept = {
            "\u6B8B\u97FF\u6567\u6B4C (From \"Demon Slayer\")",
            "\u602A\u7269 (TV Size)",
            "\u3046\u3063\u305B\u3047\u308F (Remix)",
            "\u7D05\u84EE\u83EF (feat. LiSA)",
            "unravel (Acoustic Version)",
            "Lemon (\u30EC\u30E2\u30F3)",
            "Lemon (Live)",
            "\u767D\u65E5 (Off Vocal)",
            "Song (Yoru)",
        };
        for (String title : kept) {
            T.eq(title, LyricsQueryBuilder.withoutRomanizedTitle(title),
                    "a version, a credit or a Latin title keeps its bracket: " + title);
        }
    }
}
