package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.dpf2;
import static org.telegram.messenger.LocaleController.getString;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;

import crescendo.player.translation.TranslationEngine;
import crescendo.player.translation.TranslationHold;
import org.telegram.messenger.R;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.audioinfo.AudioInfo;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBarMenuSlider;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AudioPlayerAlert;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.SeekSpeedDrawable;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;

import crescendo.player.PlayerConfig;

public class PlayerSheet extends BottomSheet implements NotificationCenter.NotificationCenterDelegate,
        DownloadController.FileDownloadProgressListener, PlayerQueueView.Delegate {

    public static PlayerSheet instance;

    private static final float[] SPEEDS = {1f, 1.2f, 1.5f, 1.7f, 2f, 0.5f};
    private static final CubicBezierInterpolator EMPHASIZED = new CubicBezierInterpolator(0.2, 0, 0, 1);
    private static final PathInterpolator BACK_GESTURE = new PathInterpolator(0.1f, 0.1f, 0f, 1f);

    private final LaunchActivity activity;
    private final int account;
    private final boolean dark;
    private final int fallbackSeed;
    private final FrameLayout root;
    private final PlayerLayout layout;
    private final FrameLayout header;
    private final ImageView collapseButton;
    private final ImageView moreButton;
    private final PlayerIcon collapseIcon = PlayerIcon.stroke(PlayerIcon.CHEVRON_DOWN, 24);
    private final PlayerIcon moreIcon = PlayerIcon.fill(PlayerIcon.MORE, 24);
    // The header buttons' expressive containers (Phase 104): bare treatments — the ripple is
    // the only feedback behind these two (the app's :2407 setColors(icon, 0)).
    private final ExpressiveStateDrawable collapseBackground = new ExpressiveStateDrawable(12f);
    private final ExpressiveStateDrawable moreBackground = new ExpressiveStateDrawable(12f);
    // The shipped glyph webps (Phase 104 Part C): the heart's two faces and the header's down
    // arrow, decoded from the payload paths once per sheet open; null keeps our drawn glyphs.
    private BitmapDrawable likeGlyph;
    private BitmapDrawable likeActiveGlyph;
    private BitmapDrawable arrowGlyph;
    private final TextView headerTitle;
    private final TextView headerSubtitle;
    /** The title + subtitle between the header's buttons — GONE on the landscape page. */
    private final LinearLayout headerCenter;
    // The "Track X of Y" counter's state: the dialog the count was asked for (0 = the loaded
    // playlist only — a profile playlist or a global search never asks) and the answer, reset on
    // every count-dialog change, the app's own shape (MusicPlayerSheet :2558-2564).
    private int musicCount;
    private long musicCountDialogId;
    private final CoverImage cover;
    private final LinearLayout titleRow;
    private final MarqueeTextView titleView;
    private final MarqueeTextView artistView;
    private final MorphButton likeButton;
    private final PlayerIcon heartIcon = PlayerIcon.stroke(PlayerIcon.HEART, 24);
    private final LinearLayout lyricsPanel;
    private final CoverImage smallCover;
    private final MarqueeTextView smallTitle;
    private final MarqueeTextView smallArtist;
    private final LyricsView lyricsView;
    /** The lyrics page's small song card row — GONE on the landscape page. */
    private final LinearLayout smallRow;
    /** The cover field, which the sheet hosts itself unless the style is System (see applyBackgroundStyle). */
    private final LyricsBackgroundView coverField;
    /**
     * The glass buttons' shared backdrop (Phase 121): a source RenderNode holding a copy of
     * what sits behind the portrait controls — the sheet's flat base plus this field's
     * picture. Null below API 31 (no RenderEffect, the ladder's floor) — the MD3 stop never
     * creates it and the flat look stays byte-identical.
     */
    private GlassBackdrop glassBackdrop;
    private final TextView sourceView;
    private final WavySeekBar seekBar;
    private final TextView bubble;
    private final GradientDrawable bubbleBg = new GradientDrawable();
    private final LinearLayout timeRow;
    private final TextView timeNow;
    /** The right time label: tap toggles the ticking remaining against the track's total
     *  (Phase 117) — an instant swap, the app's own toggle has no animation. */
    private final TextView timeLeft;
    /** The duration label's flip — a field so setLandscape can yield it (the dock overlap, r19). */
    private View.OnClickListener timeClickListener;
    /** §BA walk r3: the collapse drag-down's start y, −1 between gestures. */
    private float collapseDragY = -1f;
    private final ControlsRow controls;
    private final LinearLayout group;
    private final MorphButton speedButton;
    private final MorphButton lyricsButton;
    private final MorphButton queueButton;
    /**
     * The page's text views the Full font scope re-faces (Phase 99), with the faces they wore
     * before the first swap — see the capture at the end of the constructor. The marquees are
     * their own group: MarqueeTextView is a View with its own paint, not a TextView.
     */
    private final TextView[] typefaceViews;
    private final Typeface[] baseTypefaces;
    private final MarqueeTextView[] marqueeTypefaceViews;
    private final Typeface[] marqueeBaseFaces;
    private final Bulletin.Delegate bulletinDelegate = new Bulletin.Delegate() {
        @Override
        public int getBottomOffset(int tag) {
            return getBottomInset();
        }

        @Override
        public boolean bottomOffsetAnimated() {
            return true;
        }

        @Override
        public int getTopOffset(int tag) {
            return 0;
        }

        @Override
        public boolean clipWithGradient(int tag) {
            return false;
        }

        @Override
        public void onBottomOffsetChange(float offset) {
        }

        @Override
        public void onShow(Bulletin bulletin) {
        }

        @Override
        public void onHide(Bulletin bulletin) {
        }

        @Override
        public boolean allowLayoutChanges() {
            return true;
        }
    };

    private final Paint backgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF morphFrom = new RectF();
    private final RectF morphTo = new RectF();
    private final RectF morphCoverFrom = new RectF();
    private final RectF morphCoverTo = new RectF();
    private final RectF morphCoverBase = new RectF();
    private final RectF morphRect = new RectF();
    private final RectF morphCover = new RectF();
    private final Rect morphSrc = new Rect();
    private final Path morphPath = new Path();
    private final Paint morphPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private PlayerTransitionSource transitionSource;
    private View morphCoverView;
    /** The glass card's view-space rect scratch (the stage morph's per-frame read). */
    private final RectF stageCardRect = new RectF();
    private float morphCoverBaseRadius;
    private boolean backPreview;
    private float backProgress;
    private int backDirection;
    private ValueAnimator backAnimator;
    private boolean skipMorph;
    private boolean closing;
    private boolean detached;
    private ValueAnimator morphAnimator;
    private ValueAnimator slideAnimator;
    private float morphProgress = -1f;
    private float morphFromRadius;
    private float morphToRadius;
    private float morphCoverFromRadius;
    private float morphCoverToRadius;
    private int morphFromColor;
    private Bitmap morphSnapshot;
    private Bitmap morphCoverBitmap;
    private int morphBarsState = -1;
    private boolean underLightStatus;
    private boolean underLightNav;
    private final RectF backgroundRect = new RectF();
    private PlayerColors colors;
    private ValueAnimator colorAnimator;
    // The standing settle target (the app's targetColors): the dedupe reads it, so an
    // identical re-ask never restarts a running or finished glide.
    private PlayerColors colorsTarget;
    // The arrow glyph's tint, cached by colour (Phase 149): applyColors runs again on every
    // non-animated palette pass (onConfigChanged chains, the settle's own non-animated arm),
    // and an equal re-ink must not allocate a fourth PorterDuffColorFilter for the same
    // colour. During the 450 ms glide the blend changes c.text per frame, so the filter
    // still rebuilds per frame there — the churn is inherent to blending, and hoisting it
    // would quantize the arrow's colour mid-glide (a look change, refused).
    private boolean arrowTintValid;
    private int arrowTintApplied;
    private MessageObject current;
    // The loaded amount's 500 ms throttle (the app's lastBufferedPositionCheck).
    private long lastBufferedCheck;
    private Runnable coverRefresh;
    private String currentKey;
    /** The current track's canvas URL, as the delivery answered it — the ambient's settings
     * flip re-seats from it (§O: the ambient is the canvas's only consumer in this build; the
     * §O.1 gate keeps every ambient path off the landscape look). */
    private String canvasUrl;
    // §AT: the consult's in-flight marker — a same-track rebind must not stack a second ask
    // while one for the same track is still open (the callbacks clear it whichever way they
    // answer, the guard-returns included).
    private String canvasConsultKey;
    /** The canvas's one stream lease (§O build B): acquired once per URL at the delivery,
     * released at every drop; the ambient and the backdrop are its consumers. */
    private MotionCoverStream canvasStream;
    /** The page-wide backdrop: the ambient's mirror base +, from §AH, the video seat over
     * it (blurred, graded, melting into the ambient toward the bottom). Constructed on
     * every API (r2 dropped the RenderEffect floor for the mirror); the VIDEO binds only
     * from API 31 (the GlassBackdrop gate's precedent) — below it the ambient carries alone. */
    private CanvasBackdropView backdrop;
    /** The tap fade's state (§O point 3): the cover page's card faded out over the backdrop. */
    private boolean coverRevealed;
    // §AU walk r3: WHO hid the card. The §AS auto-hide's hide belongs to ITS canvas song
    // only — the next transition returns the card with the strip's flight (the
    // canvasless→canvasless look) and §AS re-hides at the new canvas's reveal. The §AU
    // survival is the manual hide's rule alone.
    private boolean hiddenByAutoHide;
    // §BH (F14): the hidden state that the CANVAS owns — the landscape entry's seed, the
    // stage's first frame, and the rotation carry. A manual tap-hide never sets it. When the
    // canvas is genuinely absent (a miss) this state must end on BOTH orientations: the
    // survival clock is the manual hide's rule, and holding a card whose canvas never
    // existed is the reader's cover-gone (visible through the flight, killed at the
    // landing's §T write-back).
    private boolean hiddenByCanvasCarry;

    /** §BH: the §T base's owner test — the card parks at 0 only when a LIVE canvas owns the
     * screen. The carried hidden state whose canvas just proved absent lands the card
     * visible (the reader's post-fix flash: the landing wrote 0 off the stale flag, the F12
     * heal caught it a beat later — the flash-then-reshow). */
    private boolean hiddenCardOwnedByCanvas() {
        return coverRevealed && canvasUrl != null;
    }
    // §AU: the hidden cover's survival accounting. transitionCounter ticks once per real
    // song change (the changed bind is the only incrementer, so an intent + its bind count
    // as one); hiddenAtTransition records the counter at the moment the card hid. A
    // transition with counter - hiddenAtTransition >= 2 returns the cover through the peek
    // arrival; diff 1 keeps it hidden — hidden through the next song, back on the one after.
    private int transitionCounter;
    private int hiddenAtTransition = -1;
    /** §AS: the auto-hide's once-per-seat latch — the reveal end fires it once; seatCanvas
     *  clears it with the next song's seat (the reader's "only do it on the start"). */
    private boolean canvasAutoHideFired;
    private Runnable canvasAutoHideRun;
    // §AU walk r1: the deferred restore's backstop (cancelled by the landing, the detach
    // and any newer arm).
    private Runnable hiddenRestoreRun;
    // §AU walk r2: the backstop's re-post budget while the landing is still in flight.
    private int hiddenRestorePostpones;
    /** §AQ: the drop state last applied — the per-frame driver re-inks only on a flip. */
    private boolean lastTintDropActive;
    /** The portrait stage's mode (Phase 107): 0 the cover, 1 the lyrics panel, 2 the queue. */
    private int stageMode = PlayerConfig.STAGE_COVER;
    /**
     * The stage's three springs, one token pair each from the app's sheet (MusicPlayerSheet
     * :696-713): the cover-morph progress (0.8/380) and the two panels' alphas (1.0/1600).
     * One mode progress drives both side panels so a fast lyrics↔queue flip crossfades
     * without re-morphing the cover — the app's own shape.
     */
    private final Spring modeSpring = new Spring(0f, 380f, 0.8f, 0.002f);
    private final Spring lyricsAlphaSpring = new Spring(0f, 1600f, 1.0f, 0.002f);
    private final Spring queueAlphaSpring = new Spring(0f, 1600f, 1.0f, 0.002f);
    /** The bottom chrome's fade under the queue's keyboard (the app's keyboardLayout gate). */
    private final Spring chromeSpring = new Spring(1f, 1600f, 1.0f, 0.002f);
    /** Whether {@link #stageFrame} is chained; the runner unsets it when all springs settle. */
    private boolean stageAnimating;
    private long stageLastFrame;
    /** The up-next panel in the stage (Phase 107 Part B); portrait-only, null in landscape terms. */
    private PlayerQueueView queuePanel;
    private String lyricsKey;
    /** What the lookup found for the current track, so the chip can cycle its answers. */
    private LyricsRepository.Lookup lyricsLookup;
    /**
     * The lyrics the file itself carries, kept while the cascade runs. They are the fallback, not
     * the first answer: a provider that knows the track has better timing than the file usually
     * does, and the reader asked for the providers to be used.
     */
    private LyricsDocument fileLyrics;
    /** The document the panel already drew, so a later stamp of the same answer does not reset it. */
    private LyricsDocument lastShownDocument;
    /** The provider behind {@link #lastShownDocument}, for the source-order tie-break below. */
    private LyricsSource lastShownSource;
    /** True once the reader picked an answer by hand, so the cascade stops overriding it. */
    private boolean lyricsPickedByReader;
    /**
     * The open quick-sources popup's rows, so a delivery can move their " · showing" suffix
     * while the popup stays up. Rows of a closed popup are detached and skipped on refresh.
     */
    private ArrayList<QuickSourceRow> quickSourceRows;
    /** True while the translation engine is working on the panel's song. */
    private boolean translationBusy;
    /**
     * The document the last completed translation pass was for, so a settled lookup redelivering
     * the same answer does not ask the provider again. Null after a failed pass, so the next
     * trigger — a redelivery, a settings change, the display switch — can try once more.
     */
    private LyricsDocument translationDoneFor;
    /**
     * What the last completed pass actually swapped in: the engine's rebuild of
     * {@link #translationDoneFor}. The panel's {@link #lastShownDocument} is this variant after a
     * swap, so the guards in {@link #translateNow} need it to tell "the panel already shows our
     * own work" (a redelivery must not re-ask) from "this document happens to carry translations"
     * (a source shipped its own) — {@link #hasTranslations} alone cannot, and mistaking the
     * engine's work for source-shipped text is what kept a settings change from re-translating.
     * Null after a failed or superseded pass.
     */
    private LyricsDocument translatedVariant;
    /**
     * True while the source label is showing the translating note instead of the derived credit,
     * so the settle's own label writes cannot bury the note mid-pass. A null write through
     * {@link #applySourceLabel} (a state reset) ends it.
     */
    private boolean translationNoteShowing;
    /**
     * Bumped at every pass start; the failure note's delayed restore only fires when this is
     * unchanged, so a note belonging to a newer pass is never buried by an older pass's timer.
     */
    private int translationNoteSeq;
    private boolean seeking;
    /**
     * The last lyrics position this sheet pushed through {@link #updateProgress()} (Phase
     * 126C): a paused notification re-reads the player and would push the identical position,
     * each push buying the lyrics surface one idle frame before its rest-stop. The guard lives
     * here rather than in the surface's setPosition because that same setter is the deliberate
     * re-aim of setStageMode, setLandscape and onLyricsTimingChanged, and the rewind hold's
     * 16 ms pushes must keep landing - positions change there, notifications do not. The
     * initial sentinel makes the first push always land.
     */
    private long lyricsPositionPushedMs = Long.MIN_VALUE;
    /** The raw position's dedupe (Phase 86): the document's energy map follows the UNSHIFTED
     * playhead, pushed per progress tick like the lyric push beside it. */
    private long motionPositionPushedMs = Long.MIN_VALUE;
    private float seekProgress;
    // The buffering observer's tag (Phase 104 Part E), generated once on first use — a field
    // initializer cannot touch the account here (it is a blank final assigned in the ctor).
    private int downloadObserverTag;
    // ===== Hold-to-seek (Phase 104, the app's onRewindHold :1143-1194 + rewindSeek :261-305) =====
    private final SeekSpeedDrawable seekSpeedDrawable = new SeekSpeedDrawable(this::invalidatePlateHost, false, true);
    private final Spring seekPlateSpring = new Spring(0, 380f, 0.8f, 0.002f);
    private float seekPlate;
    private long plateLastFrame;
    private int rewindingState;
    private int rewindPressedCount;
    private long lastRewindingTime;
    private long lastUpdateRewindingPlayerTime;
    private float rewindingProgress = -1f;
    private final Runnable rewindStepRunnable = this::rewindStep;
    private final Runnable rewindSeek = this::rewindSeekTick;
    // The forward rewind's raised playback speed is a 13.1.1-only host API (the prep proved the
    // 12.x jar lacks it), so both accessors resolve once through reflection; a host without them
    // runs the app's own paused-forward manual seek loop instead — app behaviour, not an invention.
    private static Method rewindSpeedMethod;
    private static Method rewindSpeedRestoreMethod;
    private static boolean rewindSpeedResolved;
    private Boolean lightBars;
    private boolean touchInLyrics;
    private float dragStartX;
    private float dragStartY;
    private boolean dragTracking;
    private boolean dragActive;
    private boolean coverAnimating;
    /** §BD walk r4: the veil rides the card's live pose (CoverControlsView.setVeilSource),
     *  so the controls view must redraw every frame the card moves — this pump invalidates
     *  it per animation frame while the card's pose is unsettled and stops when it settles
     *  (the parked card's 0 and the restored card's 1 are both settled states). */
    /** §BG walk r2: the pump's fresh-run carry — the start action fires before the
     *  animation's first frame, so the settled-pose check below reads the slide's START
     *  pose (translation still 0, alpha still 1) on the first run and the pump would die
     *  at once, freezing the veil at the card's start rect for the whole slide (the
     *  reader's report). One unconditional re-post carries it into the first frame; from
     *  there the pose check drives. The drag rides never hit this — the finger's move had
     *  already unsettled the pose before their commit started the pump. */
    private boolean pumpFresh;

    private final Runnable veilPump = new Runnable() {
        @Override
        public void run() {
            if (coverControls == null) {
                return;
            }
            coverControls.invalidate();
            boolean fresh = pumpFresh;
            pumpFresh = false;
            if (fresh
                    || cover.getTranslationX() != 0f || cover.getTranslationY() != 0f
                    || cover.getRotation() != 0f
                    || cover.getScaleX() != 1f
                    || (cover.getAlpha() != 1f && cover.getAlpha() != 0f)) {
                layout.postOnAnimation(this);
            }
        }
    };

    private void startVeilPump() {
        layout.removeCallbacks(veilPump);
        pumpFresh = true;
        layout.postOnAnimation(veilPump);
    }
    /** Phase 116 Part A: the committed swipe's reveal latch — true while the cover sits parked
     *  at alpha 0 waiting for the new bind's first art (or the 600 ms timeout). */
    private boolean pendingReveal;
    private Runnable pendingRevealTimeout;
    /** The glass card's reveal fade (§O): a ValueAnimator over the machine's own card alpha
     *  — one at a time, cancelled by the next toggle and by the drop path's instant restore. */
    private ValueAnimator glassCardAnim;
    private final int touchSlop;
    /** The tap-to-hide's remembered down: a non-button cover down while the controls show,
     *  resolved at the release (a click hides, a palette drag does not). */
    private boolean coverTapTrack;
    private float coverTapX;
    private float coverTapY;
    /** The open 3-dots popup, for the back key: the menus open without focus (dontFocus -
     *  the bar fix), so the key would otherwise dismiss the whole player under the menu. */
    private ItemOptions openPopup;

    // --- Landscape (Phase 97) ------------------------------------------------------------------

    /** True while the layout passes see a window wider than tall (the app's test, MainActivity.kt:596). */
    private boolean landscapeLook;
    /** The cover's controls: the veil, Row A and the transport (CoverControlsView's javadoc). */
    private CoverControlsView coverControls;
    /**
     * The auto-hide's shared alpha (the app's {@code controlsShown} animateFloatAsState,
     * MainActivity.kt:1053-1061): one number rides the veil and the rows both.
     */
    private float controlsShown = 1f;
    private boolean controlsTarget = true;
    private ValueAnimator controlsAnimator;
    /** §BH: the sheet has lived a portrait measure — a later landscape flip is a genuine
     *  rotate, not a fresh landscape open. The dock-carry's discriminator: the rotate
     *  presents the dock (the app seeds its entry shown; the docked canvas-portrait the
     *  reader rotates from still had the seek bar up — the immersive fades timeRow,
     *  controls and group, never the bar), while the fresh open keeps the reader's
     *  2026-11-01 call (hidden until the first cover touch). */
    private boolean livedPortrait;
    /** The idle timer: one posted runnable at the app's Default delay (AppSettings.kt:347). */
    // §BH: the idle's hide holds while paused (the reference's dwell rule — the 1.12.622
    // record's shape): a paused song keeps the dock shown until the next touch re-arms.
    private final Runnable controlsIdle = () -> {
        if (!MediaController.getInstance().isMessagePaused()) {
            animateControls(false);
        }
    };
    /** The hide curve, cubic-bezier(0.4, 0, 0.2, 1) (MainActivity.kt:1058); the show curve is EMPHASIZED. */
    private static final PathInterpolator CONTROLS_HIDE_CURVE = new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    private static final long CONTROLS_SHOW_MS = 350;
    private static final long CONTROLS_HIDE_MS = 700;
    private static final long CONTROLS_IDLE_MS = 3000;
    /**
     * The cover's corner radius: dp(28) in portrait, the app's 2% of the cover in landscape
     * (COVER_CORNER_FRACTION, LyricsControls.kt:805). The outline provider, both root morph
     * corners and the morph's cover target read it, so a rotate mid-morph cannot round the
     * landscape cover 28 dp.
     */
    private int coverRadius;
    /**
     * The cover's second machine (Phase 116 Part B): the app's cover carousel, live only when
     * the Style setting says App and the look is portrait. Built once, added hidden, and
     * swapped against {@code cover} by {@link #applyCoverMachine()}; the layout passes route
     * measure/layout through {@link #coverView()}.
     */
    private PlayerCoverCarousel coverCarousel;
    private boolean carouselLive;
    /** The glass strip machine (Phase 138) and whether it is the live cover view. */
    private GlassCoverCarousel glassCarousel;
    private boolean glassLive;
    /** The carousel's committed swipe direction (+1 next / -1 previous), consumed by the
     *  rebind's setCover — the app's pendingDirection (MusicPlayerSheet.java:424-441). */
    private int pendingCoverDirection;
    /** §BD: the last URL a successful seat took — a same-URL re-seat shows its first frame
     *  at once (the identical content needs no second 900 reveal). */
    private String lastSeatedUrl;

    // --- §BD: the landscape stage (the canvas's panel-side video seat) -------------------------

    /**
     * True while the landscape stage is UP: a canvas is seated under the landscape look —
     * the dock is relocated to the screen-edge bottom-left, the touches retarget to the
     * stage span, the 3-dots rides the controls. The card's own exit waits for the stage's
     * first frame ({@link #onStageFirstFrame}); before that the page reads today's layout
     * with the wash rising (decision 6: the cover never moves out on a maybe). Every no-
     * canvas path answers false, which is what keeps it byte-identical.
     */
    private boolean landscapeStageUp;
    /** The stage span's right edge in root coordinates (the sheet's own layout arithmetic);
     *  the touch hit-test and the backdrop's geometry feed both read it. */
    private float stageSpanRight;
    /**
     * §BH (the reader's call of 2026-12-05 — "they should all happen so that they finish
     * and start at the same time"): the stage flip's ONE morph, carrying everything that
     * moves when the landscape stage arms or ends — the dock's three views (the title
     * block, the bar, the times) and the floating controls' box — on one clock, in step
     * with the card's own animation. The arm ({@link #beginFlipMorph(boolean)}) captures
     * the laid rects and HOLDS them: every layout pass re-lays the held rects and records
     * the natural ones, so the new arrangement never lands as a jump while the flip waits
     * (the arrival waits on the stage's first frame — the cover never moves out on a
     * maybe). The run ({@link #requestFlipMorph()}) glides the held rects to the natural
     * ones over {@link #FLIP_MORPH_MS} and starts with the card's own animation — its
     * exit at the stage's first frame, its return at the stage's end — so everything
     * starts together and ends together. The hold stays active through the run (the held
     * rect mutates to the lerped rect per frame, so a layout pass mid-morph lays the
     * current frame's rect — the §BI walk r1 stutter) and clears at t=1.
     *
     * <p>What this replaces — all but the last seen by the reader on 1.12.664: the
     * dock's morph (§BD walk r3) had no hold, so the layout pass after the arm landed
     * the dock at its new spot at once and the first frame then snapped it back and
     * replayed the move — "first the bar and name morph and then the cover does it
     * after a bit"; the controls' glide (§BI) waited for the card's exit to END (the
     * 2026-11-30 call, reversed by this one); and both ran 300 ms against the card's
     * 450. By the code (not seen on a screen): on a rotate-in the dock's capture was
     * the PORTRAIT rects — below the landscape page's bottom edge — and the first
     * frame replayed the move from there, so the dock blinked out and flew up from
     * below. A LOOK flip (a rotation) arms nothing now: the page re-lays whole, the
     * entry seed's own rule (decision 11).
     *
     * <p>The hold gates the canvasless fade: a stage flip moves the box instead of
     * blinking the controls.
     */
    private static final long FLIP_MORPH_MS = 450L;
    /** The flip's backstops — the release of a hold the card's own animation was to
     *  release, so each bound is tied to the wait it insures and never outruns it. The
     *  canvasless→canvas arm waits on the STAGE'S FIRST FRAME — a slow decoder is still
     *  loading, not dead — so its bound is the outer one: the slowest first frame on
     *  record is 2178 ms (a cache hit inside a stalled rotation, 02:49:22) and §BI's flat
     *  1500 ms backstop beat it — the glide ran 665 ms before the card had begun to
     *  leave (report B2); 5000 ms keeps more than double that worst case for the
     *  never-arrives case it exists for. The canvas→canvasless arm waits on nothing (the
     *  card's return starts on the next frame) and keeps the old bound. A fire is the
     *  abnormal path and logs as one. */
    private static final long FLIP_MORPH_FRAME_MS = 5000L;
    private static final long FLIP_MORPH_RESTORE_MS = 1500L;
    private boolean flipMorphHold;
    /** The run was asked for and waits for the layout pass that records the new arrangement. */
    private boolean flipMorphRunWanted;
    private ValueAnimator flipMorphAnim;
    private Runnable flipMorphBackstop;
    private long flipMorphArmedAt;
    private final FlipRect flipTitle = new FlipRect();
    private final FlipRect flipSeek = new FlipRect();
    private final FlipRect flipTime = new FlipRect();
    private final FlipRect flipControls = new FlipRect();
    /** True for the span of {@link #setLandscape(boolean)}: a look flip is no morph. */
    private boolean lookFlipping;

    // --- TEMP §BH probes (stripped at green): the flip's timing, report B1. ---
    /** True from a look flip until 3 s after it — the per-pass probes log inside it. */
    private boolean bhFlipWindow;
    private int bhMeasures;
    private int bhLayouts;
    private int bhStageFrames;
    private long bhStageTotal;
    private long bhStageMax;
    private long bhT0;
    private long bhLayoutT0;
    private long bhLapSet;
    private long bhLapLyrics;
    private long bhLapCover;
    private long bhLapCtl;
    private final Runnable bhFlipWindowEnd = () -> {
        bhFlipWindow = false;
        BH_FLIP_WINDOW = false;
        LyricsLog.debug("BH", "TEMP flip window end measures=" + bhMeasures + " layouts=" + bhLayouts
                + " stageFrames=" + bhStageFrames + " stageTotal=" + bhStageTotal
                + " ms stageMax=" + bhStageMax + " ms");
    };
    /** The stall sampler: a 16 ms heartbeat on the main thread, and a daemon watchdog that
     *  samples the main thread's stack while the heartbeat lags past 250 ms — the stall,
     *  named. */
    private volatile long bhBeatAt;
    private volatile boolean bhSampling;
    private final Runnable bhBeat = new Runnable() {
        @Override
        public void run() {
            bhBeatAt = SystemClock.elapsedRealtime();
            if (bhSampling) {
                AndroidUtilities.runOnUIThread(this, 16);
            }
        }
    };
    /** The flip window for the size-change probes in the other classes (a flip's new sizes
     *  land in the LAYOUT pass — the lyrics' whole-document re-layout runs in
     *  LyricsSurface.onSizeChanged, no view here overrides onMeasure). */
    static volatile boolean BH_FLIP_WINDOW;

    private void bhStartSampling() {
        if (bhSampling) {
            return;
        }
        bhSampling = true;
        bhBeatAt = SystemClock.elapsedRealtime();
        AndroidUtilities.runOnUIThread(bhBeat, 16);
        Thread watchdog = new Thread(() -> {
            long lastSample = 0;
            while (bhSampling) {
                long now = SystemClock.elapsedRealtime();
                long lag = now - bhBeatAt;
                if (lag > 250 && now - lastSample > 350) {
                    lastSample = now;
                    StackTraceElement[] stack = android.os.Looper.getMainLooper().getThread().getStackTrace();
                    StringBuilder sb = new StringBuilder();
                    int shown = 0;
                    for (int i = 0; i < stack.length && shown < 9; i++) {
                        if (sb.length() > 0) {
                            sb.append(" < ");
                        }
                        sb.append(bhFrame(stack[i]));
                        shown++;
                    }
                    for (StackTraceElement e : stack) {
                        if (e.getClassName().startsWith("crescendo.")) {
                            sb.append(" || ours: ").append(bhFrame(e));
                            break;
                        }
                    }
                    LyricsLog.warn("BH", "TEMP stall " + lag + " ms: " + sb);
                }
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "crescendo-bh-stall");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private static String bhFrame(StackTraceElement e) {
        String cls = e.getClassName();
        cls = cls.substring(cls.lastIndexOf('.') + 1);
        return cls + "." + e.getMethodName() + ":" + e.getLineNumber();
    }

    /** A size-change handler's cost inside the flip window ({@code t0} = its entry). */
    static void bhSizeLine(String who, int w, int h, long t0) {
        if (BH_FLIP_WINDOW) {
            LyricsLog.debug("BH", "TEMP flip size " + who + " " + w + "x" + h + " took "
                    + (SystemClock.elapsedRealtime() - t0) + " ms");
        }
    }
    // --- end TEMP §BH probes (report B1). ---
    /** The span's feather width (45% of the cover) — the solid span ends at
     *  {@code stageSpanRight - stageFeather}; the floating controls centre on the solid part. */
    private float stageFeather;
    /** The dock's geometry, derived from the metric cover at the landscape measure passes
     *  (the reference's dock pads, LyricsControls.kt:818-820 + LandscapeMetrics.kt:103). */
    private int dockGutter;
    private int dockInset;
    private int dockBottomPad;
    /** §BD walk r3: the stage dock's side margin — the bar's own visual distance from the
     *  screen bottom (the pad plus the touch box's slack under the drawn bar). */
    private int dockSideMargin;
    private int dockContentW;

    public PlayerSheet(Context context, Theme.ResourcesProvider resourcesProvider) {
        // Focusable — the queue's search field cannot open the keyboard without it: the host
        // only gives a focusable window a soft-input mode (BottomSheet :2062), and this is
        // exactly what the app's own sheet passes (MusicPlayerSheet :225).
        super(context, true, resourcesProvider);
        // The host's container caps a non-full-width sheet at max(0.8 * window, dp(480)) - in
        // portrait that is still the full width, but in landscape it squeezes the whole sheet
        // into a ~80% strip and the landscape branch measures inside it. The sheet is always
        // full-screen, so take the full width in both orientations (the held branch 1.12.116).
        fullWidth = true;
        Activity found = AndroidUtilities.findActivity(context);
        activity = found instanceof LaunchActivity ? (LaunchActivity) found : LaunchActivity.instance;
        if (activity != null && activity.getWindow() != null) {
            int flags = activity.getWindow().getDecorView().getSystemUiVisibility();
            underLightStatus = (flags & View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) != 0;
            underLightNav = (flags & View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR) != 0;
        }
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        occupyNavigationBar = true;
        drawNavigationBar = false;
        // The keyboard ride (the app's :321-323): the container translates above the IME, the
        // window itself does not resize, and the nav bar only overlays while it is up.
        doNotOverlayNavigationBar = true;
        occupyNavigationBarWithoutKeyboard = true;
        useSmoothKeyboard = !AndroidUtilities.isTablet();
        setApplyTopPadding(false);
        setApplyBottomPadding(false);

        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        account = playing != null ? playing.currentAccount : UserConfig.selectedAccount;
        currentAccount = account;
        dark = PlayerColors.isDark(resourcesProvider);
        fallbackSeed = PlayerColors.themeSeed(resourcesProvider);
        Integer seed = PlayerConfig.isColorFromCover() ? PlayerArt.cachedSeed(playing) : null;
        colors = seed != null
                ? coverPalette(playing, seed, paletteDark())
                : PlayerColors.fromSeed(fallbackSeed, paletteDark(), false);

        root = new FrameLayout(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(heightMeasureSpec), MeasureSpec.EXACTLY));
            }

            // TEMP §BH probe (stripped at green): the rotation's own arrival at our views.
            @Override
            protected void onConfigurationChanged(android.content.res.Configuration newConfig) {
                super.onConfigurationChanged(newConfig);
                LyricsLog.debug("BH", "TEMP flip onConfigurationChanged orient=" + newConfig.orientation);
            }
            // --- end TEMP §BH probe (report B1).

            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                if (morphProgress >= 0f || closing) {
                    return true;
                }
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    // §BA: any touch wakes the docked chrome back and re-arms the dwell
                    // (the reference's model — a touch resets the controls). Walk r2: the
                    // bar and the heart are the exceptions — they work in place while
                    // docked (hitInRoot rides the dock's translation), no wake.
                    if (!(immersive && (hitInRoot(seekBar, ev.getX(), ev.getY())
                            || hitInRoot(likeButton, ev.getX(), ev.getY())
                            || hitInRoot(moreButton, ev.getX(), ev.getY())
                            || hitInRoot(collapseButton, ev.getX(), ev.getY())))) {
                        canvasTouch();
                    }
                    touchInLyrics = (showingLyrics() && lyricsView.getVisibility() == VISIBLE && hitInRoot(lyricsView, ev.getX(), ev.getY()))
                            // The queue mode's rows count as the stage too (Phase 107): a swipe
                            // there belongs to the list's gate, not the sheet's dismissal.
                            || (stageMode == PlayerConfig.STAGE_QUEUE && queuePanel.getVisibility() == VISIBLE
                                    && hitInRoot(queuePanel, ev.getX(), ev.getY()));
                    // §BD: with the stage up the cover's rect becomes the whole span — any
                    // touch on the canvas shows the controls (the reference's own rule, the
                    // stage's solid part included), the tap-to-hide rides the same track.
                    // §BD walk r3 (the reader's): the dock's own views (the bar, the times,
                    // the song text) are NOT the canvas — a seek tap or drag neither shows
                    // the controls nor counts as the tap that hides them.
                    boolean dockHit = hitInRoot(seekBar, ev.getX(), ev.getY())
                            || hitInRoot(timeRow, ev.getX(), ev.getY())
                            || hitInRoot(titleRow, ev.getX(), ev.getY());
                    boolean stageHit = landscapeLook && landscapeStageUp && !dockHit
                            && ev.getX() <= stageSpanRight;
                    boolean coverHit = landscapeLook && coverControls != null
                            && (stageHit || hitInRoot(cover, ev.getX(), ev.getY()));
                    // The reader's tap-to-hide (2026-11-01): a down on a SHOWN cover that is
                    // not one of the buttons is remembered, and a release that never turned
                    // into a drag hides the controls at once - skipping the idle timer - on
                    // their own hide curve. Buttons, hidden covers and palette drags keep the
                    // app's rule (show + re-arm on every cover-rect event, :945).
                    coverTapTrack = coverHit && controlsTarget && !hitCoverControlsButton(ev);
                    if (coverTapTrack) {
                        coverTapX = ev.getX();
                        coverTapY = ev.getY();
                    }
                    if (coverHit) {
                        // The landscape auto-hide's trigger is the app's own: only a down inside the
                        // cover's rect shows the controls (MainActivity.kt:930-947, the
                        // onCover(it.position) filter) — lyric scrolls, timeline drags and dock
                        // touches never pop them.
                        showControls();
                    }
                } else if (action == MotionEvent.ACTION_MOVE && landscapeLook && coverControls != null
                        && (landscapeStageUp
                            ? ev.getX() <= stageSpanRight
                            : hitInRoot(cover, ev.getX(), ev.getY()))) {
                    // The app re-arms on every cover-rect event, not just the press (:945), so
                    // a cover drag longer than the idle delay does not fade the controls over a
                    // track being dragged. showControls is cheap on re-arm.
                    showControls();
                } else if (action == MotionEvent.ACTION_UP && coverTapTrack) {
                    coverTapTrack = false;
                    if (Math.abs(ev.getX() - coverTapX) <= touchSlop
                            && Math.abs(ev.getY() - coverTapY) <= touchSlop) {
                        // The click's dismissal: the hide runs on its own 700 ms curve now.
                        root.removeCallbacks(controlsIdle);
                        animateControls(false);
                    }
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    coverTapTrack = false;
                }
                boolean result = super.dispatchTouchEvent(ev);
                if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && touchInLyrics) {
                    touchInLyrics = false;
                    container.requestDisallowInterceptTouchEvent(false);
                }
                return result;
            }

            @Override
            public void setTranslationY(float translationY) {
                if (morphProgress >= 0f || backPreview) {
                    super.setTranslationY(0);
                    return;
                }
                super.setTranslationY(translationY);
                invalidate();
            }

            @Override
            protected void dispatchDraw(Canvas canvas) {
                if (morphProgress < 0f) {
                    float ty = getTranslationY();
                    if (ty > 0f) {
                        float r = coverRadius * Math.min(1f, ty / dp(56));
                        morphPath.rewind();
                        backgroundRect.set(0, 0, getWidth(), getHeight() + r);
                        morphPath.addRoundRect(backgroundRect, r, r, Path.Direction.CW);
                        canvas.save();
                        canvas.clipPath(morphPath);
                        super.dispatchDraw(canvas);
                        canvas.restore();
                        return;
                    }
                    super.dispatchDraw(canvas);
                    return;
                }
                drawMorphBackground(canvas);
                super.dispatchDraw(canvas);
                drawMorphForeground(canvas);
            }

            @Override
            protected void onDraw(Canvas canvas) {
                if (morphProgress >= 0f) {
                    return;
                }
                float r = coverRadius * Math.max(0f, Math.min(1f, getTranslationY() / dp(56)));
                backgroundPaint.setColor(colors.background);
                backgroundRect.set(0, 0, getWidth(), getHeight() + r);
                canvas.drawRoundRect(backgroundRect, r, r, backgroundPaint);
            }

            @Override
            protected void onAttachedToWindow() {
                super.onAttachedToWindow();
                Bulletin.addDelegate(this, bulletinDelegate);
            }

            @Override
            protected void onDetachedFromWindow() {
                super.onDetachedFromWindow();
                Bulletin.removeDelegate(this);
            }
        };
        root.setWillNotDraw(false);
        containerView = root;
        // The default fitting pads the container by every inset - in landscape the nav strip
        // shows through as a band at the bottom even with the show() walk, because the sheet's
        // own layout applies the insets it needs itself (the held branch 1.12.120, its third
        // piece of the right-band fix).
        root.setFitsSystemWindows(false);

        layout = new PlayerLayout(context);
        // TEMP §BH probe (stripped at green): the stall sampler starts with the sheet.
        bhStartSampling();
        root.addView(layout, LayoutHelper.createFrame(-1, -1));

        header = new FrameLayout(context);
        collapseButton = new ImageView(context);
        collapseButton.setScaleType(ImageView.ScaleType.CENTER);
        collapseButton.setImageDrawable(collapseIcon);
        // The header buttons wear the app's ES(12) with the bare treatment (Phase 104): the
        // ripple is their only container feedback; applyColors re-tints both every theme pass.
        collapseButton.setBackground(collapseBackground);
        collapseButton.setContentDescription(getString(R.string.Close));
        collapseButton.setOnClickListener(v -> dismiss());
        // §BA walk r3: a drag down from the arrow minimises the player too (the reader's
        // ask) — past the touch slop the gesture dismisses and eats the rest, a below-slop
        // release stays the button's own click.
        collapseButton.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    collapseDragY = ev.getRawY();
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (collapseDragY >= 0f && ev.getRawY() - collapseDragY
                            > ViewConfiguration.get(getContext()).getScaledTouchSlop()) {
                        collapseDragY = -1f;
                        dismiss();
                        return true;
                    }
                    return false;
                default:
                    return false;
            }
        });
        header.addView(collapseButton, LayoutHelper.createFrame(40, 40, Gravity.LEFT | Gravity.CENTER_VERTICAL));
        moreButton = new ImageView(context);
        moreButton.setScaleType(ImageView.ScaleType.CENTER);
        moreButton.setImageDrawable(moreIcon);
        moreButton.setBackground(moreBackground);
        moreButton.setContentDescription(getString(R.string.AccDescrMoreOptions));
        moreButton.setOnClickListener(this::showMenu);
        header.addView(moreButton, LayoutHelper.createFrame(40, 40, Gravity.RIGHT | Gravity.CENTER_VERTICAL));
        headerCenter = new LinearLayout(context);
        headerCenter.setOrientation(LinearLayout.VERTICAL);
        headerCenter.setGravity(Gravity.CENTER_HORIZONTAL);
        // The app's pair (MusicPlayerSheet :366-382): the bold name on top and a regular subtitle
        // under it, stacked directly — the caps "From chat" label, its 0.08 letterSpacing and the
        // 2 dp gap are gone; the container's own centring does the app's 22/18 dp row math, and
        // the title re-centres alone when the subtitle hides.
        headerTitle = new TextView(context);
        headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        headerTitle.setTypeface(AndroidUtilities.bold());
        headerTitle.setSingleLine(true);
        headerTitle.setEllipsize(TextUtils.TruncateAt.END);
        headerCenter.addView(headerTitle, LayoutHelper.createLinear(-2, -2, Gravity.CENTER_HORIZONTAL));
        headerSubtitle = new TextView(context);
        headerSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        headerSubtitle.setTypeface(AndroidUtilities.regular());
        headerSubtitle.setSingleLine(true);
        headerSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        headerCenter.addView(headerSubtitle, LayoutHelper.createLinear(-2, -2, Gravity.CENTER_HORIZONTAL));
        header.addView(headerCenter, LayoutHelper.createFrame(-1, -2, Gravity.CENTER, 56, 0, 56, 0));
        layout.addView(header);

        cover = new CoverImage(context, 120);
        cover.setProbeEmbeddedAlways(true);
        coverRadius = dp(28);
        cover.setRadius(coverRadius);
        cover.setListener(fallbackSeed, this::onSeed);
        cover.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), coverRadius);
            }
        });
        cover.setElevation(dp(14));
        cover.setOnTouchListener(this::onCoverTouch);
        layout.addView(cover);

        // The cover's second machine (Phase 116 Part B): the app's carousel, built once and
        // added hidden. The pages fly outside its bounds (the app's full-screen layer shape,
        // coordinate-identical at cover size), so the parent must not clip - the flag is read
        // at draw time and only loosens the cover's own overdraw, nothing else.
        layout.setClipChildren(false);
        coverCarousel = new PlayerCoverCarousel(context, 120);
        coverCarousel.setRadius(coverRadius);
        coverCarousel.setListener(fallbackSeed, this::onSeed);
        coverCarousel.setDelegate(new PlayerCoverCarousel.Delegate() {
            @Override
            public void onSwipe(int direction) {
                // The app's onSwipe (MusicPlayerSheet.java:424-441): remember the direction for
                // the rebind's setCover, reset the prev rewind, play.
                pendingCoverDirection = direction > 0 ? 1 : -1;
                preDropCanvasForSwitch();
                if (direction > 0) {
                    MediaController.getInstance().playNextMessage();
                } else {
                    MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                    if (mo != null) {
                        mo.audioProgressSec = 0;
                    }
                    MediaController.getInstance().playPreviousMessage();
                }
                // The app's defensive rewind: when the host did not rebind within the same
                // dispatch, the page spring returns to rest instead of sitting parked.
                coverCarousel.cancelPendingSwipe();
            }

            @Override
            public boolean canDrag() {
                // The app's canDrag (MusicPlayerSheet.java:446-448) minus its mode test: our
                // carousel never lives outside the portrait page. A single-track playlist is
                // static, exactly like the app's.
                try {
                    return MediaController.getInstance().getPlaylist().size() > 1;
                } catch (Throwable t) {
                    return false;
                }
            }

            @Override
            public MessageObject getNeighbor(int direction) {
                return getNeighborMessage(direction);
            }
        });
        coverCarousel.setElevation(dp(14));
        layout.addView(coverCarousel);
        // The cover's third machine (Phase 138): the glass strip, built hidden beside the
        // carousel — the same rationale as above (the slots fly outside the bounds and the
        // parent's setClipChildren(false) is already set), same elevation, its own sibling
        // delegate over the same sheet body. getNeighbor passes the strip's relative step
        // through: 0 is a direct read of the bound track, anything else the generalized
        // neighbour helper wraps modulo the playlist.
        glassCarousel = new GlassCoverCarousel(context, 120);
        glassCarousel.setRadius(coverRadius);
        glassCarousel.setListener(fallbackSeed, this::onSeed);
        // §O build B: the machines' center-card taps carry the canvas's tap fade (the plain
        // cover's own touch handler carries its tap; the reference's center tap is a non-goal,
        // so the fall-through is ours). A no-op while the gates fail.
        glassCarousel.centerTapAction = this::toggleCoverReveal;
        coverCarousel.centerTapAction = this::toggleCoverReveal;
        glassCarousel.setDelegate(new GlassCoverCarousel.Delegate() {
            @Override
            public void onSwipe(int direction) {
                pendingCoverDirection = direction > 0 ? 1 : -1;
                preDropCanvasForSwitch();
                if (direction > 0) {
                    MediaController.getInstance().playNextMessage();
                } else {
                    MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                    if (mo != null) {
                        mo.audioProgressSec = 0;
                    }
                    MediaController.getInstance().playPreviousMessage();
                }
                glassCarousel.cancelPendingSwipe();
            }

            @Override
            public boolean canDrag() {
                try {
                    return MediaController.getInstance().getPlaylist().size() > 1;
                } catch (Throwable t) {
                    return false;
                }
            }

            @Override
            public MessageObject getNeighbor(int offset) {
                return offset == 0 ? current : getNeighborMessageN(offset);
            }
        });
        glassCarousel.setElevation(dp(14));
        layout.addView(glassCarousel);
        // The initial machine, decided now and applied with plain visibility writes:
        // applyCoverMachine's full flip re-applies the lyrics visuals, whose titleRow (and the
        // panels after it) do not exist yet this early in the constructor — the 02:55 NPE that
        // made every App-mode open fall back to the host's own player. The art bind arrives
        // with the first bind(), the pause scale with the first updatePlayState, and any later
        // flip (the setting, the look) runs post-construction through applyCoverMachine.
        int coverAnim = PlayerConfig.getCoverAnimation();
        carouselLive = coverAnim == PlayerConfig.COVER_ANIM_APP;
        glassLive = coverAnim == PlayerConfig.COVER_ANIM_GLASS;
        cover.setVisibility(carouselLive || glassLive ? View.GONE : View.VISIBLE);
        coverCarousel.setVisibility(carouselLive ? View.VISIBLE : View.GONE);
        glassCarousel.setVisibility(glassLive ? View.VISIBLE : View.GONE);

        // The cover's controls (Phase 97): the veil, Row A and the transport, at the cover's own
        // elevation so they draw above it. The parked 1.12.119 overlay's lesson: added before any
        // later sibling and at the cover's elevation, or it draws behind the cover.
        coverControls = new CoverControlsView(context);
        coverControls.setDelegate(new CoverControlsView.Delegate() {
            @Override
            public void onShuffle() {
                MediaController.getInstance().setPlaybackOrderType(SharedConfig.shuffleMusic ? 0 : 2);
                updateModes(true);
            }

            @Override
            public void onRepeat() {
                int mode = SharedConfig.repeatMode;
                SharedConfig.setRepeatMode(mode == 0 ? 1 : mode == 1 ? 2 : 0);
                updateModes(true);
            }

            @Override
            public void onPrev() {
                // §BH (the §AT guard, now on the landscape dock too): the host's prev
                // RESTARTS the current song past its 10 s line (MediaController
                // .playPreviousMessage's audioProgressSec > 10 → seekToProgress(0)) — no
                // track change, no bind — so the pre-drop here killed the canvas + ambient
                // for a switch that never happened and nothing re-seated them (the reader's
                // landscape wedge: the same back-press report as §AT, through the dock
                // transport the guard never reached). Only a real switch pre-drops.
                MessageObject prevMo = MediaController.getInstance().getPlayingMessageObject();
                if (prevMo == null || prevMo.audioProgressSec <= 10) {
                    preDropCanvasForSwitch();
                }
                MediaController.getInstance().playPreviousMessage();
            }

            @Override
            public void onNext() {
                preDropCanvasForSwitch();
                MediaController.getInstance().playNextMessage();
            }

            @Override
            public void onPlay() {
                togglePlay();
            }

            @Override
            public void onQueue() {
                openQueue();
            }
        });
        coverControls.setVisibility(View.GONE);
        coverControls.setElevation(dp(14));
        // §BD walk r4: the veil is the card's visual stand-in — it reads the card's live
        // pose at draw time (the drag's slide, the rotation, the distance fade) so it moves
        // with the card instead of standing at the laid rect.
        coverControls.setVeilSource(cover);
        // §BD Part 2: the pills refract the shared backdrop (the stage's pixels behind
        // them) — the same source every glass surface wears. The backdrop is built later
        // (at the root's setup), so the hand-off posts; the pills draw plain until it lands.
        coverControls.setGlassBackdrop(glassBackdrop);
        layout.addView(coverControls);

        titleRow = new LinearLayout(context);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(context);
        titles.setOrientation(LinearLayout.VERTICAL);
        // The full player's title and artist are MarqueeTextViews (Phase 70): a long name scrolls
        // like the app's instead of ellipsizing. Single line is inherent; no ellipsize.
        titleView = new MarqueeTextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        titleView.setTypeface(AndroidUtilities.bold());
        titles.addView(titleView, LayoutHelper.createLinear(-1, -2));
        artistView = new MarqueeTextView(context);
        artistView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        titles.addView(artistView, LayoutHelper.createLinear(-1, -2, 0, 4, 0, 0));
        titleRow.addView(titles, LayoutHelper.createLinear(0, -2, 1f));
        likeButton = new MorphButton(context, heartIcon);
        // The heart in the app's shape (Phase 104): 40 dp on the bare ES(8) toggle — no
        // container, saved = the ES select morph + the shipped media_like_active webp. The
        // drawn stroke heart stays as the fallback when the payload decode fails.
        likeButton.setExpressive(new ExpressiveStateDrawable(8f).setSelectedRadius(20f));
        likeGlyph = loadGlyph(PlayerHook.likeGlyphPath);
        likeActiveGlyph = loadGlyph(PlayerHook.likeActiveGlyphPath);
        if (likeGlyph != null) {
            likeButton.setContentDrawable(likeGlyph);
            likeButton.setTintContent(true);
        }
        likeButton.setOnClickListener(v -> toggleProfile());
        titleRow.addView(likeButton, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 12, 0, 0, 0));
        layout.addView(titleRow);

        lyricsPanel = new LinearLayout(context);
        lyricsPanel.setOrientation(LinearLayout.VERTICAL);
        lyricsPanel.setVisibility(View.GONE);
        LinearLayout smallRow = this.smallRow = new LinearLayout(context);
        smallRow.setOrientation(LinearLayout.HORIZONTAL);
        smallRow.setGravity(Gravity.CENTER_VERTICAL);
        smallCover = new CoverImage(context, 28);
        smallCover.setProbeEmbeddedAlways(true);
        smallCover.setRadius(dp(16));
        smallRow.addView(smallCover, LayoutHelper.createLinear(56, 56));
        LinearLayout smallTitles = new LinearLayout(context);
        smallTitles.setOrientation(LinearLayout.VERTICAL);
        // The lyrics page's small song card joins the marquee too (the reader's call): its
        // "In the player" switch gates this row with the full player's title and artist.
        smallTitle = new MarqueeTextView(context);
        smallTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        smallTitle.setTypeface(AndroidUtilities.bold());
        smallTitles.addView(smallTitle, LayoutHelper.createLinear(-1, -2));
        smallArtist = new MarqueeTextView(context);
        smallArtist.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        smallTitles.addView(smallArtist, LayoutHelper.createLinear(-1, -2, 0, 2, 0, 0));
        smallRow.addView(smallTitles, LayoutHelper.createLinear(0, -2, 1f, Gravity.CENTER_VERTICAL, 14, 0, 0, 0));
        // All four labelled views exist by here — the single construction-time apply.
        applyMarquee();
        // The panel spans the sheet's full width so the lyric column's own 5% inset is the app's
        // 5cqw of the whole screen; the rows that are this sheet's own UI keep the 24dp side
        // margin the whole panel used to carry.
        smallRow.setPadding(dp(24), 0, dp(24), 0);
        // Phase 107: the small song card leaves the lyrics panel for the stage itself — the
        // queue panel mounts beside the lyrics one and the card stays pinned above BOTH (the
        // app's shape, one slot earlier satisfied). The panel's 12 dp top margin + the card's
        // 56 dp become the panel's top padding, so the lyric column sits exactly where it did.
        lyricsPanel.setPadding(0, dp(68), 0, 0);
        lyricsView = new LyricsView(context);
        // The sheet's home look is portrait: the compact Top scroll from the FIRST open. The
        // initial open never runs the portrait restore below — the orientation only "changes"
        // when it differs from landscapeLook (:4101), so a fresh open would keep the surface's
        // centred defaults and the sung line's top would sit in the fade with no previous-line
        // tail above it (the probe build read topAnchored=false on exactly this path). The
        // landscape branch clears the flag through setLandscapeAnchor; the rotate-back restores
        // it. The Phase 100 preview opts in the same way at its own construction.
        lyricsView.setTopAnchored(true);
        lyricsView.setDelegate(new LyricsView.Delegate() {
            @Override
            public void onAction(int state) {
                fetchLyrics();
            }

            @Override
            public void onSeek(long ms) {
                MessageObject mo = current;
                if (mo != null) {
                    // The line's time is in the lyrics' clock, which runs behind the player by
                    // the delays; give them back so the tapped line is the one that plays.
                    MediaController.getInstance().seekToProgressMs(mo, Math.max(0L, ms + lyricsDelayMs()));
                }
            }
        });
        lyricsView.applySettings();
        // The reader wants a little more air between the song card and the list. Growing this gap
        // instead of moving the panel keeps the top from being clipped and simply shows less of the
        // list's lower edge, which is the trade he asked for.
        lyricsPanel.addView(lyricsView, LayoutHelper.createLinear(-1, 0, 1f, 0, 26, 0, 0));
        coverField = lyricsView.coverField();
        // The sheet is the only thing that shows the field, so it owns the warp's frame clock: it
        // starts here and stops in detach(), which every close path goes through.
        coverField.setActive(true);
        // The ambient's frames re-record the glass fills (the refraction must carry the
        // canvas's colours, not just the warp beneath it) and re-draw the backdrop (its
        // mirror of the ambient's image — the record path cannot see children, and the
        // backdrop cannot see the ambient's invalidates).
        coverField.setAmbientFrameListener(new Runnable() {
            @Override
            public void run() {
                if (glassBackdrop != null) {
                    glassBackdrop.onWarpTick();
                }
                if (backdrop != null && backdrop.getVisibility() == View.VISIBLE) {
                    backdrop.invalidate();
                }
                // §AQ (walk r1): the drop deactivates the tint switches while the canvas
                // draws — the fills' governors read the flag in their own draws, the roles
                // re-ink here on the flip. The guard keeps settled canvas frames free.
                updateTintDropState();
                // §BD walk r1: the landscape melt band anchors to the static dock — the
                // per-frame feed applyImmersive gives the portrait dock never runs under
                // the look, so the ambient's own frames carry it.
                if (landscapeLook) {
                    feedAmbientBand();
                }
                // §BA: the ambient's up-state drives the dock — its start arms the dwell,
                // its end un-docks (the canvas is gone, the chrome returns).
                boolean up = coverField != null && coverField.ambientUp();
                if (up != lastImmersiveAmbientUp) {
                    lastImmersiveAmbientUp = up;
                    if (up) {
                        armImmersiveIdle();
                    } else {
                        cancelImmersiveIdle();
                        setImmersive(false, true);
                    }
                }
            }
        });
        // §AS (walk r1): the auto-hide's base is the canvas's FIRST FRAME — the same moment
        // the tint drop lands — not the reveal's end.
        coverField.setAmbientRevealStartedListener(new Runnable() {
            @Override
            public void run() {
                onCanvasRevealStarted();
            }
        });
        applyBackgroundStyle();
        // Phase 121: the glass backdrop exists from API 31 (the RenderEffect floor) whatever
        // the stored style — a settings flip to glass re-inks through the next draw without a
        // reopen. The class is only constructed behind the gate, which keeps its RenderNode
        // surface off the soft path's verification.
        if (Build.VERSION.SDK_INT >= 31) {
            glassBackdrop = new GlassBackdrop(root, coverField);
            glassBackdrop.setBlur(dp(GlassBackdrop.BLUR_DP));
            // §BD Part 2: the pills' refraction source — the real instance now exists, so
            // the constructor's earlier hand-off (null then) is corrected here.
            coverControls.setGlassBackdrop(glassBackdrop);
        }
        // §O build C + §AH: the canvas's page-wide backdrop, seated between the field and
        // the layout (the layout's contents — the machines, the panels, the controls — draw
        // over it). The base is the ambient's composite (the r2 correction); §AH adds the
        // video seat over it — blurred, graded, melting into the ambient toward the bottom —
        // which binds from API 31 only (the class guards its own RenderEffect floor).
        backdrop = new CanvasBackdropView(context);
        backdrop.setSource(coverField);
        root.addView(backdrop, 1, LayoutHelper.createFrame(-1, -1));
        // §BD: the landscape stage's first frame hands the turn over — the card fades out,
        // the hidden state takes over, the dock relocates.
        backdrop.setStageListener(this::onStageFirstFrame);
        // §AN: the glass fills refract the backdrop's composite when it is the visible
        // background — the video at its current stop, not the ambient wash alone.
        // §BD Part 2 walk r2: the cover card joins the same stack — in the non-dock
        // landscape the pills rest ON the card, and its own alpha gates the draw (0 while
        // the stage owns the screen), so no mode flag is needed. The card exists by here
        // (built before the controls), so the hand-off is a plain call — no post.
        if (glassBackdrop != null) {
            glassBackdrop.setCanvasBackdrop(backdrop);
            glassBackdrop.setCoverSource(cover);
        }
        sourceView = new TextView(context);
        sourceView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        sourceView.setSingleLine(true);
        sourceView.setPadding(dp(24), 0, dp(24), 0);
        lyricsPanel.addView(sourceView, LayoutHelper.createLinear(-1, 16, 0, 8, 0, 0));
        layout.addView(lyricsPanel);
        // The queue panel mounts beside the lyrics one (Phase 107 Part B); the hoisted card
        // draws above both — it is their shared head, not a child of either. The stage visuals
        // fade the card with the side modes the way the panel used to.
        queuePanel = new PlayerQueueView(context, colors, this);
        // A queue row playing a different track is a song-change intent: the canvas pre-drop
        // fires there too (the r10 rule — the previous song's canvas steps aside at once).
        queuePanel.onTrackSwitchIntent = this::preDropCanvasForSwitch;
        if (glassBackdrop != null) {
            queuePanel.attachGlass(glassBackdrop);
        }
        queuePanel.setVisibility(View.GONE);
        queuePanel.setAlpha(0f);
        layout.addView(queuePanel);
        layout.addView(smallRow);

        seekBar = new WavySeekBar(context);
        seekBar.setContentDescription(PlayerStrings.get("seek"));
        seekBar.setDelegate(new WavySeekBar.Delegate() {
            @Override
            public void onSeekStart() {
                seeking = true;
                // The landscape page reads the time beside the bar; the app shows no drag
                // popup there (the reader's 2026-11-01 ask).
                if (landscapeLook) {
                    return;
                }
                bubble.animate().cancel();
                bubble.setVisibility(View.VISIBLE);
                bubble.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start();
            }

            @Override
            public void onSeekMove(float progress) {
                seekProgress = progress;
                updateTimes();
                layoutBubble();
            }

            @Override
            public void onSeekEnd(float progress, boolean commit) {
                seeking = false;
                MessageObject mo = current;
                if (commit && mo != null) {
                    MediaController.getInstance().seekToProgress(mo, progress);
                    mo.audioProgress = progress;
                    mo.audioProgressSec = (int) (mo.getDuration() * progress);
                }
                bubble.animate().cancel();
                bubble.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(150).withEndAction(() -> bubble.setVisibility(View.GONE)).start();
                updateProgress();
            }
        });
        layout.addView(seekBar);

        timeRow = new LinearLayout(context);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeNow = new TextView(context);
        timeNow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        timeNow.setFontFeatureSettings("tnum");
        timeRow.addView(timeNow, LayoutHelper.createLinear(0, -2, 1f));
        timeLeft = new TextView(context);
        timeLeft.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        timeLeft.setFontFeatureSettings("tnum");
        timeLeft.setGravity(Gravity.RIGHT);
        // The duration label is the one clickable time view (app parity: its timeView has no
        // click, its durationView has no ripple background and no haptic). The description is
        // the NEXT tap's action, the app's own rule — its construction default names the other
        // display the same way. The swap itself is instant (MusicPlayerSheet.lambda$new$4):
        // the reader's 2026-11-06 call dropped the first cut's ClippingTextViewSwitcher wipe,
        // the app's toggle never had one. The listener is a field so setLandscape can yield
        // it in landscape (the dock's overlap, walk r19).
        timeLeft.setOnClickListener(timeClickListener = v -> {
            int duration = current == null ? 0 : (int) Math.round(current.getDuration());
            if (duration <= 0) {
                // Nothing to toggle to yet; the app shows "-:--" here and its tap is inert.
                return;
            }
            boolean total = !PlayerConfig.isTimeShowsTotal();
            PlayerConfig.setTimeShowsTotal(total);
            timeLeft.setContentDescription(PlayerStrings.get(total ? "time_show_remaining" : "time_show_duration"));
            // The app's lambda forces the next write and calls updateProgress in the same
            // frame; our text gate answers the same — the flipped pref makes b differ.
            updateTimes();
        });
        timeLeft.setContentDescription(PlayerStrings.get("time_show_duration"));
        timeRow.addView(timeLeft, LayoutHelper.createLinear(0, -2, 1f));
        layout.addView(timeRow);

        controls = new ControlsRow(context);
        // The capsule tint roles (Phase 146): the skips' capsules are plain in both toggle
        // states, the play pill is the one live tint — the buttons' flag governs it at the
        // reduced amount. The toggles ride their ES treatments (the sheet's plain pins in
        // applyColors), not this fill.
        controls.prev.setGlassCapsuleRole(MorphButton.CAPSULE_PLAIN);
        controls.next.setGlassCapsuleRole(MorphButton.CAPSULE_PLAIN);
        controls.play.setGlassCapsuleRole(MorphButton.CAPSULE_PILL);
        controls.shuffle.setOnClickListener(v -> {
            MediaController.getInstance().setPlaybackOrderType(SharedConfig.shuffleMusic ? 0 : 2);
            updateModes(true);
        });
        controls.repeat.setOnClickListener(v -> {
            int mode = SharedConfig.repeatMode;
            SharedConfig.setRepeatMode(mode == 0 ? 1 : mode == 1 ? 2 : 0);
            updateModes(true);
        });
        controls.prev.setOnClickListener(v -> {
            controls.replaySkip(false);
            // The app's transport buttons feed the same pendingDirection as its cover swipe
            // (MusicPlayerSheet.java:565-588): the rebind's page transition needs the direction,
            // or every button skip binds with the +1 default and animates rightward — the
            // reader's previous-button report.
            pendingCoverDirection = -1;
            // §AT: the host's prev RESTARTS the current song past its 10 s line
            // (MediaController.playPreviousMessage's audioProgressSec > 10 → seekToProgress(0))
            // — no track change, no DidReset/DidStart, so the pre-drop here dropped the canvas
            // and the ambient for a switch that never happened and nothing re-seated them (the
            // reader's back-press report). The same-track guard mirrors the host's rule: only
            // a real switch pre-drops.
            MessageObject prevMo = MediaController.getInstance().getPlayingMessageObject();
            if (prevMo == null || prevMo.audioProgressSec <= 10) {
                preDropCanvasForSwitch();
            }
            MediaController.getInstance().playPreviousMessage();
        });
        controls.next.setOnClickListener(v -> {
            controls.replaySkip(true);
            pendingCoverDirection = 1;
            preDropCanvasForSwitch();
            MediaController.getInstance().playNextMessage();
        });
        controls.play.setOnClickListener(v -> togglePlay());
        // The transport's hold delegate (Phase 104 Part D): the escalating rewind lives here.
        controls.setHoldListener(this::onRewindHold);
        controls.shuffle.setContentDescription(getString(R.string.ShuffleList));
        controls.prev.setContentDescription(getString(R.string.AccDescrPrevious));
        controls.next.setContentDescription(getString(R.string.Next));
        layout.addView(controls);

        group = new LinearLayout(context);
        group.setOrientation(LinearLayout.HORIZONTAL);
        // The bottom row stays completely untouched (the reader's call, 2026-11-04): the 104
        // look landed here was reverted — filled pills, radius pairs, margins, text, all as it
        // was before the phase.
        speedButton = new MorphButton(context, PlayerIcon.stroke(PlayerIcon.SPEED, 20));
        speedButton.setRadius(dp(26), dp(8), false);
        speedButton.setGlassCapsuleRole(MorphButton.CAPSULE_PLAIN);
        speedButton.setOnClickListener(v -> openSpeedSheet());
        // Phase 147A: the hold opens the quick speed popup — the app's own 13.1.1 shape
        // (notes §11.5: long-press = the ItemOptions speed popup above the bottom-row
        // button), pointed at the construction the landscape 3-dots row already carries;
        // openSpeedMenu is anchor-generic, and ItemOptions.show() flips the popup above
        // the anchor when it doesn't fit below (jar-verified branch). Tap stays the full
        // sheet (the Phase 143 portrait decision); TOGGLE_SPEEDS cycling and the speedhint
        // stay non-goals.
        speedButton.setHoldListener(new MorphButton.HoldListener() {
            @Override
            public void onHoldStart(MorphButton button) {
                // Hold-while-open guard: presentPopup overwrites openPopup (the back key's
                // bookkeeping), so a hold with a popup showing would orphan the visible
                // one — dismiss-then-open keeps the back key pointing at what is on screen.
                if (openPopup != null && openPopup.isShown()) {
                    openPopup.dismiss();
                    openPopup = null;
                }
                openSpeedMenu(speedButton);
            }

            @Override
            public void onHoldEnd(MorphButton button) {
                // No-op by design: the popup stays open; dismissal is outside taps / the
                // back key, the app's own shape.
            }
        });
        group.addView(speedButton, LayoutHelper.createLinear(0, 56, 1f));
        lyricsButton = new MorphButton(context, PlayerIcon.stroke(PlayerIcon.LYRICS, 20));
        lyricsButton.setText(PlayerStrings.get("lyrics"));
        lyricsButton.setGlassCapsuleRole(MorphButton.CAPSULE_PLAIN);
        lyricsButton.setRadius(dp(8), false);
        lyricsButton.setOnClickListener(v -> {
            int next = stageMode == PlayerConfig.STAGE_LYRICS ? PlayerConfig.STAGE_COVER : PlayerConfig.STAGE_LYRICS;
            PlayerConfig.setStageMode(next);
            setStageMode(next, true);
        });
        group.addView(lyricsButton, LayoutHelper.createLinear(0, 56, 1f, 4, 0, 4, 0));
        queueButton = new MorphButton(context, PlayerIcon.stroke(PlayerIcon.QUEUE, 20));
        queueButton.setText(PlayerStrings.get("queue"));
        queueButton.setGlassCapsuleRole(MorphButton.CAPSULE_PLAIN);
        queueButton.setRadius(dp(8), dp(26), false);
        queueButton.setOnClickListener(v -> {
            // Phase 107: the portrait Queue is a stage mode toggle now; the old sheet survives
            // for the landscape look's own action (openQueue below).
            int next = stageMode == PlayerConfig.STAGE_QUEUE ? PlayerConfig.STAGE_COVER : PlayerConfig.STAGE_QUEUE;
            PlayerConfig.setStageMode(next);
            setStageMode(next, true);
        });
        group.addView(queueButton, LayoutHelper.createLinear(0, 56, 1f));
        layout.addView(group);

        bubble = new TextView(context);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        bubble.setTypeface(AndroidUtilities.bold());
        bubble.setFontFeatureSettings("tnum");
        bubble.setPadding(dp(12), dp(6), dp(12), dp(6));
        bubbleBg.setCornerRadius(dp(16));
        bubble.setBackground(bubbleBg);
        bubble.setVisibility(View.GONE);
        bubble.setAlpha(0f);
        layout.addView(bubble);

        // The page's text faces, paired with what they wore before the font scope may swap
        // them (Phase 99), captured here at the end of construction where every view exists
        // and nothing has swapped anything yet. Leaving Full restores exactly these —
        // AndroidUtilities.bold() is Telegram's own rbold asset, not Typeface.DEFAULT, so a
        // default-family restore would visibly re-font the page.
        marqueeTypefaceViews = new MarqueeTextView[]{
                titleView, artistView, smallTitle, smallArtist,
        };
        marqueeBaseFaces = new Typeface[marqueeTypefaceViews.length];
        for (int i = 0; i < marqueeTypefaceViews.length; i++) {
            marqueeBaseFaces[i] = marqueeTypefaceViews[i].getTypeface();
        }
        typefaceViews = new TextView[]{
                headerTitle, headerSubtitle, sourceView, bubble, timeNow, timeLeft,
        };
        baseTypefaces = new Typeface[typefaceViews.length];
        for (int i = 0; i < typefaceViews.length; i++) {
            baseTypefaces[i] = typefaceViews[i].getTypeface();
        }
        applyPlayerTypeface();

        applyColors(colors);
        bind(playing, false);
        // Phase 107: the last stage mode survives closing the sheet — restored before the first
        // layout, the app's own constructor restore (MusicPlayerSheet :758-761). The layout pass
        // re-applies the visuals from the laid-out rects.
        setStageMode(PlayerConfig.getStageMode(), false);
    }

    private boolean hitInRoot(View view, float x, float y) {
        float left = 0;
        float top = 0;
        View v = view;
        while (v != null && v != root) {
            left += v.getLeft() + v.getTranslationX();
            top += v.getTop() + v.getTranslationY();
            if (!(v.getParent() instanceof View)) {
                return false;
            }
            v = (View) v.getParent();
        }
        return v == root && x >= left && x < left + view.getWidth() && y >= top && y < top + view.getHeight();
    }

    /** True when the event's point lands on one of the cover overlay's slot buttons: the
     *  tap-to-hide must not fire over a button touch. */
    private boolean hitCoverControlsButton(MotionEvent ev) {
        float left = 0;
        float top = 0;
        View v = coverControls;
        while (v != null && v != root) {
            left += v.getLeft() + v.getTranslationX();
            top += v.getTop() + v.getTranslationY();
            if (!(v.getParent() instanceof View)) {
                return false;
            }
            v = (View) v.getParent();
        }
        return v == root && coverControls.hitsButton(ev.getX() - left, ev.getY() - top);
    }

    @Override
    public boolean canDismissWithSwipe() {
        if (morphProgress >= 0f || closing) {
            return false;
        }
        // The queue mode's gate reads its own list (the old sheet's rule): a swipe in a
        // scrollable list never dismisses the sheet from under the finger.
        boolean stageCanScrollUp = stageMode == PlayerConfig.STAGE_QUEUE
                ? queuePanel.canScrollUp() : lyricsView.canScrollUp();
        return !touchInLyrics || !stageCanScrollUp;
    }

    @Override
    public void show() {
        super.show();
        // The window fits system insets by default: the frame reports the full display but the
        // view tree is measured at display-minus-navigation (2354 of 2400 in landscape), which
        // left the window's dim showing as a black band on the right. This sheet fits nothing -
        // its layout applies the insets it needs itself (top, bottom, the landscape sides) - so
        // drop the fitting once attached and re-attach with the full frame (the held branch
        // 1.12.120; main's show() has none of this, which is the band).
        root.post(this::applyInsetFreeWindow);
        instance = this;
        NotificationCenter nc = NotificationCenter.getInstance(account);
        nc.addObserver(this, NotificationCenter.messagePlayingDidReset);
        nc.addObserver(this, NotificationCenter.messagePlayingPlayStateChanged);
        nc.addObserver(this, NotificationCenter.messagePlayingDidStart);
        nc.addObserver(this, NotificationCenter.messagePlayingProgressDidChanged);
        nc.addObserver(this, NotificationCenter.fileLoaded);
        nc.addObserver(this, NotificationCenter.musicDidLoad);
        nc.addObserver(this, NotificationCenter.moreMusicDidLoad);
        nc.addObserver(this, NotificationCenter.mediaCountDidLoad);
        nc.addObserver(this, NotificationCenter.musicIdsLoaded);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.messagePlayingSpeedChanged);
        applySystemBars(true);
    }

    public void setTransitionSource(PlayerTransitionSource source) {
        if (!PlayerConfig.isSlideAnimation()) {
            transitionSource = source;
        }
    }

    public void dismissImmediately() {
        skipMorph = true;
        if (slideAnimator != null) {
            slideAnimator.removeAllListeners();
            slideAnimator.cancel();
            slideAnimator = null;
        }
        dismiss();
    }

    @Override
    public void dismiss() {
        // The host's fragment pause — the activity hiding for minimize or screen off —
        // dismisses the sheet attached to the fragment, and that close is not the reader's.
        // Surviving it is what makes minimize+return and screen-off+on land back on the open
        // player; fragment navigation pauses run outside the activity's own pause, so leaving
        // the chat through navigation still closes the sheet as usual.
        if (PlayerHook.isActivityPausing() && musicLoaded()) {
            return;
        }
        if (closing) {
            return;
        }
        if (PlayerConfig.isSlideAnimation()) {
            if (skipMorph) {
                closing = true;
                detach();
                finishSlideClose();
                return;
            }
            startSlideCloseAnimation();
            return;
        }
        if (transitionSource == null) {
            // The transition source died with the old mini cards (Phase 114); the morph from
            // the restyled FCV is the recorded follow-up, so this opens plain unless a source
            // was set by the caller.
        }
        if (!skipMorph && transitionSource != null && !isDismissed()) {
            float ty = root.getTranslationY();
            root.setTranslationY(0);
            if (morphProgress >= 0f) {
                boolean preview = backPreview;
                closing = true;
                detach();
                cancelBackAnimator();
                if (preview) {
                    backPreview = false;
                    morphCoverView.setVisibility(View.INVISIBLE);
                }
                startMorph(morphProgress, 0f, preview ? 380 : 300, this::finishMorphClose);
                return;
            }
            if (prepareMorph(true)) {
                closing = true;
                detach();
                cancelSheetAnimation();
                morphTo.set(0, ty, root.getWidth(), root.getHeight() + ty);
                morphToRadius = dp(28) * clamp01(ty / dp(56));
                morphCoverTo.offset(0, ty);
                startMorph(1f, 0f, 380, this::finishMorphClose);
                return;
            }
            root.setTranslationY(ty);
        }
        detach();
        if (morphAnimator != null) {
            morphAnimator.removeAllListeners();
            morphAnimator.cancel();
            morphAnimator = null;
        }
        if (morphProgress >= 0f) {
            cancelBackAnimator();
            backPreview = false;
            restoreMorphCover();
            clearMorph();
        }
        if (transitionSource != null) {
            transitionSource.setTransitionHidden(false);
        }
        super.dismiss();
    }

    private void startSlideOpenAnimation() {
        if (slideAnimator != null) {
            slideAnimator.removeAllListeners();
            slideAnimator.cancel();
            slideAnimator = null;
        }
        clearMorph();
        restoreMorphCover();
        // The live machine's view-level pose resets; the carousel also drops its own springs
        // and slot roles (its pages are internal state, not view transforms).
        coverView().setTranslationZ(0);
        coverView().setTranslationX(0);
        coverView().setTranslationY(0);
        coverView().setScaleX(1f);
        coverView().setScaleY(1f);
        coverView().setAlpha(1f);
        if (carouselLive) {
            coverCarousel.resetPose();
        } else if (glassLive) {
            glassCarousel.resetPose();
        }

        int fallbackH = AndroidUtilities.displaySize.y > 0 ? AndroidUtilities.displaySize.y : AndroidUtilities.dp(800);
        root.setTranslationY(fallbackH);
        root.setVisibility(View.VISIBLE);
        backDrawable.setAlpha(0);

        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                if (isDismissed() || closing) {
                    return true;
                }
                int h = root.getHeight() > 0 ? root.getHeight() : AndroidUtilities.displaySize.y;
                if (h <= 0) {
                    h = AndroidUtilities.dp(800);
                }
                root.setTranslationY(h);
                final float totalH = (float) h;
                slideAnimator = ValueAnimator.ofFloat(totalH, 0f);
                slideAnimator.setDuration(360);
                slideAnimator.setInterpolator(EMPHASIZED);
                slideAnimator.addUpdateListener(a -> {
                    float val = (float) a.getAnimatedValue();
                    root.setTranslationY(val);
                    float p = 1f - Math.max(0f, Math.min(1f, val / totalH));
                    backDrawable.setAlpha(dimBehind ? (int) (dimBehindAlpha * p) : 0);
                });
                slideAnimator.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        slideAnimator = null;
                        root.setTranslationY(0);
                        backDrawable.setAlpha(dimBehind ? dimBehindAlpha : 0);
                        applySystemBars(true);
                        onOpenAnimationEnd();
                        if (delegate != null) {
                            delegate.onOpenAnimationEnd();
                        }
                    }
                });
                slideAnimator.start();
                return false;
            }
        });
    }

    private void startSlideCloseAnimation() {
        if (closing) {
            return;
        }
        closing = true;
        detach();
        cancelBackAnimator();
        cancelSheetAnimation();
        if (slideAnimator != null) {
            slideAnimator.removeAllListeners();
            slideAnimator.cancel();
            slideAnimator = null;
        }
        float currentY = root.getTranslationY();
        int h = root.getHeight() > 0 ? root.getHeight() : AndroidUtilities.displaySize.y;
        if (h <= 0) {
            h = AndroidUtilities.dp(800);
        }
        final float totalH = (float) h;
        float targetY = totalH;

        float distance = Math.max(0f, targetY - currentY);
        long duration = Math.max(160, (long) (300 * (distance / totalH)));

        slideAnimator = ValueAnimator.ofFloat(currentY, targetY);
        slideAnimator.setDuration(duration);
        slideAnimator.setInterpolator(EMPHASIZED);
        slideAnimator.addUpdateListener(a -> {
            float val = (float) a.getAnimatedValue();
            root.setTranslationY(val);
            float p = 1f - Math.max(0f, Math.min(1f, val / totalH));
            backDrawable.setAlpha(dimBehind ? (int) (dimBehindAlpha * p) : 0);
        });
        slideAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                slideAnimator = null;
                finishSlideClose();
            }
        });
        slideAnimator.start();
    }

    private void finishSlideClose() {
        if (transitionSource != null) {
            transitionSource.setTransitionHidden(false);
        }
        restoreMorphCover();
        setBars(underLightStatus, underLightNav);
        try {
            Field f = BottomSheet.class.getDeclaredField("skipDismissAnimation");
            f.setAccessible(true);
            f.setBoolean(this, true);
        } catch (Throwable ignored) {
        }
        super.dismiss();
    }

    private void finishMorphClose() {
        if (transitionSource != null) {
            transitionSource.setTransitionHidden(false);
            if (transitionSource instanceof View) {
                ((View) transitionSource).invalidate();
            }
        }
        restoreMorphCover();
        setBars(underLightStatus, underLightNav);
        try {
            Field f = BottomSheet.class.getDeclaredField("skipDismissAnimation");
            f.setAccessible(true);
            f.setBoolean(this, true);
        } catch (Throwable ignored) {
        }
        super.dismiss();
    }

    @Override
    public void dismissInternal() {
        stopControlsIdle();
        cancelCoverReveal();
        if (landscapeLook) {
            setStatusBarHidden(false);
        }
        if (transitionSource != null) {
            transitionSource.setTransitionHidden(false);
        }
        restoreMorphCover();
        setBars(underLightStatus, underLightNav);
        super.dismissInternal();
    }

    /** Whether a music track is loaded — a paused one counts, the player may show it. */
    private static boolean musicLoaded() {
        try {
            MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
            return mo != null && mo.isMusic();
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public boolean onCustomOpenAnimation() {
        if (PlayerConfig.isSlideAnimation()) {
            startSlideOpenAnimation();
            return true;
        }
        root.setTranslationY(0);
        if (!prepareMorph(true)) {
            return false;
        }
        morphTo.set(0, 0, root.getWidth(), root.getHeight());
        morphToRadius = 0;
        startMorph(0f, 1f, 420, () -> {
            clearMorph();
            restoreMorphCover();
            View liveCover = coverView();
            liveCover.setTranslationZ(-liveCover.getElevation());
            liveCover.animate().translationZ(0).setDuration(250).start();
            morphBarsState = -1;
            applySystemBars(true);
            onOpenAnimationEnd();
            if (delegate != null) {
                delegate.onOpenAnimationEnd();
            }
        });
        return true;
    }

    protected boolean onCustomBackStarted(int swipeDirection) {
        if (PlayerConfig.isSlideAnimation()) {
            return false;
        }
        if (transitionSource == null) {
            // The transition source died with the old mini cards (Phase 114); the morph from
            // the restyled FCV is the recorded follow-up, so this opens plain unless a source
            // was set by the caller.
        }
        if (transitionSource == null || skipMorph) {
            return false;
        }
        if (closing || (morphProgress >= 0f && !backPreview)) {
            return true;
        }
        if (backPreview) {
            cancelBackAnimator();
        } else if (root.getTranslationY() != 0f || !prepareMorph(false)) {
            return false;
        } else {
            morphCoverBase.set(morphCoverTo);
            morphCoverBaseRadius = morphCoverToRadius;
            morphProgress = 1f;
            backProgress = 0f;
            backPreview = true;
        }
        backDirection = swipeDirection;
        applyBackPreview();
        return true;
    }

    protected void onCustomBackProgressed(float progress) {
        if (!backPreview || closing) {
            return;
        }
        cancelBackAnimator();
        backProgress = progress;
        applyBackPreview();
    }

    protected void onCustomBackCancelled() {
        if (!backPreview || closing) {
            return;
        }
        cancelBackAnimator();
        backAnimator = ValueAnimator.ofFloat(backProgress, 0f);
        backAnimator.addUpdateListener(a -> {
            backProgress = (float) a.getAnimatedValue();
            applyBackPreview();
        });
        backAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                backAnimator = null;
                backPreview = false;
                clearMorph();
                if (transitionSource != null) {
                    transitionSource.setTransitionHidden(false);
                }
                morphBarsState = -1;
                applySystemBars(true);
            }
        });
        backAnimator.setDuration((long) (250 * clamp01(backProgress)));
        backAnimator.setInterpolator(CubicBezierInterpolator.DEFAULT);
        backAnimator.start();
    }

    private void applyBackPreview() {
        float t = BACK_GESTURE.getInterpolation(clamp01(backProgress));
        float w = root.getWidth();
        float h = root.getHeight();
        float s = 1f - 0.1f * t;
        float inset = (w - w * s) / 2f;
        float left = inset + Math.max(0f, inset - dp(8)) * backDirection;
        float top = Math.max(h / 2f, Math.min(h, morphFrom.centerY())) * (1f - s);
        morphTo.set(left, top, left + w * s, top + h * s);
        morphToRadius = dp(28) * t;
        morphCoverTo.set(left + morphCoverBase.left * s, top + morphCoverBase.top * s, left + morphCoverBase.right * s, top + morphCoverBase.bottom * s);
        morphCoverToRadius = morphCoverBaseRadius * s;
        applyMorph();
    }

    private void cancelBackAnimator() {
        if (backAnimator != null) {
            backAnimator.removeAllListeners();
            backAnimator.cancel();
            backAnimator = null;
        }
    }

    private void restoreMorphCover() {
        if (morphCoverView == cover) {
            // The cover stays visible in every portrait stage mode now (Phase 107's landed
            // model: at a side mode it IS the card's art, landed on the slot) — landscape
            // keeps it drawn as the left column.
            cover.setVisibility(View.VISIBLE);
        } else if (morphCoverView == coverCarousel) {
            coverCarousel.setVisibility(View.VISIBLE);
        } else if (morphCoverView == glassCarousel) {
            glassCarousel.setVisibility(View.VISIBLE);
        } else if (morphCoverView != null) {
            morphCoverView.setVisibility(View.VISIBLE);
        }
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static void lerpRect(RectF a, RectF b, float t, RectF out) {
        out.set(a.left + (b.left - a.left) * t, a.top + (b.top - a.top) * t, a.right + (b.right - a.right) * t, a.bottom + (b.bottom - a.bottom) * t);
    }

    private void rectInRoot(View view, RectF out) {
        float x = 0;
        float y = 0;
        View v = view;
        while (v != null && v != root) {
            x += v.getLeft() + v.getTranslationX();
            y += v.getTop() + v.getTranslationY();
            v = v.getParent() instanceof View ? (View) v.getParent() : null;
        }
        float px = view.getPivotX();
        float py = view.getPivotY();
        float sx = view.getScaleX();
        float sy = view.getScaleY();
        out.set(x + px * (1f - sx), y + py * (1f - sy), x + px + (view.getWidth() - px) * sx, y + py + (view.getHeight() - py) * sy);
    }

    private boolean prepareMorph(boolean hideCover) {
        if (PlayerConfig.isSlideAnimation()) {
            return false;
        }
        if (transitionSource == null) {
            // The transition source died with the old mini cards (Phase 114); the morph from
            // the restyled FCV is the recorded follow-up, so this opens plain unless a source
            // was set by the caller.
        }
        PlayerTransitionSource mini = transitionSource;
        if (skipMorph || mini == null || !mini.canTransition()) {
            return false;
        }
        if (root.getWidth() == 0 || root.getHeight() == 0) {
            int w = AndroidUtilities.displaySize.x;
            int h = AndroidUtilities.displaySize.y;
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, w, h);
        }
        if (root.getWidth() == 0) {
            return false;
        }
        if (stageAnimating) {
            snapStage();
        }
        View coverView = stageFraction() >= 0.5f ? smallCover : coverView();
        if (coverView == smallCover) {
            // The card's cover is the open morph's flight target — visible for the flight
            // (the stage visuals re-hide it once the landed big cover owns the slot again).
            smallCover.setVisibility(View.VISIBLE);
        }
        morphCoverView = coverView;
        int[] loc = new int[2];
        root.getLocationOnScreen(loc);
        mini.getCardRect(morphFrom);
        morphFrom.offset(-loc[0], -loc[1]);
        mini.getCoverRect(morphCoverFrom);
        morphCoverFrom.offset(-loc[0], -loc[1]);
        morphFromRadius = mini.getCardRadius();
        morphCoverFromRadius = mini.getCoverRadius();
        morphFromColor = mini.getCardColor();
        if (dark && ColorUtils.calculateLuminance(morphFromColor) > 0.45) {
            morphFromColor = colors.surfaceContainer != 0 ? colors.surfaceContainer : 0xff1e1e1e;
        } else if (!dark && ColorUtils.calculateLuminance(morphFromColor) < 0.35) {
            morphFromColor = colors.surfaceContainer != 0 ? colors.surfaceContainer : (colors.background != 0 ? colors.background : 0xfff5f5f5);
        }
        recycleSnapshot();
        morphSnapshot = mini.captureCard();
        Bitmap bitmap = null;
        if (coverView instanceof CoverImage) {
            bitmap = ((CoverImage) coverView).getImageReceiver().getBitmap();
        } else if (coverView instanceof PlayerCoverCarousel) {
            // The carousel's current slot: the same read the plain machine makes (Phase 116).
            bitmap = ((PlayerCoverCarousel) coverView).getCurrentBitmap();
        } else if (coverView instanceof GlassCoverCarousel) {
            // The glass strip's bound-track slot, the same read (Phase 138).
            bitmap = ((GlassCoverCarousel) coverView).getCurrentBitmap();
        }
        morphCoverBitmap = bitmap != null ? bitmap : mini.getCoverBitmap();
        rectInRoot(coverView, morphCoverTo);
        if (coverView instanceof GlassCoverCarousel) {
            // The glass card is a fraction of its view (the peek model, Phase 138's audit):
            // the morph lifts off the DRAWN card's rect and radius, not the view's bounds —
            // an 18%-bigger ring of background around the flight's start otherwise.
            GlassCoverCarousel glass = (GlassCoverCarousel) coverView;
            glass.shrinkRectToCard(morphCoverTo);
            morphCoverToRadius = glass.getDrawnRadius();
        } else {
            morphCoverToRadius = coverView == cover || coverView == coverCarousel
                    ? coverRadius * coverView.getScaleX() : dp(16);
        }
        if (activity != null && activity.getWindow() != null) {
            int flags = activity.getWindow().getDecorView().getSystemUiVisibility();
            underLightStatus = (flags & View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) != 0;
            underLightNav = (flags & View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR) != 0;
        }
        morphBarsState = -1;
        mini.setTransitionHidden(true);
        if (hideCover) {
            coverView.setVisibility(View.INVISIBLE);
        }
        layout.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        return true;
    }

    private void startMorph(float from, float to, long duration, Runnable onEnd) {
        if (morphAnimator != null) {
            morphAnimator.removeAllListeners();
            morphAnimator.cancel();
        }
        morphProgress = from;
        applyMorph();
        morphAnimator = ValueAnimator.ofFloat(from, to);
        morphAnimator.addUpdateListener(a -> {
            morphProgress = (float) a.getAnimatedValue();
            applyMorph();
        });
        morphAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                morphAnimator = null;
                onEnd.run();
            }
        });
        morphAnimator.setDuration(duration);
        morphAnimator.setInterpolator(EMPHASIZED);
        morphAnimator.start();
    }

    private void applyMorph() {
        float p = morphProgress;
        lerpRect(morphFrom, morphTo, p, morphRect);
        float s = morphRect.width() / Math.max(1, root.getWidth());
        layout.setPivotX(0);
        layout.setPivotY(0);
        layout.setScaleX(s);
        layout.setScaleY(s);
        layout.setTranslationX(morphRect.left);
        layout.setTranslationY(morphRect.top);
        layout.setAlpha(clamp01((p - 0.35f) / 0.65f));
        backDrawable.setAlpha(dimBehind ? (int) (dimBehindAlpha * clamp01(p)) : 0);
        updateMorphBars();
        root.invalidate();
    }

    private void clearMorph() {
        morphProgress = -1f;
        layout.setScaleX(1f);
        layout.setScaleY(1f);
        layout.setTranslationX(0);
        layout.setTranslationY(0);
        layout.setAlpha(1f);
        layout.setLayerType(View.LAYER_TYPE_NONE, null);
        recycleSnapshot();
        morphCoverBitmap = null;
        root.invalidate();
    }

    private void recycleSnapshot() {
        if (morphSnapshot != null) {
            morphSnapshot.recycle();
            morphSnapshot = null;
        }
    }

    private void updateMorphBars() {
        int state = morphProgress > 0.5f ? 1 : 0;
        if (state == morphBarsState) {
            return;
        }
        morphBarsState = state;
        if (state == 1) {
            boolean light = colors.lightStatusBar();
            setBars(light, light);
        } else {
            setBars(underLightStatus, underLightNav);
        }
    }

    private void drawMorphBackground(Canvas canvas) {
        float p = morphProgress;
        lerpRect(morphFrom, morphTo, p, morphRect);
        float r = morphFromRadius + (morphToRadius - morphFromRadius) * p;
        morphPath.rewind();
        morphPath.addRoundRect(morphRect, r, r, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(morphPath);
        int startColor = morphFromColor;
        int endColor = colors.background;
        if (dark) {
            if (ColorUtils.calculateLuminance(startColor) > 0.45) {
                startColor = colors.surfaceContainer != 0 ? colors.surfaceContainer : 0xff1e1e1e;
            }
            if (ColorUtils.calculateLuminance(endColor) > 0.45) {
                endColor = colors.surfaceContainer != 0 ? colors.surfaceContainer : 0xff1e1e1e;
            }
        }
        backgroundPaint.setColor(ColorUtils.blendARGB(startColor, endColor, clamp01(p / 0.5f)));
        canvas.drawRect(morphRect, backgroundPaint);
    }

    private void drawMorphForeground(Canvas canvas) {
        float p = morphProgress;
        Bitmap snapshot = morphSnapshot;
        if (snapshot != null && !snapshot.isRecycled()) {
            float a = 1f - clamp01(p / 0.3f);
            if (a > 0f) {
                canvas.save();
                float s = morphRect.width() / snapshot.getWidth();
                canvas.translate(morphRect.left, morphRect.top);
                canvas.scale(s, s);
                morphPaint.setAlpha((int) (255 * a));
                canvas.drawBitmap(snapshot, 0, 0, morphPaint);
                canvas.restore();
            }
        }
        canvas.restore();
        if (backPreview) {
            return;
        }
        lerpRect(morphCoverFrom, morphCoverTo, p, morphCover);
        float r = morphCoverFromRadius + (morphCoverToRadius - morphCoverFromRadius) * p;
        morphPath.rewind();
        morphPath.addRoundRect(morphCover, r, r, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(morphPath);
        Bitmap bitmap = morphCoverBitmap;
        if (bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() > 0 && bitmap.getHeight() > 0) {
            int bw = bitmap.getWidth();
            int bh = bitmap.getHeight();
            float ratio = morphCover.width() / Math.max(1f, morphCover.height());
            if (bw / (float) bh > ratio) {
                int w = (int) (bh * ratio);
                int x = (bw - w) / 2;
                morphSrc.set(x, 0, x + w, bh);
            } else {
                int h = (int) (bw / ratio);
                int y = (bh - h) / 2;
                morphSrc.set(0, y, bw, y + h);
            }
            morphPaint.setAlpha(255);
            canvas.drawBitmap(bitmap, morphSrc, morphCover, morphPaint);
        } else {
            int coverBg = colors.tonal;
            if (dark && ColorUtils.calculateLuminance(coverBg) > 0.45) {
                coverBg = colors.surfaceContainer != 0 ? colors.surfaceContainer : 0xff2b2b2b;
            }
            backgroundPaint.setColor(coverBg);
            canvas.drawRect(morphCover, backgroundPaint);
        }
        canvas.restore();
    }

    private void detach() {
        if (detached) {
            return;
        }
        detached = true;
        // TEMP §BH probe (stripped at green): the stall sampler stops with the sheet.
        bhSampling = false;
        AndroidUtilities.cancelRunOnUIThread(bhFlipWindowEnd);
        // §AS: a scheduled auto-hide never fires into a closing sheet.
        if (canvasAutoHideRun != null) {
            AndroidUtilities.cancelRunOnUIThread(canvasAutoHideRun);
            canvasAutoHideRun = null;
        }
        // §AU walk r1: neither does the deferred restore.
        if (hiddenRestoreRun != null) {
            AndroidUtilities.cancelRunOnUIThread(hiddenRestoreRun);
            hiddenRestoreRun = null;
        }
        // §BA: neither does the dwell's timer.
        cancelImmersiveIdle();
        // Forget the bound track's cover seed: a reopen re-derives the palette from the art
        // instead of replaying the first extraction the cache kept. Switching tracks within one
        // open never detaches, so falling back and forth between two songs stays instant.
        PlayerArt.evict(current);
        // The canvas lease goes back with the sheet; a reopen refetches from the memo.
        dropCanvas();
        stopControlsIdle();
        if (coverField != null) {
            // The field keeps ticking for as long as its view is attached, and the close animation
            // only detaches it at the end: stop the warp as soon as the player starts going away.
            coverField.setActive(false);
        }
        if (instance == this) {
            instance = null;
        }
        NotificationCenter nc = NotificationCenter.getInstance(account);
        nc.removeObserver(this, NotificationCenter.messagePlayingDidReset);
        nc.removeObserver(this, NotificationCenter.messagePlayingPlayStateChanged);
        nc.removeObserver(this, NotificationCenter.messagePlayingDidStart);
        nc.removeObserver(this, NotificationCenter.messagePlayingProgressDidChanged);
        nc.removeObserver(this, NotificationCenter.fileLoaded);
        nc.removeObserver(this, NotificationCenter.musicDidLoad);
        nc.removeObserver(this, NotificationCenter.moreMusicDidLoad);
        nc.removeObserver(this, NotificationCenter.mediaCountDidLoad);
        nc.removeObserver(this, NotificationCenter.musicIdsLoaded);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.messagePlayingSpeedChanged);
        if (colorAnimator != null) {
            colorAnimator.cancel();
        }
    }

    public static void onModesChanged() {
        if (instance != null) {
            instance.updateModes(true);
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        // The queue panel rides the sheet's own subscriptions (Phase 107): it filters the ids
        // it knows — didLoads rebind its list, the play-state ids refresh the visible rows.
        if (!landscapeLook) {
            queuePanel.onNotification(id, account, args);
        }
        try {
            if (id == NotificationCenter.messagePlayingDidStart) {
                MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                if (mo == null || !mo.isMusic()) {
                    dismissImmediately();
                    return;
                }
                PlayerHook.syncMusicSpeed();
                bind(mo, true);
            } else if (id == NotificationCenter.messagePlayingDidReset) {
                MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                if (mo == null || !mo.isMusic()) {
                    dismissImmediately();
                } else {
                    PlayerHook.syncMusicSpeed();
                    bind(mo, true);
                }
            } else if (id == NotificationCenter.messagePlayingPlayStateChanged) {
                updatePlayState(true);
                updateProgress();
                // §BA: a pause holds the chrome (the reference's default — the dwell runs
                // while playing only): a pause un-docks, a resume re-arms.
                if (MediaController.getInstance().isMessagePaused()) {
                    cancelImmersiveIdle();
                    setImmersive(false, true);
                } else {
                    armImmersiveIdle();
                }
                // The forward rewind hands between its two drives on a play-state flip (the
                // app's didReceivedNotification): pausing starts the manual seek loop, resuming
                // hands back to the raised playback speed with one final seek.
                if (rewindingState != 0 && MediaController.getInstance().getPlayingMessageObject() != null) {
                    if (MediaController.getInstance().isMessagePaused()) {
                        startForwardRewindingSeek();
                    } else if (rewindingState == 1 && rewindingProgress != -1f) {
                        AndroidUtilities.cancelRunOnUIThread(rewindSeek);
                        lastUpdateRewindingPlayerTime = 0;
                        rewindSeek.run();
                        rewindingProgress = -1f;
                    }
                }
            } else if (id == NotificationCenter.messagePlayingProgressDidChanged) {
                updateProgress();
            } else if (id == NotificationCenter.mediaCountDidLoad) {
                // The count answer, the app's guard (MusicPlayerSheet :2921-2929): our count
                // dialog, no topic, the music type — anything else is some other surface's
                // count. The payload is (dialogId, topicId, count, isCache, type) off
                // MediaDataController :7184-7191, byte-identical on 12.x and 13.1.1; the length
                // check is ours, the app reads the slots directly.
                if (args != null && args.length >= 5) {
                    long dialogId = ((Long) args[0]).longValue();
                    if (dialogId == musicCountDialogId && dialogId != 0 && ((Long) args[1]).longValue() == 0 && ((Integer) args[4]).intValue() == 4) {
                        musicCount = ((Integer) args[2]).intValue();
                        updateHeader();
                    }
                }
            } else if (id == NotificationCenter.musicDidLoad || id == NotificationCenter.moreMusicDidLoad) {
                MessageObject mo = current;
                if (mo != null && PlayerArt.isPlaying(mo)) {
                    bindCover(mo, false, false);
                    smallCover.setMessage(mo);
                    lyricsView.refreshArtwork();
                    if (showingLyrics() && lyricsView.getState() != LyricsView.STATE_LYRICS) {
                        lyricsKey = null;
                        loadLyrics();
                    }
                }
                postCoverRefresh();
                // The saved list can have appeared, emptied or grown — the title re-reads it
                // (the app's own handler shape, :2933-2937; ours needs no field refresh since
                // updateHeader reads currentSavedMusicList live).
                updateHeader();
            } else if (id == NotificationCenter.fileLoaded) {
                MessageObject mo = current;
                if (mo != null && mo.getDocument() != null && args != null && args.length > 0 && TextUtils.equals(String.valueOf(args[0]), FileLoader.getAttachFileName(mo.getDocument()))) {
                    bindCover(mo, false, false);
                    smallCover.setMessage(mo);
                    lyricsView.refreshArtwork();
                    if (showingLyrics() && (lyricsView.getState() != LyricsView.STATE_LYRICS)) {
                        lyricsKey = null;
                        loadLyrics();
                    }
                }
                postCoverRefresh();
            } else if (id == NotificationCenter.musicIdsLoaded) {
                updateLike(true);
            } else if (id == NotificationCenter.messagePlayingSpeedChanged) {
                updateSpeed();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * The panel's counterpart of the strip's settled re-read: the host can land the embedded-cover
     * AudioInfo inside the very dispatch these handlers run in, after our read — the fileLoaded
     * regeneration lives in MediaController's own observer, and whether it runs ahead of ours is
     * registration order we do not choose. Reading again at the end of the dispatch sees all of
     * it, and the ":f" key suffix in CoverImage makes the re-read free when nothing changed.
     */
    private void postCoverRefresh() {
        if (coverRefresh != null) {
            AndroidUtilities.cancelRunOnUIThread(coverRefresh);
        }
        coverRefresh = () -> {
            coverRefresh = null;
            MessageObject mo = current;
            if (mo != null && PlayerArt.isPlaying(mo)) {
                bindCover(mo, false, false);
                smallCover.setMessage(mo);
                lyricsView.refreshArtwork();
            }
        };
        AndroidUtilities.runOnUIThread(coverRefresh);
    }

    /**
     * The cover's bind, routed to the live machine (Phase 116 Part B). App-mode passes the
     * app's bindMessage shape (MusicPlayerSheet.java:2601-2659): animate only on an animated
     * bind that changed the track and had a cover before, direction = the pending cover swipe
     * with +1 as the default (the app's {@code if (i == 0) i = 1;}). Same-track rebinds fall
     * into the carousel's in-place refresh; ours-mode keeps CoverImage's key dedupe.
     */
    private void bindCover(MessageObject mo, boolean animated, boolean changed) {
        if (mo == null) {
            return;
        }
        if (carouselLive) {
            int direction = pendingCoverDirection != 0 ? pendingCoverDirection : 1;
            pendingCoverDirection = 0;
            coverCarousel.setCover(mo, animated && changed, direction);
        } else if (glassLive) {
            // The glass strip's bind, the carousel's shape (Phase 138): the pending direction
            // drives the arrival slot; the strip's fast path consumes a mid-flight rebind.
            int direction = pendingCoverDirection != 0 ? pendingCoverDirection : 1;
            pendingCoverDirection = 0;
            glassCarousel.setCover(mo, animated && changed, direction);
        } else {
            cover.setMessage(mo);
        }
    }

    private void bind(MessageObject mo, boolean animated) {
        if (mo == null) {
            return;
        }
        String key = PlayerArt.key(mo);
        boolean changed = !TextUtils.equals(key, currentKey);
        boolean hadCover = currentKey != null;
        // §AU walk r3: the departing track's key — the §AS-hidden card's slot draws at 0
        // through the next flight (the interview's law: the old song's cover stays hidden,
        // the next one rides the strip visible).
        String previousKey = currentKey;
        current = mo;
        currentKey = key;
        titleView.setText(mo.getMusicTitle());
        artistView.setText(mo.getMusicAuthor());
        smallTitle.setText(mo.getMusicTitle());
        smallArtist.setText(mo.getMusicAuthor());
        bindCover(mo, animated, changed && hadCover);
        smallCover.setMessage(mo);
        // The field gets its artwork here, with the cover, not when the lyrics page opens: page-
        // wide it is behind the player side too, and it used to stay blank there until the first
        // visit to the lyrics page pointed it at the track.
        lyricsView.setTrack(mo);
        if (changed) {
            // Phase 133: the per-song translate answer dies with the track change, whichever
            // panel side is up — the clear used to ride loadLyrics, which only runs when the
            // lyrics page is showing, so a menu opened between the change and the load tinted ON
            // for a song that would never translate it. The ExceptFor rule keeps Phase 81: a
            // fresh sheet's first bind arrives here with changed true and the SAME track key
            // (currentKey starts null on the new instance), and an override keyed to that key
            // survives the round trip.
            PlayerConfig.clearSongTranslationOverrideUnlessFor(key);
            // The catalog's token is fetched here, off the lookup path, so the first song after
            // an app start does not spend its lookup timeout on the embed-page bootstrap
            // (the reference warms its session up the same way). Already-good token: no network.
            // Only with Spicy switched on, though — it is the catalog's only consumer, so with
            // it off this was one wasted embed-page GET per session (upstream 0273be9's filter).
            if (LyricsSources.spicyEnabled()) {
                SpotifyCatalog.warmUp();
            }
            // The canvas consult (Phase 68a, the §O shape): the ask rides the track change on
            // ANY page — the first 68a cut's loadLyrics placement made the ask wait for the
            // lyrics page and the cover stage never searched. The finder gates itself on the
            // master switch; the memo (misses included, 24 h) caps the repeats.
            LyricsSource.LyricsQuery canvasQuery = query(mo);
            // The reader's walk r9 rule: the previous song's canvas does NOT intervene —
            // whatever the lookup answers, the field comes back at once (the reference's
            // null-url rule on a song change) and the reveal goes with it (the card returns
            // with the rebind crossfade's new art; an invisible card over a plain field is
            // the §N broken-fallback shape). The r4 keep-glow held the old ambient through
            // the next song's window and read as broken; the drop is unconditional (an
            // invalid query must not leave the old glow hanging either), and the delivery
            // re-seats the next canvas when it answers (the ambient's own 900 ms reveal
            // fades it in over the field — no held image to blend from anymore).
            dropCanvas();
            // §AU: the changed bind is one transition's bookkeeper (the intent's pre-drop
            // never ticks, so an intent + its bind count once). While the card is hidden the
            // survival decides: the first transition keeps it hidden, the one after returns
            // it through the peek arrival — never the drop's instant restore, and never a
            // mid-switch return (the card arrives over the NEW art here, the r2
            // no-mid-transition-return rule).
            transitionCounter++;
            if (coverRevealed && landscapeLook) {
                // §BD: the landscape stage owns the hidden state — the next song's card is
                // visible for the whole flight (the interview law); the survival is the
                // portrait machine's. The restore rides restoreLandscapeCard (the flight
                // machinery keeps its own park-and-reveal).
                restoreLandscapeCard();
            } else if (coverRevealed) {
                if (hiddenByAutoHide || hiddenByCanvasCarry) {
                    // §AU walk r3 (the interview's law): the next song's card does NOT
                    // inherit the §AS-hidden state — "the next one is visible the whole
                    // time through the transition" — the flight reads exactly like
                    // canvasless→canvasless (drag and buttons alike), and the card hides
                    // only when ITS OWN canvas loads in (the §AS seat's reveal).
                    // §BH R3/R4 (the reader: "Chnaged songs in portrait via the queue and
                    // it had its cover hidden before finding the canvas", canvas and
                    // canvasless alike): the canvas-OWNED hide takes this same road — a
                    // BEHAVIOUR CHANGE that widens the law's reach. That state (the
                    // landscape stage's first frame, the entry seed, the rotate-back's
                    // carry: hiddenByCanvasCarry with hiddenAtTransition -1) used to fall
                    // through to the survival ladder below, which wrote
                    // hiddenAtTransition = counter - 1 and kept the card hidden through
                    // the whole lookup of the next song — a canvas found left it hidden
                    // under the new one, a miss ended it through the deferred restore. The
                    // card a rotate carries back is the landscape stage's hidden state,
                    // not a portrait choice: the next song's card now returns for the
                    // flight exactly as the §AS one does, hides again only when its own
                    // canvas loads in (the §AS seat's reveal), and a miss simply leaves it
                    // visible. The manual tap-hide keeps the survival below.
                    // §BH advisor 006 r2/r3 (the reader's spec, revising the walk-r3 mark
                    // twice): "i dont want it to be visible throughout the drag transition.
                    // only show after the animation is done" — the DEPARTING song's card
                    // stays invisible through the flight (the pin), and at the LANDING its
                    // peek preview slides in "like the next song comes in" — the default
                    // state that no longer knows the song was canvas-hidden. The manual
                    // tap-hide keeps the survival below.
                    if (glassLive && glassCarousel != null) {
                        glassCarousel.setHiddenDrawKey(previousKey);
                    }
                    dropCoverReveal();
                    if (glassLive && glassCarousel != null) {
                        // The landing lifts the pin and slides the departed slot in — on
                        // the cover page with its own arrival slide, on a side page the
                        // state alone (the peeks never show there; the flip back re-enters
                        // the lentils for a visible card).
                        final String departedKey = previousKey;
                        glassCarousel.setLandedAction(() -> {
                            if (glassCarousel != null) {
                                glassCarousel.revealDeparted(departedKey,
                                        stageMode == PlayerConfig.STAGE_COVER);
                            }
                        });
                    }
                } else if (hiddenAtTransition >= 0
                        && transitionCounter - hiddenAtTransition >= 2) {
                    restoreHiddenCoverDeferred();
                } else if (hiddenAtTransition < 0) {
                    hiddenAtTransition = transitionCounter - 1;
                }
            } else {
                hiddenAtTransition = -1;
                dropCoverReveal();
            }
            // TEMP §BH probe (stripped at green): the changed bind's consult gate — HotRS's
            // binds logged zero consult lines on 637 while its lyrics resolved beside them.
            LyricsLog.debug("BH", "TEMP changed gate title=\"" + canvasQuery.title
                    + "\" valid=" + canvasQuery.valid());
            if (canvasQuery.valid()) {
                canvasUrl = null;
                consultCanvas(canvasQuery, key);
            }
            // §BI: the canvasless song change on landscape — the controls fade with the
            // arriving card (the reader's ask): out with the departure, in right with it,
            // gated on shown ("if veil is visible"). The stage-flip cases hold the box
            // instead — the hold gate keeps this to the no-flip change only.
            if (landscapeLook && !landscapeStageUp && canvasUrl == null && !flipMorphHold
                    && !coverRevealed && coverControls != null && controlsShown > 0.5f) {
                LyricsLog.debug("BH", "TEMP controls fade canvasless change");
                coverControls.animate().alpha(0f).setDuration(150)
                        .setInterpolator(EMPHASIZED).start();
                root.postDelayed(() -> {
                    if (coverControls == null) {
                        return;
                    }
                    if (flipMorphHold || landscapeStageUp || !landscapeLook) {
                        // A flip owns the look now — never leave the controls invisible.
                        coverControls.setAlpha(1f);
                        return;
                    }
                    coverControls.animate().alpha(1f).setDuration(250)
                            .setInterpolator(EMPHASIZED).start();
                }, 480);
            }
            if (PlayerConfig.isColorFromCover()) {
                Integer seed = PlayerArt.cachedSeed(mo);
                if (seed != null) {
                    animateColors(coverPalette(mo, seed, paletteDark()), animated);
                } else if (PlayerArt.fileCover(mo) == null && PlayerArt.fullLocation(mo) == null && PlayerArt.thumbLocation(mo) == null) {
                    animateColors(PlayerColors.fromSeed(fallbackSeed, paletteDark(), false), animated);
                }
            } else {
                animateColors(PlayerColors.fromSeed(fallbackSeed, paletteDark(), false), animated);
            }
            lyricsKey = null;
            if (showingLyrics()) {
                loadLyrics();
            }
        } else {
            // §AT: a same-track replay (the repeat-one next button, a host restart that goes
            // through playMessage) can follow a pre-drop that dropped the canvas for a switch
            // that never happened — and the changed branch above is the only consult that
            // re-seats one. Re-ask when the canvas is down and nobody is consulting for this
            // track: the memo answers instantly, a memoised miss just re-runs the no-op drop,
            // and the §AT prev guard's own restart (the canvas still up) never enters here.
            if (canvasUrl == null && canvasConsultKey == null && PlayerConfig.isCanvasEnabled()) {
                LyricsSource.LyricsQuery canvasQuery = query(mo);
                // TEMP §BH probe (stripped at green): the same-track re-ask's gate.
                LyricsLog.debug("BH", "TEMP reask gate title=\"" + canvasQuery.title
                        + "\" valid=" + canvasQuery.valid());
                if (canvasQuery.valid()) {
                    consultCanvas(canvasQuery, key);
                }
            }
        }
        updateHeader();
        updateLike(animated);
        updateModes(animated);
        updateSpeed(animated);
        updatePlayState(animated);
        updateProgress();
        checkIfMusicDownloaded(mo);
    }

    private void onSeed(MessageObject mo, int seed) {
        // The seed rides the track key, not the object identity (Phase 151, the stuck-tint
        // report): the crossfade's recycled AudioInfo swaps the host's object mid-flight —
        // the same churn that broke karaoke's bind-time wrap in Phase 112 — and an identity
        // check drops the delivery, so the palette lagged a transition and the tint (the
        // bar's wash and the buttons alike) read as stuck on the previous song. The key
        // comparison keeps the moved-on guard: a seed for a track the sheet has left still
        // refuses.
        boolean forCurrent = mo == current
                || (mo != null && current != null
                    && TextUtils.equals(PlayerArt.key(mo), PlayerArt.key(current)));
        if (forCurrent && PlayerConfig.isColorFromCover()) {
            animateColors(coverPalette(mo, seed, paletteDark()), true);
        }
    }

    /**
     * The cover-derived palette: fromSeed plus the extractor's cached glow over its synthesis -
     * the app's bind (MusicPlayerSheet :2338) wears the ranked swatch colours when the cache
     * hits and keeps the seed-derived set when it does not. The glow rides the settle's blend
     * like every other field, so an upgrade re-glide carries it, and the dedupe compares it,
     * so a re-bind with the same seed and glow never restarts the 450 ms.
     */
    private static PlayerColors coverPalette(MessageObject mo, int seed, boolean dark) {
        PlayerColors palette = PlayerColors.fromSeed(seed, dark, true);
        int[] glow = PlayerArt.cachedGlow(mo);
        if (glow != null) {
            palette.setCoverGlow(glow);
        }
        return palette;
    }

    private void updateHeader() {
        MessageObject mo = current;
        if (mo == null) {
            return;
        }
        // The app's updateHeader (MusicPlayerSheet :2542-2580), ours reading the live
        // currentSavedMusicList where it reads a field and keeping our null-track early return
        // (the app falls back to AttachMusic instead). The name on top: the profile playlist's
        // title, the chat's own name, or AttachMusic for a global search and every fallback.
        CharSequence title = getString(R.string.AttachMusic);
        MessagesController.SavedMusicList saved = MediaController.getInstance().currentSavedMusicList;
        if (saved != null) {
            title = saved.dialogId == UserConfig.getInstance(saved.currentAccount).getClientUserId()
                    ? getString(R.string.ProfilePlaylistTitleMine)
                    : LocaleController.formatString(R.string.ProfilePlaylistTitle, DialogObject.getShortName(saved.currentAccount, saved.dialogId));
        } else if (!MediaController.getInstance().currentPlaylistIsGlobalSearch()) {
            CharSequence chatTitle = getChatTitle(mo);
            if (chatTitle != null) {
                title = chatTitle;
            }
        }
        headerTitle.setText(title);
        // The "Track X of Y" subtitle (:2554-2578): the position rides the reversed-order setting
        // verbatim (not re-derived), and the total is the bigger of the loaded playlist and the
        // chat's own audio count — one getMediaCount ask per count-dialog change, answered by the
        // mediaCountDidLoad handler below. A profile playlist and a global search pass 0L and
        // count the loaded list only, exactly as the app does.
        ArrayList<MessageObject> playlist = MediaController.getInstance().getPlaylist();
        int iIndexOf = playlist.indexOf(mo);
        long countDialog = (saved != null || MediaController.getInstance().currentPlaylistIsGlobalSearch()) ? 0L : mo.getDialogId();
        if (countDialog != musicCountDialogId) {
            musicCountDialogId = countDialog;
            musicCount = 0;
            if (countDialog != 0) {
                MediaDataController.getInstance(account).getMediaCount(countDialog, 0L, 4, 0, false);
            }
        }
        int iMax = Math.max(playlist.size(), musicCount);
        String subtitle = null;
        if (iIndexOf >= 0 && iMax > 1) {
            subtitle = PlayerStrings.format("track_of",
                    (saved == null) == SharedConfig.playOrderReversed ? (iMax - playlist.size()) + iIndexOf + 1 : playlist.size() - iIndexOf,
                    iMax);
        }
        headerSubtitle.setText(subtitle);
        int visibility = TextUtils.isEmpty(subtitle) ? View.GONE : View.VISIBLE;
        if (headerSubtitle.getVisibility() != visibility) {
            headerSubtitle.setVisibility(visibility);
            header.requestLayout();
        }
    }

    /**
     * The app's getChatTitle (:2582-2600): the peer's display name, SavedMessages for the self
     * dialog (AnonymousForward when the track arrived from an anonymous admin), or null — an
     * encrypted chat the session has not resolved, or an empty name — which leaves the caller on
     * its AttachMusic fallback.
     */
    private CharSequence getChatTitle(MessageObject mo) {
        long did = mo.getDialogId();
        if (did == UserConfig.getInstance(account).getClientUserId()) {
            return getString(mo.getSavedDialogId() == UserObject.ANONYMOUS ? R.string.AnonymousForward : R.string.SavedMessages);
        }
        if (DialogObject.isEncryptedDialog(did)) {
            TLRPC.EncryptedChat encryptedChat = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(did));
            if (encryptedChat == null) {
                return null;
            }
            did = encryptedChat.user_id;
        }
        String name = DialogObject.getName(account, did);
        if (TextUtils.isEmpty(name)) {
            return null;
        }
        return name;
    }

    /** Decodes one shipped glyph webp (Phase 104); null keeps our drawn fallback glyph. */
    private static BitmapDrawable loadGlyph(String path) {
        if (path == null) {
            return null;
        }
        try {
            Bitmap bmp = BitmapFactory.decodeFile(path);
            return bmp == null ? null : new BitmapDrawable(ApplicationLoader.applicationContext.getResources(), bmp);
        } catch (Throwable t) {
            return null;
        }
    }

    private void updateLike(boolean animated) {
        MessageObject mo = current;
        // The landscape dock has no heart (the plan's look): the visibility reads the look, so a
        // bind() after setLandscape cannot re-show what it hid — and a no-forwards track stays
        // heartless when rotating back instead of carrying a stale VISIBLE.
        boolean visible = mo != null && mo.getDocument() != null && !PlayerActions.noForwards(mo) && !landscapeLook;
        likeButton.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) {
            return;
        }
        boolean saved = PlayerActions.isSavedToProfile(mo);
        // Saved = the ES select morph + the shipped webp swap (Phase 104); the drawn heart's
        // fill/stroke trick only carries when the payload decode failed.
        likeButton.setActive(saved, animated);
        if (likeGlyph != null) {
            likeButton.setContentDrawable(saved ? likeActiveGlyph : likeGlyph);
        } else {
            heartIcon.setFillStroke(saved);
        }
        likeButton.setContentDescription(getString(saved ? R.string.ProfilePlaylistRemoveFromProfile : R.string.AudioSaveToMyProfile));
    }

    private void toggleProfile() {
        MessageObject mo = current;
        if (mo == null || PlayerActions.isProfileSavePending(mo)) {
            return;
        }
        boolean save = !PlayerActions.isSavedToProfile(mo);
        likeButton.setActive(save, true);
        if (likeGlyph != null) {
            likeButton.setContentDrawable(save ? likeActiveGlyph : likeGlyph);
        } else {
            heartIcon.setFillStroke(save);
        }
        PlayerActions.saveToProfile(mo, save, error -> {
            Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
            if (error != null) {
                updateLike(true);
                BulletinFactory.of(root, rp).showForError(error);
                return;
            }
            MessagesController.SavedMusicList list = MediaController.getInstance().currentSavedMusicList;
            if (!save && list != null && list.dialogId == UserConfig.getInstance(mo.currentAccount).getClientUserId()) {
                list.remove(mo);
                if (list.list.isEmpty()) {
                    MediaController.getInstance().cleanup();
                    dismissImmediately();
                    return;
                }
                NotificationCenter.getInstance(mo.currentAccount).postNotificationName(NotificationCenter.musicListLoaded, list);
            }
            updateLike(true);
            // The heart's save/unsave flips the title between the chat and the profile playlist
            // (and the unsave can empty the list) — the app's own add-to-list callback re-runs
            // updateHeader the same way (MusicPlayerSheet lambda$onAddToList$0). Our bind flow
            // does not re-run here, so this is the header's only look.
            updateHeader();
            BulletinFactory.of(root, rp).createSimpleBulletin(save ? R.raw.saved_messages : R.raw.ic_delete,
                    getString(save ? R.string.AudioSaveToMyProfileSaved : R.string.AudioSaveToMyProfileUnsaved)).show();
        });
    }

    private void updateModes(boolean animated) {
        int mode = SharedConfig.repeatMode;
        boolean repeatActive = mode == 1 || mode == 2;
        controls.setModes(SharedConfig.shuffleMusic, repeatActive, mode == 2, animated);
        controls.repeat.setContentDescription(getString(mode == 2 ? R.string.AccDescrRepeatOne : mode == 1 ? R.string.AccDescrRepeatList : R.string.AccDescrRepeatOff));
        // The cover overlay reads the same states beside the portrait row; the writes are plain
        // field sets and no-ops while the overlay is GONE in portrait. The animated flag rides
        // too — the overlay's pill radius morphs with the state flips the same way.
        if (coverControls != null) {
            coverControls.setModes(SharedConfig.shuffleMusic, repeatActive, mode == 2, animated);
        }
        // The shuffle/order flips ride here (the app's updateOrderButtons calls updateHeader the
        // same way, :2517) — the counter's X re-reads the reversed-order setting live.
        updateHeader();
    }

    public void updateSpeed() {
        updateSpeed(true);
    }

    public void updateSpeed(boolean animated) {
        float speed = MediaController.getInstance().getPlaybackSpeed(true);
        // The wave's phase travel is reactive to the speed (Phase 102); a mid-play speed change
        // reaches the bar here, not only on the next play-state flip.
        seekBar.setPlaying(!MediaController.getInstance().isMessagePaused(), speed);
        // The rhythm analyzer hears pre-sonic audio, so its bpm needs the session speed for
        // the correction (Phase 105) — the same site the bar's own speed factor feeds from.
        RhythmController.setPlaybackSpeed(speed);
        String label = speedFormat().format(speed) + "×";
        speedButton.setText(label);
        speedButton.setContentDescription(PlayerStrings.get("speed") + " " + label);
        boolean active = Math.abs(speed - 1f) > 0.01f;
        speedButton.setActive(active, animated);
        if (active) {
            speedButton.setRadius(dp(26), animated);
        } else {
            speedButton.setRadius(dp(26), dp(8), animated);
        }
    }

    private void openSpeedSheet() {
        new PlayerSpeedSheet(getContext(), colors, resourcesProvider, this).show();
    }

    /**
     * The landscape quick speed popup (Phase 143 Part B) — the app's own showSpeedMenu
     * (MusicPlayerSheet, bytecode-verified off the 13.1.1 jar) ported onto our menu base.
     * The slider rides at the live speed; dragging and the presets both land on the
     * PlayerSpeedSheet call pair — setPlaybackSpeed plus our applyPlaybackParameters, the
     * re-apply our pitch overlay needs after any speed change (the app's pitch rides inside
     * its own setPlaybackSpeed, so its lambdas are single-call; ours is not). The sheet's
     * messagePlayingSpeedChanged observer refreshes the speed button on its own.
     *
     * <p>Recorded divergences from the app's construction: no speedhint pref write (we never
     * show that hint); no matchFirstCardWidth (the app's private card-width align — our
     * popups size themselves); no setScrimViewBackground (our makeOptions base carries its
     * own look); no setOnDismiss (the app clears its speedMenuShown flag there — we have no
     * such flag, and the preset tint refreshes on the next open, the app's own staleness);
     * presented through presentPopup instead of the plain show() — our popup lifecycle (the
     * back-key interception, the status-bar hide) is built on it.
     */
    private void openSpeedMenu(View anchor) {
        Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
        // The scroll wrap rides the constructor (showMenu's note — post-construction writes
        // are dead); walk r1 of Phase 143 turned it on for every menu in both looks.
        ItemOptions o = ItemOptions.makeOptions(container, rp, anchor, true, false, true);
        float speed = MediaController.getInstance().getPlaybackSpeed(true);
        // The app's own construction is an anonymous SpeedSlider subclass (MusicPlayerSheet$11):
        // getColorValue pinned to ColorTones.withTone(colors.accent, 40, 64) — the palette's
        // guaranteed-visible mid-tone instead of the base's theme lookup (key_color_blue/
        // key_color_lightblue through the provider, invisible on our popup's own background).
        // The first cut skipped the subclass and the bar drew empty — the walk's report.
        ActionBarMenuSlider.SpeedSlider slider = new ActionBarMenuSlider.SpeedSlider(getContext(), rp) {
            @Override
            public int getColorValue(float value) {
                return ColorTones.withTone(colors.accent, 40f, 64.0);
            }
        };
        slider.setRoundRadiusDp(12);
        slider.setDrawShadow(false);
        // The track's colour: ActionBarMenuSlider's backgroundPaint is coloured ONLY through
        // setBackgroundColor — the native speed menu never calls it (its track stays the
        // paint's default black, which reads on the theme's own light-ish popup). Our popup
        // is cover-derived dark, so the same black draws black-on-dark — the walk's "the bar
        // is empty". The recipe is our own speed sheet's track (SpeedDiscreteBar): the popup
        // surface lifted 12% toward the text. setBackgroundColor also derives the labels'
        // ink from the track's brightness.
        slider.setBackgroundColor(ColorUtils.blendARGB(colors.surfaceContainer, colors.text, 0.12f));
        slider.setSpeed(speed, false);
        slider.setOnValueChange((value, fromUser) -> {
            // The app's lambda verbatim: the callback's float is the slider's NORMALIZED
            // 0..1 position, not a speed — clamp it, feed the slider's own setValue so the
            // thumb and the labels ride, and convert through getSpeed(value) (the first cut
            // passed the raw position as the speed: dragging right from 1x landed 0.54x).
            float v = Utilities.clamp01(value);
            if (Math.abs(slider.getValue() - v) > 0.001f) {
                slider.setValue(v, true);
            }
            MediaController.getInstance().setPlaybackSpeed(true, slider.getSpeed(v));
            PlayerHook.applyPlaybackParameters();
        });
        o.addView(slider, LayoutHelper.createLinear(-1, 44));
        o.addSpaceGap();
        // The app's six presets verbatim — the table with its icon and host-string pairing,
        // a different order than our SPEEDS cycle (that one belongs to a different surface).
        // A preset tap does not dismiss the popup and does not refresh the tint — the app
        // ships exactly that (its r8 lambda captures only the float); the stale tint and
        // slider read refresh on the next open.
        final float[] popupSpeeds = {0.5f, 1f, 1.2f, 1.5f, 1.7f, 2f};
        final int[] popupSpeedIcons = {R.drawable.msg_speed_slow, R.drawable.msg_speed_normal,
                R.drawable.msg_speed_medium, R.drawable.msg_speed_fast,
                R.drawable.msg_speed_veryfast, R.drawable.msg_speed_superfast};
        final int[] popupSpeedNames = {R.string.SpeedSlow, R.string.SpeedNormal, R.string.SpeedMedium,
                R.string.SpeedFast, R.string.SpeedVeryFast, R.string.SpeedSuperFast};
        for (int i = 0; i < popupSpeeds.length; i++) {
            final float preset = popupSpeeds[i];
            final int icon = popupSpeedIcons[i];
            final String name = getString(popupSpeedNames[i]);
            o.add(icon, name, () -> {
                MediaController.getInstance().setPlaybackSpeed(true, preset);
                PlayerHook.applyPlaybackParameters();
            });
            if (Math.abs(speed - preset) < 0.05f) {
                o.getLast().setColors(menuActiveColor(), menuActiveColor());
            }
        }
        o.addGap();
        // The pitch flip is our chip's own re-apply pair (PlayerSpeedSheet's PitchChip), the
        // equivalent of the app's setPlayerSpeedPitch + restoreMusicPlaybackSpeed — that
        // restore has no 12.x jar, ours never touches it.
        o.addChecked(PlayerConfig.isPitchEnabled(), R.drawable.msg_tone_on, PlayerStrings.get("pitch"), () -> {
            PlayerConfig.setPitchEnabled(!PlayerConfig.isPitchEnabled());
            PlayerHook.applyPlaybackParameters();
        });
        // The slider's concrete width — the app's matchFirstCardWidth (showSpeedMenu calls it
        // right after the pitch row, bytecode-verified): the popup decor measures cards with
        // an UNSPECIFIED width, and UNSPECIFIED runs down every MATCH_PARENT link — the
        // slider card's chain bottoms out at the slider itself, whose onMeasure forces
        // EXACTLY(getSize(0)): width zero, and Android skips drawing 0-size views — the
        // walk's "the bar is empty" (the probe proved it: the whole content column measured
        // 0 wide inside a 486-wide card). The app measures the layout's other children at
        // the sheet container's bounds and pins the slider's width to the widest, floored at
        // 120dp; where the app returns unset (fewer than two children) we keep the floor so
        // the bar always draws — the recorded divergence.
        {
            ViewGroup layout = o.getLayout();
            int maxContentWidth = 0;
            if (layout != null && layout.getChildCount() >= 2) {
                for (int i = 1; i < layout.getChildCount(); i++) {
                    View child = layout.getChildAt(i);
                    child.measure(
                            View.MeasureSpec.makeMeasureSpec(container.getWidth(), View.MeasureSpec.AT_MOST),
                            View.MeasureSpec.makeMeasureSpec(container.getHeight(), View.MeasureSpec.AT_MOST));
                    maxContentWidth = Math.max(maxContentWidth,
                            child.getMeasuredWidth() - child.getPaddingLeft() - child.getPaddingRight());
                }
            }
            slider.getLayoutParams().width = Math.max(dp(120), maxContentWidth);
        }
        o.setDismissOnMoveOutside(true);
        presentPopup(o);
    }

    private void openEqualizer() {
        android.app.Activity act = activity != null ? activity : AndroidUtilities.findActivity(getContext());
        Context ctx = act != null ? act : getContext();
        try {
            new PlayerEqSheet(ctx, colors, resourcesProvider).show();
        } catch (Throwable ignored) {
        }
    }

    private static Locale currentLocale() {
        Locale locale = LocaleController.getInstance().getCurrentLocale();
        return locale != null ? locale : Locale.getDefault();
    }

    // Phase 149 F13: the speed label built a DecimalFormat per call — one per bind and one per
    // 3-dots open. The static holder drops the allocation; a language flip rebuilds the symbols
    // against the new locale, so the printed text stays byte-identical. DecimalFormat is not
    // thread-safe — both callers are UI-thread (updateSpeed, the landscape 3-dots builder).
    private static DecimalFormat speedFormat;
    private static Locale speedFormatLocale;

    private static DecimalFormat speedFormat() {
        Locale locale = currentLocale();
        if (speedFormat == null || !locale.equals(speedFormatLocale)) {
            speedFormat = new DecimalFormat("0.##", DecimalFormatSymbols.getInstance(locale));
            speedFormatLocale = locale;
        }
        return speedFormat;
    }

    private void cycleSpeed() {
        float speed = MediaController.getInstance().getPlaybackSpeed(true);
        int index = -1;
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - speed) < 0.01f) {
                index = i;
                break;
            }
        }
        float next = index < 0 ? 1f : SPEEDS[(index + 1) % SPEEDS.length];
        MediaController.getInstance().setPlaybackSpeed(true, next);
        updateSpeed();
    }

    private void togglePlay() {
        MediaController mc = MediaController.getInstance();
        if (mc.isDownloadingCurrentMessage()) {
            return;
        }
        MessageObject mo = mc.getPlayingMessageObject();
        if (mc.isMessagePaused()) {
            mc.playMessage(mo);
        } else {
            mc.pauseMessage(mo);
        }
    }

    // --- The cover controls' auto-hide (Phase 97) ----------------------------------------------

    /**
     * Shows the controls and restarts the idle timer — the app's every-touch rule, ours filtered
     * to cover-rect downs (the trigger lives in the root's dispatchTouchEvent). The idle timer is
     * one posted runnable at the app's Default 3 s (AppSettings.kt:347); show runs 350 ms on
     * cubic-bezier(0.2, 0, 0, 1) (EMPHASIZED), hide 700 ms on cubic-bezier(0.4, 0, 0.2, 1)
     * (MainActivity.kt:1053-1061). No frame loop — the animator ends and the views sit still.
     */
    private void showControls() {
        if (!landscapeLook) {
            return;
        }
        // Re-arms are the common case — the app keeps the controls alive through every
        // cover-rect event, a held drag included (MainActivity.kt:945), so the dispatch
        // touch's MOVE branch calls here per event. When the controls are already shown and
        // staying shown, only the idle timer restarts.
        if (!controlsTarget || controlsShown < 1f) {
            animateControls(true);
        }
        root.removeCallbacks(controlsIdle);
        root.postDelayed(controlsIdle, CONTROLS_IDLE_MS);
    }

    private void animateControls(boolean show) {
        controlsTarget = show;
        if (coverControls == null) {
            return;
        }
        float target = show ? 1f : 0f;
        if (controlsAnimator != null) {
            controlsAnimator.cancel();
        }
        controlsAnimator = ValueAnimator.ofFloat(controlsShown, target);
        controlsAnimator.addUpdateListener(a -> {
            controlsShown = (float) a.getAnimatedValue();
            coverControls.setShown(controlsShown);
            if (landscapeStageUp) {
                // The stage veil deepens with the controls (0.2 idle → ≈0.4 shown) and the
                // 3-dots reveals with them, hiding fully when they do (an INVISIBLE view
                // takes no touches — a hidden column must not eat the tap that shows them).
                backdrop.setStageControlsShown(controlsShown);
                moreButton.setAlpha(controlsShown);
                moreButton.setVisibility(controlsShown < 0.01f ? View.INVISIBLE : View.VISIBLE);
            }
        });
        controlsAnimator.setDuration(show ? CONTROLS_SHOW_MS : CONTROLS_HIDE_MS);
        controlsAnimator.setInterpolator(show ? EMPHASIZED : CONTROLS_HIDE_CURVE);
        controlsAnimator.start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // A menu or a sheet (the queue, the equalizer) takes the focus and the bar returns
        // with it; when our window refocuses on their close, the look re-asks for the hidden
        // bar (the reader's 2026-11-01 report).
        if (hasFocus && landscapeLook) {
            setStatusBarHidden(true);
        }
    }

    /**
     * The landscape page runs fullscreen like the app: the status bar hides with the look and
     * comes back with it (and with the sheet), so the top band becomes page. The window
     * already covers the whole display (show()'s walk); this retires the system's own bar
     * from it. Sticky behaviour: a swipe brings the bar back and it re-hides itself.
     */
    private void setStatusBarHidden(boolean hidden) {
        try {
            // Both windows: this sheet is a dialog on top of the activity, the system reads
            // bar visibility from the top focused window, and MIUI answered over a
            // controller-only request (the bar re-showed seconds in). The legacy immersive
            // flags on the decor views are PhotoViewer's own recipe - the one fullscreen path
            // proven on this device - and they ride beside the insets controller.
            if (getWindow() != null) {
                hideStatusBarOn(getWindow(), hidden);
            }
            if (activity != null && activity.getWindow() != null) {
                hideStatusBarOn(activity.getWindow(), hidden);
            }
        } catch (Throwable ignored) {
        }
    }

    /** The hide's per-window body: the insets controller and PhotoViewer's legacy immersive
     *  flags, the one pair proven on this host (see {@link #setStatusBarHidden}). */
    private static void hideStatusBarOn(android.view.Window w, boolean hidden) {
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                if (hidden) {
                    c.hide(WindowInsets.Type.statusBars());
                    c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(WindowInsets.Type.statusBars());
                }
            }
        }
        View d = w.getDecorView();
        int flags = d.getSystemUiVisibility();
        if (hidden) {
            flags |= View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        } else {
            flags &= ~(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
        d.setSystemUiVisibility(flags);
    }

    @Override
    public void onQueueSearchFocus(boolean focused) {
        // The chrome's fade trigger: the field's focus stands in for the app's
        // keyboardLayout (imeVisible && mode == 2) — the IME plumbing is the BottomSheet's.
        chromeSpring.target = focused ? 0f : 1f;
        kickStage();
        if (focused) {
            imeSeenSinceFocus = false;
            AndroidUtilities.runOnUIThread(searchImePoll, 250);
        } else {
            AndroidUtilities.cancelRunOnUIThread(searchImePoll);
        }
    }

    /** Whether the IME has been seen up since the search took focus — arms the poll's release. */
    private boolean imeSeenSinceFocus;

    /**
     * The search-focus poll. The IME can drop without the focus following it — a back press
     * or an outside tap closes it silently while the field stays selected, leaving the
     * chrome hidden behind a keyboard that is not there (the reader's r4 report). The poll
     * reads the field's LIVE window insets directly — the base's own keyboard flag proved
     * unreliable on this path (the reader's r5: after the keyboard closed, the cursor sat in
     * the field until a second back wiped the query) — and only releases after the IME has
     * actually BEEN up: firing during the open animation read a not-yet-visible keyboard and
     * blinked the controls back mid-open (the r5 report). The poll dies the moment the focus
     * drops.
     */
    private final Runnable searchImePoll = new Runnable() {
        @Override
        public void run() {
            if (stageMode != PlayerConfig.STAGE_QUEUE || queuePanel == null || !queuePanel.isSearchFocused()) {
                return;
            }
            androidx.core.view.WindowInsetsCompat insets =
                    androidx.core.view.ViewCompat.getRootWindowInsets(queuePanel);
            boolean imeUp = insets != null && insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime());
            if (imeUp) {
                imeSeenSinceFocus = true;
            } else if (imeSeenSinceFocus) {
                queuePanel.releaseSearchFocus();
                return;
            }
            AndroidUtilities.runOnUIThread(this, 250);
        }
    };

    @Override
    public void onBackPressed() {
        ItemOptions o = openPopup;
        if (o != null && o.isShown()) {
            // The menu is open and focusless: back dismisses the menu, not the player under it.
            o.dismiss();
            openPopup = null;
            return;
        }
        // The stage's own chain (the app's onBackPressed :3048-3056): back with the search
        // held leaves the FIELD — the cursor goes, the query and its results stay until the
        // X or the mode is left (the reader's r5: the old chain wiped the query here);
        // further back leaves the side mode, then dismisses the sheet.
        if (!landscapeLook && stageMode != PlayerConfig.STAGE_COVER) {
            if (stageMode == PlayerConfig.STAGE_QUEUE && queuePanel.isSearchFocused()) {
                queuePanel.releaseSearchFocus();
            } else {
                setStageMode(PlayerConfig.STAGE_COVER, true);
            }
            return;
        }
        super.onBackPressed();
    }

    /**
     * The child sheets (the queue, the equalizer) carry the landscape fullscreen while they
     * hold the focus: their own dialog window is the top window the system reads the bar
     * from, and opening one brought the bar back — the reader's 2026-11-01 yes. Called from
     * their show(); when they close, our window's focus-regain handler re-hides (the
     * 1.12.193 mechanism). Portrait opens nothing here.
     */
    public static void applyChildSheetStatusBar(android.view.Window w) {
        PlayerSheet sheet = instance;
        if (w != null && sheet != null && sheet.landscapeLook) {
            try {
                hideStatusBarOn(w, true);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Presents a 3-dots popup: remembered for the back key (a non-focusable popup never
     * sees it), shown, and given the landscape bar hide.
     */
    private void presentPopup(ItemOptions o) {
        // dontFocus: the popup never takes window focus, so MIUI has no focus change to
        // re-evaluate the bar from - every flags-based attempt (the content view, the popup
        // window's own LayoutParams, the host re-asserts) lost that race (the probe's
        // lp=true walks). Outside taps still dismiss it through the popup's own
        // ACTION_OUTSIDE watch; the back key is intercepted in onBackPressed.
        o.dontFocus();
        openPopup = o;
        o.show();
        applyPopupStatusBar(o);
    }

    /**
     * The 3-dots' menus are PopupWindow sub-panels (ItemOptions' ActionBarPopupWindow), not
     * dialogs with their own Window — and opening one still brought the bar back where the
     * queue and EQ sheets no longer do (the reader's 2026-11-01 walk, the Speed menu). The
     * hide lands on the shown popup's content view across short retries (the popup window is
     * built inside show(), so the first pass may beat it), and the host windows are
     * re-asserted every pass — a focus change re-shows the bar on MIUI, and the re-assert is
     * what beat it for the dialogs' close. Portrait opens nothing.
     */
    public static void applyPopupStatusBar(ItemOptions o) {
        PlayerSheet sheet = instance;
        if (o == null || sheet == null || !sheet.landscapeLook) {
            return;
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            final int delay = attempt == 0 ? 0 : attempt * 120;
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    sheet.setStatusBarHidden(true);
                    android.widget.PopupWindow pw = o.actionBarPopupWindow;
                    if (pw == null) {
                        return;
                    }
                    View content = pw.getContentView();
                    if (content == null) {
                        return;
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        android.view.WindowInsetsController c = content.getWindowInsetsController();
                        if (c != null) {
                            c.hide(WindowInsets.Type.statusBars());
                            c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                        }
                    }
                    int bar = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
                    int flags = content.getSystemUiVisibility();
                    content.setSystemUiVisibility(flags | bar);
                    // The view-level flags did not hold (the probe's attached=true walks kept
                    // the bar): the popup window's OWN params get the write now. The content is
                    // wrapped when a background is set - ItemOptions sets a transparent one -
                    // so the window's view is the content's root, and its LayoutParams are the
                    // WindowManager's. Re-committing them forces the relayout that carries the
                    // flags to the system.
                    View windowView = content.getRootView();
                    ViewGroup.LayoutParams lp = windowView.getLayoutParams();
                    if (lp instanceof WindowManager.LayoutParams) {
                        WindowManager.LayoutParams wlp = (WindowManager.LayoutParams) lp;
                        wlp.systemUiVisibility |= bar;
                        windowView.setLayoutParams(lp);
                    }
                } catch (Throwable ignored) {
                }
            }, delay);
        }
    }

    /** Stops the auto-hide machinery: a runnable firing after dismissal would animate a detached view. */
    private void stopControlsIdle() {
        root.removeCallbacks(controlsIdle);
        if (controlsAnimator != null) {
            controlsAnimator.cancel();
            controlsAnimator = null;
        }
    }

    private void updatePlayState(boolean animated) {
        boolean playing = !MediaController.getInstance().isMessagePaused();
        // The canvas stream's pause gate (MotionCovers): a paused song holds every loop's
        // frame — the body's own rule (§J's recorded divergence from the reference's
        // per-kind picker).
        MotionCovers.setMusicPaused(!playing);
        controls.setPlaying(playing, animated);
        if (coverControls != null) {
            coverControls.setPlaying(playing);
        }
        // §BH: a resume re-arms the dock's idle (the paused hold above stops the timer, not
        // the shown state); a fresh landscape bind arms it the same way. A hidden dock stays
        // hidden — only a shown state re-arms.
        if (landscapeLook && playing && controlsTarget) {
            showControls();
        }
        // The field settles to a stop when paused (Phase 119), which it can only do if it is
        // told; without this it kept drifting behind a stopped song. The same notice also ends
        // the wavy bar's paused tail (its amplitude spring's decay otherwise stalls at the
        // denormal 1.4E-45, where its redraw condition never reads settled).
        if (lyricsView != null) {
            lyricsView.setPlaying(playing);
        }
        controls.play.setContentDescription(getString(playing ? R.string.AccActionPause : R.string.AccActionPlay));
        seekBar.setPlaying(playing, MediaController.getInstance().getPlaybackSpeed(true));
        // The pause-shrink is a portrait behaviour: the landscape cover carries the controls'
        // veil, and a scaled-down artwork exposes the page behind it as a dark ring (the app
        // never scales its landscape cover — the stage's scale term is the video stage's).
        if (landscapeLook) {
            return;
        }
        // The carousel and the glass strip keep the app's own pair (0.94 on its 0.8/380
        // spring, drawn inside their strips); ours-mode shrinks the view itself (0.92/450 ms
        // EMPHASIZED) - each mode its own pair, per the plan.
        if (carouselLive) {
            coverCarousel.setPlaying(playing, animated);
            return;
        }
        if (glassLive) {
            glassCarousel.setPlaying(playing, animated);
            return;
        }
        if (stageMode != PlayerConfig.STAGE_COVER || stageAnimating) {
            // A pause during a side mode: the stage morph owns the cover's scale (its next
            // pass re-reads the pause state), so the 450 ms write must not run behind it.
            // The stageAnimating term closes the close-morph seam: there the mode is already
            // STAGE_COVER while the runner flies the cover home, and a play-state change used
            // to start the 450 ms animator behind applyStageVisuals' per-frame writes - two
            // writers on one scale. Carousel and glass route above and never reach this gate.
            return;
        }
        float scale = playing ? 1f : 0.92f;
        if (cover.getScaleX() != scale) {
            if (animated) {
                cover.animate().scaleX(scale).scaleY(scale).setDuration(450).setInterpolator(EMPHASIZED).withStartAction(this::startVeilPump).start();
            } else {
                cover.setScaleX(scale);
                cover.setScaleY(scale);
            }
        }
    }

    private float displayProgress() {
        MessageObject mo = current;
        if (seeking) {
            return seekProgress;
        }
        return mo != null ? mo.audioProgress : 0f;
    }

    // ===== Hold-to-seek + the seek plate (Phase 104 Part D) =====

    private float getRewindMultiplier() {
        // The app's escalation table: backward 3×/6×/12×, forward 4×/7×/13×, one step per
        // 2000 ms the hold survives.
        if (rewindingState < 0) {
            if (rewindPressedCount <= 1) {
                return 3f;
            }
            return rewindPressedCount == 2 ? 6f : 12f;
        }
        if (rewindPressedCount <= 1) {
            return 4f;
        }
        return rewindPressedCount == 2 ? 7f : 13f;
    }

    private void onRewindHold(int dir, boolean start) {
        MediaController mediaController = MediaController.getInstance();
        MessageObject playingMessageObject = mediaController.getPlayingMessageObject();
        if (start) {
            if (playingMessageObject == null || seeking) {
                return;
            }
            rewindingState = dir;
            rewindPressedCount = 1;
            lastRewindingTime = SystemClock.elapsedRealtime();
            lastUpdateRewindingPlayerTime = 0;
            if (dir < 0) {
                rewindingProgress = playingMessageObject.audioProgress;
                AndroidUtilities.runOnUIThread(rewindSeek);
            } else if (mediaController.isMessagePaused()) {
                startForwardRewindingSeek();
            } else {
                setRewindPlaybackSpeed(getRewindMultiplier());
            }
            seekSpeedDrawable.setSpeed(dir * getRewindMultiplier(), false);
            showSeekPlate(true);
            AndroidUtilities.runOnUIThread(rewindStepRunnable, 2000);
            layout.invalidate();
            return;
        }
        if (rewindingState == 0) {
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(rewindStepRunnable);
        AndroidUtilities.cancelRunOnUIThread(rewindSeek);
        if (rewindingState < 0) {
            lastUpdateRewindingPlayerTime = 0;
            rewindSeek.run();
            mediaController.resumeByRewind();
        } else {
            boolean escalated = getRewindMultiplier() >= 6f;
            restoreMusicPlaybackSpeed();
            if (mediaController.isMessagePaused()) {
                lastUpdateRewindingPlayerTime = 0;
                rewindSeek.run();
            } else if (escalated && playingMessageObject != null) {
                mediaController.seekToProgress(playingMessageObject, playingMessageObject.audioProgress);
            }
        }
        rewindingState = 0;
        rewindingProgress = -1f;
        rewindPressedCount = 0;
        showSeekPlate(false);
        updateProgress();
    }

    private void rewindStep() {
        if (rewindingState == 0 || rewindPressedCount >= 3) {
            return;
        }
        rewindPressedCount++;
        if (rewindingState > 0 && !MediaController.getInstance().isMessagePaused()) {
            setRewindPlaybackSpeed(getRewindMultiplier());
        }
        seekSpeedDrawable.setSpeed(rewindingState * getRewindMultiplier(), true);
        if (rewindPressedCount < 3) {
            AndroidUtilities.runOnUIThread(rewindStepRunnable, 2000);
        }
    }

    private void rewindSeekTick() {
        int dir = rewindingState;
        MediaController mediaController = MediaController.getInstance();
        long duration = mediaController.getDuration();
        if (dir == 0) {
            return;
        }
        // The host's unknown-duration sentinel (the app checks the same long).
        if (duration == 0 || duration == Long.MIN_VALUE + 1) {
            lastRewindingTime = SystemClock.elapsedRealtime();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long delta = (long) ((now - lastRewindingTime) * getRewindMultiplier());
        lastRewindingTime = now;
        long sincePlayerUpdate = now - lastUpdateRewindingPlayerTime;
        rewindingProgress = Math.max(0f, Math.min(1f,
                (rewindingProgress * duration + dir * delta) / (float) duration));
        MessageObject playingMessageObject = mediaController.getPlayingMessageObject();
        if (playingMessageObject != null && playingMessageObject.isMusic()) {
            // The speed path plays faster by itself and the loop only syncs our readouts; a
            // host without the speed API (12.x) runs the seek loop here exactly like the
            // app's paused-forward path does — at most one seek every 200 ms.
            if (dir > 0 && !mediaController.isMessagePaused() && hasRewindSpeed()) {
                playingMessageObject.audioProgress = rewindingProgress;
            } else {
                if (sincePlayerUpdate > 200 || rewindingProgress == 0f) {
                    lastUpdateRewindingPlayerTime = now;
                    mediaController.seekToProgress(playingMessageObject, rewindingProgress);
                    if (dir < 0 && rewindingProgress == 0f) {
                        mediaController.pauseByRewind();
                    }
                }
                if (rewindingProgress > 0f && (dir < 0 || rewindingProgress < 1f)) {
                    AndroidUtilities.runOnUIThread(rewindSeek, 16);
                }
            }
            updateProgress();
        }
    }

    private void startForwardRewindingSeek() {
        if (rewindingState != 1) {
            return;
        }
        MessageObject playingMessageObject = MediaController.getInstance().getPlayingMessageObject();
        if (playingMessageObject == null) {
            return;
        }
        lastRewindingTime = SystemClock.elapsedRealtime();
        rewindingProgress = playingMessageObject.audioProgress;
        AndroidUtilities.cancelRunOnUIThread(rewindSeek);
        AndroidUtilities.runOnUIThread(rewindSeek);
    }

    private static void resolveRewindSpeed() {
        if (rewindSpeedResolved) {
            return;
        }
        rewindSpeedResolved = true;
        try {
            rewindSpeedMethod = MediaController.class.getMethod("setRewindPlaybackSpeed", float.class);
        } catch (Throwable t) {
            rewindSpeedMethod = null;
        }
        if (rewindSpeedMethod != null) {
            try {
                rewindSpeedRestoreMethod = MediaController.class.getMethod("restoreMusicPlaybackSpeed");
            } catch (Throwable t) {
                rewindSpeedRestoreMethod = null;
            }
        }
    }

    // ===== Buffering (Phase 104 Part E, the app's checkIfMusicDownloaded :2661-2679) =====

    private void checkIfMusicDownloaded(MessageObject mo) {
        if (mo == null || mo.getDocument() == null) {
            controls.setLoading(false);
            controls.setPlayEnabled(true);
            return;
        }
        File localFile = PlayerActions.getLocalFile(mo);
        // A streamable track never blocks the pill: streaming allowed, a real dialog, not an
        // encrypted chat, and actually music — the app's own gate.
        boolean streamable = SharedConfig.streamMedia && mo.getDialogId() != 0
                && !DialogObject.isEncryptedDialog(mo.getDialogId()) && mo.isMusic();
        String fileName = mo.getFileName();
        if (!localFile.exists() && !streamable) {
            DownloadController.getInstance(account).addLoadingFileObserver(fileName, this);
            controls.setLoading(true);
            controls.setPlayEnabled(false);
            return;
        }
        DownloadController.getInstance(account).removeLoadingFileObserver(this);
        controls.setLoading(false);
        controls.setPlayEnabled(true);
    }

    @Override
    public void onProgressDownload(String fileName, long downloaded, long total) {
        // The seek bar's own loading mode is out of scope (Phase 104 took the pill's spinner
        // only) — the progress rides the host's download pipeline regardless.
        controls.setLoading(true);
    }

    @Override
    public void onFailedDownload(String fileName, boolean canceled) {
        // The next bind or progress event re-runs the check; nothing to unblock here.
    }

    @Override
    public void onProgressUpload(String fileName, long downloaded, long total, boolean encrypted) {
    }

    @Override
    public void onSuccessDownload(String fileName) {
        // The file landed — re-run the check against the bound track and unblock the pill.
        checkIfMusicDownloaded(current);
    }

    @Override
    public int getObserverTag() {
        if (downloadObserverTag == 0) {
            downloadObserverTag = DownloadController.getInstance(account).generateObserverTag();
        }
        return downloadObserverTag;
    }

    private static boolean hasRewindSpeed() {
        resolveRewindSpeed();
        return rewindSpeedMethod != null;
    }

    private void setRewindPlaybackSpeed(float speed) {
        resolveRewindSpeed();
        if (rewindSpeedMethod == null) {
            startForwardRewindingSeek();
            return;
        }
        try {
            rewindSpeedMethod.invoke(MediaController.getInstance(), speed);
        } catch (Throwable t) {
            startForwardRewindingSeek();
        }
    }

    private void restoreMusicPlaybackSpeed() {
        resolveRewindSpeed();
        if (rewindSpeedRestoreMethod == null) {
            return;
        }
        try {
            rewindSpeedRestoreMethod.invoke(MediaController.getInstance());
        } catch (Throwable ignored) {
        }
    }

    // The plate's invalidate — the drawable rides the layout's frames (a method reference, so
    // the field initializer never touches the not-yet-assigned layout).
    private void invalidatePlateHost() {
        if (layout != null) {
            layout.invalidate();
        }
    }

    private void showSeekPlate(boolean show) {
        if (show) {
            seekSpeedDrawable.setShown(true, false);
        }
        seekPlateSpring.target = show ? 1f : 0f;
        layout.invalidate();
    }

    // The plate rides its (0.8, 380) spring — scale 0.6→1, translateY 15 dp·(1−p), alpha p·255 —
    // one 48 dp band above the transport, the app's own SeekSpeedDrawable carrying the speed
    // figure (MusicPlayerSheet :3440-3461, on our layout's coordinates).
    private void drawSeekPlate(Canvas canvas) {
        long now = SystemClock.elapsedRealtime();
        float dt = plateLastFrame == 0 ? 0.016f : (now - plateLastFrame) / 1000f;
        plateLastFrame = now;
        boolean animating = seekPlateSpring.step(dt);
        seekPlate = Math.max(0f, Math.min(1f, seekPlateSpring.value));
        if (seekPlateSpring.settled() && seekPlateSpring.target == 0f && seekPlate != 0f && rewindingState == 0) {
            // The app's spring end-listener: settled back and not rewinding — hide for good.
            seekPlate = 0f;
            seekSpeedDrawable.setShown(false, false);
        }
        if (seekPlate > 0.01f && seekSpeedDrawable.isShown()) {
            int pivotY = controls.getTop() - dp(8);
            int plateTop = pivotY - dp(37);
            float scale = seekPlate * 0.4f + 0.6f;
            int width = layout.getWidth();
            canvas.save();
            canvas.translate(0f, dp(15) * (1f - seekPlate));
            canvas.scale(scale, scale, width / 2f, pivotY);
            canvas.saveLayerAlpha(0, plateTop, width, plateTop + dp(48), (int) (seekPlate * 255f));
            seekSpeedDrawable.setBounds(0, plateTop, width, plateTop + dp(48));
            seekSpeedDrawable.draw(canvas);
            canvas.restore();
        }
        if (animating) {
            layout.postInvalidateOnAnimation();
        } else {
            plateLastFrame = 0;
        }
    }

    private void updateProgress() {
        MessageObject mo = current;
        if (mo == null) {
            return;
        }
        updateBuffer(mo);
        if (!seeking) {
            seekBar.setProgress(mo.audioProgress);
        }
        updateTimes();
        // The document's raw position feed (Phase 86 Part C): the UNSHIFTED positionMs() —
        // the lyric delay must not shift the energy map — outside the showingLyrics gate,
        // since the background follows the song on the cover page too. The background
        // extrapolates between pushes; this is at most one progress tick stale.
        long motionMs = positionMs();
        if (motionMs != motionPositionPushedMs) {
            motionPositionPushedMs = motionMs;
            lyricsView.setMotionPosition(motionMs);
        }
        if (showingLyrics()) {
            // The landscape page IS the lyrics page: the follow pump rides showingLyrics, not
            // the portrait mode — the held branch's lyricsMode gate left a paused panel (the
            // song went, the words did not, a tap-seek landed without animating) whenever the
            // reader's portrait mode was off. The scroll's yielding machinery predates that
            // fear: holding() blocks the snap while a finger is out, the band keeps the
            // reader's place, and the resume cooldown returns the list only after quiet.
            // Phase 126C: a paused notification re-reads the player and pushes the same
            // position, and each push used to buy the lyrics panel one idle tick and draw
            // before the rest-stop caught it. Only this notification-driven push dedupes - the
            // deliberate re-aims (setStageMode, setLandscape, onLyricsTimingChanged) and the
            // rewind hold's 16 ms loop keep pushing, and the static fraction's own guard on
            // the surface skips its dead writes without a sheet-side memory that could outlive
            // a document swap.
            long ms = lyricsPositionMs();
            if (ms != lyricsPositionPushedMs) {
                lyricsPositionPushedMs = ms;
                lyricsView.setPosition(ms);
            }
            lyricsView.setStaticProgress(untimedProgress());
        }
    }

    /**
     * The loaded amount's feed (Phase 102, the app's updateBuffer, MusicPlayerSheet.java:2720-2735):
     * a 500 ms throttle gates the read, and only while the track hasn't finished loading — a
     * local file (or a null document, which cannot chase anything) answers full. Streaming reads
     * the buffer progress at the playback position from the host's FileLoader; the value is the
     * goal the view's buffer spring glides to. A forward seek can shrink the buffer (the host
     * rebuffers around the new position) — the spring glides it down, exactly as the app's does.
     */
    private void updateBuffer(MessageObject mo) {
        if (mo.getDocument() == null) {
            seekBar.setBufferedGoal(1f);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastBufferedCheck < 500) {
            return;
        }
        lastBufferedCheck = now;
        float buffered = 1f;
        if (!FileLoader.getInstance(mo.currentAccount).getPathToMessage(mo.messageOwner).exists()
                && MediaController.getInstance().isStreamingCurrentAudio()) {
            buffered = FileLoader.getInstance(mo.currentAccount)
                    .getBufferedProgressFromPosition(mo.audioProgress, FileLoader.getAttachFileName(mo.getDocument()));
        }
        seekBar.setBufferedGoal(buffered);
    }

    private void updateTimes() {
        MessageObject mo = current;
        if (mo == null) {
            return;
        }
        int duration = (int) Math.round(mo.getDuration());
        int now = seeking ? (int) (duration * seekProgress) : Math.min(duration, mo.audioProgressSec);
        String a = formatTime(now);
        // The toggled display (Phase 117): total mode holds still by construction (b stops
        // depending on now, the gate freezes the writes), remaining mode keeps today's U+2212
        // minus. The swap is instant everywhere — the tap included, the app's own toggle has
        // no animation (the reader dropped the first cut's wipe).
        String b = PlayerConfig.isTimeShowsTotal()
                ? formatTime(duration)
                : "−" + formatTime(Math.max(0, duration - now));
        if (!TextUtils.equals(timeNow.getText(), a)) {
            timeNow.setText(a);
            bubble.setText(a);
            // The landscape bar's side insets are the times' text widths (the audit's P1 fix);
            // a digit-count change ("9:59" → "10:00") re-fits them with one layout pass.
            if (landscapeLook) {
                layout.requestLayout();
            }
        }
        if (!TextUtils.equals(timeLeft.getText(), b)) {
            timeLeft.setText(b);
            if (landscapeLook) {
                // The flip ("−3:45" → "4:12") changes the width by the minus sign; the same
                // re-fit a digit-count change rides.
                layout.requestLayout();
            }
        }
    }

    private static String formatTime(int seconds) {
        if (seconds >= 3600) {
            return String.format(Locale.US, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        }
        return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60);
    }

    private void layoutBubble() {
        if (bubble.getWidth() == 0) {
            bubble.post(this::layoutBubble);
            return;
        }
        // The bar's own 2 dp line insets (Phase 102) - the bubble rides the playhead's mapping.
        float left = dpf2(2f);
        float right = seekBar.getWidth() - dpf2(2f);
        float x = seekBar.getLeft() + left + displayProgress() * (right - left);
        float tx = x - bubble.getLeft() - bubble.getWidth() / 2f;
        float min = -bubble.getLeft() + dp(8);
        float max = layout.getWidth() - bubble.getLeft() - bubble.getWidth() - dp(8);
        bubble.setTranslationX(Math.max(min, Math.min(max, tx)));
        // §BA walk r2: the bubble rides the bar's dock translation, so a seek while docked
        // shows it above the docked bar, not the laid-out slot.
        bubble.setTranslationY(seekBar.getTranslationY());
    }

    /**
     * Enters a stage mode (Phase 107, the app's setMode MusicPlayerSheet:1985-2025): 0 the
     * cover, 1 the lyrics panel, 2 the queue. The cover morph and both panels ride the three
     * springs; the mode progress targets 1 for lyrics AND queue alike, so a fast flip between
     * the two crossfades the panels without re-morphing the cover. A user toggle persists the
     * mode through {@link PlayerConfig#setStageMode} (the app's selectMode); restore-on-open
     * calls this without writing.
     */
    private void setStageMode(int mode, boolean animated) {
        if (landscapeLook) {
            // The landscape page is always the lyrics page; the portrait mode stays untouched
            // until the reader turns back, and the toggle buttons are not laid out there anyway.
            return;
        }
        if (stageMode == mode) {
            if (!animated) {
                // The app's programmatic re-entry re-runs the visuals (setMode :1986-1989 only
                // skips the animated repeat): a restore after a rebuild needs the snap.
                snapStage();
            }
            return;
        }
        stageMode = mode;
        // §BA: a page flip away from the cover un-docks (the host's setMode :1488-1490); a
        // flip back to it re-arms the dwell when the canvas holds.
        if (mode != PlayerConfig.STAGE_COVER) {
            cancelImmersiveIdle();
            setImmersive(false, animated);
        } else {
            armImmersiveIdle();
            // §BH advisor 006 r3: a restore that landed on a side page kept the lentils'
            // hidden mode (the peeks never show there); the flip back to the cover re-enters
            // them for a VISIBLE card — the draw's own untransformed transition can't (the
            // pose went home while still on the side page). A hidden card keeps the mode.
            if (glassLive && glassCarousel != null) {
                glassCarousel.enterLentilsIfCardVisible();
            }
        }
        // The glass strip takes touches on the cover stage only: with the canvas hiding the
        // card the morph is skipped, so the strip stays parked over the stage's centre on
        // the lyrics/queue pages — its bounds ate every touch there (the reader's r11).
        if (glassCarousel != null) {
            glassCarousel.setTouchesEnabled(mode == PlayerConfig.STAGE_COVER);
        }
        // §O build C: the backdrop follows the page (the lyrics/queue show it, the cover page
        // holds it for the tap fade) — and the reveal HOLDS across the flip now: the card is
        // invisible under the canvas on both pages, the morph has no visible subject, and
        // applyStageVisuals fades the mini cover in as the slot's art instead (the reader's
        // walk r2 call).
        attachCanvasBackdrop(false);
        // A pause/play animator (updatePlayState's 450 ms EMPHASIZED) started before this
        // toggle survives into and past the morph — two writers on the cover's scale, its
        // final write landing on the settled pose (the seam the stageAnimating gate cannot
        // close: it blocks new starts, not survivors). The stage machine owns the cover's
        // pose from here on. Carousel and glass never start one, so this is a no-op there.
        // §BH: the cancel rides the §BG-r3 law — a live flight owns the shared animator.
        if (!coverAnimating) {
            cover.animate().cancel();
        }
        // Leaving the queue clears its search (the app's setMode :1991-1993): the chrome
        // returns and the query does not outlive the panel.
        if (stageMode != PlayerConfig.STAGE_QUEUE) {
            chromeSpring.target = 1f;
            if (queuePanel != null && queuePanel.isSearchFocused()) {
                queuePanel.clearSearch();
            }
        }
        lyricsButton.setActive(mode == PlayerConfig.STAGE_LYRICS, animated);
        lyricsButton.setRadius(dp(mode == PlayerConfig.STAGE_LYRICS ? 26 : 8), animated);
        queueButton.setActive(mode == PlayerConfig.STAGE_QUEUE, animated);
        // The joined pair's outer (right) corner stays 26 at rest — the constructor's shape;
        // active rounds the whole button like the lyrics toggle does.
        queueButton.setRadius(dp(mode == PlayerConfig.STAGE_QUEUE ? 26 : 8), dp(26), animated);
        if (mode == PlayerConfig.STAGE_LYRICS) {
            loadLyrics();
            MessageObject mo = current;
            if (mo != null) {
                lyricsView.setPosition(lyricsPositionMs());
            }
        }
        if (mode == PlayerConfig.STAGE_QUEUE && queuePanel != null) {
            // The app's queue entry (setMode :2020-2022): rebind and put the playing row two
            // row-heights from the top, before the panel paints.
            queuePanel.update();
            queuePanel.scrollToCurrent(false);
        }
        float cardTarget = mode == PlayerConfig.STAGE_COVER ? 0f : 1f;
        lyricsAlphaSpring.target = mode == PlayerConfig.STAGE_LYRICS ? 1f : 0f;
        queueAlphaSpring.target = mode == PlayerConfig.STAGE_QUEUE ? 1f : 0f;
        if (!animated) {
            modeSpring.target = cardTarget;
            snapStage();
            return;
        }
        if (glassLive && mode != PlayerConfig.STAGE_COVER) {
            // The glass strip's lentils slide off the screen edges CONCURRENTLY with the
            // card morph (the reader's r12 de-delay: the r11 sequenced exit read as a pause
            // before the morph) — the machine computes the exit's displacement in screen
            // space, so the slide reads at the screen's own pace under the shrinking scale.
            glassCarousel.leaveLentils(true);
        }
        modeSpring.target = cardTarget;
        kickStage();
    }

    /** Springs land on their targets and the stage redraws from them — no animation. */
    private void snapStage() {
        modeSpring.snap(modeSpring.target);
        lyricsAlphaSpring.snap(lyricsAlphaSpring.target);
        queueAlphaSpring.snap(queueAlphaSpring.target);
        chromeSpring.snap(chromeSpring.target);
        immersiveSpring.snap(immersiveSpring.target);
        bhApplyStage();
    }

    // TEMP §BH probe (stripped at green): the stage apply, counted per flip window (report B1).
    private void bhApplyStage() {
        long bhS = SystemClock.elapsedRealtime();
        applyStageVisuals();
        if (bhFlipWindow) {
            long ms = SystemClock.elapsedRealtime() - bhS;
            bhStageFrames++;
            bhStageTotal += ms;
            if (ms > bhStageMax) {
                bhStageMax = ms;
            }
        }
    }

    private void kickStage() {
        if (stageAnimating) {
            return;
        }
        stageAnimating = true;
        stageLastFrame = 0L;
        root.postOnAnimation(stageFrame);
    }

    /** The stage's frame loop: steps the three springs, applies, stops when all settle. */
    private final Runnable stageFrame = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            float dt = stageLastFrame == 0L ? 0.016f : Math.min(0.064f, (now - stageLastFrame) / 1000f);
            stageLastFrame = now;
            boolean moved = modeSpring.step(dt);
            moved |= lyricsAlphaSpring.step(dt);
            moved |= queueAlphaSpring.step(dt);
            moved |= chromeSpring.step(dt);
            moved |= immersiveSpring.step(dt);
            bhApplyStage();
            if (moved) {
                root.postOnAnimation(this);
            } else {
                stageAnimating = false;
                stageLastFrame = 0L;
            }
        }
    };

    /** The app's smooth(x) = x²(3−2x) (MusicPlayerSheet :2865-2868). */
    private static float smoothStep(float x) {
        x = Math.max(0f, Math.min(1f, x));
        return x * x * (3f - x * 2f);
    }

    /** The side-mode fraction the stage draws with; landscape pins it to the page. */
    private float stageFraction() {
        return landscapeLook ? 1f : modeSpring.value;
    }

    /** The lyrics page is on: the reader's own mode, or the landscape page that always shows it. */
    private boolean showingLyrics() {
        return stageMode == PlayerConfig.STAGE_LYRICS || landscapeLook;
    }

    /**
     * The stage's whole choreography (the app's applyTransitions :2804-2854): the cover
     * lerps its rect into the laid-out small card's cover slot — drawn as a top-left-pivoted
     * scale plus translation, which for a square is the same lerp the app's setCoverRect does
     * inside its own view — the radius rides 28→16 dp onto our destination, the title pair
     * fades in place (our recorded divergence: two text pairs, the small card's is the
     * destination — no slide, which read as the block "going up a bit" before the morph),
     * and the two panels ride their own alpha springs × the smoothstepped mode progress with
     * the 16 dp slide. The cover STAYS landed on the slot at f = 1 — no alpha handoff to the
     * small card underneath: the spring's overshoot made the first cut's 0.85→1 fade flicker
     * the cover out and back (the reader's jitter and the card's "hollow" behind it), where
     * the app's own cover just bounces on its rect.
     *
     * <p>Phase 139: the plain/carousel cover path rides the same smoothStep as the panels
     * (the eased mapping kills the overshoot's over-shrink-return and the close's end-of-morph
     * pose flip); the glass branch rides raw f — its rest-rect card makes the shared tail read
     * smooth on its own (the research's finding, kept as the control). Walk r1: the pivot
     * cross died — the reader's snap on every non-glass morph was the cross's diagonal
     * content drift (the Phase 138 session's diagnosis); the pivot is pinned at the landing
     * corner and the paused Sweep's centre-pivot rest pose is honoured by the flight's
     * compensated translation, so the first frame still matches the rest pose exactly (the
     * Phase 107 guard, now by arithmetic) and the flight is the app's own rect lerp.
     */
    private void applyStageVisuals() {
        if (landscapeLook) {
            // The landscape page draws both sides fully (setLandscape writes its own state);
            // a pending stage frame must not fight it.
            return;
        }
        float f = modeSpring.value;
        float smooth = smoothStep(f);
        View liveCover = coverView();
        // The pose block gates on the eased driver: smoothStep is 0 exactly on f <= 0, so the
        // routing is unchanged - but with the eased mapping below the two branches now agree
        // at the boundary and the close's undershoot can no longer flip between poses.
        if (coverRevealed && coverField != null && coverField.isAmbientShowing()) {
            // §O build C: the canvas hides the card — the morph "should only happen when the
            // cover is not hidden" (the reader's walk r3). No flight: the card stays at its
            // rest pose (invisible), the mini's fade below carries the slot's art, and the
            // springs still drive the panels. The skip rides the ambient's showing state,
            // so the glow's keep-alive across a track change holds it through the lookup
            // window; onMiss's drop restores the morph machinery.
        } else if (smooth > 0f && smallCover.getWidth() > 0 && liveCover.getWidth() > 0) {
            int destLeft = smallRow.getLeft() + smallCover.getLeft();
            int destTop = smallRow.getTop() + smallCover.getTop();
            float destScale = smallCover.getWidth() / (float) liveCover.getWidth();
            // Glass mode joins the carousel here (Phase 138): both machines draw their own
            // pause shrink inside their strip, so the view-level 0.92 would double-shrink.
            float pause = !(carouselLive || glassLive) && MediaController.getInstance().isMessagePaused() ? 0.92f : 1f;
            if (liveCover instanceof GlassCoverCarousel) {
                // The glass strip's card sits at the peek fraction inside the view (centred,
                // the pause shrink drawn inside the strip): the morph lands the CARD on the
                // small cover's slot, not the view — the destination scale divides the
                // card's size, the translation rides the card's own top-left corner, and the
                // pivot stays at that corner throughout (the centre-pivot cross the plain
                // machine needs for its pause shrink never applies here). Every frame is
                // continuous with the strip's rest look — the r6 "makes it the og size and
                // snaps" pop was the view-bounds morph jumping the card to full size.
                GlassCoverCarousel glass = (GlassCoverCarousel) liveCover;
                glass.cardRect(stageCardRect);
                float cardFraction = stageCardRect.width() / liveCover.getWidth();
                float destScaleGlass = destScale / cardFraction;
                float scale = 1f + (destScaleGlass - 1f) * f;
                glass.setPivotX(0f);
                glass.setPivotY(0f);
                glass.setScaleX(scale);
                glass.setScaleY(scale);
                // The translation rides in the view's PARENT space, where the card's screen
                // position is the view's own layout origin PLUS the card's offset inside the
                // view — landing the card on the slot means t = D − V − C·S (the plain
                // branch's (dest − liveCover.getLeft()) shape with the card term added); the
                // first cut dropped the −V and the mini landed by the layout origin down-right
                // of its slot (the reader's "broken mini").
                glass.setTranslationX(f * (destLeft - liveCover.getLeft() - stageCardRect.left * destScaleGlass));
                glass.setTranslationY(f * (destTop - liveCover.getTop() - stageCardRect.top * destScaleGlass));
                // The radius lives INSIDE the scaled view (the plain branch's rule below);
                // the card's own start value is the strip's rest radius — the cover radius
                // scaled by the card's stage fraction. setFlightRadius, not setRadius: the
                // per-frame compensation must not touch the machine's baseRadius — the
                // lentils' rest-radius source (the audit's double-compensation: through
                // setRadius their corners tightened the frame the flight started).
                float cardStageFraction = stageCardRect.width() / AndroidUtilities.displaySize.x;
                float visualRadius = coverRadius * cardStageFraction
                        + (dp(16) - coverRadius * cardStageFraction) * f;
                glass.setFlightRadius(Math.max(1, Math.round(visualRadius / scale)));
            } else {
                // Destination: the laid-out small cover's rect, read from the views — font
                // scale and rotation survive because nothing is derived. The scale must land
                // on the TOP LEFT corner (the card slot's edge) — View's default centre
                // pivot made the first cut shrink in place (the reader's report).
                // The cover path rides the panels' own smoothStep (the Phase 139 fix): the
                // eased driver clamps the modeSpring's overshoot, so the open's over-shrink
                // past the slot dies and the close's undershoot lands on the exact rest pose,
                // and the tail flattens onto the panels' rhythm instead of ending dead-still
                // on raw f. Glass rides raw f on purpose - its rest-rect card masks the tail
                // (the research).
                // Walk r1 (1.12.423): the pivot cross is GONE — the reader's "resize then
                // snap" on every morph of both non-glass machines was the cross itself (the
                // Phase 138 session's diagnosis): moving the centre→corner pivot while the
                // scale changes drifts the content diagonally through the cross's span, and
                // the reader sees it on every morph regardless of pause state. The pivot is
                // now pinned at the landing corner for the whole flight (the glass branch's
                // own rule). The paused Sweep's rest pose is a CENTRE-pivot shrink, which a
                // corner-pinned flight would otherwise jump off of — instead of the 138
                // prompt's two options (keep the cross = the drift stays; re-home the pause
                // shrink = the rest look changes), the translation compensates: the flight
                // starts from the rest pose's own corner term, so the RENDERED rect at
                // progress 0 equals the centre-pivot rest pose exactly (the Phase 107
                // first-frame continuity the cross existed for, kept by arithmetic instead
                // of a moving pivot) and the flight is the app's own rect lerp — a straight
                // line from the rest rect to the slot. pause = 1 (playing, and the Carousel
                // and Glass view levels) zeroes the offset, leaving the plain corner flight.
                liveCover.setPivotX(0f);
                liveCover.setPivotY(0f);
                float cornerOffsetX = liveCover.getWidth() / 2f * (1f - pause);
                float cornerOffsetY = liveCover.getHeight() / 2f * (1f - pause);
                float scale = pause + (destScale - pause) * smooth;
                liveCover.setScaleX(scale);
                liveCover.setScaleY(scale);
                liveCover.setTranslationX(cornerOffsetX
                        + (destLeft - liveCover.getLeft() - cornerOffsetX) * smooth);
                liveCover.setTranslationY(cornerOffsetY
                        + (destTop - liveCover.getTop() - cornerOffsetY) * smooth);
                // The radius lives INSIDE the scaled view: a 28 dp-set corner on a half-sized
                // view reads as ~14 dp — the first cut's absolute lerp made the travelling
                // cover read square against the rounded card it was landing on (the reader's
                // r3 report). The set value is compensated by the current scale so the VISUAL
                // radius rides 28→16 dp in the card's own terms, landing exactly on the
                // card's corner.
                float visualRadius = coverRadius * pause + (dp(16) - coverRadius * pause) * smooth;
                int radius = Math.max(1, Math.round(visualRadius / scale));
                if (liveCover instanceof CoverImage) {
                    ((CoverImage) liveCover).setRadius(radius);
                } else if (liveCover instanceof PlayerCoverCarousel) {
                    ((PlayerCoverCarousel) liveCover).setRadius(radius);
                }
            }
        } else if (smooth <= 0f) {
            // Cover mode: the pose returns to the plain pause state (updatePlayState owns the
            // animation around it; the radius belongs to the look) — and the pivot back to
            // the centre, the pause shrink's own.
            // The same glass-mode gate as above - the strip draws its own pause shrink.
            float pause = !(carouselLive || glassLive) && MediaController.getInstance().isMessagePaused() ? 0.92f : 1f;
            liveCover.setPivotX(liveCover.getWidth() / 2f);
            liveCover.setPivotY(liveCover.getHeight() / 2f);
            liveCover.setScaleX(pause);
            liveCover.setScaleY(pause);
            liveCover.setTranslationX(0f);
            liveCover.setTranslationY(0f);
            if (liveCover instanceof CoverImage) {
                ((CoverImage) liveCover).setRadius(coverRadius);
            } else if (liveCover instanceof PlayerCoverCarousel) {
                ((PlayerCoverCarousel) liveCover).setRadius(coverRadius);
            } else if (liveCover instanceof GlassCoverCarousel) {
                ((GlassCoverCarousel) liveCover).setRadius(coverRadius);
            }
        }
        // The cover stays put at every progress — landed on the slot it simply IS the card's
        // art (the small card's own cover sits identical underneath, hidden).
        // §O: the card's alpha is reveal-owned while the canvas hides it (the tap fade's 0)
        // or the latch parks it (the swipe's re-entry) — a pose writer restoring 1f here
        // pops the hidden card back over the still-showing canvas and re-shows a parked
        // card's previous art (§N's lesson 3; the walk r6 pop-back). The restore goes
        // through dropCoverReveal. The glass card is unaffected either way — its alpha
        // lives inside the machine.
        if (!(coverRevealed && coverField != null && coverField.isAmbientShowing())
                && !pendingReveal && liveCover.getAlpha() != 1f) {
            liveCover.setAlpha(1f);
        }
        if (liveCover.getVisibility() != View.VISIBLE) {
            liveCover.setVisibility(View.VISIBLE);
        }
        float playerAlpha = Math.max(0f, 1f - f * 1.6f);
        if (titleRow.getAlpha() != playerAlpha) {
            titleRow.setAlpha(playerAlpha);
        }
        titleRow.setVisibility(f >= 1f ? View.INVISIBLE : View.VISIBLE);
        float lyricsAlpha = Math.max(0f, Math.min(1f, lyricsAlphaSpring.value));
        setPanel(lyricsPanel, lyricsAlpha * smooth, dp(16) * (1f - lyricsAlpha));
        float queueAlpha = Math.max(0f, Math.min(1f, queueAlphaSpring.value));
        setPanel(queuePanel, queueAlpha * smooth, dp(16) * (1f - queueAlpha));
        // The hoisted card fades with the mode, not either panel's spring: a lyrics↔queue
        // flip keeps it pinned exactly like the app's thumb beside the title — no slide,
        // which read as the header block rising before the morph (the reader's r2 report).
        if (smallRow.getAlpha() != smooth) {
            smallRow.setAlpha(smooth);
        }
        smallRow.setVisibility(smooth <= 0f ? View.INVISIBLE : View.VISIBLE);
        // The card's own cover never shows: the travelling big cover lands ON its slot and
        // stays as the art there — the small cover peeking out from under it mid-morph (with
        // the round corners the big one only grows into) read as a hollow double image (the
        // reader's r3 report). The open morph re-shows it while it is the flight target.
        // §O build C: with the canvas's reveal held, the travelling card is INVISIBLE — the
        // morph has no visible subject — so the mini cover fades in as the slot's art
        // instead of the flight (the reader's walk r2 call). The reveal's drop rolls this
        // back through dropCoverReveal.
        if (coverRevealed && coverField != null && coverField.isAmbientShowing()
                && smooth > 0f) {
            if (smallCover.getVisibility() != View.VISIBLE) {
                // §007: flush the crossfade that was armed while the mini was invisible —
                // its old layer is the previous song's art, and the re-show would replay it
                // (the reader's "briefly shows the first song's cover which does a quick
                // fade into the new song cover"). The re-run crossfades from the receiver's
                // own current bitmap, which draws identically to no fade.
                // TEMP §007 probe (stripped at green).
                smallCover.rearmTransition();
                smallCover.setAlpha(0f);
                smallCover.setVisibility(View.VISIBLE);
                smallCover.animate().alpha(1f).setDuration(450)
                        .setInterpolator(EMPHASIZED).start();
            }
        } else if (smallCover.getVisibility() != View.INVISIBLE) {
            // §007: the mini yields only when the card actually covers it — a mid-fade
            // card (the switch restore's fade-in, the auto-hide's fade-out) lets the mini's
            // own crossfade finish underneath, so a switch is one fade, not a cut plus a
            // stale replay.
            boolean cardOpaque = glassLive && glassCarousel != null
                    ? glassCarousel.getCardAlpha() > 0.95f
                    : cover.getAlpha() > 0.95f;
            if (cardOpaque) {
                smallCover.setVisibility(View.INVISIBLE);
            }
        }
        // The keyboard's chrome (the app's :2840-2852): the mode buttons, the seek bar, the
        // times and the transport fade out while the queue search holds the focus and return
        // when it clears — the app's gated list, translation untouched.
        float chrome = Math.max(0f, Math.min(1f, chromeSpring.value));
        int chromeVisibility = chrome < 0.01f ? View.INVISIBLE : View.VISIBLE;
        if (group.getAlpha() != chrome) {
            group.setAlpha(chrome);
        }
        if (group.getVisibility() != chromeVisibility) {
            group.setVisibility(chromeVisibility);
        }
        if (seekBar.getAlpha() != chrome) {
            seekBar.setAlpha(chrome);
        }
        if (seekBar.getVisibility() != chromeVisibility) {
            seekBar.setVisibility(chromeVisibility);
        }
        if (timeRow.getAlpha() != chrome) {
            timeRow.setAlpha(chrome);
        }
        if (timeRow.getVisibility() != chromeVisibility) {
            timeRow.setVisibility(chromeVisibility);
        }
        if (controls.getAlpha() != chrome) {
            controls.setAlpha(chrome);
        }
        if (controls.getVisibility() != chromeVisibility) {
            controls.setVisibility(chromeVisibility);
        }
        updateBackgroundStyleAlpha();
        // §BA: the dock's write is this pass's LAST word on the chrome's alpha and
        // visibility — every applyStageVisuals caller (the frame loop, a layout pass, a
        // snap) ends with the dock re-asserted, so no consumer can restore it behind the
        // pass's back (the walk r4's reappearance lived in exactly that ordering).
        applyImmersive();
    }

    /** The app's setPanel (:2870-2879): alpha + 16 dp slide, INVISIBLE under 1%. */
    private static void setPanel(View panel, float alpha, float translationY) {
        alpha = Math.max(0f, Math.min(1f, alpha));
        if (panel.getVisibility() == View.GONE && alpha > 0f) {
            panel.setVisibility(View.INVISIBLE);
        }
        if (panel.getAlpha() != alpha) {
            panel.setAlpha(alpha);
        }
        if (panel.getTranslationY() != translationY) {
            panel.setTranslationY(translationY);
        }
        int visibility = alpha < 0.01f ? View.INVISIBLE : View.VISIBLE;
        if (panel.getVisibility() != visibility) {
            panel.setVisibility(visibility);
        }
    }

    /**
     * Enters or leaves the landscape page; the layout passes call this when the shape test flips,
     * before anything is measured. The bottom row and the small song card have no place there and
     * the dock carries title and artist; the header's centre is gone but its two buttons float at
     * the top of the page — nothing reserves height for them, so the cover keeps the app's
     * {@code 50cqh - cover*.625} top and the lyrics column keeps its full height (the reader's
     * "without moving everything down"). The lyrics page shows over the player side while
     * {@code stageMode} keeps its portrait value, so turning back restores whatever the reader
     * had with no new lookup.
     */
    /** §BH (F7): the window's inset-free re-assertion — the show() escape, callable per flip.
     * A configuration change can reset the window's cutout/insets handling, and the reader's
     * notch-side wedge moved with the orientation (sometimes left, sometimes right): the sheet
     * fitting insets again after a rotation is exactly that shape. Our root is not the window's
     * view and neither is its immediate parent — the sheet sits several frames deep, and only
     * one of them carries the window's LayoutParams; walk up to it (the same escape
     * PhotoViewer's window uses). */
    private void applyInsetFreeWindow() {
        try {
            View winView = null;
            View w = root;
            while (w != null) {
                if (w.getLayoutParams() instanceof WindowManager.LayoutParams) {
                    winView = w;
                    break;
                }
                ViewParent p = w.getParent();
                w = p instanceof View ? (View) p : null;
            }
            if (winView != null) {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) winView.getLayoutParams();
                if (Build.VERSION.SDK_INT >= 28) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    lp.setFitInsetsTypes(0);
                }
                lp.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
                WindowManager wm = (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) {
                    wm.updateViewLayout(winView, lp);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * §BH (F7): the host's own recipe (MusicPlayerSheet.getLeftInset/getRightInset, the
     * 13.2.2 source :2149-2156) — on a phone the sheet NEVER shrinks to the framework's
     * side insets. The container lays it at the window's full width, so the background
     * layers reach both cutout edges, and only the CONTENT pads by the safe values (the
     * landscape page's own sideInsets/sideInsetsRight, which read the cutout and the nav
     * bar straight off the root insets).
     *
     * <p>Until now full-bleed rested on the window escape alone (applyInsetFreeWindow,
     * re-asserted after every flip). Whenever the host re-fitted the window's insets — a
     * rotation's own re-evaluation landing past the 240 ms re-assert — the base getters
     * answered the cutout side again and the sheet sat a band narrow: the reader's left/right
     * wedges, "sometimes", moving with the notch side. The override takes the timing out of
     * it. A tablet keeps the base values, as the host's tablet sheet does; on a phone in
     * portrait the base answers 0 anyway, so nothing changes there.
     */
    @Override
    public int getLeftInset() {
        return AndroidUtilities.isTablet() ? super.getLeftInset() : 0;
    }

    @Override
    public int getRightInset() {
        return AndroidUtilities.isTablet() ? super.getRightInset() : 0;
    }

    /**
     * §BH: the look flip's guard — a rotation is no stage morph. The page re-lays whole
     * (the entry seed's own rule, decision 11), so a held or running stage flip dies on
     * entry, and nothing arms inside the flip itself ({@link #lookFlipping}: the seat's
     * arm and the stage's end read it — the seat inside this call once captured the
     * PORTRAIT rects, and the dock blinked out and flew up from below the screen edge).
     */
    private void setLandscape(boolean value) {
        // TEMP §BH probe (stripped at green): the flip's window and its total (report B1).
        AndroidUtilities.cancelRunOnUIThread(bhFlipWindowEnd);
        bhFlipWindow = true;
        BH_FLIP_WINDOW = true;
        bhMeasures = 0;
        bhLayouts = 0;
        bhStageFrames = 0;
        bhStageTotal = 0;
        bhStageMax = 0;
        AndroidUtilities.runOnUIThread(bhFlipWindowEnd, 3000);
        long bhS = SystemClock.elapsedRealtime();
        lookFlipping = true;
        cancelFlipMorph();
        try {
            setLandscapeLook(value);
            LyricsLog.debug("BH", "TEMP flip setLandscape " + value + " total "
                    + (SystemClock.elapsedRealtime() - bhS) + " ms");
        } finally {
            lookFlipping = false;
        }
    }

    private void setLandscapeLook(boolean value) {
        // TEMP §BH probe (stripped at green): the flip's entry state.
        LyricsLog.debug("BH", "TEMP setLandscape value=" + value
                + " canvasUrl=" + (canvasUrl != null) + " coverRevealed=" + coverRevealed
                + " stageUp=" + landscapeStageUp);
        if (value) {
            // TEMP §BH probe (stripped at green): the rotate-in's CARRIED portrait-dock pose,
            // read before the entry's re-seed below — the "progressbar disappears on
            // landscape" lead. A docked portrait leaves the bar and the times translated by
            // the dock's span (seekTY/timeTY) and the times at alpha 0, INVISIBLE (timeA 0.0,
            // timeV 4).
            LyricsLog.debug("BH", "TEMP rotate-in pose immersive=" + immersive
                    + " spring=" + immersiveSpring.value
                    + " seekTY=" + seekBar.getTranslationY() + " timeTY=" + timeRow.getTranslationY()
                    + " titleTY=" + titleRow.getTranslationY()
                    + " seekA=" + seekBar.getAlpha() + " seekV=" + seekBar.getVisibility()
                    + " timeA=" + timeRow.getAlpha() + " timeV=" + timeRow.getVisibility()
                    + " chrome=" + chromeSpring.value + " lived=" + livedPortrait);
        }
        // §BH (F7): the rotation can reset the window's cutout/insets handling — re-assert
        // the inset-free window after the flip, twice (once now, once past the host's own
        // re-evaluation; the popup retry's shape).
        root.post(this::applyInsetFreeWindow);
        root.postDelayed(this::applyInsetFreeWindow, 240);
        landscapeLook = value;
        // §BD: the stage mode rides the look BEFORE any re-seat — bindStream's applyMode
        // must see the stage flag, or a portrait mode pass (a lyrics-page seat would run
        // the video-GONE fade) parks the video the stage needs.
        backdrop.setLandscapeStage(value);
        // §BD: the §O.1 hard reset is GONE — the stage state carries across the rotation
        // (decision 11: the hidden state survives the flip and re-applies at the new
        // layout, no cover flash while the canvas plays). The canvas consumers re-seat
        // through their un-gated paths below; the coverRevealed flag rides as the portrait
        // machine's own state and the stage's first frame owns the landscape hidden state.
        if (value) {
            if (canvasUrl != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // §BD's entry seed: with a canvas playing, the hidden state applies at
                // once — the card makes way the moment the look flips (no animation,
                // decision 11) and the stage shows from its first frame (the same-URL
                // re-seat's instant snap). A canvas that lands while already landscape
                // plays the 450/900 crossfade instead (decision 1, decision 6: the card
                // waits for the actual frame).
                if (!coverRevealed) {
                    coverRevealed = true;
                    hiddenAtTransition = -1;
                    hiddenByAutoHide = false;
                    hiddenByCanvasCarry = true;
                }
                seatCanvas(canvasUrl);
            } else {
                attachCanvasAmbient();
                attachCanvasBackdrop(true);
            }
            if (canvasStream == null && coverRevealed) {
                // Nothing to seat (a miss, a failed acquire): the hidden state has nothing
                // to hold it — the card returns (the §N broken-fallback guard).
                dropCoverReveal();
            }
            if (coverControls != null) {
                // §BD walk r1: the veil follows the card's visibility across the flip — a
                // carried hidden state (the lookup still in flight) must not paint the
                // veil over an invisible card.
                coverControls.setCardHidden(coverRevealed);
            }
        } else {
            endLandscapeStage();
            applyCanvasAmbient();
            if (canvasStream != null) {
                // §BH (F8b of the plan): the landscape→portrait flip zeroed the stage's alpha
                // and the seat's one-shot first-frame callback was already consumed — the
                // portrait video sat dark until the next bind recreated it (the reader's
                // "on rotate it didn't"; the stageOff probe caught videoShowing=true at the
                // flip). A same-stream rebind recreates the TextureView, so the held frame
                // lands through a fresh callback and the portrait fade runs.
                backdrop.bindStream(canvasStream);
            }
            // TEMP §BH probe (stripped at green): the rotate-back's state — the exit-flip
            // death's inputs.
            LyricsLog.debug("BH", "TEMP rotate-back canvasUrl=" + (canvasUrl != null)
                    + " stream=" + (canvasStream != null) + " immersive=" + immersiveSpring.value
                    + " controlsVis=" + controls.getVisibility());
        }
        // The phase's portrait-only glass scope: the landscape look keeps today's flat
        // buttons (its controls sit over the cover, which the backdrop does not hold).
        GlassBackdrop.landscapeLook = value;
        // The landscape dock's duration label overlaps the bar's drag box (the reader's r19
        // walk: a drag starting on the bar's right section flipped the duration format
        // instead — the clickable label sits frontmost over the bar there). The label yields
        // in landscape: the listener swaps for null AND the clickable flag clears — setting
        // a listener makes a view permanently clickable, and a null listener alone left the
        // flag eating the touches (the r20 build's "still non-interactable"). The r22
        // tap-vs-drag forwarder rode on this and the reader called it worse — reverted; the
        // label is fully inert in landscape, the drag owns the area, and the format carries
        // from the portrait choice (the pref survives rotation).
        timeLeft.setOnClickListener(value ? null : timeClickListener);
        timeLeft.setClickable(!value);
        // The rotation colour fix (the r20 probe's verdict): the landscape pass applies the
        // app-parity onAccent content — dark on light-accent palettes — and nothing
        // re-applied on the rotate-back, so the dark landscape colours persisted into
        // portrait. The flip re-applies both ways; in portrait the plain-glass swap returns
        // the bright icon role.
        // §BH R2 (the reader: "Changed songs from canvas to canvas on landscape, went back to
        // portrait and the buttons' tint were still there"): the flip re-inked the CONTENT
        // colours alone — the play glyph and the trio. Every other tint surface (Row A's
        // active tint, the heart, the toggles' dots, the skips' capsule pair, the bar's fill)
        // resolves in applyTintColors from glassScreen, which this very flip changes, and
        // that pass had two callers a rotation never reaches: the palette pass (a new song)
        // and a FLIP of the canvas drop (the ambient stays up through a rotation). The look's
        // own values reached those surfaces only at the next song: a canvas→canvas change in
        // landscape inked the tonal capsules there (the landscape look keeps the pre-§AQ
        // pairs), and the rotate-back carried them into a portrait that reads the icon role
        // (the buttons' tint off, or the drop on). The flip runs the whole tint pass now,
        // with updateTintDropState's two companions: the fills' static drop flag — written
        // beside applyTintColors, which records lastTintDropActive, so the change detector
        // can never swallow a flip this method's own seat made — and the glass-holding
        // views' draws. The rotate-in direction rides the same formula the next palette
        // pass always ran: the dock bar reads the engine stop's icon role under the drop
        // with the stage up (§BD decision 10), and the accent on a stage-less landscape page.
        GlassFillDrawable.setTintDropActive(tintDropActive());
        applyTintColors();
        invalidateTintDraws();
        if (!value) {
            // Returning lands the fills on the last style's display lists; one invalidate
            // takes them back through the flat-or-glass branch with fresh state.
            root.postInvalidate();
            layout.invalidate();
        }
        // The carousel is portrait-only (the plan): entering the landscape page hands the
        // cover back to the plain machine and CoverControlsView, returning re-arms whichever
        // the setting says, art carried.
        // TEMP §BH probe (stripped at green): the machine swap's cost inside the flip (report B1).
        long bhApplyS = SystemClock.elapsedRealtime();
        applyCoverMachine();
        LyricsLog.debug("BH", "TEMP flip applyCoverMachine "
                + (SystemClock.elapsedRealtime() - bhApplyS) + " ms");
        // §BD decision 11: the hidden state carries across the look flip — the machine
        // swap's pose reset writes alpha 1, so the carried state re-applies to the live
        // machine (the card's alpha 0, the veil, the glass lentils stay out). The entry
        // seed arms the state before the swap; the exit keeps the stage's state into the
        // portrait canvas-hidden shape. The swap's old unconditional drop was the §O.1
        // hard reset's remnant — the reader's landscape→portrait report: the card popped
        // back over the still-blurred wash. §BH (F14's law at the carry): the hidden state
        // is the canvas's own — the swap re-applies it only when a canvas is actually up;
        // a carried hidden state whose canvas is gone must not blind the incoming machine
        // (the reader's empty slot: the glass cardAlpha 0.0 beside the plain cover's 1.0,
        // the self-heal catching it only at the next dropCoverReveal).
        if (hiddenCardOwnedByCanvas()) {
            View card = coverView();
            if (card != null) {
                card.animate().cancel();
                if (glassLive && glassCarousel != null) {
                    // The glass card's alpha lives in the machine (the toggle's note).
                    if (glassCardAnim != null) {
                        glassCardAnim.cancel();
                        glassCardAnim = null;
                    }
                    glassCarousel.setCardAlpha(0f);
                    glassCarousel.hideLentils();
                } else {
                    card.setAlpha(0f);
                }
            }
            if (coverControls != null) {
                // The veil belongs to the card — it follows the carried hidden state
                // (the r1 fix's shape; endLandscapeStage's hand-back is undone here).
                coverControls.setCardHidden(true);
                hiddenByCanvasCarry = true;
            }
            // §BD walk r5: the rotate-back must arm the portrait dwell — the landscape
            // entry never armed it (the gate reads false while landscape), so the dock
            // sat up forever after the flip (the reader's report). The arm self-gates:
            // canBeImmersive reads false while landscape, true again on the exit.
            armImmersiveIdle();
        } else {
            if (coverRevealed) {
                // §BH: the carried hidden state with no canvas — the state releases at
                // the swap (the §BD shape).
                coverRevealed = false;
                hiddenAtTransition = -1;
                hiddenByAutoHide = false;
                hiddenByCanvasCarry = false;
            }
            // §BH: the visible side's re-apply — the F14 law fixed the hidden side (a
            // carried hidden state whose canvas is gone must not blind the incoming
            // machine) but the visible side had no writer at all: the old note claimed
            // "the incoming machine's alpha is 1f already", and the swap's pose reset
            // touches the view, never the glass machine's cardAlpha. A §AS-hide-zeroed
            // glass card rode every landscape-scoped restore untouched (glassLive is
            // false in the landscape scope — the 23:57:53 repro's dumps all read
            // glassAlpha=-1.0) and came back to portrait at alpha 0 with the state
            // saying visible: the reader's cover gone after rotating from a canvasless
            // song. Both arrivals (the released state, and the already-visible one the
            // miss restored mid-landscape) write the visible side now; a running flight
            // is left to its landing, whose end action re-reads this state and lands at
            // the state's own alpha (the shared-animator law).
            LyricsLog.debug("BH", "TEMP carry visible glass="
                    + (glassLive && glassCarousel != null));
            if (coverControls != null) {
                // The veil follows the card (the r1 fix's shape) — the card is visible.
                coverControls.setCardHidden(false);
            }
            if (!coverAnimating) {
                View card = coverView();
                if (card != null) {
                    card.animate().cancel();
                    if (glassLive && glassCarousel != null) {
                        if (glassCardAnim != null) {
                            glassCardAnim.cancel();
                            glassCardAnim = null;
                        }
                        // §BH: the carry's visible side is a restore — the stale pin
                        // clears beside it (the other restore paths clear the same).
                        clearStaleHiddenDrawPin();
                        glassCarousel.setCardAlpha(1f);
                        glassCarousel.enterLentils();
                    } else {
                        card.setAlpha(1f);
                    }
                }
            }
        }
        group.setVisibility(value ? View.GONE : View.VISIBLE);
        smallRow.setVisibility(value ? View.GONE : View.VISIBLE);
        if (value && queuePanel != null) {
            // The queue is portrait-only (the plan): rotating while it is up takes the panel
            // off the screen entirely — left mounted it drew behind/over the landscape page
            // (the reader's r4 glitch). Rotating back restores it through the stage visuals.
            queuePanel.clearSearch();
            queuePanel.setVisibility(View.GONE);
        }
        // The dock carries the song text; the header row's centre would duplicate it. The
        // reader's arrangement (2026-11-01): no close on the landscape page at all — the swipe
        // and the back gesture dismiss — and the 3-dots alone, moved to the LEFT so the
        // lyric column's top-right stays clear and the margins read like the app's. Everything
        // opens from that one button; the landscape pass lays the header at the page's top.
        headerCenter.setVisibility(value ? View.GONE : View.VISIBLE);
        collapseButton.setVisibility(value ? View.GONE : View.VISIBLE);
        FrameLayout.LayoutParams moreLp = (FrameLayout.LayoutParams) moreButton.getLayoutParams();
        int moreGravity = (value ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL;
        if (moreLp.gravity != moreGravity) {
            moreLp.gravity = moreGravity;
            moreButton.setLayoutParams(moreLp);
        }
        // The app's dock look has no heart and no portrait transport row: the transport lives
        // inside the cover now (CoverControlsView). The heart's visibility defers to updateLike,
        // which reads the look — a direct write here would be overridden by the next bind, and
        // forcing VISIBLE on the way back would leave a stale heart for a no-forwards track.
        updateLike(true);
        controls.setVisibility(value ? View.GONE : View.VISIBLE);
        coverControls.setVisibility(value ? View.VISIBLE : View.GONE);
        // The dock's song text sits centred under the cover, the app's shape; the marquee views
        // need to be told, their draw path is left-anchored on its own. §BH: the alignment
        // law (the reader's call, 2026-11-28): LANDSCAPE is centred — the dock included —
        // and PORTRAIT is left-aligned. The arm and the end re-apply, since the seat can
        // land after this flip.
        titleView.setCentered(value);
        artistView.setCentered(value);
        artistView.setCentered(value);
        // The lyric column's top gap: the app's lyrics box runs the page's FULL height — its
        // Column padds start/end/bottom only and its top spacer is the top inset, which
        // landscape's 0 already is (MainActivity.kt:1219-1234) — so the landscape margin is 0
        // and all the internal spacing is the anchor model's (the first lines rest at 25cqh,
        // the sung line centres). The portrait's 26 returns on rotate-back.
        LinearLayout.LayoutParams lyricsLp = (LinearLayout.LayoutParams) lyricsView.getLayoutParams();
        int lyricsTopGap = value ? 0 : dp(26);
        if (lyricsLp.topMargin != lyricsTopGap) {
            lyricsLp.topMargin = lyricsTopGap;
            lyricsView.setLayoutParams(lyricsLp);
        }
        if (!value) {
            applyPortraitTextSizes();
            // The landscape overrides die with the look: the lyric face back to the width
            // formula, the bar back to its style's own heights, the radius back to 28 dp, and
            // the anchor back to the portrait Top scroll (Phase 109 — the centred 0.5 and its
            // lift stay the landscape look's own). The Top push runs after the face override
            // is cleared above, so the override can never feed the anchor's face.
            LyricsMeasure.setLandscapeFontPx(0f);
            lyricsView.setTopAnchored(true);
            seekBar.setLandscapeBarHeights(0f, 0f);
            setCoverRadius(dp(28));
            stopControlsIdle();
            coverControls.setShown(1f);
            controlsShown = 1f;
        } else {
            // Rotating in while paused: the cover may be carrying the portrait pause-shrink
            // (updatePlayState does not run on a rotate). The landscape cover has no
            // pause-scale — a scaled-down artwork under the controls' veil is what read as a
            // black slab (the audit's P9 composite).
            // §BH: the cancel rides the §BG-r3 law — a live flight's landing owns the shared
            // animator; only the scale reset stays unconditional here.
            if (!coverAnimating) {
                cover.animate().cancel();
            }
            cover.setScaleX(1f);
            cover.setScaleY(1f);
        }
        // §BH (F5): the pose snaps unconditionally — the stageAnimating gate skipped it
        // in the wedge (no stage frames running) and the flip left the pose frozen.
        snapStage();
        if (value) {
            // Landscape is not the portrait lyrics page: it shows BOTH sides at once - the left
            // column is the player (cover, timeline, dock), the right one the lyrics. The
            // portrait f=1 visuals would hide the player side, which there is the whole point of
            // the page; here every side simply stays put, fully drawn. §BD: with the stage
            // armed the card is already out of the way (the entry seed above) — the alpha
            // write agrees with the hidden state instead of popping it back. The pause
            // block above already cancelled the animator and reset the scale.
            cover.setAlpha(landscapeStageUp ? 0f : 1f);
            titleRow.setAlpha(1f);
            cover.setTranslationY(0f);
            // §BG: the slide's pose dies at the entry sync too — a rotate during the
            // arrival lands the card at its home rect either way.
            cover.setTranslationX(0f);
            titleRow.setTranslationY(0f);
            cover.setVisibility(View.VISIBLE);
            titleRow.setVisibility(View.VISIBLE);
            // §BH (report A): the dock's other two views re-seed with the title. The portrait
            // dock's applier (applyImmersive) is the ONLY writer of the bar's and the times'
            // translationY — it pushes them down by the dock's span and fades the times to
            // INVISIBLE — and both it and the stage pass return early once the look is
            // landscape, so nothing on the landscape page ever rewrote them. A rotate from a
            // DOCKED portrait (a canvas song, the cover hidden past the dwell) carried the
            // portrait span onto the landscape dock: the bar and the times sat below the
            // screen's bottom edge until a rotate-back re-ran the applier — the reader's
            // "sometimes the progressbar disappears on landscape" (reproduced on 1.12.664:
            // the title at its natural rect, both views gone from the view tree). Landscape
            // has no hidden state for either view — the dock is static, and the queue
            // search's chrome fade is portrait-only — so both re-seed to the page's
            // fully-drawn pose, the title's own three writes.
            seekBar.setTranslationY(0f);
            seekBar.setAlpha(1f);
            seekBar.setVisibility(View.VISIBLE);
            timeRow.setTranslationY(0f);
            timeRow.setAlpha(1f);
            timeRow.setVisibility(View.VISIBLE);
            lyricsPanel.setAlpha(1f);
            lyricsPanel.setTranslationY(0f);
            lyricsPanel.setVisibility(View.VISIBLE);
            updateBackgroundStyleAlpha();
            // The reader's call (2026-11-01): the controls do NOT show on a FRESH open — the
            // 45% veil over the artwork read as the black card coming back with every open.
            // They stay hidden until the first cover touch, whose dispatch DOWN calls
            // showControls and arms the idle timer from there. The app seeds its entry
            // shown: the recorded divergence. §BD walk r1: the dock is static (the reader's
            // revision — it sticks to the bottom-left whatever the controls do).
            stopControlsIdle();
            // §BH r2: the 644 carry read the portrait chrome AFTER the swap above had already
            // set it GONE (controls.setVisibility at the look block) and carried 0 through
            // EVERY flip — the lost progress bar survived its own fix (the reader's
            // rotate-from-canvas report: no bar, and nothing on the binds re-shows it). A
            // genuine rotate — the sheet lived a portrait measure — presents the dock, and
            // the seed is synchronous and COHERENT: the rows, the stage veil and the 3-dots
            // ride one state. A bare setShown(1f) alone would strand the stage side at its
            // idle while showControls short-circuits (controlsTarget true, shown 1 → the
            // animator never runs → the 3-dots INVISIBLE forever, the menu unreachable).
            // The docked canvas-portrait rotated from still had the bar up (the immersive
            // fades timeRow/controls/group, never the seek bar), so the show is
            // unconditional on a rotate; the veil gates itself (cardHidden, dockMode). The
            // show arms the idle like every show does (R1, inside the branch) — the dock
            // hides by itself again CONTROLS_IDLE_MS after the entry.
            LyricsLog.debug("BH", "TEMP dock seed lived=" + livedPortrait
                    + " stageUp=" + landscapeStageUp);
            if (livedPortrait) {
                controlsShown = 1f;
                controlsTarget = true;
                coverControls.setShown(1f);
                if (landscapeStageUp) {
                    backdrop.setStageControlsShown(1f);
                    moreButton.setAlpha(1f);
                    moreButton.setVisibility(View.VISIBLE);
                }
                // §BH R1 (the reader: "controls show when i switch to landsacape but they
                // dont hide auotmatically"): the seed shows the dock and, until this cut,
                // armed nothing — it stayed up until a cover touch. A port gap: the first
                // cut read the reference's entry seed (controlsVisible = true,
                // MainActivity.kt:872) and missed the effect beside it. Its idle timer runs
                // from the ENTRY, not from a touch — LaunchedEffect(hold, idleMs)
                // (:900-909) collects the touch counter's current value the moment the
                // effect starts, waits idleMs and hides — so a page nobody touches goes
                // dark 3 s after it appears. The same runnable a cover touch posts, posted
                // from the seed; stopControlsIdle above already cleared the old one. The
                // paused hold is the runnable's own rule (F11, the reader's pause report —
                // the reference's hold does not reach the landscape cover, MainActivity.kt
                // :879's !controlsOnCover; ours is the recorded reader call) and a resume
                // re-arms through updatePlayState. The fresh-open entry below stays hidden
                // and arms nothing.
                root.removeCallbacks(controlsIdle);
                root.postDelayed(controlsIdle, CONTROLS_IDLE_MS);
            } else {
                // The fresh landscape open: the hidden entry (the 2026-11-01 call).
                controlsShown = 0f;
                controlsTarget = false;
                coverControls.setShown(0f);
                if (landscapeStageUp) {
                    backdrop.setStageControlsShown(0f);
                    moreButton.setAlpha(0f);
                    moreButton.setVisibility(View.INVISIBLE);
                }
            }
        } else {
            applyStageVisuals();
            // §BH (F5): the chrome re-applies on the flip — the INVISIBLE writes hold
            // until some stage frame re-runs the appliers, and the wedge never runs one
            // (the reader's "gets stuck, can't even pause or play"). setImmersive(false,
            // false) snaps and applies even when the spring's target already matches
            // (the animated path returns early on a match); a legitimate live-canvas
            // dock re-arms through the dwell below — the arm self-gates on
            // canBeImmersive, so a wedge state (the ambient down) stays undocked.
            setImmersive(false, false);
            armImmersiveIdle();
        }
        setStatusBarHidden(value);
        if (value && current != null) {
            lyricsView.setPosition(lyricsPositionMs());
            lyricsView.setStaticProgress(untimedProgress());
            // A track the reader never loaded lyrics for still gets its document here - the
            // landscape page is the lyrics page; one that already has one does not refetch.
            if (!TextUtils.equals(lyricsKey, currentKey)) {
                loadLyrics();
            } else if (lastShownDocument == null && lyricsLookup == null) {
                // The key matches but nothing was ever shown for it: a delivery that landed
                // before the panel had a size, or a pass that died with the sheet. The
                // landscape page is the lyrics page — it re-asks rather than showing nothing
                // (the audit's Q4-C; the flip runs once per rotation and the delivery's key
                // guard dedupes).
                lyricsKey = null;
                loadLyrics();
            }
        }
    }

    private void setCoverRadius(int r) {
        if (coverRadius == r) {
            return;
        }
        coverRadius = r;
        cover.setRadius(r);
        coverCarousel.setRadius(r);
        glassCarousel.setRadius(r);
    }

    /** The live cover machine — the layout passes, the pause-shrink and the morph reads all
     *  route through this (Phase 116 Part B); landscape always answers the plain cover. */
    private View coverView() {
        return glassLive ? glassCarousel : carouselLive ? coverCarousel : cover;
    }

    /**
     * Re-arms the cover machines from the setting and the look (Phase 116 Part B). A flip
     * swaps the views in place: the carousel or the glass strip carries the current art
     * through its own bind (a PlayerArt mem-cache hit, no refetch, the palette untouched by
     * the swap), the plain cover re-binds through CoverImage's key dedupe — free when nothing
     * changed. A live machine opens at the right pause scale directly (its shrink lives
     * inside its draw, ours on the view). The gate tracks machine identity, not one live
     * flag: App and Glass are both live, and an App↔Glass flip must still rebind the machine
     * that just became visible.
     */
    void applyCoverMachine() {
        int coverAnim = PlayerConfig.getCoverAnimation();
        boolean carouselNow = coverAnim == PlayerConfig.COVER_ANIM_APP && !landscapeLook;
        boolean glassNow = coverAnim == PlayerConfig.COVER_ANIM_GLASS && !landscapeLook;
        if (coverCarousel == null || glassCarousel == null
                || (carouselNow == carouselLive && glassNow == glassLive)) {
            return;
        }
        // The flip re-seats the machine views (the pose reset writes alpha 1) — §BD
        // decision 11: the hidden state CARRIES across the look flip, so the swap no
        // longer drops the reveal; setLandscape's carry below re-applies it to the
        // incoming machine. The old unconditional drop was the §O.1 hard reset's
        // remnant — the reader's landscape→portrait report: the card popped back over
        // the still-blurred wash while the state said otherwise.
        carouselLive = carouselNow;
        glassLive = glassNow;
        cover.setVisibility(carouselNow || glassNow ? View.GONE : View.VISIBLE);
        coverCarousel.setVisibility(carouselNow ? View.VISIBLE : View.GONE);
        glassCarousel.setVisibility(glassNow ? View.VISIBLE : View.GONE);
        if (glassNow) {
            glassCarousel.setRadius(coverRadius);
            glassCarousel.setPlaying(!MediaController.getInstance().isMessagePaused(), false);
            // The touch gate rides the stage mode, not the swap: a machine swapped in on a
            // side page must refuse touches like the one it replaces (the r11 dead-area rule).
            glassCarousel.setTouchesEnabled(stageMode == PlayerConfig.STAGE_COVER);
            if (current != null) {
                int direction = pendingCoverDirection != 0 ? pendingCoverDirection : 1;
                pendingCoverDirection = 0;
                glassCarousel.setCover(current, false, direction);
            }
        } else if (carouselNow) {
            coverCarousel.setRadius(coverRadius);
            coverCarousel.setPlaying(!MediaController.getInstance().isMessagePaused(), false);
            if (current != null) {
                int direction = pendingCoverDirection != 0 ? pendingCoverDirection : 1;
                pendingCoverDirection = 0;
                coverCarousel.setCover(current, false, direction);
            }
        } else {
            if (current != null) {
                cover.setMessage(current);
            }
            float scale = !MediaController.getInstance().isMessagePaused() ? 1f : 0.92f;
            cover.setScaleX(scale);
            cover.setScaleY(scale);
        }
        // The stage visuals own the live view's alpha/translationY/visibility (the fresh
        // machine carries stale values) - re-apply the portrait state to whoever is live now.
        if (!landscapeLook) {
            applyStageVisuals();
        }
    }

    /**
     * The carousel's neighbour supply — the app's getNeighborMessage (MusicPlayerSheet.java
     * :1042-1061) re-derived on 12.x-proven fields: {@code MediaController.getNextTrackDirection()}
     * is 13.x-only, and its body is shuffle → -1, else
     * {@code (currentSavedMusicList == null) == playOrderReversed ? 1 : -1}. Shuffle answers
     * null exactly like the app's (the neighbour slot shows the placeholder during the drag).
     */
    private MessageObject getNeighborMessage(int direction) {
        return getNeighborMessageN(direction > 0 ? 1 : -1);
    }

    /**
     * The neighbour supply generalized to any step (Phase 138): the glass strip's far sliver
     * asks ±2 mid-drag, and the wrap folds through the modulo — byte-identical to the old
     * single-step branch pair for ±1 (next ∈ {−1, size} maps to the same answers), so the
     * carousel's behaviour is untouched. Shuffle answers null exactly as before.
     */
    private MessageObject getNeighborMessageN(int step) {
        if (SharedConfig.shuffleMusic) {
            return null;
        }
        MediaController mediaController = MediaController.getInstance();
        java.util.ArrayList<MessageObject> playlist = mediaController.getPlaylist();
        int size = playlist.size();
        int playingNum = mediaController.getPlayingMessageObjectNum();
        if (size < 2 || playingNum < 0 || playingNum >= size) {
            return null;
        }
        int order = (mediaController.currentSavedMusicList == null) == SharedConfig.playOrderReversed ? 1 : -1;
        int next = playingNum + step * order;
        next = ((next % size) + size) % size;
        return playlist.get(next);
    }

    /** The dock's text sizes for one base sp (StageMetadata through LandscapeMetrics), cached. */
    private float dockBaseSp = -1f;

    private void applyDockTextSizes(float baseSp) {
        if (baseSp == dockBaseSp) {
            return;
        }
        dockBaseSp = baseSp;
        // The landscape panel's expanded pair (LandscapeMetrics.kt:79-80, the header() block):
        // title = base × 2.25 on a 1.12 line, artists = base × 1.275 on a 1.317 line. The
        // ×1.5/×1.05 pair the first cut shipped is CompactHeaderMetrics' dockTitle/dockArtists
        // (:162-167) — the cover STAGE's caption dock, a different surface; the audit's P3(b)
        // found the misattribution.
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, baseSp * 2.25f);
        artistView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, baseSp * 1.275f);
        timeNow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, baseSp);
        timeLeft.setTextSize(TypedValue.COMPLEX_UNIT_DIP, baseSp);
    }

    private void applyPortraitTextSizes() {
        dockBaseSp = -1f;
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        artistView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        timeNow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        timeLeft.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
    }

    /**
     * Places the cover field for the stored style (Phase 132). Every stop keeps it page-wide
     * behind every child at index 0 — Fluid animates the warp, MD3/Amoled draw their static
     * fills (the field knows the stop and does the rest). One instance either way: its texture
     * build and its frame loop are too expensive to keep a second copy for. The old per-page
     * split (the field following the lyrics page in and out) retired with the scope, and the
     * first cut's System stop — no field, the sheet's own surface — died at walk r1: the
     * surface is palette-themed and drew exactly what MD3 draws.
     */
    private void applyBackgroundStyle() {
        if (coverField == null) {
            return;
        }
        lyricsView.setCoverFieldInBox(false);
        if (coverField.getParent() == null) {
            root.addView(coverField, 0, LayoutHelper.createFrame(-1, -1));
        }
        coverField.setPageWide(true);
        coverField.setBackgroundStyle(PlayerConfig.getBackgroundStyle());
        updateBackgroundStyleAlpha();
        reseedPaletteForStyle();
    }

    /**
     * The field always shows at full strength — there is no per-page fade, {@code
     * stageFraction}'s successor here is nothing (the recorded divergence, Phase 132). The
     * method stays because the chrome-fade and entry-settle paths re-enforce the visibility.
     */
    private void updateBackgroundStyleAlpha() {
        if (coverField == null) {
            return;
        }
        coverField.setAlpha(1f);
        coverField.setVisibility(View.VISIBLE);
    }

    /**
     * The palette's side. Amoled forces the dark derivation whatever the theme says (walk r1:
     * dark text on black read badly on the light theme), and Fluid joins it (walk r2): the
     * warp is a vivid colour field that light-theme text cannot sit on either. MD3 is the one
     * stop that follows the theme — its tone 10 dark / 98 light surface IS the theme's side,
     * so its text follows with it. The forcing never leaves the player: the mini and the
     * settings preview derive their own palettes from the theme and see none of this.
     */
    private boolean paletteDark() {
        if (PlayerConfig.getBackgroundStyle() == PlayerConfig.BACKGROUND_STYLE_MD3) {
            return dark;
        }
        return true;
    }

    /**
     * A style flip that moved the palette's side re-derives it: Amoled picked on a light theme
     * must land white text at once, not at the next bind. The bind block's shape (:1986-1991),
     * animated so the roles glide over the 450 ms.
     */
    private void reseedPaletteForStyle() {
        boolean want = paletteDark();
        if (colors == null || colors.dark == want) {
            return;
        }
        MessageObject mo = current;
        Integer seed = mo != null && PlayerConfig.isColorFromCover()
                ? PlayerArt.cachedSeed(mo) : null;
        if (seed != null) {
            animateColors(coverPalette(mo, seed, want), true);
        } else {
            animateColors(PlayerColors.fromSeed(fallbackSeed, want, false), true);
        }
    }

    private LyricsSource.LyricsQuery query(MessageObject mo) {
        String album = null;
        if (PlayerArt.isPlaying(mo)) {
            AudioInfo info = MediaController.getInstance().getAudioInfo();
            if (info != null) {
                album = info.getAlbum();
            }
        }
        return LyricsQueryBuilder.from(mo.getMusicAuthor(false), mo.getMusicTitle(false), album,
                (int) Math.round(mo.getDuration()));
    }

    /**
     * Drops the canvas lease and its consumer. The registry's deferred release keeps a
     * same-URL hand-over (a flip's re-seat) on the same player. The backdrop's video seat
     * (§AH) unbinds with the lease — its texture rides the stream; its visibility follows
     * through {@link #attachCanvasBackdrop}(false).
     */
    /** TEMP §BH (stripped at green): the caller chain in one short line — the full
     * getStackTraceString stacks flooded the Logs ring (~900 of the exported lines). */
    private static String bhStack() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder sb = new StringBuilder(96);
        for (int i = 2; i < Math.min(st.length, 7); i++) {
            if (sb.length() > 0) {
                sb.append('<');
            }
            String cn = st[i].getClassName();
            sb.append(cn.substring(cn.lastIndexOf('.') + 1));
            sb.append('.');
            sb.append(st[i].getMethodName());
        }
        return sb.toString();
    }

    private void dropCanvas() {
        // TEMP §BH probe (stripped at green): the wedge's drop-site — the chain names the caller.
        LyricsLog.debug("BH", "TEMP dropCanvas " + bhStack());
        if (coverField != null) {
            coverField.detachCanvasAmbient();
        }
        endLandscapeStage();
        releaseCanvasLease();
        attachCanvasBackdrop(true);
    }

    /**
     * §BD: the landscape stage ends — the dock returns under the cover, the 3-dots back to
     * always-visible, the docked rows' translations reset (nothing re-asserts them once
     * the per-frame pass gates off). The card's alpha hands back to the portrait machine's
     * own restore paths (the callers' dropCoverReveal, the bind's flight machinery).
     */
    private void endLandscapeStage() {
        if (!landscapeStageUp) {
            return;
        }
        // TEMP §BH probe (stripped at green): the dock revert — the "controls move back" event.
        LyricsLog.debug("BH", "TEMP endLandscapeStage " + bhStack());
        if (!lookFlipping) {
            // §BH: the flip's arm — BEFORE the state flips, so the held rects are the
            // stage's. (A look flip arms nothing: setLandscape cancelled the flip on entry.)
            beginFlipMorph(false);
        }
        landscapeStageUp = false;
        // §BG: the slide dies with the stage — the card comes home (the callers' restores
        // play the alpha) and the veil returns to its normal gate. §BH: the cancel rides
        // the §BG-r3 law — a live flight owns the shared animator and completes; cancelling
        // it from here killed its end action (the flag's only clear) and wedged the card
        // hidden through every later restore.
        if (!coverAnimating) {
            cover.animate().cancel();
            cover.setTranslationX(0f);
        }
        if (coverControls != null) {
            coverControls.setDockMode(false);
            coverControls.setCardHidden(false);
            coverControls.setVeilWithCard(false);
        }
        backdrop.setClickable(false);
        backdrop.setOnTouchListener(null);
        moreButton.setAlpha(1f);
        moreButton.setVisibility(View.VISIBLE);
        // The song text returns to its look's own alignment: centred under the cover while
        // landscape (§BH: the stage can end mid-look — the dropCanvas path — and the
        // landscape law keeps the centred text), left-anchored in portrait.
        titleView.setCentered(landscapeLook);
        artistView.setCentered(landscapeLook);
        layout.requestLayout();
        // §BH: the run is asked for here — not by the card's return, which a live flight
        // skips — and starts at the end of the layout pass that lays the cover's
        // arrangement, the frame the card's return starts in.
        requestFlipMorph();
    }

    /**
     * §BD: the stage span's touch handler — the cover's own drag machinery, narrowed to
     * the span: the lyrics column's empty areas keep their own gestures (a page-wide
     * swipe would hijack the lyric scroll). The drag runs with no visual while the card
     * is under the stage; the commit plays through {@code finishCoverDrag} whole — the
     * flight, the park latch and the bind all work on the card that returns for it.
     */
    private boolean onStageTouch(View v, MotionEvent e) {
        if (e.getX() > stageSpanRight) {
            return false;
        }
        return onCoverTouch(v, e);
    }

    /**
     * §BD: the landscape hidden state ends without a bind — the card fades back in over
     * the stage's own 450 exit (the miss's shape; the bind's changed branch runs the same
     * restore). A running flight keeps its own machinery: its park-and-reveal lands the
     * card on the now-false base, and a cancelled flight would strand coverAnimating.
     */
    private void restoreLandscapeCard() {
        coverRevealed = false;
        hiddenAtTransition = -1;
        hiddenByAutoHide = false;
        hiddenByCanvasCarry = false;
        if (coverControls != null) {
            coverControls.setCardHidden(false);
        }
        // §BH: the landscape restore ends the hidden state with no flight in glass-strip
        // reach — the stale pin clears beside the restore (it bites again after the
        // rotate-back, where the strip is the card once more).
        clearStaleHiddenDrawPin();
        if (!coverAnimating) {
            // §BG: a mid-slide card comes home first — the fade-back plays at the card's own
            // rect, never mid-slide. INSIDE the guard: a running flight's landing owns the
            // shared animator — cancelling it from the head killed its end action (the flag's
            // only clear, and the alpha-1 write-back re-read with it) and wedged the card
            // hidden through every later bind (the reader's committed-swipe repro: the latch
            // fired 1 ms before the bind, the head cancelled the landing, the skip then
            // blocked every restore until the plugin reloaded).
            cover.animate().cancel();
            cover.setTranslationX(0f);
            cover.animate().alpha(1f).setDuration(450).setInterpolator(EMPHASIZED)
                    .withStartAction(this::startVeilPump).start();
        }
        // coverAnimating stays true under a live flight: the landing's end action clears it
        // and re-reads this method's coverRevealed=false for its final alpha (the §BD walk
        // r3 shape — the designed net, and now the load-bearing one again).
    }

    /**
     * One view's rect through the stage flip's morph (§BH): {@code held} is what the
     * layout sites lay while the flip holds — the run mutates it to the lerped rect per
     * frame, so a layout pass mid-morph lands the current frame's rect instead of snapping
     * to the target (the §BI walk r1 stutter); {@code start} is the capture the run lerps
     * from; {@code natural} the target the layout sites record.
     */
    private final class FlipRect {
        private final Rect held = new Rect();
        private final Rect start = new Rect();
        private final Rect natural = new Rect();
        private final Rect lerp = new Rect();
        /** A layout pass has recorded the natural rect since the arm. */
        private boolean naturalKnown;

        private void arm(View v) {
            held.set(v.getLeft(), v.getTop(), v.getRight(), v.getBottom());
            natural.set(held);
            naturalKnown = false;
        }

        private void begin() {
            start.set(held);
        }

        private boolean atStart() {
            return natural.equals(held);
        }

        /** One run frame: the held rect becomes the lerped one and the view is laid there. */
        private void step(View v, float t) {
            lerp.set(
                    start.left + Math.round((natural.left - start.left) * t),
                    start.top + Math.round((natural.top - start.top) * t),
                    start.right + Math.round((natural.right - start.right) * t),
                    start.bottom + Math.round((natural.bottom - start.bottom) * t));
            held.set(lerp);
            // §007: the row's internals ride the lerped dims — the same rule
            // layoutThroughFlip applies per pass. Without this the run laid the frame per
            // frame but the content inside (the bar's wave span, the times' weight split,
            // the title's text layout) kept the arm-era measure for the whole 450 ms and
            // snapped to the natural measure at settleFlip — the reader's "the prog bar
            // gets bigger first and then transforms" (the layout probes pinned it: the
            // rects were exact every frame, the glitch was the content's frozen measure).
            // The controls' box is laid only — its internals follow its bounds by design
            // (the layoutThroughFlip note).
            if (v != coverControls) {
                v.measure(View.MeasureSpec.makeMeasureSpec(held.width(), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(held.height(), View.MeasureSpec.EXACTLY));
            }
            v.layout(held.left, held.top, held.right, held.bottom);
        }
    }

    /**
     * §BH: the flip's arm — called BEFORE the state flips (the laid rects are the ones to
     * leave from). A flip mid-morph re-arms from the lerped rects: the motion retargets.
     * {@code awaitsFirstFrame} picks the backstop — true for the canvasless→canvas arm
     * (the seat), false for the canvas→canvasless one (the stage's end); see the
     * {@link #FLIP_MORPH_FRAME_MS} note. Nothing laid, nothing held.
     */
    private void beginFlipMorph(boolean awaitsFirstFrame) {
        if (coverControls == null || coverControls.getWidth() <= 0 || titleRow.getWidth() <= 0) {
            return;
        }
        if (flipMorphAnim != null) {
            flipMorphAnim.cancel();
            flipMorphAnim = null;
        }
        flipTitle.arm(titleRow);
        flipSeek.arm(seekBar);
        flipTime.arm(timeRow);
        flipControls.arm(coverControls);
        flipMorphHold = true;
        flipMorphRunWanted = false;
        // The display-gate insurance: a stage whose first frame never arrives would hold
        // everything at the old arrangement over a dead stage forever — the run fires anyway.
        flipMorphArmedAt = SystemClock.elapsedRealtime();
        if (flipMorphBackstop != null) {
            root.removeCallbacks(flipMorphBackstop);
        }
        flipMorphBackstop = () -> {
            flipMorphBackstop = null;
            if (!flipMorphHold) {
                return;
            }
            LyricsLog.warn("canvas", "the stage flip morph was released by its backstop (abnormal): held "
                    + (SystemClock.elapsedRealtime() - flipMorphArmedAt) + " ms, run requested="
                    + flipMorphRunWanted);
            flipMorphRunWanted = true;
            if (flipNaturalKnown()) {
                startFlipMorph();
            } else {
                // The new arrangement was never laid — the hold ends here; the pass laid
                // below lands it.
                flipMorphHold = false;
                flipMorphRunWanted = false;
                layout.requestLayout();
            }
        };
        root.postDelayed(flipMorphBackstop,
                awaitsFirstFrame ? FLIP_MORPH_FRAME_MS : FLIP_MORPH_RESTORE_MS);
        // TEMP §BH probe (stripped at green): the flip's arm — the dock's rects and the box's.
        LyricsLog.debug("BH", "TEMP flip morph armed title=" + flipTitle.held.toShortString()
                + " seek=" + flipSeek.held.toShortString() + " time=" + flipTime.held.toShortString()
                + " controls=" + flipControls.held.toShortString() + " awaitFrame=" + awaitsFirstFrame);
    }

    /** A look flip (a rotation) is no morph: the page re-lays whole, so a held or running
     *  flip dies here and the new look's layout lays the views. */
    private void cancelFlipMorph() {
        if (flipMorphBackstop != null) {
            root.removeCallbacks(flipMorphBackstop);
            flipMorphBackstop = null;
        }
        if (flipMorphAnim != null) {
            flipMorphAnim.cancel();
            flipMorphAnim = null;
        }
        flipMorphHold = false;
        flipMorphRunWanted = false;
    }

    /**
     * The run's request — from the card's own animation (its exit at the stage's first
     * frame; its return, asked for by the stage's end) or the backstop. The run waits for
     * the layout pass that records the new arrangement: at the stage's end the arm and
     * the card's return share one frame, and a frame runs its animation callbacks BEFORE
     * its layout pass — a run started there would read the natural rects unset and
     * release the hold as a no-op, and the arrangement would land as a jump.
     */
    private void requestFlipMorph() {
        if (!flipMorphHold) {
            return;
        }
        flipMorphRunWanted = true;
        startFlipMorphIfReady();
    }

    private boolean flipNaturalKnown() {
        return flipTitle.naturalKnown && flipSeek.naturalKnown && flipTime.naturalKnown
                && flipControls.naturalKnown;
    }

    /** Called at the end of every landscape layout pass: the pass that completes the new
     *  arrangement starts a requested run. */
    private void startFlipMorphIfReady() {
        if (!flipMorphRunWanted || !flipMorphHold || flipMorphAnim != null || !flipNaturalKnown()) {
            return;
        }
        startFlipMorph();
    }

    /**
     * The run: everything glides from its held rect to its natural one on the card's own
     * clock. The hold STAYS active through it and clears at t=1, the views settling on
     * their natural rects measured there (the hold measures them at the held size). A
     * flip with nowhere to go (every natural rect equals its held one) releases the hold.
     */
    private void startFlipMorph() {
        if (flipMorphBackstop != null) {
            root.removeCallbacks(flipMorphBackstop);
            flipMorphBackstop = null;
        }
        flipMorphRunWanted = false;
        if (!flipMorphHold) {
            return;
        }
        flipTitle.begin();
        flipSeek.begin();
        flipTime.begin();
        flipControls.begin();
        // TEMP §BH probe (stripped at green): the run's targets.
        LyricsLog.debug("BH", "TEMP flip morph run title=" + flipTitle.natural.toShortString()
                + " seek=" + flipSeek.natural.toShortString() + " time=" + flipTime.natural.toShortString()
                + " controls=" + flipControls.natural.toShortString());
        if (flipTitle.atStart() && flipSeek.atStart() && flipTime.atStart()
                && flipControls.atStart()) {
            flipMorphHold = false;
            return;
        }
        flipMorphAnim = ValueAnimator.ofFloat(0f, 1f);
        flipMorphAnim.setDuration(FLIP_MORPH_MS);
        flipMorphAnim.setInterpolator(EMPHASIZED);
        flipMorphAnim.addUpdateListener(animation -> {
            float t = (float) animation.getAnimatedValue();
            flipTitle.step(titleRow, t);
            flipSeek.step(seekBar, t);
            flipTime.step(timeRow, t);
            flipControls.step(coverControls, t);
            if (t >= 1f) {
                flipMorphHold = false;
                flipMorphAnim = null;
                settleFlip(flipTitle, titleRow);
                settleFlip(flipSeek, seekBar);
                settleFlip(flipTime, timeRow);
            }
        });
        flipMorphAnim.start();
    }

    /** The view measured and laid at its natural rect. The hold measures the dock's views
     *  at their HELD size (a row laid out from the new arrangement's measure inside the
     *  old rect drew the right-hand time past the rect's edge), so the run's end restores
     *  the natural measure. */
    private static void settleFlip(FlipRect flip, View v) {
        Rect n = flip.natural;
        v.measure(View.MeasureSpec.makeMeasureSpec(n.width(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(n.height(), View.MeasureSpec.EXACTLY));
        v.layout(n.left, n.top, n.right, n.bottom);
    }

    /** The controls' box layout through the flip's hold (§BI: the box was the hold's first
     *  tenant — the dock mode's flip could not jump it while the card's animation ran). */
    private void layoutControls(int l, int t, int r, int b) {
        layoutThroughFlip(flipControls, coverControls, l, t, r, b);
    }

    /**
     * One view's layout through the flip's hold — the layout sites' single entry. A held
     *  flip lays the held rect and records the natural one; the dock's rows are also
     *  MEASURED at the held rect: the pass measures everything at the new arrangement
     *  first, and a row laid out from that measure inside the old rect drew its right-hand
     *  time past the rect's edge (the time row's two weight children take half the MEASURED
     *  width each). The controls' box is laid only — its internals follow its bounds by
     *  design (§BI: they ride the lerped dims). Otherwise the natural rect itself.
     */
    private void layoutThroughFlip(FlipRect flip, View v, int l, int t, int r, int b) {
        if (flipMorphHold) {
            flip.natural.set(l, t, r, b);
            flip.naturalKnown = true;
            if (v != coverControls) {
                v.measure(View.MeasureSpec.makeMeasureSpec(flip.held.width(), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(flip.held.height(), View.MeasureSpec.EXACTLY));
            }
            v.layout(flip.held.left, flip.held.top, flip.held.right, flip.held.bottom);
        } else {
            v.layout(l, t, r, b);
        }
    }

    /**
     * §BD: the stage's first frame under the landscape look — the card makes way (the 450
     * ms EMPHASIZED fade; a no-op from the entry's seeded 0) and the hidden state takes
     * over. The stage's own 900 reveal (or a re-seat's instant snap) runs in the backdrop;
     * a mid-flight arrival skips the write — the flight's own park-and-reveal machinery
     * lands the card at the (now hidden) base, and a cancelled flight would strand its
     * coverAnimating flag.
     */
    private void onStageFirstFrame() {
        if (!landscapeLook || !landscapeStageUp) {
            // TEMP §BH probe (stripped at green): the card-exit gate's early return — the card
            // parked over a stage that may be showing beneath it.
            LyricsLog.debug("BH", "TEMP onStageFirstFrame skipped look=" + landscapeLook
                    + " up=" + landscapeStageUp);
            return;
        }
        LyricsLog.debug("BH", "TEMP onStageFirstFrame ran");
        coverRevealed = true;
        hiddenAtTransition = -1;
        hiddenByAutoHide = false;
        hiddenByCanvasCarry = true;
        if (!coverAnimating) {
            // §BG: the card's exit is the reference's slide-out shape — the swap's out-phase
            // (alpha and translationX on ONE clock; the reference's stage fades as one layer,
            // so nothing pops ahead of anything). The card slides LEFT to where the docked
            // canvas controls are centred (the floating controls' laid centre — the docked
            // bar's centre X, Row A's queue pill rides it) and fades on the way; the veil
            // rides the card's pose the whole way down (veilWithCard), so card and veil go
            // as one object. The reference's own stage hide is a pure 900 fade (STAGE_FADE_MS
            // StageEaseOut) — the slide-to-the-dock shape is the reader's spec (2026-11-27);
            // the clock stays the sheet's 450 EMPHASIZED the other card fades ride. The
            // docked-controls centre comes off the laid views: if the dock's layout pass has
            // not landed yet the drift reads 0 and the exit degrades to today's fade.
            float cardCx = cover.getLeft() + cover.getWidth() / 2f;
            float dockCx = cardCx;
            if (coverControls != null) {
                // The drift reads the DOCKED centre — the natural rect the hold is keeping
                // from landing. The held rect reads as the cover's own centre, and the
                // exit degraded to a pure fade (the reader's "the cover moving animation is
                // not happening so controls morph straight from where the cover fades out",
                // the §BI walk r1).
                dockCx = flipMorphHold
                        ? flipControls.natural.centerX()
                        : coverControls.getLeft() + coverControls.getWidth() / 2f;
            }
            float drift = Math.min(0f, dockCx - cardCx);
            cover.animate().alpha(0f).translationX(drift)
                    .setDuration(450).setInterpolator(EMPHASIZED)
                    .withStartAction(this::startVeilPump)
                    .withEndAction(() -> {
                        // Home again under the stage (the un-hides' restores read this rect);
                        // the veil's gate takes over from the card's own alpha.
                        cover.setTranslationX(0f);
                        if (coverControls != null) {
                            coverControls.setCardHidden(true);
                        }
                    }).start();
        } else {
            // §BD walk r1: the veil belongs to the card — a mid-flight arrival has no slide
            // to ride, so the gate closes now (the flight's park-and-reveal lands the card).
            if (coverControls != null) {
                coverControls.setCardHidden(true);
            }
        }
        // §BH: everything the flip moves starts HERE, with the card's exit — the dock's
        // bar, name and times and the controls' box on one clock, so all of it starts
        // together and ends together (the reader's call of 2026-12-05, replacing the
        // walk r5 dock-only start and §BI's glide at the exit's end).
        requestFlipMorph();
        // The band's anchors are laid by now — one honest feed at the stage's arrival.
        feedAmbientBand();
        updateTintDropState();
    }


    /** The lease alone goes back — the ambient's image is KEPT showing (the reference keeps
     *  the glow across songs, and the reader's walk r3 flashed the album fluid in the
     *  lookup window): a track change releases the old stream and holds the glow until the
     *  delivery swaps the stream in or a miss says the wait is over. The video seat unbinds
     *  here (its texture rides the stream; the ambient's image keeps the pages alive). */
    private void releaseCanvasLease() {
        MotionCoverStream lease = canvasStream;
        canvasStream = null;
        if (lease != null) {
            MotionCovers.release(lease);
        }
        backdrop.unbindStream();
        attachCanvasBackdrop(true);
    }

    /**
     * Seats the canvas for {@code url}: the one acquire per URL, then the ambient through
     * its gates, then the backdrop's video seat (§AH — the video sits over the ambient's
     * image and melts into it toward the bottom). A null URL or a missing playback surface
     * is the full drop. §BD: the §O.1 landscape gate is UNDONE — the seat arms the
     * landscape stage (the dock relocates, the touches retarget); the card itself waits
     * for the stage's first frame.
     */
    /** §BH (F3): the seat's bail tail — the release at the head already tore the stage
     *  down, and a bare return left the page in whatever state the seat armed. A hidden
     *  card has nothing to hold it: the orientation's restore, and the chrome un-docks. */
    private void restoreForFailedSeat() {
        if (coverRevealed) {
            if (landscapeLook) {
                restoreLandscapeCard();
            } else {
                dropCoverReveal();
            }
        }
        setImmersive(false, true);
    }

    private void seatCanvas(String url) {
        // TEMP §BH probe (stripped at green): the seat's total (report B1). The body sits in
        // seatCanvasBody under this wrapper — the strip folds it back into one method.
        long bhS = SystemClock.elapsedRealtime();
        seatCanvasBody(url);
        LyricsLog.debug("BH", "TEMP flip seatCanvas total=" + (SystemClock.elapsedRealtime() - bhS) + " ms");
    }

    private void seatCanvasBody(String url) {
        // TEMP §BH probe (stripped at green): the seat's bails — the stage armed with no stream.
        LyricsLog.debug("BH", "TEMP seatCanvas url=" + (url == null ? "null" : "set"));
        releaseCanvasLease();
        // §AS: the auto-hide's latch is per seat — the new song's reveal arms it fresh, and
        // any scheduled hide from the previous seat is cancelled outright.
        if (canvasAutoHideRun != null) {
            AndroidUtilities.cancelRunOnUIThread(canvasAutoHideRun);
            canvasAutoHideRun = null;
        }
        canvasAutoHideFired = false;
        if (url == null || !MotionCovers.isSupported()) {
            LyricsLog.debug("BH", "TEMP seatCanvas bail url-null-or-unsupported");
            restoreForFailedSeat();
            return;
        }
        canvasStream = MotionCovers.acquire(getContext(), url);
        if (canvasStream == null) {
            LyricsLog.debug("BH", "TEMP seatCanvas bail acquire-null");
            restoreForFailedSeat();
            return;
        }
        // §BH (F3): the stream's failure surface existed and no consumer ever registered
        // it — a dead player left canvasUrl set, the ambient up, the stage armed and
        // nothing re-seating (the §2.5 silent-death family). The error is treated as the
        // miss: the canvas drops, the orientation's restore runs, the chrome un-docks.
        // Identity-guarded: a stream already superseded by the next seat owns nothing,
        // and this listener's own dropCanvas makes a repeat delivery a no-op.
        final MotionCoverStream seated = canvasStream;
        canvasStream.setFailureListener(new MotionCoverStream.FailureListener() {
            @Override
            public void onPlayerError(Exception error) {
                if (detached || canvasStream != seated) {
                    return;
                }
                LyricsLog.info("canvas", "stream failed, restoring ("
                        + error.getMessage() + ")");
                canvasUrl = null;
                dropCanvas();
                if (!coverRevealed) {
                    dropCoverReveal();
                } else if (landscapeLook) {
                    restoreLandscapeCard();
                } else {
                    // §BH advisor 006: the stream's death is the miss's twin — the canvas is
                    // genuinely gone, so every portrait hidden state ends (the survival
                    // included; see the onMiss note).
                    restoreHiddenCoverDeferred();
                }
                setImmersive(false, true);
            }
        });
        boolean sameSeat = url.equals(lastSeatedUrl);
        lastSeatedUrl = url;
        if (landscapeLook && !landscapeStageUp
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // §BD: the stage arms at the seat — the dock relocates and the span takes the
            // touches at once; the card's own exit still waits for the first frame
            // (decision 6: the cover never moves out on a maybe). The floor is the video
            // seat's own RenderEffect/API-31 bind gate — below it the stage never shows
            // and the page must stay today's. The span's swipe rides the cover's own drag
            // machinery (the same handler, no visual while the card is under the stage;
            // the commit plays through it whole).
            if (!lookFlipping) {
                // §BH: the flip's arm — BEFORE the state flips, so the held rects are the
                // cover's own arrangement. Everything the flip moves (the dock's bar, name
                // and times, the controls' box) holds there until the stage's first frame
                // starts the run with the card's exit. A LOOK flip (the rotation's own
                // seat, inside setLandscape) arms nothing: its capture would be the
                // PORTRAIT rects — the dock blinked out and flew up from below the screen
                // edge — and the page re-lays whole anyway (the entry seed's rule).
                beginFlipMorph(true);
            }
            landscapeStageUp = true;
            // §BH: the alignment law — landscape is centred, the dock included (the
            // reader's call reversing the r1 left-dock ask; the arm wrote the old
            // left-alignment and the canvas-in-landscape look read left-aligned).
            titleView.setCentered(true);
            artistView.setCentered(true);
            if (coverControls != null) {
                coverControls.setDockMode(true);
                // §BG: the veil rides the card's exit slide — no more pop at the arm while
                // the card waits for the stage's first frame (the seat-to-first-frame
                // window keeps the veil on the card, fading with it).
                coverControls.setVeilWithCard(true);
            }
            backdrop.setClickable(true);
            backdrop.setOnTouchListener(this::onStageTouch);
            layout.requestLayout();
        }
        if (landscapeLook) {
            // A same-URL re-seat (a settings flip, a mode flip, the rotation entry) shows
            // at once — the identical content needs no second 900 reveal. The 3-dots and
            // the veil seed to the controls' live amount: a canvas arriving over an idle
            // page must not leave the column lit. The band's first feed posts past the
            // layout pass (the anchors need the laid dock).
            backdrop.stageInstantNext = sameSeat;
            backdrop.setStageControlsShown(controlsShown);
            moreButton.setAlpha(controlsShown);
            moreButton.setVisibility(controlsShown < 0.01f ? View.INVISIBLE : View.VISIBLE);
            // The band's first feed posts PAST the layout pass (the anchors need the laid
            // dock — the walk's black-canvas state: an arm-time feed anchored to the stale
            // under-cover positions and a paused song's frame re-feed never came).
            AndroidUtilities.runOnUIThread(this::feedAmbientBand, 48);
            if (!MediaController.getInstance().isMessagePaused()) {
                AndroidUtilities.runOnUIThread(this::feedAmbientBand, 480);
            }
        }
        attachCanvasAmbient();
        attachCanvasBackdrop(false);
        backdrop.bindStream(canvasStream);
    }

    /**
     * The ambient's consumer gates (§A): the master and — since §BD — the look no longer
     * gates: the wash is the landscape stage's right side. The field's own gates (Fluid
     * only) still refuse a seat the sheet allowed. §AR: the ambient switch retired — the
     * master is the feature (with the switch off nothing was ever drawn).
     */
    private void attachCanvasAmbient() {
        if (coverField == null) {
            return;
        }
        if (canvasStream != null && PlayerConfig.isCanvasEnabled()) {
            coverField.attachCanvasAmbient(canvasStream);
        } else {
            // TEMP §BH probe (stripped at green): the hard cut — ambient+stage+card in one pass.
            LyricsLog.debug("BH", "TEMP attachCanvasAmbient hard-cut " + bhStack());
            coverField.detachCanvasAmbient();
            endLandscapeStage();
            // The canvas visuals are gone (a switch flip, a drop) — the reveal has nothing
            // to hold it and an invisible card over a plain field reads as the §N
            // broken-fallback shape.
            dropCoverReveal();
        }
    }

    /** Whether the backdrop should be up right now: the ambient's own gates pass (the
     *  backdrop is its projection — nothing to mirror without it) and the ambient is up —
     *  either the canvas's stream holds, or the glow is being kept alive across a track
     *  change (the lease released, the image held until a miss or the next canvas speaks;
     *  the reader's walk r3: the album fluid flashed in that window). No page term since
     *  §AJ: the backdrop is up on EVERY portrait page while the canvas plays — the video
     *  seat carries the mode (the cover page's hidden/unhidden blur stops; the lyrics/queue
     *  pages run the video GONE and read the ambient wash alone). §BD: the landscape look
     *  no longer refuses it — the stage mode carries the shape there. */
    private boolean backdropWanted() {
        return PlayerConfig.isCanvasEnabled()
                && PlayerConfig.getBackgroundStyle() == PlayerConfig.BACKGROUND_STYLE_FLUID
                && coverField != null && coverField.isAmbientShowing();
    }

    /**
     * The backdrop's visibility, through {@link #backdropWanted()}. Animated is the tap
     * fade's ride (§O point 3): the backdrop fades on the card's own 450 ms curve — the
     * reader's walk r2 called the old asymmetric cut out (the texture's 300 ms pop against
     * the card's 450 ms). The page flips take the instant path: the backdrop draws the SAME
     * image the field shows, so a flip is continuous by construction and the panels' morph
     * covers the veil's small step.
     */
    private void attachCanvasBackdrop(boolean animated) {
        if (backdrop == null) {
            return;
        }
        if (backdropWanted()) {
            if (backdrop.getVisibility() != View.VISIBLE) {
                // Instant on every show: the card fades out OVER the stable canvas (the
                // unhide's liked shape mirrored — a fading backdrop under a fading card
                // bled the field through the midpoint and flickered).
                backdrop.setVisibility(View.VISIBLE);
                backdrop.animate().cancel();
                backdrop.setAlpha(1f);
            }
            // The §AJ mode: the video's visibility and blur stop ride the page and the
            // tap state (the cover page's hidden/unhidden stops; lyrics/queue video-GONE).
            boolean coverPage = stageMode == PlayerConfig.STAGE_COVER;
            boolean flipped = backdrop.lastCoverPage != coverPage
                    || backdrop.lastRevealed != coverRevealed;
            backdrop.applyMode(coverPage, coverRevealed);
            backdrop.invalidate();
            if (flipped) {
                // §AX (walk r3) + the walk r4's lag report: the buttons' glass re-records
                // ride the owner invalidates — an immediate tick keeps them instant at the
                // flip (everything else redraws through the morph's root passes), and the
                // settle run below re-records once more after the video's first painted
                // frame (the first sample can read dark — the flash).
                if (glassBackdrop != null) {
                    glassBackdrop.onWarpTick();
                    final GlassBackdrop settle = glassBackdrop;
                    if (backdropSettleRun != null) {
                        AndroidUtilities.cancelRunOnUIThread(backdropSettleRun);
                    }
                    backdropSettleRun = new Runnable() {
                        @Override
                        public void run() {
                            backdropSettleRun = null;
                            settle.onWarpTick();
                        }
                    };
                    AndroidUtilities.runOnUIThread(backdropSettleRun, 300);
                }
            }
        } else if (backdrop.getVisibility() != View.GONE) {
            // §AU walk r3: the exit ALWAYS fades, and the unbind lands at the fade's end —
            // the instant GONE cut the video out of the fading view in one frame (the
            // reader's residual blink on canvas→canvas-less: the survival keeps the card
            // hidden through the transition, so nothing masked the cut anymore). The lease
            // is already back; only the texture's removal waits. A raced re-re-seat
            // re-shows through the guard and restores the alpha.
            final CanvasBackdropView view = backdrop;
            view.animate().cancel();
            view.animate().alpha(0f).setDuration(450).setInterpolator(EMPHASIZED)
                    .withEndAction(() -> {
                        if (!backdropWanted()) {
                            view.unbindStream();
                            view.setVisibility(View.GONE);
                            view.setAlpha(1f);
                        } else {
                            view.setAlpha(1f);
                        }
                    }).start();
        }
    }

    /**
     * The song-change intent's head start (the reader's walk r10): the previous song's
     * canvas steps aside the moment the reader acts (a transport button, a swipe commit, a
     * queue row) — not at the bind, which the host's switch latency (the crossfade's own
     * handover included) can lag by a beat, long enough for the held frame to read as the
     * canvas "reloading" while the next song already plays. The ambient's fade-out runs
     * from here; the fluid is back at once; the bind's own drop is a no-op after this, and
     * its consult re-asks for the next track's canvas — whose delivery re-seats through
     * the ambient's reveal. A same-track action (a resume, a seek) never reaches this.
     */
    private void preDropCanvasForSwitch() {
        // TEMP §BH probe (stripped at green): the pre-drop family.
        LyricsLog.debug("BH", "TEMP preDrop " + bhStack());
        canvasUrl = null;
        dropCanvas();
        if (coverRevealed) {
            // §AU: the hidden cover survives the transition this intent starts — the card's
            // alpha stays 0 and the lentils stay out (the old unconditional dropCoverReveal
            // was the pop the reader reported). The bind's changed branch owns the survival
            // accounting; the §AT restart never reaches here, so a rewind cannot consume it.
            return;
        }
        dropCoverReveal();
    }

    /**
     * The canvas consult's ask half (Phase 68a; §O's shape): the delivery seats the canvas
     * through the sheet's one lease — both consumers (the ambient, the backdrop) take it
     * through their gates; the generation guard keeps a newer bind from answering an older
     * track. The §O.1 gate rides in seatCanvas — nothing seats under the landscape look.
     */
    private void consultCanvas(LyricsSource.LyricsQuery canvasQuery, String trackKey) {
        final String canvasFor = trackKey;
        canvasConsultKey = trackKey;
        CanvasFinder.consult(canvasQuery, new CanvasFinder.CanvasResult() {
            @Override
            public void onCanvas(String url) {
                // §BH (F4): a newer consult for the CURRENT key pending means its own
                // resolution owns the page state; anything else (no consult marked, or
                // only this stale one) with the canvas down and the card hidden is the
                // wedge — the silent bare return was its last stranded state. The drop
                // falls through the miss's restore logic; a live page keeps it.
                boolean newerPending = canvasConsultKey != null
                        && !canvasConsultKey.equals(canvasFor);
                canvasConsultKey = null;
                if (detached) {
                    return;
                }
                if (!TextUtils.equals(canvasFor, currentKey)) {
                    if (canvasUrl == null && coverRevealed && !newerPending) {
                        LyricsLog.debug("BH", "TEMP stale delivery restores");
                        canvasUrl = null;
                        dropCanvas();
                        if (!coverRevealed) {
                            dropCoverReveal();
                        } else if (landscapeLook) {
                            restoreLandscapeCard();
                        } else if (hiddenByCanvasCarry) {
                            restoreHiddenCoverDeferred();
                        }
                    }
                    return;
                }
                canvasUrl = url;
                seatCanvas(url);
            }


            public void onMiss() {
                canvasConsultKey = null;
                // The reference's unmount-with-url, said explicitly: the glow's wait is
                // over — the field and the card return, and the landed flight plays where
                // it belongs.
                if (detached || !TextUtils.equals(canvasFor, currentKey)) {
                    return;
                }
                canvasUrl = null;
                dropCanvas();
                // §AU walk r3: the §AS-hidden card never reaches the miss hidden (its bind
                // restored it for the flight); a manually-hidden card survives this
                // transition by the locked model (the survival's own clock returns it).
                // The visible card's drop is a no-op kept for the state shape. §BD: the
                // landscape stage's hidden state is the canvas's own — a miss ends it.
                // TEMP §BH probe (stripped at green): the miss's restore decision + the states.
                LyricsLog.debug("BH", "TEMP onMiss restore revealed=" + coverRevealed
                        + " landscape=" + landscapeLook + " pending=" + pendingReveal
                        + " flight=" + coverAnimating);
                if (!coverRevealed) {
                    dropCoverReveal();
                } else if (landscapeLook) {
                    restoreLandscapeCard();
                } else {
                    // §BH advisor 006: the miss ends EVERY portrait hidden state — the
                    // canvas-carry's (F14) and the manual survival's alike. The manual hide's
                    // diff-1 survival used to keep the card through a canvasless song: no
                    // cover and no canvas is the cover-gone shape (the reader's walk of
                    // 2026-12-28: "i hid the cover went back to canvasless song via queue, it
                    // had no cover"). The law holds: the card hides only when ITS OWN canvas
                    // loads in — a canvas that just proved absent hides nothing. The
                    // canvas→canvas manual case keeps its survival (there the consult never
                    // misses); the peek arrival is the survival ladder's own return shape.
                    restoreHiddenCoverDeferred();
                }
            }
        });
    }

    /**
     * The canvas's live apply (the flips' half, the re-scoped forwarder's target): re-seats
     * both consumers through their gates without a reopen. §AR: the master is the only
     * canvas switch now — a master-off flip lands here and takes the field's tint down; the
     * backdrop follows the master.
     */
    void applyCanvasAmbient() {
        if (canvasUrl != null) {
            seatCanvas(canvasUrl);
        } else {
            attachCanvasAmbient();
            attachCanvasBackdrop(true);
        }
    }

    /**
     * §O point 3 — the tap fade: on the cover page, a tap animates the live machine view's
     * ALPHA 1→0 (450 ms, the sheet's own EMPHASIZED curve) revealing the canvas backdrop
     * beneath; the next tap animates back — the backdrop fades out on the SAME curve (the
     * reader's walk r2: the two directions must read as one gesture). Art-identity safe by
     * construction (an alpha fade never changes what a view draws — §N's lesson 3 cannot
     * fire); the machine keeps running at alpha 0 (the seeds, the palette, the touch handler
     * all live), and the swipe works through the fade. The glass strip's lentils ride their
     * own designated animations (the reader's walk r2), never a bare alpha ride. The gates:
     * the cover page, the portrait look, a canvas to show and the ambient's own gates (the
     * backdrop is its projection — nothing to reveal without it) — otherwise today's no-op.
     */
    private void toggleCoverReveal() {
        // §BH (F2): the gate splits by direction — the two shared it and blocked exactly
        // the restore (the wedge's no-bind state left no other driver: every hatch gated
        // on the corrupted state). The HIDE keeps every canvas gate (no canvas, no hide);
        // the RESTORE is the state-driven escape: the card hidden and the canvas genuinely
        // unable to hold the hidden state (no url, or the seated stream dead) restores
        // through the orientation's own path.
        //
        // §BH r2 (the reader's "on press of the canvas area, the cover comes back and stays
        // there"): LIVENESS and the PORTRAIT HIDE-GATES are different questions, and the
        // first cut folded them into one flag. In landscape the page is always "the lyrics
        // page" while stageMode keeps the portrait page's value (setStageMode's own rule),
        // so a live stage read as unable to hold the hidden state whenever the reader had
        // left portrait on the lyrics/queue page — and the stage's tap (the cover's own
        // handler, onStageTouch) ran the escape over a playing canvas. Liveness is the url
        // and its stream; the page, the style and the master gate only the portrait hide.
        boolean canvasLive = canvasUrl != null
                && (canvasStream == null || canvasStream.isUsable());
        boolean portraitHideAllowed = canvasLive && stageMode == PlayerConfig.STAGE_COVER
                && PlayerConfig.isCanvasEnabled()
                && PlayerConfig.getBackgroundStyle() == PlayerConfig.BACKGROUND_STYLE_FLUID;
        // TEMP §BH probe (stripped at green): the toggle's decision inputs.
        LyricsLog.debug("BH", "TEMP toggle revealed=" + coverRevealed + " live=" + canvasLive
                + " landscape=" + landscapeLook + " page=" + stageMode);
        // TEMP §BH advisor 006 r3 (stripped at green): the corner-glitch chase — the glass
        // machine's whole lens input state at every toggle.
        if (glassLive && glassCarousel != null) {
            LyricsLog.debug("BH", "TEMP lens " + glassCarousel.dumpLensState());
        }
        if (coverRevealed) {
            if (canvasLive) {
                if (landscapeLook || !portraitHideAllowed) {
                    // The landscape stage's hidden state is the design (§BD): the card's
                    // exit belongs to the stage's first frame — a live stage keeps the
                    // no-op. The portrait side pages never carried the un-hide either.
                    return;
                }
                // Portrait cover page, live canvas: the §O un-hide body below.
            } else {
                // The escape restore — the wedged state (the §2.1 pre-drop and §2.5
                // dead-stream families) loses its only restore driver otherwise.
                LyricsLog.debug("BH", "TEMP tap escape landscape=" + landscapeLook
                        + " url=" + (canvasUrl != null));
                if (pendingReveal) {
                    cancelCoverReveal();
                }
                cancelHiddenRestore();
                if (landscapeLook) {
                    restoreLandscapeCard();
                } else {
                    restoreHiddenCover();
                }
                return;
            }
        } else if (landscapeLook || !portraitHideAllowed) {
            // The hide direction: every canvas gate (unchanged — landscape never hides).
            return;
        }
        // A pending park (the track-change latch) owns the card's alpha — its delivery or
        // its timeout would pop the card back mid-fade (the reader's walk r3: the cover
        // "still shows" after the tap). The toggle takes the card back.
        if (pendingReveal) {
            cancelCoverReveal();
        }
        // §AU walk r2: an explicit tap owns the card from here — the armed restore dies.
        cancelHiddenRestore();
        // §BH advisor 006 r4: a tap is a tap — the strip settles to exact rest before the
        // card's fade, so the lens's clear gate never reads the tap's own micro-fling
        // (the corner-reaching glitch's named root; settleToRest's note).
        if (glassLive && glassCarousel != null) {
            glassCarousel.settleToRest();
        }
        coverRevealed = !coverRevealed;
        if (!coverRevealed) {
            // §AU: a manual un-hide ends the survival — the cover is genuinely visible.
            hiddenAtTransition = -1;
        } else {
            // §AU: the tap-hide starts (or restarts) the survival from this transition.
            hiddenAtTransition = transitionCounter;
        }
        // §AU walk r3: a tap is always the manual owner (a hide or an un-hide).
        hiddenByAutoHide = false;
        hiddenByCanvasCarry = false;
        if (glassLive && glassCarousel != null) {
            // The glass card fades through the machine's own card alpha — the lentils are
            // NOT part of the fade: they draw full-alpha and ride their leave/enter slides
            // (the reader's hide/unhide ask; a view-level fade would take them with it and
            // every pose writer would pop the card back, the walk r6 report).
            if (!hiddenCardOwnedByCanvas()) {
                // §BH: the manual un-hide is a restore — the stale pin would hold the slot
                // at 0 under the rising alpha (the other restore paths clear the same).
                clearStaleHiddenDrawPin();
            }
            animateGlassCardAlpha(hiddenCardOwnedByCanvas() ? 0f : 1f);
        } else {
            View card = coverView();
            if (card != null) {
                card.animate().alpha(hiddenCardOwnedByCanvas() ? 0f : 1f).setDuration(450)
                        .setInterpolator(EMPHASIZED).start();
            }
        }
        if (glassLive) {
            if (coverRevealed) {
                // The persistent hide: the lentils slide out and STAY out through the
                // hidden state (the transient leave slide alone snaps them back to rest
                // when its clock expires — the reader's walk r8).
                glassCarousel.hideLentils();
            } else {
                glassCarousel.enterLentils();
            }
        }
        // The show rides instant (the stable canvas under the fading card); the un-reveal's
        // hide keeps its liked fade.
        attachCanvasBackdrop(!coverRevealed);
        // §BA walk r2: a MANUAL hide docks the chrome at once (the reader's call — the
        // cover going away is the immersive moment); the auto-hide's own path
        // (hideCoverForCanvas) keeps its timer instead, the reader likes that delay. An
        // un-hide returns the card — the dock leaves with it.
        if (coverRevealed) {
            cancelImmersiveIdle();
            setImmersive(true, true);
        } else {
            setImmersive(false, true);
        }
    }

    /**
     * The glass card's reveal fade: a ValueAnimator over the machine's own card alpha, the
     * sheet's 450 ms EMPHASIZED — the same curve the other machines' view fades ride. The
     * animator is cancelled by the drop path (its instant restore) and by the next toggle.
     */
    private void animateGlassCardAlpha(float target) {
        if (glassCardAnim != null) {
            glassCardAnim.cancel();
            glassCardAnim = null;
        }
        float from = glassCarousel.getCardAlpha();
        if (from == target) {
            return;
        }
        glassCardAnim = ValueAnimator.ofFloat(from, target);
        glassCardAnim.setDuration(450);
        glassCardAnim.setInterpolator(EMPHASIZED);
        glassCardAnim.addUpdateListener(animation -> {
            if (glassCarousel != null) {
                glassCarousel.setCardAlpha((float) animation.getAnimatedValue());
            }
        });
        glassCardAnim.start();
    }

    /**
     * The reveal rolls back on the hard contexts (a track change, a machine swap): the card
     * restores INSTANTLY — the machine's own rebind crossfade carries the art (the app's
     * normal track-change look, no long fade over a stale bitmap), the glass lentils slide
     * back in, and the mini's reveal-fade rolls back with it. On the COVER page the plain
     * cover parks instead: the latch holds it at 0 until the NEW art's delivery (the 600 ms
     * backstop for the artless corners) — the walk r2's "changing songs makes it return to
     * the song's actual cover for a sec" was exactly the blind fade over the old bitmap
     * (§N's lesson 3). A parked card (the swipe's own latch) stays latch-owned.
     */
    /**
     * §BH: the stale hidden-draw pin's restore clear. The §AU walk r3 mark pins a slot at 0
     * by track key with one flight's lifetime, but the restore paths that end a hide without
     * a flight never lifted it — the alphas returned to 1.0 while the strip's draw rule kept
     * the pinned slot at 0 (the 04:31 log: pin=d5469…, HotRS's own §AS hide, holding through
     * the miss's restore, the cover gone). The mark always pins the DEPARTING key
     * (previousKey — the changed gate guarantees it differs from the new currentKey), so a
     * pin equal to the CURRENT key can only be the stale survivor of its own hide: clear
     * exactly that, and the flight's mark survives untouched.
     */
    private void clearStaleHiddenDrawPin() {
        String pin = glassCarousel != null ? glassCarousel.getHiddenDrawKey() : null;
        if (pin != null && TextUtils.equals(pin, currentKey)) {
            LyricsLog.debug("BH", "TEMP stale pin clear key=" + pin);
            glassCarousel.setHiddenDrawKey(null);
        }
    }

    private void dropCoverReveal() {
        if (!coverRevealed) {
            // §BH: the state says visible — when no machinery holds the card and the pixels
            // still say hidden, the pixels follow the state. The alpha-0 writers without a
            // paired restore stranded the reader's cover (the §T landing targeted 0 with
            // revealed still true, the state flipped false afterwards, and nothing ever
            // wrote the alpha back — next fixed it, nothing else did). §BH: the gate reads
            // BOTH alphas — the glass machine's cardAlpha is what actually draws, and the
            // plain cover sat at 1.0 beside an invisible glass card (the reader's
            // empty-slot screenshot) while the heal skipped on the plain alpha alone.
            float glassAlpha = glassLive && glassCarousel != null
                    ? glassCarousel.getCardAlpha() : 1f;
            if (!pendingReveal && !coverAnimating
                    && (cover.getAlpha() < 0.05f || glassAlpha < 0.05f)) {
                LyricsLog.debug("BH", "TEMP cover self-heal revealed=false stageUp="
                        + landscapeStageUp + " coverAlpha=" + cover.getAlpha()
                        + " glassAlpha=" + glassAlpha);
                if (glassLive && glassCarousel != null) {
                    // §BH: the heal restores the pixels — a stale pin would hold the slot
                    // at 0 under the restored alpha (the heal's own gate reads both).
                    clearStaleHiddenDrawPin();
                    glassCarousel.setCardAlpha(1f);
                }
                cover.animate().alpha(1f).setDuration(450).setInterpolator(EMPHASIZED).start();
            } else {
                // TEMP §BH probe (stripped at green): the state says visible — the dump names
                // the writer that still holds the pixels down (both alphas: the glass
                // machine's cardAlpha is what draws; the 641 session's empty slot had the
                // plain at 1.0 beside the glass at 0.0).
                LyricsLog.debug("BH", "TEMP dropCoverReveal noop pending=" + pendingReveal
                        + " flight=" + coverAnimating + " coverAlpha=" + cover.getAlpha()
                        + " glassAlpha=" + (glassLive && glassCarousel != null
                                ? glassCarousel.getCardAlpha() : -1f)
                        + " pin=" + (glassLive && glassCarousel != null
                                ? glassCarousel.getHiddenDrawKey() : "n/a")
                        + " stageUp=" + landscapeStageUp);
            }
            return;
        }
        coverRevealed = false;
        // §AU: a full restore invalidates the survival — the cover is genuinely visible.
        hiddenAtTransition = -1;
        hiddenByAutoHide = false;
        hiddenByCanvasCarry = false;
        if (coverControls != null) {
            // §BD walk r1: the veil belongs to the card — a restored card carries it again.
            coverControls.setCardHidden(false);
        }
        if (smallCover.getVisibility() == View.VISIBLE) {
            // The mini's reveal-fade rolls back: the landed card (or the latch's delivery)
            // owns the slot again.
            // §007: the mini KEEPS DRAWING through the handoff — its rebind crossfade
            // (armed at the bind's setMessage) ticks only while the view draws, and the old
            // roll-back to INVISIBLE froze it mid-fade; the canvas-hidden re-show
            // (applyStageVisuals) then replayed the stale crossfade — the reader's "briefly
            // shows the first song's cover which does a quick fade into the new song
            // cover". The card fading in over it (below) is the single fade; the mini
            // yields through the stage pass's own gate (applyStageVisuals hides it only
            // when the card is effectively opaque).
            smallCover.animate().cancel();
            smallCover.setAlpha(1f);
        }
        if (!pendingReveal) {
            View card = coverView();
            // §BD: the landscape stage has no card to park over — the park latch is the
            // portrait cover page's shape; the landscape restore is the instant one.
            if (!landscapeLook && stageMode == PlayerConfig.STAGE_COVER && card == cover) {
                parkCoverForReveal(0);
            } else if (card != null) {
                if (glassLive && glassCarousel != null) {
                    // The glass card's alpha lives in the machine (the toggle's note) — the
                    // restore is instant there, the rebind crossfade carries the art.
                    if (glassCardAnim != null) {
                        glassCardAnim.cancel();
                        glassCardAnim = null;
                    }
                    // §BH: the pin's lifetime ends with the restore (a stale pin kept the
                    // restored slot at 0, the 04:31 log).
                    clearStaleHiddenDrawPin();
                    // §007: the restore FADES — the card's arriving art comes in over the
                    // mini's old art, one perceived fade on a switch. The old instant
                    // restore was the hard cut the reader reported as the snap; the art is
                    // not stale here (the machine's own rebind crossfade arms under
                    // cardAlpha 0 and plays during this fade), and the pin is cleared above.
                    animateGlassCardAlpha(1f);
                } else {
                    card.animate().cancel();
                    card.setAlpha(1f);
                    if (card == cover) {
                        // §BG: the stage-arrival slide's pose dies with the restore — the
                        // plain card comes back at its home rect, never mid-slide.
                        card.setTranslationX(0f);
                    }
                }
            }
            if (glassLive && glassCarousel != null) {
                // §BH advisor 006 r3: the entry is the COVER page's look — on a side page
                // the arrivals drew the peeks for a split second over the panel (the
                // reader's report); the flip back re-enters them for a visible card
                // (enterLentilsIfCardVisible in setStageMode).
                if (stageMode == PlayerConfig.STAGE_COVER) {
                    glassCarousel.enterLentils();
                }
            }
        }
        attachCanvasBackdrop(true);
    }

    /**
     * §AU walk r1: the return waits for the LANDING — the reader caught the card fading in
     * over the still-loading art ("shows up too soon"). The glass machine arms a one-shot
     * landed action (the strip at rest on the bound track with its art drawn — the flight's
     * settle, or the art arriving into an already-rested strip); the plain machine has no
     * flight, so its restore keeps the immediate shape (recorded divergence — the reader's
     * machine is the glass one). A 600 ms backstop (the park latch's number) returns an
     * artless track's card anyway. The survival state stays armed until the real restore.
     */
    private void restoreHiddenCoverDeferred() {
        hiddenRestorePostpones = 0;
        AndroidUtilities.cancelRunOnUIThread(hiddenRestoreRun);
        hiddenRestoreRun = this::fireHiddenRestoreBackstop;
        AndroidUtilities.runOnUIThread(hiddenRestoreRun, 600);
        if (glassLive && glassCarousel != null) {
            glassCarousel.setLandedAction(() -> {
                AndroidUtilities.cancelRunOnUIThread(hiddenRestoreRun);
                hiddenRestoreRun = null;
                restoreHiddenCover();
            });
        }
    }

    /**
     * §AU walk r2: the backstop yields to an in-flight landing — the probe log caught the
     * 600 ms fire beating the flight's settle (~680 ms) and the landing then re-running the
     * restore (the arrival replayed, the reader's "repeat"). While the strip is still
     * working toward its landing the fire re-posts (capped at two postpones, so a stalled
     * load cannot hold the card forever); a rested-but-artless strip — a genuinely artless
     * track — restores here, and the landing is consumed with it: one fire, either path.
     */
    private void fireHiddenRestoreBackstop() {
        hiddenRestoreRun = null;
        if (glassLive && glassCarousel != null && glassCarousel.landingPending()
                && hiddenRestorePostpones < 2) {
            hiddenRestorePostpones++;
            hiddenRestoreRun = this::fireHiddenRestoreBackstop;
            AndroidUtilities.runOnUIThread(hiddenRestoreRun, 600);
            return;
        }
        if (glassCarousel != null) {
            glassCarousel.setLandedAction(null);
        }
        restoreHiddenCover();
    }

    /** §AU walk r2: the armed restore dies to any explicit card decision — a manual
     *  un-hide or hide during the wait window must not be overridden by the landing or
     *  the backstop afterwards. */
    private void cancelHiddenRestore() {
        if (hiddenRestoreRun != null) {
            AndroidUtilities.cancelRunOnUIThread(hiddenRestoreRun);
            hiddenRestoreRun = null;
        }
        if (glassCarousel != null) {
            glassCarousel.setLandedAction(null);
        }
    }

    /**
     * §AU: the hidden cover's return after one survived transition — the re-entry rides the
     * peek arrival (enterLentils ends the hidden mode and slides the lentils in with their
     * own animation) and the card's 450 ms alpha rise (the tap-hide's own curve reversed),
     * never the drop's instant restore. The manual un-hide's sides ride here too: the dock
     * leaves with the card, the backdrop state re-syncs, the mini's slot rolls back.
     */
    private void restoreHiddenCover() {
        if (!coverRevealed) {
            // §AU walk r2: the double-fire guard — the landing's run after the backstop's
            // re-ran the whole arrival (the probe log's repeat). One restore per arm.
            return;
        }
        hiddenAtTransition = -1;
        hiddenByAutoHide = false;
        hiddenByCanvasCarry = false;
        coverRevealed = false;
        if (smallCover.getVisibility() == View.VISIBLE) {
            // The mini's reveal-fade rolls back: the returned card owns the slot again.
            smallCover.animate().cancel();
            smallCover.setVisibility(View.INVISIBLE);
            smallCover.setAlpha(1f);
        }
        if (glassLive && glassCarousel != null) {
            // §BH: the survival's restore — a stale pin would hold the slot at 0 under the
            // rising alpha (the 04:31 log's shape).
            clearStaleHiddenDrawPin();
            animateGlassCardAlpha(1f);
            // §BH advisor 006 r3: the cover page's look only (the dropCoverReveal note) —
            // a restore that landed on a side page keeps the peeks out; the flip back
            // re-enters them.
            if (stageMode == PlayerConfig.STAGE_COVER) {
                glassCarousel.enterLentils();
            }
        } else {
            View card = coverView();
            if (card != null) {
                card.animate().cancel();
                card.animate().alpha(1f).setDuration(450)
                        .setInterpolator(EMPHASIZED).start();
            }
        }
        attachCanvasBackdrop(true);
        setImmersive(false, true);
    }

    private long positionMs() {
        MessageObject mo = current;
        return mo == null ? 0 : (long) (mo.audioProgress * mo.getDuration() * 1000);
    }

    /**
     * The position the lyrics follow: the player's, held back by the global delay and this song's
     * own, never before the start (SongDelays.kt:27). A positive delay therefore makes the lyrics
     * appear later, which is what the settings page's "+" rows mean.
     */
    /**
     * How far through the track the player is, 0..1, for unsynced lyrics: they have no line to
     * follow, so the app scrolls them through at the song's own pace (AppSettings.staticAutoScroll).
     */
    private float untimedProgress() {
        MessageObject mo = current;
        if (mo == null) {
            return -1f;
        }
        double durationMs = mo.getDuration() * 1000.0;
        if (durationMs <= 0) {
            return -1f;
        }
        return (float) Math.min(1.0, Math.max(0.0, positionMs() / durationMs));
    }

    private long lyricsPositionMs() {
        MessageObject mo = current;
        if (mo == null) {
            return 0L;
        }
        return Math.max(0L, positionMs() - lyricsDelayMs());
    }

    /**
     * The delays the lyrics clock runs behind the player by — both scopes together, exactly as
     * {@link #lyricsPositionMs} subtracts them. A tap on a line is the inverse: the player has
     * to be sent past the line's own time by this much, or a positive delay lands the
     * highlight a full delay earlier than the line the reader tapped.
     */
    private int lyricsDelayMs() {
        MessageObject mo = current;
        if (mo == null) {
            return 0;
        }
        return PlayerConfig.getLyricsDelayMs() + PlayerConfig.getSongDelayMs(songKeyOf(mo));
    }

    /** This track's per-song delay key, the one PlayerConfig stores its own delay under. */
    private static String songKeyOf(MessageObject mo) {
        return mo == null ? null
                : PlayerConfig.songKey(mo.getMusicAuthor(false), mo.getMusicTitle(false));
    }

    /**
     * The song an outside override writer (the 3-dot toggle, the auto flip's seed) is answering
     * for: the open sheet's track, else whatever the player holds — a settings flip with the
     * sheet closed must still seed for the song the reader will reopen to. Null when nothing
     * plays, and an override written under null dies at the next load.
     */
    public static String currentTrackKey() {
        PlayerSheet s = instance;
        MessageObject mo = s != null ? s.current
                : MediaController.getInstance().getPlayingMessageObject();
        return mo == null ? null : PlayerArt.key(mo);
    }

    /**
     * The document's install (Phase 86 Part C): the fetch and the replay consult land here on
     * the UI thread; the panel forwards to the background, whose artKey guard drops a late
     * answer for a track that already passed. A closed sheet drops the install — the disk
     * cache holds the document and the track's next bind consult re-seats it.
     */
    public static void installMotionAnalysis(SpotifyAnalysis analysis, String forKey) {
        PlayerSheet s = instance;
        if (s != null) {
            s.lyricsView.setMotionAnalysis(analysis, forKey);
        }
    }

    /**
     * Shows the current track's lyrics, from the file when the track carries them and from the
     * provider cascade otherwise. Memory and the disk cache answer first, so returning to a song
     * already seen is immediate.
     */
    private void loadLyrics() {
        MessageObject mo = current;
        if (mo == null) {
            return;
        }
        String key = currentKey;
        if (TextUtils.equals(lyricsKey, key)) {
            return;
        }
        lyricsKey = key;
        lyricsLookup = null;
        lastShownDocument = null;
        lastShownSource = null;
        lyricsPickedByReader = false;
        fileLyrics = null;
        // A fresh song is a fresh document object: whatever the last pass translated and swapped
        // in belonged to the previous track. The note flag itself is cleared by the null label
        // write just below (applySourceLabel ends the note on null).
        translatedVariant = null;
        // translationDoneFor dies with it (Phase 133 follow-up): the lyrics memory cache can
        // hand the SAME document object back on a revisit, and the pass's "already covered"
        // guard (document == translationDoneFor) then reads true while the panel's variant was
        // reset above — the reader's toggle died there silently, no hold serve, no engine pass,
        // no fallback, until a fresh sheet instance cleared the field for it. The guard's
        // "marked means shown" pairing is only alive while both fields point at this track.
        translationDoneFor = null;
        // The gate follows the effective state, so push it without restomping the look. The
        // per-song answer's clear itself moved up into bind's changed branch (Phase 133) — a
        // real track change always passes there first, and the same-song loads that reach this
        // method never cleared it (the ExceptFor rule kept it).
        applyTranslationGate();
        // Point the field at the artwork before the lookup, not after it: otherwise a track whose
        // providers are slow (or fail) sits on the theme's dark surface, which reads as a black
        // panel even though the cover was decoded long ago.
        lyricsView.setTrack(mo);
        if (PlayerArt.isPlaying(mo)) {
            AudioInfo info = MediaController.getInstance().getAudioInfo();
            if (info != null && LyricsSources.anyEnabled()) {
                // Phase 149 F5: the common path (sources on, the walk answers) never reads the
                // embedded document — it is the walk-failure fallback — so the parse (10-50 ms
                // of regex/XMLPullParser for a large LRC/TTML) moves to the repository's pool
                // and lands under the key guard. The payload is captured here, on the UI
                // thread: a later track's AudioInfo must not be the text this parse reads.
                final String parseKey = key;
                final String payload = info.getLyrics();
                LyricsRepository.POOL.execute(() -> {
                    try {
                        final LyricsDocument embedded = LyricsParser.parse(payload, null, LyricsDocument.SOURCE_FILE);
                        if (embedded == null || !(embedded.instrumental || !embedded.isEmpty())) {
                            return;
                        }
                        AndroidUtilities.runOnUIThread(() -> {
                            // Another load owns the panel (the key moved on) or the parse
                            // already landed: drop. The field write keeps the delivery-time
                            // fallback supplied, exactly as the synchronous parse did.
                            if (!TextUtils.equals(parseKey, lyricsKey) || fileLyrics != null) {
                                return;
                            }
                            fileLyrics = embedded;
                            // A walk failure that delivered while the parse was out chose its
                            // end state without the document; the one failure state whose
                            // synchronous end is the file's lyrics is NOT_FOUND (deliverLyrics'
                            // file branch) — apply that shape here. STATE_ERROR (a null lookup)
                            // never showed the file even with the parse synchronous, and the
                            // UNAVAILABLE-without-file corner needs the parse to outlive a
                            // full walk (15 s deadlines vs a 10-50 ms parse) — unreachable in
                            // practice, on record.
                            if (lyricsView.getState() == LyricsView.STATE_NOT_FOUND) {
                                LyricsLog.info("lyrics", "no provider had this track: showing the lyrics in the file");
                                showLyrics(embedded, true);
                            }
                        });
                    } catch (Throwable ignored) {
                        // The fallback is a fallback: a parse failure leaves fileLyrics null,
                        // the same state a file without lyrics has.
                    }
                });
            } else if (info != null) {
                // Sources off: the file is the only lyric and the immediate-show branch below
                // reads it synchronously — the parse stays inline for that path.
                LyricsDocument embedded = LyricsParser.parse(info.getLyrics(), null, LyricsDocument.SOURCE_FILE);
                if (embedded != null && (embedded.instrumental || !embedded.isEmpty())) {
                    fileLyrics = embedded;
                }
            }
        }
        lyricsView.showState(LyricsView.STATE_LOADING);
        applySourceLabel(null);
        if (!LyricsSources.anyEnabled()) {
            // With every source hidden the file is all there is.
            if (fileLyrics != null) {
                LyricsLog.info("lyrics", "online lookups are off: showing the lyrics in the file");
                showLyrics(fileLyrics, true);
            } else {
                lyricsView.showState(LyricsView.STATE_OFFER);
            }
            return;
        }
        LyricsSource.LyricsQuery q = query(mo);
        if (!q.valid()) {
            lyricsView.showState(LyricsView.STATE_NOT_FOUND);
            return;
        }
        // The replay consult (Phase 86 Part B / the record's CP7): MEMORY/store-served lookups
        // below never reach SpotifyCatalog.resolve, so a settled replay would otherwise keep
        // the live chain even with the document on disk. The consult is disk-only off the UI
        // thread — a map miss falls to the track search to learn the id; a cache miss keeps
        // the live chain until the track's next resolve.
        SpotifyCatalog.consultAnalysis(q, PlayerArt.key(mo));
        LyricsRepository.load(q, new LyricsRepository.Callback() {
            @Override
            public void onResult(LyricsRepository.Lookup lookup) {
                if (!TextUtils.equals(key, currentKey)) {
                    return;
                }
                deliverLyrics(lookup);
            }
        });
        // The walk's rows read "Still checking…" from its first moment (the marks are set before
        // the walk hops to its pool thread); a picker left open across a track change tells the
        // truth at once instead of after the first delivery. No-op while the popup is closed.
        syncQuickRows();
    }

    /**
     * The hooks' entry to the panel's own re-ask ({@link #fetchLyrics}): the skeleton, the
     * delivery guards and the pin honoring of the open panel, where a bare repository refresh
     * would only move the repository's last lookup and leave the panel on the old answer.
     */
    public void refetchLyrics() {
        fetchLyrics();
    }

    /** Asks every enabled source again, ignoring the caches. */
    private void fetchLyrics() {
        MessageObject mo = current;
        if (mo == null) {
            return;
        }
        String key = currentKey;
        lyricsView.showState(LyricsView.STATE_LOADING);
        applySourceLabel(null);
        if (!LyricsSources.anyEnabled()) {
            lyricsView.showState(LyricsView.STATE_OFFER);
            return;
        }
        LyricsSource.LyricsQuery q = query(mo);
        if (!q.valid()) {
            lyricsView.showState(LyricsView.STATE_NOT_FOUND);
            return;
        }
        LyricsRepository.refresh(q, new LyricsRepository.Callback() {
            @Override
            public void onResult(LyricsRepository.Lookup lookup) {
                if (!TextUtils.equals(key, currentKey)) {
                    return;
                }
                deliverLyrics(lookup);
            }
        });
        // Same first-moment row sync as loadLyrics: a Retry under an open picker flips every row
        // to "Still checking…" at once (the reader's beats-old-rows call), not after the first
        // delivery lands. No-op while the popup is closed.
        syncQuickRows();
    }

    /** Turns a finished lookup into the panel state the reader sees. */
    private void deliverLyrics(LyricsRepository.Lookup lookup) {
        if (lookup == null) {
            lyricsView.showState(LyricsView.STATE_ERROR);
            return;
        }
        if (lookup.state == LyricsRepository.Lookup.FOUND && lookup.document() != null) {
            boolean pinned = applyPinnedSource(lookup);
            if (!pinned) {
                settleUnservedPin(lookup, true);
            }
            LyricsLog.info("lyrics", "showing " + lookup.source().displayName());
            showLyrics(lookup, pinned);
        } else if (fileLyrics != null) {
            // No provider knew this track, but the file came with lyrics of its own: that is what
            // the fallback is for. Say where they came from rather than looking empty.
            LyricsLog.info("lyrics", "no provider had this track: showing the lyrics in the file");
            settleUnservedPin(lookup, false);
            showLyrics(fileLyrics, true);
        } else if (lookup.state == LyricsRepository.Lookup.NOT_FOUND) {
            settleUnservedPin(lookup, false);
            lyricsLookup = null;
            lyricsView.showState(LyricsView.STATE_NOT_FOUND);
            applySourceLabel(null);
        } else {
            lyricsLookup = null;
            lyricsView.showState(LyricsView.STATE_ERROR);
            applySourceLabel(null);
        }
        // The quick picker's rows follow the pin and the last lookup's status: sync with every
        // delivery, so a " · showing" suffix moves the moment a new answer lands and a pin the
        // fallback dropped reads Automatic again — not on the next open.
        syncQuickRows();
    }

    /**
     * A final delivery that left the pin unserved: the pinned source's own attempt decides what
     * the tap left behind. A miss, or a source that is not configured, is definitive — the pin is
     * a dead row and drops, so the state falls back to Automatic instead of re-asking the same
     * empty answer on every reopen. A failure or a timeout keeps the pin: those are transient,
     * and the reader's intent survives a network blip. When the usual pick is what answered
     * ({@code sayFallback}), the app's own sentence says so as a bulletin — with nothing showing
     * (the not-found and file-lyrics paths) the state itself is the message. A provisional pick
     * may still be replaced and never settles; a source with no attempt on record (turned off
     * since the pin) stays silent and keeps the pin.
     */
    private void settleUnservedPin(LyricsRepository.Lookup lookup, boolean sayFallback) {
        String pinned = PlayerHook.pinnedLyricsSource();
        if (TextUtils.isEmpty(pinned) || lookup.provisional) {
            return;
        }
        for (LyricsSource.Attempt attempt : lookup.attempts) {
            if (!pinned.equals(attempt.sourceId)) {
                continue;
            }
            boolean empty = attempt.outcome == LyricsSource.Attempt.OUTCOME_MISS
                    || attempt.outcome == LyricsSource.Attempt.OUTCOME_DISABLED;
            if (sayFallback && (empty
                    || attempt.outcome == LyricsSource.Attempt.OUTCOME_FAILED
                    || attempt.outcome == LyricsSource.Attempt.OUTCOME_TIMEOUT)) {
                Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
                BulletinFactory.of(root, rp).createSimpleBulletin(
                        getContext().getResources().getDrawable(R.drawable.msg_filled_data_music),
                        PlayerStrings.get("source_fallback")
                                .replace("%s", PlayerHook.lyricsSourceName(pinned))).show();
            }
            if (empty) {
                PlayerHook.clearLyricsSourcePin();
            }
            return;
        }
    }

    /**
     * Switches to the source the reader pinned for this song, when it answered. The pin is the
     * in-memory one ({@link PlayerHook#pinnedLyricsSource}), so a fresh start always loads the
     * cascade's own pick.
     */
    private boolean applyPinnedSource(LyricsRepository.Lookup lookup) {
        String pinned = PlayerHook.pinnedLyricsSource();
        if (TextUtils.isEmpty(pinned)) {
            return false;
        }
        for (int i = 0; i < lookup.ranked.size(); i++) {
            if (pinned.equals(lookup.ranked.get(i).source.id())) {
                lookup.selected = i;
                return true;
            }
        }
        return false;
    }

    /**
     * Switches to one provider's answer, which is what the picker's rows do. False when the
     * panel has no lookup or that provider answered with nothing to show.
     */
    boolean showLyricsSource(String id) {
        LyricsRepository.Lookup lookup = lyricsLookup;
        if (lookup == null || id == null) {
            return false;
        }
        for (int i = 0; i < lookup.ranked.size(); i++) {
            if (id.equals(lookup.ranked.get(i).source.id())) {
                lookup.selected = i;
                showLyrics(lookup, true);
                return true;
            }
        }
        return false;
    }

    /**
     * Back to the cascade's own pick, which is what Automatic means: the best answer the last
     * lookup ranked first, shown at once — a pin lower down the list must not linger on the
     * panel — and later answers may still improve on it, because the reader is no longer
     * holding the panel to any one source. Returns whether there was something to show; a
     * false sends the picker's caller to a re-ask instead.
     */
    boolean showAutomaticLyrics() {
        LyricsRepository.Lookup lookup = lyricsLookup;
        if (lookup == null || lookup.ranked.isEmpty()) {
            return false;
        }
        lookup.selected = 0;
        showLyrics(lookup, true);
        lyricsPickedByReader = false;
        return true;
    }

    /** Re-aims the panel after a delay changed; the document already loaded stays as it is. */
    public void onLyricsTimingChanged() {
        if (showingLyrics() && lyricsView.getState() == LyricsView.STATE_LYRICS) {
            lyricsView.setPosition(lyricsPositionMs());
        }
    }

    /** Re-applies the glow and distance-blur switches to the open panel. The font setters ride
     *  this path too: applyPlayerTypeface is identity-guarded, so the extra runs are no-ops. */
    public void onLyricsLookChanged() {
        if (lyricsView != null) {
            lyricsView.applySettings();
        }
        applyBackgroundStyle();
        reapplySourceLabel();
        applyPlayerTypeface();
    }

    /**
     * Wears the shipped lyric face on the page's text while the slider is Full (Phase 99);
     * otherwise every view goes back to the face the constructor gave it. The weight follows
     * each view's own base: the bold views are the ones the constructor typed with
     * {@code AndroidUtilities.bold()} — an asset face whose style flag reads NORMAL, so the
     * pick is the identity, not {@code getStyle()} — and they wear the shipped bold file, the
     * same face the lyrics' own bold paint draws with, not a synthesized weight. Repeat calls
     * are no-ops: a view whose face already matches is left alone, and a recycled page picks
     * the mode up at bind (the constructor's call).
     */
    public void applyPlayerTypeface() {
        boolean full = PlayerConfig.getLyricsFontMode() == PlayerConfig.FONT_MODE_FULL;
        Typeface shippedRegular = full ? PlayerConfig.playerTypeface() : null;
        Typeface shippedBold = full ? PlayerConfig.playerTypefaceBold() : null;
        boolean timesChanged = false;
        for (int i = 0; i < marqueeTypefaceViews.length; i++) {
            MarqueeTextView view = marqueeTypefaceViews[i];
            Typeface base = marqueeBaseFaces[i];
            Typeface target;
            if (shippedRegular == null) {
                target = base;
            } else {
                target = base == AndroidUtilities.bold() ? shippedBold : shippedRegular;
            }
            // Identity-guarded inside, and it rebuilds the marquee's layout + wakes the loop.
            view.setTypeface(target);
        }
        for (int i = 0; i < typefaceViews.length; i++) {
            TextView view = typefaceViews[i];
            Typeface base = baseTypefaces[i];
            Typeface target;
            if (shippedRegular == null) {
                target = base;
            } else {
                target = base == AndroidUtilities.bold() ? shippedBold : shippedRegular;
            }
            if (view.getTypeface() != target) {
                view.setTypeface(target);
                if (view == timeNow || view == timeLeft) {
                    timesChanged = true;
                }
            }
        }
        // The canvas-drawn texts the reader brought under Full: the Queue button's label and
        // the cover overlay's badge numeral. Each class keeps its own weight treatment and
        // re-measures on its next draw.
        queueButton.setCustomTypeface(shippedBold);
        coverControls.setCustomTypeface(shippedRegular);
        if (timesChanged && landscapeLook) {
            // The landscape bar's side insets are the times' text widths, re-read on every
            // landscape measure (measureLandscape) — the family swap re-fits them with one
            // layout pass, the same re-fit updateTimes runs on a digit-count change.
            layout.requestLayout();
        }
    }

    /**
     * Rebuilds the source label from the document currently shown, so flipping the show-source
     * switch on an open panel hides or restores the row at once, without a refetch or a
     * "Searching for lyrics…" flash. The lookup path's label is setCredit's credit logic; the file
     * path nulls {@link #lyricsLookup}, so the file variants are what restore. Any state without a
     * label to show (loading, error, not found, no document yet) re-routes through the helper with
     * null, which is today's empty-slot behaviour — and under the switch it keeps the row hidden.
     */
    private void reapplySourceLabel() {
        LyricsDocument document = lastShownDocument;
        CharSequence label = null;
        int state = lyricsView != null ? lyricsView.getState() : LyricsView.STATE_LOADING;
        if (document != null && (state == LyricsView.STATE_LYRICS
                || state == LyricsView.STATE_INSTRUMENTAL)) {
            if (lyricsLookup != null) {
                if (document.instrumental) {
                    LyricsDocument.Attribution attribution = document.attribution();
                    String provider = attribution.provider != null
                            ? attribution.provider : document.source;
                    label = PlayerStrings.format("source_instrumental", provider);
                } else {
                    String credit = lyricsLookup.attributionLine();
                    if (TextUtils.isEmpty(credit)) {
                        LyricsDocument.Attribution attribution = document.attribution();
                        credit = attribution.provider != null
                                ? attribution.provider : document.source;
                    }
                    label = PlayerStrings.format(
                            document.isTimed() ? "source_synced" : "source_plain", credit);
                }
            } else if (document.instrumental) {
                label = PlayerStrings.get("source_instrumental_file");
            } else {
                label = PlayerStrings.get(document.isTimed()
                        ? "source_synced_file" : "source_plain_file");
            }
        }
        applySourceLabel(label);
    }

    /**
     * Ends the translating note and re-derives the label the panel's state calls for — the same
     * derivation the two showLyrics paths make through {@link #reapplySourceLabel}, so every
     * callback exit (a swap, a failure, a stale pass) hands the label back to the document on
     * screen instead of leaving the note up.
     */
    private void refreshSourceLabel() {
        translationNoteShowing = false;
        reapplySourceLabel();
    }

    /**
     * Writes the translating note into the source-label row and holds it there against the
     * derived writes, so a pass that takes a second or more is visible from the moment it starts.
     * Only alive while the show-source switch is on — off, the row does not exist (a half-size
     * blank slot carries nothing), and the bulletin keeps a manual tap informed instead.
     */
    private void showTranslationNote(CharSequence text) {
        if (!PlayerConfig.isLyricsShowSource()) {
            return;
        }
        translationNoteShowing = true;
        sourceView.setText(text);
    }

    /**
     * Every write to the source label goes through here, so a state change can never put text
     * back while the show-source switch is off. Off, the text goes but the row keeps a half-size
     * blank slot — the reader tried the collapsed row (the wave's crest sat too close to the
     * lyrics) and the full 16 dp slot (too far) and picked the balance between them; on, this is
     * exactly the unswitched behaviour, including the null-text states still holding their full
     * slot.
     */
    private void applySourceLabel(CharSequence text) {
        if (translationNoteShowing) {
            // While the translating note is up, the settle's credit cannot bury it mid-pass; a
            // null write (a state reset, loadLyrics's clearing line) ends the note and falls
            // through, so the next derived label starts from a clean slate.
            if (text == null) {
                translationNoteShowing = false;
            } else {
                return;
            }
        }
        boolean show = PlayerConfig.isLyricsShowSource();
        sourceView.setText(show ? text : null);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) sourceView.getLayoutParams();
        int height = dp(show ? 16 : 8);
        int topMargin = dp(show ? 8 : 4);
        if (lp.height != height || lp.topMargin != topMargin) {
            lp.height = height;
            lp.topMargin = topMargin;
            sourceView.setLayoutParams(lp);
        }
    }

    /** How good a document's timing is, the same scale the cascade ranks on. */
    private static int rankOf(LyricsDocument document) {
        if (document == null) {
            return 0;
        }
        if (document.instrumental) {
            return 2;
        }
        if (LyricsDocument.SYLLABLE.equals(document.syncType)) {
            return 3;
        }
        return LyricsDocument.LINE.equals(document.syncType) ? 2 : 1;
    }

    private void showLyrics(LyricsRepository.Lookup lookup) {
        showLyrics(lookup, false);
    }

    /**
     * @param deliberate true when the reader asked for this answer (the chip, a pin), so it is
     *                   shown even when another answer of the same timing is already up. The walk's
     *                   own deliveries pass false: a settled lookup that names an equally good
     *                   source in a later place must not throw away the document being read.
     */
    private void showLyrics(LyricsRepository.Lookup lookup, boolean deliberate) {
        LyricsDocument document = lookup.document();
        if (deliberate) {
            // The chip and the pin are the reader's own choice, so nothing that arrives later may
            // take the panel away from them.
            lyricsPickedByReader = true;
        }
        if (document == null) {
            lyricsLookup = lookup;
            lyricsView.showState(LyricsView.STATE_NOT_FOUND);
            return;
        }
        // A better-placed source takes an equal-rank tie even after the fact: the order is the
        // reader's own and fixed for the session, and this is how a Spicy answer that lands a moment
        // after a slower provider's still wins the panel. Because it can only ever move towards the
        // front of the order, it happens once per pair of sources rather than in a loop.
        boolean betterPlace = !lyricsPickedByReader && lookup.source() != null
                && lastShownSource != null
                && LyricsRepository.placeOf(lookup.source())
                < LyricsRepository.placeOf(lastShownSource);
        // The panel also has to be showing it: after a retry it is on the skeleton, and holding the
        // old answer there would leave the reader looking at placeholder bars.
        if (!deliberate && !betterPlace && lastShownDocument != null
                && lastShownDocument != document
                && rankOf(document) <= rankOf(lastShownDocument)
                && lyricsView.getState() == LyricsView.STATE_LYRICS) {
            // Keep the answer on screen; point the selection at it so the chip still walks the
            // settled list from where the reader actually is.
            int keep = -1;
            for (int i = 0; i < lookup.ranked.size(); i++) {
                LyricsDocument ranked = lookup.ranked.get(i).document;
                // A translated panel shows the engine's rebuild, which is never in the ranked
                // list — the original it was built from is. Matching it keeps the translated
                // lines up while the chip and credit still refresh; the variant guard in
                // translateNow stops the follow-up ask a moment later.
                if (ranked == lastShownDocument || ranked == translationDoneFor) {
                    keep = i;
                    break;
                }
            }
            if (keep >= 0) {
                lookup.selected = keep;
                lyricsLookup = lookup;
                setCredit(lookup, lastShownDocument);
                maybeTranslateOnArrival();
                return;
            }
        }
        lyricsLookup = lookup;
        // Phase 133: the session hold answers before the view is handed anything — the same
        // song's round trip comes back already translated, no pass, no note, no cache read. The
        // credit still runs over the source document (the translation is not a source), and the
        // postconditions are the engine delivery's own, so every later visitor sees a
        // pass-answered panel.
        LyricsDocument held = heldTranslationOf(document);
        if (held != null) {
            boolean variantUp = lastShownDocument == held
                    && lyricsView.getState() == LyricsView.STATE_LYRICS;
            translationDoneFor = document;
            translatedVariant = held;
            lastShownDocument = held;
            lastShownSource = lookup.source();
            if (!variantUp) {
                lyricsView.setLyrics(held, lyricsPositionMs());
                MessageObject mo = current;
                if (mo != null) {
                    lyricsView.setTrack(mo);
                }
            }
            setCredit(lookup, document);
            applyTranslationGate();
            return;
        }
        // The cascade streams its first hit and then the settled lookup; when both carry the same
        // document the panel already shows it, so only the chip and the credit are refreshed. The
        // state has to agree as well — state on the skeleton means the document is not up, so it
        // has to be handed to the view again.
        boolean alreadyShown = lastShownDocument == document
                && lyricsView.getState() == LyricsView.STATE_LYRICS;
        lastShownDocument = document;
        lastShownSource = lookup.source();
        LyricsDocument.Attribution attribution = document.attribution();
        if (document.instrumental) {
            lyricsView.showState(LyricsView.STATE_INSTRUMENTAL);
            String provider = attribution.provider != null ? attribution.provider : document.source;
            applySourceLabel(PlayerStrings.format("source_instrumental", provider));
            return;
        }
        if (!alreadyShown) {
            lyricsView.setLyrics(document, lyricsPositionMs());
            MessageObject mo = current;
            if (mo != null) {
                lyricsView.setTrack(mo);
            }
        }
        setCredit(lookup, document);
        maybeTranslateOnArrival();
    }

    /** The footer's "Synced to …" line for the answer currently up. */
    private void setCredit(LyricsRepository.Lookup lookup, LyricsDocument document) {
        LyricsDocument.Attribution attribution = document.attribution();
        String credit = lookup.attributionLine();
        if (TextUtils.isEmpty(credit)) {
            credit = attribution.provider != null ? attribution.provider : document.source;
        }
        applySourceLabel(PlayerStrings.format(
                document.isTimed() ? "source_synced" : "source_plain", credit));
    }

    // --- Translation (Phase 51) ---------------------------------------------------------------

    /**
     * The Phase 133 warm path: the session hold answers for the current track before the view is
     * handed anything. Returns the translated variant when the hold carries rows whose recorded
     * hash matches the arriving document's and whose target is still the configured one, or null
     * when the normal path — maybeTranslateOnArrival's pass — must run. The guards mirror
     * translateNow's own quiet ends: an instrumental, a busy pass, the consent off, a document
     * already covered (the variant, the pass's mark, source-shipped rows) all fall through, so a
     * hold answer can only ever replace work the pass would have started anyway. The caller
     * leaves the same postconditions an engine delivery leaves (translationDoneFor/
     * translatedVariant, the swap, the gate), so every later visitor — translateNow's guards, a
     * settings change, a re-toggle — sees a pass-answered panel.
     */
    private LyricsDocument heldTranslationOf(LyricsDocument document) {
        if (document == null || document.instrumental || translationBusy
                || !PlayerConfig.isShowTranslation()) {
            return null;
        }
        if (document == translatedVariant || document == translationDoneFor
                || hasTranslations(document)) {
            return null;
        }
        String[] rows = TranslationHold.get(currentKey, document);
        if (rows == null) {
            return null;
        }
        // The serve logs itself (1.12.391): the hold path is otherwise invisible in the Logs
        // page — no pass runs, no note shows — and a "took a while" report needs to know
        // whether the hold answered or an engine pass did.
        LyricsLog.info("translate", "answered from the session hold: "
                + countNonNull(rows) + " of " + document.lines.size() + " lines");
        return document.withTranslations(rows);
    }

    /**
     * Document arrival: translate under the song's effective answer. The automatic switch sends
     * without asking; otherwise the per-song toggle does — a translation is a one-shot side-fill
     * over one document object, so every fresh document object (a new song, a reopened sheet, a
     * back/forward revisit) arrives untranslated and has to be asked for again (the override
     * survives the close since Phase 81; only a different song's load kills it). The engine's
     * cache answers a revisit of the same song instantly, and nothing here clears the lyrics
     * store.
     */
    private void maybeTranslateOnArrival() {
        if (!PlayerConfig.isShowTranslation()) {
            return;
        }
        // An override-driven send is a display send with the sheet's own consent; "automatic" is
        // reserved for the standing consent with no per-song answer, so the guard bypass and the
        // log label keep their meaning.
        translateNow(PlayerConfig.isAutoDriving() ? "automatic" : "display");
    }

    /**
     * Pushes the measure gate without restomping the whole look (Phase 73): the gate is fed by
     * the three applySettings() sites, so an automatic pass landing while it is off would swap
     * translation rows in that the measure then hides — escaped before only because the
     * persisted flag tended to be on. The menu tap and the auto flip already ride
     * applyLyricLook(); the track-change reset and the engine's swap call this narrow helper so
     * a mid-animation state change does not restomp the look.
     */
    private void applyTranslationGate() {
        lyricsView.setShowTranslation(PlayerConfig.isShowTranslation());
    }

    /**
     * Translates the panel's song under the current settings and swaps the result in. The guards
     * pair the document the last pass covered ({@link #translationDoneFor}) with the variant it
     * swapped in ({@link #translatedVariant}): a settled lookup redelivering the answer must not
     * re-ask for the engine's own rebuild, while a settings change must re-translate it.
     *
     * <p>Consent posture: a request sends the lyrics to the picked provider. Automatic mode and
     * the per-song toggle were both chosen by the reader for the song on screen — an
     * override-driven arrival send is a display send with the sheet's own consent, and
     * "automatic" is reserved for the standing consent with no per-song answer standing.
     * Nothing here asks again.
     */
    public void translateNow(String reason) {
        LyricsDocument document = lastShownDocument;
        if (document == null) {
            // Phase 133 follow-up: the 3-dot tap can land while the lyrics are not loaded — the
            // sheet sits on the cover side after a track change, and the lyrics page loads only
            // when reached. The tap used to die here silently: the per-song answer was set, but
            // no hold serve, no engine pass, no Google fallback, nothing — the reader's "it
            // doesn't even do the fallback". Load now; the arrival carries the answer (the
            // override the tap just set) into maybeTranslateOnArrival, and the hold or the
            // engine takes it from there. A load already in flight early-returns here and is
            // picked up by its own arrival.
            LyricsLog.info("translate", reason + ": the lyrics are not loaded yet - loading them first");
            loadLyrics();
            return;
        }
        if (document.instrumental || translationBusy || document == translationDoneFor) {
            return;
        }
        boolean settings = "settings".equals(reason);
        if (!settings && document == translatedVariant) {
            // The panel already shows the engine's own work; a redelivery must not re-ask.
            return;
        }
        if (document != translatedVariant && hasTranslations(document)) {
            // The source shipped its own translations; the panel is already showing them.
            translationDoneFor = document;
            return;
        }
        if (!PlayerConfig.isShowTranslation() && !"automatic".equals(reason)
                && !"manual".equals(reason) && !"menu".equals(reason) && !settings) {
            // The display is off and nobody asked: nothing is sent until the reader wants it.
            return;
        }
        // Phase 133: the session hold answers a toggle or a re-ask for a song translated earlier
        // this session — the same swap an engine delivery leaves, no pass, no note, no bulletin.
        // refreshSourceLabel rides the swap like it rides a delivery: a pass that just failed
        // leaves its note up in the 2.5 s restore window (busy is already false), and an instant
        // hold answer must not sit under a stale "Translation failed".
        String[] held = TranslationHold.get(currentKey, document);
        if (held != null) {
            // Same self-log as the arrival path: a hold serve is otherwise silent, and the
            // Logs page must be able to tell it from an engine pass.
            LyricsLog.info("translate", "answered from the session hold: "
                    + countNonNull(held) + " of " + document.lines.size() + " lines");
            translationDoneFor = document;
            LyricsDocument translated = document.withTranslations(held);
            translatedVariant = translated;
            lastShownDocument = translated;
            lyricsView.swapTranslations(translated);
            applyTranslationGate();
            refreshSourceLabel();
            return;
        }
        LyricsLog.info("translate", reason + ": asking " + PlayerConfig.getTranslationProvider()
                + " for " + PlayerConfig.getTranslationTarget());
        if ("menu".equals(reason)) {
            // Only the 3-dot tap gets the bulletin: it is the one trigger with no other sign,
            // and it fires after the guards, so an already-covered song stays quiet. The
            // Drawable overload is the one that takes a plain vector — the int overload wants a
            // raw TGS and would draw nothing for a drawable id.
            Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
            BulletinFactory.of(root, rp).createSimpleBulletin(
                    getContext().getResources().getDrawable(R.drawable.msg_translate),
                    PlayerStrings.get("translate_started")).show();
        }
        translationBusy = true;
        translationNoteSeq++;
        showTranslationNote(PlayerStrings.get("translate_started"));
        final LyricsDocument asked = document;
        // The track's names ride along for Genius's search (GeniusTranslationSource files its
        // pages under them); the bound MessageObject is the same song the document came from.
        String title = current != null ? current.getMusicTitle(false) : null;
        String artist = current != null ? current.getMusicAuthor(false) : null;
        TranslationEngine.request(document, title, artist, (perLine, stale, origin) ->
                AndroidUtilities.runOnUIThread(() -> {
                    translationBusy = false;
                    if (PlayerSheet.instance != this) {
                        return;
                    }
                    if (stale) {
                        // The track or the translation settings moved under the pass; ask again
                        // once against the current ones. Only a further settings change can
                        // stale the retry, so this cannot loop.
                        translationDoneFor = null;
                        translatedVariant = null;
                        refreshSourceLabel();
                        translateNow(reason);
                        return;
                    }
                    boolean stillOurs = lastShownDocument == asked
                            || (translationDoneFor == asked
                                && lastShownDocument == translatedVariant);
                    if (!stillOurs) {
                        // The panel moved on under the pass — a fast track change, a
                        // better-placed source winning — and the answer belongs to a song that
                        // is no longer up. (The pass's own variant still counts as ours: the
                        // engine answers twice when the Genius rows land after the machine ones,
                        // and the second delivery swaps over the first's rebuild.) Ask for what
                        // is on screen now instead of dropping the pass; the guards above keep
                        // an already-covered document quiet.
                        refreshSourceLabel();
                        translateNow(reason);
                        return;
                    }
                    if (perLine == null) {
                        translationDoneFor = null;
                        translatedVariant = null;
                        // The note turns into the failure, then the credit comes back — unless
                        // another pass started in the meantime, whose note must stay.
                        final int seq = translationNoteSeq;
                        showTranslationNote(PlayerStrings.get("translate_failed"));
                        AndroidUtilities.runOnUIThread(() -> {
                            if (PlayerSheet.instance == this && translationNoteSeq == seq) {
                                refreshSourceLabel();
                            }
                        }, 2500);
                        return;
                    }
                    translationDoneFor = asked;
                    boolean any = false;
                    for (String line : perLine) {
                        if (line != null) {
                            any = true;
                            break;
                        }
                    }
                    if (!any) {
                        // The song is in the target language — the engine logged why. The panel
                        // stays as it is.
                        refreshSourceLabel();
                        return;
                    }
                    // Phase 133: the answer joins the session hold — the same track's reopen
                    // swaps it in before the view, no pass. All-null answers never reach here,
                    // so the hold only ever carries real rows. The origin stamps who actually
                    // made them — a fallback delivery stamps Google even though Gemini was
                    // asked, so the next arrival retries Gemini instead of replaying the
                    // fallback (the reader's rule).
                    TranslationHold.put(currentKey, asked, origin, perLine);
                    LyricsDocument translated = asked.withTranslations(perLine);
                    translatedVariant = translated;
                    lastShownDocument = translated;
                    lyricsView.swapTranslations(translated);
                    // The gate follows the state: whatever the pass swapped in is shown only
                    // under the song's effective answer (Phase 73).
                    applyTranslationGate();
                    refreshSourceLabel();
                }));
    }

    /**
     * The target, the provider or the key moved (PlayerHook): forget the document the last pass
     * covered and, when the display is on, re-translate at once. The document itself is untouched,
     * so the lyrics store needs no clearing. {@link #translatedVariant} is deliberately kept: the
     * on-screen rebuild is the engine's own work, and the "settings" reason in translateNow is
     * what re-translates it — clearing the field would make hasTranslations mistake the engine's
     * rows for source-shipped ones and refuse. A fresh swap overwrites the field anyway.
     */
    public void onTranslationSettingsChanged() {
        translationDoneFor = null;
        if (PlayerConfig.isShowTranslation()) {
            translateNow("settings");
        }
    }

    /** True when any line of the document already carries a translation. */
    private static boolean hasTranslations(LyricsDocument document) {
        for (LyricsDocument.LyricsLine line : document.lines) {
            if (!TextUtils.isEmpty(line.translation)) {
                return true;
            }
        }
        return false;
    }

    /** The hold serve's readout — how many of the rows actually carry a translation. */
    private static int countNonNull(String[] rows) {
        int count = 0;
        if (rows != null) {
            for (String row : rows) {
                if (row != null) {
                    count++;
                }
            }
        }
        return count;
    }

    /** Embedded file lyrics: no provider, no other answer to switch to. */
    private void showLyrics(LyricsDocument document, boolean fromFile) {
        lyricsLookup = null;
        lastShownDocument = document;
        lastShownSource = null;
        if (document == null || (document.isEmpty() && !document.instrumental)) {
            lyricsView.showState(LyricsView.STATE_NOT_FOUND);
            return;
        }
        if (document.instrumental) {
            lyricsView.showState(LyricsView.STATE_INSTRUMENTAL);
            applySourceLabel(PlayerStrings.get("source_instrumental_file"));
            return;
        }
        // Phase 133: the session hold answers before the view is handed anything — a revisited
        // file-lyrics document comes back already translated, no pass, no note. The file label
        // and the gate still run, over the variant.
        LyricsDocument held = heldTranslationOf(document);
        if (held != null) {
            translationDoneFor = document;
            translatedVariant = held;
            lastShownDocument = held;
            lyricsView.setLyrics(held, lyricsPositionMs());
            MessageObject mo = current;
            if (mo != null) {
                lyricsView.setTrack(mo);
            }
            applySourceLabel(PlayerStrings.get(document.isTimed()
                    ? "source_synced_file" : "source_plain_file"));
            applyTranslationGate();
            return;
        }
        lyricsView.setLyrics(document, lyricsPositionMs());
        MessageObject mo = current;
        if (mo != null) {
            lyricsView.setTrack(mo);
        }
        applySourceLabel(PlayerStrings.get(document.isTimed()
                ? "source_synced_file" : "source_plain_file"));
        maybeTranslateOnArrival();
    }

    private void openQueue() {
        android.app.Activity act = activity != null ? activity : AndroidUtilities.findActivity(getContext());
        Context ctx = act != null ? act : getContext();
        try {
            new PlayerQueueSheet(ctx, colors, resourcesProvider).show();
        } catch (Throwable ignored) {
        }
    }

    private void openClassic() {
        dismissImmediately();
        android.app.Activity act = activity != null ? activity : AndroidUtilities.findActivity(getContext());
        if (act != null) {
            PlayerHook.allowClassicPlayer = true;
            try {
                new AudioPlayerAlert(act, resourcesProvider).show();
            } finally {
                PlayerHook.allowClassicPlayer = false;
            }
        }
    }

    private void openPluginSettings() {
        dismissImmediately();
        try {
            Class<?> psCls = Class.forName("com.exteragram.messenger.plugins.ui.PluginSettingsActivity");
            Class<?> pcCls = Class.forName("com.exteragram.messenger.plugins.PluginsController");
            Object controller = pcCls.getMethod("getInstance").invoke(null);
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) pcCls.getMethod("getPlugins").invoke(controller);
            if (map != null) {
                // This dex serves BOTH channels (the Phase 131 split): the dev build runs as
                // "crescendo-dev", the public one as "crescendo" — only Python knows which id
                // it registered under, and it hands it over at load (PlayerHook.setChannelId,
                // Phase 151). The lookup opens the RUNNING channel's own page: the Phase 134
                // fix's stated intent, whose hardcoded dev-first order grabbed the disabled
                // sibling's page when the public build ran (the mirrored empty-page report).
                // The og order stays as the fallback for a lookup before the bridge spoke.
                Object plugin = PlayerHook.channelPluginId == null
                        ? null : map.get(PlayerHook.channelPluginId);
                if (plugin == null) {
                    plugin = map.get("crescendo-dev");
                }
                if (plugin == null) {
                    plugin = map.get("crescendo");
                }
                if (plugin != null) {
                    BaseFragment fragment = (BaseFragment) psCls.getConstructor(plugin.getClass()).newInstance(plugin);
                    LaunchActivity la = LaunchActivity.instance;
                    if (la != null) {
                        la.presentFragment(fragment);
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            try {
                Class<?> paCls = Class.forName("com.exteragram.messenger.plugins.ui.PluginsActivity");
                BaseFragment fragment = (BaseFragment) paCls.newInstance();
                LaunchActivity la = LaunchActivity.instance;
                if (la != null) {
                    la.presentFragment(fragment);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * The tint an active menu row wears, replacing the old tick: the same accent the player
     * uses everywhere else. On a colourless cover the palette greys itself on purpose, so
     * accent there reads as "the icon stayed grey" — the theme accent the plugin themes a
     * no-cover song from steps in instead, and the rest of the player keeps its grey. The
     * Phase 76 divergence, kept under the new role set (the reader's 2026-11-05 call).
     */
    private int menuActiveColor() {
        return colors.neutral
                ? PlayerColors.fromSeed(PlayerColors.fallbackSeed(resourcesProvider), colors.dark, false).accent
                : colors.accent;
    }

    /**
     * The queue row's hold menu (Phase 107 Part E, the app's showTrackOptions :1858-1897
     * ported into the ItemOptions shape our 3-dots menus already use): the own saved-music
     * list gets Forward/Share, Save to music and Delete; a chat's rows get the Save-to
     * swipeback group, Forward/Share and Show in chat. Every item keeps the app's own gate —
     * noforwards strips the share-family rows, a no-id row loses Show in chat — so the menu
     * shrinks, never breaks. Our divergence from the app's trigger stands (decision 7): the
     * hold opens this on every row, the app's own-list rows answer nothing (their drag handle
     * lived there).
     */
    @Override
    public void onQueueRowMenu(View anchor, MessageObject mo) {
        if (mo == null || activity == null || queuePanel == null) {
            return;
        }
        boolean noForwards = PlayerActions.noForwards(mo);
        Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
        ItemOptions o = ItemOptions.makeOptions(container, rp, anchor, true, false, true);
        if (queuePanel.isMyList()) {
            if (!noForwards) {
                o.add(R.drawable.msg_forward, getString(R.string.Forward), () -> {
                    o.dismiss();
                    PlayerActions.forward(activity, mo);
                });
                o.add(R.drawable.msg_shareout, getString(R.string.ShareFile), () -> {
                    o.dismiss();
                    PlayerActions.share(activity, mo);
                });
                o.add(R.drawable.menu_download_round, getString(R.string.SaveToMusic), () -> {
                    o.dismiss();
                    PlayerActions.saveToMusic(activity, mo, root, rp);
                });
            }
            o.add(R.drawable.msg_delete, getString(R.string.Delete), true, () -> {
                o.dismiss();
                PlayerActions.saveToProfile(mo, false, error -> {
                    if (error == null) {
                        AndroidUtilities.runOnUIThread(() -> queuePanel.update());
                    }
                });
            });
        } else {
            if (!noForwards) {
                ItemOptions sub = o.makeSwipeback();
                sub.add(R.drawable.ic_ab_back, getString(R.string.Back), o::closeSwipeback);
                sub.addGap();
                sub.addIf(!PlayerActions.isSavedToProfile(mo), R.drawable.left_status_profile, getString(R.string.AudioSaveToMyProfile), () -> {
                    o.dismiss();
                    PlayerActions.saveToProfile(mo, true, error -> {
                        if (error == null) {
                            AndroidUtilities.runOnUIThread(() -> queuePanel.update());
                        }
                    });
                });
                sub.add(R.drawable.msg_saved, getString(R.string.AudioSaveToSavedMessages), () -> {
                    o.dismiss();
                    PlayerActions.forwardTo(activity, mo, UserConfig.getInstance(mo.currentAccount).getClientUserId());
                });
                sub.add(R.drawable.menu_download_round, getString(R.string.AudioSaveToMusicFolder), () -> {
                    o.dismiss();
                    PlayerActions.saveToMusic(activity, mo, root, rp);
                });
                sub.addGap();
                sub.addText(getString(R.string.AudioSaveToInfo), 12, dp(200));
                o.add(R.drawable.msg_stories_save, getString(R.string.AudioSaveTo), () -> o.openSwipeback(sub));
                if (o.getLast() != null) {
                    o.getLast().setRightIcon(R.drawable.msg_arrowright);
                }
                o.add(R.drawable.msg_forward, getString(R.string.Forward), () -> {
                    o.dismiss();
                    dismissImmediately();
                    PlayerActions.forward(activity, mo);
                });
                o.add(R.drawable.msg_shareout, getString(R.string.ShareFile), () -> {
                    o.dismiss();
                    PlayerActions.share(activity, mo);
                });
            }
            o.addIf(mo.getId() > 0, R.drawable.msg_message, getString(R.string.ShowInChat), () -> {
                o.dismiss();
                dismissImmediately();
                PlayerActions.showInChat(activity, mo);
            });
        }
        o.setGravity(LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT);
        o.setDismissOnMoveOutside(true);
        presentPopup(o);
    }

    private void showMenu(View anchor) {
        MessageObject mo = current;
        if (mo == null || activity == null) {
            return;
        }
        boolean noForwards = PlayerActions.noForwards(mo);
        Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
        // The column outgrows a landscape window mid-list (it clipped at karaoke in the first
        // walk): the host's own scroll wrap keeps every row reachable. The flag has to ride the
        // constructor — ItemOptions.init() reads it while building the popup layout, so a
        // post-construction write is dead (1.12.187's fix never scrolled; the audit's Q2).
        // swipeback keeps the 4-arg call's true (parity — that argument was never the scroll),
        // shownFromBottom its hardcoded false. Walk r1 of Phase 143 made every menu scroll in
        // BOTH looks (the flag was landscapeLook — the 143 build's taller menu clipped in
        // portrait too); a fitting column never scrolls, the wrap is invisible there.
        ItemOptions o = ItemOptions.makeOptions(container, rp, anchor, true, false, true);
        if (!noForwards) {
            ItemOptions sub = o.makeSwipeback();
            sub.add(R.drawable.ic_ab_back, getString(R.string.Back), o::closeSwipeback);
            sub.addGap();
            sub.addIf(!PlayerActions.isSavedToProfile(mo), R.drawable.left_status_profile, getString(R.string.AudioSaveToMyProfile), () -> {
                o.dismiss();
                toggleProfile();
            });
            sub.add(R.drawable.msg_saved, getString(R.string.AudioSaveToSavedMessages), () -> {
                o.dismiss();
                PlayerActions.forwardTo(activity, mo, UserConfig.getInstance(mo.currentAccount).getClientUserId());
            });
            sub.add(R.drawable.menu_download_round, getString(R.string.AudioSaveToMusicFolder), () -> {
                o.dismiss();
                PlayerActions.saveToMusic(activity, mo, root, rp);
            });
            sub.addGap();
            sub.addText(getString(R.string.AudioSaveToInfo), 12, dp(200));
            o.add(R.drawable.msg_stories_save, getString(R.string.AudioSaveTo), () -> o.openSwipeback(sub));
            if (o.getLast() != null) {
                o.getLast().setRightIcon(R.drawable.msg_arrowright);
            }
            o.add(R.drawable.msg_forward, getString(R.string.Forward), () -> {
                o.dismiss();
                dismissImmediately();
                PlayerActions.forward(activity, mo);
            });
        } else {
            o.add(R.drawable.menu_download_round, getString(R.string.AudioSaveToMusicFolder), () -> {
                o.dismiss();
                PlayerActions.saveToMusic(activity, mo, root, rp);
            });
        }
        o.add(R.drawable.msg_shareout, getString(R.string.ShareFile), () -> {
            o.dismiss();
            PlayerActions.share(activity, mo);
        });
        o.addIf(mo.getId() > 0, R.drawable.msg_message, getString(R.string.ShowInChat), () -> {
            o.dismiss();
            dismissImmediately();
            PlayerActions.showInChat(activity, mo);
        });
        // The row keeps a ref: the landscape Speed row lands between this add and the tint
        // read, and getLast() would tint Speed with the equalizer's state (the reader's
        // 2026-11-01 report).
        final ActionBarMenuSubItem[] eqRow = new ActionBarMenuSubItem[1];
        o.add(R.drawable.settings_sounds, PlayerStrings.get("equalizer"), () -> {
            o.dismiss();
            openEqualizer();
        });
        eqRow[0] = o.getLast();
        if (landscapeLook) {
            // Landscape-only Speed (the held branch 1.12.118): the cover's overlay carries the
            // queue, so a menu row would duplicate it, and the portrait row's Speed button is
            // not laid out on the landscape page. Its active state rides the same tint: any
            // speed off 1x is on, exactly like the portrait button's test. Phase 143 Part B
            // swapped the tap from our PlayerSpeedSheet to the app's quick speed popup —
            // portrait's Speed button keeps the sheet. The walk r3 call added the live speed
            // as the row's subtext — the same "0.##×" the portrait button prints, always
            // shown, through the native subtext overload (the timer row's idiom).
            String speedLabel = speedFormat().format(MediaController.getInstance().getPlaybackSpeed(true)) + "×";
            o.add(PlayerIcon.stroke(PlayerIcon.SPEED, 20), PlayerStrings.get("speed"), () -> {
                o.dismiss();
                openSpeedMenu(anchor);
            });
            o.getLast().setSubtext(speedLabel);
            if (Math.abs(MediaController.getInstance().getPlaybackSpeed(true) - 1f) > 0.01f) {
                o.getLast().setIconColor(menuActiveColor());
            }
        }
        // The equalizer row only opens the sheet, but it knows its own state, so an active
        // one reads by the tint like the karaoke and translate rows do — fresh at every open.
        if (PlayerConfig.isEqEnabled()) {
            eqRow[0].setIconColor(menuActiveColor());
        }
        // Karaoke beside the equalizer — the audio-effect rows grouped together, before the
        // lyric tools. The tint reads the per-song flag so re-opening the menu shows the
        // state; the tap opens the popup the way the delay entry does.
        o.add(R.drawable.input_mic_remix, PlayerStrings.get("karaoke"), () -> {
            o.dismiss();
            openKaraoke(anchor);
        });
        if (PlayerHook.isKaraokeOn()) {
            o.getLast().setIconColor(menuActiveColor());
        }
        // The lyric tools are entries in their own name, not one row deep: the picker for what
        // this song shows, the delay for where the highlight sits. Which sources run at all,
        // and in what order, is the organizer's business — the picker's configure row opens it.
        o.add(R.drawable.msg_list, PlayerStrings.get("lyric_sources"), () -> {
            o.dismiss();
            openLyricsSources(anchor);
        });
        // The clock-add glyph (Phase 101's icon layer): the delay is a per-track timing nudge,
        // not an information row — msg_info read as the generic "more info" mark. The drawable
        // exists in both the 12.x and 13.1.1 compile jars, so the compat pass stays green.
        o.add(R.drawable.menu_premium_clock_add, PlayerStrings.get("delay_entry"), () -> {
            o.dismiss();
            openLyricsDelay(anchor);
        });
        // The translate toggle sits beside the delay, its icon tint flipped by the tap like
        // the source picker's circle. The answer is per-song (Phase 73): it lands in the
        // session-only override, never the prefs, so it never carries to the next song and
        // the tint always shows the truth for the song on screen. Turning it on with nothing
        // translated yet asks the provider at once — that is the manual entry — and the
        // answer rides the look path, so the lyrics store is never cleared by a toggle. The
        // tint re-reads the config rather than assuming the flip took, the way the source
        // pick does. The row ref lands after the add, so the tap reads it out of a holder.
        final ActionBarMenuSubItem[] translateRow = new ActionBarMenuSubItem[1];
        o.add(R.drawable.msg_translate, PlayerStrings.get("translate_toggle"),
                () -> {
                    // "menu" marks the tap: the pass announces itself with a bulletin as well as
                    // the label note, and the guards keep an already-covered song quiet.
                    PlayerHook.setShowTranslation(!PlayerConfig.isShowTranslation(), "menu");
                    if (translateRow[0] != null) {
                        // The menu stays open, so the icon answers at once: accent when the
                        // flip took, the row's own grey when it did not.
                        translateRow[0].setIconColor(PlayerConfig.isShowTranslation()
                                ? menuActiveColor() : colors.textSecondary);
                    }
                });
        translateRow[0] = o.getLast();
        if (PlayerConfig.isShowTranslation()) {
            translateRow[0].setIconColor(menuActiveColor());
        }
        // The sleep timer (Phase 143, the reference's row) — the walk r1 call moved it here,
        // under the translate row, out of the audio-effect group it first landed in. A
        // playback control in both looks, one slot in this shared builder. The submenu is
        // built first because openSwipeback needs the instance (the save and Details
        // submenus' order), the row second with the arrow. When a timer is armed the
        // remaining time rides the native subtext overload and the row wears the accent tint
        // like the karaoke row. The submenu rows are bare (icon 0) and each tap closes the
        // menu then arms/cancels — the reference's fill_timer_menu shape; a Turn-off row
        // exists only while armed, and the end-of-track tap bulletins only when the arm
        // took (nothing playing is the reference's silent no-op).
        ItemOptions timerSub = o.makeSwipeback();
        timerSub.add(R.drawable.ic_ab_back, getString(R.string.Back), o::closeSwipeback);
        timerSub.addGap();
        if (SleepTimer.isActive()) {
            timerSub.add(0, PlayerStrings.get("timer_off"), SleepTimer.remainingLabel(), () -> {
                o.dismiss();
                SleepTimer.set(0);
                showTimerBulletin(PlayerStrings.get("timer_cancel"));
            });
        }
        for (int minute : SleepTimer.MINUTES) {
            int minutes = minute;
            timerSub.add(0, SleepTimer.label(minutes), () -> {
                o.dismiss();
                SleepTimer.set(minutes);
                showTimerBulletin(PlayerStrings.format("timer_set", SleepTimer.label(minutes)));
            });
        }
        timerSub.add(0, PlayerStrings.get("timer_track"), () -> {
            o.dismiss();
            SleepTimer.set(-1);
            if (SleepTimer.isActive()) {
                showTimerBulletin(PlayerStrings.format("timer_set", PlayerStrings.get("timer_track")));
            }
        });
        String timerRemaining = SleepTimer.remainingLabel();
        if (timerRemaining != null) {
            o.add(R.drawable.msg_autodelete, PlayerStrings.get("timer"), timerRemaining,
                    () -> o.openSwipeback(timerSub));
        } else {
            o.add(R.drawable.msg_autodelete, PlayerStrings.get("timer"), () -> o.openSwipeback(timerSub));
        }
        if (SleepTimer.isActive()) {
            o.getLast().setIconColor(menuActiveColor());
        }
        if (o.getLast() != null) {
            o.getLast().setRightIcon(R.drawable.msg_arrowright);
        }

        // The Details submenu — the app's own pairing: its Details sits in this same post-gap
        // section, directly above Player settings (MusicPlayerSheet :1519-1538), and this is
        // an addition in the app's slot, not a reorder. The submenu is built first because
        // openSwipeback needs the instance (the save submenu's order), the row second with
        // the arrow. The quality rows keep their refs so the probe's refined answer can
        // re-write them in place; the estimates stand until then, and a row with nothing to
        // show hides itself in setDetail.
        ItemOptions details = o.makeSwipeback();
        details.add(R.drawable.ic_ab_back, getString(R.string.Back), o::closeSwipeback);
        details.addGap();
        TrackQuality.Info quality = TrackQuality.get(mo);
        File localFile = PlayerActions.getLocalFile(mo);
        final ActionBarMenuSubItem formatRow = addDetail(o, details, R.drawable.msg_media,
                PlayerStrings.get("details_format"), quality != null ? quality.format : null);
        final ActionBarMenuSubItem bitrateRow = addDetail(o, details, R.drawable.msg_noise_on,
                getString(R.string.Bitrate), quality != null ? quality.formatBitrate() : null);
        final ActionBarMenuSubItem sampleRateRow = addDetail(o, details, R.drawable.msg_tone_on,
                PlayerStrings.get("details_sample_rate"), quality != null ? quality.formatSampleRate() : null);
        final ActionBarMenuSubItem bitDepthRow = addDetail(o, details, R.drawable.menu_quality_hd,
                PlayerStrings.get("details_bit_depth"), quality != null ? quality.formatBitDepth() : null);
        long fileSize = mo.getSize();
        addDetail(o, details, R.drawable.msg_sendfile, getString(R.string.FileSize),
                fileSize > 0 ? AndroidUtilities.formatFileSize(fileSize) : null);
        int duration = (int) mo.getDuration();
        addDetail(o, details, R.drawable.msg2_animations, getString(R.string.Duration),
                duration > 0 ? AndroidUtilities.formatShortDuration(duration) : null);
        addDetail(o, details, R.drawable.msg_log, getString(R.string.FileName),
                FileLoader.getDocumentFileName(mo.getDocument()));
        addDetail(o, details, R.drawable.msg_map, getString(R.string.FilePath),
                localFile != null && localFile.exists() ? localFile.getAbsolutePath() : null);
        // The probe refines the four quality rows when it lands (the app's :1611-1628 shape):
        // a streamed track or an already-cached answer never asks, and if the menu closed
        // first the rows take the write harmlessly — detached views, the app does the same.
        if (quality != null && !quality.probed) {
            TrackQuality.load(mo, refined -> {
                setDetail(formatRow, refined.format);
                setDetail(bitrateRow, refined.formatBitrate());
                setDetail(sampleRateRow, refined.formatSampleRate());
                setDetail(bitDepthRow, refined.formatBitDepth());
            });
        }
        o.add(R.drawable.msg_info, getString(R.string.Details), () -> o.openSwipeback(details));
        if (o.getLast() != null) {
            o.getLast().setRightIcon(R.drawable.msg_arrowright);
        }
        o.add(R.drawable.msg_settings, PlayerStrings.get("settings"), () -> {
            o.dismiss();
            openPluginSettings();
        });
        o.add(R.drawable.msg_filled_data_music, PlayerStrings.get("classic"), () -> {
            o.dismiss();
            openClassic();
        });
        o.setGravity(LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT);
        presentPopup(o);
    }

    /**
     * The sleep timer's bulletins (the set/cancel/fire sentences) — the sheet's own factory,
     * since the sheet is open at every one of these moments: the fire only reaches here
     * through SleepTimer's instance gate, a closed sheet pauses silently. The Drawable
     * overload is the one that takes a plain vector — the int overload wants a raw TGS and
     * would draw nothing for a drawable id (the translate bulletin's note).
     */
    private void showTimerBulletin(String text) {
        BulletinFactory.of(root, colors.wrap(resourcesProvider)).createSimpleBulletin(
                getContext().getResources().getDrawable(R.drawable.msg_autodelete),
                text).show();
    }

    /**
     * SleepTimer's fire callback: playback is already paused when this lands; the open
     * sheet says so.
     */
    void onSleepTimerFired() {
        showTimerBulletin(PlayerStrings.get("timer_fired"));
    }

    /**
     * One Details row: icon · label · value-as-subtext, tap and long-press both copy — the
     * app's addDetail (MusicPlayerSheet :1630-1651). A null runnable, because the row's own
     * click listeners carry the copy, and the 196 dp minimum width that keeps the eight
     * rows' values on one column. Kept by ref so the probe callback can rewrite the quality
     * rows; a row with no value hides in setDetail.
     */
    private ActionBarMenuSubItem addDetail(ItemOptions main, ItemOptions submenu, int icon, String label, String value) {
        submenu.add(icon, label, (Runnable) null);
        final ActionBarMenuSubItem item = submenu.getLast();
        if (item == null) {
            return null;
        }
        item.setMinimumWidth(dp(196));
        item.setOnClickListener(v -> copyDetail(main, item));
        item.setOnLongClickListener(v -> {
            copyDetail(main, item);
            return true;
        });
        setDetail(item, value);
        return item;
    }

    /**
     * The value side of a Details row — the app's setDetail (MusicPlayerSheet :1664-1678):
     * empty hides the row outright (GONE — it collapses, it does not grey), a shown value
     * rides the subtext capped at 220 dp and marqueeing when longer, the row 56 dp tall
     * like every other fact the app's submenu shows.
     */
    private void setDetail(ActionBarMenuSubItem item, String value) {
        if (item == null) {
            return;
        }
        item.setVisibility(TextUtils.isEmpty(value) ? View.GONE : View.VISIBLE);
        if (TextUtils.isEmpty(value)) {
            return;
        }
        item.setSubtext(value);
        item.subtextView.setMaxWidth(dp(220));
        item.subtextView.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        item.subtextView.setMarqueeRepeatLimit(-1);
        item.subtextView.setSelected(true);
        item.setItemHeight(56);
    }

    /**
     * The copy — the app's copyDetail (MusicPlayerSheet :1680-1689): the whole menu goes
     * first, then the row's value lands on the clipboard with the app's "Text copied"
     * bulletin out of our own factory. A row without a value does nothing.
     */
    private void copyDetail(ItemOptions o, ActionBarMenuSubItem item) {
        TextView valueView = item.subtextView;
        if (valueView == null || TextUtils.isEmpty(valueView.getText())) {
            return;
        }
        o.dismiss();
        if (AndroidUtilities.addToClipboard(item.subtextView.getText()) && AndroidUtilities.shouldShowClipboardToast()) {
            BulletinFactory.of(root, colors.wrap(resourcesProvider)).createCopyBulletin(getString(R.string.TextCopied)).show();
        }
    }

    /** One row of the quick sources page: the source id ("" is Automatic) and its live item. */
    private static final class QuickSourceRow {
        final String id;
        final ActionBarMenuSubItem item;

        QuickSourceRow(String id, ActionBarMenuSubItem item) {
            this.id = id;
            this.item = item;
        }
    }

    /**
     * The lyric sources popup: what this song shows. Automatic plus one row per source, each
     * with the state of its last attempt as the subtext, and the circle on the one pinned —
     * or on Automatic while the cascade decides. The item refs are kept so a pick moves the
     * circle without the popup having to be rebuilt.
     */
    private void openLyricsSources(View anchor) {
        if (activity == null) {
            return;
        }
        Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
        // The 3-dots menu's scroll wrap (see showMenu — the flag rides the constructor): this
        // popup is the next-longest column and has the same headroom problem; walk r1 of
        // Phase 143 made every menu scroll in both looks.
        ItemOptions o = ItemOptions.makeOptions(container, rp, anchor, true, false, true);

        String pinned = PlayerHook.pinnedLyricsSource();
        HashMap<String, String[]> status = quickSourceStatus();
        HashMap<String, String> states = new HashMap<>();
        ArrayList<QuickSourceRow> rows = new ArrayList<>();
        o.addChecked(TextUtils.isEmpty(pinned), PlayerStrings.get("automatic"),
                () -> onLyricsSourcePicked(states, ""));
        rows.add(new QuickSourceRow("", o.getLast()));
        o.getLast().setSubtext(PlayerStrings.get("automatic_hint"));
        for (String piece : PlayerHook.getLyricsSourceOrder().split(",")) {
            String id = piece.trim();
            if (id.isEmpty()) {
                continue;
            }
            String[] parts = status.get(id);
            states.put(id, parts == null ? "never" : parts[1]);
            o.addChecked(id.equals(pinned), PlayerHook.lyricsSourceName(id),
                    () -> onLyricsSourcePicked(states, id));
            rows.add(new QuickSourceRow(id, o.getLast()));
        }
        // The rows live in a field so a delivery can move their suffixes while the popup is up.
        quickSourceRows = rows;
        refreshQuickRows(rows);

        o.addGap();
        o.add(R.drawable.msg_retry, PlayerStrings.get("search_again"), () -> {
            o.dismiss();
            PlayerHook.researchLyrics();
        });
        o.add(R.drawable.msg_settings, PlayerStrings.get("sources_configure"), () -> {
            o.dismiss();
            // The sheet is a window overlay, so it goes first: a fragment presented while the
            // sheet holds the window would slide in behind the dim.
            dismissImmediately();
            PlayerHook.showSourcesOrganizer();
        });
        o.setGravity(LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT);
        presentPopup(o);
    }

    /**
     * The lyric delay popup: the scope pair, the drag bar and the stepper boxes, as the view
     * that draws them ({@link PlayerDelayView}) explains. Kept open while it is edited — every
     * write re-aims the panel behind it live.
     */
    private void openLyricsDelay(View anchor) {
        if (activity == null) {
            return;
        }
        Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
        ItemOptions o = ItemOptions.makeOptions(container, rp, anchor, true, false, true);
        o.addView(new PlayerDelayView(getContext(), colors));
        o.setGravity(LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT);
        presentPopup(o);
    }

    /**
     * The karaoke popup: the On/Off pill, the strength bar and the mono note, as the view that
     * draws them ({@link PlayerKaraokeView}) explains. Same window shell as the delay popup —
     * kept open while it is edited, every write live.
     */
    private void openKaraoke(View anchor) {
        if (activity == null) {
            return;
        }
        Theme.ResourcesProvider rp = colors.wrap(resourcesProvider);
        ItemOptions o = ItemOptions.makeOptions(container, rp, anchor, true, false, true);
        o.addView(new PlayerKaraokeView(getContext(), colors));
        o.setGravity(LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT);
        presentPopup(o);
    }

    /** The last lookup's outcome per source: id -> {state, timing, showing}. */
    private static HashMap<String, String[]> quickSourceStatus() {
        HashMap<String, String[]> status = new HashMap<>();
        for (String line : PlayerHook.lyricsSourceStatus().split("\n")) {
            String[] parts = line.split("\t");
            if (parts.length >= 4) {
                status.put(parts[0], parts);
            }
        }
        return status;
    }

    /** Sets every quick source row's subtext from the last lookup, marking what is showing. */
    private static void refreshQuickRows(ArrayList<QuickSourceRow> rows) {
        refreshQuickRows(rows, false);
    }

    /**
     * Pulls the open popup's rows to the current state: the circles follow the pin — re-read
     * rather than assumed, so with nothing playing they stay where they were — and the subtexts
     * follow the last lookup with the " · showing" marker. Detached rows, a popup the reader
     * already closed, are skipped.
     */
    private void syncQuickRows() {
        ArrayList<QuickSourceRow> rows = quickSourceRows;
        if (rows == null) {
            return;
        }
        String pinned = PlayerHook.pinnedLyricsSource();
        for (QuickSourceRow row : rows) {
            row.item.setChecked(!row.id.isEmpty() && row.id.equals(pinned));
        }
        rows.get(0).item.setChecked(TextUtils.isEmpty(pinned));
        refreshQuickRows(rows, true);
    }

    /**
     * The same subtext walk, with {@code onlyAttached} skipping rows whose popup has closed —
     * {@link #syncQuickRows} feeds it the kept rows and a delivery may land after the reader
     * dismissed the popup, when there is nothing left to update. The plain overload must not
     * guard: it also fills a popup that is still being built, before {@code show()} attaches it.
     */
    private static void refreshQuickRows(ArrayList<QuickSourceRow> rows, boolean onlyAttached) {
        HashMap<String, String[]> status = quickSourceStatus();
        for (QuickSourceRow row : rows) {
            if (row.id.isEmpty() || (onlyAttached && !row.item.isAttachedToWindow())) {
                continue;
            }
            String[] parts = status.get(row.id);
            String subtext = parts == null
                    ? PlayerStrings.sourceState("never", "")
                    : PlayerStrings.sourceState(parts[1], parts[2]);
            if (parts != null && "1".equals(parts[3])) {
                subtext += PlayerStrings.get("showing_suffix");
            }
            row.item.setSubtext(subtext);
        }
    }

    /**
     * A tap on one source row. Every tap pins — the app's useSource writes the override
     * unconditionally, and so must this: a source that missed, timed out, was skipped or was
     * never asked is pinned before the re-ask, so the answer it finds switches the panel the
     * moment it lands. When the search comes back with nothing from that source, the pin drops
     * and the state falls back to Automatic ({@link #settleUnservedPin}) — a dead row must not
     * hold the panel. Only a switched-off row refuses (the settings page turns it back on; the
     * row only says so), and the popup stays open under every tap.
     */
    private void onLyricsSourcePicked(HashMap<String, String> states, String id) {
        if (!id.isEmpty() && "off".equals(states.get(id))) {
            return;
        }
        // False when the held lookup carries nothing to switch to at once: ask through the
        // panel — the sheet's own attached retry, whose delivery runs applyPinnedSource, so the
        // pin written above is honored when the answer lands.
        if (!PlayerHook.pinLyricsSource(id)) {
            fetchLyrics();
        }
        syncQuickRows();
    }

    private boolean onCoverTouch(View v, MotionEvent e) {
        if (coverAnimating) {
            return false;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragStartX = e.getRawX();
                dragStartY = e.getRawY();
                dragTracking = true;
                dragActive = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (!dragTracking) {
                    return false;
                }
                float dx = e.getRawX() - dragStartX;
                float dy = e.getRawY() - dragStartY;
                if (!dragActive) {
                    if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                        dragActive = true;
                        dragStartX = e.getRawX();
                        dx = 0;
                        if (v.getParent() != null) {
                            v.getParent().requestDisallowInterceptTouchEvent(true);
                        }
                    } else if (Math.abs(dy) > touchSlop) {
                        dragTracking = false;
                        return false;
                    }
                }
                if (dragActive) {
                    setCoverDrag(dx);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                float dx = e.getRawX() - dragStartX;
                boolean wasActive = dragActive;
                dragTracking = false;
                dragActive = false;
                if (wasActive) {
                    finishCoverDrag(e.getActionMasked() == MotionEvent.ACTION_UP ? dx : 0);
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    // A below-slop release is a tap: §O point 3's fade toggle (a no-op while
                    // its gates fail — no canvas, the wrong page, the landscape look).
                    // §BA walk r2: the docked state's tap already woke the chrome on the
                    // DOWN — it must not also toggle the cover; the cover keeps its hidden
                    // state until the chrome is back. §BH (F2): the latch re-evaluates
                    // before the skip — a stuck dock (the flag true, the gate false)
                    // cannot eat the tap; the escape's restore un-docks through
                    // setImmersive's own clamp.
                    if (!immersive || !canBeImmersive()) {
                        toggleCoverReveal();
                    }
                }
                return true;
            }
        }
        return false;
    }

    private void setCoverDrag(float dx) {
        cover.setTranslationX(dx);
        cover.setRotation(dx / dp(40));
        // The reveal's base rides the drag's distance fade (§O: the swipe works through the
        // fade) — a revealed card stays transparent whatever the drag does.
        float base = hiddenCardOwnedByCanvas() ? 0f : 1f;
        cover.setAlpha(base * (1f - Math.min(Math.abs(dx) / dp(420), 0.4f)));
        // §BD walk r4: the veil rides the card's pose — the pump keeps the controls view
        // redrawing while the card moves.
        startVeilPump();
    }

    private void finishCoverDrag(float dx) {
        // §BG: the drag owns the card's pose from here — the slide-out (or the short
        // return) retargets the shared animator from wherever the stage-arrival slide
        // left it.
        cover.animate().cancel();
        if (Math.abs(dx) < dp(70)) {
            cover.animate().translationX(0).rotation(0)
                    .alpha(hiddenCardOwnedByCanvas() ? 0f : 1f).setDuration(450).setInterpolator(EMPHASIZED).start();
            return;
        }
        boolean next = dx < 0;
        float out = (next ? -1 : 1) * layout.getWidth();
        coverAnimating = true;
        cover.animate().translationX(out).rotation(out / dp(40) / 4f).alpha(0f).setDuration(180).setInterpolator(CubicBezierInterpolator.EASE_IN).withStartAction(this::startVeilPump).withEndAction(() -> {
            // Phase 116 Part A: the re-entry used to start here while the receiver still held
            // the old track's art, so the slide-back carried it and the 260 ms crossfade kept
            // it alive inside the slide — the reader's stale-flash. The cover parks at the
            // re-entry's start pose (alpha 0, invisible) and the re-entry waits for the next
            // bind's first delivery (the latch armed before the play call), with the 600 ms
            // backstop for the artless, offline and same-track corners. The arm precedes the
            // play call because CoverImage funnels deliveries through runOnUIThread — an
            // already-switched host's mem-cache delivery still lands after this arm.
            parkCoverForReveal(out);
            preDropCanvasForSwitch();
            if (next) {
                MediaController.getInstance().playNextMessage();
            } else {
                MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                if (mo != null) {
                    mo.audioProgressSec = 0;
                }
                MediaController.getInstance().playPreviousMessage();
            }
        }).start();
    }

    /** Phase 116 Part A: park at the re-entry's start pose and arm the reveal latch. */
    private void parkCoverForReveal(float out) {
        pendingReveal = true;
        cover.setTranslationX(-out * 0.35f);
        cover.setRotation(0);
        cover.setAlpha(0f);
        cover.armRevealLatch(this::revealCover);
        AndroidUtilities.cancelRunOnUIThread(pendingRevealTimeout);
        pendingRevealTimeout = this::revealCover;
        AndroidUtilities.runOnUIThread(pendingRevealTimeout, 600);
    }

    /**
     * The latch's resolution — the first delivery for the new bind, or the 600 ms backstop.
     * A same-track queue never delivers (the key dedupe early-returns), so the timeout reveals
     * the view as it is: the same track's own art, which is the right answer there. The buttons
     * pressed mid-park switch tracks too; their delivery resolves the latch the same way.
     */
    private void revealCover() {
        if (!pendingReveal) {
            return;
        }
        // §BG: the landing retargets the shared animator from the current pose — a
        // mid-slide card comes home smoothly instead of fighting the exit's writes.
        cover.animate().cancel();
        cancelCoverReveal();
        // The restore lands on the reveal's base (§T: the reveal survives a track change) —
        // the swipe's latch resolving while the canvas holds the card must not unhide it;
        // setCoverDrag and the drag's short return already ride this base.
        cover.animate().translationX(0).alpha(hiddenCardOwnedByCanvas() ? 0f : 1f).setDuration(450).setInterpolator(EMPHASIZED).withStartAction(this::startVeilPump).withEndAction(() -> {
            coverAnimating = false;
            // §BH: the hidden-draw pin dies HERE — one flight's lifetime, its own design's
            // words. The "natural clear" (the slot re-loading with another track) is defeated
            // by cycling BACK to the pinned track: its art key re-matches the pin forever and
            // the card reads 0 through every later bind (the reader's HotRS: pin=d5469…
            // persisting across four track changes, the cover gone on every return).
            if (glassLive && glassCarousel != null) {
                glassCarousel.setHiddenDrawKey(null);
            }
            // §BD walk r3: the bind's landscape restore can flip coverRevealed while this
            // animation is in flight (its target was captured at the latch's resolution —
            // the trace's blank-next-card: the reveal fired revealed=true, the bind's
            // restore set it false three ms later, the miss's drop early-returned, and
            // nobody ever wrote the alpha back to 1). The end state re-reads the flag.
            cover.setAlpha(hiddenCardOwnedByCanvas() ? 0f : 1f);
        }).start();
    }

    /** The parked cover's teardown: a timeout's stale fire or a dismiss mid-latch must be free. */
    private void cancelCoverReveal() {
        pendingReveal = false;
        AndroidUtilities.cancelRunOnUIThread(pendingRevealTimeout);
        pendingRevealTimeout = null;
        cover.disarmRevealLatch();
    }

    private void animateColors(PlayerColors target, boolean animated) {
        // The app's dedupe (updateCoverColors → animateColors, MusicPlayerSheet.java:2344-2349):
        // the seed callback fires again on every mem-cache re-set of the same art, and an
        // identical re-ask must not restart the settle - a standing target that already equals
        // the ask is free, and so is a first ask that equals the standing colours. Neutral and
        // fromCover ride the comparison (ours beyond the app's equalsTo), so a colourless
        // cover's upgrade differs by the flag alone and still gets through to hand the accent
        // back to the theme, and a palette that re-derives identical from a different seed
        // source still re-applies to swap the menus between the palette and the plain theme.
        if (colorsTarget != null && colorsTarget.equalsTo(target)) {
            return;
        }
        if (colorsTarget == null && colors.equalsTo(target)) {
            return;
        }
        colorsTarget = target;
        if (colorAnimator != null) {
            colorAnimator.cancel();
            colorAnimator = null;
        }
        // The app's detached rule (:2360-2363): a sheet going away snaps instead of animating
        // into a window it is leaving - the sheet is a BottomSheet window, not a view, so its
        // own detach flag is the attach state.
        if (!animated || detached) {
            colors.set(target);
            applyColors(colors);
            return;
        }
        // The palette is mutable now (the app's shape): the standing instance blends toward the
        // target in place, so every mid-flight read - the menu's active tint, the mini's pair -
        // sees the glide's current frame, and `from` is a copy frozen at the start.
        PlayerColors from = colors.copy();
        colorAnimator = ValueAnimator.ofFloat(0f, 1f);
        colorAnimator.addUpdateListener(a -> {
            colors.blend(from, target, (float) a.getAnimatedValue());
            applyColors(colors);
        });
        // 450 ms on CubicBezierInterpolator.DEFAULT - the reference's constants verbatim
        // (:2375-2377), replacing the 600 ms EMPHASIZED cut.
        colorAnimator.setDuration(450);
        colorAnimator.setInterpolator(CubicBezierInterpolator.DEFAULT);
        colorAnimator.start();
    }

    private void applyColors(PlayerColors c) {
        root.invalidate();
        // §AQ: the tint surfaces moved to applyTintColors — every assignment here the two
        // standing tint switches resolved (the overlay's actives, the heart's accent, the
        // dots, the skips' pair, the bar's fill role and glass tint, the content colours)
        // now scales with the canvas drop's live factor. The screen the tint rules ride —
        // the portrait main player under an engine glass style — is computed there; the
        // landscape look and MD3 keep every feed byte-identical.
        if (glassBackdrop != null) {
            // The backdrop's flat base follows the sheet's colour: an uncovered corner of the
            // glass samples the sheet, not a stale palette.
            glassBackdrop.setFlatColor(c.background);
        }
        collapseIcon.setColor(c.text);
        moreIcon.setColor(c.text);
        // The header buttons' ES takes the bare treatment (Phase 104): the ripple is the only
        // container feedback — the old selector ripple retires with it. The shipped arrow webp
        // tints like the drawn glyphs.
        collapseBackground.setColors(c.text, 0);
        moreBackground.setColors(c.text, 0);
        if (arrowGlyph != null && (!arrowTintValid || arrowTintApplied != c.text)) {
            arrowGlyph.setColorFilter(new PorterDuffColorFilter(c.text, PorterDuff.Mode.SRC_IN));
            arrowTintApplied = c.text;
            arrowTintValid = true;
        }
        headerTitle.setTextColor(c.text);
        headerSubtitle.setTextColor(c.textSecondary);
        cover.setColors(c.tonal, c.onTonal);
        coverCarousel.setColors(c.tonal, c.onTonal);
        glassCarousel.setColors(c.tonal, c.onTonal);
        smallCover.setColors(c.tonal, c.onTonal);
        if (Build.VERSION.SDK_INT >= 28) {
            cover.setOutlineSpotShadowColor(c.shadow());
            cover.setOutlineAmbientShadowColor(c.shadow());
        }
        titleView.setTextColor(c.text);
        artistView.setTextColor(c.textSecondary);
        smallTitle.setTextColor(c.text);
        smallArtist.setTextColor(c.textSecondary);
        likeButton.setColors(0, c.icon, 0, 0);
        lyricsView.setColors(c);
        queuePanel.setColors(c);
        sourceView.setTextColor(c.textSecondary);
        timeNow.setTextColor(c.textSecondary);
        timeLeft.setTextColor(c.textSecondary);
        bubbleBg.setColor(c.text);
        bubble.setTextColor(c.background);
        // Phase 121 r14: the bar's Liquid/Frosted stops ride the shared engine — the tint
        // colour is the tonal family (the queue pill's precedent), and the on/off is the
        // Cover-palette-tint switch read inside the fill at draw. The fill ROLE and the
        // tint's amount live in applyTintColors now (§AQ).
        seekBar.setGlass(glassBackdrop);
        seekBar.setGlassTint(c.tonal);
        // The skips wear the app's tonal/onTonal pair under Phase 110 (the walk's darker-roles
        // report was about our old scheme's secondaryContainer at fixed chroma 16; the app's
        // tonal carries the seed's own chroma under a 24 cap, and the reader's app-exact call
        // re-judges it on this phase's walk). The toggles keep the reader's spec (the second
        // walk): no accent blend - the bright accent DOT alone marks the on state (shuffle on /
        // repeat on, both "not off"); repeat-one's "1" numeral stays dark with the glyph. Their
        // rest tint is the app's icon role now (tone 90, the reader's brighter-glyph call).
        controls.shuffle.setColors(0, c.icon, 0, 0);
        controls.shuffle.setBlendContent(false);
        controls.repeat.setColors(0, c.icon, 0, 0);
        controls.repeat.setBlendContent(false);
        // The tint surfaces ride applyTintColors (§AQ): the dots, the skips' pair, the
        // overlay's actives, the heart's accent, the bar's fill role and amount, the play
        // pill's wash scale and the content colours — scaled by the canvas drop's live
        // factor. applyContentColors is the last step of that pass.
        applyTintColors();
        // The corner buttons rest on the same tinted tone as the transport buttons beside the
        // play button (now the app's tonal): the reader tried the surface step first and it read
        // as the same near-black - a tonal spot's low surface tones barely carry the cover's
        // colour. The active pairs stay accent/onAccent - the lyrics toggle's bright state and
        // the non-1x speed badge are state indicators, and they still pop against the tinted
        // rest. The bottom row stays completely untouched (the reader's call): the pre-104
        // filled pills, radius pairs and colour pairs are exactly what they were.
        // Phase 121: the glass wiring — idempotent attaches on every palette pass; the tints
        // ride the same roles the flat looks use (the flat blend for the capsule buttons, the
        // ES content colour per frame for the treatments — the reverse flip's explicit pair is
        // the queue's own applyHeaderTint). The landscape look reads the gate at draw.
        if (glassBackdrop != null) {
            controls.attachGlass(glassBackdrop);
            speedButton.attachGlass(glassBackdrop);
            lyricsButton.attachGlass(glassBackdrop);
            queueButton.attachGlass(glassBackdrop);
            collapseBackground.setGlass(glassBackdrop);
            moreBackground.setGlass(glassBackdrop);
            likeButton.attachGlass(glassBackdrop);
            // Phase 146: the main-screen capsules' wash died in both toggle states — the
            // walk's setGlassTint feeds (the tonal family, the heart's accent-selected warm)
            // retire with it and the treatments pin plain instead: the fill's uniform zeroes
            // and the body keeps drawing, no tint colour reaching a capsule. The queue
            // sheet's pills keep their own switch-gated setGlassTint feeds.
            collapseBackground.setCapsulePlain(true);
            moreBackground.setCapsulePlain(true);
            controls.shuffle.getExpressive().setCapsulePlain(true);
            controls.repeat.getExpressive().setCapsulePlain(true);
            likeButton.getExpressive().setCapsulePlain(true);
        }
        // The times ride the transport glyphs' role (the reader's call: the shuffle/repeat
        // white) in both looks — the same two views serve portrait and landscape.
        timeNow.setTextColor(c.icon);
        timeLeft.setTextColor(c.icon);
        applySystemBars(false);
    }

    private void applySystemBars(boolean force) {
        if (morphProgress >= 0f || closing) {
            return;
        }
        boolean light = colors.lightStatusBar();
        if (!force && lightBars != null && lightBars == light) {
            return;
        }
        lightBars = light;
        setBars(light, light);
    }

    private void setBars(boolean lightStatus, boolean lightNav) {
        if (getWindow() != null) {
            AndroidUtilities.setLightStatusBar(getWindow(), lightStatus);
            AndroidUtilities.setLightNavigationBar(this, lightNav);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            AndroidUtilities.setLightStatusBar(container, lightStatus);
            AndroidUtilities.setLightNavigationBar(container, lightNav);
        }
    }

    /**
     * The content colours that ride the tint rules (walk r12, redefined Phase 146): under a
     * glass style — Liquid or Frosted, never the landscape look — the play glyph wears the
     * icon role in BOTH toggle states (the onAccent flip dies with the tint's old meaning;
     * no wash carries the accent behind it any more, and white icons floating over clear
     * glass read inconsistent with the other icons — the reader's call). The play pill's
     * background stays accent: its capsule's wash rides the buttons' flag through the pill
     * role (reduced when tinted, plain when not), so only the content reads when the flag is
     * off. The trio's glyphs NEVER change colour (walk r1) — the activation speaks through
     * the radius morph alone, plus the play pill's own subtle accent wash under the buttons'
     * tint; the first cut's white-filled container and dark text were rejected on the walk.
     * MD3 and the landscape look keep today's pairs. Called from applyColors and
     * onConfigChanged, so a flip re-applies live without a palette pass.
     */
    private void applyContentColors(PlayerColors c) {
        boolean glassScreen = !GlassBackdrop.landscapeLook
                && PlayerConfig.effectiveGlassStyle() != PlayerConfig.GLASS_MD3;
        // Phase 146 walk r2: under the buttons' tint EVERY glyph wears the subtle tonal
        // colour — the play-pause included (the reader: "play pause to also have it") — and
        // nothing changes on activation (the version-before white flip is retired); with
        // the tint off the monochrome base holds. MD3 keeps the onAccent pair. §AQ: the
        // switch's read folds the canvas drop (the exact settings-off look while up).
        boolean buttonsTint = glassScreen && PlayerConfig.isGlassTintEnabled()
                && !tintDropActive();
        int content = buttonsTint ? c.onTonal : (glassScreen ? c.icon : c.onAccent);
        controls.play.setColors(c.accent, content, c.accent, content);
        // The jar's PlayPauseDrawable draws white until told otherwise — the walk's white icon.
        controls.setPlayGlyphColor(content);
        // The buffering spinner rides the content colour (the app's loadingDrawable.setColor).
        controls.setLoadingColor(content);
        // The trio's text and glyph ride the same rule: the subtle tonal colour under tint
        // on, the icon role under tint off, NEVER changing on activation — the activation
        // speaks through the radius morph alone (no-tint) plus the play pill's own accent
        // wash (both background slots carry the accent under glass; the capsule stays plain
        // at rest — the fill's governor only lets the wash exist while the blend runs).
        int restBg = glassScreen ? c.accent : c.tonal;
        int restFg = glassScreen ? (buttonsTint ? c.onTonal : c.icon) : c.onTonal;
        int actBg = c.accent;
        int actFg = glassScreen ? restFg : content;
        speedButton.setColors(restBg, restFg, actBg, actFg);
        lyricsButton.setColors(restBg, restFg, actBg, actFg);
        queueButton.setColors(restBg, restFg, actBg, actFg);
    }

    /**
     * The canvas drop's live state (§AQ, the walk r1 correction): the drop does NOT blend —
     * it deactivates the tint "in like the settings do temporarily". While a canvas is up
     * with the option on, the two tint switches read OFF and every surface resolves to the
     * exact settings-off look; when the canvas stops drawing, they read their own values
     * again. The live gate is the ambient's drawing state (the first decoded frame through
     * the fade-out's end), and the static flag it drives is what the fills' governor
     * computations read inside their draw passes.
     */
    private boolean tintDropActive() {
        return PlayerConfig.isCanvasTintDropEnabled() && coverField != null
                && coverField.ambientUp();
    }

    /**
     * The tint surfaces' re-ink (§AQ): every colour the two standing tint switches resolve —
     * the overlay's actives, the heart's accent, the dots, the skips' pair, the bar's fill
     * role and the content colours — computed from the switches' EFFECTIVE reads (the drop
     * folded in). The washes need no re-ink here: the fills' governors read the drop flag in
     * their own draw passes (GlassFillDrawable.isTinted, the bar's and the pill's governor
     * sites). The scope is the reader's locked answer: the bar + the transport/header
     * buttons only; the queue pills keep their tint, the ES capsules stay Phase 146-pinned
     * plain. Byte-identical when the master's off: the drop reads inactive and every
     * expression is today's original.
     */
    private void applyTintColors() {
        if (controls == null || seekBar == null) {
            return;
        }
        boolean drop = tintDropActive();
        lastTintDropActive = drop;
        PlayerColors c = colors;
        boolean glassScreen = !GlassBackdrop.landscapeLook
                && PlayerConfig.effectiveGlassStyle() != PlayerConfig.GLASS_MD3;
        // The effective switches: the drop folds into both reads.
        boolean buttonsTint = glassScreen && PlayerConfig.isGlassTintEnabled() && !drop;
        boolean barTint = PlayerConfig.isBarTintEnabled() && !drop;
        // §BD decision 10 + walk r1: the drop reaches the landscape stage's dock bar — the
        // flag computed but never re-inked there before. Glass styles only (the reader's
        // "only on glass ofc"): the landscape bar reads its LIQUID/FROSTED stop as the
        // engine's, the wavy MD3 bar keeps its accent.
        boolean stageBar = landscapeLook && landscapeStageUp;
        boolean barEngineStop = (!GlassBackdrop.landscapeLook || stageBar)
                && (PlayerConfig.effectiveProgressStyle() == PlayerConfig.PROGRESS_LIQUID
                    || PlayerConfig.effectiveProgressStyle() == PlayerConfig.PROGRESS_FROSTED);
        // Row A's active state (the audit's P8) and the heart: the accent under the tint,
        // the icon role under plain glass — MD3 and the landscape keep the accent.
        coverControls.setActiveTint(buttonsTint || !glassScreen ? c.accent : c.icon);
        // §BD Part 2: the pills' colours — the tinted carrier is the accent family (the
        // sheet's glass pills' own feed), the plain fall-back the tonal capsule (the other
        // MD3 buttons' rest). The drop's flip re-inks through invalidateTintDraws.
        coverControls.setPillColors(c.accent, c.tonal);
        likeButton.setAccent(buttonsTint || !glassScreen ? c.accent : c.icon);
        // The dot is the toggles' one tinted element (Phase 146): the accent at the reduced
        // alpha under the tint, the icon role (presence carries the state) without it; MD3
        // keeps today's full accent.
        int dotColor = glassScreen
                ? (buttonsTint
                    ? ColorUtils.setAlphaComponent(c.accent,
                        (int) (255f * GlassFillDrawable.DOT_TINT_ALPHA))
                    : c.icon)
                : c.accent;
        controls.shuffle.getExpressive().setDot(dotColor, 15f);
        controls.repeat.getExpressive().setDot(dotColor, 15f);
        // The skips' pair: the app's tonal/onTonal under the tint (Phase 146 walk r2's full
        // restoration), the monochrome base without it; MD3 keeps the pair.
        int skipRest = buttonsTint || !glassScreen ? c.tonal : c.icon;
        int skipGlyph = buttonsTint || !glassScreen ? c.onTonal : c.icon;
        controls.prev.setColors(skipRest, skipGlyph, skipRest, skipGlyph);
        controls.next.setColors(skipRest, skipGlyph, skipRest, skipGlyph);
        // The bar's played fill: accent ON, the icon role OFF (Phase 146) — the drop folded
        // into the bar's own flag.
        int barFill = barEngineStop && !barTint ? c.icon : c.accent;
        seekBar.setColors(barFill, c.track);
        applyContentColors(c);
    }

    /** The drop state's shared update (§AQ/§AX): the flag, the roles and the glass draws
     *  re-ink only on a flip of the live state. Driven from the ambient's frames, the
     *  reveal's start (the paused entry — the song paused before the canvas loads still
     *  gets the drop, the walk r2's report) and the setting's flip. */
    private void updateTintDropState() {
        boolean drop = tintDropActive();
        if (drop != lastTintDropActive) {
            // TEMP §BH probe (stripped at green): the FLIP only — the head-of-method placement
            // logged per ambient frame and flooded the reader's log (434 of 468 lines).
            LyricsLog.debug("BH", "TEMP tintDrop flip drop=" + drop + " ambientUp="
                    + (coverField != null && coverField.ambientUp()));
        }
        if (drop == lastTintDropActive) {
            return;
        }
        lastTintDropActive = drop;
        GlassFillDrawable.setTintDropActive(drop);
        applyTintColors();
        invalidateTintDraws();
    }

    /** §AX (walk r3): the mode flip's one-shot settle — its first re-record can sample the
     * video before its first painted frame lands (the buttons' glass then reads dark, stuck
     * while paused, a flash while playing). One delayed re-record after the flip. */
    private Runnable backdropSettleRun;

    // --- §BA: the canvas immersive dock (the host's MusicPlayerSheet immersive, the dwell
    // trigger the reference's idle timer) -----------------------------------------------

    /** The docked state and its spring: the host's own tokens (Material3Tokens
     *  DEFAULT_SPATIAL_DAMPING 0.8 / STIFFNESS 380 — the same pair our modeSpring runs). */
    private boolean immersive;
    private final Spring immersiveSpring = new Spring(0f, 380f, 0.8f, 0.002f);
    /** The dwell's idle timer: the reference's ControlsHideDelay.Default (3 s) — the last
     *  touch arms it, any touch or a wake condition resets it. */
    private static final long IMMERSIVE_IDLE_MS = 3000L;
    private final Runnable immersiveRun = new Runnable() {
        @Override
        public void run() {
            immersiveRunPosted = false;
            if (!immersive && canBeImmersive()) {
                setImmersive(true, true);
            }
        }
    };
    private boolean immersiveRunPosted;
    /** The ambient's last up-state the dock armed against (the lambda's flip detector). */
    private boolean lastImmersiveAmbientUp;

    /** The host's canBeImmersive (MusicPlayerSheet :2271): canvas + cover page + portrait —
     *  ours adds the master and the option, and reads the ambient's durable UP state (a
     *  paused song's canvas still counts; the pause itself holds the chrome per the
     *  reference's default, so the paused gate lives at the timer's arms). */
    private boolean canBeImmersive() {
        // §BA walk r2: the dock is the HIDDEN cover's state — with the card shown there
        // is nothing to immerse into (the reader: "only while its hidden should it do this").
        return !landscapeLook && stageMode == PlayerConfig.STAGE_COVER
                && PlayerConfig.isCanvasEnabled() && canvasUrl != null
                && coverField != null && coverField.ambientUp()
                && PlayerConfig.isCanvasImmersive()
                && coverRevealed
                && !MediaController.getInstance().isMessagePaused();
    }

    /** The host's setImmersive (:2274): the flag clamps to the gate, the spring targets
     *  0/1, and an unanimated ask snaps (the mode flips' instant path). */
    private void setImmersive(boolean value, boolean animated) {
        value = value && canBeImmersive();
        immersive = value;
        final float target = immersive ? 1f : 0f;
        if (immersiveSpring.target == target) {
            if (!animated && immersiveSpring.value != target) {
                immersiveSpring.snap(target);
                applyImmersive();
            }
            return;
        }
        if (animated) {
            immersiveSpring.target = target;
            kickStage();
        } else {
            immersiveSpring.snap(target);
            applyImmersive();
        }
    }

    /** The dwell's arm: the timer runs only while the gate holds (a paused song's arm is a
     *  no-op — the reference's "they stay while paused"). */
    private void armImmersiveIdle() {
        AndroidUtilities.cancelRunOnUIThread(immersiveRun);
        immersiveRunPosted = canBeImmersive();
        if (immersiveRunPosted) {
            AndroidUtilities.runOnUIThread(immersiveRun, IMMERSIVE_IDLE_MS);
        }
    }

    private void cancelImmersiveIdle() {
        if (immersiveRunPosted) {
            AndroidUtilities.cancelRunOnUIThread(immersiveRun);
            immersiveRunPosted = false;
        }
    }

    /** The wake: any touch brings the chrome back (the reference's model — a touch resets
     *  the controls; the host's own wake is the cover tap) and re-arms the dwell. */
    private void canvasTouch() {
        if (immersive) {
            setImmersive(false, true);
        }
        armImmersiveIdle();
    }

    // §BC walk r2: the feed's one posted retry when the backdrop has no size yet.
    private boolean bandFeedPending;

    /**
     * §BC: the ambient band's per-frame feed. The reader's law (the walk r2): the ambient
     * REACHES the named parts — fully ambient from just above the play button row (full
     * controls) or just above the docked song name (immersive) down to the page bottom —
     * and the dissolve ramps upward from that line to just below the progress bar (the
     * "between the two" zone is the dissolve itself). The span is constant, so the whole
     * shape slides as one piece on the dock's spring, and the retract reads as one motion
     * with the chrome. The scope: Off = no band; Immersive only = the band slides in with
     * the dock from the page bottom; Both = the band rides p between the two anchors.
     * Landscape keeps the old fallback fractions (the dock is portrait-only).
     */
    private void feedAmbientBand() {
        if (backdrop == null) {
            return;
        }
        int scope = PlayerConfig.getCanvasAmbientBand();
        if (scope == PlayerConfig.AMBIENT_BAND_OFF || seekBar == null || titleRow == null
                || controls == null || group == null) {
            backdrop.setMeltBand(null, null);
            return;
        }
        float h = backdrop.getHeight();
        if (h <= 0) {
            // The feed can run during a layout pass that has not sized the backdrop yet
            // (the walk r2: a paused open never re-fed — the frame loop was dead, the
            // canvas read edge-to-edge in every mode) — one posted retry covers it.
            if (!bandFeedPending) {
                bandFeedPending = true;
                AndroidUtilities.runOnUIThread(() -> {
                    bandFeedPending = false;
                    feedAmbientBand();
                }, 32);
            }
            return;
        }
        if (landscapeLook) {
            // §BD walk r1: the anchors run against the bottom-left dock (the controls float
            // over the stage now) — the ramp fills at the bar's centre, starting 0.30 of
            // the page above; the walk decides this against the static band. The scope
            // selector rides: Off = no band; the Immersive scope has no landscape engage
            // (the dock is always docked there) so it reads as Full. Without the stage,
            // today's static fallback stands (the byte-identical shape).
            if (!landscapeStageUp || seekBar == null) {
                backdrop.setMeltBand(h * 0.55f, h * 0.85f);
                return;
            }
            if (scope == PlayerConfig.AMBIENT_BAND_OFF) {
                backdrop.setMeltBand(null, null);
                return;
            }
            float fullAt = seekBar.getTop() + seekBar.getHeight() / 2f;
            float rampZero = Math.max(0f, fullAt - h * 0.30f);
            if (fullAt <= rampZero) {
                backdrop.setMeltBand(null, null);
                return;
            }
            backdrop.setMeltBand(rampZero, fullAt);
            return;
        }
        float p = immersiveSpring.value;
        float barCentre = seekBar.getTop() + seekBar.getHeight() / 2f;
        float groupCentre = group.getTop() + group.getHeight() / 2f;
        float shift = Math.max(0f, groupCentre - barCentre) * p;
        // §BC walk r3 (the reader's verdict after the above-the-elements cut read too
        // high): back to the 1.12.602 anchors — the gradual ends at the middle of the
        // controls row (full) / the middle of the docked song name (immersive), and
        // starts one old-span above it (0.30 of the page, the reference's feel). The
        // working mechanism (the selector, the dock ride, the paused-open retry, the
        // no-fallback null band) untouched.
        float fullAt = controls.getTop() + controls.getHeight() / 2f;
        float immFullAt = titleRow.getTop() + shift + titleRow.getHeight() / 2f;
        float rampFull;
        if (scope == PlayerConfig.AMBIENT_BAND_IMMERSIVE) {
            if (p <= 0.01f) {
                backdrop.setMeltBand(null, null);
                return;
            }
            rampFull = h + (immFullAt - h) * p;
        } else if (scope == PlayerConfig.AMBIENT_BAND_FULL) {
            // §BC walk r3: Full only — the band shows in the full-controls state and
            // slides back out as the dock engages (the mirror of Immersive only).
            if (p >= 0.99f) {
                backdrop.setMeltBand(null, null);
                return;
            }
            rampFull = fullAt + (h - fullAt) * p;
        } else {
            rampFull = fullAt + (immFullAt - fullAt) * p;
        }
        float rampZero = Math.max(0f, rampFull - h * 0.30f);
        if (rampFull <= rampZero) {
            backdrop.setMeltBand(null, null);
            return;
        }
        backdrop.setMeltBand(rampZero, rampFull);
    }

    /**
     * The dock's per-frame consumption (the host's applyTransitions :2214-2256, our
     * views): the title block, the seek bar and the times translate down by the dock's
     * span — the bar's line lands at the bottom pills' centre, the host's own target (the
     * toolbar's centre minus the bar's line, × the progress) — the times fade with it, and
     * the transport row and the bottom pills fade with a 24 dp downward shift (the host's
     * hiddenShift). The bar keeps its full alpha: it stays live and touchable docked (the
     * host's isSeekingArea accounts for the shift; ours is the same view, translated). The
     * idle guard keeps a settled dock free.
     */
    private void applyImmersive() {
        // §BC: the ambient band's feed rides the dock's own per-frame pass (the §BB tail
        // lesson: a write that must hold has to be the tail of a pass nothing re-runs) —
        // the band's top edge is anchored to the live controls and slides with the same
        // spring the dock rides, so the retract reads as one motion with the dock.
        feedAmbientBand();
        if (landscapeLook || seekBar == null) {
            return;
        }
        // No idle guard: the chromeSpring consumer runs inside applyStageVisuals on every
        // stage frame and would restore the alphas on a kicked frame (the reader's walk r4:
        // "they reappear after like a second") — this pass runs after it in the same frame
        // and must always win while the dock holds.
        float p = immersiveSpring.value;
        float barCentre = seekBar.getTop() + seekBar.getHeight() / 2f;
        float groupCentre = group.getTop() + group.getHeight() / 2f;
        float shift = Math.max(0f, groupCentre - barCentre) * p;
        float hiddenShift = dp(24) * p;
        titleRow.setTranslationY(shift);
        seekBar.setTranslationY(shift);
        timeRow.setTranslationY(shift);
        timeRow.setAlpha(1f - p);
        controls.setTranslationY(hiddenShift);
        controls.setAlpha(1f - p);
        group.setTranslationY(hiddenShift);
        group.setAlpha(1f - p);
        // The host's setPanel tail: a faded panel goes INVISIBLE — an alpha-0 view still
        // eats touches, and the docked state must leave only the bar and the title live.
        int gone = p > 0.99f ? View.INVISIBLE : View.VISIBLE;
        if (timeRow.getVisibility() != gone) {
            timeRow.setVisibility(gone);
        }
        if (controls.getVisibility() != gone) {
            controls.setVisibility(gone);
        }
        if (group.getVisibility() != gone) {
            group.setVisibility(gone);
        }
    }


    /** The drop switch's live half (§AQ): the flag and the roles re-ink at once — while the
     *  canvas is up the drop lands immediately, off restores the tints. */
    void onCanvasTintDropChanged() {
        lastTintDropActive = false;
        updateTintDropState();
    }

    /** §BA: the immersive option's live half — off un-docks at once (and the timer never
     *  arms again through the gate), on re-arms when the canvas holds. */
    void onCanvasImmersiveChanged() {
        if (!PlayerConfig.isCanvasImmersive()) {
            cancelImmersiveIdle();
            setImmersive(false, true);
        } else {
            armImmersiveIdle();
        }
    }

    /** The glass-holding views' invalidates (onConfigChanged's list): a drop flip or a
     *  canvas edge must re-run the draws that read the governors. */
    private void invalidateTintDraws() {
        if (controls == null || seekBar == null) {
            return;
        }
        seekBar.invalidate();
        controls.invalidate();
        // §AY (walk r4): the container's invalidate does not redraw its children — the
        // transport's own buttons need their own draws for the fills to re-record in step
        // with everything else (the paused lag report).
        controls.play.invalidate();
        controls.prev.invalidate();
        controls.next.invalidate();
        controls.shuffle.invalidate();
        controls.repeat.invalidate();
        if (glassBackdrop != null) {
            speedButton.invalidate();
            lyricsButton.invalidate();
            queueButton.invalidate();
            collapseButton.invalidate();
            moreButton.invalidate();
            likeButton.invalidate();
        }
        // §BD Part 2: the pills' fills re-record with the drop's flip — the glass ones
        // through their own draws, the MD3 one through its colour swap.
        if (coverControls != null) {
            coverControls.invalidatePills();
        }
    }

    /**
     * §AS (walk r1) — the canvas's FIRST FRAME is the auto-hide's base moment (the same
     * moment the tint drop lands; the reader's "instant should be the same moment as the
     * untint"). The option's delay measures from here, once per seat — {@link #seatCanvas}
     * clears the latch with the next song, so a manual un-hide changes nothing until then.
     */
    private void onCanvasRevealStarted() {
        // §AQ/§AX: the untint lands at the canvas's first frame even when the song is paused
        // (no ambient frames arrive while paused — the walk r2's report; the auto-hide used
        // to fire but the drop waited for frames that never came).
        updateTintDropState();
        // §BA: the canvas's first frame is the earliest the dwell can arm — the ambient's
        // up-state flip also arms through the frame listener; this is the same moment.
        armImmersiveIdle();
        int option = PlayerConfig.getCanvasAutoHide();
        // §BH advisor 006: the page is NOT a gate. The queue-menu switch's canvas resolves
        // from the memo within a beat of the bind, so its first frame lands while the reader
        // is still on the lyrics/queue page they acted from — the old page term dropped the
        // hide for the whole seat (nothing re-evaluates it later, the reveal fires once per
        // seat): the card sat unhidden over the live canvas, every page flip replayed the
        // unhidden morph, the blur stayed at the unhidden stop and the dock never armed
        // (canBeImmersive reads coverRevealed). The hide is page-safe without the term: on
        // a side page the card is already away at the mini slot and the small cover takes
        // the slot art through the held-hidden writer, the state flip is what every
        // coverRevealed reader expects, and the dock re-arms at the cover-page flip.
        if (option <= 0 || !PlayerConfig.isCanvasEnabled() || canvasAutoHideFired
                || coverRevealed || canvasUrl == null || landscapeLook
                || PlayerConfig.getBackgroundStyle() != PlayerConfig.BACKGROUND_STYLE_FLUID) {
            return;
        }
        canvasAutoHideFired = true;
        if (canvasAutoHideRun != null) {
            AndroidUtilities.cancelRunOnUIThread(canvasAutoHideRun);
        }
        canvasAutoHideRun = new Runnable() {
            @Override
            public void run() {
                canvasAutoHideRun = null;
                hideCoverForCanvas();
            }
        };
        long delay = option == 2 ? 1000L : option == 3 ? 3000L : 0L;
        if (delay == 0) {
            canvasAutoHideRun.run();
        } else {
            AndroidUtilities.runOnUIThread(canvasAutoHideRun, delay);
        }
    }

    /**
     * §AS — the auto-hide's fire: the tap-hide's own animation (the hide half of
     * {@link #toggleCoverReveal}, extracted). The glass card fades through the machine's own
     * card alpha with the lentils' persistent slide-out; the plain path fades the card view;
     * the backdrop rides instant (the stable canvas under the fading card). The pending-park
     * rule is the toggle's: a parked card's delivery would pop the card back mid-fade, so the
     * latch hands the alpha over (the walk r3 lesson).
     */
    private void hideCoverForCanvas() {
        if (coverRevealed || canvasUrl == null) {
            return;
        }
        if (pendingReveal) {
            cancelCoverReveal();
        }
        // §AU walk r2: the auto-hide's own hide cancels the armed restore — the reveal-end
        // decision is this seat's, the landing's must not override it.
        cancelHiddenRestore();
        // §BH advisor 006 r4: the same rest guarantee the tap-hide gets (settleToRest's
        // note) — the seat's first frame can land while the strip is still settling from
        // the reader's last gesture.
        if (glassLive && glassCarousel != null) {
            glassCarousel.settleToRest();
        }
        coverRevealed = true;
        // §AU: the auto-hide's hide starts (or restarts) the survival from this transition —
        // the cover stays hidden through the next song and returns on the one after.
        hiddenAtTransition = transitionCounter;
        // §AU walk r3: the hide's owner is §AS — the transition returns the card.
        hiddenByAutoHide = true;
        if (glassLive && glassCarousel != null) {
            // The lentils are NOT part of the fade: they draw full-alpha and ride their
            // persistent hide (the toggle's note — a view-level fade would take them with
            // it and every pose writer would pop the card back).
            animateGlassCardAlpha(0f);
            // §BH advisor 006 r3 note: r2's deferral of this engagement to the pose-home
            // did NOT heal the corner glitch and left a 450 ms window where the strip drew
            // its peeks on the side page (the reader's "peeks show for a split second");
            // the engagement is back at the fire's own moment, and the glitch carries a
            // TEMP state dump (the toggle's probe line) until it is named.
            if (glassCardAnim != null) {
                // §BH advisor 006 r1: the view pose goes home at the fade's end (below).
                glassCardAnim.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        resetCoverViewPose();
                    }
                });
            }
            glassCarousel.hideLentils();
        } else {
            View card = coverView();
            if (card != null) {
                card.animate().alpha(0f).setDuration(450)
                        .setInterpolator(EMPHASIZED)
                        .withEndAction(this::resetCoverViewPose)
                        .start();
            }
        }
        // The show rides instant (the stable canvas under the fading card); the hide keeps
        // its liked fade — the toggle's own asymmetry.
        attachCanvasBackdrop(false);
        // §BH advisor 006: the hide can land on a side page now (the first frame beats the
        // reader's flip back) — the stage's frame loop is long settled there, so without a
        // pass the card fades at the slot and the small cover never takes the art (the
        // held-hidden writer lives in this pass). On the cover page the pass is the frame
        // loop's own no-op.
        applyStageVisuals();
        // §BA walk r2: the auto-hide does NOT dock at once (the reader likes its delay) —
        // it arms the dwell instead. A reveal-start arm can already have fired before a
        // 1 s/3 s auto-hide lands, so the hide re-arms.
        armImmersiveIdle();
    }

    /**
     * §BH advisor 006 r1: the hidden card's view pose goes home. The auto-hide's hide can
     * now land on a SIDE page (the first frame beats the reader's flip back), where the
     * machine still carries the mini-slot flight pose from the earlier unhidden morph — and
     * the stage pass's skip (coverRevealed && isAmbientShowing) never writes a pose again:
     * the machine's bounds stayed at the slot, so the cover page's taps and drags fell
     * outside it (no un-hide, no swipe) and the card read invisible through every later
     * flight (the reader's "cant unhide it and cant drag to change songs anymore"). The
     * snap runs at the hide fade's end — under alpha 0, invisible — and is a no-op when the
     * hide landed on the cover page (the pose was already rest). A live flight keeps its
     * own landing (the shared-animator law); the flight's landing re-reads the state.
     */
    private void resetCoverViewPose() {
        if (coverAnimating) {
            return;
        }
        View card = coverView();
        if (card == null) {
            return;
        }
        card.setTranslationX(0f);
        card.setTranslationY(0f);
        card.setScaleX(1f);
        card.setScaleY(1f);
        card.setPivotX(card.getWidth() / 2f);
        card.setPivotY(card.getHeight() / 2f);
        if (card instanceof CoverImage) {
            ((CoverImage) card).setRadius(coverRadius);
        } else if (card instanceof PlayerCoverCarousel) {
            ((PlayerCoverCarousel) card).setRadius(coverRadius);
        } else if (card instanceof GlassCoverCarousel) {
            // §BH advisor 006 r5 (the audit's finding): the glass machine's radius is part
            // of the flight's pose — setFlightRadius writes the machine's own radius field
            // per frame (the morph's compensation), so a side-page pose home that leaves it
            // at the flight value draws every later rest card with corners several times
            // too round, and the skip branch (coverRevealed && isAmbientShowing) never
            // runs the rest write to heal it.
            ((GlassCoverCarousel) card).setRadius(coverRadius);
        }
    }

    public void onConfigChanged() {
        if (seekBar != null) {
            seekBar.configChanged();
        }        // Phase 121: the glass style's flip (and the Effects child's) is a draw-time read, and
        // an idle palette's animateColors dedupes to no re-ink — every glass-holding view asks
        // for its draw directly, so the fills rebuild under the new effective style.
        if (glassBackdrop != null && controls != null) {
            controls.invalidate();
            speedButton.invalidate();
            lyricsButton.invalidate();
            queueButton.invalidate();
            collapseButton.invalidate();
            moreButton.invalidate();
            likeButton.invalidate();
            queuePanel.invalidateGlass();
        }
        if (controls != null && controls.play != null) {
            // The tint switch's content swap rides the same pass (walk r12): the play glyph
            // and the trio's active colour re-apply without a palette pass.
            applyContentColors(colors);
            // Phase 146: the flag-riding colours re-ink here too — the dots, the heart's
            // blend target, the skips' pair, the overlay and the bar's fill all resolve from
            // the two toggles, and a same-palette flip's animateColors dedupes to no re-ink.
            // applyColors is the idempotent setter pass.
            applyColors(colors);
        }
        // Lyric settings and provider order changed: re-read the document under the new rules.
        if (lyricsView != null) {
            lyricsView.applySettings();
            if (showingLyrics()) {
                lyricsKey = null;
                loadLyrics();
            }
        }
        Integer seed = PlayerConfig.isColorFromCover() ? PlayerArt.cachedSeed(current) : null;
        animateColors(seed != null
                ? coverPalette(current, seed, paletteDark())
                : PlayerColors.fromSeed(fallbackSeed, paletteDark(), false), true);
    }

    /** The Effects group's Scrolling titles gate for the sheet's labels, full and small. */
    public void applyMarquee() {
        // The landscape dock is the app's metadata block: capped, centred and ellipsized, never
        // scrolling (CompactNowPlayingHeader's centered block) — the marquee stays the full
        // player's look, and with it off the dock's overflow draws through the ellipsized
        // layout, which setCentered centres (1.12.187's flag never reached this path — the
        // audit's Q1b).
        boolean on = PlayerConfig.isMarqueeInPlayer() && !landscapeLook;
        titleView.setMarqueeEnabled(on);
        artistView.setMarqueeEnabled(on);
        smallTitle.setMarqueeEnabled(on);
        smallArtist.setMarqueeEnabled(on);
    }

    private class PlayerLayout extends ViewGroup {

        private int coverSize;
        private int stageHeight;
        /** The landscape lyrics panel's box; portrait spans the full width and leaves this at 0. */
        private int panelLeft;
        private int panelWidth;
        /** The two times' text widths, read UNSPECIFIED beside the row's measure — the bar's
         *  side insets (the weighted measured width is half the row, the audit's P1). */
        private int timeNowTextW;
        private int timeLeftTextW;
        /** The spec whose stale-container mismatch already asked for one re-layout. */
        private int staleBoundsFixedFor;
        private int staleBoundsRetries;

        // The landscape geometry, one constant per source line from Spicy Lyrics Mobile's
        // ui/nowplaying/LandscapeMetrics.kt. Their page is the screen inside the cutout's insets;
        // cqw/cqh are percentages of its width and height.
        /** :30 — --NowBarWidth: calc(min(30cqw, 52cqh) * 1.1). */
        private static final float COVER_SHARE_W = 0.30f;
        private static final float COVER_SHARE_H = 0.52f;
        private static final float COVER_GROW = 1.1f;
        /** :33 — --NowBarRightSpacing: calc(var(--NowBarWidth) / 4). */
        private static final float INNER_SHARE = 0.25f;
        /** :39 — --NowBarLeftSpacing: (50cqw - width - rightSpacing) * .7. */
        private static final float EDGE_TIGHTEN = 0.7f;
        /** :116 — the lyric text starts at (50cqw - NowBarRightSpacing * .3) * .9. */
        private static final float TEXT_START_INNER = 0.3f;
        private static final float TEXT_START_TIGHTEN = 0.9f;
        /** :117 — the lyric text ends at NowBarLeftSpacing * .35 from the far edge. */
        private static final float TEXT_END_GAP = 0.35f;
        /** CompactHeaderMetrics.kt:139 — the lyric column's own 5% inset, per side. */
        private static final float LYRICS_SIDE_INSET = 0.05f;
        /** The cover top's timeline-under-cover variant (LandscapeMetrics.kt:45): 50cqh - cover*.625. */
        private static final float COVER_TOP_SHARE = 0.625f;
        /** PanelTimeline's pads (LyricsControls.kt:1116): start/end 1%, top 4.5%, bottom 3% of the cover. */
        private static final float TL_SIDE_PAD = 0.01f;
        private static final float TL_TOP_PAD = 0.045f;
        /** The bar margin each side of the times (PanelTimeline :1119): 1.5% of the cover. */
        private static final float TL_BAR_MARGIN = 0.015f;
        /** PanelTimeline's bar (LyricsControls.kt:1120-1121): 1.7% of the page's height, 2.3% dragging. */
        private static final float BAR_HEIGHT_SHARE = 0.017f;
        private static final float BAR_HEIGHT_DRAG_SHARE = 0.023f;
        /** PanelTimeline's bottom pad (LyricsControls.kt:1116): 3% of the cover — the block's own, between the bar and the text. */
        private static final float TL_BOTTOM_PAD = 0.03f;
        /** The lyrics page's focus anchor (MainActivity.kt:2149-2150): the single lyrics
         *  composition passes focusAnchorFraction 0.5 — the sung line centres — where the
         *  library default 0.25 is the portrait look this list keeps. */
        private static final float LYRICS_ANCHOR_FRACTION = 0.5f;
        /** The centred lift (MainActivity.kt:1362-1364 at v0.20.1): 60px high against lyrics at
         *  their size here, i.e. 60f * lyricSp / 56f * density, riding the resolved face — we have
         *  no lyrics-scale setting, and at scale 1 the resolved face is the number the app's own
         *  lift multiplies too. Was 30: the reference raised it in v0.20.1 (upstream 0742e0c,
         *  "higher centre"). */
        private static final float LYRICS_ANCHOR_LIFT_PX = 60f;

        PlayerLayout(Context context) {
            super(context);
            setClipChildren(false);
            setClipToPadding(false);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            // TEMP §BH probe (stripped at green): the pass's laps (report B1).
            bhT0 = SystemClock.elapsedRealtime();
            bhLapSet = bhLapLyrics = bhLapCover = bhLapCtl = 0;
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = MeasureSpec.getSize(heightMeasureSpec);
            int top = getStatusBarHeight();
            int bottom = getBottomInset();
            // The app's own shape test (MainActivity.kt:596): a window-shape question, answered
            // every pass, not a listener. The portrait path below is byte for byte what it was.
            boolean landscape = width > height;
            if (!landscape) {
                // §BH: a portrait measure ran — a later landscape flip is a genuine rotate.
                livedPortrait = true;
            }
            if (landscape != landscapeLook) {
                // Before anything is measured: the look hides the small song card, whose absence
                // the panel's own measure below has to account for.
                long bhS = SystemClock.elapsedRealtime();
                setLandscape(landscape);
                bhLapSet = SystemClock.elapsedRealtime() - bhS;
            }
            if (landscapeLook) {
                // The host's container can keep its portrait bounds through a rotation - our
                // measure says landscape while root still carries e.g. 1114x2400, and the sheet
                // draws "cut in half". One requestLayout re-runs the window's pass with the real
                // size; §BH: the once-per-spec latch became a bounded retry (three per spec) —
                // a heal swallowed by the rotation's layout churn left that orientation's band
                // missing for the whole session (the reader's wedge, moving with the notch side).
                if (root.getWidth() > 0 && (root.getWidth() != width || root.getHeight() != height)) {
                    int key = width * 31 + height;
                    if (staleBoundsFixedFor != key) {
                        staleBoundsFixedFor = key;
                        staleBoundsRetries = 0;
                    }
                    if (staleBoundsRetries < 3) {
                        staleBoundsRetries++;
                        LyricsLog.debug("BH", "TEMP stale bounds root="
                                + root.getWidth() + "x" + root.getHeight() + " spec="
                                + width + "x" + height + " retry " + staleBoundsRetries);
                        // §BH: the 638 log's three retries all fired inside ONE measure pass —
                        // the in-pass requestLayout is consumed by the pass in progress and
                        // root kept its portrait bounds. Post it: each retry lands after the
                        // current traversal and forces its own pass.
                        root.post(root::requestLayout);
                    }
                }
                measureLandscape(width, height, top, bottom);
                setMeasuredDimension(width, height);
                bhMeasureLine("land", width, height);
                return;
            }
            panelLeft = 0;
            panelWidth = width;
            int side = dp(24);
            int contentW = Math.max(0, width - side * 2);
            int exactW = MeasureSpec.makeMeasureSpec(contentW, MeasureSpec.EXACTLY);
            header.measure(MeasureSpec.makeMeasureSpec(contentW + dp(24), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(56), MeasureSpec.EXACTLY));
            seekBar.measure(exactW, MeasureSpec.makeMeasureSpec(dp(40), MeasureSpec.EXACTLY));
            timeRow.measure(exactW, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            controls.measure(exactW, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            group.measure(exactW, MeasureSpec.makeMeasureSpec(dp(56), MeasureSpec.EXACTLY));
            titleRow.measure(exactW, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            bubble.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));

            int titleH = titleRow.getMeasuredHeight();
            int timeH = timeRow.getMeasuredHeight();
            int controlsH = controls.getMeasuredHeight();
            int seekH = dp(40);

            int fixedTop = dp(56) + dp(16);
            int fixedBottom = dp(56) + dp(28);
            int fixedMiddle = titleH + dp(6) + seekH + timeH + dp(12) + controlsH;
            int minGaps = dp(16) + dp(16);
            int availableForCover = height - top - bottom - fixedTop - fixedBottom - fixedMiddle - minGaps;

            coverSize = Math.max(dp(96), Math.min(contentW, availableForCover));
            int coverSpec = MeasureSpec.makeMeasureSpec(coverSize, MeasureSpec.EXACTLY);
            long bhS = SystemClock.elapsedRealtime();
            coverView().measure(coverSpec, coverSpec);
            bhLapCover = SystemClock.elapsedRealtime() - bhS;

            int coverBottom = top + fixedTop + coverSize;
            int groupTop = height - bottom - fixedBottom;
            int availableMiddle = groupTop - coverBottom;
            int freeSpace = availableMiddle - fixedMiddle;
            int middleTop = freeSpace > 0 ? (coverBottom + freeSpace / 2) : (coverBottom + dp(10));
            int seekTop = middleTop + titleH + dp(6);
            int stageTop = top + dp(56);
            stageHeight = Math.max(dp(120), seekTop - stageTop);

            // The lyrics panel spans the sheet's full width: the column's own inset is a share of
            // the width it lays out in (the app's 5cqw), so measuring it inside the 24dp side
            // margin compounded into nearly double the app's padding. The panel's other children
            // carry the margin themselves.
            bhS = SystemClock.elapsedRealtime();
            lyricsPanel.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(stageHeight, MeasureSpec.EXACTLY));
            bhLapLyrics = SystemClock.elapsedRealtime() - bhS;
            // The hoisted small song card (Phase 107): measured at the stage's own width, its
            // 24 dp paddings keep the content inset. The queue panel measures the same stage
            // rect the lyrics panel does.
            smallRow.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            queuePanel.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(stageHeight, MeasureSpec.EXACTLY));
            setMeasuredDimension(width, height);
            bhMeasureLine("port", width, height);
        }

        // TEMP §BH probe (stripped at green): the measure pass's line — total, then the laps
        // setLandscape / the lyrics panel / the cover / the controls (report B1).
        private void bhMeasureLine(String kind, int width, int height) {
            if (!bhFlipWindow) {
                return;
            }
            bhMeasures++;
            LyricsLog.debug("BH", "TEMP flip measure " + kind + " " + width + "x" + height
                    + " total=" + (SystemClock.elapsedRealtime() - bhT0) + " set=" + bhLapSet
                    + " lyrics=" + bhLapLyrics + " cover=" + bhLapCover + " ctl=" + bhLapCtl);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            // The seek plate draws last, above everything — the transport-hold's own preview
            // pill (Phase 104 Part D, the app's PlayerLayout.dispatchDraw :3440-3461).
            drawSeekPlate(canvas);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            bhLayoutT0 = SystemClock.elapsedRealtime();
            int width = r - l;
            int height = b - t;
            int top = getStatusBarHeight();
            int bottom = getBottomInset();
            if (landscapeLook) {
                layoutLandscape(width, height, top, bottom);
                // §BH: the pass that completes a held flip's new arrangement starts its run.
                startFlipMorphIfReady();
                if (seeking) {
                    layoutBubble();
                }
                bhLayoutLine("land");
                return;
            }
            int side = dp(24);
            int contentW = Math.max(0, width - side * 2);

            int y = top;
            header.layout(side - dp(12), y, side - dp(12) + header.getMeasuredWidth(), y + dp(56));

            int stageTop = top + dp(56);
            int coverTop = stageTop + dp(16);
            int coverLeft = (width - coverSize) / 2;
            coverView().layout(coverLeft, coverTop, coverLeft + coverSize, coverTop + coverSize);
            int coverBottom = coverTop + coverSize;

            int groupTop = height - bottom - dp(28) - dp(56);
            group.layout(side, groupTop, side + contentW, groupTop + dp(56));

            int titleH = titleRow.getMeasuredHeight();
            int timeH = timeRow.getMeasuredHeight();
            int controlsH = controls.getMeasuredHeight();
            int seekH = dp(40);

            int fixedMiddle = titleH + dp(6) + seekH + timeH + dp(12) + controlsH;
            int availableMiddle = groupTop - coverBottom;
            int freeSpace = availableMiddle - fixedMiddle;
            int middleTop = freeSpace > 0 ? (coverBottom + freeSpace / 2) : (coverBottom + dp(10));

            int curY = middleTop;
            titleRow.layout(side, curY, side + contentW, curY + titleH);
            curY += titleH + dp(6);

            seekBar.layout(side, curY, side + contentW, curY + seekH);
            int bubbleTop = curY - dp(36);
            bubble.layout(side, bubbleTop, side + bubble.getMeasuredWidth(), bubbleTop + bubble.getMeasuredHeight());
            curY += seekH;

            timeRow.layout(side, curY, side + contentW, curY + timeH);
            curY += timeH + dp(12);

            controls.layout(side, curY, side + contentW, curY + controlsH);

            lyricsPanel.layout(0, stageTop, width, stageTop + stageHeight);
            // The hoisted card sits where the panel's first child used to: the panel top's
            // 12 dp margin + its own height. The queue panel lays at the same stage rect.
            int smallTop = stageTop + dp(12);
            smallRow.layout(0, smallTop, width, smallTop + smallRow.getMeasuredHeight());
            queuePanel.layout(0, stageTop, width, stageTop + stageHeight);
            // The app re-runs its choreography after every layout pass (place() ->
            // applyTransitions): the morph's destination rect is read from the laid-out views,
            // so a size or rotation change re-poses the stage from them.
            applyStageVisuals();

            if (seeking) {
                layoutBubble();
            }
            bhLayoutLine("port");
        }

        // TEMP §BH probe (stripped at green): the layout pass's total (report B1).
        private void bhLayoutLine(String kind) {
            if (!bhFlipWindow) {
                return;
            }
            bhLayouts++;
            LyricsLog.debug("BH", "TEMP flip layout " + kind + " total="
                    + (SystemClock.elapsedRealtime() - bhLayoutT0) + " ms");
        }

        /**
         * The landscape measure: the app's split, the reader's arrangement. The cover column
         * keeps the app's geometry - the metric cover, the timeline under it, the dock text at
         * the stage's bottom - and the controls live inside the cover (CoverControlsView).
         */
        private void measureLandscape(int width, int height, int top, int bottom) {
            // The page starts at the screen's top: in landscape the real top inset is 0 (the
            // app's own reading, MainActivity.kt:959-964 — "the page starts at the top of the
            // screen and only the bottom inset comes off"), while getStatusBarHeight() answers
            // the portrait band every orientation. The audit's P5: the phantom inset sat the
            // whole page ~1.5 × status bar too low and shrank the cover metric.
            top = topInset();
            int sideLeft = sideInsets();
            int sideRight = sideInsetsRight();

            // The app's page is the screen inside the cutout insets (LandscapeMetrics.kt:17);
            // ours also steps over the gesture pill, which in landscape sits on a side edge.
            int pageW = Math.max(0, width - sideLeft - sideRight);
            int pageH = Math.max(0, height - top - bottom);

            bubble.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));

            // The floating header: the reader's arrangement (2026-11-01) is one button on the
            // SIDE - a narrow full-height column at the page's left edge, the 3-dots riding
            // its vertical centre - so the top row is gone entirely and nothing reserves
            // height anywhere. Visible, so it is measured by this pass (a visible header
            // measured by nothing draws stale bounds).
            header.measure(MeasureSpec.makeMeasureSpec(dp(56), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));

            // The metric cover: their --NowBarWidth against the page (LandscapeMetrics.kt:30).
            int metric = Math.max(0, (int) (Math.min(pageW * COVER_SHARE_W, pageH * COVER_SHARE_H) * COVER_GROW));
            // The dock's text sizes follow the metric cover, the app's own numbers
            // (LandscapeMetrics.kt:51-57): the lyric face 56/741 of the cover with a 29.6sp floor
            // lifts the base (their textBoost), and the base drives the dock's title and the
            // timeline's times. The lyric face rides the same number as a static px override on
            // LyricsMeasure (decision 5): the app's cover-derived size with a floor and no cap,
            // replacing the width formula while landscape. A cover clamped for space keeps the
            // metric sizes - the app never clamps, and shrunken text would read as another scale.
            if (metric > 0) {
                float rawLyricSp = metric / AndroidUtilities.density * (56f / 741f);
                float lyricSp = Math.max(rawLyricSp, 29.6f);
                applyDockTextSizes(metric / AndroidUtilities.density * 0.03f * lyricSp / rawLyricSp);
                LyricsMeasure.setLandscapeFontPx(lyricSp * AndroidUtilities.density);
                // The centred anchor (the audit's F1): the app's landscape lyrics scroll like
                // its full page - mid-panel, lifted - instead of the portrait quarter, and the
                // opening rest's ceiling goes with them so the song's first lines stay at the
                // app's 25cqh (LyricsScroll.setRestTopPx).
                lyricsView.setLandscapeAnchor(LYRICS_ANCHOR_FRACTION,
                        LYRICS_ANCHOR_LIFT_PX * lyricSp / 56f * AndroidUtilities.density);
            }

            // §BD: the dock's geometry, derived from the metric cover — the reference's own
            // pads (STAGE_GUTTER 0.04 / STAGE_BOTTOM 0.05 / STAGE_GAP 0.025, LyricsControls
            // .kt:818-820) and the dock inset (1% of the cover off the page's outer edge,
            // LandscapeMetrics.kt:103). Only the stage state lays them; the numbers derive
            // either way so a mid-look flip lands on a consistent geometry.
            dockGutter = Math.round(metric * 0.04f);
            dockInset = Math.round(metric * 0.01f);
            dockBottomPad = Math.round(metric * 0.05f);
            // §BD walk r3 (the reader's measure): the stage dock's SIDE margins match the
            // bar's own visual distance from the screen bottom — the dock pad plus the
            // 40 dp touch box's slack under the drawn bar, the bottom inset included. The
            // dock runs out toward the lyrics' text start, one side margin short of it.
            float innerDock = metric * INNER_SHARE;
            int barRestEst = Math.max(1, Math.round(pageH * BAR_HEIGHT_SHARE));
            dockSideMargin = bottom + dockBottomPad + Math.max(0, (dp(40) - barRestEst) / 2);
            int lyricsStart = Math.max(0, Math.round(
                    (pageW * 0.5f - innerDock * TEXT_START_INNER) * TEXT_START_TIGHTEN));
            int dockRight = Math.max(sideLeft + dockSideMargin + 1, lyricsStart - dockSideMargin);
            dockContentW = landscapeStageUp
                    ? Math.max(metric - dockGutter * 2, dockRight - (sideLeft + dockSideMargin))
                    : Math.max(0, metric - dockGutter * 2);

            // The dock: its box is the cover's column exactly — the app centres its landscape
            // metadata on the cover (CompactNowPlayingHeader's box = the cover's), and the
            // first two cuts kept the box at the page's left edge (1.12.187 centred the text
            // inside a box that itself sat wrong; the round-2 walk's "still bottom left" is
            // that box). The heart is not in this look. §BD: with the stage up the dock is
            // the screen-edge bottom-left block instead — the content measured at the dock's
            // own width (the gutter already insets it).
            int titleW = landscapeStageUp ? dockContentW : metric;
            titleRow.measure(MeasureSpec.makeMeasureSpec(titleW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int titleH = titleRow.getMeasuredHeight();

            // The timeline (PanelTimeline, the timeline-under-cover arrangement): directly under
            // the cover, its own 1% side pads. Our times span the block so their two ends sit at
            // the bar's sides, where the app puts them.
            int tlW = landscapeStageUp
                    ? dockContentW
                    : Math.max(0, metric - (int) (metric * TL_SIDE_PAD * 2f));
            seekBar.measure(MeasureSpec.makeMeasureSpec(tlW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(40), MeasureSpec.EXACTLY));
            timeRow.measure(MeasureSpec.makeMeasureSpec(tlW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            // Both bar styles draw at the app's PanelTimeline heights in landscape (decision 4);
            // the override changes the drawn height only - the touch box above keeps dp(40), or
            // a 6 dp bar would be unseekable.
            seekBar.setLandscapeBarHeights(pageH * BAR_HEIGHT_SHARE, pageH * BAR_HEIGHT_DRAG_SHARE);
            // The bar's side insets are the times' text widths (the audit's P1 fix): the two
            // views are weight(1f) children of an EXACTLY-measured row, so their measured width
            // is half the row, not their text. Read from the paint, never by re-measuring the
            // views — a LinearLayout lays its children out from their measured widths, so
            // 1.12.187's in-place re-measure stacked both times at the row's left (the round-2
            // walk's regression). "tnum" keeps measureText faithful; updateTimes' gated
            // requestLayout re-fits on a digit-count change.
            CharSequence nowText = timeNow.getText();
            timeNowTextW = nowText.length() == 0 ? 0 : Math.round(timeNow.getPaint().measureText(nowText, 0, nowText.length()));
            CharSequence restText = timeLeft.getText();
            timeLeftTextW = restText.length() == 0 ? 0 : Math.round(timeLeft.getPaint().measureText(restText, 0, restText.length()));

            // The cover-clamp's fit (the app never clamps, ours only when the phone is too
            // short for the picture, the timeline and the text at once): the app's rhythm puts
            // the timeline block directly under the cover and the text directly under the
            // block (CompactNowPlayingHeader's expanded offset, "right under the timeline"),
            // so the cover's room is the page minus that whole stack and a breath.
            int tlTopPad = (int) (metric * TL_TOP_PAD);
            int tlBottomPad = (int) (metric * TL_BOTTOM_PAD);
            int barRestH = Math.max(1, Math.round(seekBar.getLandscapeBarHeight()));
            int fit = height - bottom - top - tlTopPad - barRestH - tlBottomPad - titleH - dp(8);
            coverSize = Math.max(0, Math.min(metric, fit));
            if (!landscapeStageUp && coverSize != metric) {
                // The clamp engaged: the dock's text fitted itself for a wider box than it
                // will be laid in (the audit's metric-vs-clamp note) — re-fit at the clamped
                // width, which is what the fit above reads. The stage dock measured at its
                // own content width above; the clamp only shapes the (hidden) card.
                titleRow.measure(MeasureSpec.makeMeasureSpec(coverSize, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            }
            int coverSpec = MeasureSpec.makeMeasureSpec(coverSize, MeasureSpec.EXACTLY);
            long bhS = SystemClock.elapsedRealtime();
            cover.measure(coverSpec, coverSpec);
            bhLapCover = SystemClock.elapsedRealtime() - bhS;
            bhS = SystemClock.elapsedRealtime();
            if (landscapeStageUp) {
                // §BD walk r1 (the reader's revision): the controls float over the stage at
                // the cover's own width, full height — Row A at the top, the transport at
                // the section's middle (the normal onLayout geometry does both).
                coverControls.measure(coverSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
            } else {
                coverControls.measure(coverSpec, coverSpec);
            }
            bhLapCtl = SystemClock.elapsedRealtime() - bhS;
            // The cover's corners are the app's 2% of it in landscape (COVER_CORNER_FRACTION,
            // LyricsControls.kt:805); the outline provider, both root morph corners and the
            // morph's target read the one field.
            setCoverRadius(Math.round(coverSize * CoverControlsView.COVER_CORNER_FRACTION));

            // The lyrics box beside the panel (LandscapeMetrics.kt:112-125): the text runs from
            // (50cqw - inner * .3) * .9 to w - edge * .35. The panel is widened by its own 5%
            // column inset so LyricsMeasure's internal inset lands the text on those edges - the
            // same compensation Phase 38's portrait width math does. The box follows the cover
            // actually drawn (the clamp above), not the metric one.
            float inner = coverSize * INNER_SHARE;
            float edge = Math.max(0f, (pageW * 0.5f - coverSize - inner) * EDGE_TIGHTEN);
            float textStart = Math.max(0f, (pageW * 0.5f - inner * TEXT_START_INNER) * TEXT_START_TIGHTEN);
            float textEnd = Math.max(textStart, pageW - edge * TEXT_END_GAP);
            panelWidth = (int) ((textEnd - textStart) / (1f - 2f * LYRICS_SIDE_INSET));
            panelLeft = sideLeft + (int) (textStart - panelWidth * LYRICS_SIDE_INSET);
            // The panel's height is the full column height between the insets; the source line
            // rides inside it at the bottom, as in portrait. The lyric column's own top gap is
            // the floating header's band height while landscape (the plan's conditional; the
            // portrait 26 dp returns on rotate-back) — Phase 61's edge mask fades whatever
            // still passes under the row.
            stageHeight = Math.max(dp(120), height - bottom - top);
            bhS = SystemClock.elapsedRealtime();
            lyricsPanel.measure(MeasureSpec.makeMeasureSpec(panelWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(stageHeight, MeasureSpec.EXACTLY));
            bhLapLyrics = SystemClock.elapsedRealtime() - bhS;

            // §BD: the stage span's feed — the panel's side of the screen, from the outer
            // edge (the video runs under the cutout band, the reference's own shape) to
            // edgeSpacing + cover + feather (LandscapeMetrics.kt:94-100). The backdrop
            // rebuilds its feather shader and re-fits the video on the change.
            if (landscapeStageUp) {
                float feather = coverSize * 0.45f;
                stageSpanRight = sideLeft + edge + coverSize + feather;
                stageFeather = feather;
                backdrop.setStageSpan(stageSpanRight, feather);
            } else {
                stageSpanRight = 0f;
            }
        }

        private void layoutLandscape(int width, int height, int top, int bottom) {
            top = topInset();
            int sideLeft = sideInsets();
            int sideRight = sideInsetsRight();
            int pageW = Math.max(0, width - sideLeft - sideRight);

            // The floating header: the full-height left column (the 3-dots ride its vertical
            // centre), padded by the side inset so it clears the punch-hole band. It sits in
            // the edge gutter - nothing else moves for it.
            header.layout(sideLeft, 0, sideLeft + header.getMeasuredWidth(), height);

            // The cover, at the app's edge-spacing position (LandscapeMetrics.kt:61) and its own
            // top (LandscapeMetrics.kt:45, the timeline-under-cover variant: 50cqh - cover * .625).
            float inner = coverSize * INNER_SHARE;
            float edge = Math.max(0f, (pageW * 0.5f - coverSize - inner) * EDGE_TIGHTEN);
            int colLeft = sideLeft + (int) edge;
            int coverTop = top + Math.max(0, height - top - bottom) / 2 - (int) (coverSize * COVER_TOP_SHARE);
            cover.layout(colLeft, coverTop, colLeft + coverSize, coverTop + coverSize);
            if (landscapeStageUp) {
                // §BD: the stage is up — the card stays laid at its own rect (invisible
                // under the stage; its swipe machinery and flight geometry unchanged) and
                // the dock owns the bottom-left instead.
                layoutLandscapeDock(height, bottom, sideLeft);
                lyricsPanel.layout(panelLeft, top, panelLeft + panelWidth, top + stageHeight);
                return;
            }
            // The controls sit exactly over the cover's laid bounds, every pass.
            // §BH: through the stage flip's hold — the held rect while the flip is armed.
            layoutControls(colLeft, coverTop, colLeft + coverSize, coverTop + coverSize);

            // The timeline directly under the cover (PanelTimeline): the block starts at the
            // cover's bottom and carries its own pads - top 4.5% of the cover, then the bar at
            // its drawn height, then bottom 3% of the cover. In the app's beside branch the
            // row's height IS the bar's ("only the bar's own height takes room; the touch band
            // spills over the padding around it"), so the block hugs the bar and the old read
            // - the drawn bar centred in a 40 dp view box - showed as dead space above and
            // below it on both styles (the reader's 2026-11-01 walk).
            int tlLeft = colLeft + (int) (coverSize * TL_SIDE_PAD);
            int tlW = Math.max(0, coverSize - (int) (coverSize * TL_SIDE_PAD * 2f));
            int tlTopPad = Math.round(coverSize * TL_TOP_PAD);
            int tlBottomPad = Math.round(coverSize * TL_BOTTOM_PAD);
            int barRestH = Math.max(1, Math.round(seekBar.getLandscapeBarHeight()));
            int barCentreY = coverTop + coverSize + tlTopPad + barRestH / 2;
            int seekH = dp(40);
            int timeH = timeRow.getMeasuredHeight();
            // The times centre against the drawn bar (the app's beside layout), not the box.
            layoutThroughFlip(flipTime, timeRow, tlLeft, barCentreY - timeH / 2, tlLeft + tlW, barCentreY - timeH / 2 + timeH);
            int barMargin = (int) (coverSize * TL_BAR_MARGIN);
            int barLeft = Math.max(tlLeft, tlLeft + timeNowTextW + barMargin);
            int barRight = Math.max(barLeft + 1, tlLeft + tlW - timeLeftTextW - barMargin);
            // The view keeps the 40 dp touch band and draws the bar at its centre, so the band
            // spills over the pads the way the app's own does; the engage's growth stays
            // centred on this spot (the app grows downward - a few px during the 280 ms drag).
            layoutThroughFlip(flipSeek, seekBar, barLeft, barCentreY - seekH / 2, barRight, barCentreY - seekH / 2 + seekH);
            int bubbleTop = coverTop + coverSize + tlTopPad - dp(36);
            bubble.layout(colLeft, bubbleTop, colLeft + bubble.getMeasuredWidth(), bubbleTop + bubble.getMeasuredHeight());

            // The dock's text block: the app hangs it directly under the timeline block
            // (CompactNowPlayingHeader's expanded offset: artTop + artSize + belowHeightPx,
            // "right under the timeline where that sits there") - the slack stays BELOW the
            // text, where the app leaves it. The old pair of anchors (wavy pinned the block
            // to the screen's bottom, glass followed the 40 dp box) read as dead space around
            // the bar and an info block glued to the bottom edge - the reader's 2026-11-01
            // walk. One rhythm for both styles: the app has no glass/wavy split here.
            int titleH = titleRow.getMeasuredHeight();
            int textTop = coverTop + coverSize + tlTopPad + barRestH + tlBottomPad;
            layoutThroughFlip(flipTitle, titleRow, colLeft, textTop, colLeft + coverSize, textTop + titleH);

            lyricsPanel.layout(panelLeft, top, panelLeft + panelWidth, top + stageHeight);
        }

        /**
         * §BD walk r1 (the reader's revision): the bottom-left dock carries the title block
         * and the timeline (bar + times) ONLY, pinned to the screen edge — the controls
         * float over the stage instead (Row A at the top of the left section, the transport
         * at its middle). The reference's own pads: the dock inset (1% of the cover off the
         * inset edge, LandscapeMetrics.kt:103), the content gutter (4%), the bottom pad
         * (5%) — the 3-dots column's 56 dp must not shift it (the reader's locked decision
         * 4). The dock is static: it sticks to the bottom-left whatever the controls do.
         */
        private void layoutLandscapeDock(int height, int bottom, int sideLeft) {
            int contentL = sideLeft + dockSideMargin;
            // The dock's timeline block: the bar's touch box IS the block (the app's beside
            // rhythm — only the bar's own height takes room), bottom-anchored at the pad.
            int seekH = dp(40);
            int dockBottom = height - bottom - dockBottomPad;
            int barCentreY = dockBottom - seekH / 2;
            int timeH = timeRow.getMeasuredHeight();
            layoutThroughFlip(flipTime, timeRow, contentL, barCentreY - timeH / 2, contentL + dockContentW, barCentreY - timeH / 2 + timeH);
            // The bar's side insets are the times' text widths (the audit's P1 fix, the
            // same rule the under-cover arrangement runs).
            int barMargin = (int) (coverSize * TL_BAR_MARGIN);
            int barLeft = Math.max(contentL, contentL + timeNowTextW + barMargin);
            int barRight = Math.max(barLeft + 1, contentL + dockContentW - timeLeftTextW - barMargin);
            layoutThroughFlip(flipSeek, seekBar, barLeft, barCentreY - seekH / 2, barRight, barCentreY - seekH / 2 + seekH);
            int bubbleTop = barCentreY - seekH / 2 - dp(36);
            bubble.layout(contentL, bubbleTop, contentL + bubble.getMeasuredWidth(), bubbleTop + bubble.getMeasuredHeight());
            // The title block directly above the timeline — the reference's "no spacer:
            // the bar's touch height already stands it clear" (LyricsControls.kt:794).
            int titleH = titleRow.getMeasuredHeight();
            int titleTop = dockBottom - seekH - titleH;
            layoutThroughFlip(flipTitle, titleRow, contentL, titleTop, contentL + dockContentW, titleTop + titleH);
            // The floating controls: the cover's own width, full height — Row A at the top,
            // the transport at the middle. §BD walk r3 (the reader's line): the controls'
            // middle point rides the PROGRESS BAR's centre — a virtual line through the
            // bar's middle carries the transport's play glyph and Row A's queue button.
            int barCentreX = (barLeft + barRight) / 2;
            int controlsLeft = Math.max(0, barCentreX - coverSize / 2);
            // §BH: through the stage flip's hold — the held rect while the flip is armed.
            layoutControls(controlsLeft, 0, controlsLeft + coverSize, height);
        }

        /**
         * The landscape page's real top inset: 0 under gesture navigation (the app's own
         * reading — the page starts at the screen's top), the status/cutout band where a
         * landscape top edge actually carries one. getStatusBarHeight() answers the portrait
         * dimen for every orientation, which is the phantom top the audit's P5 found.
         */
        private int topInset() {
            int top = 0;
            if (Build.VERSION.SDK_INT >= 23) {
                WindowInsets insets = getRootWindowInsets();
                if (insets != null) {
                    if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                        top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        top = Math.max(top, insets.getInsets(WindowInsets.Type.statusBars()).top);
                    }
                }
            }
            return top;
        }

        /**
         * The left inset the landscape columns pad their outer edge by: the punch hole and, on
         * gesture navigation, the pill both sit on a landscape side edge, and the sheet draws
         * under both. DisplayCutout is API 28 and the modern insets API 30 - the device is 33,
         * and older phones simply get no side padding, as in portrait.
         */
        private int sideInsets() {
            int left = 0;
            if (Build.VERSION.SDK_INT >= 23) {
                WindowInsets insets = getRootWindowInsets();
                if (insets != null) {
                    if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                        left = insets.getDisplayCutout().getSafeInsetLeft();
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        Insets nav = insets.getInsets(WindowInsets.Type.navigationBars());
                        left = Math.max(left, nav.left);
                    }
                }
            }
            return left;
        }

        private int sideInsetsRight() {
            int right = 0;
            if (Build.VERSION.SDK_INT >= 23) {
                WindowInsets insets = getRootWindowInsets();
                if (insets != null) {
                    if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                        right = insets.getDisplayCutout().getSafeInsetRight();
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        Insets nav = insets.getInsets(WindowInsets.Type.navigationBars());
                        right = Math.max(right, nav.right);
                    }
                }
            }
            return right;
        }
    }
}
