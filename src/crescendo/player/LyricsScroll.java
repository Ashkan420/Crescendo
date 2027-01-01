package crescendo.player;

/**
 * The scroll offset of the lyrics list and the rules that drive it.
 *
 * <p>Three things move it: the follower, which keeps the line being sung at the focus anchor; the
 * reader, who drags and flings; and the clamps, which return an overscrolled list and stop it at
 * either end. They are separate so the reader always wins while they touch the list, and the
 * follower eases back in afterwards rather than fighting for the same pixels.
 *
 * <p>The offset is the reference's own ({@code ScrollManager.animScrollY}, ScrollManager.kt:38): 0
 * puts the first line at the focus anchor and negative scrolls down, so the follower always aims at
 * the ceiling or below and the list can never be pulled past its own top. The ceiling is 0 while
 * the anchor is the portrait quarter, and the opening's own place (25% of the viewport) under the
 * centred landscape anchor - {@link #REST_TOP_FRACTION}.
 *
 * <p>The handover is the reference's ({@code ScrollManager.updateScroll}): a drag hides the
 * follower, and it comes back once the reader has been quiet for {@link #RESUME_MS} - counted from
 * their last motion - and the aimed row is still partly on screen. On screen, coming back means
 * taking the list straight back; off screen while playing it means a timed park - the text stays
 * sharp and readable for {@link #PARKED_RETURN_MS} of stillness, then the list glides home with
 * the blur fading in over the return (Phase 78); paused it means the blur back but the list held
 * until play (Phase 37). A seek hands control straight back, because the reader has just said
 * where they want to be.
 *
 * <p>A fling is the reference's too: the offset keeps moving and its speed decays by 0.95 a frame
 * ({@code ScrollPolicyController.flingDecayMultiplier}) instead of running a fixed-duration curve.
 *
 * <p>Values come from {@code ScrollManager.kt}, {@code ScrollPolicyController.kt} and
 * {@code ScrollTrail.kt}. The one deliberate difference is the off-screen half of the resume: the
 * reference never resumes while the line is off screen because it has a scroll-to-active button
 * (ScrollManager.returnToActive), and this list replaced that button first with the band and now,
 * for the band's off-screen half, with a timed park whose blur waits for the return (Phase 78).
 */
final class LyricsScroll {

    /** Quiet time after the reader's last motion before the follower takes over again
     *  (ScrollManager.kt:291, USER_SCROLL_COOLDOWN_MS). It runs from the last motion, not the
     *  lift: a finger that rests before lifting does not extend it. */
    static final long RESUME_MS = 750L;

    /** How long a parked list - the sung line off screen while playing - stays sharp and readable
     *  before gliding home, on the same last-motion discipline as {@link #RESUME_MS}, so a
     *  fling's decay sits inside it: the park is stillness, not time from the lift. The blur
     *  returns with the glide, not before it (Phase 78); the one knob to turn if the walk reads
     *  the park short or long. */
    static final long PARKED_RETURN_MS = 1500L;

    /** A touch that moves less than this is a tap, not a drag. */
    private static final float MIN_VISIBLE_PX = 5f;
    /** The aimed row counts as on screen once this much of it is visible (ScrollManager.kt:292). */
    private static final float RESUME_VISIBLE_PX = 5f;
    /** A fling slower than this is not a fling, in px per second (ScrollManager.kt:294). */
    private static final float MIN_FLING_VELOCITY = 10f;
    /** How far past either end the list may be pulled. */
    private static final float OVERSCROLL_PX = 60f;
    /** Past an end the finger moves the list at half speed, which reads as resistance. */
    private static final float OVERSCROLL_DRAG_SHARE = 0.5f;
    /** How quickly an overscrolled list is pulled back, per second. */
    private static final float EDGE_RETURN_RATE = 12f;
    /** A finger that rested this long before lifting is not a throw (ScrollManager.onDragEnd). */
    private static final long FLING_STILL_MS = 80L;
    /** The reference's fling decay, as the log of its per-frame factor: 0.95 at 60 Hz. */
    private static final double FLING_DECAY_LOG = Math.log(0.95);

