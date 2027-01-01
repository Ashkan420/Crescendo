package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.dpf2;

import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;

import org.telegram.ui.Components.CircularProgressDrawable;
import org.telegram.ui.Components.PlayPauseDrawable;

/**
 * The portrait transport, retuned to the 13.1.1 app's PlayerControlsView (Phase 104): a 72 dp
 * row whose centre group is Prev 56 — Play 96×72 — Next 56 with 8 dp gaps, centred, and whose
 * shuffle/repeat toggles (40×40, the app's bare ES treatment) sit pinned at the row's edges the
 * way the app's 68 dp margins hold them. All pressed sizing stays here in updateTargets — the
 * app's own row owns it too. The play pill's icon is the host's PlayPauseDrawable and the skips
 * wear the shipped player_prev lottie (next = the same lottie rotated 180° at draw time), both
 * falling back to our static glyphs if the payload path is missing or the decode misbehaves in
 * the dex.
 */
public class ControlsRow extends ViewGroup implements MorphButton.PressListener {

    // The app's PlayerControlsView geometry: getHeightDp() 72, getSkipSize() 56, the play pill
    // 96 wide when playing and 72 (a circle) when paused, the toggles 40, 8 dp group gaps.
    private static final float SKIP_SIZE = 56f;
    private static final float PLAY_WIDTH = 96f;
    private static final float ROW_HEIGHT = 72f;
    private static final float TOGGLE_SIZE = 40f;
    private static final float GROUP_GAP = 8f;
    // The toggles' inset from the row's edges (the walk's "a tad further away" — the app's
    // toggles sit inside its 68 dp margins, ours read too far out flush).
    private static final float TOGGLE_INSET = 8f;

    public final MorphButton shuffle;
    public final MorphButton prev;
    public final MorphButton play;
    public final MorphButton next;
    public final MorphButton repeat;
    private final MorphButton[] buttons;

    /** The transport's hold delegate, the app's onHold(int dir, boolean start) shape (Part D). */
    public interface HoldListener {
        void onHold(int direction, boolean start);
    }

    private HoldListener holdListener;

    public void setHoldListener(HoldListener listener) {
        holdListener = listener;
    }
    private final PlayerIcon repeatAllIcon = PlayerIcon.m3fill(PlayerIcon.REPEAT_ALL_M3, 28);
    private final PlayerIcon repeatOneIcon = PlayerIcon.m3fill(PlayerIcon.REPEAT_ONE_M3, 28);
    private final PlayPauseDrawable playPause = new PlayPauseDrawable(28);
    // The buffering spinner (Phase 104 Part E, PCV's loading swap): the app's 26/3 recipe, the
    // pill's shape untouched, colour set from applyColors.
    private final CircularProgressDrawable loadingDrawable = new CircularProgressDrawable(dpf2(26f), dpf2(3f), 0);
    private boolean loading;
    private boolean playEnabled = true;
    private MorphButton pressed;
    private boolean playing;
    private boolean shuffleOn;
    private boolean repeatOn;
    private float scale = 1f;
    private long lastFrame;
    private boolean ticking;
    private final Runnable tick = this::tick;

