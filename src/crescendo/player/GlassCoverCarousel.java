package crescendo.player;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;

import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessageObject;

/**
 * The glass cover strip (Phase 138) — the third cover machine, a sibling of
 * {@link PlayerCoverCarousel} rather than a subclass: the role state machines differ (a
 * continuous wrap-addressed scroll vs the page-offset current/neighbor/outgoing triple), and
 * a subclass would fight the base class's spring and role fields. The slot-art pipeline below
 * is copied from the carousel on purpose — the alternative was refactoring a reader-verified
 * Phase 116 file for no reader-visible gain (the plan puts the duplication on record).
 *
     * <p>The model is expo-glass-carousel's (rit3zh/expo-glass-carousel): the cover strip pages
     * through a liquid-glass lens — the centered card crisp, the next/previous slivers refracting
     * at the rim, the mid-swipe full-glass melt. The cards are a FRACTION of the view (the
     * reference's CARD_WIDTH_RATIO 0.82, square covers centred in it — the audit's peek model,
     * CP C r4): the neighbours peek at the screen edges at rest and the lens refracts those
     * slivers — "the lens starts from those", the reader's own words; the centre card stays
     * crisp because the clear rect covers exactly the drawn card. {@code scroll} is a float index
     * measured from the
     * bound track, the three slots are wrap-addressed around {@code round(scroll)}, and every slot
     * draws at its track's own index (x = centre + (slotIndex − scroll)·slot) so a re-address never
     * jumps the art. The motion is the reference's stepCarousel integrator on a frame pump (Part
     * B); the lens is its GLASS_CAROUSEL_LENS_SHADER ported to AGSL (Part C), applied by recording
 * the three slot draws into a RenderNode and drawing the node through the shader — the
 * reference's capture machinery drops out (ImageReceivers draw straight into the recording
 * canvas). Below API 33, on a software canvas, under the power saver
 * ({@link PlayerConfig#powerSaving()}), or once a RuntimeShader is refused (the shared
 * {@code GlassFillDrawable.shaderBroken} flag — one refusal demotes every glass surface for
 * the session), the machine runs without the lens pass — plain draws of the same frames, the
 * Phase 121 rule that the demotion ladder lives on the Java side and never rewrites the
 * selector stop.
 *
 * <p>Wrap note (the plan's Step-0 result): the sheet's {@code getNeighborMessage} already
 * wraps modulo the playlist for ±1; the glass delegate passes the slot's relative offset as a
 * step and the sheet's generalized helper folds any step with the same modulo, so the machine
 * itself never needs the playlist size. Shuffle answers null and the slots show placeholders,
 * exactly like the carousel's neighbour today.
 */
public class GlassCoverCarousel extends android.view.View {

    public interface Delegate {
        /** The committed swipe: +1 next, -1 previous — the sheet plays and rebinds. */
        void onSwipe(int direction);

        /** Whether a neighbour may load and the drag may commit (the app's canDrag). */
        boolean canDrag();

        /**
         * The track at this offset from the playing track: 0 is the current track (a direct
         * read on the sheet's side), ±1 the neighbours, ±2 the strip's far sliver mid-drag.
         * Any int — the sheet's helper wraps it modulo the playlist.
         */
        MessageObject getNeighbor(int offset);
    }

    /** Slot count - the wrap layout is exactly 3 slots at reach 1 (glass-carousel interface). */
    private static final int SLOTS = 3;
    /**
     * The card's width fraction of the STAGE — the reference's CARD_WIDTH_RATIO model
     * (glass-carousel.const.ts:61) but measured against the stage the way its metrics does
     * ({@code metrics.width} is the whole screen): the audit's first cut measured against
     * this VIEW, which the sheet insets ~18 dp per side — the peek came out at ~11% of the
     * screen (double the reference's 5.4%) and the card visibly smaller than usual, the
     * reader's r6 report. The r11 sizing (0.91, "barely on frame so it becomes like a
     * lentil") shrank the peek to a 16 px sliver — 1.4% of the stage, too thin to feed the
     * lens, the lendil carryover's "way too small" finding. 0.85 gives a 48 px sliver
     * (4.4% of the stage — the video review's measured 4-6% band; the reference's own 0.82
     * is 5.9%) while the card stays within ~3% of the full-bleed feel, and at the 0.5
     * rest-shift floor the lens's 39 px bezel reach stays INSIDE the sliver — the r10-era
     * white halo was exactly this overshoot (a 78 px reach against the 16 px sliver). The
     * equal-size law survives (every card the same size in a given state — the pause
     * shrink stays strip-wide, its peek response riding stripSpacing's retention factor).
     */
    private static final float CARD_SIZE_FRACTION = 0.85f;
    /**
     * GLASS_CAROUSEL_GAP (glass-carousel.const.ts:62) — the reference's own gap, replacing
     * the app carousel's 24 dp page gap this machine launched with: the peek width and the
     * mid-transition separation are the reference's tuned pair, and the plan's "unless the
     * side-by-side says otherwise" condition is now met (the side-by-side IS the reference).
     */
    private static final float PEEK_GAP_DP = 12.0f;
    /**
     * GLASS_CAROUSEL_MOTION (glass-carousel.const.ts:173-196), the reference's motion block
     * verbatim, dp-normalized where its raw px assumed the demo stage (the plan's divergence
     * note): friction drives the release projection; the flick threshold and the shrink's
     * per-frame speed cap are 280 dp/s and 60 dp/frame; the rest epsilons are pixel units of
     * the slot. The touchDrag multiplier ports as its value 1 (dropped); the reduced-motion
     * spring pair is not ported — our power saver gates the lens only (recorded).
     */
    private static final float FRICTION = 0.865f;
    private static final float FRAME_MS = 1000f / 60f;
    private static final float MAX_FRAME_MS = 64f;
    private static final float SPRING_STEP_MS = 4f;
    private static final float STIFFNESS = 170f;
    private static final float SPRING_RATIO = 0.92f;
    private static final float FLICK_VELOCITY_DP_S = 280f;
    private static final float FLICK_IDLE_MS = 90f;
    private static final float SHRINK_MAX_DP_PER_FRAME = 60f;
    private static final float SHRINK_ATTACK = 0.25f;
    private static final float SHRINK_DECAY = 0.1f;
    private static final float SHRINK_AMOUNT = 0.25f;
    private static final float REST_EPSILON_PX = 0.05f;
    private static final float VELOCITY_EPSILON_PX_S = 2f;
    private static final float ENERGY_EPSILON = 0.001f;
    /** The pause-shrink's rest (PlayerCoverView.java:463), the carousel's own 0.8/380 pair. */
    private static final float PAUSE_SCALE = 0.94f;
    private static final float PAUSE_DAMPING = 0.8f;
    private static final float PAUSE_STIFFNESS = 380.0f;
    /** The peek arrival's ease time constant, ms — the exponential decay's tau; the visible
     *  read is a ~270 ms slide (three taus). */
    private static final float ARRIVAL_TAU_MS = 90f;
    /**
     * How much of the pause/energy shrink the strip's spacing follows (1 = the peek holds
     * constant through the shrink, <1 = it shrinks with the cards, >1 = it GROWS). The
     * carryover reverses the r11 split — "i think they should get bigger when the song is
     * paused (right now its the opposite)": the reference stills measure the paused blob
     * ~1.15-1.2x the unpaused one, and 1.3 at the 0.94 pause scale widens the peek by
     * (card/2)(1-s)(R-1) ≈ +17% (48 px to 56 px). Tunable 1.2-1.4 on device.
     */
    private static final float PEEK_PAUSE_RETENTION = 1.3f;
    /**
     * The lentils' exit (the reader's r12/r13): ONE soft exit everywhere — the tap-hide,
     * the drag-peek's re-hide and the stage morph's concurrent slide. The old form aimed
     * the full screen-out (~900 px) at a snappy tau, which cleared the visible sliver
     * (~96 px) in ~3 ms and read as a vanish on every path. The mirror lingers at the rest
     * sliver, then departs — accelerating, the exact time-reverse of the arrival's
     * decelerating approach. The TARGET differs by caller: the untransformed exits (the
     * tap-hide, the re-hide) take the sliver's honest width; the morph keeps the FULL
     * screen-out, because its pull-cancel term at the landed pose eats a short exit
     * (max(0, 96 - 377) = 0 — the left lentil would sit at rest beside the mini slot) and
     * the full distance is what guarantees it gone. Done at TOTAL_MS, before the stage
     * spring's earliest landing (~300 ms); the Phase 147 invariant rides unchanged (the
     * edge never travels inward of the rest sliver, for any spring speed).
     */
    private static final float PEEK_EXIT_TOTAL_MS = 300f;
    private static final float PEEK_EXIT_TAU = 75f;
    /**
     * The hidden mode's drag-peek (the reader's r10 ask): a drag shows the lentils for the
     * gesture — the touch slop is the click/drag differentiator, so the reveal rides the
     * drag's own start — and on a release that did not commit they hide again, with the
     * reverse of the hide's slide, once the recenter has settled (the reader's r11: no
     * fixed delay that lands mid-recenter and cuts the exit).
     */
    private static final long PEEK_REHIDE_DELAY_MS = 650;
    /** The re-hide's re-post granularity while the recenter is still flying. */
    private static final long PEEK_REHIDE_REPOST_MS = 150;
    /** The placeholder glyph's size, a share of the cover's width (PlayerCoverView.java:972). */
    private static final float PLACEHOLDER_ICON_SHARE = 0.3f;
    /**
     * The preview bound (the reader's CP A call — "the carousel shows the next and previous
     * song only"): the delegate is never asked beyond one step each way, the drag resists
     * past the previews, and nothing draws beyond them. The reference's drag is unbounded and
     * wraps through its whole data; on our playlists that read as the same covers repeating —
     * a recorded divergence, reader-driven.
     */
    private static final int PREVIEW_REACH = 1;
    /** The drag's rubber-band past the previews, dp (PlayerCoverView.java:782-783), the
     *  carousel's no-neighbour shape repurposed for the preview bound. */
    private static final float RUBBER_DP = 56.0f;
    private static final float RUBBER_RESIST = 0.55f;

    private final ImageReceiver[] receivers = new ImageReceiver[SLOTS];
    private final MessageObject[] messages = new MessageObject[SLOTS];
    /**
     * The relative index each slot's track sits at — the draw reads this (x = centre +
     * (slotIndex − scroll)·slot), so a re-address re-targets art in place and the strip never
     * jumps. Slots are free-floating holders, not fixed roles.
     */
    private final int[] slotIndex = new int[SLOTS];
    private final boolean[] placeholders = new boolean[SLOTS];
    private final int[] radii = new int[SLOTS];
    /**
     * The art source per slot — "f" for the file cover, the receiver's image key for a
     * located load, null for none (CoverImage's key discipline, per slot). The upgrade and
     * the downgrade read it: a thumb-era slot upgrades at the commit; a file-cover-era slot
     * downgrades when its track is demoted to a preview (the app's own behaviour — the
     * reader's keep-nothing-loaded call).
     */
    private final String[] slotSource = new String[SLOTS];
    private final Paint containerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF drawRect = new RectF();
    private final PlayerIcon note;
    private final int touchSlop;
    private final SpringAnimation pauseSpring;
    private final Runnable framePump;

    private Delegate delegate;
    /** The center-card tap's action, set by the sheet (§O build B's tap fade) — the reference's
     * center tap is a non-goal (its navigation is the side slivers), so the fall-through is
     * ours. A no-op while the sheet's gates fail. */
    public Runnable centerTapAction;
    private int fallbackSeed;
    private CoverImage.Listener listener;

    private int radius;
    /** The rest look's radius — what {@link #radius} holds whenever the view is not mid
     *  flight. The sheet's per-frame morph compensation writes only {@link #radius} (via
     *  {@link #setFlightRadius}); every rest-path write goes through {@link #setRadius} and
     *  refreshes both. The lentils' corners derive from this, so a flight cannot tighten
     *  them (the audit's double-compensation). */
    private int baseRadius;
    private int containerColor;
    private boolean playing = true;
    private boolean tracking;
    private boolean dragging;
    private float downX;
    private float downY;
    private float dragStartScroll;
    private VelocityTracker velocityTracker;

    /** The strip's float index, measured from the bound track (0 at rest, ±1 one slot away). */
    private float scroll;
    /** The index the spring chases (the reference's target) — an integer at rest. */
    private float target;
    /** The spring's live velocity, index/s (the reference's velocity). */
    private float velocity;
    /** ms since the last drag move — the stale-flick kill's accumulator (the reference's
     *  moveIdle; zeroed by the drag, accumulated per pumped frame). */
    private float moveIdle;
    /** 0..1 — the flick's energy, the shrink driver (the reference's energy). */
    private float energy;
    /** The previous pumped frame's scroll — the energy's per-frame speed base (the
     *  reference's previousScroll; reset at every teleport so a reseat reads as rest). */
    private float previousScroll;
    private long lastFrameTime;
    private boolean pumpRunning;
    /** True once the spring has settled onto its target (the settle side-effects fire once). */
    private boolean springResting;
    /** The round(scroll) the slots are currently addressed to — the flip re-addresses. */
    private int lastRound;
    /** The committed swipe awaiting the sheet's rebind (the carousel's awaitingDirection). */
    private int awaitingDirection;
    /**
     * The track the in-flight strip is bringing in (a committed swipe's rebind or an animated
     * external switch); the spring's settle re-seats the strip around it. A new drag begins
     * mid-flight by PROMOTING the bind onto the promise when its track is playing (the drag
     * begin's rule — the 1.12.435 fix: the old unconditional kill orphaned the machine on the
     * stale bind when the drag's release didn't commit, the cover staying on the previous
     * track while playback moved on) and killing it only when the promise's track never
     * started playing (the slow or failed external switch — the CP B r3 protection).
     */
    private MessageObject pendingArrival;
    /** §AU walk r1: the sheet's one-shot landing hook (setLandedAction) — null when unarmed. */
    private Runnable landedAction;
    /** The bound track — the morph and the palette read this slot's art. */
    private MessageObject currentMessage;
    /** The lens holder, built lazily on the first lensed draw (the demotion ladder decides
     *  per draw; a refused construction sets the shared shaderBroken and never retries). */
    private LensHolder lens;
    /** The recording callback, allocated once (no per-draw lambda churn). */
    private final LensHolder.StripDrawer stripDrawer = this::drawStrip;
    /** The flight's recording source: the SAME body the plain transformed path draws
     *  (drawStageContent), so the per-slot gates and the card/lentil contracts stay in one
     *  place (the audit's Design A — the lens records the stage content at rest coords). */
    private final LensHolder.StripDrawer stageDrawer = this::drawStageContent;
    /**
     * The bind-time neighbour answers — the reference's fixed data array, our two-entry
     * version. The delegate's getNeighbor is relative to PLAYBACK, and playback switches
     * mid-flight on a commit (the flick's rebind, the buttons' play): asking it during the
     * flight re-anchors the ±1 slots onto the tracks BEYOND the landing — the CP B walk's
     * scramble (a forward flick showed the song after the landing for a moment, the buttons
     * the same). The cache freezes the answers at bind time and refreshes at the reseat
     * (post-switch, correct) and at drag begin (pre-switch, picks up shuffle flips); the
     * flight never asks live.
     */
    private MessageObject cachedNeighborPrev;
    private MessageObject cachedNeighborNext;
    /** The slot holding the bound track's art (its slotIndex == 0 in bind-relative space). */
    private int currentSlot;
    private float pauseScale = 1.0f;
    /** The peek's arrival slide per slot (px, signed): the art starts beyond the screen
     *  edge and eases to 0 (startPeekArrival); the pump carries the decay. */
    private final float[] arrivalX = new float[SLOTS];
    /** Whether the slot's current art generation has arrived — the slide fires once per
     *  loaded track (the thumb→full upgrade must not re-slide). */
    private final boolean[] artArrived = new boolean[SLOTS];
    /** The lentils' stage-exit clock, ms: the slide runs CONCURRENTLY with the card morph
     *  (the reader's r12 de-delay — the r11 first cut sequenced the exit before the morph
     *  and the stage toggle read as a pause), its displacement computed per draw in SCREEN
     *  space and divided by the view's current scale, so the lentils slide off the screen
     *  edges at the screen's own pace while the card shrinks beneath them. */
    private float leaveClock;
    private boolean leaving;
    /** The exit's caller: the stage morph keeps the full screen-out target (its landed-pose
     *  pull-cancel eats a short exit — the constants' note); the cover-stage hides take the
     *  sliver's honest width. Both ride the same mirror timing. */
    private boolean leaveMorph;
    /** The persistent lentil-hide (hideLentils): the tap fade's hidden state holds the
     *  side slots off-screen after the leave slide ends — the transient slide alone would
     *  snap them back to rest when its clock expires (the field's note at hideLentils). */
    private boolean lentilsOut;
    /** The hidden MODE, as distinct from the current visibility: the canvas holds the
     *  lentils out, but a drag past the touch slop shows the addressed side for the gesture
     *  and a released drag re-hides it after {@link #PEEK_REHIDE_DELAY_MS}. The mode ends
     *  with the reveal itself (enterLentils — the unhide, the drops). */
    private boolean peekMode;
    /** §AV: the persistent hide, per slot — the peek's show is per side (the reader's
     *  report: only the side the gesture addressed should show), so the hidden state must
     *  hold per slot. A peek reveal clears the addressed side's flag; the re-hide re-arms
     *  the slots it slides out; enterLentils and the resets clear the array whole. */
    private final boolean[] slotHidden = new boolean[SLOTS];
    /** §AV: the slots the current leave slide carries — a one-sided peek's re-hide slides
     *  out only the revealed slot, and a still-hidden slot must not pop to rest for its own
     *  exit (the draw gate draws a leaving slot only through this). Cleared when the leave
     *  completes and by the resets. */
    private final boolean[] leaveSlot = new boolean[SLOTS];
    /** The released drag's re-hide, armed by the release and cancelled by a new touch or
     *  any path that shows the lentils for real (enterLentils). The exit waits for the
     *  recenter: a mid-flight fire re-posts, so the reverse slide plays once the strip is
     *  home instead of mixing into it (the reader's r11 "they simply disappear"). */
    private final Runnable peekRehide = new Runnable() {
        @Override
        public void run() {
            if (!peekMode || dragging) {
                return;
            }
            if (!springResting) {
                AndroidUtilities.runOnUIThread(peekRehide, PEEK_REHIDE_REPOST_MS);
                return;
            }
            hideLentils();
        }
    };
    /** The transformed-draw flip's memory: the stage morph's release triggers the lentils
     *  entry slide (the reader's r11 ask). */
    private boolean wasTransformed;
    /**
     * The centre card's reveal alpha (the canvas's tap fade hides the card), 1 at rest. It
     * lives INSIDE the machine on purpose: the sheet's pose writers own the view alpha
     * (applyStageVisuals restores 1f on every stage frame and layout pass), so a view-level
     * fade pops back the moment anything relayouts — the reader's walk r6 pop-back. The
     * lentils are NOT part of it: they draw at full alpha and ride their own leave/enter
     * slides, so the hide reads as the card fading while the peeks slide off the screen
     * edges (the reader's hide/unhide ask, the animations the machine already has).
     */
    private float cardAlpha = 1f;

