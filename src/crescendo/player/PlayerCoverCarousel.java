package crescendo.player;

import android.graphics.Bitmap;
import android.graphics.Camera;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;

import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;

/**
 * The 13.1.1 app's cover carousel (Phase 116 Part B) — {@code player/ui/PlayerCoverView.java}
 * ported as the second cover machine, picked per the Style setting while ours-mode keeps
 * {@link CoverImage}. Three {@link ImageReceiver} slots (current, neighbour, outgoing) page the
 * covers: the drag follows the finger 1:1 with the neighbour sliding in from the side, a commit
 * past 0.3·page (or a 600 dp/s fling) springs the new art in on the 0.8/380 page spring, the
 * prev/next buttons run the same direction-aware transition through {@link #setCover}, a fast
 * fling tilts the pages in 3D, and the pause shrink runs 1.0 ↔ 0.94 on its own 0.8/380 spring.
 *
 * Ported from the decompile line-by-line at 1.12.252, with the machinery the sheet cannot
 * reach dropped and each drop named here:
 * <ul>
 * <li>the Spotify-canvas layers ({@code canvasAmounts/canvasTargets/thumbRect/canvasPageWidth},
 * the 250 ms morph) and the motion-cover receivers — the app's video-cover features we do not
 * have; the page width is the constant cover + 24 dp gap;</li>
 * <li>the compact/hidden crossfade swap ({@code swapSpring/swapShift/crossfade}) — unreachable
 * here: it only runs when the app's compact or hidden progress passes 0.5, and our cover has
 * neither state, so every animated switch takes the page branch;</li>
 * <li>the full-screen layer shape — the app's view spans the sheet and draws the cover rect
 * inside itself; ours is the cover-sized view with the pages flying outside its bounds (the
 * parent's clipChildren is off by the sheet), which is coordinate-identical;</li>
 * <li>{@code Delegate.onPageMoved} (the app's rhythm-background offset) and
 * {@code notifyCurrentLoaded}/onCoverLoaded (the app's CoverColorsWait) — no rhythm background,
 * and the palette seed flows through {@link PlayerArt#requestSeed} below instead.</li>
 * </ul>
 *
 * The slots pop their art when it lands (no crossfade pair) — the app's own receivers carry no
 * crossfade either, the page motion covers the swap, and the palette seed rides each current
 * delivery through the same {@link CoverImage.Listener} contract ours-mode uses, so colours,
 * the Phase 108 re-tint glide and the background follow whatever the carousel shows.
 */
public class PlayerCoverCarousel extends android.view.View {

    public interface Delegate {
        /** The committed swipe: +1 next, -1 previous — the sheet plays and rebinds. */
        void onSwipe(int direction);

        /** Whether a neighbour page may load and the drag may commit (the app's canDrag). */
        boolean canDrag();

        /** The track whose art the neighbour slot loads for a drag in this direction. */
        MessageObject getNeighbor(int direction);
    }

    /** Slot count - current, neighbour, outgoing (PlayerCoverView.java:116). */
    private static final int SLOTS = 3;
    /** The drag's rubber-band ceiling, dp (PlayerCoverView.java:782) - the no-neighbour path. */
    private static final float RUBBER_DP = 56.0f;
    /** The rubber-band's resistance (PlayerCoverView.java:783). */
    private static final float RUBBER_RESIST = 0.55f;
    /** Side pages at scale 0.86 / alpha 0.55 (PlayerCoverView.java:920). */
    private static final float SIDE_SCALE = 0.86f;
    private static final float SIDE_ALPHA = 0.55f;
    /** Commit past 0.3·page or a 600 dp/s fling (PlayerCoverView.java:823-824). */
    private static final float COMMIT_PAGE_SHARE = 0.3f;
    private static final float FLING_DP_S = 600.0f;
    /** The gap between pages: page = cover width + 24 dp (PlayerCoverView.java:567). */
    private static final float PAGE_GAP_DP = 24.0f;
    /** The fling tilt: clamp(velocity/2400dp, ±1)·10° (PlayerCoverView.java:284). */
    private static final float TILT_VELOCITY_DP_S = 2400.0f;
    private static final float TILT_MAX_DEG = 10.0f;
    /** The tilt camera's z: -max(8, width·4/72) (PlayerCoverView.java:954). */
    private static final float CAMERA_Z_MIN = 8.0f;
    private static final float CAMERA_Z_WIDTH_SHARE = 4.0f / 72.0f;
    /** The pause-shrink's rest (PlayerCoverView.java:463) - ours-mode uses 0.92/450 ms. */
    private static final float PAUSE_SCALE = 0.94f;
    /** The placeholder glyph's size, a share of the cover's width (PlayerCoverView.java:972). */
    private static final float PLACEHOLDER_ICON_SHARE = 0.3f;
    /** Spring constants, each commented at its construction site below. */
    private static final float PAGE_DAMPING = 0.8f;
    private static final float PAGE_STIFFNESS = 380.0f;

