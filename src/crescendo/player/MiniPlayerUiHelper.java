package crescendo.player;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.animation.AnimationUtils;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLObject;
import org.telegram.ui.ActionBar.ActionBarMenuSlider;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedLinearLayout;
import org.telegram.ui.Components.AudioPlayerAlert;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.ChatActivityTopPanelLayout;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.DialogsActivityTopPanelLayout;
import org.telegram.ui.Components.FragmentContextView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.PlayPauseDrawable;
import org.telegram.ui.Components.RLottieImageView;
import org.telegram.ui.Components.SpeedIconDrawable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Predicate;

/**
 * Phase 114: the 13.1.1 app's own mini layer, ported from
 * {@code com.exteragram.messenger.player.mini.MiniPlayerUiHelper} (jadx,
 * {@code exteraGram-13.1.1/jadx-out/}). The strategy is the app's, not the old cards': this is
 * not a view but a <b>restyler of the host's {@link FragmentContextView}</b> - it hides the
 * classic children, re-slots the speed and silent buttons, adds the cover, the two title rows
 * and the three 36 dp control slots, and draws the wave progress ring around the play button.
 * PlayerHook plays the role the 13.1.1 host plays for its own helper: every call site the host
 * gates on its {@code miniPlayer} field ({@code checkPlayer}/{@code dispatchDraw}/
 * {@code onMeasure}/touch/{@code updateColors}) is mirrored by an Xposed hook that calls into
 * this class when OUR helper is attached and the host's own is null (the stand-down guard -
 * when the reader flips the host's {@code newPlayerStyle} on, its helper attaches first inside
 * {@code checkPlayer} and ours never does; on 12.x the host field does not exist at all, so the
 * guard can never fire there).
 *
 * <p>Deliberate divergences from the app source, each forced by our host boundary:</p>
 * <ul>
 * <li>Colors come from our {@link PlayerColors} palette (the Phase 110 role set pending) via
 *     the {@link PlayerArt} seed instead of {@code CoverColorExtractor}/{@code CoverColorsWait}
 *     /{@code PlayerColors.getMiniPlayer*}: a missing seed shows the theme accent now and the
 *     cover colors when {@link PlayerArt#requestSeed} delivers - no 1000 ms block.</li>
 * <li>The Colored mini player switch is the app's {@code playerMiniCoverColors}: a pure tint
 *     toggle (the reader's walk, 2026-11-05), read in {@code resolveColors} - the restyled
 *     mini itself replaces both surfaces unconditionally (main screen always, a chat under
 *     Bar in chats), so there is no existence flag to consult.</li>
 * <li>The wave stills under the Effects group's <b>Wavy ring</b> aggregate
 *     ({@code effectOn(isPerfRing())} - the same gate the retired RingPlayButton drew by): the
 *     factor's target and the draw-time flag both fold it in, so a mid-song flip settles the
 *     wave to a flat progress arc instead of vanishing it, and the 10 ms invalidate loop dies
 *     with it.</li>
 * <li>{@code setPanelLayoutAnimationSkipped} and {@code DialogsActivityTopPanelLayout
 *     .getDefaultRadiusDp} exist only on 13.1.1 (javap on the 12 jar) - both ride guarded
 *     reflection and degrade to "no skip"/18 dp, which is the app's own default radius.</li>
 * <li>The swipe-to-dismiss gesture is wired by the 13.1.1 host's {@code onInterceptTouchEvent}/
 *     {@code onTouchEvent} overrides; 12.x's FCV overrides neither (javap), so the hooks cannot
 *     resolve there and the gesture is 13.1.1-only - the one behaviour a 12.x host does not
 *     get. Everything else (restyle, bind, ring, colors, height 48) is version-independent.</li>
 * <li>The Outside-the-player marquee drives the platform marquee on the switcher's two
 *     {@code TextView}s (they are created once and reused for every swap) - the app's mini
 *     never marquees, so this is our Phase 70 contract layered on the ported geometry.</li>
 * </ul>
 */
public class MiniPlayerUiHelper {

    private int accentColor;
    private boolean active;
    // Phase 130: the host style the updateStyle mirror last applied, seeded at attach. The
    // guard that keeps the per-checkPlayer-pass updateStyle calls - whose host body
    // early-returns on an unchanged style but whose Xposed hook still fires - from
    // re-running the nine-view apply, whose speed/silent setLayoutParams would churn on
    // every playback tick.
    public int lastHostStyle = -1;
    private MessageObject boundMessage;
    private int closeColor;
    private final ImageView closeIcon;
    private boolean closeMode;
    private float closeProgress;
    private final SpringAnimation closeSpring;
    private float collapseFrom;
    private final SpringAnimation collapseSpring;
    // Phase 118: the background surface's own gate - master on, its switch on, a live seed.
    // The old coverTinted bundled this with the close and title colors; the four-section
    // split gives each its own switch and this flag keeps only the surface.
    private boolean bgTinted;
    private final CoverView coverView;
    private boolean darkSurface;
    private float displayedProgress;
    private final FrameLayout host;
    private float lastProgress;
    private long lastWaveFrame;
    // Phase 149 F10: the last resolve's complete input set — the seed (or, seedless, the
    // theme fallback's own value: themeSeed reads the monet state, the theme accent and its
    // candidate keys, so the fallback value is the fingerprint), the dark flag, the four
    // section switches and the three theme keys the resolution reads directly. updateColors
    // no-ops while the set matches: a re-resolve is the fromSeed tonal pipeline and the LAB
    // derivations per bind, and the writes below re-ink ~20 views for identical values. The
    // theme colors are in the set on purpose — a day/night flip moves them without moving the
    // seed or the switches, and a stale mini would keep the old inks until the next bind.
    private String lastResolveInputs;
    private final ExpressiveStateDrawable nextBackground;
    private final FrameLayout nextButton;
    private final RLottieImageView nextIcon;
    private int placeholderColor;
    private final ExpressiveStateDrawable playBackground;
    private final ImageView playButton;
    private final PlayPauseDrawable playPauseDrawable;
    private boolean playing;
    private final ExpressiveStateDrawable prevBackground;
    private final RLottieImageView prevButton;
    private float previousTarget;
    private float resetFrom;
    private long resetStart;
    private final Theme.ResourcesProvider resourcesProvider;
    private final Paint ringPaint;
    private final RectF ringRect;
    private int ringTrackColor;
    private View selectorView;
    // Ours, replacing the app's setOnColorsChanged host callback: updateColors tints the
    // classic speed button itself (the 13.1.1 host does it through applyMiniPlayerAccent,
    // a call our stand-down never receives).
    private final ExpressiveStateDrawable silentBackground;
    private View silentButton;
    private ImageView silentImage;
    private LegacyState silentLegacy;
    private ColorFilter silentLegacyFilter;
    // Phase 154 walk r2: the speed button wears the HOST's own selector recipe - the reader's
    // reference ("only the X and the speed have that; the speed has a smaller one") - tinted
    // to our accent and rebuilt on every resolve, so it is not the shared capsule drawable
    // and cannot be final.
    private Drawable speedBackground;
    private View speedButton;
    private LegacyState speedLegacy;
    // Phase 154 walk r2: our hold menu replaces the host's themed submenu (the reader's
    // palette-popup call). The host's own long-click is captured at activation for the
    // classic hand-back and restored at deactivation; the open popup's reference rides the
    // re-hold guard and the deactivate dismissal.
    private View.OnLongClickListener speedHostLongClick;
    private ItemOptions speedPopup;
    // Phase 154 walk r2: the resolve's full palette, stashed for the hold popup's surface
    // and track roles (accentColor alone does not carry surfaceContainer/text).
    private PlayerColors resolvedPalette;
    private int subtitleColor;
    private final AudioPlayerAlert.ClippingTextViewSwitcher subtitleView;
    private ValueAnimator surfaceAnimator;
    private int surfaceColor;
    private int surfaceTarget;
    private View surfaceView;
    private boolean swipeClosing;
    private float swipeCollapse;
    private float swipeDownX;
    private float swipeDownY;
    private boolean swipeDragging;
    private float swipeOffset;
    private final SpringAnimation swipeSpring;
    private float swipeStartOffset;
    private boolean swipeTracking;
    private VelocityTracker swipeVelocity;
    private int titleColor;
    private final AudioPlayerAlert.ClippingTextViewSwitcher titleView;
    private final int touchSlop;
    private boolean voice;
    private float waveFactor;
    private final Path wavePath;
    private float wavePhase;
    private final SpringAnimation waveSpring;
    // Ours: the Wavy-ring gate's last seen state, so a mid-song flip eases the factor to 0
    // through the same spring a pause would use, once, instead of every frame.
    private boolean waveGateOn = true;

