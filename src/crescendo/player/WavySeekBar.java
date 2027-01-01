package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.dpf2;

import androidx.core.graphics.ColorUtils;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;

public class WavySeekBar extends View {

    public interface Delegate {
        void onSeekStart();

        void onSeekMove(float progress);

        void onSeekEnd(float progress, boolean commit);
    }

    private static final float TAU = (float) (Math.PI * 2);

    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bufferPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    // The liquid glass style's own kit. The app draws fixed inks over the blurred field - black
    // 10% capsule, white 16% inner edge, white fill - whatever the palette does, so these never
    // take setColors.
    private final Paint glassTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassEdgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // The loaded amount's glass ink: the fill's own colour at the app's 35% blend, faded (the
    // reader's 2026-11-03 cut - the app's opaque blend is meaningless over the translucent glass).
    private final Paint glassBufferPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path glassPath = new Path();
    private final Path glassEdgePath = new Path();
    private float glassPathW = -1f;
    private float glassPathHalf = -1f;
    private float glassThickness = dpf2(10f);
    private float glassThicknessFrom;
    private float glassThicknessTo = dpf2(10f);
    private long glassThicknessAt;
    private boolean glassThicknessRunning;

    private Delegate delegate;
    private float progress;
    private float dragProgress;
    private boolean dragging;
    private boolean playing;
    // The playback speed, riding the app's setPlaying(z, f, z2) (:285-310): the phase advance
    // scales by min(speed, 2) so the crests travel faster with the song.
    private float playbackSpeed = 1f;
    private float phase;
    private long lastFrame;
    private float maxAmplitude = dpf2(LyricsMotion.WAVE_AMPLITUDE_DP);
    // The bar's four springs (Phase 102): the playing/paused swell, the handle pill's drag
    // thinning, the progress-jump glide and the loaded amount - all stepped from the frame dt at
    // the top of onDraw so every glide rides the one frame clock, and every unsettled spring
    // extends the redraw tail.
    private final LyricsMotion.SpringSimulation amplitudeSpring = new LyricsMotion.SpringSimulation(
            LyricsMotion.WAVE_SPRING_AMPLITUDE_HZ, LyricsMotion.WAVE_SPRING_AMPLITUDE_DAMPING);
    private final LyricsMotion.SpringSimulation handleSpring = new LyricsMotion.SpringSimulation(
            LyricsMotion.WAVE_SPRING_HANDLE_HZ, LyricsMotion.WAVE_SPRING_HANDLE_DAMPING);
    private final LyricsMotion.SpringSimulation jumpSpring = new LyricsMotion.SpringSimulation(
            LyricsMotion.WAVE_SPRING_JUMP_HZ, LyricsMotion.WAVE_SPRING_JUMP_DAMPING);
    private final LyricsMotion.SpringSimulation bufferSpring = new LyricsMotion.SpringSimulation(
            LyricsMotion.WAVE_SPRING_BUFFER_HZ, LyricsMotion.WAVE_SPRING_BUFFER_DAMPING);
    /**
     * The landscape page's PanelTimeline heights (Phase 97, decision 4): the drawn bar is 1.7% of
     * the page's height, 2.3% while a drag engages it (LyricsControls.kt:1120-1121), for BOTH
     * styles - the wavy keeps its wave shape and the glass keeps its capsule, each re-fitted, the
     * engage tween staying Phase 69's 280 ms overshoot toward the landscape heights. Zero means
     * portrait: every style draws its own heights. The override changes the drawn height only -
     * the touch box keeps its measured dp(40), or a 6 dp bar would be unseekable (the app's
     * BAR_TOUCH_HEIGHT 32 dp spills over the thin bar deliberately, TimelineRow's beside branch).
     */
    private float landscapeBarHeight;
    private float landscapeBarDragging;
    // A tap seeks where it went down; only sideways travel past the slop is a drag. The
    // difference decides the haptic moments and, under glass, the thickness bounce.
    private float downX;
    private boolean slopPassed;
    private final int touchSlop;