    private final ImageReceiver[] receivers = new ImageReceiver[SLOTS];
    private final MessageObject[] messages = new MessageObject[SLOTS];
    private final boolean[] placeholders = new boolean[SLOTS];
    private final int[] radii = new int[SLOTS];
    private final float[] slotScales = new float[SLOTS];
    private final Paint containerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF drawRect = new RectF();
    private final Camera camera = new Camera();
    private final Matrix tiltMatrix = new Matrix();
    private final PlayerIcon note;
    private final int touchSlop;
    private final SpringAnimation offsetSpring;
    private final SpringAnimation pauseSpring;
    private final SpringAnimation tiltSpring;
    private final Runnable settleTilt;

    private Delegate delegate;
    /** The center-card tap's action, set by the sheet (§O build B's tap fade) — a below-slop
     * release that never became a drag. A no-op while the sheet's gates fail. */
    public Runnable centerTapAction;
    private int fallbackSeed;
    private CoverImage.Listener listener;

    private int current;
    private int neighbor = -1;
    private int neighborDirection;
    private int outgoing = -1;
    private int outgoingDirection;
    private int awaitingDirection;
    private float offset;
    private float offsetVelocity;
    private float pauseScale = 1.0f;
    private float swipeTilt;
    private float radius;
    private int containerColor;
    private boolean playing = true;
    private boolean tracking;
    private boolean dragging;
    private float downX;
    private float downY;
    private float dragStartOffset;
    private VelocityTracker velocityTracker;