    public ControlsRow(Context context) {
        super(context);
        // The toggles wear the app's bare ES treatment (its createToggle): press radius 8,
        // selected radius 20, no container fill at all — the accent dot and the tint blend
        // colour in applyColors, the shape rides the ES's select spring.
        shuffle = new MorphButton(context, PlayerIcon.m3fill(PlayerIcon.SHUFFLE_M3, 28));
        shuffle.setExpressive(new ExpressiveStateDrawable(8f).setSelectedRadius(20f));
        repeat = new MorphButton(context, repeatAllIcon);
        repeat.setExpressive(new ExpressiveStateDrawable(8f).setSelectedRadius(20f));
        prev = new MorphButton(context, PlayerIcon.fill(PlayerIcon.PREV, 29));
        next = new MorphButton(context, PlayerIcon.fill(PlayerIcon.NEXT, 29));
        play = new MorphButton(context, null);
        // The skips' entrance lottie stays PARKED (2026-11-04 walk): the same un-mirrored icon
        // on both buttons and the stuck frames. The static glyphs draw at 29 dp — the lottie's
        // rest-pose arrow measures 16.7 × 16.0 dp inside its 20 dp box (28-unit viewport, the
        // group transforms parsed at the rest keyframes), and our path's content is
        // 0.58/0.54 of its box, so 29 lands the visible size on the app's — until the replay
        // is reworked; payload + skipLottiePath stay.
        // The play pill's morphing glyph: the host's own PlayPauseDrawable, 28 dp like the app's.
        playPause.setParent(play);
        playPause.setCallback(play);
        play.setContentDrawable(playPause);
        buttons = new MorphButton[]{shuffle, prev, play, next, repeat};
        float[] widths = {TOGGLE_SIZE, SKIP_SIZE, PLAY_WIDTH, SKIP_SIZE, TOGGLE_SIZE};
        // Only the play pill is 72 tall — the skips are 56 squares and the toggles 40, centred
        // in the row (the walk's height report; the app's skip circle is skipSize × skipSize).
        float[] heights = {TOGGLE_SIZE, SKIP_SIZE, ROW_HEIGHT, SKIP_SIZE, TOGGLE_SIZE};
        for (int i = 0; i < buttons.length; i++) {
            MorphButton b = buttons[i];
            b.width.snap(dp(widths[i]));
            b.baseHeight = dp(heights[i]);
            b.setPressListener(this);
            addView(b);
        }
        // The holds arm on prev/next only (the app arms its runnable for every index != 1).
        prev.setHoldListener(new MorphButton.HoldListener() {
            @Override
            public void onHoldStart(MorphButton button) {
                if (holdListener != null) {
                    holdListener.onHold(-1, true);
                }
            }

            @Override
            public void onHoldEnd(MorphButton button) {
                if (holdListener != null) {
                    holdListener.onHold(-1, false);
                }
            }
        });
        next.setHoldListener(new MorphButton.HoldListener() {
            @Override
            public void onHoldStart(MorphButton button) {
                if (holdListener != null) {
                    holdListener.onHold(1, true);
                }
            }

            @Override
            public void onHoldEnd(MorphButton button) {
                if (holdListener != null) {
                    holdListener.onHold(1, false);
                }
            }
        });
        prev.setRadius(dp(SKIP_SIZE / 2f), false);
        next.setRadius(dp(SKIP_SIZE / 2f), false);
        play.setRadius(dp(ROW_HEIGHT / 2f), false);
    }

    /** Phase 121: the sheet's shared backdrop (built after this constructor), to all five buttons. */
    public void attachGlass(GlassBackdrop backdrop) {
        for (int i = 0; i < buttons.length; i++) {
            buttons[i].attachGlass(backdrop);
        }
    }

    @Override
    public boolean shouldDelayChildPressedState() {
        return false;
    }

    public void setPlaying(boolean value, boolean animated) {
        playing = value;
        // The pill's glyph morph is the host drawable's own (the app's setPlaying →
        // playPauseDrawable.setPause); the width/radius morph rides updateTargets.
        playPause.setPause(value, animated);
        updateTargets(animated);
    }

    // ===== Buffering (Phase 104 Part E) =====

    /** The buffering swap: the pill's glyph gives its slot to the host's spinner and back. */
    public void setLoading(boolean value) {
        if (loading == value) {
            return;
        }
        loading = value;
        play.setContentDrawable(value ? loadingDrawable : playPause);
    }

    /** The disabled look plus a dead tap while the track's file is not ready (PCV :417-419). */
    public void setPlayEnabled(boolean value) {
        if (playEnabled == value) {
            return;
        }
        playEnabled = value;
        play.setDimmed(!value);
        playPause.setAlpha(value ? 255 : 153);
        play.setEnabled(value);
    }

    public void setLoadingColor(int color) {
        loadingDrawable.setColor(color);
    }

    /**
     * The play pill's glyph colour — the jar's PlayPauseDrawable draws white until told
     * otherwise (the app's playPauseDrawable.setColor(onAccent)); the walk caught the white
     * icon this missing call left behind.
     */
    public void setPlayGlyphColor(int color) {
        playPause.setColor(color);
    }

    public void setModes(boolean shuffleActive, boolean repeatActive, boolean repeatOne, boolean animated) {
        shuffleOn = shuffleActive;
        repeatOn = repeatActive;
        shuffle.setActive(shuffleActive, animated);
        repeat.setActive(repeatActive, animated);
        // Repeat-one reads as the app's glyph swap — the numeral badge is retired on this
        // button (the landscape overlay's badge is its own and untouched).
        repeat.setIcon(repeatOne ? repeatOneIcon : repeatAllIcon);
        updateTargets(animated);
    }

    /**
     * Replays a skip's entrance animation — parked with the lottie (2026-11-04 walk: the
     * un-mirrored icons and the stuck frames); the PlayerSheet click listeners still call it,
     * so the rework plugs in here.
     */
    public void replaySkip(boolean forward) {
    }

    @Override
    public void onPressChanged(MorphButton button, boolean isPressed) {
        if (isPressed) {
            pressed = button;
        } else if (pressed == button) {
            pressed = null;
        }
        updateTargets(true);
    }