    private static final float SETTLE_DISTANCE_PX = 0.25f;
    private static final float SETTLE_VELOCITY = 0.05f;
    private static final float MAX_STEP_S = 0.05f;

    /**
     * Where the active line is held, as a fraction of the viewport height
     * (ScrollPolicyController.kt:123, focusAnchorFraction). The draw and the aim were 0.22 and
     * 0.25 apart - a dead copy of this constant sat unused here - and the aim's cap is measured
     * from this same point, so both now read one constant.
     */
    static final float FOCUS_ANCHOR_FRACTION = 0.25f;

    /**
     * Where the song's first lines rest, as a fraction of the viewport (MainActivity.kt:2152,
     * restTopFraction = 0.25f; LyricsView.kt:205-206, "the list's padding-top: 25cqh"): the
     * opening stays here - above the focus anchor - until a sung line needs the anchor. With
     * the portrait anchor this equals {@link #FOCUS_ANCHOR_FRACTION}, which is why the old
     * hard top at 0 in {@link #clamp} was the same rule; the centred landscape anchor moves
     * the anchor past it and makes the difference real (Phase 97, audit 3's F1).
     */
    static final float REST_TOP_FRACTION = 0.25f;

    /** How many lines ahead the follower aims, so it moves before the line is sung. */
    private static final int PIN_LOOKAHEAD = 2;

    // --- Reader state -------------------------------------------------------------------------

    private boolean dragging;
    private float dragLastY;
    private float dragVelocity;
    private long touchTime;
    /** When the finger last actually moved the list; the fling is measured from here. */
    private long lastMoveTime;
    private boolean moved;
    private long resumeAt;
    /** When the parked list glides home; travels with {@link #resumeAt} so both count from the
     *  same last motion. */
    private long returnAt;

    /**
     * The reader has the list. Set by a drag and cleared only by {@link #resumeTick}: not on a
     * timer while the reader moves, and never while the follower is still owed its cooldown.
     */
    private boolean hideBlur;
    /**
     * The paused resume's hold (Phase 37): the list stays where the reader left it until play or
     * a seek takes it, with follow's band-clear deciding when a later correction is allowed. The
     * playing path no longer sets it - its off-screen half is a timed park (Phase 78).
     */
    private boolean holdUntilLineChange;
    /**
     * Whether the song is playing. A paused song never recentres (Phase 37): there is no line
     * being sung to come back to, so while this is false the resume holds the list where the hand
     * left it instead of taking it back, and play hands it over through the surface's setPlaying.
     */
    private boolean playing = true;
    /** The line the follower last aimed at. */
    private int lastAutoIndex = -1;
    /** The last aim {@link #follow} was given, for a resume that hands the list straight back. */
    private float lastAim;
    /** How much of the aimed row is on screen, from the same call. */
    private float targetVisiblePx = Float.POSITIVE_INFINITY;
    /** A new document, a relayout or a seek: the next aim jumps instead of easing. */
    private boolean snapNext = true;
    /**
     * The content height the list is scrolled against, refreshed by every {@link #setBounds}
     * (Phase 123, upstream c04da6a's lastContentHeight). A relayout arms {@link #relaidFromHeight}
     * from it, so a held offset can be rescaled to the same point of the lyrics once the new
     * layout's height arrives.
     */
    private float lastContentHeight = 0f;
    /**
     * The height a pending relayout laid the list out from; -1 when none - the reference's own
     * {@code Float?} null (ScrollManager.kt). Not 0: setDocument resets after its remeasure, so
     * the first relayout of a fresh document arms from a zeroed height, and that relayout must
     * still snap for the follower - 0 as the sentinel would swallow the snap, -1 keeps every
     * path byte-identical.
     */
    private float relaidFromHeight = -1f;

    // --- Follower state -----------------------------------------------------------------------