    public WavySeekBar(Context context) {
        super(context);
        // The handle's width starts at its rest value; a fresh spring sits at 0 and the first
        // frame would draw a zero-width pill.
        handleSpring.resetTo(dpf2(LyricsMotion.HANDLE_W_DP));
        wavePaint.setStyle(Paint.Style.STROKE);
        wavePaint.setStrokeWidth(dp(4));
        wavePaint.setStrokeCap(Paint.Cap.ROUND);
        wavePaint.setStrokeJoin(Paint.Join.ROUND);
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(dp(4));
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        glassTrackPaint.setColor(0x1A000000); // rgba(0,0,0,.1)
        glassEdgePaint.setColor(0x29FFFFFF); // rgba(255,255,255,.16)
        glassEdgePaint.setStyle(Paint.Style.STROKE);
        glassEdgePaint.setStrokeWidth(dpf2(1f));
        glassFillPaint.setColor(0xFFFFFFFF);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    /** The landscape bar heights in px; 0 restores each style's own (see the field's javadoc). */
    public void setLandscapeBarHeights(float restPx, float dragPx) {
        if (landscapeBarHeight == restPx && landscapeBarDragging == dragPx) {
            return;
        }
        landscapeBarHeight = restPx;
        landscapeBarDragging = dragPx;
        if (restPx > 0f) {
            // Ease to the landscape rest height through the existing tween, so a rotate lands
            // the bar at its new fit instead of popping; the drag retargets come from the touches.
            beginThickness(restThickness());
        } else {
            glassThickness = dpf2(10f);
            glassThicknessRunning = false;
        }
        // The capsule cache carries the thickness in its key; a rotate re-fits it either way.
        glassPathW = -1f;
        glassPathHalf = -1f;
        invalidate();
    }

    /** The landscape bar's drawn rest height in px (0 while portrait): the layout pass reads it
     *  to place the timeline block and the dock text at the app's rhythm, whose row is as tall
     *  as the bar itself - not the touch box this view keeps for the drag. */
    public float getLandscapeBarHeight() {
        return landscapeBarHeight;
    }

    /** The bar's rest thickness in px: the landscape override or the style's own. */
    private float restThickness() {
        if (landscapeBarHeight > 0f) {
            return landscapeBarHeight;
        }
        return PlayerConfig.effectiveProgressStyle() != PlayerConfig.PROGRESS_WAVY
                ? dpf2(10f) : dp(4);
    }

    /** The bar's engaged thickness in px: the landscape override or the style's own. */
    private float dragThickness() {
        if (landscapeBarHeight > 0f) {
            return landscapeBarDragging;
        }
        return PlayerConfig.effectiveProgressStyle() != PlayerConfig.PROGRESS_WAVY
                ? dpf2(14f) : dp(4);
    }

    /**
     * Phase 121 r14: the sheet's shared glass backdrop and the capsule's tint colour — the
     * Liquid/Frosted stops draw the buttons' engine on the bar's capsule (the refraction, or
     * the blur + tint), while the hand-drawn Glass stop and the Wavy one never touch it. The
     * tint colour rides the palette (the queue pill's tonal precedent); on/off is the
     * Cover-palette-tint switch, read inside the fill at draw.
     */
    private GlassBackdrop glassBackdrop;
    private GlassFillDrawable barGlass;
    private int glassTintColor;
    /** The backdrop offset's reusable pair (the engine branch reads it per draw). */
    private final int[] glassBarOffset = new int[2];

    public void setGlass(GlassBackdrop backdrop) {
        glassBackdrop = backdrop;
        invalidate();
    }

    public void setGlassTint(int color) {
        glassTintColor = color;
        invalidate();
    }

    public void setDelegate(Delegate delegate) {
        this.delegate = delegate;
    }

    public void setColors(int active, int inactive) {
        wavePaint.setColor(active);
        fillPaint.setColor(active);
        trackPaint.setColor(inactive);
        // The loaded segment sits one brightness step over the track - the app's
        // blendARGB(trackColor, waveColor, 0.35) in both of its colour paths (13.1.1
        // PlayerColors.java:126 theme, :150 seed).
        bufferPaint.setColor(ColorUtils.blendARGB(inactive, active, LyricsMotion.BUFFER_BLEND));
        // The reader's divergence from the app: the glass fill carries the wavy bar's own active
        // colour as it creeps, not the reference's white. The capsule and its inner edge keep
        // the app's fixed inks over the blurred field.
        glassFillPaint.setColor(active);
        glassBufferPaint.setColor(active);
        glassBufferPaint.setAlpha((int) (255 * LyricsMotion.BUFFER_BLEND));
        invalidate();
    }

    public void setMaxAmplitude(float px) {
        maxAmplitude = px;
        invalidate();
    }

    /**
     * The app's jump glide (:226-228): a seek or track change of 0.05 or more springs the
     * playhead from its drawn position to the new one instead of snapping - the offset starts
     * at the distance and glides to 0. Small steps (the progress ticker) shift the base and let
     * a running glide continue; a drag owns the playhead and skips the glide entirely.
     */
    public void setProgress(float value) {
        float next = Math.max(0f, Math.min(1f, value));
        if (progress == next) {
            return;
        }
        if (!dragging && isAttachedToWindow() && Math.abs(progress - next) >= 0.05f) {
            jumpSpring.resetTo(progress + jumpSpring.value() - next);
            jumpSpring.setGoal(0f, false);
        }
        progress = next;
        if (!dragging) {
            invalidate();
        }
    }

    /**
     * The loaded amount's target, 0..1 raw. The app's sheet feeds x1000 for its integer
     * minVisibleChange (MusicPlayerSheet.java:2732); our spring has no such knob and the raw
     * scale settles at 0.05% - invisible on any real track. The glide lives here in the view's
     * buffer spring so the redraw cycle stays unified with the draw; the sheet only writes goals.
     */
    public void setBufferedGoal(float value) {
        float goal = Math.max(0f, Math.min(1f, value));
        if (bufferSpring.goal() != goal) {
            bufferSpring.setGoal(goal, false);
            invalidate();
        }
    }

    public float getProgress() {
        return dragging ? dragProgress : progress;
    }

    /**
     * Playing flips the amplitude spring's target; {@code speed} scales the phase travel - the
     * app's setPlaying(z, f, z2) (:285-310) clamps its speed at 0.1 here and min(..., 2) at the
     * draw. A speed-only update just writes the field, no re-animation.
     */
    public void setPlaying(boolean value, float speed) {
        playbackSpeed = Math.max(0.1f, speed);
        if (playing != value) {
            playing = value;
            lastFrame = 0;
            invalidate();
        }
    }

    public boolean isDragging() {
        return dragging;
    }

    // The line's 2 dp insets (the app's getLineStart/getLineEnd :280-281; was 3 dp).
    private float left() {
        return dpf2(LyricsMotion.LINE_INSET_DP);
    }

    private float right() {
        return getWidth() - dpf2(LyricsMotion.LINE_INSET_DP);
    }

    private float progressAt(float x) {
        float w = right() - left();
        if (w <= 0) {
            return 0;
        }
        return Math.max(0f, Math.min(1f, (x - left()) / w));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                downX = event.getX();
                slopPassed = false;
                // The app cancels a running jump glide on touch-down (:308-311) and thins the
                // handle pill to its 2 dp drag width (the spring rides it back on release).
                jumpSpring.resetTo(0f);
                handleSpring.setGoal(dpf2(LyricsMotion.HANDLE_DRAG_W_DP), false);
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                dragProgress = progressAt(event.getX());
                // The app's three haptic moments - tap, drag start, release (TimelineRow).
                performHapticFeedback(Build.VERSION.SDK_INT >= 30
                        ? HapticFeedbackConstants.CONTEXT_CLICK : HapticFeedbackConstants.KEYBOARD_TAP);
                if (delegate != null) {
                    delegate.onSeekStart();
                    delegate.onSeekMove(dragProgress);
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging) {
                    if (!slopPassed && Math.abs(event.getX() - downX) > touchSlop) {
                        slopPassed = true;
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (drawsThickness()) {
                            beginThickness(dragThickness());
                        }
                    }
                    dragProgress = progressAt(event.getX());
                    if (delegate != null) {
                        delegate.onSeekMove(dragProgress);
                    }
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    if (slopPassed) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    if (drawsThickness()) {
                        beginThickness(restThickness());
                    }
                    handleSpring.setGoal(dpf2(LyricsMotion.HANDLE_W_DP), false);
                    dragging = false;
                    progress = dragProgress;
                    if (delegate != null) {
                        delegate.onSeekEnd(progress, true);
                    }
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) {
                    handleSpring.setGoal(dpf2(LyricsMotion.HANDLE_W_DP), false);
                    dragging = false;
                    if (drawsThickness()) {
                        beginThickness(restThickness());
                    }
                    if (delegate != null) {
                        delegate.onSeekEnd(progress, false);
                    }
                    invalidate();
                }
                return true;
        }
        return super.onTouchEvent(event);
    }

