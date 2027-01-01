package crescendo.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.view.Choreographer;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.Components.LayoutHelper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * The settings page's inline preview (Phase 100): the real lyrics panel at a fixed row height,
 * playing a scripted slice of Kanye West - Homecoming on loop, pushed by a fake clock. The first
 * cut floated as a focusless window over the page; the reader's shape is this one - shorter,
 * part of the list itself, and scrolled and tap-seeked like the player it demonstrates, because
 * the clock pushes position exactly the way the sheet's updateProgress does and the surface's
 * own drag, fling and tap-seek ride on top of it the same way.
 *
 * <p>The document is the Spicy JSON slice embedded beside the fonts, parsed through the existing
 * {@link LyricsParser} path - zero parser drift - and the palette mirrors the sheet's
 * colour-source decision, so the Colors flip is itself a live demo setting.
 *
 * <p>Run-gates: the clock below and both children's loops run only while this view is attached
 * and aggregated-visible (Phase 65A's idiom) - a recycled or scrolled-away row costs zero
 * frames, and the page going away recycles the row with it.
 */
public class LyricsPreviewView extends FrameLayout {

    /**
     * The loop bounds (Phase 100): entries 22-26 of Spicy upload 4iz9lGMjU1lXS51oPmUmTe, the
     * hook of Homecoming from its first "Do you think about me now and then?" (the reader
     * dropped entry 21's held lead and its duo) - a background answer after the lead on 23, a
     * tail on 25, and a closing line that lands back on the loop's own opening line. 72.15 s
     * leaves the wrap's seek the same beat of distance before the first syllable the original
     * cut had; 91.9 s a short tail after it.
     */
    private static final long LOOP_START_MS = 72_150L;
    private static final long LOOP_END_MS = 91_900L;

    /** About six times the settings row that carries it - the reader's size call, doubled from
     * the first inline cut's 3x. */
    private static final int HEIGHT_DP = 360;

    private final LyricsView lyrics;
    private Bitmap coverBitmap;
    private boolean attached;
    private boolean visible;
    private long positionMs = LOOP_START_MS;
    private long lastNanos;
    private long nanoCarry;

    LyricsPreviewView(Context context) {
        super(context);
        setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                AndroidUtilities.dp(HEIGHT_DP)));

        lyrics = new LyricsView(context);
        // The row mirrors the portrait panel's look, so it opts into the same Top scroll
        // (Phase 109). The view is portrait-only and never landscape, so the flag is set once
        // here and every resize recomputes the anchor's px on its own.
        lyrics.setTopAnchored(true);
        addView(lyrics, LayoutHelper.createFrame(-1, -1));
        lyrics.setDelegate(new LyricsView.Delegate() {
            @Override
            public void onAction(int state) {
            }

            @Override
            public void onSeek(long ms) {
                // Tap-to-seek demos like the player: the surface has already rewound itself, so
                // the clock adopts the tapped line's time - the pushes then continue from there
                // instead of snapping the panel back a frame later. The slice only carries the
                // hook, so every line's time lands inside the loop bounds anyway.
                positionMs = Math.max(LOOP_START_MS, Math.min(ms, LOOP_END_MS));
                lyrics.setPosition(positionMs);
            }
        });
    }

    /** Builds the row's content, binding the shipped payload; null when the slice did not ship. */
    static LyricsPreviewView create(Context context) {
        String json = readPayload(PlayerHook.previewLyricsPath());
        if (json == null) {
            LyricsLog.warn("preview", "no preview payload - the slice did not ship");
            return null;
        }
        LyricsPreviewView view = new LyricsPreviewView(context);
        view.bind(json, decodePayload(PlayerHook.previewCoverPath()));
        return view;
    }

    /** Points the panel at the demo payload: the parsed slice, the decoded cover, the first look. */
    void bind(String lyricsJson, Bitmap cover) {
        coverBitmap = cover != null && !cover.isRecycled() ? cover : null;
        lyrics.setCoverFieldInBox(true);
        // The demo's taps are dead (the reader's call): a tapped seek collided with the loop
        // wrap - the clock adopted the tapped line, then the wrap dropped it back on the same
        // lyric and broke the follow. Drags and flings keep working; only taps do nothing.
        lyrics.setTapSeekEnabled(false);
        lyrics.applySettings();
        applyPalette();
        // The file-lyrics shape (null provider, like the sheet's file branch): the demo has
        // nothing to credit, and a named provider would draw the measure's "Provided by"
        // attribution footer at the row's bottom.
        LyricsDocument document = LyricsParser.parse(lyricsJson, null,
                LyricsDocument.SOURCE_FILE);
        if (document != null) {
            lyrics.setLyrics(document, LOOP_START_MS);
            lyrics.setPosition(LOOP_START_MS);
            lyrics.setPlaying(true);
        } else {
            lyrics.showState(LyricsView.STATE_NOT_FOUND);
            LyricsLog.warn("preview", "the embedded slice did not parse");
        }
        if (coverBitmap != null) {
            // The demo album rides the same buildTexture path a landed cover would (Phase 100).
            lyrics.coverField().setDemoAlbum(coverBitmap);
        }
    }

    /**
     * The look wires (applyLyricLook, setColorSource) and the row's own rebind re-apply through
     * this: the list is built once and reused across opens, so a recycled row must catch up with
     * every knob from PlayerConfig, not just the ones flipped while it happened to be attached.
     */
    public void applySettings() {
        lyrics.applySettings();
        applyPalette();
    }

    /**
     * The sheet's palette decision mirrored on the row (Phase 100): seed from the embedded
     * artwork when Colour-from-cover is on, the theme's seed when off - so the Colors flip demos
     * live. No PlayerArt cache here: a demo has no track, the seed comes off the bitmap itself.
     */
    private void applyPalette() {
        boolean dark = PlayerColors.isDark(null);
        int fallback = PlayerColors.themeSeed(null);
        int seed = fallback;
        if (PlayerConfig.isColorFromCover() && coverBitmap != null) {
            // The sheet's pipeline at 112 px, run inline - a demo has no track, so there is no
            // PlayerArt cache to answer from and the bitmap is already the row's own small one.
            Bitmap sample = null;
            try {
                sample = CoverColorExtractor.createSample(coverBitmap);
                seed = CoverColorExtractor.deriveSeed(CoverColorExtractor.swatches(sample), fallback);
            } catch (Throwable ignored) {
                seed = fallback;
            } finally {
                if (sample != null) {
                    sample.recycle();
                }
            }
        }
        PlayerColors colors = PlayerColors.fromSeed(seed, dark, seed != fallback);
        lyrics.setColors(colors);
    }

    /**
     * The fake clock: advances a position of its own and pushes it in the exact shape the sheet's
     * updateProgress does - setPosition per frame, setPlaying once - because the surface has no
     * internal clock. Per-frame deltas are milliseconds, far under the 1500 ms seek law; the wrap
     * at {@link #LOOP_END_MS} is a ~25 s backwards jump, so {@code setPosition} drops the dot and
     * letter springs and the follow re-aims from the loop's top: the seam resets itself, no
     * special case. The reader's drags and flings coexist with the pushes the same way they do
     * with the sheet's - the surface holds the dragged pose while the finger is down.
     */
    private final Choreographer.FrameCallback clock = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameNanos) {
            if (!attached || !visible) {
                lastNanos = 0L;
                return;
            }
            if (lastNanos != 0L) {
                // Whole milliseconds with a nanosecond carry: plain integer division truncates a
                // fraction of every 16 ms frame, and a uniformly slow clock would stretch the
                // hook past its own length.
                nanoCarry += frameNanos - lastNanos;
                long wholeMs = nanoCarry / 1_000_000L;
                if (wholeMs > 0L) {
                    nanoCarry -= wholeMs * 1_000_000L;
                    positionMs += wholeMs;
                }
                if (positionMs >= LOOP_END_MS) {
                    positionMs = LOOP_START_MS;
                }
                lyrics.setPosition(positionMs);
            }
            lastNanos = frameNanos;
            Choreographer.getInstance().postFrameCallback(clock);
        }
    };

    /** One frame callback while the row is attached and seen, none otherwise (Phase 65A). */
    private void updateClock() {
        Choreographer choreographer = Choreographer.getInstance();
        choreographer.removeFrameCallback(clock);
        lastNanos = 0L;
        if (attached && visible) {
            choreographer.postFrameCallback(clock);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        // The look wires reach the row only while it exists; the attach cycle is the
        // registration, the PlayerSheet.instance shape at row granularity.
        PlayerHook.attachLyricsPreview(this);
        updateClock();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        PlayerHook.detachLyricsPreview(this);
        updateClock();
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        visible = isVisible;
        updateClock();
    }

    private static String readPayload(String path) {
        if (path == null) {
            return null;
        }
        File file = new File(path);
        if (!file.exists()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap decodePayload(String path) {
        if (path == null) {
            return null;
        }
        try {
            return BitmapFactory.decodeFile(path);
        } catch (Throwable t) {
            return null;
        }
    }
}