    public GlassCoverCarousel(android.content.Context context, int noteSizeDp) {
        super(context);
        note = PlayerIcon.stroke(PlayerIcon.NOTE, noteSizeDp);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        for (int i = 0; i < SLOTS; i++) {
            final int slot = i;
            slotIndex[i] = i - 1;
            receivers[i] = new ImageReceiver(this);
            receivers[i].setDelegate(new ImageReceiver.ImageReceiverDelegate() {
                @Override
                public void didSetImage(ImageReceiver imageReceiver, boolean set, boolean thumb, boolean memCache) {
                    slotSource[slot] = stripKey(thumb ? imageReceiver.getThumbKey() : imageReceiver.getImageKey());
                    if (set) {
                        maybeArrive(slot);
                    }
                    if (set && slot == currentSlot) {
                        AndroidUtilities.runOnUIThread(() -> {
                            try {
                                onBitmap(slot, imageReceiver.getBitmap(), stripKey(
                                        thumb ? imageReceiver.getThumbKey() : imageReceiver.getImageKey()));
                            } catch (Throwable ignored) {
                            }
                        });
                    }
                }

                @Override
                public void didSetImageBitmap(int type, String key, android.graphics.drawable.Drawable drawable) {
                    if (key != null) {
                        slotSource[slot] = stripKey(key);
                    }
                    if (drawable instanceof android.graphics.drawable.BitmapDrawable) {
                        maybeArrive(slot);
                        final String sourceKey = stripKey(key);
                        AndroidUtilities.runOnUIThread(() -> {
                            try {
                                onBitmap(slot, ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap(), sourceKey);
                            } catch (Throwable ignored) {
                            }
                        });
                    }
                }

                @Override
                public void onAnimationReady(ImageReceiver imageReceiver) {
                }
            });
        }
        // The frame pump (the reference's useFrameCallback in the LyricsSurface idiom): the
        // integrator, the energy ease and the moveIdle accumulation all run in stepCarousel;
        // the pump posts itself per animation frame and stops at full rest (the Phase 65A
        // power shape — an idle strip costs zero frames, unlike the reference's always-on
        // callback).
        framePump = new Runnable() {
            @Override
            public void run() {
                long now = SystemClock.uptimeMillis();
                float elapsed = Math.min(Math.max(now - lastFrameTime, 0f), MAX_FRAME_MS);
                lastFrameTime = now;
                if (stepCarousel(elapsed)) {
                    postOnAnimation(this);
                } else {
                    pumpRunning = false;
                }
            }
        };
        // The pause spring (PlayerCoverView.java:195): 0.8/380, visible change 5e-4.
        pauseSpring = new SpringAnimation(new FloatValueHolder(1.0f));
        pauseSpring.setMinimumVisibleChange(0.0005f);
        pauseSpring.setSpring(new SpringForce(1.0f).setDampingRatio(PAUSE_DAMPING).setStiffness(PAUSE_STIFFNESS));
        pauseSpring.addUpdateListener((animation, value, velocity) -> {
            pauseScale = value;
            invalidate();
        });
    }

    public void setDelegate(Delegate delegate) {
        this.delegate = delegate;
    }

    public void setListener(int fallbackSeed, CoverImage.Listener listener) {
        this.fallbackSeed = fallbackSeed;
        this.listener = listener;
    }

    public void setRadius(int r) {
        radius = r;
        baseRadius = r;
        for (int i = 0; i < SLOTS; i++) {
            setSlotRadius(i, r);
        }
        invalidate();
    }

    /** The flight's per-frame radius write (the sheet's morph compensation): it must NOT
     *  touch {@link #baseRadius} — the lentils' rest-radius source. Feeding the compensated
     *  value through the strip's CARD_SIZE_FRACTION formula double-derived it, and the
     *  lentils' corners tightened ~15% the frame the flight started and ~30% mid-flight
     *  (the unhidden-morph audit's stacked pop). */
    public void setFlightRadius(int r) {
        if (radius == r) {
            return;
        }
        radius = r;
        invalidate();
    }

    /** The morph's radius read (the sheet's morph block); kept in step by setRadius. */
    public float getRadius() {
        return radius;
    }

    /** The drawn center card's corner radius — the cover radius scaled to the card (and to
     *  the pause shrink): what the morph must start from, not the view's own radius. */
    public float getDrawnRadius() {
        return radius * CARD_SIZE_FRACTION * pauseScale;
    }

