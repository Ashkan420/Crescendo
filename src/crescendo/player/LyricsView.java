package crescendo.player;

import android.content.Context;
import android.widget.FrameLayout;

import org.telegram.messenger.MessageObject;
import org.telegram.ui.Components.LayoutHelper;

/**
 * The lyrics panel: a blurred artwork field behind, the animated lines in front.
 *
 * <p>This class is the panel's public face, and it is deliberately thin: it owns the two views and
 * forwards a handful of calls between them and the player sheet. The drawing, motion and scroll
 * live in {@link LyricsSurface}, {@link LyricsMotion}, {@link LyricsMeasure} and
 * {@link LyricsScroll}; the background lives in {@link LyricsBackgroundView}.
 *
 * <p>The states are the ones the player sheet already understands, so the panel's contract does not
 * change with the renderer underneath it.
 */
public class LyricsView extends FrameLayout {

    public static final int STATE_LYRICS = 0;
    public static final int STATE_LOADING = 1;
    public static final int STATE_OFFER = 2;
    public static final int STATE_NOT_FOUND = 3;
    public static final int STATE_ERROR = 4;
    public static final int STATE_INSTRUMENTAL = 5;

    /** Actions the panel asks the sheet to take. */
    public interface Delegate {
        /** The reader pressed the offer or retry button, or asked for another source. */
        void onAction(int state);

        /** The reader tapped a line and wants playback to move there. */
        void onSeek(long ms);
    }

    private final LyricsBackgroundView background;
    private final LyricsSurface surface;
    private Delegate delegate;
    private int state = STATE_LOADING;
    private boolean attached;

    public LyricsView(Context context) {
        super(context);
        setClipChildren(true);
        setClipToPadding(true);

        background = new LyricsBackgroundView(context);
        addView(background, LayoutHelper.createFrame(-1, -1));

        surface = new LyricsSurface(context);
        surface.setHost(new LyricsSurface.Host() {
            @Override
            public void onSeek(long ms) {
                if (delegate != null) {
                    delegate.onSeek(ms);
                }
            }

            @Override
            public void onAction(int state) {
                if (delegate != null) {
                    delegate.onAction(state);
                }
            }

        });
        addView(surface, LayoutHelper.createFrame(-1, -1));
    }

    /**
     * The animated cover field. The sheet hosts it itself when the reader wants it behind the
     * whole page instead of behind this box, and hands it back for the box scope.
     */
    LyricsBackgroundView coverField() {
        return background;
    }

    /** Draws the field as this view's own backdrop (the box scope) or leaves it to the host. */
    void setCoverFieldInBox(boolean inBox) {
        if (inBox) {
            if (background.getParent() != this) {
                addView(background, 0, LayoutHelper.createFrame(-1, -1));
            }
        } else if (background.getParent() == this) {
            removeView(background);
        }
    }

    public void setDelegate(Delegate delegate) {
        this.delegate = delegate;
    }

    public void setColors(PlayerColors colors) {
        if (colors == null) {
            return;
        }
        background.setColors(colors);
        surface.setColors(colors);
    }

    /**
     * Points the panel at the track whose artwork should sit behind the lyrics. Passing null clears
     * the field.
     */
    public void setTrack(MessageObject messageObject) {
        background.setTrack(messageObject);
    }

    /**
     * The Spotify document's keyed install (Phase 86 Part C): the background owns the field,
     * and its artKey guard drops a fetch that answers for a track that already passed.
     */
    public void setMotionAnalysis(SpotifyAnalysis analysis, String artKey) {
        background.setAnalysis(analysis, artKey);
    }

    /** The raw (delay-unshifted) position push for the document's envelope (Phase 86 Part C). */
    public void setMotionPosition(long ms) {
        background.setMotionPosition(ms);
    }

    /** True when the list has moved down far enough that a parent drag should scroll it, not close. */
    public boolean canScrollUp() {
        return surface.canScrollUp();
    }

    public int getState() {
        return state;
    }

    public void showState(int state) {
        this.state = state;
        surface.setState(state);
    }

    /** Shows a document and starts following it from {@code positionMs}. */
    public void setLyrics(LyricsDocument document, long positionMs) {
        if (document == null || (document.isEmpty() && !document.instrumental)) {
            showState(STATE_NOT_FOUND);
            return;
        }
        if (document.instrumental) {
            showState(STATE_INSTRUMENTAL);
            return;
        }
        state = STATE_LYRICS;
        surface.setDocument(document, positionMs);
    }

