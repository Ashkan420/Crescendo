package crescendo.player;

import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.CharacterStyle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Everything about where the lyrics go, worked out once per size and document.
 *
 * <p>The mobile renderer measures each word itself so the wipe can be placed on its exact
 * advance, and that is what happens here too: a word-synced line becomes a list of {@link Word}
 * boxes with an x and a width, laid into {@link Row}s by the same greedy rules
 * {@code LineWrapper} uses. A line without word timing becomes one {@link StaticLayout} per row,
 * which lets the platform shape and bidi it properly.
 *
 * <p>Nothing here runs from {@code onDraw}. Every allocation happens in {@link #measure}, which the
 * view calls when its size, its document or its settings change.
 */
final class LyricsMeasure {

    /** How a document should be laid out right now. */
    static final class Config {
        boolean showRomanization;
        boolean showTranslation;
        /** Interludes use the 5 s threshold rather than 3 s, as the mobile "minimal" setting does. */
        boolean minimalDots;
        /** The attribution footer's switch (the reader's credits toggle): off draws no block. */
        boolean showCredits = true;
    }

    // --- Layout constants (LyricsLayoutMetrics.kt / LyricsLayoutCalculator.kt) ----------------

    private static final float LINE_HEIGHT_MULTIPLIER = 1.1818182f;
    private static final float LINE_GAP_EM = 0.4f;
    /**
     * Background vocals are 0.7 of the lead's size and semibold, and a line's translation and
     * romanization are one 0.6 em "supplement" row each - the reference's
     * LyricsLayoutCalculator.calculateLineLayouts (:270-292) and its supplement measurement (:88,
     * 0.6f). The 0.7 is Apple Music's: LyricsView.kt:264 hands its layout
     * {@code AppleMusicMotion.BACKGROUND_SIZE} when the letter style is Apple, and only the other
     * style gets the calculator's generic 0.75. Every motion value in this renderer is ported from
     * AppleMusicMotion, so 0.7 is the size that matches; 0.75 was the generic default picked up
     * first. These were 0.68 / 0.62 / 0.58 before that, close enough to look right and wrong
     * enough to read as a different size next to the app.
     */
    static final float BACKGROUND_SCALE = 0.7f;
    static final float TRANSLATION_SCALE = 0.6f;
    static final float ROMAN_SCALE = 0.6f;
    private static final float WORD_GAP_CH = 0.32f;
    private static final float ACTIVE_LINE_SCALE = LyricsMotion.ACTIVE_LINE_SCALE;

    /** Gap from a line to the notes under it, and between the notes, in em. */
    private static final float LINE_TO_NOTE_GAP = 0.22f;
    private static final float NOTE_GAP = 0.06f;
    private static final float NOTES_TO_NEXT_GAP = 0.18f;
    private static final float NOTES_TO_BACKGROUND_GAP = 0.4f;

    /**
     * Interlude dots are the reference's three "•" glyphs: a dot font of 1.3 em
     * (LyricsLayoutCalculator.kt:297) and the .dotGroup gap, clamp(0.005rem, 1.7cqw, 0.18rem) with
     * 1rem = 16dp (:298-301). They are drawn as glyphs rather than circles because the app draws the
     * bullet character the layout measured: a circle can only imitate its size, and the two drift
     * apart with the font. The *row* is a whole lyric line tall, not the dot's 0.65 line box
     * (:336-338 hands the layout {@code dotH} but LyricsView.kt:394 reserves {@code rowHeight}), and
     * it adds no gap after itself: the gap before it came with the line above.
     */
    private static final float DOT_SCALE = 1.3f;
    private static final float DOT_GAP_MIN_DP = 0.005f * 16f;
    private static final float DOT_GAP_CQW = 0.017f;
    private static final float DOT_GAP_MAX_DP = 0.18f * 16f;
    /** The bullet the layout measures and the renderer draws (U+2022). */
    static final String DOT_GLYPH = "\u2022";

    /** A gap this long is an interlude, in the normal and the minimal presentation. */
    private static final long INTERLUDE_MIN_MS = 3000L;
    private static final long INTERLUDE_MIN_MS_MINIMAL = 5000L;
    /** The dots are pulled this far early so the group is already open when the gap starts. */
    private static final long INTERLUDE_TIME_PADDING_MS = -550L;

    /**
     * The credit block, in the reference's Refined look (LyricsFooterRows.kt — the app's shipped
     * {@code refinedCredits = true}, RenderConfig.kt:81-82; the classic scale set our old footer
     * ported is gone with it). Sizes ride the synced lyric base L whatever the lyrics' own type
     * ({@code creditBaseSp}, LyricsFooterRows.kt:140-141), one size per row kind: the writers
     * 0.34 L and everything else 0.34 × 0.86 L, all × CREDIT_SCALE × the Refined 1.17.
     */
    private static final float CREDIT_SCALE = 1.15f;
    private static final float CREDIT_REFINED_MULT = 1.17f;
    private static final float CREDIT_WRITERS_SIZE = 0.34f;
    private static final float CREDIT_OTHER_SIZE = 0.34f * 0.86f;
    /** Tones per span (refinedText, LyricsFooterRows.kt:252-254): the muted label, the brighter value. */
    static final float CREDIT_LABEL_ALPHA = 0.55f;
    static final float CREDIT_VALUE_ALPHA = 0.7f;
    /** Margins and gaps, in row font sizes (measureFooterRows 204-215, measureFlowRow 303-308). */
    private static final float CREDIT_ROW_MARGIN = 0.3f;
    private static final float CREDIT_FLOW_GAP = 0.3f;
    private static final float CREDIT_DOT_GAP = 0.45f;
    private static final float CREDIT_FLOW_WRAP_GAP = 0.3f;
    private static final float CREDIT_FLOW_AVATAR = 1.15f;
    /**
     * The air between the last lyric line and the credit block: one and a half lyric line
     * heights. The walk arc landed here after the anchoring was fixed — the earlier "too low"
     * and "too far" readings were the fold shift floating the whole block away from the last
     * lyric, and once that was fixed the reader picked 1.5 L on the app-true look ("now can you
     * put a 1.5 line distance"). One constant if the taste moves again.
     */
    private static final float CREDIT_FIRST_GAP_LINES = 1.5f;
    /** The tap slop of a flow person's profile (footerProfileAt:456), raw pixels like the reference. */
    static final float CREDIT_TAP_SLOP_PX = 8f;
    /** Where a profile URL may open from a tap (LyricsCredit.kt:69). */
    private static final String[] CREDIT_TRUSTED_HOSTS = {
            "spicylyrics.org", "www.spicylyrics.org", "github.com", "unison.boidu.dev"};

    /** The content slot of a line: the full inset when alone, and the duet's narrower one. */
    private static final float CONTENT_INSET = 0.05f;
    private static final float CONTENT_WIDTH = 0.90f;
    private static final float DUET_INSET = 0.15f;

    /**
     * Who wraps narrower than the slot, and why (LyricsLayoutCalculator.kt:348-354): only a
     * line-synced line does, because only it grows — an active line scales by
     * {@code ACTIVE_LINE_SCALE} about its aligned edge, so it wraps at {@code slot / 1.05} and
     * reaches the slot's far edge exactly when lit. Word-synced and untimed lines are held at
     * scale 1 and wrap at the full slot: per-word motion "moves by a pixel or two and scales every
     * frame" and is deliberately not budgeted (the {@code will-change: transform} remark at
     * LyricsLayoutCalculator.kt:402), and a held word's letter spread runs into the 5cqw padding
     * the way the app's does — the panel clips at the view bounds, not at the column. The notes
     * under a line (translation, romanization) always wrap at {@code slot / 1.05} (:75, :88)
     * whatever the document times, because they ride a line that may grow. The plugin once
     * wrapped everything at {@code slot / (ACTIVE_LINE_SCALE * 1.04)} — a Phase 16 safety margin
     * the app does not have, which read as nearly double the app's side padding.
     */

    /**
     * The lyric size for a given width, the reference's two formulas
     * ({@code LyricsLayoutMetrics.baseFontSizeSp}, :16-19): only untimed text gets the small one.
     * The skeleton sizes itself from the same number, so it is broken out here rather than repeated.
     */
    private static final float TIMED_WIDTH_SHARE = 0.07f;
    private static final float TIMED_MIN_SP = 29.6f;
    private static final float TIMED_MAX_SP = 56f;
    private static final float PLAIN_WIDTH_SHARE = 0.05f;
    private static final float PLAIN_MIN_SP = 12.8f;
    private static final float PLAIN_MAX_SP = 40f;

    /** The size a timed document of this width is laid out at, before any word is wrapped. */
    static float timedFontPx(int width, float density) {
        if (landscapeFontPx > 0f) {
            // The landscape page pins the face to the app's cover-derived size (Phase 97,
            // decision 5): the skeleton reads the same override below.
            return landscapeFontPx;
        }
        float widthDp = width / Math.max(1f, density);
        return clamp(widthDp * TIMED_WIDTH_SHARE, TIMED_MIN_SP, TIMED_MAX_SP) * density;
    }

    /**
     * The landscape page's cover-derived lyric face in px, 0 = follow the width formula
     * (Phase 97, decision 5): the app sizes the landscape lyrics against the cover —
     * cover × 56/741 with a 29.6 sp floor and no cap (LandscapeMetrics.kt:51,
     * MainActivity.kt:1005-1011) — where our portrait formula follows the box's width. Set by
     * the landscape measure pass beside the dock's text sizes (they share the one
     * {@code max(raw, 29.6)} chain), cleared by the rotate-back. On this device the floor
     * dominates (cover ≈ 580 px → 15.9 sp → 29.6), the same face portrait draws — the override
     * is the app's proportion, not a visible size change here.
     */
    private static float landscapeFontPx;

    static void setLandscapeFontPx(float px) {
        landscapeFontPx = px;
    }

    /** Where the lyric column starts at a given panel width, and how wide it is. */
    static float contentStartX(int width) {
        return width * CONTENT_INSET;
    }

    /**
     * The column a loading skeleton's bars may span. No document is laid out yet, and the
     * word-synced case the placeholder usually stands in for wraps at the full slot, so the bars
     * take the slot itself rather than a budgeted width.
     */
    static float contentWidthPx(int width) {
        return width * CONTENT_WIDTH;
    }

    // --- Boxes --------------------------------------------------------------------------------

    /** One word on screen, with the window it is sung over. */
    static final class Word {
        final String text;
        final long startMs;
        final long endMs;
        /** True when the word is sung letter by letter; see {@link LyricsMotion#singsLetters}. */
        final boolean emphasized;
        final boolean glue;
        final int letters;
        /**
         * The word's graphemes, segmented once at construction (Phase 149 F2): the count in
         * {@link #letters} already paid a full segmentation ({@link GraphemeSegmenter#count}
         * is {@code segment(text).length}), and an emphasized word's letter layout re-uses
         * these instead of segmenting the same text a second time. Never null, never mutated.
         */
        final String[] letterSegments;
        /**
         * The word's own direction, first-strong: {@link #DIR_LTR}, {@link #DIR_RTL}, or
         * {@link #DIR_NEUTRAL} for a word of punctuation, digits or marks alone.
         */
        final int dir;
        /** The direction it settles on once its row's runs are resolved; see {@link #placeRow}. */
        boolean rtl;
        float x;
        float width;
        /**
         * Per-letter geometry, filled in only for a word that gets the emphasis: each letter's
         * offsets into {@link #text} and its place inside the word. Null otherwise, so an ordinary
         * word costs nothing.
         */
        int[] letterStart;
        int[] letterEnd;
        /** Each letter's own window, the word's sung time split evenly, so the motion travels. */
        long[] letterStartMs;
        long[] letterEndMs;
        float[] letterX;
        float[] letterWidth;
        /**
         * Where this word sits in the surface's held-word spring arrays, filled in when they are
         * built; -1 until then. Only an emphasized word carries letters, so only it needs a slot.
         */
        int springIndex = -1;

        Word(LyricsDocument.LyricsWord word) {
            this(word.text, word.startMs, word.endMs, word.glueToPrevious);
        }

        /** A word assembled from its parts, for the merged RTL runs {@link #mergedGlued} makes. */
        Word(String text, long startMs, long endMs, boolean glue) {
            this.text = text;
            this.startMs = startMs;
            this.endMs = endMs;
            this.glue = glue;
            this.dir = direction(text);
            this.rtl = dir == DIR_RTL;
            // The segmentation the count needed anyway stays on the word (Phase 149 F2): the
            // count is the segments' length — the same call LyricsMotion.letters made — so the
            // output is identical and the letter layout below stops re-segmenting.
            this.letterSegments = GraphemeSegmenter.segment(text);
            this.letters = letterSegments.length;
            this.emphasized = LyricsMotion.singsLetters(text, letters, endMs - startMs);
        }
    }

    /**
     * True when the text carries a character from the Arabic family, the scripts whose joined
     * glyphs draw overlapping outlines. Scanned once per row at measure and cached on it: the
     * one-pixel join hairlines exist only where two glyphs share ink, so the one-pass dim
     * composite of Phase 59 is needed only here - a Latin or CJK row draws direct and pays
     * nothing. The core block 0600-06FF covers Arabic, Persian, Urdu and every joined lyric
     * character in practice; the presentation-forms blocks catch pre-shaped text, which parsed
     * lyrics are not expected to carry but cost nothing to admit.
     */
    static boolean joinsGlyphs(CharSequence text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            Character.UnicodeBlock block = Character.UnicodeBlock.of((int) text.charAt(i));
            if (block == Character.UnicodeBlock.ARABIC
                    || block == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_A
                    || block == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_B) {
                return true;
            }
        }
        return false;
    }

    /** The same scan over a run of the line's words, for a word row's own text. */
    static boolean joinsGlyphs(Word[] words, int first, int count) {
        for (int i = first; i < first + count && i < words.length; i++) {
            if (joinsGlyphs(words[i].text)) {
                return true;
            }
        }
        return false;
    }

    /** One row of a line. Either a run of words, or one laid-out string. */
    static final class Row {
        final float y;
        final float height;
        final float width;
        /** Index into {@link Line#words} of the row's first word, and how many it holds. */
        final int firstWord;
        final int wordCount;
        /** Set for whole-line, translation and romanization rows. */
        final StaticLayout layout;
        final int kind;
        /** Left edge inside the line's content box; the wrap already removed it for word rows. */
        final float x;
        /**
         * The draw shift that seats a laid-out row on the line's shared strut baseline instead of
         * re-centring the row's own box: the primary font's baseline centred in the row height,
         * less where the layout put its own baseline. Zero for word rows, whose baseline the line
         * already carries, and for the empty-row placeholder.
         */
        final float shift;
        /**
         * Whether the row's text can carry joined-script glyph overlaps ({@link #joinsGlyphs}),
         * scanned once at measure. The Phase 59 one-pass dim composite gates on it: a row whose
         * glyphs never overlap renders identically without the layer, so it keeps the direct
         * draw and the frame pays nothing for it.
         */
        final boolean joined;

        Row(float y, float height, float width, int firstWord, int wordCount, StaticLayout layout,
            int kind, float x, float shift, boolean joined) {
            this.y = y;
            this.height = height;
            this.width = width;
            this.firstWord = firstWord;
            this.wordCount = wordCount;
            this.layout = layout;
            this.kind = kind;
            this.x = x;
            this.shift = shift;
            this.joined = joined;
        }
    }

    static final int KIND_WORDS = 0;
    static final int KIND_TEXT = 1;
    static final int KIND_TRANSLATION = 2;
    static final int KIND_ROMAN = 3;

    /** The three dots of an instrumental interlude, and the gap they fill. */
    static final class Dots {
        final long startMs;
        final long endMs;
        float top;
        float height;
        /** The dot glyph's size: the reference's dot font, 1.3 em of the lyric size. */
        float textSize;
        /** One bullet's advance, measured in the lyric face at {@link #textSize}. */
        float glyphWidth;
        /** The .dotGroup gap between two bullets. */
        float gap;
        /** The whole group: three bullets and the two gaps between them. */
        float width;
        /** Where the group's left edge sits: the same content edge the lyric rows start on. */
        float startX;
        /**
         * How far the group's centre line sits below the row's top edge once the row is fully open
         * (LyricsView.kt:357, {@code (rowHeightUpdated - lineGapUpdated) / 2}). The reference scales
         * the whole group about that point, which moves with the row's own opening tween, so a row
         * giving its height back pulls its dots up into the gap instead of across the line below.
         */
        float centreFromTop;
        /** Baseline below the group's centre line, from the dot font's own line box. */
        float baseline;
        /**
         * How far open the row is, 0 to 1, and where it sits once the rows above it have collapsed.
         * The reference animates an interlude's height rather than reserving it (RippleScroll takes
         * a heights array), so this is the state the renderer writes each frame.
         */
        float open = 1f;
        float drawTop;
        /**
         * Where the group's centre sits once its row has finished moving, which is what the
         * scroll aims at: the row's own opening tween then carries the dots into place instead
         * of the list chasing them (LyricsView.kt:345-346).
         */
        float aimCentre;

        Dots(long startMs, long endMs) {
            this.startMs = startMs;
            this.endMs = endMs;
        }
    }

    /** One lyric line's geometry. */
    static final class Line {
        final int index;
        final boolean background;
        final boolean duetRight;
        final boolean rightAligned;
        final boolean rtl;
        final float top;
        final float height;
        final float lineHeight;
        final float contentStartX;
        final float contentWidth;
        /** Baseline of the first row, in content coordinates. */
        final float baseline;
        final Word[] words;
        final Row[] rows;
        final long startMs;
        final long endMs;
        /** True when the rows' StaticLayouts already carry the right alignment themselves. */
        final boolean layoutsAligned;
        /** How many interlude rows sit above this line, which is how far up it moves when they close. */
        final int blocksAbove;
        /**
         * The slot of the line this one belongs to when it is a background vocal, or -1: a vocal
         * opens while its lead is sung, even before its own words start.
         */
        int leadSlot = -1;
        /**
         * The vertical room this line owns when it folds away: from the bottom of the line above it
         * to its own bottom, i.e. its row plus the gap above it (LyricsView.kt:363-370, slotOf).
         * Only background vocals fold, so only they use it.
         */
        float slot;
        /** {@link #top}, moved up by the interludes above it that are currently closed. */
        float drawTop;
        /**
         * {@link #top} with every running break already at its target: where the line will come
         * to rest, which is the scroll's aim. Using {@link #drawTop} instead made the list pull
         * down with a closing gap and then push back up for the line that took its room.
         */
        float aimTop;

        Line(int index, boolean background, boolean duetRight, boolean rightAligned, boolean rtl,
             float top, float height, float lineHeight, float contentStartX, float contentWidth,
             float baseline, Word[] words, Row[] rows, long startMs, long endMs,
             boolean layoutsAligned, int blocksAbove) {
            this.index = index;
        this.drawTop = top;
        this.aimTop = top;
            this.background = background;
            this.duetRight = duetRight;
            this.rightAligned = rightAligned;
            this.rtl = rtl;
            this.top = top;
            this.height = height;
            this.lineHeight = lineHeight;
            this.contentStartX = contentStartX;
            this.contentWidth = contentWidth;
            this.baseline = baseline;
            this.words = words;
            this.rows = rows;
            this.startMs = startMs;
            this.endMs = endMs;
            this.layoutsAligned = layoutsAligned;
        this.blocksAbove = blocksAbove;
        }
    }

    /**
     * One row of the attribution footer: either a plain (spanned) text row, or the Refined
     * community flow — lead, then the credited people wrapping between them — whose
     * {@link #flow} carries the placed pieces (LyricsFooterRows.kt:282-370).
     */
    static final class FootRow {
        final StaticLayout layout;
        final float y;
        /** The flow row's pieces and profile taps; null on a plain text row. */
        final FooterFlow flow;
        /**
         * The size the row's layouts were measured at. The layouts hold the surface's shared
         * paints, and StaticLayout renders with a paint's *current* size — without restoring this
         * at draw, the rows drew at whatever the lyric passes left behind (the old footer's
         * giant, overlapping, right-clipped credit block, the screenshot's whole look).
         */
        final float fontPx;

        FootRow(StaticLayout layout, float y, FooterFlow flow, float fontPx) {
            this.layout = layout;
            this.y = y;
            this.flow = flow;
            this.fontPx = fontPx;
        }
    }

    /** A flow piece: one pre-measured text run, or an avatar circle when {@link #text} is null. */
    static final class FlowPiece {
        final StaticLayout text;
        final float x;
        final float y;
        final String avatarUrl;
        final float avatarSize;

        FlowPiece(StaticLayout text, float x, float y, String avatarUrl, float avatarSize) {
            this.text = text;
            this.x = x;
            this.y = y;
            this.avatarUrl = avatarUrl;
            this.avatarSize = avatarSize;
        }
    }

    /** Where a person in a flow can be tapped, relative to the row's left edge. */
    static final class FlowTap {
        final String url;
        final float left;
        final float top;
        final float right;
        final float bottom;

        FlowTap(String url, float left, float top, float right, float bottom) {
            this.url = url;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    /** The pieces of a flow row, placed from the row's left edge, with the people one can tap. */
    static final class FooterFlow {
        final FlowPiece[] pieces;
        final FlowTap[] taps;
        /** The row's own height: the wrapped lines' extent, not a single layout's. */
        final float height;

        FooterFlow(FlowPiece[] pieces, FlowTap[] taps, float height) {
            this.pieces = pieces;
            this.taps = taps;
            this.height = height;
        }
    }

    /** The attribution block, at the end of the scroll. */
    static final class Footer {
        final FootRow[] rows;
        final float top;
        final float height;
        /**
         * The slot's left edge — the x every row draws from and the taps are relative to. Held
         * here so measure and draw share one rect and a width divergence between the two passes
         * is structurally impossible (the plan's slot unification; the reference's contentSlot).
         */
        final float left;

        Footer(FootRow[] rows, float top, float height, float left) {
            this.rows = rows;
            this.top = top;
            this.height = height;
            this.left = left;
        }
    }

    // --- Result -------------------------------------------------------------------------------

    final Line[] lines;
    final Dots[] dots;
    final Footer footer;
    /** Baseline-to-baseline distance of a lead line, which the scroll anchor uses. */
    final float lineHeight;
    /** The gap between one lead line's box and the next's, which the scroll's aim cap uses. */
    final float lineGapPx;
    final float contentHeight;
    final float baseFontPx;
    final float textSizePx;
    final boolean wordSynced;

    private LyricsMeasure(Line[] lines, Dots[] dots, Footer footer, float lineHeight,
                          float lineGapPx, float contentHeight, float baseFontPx, float textSizePx,
                          boolean wordSynced) {
        this.lines = lines;
        this.dots = dots;
        this.footer = footer;
        this.lineHeight = lineHeight;
        this.lineGapPx = lineGapPx;
        this.contentHeight = contentHeight;
        this.baseFontPx = baseFontPx;
        this.textSizePx = textSizePx;
        this.wordSynced = wordSynced;
    }

    // --- Measuring ----------------------------------------------------------------------------

    /**
     * Splits an emphasized word into its letters and measures each one, so the renderer can move
     * them apart without measuring anything while it draws.
     *
     * <p>Each letter starts where the whole word's shaping puts it - one layout of the word,
     * read at the letter boundaries, kerning included - and keeps its own measure for its draw
     * and its scale pivot. The reference does the same (LyricsLayoutCalculator.kt:470-478 at
     * v0.20.1, upstream 1d810ad); it used to lay each letter out on its own and walk them by
     * their widths, as this did, and a held "AV" then opened by the kerning the moment the hold
     * began. A prefix measure is not the caret: a kerning pair is taken from the left glyph's
     * advance, so the positions are read off the word's own layout.
     */
    private static void measureLetters(Word word, TextPaint paint) {
        // The constructor's segmentation reused (Phase 149 F2) — the second pass over the same
        // text, per emphasized word, is gone.
        String[] segments = word.letterSegments;
        int n = segments.length;
        int[] starts = new int[n];
        int[] ends = new int[n];
        float[] xs = new float[n];
        float[] widths = new float[n];
        // The whole word, shaped once, wide enough to stay on one line: each letter starts where
        // this run puts its caret.
        StaticLayout shaped = layoutOf(word.text, paint,
                (int) Math.ceil(paint.measureText(word.text)) + 8, Layout.Alignment.ALIGN_NORMAL);
        float wordStart = shaped.getPrimaryHorizontal(0);
        int at = 0;
        for (int i = 0; i < n; i++) {
            starts[i] = at;
            at += segments[i].length();
            ends[i] = at;
            xs[i] = Math.abs(shaped.getPrimaryHorizontal(starts[i]) - wordStart);
            widths[i] = paint.measureText(segments[i]);
        }

        word.letterStart = starts;
        word.letterEnd = ends;
        word.letterX = xs;
        word.letterWidth = widths;

        // The letters share the word's sung window, which ends 250 ms early
        // (LetterSynthesizer.synthesize, :127-139): equal slices, so the swell travels along the
        // word one letter at a time.
        long windowStart = word.startMs;
        long windowEnd = Math.max(windowStart + 1L, word.endMs - LyricsMotion.LETTER_SUNG_TRIM_MS);
        float span = (windowEnd - windowStart) / (float) n;
        word.letterStartMs = new long[n];
        word.letterEndMs = new long[n];
        for (int i = 0; i < n; i++) {
            word.letterStartMs[i] = windowStart + (long) (i * span);
            word.letterEndMs[i] = i == n - 1 ? windowEnd : windowStart + (long) ((i + 1) * span);
        }
    }

    /**
     * Lays the document out for a viewport of {@code width} × {@code height} pixels.
     *
     * <p>{@code paints} supplies the two typefaces the renderer draws with; the method sets their
     * size as it goes and leaves them at the line size when it returns.
     */
    static LyricsMeasure measure(LyricsDocument document, int width, int height, float density,
                                 Config config, TextPaint regular, TextPaint bold) {
        if (document == null || width <= 0) {
            return empty(regular);
        }
        float widthDp = width / Math.max(1f, density);
        boolean wordSynced = document.isWordSynced();
        // Only untimed text is drawn small. A line-synced document is still a lyric being sung, and
        // the reference agrees: LyricsLayoutMetrics.baseFontSizeSp (:18) gives the small formula to
        // LyricsType.Static alone and the large one to every timed type, Line included. Keying this
        // on word-synced timing instead made line-synced lyrics render at 5% of the width against
        // 7% for the same song from a syllable provider, which is the reported "text is tiny".
        boolean plain = LyricsDocument.PLAIN.equals(document.syncType);
        // Only a line-synced document's rows wrap inside a budget (see the comment at DUET_INSET):
        // its active line is the one that grows. Word-synced rows are held at scale 1 and untimed
        // text never grows, so both take the slot whole.
        boolean lineSynced = LyricsDocument.LINE.equals(document.syncType);
        // The landscape face overrides both formulas (see setLandscapeFontPx): one song has one
        // face, and the app lifts every type's base by the same cover-derived factor.
        float baseSp = landscapeFontPx > 0f
                ? landscapeFontPx / density
                : plain
                        ? clamp(widthDp * PLAIN_WIDTH_SHARE, PLAIN_MIN_SP, PLAIN_MAX_SP)
                        : clamp(widthDp * TIMED_WIDTH_SHARE, TIMED_MIN_SP, TIMED_MAX_SP);
        float basePx = baseSp * density;
        float lineHeight = basePx * LINE_HEIGHT_MULTIPLIER;
        float lineGap = basePx * LINE_GAP_EM;
        // The credits size from the synced lyric base whatever the lyrics' own type
        // (creditBaseSp, LyricsFooterRows.kt:140-141 — "so static lyrics (drawn smaller) get the
        // same credits"); the landscape face already lifts every type, see baseSp above.
        float creditBasePx = plain && landscapeFontPx <= 0f
                ? clamp(widthDp * TIMED_WIDTH_SHARE, TIMED_MIN_SP, TIMED_MAX_SP) * density
                : basePx;

        Config cfg = config == null ? new Config() : config;
        long interludeMin = cfg.minimalDots ? INTERLUDE_MIN_MS_MINIMAL : INTERLUDE_MIN_MS;

        ArrayList<Line> out = new ArrayList<>(document.lines.size());
        ArrayList<Dots> dots = new ArrayList<>();
        float cursor = 0f;

        // Whether the document has a second voice at all decides the slot every line may use,
        // so it is a document-wide question (LyricsLayoutCalculator.kt:59).
        boolean hasDuet = false;
        for (int i = 0; i < document.lines.size(); i++) {
            if (document.lines.get(i).isDuetRight) {
                hasDuet = true;
                break;
            }
        }

        int previousEnd = -1;
        for (int i = 0; i < document.lines.size(); i++) {
            LyricsDocument.LyricsLine line = document.lines.get(i);
            if (line.isBackground) {
                // Background vocals are placed with their lead line, below it.
                continue;
            }
            // The slot this line uses, resolved before its break is measured: the break inherits
            // it (see below), so it cannot be computed afterwards.
            boolean duet = line.isDuetRight;
            boolean rtl = isRtl(line.displayText());
            // resolveRightAligned (LyricsLayoutCalculator.kt:254): a plain line hangs from the
            // right only when it is RTL, and a duet puts the guest on the right - mirrored under
            // RTL, so the two voices swap sides instead of both stacking on the right.
            boolean rightAligned = rtl != duet;
            // contentSlot (LyricsLayoutMetrics.kt:39): a document with a second voice narrows its
            // lines on the side they start from, 15% in from that edge instead of 5%. Which side
            // that is mirrors exactly like the alignment above.
            float startShare = hasDuet && rightAligned ? DUET_INSET : CONTENT_INSET;
            float contentStart = width * startShare;
            // The unbudgeted slot: only a line-synced document's rows wrap narrower (see the
            // budget comment above), and the wrap width is resolved inside buildLine, per row kind.
            float contentWidth = width * (hasDuet ? 0.95f - startShare : CONTENT_WIDTH);

            // An instrumental gap before this line becomes its own dot row.
            long gapStart;
            long gapEnd = line.startMs;
            if (previousEnd >= 0) {
                gapStart = previousEnd;
            } else {
                gapStart = 0L;
            }
            if (line.startMs - gapStart >= interludeMin) {
                Dots block = new Dots(gapStart, gapEnd);
                // The reference measures three separate "•" layouts at the dot font size and packs
                // them at one glyph plus one gap each; both numbers come from the measure, so the
                // group is exactly as wide as the glyphs it draws.
                block.textSize = basePx * DOT_SCALE;
                bold.setTextSize(block.textSize);
                block.glyphWidth = bold.measureText(DOT_GLYPH);
                block.baseline = dotBaseline(bold);
                bold.setTextSize(basePx);
                block.gap = dotGap(density, width);
                block.width = block.glyphWidth * 3f + block.gap * 2f;
                // One lyric row, and no gap after it (LyricsView.kt:389-395).
                block.height = lineHeight;
                block.centreFromTop = (lineHeight - lineGap) * 0.5f;
                block.top = cursor;
                block.aimCentre = cursor + block.centreFromTop;
                // The dots inherit the alignment of the line they lead into
                // (LyricsLayoutCalculator.kt:327-337): a duet turn or an RTL line puts its break
                // on the same side and in the same slot, instead of always on the left edge of
                // the plain column, which read as a different speaker's break.
                block.startX = rightAligned
                        ? contentStart + contentWidth - block.width : contentStart;
                dots.add(block);
                cursor += block.height;
            }

            float top = cursor;
            Line lead = buildLine(i, line, basePx, lineHeight, contentStart, contentWidth,
                    rightAligned, rtl, top, wordSynced, lineSynced, regular, bold, cfg, dots.size());
            out.add(lead);
            cursor += lead.height;
            int leadSlot = out.size() - 1;

            int[] children = document.childrenOf(i);
            for (int c = 0; c < children.length; c++) {
                LyricsDocument.LyricsLine child = document.lines.get(children[c]);
                cursor += basePx * NOTES_TO_BACKGROUND_GAP;
                float childTop = cursor;
                Line previous = out.get(out.size() - 1);
                Line box = buildLine(children[c], child, basePx * BACKGROUND_SCALE,
                        lineHeight * BACKGROUND_SCALE, contentStart, contentWidth,
                        rightAligned, rtl, childTop, wordSynced, lineSynced, regular, bold, cfg, dots.size());
                box.leadSlot = leadSlot;
                box.slot = Math.max(0f, childTop + box.height - (previous.top + previous.height));
                out.add(box);
                cursor += box.height;
            }
            cursor += lineGap;
            long end = line.endMs;
            if (end > previousEnd) {
                previousEnd = (int) Math.min(Integer.MAX_VALUE, end);
            }
        }

        // The footer starts at the LAST CONTENT ROW's own bottom — not the cursor, whose tail
        // carries the last line's line-gap and any child gaps: those rode between the last
        // lyric and the credits and read as the "always space" the reader's walk called out.
        // The block's first margin (0.75 of the row font) now sits directly on the last row.
        float footerStart = out.isEmpty() ? cursor
                : out.get(out.size() - 1).top + out.get(out.size() - 1).height;
        // The credits switch gates the block whole: off, no footer is built and the column ends
        // at the last lyric (the scroll range shrinks with it — contentHeight rides footerStart).
        Footer footer = cfg.showCredits
                ? buildFooter(document, width, density, creditBasePx, lineHeight, footerStart,
                        regular, bold)
                : null;
        // Credits off keeps the same scrollable tail under the last lyric that the block's own
        // trailing pad gives the on state (the reader's ask) — otherwise the max scroll stops
        // the last line exactly at the fade start with no room at all.
        float contentHeight = footer == null
                ? cursor + creditBasePx * 2f
                : footerStart + footer.height;

        regular.setTextSize(basePx);
        bold.setTextSize(basePx);
        return new LyricsMeasure(out.toArray(new Line[0]), dots.toArray(new Dots[0]), footer,
                lineHeight, lineGap, contentHeight, basePx, basePx, wordSynced);
    }

    private static LyricsMeasure empty(TextPaint regular) {
        return new LyricsMeasure(new Line[0], new Dots[0], null, 0f, 0f, 0f,
                regular.getTextSize(), regular.getTextSize(), false);
    }

    /**
     * One line, at its own size, into boxes.
     *
     * <p>Only a word-synced line is measured word by word, because only its wipe needs the advance
     * of each word. Every other line is wrapped by the platform as one string: the parsers give a
     * line-synced line a single {@code Word} holding the whole text (TTML's line timing has no
     * spans, LRC's has no word marks), and laying that out as a word made it one unbreakable box
     * as wide as the sentence, so a long line ran off the right edge instead of wrapping inside
     * the column.
     */
    private static Line buildLine(int index, LyricsDocument.LyricsLine line, float size,
                                  float lineHeight, float contentStart, float contentWidth,
                                  boolean rightAligned, boolean rtl, float top, boolean wordSynced,
                                  boolean lineSynced, TextPaint regular, TextPaint bold,
                                  Config config, int blocksAbove) {
        regular.setTextSize(size);
        bold.setTextSize(size);
        TextPaint paint = bold;

        ArrayList<Row> rows = new ArrayList<>(3);
        Word[] words;
        float y = 0f;
        float lineWidth = 0f;

        if (wordSynced && !line.words.isEmpty()) {
            // RTL joins its letters, so one word is one run there; see mergedGlued. Latin
            // fragments stay split whatever the line's direction is.
            List<LyricsDocument.LyricsWord> source = mergedGlued(line.words);
            words = new Word[source.size()];
            float[] widths = new float[source.size()];
            boolean[] glue = new boolean[source.size()];
            for (int i = 0; i < words.length; i++) {
                words[i] = new Word(source.get(i));
                widths[i] = paint.measureText(words[i].text);
                words[i].width = widths[i];
                if (words[i].emphasized) {
                    // The row slot stays the word's own kerned measure: each letter starts where
                    // the whole word's shaping puts it (measureLetters), so a hold no longer
                    // spreads the word by the kerning that solo letters lose.
                    measureLetters(words[i], paint);
                }
                glue[i] = words[i].glue;
            }
            // A run of words glued to each other is shaped once, and each takes its span of that
            // run: the font's kerning across a syllable seam applies (kernedAdvances).
            kernedAdvances(words, widths, paint);
            float gap = paint.measureText("0") * WORD_GAP_CH;
            String[] tokens = new String[words.length];
            for (int i = 0; i < words.length; i++) {
                tokens[i] = words[i].text;
            }
            int[] breaks = wrap(tokens, widths, glue, gap, contentWidth);
            for (int r = 0; r < breaks.length - 1; r++) {
                int first = breaks[r];
                int count = breaks[r + 1] - first;
                float x = 0f;
                float rowWidth = 0f;
                for (int i = first; i < first + count; i++) {
                    if (i > first) {
                        x += glue[i] ? 0f : gap;
                    }
                    words[i].x = x;
                    x += widths[i];
                    rowWidth = x;
                }
                placeRow(words, first, count, rowWidth, rtl);
                rows.add(new Row(y, lineHeight, rowWidth, first, count, null, KIND_WORDS, 0f, 0f,
                        joinsGlyphs(words, first, count)));
                if (rowWidth > lineWidth) {
                    lineWidth = rowWidth;
                }
                y += lineHeight;
            }
        } else {
            words = new Word[0];
            String text = line.text;
            // A line-synced whole-string row wraps inside the growth budget; an untimed one never
            // grows and takes the slot whole (a line-timed line in a word-synced song reaches this
            // path too, and the plugin holds word-synced songs at scale 1 — see the budget comment).
            List<String> wrapped = wrapText(paint, text,
                    lineSynced ? contentWidth / ACTIVE_LINE_SCALE : contentWidth);
            for (int r = 0; r < wrapped.size(); r++) {
                StaticLayout layout = layoutOf(wrapped.get(r), paint, (int) Math.ceil(contentWidth),
                        alignment(rightAligned, isRtl(wrapped.get(r))));
                rows.add(new Row(y, lineHeight, measuredWidth(layout), -1, 0, layout, KIND_TEXT, 0f,
                        // The row sits on the line's strut baseline (LyricsLayoutCalculator.kt:380-386):
                        // the same formula Line.baseline carries, with the same paint the row was
                        // laid out with. For a Latin single-line row this equals today's centre —
                        // the centre of the primary font's box IS the strut — while a CJK row,
                        // whose fallback font's box is taller and baseline lower, is pulled up onto
                        // the shared baseline instead of sinking toward the next line.
                        rowShift(layout, baselineOf(paint, lineHeight)),
                        joinsGlyphs(layout.getText())));
                if (measuredWidth(layout) > lineWidth) {
                    lineWidth = measuredWidth(layout);
                }
                y += lineHeight;
            }
            if (wrapped.isEmpty()) {
                rows.add(new Row(0f, lineHeight, 0f, -1, 0, null, KIND_TEXT, 0f, 0f, false));
                y = lineHeight;
            }
        }

        if (config.showTranslation && !TextUtils.isEmpty(line.translation)) {
            y += size * LINE_TO_NOTE_GAP;
            TextPaint small = regular;
            small.setTextSize(size * TRANSLATION_SCALE);
            // The notes always wrap inside the budget, whatever the document times: they ride a
            // line that may grow (LyricsLayoutCalculator.kt:88, layout.contentWidth / 1.05).
            List<String> wrapped = wrapText(small, line.translation,
                    contentWidth / ACTIVE_LINE_SCALE);
            // Part C: the block hangs at the line's edge and its rows anchor at the block's own
            // reading-start edge (the reader's B pick on the mockup) — an RTL block goes ragged
            // left like a Persian book, an LTR block ragged right, whatever edge the line hangs
            // from. Two passes: lay every row out left-anchored first (the constant is the row's
            // own paragraph only — the app's box move, LyricsLayoutCalculator.kt:89,98, without
            // forcing any paragraph direction), then place them from the block's width.
            StaticLayout[] layouts = new StaticLayout[wrapped.size()];
            float[] advances = new float[wrapped.size()];
            for (int r = 0; r < wrapped.size(); r++) {
                layouts[r] = layoutOf(wrapped.get(r), small, (int) Math.ceil(contentWidth),
                        leftAnchoredAlignment(isRtl(wrapped.get(r))));
                advances[r] = measuredWidth(layouts[r]);
                if (advances[r] > lineWidth) {
                    lineWidth = advances[r];
                }
            }
            float blockWidth = 0f;
            for (float adv : advances) {
                if (adv > blockWidth) {
                    blockWidth = adv;
                }
            }
            boolean blockRtl = isRtl(line.translation);
            for (int r = 0; r < wrapped.size(); r++) {
                float rowHeight = size * TRANSLATION_SCALE * LINE_HEIGHT_MULTIPLIER;
                // The note's strut rides the same paint the row was laid out with, at its own
                // 0.6-scale row height.
                rows.add(new Row(y, rowHeight, advances[r], -1, 0, layouts[r],
                        KIND_TRANSLATION,
                        blockRowX(rightAligned, blockRtl, contentWidth, blockWidth, advances[r]),
                        rowShift(layouts[r], baselineOf(small, rowHeight)),
                        joinsGlyphs(wrapped.get(r))));
                y += rowHeight + size * NOTE_GAP;
            }
            small.setTextSize(size);
        }
        if (config.showRomanization && !TextUtils.isEmpty(line.romanization)) {
            y += size * LINE_TO_NOTE_GAP;
            TextPaint small = regular;
            small.setTextSize(size * ROMAN_SCALE);
            List<String> wrapped = wrapText(small, line.romanization,
                    contentWidth / ACTIVE_LINE_SCALE);
            // The translation block's Part C shape: left-anchored layouts, then the block's
            // reading-start edge places them (the romanization is Latin, so this is the ragged
            // right shape under a right-hung RTL line — flush left inside the block).
            StaticLayout[] layouts = new StaticLayout[wrapped.size()];
            float[] advances = new float[wrapped.size()];
            for (int r = 0; r < wrapped.size(); r++) {
                layouts[r] = layoutOf(wrapped.get(r), small, (int) Math.ceil(contentWidth),
                        leftAnchoredAlignment(isRtl(wrapped.get(r))));
                advances[r] = measuredWidth(layouts[r]);
                if (advances[r] > lineWidth) {
                    lineWidth = advances[r];
                }
            }
            float blockWidth = 0f;
            for (float adv : advances) {
                if (adv > blockWidth) {
                    blockWidth = adv;
                }
            }
            boolean blockRtl = isRtl(line.romanization);
            for (int r = 0; r < wrapped.size(); r++) {
                float rowHeight = size * ROMAN_SCALE * LINE_HEIGHT_MULTIPLIER;
                rows.add(new Row(y, rowHeight, advances[r], -1, 0, layouts[r],
                        KIND_ROMAN,
                        blockRowX(rightAligned, blockRtl, contentWidth, blockWidth, advances[r]),
                        rowShift(layouts[r], baselineOf(small, rowHeight)),
                        joinsGlyphs(wrapped.get(r))));
                y += rowHeight + size * NOTE_GAP;
            }
            small.setTextSize(size);
        }

        float height = Math.max(lineHeight, y);
        float baseline = baselineOf(paint, lineHeight);
        return new Line(index, line.isBackground, line.isDuetRight, rightAligned, rtl, top,
                height, lineHeight, contentStart, contentWidth, baseline, words,
                rows.toArray(new Row[0]), line.startMs, line.endMs, rightAligned, blocksAbove);
    }

    /**
     * The physical edge a whole-string row hangs from: the line's side, whatever language the
     * row itself is. The layout resolves the constant against the ROW's own paragraph direction
     * (the deprecated constructor runs FIRSTSTRONG_LTR per row string), so the pair picks the
     * constant whose resolution lands the row on the line's edge: an RTL paragraph's NORMAL is
     * its start and an LTR paragraph's OPPOSITE is its end, both the right when rightAligned,
     * both the left when not. This is the app's rule — a supplement measures with the line's
     * side and hangs from that edge (LyricsLayoutCalculator.kt:89,98) — so a Persian translation
     * under an English line sits left with it instead of wherever its own first-strong
     * character puts it, which is what the 2026-11-13 scatter was. Forcing one paragraph
     * direction instead would reorder a pure-RTL row's runs; the constant alone cannot, so the
     * run order stays the shaper's business.
     */
    private static Layout.Alignment alignment(boolean rightAligned, boolean rtl) {
        return rightAligned != rtl ? Layout.Alignment.ALIGN_OPPOSITE : Layout.Alignment.ALIGN_NORMAL;
    }

    /**
     * The supplement layouts anchor internally at their LEFT edge whatever edge the line hangs
     * from (Part C's port of the app's box move, LyricsLayoutCalculator.kt:89,98): an RTL
     * paragraph's OPPOSITE is its end — the left — and an LTR paragraph's NORMAL is its start,
     * also the left. The runs stay the shaper's business; the placement rides {@code Row.x}
     * instead of the constant.
     */
    private static Layout.Alignment leftAnchoredAlignment(boolean rtl) {
        return rtl ? Layout.Alignment.ALIGN_OPPOSITE : Layout.Alignment.ALIGN_NORMAL;
    }

    /**
     * A supplement row's offset from the line's content edge (Part C): the block hangs at the
     * line's edge and its rows anchor at the block's own reading-start edge — an RTL block's
     * rows flush at their right (ragged left, the Persian book shape), an LTR block's rows
     * flush at their left (ragged right). A single-row block lands exactly on the line's edge
     * in both directions, so nothing moves there.
     */
    private static float blockRowX(boolean rightAligned, boolean blockRtl, float contentWidth,
                                   float blockWidth, float advance) {
        if (!rightAligned) {
            return blockRtl ? blockWidth - advance : 0f;
        }
        return blockRtl ? contentWidth - advance : contentWidth - blockWidth;
    }

    /**
     * Lays one row's words out in visual order.
     *
     * <p>The words are measured in reading order, so a row whose base direction is right to left
     * has to be mirrored inside its own width. Mirroring every word on its own also reverses the
     * words of a Latin run inside such a line, which is the reader's "RTL for some parts": a quoted
     * English sentence came out with its words the wrong way round, and so did a Latin word quoted
     * inside a Persian line. Direction is therefore decided per run, not per line - the two levels
     * a browser's inline layout gives the same sentence. A run keeps its own reading order and the
     * runs are placed one after another along the line's base direction
     * ({@code LyricsLayoutCalculator.kt:549} mirrors the row as a whole, which is what this refines).
     *
     * <p>That is as much of UAX#9 as a lyric row needs: the numbers and punctuation in a mixed line
     * take the run they sit in rather than a level of their own.
     */
    private static void placeRow(Word[] words, int first, int count, float rowWidth,
                                 boolean baseRtl) {
        if (count <= 0) {
            return;
        }
        int base = baseRtl ? DIR_RTL : DIR_LTR;
        // A neutral word joins the run on its reading side, and the line's own direction when the
        // row holds no strong word at all ("1979", "...", "-").
        int lead = base;
        for (int i = 0; i < count; i++) {
            if (words[first + i].dir != DIR_NEUTRAL) {
                lead = words[first + i].dir;
                break;
            }
        }
        int[] dir = new int[count];
        int run = lead;
        for (int i = 0; i < count; i++) {
            int own = words[first + i].dir;
            if (own != DIR_NEUTRAL) {
                run = own;
            }
            dir[i] = run;
            words[first + i].rtl = run == DIR_RTL;
        }

        // The run blocks, measured before any word moves: a run's width is its own boxes, and the
        // gap in front of it is the gap the wrap already left between it and its neighbour.
        int[] start = new int[count];
        int[] end = new int[count];
        float[] runWidth = new float[count];
        float[] runLead = new float[count];
        int runs = 0;
        for (int i = 0; i < count; ) {
            int j = i + 1;
            while (j < count && dir[j] == dir[i]) {
                j++;
            }
            start[runs] = i;
            end[runs] = j;
            float left = words[first + i].x;
            float right = words[first + j - 1].x + words[first + j - 1].width;
            runWidth[runs] = right - left;
            runLead[runs] = i == 0 ? 0f
                    : left - (words[first + i - 1].x + words[first + i - 1].width);
            runs++;
            i = j;
        }

        float cursor = baseRtl ? rowWidth : 0f;
        for (int r = 0; r < runs; r++) {
            float origin;
            if (baseRtl) {
                cursor -= runLead[r];
                origin = cursor - runWidth[r];
                cursor = origin;
            } else {
                origin = cursor + runLead[r];
                cursor = origin + runWidth[r];
            }
            float inside = words[first + start[r]].x;
            boolean runRtl = dir[start[r]] == DIR_RTL;
            for (int i = start[r]; i < end[r]; i++) {
                Word word = words[first + i];
                float offset = word.x - inside;
                word.x = runRtl ? origin + runWidth[r] - offset - word.width : origin + offset;
            }
        }
    }

    /**
     * How far each word moves the pen, for the layout. A run of words glued to each other (the
     * syllables of one word, "To"+"day") is shaped once and each takes its span of that run, so
     * the font's kerning across the seam applies - the reference's rule (LyricsLayoutCalculator
     * .kt:534-557 at v0.20.1, upstream 1d810ad: "A run of glued pieces is shaped once, and each
     * piece advances by its span of that run"). A word on its own keeps its own measure. Both
     * the row's advance and {@link Word#width} take the span, so the row's runs stay consistent;
     * a difference is only ever a kerning. A run with a right-to-left word in it is left alone:
     * the merged-RTL words above it already draw as one box, and placeRow mirrors those by
     * their own width.
     */
    private static void kernedAdvances(Word[] words, float[] widths, TextPaint paint) {
        int runStart = 0;
        while (runStart < words.length) {
            int runEnd = runStart + 1;
            while (runEnd < words.length && words[runEnd].glue) {
                runEnd++;
            }
            if (runEnd - runStart > 1) {
                boolean ltr = true;
                StringBuilder text = new StringBuilder();
                for (int k = runStart; k < runEnd; k++) {
                    text.append(words[k].text);
                    ltr &= words[k].dir != DIR_RTL;
                }
                if (ltr) {
                    String run = text.toString();
                    StaticLayout shaped = layoutOf(run, paint,
                            (int) Math.ceil(paint.measureText(run)) + 8,
                            Layout.Alignment.ALIGN_NORMAL);
                    float x = shaped.getPrimaryHorizontal(0);
                    int offset = 0;
                    for (int k = runStart; k < runEnd; k++) {
                        offset += words[k].text.length();
                        float next = shaped.getPrimaryHorizontal(offset);
                        widths[k] = Math.max(0f, next - x);
                        words[k].width = widths[k];
                        x = next;
                    }
                }
            }
            runStart = runEnd;
        }
    }

    /**
     * One run per word for the RTL fragments of a line.
     *
     * <p>Arabic and Persian letters join, and a fragment measured and drawn on its own takes its
     * isolated or initial form: two neighbouring fragments then overlap at the join, which paints
     * the same grey twice and leaves a brighter patch there. That is the reader's "the letters
     * that get connected ... have parts that are brighter". Drawing the whole word as one run
     * shapes it correctly and paints each pixel once. The price is the sub-word wipe on a line the
     * source timed per syllable; the reference suppresses letter emphasis for these scripts for
     * the same reason (RtlDetector.kt:5).
     *
     * <p>Only those fragments merge. A hyphenated "Hel-" + "lo" is two boxes on purpose, whatever
     * the line's direction is, so its sub-word wipe survives.
     */
    private static List<LyricsDocument.LyricsWord> mergedGlued(
            List<LyricsDocument.LyricsWord> source) {
        ArrayList<LyricsDocument.LyricsWord> out = new ArrayList<>(source.size());
        for (int i = 0; i < source.size(); i++) {
            LyricsDocument.LyricsWord word = source.get(i);
            if (i > 0 && word.glueToPrevious && !out.isEmpty()
                    && direction(out.get(out.size() - 1).text) != DIR_LTR
                    && direction(word.text) != DIR_LTR) {
                LyricsDocument.LyricsWord previous = out.remove(out.size() - 1);
                out.add(new LyricsDocument.LyricsWord(previous.text + word.text, previous.startMs,
                        Math.max(previous.endMs, word.endMs), previous.glueToPrevious,
                        previous.romanization));
            } else {
                out.add(word);
            }
        }
        return out;
    }

    private static float baselineOf(TextPaint paint, float lineHeight) {
        android.graphics.Paint.FontMetricsInt fm = paint.getFontMetricsInt();
        float textHeight = fm.descent - fm.ascent;
        return (lineHeight - textHeight) * 0.5f - fm.ascent;
    }

    /**
     * The draw shift that seats a laid-out row on the strut: where the strut puts the primary
     * font's baseline, less where the layout put its own. The draw adds it instead of re-centring
     * the row's box, whose height a CJK fallback font inflates.
     */
    private static float rowShift(StaticLayout layout, float strut) {
        return strut - layout.getLineBaseline(0);
    }

    private static float measuredWidth(StaticLayout layout) {
        float widest = 0f;
        for (int i = 0; i < layout.getLineCount(); i++) {
            float width = layout.getLineRight(i) - layout.getLineLeft(i);
            if (width > widest) {
                widest = width;
            }
        }
        return widest;
    }

    @SuppressWarnings("deprecation")
    private static StaticLayout layoutOf(CharSequence text, TextPaint paint, int width,
                                         Layout.Alignment alignment) {
        return new StaticLayout(text == null ? "" : text, paint, Math.max(1, width), alignment,
                1f, 0f, false);
    }

    // --- Wrapping -----------------------------------------------------------------------------

    /**
     * Greedy fill on the mobile wrapper's rules (LineWrapper.kt): as much on each row as fits, and
     * a break only where one is allowed. Syllables the source wrote without a space between them
     * ({@code glue}) form one word group that moves to the next row whole; only a group wider than
     * a whole row breaks inside itself, where it fills a row and what follows carries on in the
     * room left. A closing mark never opens a row, and a broken word is not left as one lone
     * piece on the last row.
     *
     * <p>Returns the start index of each row plus {@code widths.length} as a sentinel.
     */
    static int[] wrap(String[] tokens, float[] widths, boolean[] glue, float gap, float maxWidth) {
        int n = widths.length;
        if (n == 0) {
            return new int[]{0};
        }

        // Whether each token's word group (its glued run) fits a row by itself. A run ends where
        // the next token is not glued to it, so one pass closes out each run's width in turn.
        boolean[] runFits = new boolean[n];
        int runStart = 0;
        float runWidth = 0f;
        for (int i = 0; i < n; i++) {
            if (i > 0 && !glue[i]) {
                for (int k = runStart; k < i; k++) {
                    runFits[k] = runWidth <= maxWidth;
                }
                runStart = i;
                runWidth = 0f;
            }
            runWidth += widths[i];
        }
        for (int k = runStart; k < n; k++) {
            runFits[k] = runWidth <= maxWidth;
        }

        // Greedy, with the wrapper's candidate rule (LineWrapper.kt:86-104): when a row overflows
        // it breaks at the latest position a break was allowed. A glued group's inside boundaries
        // are never candidates while the group fits a row, so the break lands before the group's
        // head and the group moves down whole; a group wider than a row fills a row and breaks
        // inside itself, and what follows carries on in the room left.
        ArrayList<Integer> starts = new ArrayList<>();
        starts.add(0);
        float used = 0f;
        int candidate = 0;
        int i = 0;
        while (i < n) {
            if (canBreakBefore(i, tokens, glue, runFits) && !closes(tokens[i])) {
                candidate = i;
            }
            float advance = widths[i] + (used > 0f && !glue[i] ? gap : 0f);
            int rowStart = starts.get(starts.size() - 1);
            if (used + advance > maxWidth && used > 0f) {
                if (closes(tokens[i]) && i > rowStart) {
                    // This plugin's own rule, kept from the first port and stricter than the
                    // mobile wrapper, which honours closing marks in text mode only: a closing
                    // mark is carried with the row above even when it overflows by a little.
                    used += advance;
                    i++;
                    continue;
                }
                int breakAt = candidate > rowStart ? candidate : i;
                starts.add(breakAt);
                i = breakAt;
                used = 0f;
            } else {
                used += advance;
                i++;
            }
        }

        // A word broken so that one piece of it is left alone on the last row takes one more piece
        // down with it, when the row above keeps two and it fits (LineWrapper.kt:106-117). Only a
        // fragment is repaired — a lone whole word on the last row is ordinary wrapping.
        int rows = starts.size();
        if (rows >= 2) {
            int lastStart = starts.get(rows - 1);
            int prevStart = starts.get(rows - 2);
            int moved = lastStart - 1;
            if (n - lastStart == 1 && glue[lastStart] && moved - prevStart >= 2
                    && canBreakBefore(moved, tokens, glue, runFits) && !closes(tokens[moved])) {
                float width = 0f;
                for (int k = moved; k < n; k++) {
                    width += widths[k] + (k > moved && !glue[k] ? gap : 0f);
                }
                if (width <= maxWidth) {
                    starts.set(rows - 1, moved);
                }
            }
        }

        int[] out = new int[starts.size() + 1];
        for (i = 0; i < starts.size(); i++) {
            out[i] = starts.get(i);
        }
        out[starts.size()] = n;
        return out;
    }

    /**
     * The mobile wrapper's break permission (LineWrapper.kt:77-82): a break between words is
     * always allowed; inside a glued group only when the group is wider than a whole row, and
     * then not against punctuation.
     */
    private static boolean canBreakBefore(int idx, String[] tokens, boolean[] glue,
                                          boolean[] runFits) {
        if (idx == 0 || !glue[idx]) {
            return true;
        }
        return !runFits[idx] && punctuationAllows(tokens, idx);
    }

    /** Not before closing punctuation, nor after an opening bracket (LineWrapper.kt:59-63). */
    private static boolean punctuationAllows(String[] tokens, int idx) {
        String prev = tokens[idx - 1];
        String cur = tokens[idx];
        if (prev == null || prev.isEmpty() || cur == null || cur.isEmpty()) {
            return true;
        }
        return NO_BREAK_BEFORE.indexOf(cur.charAt(0)) < 0
                && NO_BREAK_AFTER.indexOf(prev.charAt(prev.length() - 1)) < 0;
    }

    /** Punctuation that cannot open a row, in the Latin and CJK sets the mobile wrapper honours. */
    private static boolean closes(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        int cp = token.codePointAt(0);
        return CLOSING.indexOf((char) (cp < 0x10000 ? cp : 0)) >= 0;
    }

    private static final String CLOSING = ",.;:!?)]}>，。、；：！？）】》」』”’,.!?;:";

    /** The mobile wrapper's own punctuation sets, ported verbatim (LineWrapper.kt:20-22). */
    private static final String NO_BREAK_BEFORE = "、。，．・：；？！゛゜ヽヾゝゞ々）］｝」』】〕〉》〙〗〟’”｠»,.!?)]}…‥";
    private static final String NO_BREAK_AFTER = "（［｛「『【〔〈《〘〖〝‘“｟([{";

    /**
     * Wraps a plain string. Tokens break between whitespace — Character.isWhitespace, which also
     * catches the U+3000 ideographic space the old split(" ") missed — and between two characters
     * where either neighbour is CJK (overflowFragments, LyricsLayoutCalculator.kt:209-224).
     * Japanese and Chinese are written without spaces, and before this a no-space line was one
     * token: it went to the layout "to be broken by the layout itself", the platform drew its
     * several visual lines inside one Row, buildLine advanced y once, and every line below was
     * positioned a row too high — the glyphs drew straight over the next line. Tokens are packed
     * into rows greedily as before, a single space re-joined between whitespace-cut tokens and
     * nothing between CJK-cut ones; a token still wider than a whole row is cut between graphemes
     * (wrapFragments' fits path, LyricsLayoutCalculator.kt:226-236), so every returned row fits
     * the wrap width, one StaticLayout per row stays one visual line, and the row counting of
     * buildLine is right again.
     */
    private static List<String> wrapText(TextPaint paint, String text, float maxWidth) {
        ArrayList<String> rows = new ArrayList<>();
        if (TextUtils.isEmpty(text)) {
            return rows;
        }
        // The break points, as [start, end) offsets; spaced records whether whitespace fell
        // between a fragment and the one before it (a CJK cut has none).
        ArrayList<int[]> fragments = new ArrayList<>();
        ArrayList<Boolean> spaced = new ArrayList<>();
        int start = -1;
        boolean fragSpaced = false;
        boolean pendingSpace = false;
        for (int i = 0; i <= text.length(); i++) {
            if (i == text.length() || Character.isWhitespace(text.charAt(i))) {
                if (start >= 0) {
                    fragments.add(new int[]{start, i});
                    spaced.add(fragSpaced);
                    start = -1;
                }
                pendingSpace = true;
                continue;
            }
            char c = text.charAt(i);
            if (start < 0) {
                start = i;
                fragSpaced = pendingSpace;
            } else if ((CjkDetector.isCjk(c) || CjkDetector.isCjk(text.charAt(i - 1)))
                    && !Character.isLowSurrogate(c)) {
                // Keep a surrogate pair whole.
                fragments.add(new int[]{start, i});
                spaced.add(fragSpaced);
                start = i;
                fragSpaced = false;
            }
        }
        StringBuilder row = new StringBuilder();
        for (int f = 0; f < fragments.size(); f++) {
            String token = text.substring(fragments.get(f)[0], fragments.get(f)[1]);
            if (row.length() > 0) {
                String candidate = spaced.get(f) ? row + " " + token : row.toString() + token;
                if (paint.measureText(candidate) <= maxWidth) {
                    row.setLength(0);
                    row.append(candidate);
                    continue;
                }
                rows.add(row.toString());
                row.setLength(0);
            }
            if (paint.measureText(token) > maxWidth) {
                // A token wider than a whole row is cut between graphemes, glued, so it fills
                // rows and breaks instead of running off-screen or over the next line.
                String[] graphemes = GraphemeSegmenter.segment(token);
                StringBuilder piece = new StringBuilder();
                for (String g : graphemes) {
                    if (piece.length() > 0 && paint.measureText(piece.toString() + g) > maxWidth) {
                        rows.add(piece.toString());
                        piece.setLength(0);
                    }
                    piece.append(g);
                }
                row.append(piece);
            } else {
                row.append(token);
            }
        }
        if (row.length() > 0) {
            rows.add(row.toString());
        }
        return rows;
    }

    // --- Footer -------------------------------------------------------------------------------

    /** One credited person in a flow row: the role text, the {@code @name}, and the optional links. */
    private static final class CreditPerson {
        final String role;
        final String name;
        final String avatarUrl;
        final String profileUrl;

        CreditPerson(String role, String name, String avatarUrl, String profileUrl) {
            this.role = role;
            this.name = name;
            this.avatarUrl = avatarUrl;
            this.profileUrl = profileUrl;
        }
    }

    /**
     * The attribution footer, in the reference's Refined look ({@code refinedCredits = true},
     * RenderConfig.kt:81-82 — the app screenshot's design): the writers first, then either the
     * community flow line or the plain "Provided by" row, all two-tone. The old classic look's
     * note row and its "Switch source" chip are gone — source switching lives in the 3-dots
     * picker, which the app has and our chip duplicated.
     */
    private static Footer buildFooter(LyricsDocument document, int width, float density,
                                      float creditBasePx, float lineHeightPx, float top,
                                      TextPaint regular, TextPaint bold) {
        LyricsDocument.Attribution attribution = document.attribution();
        ArrayList<FootRow> rows = new ArrayList<>(4);
        // One slot for measure and draw: the rows wrap inside it and the draw starts at its left,
        // so neither pass can derive a different rect — the reference's contentSlot shape
        // (LyricsView.kt:225), and the structural answer to the old footer's right-edge clip.
        float slotLeft = width * CONTENT_INSET;
        float slotWidth = width * CONTENT_WIDTH;
        float writersFontPx = creditBasePx * CREDIT_WRITERS_SIZE * CREDIT_SCALE * CREDIT_REFINED_MULT;
        float otherFontPx = creditBasePx * CREDIT_OTHER_SIZE * CREDIT_SCALE * CREDIT_REFINED_MULT;

        // The community key follows the reference (ParsedLyrics.kt:45) — the Spicy source with a
        // person attached. Our old "origin empty" check never fired: originOf always answers a
        // display name, so every maker hid behind the plain "Provided by" row (the reader's
        // screenshot divergence).
        boolean community = "Spicy Lyrics".equals(attribution.provider)
                && (!TextUtils.isEmpty(attribution.maker) || !TextUtils.isEmpty(attribution.uploader));
        // A provider is mandatory wherever lyrics are shown (developers.spicylyrics.org/docs/
        // attribution); a commercial source has nothing else to credit, so this is the whole
        // footer for it. The origin collapses "Spicy Lyrics Community" to "Spicy Lyrics"
        // (ParsedLyrics.kt:39-41), and the refined look drops the colon.
        String origin = TextUtils.isEmpty(attribution.origin)
                ? attribution.provider : attribution.origin;
        if ("Spicy Lyrics Community".equals(origin)) {
            origin = "Spicy Lyrics";
        }
        String providerText = TextUtils.isEmpty(origin) ? null : "Provided by " + origin;

        ArrayList<CreditPerson> people = new ArrayList<>(2);
        if (!TextUtils.isEmpty(attribution.maker)) {
            people.add(new CreditPerson("Made by", attribution.maker, attribution.makerAvatarUrl,
                    trustedProfile(attribution.makerUrl)));
        }
        if (!TextUtils.isEmpty(attribution.uploader)) {
            // The uploader's role follows the maker's presence (ParsedLyrics.kt:48): an
            // uploader-only community sync reads "Made by", a foreign source's "Submitted by".
            String role = !TextUtils.isEmpty(attribution.maker) ? "Uploaded by"
                    : community ? "Made by" : "Submitted by";
            people.add(new CreditPerson(role, attribution.uploader, attribution.uploaderAvatarUrl,
                    trustedProfile(attribution.uploaderUrl)));
        }

        // Row tops ride the reference's footerRowTops: each row's margin goes on first, then the
        // row, then the cursor sits at its bottom. The first row's margin is the 1.5 L gap under
        // the last lyric (the walk's final distance), later rows 0.3 of their own font.
        float y = top;
        boolean firstRow = true;
        if (!attribution.songwriters.isEmpty()) {
            y += firstRow ? lineHeightPx * CREDIT_FIRST_GAP_LINES : writersFontPx * CREDIT_ROW_MARGIN;
            StaticLayout layout = spannedLayout("Written by", TextUtils.join(", ", attribution.songwriters),
                    CREDIT_LABEL_ALPHA, CREDIT_VALUE_ALPHA, bold, writersFontPx, slotWidth);
            rows.add(new FootRow(layout, y, null, writersFontPx));
            y += layout.getHeight();
            firstRow = false;
        }
        if (!people.isEmpty()) {
            // A sync with named people rides one flowing line (refinedFooterLines:223-249): the
            // provider row folds into its lead, the community sync's lead is the fixed words.
            String lead = community ? "Community lyrics" : (providerText == null ? "" : providerText);
            y += firstRow ? lineHeightPx * CREDIT_FIRST_GAP_LINES : otherFontPx * CREDIT_ROW_MARGIN;
            FooterFlow flow = buildFlowRow(lead, people, regular, otherFontPx, slotWidth);
            rows.add(new FootRow(null, y, flow, otherFontPx));
            y += flow.height;
        } else if (providerText != null) {
            y += firstRow ? lineHeightPx * CREDIT_FIRST_GAP_LINES : otherFontPx * CREDIT_ROW_MARGIN;
            // The whole row muted — the reference's provider branch wraps both halves in the
            // muted span (refinedText:267-269).
            StaticLayout layout = spannedLayout(null, providerText, CREDIT_LABEL_ALPHA,
                    CREDIT_LABEL_ALPHA, regular, otherFontPx, slotWidth);
            rows.add(new FootRow(layout, y, null, otherFontPx));
            y += layout.getHeight();
        }
        if (rows.isEmpty()) {
            return null;
        }
        // The block's own bottom keeps the old trailing pad so a full scroll ends with the rows
        // clear of the fade (the lift's own floor accounts for the fade separately).
        float height = y - top + creditBasePx * 2f;
        return new Footer(rows.toArray(new FootRow[0]), top, height, slotLeft);
    }

    /**
     * The community flow row (measureFlowRow, LyricsFooterRows.kt:282-370): the lead, then each
     * person as dot + role text + avatar circle + underlined {@code @name}, placed greedily and
     * wrapping between people with a fresh line's wrap gap. The reference's right-edge alignment
     * is not ported — it serves {@code creditsFollowLastLine}, which ships off in the app and is
     * one of our recorded divergences.
     */
    private static FooterFlow buildFlowRow(String lead, ArrayList<CreditPerson> people,
                                           TextPaint regular, float fontPx, float slotWidth) {
        regular.setTextSize(fontPx);
        StaticLayout ag = layoutOf("Ag", regular, slotInt(), Layout.Alignment.ALIGN_NORMAL);
        float lineHeight = ag.getHeight();
        float avatarPx = fontPx * CREDIT_FLOW_AVATAR;
        float gap = fontPx * CREDIT_FLOW_GAP;
        float dotGapPx = fontPx * CREDIT_DOT_GAP;
        float wrapGap = fontPx * CREDIT_FLOW_WRAP_GAP;
        StaticLayout dot = spannedPieceLayout("\u00B7", CREDIT_LABEL_ALPHA, false, regular, fontPx);
        float dotWidth = measuredWidth(dot) + dotGapPx * 2f;

        ArrayList<FlowPiece> pieces = new ArrayList<>(people.size() * 3 + 2);
        ArrayList<FlowTap> taps = new ArrayList<>(people.size());
        float x = 0f;
        float y = 0f;
        boolean first = true;

        // The lead takes no dot in its fit or advance (the reference's width lambda ignores it,
        // measureFlowRow:339), so the first person brings the separator even right after it.
        if (lead != null && !lead.isEmpty()) {
            StaticLayout layout = spannedPieceLayout(lead, CREDIT_LABEL_ALPHA, false, regular, fontPx);
            float w = measuredWidth(layout);
            if (x > 0f && x + w > slotWidth) {
                x = 0f;
                y += lineHeight + wrapGap;
            }
            pieces.add(new FlowPiece(layout, x, y, null, 0f));
            x += w;
            first = false;
        }
        for (int i = 0; i < people.size(); i++) {
            CreditPerson person = people.get(i);
            StaticLayout role = spannedPieceLayout(person.role, CREDIT_LABEL_ALPHA, false, regular, fontPx);
            StaticLayout name = spannedPieceLayout("@" + person.name, CREDIT_VALUE_ALPHA, true, regular, fontPx);
            float roleWidth = measuredWidth(role);
            float nameWidth = measuredWidth(name);
            boolean hasAvatar = person.avatarUrl != null;
            float body = roleWidth + gap + (hasAvatar ? avatarPx + gap : 0f) + nameWidth;
            boolean withDot = !first;
            float unit = (withDot ? dotWidth : 0f) + body;
            if (x > 0f && x + unit > slotWidth) {
                x = 0f;
                y += lineHeight + wrapGap;
                withDot = false;
            }
            float before = x;
            float cx = x;
            if (withDot) {
                pieces.add(new FlowPiece(dot, cx + dotGapPx, y + (lineHeight - dot.getHeight()) / 2f,
                        null, 0f));
                cx += dotWidth;
            }
            float tapLeft = cx;
            pieces.add(new FlowPiece(role, cx, y, null, 0f));
            cx += roleWidth + gap;
            if (hasAvatar) {
                pieces.add(new FlowPiece(null, cx, y + (lineHeight - avatarPx) / 2f,
                        person.avatarUrl, avatarPx));
                cx += avatarPx + gap;
            }
            pieces.add(new FlowPiece(name, cx, y, null, 0f));
            if (person.profileUrl != null) {
                taps.add(new FlowTap(person.profileUrl, tapLeft, y, cx + nameWidth, y + lineHeight));
            }
            x = before + unit;
            first = false;
        }
        return new FooterFlow(pieces.toArray(new FlowPiece[0]), taps.toArray(new FlowTap[0]),
                y + lineHeight);
    }

    /**
     * A two-tone credit row: the label muted, the value a step brighter (refinedText, LyricsFooterRows.kt
     * :252-279). {@code label} null makes the whole row one muted span — the provider row's own branch.
     */
    private static StaticLayout spannedLayout(String label, String value, float labelAlpha,
                                              float valueAlpha, TextPaint paint, float fontPx,
                                              float slotWidth) {
        paint.setTextSize(fontPx);
        String text = label == null ? value : label + " " + value;
        SpannableString spanned = new SpannableString(text);
        int split = label == null ? 0 : label.length();
        if (split > 0) {
            spanned.setSpan(new CreditSpan(labelAlpha, false), 0, split, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        spanned.setSpan(new CreditSpan(valueAlpha, false), split, spanned.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return layoutOf(spanned, paint, (int) Math.ceil(slotWidth), Layout.Alignment.ALIGN_NORMAL);
    }

    /** One flow piece at its natural width: the piece never wraps, the row placement wraps for it. */
    private static StaticLayout spannedPieceLayout(String text, float alpha, boolean underline,
                                                   TextPaint paint, float fontPx) {
        paint.setTextSize(fontPx);
        SpannableString spanned = new SpannableString(text);
        spanned.setSpan(new CreditSpan(alpha, underline), 0, spanned.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int natural = (int) Math.ceil(paint.measureText(text)) + 2;
        return layoutOf(spanned, paint, Math.max(1, natural), Layout.Alignment.ALIGN_NORMAL);
    }

    /**
     * One refined credit tone: White at the span's share of the footer's alpha, optionally
     * underlined. The dim the surface eases rides the paint's own alpha — the draw sets it to the
     * dim before the rows draw and the span multiplies its share into that, so no second pass or
     * baked copy is needed (StaticLayout applies spans onto a copy of the draw paint per run).
     */
    private static final class CreditSpan extends CharacterStyle {
        private final float alpha;
        private final boolean underline;

        CreditSpan(float alpha, boolean underline) {
            this.alpha = alpha;
            this.underline = underline;
        }

        @Override
        public void updateDrawState(TextPaint paint) {
            int dim = paint.getAlpha();
            int share = (int) (dim * alpha + 0.5f);
            paint.setColor((share << 24) | 0x00FFFFFF);
            paint.setUnderlineText(underline);
        }
    }

    /**
     * Only https profiles on hosts the reference trusts open from a tap (LyricsCredit.kt:68-74);
     * anything else renders as a plain name. The gate lives here rather than at the parse so
     * every source's Attribution rides the same store roundtrip and one rule.
     */
    private static String trustedProfile(String url) {
        if (url == null || !url.startsWith("https://")) {
            return null;
        }
        String host = url.substring("https://".length());
        int slash = host.indexOf('/');
        host = (slash >= 0 ? host.substring(0, slash) : host).toLowerCase(Locale.ROOT);
        for (String trusted : CREDIT_TRUSTED_HOSTS) {
            if (trusted.equals(host)) {
                return url;
            }
        }
        return null;
    }

    private static int slotInt() {
        return Integer.MAX_VALUE / 4;
    }

    // --- Dots ---------------------------------------------------------------------------------

    /** The .dotGroup gap: 1.7% of the canvas, kept inside the reference's 0.005-0.18 rem band. */
    private static float dotGap(float density, int width) {
        return clamp(width * DOT_GAP_CQW, DOT_GAP_MIN_DP * density, DOT_GAP_MAX_DP * density);
    }

    /**
     * Where a bullet's baseline sits relative to the group's centre line. The reference centres the
     * dot's *text layout box* on that line (LyricsRenderer.kt:268, {@code baseYPos = centreY -
     * textH / 2}), so the baseline comes from the font's ascent and descent and not from the glyph's
     * ink: a bullet's ink is a circle floating in the middle of its box, and centring that instead
     * would drop the group a little low.
     */
    private static float dotBaseline(TextPaint paint) {
        Paint.FontMetrics metrics = paint.getFontMetrics();
        return -(metrics.ascent + metrics.descent) * 0.5f;
    }

    /**
     * The window of dot {@code index} inside a gap, or null when the gap is too short for three.
     * The mobile renderer pulls the whole group 550 ms early and divides what is left in thirds.
     */
    static long[] dotWindow(Dots dots, int index) {
        long total = dots.endMs - dots.startMs;
        if (total <= 0L) {
            return null;
        }
        long span = total + INTERLUDE_TIME_PADDING_MS;
        if (span <= 0L) {
            return null;
        }
        long base = span / 3L;
        long start = dots.startMs + INTERLUDE_TIME_PADDING_MS / 3L + base * index;
        long end = index == 2 ? dots.endMs : start + base;
        return new long[]{start, end};
    }

    // --- Text direction -----------------------------------------------------------------------

    /** The three answers a first-strong walk can give; {@link Word#dir} holds one of them. */
    static final int DIR_NEUTRAL = 0;
    static final int DIR_LTR = 1;
    static final int DIR_RTL = 2;

    /**
     * First-strong directional: the first letter that has a direction decides. Punctuation,
     * digits and combining marks are skipped, which is what makes a line starting with a quote
     * still follow the script inside it.
     */
    static boolean isRtl(String text) {
        return direction(text) == DIR_RTL;
    }

    /**
     * The same walk, keeping the third answer. A word is not a line: a sentence that starts in
     * Arabic is RTL even when most of it is Latin, while a word of digits or dashes is no direction
     * of its own and has to take the one beside it ({@link #placeRow}).
     */
    static int direction(String text) {
        if (text == null) {
            return DIR_NEUTRAL;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            byte direction = Character.getDirectionality(cp);
            if (direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return DIR_RTL;
            }
            if (direction == Character.DIRECTIONALITY_LEFT_TO_RIGHT) {
                return DIR_LTR;
            }
            i += Character.charCount(cp);
        }
        return DIR_NEUTRAL;
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : (value > max ? max : value);
    }
}