    /** Shrinks a root-space rect of the VIEW to the drawn center card's rect inside it (the
     *  morph's start rect — the card is a fraction of the view and centred, so the flight
     *  must lift off the card, not an 18%-bigger ring of background; the pause scale rides).
     *  Exact for an untransformed view, which is what the morph prepare reads. */
    public void shrinkRectToCard(RectF viewRect) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float card = getCardWidth() * pauseScale;
        viewRect.inset((w - card) / 2f, (h - card) / 2f);
    }

    public void setColors(int background, int foreground) {
        containerColor = background;
        note.setColor(foreground);
        invalidate();
    }

    public MessageObject getMessageObject() {
        return currentMessage;
    }

    /** The bound track's receiver, for the sheet's open/close morph bitmap read. */
    public ImageReceiver getImageReceiver() {
        return receivers[currentSlot];
    }

    public boolean hasBitmap() {
        return !placeholders[currentSlot] && receivers[currentSlot].hasBitmapImage();
    }

    /** The bound track's live bitmap for the morph - null when dead or absent. */
    public Bitmap getCurrentBitmap() {
        try {
            Bitmap bitmap = receivers[currentSlot].getBitmap();
            return bitmap == null || bitmap.isRecycled() ? null : bitmap;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The pause-shrink (PlayerCoverView.setPlaying :460-474): 1.0 ↔ 0.94 on the pause spring,
     * drawn STRIP-WIDE (the reader's CP A r2 reasoning: the glass rim must connect to the
     * screen edges, so every card is the same size in both states) — when paused the whole
     * strip shrinks uniformly and no size term ever swaps at a round flip. Part B composes
     * the energy shrink under it (scale = shrink·pauseScale).
     */
    public void setPlaying(boolean play, boolean animated) {
        playing = play;
        float target = play ? 1.0f : PAUSE_SCALE;
        if (!animated || !isAttachedToWindow()) {
            pauseSpring.cancel();
            pauseScale = target;
            invalidate();
            return;
        }
        if (pauseSpring.getSpring().getFinalPosition() == target
                && (pauseSpring.isRunning() || pauseScale == target)) {
            return;
        }
        animateSpring(pauseSpring, pauseScale, target);
    }

    /** The centre card's reveal alpha (see the field's note): the sheet's tap fade drives
     *  it, the draw multiplies the card's own paints by it — the view alpha is never
     *  touched, so no pose writer can pop the card back. */
    public void setCardAlpha(float alpha) {
        alpha = Math.max(0f, Math.min(1f, alpha));
        if (cardAlpha == alpha) {
            return;
        }
        cardAlpha = alpha;
        invalidate();
    }

    public float getCardAlpha() {
        return cardAlpha;
    }

    /**
     * The track switch, the sheet's bind in glass-mode. The committed swipe's fast path runs
     * first: a pending direction means the strip is already mid-flight toward round(target) =
     * the direction, the slot addressed there holds or loads the incoming track, and the
     * running spring finishes — the incoming slot IS the new art before the transition runs,
     * which is why the stale-art flash cannot exist (the wrap analogue of the carousel's
     * promote: no role swap, the arrival slot just takes the identity). A same-object bind
     * re-requests the center slot in place (CoverImage's dedupe shape). An animated external
     * switch (the buttons, the queue) loads the arrival at the direction's slot and springs
     * the strip there; the settle re-seats around it.
     */
    public void setCover(MessageObject messageObject, boolean animate, int direction) {
        int pending = awaitingDirection;
        if (pending != 0) {
            awaitingDirection = 0;
            boolean animated = animate && isAttachedToWindow() && getWidth() > 0;
            int slot = loadForRelative(pending, messageObject);
            if (!animated) {
                reseat(messageObject);
            } else {
                // The running flight continues to its committed target (the pump is alive —
                // the commit armed it); the settle re-seats around the arrival. The art
                // upgrade rides the rebind (the commit — the Carousel's promote timing the
                // reader preferred), not the settle.
                pendingArrival = messageObject;
                upgradeSlotArt(slot, messageObject);
                startPump();
            }
            invalidate();
            return;
        }
        awaitingDirection = 0;
        abortDrag();
        if (messageObject != null && messageObject == currentMessage) {
            if (pendingArrival != null) {
                // A reversal rebind of the BOUND track while a flight is still in the air
                // (next then prev, faster than the animation — the CP B r3 carry): the old
                // flow let the flight land on its stale arrival and reseat around IT while
                // playback sat on the bind — the cover showed the song skipped to. Kill the
                // promise and chase rest: the strip comes home to the bind, whose art is
                // already on screen (zero decode, deterministic).
                pendingArrival = null;
                velocity = 0f;
                target = 0f;
                springResting = false;
                startPump();
            }
            load(currentSlot, messageObject);
            invalidate();
            return;
        }
        boolean animated = animate && isAttachedToWindow() && getWidth() > 0;
        // §007: the HIDDEN card demotes too. Since the canvas hide sends the card's view
        // pose home (resetCoverViewPose), isTransformed() is false exactly when the canvas
        // hid the card — and a flight from that state is invisible-by-construction: it
        // lands in a reseat whose teleport is the reader's "snaps to the new cover (no
        // fade)" on a canvas-origin switch. The swap path (the crossfade idiom) serves it.
        boolean cardHidden = cardAlpha < 0.05f;
        if (animated && (isTransformed() || cardHidden)) {
            // The stage state (the lyrics/queue panels, the slide open): only the centre
            // card shows (drawStageCard), the strip's flight is invisible at the morph's
            // scale, and its mid-flight re-address would swap the drawn art in a hard
            // flash — the reader's r6 "the mini cover has no transition and just flashes".
            // Swap the centre art in place with the crossfade idiom instead; the strip
            // parks and the neighbours re-address around the new track so the peeks are
            // correct when the cover stage comes back.
            swapStageArt(messageObject);
            invalidate();
            return;
        }
        if (animated) {
            // Same-direction continuation only: a REVERSAL keeps the old path below — its
            // destination sits at rel ±1 from the bind (reachable), so the glide runs
            // through the bound track exactly like the reference's stepBy, and the fixed
            // loadForRelative fallback feeds the arrival a clean slot.
            int flightDirection = target > 0 ? 1 : -1;
            if (pendingArrival != null && messageObject != pendingArrival
                    && target != 0f && direction == flightDirection) {
                // The rapid-step promotion (CP B walk r2): a rebind arriving while a button/
                // external flight is still in the air, for a track BEYOND that flight's
                // arrival — the old flow just let the short tail finish (the reader's
                // "skips the animation") and reloaded the arrival slot in place, whose
                // bitmap lagged the decode ("carries the first one we skipped to"). The
                // promotion re-anchors the bind onto the landing with the scroll offset
                // preserved (scroll -= the old target: the drawn pixels do not move), the
                // neighbour cache DERIVED from the flight's own from/to (no delegate ask —
                // playback has already moved past the landing, a live ask would re-anchor
                // the scramble), and the new track flies a FULL slot as the reference's
                // stepBy feels, its art loading into the freed slot (empty receiver, clean
                // pop-in). Chains: a third tap promotes again off the new flight.
                float reanchor = scroll - target;
                MessageObject landing = pendingArrival;
                MessageObject from = currentMessage;
                currentMessage = landing;
                if (direction > 0) {
                    cachedNeighborPrev = from;
                    cachedNeighborNext = messageObject;
                } else {
                    cachedNeighborPrev = messageObject;
                    cachedNeighborNext = from;
                }
                scroll = reanchor;
                previousScroll = reanchor;
                lastRound = Math.round(scroll);
                address(lastRound, landing);
            }
            int arrival = direction > 0 ? 1 : -1;
            int slot = loadForRelative(arrival, messageObject);
            pendingArrival = messageObject;
            upgradeSlotArt(slot, messageObject);
            velocity = 0f;
            target = arrival;
            springResting = false;
            startPump();
        } else {
            reseat(messageObject);
        }
        invalidate();
    }

    /**
     * The track switch while the sheet presents this view transformed (the lyrics/queue
     * stage, the slide open): only the centre card shows, the strip's flight is invisible
     * at the morph's scale, and its mid-flight re-address would swap the drawn art in a
     * hard flash. Swap the centre art in place with the crossfade idiom instead; the strip
     * parks (any mid-flight scroll chases home invisibly) and the neighbours re-address
     * around the new track so the peeks are correct when the cover stage comes back.
     */
    private void swapStageArt(MessageObject messageObject) {
        currentMessage = messageObject;
        pendingArrival = null;
        awaitingDirection = 0;
        Bitmap old = null;
        try {
            old = receivers[currentSlot].getBitmap();
        } catch (Throwable ignored) {
        }
        if (old != null && !old.isRecycled()) {
            try {
                receivers[currentSlot].startCrossfadeFromStaticThumb(old);
                receivers[currentSlot].setCrossfadeDuration(260);
            } catch (Throwable ignored) {
            }
        }
        // §007: the crossfade flags ride the swap, scoped to it — without
        // crossfadeWithOldImage the armed fade never renders the old layer (the armed call
        // is a no-op and the art pops — the reader's "snaps to the new cover (no fade)"),
        // and they must NOT live on the receiver permanently: the reseat's slot
        // re-addressing relies on the pop to hide the role changes (a crossfaded reseat
        // flashed the neighbours' art — the "next would-be song" regression). The flags go
        // on here and come off in reseat(), the only path that re-addresses a slot that
        // swapStageArt may have flagged.
        receivers[currentSlot].setCrossfadeWithOldImage(true);
        receivers[currentSlot].setForceCrossfade(true);
        receivers[currentSlot].setCrossfadeDuration(260);
        load(currentSlot, messageObject);
        refreshNeighborCache();
        address(0, messageObject);
        target = 0f;
        velocity = 0f;
        springResting = true;
        startPump();
    }

    /**
     * The lentils' stage-exit (the reader's r11 ask, made concurrent in r12): opening the
     * lyrics/queue slides them off the screen edges while the card morphs — no sequencing,
     * no pause before the morph. The slide's displacement is computed per draw in screen
     * space (leaveShift) so it reads at the screen's own pace under the morph's shrinking
     * scale. No neighbours (a single track, shuffle) or a mid-flight strip means nothing to
     * slide. {@code forMorph} picks the exit's target (the field's note at
     * PEEK_EXIT_TOTAL_MS): the morph keeps the full screen-out, the cover-stage hides take
     * the sliver's honest width.
     */
    public void leaveLentils(boolean forMorph) {
        if (getWidth() <= 0 || isTransformed()
                || dragging || awaitingDirection != 0 || pendingArrival != null) {
            return;
        }
        // §AV: the leave carries only the slots that are actually shown — a one-sided peek's
        // re-hide slides out that side alone, and a still-hidden slot must not restart a
        // slide from rest (the old blanket refusal, the r8 no-restart rule, is the
        // everything-hidden case of the same law).
        boolean any = false;
        for (int j = 0; j < SLOTS; j++) {
            leaveSlot[j] = j != currentSlot && !slotHidden[j] && messages[j] != null
                    && Math.abs(slotIndex[j]) <= PREVIEW_REACH;
            any |= leaveSlot[j];
        }
        if (!any && (lentilsOut || !hasPeekNeighbors())) {
            return;
        }
        leaveMorph = forMorph;
        leaving = true;
        leaveClock = 0f;
        startPump();
    }

    /** The lentils' stage-entry: closing the lyrics/queue back to the cover stage slides
     *  them in with the arrival's own animation, triggered by the transform's release.
     *  Public for the tap fade's restore (§O build C): the un-reveal slides them back in
     *  with their own animation, never a bare alpha ride. Ends the hidden MODE and cancels
     *  its pending re-hide — the lentils are wanted for real now. */
    public void enterLentils() {
        lentilsOut = false;
        peekMode = false;
        for (int j = 0; j < SLOTS; j++) {
            slotHidden[j] = false;
        }
        AndroidUtilities.cancelRunOnUIThread(peekRehide);
        slideLentilsIn();
    }

    /** The arrival slides, without touching the hidden mode — the drag-peek's own reveal
     *  (the mode stays on; the released drag re-hides on its timer). A slot already mid-
     *  arrival skips: restarting the slide would snap it back off-screen (the §AU walk
     *  r1 landing can fire while the neighbours' own arrivals are still running). */
    private void slideLentilsIn() {
        if (!hasPeekNeighbors()) {
            return;
        }
        for (int j = 0; j < SLOTS; j++) {
            if (j != currentSlot && messages[j] != null && !placeholders[j]
                    && arrivalX[j] == 0f) {
                startPeekArrival(j);
            }
        }
    }

    /** §AV: the drag-peek's per-side reveal — the neighbour on the addressed side slides
     *  in with its own arrival; an already-shown or absent side is a no-op. A leave slide
     *  still running from the hide dies here: the gesture owns the lentils' visibility
     *  from its first move (the touch handler's own rule). */
    private void revealPeekSide(int relativeIndex) {
        if (leaving) {
            leaving = false;
            for (int j = 0; j < SLOTS; j++) {
                leaveSlot[j] = false;
            }
        }
        for (int j = 0; j < SLOTS; j++) {
            if (slotIndex[j] == relativeIndex && messages[j] != null && !placeholders[j]
                    && slotHidden[j]) {
                slotHidden[j] = false;
                startPeekArrival(j);
            }
        }
    }

    /**
     * The persistent lentil-hide (the canvas's tap fade): the leave slide above is the
     * morph's TRANSIENT exit — on the untransformed cover page its clock expires and the
     * shift zeroes, snapping the lentils back to rest mid-fade to stay there through the
     * hidden state (the reader's walk r8 "they flash on screen and stay there throughout").
     * The hidden state must HOLD: while {@code lentilsOut} the side slots do not draw once
     * the slide has run its course (they end it off-screen, so the cut is invisible), and
     * {@link #enterLentils} clears the state and slides them back in. Also arms the hidden
     * MODE: a drag past {@link #PEEK_REVEAL_DP} shows the lentils for the gesture and a
     * released drag re-hides them after the delay (the reader's r10 drag-peek).
     */
    public void hideLentils() {
        // The slide first (lentilsOut refuses it inside leaveLentils), then the state so
        // the slots hold off-screen after the clock expires and every later leave call
        // (the page flips) is a no-op. The exit is the soft mirror (the field's note at
        // PEEK_EXIT_TOTAL_MS) — the reader's r13: the same animation the re-hide got, on
        // the tap-hide too.
        leaveLentils(false);
        lentilsOut = true;
        peekMode = true;
        for (int j = 0; j < SLOTS; j++) {
            slotHidden[j] = true;
        }
        invalidate();
    }

    /** Whether the persistent hide holds this slot off-screen right now — the slide
     *  draws while it runs; the skip engages when the clock expires. §AV: per slot — a
     *  peek-revealed slot draws (its arrival carries it in), and a leaving slot draws only
     *  while the slide carries it out (leaveSlot); a still-hidden slot must not pop to
     *  rest for its own exit (the r12 snap-vanish's mirror). */
    private boolean lentilsHidden(int slot) {
        return lentilsOut && slotHidden[slot] && !(leaving && leaveSlot[slot]);
    }

    /** The sheet's defensive rewind (PlayerCoverView.cancelPendingSwipe :739-744): the swipe's
     *  chase returns to rest when the host did not rebind within the same dispatch. A fast
     *  path that already consumed the await (and set pendingArrival) no-ops this, as in the
     *  carousel. The rewind keeps the spring's velocity, like the carousel's. */
    public void cancelPendingSwipe() {
        if (awaitingDirection != 0) {
            awaitingDirection = 0;
            pendingArrival = null;
            target = 0f;
            springResting = false;
            startPump();
        }
    }

    /** The open path's pose reset: the sheet's startSlideOpenAnimation covers the view-level
     *  transforms; this clears the machine's own motion state and re-seats the strip around
     *  the bound track — the neighbours stay loaded because the rest look shows their slivers.
     *  The card's reveal alpha returns to 1: a re-opened sheet starts revealed (its own
     *  coverRevealed is fresh). */
    public void resetPose() {
        abortDrag();
        pauseSpring.cancel();
        awaitingDirection = 0;
        pendingArrival = null;
        leaving = false;
        leaveClock = 0f;
        lentilsOut = false;
        peekMode = false;
        for (int j = 0; j < SLOTS; j++) {
            slotHidden[j] = false;
            leaveSlot[j] = false;
        }
        AndroidUtilities.cancelRunOnUIThread(peekRehide);
        scroll = 0f;
        previousScroll = 0f;
        target = 0f;
        velocity = 0f;
        moveIdle = 0f;
        energy = 0f;
        cardAlpha = 1f;
        springResting = true;
        lastRound = 0;
        refreshNeighborCache();
        address(0, currentMessage);
        invalidate();
    }

    private static void animateSpring(SpringAnimation spring, float from, float to) {
        spring.setStartValue(from);
        spring.animateToFinalPosition(to);
    }

    /** The drawn card's width — the STAGE's width scaled by the peek fraction (the
     *  reference's metrics: cardWidth = min(fittedHeight·aspect, width·CARD_WIDTH_RATIO)
     *  with width = the whole stage); the card is square, so this is its height too,
     *  centred in the view. Screen-relative, not view-relative: the view is inset, and the
     *  peek lives in the screen margins past it (the r6 sizing fix). */
    private float getCardWidth() {
        return AndroidUtilities.displaySize.x * CARD_SIZE_FRACTION;
    }

    /** Slot width - the card's own plus the reference's 12 dp gap (the metrics' slot shape). */
    private float getSlot() {
        return getCardWidth() + AndroidUtilities.dp(PEEK_GAP_DP);
    }

    /** Arms the pump if it is not running (the wake idiom: every touch, bind and rewind
     *  goes through here; the pump stops itself at full rest). */
    private void startPump() {
        if (!pumpRunning) {
            pumpRunning = true;
            lastFrameTime = SystemClock.uptimeMillis();
            postOnAnimation(framePump);
        }
    }

    /** stepCarousel (step-carousel.util.ts) — the per-frame machine: the spring (skipped
     *  while the finger drives), the round-flip re-address, the energy ease; answers whether
     *  anything moved so the pump can stop at full rest. */
    private boolean stepCarousel(float elapsed) {
        moveIdle += elapsed;
        if (!dragging) {
            stepSpring(elapsed);
        }
        addressIfRoundFlipped();
        float clamped = Math.min(Math.max(elapsed, 0f), MAX_FRAME_MS);
        float frames = clamped / FRAME_MS;
        float speed = (scroll - previousScroll) * getSlot() / Math.max(frames, 0.001f);
        previousScroll = scroll;
        float norm = Math.min(1f, Math.abs(speed) / AndroidUtilities.dpf2(SHRINK_MAX_DP_PER_FRAME));
        if (norm != energy) {
            float rate = norm > energy ? SHRINK_ATTACK : SHRINK_DECAY;
            float eased = energy + (norm - energy) * (1f - (float) Math.pow(1f - rate, frames));
            energy = Math.abs(norm - eased) < ENERGY_EPSILON ? norm : eased;
        }
        // The peek arrivals' ease (startPeekArrival): an exponential tail toward the slot's
        // final position, run on this pump so the slide needs no extra animator. The offsets
        // move the DRAWN x only — scroll is untouched, so the energy's speed base never sees
        // them (no phantom shrink).
        boolean arriving = false;
        for (int j = 0; j < SLOTS; j++) {
            if (arrivalX[j] != 0f) {
                arrivalX[j] *= (float) Math.exp(-elapsed / ARRIVAL_TAU_MS);
                if (Math.abs(arrivalX[j]) < 1f) {
                    arrivalX[j] = 0f;
                }
                arriving = true;
            }
        }
        // The lentils' stage-exit (leaveLentils): the clock runs concurrently with the
        // card morph; the displacement is computed per draw (leaveShift) in screen space.
        if (leaving) {
            leaveClock += elapsed;
            if (leaveClock > PEEK_EXIT_TOTAL_MS + 30f) {
                leaving = false;
                for (int j = 0; j < SLOTS; j++) {
                    leaveSlot[j] = false;
                }
            }
        }
        invalidate();
        if (dragging) {
            return true;
        }
        return !springResting || norm != 0f || energy != norm || arriving || leaving;
    }

    /** stepSpring (step-carousel.util.ts) — the damped oscillator verbatim: stiffness 170 /
     *  ratio 0.92, damping = 2·√k·ratio, 4 ms substeps over the (pump-clamped) frame; rest
     *  is within 0.05 px AND 2 px/s of the slot, which snaps scroll onto the target exactly
     *  (the reference's resting write) and fires the settle side-effects once. */
    private void stepSpring(float elapsed) {
        float t = target;
        float s = scroll;
        float v = velocity;
        if (s == t && v == 0f) {
            springResting = true;
            return;
        }
        float damping = 2f * (float) Math.sqrt(STIFFNESS) * SPRING_RATIO;
        int steps = Math.max(1, (int) Math.ceil(elapsed / SPRING_STEP_MS));
        float dt = elapsed / 1000f / steps;
        for (int i = 0; i < steps; i++) {
            v += (-STIFFNESS * (s - t) - damping * v) * dt;
            s += v * dt;
        }
        boolean resting = Math.abs(t - s) * getSlot() < REST_EPSILON_PX
                && Math.abs(v) * getSlot() < VELOCITY_EPSILON_PX_S;
        if (resting) {
            s = t;
            v = 0f;
        }
        scroll = s;
        velocity = v;
        if (resting) {
            if (!springResting) {
                springResting = true;
                onScrollSettled();
            }
        } else {
            springResting = false;
        }
    }

    /**
     * Re-addresses the slots around {@code round(scroll)} when the round flips (a drag or the
     * spring crossing a half-slot boundary). No-op while the round holds — the common frame.
     */
    private void addressIfRoundFlipped() {
        int round = Math.round(scroll);
        if (round != lastRound) {
            lastRound = round;
            address(round, currentMessage);
        }
    }

    /**
     * The addressing core: the wanted set is the relatives {base-1, base, base+1} of
     * {@code centerTrack} (relative 0 IS the bound track in bind-relative space; the sheet's
     * delegate supplies any other step, wrapped on its side). Slots already holding a wanted
     * track keep their art and just take the new slotIndex — the strip never jumps; the
     * remaining wanted tracks load into the slots whose tracks left the wanted set. The
     * center is assigned first so the bound track always lands before the slivers.
     */
    private void address(int base, MessageObject centerTrack) {
        MessageObject[] wanted = new MessageObject[SLOTS];
        int[] wantedRel = new int[SLOTS];
        for (int k = 0; k < SLOTS; k++) {
            wantedRel[k] = base + (k - 1);
            wanted[k] = trackFor(wantedRel[k], centerTrack);
        }
        boolean[] matched = new boolean[SLOTS];
        boolean[] kept = new boolean[SLOTS];
        // Pass 1 - identity keeps: a slot already holding a (non-null) wanted track keeps its
        // art and takes the new index. The keeper is the slot whose current index is NEAREST
        // the wanted one, not the first in array order - a small playlist's wrap legitimately
        // holds the same track on both sides, and the wrong pick teleports the assignment at
        // the flip (the reader's CP A r2 revert). Placeholders never keep: two null wanteds
        // are distinct asks, each loads fresh.
        for (int k = 0; k < SLOTS; k++) {
            if (wanted[k] == null) {
                continue;
            }
            int best = -1;
            int bestDistance = Integer.MAX_VALUE;
            for (int j = 0; j < SLOTS; j++) {
                if (kept[j] || messages[j] != wanted[k]) {
                    continue;
                }
                int distance = Math.abs(slotIndex[j] - wantedRel[k]);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = j;
                }
            }
            if (best >= 0) {
                slotIndex[best] = wantedRel[k];
                kept[best] = true;
                matched[k] = true;
            }
        }
        // Pass 2 - loads: each unmatched wanted (center first) takes a not-kept slot.
        for (int pass = 0; pass < SLOTS; pass++) {
            int k = pass == 0 ? 1 : pass == 1 ? 0 : 2;
            if (matched[k]) {
                continue;
            }
            int slot = -1;
            for (int j = 0; j < SLOTS; j++) {
                if (!kept[j] && !placeholders[j]) {
                    slot = j;
                    break;
                }
            }
            if (slot < 0) {
                for (int j = 0; j < SLOTS; j++) {
                    if (!kept[j]) {
                        slot = j;
                        break;
                    }
                }
            }
            kept[slot] = true;
            slotIndex[slot] = wantedRel[k];
            load(slot, wanted[k]);
        }
        // The bound track's slot - the morph and the palette read it.
        for (int j = 0; j < SLOTS; j++) {
            if (slotIndex[j] == base && (messages[j] == centerTrack || centerTrack == null)) {
                currentSlot = j;
                break;
            }
        }
    }

    /** The drag's bound (CP A): the previews follow the finger 1:1; past ±1 the strip resists
     *  toward the carousel's 56 dp ceiling instead of walking the wrap (PlayerCoverView.rubber
     *  :781-784, the no-neighbour shape repurposed for the preview bound, in index units). */
    private float boundDrag(float raw) {
        if (Math.abs(raw) <= 1.0f) {
            return raw;
        }
        float over = Math.abs(raw) - 1.0f;
        float ceiling = AndroidUtilities.dpf2(RUBBER_DP) / getSlot();
        float eased = ceiling * (1.0f - (1.0f / (over / ceiling * RUBBER_RESIST + 1.0f)));
        return Math.signum(raw) * (1.0f + Math.min(eased, ceiling));
    }

    /**
     * Re-seats the strip around a new bound track: scroll snaps to 0 and the slots re-address
     * to {−1, 0, +1} around it. The arrival slot keeps its art by identity (pass 1 above), so
     * the settled strip shows exactly the art the flight brought in. The teleport resets the
     * energy's speed base — a reseat must not read as a 1-slot frame (the shrink spike).
     */
    private void reseat(MessageObject newCurrent) {
        currentMessage = newCurrent;
        scroll = 0f;
        previousScroll = 0f;
        target = 0f;
        velocity = 0f;
        springResting = true;
        lastRound = 0;
        // §007: the reseat re-addresses the slots — a crossfade here would render the slot's
        // PREVIOUS occupant (a neighbour's art) and flash the wrong song (the reader's "the
        // cover went to the song that would have been after it"). The teleport is
        // load-bearing: strip any crossfade flags a stage-card swap left on a receiver.
        for (ImageReceiver receiver : receivers) {
            receiver.setCrossfadeWithOldImage(false);
            receiver.setForceCrossfade(false);
        }
        // Playback has switched to newCurrent by now — the one legal live re-ask.
        refreshNeighborCache();
        address(0, newCurrent);
        // The art upgrade (the reader's low-quality report): a slot's art is usually loaded
        // while its track was still a PREVIEW — the strip pre-loads both neighbours at rest,
        // the isPlaying gate answers null for the file cover, and a local file with no
        // server full-art freezes the slot on the low-res thumb (identity keep never
        // re-loads). At the landing the track IS playing, so the center slot upgrades when
        // the embedded art answers — crossfaded (the 1.12.402 idiom).
        upgradeSlotArt(currentSlot, newCurrent);
        // The preview downgrade (the reader's keep-nothing-loaded call): a demoted slot
        // still holding the file cover from its playing era strips back to the pipeline's
        // answer for a non-playing track (the thumb for local files) — the app's own preview
        // behaviour. Under the peek model the sliver it lands in is on screen at rest, so
        // the thumb shows there — the same trade the app's own previews make.
        for (int j = 0; j < SLOTS; j++) {
            if (j != currentSlot && messages[j] != null && "f".equals(slotSource[j])
                    && !PlayerArt.isPlaying(messages[j])) {
                load(j, messages[j]);
            }
        }
        invalidate();
    }

    /** The track at a relative offset from the bound track: 0 is the bound track itself, ±1
     *  the bind-time cached answers (never a live delegate ask — see the cache's javadoc),
     *  anything further null (the preview bound, CP A). */
    private MessageObject trackFor(int relative, MessageObject centerTrack) {
        if (relative == 0) {
            return centerTrack;
        }
        if (Math.abs(relative) > PREVIEW_REACH) {
            return null;
        }
        return relative < 0 ? cachedNeighborPrev : cachedNeighborNext;
    }

    /** Re-asks the delegate for the two neighbours — legal only where playback matches the
     *  bind: the reseat (playback just switched to the new current) and drag begin (no
     *  commit in flight, so a shuffle flip since the last bind is picked up). */
    private void refreshNeighborCache() {
        cachedNeighborPrev = delegate != null ? delegate.getNeighbor(-1) : null;
        cachedNeighborNext = delegate != null ? delegate.getNeighbor(1) : null;
    }

    /** Whether anything peeks at the screen edges at rest — the rest gate's subject check:
     *  no neighbours (a single track, or shuffle's nulls) means nothing at the edges for
     *  the lens to refract, and a settled strip draws plain. */
    private boolean hasPeekNeighbors() {
        return cachedNeighborPrev != null || cachedNeighborNext != null;
    }

    /**
     * Loads the slot addressed at the relative index {@code relative} with {@code track} —
     * the fast path's and the animated switch's arrival write. The slot already holding the
     * track by identity keeps it; otherwise it is loaded in place (a mem-cache hit for art
     * the strip just showed). Answers the addressed slot, or −1 when none sits there and no
     * free slot exists (the upgrade's caller decides).
     */
    private int loadForRelative(int relative, MessageObject track) {
        for (int j = 0; j < SLOTS; j++) {
            if (slotIndex[j] == relative) {
                if (messages[j] != track) {
                    load(j, track);
                }
                return j;
            }
        }
        // No slot sits at that relative yet: prefer a slot already empty (the far null slot
        // past the previews — its receiver carries no stale bitmap to flash, the CP B r2
        // reversal carry), then any slot not holding the bound track. The art there is
        // usually the delegate's answer for the same step anyway - a cache hit.
        for (int j = 0; j < SLOTS; j++) {
            if (j != currentSlot && messages[j] == null) {
                slotIndex[j] = relative;
                load(j, track);
                return j;
            }
        }
        for (int j = 0; j < SLOTS; j++) {
            if (j != currentSlot) {
                slotIndex[j] = relative;
                load(j, track);
                return j;
            }
        }
        return -1;
    }

    /**
     * The commit-time art upgrade (the reader's timing call — the Carousel promotes full
     * art mid-flight, the glass landing waited for the settle): when the slot's art predates
     * the track's playing era (a thumb-era preview load, source != "f") and the embedded art
     * answers now, the slot re-runs the pipeline, crossfading over the old art (CoverImage's
     * static-thumb idiom). A slot already showing the file cover skips.
     */
    private void upgradeSlotArt(int slot, MessageObject track) {
        if (slot < 0 || "f".equals(slotSource[slot]) || PlayerArt.fileCover(track) == null) {
            return;
        }
        Bitmap old = null;
        try {
            old = receivers[slot].getBitmap();
        } catch (Throwable ignored) {
        }
        if (old != null && !old.isRecycled()) {
            try {
                receivers[slot].startCrossfadeFromStaticThumb(old);
                receivers[slot].setCrossfadeDuration(260);
            } catch (Throwable ignored) {
            }
        }
        load(slot, track);
    }

    private void load(int slot, MessageObject messageObject) {
        if (messages[slot] != messageObject) {
            artArrived[slot] = false;
        }
        messages[slot] = messageObject;
        setSlotRadius(slot, radius);
        if (messageObject == null) {
            receivers[slot].clearImage();
            placeholders[slot] = true;
            slotSource[slot] = null;
            return;
        }
        bindSlotArt(slot, messageObject);
    }

    /**
     * The slot's art request - CoverImage.setMessage's pipeline per slot, copied from
     * {@link PlayerCoverCarousel#bindSlotArt}: the file cover directly, else the artwork/thumb
     * locations, else the recovery probe for the embedded cover. No crossfade pair: the slots
     * pop their art, the strip motion covers the swap.
     */
    private void bindSlotArt(int slot, MessageObject messageObject) {
        Bitmap file = PlayerArt.fileCover(messageObject);
        if (file != null && !file.isRecycled()) {
            placeholders[slot] = false;
            try {
                receivers[slot].setImageBitmap(file);
            } catch (Throwable ignored) {
            }
            // After the set: the receiver's didSetImageBitmap delegate fires during it and
            // would overwrite the source with the call's null key.
            slotSource[slot] = "f";
            onBitmap(slot, file, "f");
            return;
        }
        // Phase 144: the app's setCover order - the document thumb (closest to 1280) wins
        // over the artwork URL and stops the chain (no Apple ask for a thumb-bearing track);
        // a thumb-less track keeps the iTunes-600 full with thumbLocation as the stage.
        ImageLocation docThumb = PlayerArt.documentThumbLocation(messageObject, 1280);
        ImageLocation full = docThumb != null ? null : PlayerArt.fullLocation(messageObject);
        ImageLocation thumb = PlayerArt.thumbLocation(messageObject);
        placeholders[slot] = docThumb == null && full == null && thumb == null;
        try {
            boolean locationBound;
            if (docThumb != null) {
                receivers[slot].setImage(docThumb, null, thumb, null, 0L, null, messageObject, 1);
                locationBound = true;
            } else if (full != null) {
                receivers[slot].setImage(full, null, thumb, null, 0L, null, messageObject, 1);
                locationBound = true;
            } else if (thumb != null) {
                receivers[slot].setImage(null, null, thumb, null, 0L, null, messageObject, 1);
                locationBound = true;
            } else {
                // §AU walk r3: the probe's window used to BLANK the slot — clearImage
                // removed the bitmap the card was drawing, and on a canvas→canvas-less
                // transition (the card visible through it) the cover went blank from the
                // press until the embedded art landed (~700 ms); the settle's re-address
                // re-ran the same path and could blank it again (the reader's quick
                // fade-like flash at the settle). The slot keeps its CURRENT bitmap until
                // the fresh art lands (the machine's own rebind rule — the art carries,
                // never a blank); installProbe swaps it with a crossfade.
                locationBound = false;
                Bitmap held = null;
                try {
                    held = receivers[slot].getBitmap();
                } catch (Throwable ignored) {
                }
                placeholders[slot] = held == null || held.isRecycled();
                // Nothing will load on its own: CoverImage's Phase 88 recovery probe.
                // Phase 158 Part B: the install is KEY-addressed - the slot array shifts
                // between the arm and the landing (every transition does), so the probed
                // index may hold another track by the time the embedded art arrives. The
                // delivery lands on every slot holding the probed track now; none means the
                // track left the strip and the art stays in ownedCovers for its next bind.
                final MessageObject probed = messageObject;
                PlayerArt.requestFileCover(messageObject, fresh -> {
                    // Phase 158 r2, the display gate: the embedded art is the CURRENT slot's
                    // art only. The first cut installed into every slot holding the track and
                    // the drag preview showed high quality where the thumb belongs - the
                    // Phase 144 model is the reader's law (the neighbours preview the thumb;
                    // the playing track wears the embedded cover). The pre-warm still fills
                    // ownedCovers - the commit's sheet rebind reads it there, which is the
                    // high-quality-at-let-go half.
                    if (fresh == null || probed == null || currentSlot < 0
                            || currentSlot >= messages.length) {
                        return;
                    }
                    MessageObject holder = messages[currentSlot];
                    if (holder != null
                            && android.text.TextUtils.equals(PlayerArt.key(holder), PlayerArt.key(probed))) {
                        installProbe(currentSlot, fresh);
                    }
                });
            }
            if (locationBound) {
                // Phase 151, the canonical-source answer (CoverImage carries the full note):
                // the embedded cover is the palette's standing source, and the crossfade
                // window is the one era fileCover cannot answer it - the host's live
                // audioInfo still names the previous track. The probe reads the track's own
                // file (per-file fresh, nothing to poison) and re-runs this slot as an "f"
                // source, so the seed's upgrade ladder lands the embedded palette and the
                // display follows the app's playing-time shape. Phase 158 Part A: the arm
                // no longer requires isPlaying - a transition binds the incoming track while
                // the host still names the outgoing one, and the old gate left the slot with
                // no probe at all, its art stuck on the thumb until a reopen. The probe's
                // own machinery bounds the widened cost: one definitive extraction per track
                // per session, the soft pacing for streams, the pending join deduping every
                // surface's ask; the install rides Part B's key-addressed lambda above -
                // both arms share the shape.
                final MessageObject probed = messageObject;
                PlayerArt.requestFileCover(messageObject, fresh -> {
                    // Phase 158 r2, the display gate: the embedded art is the CURRENT slot's
                    // art only. The first cut installed into every slot holding the track and
                    // the drag preview showed high quality where the thumb belongs - the
                    // Phase 144 model is the reader's law (the neighbours preview the thumb;
                    // the playing track wears the embedded cover). The pre-warm still fills
                    // ownedCovers - the commit's sheet rebind reads it there, which is the
                    // high-quality-at-let-go half.
                    if (fresh == null || probed == null || currentSlot < 0
                            || currentSlot >= messages.length) {
                        return;
                    }
                    MessageObject holder = messages[currentSlot];
                    if (holder != null
                            && android.text.TextUtils.equals(PlayerArt.key(holder), PlayerArt.key(probed))) {
                        installProbe(currentSlot, fresh);
                    }
                });
            }
        } catch (Throwable t) {
            try {
                receivers[slot].clearImage();
            } catch (Throwable ignored) {
            }
        }
    }

    private void installProbe(int slot, Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        try {
            // §AU walk r3: the held art (the probe window kept the previous bitmap on the
            // visible card) crossfades onto the fresh art instead of popping under it.
            Bitmap held = null;
            try {
                held = receivers[slot].getBitmap();
            } catch (Throwable ignored) {
            }
            if (held != null && !held.isRecycled() && held != bitmap) {
                receivers[slot].startCrossfadeFromStaticThumb(held);
                receivers[slot].setCrossfadeDuration(260);
            }
            receivers[slot].setImageBitmap(bitmap);
        } catch (Throwable ignored) {
        }
        slotSource[slot] = "f";
        onBitmap(slot, bitmap, "f");
    }

    private void setSlotRadius(int slot, float radiusAt) {
        int rounded = (int) Math.max(1.0f, radiusAt);
        if (radii[slot] != rounded) {
            radii[slot] = rounded;
            receivers[slot].setRoundRadius(rounded);
        }
    }

    private void releaseSlot(int slot) {
        receivers[slot].clearImage();
        messages[slot] = null;
        placeholders[slot] = false;
        slotSource[slot] = null;
    }

    /** The spring's rest: a pending arrival re-seats the strip around its track (playback
     *  switched when the rebind landed); a strip settled near rest refreshes the neighbours
     *  lazily (the carousel's onOffsetSettled shape — a reload only when a sliver is asked
     *  for); anything else chases rest defensively (the field-based analogue of Part A's
     *  spring-back). */
    private void onScrollSettled() {
        if (awaitingDirection != 0) {
            return;
        }
        MessageObject arrival = pendingArrival;
        pendingArrival = null;
        if (arrival != null) {
            reseat(arrival);
        } else if (Math.abs(scroll) < 0.5f) {
            scroll = 0f;
            previousScroll = 0f;
            velocity = 0f;
            target = 0f;
            lastRound = 0;
            address(0, currentMessage);
        } else {
            target = 0f;
            velocity = 0f;
            springResting = false;
        }
        invalidate();
        // §AU walk r1: the sheet's deferred restore rides the landing.
        maybeFireLanded();
    }

    /** §AU walk r1: the sheet's one-shot "the strip landed on the bound track with its art
     *  drawn" hook — armed before the flight, fired at the settle's reseat or at the art
     *  arriving into an already-rested strip; an arm over an already-landed strip posts the
     *  fire (past the caller's own bind). Consumed on the fire; the sheet re-arms. */
    public void setLandedAction(Runnable action) {
        landedAction = action;
        if (action == null) {
            return;
        }
        if (!springResting || pendingArrival != null || awaitingDirection != 0) {
            return;
        }
        if (landedArtReady()) {
            final Runnable fire = landedAction;
            landedAction = null;
            AndroidUtilities.runOnUIThread(fire);
        }
    }

    /** §AU walk r3: the landing's art test — the NEW track's art must have arrived
     *  (artArrived), not just any bitmap in the receiver: the slot's art pops when its
     *  decode lands (the strip's motion covers the swap on a normal transition; the
     *  deferred restore's card faded in over the old bitmap and read the pop as a flash).
     *  A thumb-first arrival fires here; the HQ upgrade crossfades in over it (the 144
     *  model). */
    private boolean landedArtReady() {
        ImageReceiver receiver = receivers[currentSlot];
        Bitmap drawn = receiver.getBitmap();
        return artArrived[currentSlot] && !placeholders[currentSlot]
                && drawn != null && !drawn.isRecycled() && receiver.hasBitmapImage();
    }

    /** §AU walk r2: whether the strip is still working toward its landing — the flight in
     *  the air, or the re-seat's await outstanding. The sheet's backstop yields while this
     *  holds and lets the landing own the restore. */
    public boolean landingPending() {
        return !springResting || pendingArrival != null || awaitingDirection != 0;
    }

    private void maybeFireLanded() {
        Runnable action = landedAction;
        if (action == null || !springResting || pendingArrival != null || awaitingDirection != 0) {
            return;
        }
        if (!landedArtReady()) {
            return;
        }
        landedAction = null;
        action.run();
    }

    private void abortDrag() {
        if (tracking || dragging) {
            tracking = false;
            dragging = false;
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            recycleVelocityTracker();
        }
    }

    private void recycleVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    /**
     * §BH advisor 006 r4: a tap is a tap — the strip goes to exact rest. The un-hide's own
     * tap carries a micro-fling (the finger's few px of travel), and the over-damped
     * spring's tail crawls for seconds before it crosses the 2 px/s rest gate — the dump
     * caught the un-hide at scroll=0.0064 / rest=false / energy=0.041 where the clean
     * un-hide read scroll=0.0 / rest=true. The lens's clear gate reads
     * |scroll - round(scroll)|, so a strip that is anything but exact-rest ignites the
     * field over the card's edges — the reader's corner-reaching glitch ("normal for a
     * sec and then popped into the glitch shape": the fade-in ran while uClear was still
     * 1, the field came up as the tap's own settle crawled). The velocity dies and the
     * spring snaps onto its target; a real drag never reaches the callers (they fire on
     * the tap detector only).
     */
    public void settleToRest() {
        if (tracking || dragging) {
            // A live gesture owns the strip — the auto-hide's timer can fire mid-drag.
            return;
        }
        abortDrag();
        velocity = 0f;
        scroll = target;
        previousScroll = target;
        springResting = true;
        energy = 0f;
        invalidate();
    }

    /**
     * The release (drag.util.ts releaseDrag + our commit): the projection, the flick bias,
     * the stale kill, the two clamps — then the release-commit fires the sheet's play at once
     * and the strip animates in parallel (the plan's timing; the fast path consumes the
     * rebind). No commit threshold: releasing past halfway commits because the projection
     * says so, never because of a distance rule (the plan's adopted divergence). A cancelled
     * gesture never commits — the strip returns to the bound track.
     */
    private void releaseDrag(float velocityPxS, boolean canceled) {
        if (canceled) {
            target = 0f;
            velocity = 0f;
            springResting = false;
            startPump();
            return;
        }
        boolean stale = moveIdle > FLICK_IDLE_MS;
        float v = stale ? 0f : -velocityPxS / getSlot();
        float s = scroll;
        float projected = s + (v * FRAME_MS) / 1000f / (1f - FRICTION);
        float nearest = Math.round(projected);
        boolean flicked = !stale && Math.abs(velocityPxS) > AndroidUtilities.dpf2(FLICK_VELOCITY_DP_S);
        float t = !flicked ? nearest
                : v > 0f ? Math.max(nearest, (float) Math.ceil(s))
                : Math.min(nearest, (float) Math.floor(s));
        // The plan's ±1-per-release guard, then the preview bound — the reference trusts its
        // unbounded data; ours clamps, so a monster fling commits exactly once.
        int round = Math.round(s);
        t = Math.max(Math.min(t, round + 1), round - 1);
        t = Math.max(Math.min(t, PREVIEW_REACH), -PREVIEW_REACH);
        target = t;
        velocity = v;
        springResting = false;
        int committed = Math.round(t);
        if (committed != 0 && delegate != null && delegate.canDrag()) {
            awaitingDirection = committed;
            performHapticFeedback(3);
            delegate.onSwipe(committed);
        }
        startPump();
    }

    /**
     * handleTap (handle-tap.util.ts): a tap on a side sliver snaps to it and commits through
     * the same release-commit path; the center tap's focus action is this phase's non-goal.
     * The hit test runs on the card's real drawn size — the peek fraction, the reference's
     * shrink term composed with our strip-wide pause term. With the peek model the at-rest
     * slivers ARE on screen (the reference's own navigation — its handle-tap exists for
     * exactly them), so a tap on an edge peek steps to that track without a drag.
     */
    private void handleTap(MotionEvent motionEvent) {
        if (awaitingDirection != 0 || delegate == null || !delegate.canDrag()) {
            return;
        }
        float dx = motionEvent.getX() - getWidth() / 2f;
        float dy = motionEvent.getY() - getHeight() / 2f;
        float shrink = 1f - SHRINK_AMOUNT * energy;
        float cardWidth = getCardWidth() * shrink * pauseScale;
        float cardHeight = cardWidth;
        float hit = Math.round(scroll + dx / getSlot());
        float hitX = (hit - scroll) * getSlot();
        if (Math.abs(dx - hitX) > cardWidth / 2f || Math.abs(dy) > cardHeight / 2f) {
            return;
        }
        int commit = (int) hit;
        if (commit == Math.round(scroll) || commit == 0) {
            // The center card's tap: the sheet's canvas reveal (the reference leaves it a
            // non-goal — nothing to preserve here but the no-op when the action is absent).
            if (commit == Math.round(scroll) && centerTapAction != null) {
                centerTapAction.run();
            }
            return;
        }
        velocity = 0f;
        target = commit;
        springResting = false;
        awaitingDirection = commit;
        performHapticFeedback(3);
        delegate.onSwipe(commit);
        startPump();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        for (int i = 0; i < SLOTS; i++) {
            receivers[i].onAttachedToWindow();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        abortDrag();
        pauseSpring.cancel();
        pumpRunning = false;
        removeCallbacks(framePump);
        awaitingDirection = 0;
        pendingArrival = null;
        leaving = false;
        leaveClock = 0f;
        lentilsOut = false;
        peekMode = false;
        for (int j = 0; j < SLOTS; j++) {
            slotHidden[j] = false;
            leaveSlot[j] = false;
        }
        AndroidUtilities.cancelRunOnUIThread(peekRehide);
        scroll = 0f;
        previousScroll = 0f;
        target = 0f;
        velocity = 0f;
        moveIdle = 0f;
        energy = 0f;
        cardAlpha = 1f;
        springResting = true;
        lastRound = 0;
        cachedNeighborPrev = null;
        cachedNeighborNext = null;
        for (int i = 0; i < SLOTS; i++) {
            receivers[i].onDetachedFromWindow();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        // The stage morph (the lyrics/queue panels) and the slide open drive this view with
        // view-level scale+translate. The lens's geometry assumes the untransformed view —
        // a transformed lensed draw refracts garbage, and the wide node's off-view slot
        // content (recorded for the melt's samples) maps ON-screen through the transform
        // (the garbled block beside the small cover the reader's screenshot caught — the
        // lensed twin of the carousel's culled neighbours, which our peek model keeps
        // inside the cull). A transformed draw is drawStageCard's: the centre card at its
        // rest rect — the same rect the strip's rest look draws it at, so the morph starts
        // continuous (the r6 "makes it the og size and snaps" pop was this gate jumping the
        // card to full bounds).
        boolean transformed = isTransformed();
        if (!transformed && wasTransformed) {
            // Back to the cover stage: the lentils enter with the arrival's own slide.
            // §AU walk r2: NOT while the hidden mode holds — a lyrics round-trip used to
            // clear the mode and re-slide the lentils in under a still-hidden card (the
            // in-then-out pair the reader read as the animation repeating); the flips are
            // the leave slide's own no-ops (the r8 rule).
            if (!lentilsOut) {
                enterLentils();
            }
        }
        wasTransformed = transformed;
        if (transformed) {
            drawStageCard(canvas);
            return;
        }
        if (lensAllowed(canvas)) {
            drawLensed(canvas);
        } else {
            drawStrip(canvas);
        }
    }

    /** Whether the sheet is presenting this view through view-level transforms (the stage
     *  morph, the slide open) — the lens and the strip's peek layout assume the rest pose. */
    private boolean isTransformed() {
        return getScaleX() != 1f || getScaleY() != 1f
                || getTranslationX() != 0f || getTranslationY() != 0f;
    }

    /**
     * The drawn centre card's rect in VIEW coordinates — the stage-relative square centred
     * in the view, the pause shrink composed (the sheet's stage morph lands THIS rect on
     * the small cover's slot, so its source must be the drawn card, not the view bounds).
     */
    public void cardRect(RectF out) {
        float card = getCardWidth() * pauseScale;
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        out.set(cx - card / 2f, cy - card / 2f, cx + card / 2f, cy + card / 2f);
    }

    /**
     * The lentils' stage-exit displacement for a slot, in VIEW coordinates: the screen-space
     * slide (the exit's progress × the outside distance) divided by the view's current
     * scale, so the lentils slide off the screen edges at the screen's own pace while the
     * card morphs under them — a view-space offset would shrink with the morph's scale and
     * the lentils would never fully leave at the landed scale.
     *
     * <p>Phase 147B folds the morph's own pull into that slide. The top-left-pivoted
     * scale+translate drags the neighbour's revealing edge inward while the exit clock is
     * still at zero — the probe's before-read: the first transformed draw answered
     * s=0.9448, clock=0, shift=0, and the next lentil's face read 103 px where the rest
     * sliver is 49 px (the reader's split-second flash). The shift now CANCELS the pull on
     * the revealing edge and rides the exit slide on top, floored at zero: in screen space
     * the edge is max(rest sliver, rest + exit), monotonic outward from its rest position,
     * so the reveal is impossible for any spring speed. D_nat is the natural edge
     * displacement with no shift — the centre pull (tx + (s−1)·restX) minus the shrink's
     * own edge retreat (−sign·(s−1)·halfD: the card narrowing moves the revealing edge
     * outward). The plan's earlier max-fold sketch (max(0, screenOut + sign·pull)) only
     * DELAYED the exit — during the clamp the pull acted unopposed, and since screenOut
     * saturates (~1070 px) below the pull's depth (~1350 px) the clamp binds even at full
     * exit; the harness rejected it and landed this form, which is the plan's own stated
     * position rule. /tmp harness: 0 inward-of-rest violations over 2,880 spring/clock
     * pairings incl. an 8-frame clock stall.
     */
    private float leaveShift(int slot) {
        // The centre card is not a lentil: the strip path (untransformed — the tap fade's
        // hide) draws it through this same formula, and its relative index 0 would take
        // sign +1 and ride the full exit rightward, snapping back to the middle when the
        // clock expires (the reader's walk r8 "slides out to the right, then shows in the
        // middle and fades out"). The card fades in place; only the side slots slide.
        if (!leaving || slotIndex[slot] == 0) {
            return 0f;
        }
        float sign = slotIndex[slot] >= 0 ? 1f : -1f;
        float s = Math.max(getScaleX(), 0.05f);
        float drawnScale = (1f - SHRINK_AMOUNT * energy) * pauseScale;
        float restX = getWidth() / 2f + slotIndex[slot] * getSlot() * stripSpacing(drawnScale);
        float halfD = getCardWidth() * drawnScale / 2f;
        // The exit's target: the morph keeps the full screen-out (its landed-pose pull-cancel
        // eats a short exit — the constants' note); the cover-stage hides take the sliver's
        // honest width — the screen's half-width (the view sits centred, inset by the
        // overhang per side) minus the slot's rest travel plus the card's drawn half is
        // exactly the distance from the sliver's inner edge to past the screen edge.
        float distance = leaveMorph
                ? (getSlot() + AndroidUtilities.displaySize.x - getWidth())
                : AndroidUtilities.displaySize.x / 2f
                        - Math.abs(slotIndex[slot]) * getSlot() * stripSpacing(drawnScale) + halfD;
        // The mirror: linger at the rest sliver, then depart, accelerating — the
        // time-reverse of the arrival's decelerating approach. Clamped at the distance.
        float p = Math.min(leaveClock, PEEK_EXIT_TOTAL_MS);
        float screenOut = Math.min(distance, distance
                * (float) Math.exp((p - PEEK_EXIT_TOTAL_MS) / PEEK_EXIT_TAU));
        // The morph's pull-cancel (Phase 147B) rides unchanged: the edge is floored at the
        // rest sliver whatever the exit's shape, monotonic outward for any spring speed.
        float natural = getTranslationX() + (s - 1f) * restX - sign * (s - 1f) * halfD;
        float outward = Math.max(0f, screenOut - sign * natural);
        return sign * outward / s;
    }

    /**
     * The transformed presentation's draw. The unhidden-morph audit (the AD addendum's bug 2)
     * lets the flight run the LENS: the stage content records into the node at REST
     * coordinates and the node draws through the lens under the sheet's transformed canvas,
     * so the lentils keep their lensed look while they slide out instead of popping to plain
     * rounded cards. The rest uniforms stay correct for everything the flight leaves
     * visible: the card's early-out (uClear pinned at 1 — the flight's scroll is static)
     * returns its node pixels unbent, drawn transformed into the same flying card the plain
     * path drew; the LEFT lentil's bend region is pivot-anchored (the morph's pivot is the
     * view's top-left, where its revealing edge rests at view x ~= 1), and the Phase 147
     * invariant keeps every visible lentil pixel at or outside its rest screen position —
     * exactly where the rest-computed bend was computed. The r6 gate's other half (the wide
     * node's off-view content mapping ON-screen) is contained by the exit: leaveShift rides
     * in the recording and the invariant guarantees the bodies never reveal (the 29,520
     * -pairing harness). Without neighbours, or when the demotion ladder refuses the lens,
     * the plain path stands byte-for-byte. One recorded assumption to re-verify on device:
     * the RenderEffect applies in the node's local space with the canvas transform applied
     * to the effected output afterwards — if the flight's bend detaches from the slivers,
     * that assumption is wrong and the fix is the plan's Design B (compose the transform
     * into the uniforms), not a revert of anything else.
     */
    private void drawStageCard(Canvas canvas) {
        if (lensAllowed(canvas) && hasPeekNeighbors()) {
            if (lens == null) {
                try {
                    lens = new LensHolder();
                } catch (Throwable t) {
                    // One refused shader demotes every glass surface for the session (the
                    // shared GlassFillDrawable flag) — the lens is never constructed again.
                    GlassFillDrawable.shaderBroken = true;
                }
            }
            if (lens != null) {
                cardRect(drawRect);
                float radiusAt = Math.max(1f, Math.min(radius, drawRect.width() / 2.0f));
                lens.drawFlight(canvas, getWidth(), getHeight(),
                        drawRect.width() / 2f, radiusAt, stageDrawer);
                return;
            }
        }
        drawStageContent(canvas);
    }

    /**
     * The stage content, plain: the centre card at its rest rect — the exact rect and radius
     * the strip's rest look draws it at, so the morph starts continuous — and the leaving
     * lentils beside it at their rest positions with their screen-space exit offsets (the
     * canvas transform maps them to the screen's own slide). The card's radius is the RAW
     * set value: the sheet's morph compensates the card fraction itself (its visualRadius
     * formula), so applying the fraction here too would double it. Serves both the
     * demoted/plain path and the flight lens's node recording — one body, so the per-slot
     * gates and any future hardening stay in one place.
     */
    private void drawStageContent(Canvas canvas) {
        cardRect(drawRect);
        float radiusAt = Math.max(1f, Math.min(radius, drawRect.width() / 2.0f));
        ImageReceiver receiver = receivers[currentSlot];
        Bitmap drawn = receiver.getBitmap();
        boolean hasArt = drawn != null && !drawn.isRecycled()
                && !placeholders[currentSlot] && receiver.hasBitmapImage();
        // The centre card wears the reveal alpha here too — the slide-open presents this
        // view through view-level transforms while the canvas holds the card hidden.
        if (!hasArt || receiver.getCurrentAlpha() < 1.0f) {
            containerPaint.setColor(containerColor);
            containerPaint.setAlpha((int) (Color.alpha(containerColor) * cardAlpha));
            canvas.drawRoundRect(drawRect, radiusAt, radiusAt, containerPaint);
            if (note != null && (placeholders[currentSlot] || !hasArt)) {
                int size = (int) (drawRect.width() * PLACEHOLDER_ICON_SHARE);
                int left = (int) (drawRect.centerX() - size / 2f);
                int top = (int) (drawRect.centerY() - size / 2f);
                note.setBounds(left, top, left + size, top + size);
                note.setAlpha((int) (255.0f * cardAlpha));
                note.draw(canvas);
            }
        }
        if (!placeholders[currentSlot]) {
            setSlotRadius(currentSlot, radiusAt);
            receiver.setImageCoords(drawRect.left, drawRect.top, drawRect.width(), drawRect.height());
            receiver.setAlpha(cardAlpha);
            receiver.draw(canvas);
        }
        // The leaving lentils: at their rest positions with the screen-space exit offsets,
        // sliding off the screen edges while the morph shrinks the card beneath them.
        // §AV: the same per-slot gate the plain strip draws through — a still-hidden slot
        // must not pop to rest here either (the morph's own exit carries only the shown
        // slots after a one-sided peek).
        if (leaving) {
            float drawnScale = (1f - SHRINK_AMOUNT * energy) * pauseScale;
            float spacing = stripSpacing(drawnScale);
            for (int j = 0; j < SLOTS; j++) {
                if (j == currentSlot || messages[j] == null
                        || Math.abs(slotIndex[j]) > PREVIEW_REACH
                        || lentilsHidden(j)) {
                    continue;
                }
                float x = getWidth() / 2.0f + slotIndex[j] * getSlot() * spacing + leaveShift(j);
                // The lentils' corners derive from the REST radius: the flight's radius field
                // carries the sheet's morph compensation, and the CARD_SIZE_FRACTION here
                // would double-derive it (the audit's stacked frame-0 pop).
                drawSlot(canvas, j, x, drawnScale, 1.0f,
                        baseRadius > 0 ? baseRadius : radius);
            }
        }
    }

    /** The demotion ladder's flip memory — the ladder engages and releases mid-session
     *  (the host's power saver follows the system battery saver; a refused shader sets the
     *  shared flag once), and a silent demotion cost a walk round: the reader's "sometimes
     *  the flick looks like the default and I don't see the lenses" (the 1.12.434 report)
     *  is this ladder engaging with no trace. One log per flip names the member, so logcat
     *  answers why. Statics: the check runs per draw — a boolean compare in the common
     *  path, the string work only on a flip. */
    private static boolean lensWasAllowed = true;
    private static String lensDemotedWhy = "";

    /** The demotion ladder, per draw: below API 33 (RuntimeShader is 33+), a software canvas
     *  (a RenderNode composite is impossible there — the KawarpField.draw lesson), the shared
     *  shaderBroken flag (one refused RuntimeShader demotes every glass surface for the
     *  session), or the host's power saving (the lens skips, the strip still pages — the
     *  Phase 65B override shape). */
    private boolean lensAllowed(Canvas canvas) {
        boolean allowed = Build.VERSION.SDK_INT >= 33
                && canvas.isHardwareAccelerated()
                && !GlassFillDrawable.shaderBroken
                && !PlayerConfig.powerSaving();
        if (allowed == lensWasAllowed) {
            return allowed;
        }
        lensWasAllowed = allowed;
        String why = allowed
                ? "re-armed (was: " + lensDemotedWhy + ")"
                : Build.VERSION.SDK_INT < 33 ? "api < 33"
                : !canvas.isHardwareAccelerated() ? "software canvas"
                : GlassFillDrawable.shaderBroken ? "shader broken (the shared flag)"
                : "host power saver";
        android.util.Log.d("[Crescendo]", "glass cover: lens " + why
                + " - the strip draws plain until it flips back");
        lensDemotedWhy = why;
        return allowed;
    }

    /** The lensed path: the strip records into the holder's RenderNode and the node draws
     *  through the AGSL lens. The uniform scale is the strip's drawn size (the energy shrink
     *  composed with the pause term) — the clear rect must match what is drawn or the lens
     *  eats the card edges. */
    private void drawLensed(Canvas canvas) {
        // The rest gate, reshaped by the peek model (the reader's CP C r3 call). Walk r1's
        // gate drew a settled strip PLAIN because — with the card filling the viewport — the
        // rim field's only subjects were the card's own rounded corners, which the field
        // bent into the corner-fill the screenshots caught. The peek model removes that
        // geometry: the card is a fraction of the view, so the field's subjects at rest are
        // the PEEKING NEIGHBOUR SLIVERS at the screen edges — "the lens starts from those",
        // the reader's words — and a settled strip with neighbours draws THROUGH the lens.
        // What the r1 requirement actually protected ("it shouldn't even draw anything when
        // the cover isn't being moved") was the resting card's own edges bending, and that
        // stays dead for a structural reason now: the clear rect covers exactly the drawn
        // card, uClear is 1 at rest, so the field is zero inside the card and crushed by
        // the feather over the first clearFeather px outside it — the centre card cannot
        // bend at rest no matter how long the lens runs. What still draws plain: a strip
        // with nothing peeking (a single track, or shuffle's null neighbours) — there the
        // lens would only bend the empty margins around the lone card, the r1 artifact's
        // last surviving shape.
        if (!dragging && springResting && energy < 0.01f && !hasPeekNeighbors()) {
            drawStrip(canvas);
            return;
        }
        if (lens == null) {
            try {
                lens = new LensHolder();
            } catch (Throwable t) {
                // One refused shader demotes every glass surface for the session (the shared
                // GlassFillDrawable flag) — the lens is never constructed again.
                GlassFillDrawable.shaderBroken = true;
            }
        }
        if (lens == null) {
            drawStrip(canvas);
            return;
        }
        lens.draw(canvas, getWidth(), getHeight(), radius, scroll,
                (1f - SHRINK_AMOUNT * energy) * pauseScale, stripDrawer);
    }

    /** The plain strip — every card full-alpha and the SAME size (the reader's CP A r2
     *  equal-size law, which survives the peek model in its own words: cards equal across
     *  each other, "not necessarily viewport-filling" — the fraction is the machine's
     *  constant, never per-slot). The pause term rides the whole strip; the energy
     *  shrink composes under it (scale = shrink·pauseScale, strip-wide — fast flicks shrink
     *  every card together and recover on settle). */
    private void drawStrip(Canvas canvas) {
        float drawnScale = (1f - SHRINK_AMOUNT * energy) * pauseScale;
        float spacing = stripSpacing(drawnScale);
        for (int j = 0; j < SLOTS; j++) {
            // Nothing draws past the previews (CP A): the empty-beyond look is the app
            // carousel's own. A null within ±1 still draws its placeholder (shuffle).
            if (messages[j] == null && Math.abs(slotIndex[j]) > PREVIEW_REACH) {
                continue;
            }
            // The persistent hidden state (hideLentils): the side slots stay off-screen
            // once the leave slide has run — they end it past the screen edge, so the
            // skip's cut is invisible; the slide itself draws while leaving. §AV: per slot.
            if (j != currentSlot && lentilsHidden(j)) {
                continue;
            }
            float x = getWidth() / 2.0f + (slotIndex[j] - scroll) * getSlot() * spacing
                    + arrivalX[j] + leaveShift(j);
            // The centre card carries the reveal alpha; the lentils stay full-alpha and
            // slide on their own clocks (the field's cardAlpha note). §AU walk r3: the
            // §AS-hidden DEPARTING card stays invisible through the flight (the mark's
            // track draws at 0 wherever it sits — centre or side — until the strip
            // re-addresses it away; the interview's law: the old song's cover stays
            // hidden, the next one rides the flight visible).
            float slotAlpha = j == currentSlot ? cardAlpha : 1.0f;
            if (hiddenDrawKey != null && messages[j] != null
                    && android.text.TextUtils.equals(PlayerArt.key(messages[j]), hiddenDrawKey)) {
                slotAlpha = 0f;
            }
            drawSlot(canvas, j, x, drawnScale, slotAlpha, radius);
        }
    }

    /**
     * The strip's spacing scale under the pause/energy shrink: the shrink scales each card
     * around its own centre, which pulls a side card's near-screen edge off the margin and
     * erases the peek (the reader's r7 "gone when paused" — at 0.94 the 32 px sliver loses
     * its 28 px to the shrink). The positions contract by exactly the amount the sizes did
     * (k = 1 − (card/2)(1−s)/slot), so the peek's visible width is independent of the scale
     * while the cards themselves still shrink — uniform across the strip, no per-slot pivots,
     * flip-safe (the law is scroll-based, not slot-identity-based).
     */
    private float stripSpacing(float drawnScale) {
        float slot = getSlot();
        // The retention factor 1.3: the positions contract at 130% of the size shrink —
        // overshooting the pure geometry compensation (1.0) — so the peek WIDENS when
        // paused (the carryover's reversal of the r11 split — "they should get bigger
        // when the song is paused") instead of holding constant (1) or shrinking
        // (0.88, the r11 value this factor reverses).
        return 1f - (getCardWidth() / 2f) * (1f - drawnScale) * PEEK_PAUSE_RETENTION / slot;
    }

    /** §AU walk r3: the §AS-hidden departing card's track key — its slot draws at 0 through
     *  the flight (centre or side), so the old song's cover stays hidden while the next one
     *  rides the strip visible. One flight's lifetime: the sheet re-marks it per bind, and
     *  the check fails naturally once the slot re-loads with another track. */
    private String hiddenDrawKey;

    /** §BH: the dump's pin read — a slot pinned 0 by a stale key reads as the lost cover
     * while every alpha says visible (the 644 session's chase). */
    public String getHiddenDrawKey() {
        return hiddenDrawKey;
    }

    /** §AU walk r3: see {@link #hiddenDrawKey}. */
    public void setHiddenDrawKey(String key) {
        hiddenDrawKey = key;
        invalidate();
    }

    /** TEMP §BH advisor 006 r3 (stripped at green): the lens's whole input state at the
     *  un-hide — the corner-reaching glitch's stale term has to be one of these. uClear is
     *  1 - min(1, |scroll - round(scroll)| / LENS_CLEAR_SETTLE); the clear rect's scale is
     *  (1 - SHRINK_AMOUNT*energy) * pauseScale. */
    public String dumpLensState() {
        StringBuilder sb = new StringBuilder(192);
        sb.append("scroll=").append(scroll).append(" target=").append(target)
                .append(" rest=").append(springResting)
                .append(" energy=").append(energy)
                .append(" pause=").append(pauseScale)
                .append(" cardAlpha=").append(cardAlpha)
                .append(" lentilsOut=").append(lentilsOut)
                .append(" peekMode=").append(peekMode)
                .append(" leaving=").append(leaving).append("/").append(leaveMorph)
                .append("@").append(leaveClock)
                .append(" drag=").append(dragging).append("/").append(awaitingDirection);
        for (int j = 0; j < SLOTS; j++) {
            sb.append(" [").append(j).append("] arr=").append(arrivalX[j])
                    .append(" hid=").append(slotHidden[j]).append("/").append(leaveSlot[j]);
        }
        sb.append(" pin=").append(hiddenDrawKey == null ? "null" : "set")
                .append(" tX=").append(getTranslationX()).append(" tY=").append(getTranslationY())
                .append(" sX=").append(getScaleX()).append(" sY=").append(getScaleY());
        return sb.toString();
    }

    /**
     * §BH advisor 006 r3: the departed hidden card's peek preview. The pin keeps its slot
     * at 0 through the song-change flight (the reader: "i dont want it to be visible
     * throughout the drag transition"); the sheet arms the strip's landed action to call
     * this — the pin lifts and, on the cover page, the slot slides in with its own arrival
     * "like the next song comes in, a few secs after the new cover lands". {@code slide}
     * is false on a side page (the peeks never show there): the state lifts alone, and the
     * flip back re-enters the lentils through {@link #enterLentilsIfCardVisible}. The
     * departed slot drawing at rest after a state-only lift is fine — the mode still holds
     * its slot off-screen until the re-entry.
     */
    public void revealDeparted(String trackKey, boolean slide) {
        if (trackKey == null) {
            return;
        }
        if (android.text.TextUtils.equals(hiddenDrawKey, trackKey)) {
            hiddenDrawKey = null;
        }
        if (slide) {
            for (int j = 0; j < SLOTS; j++) {
                if (j != currentSlot && messages[j] != null && !placeholders[j]
                        && android.text.TextUtils.equals(PlayerArt.key(messages[j]), trackKey)) {
                    slotHidden[j] = false;
                    startPeekArrival(j);
                }
            }
        }
        invalidate();
    }

    /**
     * §BH advisor 006 r3: the lentils' entry for a RESTORED VISIBLE card whose hidden mode
     * is still on — the restore landed on a side page (where the peeks never show) and the
     * flip back to the cover page calls this. The mode's own guard (a hidden card must not
     * re-slide the lentils in — the §AU walk r2 rule) reads the card's own alpha here: a
     * card still at 0 keeps the mode untouched.
     */
    public void enterLentilsIfCardVisible() {
        if (cardAlpha > 0f) {
            enterLentils();
        }
    }

    /** The plain slot draw - the reference's card at a strip x: the peek-fraction square
     *  centred in the view (the card does not fill it — the neighbours peek past it), no
     *  tilt (the reference has none), the pause/energy scale shrinking the card in place.
     *  {@code radiusBase} is the radius field the corner derives from: the strip passes
     *  {@link #radius} (the rest look), the flight's lentils pass {@link #baseRadius} — the
     *  sheet's morph compensation must not reach them (the audit's double-compensation). */
    private void drawSlot(Canvas canvas, int slot, float x, float scale, float alpha,
                          float radiusBase) {
        if (alpha <= 0.0f) {
            return;
        }
        float card = getCardWidth();
        drawRect.set(x - card / 2.0f, getHeight() / 2.0f - card / 2.0f,
                x + card / 2.0f, getHeight() / 2.0f + card / 2.0f);
        if (scale != 1.0f) {
            float inset = card * (1.0f - scale) / 2.0f;
            drawRect.inset(inset, inset);
        }
        // The corner radius rides the card's size — a fraction-sized card with the
        // full-size cover radius would read rounder than the sheet's own cover.
        float radiusAt = Math.min(radiusBase * CARD_SIZE_FRACTION * scale, drawRect.width() / 2.0f);
        // The cull spans the SCREEN, not just the view: the peek card lives past the view's
        // edge (stage-relative sizing puts it in the screen margins), the canvas draws there
        // (the sheet disables child clipping), and a view-bounds cull would erase the peek
        // entirely. The overhang is the view's own screen inset, half per side.
        float overhang = Math.max(0f, (AndroidUtilities.displaySize.x - getWidth()) / 2f);
        if (drawRect.right < -overhang || drawRect.left > getWidth() + overhang) {
            return;
        }
        ImageReceiver receiver = receivers[slot];
        // hasBitmapImage() only checks for non-null drawables - the same recycled-bitmap trap
        // CoverImage.onDraw documents; the container underneath covers the dead slot.
        boolean hasArt;
        Bitmap drawn = receiver.getBitmap();
        if (drawn == null || drawn.isRecycled()) {
            hasArt = false;
        } else {
            hasArt = !placeholders[slot] && receiver.hasBitmapImage();
        }
        if (!hasArt || receiver.getCurrentAlpha() < 1.0f) {
            containerPaint.setColor(containerColor);
            containerPaint.setAlpha((int) (Color.alpha(containerColor) * alpha));
            canvas.drawRoundRect(drawRect, radiusAt, radiusAt, containerPaint);
            if (note != null && (placeholders[slot] || !hasArt)) {
                int size = (int) (drawRect.width() * PLACEHOLDER_ICON_SHARE);
                int left = (int) (drawRect.centerX() - size / 2f);
                int top = (int) (drawRect.centerY() - size / 2f);
                note.setBounds(left, top, left + size, top + size);
                note.setAlpha((int) (255.0f * alpha));
                note.draw(canvas);
            }
        }
        if (!placeholders[slot]) {
            setSlotRadius(slot, radiusAt);
            receiver.setImageCoords(drawRect.left, drawRect.top, drawRect.width(), drawRect.height());
            receiver.setAlpha(alpha);
            receiver.draw(canvas);
        }
    }

    /** The peek's arrival check: a side slot's first art for a freshly loaded track slides
     *  in from beyond the screen edge (the reader's r6 ask — the peek must not snap in
     *  while the decode lands). The centre slot is the playing track's own (the crossfade
     *  upgrade covers it) and a drag is already motion. */
    private void maybeArrive(int slot) {
        if (artArrived[slot] || slot == currentSlot || dragging || messages[slot] == null
                || getWidth() <= 0) {
            return;
        }
        artArrived[slot] = true;
        startPeekArrival(slot);
        // §AU walk r1: the art arriving into a rested strip completes the landing.
        if (slot == currentSlot) {
            maybeFireLanded();
        }
    }

    /** The raw arrival trigger: the slot's art starts beyond the screen edge (a slot-width
     *  plus the view's screen insets, so the visible part of the slide is only the last
     *  peek-width — subtle) and eases to its peek position on the pump. */
    private void startPeekArrival(int slot) {
        float x = getWidth() / 2.0f + (slotIndex[slot] - scroll) * getSlot();
        float sign = x >= getWidth() / 2.0f ? 1f : -1f;
        arrivalX[slot] = sign * (getSlot() + AndroidUtilities.displaySize.x - getWidth());
        startPump();
    }

    private void onBitmap(int slot, Bitmap bitmap, String sourceKey) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        MessageObject target = messages[slot];
        // The palette ask rides the track key, not the slot index (Phase 151, the stuck-tint
        // report): the incoming track's decode lands in its slot BEFORE the flip shifts
        // currentSlot — the old slot-index gate dropped the current track's own landing and
        // the tint stuck on the previous song. Every landing asks (the seed caches per key,
        // so a neighbour's landing is its own bind's head start); the delivery lambda's key
        // gate is what keeps a neighbour's seed from re-tinting the sheet.
        if (target == null || listener == null) {
            return;
        }
        // The receiver-source deliveries must match the landing track's document (Phase 151,
        // the poisoned-cache report): the slot's receiver can still hold the previous track's
        // art when the callback fires at the flip, and that stale bitmap paired with the new
        // mo wrote the old song's seed under the new track's key. The "f" deliveries read the
        // track's own attachment and pass by construction.
        String seedTrackKey = PlayerArt.key(target);
        if (sourceKey != null && !"f".equals(sourceKey) && seedTrackKey != null
                && seedTrackKey.length() > 1 && !sourceKey.contains(seedTrackKey.substring(1))) {
            return;
        }
        PlayerArt.requestSeed(target, bitmap, sourceKey, fallbackSeed, seed -> {
            // The seed rides the track key, not the object identity (Phase 151, the
            // stuck-tint report): the crossfade's recycled AudioInfo swaps the bound object
            // mid-flight, and the identity check dropped the delivery — the sheet's palette
            // lagged a transition and the tint read as stuck on the previous song. The key
            // comparison keeps the moved-on guard.
            boolean forCurrent = currentMessage == target
                    || (currentMessage != null && target != null
                        && android.text.TextUtils.equals(PlayerArt.key(currentMessage), PlayerArt.key(target)));
            if (forCurrent && listener != null) {
                listener.onSeed(target, seed);
            }
        });
    }

    /** The receiver keys carry a @w·h size suffix - CoverImage.stripKey's same cut. */
    private static String stripKey(String raw) {
        if (raw == null) {
            return null;
        }
        int at = raw.indexOf('@');
        return at >= 0 ? raw.substring(0, at) : raw;
    }

    /** Whether the strip takes touches: the sheet enables it on the cover stage only. With
     *  the canvas hiding the card the morph is SKIPPED, so the strip stays parked over the
     *  stage's centre on the lyrics/queue pages — at card alpha 0 it draws nothing but its
     *  bounds ate every touch there (the reader's r11: the cover area was dead for lyric
     *  taps and scrolls, queue rows too). Refusing the DOWN hands the touch to the panel
     *  beneath. */
    private boolean touchesEnabled = true;

    public void setTouchesEnabled(boolean enabled) {
        touchesEnabled = enabled;
    }

    @Override
    public boolean onTouchEvent(MotionEvent motionEvent) {
        int action = motionEvent.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            // No drag at all without a neighbour to commit to (the app's DOWN gate
            // :1017-1019) - a single-track playlist's strip is static, as in the app.
            if (!touchesEnabled || awaitingDirection != 0 || delegate == null || !delegate.canDrag()) {
                // TEMP §BH probe (stripped at green): a cover-page tap the strip refused.
                // The side pages' by-design refusal (touches off) stays silent — it fires
                // on every lyric tap inside the parked bounds.
                if (touchesEnabled) {
                    LyricsLog.debug("BH", "TEMP glass tap refused awaiting=" + awaitingDirection
                            + " drag=" + (delegate != null && delegate.canDrag()));
                }
                return false;
            }
            tracking = true;
            dragging = false;
            downX = motionEvent.getX();
            downY = motionEvent.getY();
            // A new touch inside the re-hide's delay window cancels it — the gesture owns
            // the lentils' visibility from here (the drag-peek's per-side check may
            // re-show; §AV: the shown sides stay shown through the gesture).
            AndroidUtilities.cancelRunOnUIThread(peekRehide);
            recycleVelocityTracker();
            velocityTracker = VelocityTracker.obtain();
            velocityTracker.addMovement(motionEvent);
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (!tracking) {
                return false;
            }
            if (velocityTracker != null) {
                velocityTracker.addMovement(motionEvent);
            }
            float x = motionEvent.getX() - downX;
            float y = motionEvent.getY() - downY;
            if (!dragging && Math.abs(x) > touchSlop && Math.abs(x) > Math.abs(y)) {
                // beginDrag (drag.util.ts): the drag takes over — the spring's chase pauses
                // (the pump skips stepSpring while dragging), the velocity dies, the target
                // follows the finger, the idle accumulator resets.
                boolean promoted = false;
                if (pendingArrival != null) {
                    if (PlayerArt.isPlaying(pendingArrival)) {
                        // A drag beginning mid-flight on a LEGAL promise — the committed
                        // flick's rebind already landed and its track IS playing. Promote
                        // the bind onto the landing (the rapid-step promotion's arithmetic:
                        // scroll -= the old target, the drawn pixels do not move) instead
                        // of killing it. The old unconditional kill rested on "playback
                        // never switched", which is false here: the promise is the only
                        // thing that re-seats the strip around the played track at the
                        // settle, and killing it orphaned the machine on the stale bind —
                        // a second flick whose release didn't commit left the cover art
                        // and background on the previous track while playback moved on
                        // (the reader's 1.12.434 walk: "the art and background and
                        // everything remains on the previous. no flicker even."). The
                        // promotion also re-grounds the neighbour cache, which the refresh
                        // below asks playback-relative — with the bind lagging playback
                        // the two disagreed by one step and the drag's re-address wanted
                        // the wrong neighbours.
                        currentMessage = pendingArrival;
                        pendingArrival = null;
                        scroll -= target;
                        promoted = true;
                    } else {
                        // The promise's track never started playing (the slow or failed
                        // external switch): the promise dies — the settle must not re-seat
                        // around a track that is not playing (the CP B r3 protection, kept).
                        pendingArrival = null;
                    }
                }
                dragging = true;
                velocity = 0f;
                target = scroll;
                moveIdle = 0f;
                springResting = false;
                previousScroll = scroll;
                // No commit in flight — the one other legal live re-ask (a shuffle flip
                // since the last bind is picked up before the drag's line flips).
                refreshNeighborCache();
                if (promoted) {
                    // The bind moved onto the landing: re-address the strip around it now
                    // (the promotion's own write), so the drag's flips below address around
                    // the NEW bind with the current slot and the caches in step.
                    lastRound = Math.round(scroll);
                    address(lastRound, currentMessage);
                }
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                dragStartScroll = scroll;
                downX = motionEvent.getX();
                startPump();
            }
            if (dragging) {
                // The hidden mode's drag-peek (the reader's r10, tuned r11): the lentils come
                // back at the DRAG'S START — the touch slop is the click differentiator the
                // reader named, no extra travel on top (the 48 dp gate read as "too late").
                // The card itself stays hidden (its alpha is the reveal's, not the drag's).
                // §AV: the show is per SIDE — the neighbour the finger is addressing slides
                // in alone (a leftward finger brings the right one in, the strip's own
                // polarity), and a gesture that crosses to the other side reveals that one
                // too; slotHidden dedupes the re-entries.
                if (peekMode && lentilsOut) {
                    float peekDx = motionEvent.getX() - downX;
                    if (peekDx < -touchSlop) {
                        revealPeekSide(1);
                    } else if (peekDx > touchSlop) {
                        revealPeekSide(-1);
                    }
                }
                // The finger maps 1:1 onto the strip (drag.util.ts' updateDrag: dragging left
                // raises the scroll toward next, the carousel's own polarity) — bounded by
                // the previews' rubber (CP A), and the chase target follows the finger so
                // the spring never fights the drag.
                scroll = boundDrag(dragStartScroll - (motionEvent.getX() - downX) / getSlot());
                target = scroll;
                moveIdle = 0f;
                addressIfRoundFlipped();
                invalidate();
            }
            return true;
        }
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            return super.onTouchEvent(motionEvent);
        }
        if (!tracking) {
            return false;
        }
        tracking = false;
        if (dragging) {
            dragging = false;
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            // The hidden mode's re-hide: armed BEFORE the release decides — a commit's
            // delegate call lands the sheet's drop, whose enterLentils cancels this; a
            // release that only recenters lets it fire and the lentils slide back out.
            if (peekMode) {
                AndroidUtilities.cancelRunOnUIThread(peekRehide);
                AndroidUtilities.runOnUIThread(peekRehide, PEEK_REHIDE_DELAY_MS);
            }
            float velocity = 0.0f;
            if (velocityTracker != null) {
                velocityTracker.addMovement(motionEvent);
                velocityTracker.computeCurrentVelocity(1000);
                velocity = velocityTracker.getXVelocity();
            }
            releaseDrag(velocity, action == MotionEvent.ACTION_CANCEL);
        } else if (action == MotionEvent.ACTION_UP) {
            // A below-slop release is a tap (the reference's competing tap gesture).
            // TEMP §BH probe (stripped at green): the portrait card tap's inputs — a tap
            // that never logs here never reached the strip (the side pages' touch gate).
            LyricsLog.debug("BH", "TEMP glass tap awaiting=" + awaitingDirection
                    + " drag=" + (delegate != null && delegate.canDrag())
                    + " scroll=" + scroll + " alpha=" + cardAlpha);
            handleTap(motionEvent);
        }
        recycleVelocityTracker();
        return true;
    }

    /**
     * The lens holder (Part C) — every RecordingCanvas/RenderEffect call lives inside this
     * one gated class (the GlassFillDrawable.RenderNodeHolder rule): a device below the
     * ladder never touches the bodies, which keeps the API-29+ surface off the plain path's
     * verification. The shader is the reference's GLASS_CAROUSEL_LENS_SHADER
     * (glass-carousel.const.ts:101) ported to AGSL near-verbatim — only the input renamed
     * {@code image} → {@code img} (the createRuntimeShaderEffect binding, the
     * LiquidGlassEffect convention) and {@code uResolution} fed the view's pixel size with
     * no pixelRatio dance (the Android recording canvas is already density-scaled — the
     * plan's divergence). The uniforms follow get-lens-uniforms.util.ts; {@code strength}
     * (its lensFx focus fade) is the recorded non-goal and pins to 1.
     *
     * <p>THE Y-FLIP — the plan's named silent-wrongness trap, CLOSED by the audit (CP C
     * r4): the verbatim flips are CORRECT for Android's y-down eval space, and no sign can
     * be wrong. The flips are self-inverse ({@code sampleUV} un-flips what building
     * {@code uv} flipped), so the unrefracted path is pixel-exact whatever the orientation;
     * the refracted path computes the shift and consumes it inside the SAME flipped space
     * ({@code baseUV = uv + shift}, both in uv units), so its direction — always toward the
     * centre, the rim magnification — is orientation-independent as well. The only
     * orientation-sensitive pieces are uRotation and the tangential wave, and both are 0
     * (uRimTangential is disabled in the reference itself). Device-confirmed: the melt's
     * curl bleeds card content outward past the card edges (the inward sample direction
     * reading correctly) in the reader's r3 screenshots.
     *
     * <p>Per moving frame the node re-records and the uniforms re-push, recreating the
     * RenderEffect — the Phase 121 morph's accepted cost class. The pushes dedupe on the
     * movers (uClear, the scale in uClearSize/uClearRadius): at rest nothing changes, and
     * the pump has stopped anyway. The node spans the strip's full travel (±2.5 cover
     * widths) — a view-sized node clipped the recorded slots at the cover box, so the melt
     * never reached the screen edge (the reader's CP C r2 finding); the shader's geometry
     * stays in view space through the uViewOffset/uViewSize/uNodeSize triple.
     */
    private static final class LensHolder {
        /**
         * GLASS_CAROUSEL_LENS.sizeX/sizeY (glass-carousel.const.ts:87-88) — the reference's
         * values, kept. uSize.x = sizeX·aspect·0.5 while the field's own x coordinate
         * multiplies by the same aspect, so the two cancel: the field's length at the
         * stage's left/right edge is 1/sizeX (0.671) and at the top/bottom edge 1/sizeY
         * (0.351) on ANY stage shape — these are stage-fraction constants, and the
         * reference's narrow-portrait tuning transfers to our square stage unchanged (the
         * audit's aspect-cancel law, CP C r4, harness-verified in /tmp/p138audit).
         */
        static final float LENS_SIZE_X = 1.49f;
        static final float LENS_SIZE_Y = 2.85f;
        /**
         * GLASS_CAROUSEL_LENS.rimStart — the reference's 0.49, RESTORED by the audit (CP C
         * r4) after walk r1 had tuned it to 0.35 on a wrong reading. The field turns on at
         * rimStart·sizeX/2 of the half-width from the centre (the aspect cancels, see the
         * sizes above): 0.49 puts that at 36.5% — the bend starts 13.5% of the half-width
         * from the screen edge, the reference's own onset — while 0.35 widened the band to
         * 24%, the "lens starts too far from the edge" the reader reported in r3. Walk r1's
         * geometry argument had read the reference's edge length as 1.46 by dividing the
         * raw offset by uSize.x WITHOUT the aspect factor; 0.35 was also masking the
         * r1-era node clipping that r2's wide node fixed properly.
         */
        static final float LENS_RIM_START = 0.49f;
        static final float LENS_MAGNIFY = 0.45f;
        static final float LENS_RIM_FREQ1 = 2f;
        static final float LENS_RIM_FREQ2 = 2f;
        static final float LENS_DISPERSION = 0.1f;
        static final float LENS_CLEAR_SETTLE = 0.5f;
        static final float LENS_CLEAR_INSET = 0.9f;
        static final float LENS_CLEAR_FEATHER = 28f;
        /**
         * The lens displacement's REST FLOOR — the shiftScale ramp's low end
         * (mix(uRestShift, 1.0, 1 - uClear²)): at rest (uClear = 1) the radial shift runs
         * at this fraction of full strength and ramps to 1.0 as the drag deepens, so the
         * mid-drag melt keeps the approved full-strength look while the lentils stay ALIVE
         * at rest. 0.15 (the r11 base) damped the rest look to near-nothing — the raw
         * sliver drew flat and full-height, and the carryover's fixes 1/3/4 all trace
         * here: the reference has NO rest damping at all (get-lens-uniforms feeds
         * shift = -offset·magnify·field directly), and its fat smeared blobs are the
         * sliver magnified by the live lens. 0.5 keeps the bezel reach
         * (offset·0.45·field·S ≈ 39 px) inside the 48 px sliver at 0.85 — no gap-band
         * overshoot, no r10 white.
         */
        static final float LENS_REST_SHIFT = 0.5f;
        // THE REST WINDOW, RETIRED before it ever landed as a constant — the 1.12.432
        // walk ("it has bumps on the top and bottom and goes in in the middle"): a
        // plateau window multiplied into the field produces the INVERSE of the lenticular
        // silhouette, structurally. The raw field grows monotonically with |uv.y| along
        // the bezel column (the ring), so field·window peaks at the window's shoulder,
        // not its centre — the bend bulges just above/below mid (the bumps) while at mid
        // the 39 px reach skips past the sliver's inner edge into the transparent gap
        // (the pinch); wherever the product dies the shader's early-out returns the RAW
        // pixel, so the plain full-height sliver returns at the ends. A tapered shape
        // needs the bend to fade toward the output's ENDS — the honest mechanism is an
        // output-side alpha envelope on the refracted sliver (fade the blob to
        // transparent at its top/bottom, not to the raw pixel), which is shader surgery
        // on every return path; proposed as the follow-up single change, not stacked
        // into this round (one variable per walk, the r7-r12 lesson).
        // THE SHIFT'S SIGN — CLOSED as a device truth: the inward `-offset` (the SKSL's
        // literal) is the approved direction, and the outward `+offset` is REJECTED on
        // the record twice — r8 ("the direction of the lens is completely off") and the
        // 1.12.431 walk ("you reversed the lens direction again. its like were back to
        // the broken version the last session just fixed"). The r8 verdict had been
        // discounted as a polluted-stage artifact (the r9 ring re-ignition was live
        // then); 1.12.431 re-walked it on the CLEAN stage with the wide sliver and the
        // moderate rest floor and the reader read it broken all the same — the outward
        // melt/rest direction is wrong to the reader's eyes, not a stage bug. The r10
        // "pretty much exactly the same" was the 16 px sliver hiding the difference.
        // The reference's shader is outward-emergent (its taper rides the content push
        // past the sliver card's ends — the harness puts the inward span at 103-111% of
        // the card height at ANY S), so the carryover's lenticular SHAPE is drawn here
        // with an explicit vertical window on the rest field instead of the sign: same
        // silhouette, the approved direction, the melt untouched. The r9 node-box y
        // stage stays (the field dies at the node's edges).
        /**
         * The node's vertical margin beyond the view, as a fraction of the height — the CP C
         * r3 finding's fix (the horizontal twin of walk r2's ±2.5-widths span). The lens
         * pulls card content past the cards' top/bottom edges (the melt's curl) and the
         * output needs somewhere to render: the reference's lens layer is its whole stage —
         * its empty bands above/below the cards give the curl that room, while a view-height
         * node cut the curl in a hard horizontal line. The fraction is the bend's real
         * reach, derived and harness-checked: an output point eps above the edge shows
         * unclamped card content while the inward shift (offset.y·uMagnify·field) stays
         * ahead of the overshoot — true up to eps ≈ 0.15 of the height, failing at 0.17.
         * Tuned on device like the rest of the lens constants.
         */
        static final float VERTICAL_EXTEND = 0.15f;

        static final String AGSL = String.join("\n",
                "uniform shader img;",
                "uniform float2 uViewSize;",
                "uniform float2 uViewOffset;",
                "uniform float2 uNodeSize;",
                "uniform float2 uCenter;",
                "uniform float2 uSize;",
                "uniform float uAspect;",
                "uniform float uRotation;",
                "uniform float uRimStart;",
                "uniform float uMagnify;",
                "uniform float uRimTangential;",
                "uniform float uRimFreq1;",
                "uniform float uRimFreq2;",
                "uniform float uDispersion;",
                "uniform float2 uClearCenter;",
                "uniform float2 uClearSize;",
                "uniform float uClear;",
                "uniform float uClearRadius;",
                "uniform float uClearFeather;",
                "uniform float uRestShift;",
                "",
                "const int SAMPLES = 12;",
                "",
                "float gauss(float x, float width) {",
                "  float v = x / width;",
                "  return exp(-v * v);",
                "}",
                "float4 sampleUV(float2 uv) {",
                "  float2 clamped = clamp(uv, float2(0.0), float2(1.0));",
                "  float2 local = float2(clamped.x, 1.0 - clamped.y) * uViewSize + uViewOffset;",
                "  local = clamp(local, float2(0.0), uNodeSize);",
                "  return float4(img.eval(local));",
                "}",
                "half4 main(float2 xy) {",
                "  float2 uv = float2((xy.x - uViewOffset.x) / uViewSize.x, 1.0 - (xy.y - uViewOffset.y) / uViewSize.y);",
                "  float2 clearOffset = abs(float2((uv.x - uClearCenter.x) * uAspect, uv.y - uClearCenter.y)) - uClearSize + uClearRadius;",
                "  float clearDistance = length(max(clearOffset, float2(0.0))) + min(max(clearOffset.x, clearOffset.y), 0.0) - uClearRadius;",
                "  if (uClear >= 1.0 && clearDistance <= 0.0) {",
                "    return img.eval(xy);",
                "  }",
                "",
                "  float2 offset = uv - uCenter;",
                "  float2 p = float2(offset.x * uAspect, offset.y);",
                "  float ca = cos(uRotation);",
                "  float sa = sin(uRotation);",
                "  p = float2x2(ca, -sa, sa, ca) * p;",
                "  float field = smoothstep(uRimStart, 1.0, length(p / uSize));",
                "  field *= mix(1.0, smoothstep(0.0, uClearFeather, clearDistance), uClear);",
                "  if (field <= 0.0) {",
                "    return img.eval(xy);",
                "  }",
                "  float2 radialDir = normalize(offset + 1e-6);",
                "  float2 tangentDir = float2(-radialDir.y, radialDir.x);",
                "  float angle = atan(p.y, p.x);",
                "  float fluidWave = sin(angle * uRimFreq1) * 0.55 + sin(angle * uRimFreq2) * 0.25;",
                "  float rScreen = (uSize.x + uSize.y) * 0.5;",
                "  float shiftScale = mix(uRestShift, 1.0, 1.0 - uClear * uClear);",
                "  float2 shift = -offset * uMagnify * field * shiftScale + tangentDir * fluidWave * field * field * rScreen * uRimTangential;",
                "  if (dot(shift, shift) < 1e-10) {",
                "    return img.eval(xy);",
                "  }",
                "  float2 baseUV = uv + shift;",
                "  float2 spread = shift * uDispersion;",
                "  float jitter = fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715))));",
                "  float4 color = float4(0.0);",
                "  float4 weight = float4(0.0);",
                "  for (int i = 0; i < SAMPLES; i++) {",
                "    float t = (float(i) + jitter) / float(SAMPLES);",
                "    float3 rgb = float3(gauss(t, 0.38), gauss(t - 0.5, 0.38), gauss(t - 1.0, 0.38));",
                "    float4 w = float4(rgb, (rgb.x + rgb.y + rgb.z) / 3.0);",
                "    color += sampleUV(baseUV + spread * (t - 0.5)) * w;",
                "    weight += w;",
                "  }",
                "  return half4(color / max(weight, float4(0.001)));",
                "}");

        final RenderNode node = new RenderNode("coverStrip");
        final RuntimeShader shader;
        RenderEffect effect;
        int width;
        int height;
        float clear;
        /** The push's clear-rect memory (§BH advisor 006 r5): both join the dedupe — a
         *  radius change with everything else standing still must re-push, or the shader
         *  keeps a stale arc and the field eats the drawn card's corners. */
        float clearHalf;
        float clearRadius;
        float scale;
        boolean pushed;
        /** The push's mode memory: a strip push and a flight push must never dedupe against
         *  each other (their values coincide at the flight's first frame — clear 1, the
         *  pause-scale card — and the skip would draw the flight with the rest's uniforms). */
        boolean flightMode;
        float flightRadius;
        /** The last record's extents (the push needs them; the record computes them). */
        float lastExtent;
        float lastVExtent;

        /** Throws when the driver refuses the shader — the caller catches once, sets the
         *  shared shaderBroken and demotes for the session (the LiquidGlassEffect rule). */
        LensHolder() {
            shader = new RuntimeShader(AGSL);
        }

        /**
         * The node's box and the recording, shared by the strip's draw and the flight's:
         * the node spans the strip's full travel (the reader's CP C r2 finding: a view-sized
         * node CLIPS the recorded slots at the cover box — the incoming card's body travels
         * deep off-screen, so the melt never touched the screen edge and the covers stopped
         * at the box; the plain path never clipped because the sheet disables child
         * clipping) AND the melt's vertical curl reach (the CP C r3 twin: the lens pulls
         * card content past the cards' top/bottom edges, and a view-height node cut that
         * curl in a hard horizontal line — the reference's lens layer is its whole stage,
         * whose empty bands give the curl the room). Both extents are symmetric around the
         * view's centre, so the shader's geometry (everything centred at 0.5) keeps working;
         * the view's origin inside the node is the uViewOffset uniform, and the y-flips stay
         * verbatim (their verdict is recorded in the class javadoc).
         */
        private void record(int width, int height, StripDrawer drawer) {
            float extent = width * 2.5f;
            float vExtent = height * VERTICAL_EXTEND;
            node.setPosition((int) (width / 2f - extent), (int) -vExtent,
                    (int) (width / 2f + extent), (int) (height + vExtent));
            Canvas recording = node.beginRecording();
            // The recording canvas's origin is the NODE's top-left (the position's left =
            // view-x -2w, its top = view-y -vExtent), while the slots draw in VIEW
            // coordinates - without this translation the whole strip records offset by the
            // node's margin and renders shifted (the horizontal half was the CP C r2
            // "dragging makes the cover invisible" report).
            recording.translate(extent - width / 2f, vExtent);
            drawer.draw(recording);
            node.endRecording();
            lastExtent = extent;
            lastVExtent = vExtent;
        }

        /** The uniform movers' dedupe thresholds: uClear at a thousandth of the fade, the
         *  scale at half a thousandth (≈1 px of a 500 px cover). */
        void draw(Canvas canvas, int width, int height, float radius, float scroll,
                  float scale, StripDrawer drawer) {
            record(width, height, drawer);
            push(width, height, lastExtent, lastVExtent, radius, scroll, scale);
            canvas.drawRenderNode(node);
        }

        /**
         * The flight's draw (the unhidden-morph audit's Design A): the stage content records
         * at REST coordinates — the same box and translation the strip's recording uses —
         * and the node draws through the lens under the sheet's transformed canvas. The
         * uniforms keep the REST geometry (the derivation lives on drawStageCard); the clear
         * rect comes from the RECORDED card — its rect half and its RAW radiusAt, because
         * the flight's radius field carries the sheet's morph compensation and the strip's
         * CARD_SIZE_FRACTION formula would double-derive it — and uClear pins at 1: the
         * flight's scroll is static, and a mid-fling entry must not melt the flying card.
         */
        void drawFlight(Canvas canvas, int width, int height, float cardHalf, float cardRadius,
                        StripDrawer drawer) {
            record(width, height, drawer);
            pushFlight(width, height, lastExtent, lastVExtent, cardHalf, cardRadius);
            canvas.drawRenderNode(node);
        }

        interface StripDrawer {
            void draw(Canvas canvas);
        }

        private void push(int width, int height, float extent, float vExtent, float radius, float scroll, float scale) {
            // The rest look's clear rect: the drawn card — the stage-relative peek square,
            // the energy shrink composed with the pause term — or the lens eats the card
            // edges (the clear rect is what keeps the centre card crisp while the field
            // bends everything outside it).
            float clearHalf = AndroidUtilities.displaySize.x * CARD_SIZE_FRACTION * scale / 2f;
            push(width, height, extent, vExtent,
                    1f - Math.min(1f, Math.abs(scroll - Math.round(scroll)) / LENS_CLEAR_SETTLE),
                    clearHalf, Math.max(0f, radius * CARD_SIZE_FRACTION * scale),
                    false, scale, 0f);
        }

        /** The flight's push: uClear pinned at 1 (the flight's scroll is static; a mid-fling
         *  entry must not melt the flying card), the clear rect from the RECORDED card — its
         *  rect half and its RAW radiusAt, the flight's radius field being the sheet's morph
         *  compensation (see drawFlight). The per-frame radius is the only mover; the mode
         *  flag forces a rebuild whenever the other path ran last (the shared dedupe state
         *  would otherwise skip the first frame — the values coincide at f=0). */
        private void pushFlight(int width, int height, float extent, float vExtent,
                                float cardHalf, float cardRadius) {
            float cardWidth = AndroidUtilities.displaySize.x * CARD_SIZE_FRACTION;
            push(width, height, extent, vExtent, 1f, cardHalf, cardRadius, true,
                    cardHalf * 2f / cardWidth, cardRadius);
        }

        private void push(int width, int height, float extent, float vExtent, float clear,
                          float clearHalf, float clearRadius, boolean flight, float scale,
                          float flightKey) {
            if (pushed && flight == flightMode
                    && width == this.width && height == this.height
                    && Math.abs(clear - this.clear) < 0.001f
                    && Math.abs(scale - this.scale) < 0.0005f
                    && Math.abs(clearHalf - this.clearHalf) < 0.5f
                    // §BH advisor 006 r5 (the audit's finding): the drawn card's radius can
                    // change while every other dedupe key stands still (the machine's radius
                    // field coming home after a flight), and a skipped push then left the
                    // shader's clear arc at the stale radius — the SDF no longer matched the
                    // drawn card, the field ignited over its corners and the crests ran for
                    // the screen edges until a drag moved clear/scale. The clear rect's half
                    // joins the same guard.
                    && Math.abs(clearRadius - this.clearRadius) < 0.5f
                    && (!flight || Math.abs(flightKey - flightRadius) < 0.5f)) {
                return;
            }
            this.width = width;
            this.height = height;
            this.clear = clear;
            this.clearHalf = clearHalf;
            this.clearRadius = clearRadius;
            this.scale = scale;
            this.flightMode = flight;
            this.flightRadius = flightKey;
            try {
                // The shader's stage is the NODE's full box: x spans the screen (centred on
                // the view — the reference's uResolution is its whole stage and its peek
                // refracts at the stage edge; our stage-relative peek lives past the view's
                // bounds in the screen margins), y spans the node's whole height (the view
                // plus its curl margins). The r8 rest smears came from the y stage ending at
                // the view's edges: the field is a RING, and past uv.y 1 it re-ignites
                // (length grows with |offset.y|), bending the node's curl margins and pulling
                // the card's white edge content up into the header and down into the title.
                // The reference never sees this — its stage clips at its edges, where its
                // field already sits dark (1/sizeY = 0.351 < rimStart). With the y stage
                // covering the node, the field dies at the node's edges the same way: the
                // card occupies the stage's middle (0.77 of its height at the 0.15 curl
                // margin — the reference's card-in-stage proportion), the corner crests stay,
                // and the melt's card-face behaviour is unchanged (the aspect-cancel law
                // keeps the x onset on the screen edges: the length there is 1/sizeX on any
                // stage shape).
                float screenW = AndroidUtilities.displaySize.x;
                float stageInset = Math.max(0f, (screenW - width) / 2f);
                float nodeH = height + vExtent * 2f;
                float aspect = screenW / nodeH;
                // GLASS_CAROUSEL_LENS.clearInset is 0.9 in the reference's LOGICAL px (React
                // px — its getLensUniforms divides by metrics.height, the worklet's UI-px
                // stage); fed raw it was device px here — nearly nothing at this height. dp
                // is the same physical intent (the clear rect a hairline smaller than the
                // drawn card, so the card's own edge AA never enters the field).
                float inset = AndroidUtilities.dpf2(LENS_CLEAR_INSET) / nodeH;
                float viewOffsetX = extent - width / 2f;
                shader.setFloatUniform("uViewSize", screenW, nodeH);
                shader.setFloatUniform("uViewOffset", viewOffsetX - stageInset, 0f);
                shader.setFloatUniform("uNodeSize", extent * 2f, nodeH);
                shader.setFloatUniform("uCenter", 0.5f, 0.5f);
                shader.setFloatUniform("uSize", LENS_SIZE_X * aspect * 0.5f, LENS_SIZE_Y * 0.5f);
                shader.setFloatUniform("uAspect", aspect);
                shader.setFloatUniform("uRotation", 0f);
                shader.setFloatUniform("uRimStart", LENS_RIM_START);
                // strength = 1: its source (lensFx) is the focus fade, and the focus mode is
                // the plan's recorded non-goal.
                shader.setFloatUniform("uMagnify", LENS_MAGNIFY);
                shader.setFloatUniform("uRimTangential", 0f);
                shader.setFloatUniform("uRimFreq1", LENS_RIM_FREQ1);
                shader.setFloatUniform("uRimFreq2", LENS_RIM_FREQ2);
                shader.setFloatUniform("uDispersion", LENS_DISPERSION);
                shader.setFloatUniform("uClearCenter", 0.5f, 0.5f);
                // The clear rect is the DRAWN card — the rest look's stage-relative peek
                // square, or the flight's recorded card (see pushFlight) — or the lens eats
                // the card edges (the clear rect is what keeps the centre card crisp while
                // the field bends everything outside it).
                shader.setFloatUniform("uClearSize",
                        clearHalf / nodeH - inset,
                        clearHalf / nodeH - inset);
                shader.setFloatUniform("uClear", clear);
                shader.setFloatUniform("uClearRadius",
                        Math.max(0f, clearRadius / nodeH - inset));
                // The clear rect's feather is the same UNITS TRAP the r4 audit caught for
                // clearInset — fed raw it was device px (28 of ~1600 = 1.75% of the stage
                // height, half the reference's 28-logical-px proportion), and at the 0.5
                // rest floor the corner crest just outside the card's rounded corners
                // pulled the neighbour's content around the arc — the blue crescents the
                // reader's 1.12.433 walk caught "on the sides of the cover". dp restores
                // the reference's proportion (28 dp = 77 px, the ramp wide enough that the
                // crest's samples die before the arc) without touching the bezel blobs,
                // which sit hundreds of px out where the ramp has long saturated.
                shader.setFloatUniform("uClearFeather",
                        AndroidUtilities.dpf2(LENS_CLEAR_FEATHER) / nodeH);
                shader.setFloatUniform("uRestShift", LENS_REST_SHIFT);
                effect = RenderEffect.createRuntimeShaderEffect(shader, "img");
                node.setRenderEffect(effect);
                pushed = true;
            } catch (Throwable t) {
                // A refused uniform (a name mismatch, a driver-side rejection) must never
                // take the sheet down mid-draw: demote for the session; the node keeps
                // rendering this frame plain (the effect slot holds its last value, null on
                // the first push = no effect).
                GlassFillDrawable.shaderBroken = true;
            }
        }
    }
}