    /**
     * Swaps in the same document carrying translations (Phase 51): the clock, the scroll and the
     * aim all stay where they are — the surface's relayout re-derives the aim for the taller rows,
     * so the sung line keeps its place on screen.
     */
    public void swapTranslations(LyricsDocument document) {
        if (document == null || state != STATE_LYRICS) {
            return;
        }
        surface.swapDocument(document);
    }

    /** Kills the tap interactions - a seek or a profile open - while drags and flings keep working. */
    public void setTapSeekEnabled(boolean enabled) {
        surface.setTapSeekEnabled(enabled);
    }

    /** Updates the playback clock. The surface follows on its own between calls. */
    public void setPosition(long ms) {
        surface.setPosition(ms);
    }

    /** How far through the song the player is, 0..1, for unsynced lyrics that scroll themselves. */
    public void setStaticProgress(float progress) {
        surface.setStaticProgress(progress);
    }

    public void setPlaying(boolean playing) {
        surface.setPlaying(playing);
        background.setPlaying(playing);
    }

    /**
     * The look's focus anchor (Phase 97, audit 3's F1): the landscape page centres the sung
     * line the way the app's does - fraction 0.5 minus a face-scaled lift - and carries the
     * opening rest's ceiling with it; also clears the portrait Top scroll (Phase 109).
     */
    public void setLandscapeAnchor(float fraction, float liftPx) {
        surface.setLandscapeAnchor(fraction, liftPx);
    }

    /**
     * The portrait look's Top scroll (Phase 109): the active line's top is pinned at the app's
     * compact 85·scale spot below the panel's top instead of its centre on a fraction anchor.
     */
    public void setTopAnchored(boolean anchored) {
        surface.setTopAnchored(anchored);
    }

    /** The current track's artwork arrived late: rebuild the field's texture. */
    public void refreshArtwork() {
        background.refreshArtwork();
    }


    /**
     * The per-song measure gate follows the effective answer (Phase 73); the surface dedupes
     * equal values, so a push that changed nothing costs nothing.
     */
    public void setShowTranslation(boolean show) {
        surface.setShowTranslation(show);
    }

    /** Applies the reader's lyric settings; each call is a no-op when nothing changed. */
    public void applySettings() {
        // The Effects group (Phase 65B): the frame cap and the background's still flag arrive
        // separately, each already resolved through PlayerConfig's power-saving override.
        surface.setFpsCap(PlayerConfig.fpsCapMs());
        background.setStill(!PlayerConfig.effectOn(PlayerConfig.isPerfBackground()));
        surface.setShowRomanization(PlayerConfig.isShowRomanization());
        surface.setShowTranslation(PlayerConfig.isShowTranslation());
        surface.setShowCredits(PlayerConfig.isShowCredits());
        surface.setWordGlow(PlayerConfig.isLyricsGlow());
        // The shipped faces land after the plugin loads, so they are re-handed over on every
        // apply: the surface re-resolves the Default face only when a path actually changed.
        surface.setLyricsFontFiles(PlayerConfig.lyricsFontRegularPath(),
                PlayerConfig.lyricsFontBoldPath());
        surface.setLyricsFont(PlayerConfig.getLyricsFont());
        surface.setDistanceBlur(PlayerConfig.isLyricsDistanceBlur());
        surface.setKeepFinishedWhite(PlayerConfig.isLyricsKeepFinishedWhite());
        // The app's default is the boosted word motion (AppSettings.wordMotionBoost); the switch
        // hands back the desktop's 1.0. A boost change never remeasures (Phase 80).
        surface.setWordMotionBoost(PlayerConfig.isLyricsOriginalWordMotion()
                ? 1.0f : LyricsMotion.WORD_MOTION_BOOST);
        surface.setFoldBackground(PlayerConfig.isLyricsFoldBackground());
        surface.setBlurStrength(PlayerConfig.getLyricsBlurStrength() / 100f);
        surface.setScrollLead(PlayerConfig.getLyricsScrollLeadMs());
        surface.setScrollStyle(PlayerConfig.getLyricsScrollStyle());
        surface.setStaggeredScroll(PlayerConfig.isLyricsStaggeredScroll());
        surface.setStaticAutoScroll(PlayerConfig.isLyricsStaticAutoScroll());
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        super.onDetachedFromWindow();
    }
}