    /** The spring behind whichever style is in use; a style change builds a fresh one. */
    private LyricsMotion.SpringSimulation spring = newSpring();
    /** One of the {@link LyricsMotion} SCROLL_STYLE_ constants. */
    private int style = LyricsMotion.SCROLL_STYLE_APPLE;
    /** Device pixels per reference CSS pixel, which the glide measures its duration in. */
    private float pxPerReferencePx = 1f;
    /** The glide's own state: from where to where, how far in, and how long it should take. */
    private float glideFrom;
    private float glideTo;
    private float glideElapsed;
    private float glideDuration;
    private float target;
    /** Fling velocity of the offset, pixels per second; positive scrolls back toward the top. */
    private float velocity;

    // --- Bounds ------------------------------------------------------------------------------

    private float maxScroll = Float.MAX_VALUE;
    /**
     * The offset's top bound: where the list may rest. The reference's restTopY
     * (LyricsView.kt:205-206) is min(0, viewport * 0.25 - centerY) - with the centred
     * landscape anchor it goes negative, so the opening rests at 25% of the panel instead of
     * at the mid anchor; the portrait anchor makes it exactly 0, which is what the hard top
     * in {@link #clamp} always was. Default 0, the portrait value.
     */
    private float restTopPx = 0f;

    LyricsScroll() {
        spring.resetTo(0f);
        glideFrom = 0f;
        glideTo = 0f;
    }

    private LyricsMotion.SpringSimulation newSpring() {
        return style == LyricsMotion.SCROLL_STYLE_SMOOTH
                ? new LyricsMotion.SpringSimulation(LyricsMotion.SMOOTH_SCROLL_FREQUENCY,
                        LyricsMotion.SMOOTH_SCROLL_DAMPING)
                : new LyricsMotion.SpringSimulation(LyricsMotion.SCROLL_FREQUENCY_HZ,
                        LyricsMotion.SCROLL_DAMPING);
    }

    /**
     * The reader's scroll style. Changing it keeps the list exactly where it is and only swaps
     * the motion from here on, which is what the reference does (ScrollManager.smoothScrolling).
     */
    void setStyle(int value) {
        if (value == style) {
            return;
        }
        style = value;
        LyricsMotion.SpringSimulation fresh = newSpring();
        fresh.resetTo(spring.value());
        spring = fresh;
        hold(spring.value());
    }

    /** Device pixels per reference CSS pixel, from the lyric face's own size. */
    void setPxPerReferencePx(float value) {
        if (value > 0.01f) {
            pxPerReferencePx = value;
        }
    }

    /** The play state, mirrored from the surface so the follower knows when there is nothing to follow. */
    void setPlaying(boolean value) {
        playing = value;
    }

    /** Puts the offset at {@code value} with no motion pending, in either style. */
    private void hold(float value) {
        spring.resetTo(value);
        glideFrom = value;
        glideTo = value;
        glideElapsed = 0f;
        glideDuration = 0f;
    }

    /** The offset the list is drawn at, already clamped for drawing. */
    float offset() {
        return spring.value();
    }

    boolean dragging() {
        return dragging;
    }

    /**
     * The finger catches the list where it is (Phase 97, the held branch 1.12.122's lift). A
     * touch that has not crossed into a drag yet (and may never) still owns the list: a fling
     * frozen mid-flight by a stopped frame loop would otherwise resume under the still finger
     * and run it to an end. Main already carries 1.12.126's settled() half of that fix; this is
     * the other half, read by the surface's tick while {@code fingerDown} and not dragging.
     */
    void catchList() {
        velocity = 0f;
        hold(clamp(spring.value()));
        target = spring.value();
    }

    /**
     * True while the reader still owns the list: a finger is on it, or it has not been given back
     * yet. The surface reads this to hide the distance blur and to stop following.
     */
    boolean holding() {
        return dragging || hideBlur;
    }