    /** True when the drawn thickness moves at all: the glass family, or the landscape override. */
    private boolean drawsThickness() {
        return landscapeBarHeight > 0f || PlayerConfig.effectiveProgressStyle() != PlayerConfig.PROGRESS_WAVY;
    }

    /**
     * The app's 280 ms overshoot tween toward a thickness (TimelineRow's Bar): the glass
     * capsule's 10/14 dp in portrait, and in landscape both styles' bar toward the PanelTimeline
     * heights (decision 4) — the wavy's stroke rides the same animated thickness there.
     */
    private void beginThickness(float to) {
        if (glassThickness == to) {
            return;
        }
        glassThicknessFrom = glassThickness;
        glassThicknessTo = to;
        glassThicknessAt = SystemClock.elapsedRealtime();
        glassThicknessRunning = true;
        invalidate();
    }

    public void configChanged() {
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        stepThickness();
        long now = SystemClock.elapsedRealtime();
        float dt = lastFrame == 0 ? 0.016f : Math.min(0.05f, (now - lastFrame) / 1000f);
        lastFrame = now;
        // The four springs step BEFORE the style split (the 1.12.217 fix): the buffer glide and
        // the jump glide feed the glass draw too, and stepping only in the wave branch left
        // their values frozen at 0 there - the glass loaded tint never appeared, and the never-
        // settling buffer spring kept the glass tail posting forever. The swell chases its
        // playing/power-saving target ("Wavy progress" stills the line by retargeting it to 0,
        // the same draw-time read as the ring; effectOn also folds in Telegram's power saving),
        // and every unsettled spring extends the redraw tail - the Phase 65A idle contract.
        amplitudeSpring.setGoal((playing && PlayerConfig.effectOn(PlayerConfig.isPerfProgress()))
                ? maxAmplitude : 0f, false);
        amplitudeSpring.step(dt);
        handleSpring.step(dt);
        jumpSpring.step(dt);
        bufferSpring.step(dt);
        int barStyle = PlayerConfig.effectiveProgressStyle();
        if (barStyle != PlayerConfig.PROGRESS_WAVY) {
            drawGlass(canvas, barStyle);
            return;
        }
        float amplitude = amplitudeSpring.value();
        if (amplitude > 0f) {
            // The app's advancePhase (:436-447): 24 dp of phase per second at 1x, reactive to
            // the playback speed, crests travelling leftward - sin(x * k + phase), where the
            // old minus sign sent them right. dt is already clamped to 0.05 above. The bpm
            // factor is Phase 102's deferred hook (Phase 105): the audible tempo normalized
            // to 120 BPM, clamped to half–double — 120 BPM reads exactly like today, no
            // locked tempo falls back to 1.0.
            phase = (phase + dt * TAU * LyricsMotion.WAVE_PHASE_SPEED_DP
                    * Math.min(playbackSpeed, 2f) * RhythmController.barBpmFactor()
                    / LyricsMotion.WAVELENGTH_DP) % TAU;
        }

        // In landscape the wave rides the animated thickness (decision 4): the same tween the
        // glass capsule uses drives the stroke, so the engage eases through the 280 ms overshoot.
        float stroke = landscapeBarHeight > 0f ? glassThickness : dp(4);
        wavePaint.setStrokeWidth(stroke);
        trackPaint.setStrokeWidth(stroke);
        bufferPaint.setStrokeWidth(stroke);

        float cy = getHeight() / 2f;
        float left = left();
        float right = right();
        // The drawn playhead carries the jump glide's offset (the app's onDraw :427-429) - a
        // sprung seek lands by gliding, in this style and in the glass one below.
        float p = dragging ? dragProgress
                : Math.max(0f, Math.min(1f, progress + jumpSpring.value()));
        float handleW = handleSpring.value();
        // The notch around the handle (the app's margin :455): nothing is drawn within
        // handleWidth/2 + 4 dp of the playhead on either side.
        float margin = handleW / 2f + dpf2(LyricsMotion.HANDLE_MARGIN_DP);
        float x = left + p * (right - left);

        // The three zones, drawn track -> buffer -> wave (the app's drawWave :449-507): the
        // track from the playhead's notch to the line end, the loaded amount one brightness
        // step up between the playhead and the loaded edge - collapsing once the playhead
        // reaches or passes it, dragging past the buffer included (the max(buffered, p) term) -
        // and the waved run drawn last so it overlays its whole span.
        float startX = Math.min(right, x + margin);
        if (startX < right) {
            // The loaded-amount switch (walk r16, r19's fix): off, the track draws its whole
            // remaining run regardless of the buffer's reach — the old gate tied the track to
            // the buffer's end, so a fully-loaded track with the switch off drew nothing past
            // the playhead. On, today's behaviour: the dim track under the bright buffer,
            // skipping only where the buffer covers to the end.
            if (PlayerConfig.isBarLoadedFillEnabled()) {
                float bufferEndX = left + Math.max(bufferSpring.value(), p) * (right - left);
                if (right - bufferEndX >= 0.5f) {
                    canvas.drawLine(startX, cy, right, cy, trackPaint);
                }
                if (bufferEndX > startX) {
                    canvas.drawLine(startX, cy, bufferEndX, cy, bufferPaint);
                }
            } else {
                canvas.drawLine(startX, cy, right, cy, trackPaint);
            }
        }
        float waveEnd = x - margin;
        if (waveEnd > left) {
            // The amplitude profile is the song fraction (:481-485): flat at the very start and
            // end of the song, full through the middle - not a distance ramp.
            float fade;
            if (p < LyricsMotion.WAVE_FADE_FRACTION) {
                fade = p / LyricsMotion.WAVE_FADE_FRACTION;
            } else if (p > 1f - LyricsMotion.WAVE_FADE_FRACTION) {
                fade = (1f - p) / LyricsMotion.WAVE_FADE_FRACTION;
            } else {
                fade = 1f;
            }
            float effAmplitude;
            boolean landscapeWave = landscapeBarHeight > 0f;
            if (landscapeWave) {
                // Landscape yields to the thin PanelTimeline bar (the reader's 2026-11-03 call:
                // the app-exact full-length run reads too heavy there - "the size and thickness
                // of the waves ... too much, sizing closer to before, everything fits well").
                // The amplitude scales to 0.3 of the bar's height and the pre-102 envelope
                // returns below - the span ramp and the 8 dp end-damps - so the wave swells
                // only mid-span, sits flat at both ends and pokes a fraction of what a
                // full-height run would. Portrait keeps the app-exact fraction profile.
                float scaled = Math.min(amplitude, landscapeBarHeight * 0.3f);
                float span = waveEnd - left;
                float ramp = Math.max(0f, Math.min(1f, (span - dp(18)) / dp(32)));
                effAmplitude = scaled * ramp * Math.max(0f, Math.min(1f, fade));
            } else {
                effAmplitude = amplitude * Math.max(0f, Math.min(1f, fade));
            }
            if (effAmplitude < LyricsMotion.WAVE_FLAT_PX) {
                canvas.drawLine(left, cy, waveEnd, cy, wavePaint);
            } else {
                path.rewind();
                float k = TAU / dpf2(LyricsMotion.WAVELENGTH_DP);
                float step = dpf2(LyricsMotion.WAVE_SAMPLE_DP);
                boolean first = true;
                for (float px = left; ; px += step) {
                    boolean last = px >= waveEnd;
                    float cx = last ? waveEnd : px;
                    float damp = 1f;
                    if (landscapeWave) {
                        // The pre-102 end-damps: the wave tapers into both ends over 8 dp, so
                        // the row's edges read as the clean bar line, not a crest.
                        float distStart = cx - left;
                        float distEnd = waveEnd - cx;
                        if (distStart < dp(8)) {
                            damp = Math.min(damp, distStart / dp(8));
                        }
                        if (distEnd < dp(8)) {
                            damp = Math.min(damp, distEnd / dp(8));
                        }
                    }
                    float y = cy + effAmplitude * damp * (float) Math.sin(cx * k + phase);
                    if (first) {
                        path.moveTo(cx, y);
                        first = false;
                    } else {
                        path.lineTo(cx, y);
                    }
                    if (last) {
                        break;
                    }
                }
                canvas.drawPath(path, wavePaint);
            }
        }
        // The handle is the app's pill (:513-522): the sprung width by 18 dp, radius = width/2,
        // in the wave colour, thinned to 2 dp while a drag is down and sprung back on release.
        // In landscape the thumb keeps the Phase 97 clearance fit - the height is the drawn bar
        // plus the wave's swing and a little air - with the sprung width riding the same drag;
        // the swing it clears is the landscape wave's own (0.3 of the bar, see the wave block),
        // so the marker shrinks with the calmer wave instead of towering over it.
        float clearance = landscapeBarHeight > 0f
                ? Math.min(maxAmplitude, landscapeBarHeight * 0.3f)
                : maxAmplitude;
        float thumbHalf = landscapeBarHeight > 0f
                ? (stroke + clearance * 2f + dpf2(6f)) / 2f
                : dpf2(LyricsMotion.HANDLE_H_DP) / 2f;
        rect.set(x - handleW / 2f, cy - thumbHalf, x + handleW / 2f, cy + thumbHalf);
        canvas.drawRoundRect(rect, handleW / 2f, handleW / 2f, fillPaint);

        // Every unsettled spring extends the redraw tail; paused at rest with everything
        // settled, the loop stops (the Phase 65A idle contract). The raw-amplitude term rides
        // only while playing: paused, the spring's closed-form decay asymptotes toward the goal
        // and stalls at the denormal 1.4E-45 (the Phase 119 probe's own numbers), where a bare
        // `> 0f` stays true forever and the tail posted every frame - the paused drain the walk
        // caught. Paused, settled() is the convergence test; the visible-swing region it does
        // not cover is already inside !settled().
        if ((playing && amplitude > 0f) || !amplitudeSpring.settled() || !handleSpring.settled()
                || !jumpSpring.settled() || !bufferSpring.settled() || glassThicknessRunning) {
            postInvalidateOnAnimation();
        } else {
            lastFrame = 0;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        // The app cancels its springs and snaps to the defaults on detach (:396-412): no glide
        // continues across a background round, and the next attach starts from the settled state.
        jumpSpring.resetTo(0f);
        bufferSpring.resetTo(bufferSpring.goal());
        amplitudeSpring.resetTo(playing ? maxAmplitude : 0f);
        handleSpring.resetTo(dpf2(LyricsMotion.HANDLE_W_DP));
    }

    /** Advances the shared thickness tween (the glass capsule, and the wavy's landscape stroke). */
    private void stepThickness() {
        if (glassThicknessRunning) {
            float t = (SystemClock.elapsedRealtime() - glassThicknessAt)
                    / (float) LyricsMotion.PROGRESS_GLASS_TWEEN_MS;
            if (t >= 1f) {
                glassThicknessRunning = false;
                glassThickness = glassThicknessTo;
            } else if (t > 0f) {
                glassThickness = glassThicknessFrom + (glassThicknessTo - glassThicknessFrom)
                        * LyricsMotion.CubicBezier.evaluate(LyricsMotion.PROGRESS_GLASS_CURVE, t);
            }
        }
    }

    /**
     * The app's TimelineRow bar (LyricsControls.kt:1131): a capsule 10 dp tall, 14 dp while a
     * drag engages it, its inner edge a 1 dp white stroke, and the progress a full-width white
     * rect clipped to the capsule - the fill's flat edge is the marker, there is no thumb. The
     * wave machinery does not run at all in this style: no amplitude ease, no phase advance, and
     * no redraw tail, so an idle glass bar costs zero frames. In landscape the capsule carries
     * the PanelTimeline heights through the same thickness field (decision 4).
     */
    private void drawGlass(Canvas canvas, int barStyle) {
        boolean engine = (barStyle == PlayerConfig.PROGRESS_LIQUID
                || barStyle == PlayerConfig.PROGRESS_FROSTED) && glassBackdrop != null;
        float cy = getHeight() / 2f;
        float left = left();
        float right = right();
        float w = right - left;
        float half = glassThickness / 2f;
        if (glassPathW != w || glassPathHalf != half) {
            rect.set(left, cy - half, right, cy + half);
            glassPath.rewind();
            glassPath.addRoundRect(rect, half, half, Path.Direction.CW);
            // The stroke rides half a pixel inside the capsule edge, the way a Compose border
            // draws inside its own bounds.
            float inset = dpf2(0.5f);
            float edgeHalf = Math.max(0f, half - inset);
            rect.set(left + inset, cy - half + inset, right - inset, cy + half - inset);
            glassEdgePath.rewind();
            glassEdgePath.addRoundRect(rect, edgeHalf, edgeHalf, Path.Direction.CW);
            glassPathW = w;
            glassPathHalf = half;
        }

        // The drawn playhead carries the jump glide's offset here too, so a sprung seek lands
        // by gliding in both styles.
        float p = dragging ? dragProgress
                : Math.max(0f, Math.min(1f, progress + jumpSpring.value()));
        if (engine) {
            // The buttons' engine on the capsule (walk r14): the fill samples the shared
            // backdrop through this bar's live position, re-records on every draw (the
            // owner invalidates ride the warp's tick), and carries the rim per the host's
            // glass-outline setting — the hand-drawn track and edge ring stay out of its way.
            if (barGlass == null) {
                barGlass = new GlassFillDrawable(glassBackdrop);
                glassBackdrop.registerOwner(this);
            }
            barGlass.setLiquidStyle(barStyle == PlayerConfig.PROGRESS_LIQUID);
            barGlass.setShape(Math.round(left), Math.round(cy - half),
                    Math.round(right), Math.round(cy + half), half, half);
            // §AQ: the governor folds the canvas drop — the drop reads the bar's switch OFF
            // while a canvas is up (the exact settings-off look), the sheet's flag flip
            // re-inks this draw so the fill re-records.
            barGlass.setTint(glassTintColor, GlassFillDrawable.TINT_ALPHA);
            barGlass.setTintGovernor(PlayerConfig.isBarTintEnabled()
                    && !GlassFillDrawable.isTintDropActive());
            // The capsule's own top-left in root space: the view's offset plus the shape's
            // local seat (the bar's shape spans left..right at cy-half — unlike the buttons,
            // whose shapes start at their view origins), or the sample reads displaced.
            glassBackdrop.offsetOf(this, glassBarOffset);
            barGlass.setSourceOffset(glassBarOffset[0] + left, glassBarOffset[1] + cy - half);
            barGlass.draw(canvas);
        } else {
            canvas.drawPath(glassPath, glassTrackPaint);
        }
        int save = canvas.save();
        canvas.clipPath(glassPath);
        canvas.drawRect(left, 0f, left + p * w, getHeight(), glassFillPaint);
        // The loaded amount, the reader's glass cut of the app's buffer zone: the fill's own
        // colour at 35% alpha from the playhead to the loaded edge - the fill's flat edge stays
        // the marker against the tint. The capsule clip above is what keeps it from ever
        // spilling out of the bar; dragging past the loaded edge collapses it. The
        // loaded-amount switch (walk r16) gates it like the wavy buffer zone.
        float buffered = bufferSpring.value();
        if (PlayerConfig.isBarLoadedFillEnabled() && buffered > p) {
            canvas.drawRect(left + p * w, 0f, left + buffered * w, getHeight(), glassBufferPaint);
        }
        canvas.restoreToCount(save);
        // The stroke goes over the fill, so the inner edge stays a full ring while the white
        // creeps — the hand-drawn stop only; the engine stops wear the host's rim instead.
        if (!engine) {
            canvas.drawPath(glassEdgePath, glassEdgePaint);
        }

        // The jump glide and the loaded glide keep the glass bar alive too - without them a
        // mid-glide frame would freeze on the last draw. Idle (everything settled), the loop
        // stops and the frame clock resets, like the wave branch.
        if (glassThicknessRunning || !jumpSpring.settled() || !bufferSpring.settled()) {
            postInvalidateOnAnimation();
        } else {
            lastFrame = 0;
        }
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.SeekBar");
        info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0, 100, getProgress() * 100f));
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
            float value = Math.max(0f, Math.min(1f, progress + (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 0.05f : -0.05f)));
            setProgress(value);
            if (delegate != null) {
                delegate.onSeekEnd(value, true);
            }
            invalidate();
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }
}