    public MiniPlayerUiHelper(FrameLayout frameLayout, Theme.ResourcesProvider resourcesProvider) {
        Paint paint = new Paint(1);
        this.ringPaint = paint;
        this.wavePath = new Path();
        this.ringRect = new RectF();
        this.host = frameLayout;
        this.resourcesProvider = resourcesProvider;
        final Context context = frameLayout.getContext();
        resolveColors();
        CoverView coverView = new CoverView(context, imageReceiver -> requestCoverColors());
        this.coverView = coverView;
        frameLayout.addView(coverView, LayoutHelper.createFrame(36, 36.0f, 51, 6.0f, 6.0f, 0.0f, 0.0f));
        AudioPlayerAlert.ClippingTextViewSwitcher clippingTextViewSwitcher = new AudioPlayerAlert.ClippingTextViewSwitcher(context) {
            @Override
            public TextView createTextView() {
                return createLine(context, 14, true);
            }
        };
        this.titleView = clippingTextViewSwitcher;
        frameLayout.addView(clippingTextViewSwitcher, LayoutHelper.createFrame(-1, 20.0f, 51, 50.0f, 6.0f, 122.0f, 0.0f));
        AudioPlayerAlert.ClippingTextViewSwitcher clippingTextViewSwitcher2 = new AudioPlayerAlert.ClippingTextViewSwitcher(context) {
            @Override
            public TextView createTextView() {
                return createLine(context, 13, false);
            }
        };
        this.subtitleView = clippingTextViewSwitcher2;
        frameLayout.addView(clippingTextViewSwitcher2, LayoutHelper.createFrame(-1, 18.0f, 51, 50.0f, 24.0f, 122.0f, 0.0f));
        RLottieImageView rLottieImageView = new RLottieImageView(context);
        this.prevButton = rLottieImageView;
        ImageView.ScaleType scaleType = ImageView.ScaleType.CENTER;
        rLottieImageView.setScaleType(scaleType);
        rLottieImageView.setAnimation(R.raw.player_prev, 16, 16);
        this.prevBackground = createBackground();
        rLottieImageView.setBackground(this.prevBackground);
        rLottieImageView.setContentDescription(LocaleController.getString(R.string.AccDescrPrevious));
        rLottieImageView.setOnClickListener(view -> {
            if (MediaController.getInstance().getPlayingMessageObject() == null) {
                return;
            }
            MediaController.getInstance().playPreviousMessage();
            this.prevButton.setProgress(0.0f);
            this.prevButton.playAnimation();
        });
        frameLayout.addView(rLottieImageView, createSlot(0));
        ImageView imageView = new ImageView(context);
        this.playButton = imageView;
        imageView.setScaleType(scaleType);
        PlayPauseDrawable playPauseDrawable = new PlayPauseDrawable(14);
        this.playPauseDrawable = playPauseDrawable;
        imageView.setImageDrawable(playPauseDrawable);
        this.playBackground = createBackground();
        imageView.setBackground(this.playBackground);
        imageView.setOnClickListener(view -> {
            MediaController mediaController = MediaController.getInstance();
            MessageObject playingMessageObject = mediaController.getPlayingMessageObject();
            if (playingMessageObject == null) {
                return;
            }
            // The app's play pair routes the playing case through a startAudioAgain lambda;
            // our surfaces have always used the plain pauseMessage toggle (the old cards'
            // button, the same pair the classic FCV button drives) - same net effect.
            if (mediaController.isMessagePaused()) {
                mediaController.playMessage(playingMessageObject);
            } else {
                mediaController.pauseMessage(playingMessageObject);
            }
        });
        frameLayout.addView(imageView, createSlot(1));
        FrameLayout frameLayout2 = new FrameLayout(context);
        this.nextButton = frameLayout2;
        this.nextBackground = createBackground();
        frameLayout2.setBackground(this.nextBackground);
        RLottieImageView rLottieImageView2 = new RLottieImageView(context);
        this.nextIcon = rLottieImageView2;
        rLottieImageView2.setScaleType(scaleType);
        rLottieImageView2.setAnimation(R.raw.player_prev, 16, 16);
        rLottieImageView2.setRotation(180.0f);
        frameLayout2.addView(rLottieImageView2, LayoutHelper.createFrame(-1, -1.0f));
        ImageView imageView2 = new ImageView(context);
        this.closeIcon = imageView2;
        imageView2.setScaleType(scaleType);
        imageView2.setImageResource(R.drawable.ic_close_white);
        frameLayout2.addView(imageView2, LayoutHelper.createFrame(-1, -1.0f));
        frameLayout2.setOnClickListener(view -> onNextOrCloseClick());
        frameLayout.addView(frameLayout2, createSlot(2));
        this.silentBackground = createBackground();
        // The host's own speed-button blob (its updateColors ELSE stamp, verbatim recipe)
        // in our accent - resolveColors ran above, so the color is live.
        this.speedBackground = buildSpeedSelector();
        this.closeSpring = createSpring(0.6f, 800.0f, 0.002f, aFloat -> applyCloseProgress(aFloat));
        applyCloseProgress(0.0f);
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        this.swipeSpring = createSpring(0.9f, 700.0f, 1.0f, aFloat -> {
            this.swipeOffset = Math.max(0.0f, aFloat);
            applySwipeShrink();
        });
        this.collapseSpring = createSpring(1.0f, 700.0f, 0.002f, aFloat -> {
            this.swipeCollapse = Utilities.clamp01(aFloat);
            frameLayout.invalidate();
        });
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(AndroidUtilities.dpf2(2.5f));
        this.waveSpring = createSpring(1.0f, 380.0f, 0.002f, aFloat -> {
            this.waveFactor = Utilities.clamp01(aFloat);
            frameLayout.invalidate();
        });
        frameLayout.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                MiniPlayerUiHelper.this.coverView.setCoverRadius(AndroidUtilities.dp(MiniPlayerUiHelper.this.resolveCoverRadiusDp()));
                if (MiniPlayerUiHelper.this.active) {
                    MiniPlayerUiHelper.this.updateColors();
                    MiniPlayerUiHelper.this.requestCoverColors();
                }
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                MiniPlayerUiHelper.this.closeSpring.cancel();
                MiniPlayerUiHelper miniPlayerUiHelper = MiniPlayerUiHelper.this;
                miniPlayerUiHelper.applyCloseProgress(miniPlayerUiHelper.closeMode ? 1.0f : 0.0f);
                MiniPlayerUiHelper.this.waveSpring.cancel();
                MiniPlayerUiHelper miniPlayerUiHelper2 = MiniPlayerUiHelper.this;
                // The app hard-sets playing ? 1 : 0 (no gate exists for it); ours folds through
                // waveTarget - reattach only re-tints, nothing re-runs setPlaying until the next
                // bind, so a gate-blind write here left a full-amplitude frozen wave behind the
                // Phase 122 repro (wavy shape, frozen phase, progressing arc) until a rebind.
                miniPlayerUiHelper2.waveFactor = miniPlayerUiHelper2.waveTarget(miniPlayerUiHelper2.playing);
                MiniPlayerUiHelper.this.lastWaveFrame = 0L;
            }
        });
        setOwnViewsVisible(false);
        updateColors();
    }

    /** The app's {@code Material3Tokens.createSpring} - the shared spring factory, one for one. */
    private static SpringAnimation createSpring(float damping, float stiffness, float minVisibleChange, Utilities.Callback<Float> onUpdate) {
        SpringAnimation springAnimation = new SpringAnimation(new FloatValueHolder(0.0f));
        springAnimation.setMinimumVisibleChange(minVisibleChange);
        springAnimation.setSpring(new SpringForce(0.0f).setDampingRatio(damping).setStiffness(stiffness));
        springAnimation.addUpdateListener(new DynamicAnimation.OnAnimationUpdateListener() {
            @Override
            public void onAnimationUpdate(DynamicAnimation dynamicAnimation, float value, float velocity) {
                onUpdate.run(value);
            }
        });
        return springAnimation;
    }

    /** The app's {@code Material3Tokens.animate}: re-target a spring from an explicit start. */
    private static void animateSpring(SpringAnimation springAnimation, float from, float to) {
        springAnimation.cancel();
        springAnimation.setStartValue(from);
        springAnimation.getSpring().setFinalPosition(to);
        springAnimation.start();
    }

    /** The FCV this restyler wears - the hook side matches helpers to hosts by identity. */
    public FrameLayout getHost() {
        return this.host;
    }

    /** Phase 130: the outgrown unload's exit. A newer generation's layer owns the shared
     * classic children and the re-slotted speed/silent buttons, so this helper only takes
     * its own views off the host and touches nothing else. */
    public void removeFromHost() {
        this.host.removeView(this.coverView);
        this.host.removeView(this.titleView);
        this.host.removeView(this.subtitleView);
        this.host.removeView(this.prevButton);
        this.host.removeView(this.playButton);
        this.host.removeView(this.nextButton);
    }

    public void onStyleApplied(boolean z, View view, View view2, View view3, View view4, View view5, ImageView imageView, View view6, View view7, boolean restoreControls) {
        this.speedButton = view4;
        this.silentButton = view5;
        this.silentImage = imageView;
        ValueAnimator valueAnimator = this.surfaceAnimator;
        if (valueAnimator != null) {
            valueAnimator.cancel();
            this.surfaceAnimator = null;
        }
        this.surfaceColor = 0;
        this.surfaceTarget = 0;
        // The content container and the selector are kept un-null'd: the height sync below
        // needs them in the deactivate branch too, where the surface/selector fields go null.
        View contentHost = view6;
        View selectorHost = view7;
        if (!z) {
            view6 = null;
        }
        this.surfaceView = view6;
        if (!z) {
            view7 = null;
        }
        this.selectorView = view7;
        boolean z2 = this.active;
        this.active = z;
        if (z) {
            if (!z2) {
                this.speedLegacy = LegacyState.capture(view4);
                this.silentLegacy = LegacyState.capture(view5);
                this.silentLegacyFilter = imageView != null ? imageView.getColorFilter() : null;
            }
            // The app's host sizes its content container from getStyleHeight AFTER attaching
            // its helper (FCV:1408), so the 48 lands on the first pass; ours attaches in the
            // checkPlayer after-hook, after that line already ran with the classic 36 - and
            // updateStyle early-returns on an unchanged style, so it never re-runs. The
            // activation sets the same params itself and the deactivate hands the 36 back,
            // or the tint and the geometry stay stuck in a 36 container under a 48 shell.
            if (contentHost != null) {
                contentHost.setLayoutParams(LayoutHelper.createFrame(-1, 48.0f, 51, 0.0f, 0.0f, 0.0f, 0.0f));
            }
            if (view != null) {
                view.setVisibility(8);
            }
            if (view3 != null) {
                view3.setVisibility(8);
            }
            if (view2 != null) {
                view2.setVisibility(4);
            }
            if (view4 != null) {
                view4.setLayoutParams(createSlot(0));
                view4.setBackground(this.speedBackground);
                // Phase 154 walk r2: the hold opens OUR palette popup instead of the host's
                // themed submenu (the reader's replace call); the host's own listener is
                // captured once for the classic hand-back and restored at deactivation, so
                // the gate-off bar keeps its original long-press. View keeps the listener in
                // its hidden ListenerInfo (no public getter), so the capture reflects - and
                // a capture miss leaves the host's listener in place rather than overriding
                // it, which would strand the gate-off bar without its hold.
                if (this.speedHostLongClick == null) {
                    this.speedHostLongClick = capturedHostLongClick(view4);
                }
                if (this.speedHostLongClick != null) {
                    view4.setOnLongClickListener(v -> {
                        openSpeedPopup();
                        return true;
                    });
                }
            }
            if (view5 != null) {
                view5.setLayoutParams(createSlot(0));
                view5.setBackground(this.silentBackground);
            }
            setOwnViewsVisible(true);
            applyMarquee();
            updateColors();
            return;
        }
        if (z2) {
            // The full classic hand-back. The app's helper only ever deactivates on a style
            // change, where its host re-shows the play and close buttons itself - OUR
            // deactivate has two callers (Phase 130): the gate-off hand-back, with no style
            // change coming, where restoreControls is what keeps them from handing back a
            // classic bar with no controls (the Phase 114 walk's report) - and the
            // updateStyle excursion mirror, where the host's style branch just styled those
            // children itself and a force would put the play button back over the call
            // panel (style 4 sets them GONE).
            if (restoreControls) {
                if (view != null) {
                    view.setVisibility(0);
                }
                if (view3 != null) {
                    view3.setVisibility(0);
                }
                if (view2 != null) {
                    view2.setVisibility(0);
                }
            }
            LegacyState legacyState = this.speedLegacy;
            if (legacyState != null) {
                legacyState.restore(view4);
                view4.setAlpha(1.0f);
                view4.setEnabled(true);
                if (view4.getVisibility() == 4) {
                    view4.setVisibility(8);
                }
            }
            // Phase 154 walk r2: the hand-back also returns the host's own long-press and
            // takes our popup with it.
            if (view4 != null && this.speedHostLongClick != null) {
                view4.setOnLongClickListener(this.speedHostLongClick);
                this.speedHostLongClick = null;
            }
            if (this.speedPopup != null) {
                this.speedPopup.dismiss();
                this.speedPopup = null;
            }
            LegacyState legacyState2 = this.silentLegacy;
            if (legacyState2 != null) {
                legacyState2.restore(view5);
                view5.setVisibility(8);
            }
            if (imageView != null) {
                imageView.setColorFilter(this.silentLegacyFilter);
            }
            this.silentLegacy = null;
            this.speedLegacy = null;
            this.silentLegacyFilter = null;
            if (contentHost != null) {
                contentHost.setLayoutParams(LayoutHelper.createFrame(-1, 36.0f, 51, 0.0f, 0.0f, 0.0f, 0.0f));
            }
            setOwnViewsVisible(false);
            this.boundMessage = null;
        }
    }

    private void setOwnViewsVisible(boolean z) {
        int i = z ? 0 : 8;
        this.coverView.setVisibility(i);
        this.titleView.setVisibility(i);
        this.subtitleView.setVisibility(i);
        this.playButton.setVisibility(i);
        this.nextButton.setVisibility(i);
        if (z) {
            return;
        }
        this.prevButton.setVisibility(8);
    }

    public void bind(MessageObject messageObject, boolean z) {
        if (!this.active || messageObject == null) {
            return;
        }
        MediaController mediaController = MediaController.getInstance();
        boolean z2 = false;
        if (!this.swipeDragging && (this.swipeClosing || this.swipeOffset != 0.0f)) {
            this.swipeSpring.cancel();
            this.collapseSpring.cancel();
            this.swipeClosing = false;
            this.swipeCollapse = 0.0f;
            this.swipeOffset = 0.0f;
            updateCoverRadius(0.0f);
            this.host.requestLayout();
            this.host.invalidate();
        }
        MessageObject messageObject2 = this.boundMessage;
        boolean z3 = messageObject2 != messageObject;
        if (z3) {
            boolean z4 = z && messageObject2 != null;
            this.boundMessage = messageObject;
            this.voice = messageObject.isVoice() || messageObject.isRoundVideo();
            String musicAuthor = messageObject.getMusicAuthor();
            String musicTitle = messageObject.getMusicTitle();
            this.titleView.setText(this.voice ? musicAuthor : musicTitle, z4);
            AudioPlayerAlert.ClippingTextViewSwitcher clippingTextViewSwitcher = this.subtitleView;
            if (this.voice) {
                musicAuthor = musicTitle;
            }
            clippingTextViewSwitcher.setText(musicAuthor, z4);
            this.coverView.setCoverRadius(AndroidUtilities.dp(resolveCoverRadiusDp()));
            this.coverView.set(messageObject, this.voice, z4);
            updateColors();
            requestCoverColors();
            if (!this.voice && PlayerArt.isPlaying(messageObject)
                    && !"f".equals(this.coverView.getCurrentSourceKey())) {
                // Phase 151, the canonical-source answer (CoverImage carries the full note):
                // when the playing track's bind fell to a location - the crossfade window's
                // stale audioInfo refused the embedded read - the file probe re-runs this
                // bind from the track's own file once it lands. CoverImage and the carousels
                // arm the same probe (one extraction serves every surface), and the
                // didSetImage delegate turns the install into the seed ask that moves the
                // mini's palette off the thumb.
                final MessageObject probed = messageObject;
                PlayerArt.requestFileCover(messageObject, fresh -> {
                    MessageObject bound = this.boundMessage;
                    if (fresh == null || bound == null || probed == null
                            || !android.text.TextUtils.equals(PlayerArt.key(bound), PlayerArt.key(probed))) {
                        return;
                    }
                    this.coverView.installFileCover(fresh);
                });
            }
            this.nextIcon.setVisibility(this.voice ? 8 : 0);
            this.nextButton.setContentDescription(LocaleController.getString(this.voice ? R.string.AccDescrClosePlayer : R.string.Next));
            // The app preloads the neighbour covers here (PlayerCovers.preloadNeighbors); our
            // covers resolve through PlayerArt's own paths on demand and the requestSeed cache
            // already carries the settle, so there is nothing to warm.
        }
        boolean z5 = mediaController.isSilent;
        boolean z6 = !z5 && (this.voice || messageObject.getDuration() >= 600.0d);
        this.prevButton.setVisibility((z5 || z6) ? 8 : 0);
        View view = this.speedButton;
        if (view != null) {
            view.setAlpha(z6 ? 1.0f : 0.0f);
            this.speedButton.setEnabled(z6);
            this.speedButton.setVisibility(z6 ? 0 : 4);
        }
        View view2 = this.silentButton;
        if (view2 != null) {
            view2.setVisibility(z5 ? 0 : 8);
        }
        boolean zIsMessagePaused = mediaController.isMessagePaused();
        this.playPauseDrawable.setPause(!zIsMessagePaused, z);
        this.playButton.setContentDescription(LocaleController.getString(zIsMessagePaused ? R.string.AccActionPlay : R.string.AccActionPause));
        setPlaying(!zIsMessagePaused, z);
        if (this.voice) {
            setCloseMode(true, false);
            return;
        }
        if (z && !z3) {
            z2 = true;
        }
        setCloseMode(zIsMessagePaused, z2);
    }

    private void setPlaying(boolean z, boolean z2) {
        if (this.playing == z) {
            if (z2) {
                return;
            }
            if (this.waveFactor == (z ? 1.0f : 0.0f)) {
                return;
            }
        }
        this.playing = z;
        this.lastWaveFrame = 0L;
        if (z2 && this.host.isAttachedToWindow()) {
            animateSpring(this.waveSpring, this.waveFactor, waveTarget(z));
            return;
        }
        this.waveSpring.cancel();
        this.waveFactor = waveTarget(z);
        this.host.invalidate();
    }

    /**
     * The wave factor's target folds the Wavy-ring gate in (the plan's "OFF flattens"): the
     * spring eases to 0 while the gate is closed, so a mid-song flip settles the ring to its
     * flat arc and {@code drawProgress}'s keep-alive loop dies with the factor.
     */
    private float waveTarget(boolean playing) {
        return playing && this.waveGateOn ? 1.0f : 0.0f;
    }

    private void setCloseMode(boolean z, boolean z2) {
        if (this.closeMode != z) {
            this.closeMode = z;
            if (!this.voice) {
                this.nextButton.setContentDescription(LocaleController.getString(z ? R.string.AccDescrClosePlayer : R.string.Next));
            }
        }
        float f = z ? 1.0f : 0.0f;
        SpringAnimation springAnimation = this.closeSpring;
        if (z2) {
            animateSpring(springAnimation, this.closeProgress, f);
        } else {
            springAnimation.cancel();
            applyCloseProgress(f);
        }
    }

    private void applyCloseProgress(float f) {
        this.closeProgress = f;
        float f2 = 0.4f * f;
        float f3 = 1.0f - f2;
        float f4 = 1.0f - f;
        this.nextIcon.setAlpha(Utilities.clamp01(f4));
        this.nextIcon.setRotation(180.0f - (f * 90.0f));
        this.nextIcon.setScaleX(f3);
        this.nextIcon.setScaleY(f3);
        float f5 = f2 + 0.6f;
        this.closeIcon.setAlpha(Utilities.clamp01(f));
        this.closeIcon.setRotation(f4 * 90.0f);
        this.closeIcon.setScaleX(f5);
        this.closeIcon.setScaleY(f5);
        this.nextBackground.setColors(ColorUtils.blendARGB(this.accentColor, this.closeColor, Utilities.clamp01(f)), 0);
    }

    private void onNextOrCloseClick() {
        MediaController mediaController = MediaController.getInstance();
        if (mediaController.getPlayingMessageObject() == null) {
            return;
        }
        if (this.voice) {
            mediaController.cleanupPlayer(true, true);
            return;
        }
        if (this.closeMode && mediaController.isMessagePaused()) {
            mediaController.cleanupPlayer(true, true);
            return;
        }
        mediaController.playNextMessage();
        this.nextIcon.setProgress(0.0f);
        this.nextIcon.playAnimation();
    }

    public int getSpeedColor(float f) {
        return Math.abs(f - 1.0f) < 0.01f ? this.closeColor : this.accentColor;
    }

    private void resolveColors() {
        int themeAccent = Theme.getColor(Theme.key_inappPlayerPlayPause, this.resourcesProvider);
        int themeClose = Theme.getColor(Theme.key_inappPlayerClose, this.resourcesProvider);
        int themeText = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, this.resourcesProvider);
        // The seed replaces the app's CoverColorsWait: a cached seed tints at once, a missing
        // one shows the theme accent until PlayerArt.requestSeed delivers (the CoverView's
        // image-set delegate re-asks). Phase 118 splits the one Colored mini player switch
        // into four independent sections (Background tint / Controls / Artist / Track): each
        // gates its own color, no master gate - the walk's first round showed the plan's
        // AND-gate turned a master-off into a lock state (greyed, tap-refusing children, the
        // flip-all the only lever), so the gate died and the old mini_player_dialogs key
        // rides along as a derived cache the Python side keeps in step. The artist wears a
        // color derived one secondary-text step below whatever the controls resolved to, the
        // track title takes the controls' color. An untinted section wears the theme color.
        // Mono covers diverge from the app's getMiniPlayerAccent contract at the walk's
        // call: a colourless cover (a white album) handing the controls to the theme accent
        // put blue buttons on a white sleeve, so the Controls fallback is the mini's own ink
        // instead - the same color the title wears when Track is off, bright on a dark
        // surface and dark on a day one (the reader's rule) - and the artist/X derive from
        // it, so a mono mini reads as one ink family.
        Integer seed = this.boundMessage != null ? PlayerArt.cachedSeed(this.boundMessage) : null;
        PlayerColors palette = PlayerColors.fromSeed(seed != null ? seed : PlayerColors.fallbackSeed(this.resourcesProvider), PlayerColors.isDark(this.resourcesProvider), seed != null);
        this.resolvedPalette = palette;
        this.darkSurface = palette.dark;
        boolean seedLive = !palette.neutral;
        boolean controlsOn = PlayerConfig.isMiniColorControls();
        this.accentColor = controlsOn ? (seedLive ? palette.accent : themeText) : themeAccent;
        int darkerColor = deriveDarker(this.accentColor, this.darkSurface);
        this.titleColor = PlayerConfig.isMiniColorTrack() ? this.accentColor : themeText;
        this.subtitleColor = PlayerConfig.isMiniColorArtist() ? darkerColor : themeClose;
        this.closeColor = controlsOn ? darkerColor : themeClose;
        this.bgTinted = PlayerConfig.isMiniColorBackground() && seedLive;
        this.placeholderColor = ColorUtils.setAlphaComponent(this.accentColor, (int) ((this.darkSurface ? 0.2f : 0.14f) * 255.0f));
        this.ringTrackColor = ColorUtils.setAlphaComponent(this.accentColor, 76);
    }

    private static final double[] darkerLab = new double[3];

    /**
     * The artist/close rule (Phase 118, the reader's call): the controls' resolved color
     * moved one secondary-text step toward the background - the palette's own text 93 to
     * textSecondary 70 (dark) and text 10 to textSecondary 44 (light) lightness steps -
     * so the artist sits below the controls by the same distance the gray sits below the
     * white of the track. The chroma rides UNCAPPED on purpose: the ask is "a darker
     * color than the controls", not a gray, and the walk proved both duller shapes wrong
     * - the chroma-10 cap turned a gold accent's L57 into #938778, indistinguishable
     * from the ordinary secondary gray the reader already had, and the theme-measured
     * gap this rule briefly rode collapsed to zero (this theme's raw inappPlayerClose
     * sits at ~L93, the same tone as the overridden text key, and the flip washed the
     * artist to the accent's own lightness). Uncapped, the gold lands a deep amber -
     * unmistakably the same color one step down. The derivation is relational: it works
     * on the theme accent too, so a colourless cover with Controls on still yields a
     * darkened version of whatever the controls resolved to. The lightness clamps into
     * [10, 95] - the floor is the escape hatch for a cover that would drive the pair
     * unreadable.
     */
    private static int deriveDarker(int color, boolean dark) {
        ColorUtils.colorToLAB(color, darkerLab);
        float tone = (float) darkerLab[0] + (dark ? -23.0f : 34.0f);
        tone = Math.max(10.0f, Math.min(95.0f, tone));
        return ColorUtils.LABToColor(tone, darkerLab[1], darkerLab[2]);
    }

    public void updateColors() {
        ImageView imageView;
        // Phase 149 F10: the no-op gate reads the live inputs every call — a changed input
        // always re-resolves, an unchanged one skips the resolve and the re-ink below. The
        // compare runs before the resolve, so the skip costs a few theme/config reads.
        Integer seed = this.boundMessage != null ? PlayerArt.cachedSeed(this.boundMessage) : null;
        String inputs = (seed != null
                ? String.valueOf(seed)
                : "none/" + PlayerColors.fallbackSeed(this.resourcesProvider))
                + "|" + PlayerColors.isDark(this.resourcesProvider)
                + "|" + PlayerConfig.isMiniColorControls() + PlayerConfig.isMiniColorTrack()
                + PlayerConfig.isMiniColorArtist() + PlayerConfig.isMiniColorBackground()
                + "|" + Theme.getColor(Theme.key_inappPlayerPlayPause, this.resourcesProvider)
                + "," + Theme.getColor(Theme.key_inappPlayerClose, this.resourcesProvider)
                + "," + Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, this.resourcesProvider);
        if (inputs.equals(this.lastResolveInputs)) {
            return;
        }
        this.lastResolveInputs = inputs;
        resolveColors();
        // Phase 154 walk r2: the sheet's detach() evicts the bound track's seed from
        // PlayerArt (its reopen-must-rederive contract) - and the mini shares that cache
        // while re-asking only on a fresh bind, so its first resolve after a sheet close ran
        // seedless: the fallback palette is theme-derived, and on a chromatic theme the whole
        // mini read theme-colored (the reader's "turns everything theme colored (blue tint)"
        // after opening and closing the player). The seed is a cache answer, not a bind fact
        // - a resolve that finds none re-asks from the cover the mini is already showing;
        // the delivery re-runs updateColors and the fingerprint moves, so this fires once
        // per evict, not per frame.
        if (seed == null && this.boundMessage != null) {
            requestCoverColors();
        }
        int i = this.accentColor;
        PorterDuff.Mode mode = PorterDuff.Mode.SRC_IN;
        PorterDuffColorFilter porterDuffColorFilter = new PorterDuffColorFilter(i, mode);
        this.prevButton.setColorFilter(porterDuffColorFilter);
        this.nextIcon.setColorFilter(porterDuffColorFilter);
        this.playPauseDrawable.setColor(this.accentColor);
        this.playButton.invalidate();
        this.closeIcon.setColorFilter(new PorterDuffColorFilter(this.closeColor, mode));
        // Phase 154 Part A, walk r2: the distribution follows the host's classic bar per the
        // reader's walk ("only the X and the speed have that; the speed has a smaller one") -
        // prev and play go plain (no state layer, the pre-154 look), the X keeps its capsule
        // ripple through the close blend, the silent guest keeps the capsule (the host's
        // silent carries a blob too), and the speed button's blob is the host's own 14 dp
        // selector recipe rebuilt in this accent. The close blend re-run stays: the next
        // capsule's ripple follows the palette on every resolve instead of holding the
        // previous one until the close spring next fires. Idempotent at the current
        // closeProgress. (The app's own new-style mini colors all four capsules at
        // app MiniPlayerUiHelper:721-725 - the all-four first cut of this block was that
        // port, revoked here on the reader's verdict.)
        this.silentBackground.setColors(this.accentColor, 0);
        applyCloseProgress(this.closeProgress);
        rebuildSpeedSelector();
        for (int i2 = 0; i2 < 2; i2++) {
            AudioPlayerAlert.ClippingTextViewSwitcher clippingTextViewSwitcher = this.titleView;
            TextView textView = i2 == 0 ? clippingTextViewSwitcher.getTextView() : clippingTextViewSwitcher.getNextTextView();
            AudioPlayerAlert.ClippingTextViewSwitcher clippingTextViewSwitcher2 = this.subtitleView;
            TextView textView2 = i2 == 0 ? clippingTextViewSwitcher2.getTextView() : clippingTextViewSwitcher2.getNextTextView();
            if (textView != null) {
                textView.setTextColor(this.titleColor);
            }
            if (textView2 != null) {
                textView2.setTextColor(this.subtitleColor);
            }
        }
        if (this.active && (imageView = this.silentImage) != null) {
            imageView.setColorFilter(porterDuffColorFilter);
        }
        this.coverView.setColors(this.accentColor, this.placeholderColor);
        applySurfaceTint();
        this.host.invalidate();
        applySpeedAccent();
    }

    private void applySurfaceTint() {
        int alphaComponent;
        Drawable selectorDrawable;
        if (this.surfaceView == null) {
            return;
        }
        if (this.bgTinted) {
            alphaComponent = ColorUtils.setAlphaComponent(this.accentColor, (int) ((this.darkSurface ? 0.12f : 0.08f) * 255.0f));
        } else {
            alphaComponent = 0;
        }
        if (alphaComponent != this.surfaceTarget || (this.surfaceAnimator == null && this.surfaceColor != alphaComponent)) {
            this.surfaceTarget = alphaComponent;
            View view = this.selectorView;
            if (view != null) {
                if (this.bgTinted) {
                    selectorDrawable = Theme.createSelectorDrawable(ColorUtils.setAlphaComponent(this.accentColor, 40), 2);
                } else {
                    selectorDrawable = Theme.getSelectorDrawable(false);
                }
                view.setBackground(selectorDrawable);
            }
            ValueAnimator valueAnimator = this.surfaceAnimator;
            if (valueAnimator != null) {
                valueAnimator.cancel();
                this.surfaceAnimator = null;
            }
            if (!this.host.isAttachedToWindow() || !this.active) {
                setSurfaceColor(alphaComponent);
                return;
            }
            // The fade endpoints, the app's shape with the jadx `final` artifact removed (the
            // bytecode reassigns alphaComponent for the fade-out target, which Java forbids on
            // a captured local): from = the target at alpha 0 when nothing is tinted yet, else
            // the current color; to = the current color at alpha 0 when untinting, else the
            // target - so the RGB holds steady through the fade and only the alpha travels.
            final int fadeFrom = Color.alpha(this.surfaceColor) == 0 ? ColorUtils.setAlphaComponent(alphaComponent, 0) : this.surfaceColor;
            final int fadeTo = Color.alpha(alphaComponent) == 0 ? ColorUtils.setAlphaComponent(this.surfaceColor, 0) : alphaComponent;
            ValueAnimator valueAnimatorOfFloat = ValueAnimator.ofFloat(0.0f, 1.0f);
            this.surfaceAnimator = valueAnimatorOfFloat;
            valueAnimatorOfFloat.setDuration(250L);
            this.surfaceAnimator.setInterpolator(CubicBezierInterpolator.EASE_OUT);
            this.surfaceAnimator.addUpdateListener(valueAnimator2 -> setSurfaceColor(ColorUtils.blendARGB(fadeFrom, fadeTo, (Float) valueAnimator2.getAnimatedValue())));
            this.surfaceAnimator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animator) {
                    if (MiniPlayerUiHelper.this.surfaceAnimator == animator) {
                        MiniPlayerUiHelper.this.surfaceAnimator = null;
                        MiniPlayerUiHelper miniPlayerUiHelper = MiniPlayerUiHelper.this;
                        miniPlayerUiHelper.setSurfaceColor(miniPlayerUiHelper.surfaceTarget);
                    }
                }
            });
            this.surfaceAnimator.start();
        }
    }

    private void setSurfaceColor(int i) {
        this.surfaceColor = i;
        View view = this.surfaceView;
        if (view != null) {
            view.setBackgroundColor(i);
        }
    }

    public int beginSwipeDraw(Canvas canvas) {
        float entryVisibility;
        float swipeShrink = getSwipeShrink();
        if (this.swipeClosing) {
            float fDp = AndroidUtilities.dp(48.0f);
            entryVisibility = fDp - ((fDp - this.collapseFrom) * getEntryVisibility());
            updateCoverRadius(entryVisibility);
            this.host.postInvalidateOnAnimation();
        } else {
            entryVisibility = swipeShrink;
        }
        if (entryVisibility <= 0.0f) {
            return -1;
        }
        if (this.swipeClosing) {
            swipeShrink = this.collapseFrom;
        }
        int iSaveLayerAlpha = canvas.saveLayerAlpha(0.0f, 0.0f, this.host.getMeasuredWidth(), this.host.getMeasuredHeight(), (int) ((1.0f - (Utilities.clamp01(swipeShrink / (AndroidUtilities.dp(48.0f) * 0.3f)) * 0.35f)) * (this.swipeClosing ? 1.0f - this.swipeCollapse : 1.0f) * 255.0f));
        canvas.translate(0.0f, -entryVisibility);
        return iSaveLayerAlpha;
    }

    private float getEntryVisibility() {
        View view = this.host;
        for (ViewParent parent = view.getParent(); parent instanceof View; parent = parent.getParent()) {
            if (parent instanceof AnimatedLinearLayout) {
                return Utilities.clamp01(view.getAlpha());
            }
            view = (View) parent;
        }
        return 1.0f;
    }

    public boolean isSwipeClosing() {
        return this.swipeClosing;
    }

    /** The helper's active flag for the hooks - a deactivated helper must not pin heights. */
    public boolean isActive() {
        return this.active;
    }

    public int getSwipeShrink() {
        if (this.swipeClosing) {
            return Math.round(this.collapseFrom);
        }
        if (this.swipeOffset <= 0.0f) {
            return 0;
        }
        float fDp = AndroidUtilities.dp(48.0f) * 0.3f;
        return Math.round(fDp * ((float) Math.tanh(this.swipeOffset / (3.0f * fDp))));
    }

    private void applySwipeShrink() {
        updateCoverRadius(getSwipeShrink());
        setPanelLayoutAnimationSkipped(true);
        this.host.requestLayout();
        this.host.invalidate();
    }

    /**
     * The app calls {@code AnimatedLinearLayout.setSkipNextLayoutAnimation} directly; the
     * method exists only on 13.1.1 (javap on the 12 jar), so a compiled call would fail the
     * compat lint - the invocation rides reflection and degrades to "the panel may animate
     * the layout during a drag", which is cosmetic only.
     */
    private static Method skipLayoutAnimationMethod;

    private void setPanelLayoutAnimationSkipped(boolean z) {
        for (ViewParent parent = this.host.getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof AnimatedLinearLayout) {
                try {
                    Method method = skipLayoutAnimationMethod;
                    if (method == null) {
                        method = AnimatedLinearLayout.class.getMethod("setSkipNextLayoutAnimation", boolean.class);
                        skipLayoutAnimationMethod = method;
                    }
                    method.invoke(parent, z);
                } catch (Throwable ignored) {
                }
                return;
            }
        }
    }

    public boolean onInterceptSwipe(MotionEvent motionEvent) {
        int actionMasked = motionEvent.getActionMasked();
        if (actionMasked == 0) {
            trackSwipeDown(motionEvent);
            return false;
        }
        if (actionMasked != 1) {
            if (actionMasked == 2) {
                if (this.swipeTracking && !this.swipeDragging) {
                    this.swipeVelocity.addMovement(motionEvent);
                    updateSwipe(motionEvent);
                }
                return this.swipeDragging;
            }
            if (actionMasked != 3) {
                return this.swipeDragging;
            }
        }
        if (!this.swipeDragging) {
            resetSwipeTracking();
        }
        return this.swipeDragging;
    }

    public boolean onSwipeTouchEvent(MotionEvent motionEvent, Predicate<MotionEvent> predicate) {
        int actionMasked = motionEvent.getActionMasked();
        if (actionMasked == 0) {
            trackSwipeDown(motionEvent);
            return false;
        }
        if (actionMasked != 1) {
            if (actionMasked == 2) {
                if (!this.swipeTracking) {
                    return false;
                }
                this.swipeVelocity.addMovement(motionEvent);
                boolean z = this.swipeDragging;
                updateSwipe(motionEvent);
                if (!z && this.swipeDragging) {
                    MotionEvent motionEventObtain = MotionEvent.obtain(motionEvent);
                    motionEventObtain.setAction(3);
                    predicate.test(motionEventObtain);
                    motionEventObtain.recycle();
                }
                return this.swipeDragging;
            }
            if (actionMasked != 3) {
                return this.swipeDragging;
            }
        }
        if (this.swipeDragging) {
            VelocityTracker velocityTracker = this.swipeVelocity;
            if (velocityTracker != null) {
                velocityTracker.addMovement(motionEvent);
            }
            finishSwipe(motionEvent.getActionMasked() == 1);
            return true;
        }
        resetSwipeTracking();
        return false;
    }

    private void trackSwipeDown(MotionEvent motionEvent) {
        boolean z = this.active && this.boundMessage != null && !this.swipeClosing && MediaController.getInstance().getPlayingMessageObject() != null;
        this.swipeTracking = z;
        this.swipeDragging = false;
        if (z) {
            this.swipeSpring.cancel();
            this.swipeDownX = motionEvent.getX();
            this.swipeDownY = motionEvent.getY();
            this.swipeStartOffset = this.swipeOffset;
            VelocityTracker velocityTracker = this.swipeVelocity;
            if (velocityTracker == null) {
                this.swipeVelocity = VelocityTracker.obtain();
            } else {
                velocityTracker.clear();
            }
            this.swipeVelocity.addMovement(motionEvent);
        }
    }

    private void updateSwipe(MotionEvent motionEvent) {
        float x = motionEvent.getX() - this.swipeDownX;
        float y = this.swipeDownY - motionEvent.getY();
        if (!this.swipeDragging) {
            if (y > this.touchSlop && y > Math.abs(x) * 1.2f) {
                this.swipeDragging = true;
                this.swipeDownY -= this.touchSlop;
                ViewParent parent = this.host.getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(true);
                }
                this.host.cancelLongPress();
                this.host.setPressed(false);
            } else {
                float fAbs = Math.abs(x);
                int i = this.touchSlop;
                if (fAbs > i || y < (-i)) {
                    resetSwipeTracking();
                    return;
                }
                return;
            }
        }
        this.swipeOffset = Math.max(0.0f, (this.swipeStartOffset + this.swipeDownY) - motionEvent.getY());
        applySwipeShrink();
    }

    private void finishSwipe(boolean z) {
        float f;
        boolean z2;
        VelocityTracker velocityTracker = this.swipeVelocity;
        if (velocityTracker != null) {
            velocityTracker.computeCurrentVelocity(1000);
            f = -this.swipeVelocity.getYVelocity();
        } else {
            f = 0.0f;
        }
        if (z) {
            float f2 = this.swipeOffset;
            if (f2 <= 0.0f || (f2 < AndroidUtilities.dp(40.0f) && f <= AndroidUtilities.dp(500.0f))) {
                z2 = false;
            } else {
                z2 = true;
            }
        } else {
            z2 = false;
        }
        resetSwipeTracking();
        this.swipeSpring.cancel();
        if (z2) {
            this.collapseFrom = getSwipeShrink();
            this.swipeCollapse = 0.0f;
            this.swipeClosing = true;
            this.collapseSpring.cancel();
            this.collapseSpring.setStartValue(0.0f);
            this.collapseSpring.getSpring().setFinalPosition(1.0f);
            this.collapseSpring.start();
            setPanelLayoutAnimationSkipped(false);
            performSwipeClose();
            return;
        }
        this.swipeSpring.setStartValue(this.swipeOffset);
        this.swipeSpring.setStartVelocity(0.0f);
        this.swipeSpring.getSpring().setFinalPosition(0.0f);
        this.swipeSpring.start();
    }

    private void resetSwipeTracking() {
        this.swipeTracking = false;
        this.swipeDragging = false;
        VelocityTracker velocityTracker = this.swipeVelocity;
        if (velocityTracker != null) {
            velocityTracker.recycle();
            this.swipeVelocity = null;
        }
    }

    private void performSwipeClose() {
        MediaController mediaController = MediaController.getInstance();
        if (mediaController.getPlayingMessageObject() != null) {
            mediaController.cleanupPlayer(true, true);
        }
    }

    public void drawProgress(Canvas canvas, MessageObject messageObject) {
        float f;
        float f2;
        if (messageObject != null) {
            this.lastProgress = messageObject.audioProgress;
        }
        long jCurrentAnimationTimeMillis = AnimationUtils.currentAnimationTimeMillis();
        float fClamp01 = Utilities.clamp01(this.lastProgress);
        if (fClamp01 <= 0.02f && this.previousTarget - fClamp01 >= 0.05f) {
            this.resetFrom = this.displayedProgress;
            this.resetStart = jCurrentAnimationTimeMillis;
        }
        this.previousTarget = fClamp01;
        long j = this.resetStart;
        if (j != 0) {
            float f3 = (jCurrentAnimationTimeMillis - j) / 400.0f;
            if (f3 >= 1.0f) {
                this.resetStart = 0L;
                f = 0.0f;
            } else {
                float fMax = 1.0f - Math.max(0.0f, f3);
                f = this.resetFrom * fMax * fMax * fMax;
            }
        } else {
            f = 0.0f;
        }
        this.displayedProgress = Math.max(fClamp01, f);
        if (this.resetStart != 0 && this.host.isShown()) {
            this.host.postInvalidateOnAnimation();
        }
        if (this.playButton.getVisibility() != 0 || this.playButton.getWidth() == 0) {
            return;
        }
        // The Wavy-ring gate is read at draw time (the Phase 65B rule): a mid-song flip
        // eases the factor to 0 through its spring once, the flat arc stays, and the 10 ms
        // loop below dies with the flag instead of posting into the gate. The ON flip mirrors
        // it (Phase 122) - no settings path re-runs setPlaying on the mini, so without the
        // second arm the ring stayed flat until the next rebind; both arms fire once per flip.
        boolean gate = PlayerConfig.effectOn(PlayerConfig.isPerfRing());
        if (gate != this.waveGateOn) {
            this.waveGateOn = gate;
            if (!gate && this.waveFactor > 0.0f) {
                animateSpring(this.waveSpring, this.waveFactor, 0.0f);
            } else if (gate && this.playing && this.waveFactor < 1.0f) {
                animateSpring(this.waveSpring, this.waveFactor, 1.0f);
            }
        }
        float x = this.playButton.getX() + (this.playButton.getWidth() / 2.0f);
        float y = this.playButton.getY() + (this.playButton.getHeight() / 2.0f);
        float fDpf2 = AndroidUtilities.dpf2(15.0f);
        float fDpf3 = AndroidUtilities.dpf2(2.5f);
        float f4 = this.displayedProgress;
        float f5 = (float) (((double) fDpf2) * 6.283185307179586d);
        this.ringRect.set(x - fDpf2, y - fDpf2, x + fDpf2, y + fDpf2);
        if (f4 < 1.0f) {
            float fDpf4 = f4 > 0.0f ? ((AndroidUtilities.dpf2(2.0f) + fDpf3) / f5) * 360.0f : 0.0f;
            float f6 = ((1.0f - f4) * 360.0f) - (fDpf4 * 2.0f);
            if (f6 > 0.0f) {
                this.ringPaint.setColor(this.ringTrackColor);
                canvas.drawArc(this.ringRect, ((f4 * 360.0f) - 90.0f) + fDpf4, f6, false, this.ringPaint);
            }
        }
        boolean z2 = this.playing && this.waveFactor > 0.0f && this.waveGateOn;
        if (f4 <= 0.0f) {
            this.lastWaveFrame = 0L;
            return;
        }
        long jCurrentAnimationTimeMillis2 = AnimationUtils.currentAnimationTimeMillis();
        if (z2) {
            long j2 = this.lastWaveFrame;
            if (j2 != 0) {
                this.wavePhase = (this.wavePhase + ((((((jCurrentAnimationTimeMillis2 - j2) / 1000.0f) * 7.0f) / 11.0f) * 2.0f) * 3.1415927f)) % 6283.1855f;
            }
        }
        this.lastWaveFrame = z2 ? jCurrentAnimationTimeMillis2 : 0L;
        if (f4 < 0.1f) {
            f2 = f4 / 0.1f;
        } else {
            f2 = f4 > 0.9f ? (1.0f - f4) / 0.1f : 1.0f;
        }
        float fDpf5 = AndroidUtilities.dpf2(1.0f) * this.waveFactor * Utilities.clamp01(f2);
        this.ringPaint.setColor(this.accentColor);
        if (fDpf5 < 0.25f) {
            canvas.drawArc(this.ringRect, -90.0f, f4 * 360.0f, false, this.ringPaint);
        } else {
            float f7 = f5 * f4;
            float fDpf6 = AndroidUtilities.dpf2(11.0f);
            int iMax = Math.max(2, (int) Math.ceil(f7 / AndroidUtilities.dpf2(1.0f)));
            this.wavePath.rewind();
            int i = 0;
            while (i <= iMax) {
                float f8 = (i * f7) / iMax;
                double d = ((double) (f8 / fDpf2)) - 1.5707963267948966d;
                float fSin = (((float) Math.sin((((double) ((f8 / fDpf6) * 2.0f)) * 3.141592653589793d) + ((double) this.wavePhase))) * fDpf5) + fDpf2;
                float fCos = (((float) Math.cos(d)) * fSin) + x;
                float fSin2 = y + (((float) Math.sin(d)) * fSin);
                if (i == 0) {
                    this.wavePath.moveTo(fCos, fSin2);
                } else {
                    this.wavePath.lineTo(fCos, fSin2);
                }
                i++;
            }
            canvas.drawPath(this.wavePath, this.ringPaint);
        }
        if (z2 && this.host.isShown()) {
            this.host.postInvalidateDelayed(Math.max(0L, (jCurrentAnimationTimeMillis2 + 10) - SystemClock.uptimeMillis()));
        }
    }

    /**
     * Phase 70's Outside-the-player contract, re-pointed from the cards' MarqueeTextView: the
     * app's mini titles never marquee (plain single-line TextViews), so the switch drives the
     * platform marquee on the switcher's own two TextViews - they are created once and reused
     * for every swap, so this one pass covers both children and re-runs from
     * {@code PlayerHook}'s marquee sweep and every activation.
     */
    public void applyMarquee() {
        boolean on = PlayerConfig.isMarqueeOutside();
        applyMarquee(this.titleView, on);
        applyMarquee(this.subtitleView, on);
    }

    private static void applyMarquee(AudioPlayerAlert.ClippingTextViewSwitcher switcher, boolean on) {
        for (int i = 0; i < 2; i++) {
            TextView textView = i == 0 ? switcher.getTextView() : switcher.getNextTextView();
            if (textView instanceof MarqueeTextView) {
                // Our marquee's own gate: off draws the static END-ellipsized label, exactly
                // the old cards' off behaviour - no platform ellipsize juggling.
                ((MarqueeTextView) textView).setMarqueeEnabled(on);
            }
        }
    }

    /* Ours: the speed icon's accent. The 13.1.1 host pushes it through its own
     * applyMiniPlayerAccent when ITS helper is attached - a call we never receive, so the
     * helper applies the same pair itself. The field and the drawable class exist on both
     * versions (javap); a miss leaves the host's own theme tint standing. */
    private static Field speedIconField;
    private static Field isMusicField;

    private void applySpeedAccent() {
        try {
            Field field = speedIconField;
            if (field == null) {
                field = FragmentContextView.class.getDeclaredField("speedIcon");
                field.setAccessible(true);
                speedIconField = field;
            }
            Object icon = field.get(this.host);
            if (!(icon instanceof SpeedIconDrawable)) {
                return;
            }
            Field field2 = isMusicField;
            if (field2 == null) {
                field2 = FragmentContextView.class.getDeclaredField("isMusic");
                field2.setAccessible(true);
                isMusicField = field2;
            }
            Object isMusic = field2.get(this.host);
            float speed = MediaController.getInstance().getPlaybackSpeed(isMusic instanceof Boolean && (Boolean) isMusic);
            ((SpeedIconDrawable) icon).setColor(getSpeedColor(speed));
            ((SpeedIconDrawable) icon).invalidateSelf();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Phase 154 Part B: the ungated re-assert against the host's push. The host's
     * {@code updateColors} ELSE branch (its typed {@code miniPlayer} field can never hold our
     * helper) re-tints the speed icon from the raw theme pair AND stamps a faint theme
     * selector over the speed button - landing at the control's appearance moment (the
     * long-track bind branch runs {@code updatePlaybackButton} → {@code updateColors}) and on
     * every speed press. Neither input can ride the F10 resolve gate inside
     * {@link #updateColors} - the speed is not a fingerprint field and the stamp is not a
     * resolve output - so this runs beside it, from the {@code FCV.updateColors} after-hook:
     * the background restores by identity (a no-op unless the host stamped - an unstamping
     * 12.x host never churns, and the reflected {@code applySpeedAccent} miss just leaves the
     * standing tint), then the two-state shade mapping re-applies.
     */
    public void reassertSpeedButton() {
        View view = this.speedButton;
        if (view != null && view.getBackground() != this.speedBackground) {
            view.setBackground(this.speedBackground);
        }
        applySpeedAccent();
    }

    /**
     * Phase 154 walk r2: the speed button's blob is the HOST's own recipe, verbatim from its
     * {@code updateColors} ELSE stamp - {@code createSelectorDrawable(color & 0x1AFFFFFF, 1,
     * dp(14))} - with our accent in place of the theme color. The ~10% alpha mask and the 14
     * dp rounding are what made the reader read it as "a smaller one" next to the X's capsule
     * ripple. Rebuilt per resolve: a selector bakes its color at creation.
     */
    private Drawable buildSpeedSelector() {
        return Theme.createSelectorDrawable(this.accentColor & 0x1AFFFFFF, 1, AndroidUtilities.dp(14.0f));
    }

    private void rebuildSpeedSelector() {
        Drawable rebuilt = buildSpeedSelector();
        this.speedBackground = rebuilt;
        View view = this.speedButton;
        if (this.active && view != null && view.getBackground() != rebuilt) {
            view.setBackground(rebuilt);
        }
    }

    /* Ours: the FCV's own fragment (BaseFragment on both versions, javap), for the hold
     * popup's ItemOptions anchor. A miss (a non-fragment host, a stripped field) falls back
     * to the captured host long-click, which is the pre-154 behavior. */
    private static Field fcvFragmentField;
    // The host long-press capture: View's hidden ListenerInfo carries it - no public getter.
    private static Field listenerInfoField;
    private static Field longClickListenerField;

    private BaseFragment reflectedFragment() {
        try {
            Field field = fcvFragmentField;
            if (field == null) {
                field = FragmentContextView.class.getDeclaredField("fragment");
                field.setAccessible(true);
                fcvFragmentField = field;
            }
            Object fragment = field.get(this.host);
            return fragment instanceof BaseFragment ? (BaseFragment) fragment : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static View.OnLongClickListener capturedHostLongClick(View view) {
        try {
            Field infoField = listenerInfoField;
            if (infoField == null) {
                infoField = View.class.getDeclaredField("mListenerInfo");
                infoField.setAccessible(true);
                listenerInfoField = infoField;
            }
            Object info = infoField.get(view);
            if (info == null) {
                return null;
            }
            Field clickField = longClickListenerField;
            if (clickField == null) {
                clickField = info.getClass().getDeclaredField("mOnLongClickListener");
                clickField.setAccessible(true);
                longClickListenerField = clickField;
            }
            Object listener = clickField.get(info);
            return listener instanceof View.OnLongClickListener ? (View.OnLongClickListener) listener : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Phase 154 walk r2: the mini's speed hold opens OUR popup - the sheet's openSpeedMenu
     * shape (the app's own quick speed menu, ported there in Phase 143B) re-grounded on the
     * mini's own resolve: the slider rides the guaranteed-visible accent tone, the track is
     * the surface lifted 12% toward text, the six presets and the pitch row the app's pair,
     * all through the palette the bar is wearing. The host's themed submenu survives only as
     * the fragment-less fallback; a re-hold dismisses the open popup first (the sheet's
     * guard), and a preset tap does not dismiss - the app ships exactly that.
     */
    private void openSpeedPopup() {
        if (this.speedPopup != null) {
            this.speedPopup.dismiss();
            this.speedPopup = null;
        }
        if (this.speedButton == null) {
            return;
        }
        BaseFragment fragment = reflectedFragment();
        INavigationLayout parentLayout = fragment != null ? fragment.getParentLayout() : null;
        ViewGroup container = parentLayout != null ? parentLayout.getOverlayContainerView() : null;
        if (container == null) {
            // No fragment container to host the popup (pre-attach, a stripped field): the
            // captured host long-click is the pre-154 behavior.
            View.OnLongClickListener host = this.speedHostLongClick;
            if (host != null) {
                host.onLongClick(this.speedButton);
            }
            return;
        }
        PlayerColors palette = this.resolvedPalette != null
                ? this.resolvedPalette
                : PlayerColors.fromSeed(PlayerColors.fallbackSeed(this.resourcesProvider), PlayerColors.isDark(this.resourcesProvider), false);
        Theme.ResourcesProvider popupProvider = palette.wrap(this.resourcesProvider);
        // The sheet's openSpeedMenu triple verbatim (the app's own construction shape):
        // swipeback true, shownFromBottom false, the useScrollView wrap true. NOTE the
        // ViewGroup ctor's boolean order differs from the BaseFragment ctor's - here it is
        // (z=swipeback, z2=shownFromBottom, z3=useScrollView), jadx-checked.
        ItemOptions o = ItemOptions.makeOptions(container, popupProvider, this.speedButton, true, false, true);
        float speed = MediaController.getInstance().getPlaybackSpeed(true);
        ActionBarMenuSlider.SpeedSlider slider = new ActionBarMenuSlider.SpeedSlider(this.host.getContext(), popupProvider) {
            @Override
            public int getColorValue(float value) {
                return ColorTones.withTone(MiniPlayerUiHelper.this.accentColor, 40f, 64.0);
            }
        };
        slider.setRoundRadiusDp(12);
        slider.setDrawShadow(false);
        slider.setBackgroundColor(ColorUtils.blendARGB(palette.surfaceContainer, palette.text, 0.12f));
        slider.setSpeed(speed, false);
        slider.setOnValueChange((value, fromUser) -> {
            // The sheet's lambda verbatim: the callback's float is the slider's NORMALIZED
            // 0..1 position - clamp it, feed setValue, convert through getSpeed(v).
            float v = Utilities.clamp01(value);
            if (Math.abs(slider.getValue() - v) > 0.001f) {
                slider.setValue(v, true);
            }
            MediaController.getInstance().setPlaybackSpeed(true, slider.getSpeed(v));
            PlayerHook.applyPlaybackParameters();
        });
        o.addView(slider, LayoutHelper.createLinear(-1, 44));
        o.addSpaceGap();
        final float[] popupSpeeds = {0.5f, 1f, 1.2f, 1.5f, 1.7f, 2f};
        final int[] popupSpeedIcons = {R.drawable.msg_speed_slow, R.drawable.msg_speed_normal,
                R.drawable.msg_speed_medium, R.drawable.msg_speed_fast,
                R.drawable.msg_speed_veryfast, R.drawable.msg_speed_superfast};
        final int[] popupSpeedNames = {R.string.SpeedSlow, R.string.SpeedNormal, R.string.SpeedMedium,
                R.string.SpeedFast, R.string.SpeedVeryFast, R.string.SpeedSuperFast};
        for (int i = 0; i < popupSpeeds.length; i++) {
            final float preset = popupSpeeds[i];
            final int icon = popupSpeedIcons[i];
            final String name = LocaleController.getString(popupSpeedNames[i]);
            o.add(icon, name, () -> {
                MediaController.getInstance().setPlaybackSpeed(true, preset);
                PlayerHook.applyPlaybackParameters();
            });
            if (Math.abs(speed - preset) < 0.05f) {
                o.getLast().setColors(this.accentColor, this.accentColor);
            }
        }
        o.addGap();
        o.addChecked(PlayerConfig.isPitchEnabled(), R.drawable.msg_tone_on, PlayerStrings.get("pitch"), () -> {
            PlayerConfig.setPitchEnabled(!PlayerConfig.isPitchEnabled());
            PlayerHook.applyPlaybackParameters();
        });
        // The sheet's matchFirstCardWidth recipe (the 143 r3 UNSPECIFIED-width root cause):
        // the popup decor measures cards UNSPECIFIED-wide, the chain bottoms out at the
        // slider, and a 0-wide view is never drawn. The sheet measures at its own container's
        // bounds; ours resolves the container inside show(), so the window's root stands in.
        ViewGroup layout = o.getLayout();
        int maxContentWidth = 0;
        View root = this.speedButton.getRootView();
        if (layout != null && layout.getChildCount() >= 2 && root != null && root.getWidth() > 0) {
            for (int i = 1; i < layout.getChildCount(); i++) {
                View child = layout.getChildAt(i);
                child.measure(
                        View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.AT_MOST));
                maxContentWidth = Math.max(maxContentWidth,
                        child.getMeasuredWidth() - child.getPaddingLeft() - child.getPaddingRight());
            }
        }
        slider.getLayoutParams().width = Math.max(AndroidUtilities.dp(120), maxContentWidth);
        o.setDismissOnMoveOutside(true);
        this.speedPopup = o;
        o.show();
    }

    private int resolveCapsuleRadiusDp() {
        for (ViewParent parent = this.host.getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof DialogsActivityTopPanelLayout) {
                // getDefaultRadiusDp exists only on 13.1.1 (javap on the 12 jar) - reflected,
                // with the app's own 18 as the miss answer.
                try {
                    Method method = DialogsActivityTopPanelLayout.class.getMethod("getDefaultRadiusDp");
                    Object result = method.invoke(parent);
                    if (result instanceof Integer) {
                        return (Integer) result;
                    }
                } catch (Throwable ignored) {
                }
                return 18;
            }
            if (parent instanceof ChatActivityTopPanelLayout) {
                return 18;
            }
        }
        return 18;
    }

    private int resolveCoverRadiusDp() {
        return Math.max(0, Math.min(18, Math.min(resolveCapsuleRadiusDp(), 24) - 6));
    }

    private void updateCoverRadius(float f) {
        if (f <= 0.0f || this.voice) {
            this.coverView.setRadiusOverride(-1.0f);
        } else {
            this.coverView.setRadiusOverride(Math.max(0.0f, Math.min(AndroidUtilities.dp(36.0f) / 2.0f, Math.min(AndroidUtilities.dp(resolveCapsuleRadiusDp()), (AndroidUtilities.dp(48.0f) - f) / 2.0f) - AndroidUtilities.dp(6.0f))));
        }
    }

    private ExpressiveStateDrawable createBackground() {
        return new ExpressiveStateDrawable(15.0f).setInset(3.0f);
    }

    /** The three 36 dp control slots on the right: margins 78/42/6, verbatim. */
    private static FrameLayout.LayoutParams createSlot(int i) {
        return LayoutHelper.createFrame(36, 36.0f, 53, 0.0f, 6.0f, ((2 - i) * 36) + 6, 0.0f);
    }

    /**
     * The switcher's slot view: OUR MarqueeTextView (the Phase 70 port, the old cards' title
     * rows), now that the class extends TextView and satisfies the switcher's slot type - the
     * reader's walk asked for the plugin's own marquee code, not the platform one. The size,
     * face and colour are the app's createLine pair (14 sp bold title / 13 sp subtitle); the
     * vertical centring and the swap animation come from the switcher's own handling.
     */
    private TextView createLine(Context context, int i, boolean z) {
        MarqueeTextView textView = new MarqueeTextView(context);
        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, i);
        textView.setTextColor(z ? this.titleColor : this.subtitleColor);
        textView.setTypeface(z ? AndroidUtilities.bold() : AndroidUtilities.regular());
        return textView;
    }

    /* Ours: the cover binding - the app's PlayerCovers.setCover at z=false, its mini ask
     * (the host's own helper binds the same shape): the owned file cover, else the thumb
     * location (the document 360 thumb, or the small artwork URL when the message carries
     * no thumb - the app's getThumbLocation chain), else the placeholder. z=false skips the
     * 1280 step and the artwork-URL full ask, so the mini never binds Apple's 600x600
     * result; its only Apple reach is the 100x100 loading URL for a thumb-less track, the
     * built-in player's own behaviour (Phase 144). Every call verified on the 12.x jar.
     * The return says whether something was bound; false parks the placeholder. */
    private static boolean bindCover(ImageReceiver imageReceiver, MessageObject messageObject) {
        Bitmap file = PlayerArt.fileCover(messageObject);
        if (file != null && !file.isRecycled()) {
            try {
                imageReceiver.setImageBitmap(file);
            } catch (Throwable ignored) {
                return false;
            }
            return true;
        }
        ImageLocation thumb = PlayerArt.thumbLocation(messageObject);
        try {
            // The fifth argument's null fits both the Drawable and the String overloads - the
            // cast picks the Drawable one, the shape CoverImage's BackupImageView path proves.
            if (thumb != null) {
                imageReceiver.setImage(thumb, null, null, null, (Drawable) null, messageObject, 1);
            } else {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
        return true;
    }

    /* Ours: the seed ask. The app extracts through CoverColorExtractor; ours rides
     * PlayerArt.requestSeed so the Phase 108 settle machinery (the upgrade gates, the
     * pending drains, the 450 ms glide on the sheet side) carries this surface too. The
     * source key names what the slot was bound from - "f" for the embedded file cover,
     * the receiver's own key for a location bind - and a null key falls back to the size
     * rule alone. */
    private void requestCoverColors() {
        if (!this.active || this.voice || this.boundMessage == null) {
            return;
        }
        ImageReceiver currentReceiver = this.coverView.getCurrentReceiver();
        if (currentReceiver == null || !currentReceiver.hasBitmapImage()) {
            return;
        }
        Bitmap bitmap = currentReceiver.getBitmap();
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        String sourceKey = this.coverView.getCurrentSourceKey();
        if (sourceKey == null) {
            sourceKey = stripKey(currentReceiver.getImageKey());
        }
        final MessageObject messageObject = this.boundMessage;
        PlayerArt.requestSeed(messageObject, bitmap, sourceKey, PlayerColors.fallbackSeed(this.resourcesProvider), seed -> {
            if (this.boundMessage == messageObject) {
                updateColors();
            }
        });
    }

    private static String stripKey(String raw) {
        if (raw == null) {
            return null;
        }
        int at = raw.indexOf('@');
        return at >= 0 ? raw.substring(0, at) : raw;
    }

    /**
     * The app's {@code LegacyState} record, de-sugared for {@code --release 11}: the params
     * and background of the speed and silent buttons, captured on first activation and
     * restored on deactivate - the whole OFF story of the Colored mini player switch.
     */
    private static final class LegacyState {
        private final ViewGroup.LayoutParams params;
        private final Drawable background;

        private LegacyState(ViewGroup.LayoutParams layoutParams, Drawable drawable) {
            this.params = layoutParams;
            this.background = drawable;
        }

        public static LegacyState capture(View view) {
            if (view != null) {
                return new LegacyState(view.getLayoutParams(), view.getBackground());
            }
            return null;
        }

        public void restore(View view) {
            view.setLayoutParams(this.params);
            view.setBackground(this.background);
        }
    }

    /**
     * The app's CoverView, one for one: two ImageReceivers crossfading through the 0.8/380
     * swap spring (the old cover scales to 0.8 and fades, the new one fades in from 0.8),
     * the placeholder round-rect + music icon behind both, and the radius overrides the
     * swipe shrink drives. Only the bind differs: PlayerCovers.setCover became
     * {@link #bindCover}, the CoverImage precedence.
     */
    public static class CoverView extends View {
        private final AvatarDrawable[] avatarDrawables;
        private int containerColor;
        private int coverRadius;
        private int current;
        private final Utilities.Callback<ImageReceiver> onImageSet;
        private final Drawable placeholderIcon;
        private final Paint placeholderPaint;
        private final boolean[] placeholders;
        private final float[] radii;
        private float radiusOverride;
        private final ImageReceiver[] receivers;
        private float swap;
        private final SpringAnimation swapSpring;
        // Ours: what each slot was bound from ("f" for the embedded file cover), so the
        // seed's upgrade test grades this surface like every other one; null means the
        // receiver's own image key, read at the didSetImage delegate.
        private final String[] sourceKeys = new String[2];
        private final boolean[] voices;

        public CoverView(Context context, Utilities.Callback<ImageReceiver> callback) {
            super(context);
            this.receivers = new ImageReceiver[2];
            this.avatarDrawables = new AvatarDrawable[2];
            this.placeholders = new boolean[2];
            this.radii = new float[2];
            this.voices = new boolean[2];
            this.coverRadius = AndroidUtilities.dp(12.0f);
            this.placeholderPaint = new Paint(1);
            this.swap = 1.0f;
            this.radiusOverride = -1.0f;
            this.onImageSet = callback;
            for (int i = 0; i < 2; i++) {
                this.receivers[i] = new ImageReceiver(this);
                this.receivers[i].setRoundRadius(this.coverRadius);
                final int index = i;
                this.receivers[i].setDelegate(new ImageReceiver.ImageReceiverDelegate() {
                    @Override
                    public void didSetImage(ImageReceiver imageReceiver, boolean set, boolean thumb, boolean memCache) {
                        if (set && index == CoverView.this.current && CoverView.this.onImageSet != null) {
                            CoverView.this.onImageSet.run(imageReceiver);
                        }
                    }

                    @Override
                    public void onAnimationReady(ImageReceiver imageReceiver) {
                    }
                });
                this.radii[i] = this.coverRadius;
                this.avatarDrawables[i] = new AvatarDrawable();
            }
            Drawable drawable = ContextCompat.getDrawable(context, R.drawable.files_music);
            this.placeholderIcon = drawable != null ? drawable.mutate() : null;
            this.swapSpring = createSpring(0.8f, 380.0f, 0.002f, aFloat -> {
                this.swap = aFloat;
                invalidate();
            });
            this.swapSpring.addEndListener(new DynamicAnimation.OnAnimationEndListener() {
                @Override
                public void onAnimationEnd(DynamicAnimation dynamicAnimation, boolean canceled, float value, float velocity) {
                    if (canceled) {
                        return;
                    }
                    CoverView.this.receivers[1 - CoverView.this.current].clearImage();
                    CoverView.this.placeholders[1 - CoverView.this.current] = false;
                }
            });
        }

        public void setCoverRadius(int i) {
            if (this.coverRadius == i) {
                return;
            }
            this.coverRadius = i;
            for (int i2 = 0; i2 < 2; i2++) {
                if (!this.voices[i2]) {
                    this.radii[i2] = i;
                    this.receivers[i2].setRoundRadius(i);
                }
            }
            invalidate();
        }

        public void setRadiusOverride(float f) {
            if (this.radiusOverride == f) {
                return;
            }
            this.radiusOverride = f;
            for (int i = 0; i < 2; i++) {
                this.receivers[i].setRoundRadius((int) ((f < 0.0f || this.voices[i]) ? this.radii[i] : f));
            }
            invalidate();
        }

        public ImageReceiver getCurrentReceiver() {
            if (this.placeholders[this.current]) {
                return null;
            }
            return this.receivers[this.current];
        }

        public String getCurrentSourceKey() {
            return this.sourceKeys[this.current];
        }

        public void setColors(int i, int i2) {
            this.containerColor = i2;
            Drawable drawable = this.placeholderIcon;
            if (drawable != null) {
                drawable.setColorFilter(new PorterDuffColorFilter(i, PorterDuff.Mode.SRC_IN));
            }
            invalidate();
        }

        public void set(MessageObject messageObject, boolean z, boolean z2) {
            if (z2) {
                this.current = 1 - this.current;
            }
            ImageReceiver[] imageReceiverArr = this.receivers;
            int i = this.current;
            ImageReceiver imageReceiver = imageReceiverArr[i];
            this.voices[i] = z;
            this.radii[i] = z ? AndroidUtilities.dp(18.0f) : this.coverRadius;
            imageReceiver.setRoundRadius((int) this.radii[this.current]);
            this.placeholders[this.current] = false;
            if (z) {
                // The voice path never binds in our build (the hook gates on isMusic), so the
                // peer stays null and the AvatarDrawable's placeholder draws - the app's
                // PlayerCovers.getVoicePeer has no equivalent to port.
                this.avatarDrawables[this.current].setInfo(messageObject.currentAccount, (TLObject) null);
                imageReceiver.setForUserOrChat(null, this.avatarDrawables[this.current]);
                this.sourceKeys[i] = null;
            } else if (!bindCover(imageReceiver, messageObject)) {
                this.placeholders[this.current] = true;
                this.sourceKeys[i] = null;
            } else {
                this.sourceKeys[i] = PlayerArt.fileCover(messageObject) != null ? "f" : null;
            }
            if (z2) {
                this.swap = 0.0f;
                animateSpring(this.swapSpring, 0.0f, 1.0f);
            } else {
                this.swapSpring.cancel();
                this.swap = 1.0f;
                this.receivers[1 - this.current].clearImage();
                this.placeholders[1 - this.current] = false;
            }
            invalidate();
        }

        /**
         * The file probe's landing (Phase 151): the embedded art replaces the location bind
         * on the current slot. The source key is written BEFORE the bitmap - the
         * didSetImage delegate fires inside setImageBitmap and its read of the source key
         * is the seed ask, which must ride "f" for the upgrade ladder to write the ledger
         * (a null-source run delivers but never writes, the 1.12.499 guard).
         */
        public void installFileCover(Bitmap bitmap) {
            if (bitmap == null || bitmap.isRecycled()) {
                return;
            }
            this.placeholders[this.current] = false;
            this.sourceKeys[this.current] = "f";
            try {
                this.receivers[this.current].setImageBitmap(bitmap);
            } catch (Throwable ignored) {
                this.sourceKeys[this.current] = null;
                return;
            }
            invalidate();
        }

        @Override
        public void onAttachedToWindow() {
            super.onAttachedToWindow();
            for (ImageReceiver imageReceiver : this.receivers) {
                imageReceiver.onAttachedToWindow();
            }
        }

        @Override
        public void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            this.swapSpring.cancel();
            this.swap = 1.0f;
            for (ImageReceiver imageReceiver : this.receivers) {
                imageReceiver.onDetachedFromWindow();
            }
        }

        @Override
        public void onDraw(Canvas canvas) {
            float f = this.swap;
            if (f >= 1.0f) {
                drawLayer(canvas, this.current, 1.0f, 1.0f);
                return;
            }
            float fClamp01 = Utilities.clamp01(f);
            drawLayer(canvas, 1 - this.current, 1.0f - (fClamp01 * 0.2f), 1.0f - Utilities.clamp01(fClamp01 / 0.5f));
            drawLayer(canvas, this.current, Math.min(1.0f, (this.swap * 0.2f) + 0.8f), Utilities.clamp01((fClamp01 - 0.15f) / 0.85f));
        }

        private void drawLayer(Canvas canvas, int i, float f, float f2) {
            if (f2 <= 0.0f || f <= 0.0f) {
                return;
            }
            float width = getWidth();
            float height = getHeight();
            float f3 = this.radiusOverride;
            if (f3 < 0.0f || this.voices[i]) {
                f3 = this.radii[i];
            }
            float f4 = f3;
            canvas.save();
            canvas.scale(f, f, width / 2.0f, height / 2.0f);
            this.placeholderPaint.setColor(this.containerColor);
            this.placeholderPaint.setAlpha((int) (Color.alpha(this.containerColor) * f2));
            canvas.drawRoundRect(0.0f, 0.0f, width, height, f4, f4, this.placeholderPaint);
            ImageReceiver imageReceiver = this.receivers[i];
            if (this.placeholderIcon != null && !this.voices[i] && (this.placeholders[i] || !imageReceiver.hasBitmapImage() || imageReceiver.getCurrentAlpha() < 1.0f)) {
                int iDp = AndroidUtilities.dp(20.0f);
                float f5 = iDp;
                int i2 = (int) ((width - f5) / 2.0f);
                int i3 = (int) ((height - f5) / 2.0f);
                this.placeholderIcon.setBounds(i2, i3, i2 + iDp, iDp + i3);
                this.placeholderIcon.setAlpha((int) (255.0f * f2));
                this.placeholderIcon.draw(canvas);
            }
            if (!this.placeholders[i]) {
                imageReceiver.setImageCoords(0.0f, 0.0f, width, height);
                imageReceiver.setAlpha(f2);
                imageReceiver.draw(canvas);
            }
            canvas.restore();
        }
    }
}