    /** True when the list is not at its resting position, so a parent drag should scroll this first.
     *  The resting position is the ceiling, not 0: the centred landscape anchor rests the opening
     *  above the anchor, and a list parked there has no room to give the sheet. */
    boolean canScrollUp() {
        return offset() < restTopPx - 0.5f;
    }

    /**
     * Bounds the list to its own content, as the reference does ({@code bottom =
     * -totalContentHeight}, ScrollManager.kt:124): the whole list may pass the anchor, so even the
     * last line can still be brought to it. Where the offset itself may sit is {@link #clamp}'s.
     * The height is recorded too ({@link #lastContentHeight}): a relayout rescales the reader's
     * held place from it (Phase 123). This runs every fold frame as well as at every measure,
     * which is exactly why the rescale arms from {@link #onRelayout} alone - arming it here would
     * rescale the reader once per frame a background vocal moves.
     */
    void setBounds(float contentHeight) {
        maxScroll = Math.max(0f, contentHeight);
        lastContentHeight = maxScroll;
    }

    /**
     * The offset's top bound, set with the anchor (the surface's setLandscapeAnchor): the
     * opening rest's place, min(0, viewport * 0.25 - anchor) at the caller's size.
     */
    void setRestTopPx(float value) {
        restTopPx = Math.min(0f, value);
        if (spring.value() > restTopPx) {
            // The resting place moved up (a rotate into the centred look): the list comes with
            // it, and the aim follows through the clamp the next follow computes.
            hold(clamp(spring.value()));
            target = clamp(target);
        }
    }

    void reset(float value) {
        hold(clamp(value));
        target = clamp(value);
        velocity = 0f;
        hideBlur = false;
        returnAt = 0L;
        holdUntilLineChange = false;
        lastAutoIndex = -1;
        snapNext = true;
        lastContentHeight = 0f;
        relaidFromHeight = -1f;
    }

    /**
     * The same document was laid out again - romanized, resized, translated. Every line moved, so
     * the next aim jumps to the target's new place and the line being sung stays where it was on
     * screen ({@code ScrollManager.onRelayout}) - unless the reader has the list, in which case
     * {@link #follow} rescales their place to the same point of the lyrics instead of taking it
     * back (Phase 123, upstream c04da6a). Arming here, after {@link #setBounds} has kept
     * {@link #lastContentHeight} current, means the captured height is always the one the list
     * was actually scrolled against.
     */
    void onRelayout() {
        relaidFromHeight = lastContentHeight;
    }

    // --- Following ----------------------------------------------------------------------------

    /**
     * The offset that brings a line's centre to the focus point, {@code focusPointPx} down the
     * viewport (the draw already starts at the anchor, so this is the line's own centre
     * negated - the reference's aim exactly, LyricsView.kt:433). It is 0 or below because 0 is
     * the list's own top, which is why the opening lines sit high until centring one needs the
     * list to move.
     *
     * <p>How far the line rises above its centre is {@link #focusLift}: half its height, more
     * for a line too tall for the room below the focus point, and less - the room above, minus
     * one line gap - for one too tall for the room above (translation or romanization rows in a
     * small window), which is what "the follower settles a little too far and the line clips"
     * was. Both rooms are measured from the focus point the caller passes - the look's own
     * anchor, its centred lift included - so the centred landscape anchor keeps the room
     * Phase 97's audit 3 (F1) gave it, where a quarter-panel cap had cut it.
     *
     *
     * <p>Since Phase 109 the portrait look pins the line's top instead (half 0, the compact
     * player's alignTop), so the centred paths - landscape and the library default - are this
     * function's only callers. Leave it whole: it is the reference's own aim, and the next
     * centred caller wants it exactly as it stands.
     */
    static float restTopY(float focusPointPx, float viewBottomPx, float lineTop, float lineHeight,
                          float gapPx) {
        return restTopForCentre(0f, lineTop
                + focusLift(lineHeight, focusPointPx, viewBottomPx, gapPx));
    }