    // The app's press table (PlayerControlsView.updateTargets), on our idle shapes: a pressed
    // skip grows ×1.15 and sharpens to r12 while the pill gives up 15% of the skip's width; a
    // pressed pill grows ×1.15, sharpens to r16, and the skips each give up half of the pill's
    // own 15%.
    private void updateTargets(boolean animated) {
        float playIdle = playing ? PLAY_WIDTH : ROW_HEIGHT;
        float prevW = SKIP_SIZE;
        float nextW = SKIP_SIZE;
        float playW = playIdle;
        float prevR = SKIP_SIZE / 2f;
        float nextR = SKIP_SIZE / 2f;
        float playR = playing ? 24f : 36f;
        if (pressed == prev) {
            prevW = SKIP_SIZE * 1.15f;
            prevR = 12f;
            playW = playIdle - SKIP_SIZE * 0.15f;
        } else if (pressed == next) {
            nextW = SKIP_SIZE * 1.15f;
            nextR = 12f;
            playW = playIdle - SKIP_SIZE * 0.15f;
        } else if (pressed == play) {
            playW = playIdle * 1.15f;
            playR = 16f;
            float shrink = playIdle * 0.15f / 2f;
            prevW = SKIP_SIZE - shrink;
            nextW = SKIP_SIZE - shrink;
        }
        setWidth(prev, dp(prevW), animated);
        setWidth(next, dp(nextW), animated);
        setWidth(play, dp(playW), animated);
        prev.setRadius(dp(prevR), animated);
        next.setRadius(dp(nextR), animated);
        play.setRadius(dp(playR), animated);
        if (animated) {
            startTick();
        } else if (getWidth() > 0) {
            measureButtons();
            layoutButtons(getWidth(), getHeight());
        }
    }

    private void setWidth(MorphButton b, float w, boolean animated) {
        if (animated) {
            b.width.target = w;
        } else {
            b.width.snap(w);
        }
    }

    private void startTick() {
        if (!ticking) {
            ticking = true;
            lastFrame = 0;
            postOnAnimation(tick);
        }
    }

    private void tick() {
        long now = SystemClock.elapsedRealtime();
        float dt = lastFrame == 0 ? 0.016f : (now - lastFrame) / 1000f;
        lastFrame = now;
        boolean animating = false;
        for (MorphButton b : buttons) {
            animating |= b.width.step(dt);
        }
        if (getWidth() > 0) {
            measureButtons();
            layoutButtons(getWidth(), getHeight());
        } else {
            requestLayout();
        }
        if (animating) {
            postOnAnimation(tick);
        } else {
            ticking = false;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        removeCallbacks(tick);
        ticking = false;
        for (MorphButton b : buttons) {
            b.width.snap(b.width.target);
            // The app's detach rule: a pending hold dies, an active one reports its end.
            b.abortHold();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        scale = Math.min(1f, (width - dp(16)) / (float) dp(288));
        int height = Math.round(dp(ROW_HEIGHT) * scale);
        measureButtons();
        setMeasuredDimension(width, height);
    }

    private void measureButtons() {
        for (MorphButton b : buttons) {
            b.scale = scale;
            int w = Math.max(1, Math.round(b.width.value * scale));
            int h = Math.max(1, Math.round(b.baseHeight * scale));
            b.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        layoutButtons(r - l, b - t);
    }

    private void layoutButtons(int width, int height) {
        // The app's rhythm: the prev—play—next group centred with its 8 dp gaps, the toggles
        // sitting a touch in from the row's edges (the walk: ours read "a tad further away"
        // than the app's — 8 dp in closes the gap to the group without going flush).
        int gap = Math.round(dp(GROUP_GAP) * scale);
        int group = buttons[1].getMeasuredWidth() + buttons[2].getMeasuredWidth()
                + buttons[3].getMeasuredWidth() + gap * 2;
        int edge = Math.round(dp(TOGGLE_INSET) * scale);
        int groupLeft = Math.max(edge + buttons[0].getMeasuredWidth(), (width - group) / 2);
        int x = groupLeft;
        for (int i = 1; i <= 3; i++) {
            MorphButton b = buttons[i];
            int w = b.getMeasuredWidth();
            int h = b.getMeasuredHeight();
            int top = (height - h) / 2;
            b.layout(x, top, x + w, top + h);
            x += w + gap;
        }
        layoutPinned(shuffle, edge, height);
        layoutPinned(repeat, width - repeat.getMeasuredWidth() - edge, height);
    }

    private void layoutPinned(MorphButton b, int left, int height) {
        int w = b.getMeasuredWidth();
        int h = b.getMeasuredHeight();
        int top = (height - h) / 2;
        b.layout(left, top, left + w, top + h);
    }
}