    public PlayerCoverCarousel(android.content.Context context, int noteSizeDp) {
        super(context);
        note = PlayerIcon.stroke(PlayerIcon.NOTE, noteSizeDp);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        for (int i = 0; i < SLOTS; i++) {
            final int slot = i;
            receivers[i] = new ImageReceiver(this);
            receivers[i].setDelegate(new ImageReceiver.ImageReceiverDelegate() {
                @Override
                public void didSetImage(ImageReceiver imageReceiver, boolean set, boolean thumb, boolean memCache) {
                    if (set && slot == current) {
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
                    if (drawable instanceof android.graphics.drawable.BitmapDrawable) {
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
            slotScales[i] = 1.0f;
        }
        // The page spring (PlayerCoverView.java:166-181): 0.8/380, visible change 0.5 px. The
        // app's update listener carries a canvas-morph overshoot guard we have no canvas for.
        SpringAnimation page = new SpringAnimation(new FloatValueHolder(0.0f));
        offsetSpring = page;
        page.setMinimumVisibleChange(0.5f);
        page.setSpring(new SpringForce(0.0f).setDampingRatio(PAGE_DAMPING).setStiffness(PAGE_STIFFNESS));
        page.addUpdateListener((animation, value, velocity) -> {
            offset = value;
            offsetVelocity = velocity;
            setSwipeTiltVelocity(velocity);
            invalidate();
        });
        page.addEndListener((animation, canceled, value, velocity) -> {
            if (canceled) {
                return;
            }
            setSwipeTiltVelocity(0.0f);
            onOffsetSettled();
        });
        // The pause spring (PlayerCoverView.java:195): 0.8/380, visible change 5e-4.
        pauseSpring = new SpringAnimation(new FloatValueHolder(1.0f));
        pauseSpring.setMinimumVisibleChange(0.0005f);
        pauseSpring.setSpring(new SpringForce(1.0f).setDampingRatio(PAGE_DAMPING).setStiffness(PAGE_STIFFNESS));
        pauseSpring.addUpdateListener((animation, value, velocity) -> {
            pauseScale = value;
            invalidate();
        });
        // The tilt spring (PlayerCoverView.java:201): 0.45/260 - deliberately bouncier than the
        // page family - visible change 0.02.
        tiltSpring = new SpringAnimation(new FloatValueHolder(0.0f));
        tiltSpring.setMinimumVisibleChange(0.02f);
        tiltSpring.setSpring(new SpringForce(0.0f).setDampingRatio(0.45f).setStiffness(260.0f));
        tiltSpring.addUpdateListener((animation, value, velocity) -> {
            swipeTilt = value;
            invalidate();
        });
        // The drag's tilt settles 60 ms after the finger stops moving (PlayerCoverView.java:1055-1056).
        settleTilt = this::settleTiltToZero;
    }

    private void settleTiltToZero() {
        setSwipeTiltVelocity(0.0f);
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
        invalidate();
    }

    /** The morph's radius read (the sheet's morph block); kept in step by setCoverRadius. */
    public float getRadius() {
        return radius;
    }

    public void setColors(int background, int foreground) {
        containerColor = background;
        note.setColor(foreground);
        invalidate();
    }

    public MessageObject getMessageObject() {
        return messages[current];
    }

    /** The current slot's receiver, for the sheet's open/close morph bitmap read. */
    public ImageReceiver getImageReceiver() {
        return receivers[current];
    }

    public boolean hasBitmap() {
        return !placeholders[current] && receivers[current].hasBitmapImage();
    }

    /** The current slot's live bitmap for the morph - null when dead or absent. */
    public Bitmap getCurrentBitmap() {
        try {
            Bitmap bitmap = receivers[current].getBitmap();
            return bitmap == null || bitmap.isRecycled() ? null : bitmap;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The pause-shrink (PlayerCoverView.setPlaying :460-474): 1.0 ↔ 0.94 on the pause spring.
     * Ours-mode shrinks the view itself at 0.92/450 ms; the carousel draws its scale inside
     * {@link #drawLayer}, so each mode keeps its own pair and the sheet routes per machine.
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

    /**
     * The track switch (PlayerCoverView.setCover :658-727), the sheet's bind in app-mode. The
     * committed swipe's fast path runs first: a pending direction with the neighbour already
     * loaded promotes the neighbour slot to current, demotes the old slot to outgoing, and the
     * +page offset jump hands the running spring a seamless continue - the incoming page IS the
     * new art before the transition runs, which is why the stale-art flash cannot exist here.
     * Our refresh handlers rebind the current track unconditionally (CoverImage's dedupe
     * shape), so a same-object bind re-requests the slot in place instead of transitioning -
     * the app guards the same case in its bindMessage.
     */
    public void setCover(MessageObject messageObject, boolean animate, int direction) {
        int pending = awaitingDirection;
        if (pending != 0 && neighbor >= 0 && neighborDirection == pending) {
            awaitingDirection = 0;
            offsetSpring.cancel();
            releaseSlot(outgoing);
            outgoing = current;
            outgoingDirection = pending;
            int taken = neighbor;
            current = taken;
            neighbor = -1;
            // The landing art upgrade (the glass machine's 1.12.401 fix, the reader's
            // apply-it-to-both call): the neighbour slot loaded while its track was NOT the
            // playing track, so the isPlaying gate froze a local file on the low-res thumb,
            // and the promote's identity keep would carry it into the landed cover. When
            // the embedded art answers for the now-playing track, the promoted slot re-runs
            // the pipeline; the upgrade crossfades over the old art (CoverImage's own
            // static-thumb idiom) instead of popping.
            if (messages[taken] != messageObject || PlayerArt.fileCover(messageObject) != null) {
                Bitmap old = null;
                try {
                    old = receivers[taken].getBitmap();
                } catch (Throwable ignored) {
                }
                if (old != null && !old.isRecycled()) {
                    try {
                        receivers[taken].startCrossfadeFromStaticThumb(old);
                        receivers[taken].setCrossfadeDuration(260);
                    } catch (Throwable ignored) {
                    }
                }
                load(taken, messageObject);
            }
            handOverPauseScale(outgoing);
            offset += pending * getPage();
            animateOffset(0.0f, offsetVelocity);
            invalidate();
            return;
        }
        awaitingDirection = 0;
        abortDrag();
        releaseNeighbor();
        if (messageObject != null && messageObject == messages[current]) {
            load(current, messageObject);
            invalidate();
            return;
        }
        boolean animated = animate && isAttachedToWindow() && getWidth() > 0;
        offsetSpring.cancel();
        if (animated) {
            releaseSlot(outgoing);
            outgoing = current;
            outgoingDirection = direction;
            int free = freeSlot();
            current = free;
            load(free, messageObject);
            handOverPauseScale(outgoing);
            offset += direction * getPage();
            animateOffset(0.0f, 0.0f);
        } else {
            offset = 0.0f;
            releaseSlot(outgoing);
            outgoing = -1;
            load(current, messageObject);
        }
        invalidate();
    }

    /** The sheet's defensive rewind (PlayerCoverView.cancelPendingSwipe :739-744): the swipe's
     *  spring returns to rest when the host did not rebind within the same dispatch. */
    public void cancelPendingSwipe() {
        if (awaitingDirection != 0) {
            awaitingDirection = 0;
            animateOffset(0.0f, offsetVelocity);
        }
    }

    /** The open path's pose reset: the sheet's startSlideOpenAnimation covers the view-level
     *  transforms; this clears the machine's own springs and slot roles. */
    public void resetPose() {
        abortDrag();
        offsetSpring.cancel();
        pauseSpring.cancel();
        tiltSpring.cancel();
        removeCallbacks(settleTilt);
        swipeTilt = 0.0f;
        awaitingDirection = 0;
        offset = 0.0f;
        offsetVelocity = 0.0f;
        releaseNeighbor();
        releaseSlot(outgoing);
        outgoing = -1;
        invalidate();
    }

    private static void animateSpring(SpringAnimation spring, float from, float to) {
        spring.setStartValue(from);
        spring.animateToFinalPosition(to);
    }

    private void setSwipeTiltVelocity(float velocity) {
        // Utilities.clamp is (value, max, min) in Telegram's ordering - the app's own call
        // passes 1.0f then -1.0f (PlayerCoverView.java:284).
        float target = Utilities.clamp(velocity / AndroidUtilities.dpf2(TILT_VELOCITY_DP_S), 1.0f, -1.0f) * TILT_MAX_DEG;
        if (tiltSpring.getSpring().getFinalPosition() == target
                && (tiltSpring.isRunning() || swipeTilt == target)) {
            return;
        }
        tiltSpring.animateToFinalPosition(target);
    }

    private void animateOffset(float target, float velocity) {
        offsetSpring.cancel();
        offsetSpring.setStartValue(offset);
        offsetSpring.setStartVelocity(velocity);
        offsetVelocity = velocity;
        offsetSpring.getSpring().setFinalPosition(target);
        offsetSpring.start();
    }

    /** Page width - the cover's own plus the 24 dp gap (PlayerCoverView.getPage :566-568); the
     *  app lerps it toward the canvas page width, which we have no canvas for. */
    private float getPage() {
        return getWidth() + AndroidUtilities.dp(PAGE_GAP_DP);
    }

    private int freeSlot() {
        for (int i = 0; i < SLOTS; i++) {
            if (i != current && i != neighbor && i != outgoing) {
                return i;
            }
        }
        // All three busy: the outgoing page dies to make room (PlayerCoverView.java:570-579).
        int slot = outgoing;
        outgoing = -1;
        return slot;
    }

    private void load(int slot, MessageObject messageObject) {
        messages[slot] = messageObject;
        slotScales[slot] = 1.0f;
        setSlotRadius(slot, radius);
        if (messageObject == null) {
            receivers[slot].clearImage();
            placeholders[slot] = true;
            return;
        }
        bindSlotArt(slot, messageObject);
    }

    /**
     * The slot's art request - CoverImage.setMessage's pipeline per slot: the file cover
     * directly, else the artwork/thumb locations, else the recovery probe for the embedded
     * cover. No crossfade pair: the app's slots pop their art, the page motion covers the swap.
     */
    private void bindSlotArt(int slot, MessageObject messageObject) {
        Bitmap file = PlayerArt.fileCover(messageObject);
        if (file != null && !file.isRecycled()) {
            placeholders[slot] = false;
            try {
                receivers[slot].setImageBitmap(file);
            } catch (Throwable ignored) {
            }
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
                receivers[slot].clearImage();
                locationBound = false;
                // Nothing will draw on its own: CoverImage's Phase 88 recovery probe. Phase
                // 158 Part B: the install is KEY-addressed - the slot array shifts between
                // the arm and the landing (every transition does), so the probed index may
                // hold another track by the time the embedded art arrives. The delivery
                // lands on every slot holding the probed track now; none means the track
                // left the strip and the art stays in ownedCovers for its next bind.
                final MessageObject probed = messageObject;
                PlayerArt.requestFileCover(messageObject, fresh -> {
                    // Phase 158 r2, the display gate: the embedded art is the CURRENT slot's
                    // art only. The first cut installed into every slot holding the track and
                    // the drag preview showed high quality where the thumb belongs - the
                    // Phase 144 model is the reader's law (the neighbours preview the thumb;
                    // the playing track wears the embedded cover). The pre-warm still fills
                    // ownedCovers - the commit's sheet rebind reads it there, which is the
                    // high-quality-at-let-go half.
                    if (fresh == null || probed == null || current < 0
                            || current >= messages.length) {
                        return;
                    }
                    MessageObject holder = messages[current];
                    if (holder != null
                            && android.text.TextUtils.equals(PlayerArt.key(holder), PlayerArt.key(probed))) {
                        installProbe(current, fresh);
                    }
                });
            }
            if (locationBound) {
                // Phase 151, the canonical-source answer (CoverImage carries the full note):
                // the embedded cover is the palette's standing source, and the crossfade
                // window is the one era fileCover cannot answer it. The probe reads the
                // track's own file (per-file fresh, nothing to poison) and re-runs this slot
                // as an "f" source, so the seed's upgrade ladder lands the embedded palette.
                // Phase 158 Part A: the arm no longer requires isPlaying - a transition
                // binds the incoming track while the host still names the outgoing one, and
                // the old gate left the slot with no probe at all, its art stuck on the
                // thumb until a reopen. The probe's own machinery bounds the widened cost:
                // one definitive extraction per track per session, the soft pacing for
                // streams, the pending join deduping every surface's ask; the install rides
                // Part B's key-addressed lambda above - both arms share the shape.
                final MessageObject probed = messageObject;
                PlayerArt.requestFileCover(messageObject, fresh -> {
                    // Phase 158 r2, the display gate: the embedded art is the CURRENT slot's
                    // art only. The first cut installed into every slot holding the track and
                    // the drag preview showed high quality where the thumb belongs - the
                    // Phase 144 model is the reader's law (the neighbours preview the thumb;
                    // the playing track wears the embedded cover). The pre-warm still fills
                    // ownedCovers - the commit's sheet rebind reads it there, which is the
                    // high-quality-at-let-go half.
                    if (fresh == null || probed == null || current < 0
                            || current >= messages.length) {
                        return;
                    }
                    MessageObject holder = messages[current];
                    if (holder != null
                            && android.text.TextUtils.equals(PlayerArt.key(holder), PlayerArt.key(probed))) {
                        installProbe(current, fresh);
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
            receivers[slot].setImageBitmap(bitmap);
        } catch (Throwable ignored) {
        }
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
        if (slot < 0 || slot == current) {
            return;
        }
        receivers[slot].clearImage();
        messages[slot] = null;
        placeholders[slot] = false;
        slotScales[slot] = 1.0f;
    }

    private void releaseNeighbor() {
        releaseSlot(neighbor);
        neighbor = -1;
    }

    /** The outgoing slot inherits the pause scale and the new current springs on from it
     *  (PlayerCoverView.handOverPauseScale :620-629) - the shrink continues across the switch. */
    private void handOverPauseScale(int slot) {
        slotScales[slot] = pauseScale;
        pauseSpring.cancel();
        float from = slotScales[current];
        pauseScale = from;
        float target = playing ? 1.0f : PAUSE_SCALE;
        if (from != target) {
            animateSpring(pauseSpring, from, target);
        }
    }

    /** The neighbour slot loads when the drag picks a direction (PlayerCoverView :761-779); a
     *  previous outgoing page on the opposite side is recycled as the neighbour in place. */
    private void ensureNeighbor(int direction) {
        if (neighbor >= 0 && neighborDirection == direction) {
            return;
        }
        if (outgoing >= 0 && outgoingDirection == -direction) {
            releaseNeighbor();
            neighbor = outgoing;
            neighborDirection = direction;
            outgoing = -1;
            return;
        }
        if (neighbor < 0) {
            neighbor = freeSlot();
        }
        neighborDirection = direction;
        load(neighbor, delegate != null ? delegate.getNeighbor(direction) : null);
    }

    /** The no-neighbour path's resistance (PlayerCoverView.rubber :781-784): the cover resists
     *  toward 56 dp instead of following the finger; the drag can never commit from here. */
    private float rubber(float x) {
        float ceiling = AndroidUtilities.dpf2(RUBBER_DP);
        return Math.signum(x) * ceiling * (1.0f - (1.0f / ((Math.abs(x) / ceiling) * RUBBER_RESIST + 1.0f)));
    }

    private void setDragOffset(float x) {
        if (x != 0.0f) {
            int direction = x < 0.0f ? 1 : -1;
            if (delegate != null && delegate.canDrag()) {
                ensureNeighbor(direction);
            } else {
                x = rubber(x);
            }
        }
        offset = x;
        invalidate();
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

    /** The commit (PlayerCoverView.finishDrag :819-836): past 0.3·page or the 600 dp/s fling,
     *  the page springs to the full offset, the haptic fires, the sheet plays - and the fast
     *  path above consumes the await when the rebind lands. */
    private void finishDrag(float velocity, boolean canceled) {
        float page = getPage();
        int direction = offset < 0.0f ? 1 : -1;
        boolean fling = Math.abs(velocity) > AndroidUtilities.dpf2(FLING_DP_S)
                && Math.signum(velocity) == (float) (-direction);
        if (!canceled && Math.abs(offset) > 0.5f && delegate != null && delegate.canDrag()
                && (Math.abs(offset) > COMMIT_PAGE_SHARE * page || fling)) {
            ensureNeighbor(direction);
            awaitingDirection = direction;
            animateOffset((-direction) * page, velocity);
            performHapticFeedback(3);
            delegate.onSwipe(direction);
            return;
        }
        if (canceled) {
            velocity = 0.0f;
        }
        animateOffset(0.0f, velocity);
    }

    /** The spring's rest (PlayerCoverView.onOffsetSettled :746-759): release the outgoing page
     *  and the neighbour (unless a drag is already re-tracking it). */
    private void onOffsetSettled() {
        if (awaitingDirection != 0 || Math.abs(offset) >= 1.0f) {
            return;
        }
        offset = 0.0f;
        releaseSlot(outgoing);
        outgoing = -1;
        if (!tracking) {
            releaseNeighbor();
        }
        invalidate();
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
        offsetSpring.cancel();
        pauseSpring.cancel();
        tiltSpring.cancel();
        removeCallbacks(settleTilt);
        swipeTilt = 0.0f;
        awaitingDirection = 0;
        offset = 0.0f;
        releaseNeighbor();
        releaseSlot(outgoing);
        outgoing = -1;
        for (int i = 0; i < SLOTS; i++) {
            receivers[i].onDetachedFromWindow();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        float page = getPage();
        // Draw order (PlayerCoverView.onDraw :871-913): outgoing beneath, neighbour beside,
        // current last. The compact crossfade branch is unreachable here (no compact state).
        if (outgoing >= 0) {
            drawSide(canvas, outgoing, offset - outgoingDirection * page, page, slotScales[outgoing]);
        }
        if (neighbor >= 0) {
            drawSide(canvas, neighbor, neighborDirection * page + offset, page, slotScales[neighbor]);
        }
        drawSide(canvas, current, offset, page, pauseScale);
    }

    /** PlayerCoverView.drawSide (:915-921) with the canvas-morph lerp dropped - the side depth
     *  is the raw distance share of the page. */
    private void drawSide(Canvas canvas, int slot, float offset, float page, float scale) {
        float side = page > 0.0f ? Utilities.clamp01(Math.abs(offset) / page) : 0.0f;
        drawLayer(canvas, slot, offset, AndroidUtilities.lerp(1.0f, SIDE_SCALE, side) * scale,
                AndroidUtilities.lerp(1.0f, SIDE_ALPHA, side));
    }

    private void drawLayer(Canvas canvas, int slot, float offset, float scale, float alpha) {
        if (alpha <= 0.0f || slot < 0) {
            return;
        }
        drawRect.set(0.0f, 0.0f, getWidth(), getHeight());
        drawRect.offset(offset, 0.0f);
        if (scale != 1.0f) {
            float inset = drawRect.width() * (1.0f - scale) / 2.0f;
            drawRect.inset(inset, inset);
        }
        float radiusAt = Math.min(radius * scale, drawRect.width() / 2.0f);
        if (drawRect.right < 0.0f || drawRect.left > getWidth()) {
            return;
        }
        boolean tilt = swipeTilt != 0.0f;
        if (tilt) {
            camera.save();
            camera.setLocation(0.0f, 0.0f, -Math.max(CAMERA_Z_MIN, drawRect.width() * CAMERA_Z_WIDTH_SHARE));
            camera.rotateY(swipeTilt);
            camera.getMatrix(tiltMatrix);
            camera.restore();
            tiltMatrix.preTranslate(-drawRect.centerX(), -drawRect.centerY());
            tiltMatrix.postTranslate(drawRect.centerX(), drawRect.centerY());
            canvas.save();
            canvas.concat(tiltMatrix);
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
        if (tilt) {
            canvas.restore();
        }
    }

    private void onBitmap(int slot, Bitmap bitmap, String sourceKey) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        MessageObject target = messages[slot];
        // The palette ask rides the track key, not the slot index (Phase 151, the stuck-tint
        // report): the incoming track's decode lands in its slot BEFORE the flip shifts the
        // current slot — the old slot-index gate dropped the current track's own landing and
        // the tint stuck on the previous song. Every landing asks (the seed caches per key);
        // the delivery lambda's key gate keeps a neighbour's seed from re-tinting the sheet.
        if (target == null || listener == null) {
            return;
        }
        // The receiver-source deliveries must match the landing track's document (Phase 151,
        // the poisoned-cache report) — the same guard the glass carousel carries.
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
            boolean forCurrent = messages[current] == target
                    || (messages[current] != null && target != null
                        && android.text.TextUtils.equals(PlayerArt.key(messages[current]), PlayerArt.key(target)));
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

    @Override
    public boolean onTouchEvent(MotionEvent motionEvent) {
        int action = motionEvent.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            // No drag at all without a neighbour to commit to (the app's DOWN gate
            // :1017-1019) - a single-track playlist's cover is static, as in the app.
            if (awaitingDirection != 0 || delegate == null || !delegate.canDrag()) {
                return false;
            }
            tracking = true;
            dragging = false;
            downX = motionEvent.getX();
            downY = motionEvent.getY();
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
                dragging = true;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                offsetSpring.cancel();
                dragStartOffset = offset;
                downX = motionEvent.getX();
            }
            if (dragging) {
                setDragOffset(dragStartOffset + motionEvent.getX() - downX);
                if (velocityTracker != null) {
                    velocityTracker.computeCurrentVelocity(1000);
                    setSwipeTiltVelocity(velocityTracker.getXVelocity());
                }
                removeCallbacks(settleTilt);
                postDelayed(settleTilt, 60L);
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
        removeCallbacks(settleTilt);
        if (dragging) {
            dragging = false;
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            float velocity = 0.0f;
            if (velocityTracker != null) {
                velocityTracker.addMovement(motionEvent);
                velocityTracker.computeCurrentVelocity(1000);
                velocity = velocityTracker.getXVelocity();
            }
            finishDrag(velocity, action == MotionEvent.ACTION_CANCEL);
        } else if (centerTapAction != null) {
            // A below-slop release is a tap on the center card: the sheet's canvas reveal.
            centerTapAction.run();
        }
        recycleVelocityTracker();
        return true;
    }
}