    /**
     * How far above the focus point a line's top goes: half its height, so it's centred there.
     * A line too tall for the room below (long lines wrapping at a large text size) is lifted
     * until its bottom stops a {@code gap} above {@code viewBottomPx}, where the bottom fade
     * starts. A line too tall for the room above keeps its top a {@code gap} below the edge, and
     * that wins: the start of a line too tall for the view stays readable. The reference's
     * focusLift, ported verbatim (LyricsView.kt:838-847 at v0.20.1, upstream f87f68a; its
     * FocusLiftTest.kt pins the four cases T017 repeats).
     */
    static float focusLift(float lineHeight, float focusPointPx, float viewBottomPx, float gapPx) {
        float clearBottom = lineHeight - (viewBottomPx - gapPx - focusPointPx);
        return Math.min(Math.max(lineHeight * 0.5f, clearBottom),
                Math.max(0f, focusPointPx - gapPx));
    }

    /** The same aim from a centre, for a break's row: its centre is not its box's middle. */
    static float restTopForCentre(float focusY, float centre) {
        return Math.min(0f, -centre - focusY);
    }

    /**
     * Aims the follower at {@code value}, which centres line {@code index}.
     *
     * @param snap      jump rather than ease: a new document, a relayout, or a seek - the
     *                  reference's own snap rule (ScrollManager.kt:19, "jumps of over a second
     *                  in the song snap straight to the line")
     * @param index     the line being sung, or -1 when nothing is being followed
     * @param visiblePx how much of the aimed row is on screen right now, which the resume gate
     *                  reads (LyricsView.kt:435-439)
     * @param followsNothing true when the caller has no real aim - the untimed page, or a timed
     *                  song before its first line (upstream's {@code targetY == null}): the view
     *                  follows nothing, so a pending relayout rescales it instead of snapping
     *                  (Phase 123)
     */
    void follow(float value, boolean snap, int index, float visiblePx, boolean followsNothing) {
        float clamped = clamp(value);
        // lastAim and the aim's visibility refresh before the relayout branch, so a resume that
        // fires on the same frame cannot hand the list back to a stale, old-layout aim.
        lastAim = clamped;
        targetVisiblePx = visiblePx;
        // A pending relayout (Phase 123, upstream c04da6a's updateScroll head): if the view is the
        // reader's - they scrolled (hideBlur), or there is no line to follow at all - the list
        // stays at the same point of the lyrics, which grew or shrank around it, and every bit of
        // the reader's state rides along: the hold, the paused resume's hold, the park's return
        // clock and an in-flight fling. A rescale is not a touch, so nothing re-arms and nothing
        // clears (Phase 78's park keeps its remaining time). The follower's view still snaps to
        // the sung line, exactly as before the phase.
        if (relaidFromHeight >= 0f) {
            float laidOutFrom = relaidFromHeight;
            relaidFromHeight = -1f;
            if (hideBlur || followsNothing) {
                float y = spring.value();
                if (laidOutFrom > 0f && maxScroll > 0f) {
                    y *= maxScroll / laidOutFrom;
                }
                y = clamp(y);
                hold(y);
                target = y;
                return;
            }
            snapNext = true;
        }
        if (index != lastAutoIndex) {
            lastAutoIndex = index;
            // A different line is a different aim: the hold dies with it, unconditionally, and
            // the next line change glides from wherever the reader left the list (the
            // reference's own rule, ScrollManager.kt:164-170 - "the next line change glides
            // from here"). An older cut kept the hold while the line sat inside a wide band,
            // which let one parked offset survive line after line - the sung line's top sat
            // past the anchor, in the fade, with no previous-line tail above it (the reader's
            // Phase 109 side-by-side). The park itself already guards the reader's position:
            // step() stands while hideBlur, and the take-back glides home.
            holdUntilLineChange = false;
        }
        // Held, the aim is the list's own offset, so nothing moves until a line changes.
        target = holdUntilLineChange ? spring.value() : clamped;
        if (snap || snapNext) {
            // The snap hands the list back (the reference's takeBackControl on its snap
            // branch, ScrollManager.kt:135-141) and lands at the aim at once - a seek is the
            // reader saying where they want to be, and it outranks the park. The finger is
            // the one exception: mid-drag the list belongs to it, and a snap would teleport
            // under it (a divergence from the reference, whose caller cannot produce this).
            if (!dragging) {
                takeBackControl();
                hold(clamped);
                snapNext = false;
            }
        }
    }

    /**
     * Gives the list back to the follower once the cooldown has run out; until then it stays
     * exactly where the hand left it. Runs every frame, so the cooldown counts from the reader's
     * last motion, the way the reference counts from {@code lastUserMoveMs}.
     *
     * <p>Where the aimed row can be seen decides what coming back means. On screen it takes the
     * list straight back after {@link #RESUME_MS}, the blur landing alongside the return (the
     * reference gates its resume on 5 px of the target being visible, ScrollManager.kt:155-162).
     * Off screen while playing, the list parks instead: the text stays sharp and readable for
     * {@link #PARKED_RETURN_MS} of stillness, then releasing the hold glides it home with the
     * blur fading in over the return - a line change is the wrong clock for a park, and the blur
     * has no business arriving while the reader is still reading (Phase 78). Paused, the blur
     * still comes back after the cooldown but the list is held: nothing is being sung to come
     * back to (Phase 37).
     */
    void resumeTick() {
        if (!hideBlur || dragging || velocity != 0f) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < resumeAt) {
            return;
        }
        if (playing && targetVisiblePx < RESUME_VISIBLE_PX) {
            if (now < returnAt) {
                // Parked: hideBlur stays true, so holding() keeps the sharp reading look and
                // step() keeps the list put while follow keeps the aim current.
                return;
            }
            // The take-back is the release itself: clearing hideBlur hands the list to the
            // existing spring, and the blur fades in over the glide home.
            hideBlur = false;
            snapNext = false;
            hold(clamp(spring.value()));
            return;
        }
        hideBlur = false;
        if (!playing) {
            // Paused, the distance blur still comes back - the reader scrolled and the distance is
            // real - but the list is not handed back: nothing is being sung to come back to. The
            // plan had the resume stop here without the hold, but that alone springs the list to
            // the stale aim within a frame, because step() only stands still while holding() or
            // holdUntilLineChange: the hold *is* what keeps the hand's place (Phase 37). It stands
            // until play takes the list back (the surface's setPlaying) or a seek moves the line.
            holdUntilLineChange = true;
            snapNext = false;
            hold(clamp(spring.value()));
            return;
        }
        holdUntilLineChange = targetVisiblePx < RESUME_VISIBLE_PX;
        snapNext = false;
        hold(clamp(spring.value()));
        if (!holdUntilLineChange) {
            target = clamp(lastAim);
        }
    }

    /** Where the follower currently wants to be. */
    float target() {
        return target;
    }

    /** Advances the follower. {@code dt} is in seconds. */
    void step(float dt) {
        if (dragging) {
            return;
        }

        if (velocity != 0f) {
            // The reference's fling: the offset keeps moving and the speed decays by 0.95 a frame.
            // A fling counts as the reader still moving, so it pushes the cooldown out too
            // (ScrollManager.updateScroll, lastUserMoveMs = now in the fling branch).
            long now = System.currentTimeMillis();
            resumeAt = now + RESUME_MS;
            returnAt = now + PARKED_RETURN_MS;
            float value = spring.value() + velocity * dt;
            velocity *= (float) Math.exp(FLING_DECAY_LOG * Math.min(dt, 0.1f) * 60.0);
            if (Math.abs(velocity) < MIN_FLING_VELOCITY) {
                velocity = 0f;
            }
            float bound = clamp(value);
            if (value != bound) {
                value = bound;
                velocity = 0f;
            }
            hold(value);
            target = value;
            return;
        }

        if (holding() || holdUntilLineChange) {
            // The reader has the list, or has had it back but not moved on to a new line.
            hold(clamp(spring.value()));
            return;
        }

        float goal = clamp(target);
        if (style == LyricsMotion.SCROLL_STYLE_GLIDE) {
            // Chromium's glissando: a fixed curve over a distance-scaled duration. This is the
            // app's default motion, and the one the reader can pick instead of a spring.
            spring.resetTo(glide(spring.value(), goal, dt));
        } else {
            spring.setGoal(goal, false);
            float remaining = dt;
            while (remaining > 0f) {
                float slice = Math.min(remaining, MAX_STEP_S);
                spring.step(slice);
                remaining -= slice;
            }
        }
        // An overscrolled list is pulled back at a fixed rate rather than sprung, which reads as a
        // rubber edge rather than a bounce.
        float value = spring.value();
        float clamped = clamp(value);
        if (value != clamped) {
            float pull = (clamped - value) * Math.min(1f, EDGE_RETURN_RATE * dt);
            spring.resetTo(value + pull);
        }
    }

    // --- Reader input -------------------------------------------------------------------------

    /** Starts a drag at {@code y}. Returns true when the list has room to move. */
    boolean beginDrag(float y) {
        dragging = true;
        dragLastY = y;
        dragVelocity = 0f;
        velocity = 0f;
        touchTime = System.currentTimeMillis();
        lastMoveTime = touchTime;
        // The cooldown runs from the touch itself, exactly as the reference starts its
        // lastUserMoveMs at onDragStart (ScrollManager.kt:193-199).
        resumeAt = touchTime + RESUME_MS;
        returnAt = touchTime + PARKED_RETURN_MS;
        moved = false;
        // The reader's hand is on the list, so the follower stops where the hand takes it.
        hideBlur = true;
        holdUntilLineChange = false;
        target = spring.value();
        return maxScroll > 0f;
    }

    /**
     * Moves the list by the drag delta. Returns true when the movement was consumed, which is
     * false at the top so the player sheet can take over and close.
     */
    boolean drag(float y, float dy) {
        if (!dragging) {
            return false;
        }
        if (Math.abs(y - dragLastY) > MIN_VISIBLE_PX) {
            moved = true;
        }
        dragLastY = y;
        // The offset follows the finger: dragging up (a negative dy) carries the list into the song.
        float value = spring.value() + dy;
        // At the ceiling - the resting place, the top - the sheet, not the list, should follow
        // the finger.
        if (value > restTopPx && dy > 0f) {
            return false;
        }
        if (value < -maxScroll) {
            // Past the end the finger moves the list at half speed, then it rubber-bands to a stop.
            float damped = spring.value() + dy * OVERSCROLL_DRAG_SHARE;
            float past = -(damped + maxScroll);
            value = -maxScroll - OVERSCROLL_PX * (float) Math.tanh(past / OVERSCROLL_PX);
        }
        long now = System.currentTimeMillis();
        // The reference blends per-second velocities across drag events
        // (ScrollManager.onDrag:204): a slow drag's release carries the speed of the whole
        // gesture, not of its last pixel step, and a quick flick is not lost in the average.
        float dtSec = (now - lastMoveTime) / 1000f;
        if (dtSec > 0f) {
            dragVelocity = dragVelocity * 0.4f + (dy / dtSec) * 0.6f;
        }
        hold(value);
        target = value;
        lastMoveTime = now;
        touchTime = now;
        // Every motion pushes the cooldown out: it counts from the last one, not the lift
        // (ScrollManager.onDrag, lastUserMoveMs = now).
        resumeAt = now + RESUME_MS;
        returnAt = now + PARKED_RETURN_MS;
        return true;
    }

    /**
     * Ends a drag. {@code fingerVelocity} is the finger's own speed in pixels per second, positive
     * when it was moving down the list.
     */
    void endDrag(float fingerVelocity) {
        dragging = false;
        // No stamp here: the cooldown already runs from the last motion, and stamping at the lift
        // would extend it for a finger that rested before lifting, which the reference does not.

        // A finger that rested before lifting is not a throw (ScrollManager.onDragEnd).
        if (System.currentTimeMillis() - lastMoveTime > FLING_STILL_MS) {
            dragVelocity = 0f;
            return;
        }
        // Both speeds are px per second now, so the pick needs no frame conversion. The pick
        // itself is this plugin's addition: the finger's own velocity can exceed the blend on a
        // short flick, and the larger of the two is the throw the reader meant.
        float v = Math.abs(fingerVelocity) > Math.abs(dragVelocity) ? fingerVelocity : dragVelocity;
        if (Math.abs(v) >= MIN_FLING_VELOCITY) {
            // The offset follows the finger: a downward throw carries the list back toward the top.
            velocity = v;
        }
        dragVelocity = 0f;
    }

    /** Ends a drag without a fling, e.g. when the gesture was cancelled. */
    void cancelDrag() {
        dragging = false;
        // As in endDrag: the cooldown keeps running from the last motion.
        dragVelocity = 0f;
        velocity = 0f;
    }

    boolean moved() {
        return moved;
    }

    /** True when the touch was long enough ago that a release should be treated as a tap. */
    boolean tapLike() {
        return !moved && System.currentTimeMillis() - touchTime < 400L;
    }

    /**
     * The reader tapped a line to seek: the list is theirs again, and the aim that follows the new
     * position eases rather than jumping ({@code ScrollManager.onSeek}). The reference does not
     * snap here either - it resets the glide and lets the next aim decide the motion - which is
     * why clearing snapNext matters: setting it made the tap jump and then jump again.
     */
    void takeBackControl() {
        hideBlur = false;
        holdUntilLineChange = false;
        velocity = 0f;
        resumeAt = 0L;
        returnAt = 0L;
        snapNext = false;
    }

    /**
     * The duration-based glide (ScrollManager.glide): a new goal starts a fresh move from where
     * the list is, and the duration grows with the square root of the distance in reference
     * pixels, capped at MAX_GLIDE_FRAMES.
     */
    private float glide(float y, float goal, float dt) {
        if (Math.abs(goal - glideTo) > 0.5f) {
            glideFrom = y;
            glideTo = goal;
            glideElapsed = 0f;
            float referencePx = Math.abs(goal - y) / Math.max(0.01f, pxPerReferencePx);
            glideDuration = Math.min((float) Math.sqrt(referencePx),
                    LyricsMotion.MAX_GLIDE_FRAMES) / 60f;
        }
        if (glideElapsed >= glideDuration) {
            return glideTo;
        }
        glideElapsed += dt;
        float t = Math.min(1f, glideElapsed / glideDuration);
        return glideFrom + (glideTo - glideFrom)
                * LyricsMotion.CubicBezier.evaluate(LyricsMotion.GLIDE_EASING, t);
    }

    private float clamp(float value) {
        // The ceiling is the opening rest's place (setRestTopPx): 0 while the anchor is the
        // portrait quarter, negative under the centred landscape anchor so the first lines
        // rest at the app's 25cqh instead of the mid anchor.
        if (value > restTopPx) {
            return restTopPx;
        }
        return value < -maxScroll ? -maxScroll : value;
    }

    /**
     * True when the follower is close enough that a frame can be skipped. The fling's own speed
     * has to gate this by hand: its branch drives the offset through {@code hold()}, which pins
     * the spring at the offset and zeroes the spring's velocity, so a full-speed throw reads as
     * settled on every other measure here - and the paused panel's idle frame loop, which stops
     * on this answer, died a frame into every throw after the first, freezing it mid-flight with
     * its speed still set (which a later touch replayed as a jump).
     */
    boolean settled() {
        return velocity == 0f
                && Math.abs(spring.value() - clamp(target)) < SETTLE_DISTANCE_PX
                && Math.abs(spring.velocity()) < SETTLE_VELOCITY;
    }
}