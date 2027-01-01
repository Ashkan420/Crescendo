package crescendo.player;

import android.app.Dialog;
import android.animation.AnimatorSet;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.media3.exoplayer.audio.AudioSink;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.audioinfo.AudioInfo;
import org.telegram.messenger.AnimationNotificationsLocker;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MusicPlayerService;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBarLayout;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AudioPlayerAlert;
import org.telegram.ui.Components.FragmentContextView;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

import crescendo.player.translation.GeniusSongPages;
import crescendo.player.translation.GeniusTranslationCache;
import crescendo.player.translation.TranslationCache;
import crescendo.player.translation.TranslationEngine;
import crescendo.player.translation.TranslationHold;
import crescendo.player.translation.TranslationLanguages;

public final class PlayerHook {

    private static final List<XC_MethodHook.Unhook> unhooks = new ArrayList<>();
    private static boolean active = false;
    public static volatile boolean allowClassicPlayer = false;
    private static final ThreadLocal<Integer> fcvPrevStyle = new ThreadLocal<>();
    /**
     * Phase 114: the restyled mini's state. {@link #knownFcvs} records every
     * {@link FragmentContextView} the checkPlayer hook has seen (the settings-flip and
     * navigation sweeps walk it); {@link #miniHelpers} holds the one {@link MiniPlayerUiHelper}
     * per host FCV, matched by identity, pruned as the weak refs die.
     */
    private static final List<WeakReference<FragmentContextView>> knownFcvs = new ArrayList<>();
    private static final List<WeakReference<MiniPlayerUiHelper>> miniHelpers = new ArrayList<>();
    /** Per-name cache of the FCV private fields the restyle hooks read (§ the old per-call
     * getDeclaredField pattern, folded into one map). */
    private static final Map<String, Field> fcvFieldCache = new HashMap<>();
    /** The 13.1.1 host's own helper field, resolved once; {@link #fcvMiniPlayerFieldMissing}
     * marks the 12.x answer (no such field - no rival restyler can exist there). */
    private static Field fcvMiniPlayerField;
    private static boolean fcvMiniPlayerFieldMissing;
    /** The pre-body visible read the checkPlayer before-hook stashes for the bind's
     * animated flag (the app passes the OLD visible from inside checkPlayer). */
    private static final ThreadLocal<Boolean> checkPlayerWasVisible = new ThreadLocal<>();
    /** The save-layer id the dispatchDraw before-hook opened for the swipe/ring draw. */
    private static int dispatchSwipeSave = -1;
    /** View.setMeasuredDimension is protected - the onMeasure shrink hook invokes it reflected. */
    private static Method setMeasuredDimensionMethod;
    /**
     * True only while the activity's own pause is walking its fragment chain — minimize and
     * screen off, not fragment navigation, which pauses fragments without the activity pausing.
     * {@link PlayerSheet#dismiss} consults it to survive the host's pause-dismissal, which is
     * what keeps the player open across minimize and screen-off returns.
     */
    private static volatile boolean activityPausing;

    /** Whether the current dismiss is the host's fragment-pause one; see {@link #activityPausing}. */
    public static boolean isActivityPausing() {
        return activityPausing;
    }

    // Phase 130: the generation handshake. Every write_plugin starts a new dex classloader
    // whose start() runs while the old generation's hooks stay registered (the DevServer
    // never calls on_plugin_unload), and every dedup below is a per-classloader static - so
    // without a shared signal a second MiniPlayerUiHelper attaches to the same bar. The
    // stamp lives in the app classloader's System properties, the one store both
    // generations see; a mismatch on any gated path retires this generation.
    private static final String GENERATION_PROPERTY = "crescendo.player.hook.generation";
    private static volatile String generationStamp;
    private static volatile boolean retired;
    private static volatile boolean handoverPending;
    /** The foreground activity, populated by the onResume hook - the handover sweep's decor
     * source, and the belt that re-runs a sweep which fired while the app was backgrounded. */
    private static WeakReference<LaunchActivity> lastLaunchActivity;

    private static final NotificationCenter.NotificationCenterDelegate ncDelegate = (id, account, args) -> {
        try {
            // Phase 130: a superseded generation must not keep serving playback events (and
            // re-attaching its mini through ensureMiniPlayerAttached) once a newer one claimed.
            if (checkRetired()) {
                return;
            }
            if (id == NotificationCenter.messagePlayingDidStart || id == NotificationCenter.messagePlayingPlayStateChanged) {
                ensureMiniPlayerAttached();
                if (id == NotificationCenter.messagePlayingDidStart) {
                    syncMusicSpeed();
                    // Karaoke is per-song: every new bind — the same track coming around again
                    // after a repeat included — starts clean, tick off, strength back at the
                    // activation default.
                    clearKaraoke();
                    // The chain wrap rides every bind: Telegram's player does not outlive a
                    // track (the audio session changes with it), so the wrap is redone ahead
                    // of the codec opening and building the track's pipeline. The 1.12.145
                    // freeze this once parked was the processor, not the wrap: its unflipped
                    // output buffer (1.12.147) and its EMPTY_BUFFER self-put (1.12.148).
                    KaraokeController.ensureWrappedForBind();
                    AndroidUtilities.runOnUIThread(PlayerHook::syncMusicSpeed, 80);
                }
                // The equalizer's session read can race the audio pipeline at track start; the
                // state change a beat later is the second chance that finds the AudioTrack live.
                AndroidUtilities.runOnUIThread(PlayerHook::ensureEqSession, 300);
            }
        } catch (Throwable ignored) {
        }
    };

    public static void syncMusicSpeed() {
        try {
            MediaController mc = MediaController.getInstance();
            MessageObject mo = mc.getPlayingMessageObject();
            if (mo != null && mo.isMusic()) {
                float speed = mc.getPlaybackSpeed(true);
                if (Math.abs(speed - 1f) > 0.001f) {
                    mc.setPlaybackSpeed(true, speed);
                }
                applyPlaybackParameters();
            }
        } catch (Throwable ignored) {
        }
    }

    private PlayerHook() {
    }

    public static synchronized void start() {
        if (active) return;
        active = true;
        // Phase 130: the claim is start()'s first act - the stamp must be written before any
        // hook exists, so a predecessor's very next gated path sees the mismatch.
        claimGeneration();
        PlayerConfig.load();
        // The rhythm side reads the prefs through its own volatile mode gates (Phase 105),
        // which a settings push writes — but a fresh process never pushed anything, so the
        // analyzer would stay off until the reader touched settings once. Seed both here.
        RhythmController.setMode(PlayerConfig.getBackgroundRhythm());
        RhythmController.setSpeedFollowsBpm(PlayerConfig.isSpeedFollowsBpm());
        migrateOnlineSources();

        hookPlayerAlert();
        hookFragmentContextView();
        hookNavigationLayout();
        hookVideoPlayerSpeed();
        hookVideoPlayerPrepare();
        hookCrossfade();
        hookNormalizer();
        hookSettingsRestore();
        // The normalizer's offset/leveling answer, seeded like the rhythm side's (a fresh
        // process never pushed anything); the current track is picked up only with the switch
        // on — the source's init_current, mirrored by the setEnabled(true) path.
        PlayerNormalizer.syncFromConfig();
        if (PlayerConfig.isNormalizerEnabled()) {
            PlayerNormalizer.startForLoad();
        }
        hookAudioInfoCache();
        hookMetadataSanitizer();
        hookPlayerLauncher();
        // 13.5.0 moved the TL types PlayerActions' requests use (HostTl's header). The probe
        // names the generation this host speaks and the first lookup that fails, so a host
        // that moves again shows up here instead of at the first "Save to my profile".
        LyricsLog.info("tl", HostTl.probe());

        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            NotificationCenter nc = NotificationCenter.getInstance(a);
            nc.addObserver(ncDelegate, NotificationCenter.messagePlayingDidStart);
            nc.addObserver(ncDelegate, NotificationCenter.messagePlayingPlayStateChanged);
        }
        ensureMiniPlayerAttached();
    }

    // The Canvas master switch (Phase 68, the §O revamp): the ask still rides the consult and
    // the memo caps the repeat cost; the flip's live half re-evaluates the open sheet's ambient
    // (the stage look's applyCanvasSwitch died with the stage — §O's re-scope). The first 68a
    // build forgot this forwarder: invoke_hook matches against PlayerHook only, so the Python
    // flip silently answered null and the gate never opened.
    public static void setCanvasEnabled(boolean enabled) {
        PlayerConfig.setCanvasEnabled(enabled);
        if (PlayerSheet.instance != null) {
            PlayerSheet.instance.applyCanvasAmbient();
        }
    }

    // §AP: the Canvas section's conditional rows gate on the live master (the tint rows'
    // r15 shape — Java live, store fallback, fail-open show). A getter on PlayerHook, not
    // PlayerConfig: invoke_hook matches against PlayerHook only (the 68a lesson below).
    public static boolean getCanvasEnabled() {
        return PlayerConfig.isCanvasEnabled();
    }

    // §AR: the canvas_ambient switch retires — with it off the sheet detached the only
    // on-screen consumer and nothing was ever drawn (the master is the feature). No forwarder:
    // Python's migration drops the key, and the Java side lost its pref with it.

    // §AQ: the tint drop's flip re-inks the open sheet's tint surfaces at once — while the
    // canvas is up the drop lands immediately, off it restores them (the reader's "just make
    // sure that while canvas is there, it doesnt have a tint").
    public static void setCanvasTintDrop(boolean enabled) {
        PlayerConfig.setCanvasTintDrop(enabled);
        if (PlayerSheet.instance != null) {
            PlayerSheet.instance.onCanvasTintDropChanged();
        }
    }

    // §AS: no live apply — the option arms at the next reveal end (the once-per-seat latch
    // reads it when the canvas's reveal completes).
    public static void setCanvasAutoHide(int option) {
        PlayerConfig.setCanvasAutoHide(option);
    }

    // §BC: the ambient band's scope — the melt reads the pref live through the sheet's
    // per-frame feed (applyImmersive's tail), so a flip lands on the next stage frame.
    public static void setCanvasAmbientBand(int scope) {
        PlayerConfig.setCanvasAmbientBand(scope);
    }

    // §BA: the immersive dock's flip — off un-docks at once, on re-arms when the canvas
    // holds (the sheet's own gate re-reads).
    public static void setCanvasImmersive(boolean enabled) {
        PlayerConfig.setCanvasImmersive(enabled);
        if (PlayerSheet.instance != null) {
            PlayerSheet.instance.onCanvasImmersiveChanged();
        }
    }

    public static synchronized void stop() {
        if (!active) return;
        active = false;
        PlayerEqEngine.onSession(0);

        teardownHooks();
        PlayerCrossfade.shutdown();
        PlayerNormalizer.shutdownForStop();
        // The audio path's other passengers go with it: the karaoke processor stays in the
        // host's sink chain until the next track rebuilds it, so it is sent to passthrough,
        // and the rhythm analyzer stops reading the audio thread.
        KaraokeController.shutdownForStop();
        RhythmController.setMode(RhythmController.MODE_OFF);

        AndroidUtilities.runOnUIThread(() -> {
            // Phase 130, the two-bar repro's root: the DevServer's reload unloads the old
            // module AFTER the new one attached (the device's load-then-unload order), so
            // this stop's classic hand-back used to re-show the classic children the new
            // layer had just hidden - the reader's "ours, and telegram's below it". When the
            // shared property says a newer generation claimed, the hand-back is remove-only:
            // this generation's own views come off, the bar belongs to the new layer.
            String stamp = generationStamp;
            boolean outgrown = stamp != null && !stamp.equals(System.getProperty(GENERATION_PROPERTY));
            handBackMiniHelpers(!outgrown);

            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.dismissImmediately();
                } catch (Throwable ignored) {
                }
                PlayerSheet.instance = null;
            }

            // The organizer is a fragment, not a sheet: closing it is finishFragment, which is
            // harmless when it is not the fragment on top.
            if (PlayerSourcesOrganizer.instance != null) {
                try {
                    PlayerSourcesOrganizer.instance.finishFragment();
                } catch (Throwable ignored) {
                }
                PlayerSourcesOrganizer.instance = null;
            }
        });
    }

    /** The hook + observer teardown shared by {@link #stop()} and {@link #retire()}. */
    private static void teardownHooks() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            NotificationCenter nc = NotificationCenter.getInstance(a);
            nc.removeObserver(ncDelegate, NotificationCenter.messagePlayingDidStart);
            nc.removeObserver(ncDelegate, NotificationCenter.messagePlayingPlayStateChanged);
        }
        for (XC_MethodHook.Unhook unhook : unhooks) {
            try {
                unhook.unhook();
            } catch (Throwable ignored) {
            }
        }
        unhooks.clear();
    }

    /** The remove-only hand-back, for paths that run because a newer generation owns the
     * bar: this generation's own views come off the host, the shared classic children stay
     * as the new layer styled them. */
    private static void removeOwnMiniViews() {
        for (int i = miniHelpers.size() - 1; i >= 0; i--) {
            MiniPlayerUiHelper helper = miniHelpers.get(i).get();
            if (helper == null) {
                miniHelpers.remove(i);
                continue;
            }
            try {
                helper.removeFromHost();
            } catch (Throwable ignored) {
            }
        }
        miniHelpers.clear();
        knownFcvs.clear();
    }

    /** The UI half of every exit path (Phase 130): with {@code restoreControls} the classic
     * hand-back runs on each live helper (the clean disable, where no newer generation
     * exists); without it - a newer generation claimed and its layer owns the shared
     * classic children - the helper only takes its own views off the host. Both clear the
     * lists so no sweep can find them again. */
    private static void handBackMiniHelpers(boolean restoreControls) {
        for (int i = miniHelpers.size() - 1; i >= 0; i--) {
            MiniPlayerUiHelper helper = miniHelpers.get(i).get();
            if (helper == null) {
                miniHelpers.remove(i);
                continue;
            }
            if (helper.getHost() instanceof FragmentContextView) {
                if (restoreControls) {
                    deactivateMiniPlayer(helper, (FragmentContextView) helper.getHost(), true);
                } else {
                    try {
                        helper.removeFromHost();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        miniHelpers.clear();
        knownFcvs.clear();
    }

    // ==================== Phase 130: the generation handover ====================

    /**
     * start()'s first act: claim the generation stamp in the shared System properties. A
     * predecessor stamp means a previous dex generation is still live (its hooks registered,
     * its helpers on the bar) - the handover sweep hands the bar over. A missing stamp means
     * either a fresh process or the one pre-Phase-130 window (1.12.348 and older never wrote
     * one); the stampless scan inside the sweep is the discriminator - it no-ops on a fresh
     * process and force-retires the foreign generation otherwise.
     */
    private static void claimGeneration() {
        String stamp = "crescendo-" + Integer.toHexString(System.identityHashCode(PlayerHook.class.getClassLoader()));
        generationStamp = stamp;
        System.setProperty(GENERATION_PROPERTY, stamp);
        handoverPending = true;
        AndroidUtilities.runOnUIThread(PlayerHook::handoverSweep);
    }

    /**
     * The handover sweep, posted from the claim and re-run by the onResume belt while
     * {@link #handoverPending} stands. Two halves, both with no host behavior of their own:
     * the predecessors retire through their own gates (one direct delegate call each -
     * their gate runs, the body sees a foreign id and stops), then the attach re-runs our
     * own {@link #ensureMiniPlayer} on the VISIBLE FCVs only. The plan's original shape -
     * invoking {@code checkPlayer(true)} on every decor FCV - was wrong twice over, both
     * on the device (2026-11-12): the call is not an idempotent re-check on a hidden bar
     * but the app's attach-time SHOW, so the sweep forced hidden FragmentContextViews
     * visible and stacked a second mini on the main screen (the reader's screenshot);
     * and it needed a per-generation activity reference a foreground-stable write never
     * has. Never called from inside a checkPlayer hook - the reentrancy would recurse;
     * only posted, or from onResume.
     */
    private static void handoverSweep() {
        if (retired) {
            return;
        }
        retirePredecessors();
        LaunchActivity activity = lastLaunchActivity != null ? lastLaunchActivity.get() : null;
        if (activity == null) {
            // The WeakReference is per-generation: a write into a foreground-stable app has
            // no fresh onResume, so the sweep resolves the activity through ActivityThread
            // instead (guarded; a miss keeps the onResume belt as the only source).
            activity = foregroundActivity();
        }
        if (activity == null || activity.getWindow() == null
                || !(activity.getWindow().getDecorView() instanceof ViewGroup)) {
            // Belted: the onResume hook re-runs the sweep once an activity is resolvable.
            return;
        }
        handoverPending = false;
        List<FragmentContextView> fcvs = new ArrayList<>();
        collectFragmentContextViews((ViewGroup) activity.getWindow().getDecorView(), fcvs);
        for (int i = 0; i < fcvs.size(); i++) {
            FragmentContextView fcv = fcvs.get(i);
            if (!isPlayerContextView(fcv)) {
                // The fragment's OTHER context bar - the live-location one, rendered right
                // below the player bar. The early sweeps' checkPlayer(true) forced it
                // visible with a music bar on it (the reader's "ours, and telegram's below
                // it"), and the bar only listens to location events - nothing in the app
                // ever re-checks it, so the state froze. The app's own animated hide was
                // tried and lost on the device (its end listener bails when the animator
                // reference moved), so this is the detach-shaped exit instead - exactly the
                // fields onDetachedFromWindow resets: cancel the animator, unlock the
                // lockers, visible=false, topPadding 0, GONE. A real location share brings
                // the bar back through the app's own liveLocationsChanged event.
                MiniPlayerUiHelper stale = helperFor(fcv);
                if (stale != null && stale.isActive()) {
                    deactivateMiniPlayer(stale, fcv, true);
                }
                hideForeignBar(fcv);
                continue;
            }
            // The app's visibility is the app's: a hidden bar must stay hidden, and a
            // visible one gets our own attach decision - never the host's checkPlayer.
            if (fcvVisible(fcv)) {
                ensureMiniPlayer(fcv);
                MiniPlayerUiHelper helper = helperFor(fcv);
                if (helper != null && helper.isActive()) {
                    // The handover pass re-asserts the activation once per claim, so any
                    // residual classic visibility from an older hand-back gets re-hidden.
                    applyMiniStyle(helper, fcv, true, false);
                }
            }
        }
    }

    /** The fragment's own player context view: DialogsActivity and ChatActivity keep their
     * bar in a {@code fragmentContextView} field, and a fragment carries OTHER context bars
     * beside it (the live-location one) that our early sweeps once managed by mistake.
     * Walks the class chain because the field lives on the concrete fragment class, not on
     * a subclass; a fragment without the convention falls back to "player bar". */
    private static boolean isPlayerContextView(FragmentContextView fcv) {
        BaseFragment fragment = getFragment(fcv);
        if (fragment == null) {
            return true;
        }
        for (Class<?> c = fragment.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField("fragmentContextView");
                field.setAccessible(true);
                return field.get(fragment) == fcv;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return true;
            }
        }
        return true;
    }

    /** The foreign bar's exit, the fields onDetachedFromWindow resets: the animator
     * cancelled, both notification lockers unlocked, visible=false, topPadding 0, GONE. */
    private static void hideForeignBar(FragmentContextView fcv) {
        try {
            Object animator = fcvField(fcv, "animatorSet");
            if (animator instanceof AnimatorSet) {
                ((AnimatorSet) animator).cancel();
            }
            Object locker = fcvField(fcv, "notificationsLocker");
            if (locker instanceof AnimationNotificationsLocker) {
                ((AnimationNotificationsLocker) locker).unlock();
            }
            Object locker2 = fcvField(fcv, "notificationsLocker2");
            if (locker2 instanceof AnimationNotificationsLocker) {
                ((AnimationNotificationsLocker) locker2).unlock();
            }
            setFcvField(fcv, "visible", Boolean.FALSE);
            setFcvField(fcv, "topPadding", Float.valueOf(0.0f));
            fcv.setVisibility(View.GONE);
        } catch (Throwable ignored) {
        }
    }

    /** The write half of {@link #fcvField} - same cached-Field shape, one setter. */
    private static void setFcvField(FragmentContextView fcv, String name, Object value) {
        try {
            Field field = fcvFieldCache.get(name);
            if (field == null) {
                field = FragmentContextView.class.getDeclaredField(name);
                field.setAccessible(true);
                fcvFieldCache.put(name, field);
            }
            field.set(fcv, value);
        } catch (Throwable ignored) {
        }
    }

    /**
     * The predecessor half of the handover, discovered through the NotificationCenter
     * observer lists (every generation registers its delegate at start(); the lists are
     * process-global, so the scan works while the app is backgrounded). A foreign loader
     * only counts when it can load {@code crescendo.player.PlayerHook} as a DIFFERENT class
     * object - another plugin's dex loader fails that lookup and is left alone. A STAMPED
     * generation is retired by firing its OWN delegate directly with a foreign id: its gate
     * runs first and retires it (hooks unhooked, audio torn down, minis handed back), and
     * the body after the gate sees an id it does not handle and stops - no host behavior,
     * no event delivery. A STAMPLESS generation (pre-Phase-130, its gate can never fire)
     * gets the cross-loader teardown instead. Every step is guarded; total failure
     * degrades to today's "restart clears it".
     */
    private static void retirePredecessors() {
        try {
            ClassLoader ours = PlayerHook.class.getClassLoader();
            List<ClassLoader> foreign = new ArrayList<>();
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                NotificationCenter nc = NotificationCenter.getInstance(a);
                collectForeignLoaders(nc.getObservers(NotificationCenter.messagePlayingDidStart), ours, foreign);
                collectForeignLoaders(nc.getObservers(NotificationCenter.messagePlayingPlayStateChanged), ours, foreign);
            }
            for (int i = 0; i < foreign.size(); i++) {
                try {
                    ClassLoader loader = foreign.get(i);
                    Class<?> hook = loader.loadClass("crescendo.player.PlayerHook");
                    Field stampField = hook.getDeclaredField("generationStamp");
                    stampField.setAccessible(true);
                    if (stampField.get(null) != null) {
                        fireForeignGate(hook);
                    } else {
                        retireForeignGeneration(loader);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** One direct call into a foreign generation's own delegate: the retire gate inside
     * runs on the shared property mismatch and does the whole teardown in its own code;
     * the id after the gate is one the body does not handle, so nothing else runs. */
    private static void fireForeignGate(Class<?> hook) {
        try {
            Field delegateField = hook.getDeclaredField("ncDelegate");
            delegateField.setAccessible(true);
            Object delegate = delegateField.get(null);
            if (delegate instanceof NotificationCenter.NotificationCenterDelegate) {
                ((NotificationCenter.NotificationCenterDelegate) delegate).didReceivedNotification(-1, 0, new Object[0]);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Walks one observer list, adding every foreign generation loader. */
    private static void collectForeignLoaders(List<NotificationCenter.NotificationCenterDelegate> delegates, ClassLoader ours, List<ClassLoader> out) {
        if (delegates == null) {
            return;
        }
        for (int i = 0; i < delegates.size(); i++) {
            Object delegate = delegates.get(i);
            if (delegate == null) {
                continue;
            }
            ClassLoader loader = delegate.getClass().getClassLoader();
            if (loader != null && loader != ours && isGenerationLoader(loader) && !out.contains(loader)) {
                out.add(loader);
            }
        }
    }

    /** The sweep's activity fallback for a foreground-stable app: no fresh onResume means
     * the per-generation WeakReference is still null, so the foreground activity resolves
     * through ActivityThread's own records instead. Fully guarded - a miss keeps the onResume
     * belt as the only source. */
    private static Method activityThreadCurrent;
    private static Field activityThreadActivities;
    private static Field activityClientRecordActivity;

    private static LaunchActivity foregroundActivity() {
        try {
            Method current = activityThreadCurrent;
            if (current == null) {
                current = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentActivityThread");
                current.setAccessible(true);
                activityThreadCurrent = current;
            }
            Object thread = current.invoke(null);
            if (thread == null) {
                return null;
            }
            Field activitiesField = activityThreadActivities;
            if (activitiesField == null) {
                activitiesField = thread.getClass().getDeclaredField("mActivities");
                activitiesField.setAccessible(true);
                activityThreadActivities = activitiesField;
            }
            Object activities = activitiesField.get(thread);
            if (!(activities instanceof android.util.ArrayMap)) {
                return null;
            }
            for (Object record : ((android.util.ArrayMap<?, ?>) activities).values()) {
                if (record == null) {
                    continue;
                }
                Field activityField = activityClientRecordActivity;
                if (activityField == null) {
                    activityField = record.getClass().getDeclaredField("activity");
                    activityField.setAccessible(true);
                    activityClientRecordActivity = activityField;
                }
                Object activity = activityField.get(record);
                if (activity instanceof LaunchActivity) {
                    return (LaunchActivity) activity;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** A foreign loader only belongs to a sibling crescendo generation when it serves the
     * hook class under the same name as a different Class object. */
    private static boolean isGenerationLoader(ClassLoader loader) {
        try {
            return loader.loadClass("crescendo.player.PlayerHook") != PlayerHook.class;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * The forced retirement of one foreign generation: its hooks unhooked through its own
     * {@code unhooks} list, its observers removed, its audio stack torn down (the same three
     * calls its stop() makes, loaded through ITS classloader - an older predecessor without
     * a class just skips the miss), its mini helpers handed back through its own
     * {@code deactivateMiniPlayer} (the full classic restore, its captured LegacyState), and
     * its lists cleared. Only a STAMPLESS generation is retired here: a Phase-130+ peer
     * carries its stamp and retires itself through the shared-property gate - and a
     * superseded sweep's stale scan must never tear the live successor down, whose stamp is
     * also non-null. The sheet is never touched; a live PlayerSheet keeps running on the
     * old classes.
     */
    private static void retireForeignGeneration(ClassLoader loader) {
        try {
            Class<?> hook = loader.loadClass("crescendo.player.PlayerHook");
            Field stampField = hook.getDeclaredField("generationStamp");
            stampField.setAccessible(true);
            if (stampField.get(null) != null) {
                return;
            }
            Field unhooksField = hook.getDeclaredField("unhooks");
            unhooksField.setAccessible(true);
            List<?> foreignHooks = (List<?>) unhooksField.get(null);
            if (foreignHooks != null) {
                for (Object unhook : new ArrayList<>(foreignHooks)) {
                    try {
                        unhook.getClass().getMethod("unhook").invoke(unhook);
                    } catch (Throwable ignored) {
                    }
                }
                foreignHooks.clear();
            }
            Field delegateField = hook.getDeclaredField("ncDelegate");
            delegateField.setAccessible(true);
            Object delegate = delegateField.get(null);
            if (delegate instanceof NotificationCenter.NotificationCenterDelegate) {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    NotificationCenter nc = NotificationCenter.getInstance(a);
                    nc.removeObserver((NotificationCenter.NotificationCenterDelegate) delegate, NotificationCenter.messagePlayingDidStart);
                    nc.removeObserver((NotificationCenter.NotificationCenterDelegate) delegate, NotificationCenter.messagePlayingPlayStateChanged);
                }
            }
            invokeStaticQuiet(loader, "crescendo.player.PlayerCrossfade", "shutdown", null, null);
            invokeStaticQuiet(loader, "crescendo.player.PlayerNormalizer", "shutdownForStop", null, null);
            invokeStaticQuiet(loader, "crescendo.player.PlayerEqEngine", "onSession", new Class<?>[]{int.class}, new Object[]{0});
            Field helpersField = hook.getDeclaredField("miniHelpers");
            helpersField.setAccessible(true);
            List<?> helpers = (List<?>) helpersField.get(null);
            if (helpers != null) {
                for (Object ref : new ArrayList<>(helpers)) {
                    Object helper = ref instanceof WeakReference ? ((WeakReference<?>) ref).get() : null;
                    if (helper == null) {
                        continue;
                    }
                    try {
                        Object host = helper.getClass().getMethod("getHost").invoke(helper);
                        Method deactivate = hook.getDeclaredMethod("deactivateMiniPlayer", helper.getClass(), FragmentContextView.class);
                        deactivate.setAccessible(true);
                        deactivate.invoke(null, helper, host);
                    } catch (Throwable ignored) {
                    }
                }
                helpers.clear();
            }
            Field knownField = hook.getDeclaredField("knownFcvs");
            knownField.setAccessible(true);
            List<?> known = (List<?>) knownField.get(null);
            if (known != null) {
                known.clear();
            }
        } catch (Throwable ignored) {
        }
    }

    /** A package-private static teardown of a foreign generation, resolved and invoked
     * guarded - the miss (a class or method an older predecessor never had) is the answer. */
    private static void invokeStaticQuiet(ClassLoader loader, String className, String method, Class<?>[] types, Object[] args) {
        try {
            Class<?> clazz = loader.loadClass(className);
            Method m = clazz.getDeclaredMethod(method, types);
            m.setAccessible(true);
            m.invoke(null, args);
        } catch (Throwable ignored) {
        }
    }

    /**
     * The retire gate, at the head of every path that could attach, bind, draw or serve:
     * true once a NEWER generation has claimed the shared property - the first call performs
     * this generation's retirement. One string compare on the hot paths; the property read
     * returns the cached reference, no allocation.
     */
    private static boolean checkRetired() {
        if (retired) {
            return true;
        }
        String stamp = generationStamp;
        if (stamp == null || stamp.equals(System.getProperty(GENERATION_PROPERTY))) {
            return false;
        }
        retire();
        return true;
    }

    /**
     * The old generation's exit: the same teardown stop() runs, minus the sheet dismissal -
     * a live PlayerSheet keeps running on its old classes, and closing it on every plugin
     * write would throw the reader out of the player. The retired flag short-circuits every
     * later gate; the UI half runs synchronously when the caller is already on the UI
     * thread (the checkPlayer gate's usual caller), so the host body re-styles classic
     * right after.
     */
    private static void retire() {
        if (retired) {
            return;
        }
        retired = true;
        try {
            PlayerEqEngine.onSession(0);
            teardownHooks();
            PlayerCrossfade.shutdown();
            PlayerNormalizer.shutdownForStop();
            // The same two passengers as stop(): this generation must not leave them running
            // under the next one's hooks.
            KaraokeController.shutdownForStop();
            RhythmController.setMode(RhythmController.MODE_OFF);
        } catch (Throwable ignored) {
        }
        // Remove-only by definition: retire runs because a newer generation claimed, and
        // its layer owns the shared classic children.
        AndroidUtilities.runOnUIThread(PlayerHook::removeOwnMiniViews);
    }

    public static void setAnimStyle(int style) {
        PlayerConfig.setAnimStyle(style);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static void setAnimStyle(Object style) {
        if (style instanceof Number) {
            setAnimStyle(((Number) style).intValue());
        } else if (style != null) {
            String s = style.toString().toLowerCase();
            setAnimStyle(("1".equals(s) || s.contains("скольж") || s.contains("slide")) ? PlayerConfig.ANIM_SLIDE : PlayerConfig.ANIM_MORPH);
        }
    }

    /** The progress bar's look (Phase 69); the open sheet re-asks its bar on the next draw. */
    public static void setProgressStyle(int style) {
        PlayerConfig.setProgressStyle(style);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * The stored glass style stop, for the settings row's lock (walk r18): the Python side
     * reaches only this class, and the pref the surfaces draw from is the single source of
     * truth the Cover-palette-tint lock reads. Phase 146 widens the role: the buttons' tint
     * row's visibility reads it the same way (Java live, store fallback, fail-open show).
     */
    public static int getGlassStyle() {
        return PlayerConfig.getGlassStyle();
    }

    /**
     * The stored progress style stop, for the bar tint row's visibility (Phase 146): the row
     * shows only on the engine stops, and the pref the bar draws from is the single source
     * of truth (the r15 lesson — the Python store can sit a crash behind the surfaces).
     */
    public static int getProgressStyle() {
        return PlayerConfig.getProgressStyle();
    }

    /**
     * The buttons' tint state, for the bar tint's one-time seed (Phase 146): the migration
     * reads the side the surfaces draw from first; the stored glass_tint is its fallback.
     */
    public static boolean getGlassTintEnabled() {
        return PlayerConfig.isGlassTintEnabled();
    }

    /**
     * The buttons' glass style (Phase 121): a look value — every surface reads the effective
     * style at draw time, so the open sheet re-inks through onConfigChanged's glass pass and
     * nothing refetches. The stored stop is the only thing written; the demotion ladder lives
     * in {@code PlayerConfig.effectiveGlassStyle}.
     */
    public static void setGlassStyle(int style) {
        PlayerConfig.setGlassStyle(style);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * The glass tint switch (walk r10): a look value like the style — the fills read it at
     * draw time (the shader's foreground uniform, the Frosted overlay), so the open sheet
     * re-inks through onConfigChanged's glass pass and nothing refetches. Off = plain glass
     * for Liquid and Frosted; MD3 never reads it (the flat look is its tint).
     */
    public static void setGlassTintEnabled(boolean enabled) {
        PlayerConfig.setGlassTintEnabled(enabled);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * The bar's tint toggle (Phase 146): a look value like the buttons' tint — the bar's
     * fill and capsule read it at draw time, so the open sheet re-inks through
     * onConfigChanged's glass pass and nothing refetches. ON is the old tinted bar; OFF the
     * monochrome bar (plain capsule, the fill in the icon role).
     */
    public static void setBarTintEnabled(boolean enabled) {
        PlayerConfig.setBarTintEnabled(enabled);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * The bar's loaded-amount fill (walk r16): a draw-time read on every style — the flip
     * re-inks through onConfigChanged (whose seekBar.configChanged() posts the bar's redraw)
     * and nothing refetches.
     */
    public static void setBarLoadedFill(boolean enabled) {
        PlayerConfig.setBarLoadedFill(enabled);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * The rim override (walk r19): Follow extera / Off / Solid / Glare — a draw-time read in
     * the fills (the record re-reads it), so the flip re-inks through onConfigChanged's glass
     * pass and nothing refetches. Follow rides the host's own glass-edge setting.
     */
    public static void setGlassEdges(int edges) {
        PlayerConfig.setGlassEdges(edges);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * One-time: the retired "Search lyrics online" switch's off state becomes "every source
     * hidden" in the organizer, with the arrangement remembered for a later switch-on. Runs
     * after {@link PlayerConfig#load()} so the disabled set is current.
     */
    private static void migrateOnlineSources() {
        ArrayList<String> ids = new ArrayList<>(LyricsSources.defaultOrder());
        PlayerConfig.migrateOnlineSources(LyricsSources.join(ids));
    }

    // --- Lyrics -------------------------------------------------------------------------------

    /**
     * The publishable {@code sl_pk_} key the Spicy Lyrics source is asked with. Blank means the
     * built-in key; see {@link SpicyLyricsSource}.
     */
    public static void setSpicyKey(String key) {
        PlayerConfig.setSpicyKey(key);
        refreshLyricsSettings();
    }

    public static void setShowRomanization(boolean show) {
        PlayerConfig.setShowRomanization(show);
        refreshLyricsSettings();
    }

    /** The display switch, as the settings surface and reflection reach it (name + arity). */
    public static void setShowTranslation(boolean show) {
        setShowTranslation(show, "display");
    }

    /**
     * The current song's translate toggle (Phase 73) with the trigger that flipped it: "menu" is
     * the 3-dot tap, whose pass announces itself with a bulletin as well as the label note;
     * "display" is every other path. The answer is per-song — it lands in the session-only
     * override, never the prefs, and dies at the next track change.
     */
    public static void setShowTranslation(boolean show, String reason) {
        PlayerConfig.setSongTranslationOverride(show ? Boolean.TRUE : Boolean.FALSE,
                PlayerSheet.currentTrackKey());
        // The answer rides the look path, not the store-clearing refresh: translations are
        // a side-fill over the document (withTranslations swaps it in untouched), so a flip must
        // not throw the lyrics away and refetch them. Phase 49 does the same for the
        // romanization flag when that work resumes.
        applyLyricLook();
        // Turning the toggle on with nothing translated yet fetches one: the 3-dot toggle drives
        // this setter, so flipping it on is the reader asking for a translation.
        if (show) {
            AndroidUtilities.runOnUIThread(() -> {
                if (PlayerSheet.instance != null) {
                    PlayerSheet.instance.translateNow(reason);
                }
            });
        }
    }

    // --- Translation (Phase 51) ---------------------------------------------------------------

    /** The language lyrics are translated into, as an ISO 639-1 code. */
    public static void setTranslationTarget(String target) {
        PlayerConfig.setTranslationTarget(target);
        translationSettingsChanged();
    }

    /** {@code google} or {@code gemini}. */
    public static void setTranslationProvider(String provider) {
        PlayerConfig.setTranslationProvider(provider);
        translationSettingsChanged();
    }

    /** The reader's Gemini key; it goes to the API as a header, never a URL, and never a log. */
    public static void setGeminiKey(String key) {
        PlayerConfig.setGeminiKey(key);
        translationSettingsChanged();
    }

    /**
     * Whether Genius's human translations ride over the machine pass. Flipping it is the consent
     * to contact genius.com, so an on-flip re-translates the open song at once (its cached
     * machine rows answer with no Genius line under them); an off-flip only needs the key
     * change, since the cache key carries the flag and the next pass answers machine-only.
     */
    public static void setHumanTranslation(boolean value) {
        PlayerConfig.setHumanTranslation(value);
        translationSettingsChanged();
    }

    /**
     * Whether every loaded song is translated without asking — the one standing consent. The
     * seeding below keeps the open song's look across the flip (Phase 73): on, any per-song
     * answer is dropped so the song joins the global choice; off, a song the answer was on for
     * freezes its translated look through a seeded override while every later song starts clean.
     */
    public static void setTranslateAuto(boolean value) {
        // Computed before the flag flips: this is the effective answer the reader just saw.
        boolean wasShowing = PlayerConfig.isShowTranslation();
        if (value) {
            // The reader made the global choice; the open song joins it — this is also how
            // "checked auto while this song was opted out" becomes translated now. The immediate
            // translateNow's guards keep an already-covered song quiet.
            PlayerConfig.clearSongTranslationOverride();
        } else if (wasShowing) {
            // The open song keeps its translation; every later song computes false, and nothing
            // is sent — today's uncheck leaves the open song alone and that is kept.
            PlayerConfig.setSongTranslationOverride(Boolean.TRUE,
                    PlayerSheet.currentTrackKey());
        } else {
            PlayerConfig.clearSongTranslationOverride();
        }
        PlayerConfig.setTranslateAuto(value);
        // The gate follows the effective state now instead of a flag that happened to be on,
        // so both directions must push the look — this setter never did that before.
        applyLyricLook();
        // Nothing is invalidated: the next document arrival picks the switch up by itself; an
        // open panel translates right away, since the reader just asked for exactly that.
        if (value) {
            AndroidUtilities.runOnUIThread(() -> {
                if (PlayerSheet.instance != null) {
                    PlayerSheet.instance.translateNow("automatic");
                }
            });
        }
    }

    /**
     * Translates the open panel's song on the spot — the entry Phase 52's 3-dot item calls. The
     * document itself is untouched when a translation already covers it or nothing comes back.
     */
    public static void translateLyricsNow() {
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                PlayerSheet.instance.translateNow("manual");
            }
        });
    }

    /**
     * The target, the provider or the key moved: the engine's in-flight pass is invalidated (its
     * ticket is stale by definition) and an open panel re-translates at once when the display is
     * on. The lyrics store is NOT cleared — the translation side-cache is simply bypassed by the
     * changed key.
     */
    private static void translationSettingsChanged() {
        TranslationEngine.invalidate();
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                PlayerSheet.instance.onTranslationSettingsChanged();
            }
        });
    }

    // --- Translation, read by the settings page (Phase 52) -------------------------------------
    //
    // These four are Java-owned like the lyric delay: the truth lives in PlayerConfig and the
    // settings page only reads it to show the rows' starting state, then pushes changes back
    // through the setters above. Nothing is mirrored in Python storage, so a value cannot drift.

    /** The language lyrics are translated into, as a code the picker lists. */
    public static String getTranslationTarget() {
        return PlayerConfig.getTranslationTarget();
    }

    /** {@code google} or {@code gemini}, for the provider picker's checked row. */
    public static String getTranslationProvider() {
        return PlayerConfig.getTranslationProvider();
    }

    /** The reader's Gemini key; the settings field shows it back, the engine sends it as a header. */
    public static String getGeminiKey() {
        return PlayerConfig.getGeminiKey();
    }

    /** Whether every loaded song is translated without asking. */
    public static boolean isTranslateAuto() {
        return PlayerConfig.isTranslateAuto();
    }

    /** Whether Genius's human translations ride over the machine pass. */
    public static boolean isHumanTranslation() {
        return PlayerConfig.isHumanTranslation();
    }

    /**
     * The picker's languages, one {@code code|name} per line, in the stored order the reference's
     * picker keeps (TranslationLanguages carries the note). The settings page splits it into its
     * rows; the list lives here so the picker and the engine that consumes the codes cannot
     * disagree, and the reflection bridge only carries strings across.
     */
    public static String translationLanguages() {
        StringBuilder out = new StringBuilder();
        for (java.util.Map.Entry<String, String> entry : TranslationLanguages.COMMON.entrySet()) {
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(entry.getKey()).append('|').append(entry.getValue());
        }
        return out.toString();
    }

    // The Effects group (Phase 65B): four setters, one live-apply. Each child names the effect
    // it keeps, so none of them changes the document — an open panel only re-derives its flags
    // through applyLyricLook(), and the repository is left alone (the old master's
    // refreshLyricsSettings() refetched every lookup for nothing a look flag did).

    public static void setPerfRing(boolean on) {
        PlayerConfig.setPerfRing(on);
        applyPerfEffects();
    }

    public static void setPerfProgress(boolean on) {
        PlayerConfig.setPerfProgress(on);
        applyPerfEffects();
    }

    public static void setPerfBackground(boolean on) {
        PlayerConfig.setPerfBackground(on);
        applyPerfEffects();
    }

    /**
     * The Effects group's "Liquid glass buttons" child (Phase 121): the effective style
     * demotes one rung under this fold (or the power saver) at draw time, so the open sheet
     * re-inks through onConfigChanged's glass pass — the same live-apply the other children
     * ride, no document change.
     */
    public static void setPerfGlassButtons(boolean on) {
        PlayerConfig.setPerfGlassButtons(on);
        applyPerfEffects();
    }

    public static void setPerfFramerate(int fps) {
        PlayerConfig.setPerfFramerate(fps);
        applyPerfEffects();
    }

    /**
     * The Background framerate (Phase 120): a bare passthrough, unlike its lyrics sibling
     * above — the background's cap is read per frame from PlayerConfig, so a pick is live
     * on the next frame and no look re-apply is needed.
     */
    public static void setBackgroundFramerate(int fps) {
        PlayerConfig.setBackgroundFramerate(fps);
    }

    /**
     * The Background rhythm stop (Phase 105), Python's bridge: 0 off, 1 the tempo orbit,
     * 2 the brightness pulse. Live by construction — the background's frame loop reads the
     * mode each frame and the feed gates on it directly, so no sheet round trip is needed.
     * The setting changes no lyric content, so no refreshLyricsSettings().
     */
    public static void setLyricsBackgroundRhythm(int mode) {
        PlayerConfig.setBackgroundRhythm(mode);
        RhythmController.setMode(mode);
    }

    /**
     * The tempo-follow checkbox (the walk's r2): when on, the warp's entire base speed is the
     * tempo ratio — bpm/120, whatever the selector says — instead of today's fixed 1.0.
     */
    public static void setSpeedFollowsBpm(boolean on) {
        PlayerConfig.setSpeedFollowsBpm(on);
        RhythmController.setSpeedFollowsBpm(on);
    }

    /**
     * The rhythm row's Java-truth reads (Phase 151, the two-store lesson's rhythm half): the
     * row's label and its pick's same-value early-return must describe what the surfaces
     * actually run — the Java pref — because the Python store resets independently of it
     * (the r15 walk's glass_style incident replayed on this row: the store said Off under a
     * live Brightness pref, and the brightness lift showed with the row claiming Off).
     * invoke_hook reaches PlayerHook only, so the PlayerConfig getters ride forwarders —
     * the setCanvasEnabled 68a rule.
     */
    public static int getBackgroundRhythm() {
        return PlayerConfig.getBackgroundRhythm();
    }

    public static boolean isSpeedFollowsBpm() {
        return PlayerConfig.isSpeedFollowsBpm();
    }

    /**
     * The plugin id the running Python registered under ("crescendo-dev" or "crescendo" —
     * Phase 131's two channels share this dex byte for byte, so only Python knows which one
     * is live). Written once per load from on_plugin_load, before any sheet can exist; read
     * by PlayerSheet.openPluginSettings so the 3-dots Settings page opens the RUNNING
     * channel's own page — the Phase 134 fix's stated intent ("prefer the running channel"),
     * which its dev-first lookup could not know. A fresh classloader (every DevServer write)
     * starts null and is re-fed by that load's Python.
     */
    static volatile String channelPluginId;

    /** Python's bridge: the id the plugin.py that loaded this dex runs under (its __id__). */
    public static void setChannelId(String id) {
        channelPluginId = id;
    }

    /**
     * The running plugin's version string, handed over at load beside the channel id (Phase
     * 152): the settings header's caption reads it, so a dev build shows its 1.12.x counter and
     * a release cut shows the metadata's rewritten version — no per-channel patch. Display-only:
     * no SETTING_SETTERS entry, no pref key. Null (an old Python, or the push never ran) means
     * the header simply omits the caption.
     */
    static volatile String headerVersion;

    /** Python's bridge: the version the plugin.py that loaded this dex runs under. */
    public static void setVersionString(String version) {
        headerVersion = version;
    }

    /**
     * The bars read their flags at draw time, so a running wave loop picks a flip up within a
     * frame; but toggling a wave back ON with the loop at rest (wave already still) schedules no
     * draw, and the ring would sit flat until progressChanged's next pixel. One invalidate on
     * each attached bar/mini eases the waves back to life at once, and an open panel re-derives
     * the background and the frame cap through applyLyricLook().
     */
    private static void applyPerfEffects() {
        applyLyricLook();
    }

    /**
     * The Effects group's Scrolling titles children (Phase 70's follow-up): each gates the
     * marquee in its own surfaces, live — the open sheet's title and artist, or every attached
     * bar and mini. Off, the labels go back to their static ellipsized draw, loop included.
     */
    public static void setMarqueeInPlayer(boolean on) {
        PlayerConfig.setMarqueeInPlayer(on);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.applyMarquee();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static void setMarqueeOutside(boolean on) {
        PlayerConfig.setMarqueeOutside(on);
        AndroidUtilities.runOnUIThread(() -> {
            for (int i = miniHelpers.size() - 1; i >= 0; i--) {
                MiniPlayerUiHelper helper = miniHelpers.get(i).get();
                if (helper == null) {
                    miniHelpers.remove(i);
                } else {
                    helper.applyMarquee();
                }
            }
        });
    }

    /**
     * The Playback section's crossfade (Phase 77a). The switch goes through
     * {@link PlayerCrossfade#setEnabled} so the watcher and any fade in flight follow it; the
     * durations and the curve are read at their use sites, so they need no invalidation.
     */
    public static void setCrossfadeEnabled(boolean on) {
        PlayerConfig.setCrossfadeEnabled(on);
        PlayerCrossfade.setEnabled(on);
    }

    public static void setCrossfadeAutoSec(int seconds) {
        PlayerConfig.setCrossfadeAutoSec(seconds);
    }

    public static void setCrossfadeManualSec(int seconds) {
        PlayerConfig.setCrossfadeManualSec(seconds);
    }

    public static void setCrossfadeCurve(int curve) {
        PlayerConfig.setCrossfadeCurve(curve);
    }

    /**
     * The Playback section's volume normalizer (Phase 77b). The switch goes through
     * {@link PlayerNormalizer#setEnabled} so the tick and any applied gain follow it; the offset
     * and leveling are read at their use sites through the settingsVersion bump, so they need no
     * invalidation beyond the bump itself.
     */
    public static void setNormalizerEnabled(boolean on) {
        PlayerConfig.setNormalizerEnabled(on);
        PlayerNormalizer.setEnabled(on);
    }

    public static void setNormalizerOffsetDb(int db) {
        PlayerConfig.setNormalizerOffsetDb(db);
        PlayerNormalizer.get().setOffset(db);
    }

    public static void setNormalizerLeveling(boolean on) {
        PlayerConfig.setNormalizerLeveling(on);
        PlayerNormalizer.get().setLeveling(on);
    }

    /** The provider order, as ids; {@link LyricsSources#join} of the list the settings shows. */
    public static void setLyricsSourceOrder(String order) {
        PlayerConfig.setLyricsSourceOrder(order);
        refreshLyricsSettings();
    }

    /** The providers switched off, as ids; {@link LyricsSources#join} of the set. */
    public static void setLyricsSourcesDisabled(String disabled) {
        PlayerConfig.setLyricsSourcesDisabled(disabled);
        refreshLyricsSettings();
    }

    // --- Lyrics sources, read by the settings page -------------------------------------------

    /** The name of one provider, for the settings row. */
    public static String lyricsSourceName(String id) {
        for (LyricsSource source : LyricsSources.all()) {
            if (source.id().equals(id)) {
                return source.displayName();
            }
        }
        return id;
    }

    /** Why a provider cannot run at all, such as a missing key; null when it can. */
    public static String lyricsSourceProblem(String id) {
        for (LyricsSource source : LyricsSources.all()) {
            if (source.id().equals(id)) {
                return source.configurationProblem();
            }
        }
        return null;
    }

    /** The current order, as stored, comma separated. */
    public static String getLyricsSourceOrder() {
        return LyricsSources.join(LyricsSources.normalizeOrder(PlayerConfig.getLyricsSourceOrder()));
    }

    /** Moves a provider one place up or down, as the mobile app's reorder arrows do. */
    public static void moveLyricsSource(String id, boolean up) {
        java.util.List<String> order = LyricsSources.normalizeOrder(PlayerConfig.getLyricsSourceOrder());
        order = up ? LyricsSources.moveUp(order, id) : LyricsSources.moveDown(order, id);
        PlayerConfig.setLyricsSourceOrder(LyricsSources.join(order));
        refreshLyricsSettings();
    }

    /** The Last Lookup Debug Info text, or null before the first lookup. */
    /** The running log the Logs page shows; see {@link LyricsLog}. */
    public static String logs() {
        return LyricsLog.snapshot();
    }

    /** Empties the Logs page's buffer. */
    public static void clearLogs() {
        LyricsLog.clear();
    }

    public static String lyricsDebug() {
        return LyricsRepository.lastDebug();
    }

    // --- Lyric timing and looks ---------------------------------------------------------------
    //
    // The delay works the way SongDelays.kt does: the highlight is drawn at
    // {@code playerPosition - global - song}, never before zero, so a positive delay makes the
    // lyrics appear later. Both values are held on the Java side because the panel reads them on
    // every frame and the settings page only writes them.

    /** How far a delay goes each way; the reference's {@code MAX_DELAY_MS}. */
    public static int maxLyricsDelay() {
        return PlayerConfig.MAX_DELAY_MS;
    }

    /** The delay every song gets. Positive makes the lyrics appear later. */
    public static int getLyricsDelay() {
        return PlayerConfig.getLyricsDelayMs();
    }

    public static void setLyricsDelay(int delayMs) {
        PlayerConfig.setLyricsDelayMs(delayMs);
        applyLyricsTiming();
    }

    /** The song the delays are keyed by, or null when nothing is playing. */
    public static String currentSongKey() {
        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
        if (mo == null) {
            return null;
        }
        return PlayerConfig.songKey(mo.getMusicAuthor(false), mo.getMusicTitle(false));
    }

    /** The playing song's own delay, added to the global one; 0 when it has none. */
    public static int getSongLyricsDelay() {
        return PlayerConfig.getSongDelayMs(currentSongKey());
    }

    /** Sets the playing song's own delay; a no-op while nothing is playing. */
    public static void setSongLyricsDelay(int delayMs) {
        String key = currentSongKey();
        if (key == null) {
            return;
        }
        PlayerConfig.setSongDelayMs(key, delayMs);
        applyLyricsTiming();
    }

    public static void setLyricsGlow(boolean glow) {
        PlayerConfig.setLyricsGlow(glow);
        applyLyricLook();
    }

    /**
     * A look switch like Glow: the document is unchanged, so an open panel only re-applies the
     * source label and the repository is left alone (Phase 60).
     */
    public static void setLyricsShowSource(boolean show) {
        PlayerConfig.setLyricsShowSource(show);
        applyLyricLook();
    }

    /**
     * The Use Apple font slider (Phase 99): Off / Full / Lyrics only in one value. Lands in
     * applyLyricLook(), whose onLyricsLookChanged re-wears the page's faces
     * (applyPlayerTypeface) beside the lyrics' own re-apply — the 1.12.203 setters'
     * setLyricsAppFont/setLyricsFontScope are gone with the pair they served.
     */
    public static void setLyricsFontMode(int mode) {
        PlayerConfig.setLyricsFontMode(mode);
        applyLyricLook();
    }

    /**
     * Python's push of the cover-animation setting (Phase 116 Part B). A live flip re-arms the
     * open sheet's cover in place — the carousel carries the current art through its own bind
     * (a PlayerArt mem-cache hit, no refetch), ours re-binds through CoverImage's key dedupe —
     * and a sheet opened later reads it at construction (applyCoverMachine).
     */
    public static void setCoverAnimation(int mode) {
        PlayerConfig.setCoverAnimation(mode);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                PlayerSheet.instance.applyCoverMachine();
            }
        });
    }

    /**
     * Python's push of the faces the plugin ships for the Default setting. The paths live on
     * {@link PlayerConfig} so an open panel picks them up through applyLyricLook(), and a panel
     * opened later reads them when its settings are applied.
     */
    public static void setLyricsFontFiles(String regular, String bold) {
        PlayerConfig.setLyricsFontFiles(regular, bold);
        applyLyricLook();
    }

    /**
     * Python's push of the portrait controls' shipped payloads (Phase 104): the skip buttons'
     * entrance lottie and the heart/header glyph webps, written under the app's files dir like
     * the faces. Kept on the hook — the sheet and the row read them once per construction, with
     * the drawn glyphs carrying any missing file or failed decode.
     */
    public static volatile String skipLottiePath;
    public static volatile String likeGlyphPath;
    public static volatile String likeActiveGlyphPath;
    public static volatile String arrowGlyphPath;

    public static void setPlayerPayloads(String lottiePath, String likePath, String likeActivePath, String arrowPath) {
        skipLottiePath = lottiePath;
        likeGlyphPath = likePath;
        likeActiveGlyphPath = likeActivePath;
        arrowGlyphPath = arrowPath;
    }

    public static void setLyricsDistanceBlur(boolean blur) {
        PlayerConfig.setLyricsDistanceBlur(blur);
        applyLyricLook();
    }

    public static void setLyricsKeepFinishedWhite(boolean keep) {
        PlayerConfig.setLyricsKeepFinishedWhite(keep);
        applyLyricLook();
    }

    /**
     * The "Less pronounced motion" switch: off (the default) draws the boosted amounts - sung
     * words grow and lift 1.25 times the desktop's (AppSettings.WORD_MOTION_BOOST) - and on hands
     * back the 1.0 the desktop runs. The boost lives entirely on the canvas transforms, so a
     * toggle never remeasures (Phase 80).
     */
    public static void setLyricsOriginalWordMotion(boolean original) {
        PlayerConfig.setLyricsOriginalWordMotion(original);
        applyLyricLook();
    }

    public static void setLyricsFoldBackground(boolean fold) {
        PlayerConfig.setLyricsFoldBackground(fold);
        applyLyricLook();
    }

    /**
     * The attribution footer's own switch (the walk's ask): the document is unchanged, so an
     * open panel only re-measures through applyLyricLook's applySettings, which pushes the flag
     * into the surface's remeasure.
     */
    public static void setLyricsShowCredits(boolean show) {
        PlayerConfig.setLyricsShowCredits(show);
        applyLyricLook();
    }

    /** Percent of the reference's distance blur the lyrics draw: 100 is the ported strength. */
    public static void setLyricsBlurStrength(int percent) {
        PlayerConfig.setLyricsBlurStrength(percent);
        applyLyricLook();
    }

    public static void setLyricsScrollLead(int ms) {
        PlayerConfig.setLyricsScrollLeadMs(ms);
        applyLyricLook();
    }

    /** 0 = the app's glide, 1 = smooth spring, 2 = Apple Music's spring. */
    public static void setLyricsScrollStyle(int style) {
        PlayerConfig.setLyricsScrollStyle(style);
        applyLyricLook();
    }

    /**
     * The staggered scroll's switch (Phase 128). The getter rides beside it because
     * {@code invoke_hook} scans this class only - a getter that lives on PlayerConfig is
     * invisible to the Python side, which is exactly how a settings row once locked over live
     * glass (the Phase 121 r17 lesson).
     */
    public static boolean getLyricsStaggeredScroll() {
        return PlayerConfig.isLyricsStaggeredScroll();
    }

    public static void setLyricsStaggeredScroll(boolean value) {
        PlayerConfig.setLyricsStaggeredScroll(value);
        applyLyricLook();
    }

    /**
     * The background style stop (Phase 132): 0 Fluid — the warp; 1 MD3 — the app's flat cover
     * tone; 2 Amoled — black with the palette forced to its dark side (walk r1; the first
     * cut's System stop drew exactly what MD3 draws and died). The look re-applies
     * through {@code applyLyricLook}, whose onLyricsLookChanged runs the sheet's
     * applyBackgroundStyle.
     */
    public static void setLyricsBackgroundStyle(int style) {
        PlayerConfig.setBackgroundStyle(style);
        applyLyricLook();
    }

    /**
     * Python's grey gates read the stop back — a getter living only on PlayerConfig would be
     * invisible to {@code invoke_hook} (the Phase 121 r17 lesson).
     */
    public static int getBackgroundStyle() {
        return PlayerConfig.getBackgroundStyle();
    }

    /**
     * The dimness slider (Phase 132), Fluid-only at the draw sites. Live: the fields re-alpha
     * with no rebuild and no refetch (the blur slider's shape); the clamp lives on
     * PlayerConfig, the pass-through value is re-read from there.
     */
    public static void setBackgroundDim(int percent) {
        PlayerConfig.setBackgroundDim(percent);
        LyricsBackgroundView.applyDimToAll(PlayerConfig.getBackgroundDim());
    }

    public static void setLyricsStaticAutoScroll(boolean value) {
        PlayerConfig.setLyricsStaticAutoScroll(value);
        applyLyricLook();
    }

    /** The playing track's artist and title, for the settings page to name the song. */
    public static String currentSongLabel() {
        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
        if (mo == null) {
            return null;
        }
        String artist = mo.getMusicAuthor(false);
        String title = mo.getMusicTitle(false);
        if (title == null || title.isEmpty()) {
            return null;
        }
        return artist == null || artist.isEmpty() ? title : artist + " — " + title;
    }

    /**
     * Every provider's result on the last lookup, in the order the reader set, one source per
     * line as {@code id TAB state TAB timing TAB showing}. A provider the walk is still waiting
     * on says "checking", one never asked says so — the list always has one row per source
     * instead of only the ones that answered.
     */
    public static String lyricsSourceStatus() {
        java.util.List<LyricsSource.Attempt> attempts = LyricsRepository.lastAttempts();
        LyricsRepository.Lookup last = LyricsRepository.lastLookup();
        String showing = last == null || last.source() == null ? null : last.source().id();
        StringBuilder sb = new StringBuilder();
        for (String id : LyricsSources.normalizeOrder(PlayerConfig.getLyricsSourceOrder())) {
            String state = "never";
            String timing = "";
            if (LyricsRepository.isSourceInFlight(id)) {
                // A walk is out for this song: asked-again-now beats the last attempt row (the
                // reader's call on the plan's fork; upstream 0826279 reads pending asks the same
                // way). The row falls back to an attempt the moment one is recorded — resolve
                // unmarks the source when its answer lands.
                state = "checking";
            } else {
                for (LyricsSource.Attempt attempt : attempts) {
                    if (!id.equals(attempt.sourceId)) {
                        continue;
                    }
                    switch (attempt.outcome) {
                        case LyricsSource.Attempt.OUTCOME_HIT:
                            state = "hit";
                            timing = attempt.syncType == null ? "" : attempt.syncType;
                            break;
                        case LyricsSource.Attempt.OUTCOME_MISS:
                            state = "miss";
                            break;
                        case LyricsSource.Attempt.OUTCOME_FAILED:
                            state = "failed";
                            break;
                        case LyricsSource.Attempt.OUTCOME_TIMEOUT:
                            state = "timeout";
                            break;
                        case LyricsSource.Attempt.OUTCOME_DISABLED:
                            state = "off";
                            break;
                        case LyricsSource.Attempt.OUTCOME_SKIPPED:
                            state = "skipped";
                            break;
                        default:
                            state = "shadowed";
                            break;
                    }
                    break;
                }
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(id).append('\t').append(state).append('\t').append(timing)
                    .append('\t').append(id.equals(showing) ? "1" : "0");
        }
        return sb.toString();
    }

    /** The track the last lookup ran for, as "artist — title"; null before the first lookup. */
    public static String lastLyricsTrack() {
        LyricsRepository.Lookup last = LyricsRepository.lastLookup();
        if (last == null || last.query == null || last.query.title == null
                || last.query.title.isEmpty()) {
            return null;
        }
        return last.query.artist == null || last.query.artist.isEmpty()
                ? last.query.title : last.query.artist + " — " + last.query.title;
    }

    /**
     * Switches the open panel to the answer a provider gave, which is the same walk the footer's
     * source chip makes but aimed at one source. False when the panel is closed or that provider
     * has no answer to show.
     */
    public static boolean pickLyricsSource(String id) {
        PlayerSheet sheet = PlayerSheet.instance;
        return sheet != null && sheet.showLyricsSource(id);
    }

    /**
     * A song's own pick, for as long as the app lives. Every song starts on Automatic and a
     * manual pick is not worth a pref — it is gone on the next start, which is what the reader
     * asked for. (The stored per-song map this used to write is simply no longer read.)
     */
    private static final java.util.HashMap<String, String> songPins = new java.util.HashMap<>();

    /** The source this song is pinned to, or null when the cascade decides. */
    public static String pinnedLyricsSource() {
        String key = currentSongKey();
        return key == null ? null : songPins.get(key);
    }

    /**
     * Pins the playing song to one source, or back to the cascade when {@code id} is empty. A pin
     * switches the open panel at once when the held lookup carries that source's answer — the
     * boolean says so, and a false means the picker's caller should ask through the panel, whose
     * delivery honors the pin. Automatic switches too when a plain lookup is showing; unpinning a
     * set pin re-asks instead, because the panel may be holding the pin's own narrow answer and
     * the cascade's pick has to be asked for.
     */
    public static boolean pinLyricsSource(String id) {
        String key = currentSongKey();
        if (key == null) {
            return false;
        }
        PlayerSheet sheet = PlayerSheet.instance;
        if (TextUtils.isEmpty(id)) {
            boolean hadPin = songPins.remove(key) != null;
            if (sheet == null) {
                return false;
            }
            if (hadPin) {
                // The app does the same: useSource(null) runs loadLyrics() rather than trusting
                // the showing pick. The pin is already gone, so the delivery shows the cascade's
                // own answer.
                sheet.refetchLyrics();
                return true;
            }
            return sheet.showAutomaticLyrics();
        }
        songPins.put(key, id);
        return sheet != null && sheet.showLyricsSource(id);
    }

    /**
     * Drops the current song's pin without touching the panel. The fallback path uses it when the
     * pinned source's own ask came back definitively empty: a pin to a source that has no lyrics
     * for this song is a dead row, so the state goes back to Automatic instead of re-asking the
     * same empty answer on every reopen.
     */
    public static void clearLyricsSourcePin() {
        String key = currentSongKey();
        if (key != null) {
            songPins.remove(key);
        }
    }

    /**
     * Asks every provider again for the playing track, ignoring the caches. With the panel open
     * the ask is the panel's own — its fetch shows the skeleton and delivers through the sheet's
     * guards, where a bare repository refresh would only move the repository's last lookup and
     * leave the panel on the old answer. Without a panel the refresh stands, which is all the
     * settings page needs. Returns false when nothing is playing.
     */
    public static boolean researchLyrics() {
        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
        if (mo == null) {
            return false;
        }
        PlayerSheet sheet = PlayerSheet.instance;
        if (sheet != null) {
            sheet.refetchLyrics();
            return true;
        }
        AudioInfo info = PlayerArt.isPlaying(mo) ? MediaController.getInstance().getAudioInfo() : null;
        LyricsSource.LyricsQuery query = LyricsQueryBuilder.from(mo.getMusicAuthor(false),
                mo.getMusicTitle(false), info == null ? null : info.getAlbum(),
                (int) Math.round(mo.getDuration()));
        if (!query.valid()) {
            return false;
        }
        LyricsRepository.refresh(query, null);
        return true;
    }

    /** Empties the stored lookups and reports how many entries went. */
    public static int clearLyricsCache() {
        int removed = LyricsRepository.clear();
        // The translation side-cache goes with them: it is keyed by lyrics content, so a cleared
        // lyrics store and kept translations would answer songs the reader asked to forget.
        // Genius's page cache clears too, and the scraper's ten-minute answer memory forgets,
        // so a cleared cache really asks Genius again.
        int genius = GeniusTranslationCache.clear();
        GeniusSongPages.clear();
        return removed + TranslationCache.clear() + genius;
    }

    /**
     * The settings row's clear: every stored translation — the session hold (Phase 133), the
     * engine's per-song answers, Genius's human pairs and the pages it scraped for them — while
     * the lyrics themselves stay. Returns the number of files that went (the hold is memory, not
     * files, so its entries ride uncounted). The in-flight pass is staled before the wipe, and
     * its write is gated on the ticket, so nothing the reader asked to forget comes back.
     */
    public static int clearTranslationCaches() {
        TranslationEngine.invalidate();
        TranslationHold.clear();
        int genius = GeniusTranslationCache.clear();
        GeniusSongPages.clear();
        return genius + TranslationCache.clear();
    }

    /** §BH: the Debugging row's canvas clear — the MP4 cache, the memo (in memory +
     * known.json, the service's rest ladder with it), and the resolved-id map. Returns the
     * MP4 file count; the memo and the ids clear silently (the next ask re-resolves). */
    public static int clearCanvasCaches() {
        int files = CanvasVideoCache.clearAll(ApplicationLoader.applicationContext.getCacheDir());
        CanvasFinder.clearMemo();
        SpotifyCatalog.clearResolved();
        return files;
    }

    /** Re-aims the open panel after a delay changed, without loading the document again. */
    private static void applyLyricsTiming() {
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                PlayerSheet.instance.onLyricsTimingChanged();
            }
        });
    }

    /** Re-applies the look switches to an open panel. */
    private static void applyLyricLook() {
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                PlayerSheet.instance.onLyricsLookChanged();
            }
            // Phase 100: the preview row is a second open panel - every look setter reaches it
            // through this one wire, exactly as the sheet's onLyricsLookChanged does.
            if (lyricsPreview != null) {
                lyricsPreview.applySettings();
            }
        });
    }

    /** Applies the lyric settings to an open sheet and forgets cached lookups they invalidate. */
    static void refreshLyricsSettings() {
        AndroidUtilities.runOnUIThread(() -> {
            LyricsRepository.clear();
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** Opens the source organizer over whatever fragment is on top; called from the settings page. */
    public static void showSourcesOrganizer() {
        try {
            BaseFragment fragment = LaunchActivity.getLastFragment();
            if (fragment != null && fragment.getParentActivity() != null) {
                fragment.presentFragment(new PlayerSourcesOrganizer());
            }
        } catch (Throwable t) {
            Log.e("Crescendo", "showSourcesOrganizer failed", t);
        }
    }

    /** The settings preview's payload paths (Phase 100), shipped beside the lyric fonts. */
    private static String previewLyricsPath;
    private static String previewCoverPath;

    public static void setPreviewPayload(String lyricsPath, String coverPath) {
        previewLyricsPath = lyricsPath;
        previewCoverPath = coverPath;
    }

    static String previewLyricsPath() {
        return previewLyricsPath;
    }

    static String previewCoverPath() {
        return previewCoverPath;
    }

    /**
     * The settings page's inline preview row (Phase 100), registered by the view's own attach
     * cycle: the look wires reach it only while it exists, exactly like PlayerSheet.instance.
     */
    private static LyricsPreviewView lyricsPreview;

    static void attachLyricsPreview(LyricsPreviewView view) {
        lyricsPreview = view;
    }

    static void detachLyricsPreview(LyricsPreviewView view) {
        if (lyricsPreview == view) {
            lyricsPreview = null;
        }
    }

    /**
     * Fills the settings factory's shell with the preview row (Phase 100). The shell
     * indirection: the dex-loaded view class never crosses into Python - Chaquopy binds its
     * class wrappers to the first classloader that served a name, so after any in-process
     * plugin reload (every DevServer write is one) a direct return answered "cannot create
     * proxy from instance", and the row went empty or, before 1.12.255, crashed the adapter.
     * Adding the preview inside Java keeps every Python crossing on app-loader types, which no
     * reload can poison.
     */
    public static void populateLyricsPreview(View shell) {
        LyricsPreviewView preview = LyricsPreviewView.create(shell.getContext());
        if (preview != null && shell instanceof ViewGroup) {
            ((ViewGroup) shell).addView(preview);
        }
    }

    /** The factory's rebind: re-applies the look to the preview inside the shell, if one is there. */
    public static void applyLyricsPreview(View shell) {
        if (shell instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) shell;
            if (group.getChildCount() == 1 && group.getChildAt(0) instanceof LyricsPreviewView) {
                ((LyricsPreviewView) group.getChildAt(0)).applySettings();
            }
        }
    }

    /**
     * Fills the settings launcher's hero header shell (Phase 152), the preview's shell
     * indirection again: the dex-loaded view never crosses into Python, so no reload can poison
     * the crossing. The factory contract has no null and no throw - a build failure is logged
     * and the shell stays empty, which reads as a missing header row, never a broken page. An
     * old dex without this method is handled on the Python side (invoke_hook's silent null).
     *
     * <p>Behind the header sits the preview row's own cover field (the reader's call, 1.12.490)
     * - the same {@link LyricsBackgroundView} the Lyrics &amp; Preview page plays, fed the same
     * shipped demo album and the same palette decision, filling the shell so the field's own
     * size-driven texture rebuild sizes it to the header. The corners need no clip of ours:
     * the host's section container clips children to its own rounding (verified 1.12.504 on
     * the preview row - its field rounds with no clip anywhere in our chain; the measured
     * radius ~48 px ~ 18 dp at the phone's density), and the 1.12.490-era shell outline died
     * here as redundant - it was set at 22 dp off a noisy zoom estimate, while the host's
     * tighter radius always won the intersection anyway. No decoded cover, no field - the
     * section card shows, the header stays complete.
     */
    public static void populateSettingsHeader(View shell) {
        try {
            Context context = shell.getContext();
            if (shell instanceof ViewGroup) {
                Bitmap cover = headerDemoCover();
                if (cover != null) {
                    LyricsBackgroundView field = new LyricsBackgroundView(context);
                    field.setLayoutParams(new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT));
                    ((ViewGroup) shell).addView(field);
                    applyHeaderPalette(field, cover);
                }
                SettingsHeaderView header = SettingsHeaderView.create(context);
                ((ViewGroup) shell).addView(header);
            }
        } catch (Throwable t) {
            LyricsLog.warn("header", "could not build the settings header: " + t);
        }
    }

    /** The factory's rebind: the header re-reads the theme colours, the face and the version
     *  string; the field re-derives its palette the way the preview's rebind does. */
    public static void applySettingsHeader(View shell) {
        if (shell instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) shell;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child instanceof SettingsHeaderView) {
                    ((SettingsHeaderView) child).applySettings();
                } else if (child instanceof LyricsBackgroundView) {
                    applyHeaderPalette((LyricsBackgroundView) child, headerCoverBitmap);
                }
            }
        }
    }

    /** The demo album the header's field plays (the preview payload's cover), decoded once per
     *  populate and reused by every rebind; never recycled (a cached bitmap recycled under a
     *  live view was the Phase 97 lesson). */
    private static Bitmap headerCoverBitmap;

    private static Bitmap headerDemoCover() {
        String path = previewCoverPath();
        if (path == null) {
            return null;
        }
        try {
            Bitmap decoded = BitmapFactory.decodeFile(path);
            headerCoverBitmap = decoded;
            return decoded;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * The preview row's palette decision, mirrored for the header's field: Colour-from-cover
     * seeds from the demo album, the theme's seed otherwise - so the Colors flip shows on the
     * launcher the same way it does on the preview.
     */
    private static void applyHeaderPalette(LyricsBackgroundView field, Bitmap cover) {
        boolean dark = PlayerColors.isDark(null);
        int fallback = PlayerColors.themeSeed(null);
        int seed = fallback;
        if (PlayerConfig.isColorFromCover() && cover != null) {
            Bitmap sample = null;
            try {
                sample = CoverColorExtractor.createSample(cover);
                seed = CoverColorExtractor.deriveSeed(CoverColorExtractor.swatches(sample),
                        fallback);
            } catch (Throwable ignored) {
                seed = fallback;
            } finally {
                if (sample != null) {
                    sample.recycle();
                }
            }
        }
        field.setColors(PlayerColors.fromSeed(seed, dark, seed != fallback));
        field.setDemoAlbum(cover);
    }

    public static void setColorSource(String source) {
        PlayerConfig.setColorSource(source);
        AndroidUtilities.runOnUIThread(() -> {
            if (PlayerSheet.instance != null) {
                try {
                    PlayerSheet.instance.onConfigChanged();
                } catch (Throwable ignored) {
                }
            }
            // Phase 100: the colour source does not ride applyLyricLook - the sheet re-derives
            // its palette in onConfigChanged, so the preview row re-derives its own here.
            if (lyricsPreview != null) {
                lyricsPreview.applySettings();
            }
            // Phase 114: the restyled mini re-derives its palette on the same push.
            for (int i = miniHelpers.size() - 1; i >= 0; i--) {
                MiniPlayerUiHelper helper = miniHelpers.get(i).get();
                if (helper == null) {
                    miniHelpers.remove(i);
                } else {
                    helper.updateColors();
                }
            }
        });
    }

    /** The mini sweep with dead-ref pruning (Phase 118): every colored-mini setter lands
     * here, so a flip re-tints every live helper with no rebind - resolveColors reads the
     * switches, the fields carry the decisions, the colors follow exactly as the old
     * master switch's flip did. */
    private static void retintMiniHelpers() {
        AndroidUtilities.runOnUIThread(() -> {
            for (int i = miniHelpers.size() - 1; i >= 0; i--) {
                MiniPlayerUiHelper helper = miniHelpers.get(i).get();
                if (helper == null) {
                    miniHelpers.remove(i);
                } else {
                    helper.updateColors();
                }
            }
        });
    }

    public static void setMiniPlayerDialogs(boolean enabled) {
        PlayerConfig.setMiniPlayerDialogs(enabled);
        // Phase 118's walk correction: the four sections gate their own colors (no master
        // AND-gate - the plan's gate turned a master-off into a lock state), so this value
        // is a derived cache the Python side keeps in step with all-children-on; nothing in
        // the dex reads it for behavior. The sweep stays for the cache's coherence.
        retintMiniHelpers();
    }

    // The four sections' setters (Phase 118) - each gates its own color: the flip moves
    // live on every open mini, no rebind.
    public static void setMiniColorBackground(boolean enabled) {
        PlayerConfig.setMiniColorBackground(enabled);
        retintMiniHelpers();
    }

    public static void setMiniColorControls(boolean enabled) {
        PlayerConfig.setMiniColorControls(enabled);
        retintMiniHelpers();
    }

    public static void setMiniColorArtist(boolean enabled) {
        PlayerConfig.setMiniColorArtist(enabled);
        retintMiniHelpers();
    }

    public static void setMiniColorTrack(boolean enabled) {
        PlayerConfig.setMiniColorTrack(enabled);
        retintMiniHelpers();
    }

    /** The helper list sweep with dead-ref pruning, shared by every re-point. */
    private static MiniPlayerUiHelper helperFor(FragmentContextView fcv) {
        for (int i = miniHelpers.size() - 1; i >= 0; i--) {
            MiniPlayerUiHelper helper = miniHelpers.get(i).get();
            if (helper == null) {
                miniHelpers.remove(i);
                continue;
            }
            if (helper.getHost() == fcv) {
                return helper;
            }
        }
        return null;
    }

    private static void recordFcv(FragmentContextView fcv) {
        for (int i = knownFcvs.size() - 1; i >= 0; i--) {
            FragmentContextView known = knownFcvs.get(i).get();
            if (known == null) {
                knownFcvs.remove(i);
                continue;
            }
            if (known == fcv) {
                return;
            }
        }
        knownFcvs.add(new WeakReference<>(fcv));
    }

    /**
     * The 13.1.1 host attaches its own {@code MiniPlayerUiHelper} under {@code newPlayerStyle};
     * two restylers would fight over the same children, so ours stands down (the plan's risk
     * note). The field does not exist on 12.x - the lookup fails once, is marked missing, and
     * answers false forever there.
     */
    private static boolean hostHelperAttached(FragmentContextView fcv) {
        if (fcvMiniPlayerFieldMissing) {
            return false;
        }
        try {
            Field field = fcvMiniPlayerField;
            if (field == null) {
                field = FragmentContextView.class.getDeclaredField("miniPlayer");
                field.setAccessible(true);
                fcvMiniPlayerField = field;
            }
            return field.get(fcv) != null;
        } catch (Throwable ignored) {
            fcvMiniPlayerFieldMissing = true;
            return false;
        }
    }

    private static Object fcvField(FragmentContextView fcv, String name) {
        try {
            Field field = fcvFieldCache.get(name);
            if (field == null) {
                field = FragmentContextView.class.getDeclaredField(name);
                field.setAccessible(true);
                fcvFieldCache.put(name, field);
            }
            return field.get(fcv);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean fcvVisible(FragmentContextView fcv) {
        Object value = fcvField(fcv, "visible");
        return value instanceof Boolean && (Boolean) value;
    }

    private static Theme.ResourcesProvider resourcesProviderOf(FragmentContextView fcv) {
        Object value = fcvField(fcv, "resourcesProvider");
        return value instanceof Theme.ResourcesProvider ? (Theme.ResourcesProvider) value : null;
    }

    /** The FCV's current style, resolved once and shared by the dispatchDraw trick, the
     * updateStyle mirror and the attach seeding (Phase 130 - was a hook-local). */
    private static Field fcvCurrentStyleField;

    private static Field currentStyleField() {
        Field field = fcvCurrentStyleField;
        if (field == null) {
            try {
                field = FragmentContextView.class.getDeclaredField("currentStyle");
                field.setAccessible(true);
                fcvCurrentStyleField = field;
            } catch (Throwable ignored) {
            }
        }
        return fcvCurrentStyleField;
    }

    /** The style the attach is wearing; -1 (one extra mirror apply later) on a miss. */
    private static int currentStyleOf(FragmentContextView fcv) {
        Field field = currentStyleField();
        if (field == null) {
            return -1;
        }
        try {
            return field.getInt(fcv);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** checkPlayer(boolean), resolved once for the hook registration. Private on BOTH jars
     * (javap; the plan's "public on 13.1.1" was a jadx artifact), hence the setAccessible. */
    private static Method fcvCheckPlayerHandle;

    private static Method fcvCheckPlayerMethod() {
        Method method = fcvCheckPlayerHandle;
        if (method == null) {
            try {
                method = FragmentContextView.class.getDeclaredMethod("checkPlayer", boolean.class);
                method.setAccessible(true);
                fcvCheckPlayerHandle = method;
            } catch (Throwable ignored) {
            }
        }
        return fcvCheckPlayerHandle;
    }

    /**
     * The nine-view {@code onStyleApplied} call, shared by the fresh attach, the re-activate
     * and the deactivate - the same views the 13.1.1 host passes (FCV:1608-1610). The
     * {@code restoreControls} flag (Phase 130) rides through for the deactivate branch: the
     * gate-off hand-back forces play/close/title back visible (the Phase 114 walk's fix),
     * while the updateStyle excursion mirror and the host-rival hand-back must not - the
     * host's style branch or its own helper just styled those children themselves.
     */
    private static void applyMiniStyle(MiniPlayerUiHelper helper, FragmentContextView fcv, boolean active, boolean restoreControls) {
        helper.onStyleApplied(active,
                (View) fcvField(fcv, "playButton"),
                (View) fcvField(fcv, "titleTextView"),
                (View) fcvField(fcv, "closeButton"),
                (View) fcvField(fcv, "playbackSpeedButton"),
                (View) fcvField(fcv, "silentButton"),
                (ImageView) fcvField(fcv, "silentButtonImage"),
                (View) fcvField(fcv, "frameLayout"),
                (View) fcvField(fcv, "selector"),
                restoreControls);
    }

    /**
     * Attaches the restyler the way the 13.1.1 host does inside its style block: the FCV
     * itself is the host, then the activation apply. Every view read is guarded - a miss
     * degrades to the classic bar, never throws (the Phase 97 shape).
     */
    private static MiniPlayerUiHelper attachMiniPlayer(FragmentContextView fcv, boolean bindNow) {
        try {
            MiniPlayerUiHelper helper = new MiniPlayerUiHelper(fcv, resourcesProviderOf(fcv));
            // Seed the mirror's guard with the style the attach is wearing, so the next
            // updateStyle(0) pass - which the hook sees even though the host's body
            // early-returns on an unchanged style - does not re-run this apply (Phase 130).
            helper.lastHostStyle = currentStyleOf(fcv);
            miniHelpers.add(new WeakReference<>(helper));
            applyMiniStyle(helper, fcv, true, true);
            if (bindNow) {
                MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                if (mo != null) {
                    helper.bind(mo, false);
                }
            }
            return helper;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The OFF story: the LegacyState restore returns the host's classic bar; the
     * {@code restoreControls} split is Phase 130's - see {@link #applyMiniStyle}. */
    private static void deactivateMiniPlayer(MiniPlayerUiHelper helper, FragmentContextView fcv, boolean restoreControls) {
        try {
            applyMiniStyle(helper, fcv, false, restoreControls);
        } catch (Throwable ignored) {
        }
    }

    /**
     * The per-FCV attach/deactivate/re-activate decision, the hook side of the app's own
     * style block. The surface gate is gone (Phase 151, the reader's release call): the
     * Bar-in-chats toggle is removed and the compact player is unconditional — the main
     * screen was already so, and a chat no longer asks a setting. Music stopping still does
     * NOT deactivate: the app's helper also rides a stop out, hidden by the FCV itself, and
     * a stop-triggered deactivate left no path back (the walk's "default player with no
     * controls" - the re-activate branch below is its fix, together with onStyleApplied's
     * full classic hand-back).
     */
    private static void ensureMiniPlayer(FragmentContextView fcv) {
        if (checkRetired()) {
            return;
        }
        MiniPlayerUiHelper helper = helperFor(fcv);
        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
        boolean want = mo != null && mo.isMusic() && mo.getId() != 0;
        if (hostHelperAttached(fcv)) {
            // Phase 130B: ours takes the bar. The host's new-player-style helper lives
            // entirely behind its miniPlayer field - nulled, every woven call site
            // (getStyleHeight, onMeasure, dispatchDraw's ring, the touch pair,
            // updateColors) runs classic-or-nothing and our hooks own the bar. When ours
            // does not want the bar, the host's helper stays untouched and its own mini
            // shows - the app's own feature, not ours to remove.
            if (want) {
                takeOverFromHost(fcv);
            } else {
                return;
            }
        }
        if (helper == null) {
            if (want) {
                attachMiniPlayer(fcv, true);
            }
            return;
        }
        if (want && !helper.isActive()) {
            // Re-activate: the helper was deactivated (a gate flip) and the surface wants it
            // again - the same nine-view apply a fresh attach runs; the bind below (or the
            // sweep's bindNow) re-binds the current track.
            applyMiniStyle(helper, fcv, true, true);
            MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
            if (playing != null) {
                helper.bind(playing, false);
            }
        }
    }

    /** Phase 130B: ours takes the bar from the host's own new-player-style helper. The
     * field null is the whole takeover - the helper's integration is that one reference -
     * and its six added views (the same field names our port carries) come off by
     * reflective read. The host re-attaches inside every real style transition's
     * updateStyle(0); the mirror after-hook re-runs this decision there. */
    private static void takeOverFromHost(FragmentContextView fcv) {
        try {
            Field field = fcvMiniPlayerField;
            if (field == null) {
                return;
            }
            Object hostHelper = field.get(fcv);
            if (hostHelper == null) {
                return;
            }
            field.set(fcv, null);
            View[] views = {
                    hostMiniView(hostHelper, "coverView"),
                    hostMiniView(hostHelper, "titleView"),
                    hostMiniView(hostHelper, "subtitleView"),
                    hostMiniView(hostHelper, "prevButton"),
                    hostMiniView(hostHelper, "playButton"),
                    hostMiniView(hostHelper, "nextButton"),
            };
            for (int i = 0; i < views.length; i++) {
                if (views[i] != null) {
                    fcv.removeView(views[i]);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** The host helper's added views, read off its own class - the same six names our port
     * carries (the classic speed/silent buttons are FCV fields, never host fields, so they
     * are untouched). */
    private static final Map<String, Field> hostMiniViewFields = new HashMap<>();

    private static View hostMiniView(Object hostHelper, String name) {
        try {
            Field field = hostMiniViewFields.get(name);
            if (field == null) {
                field = hostHelper.getClass().getDeclaredField(name);
                field.setAccessible(true);
                hostMiniViewFields.put(name, field);
            }
            Object value = field.get(hostHelper);
            return value instanceof View ? (View) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Depth-first find of the FCV inside a freshly created fragment view. */
    private static FragmentContextView findFragmentContextView(ViewGroup root) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof FragmentContextView) {
                return (FragmentContextView) child;
            }
            if (child instanceof ViewGroup) {
                FragmentContextView found = findFragmentContextView((ViewGroup) child);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** The handover sweep's collect-all sibling of {@link #findFragmentContextView}: every
     * FCV in the decor, so one walk feeds every checkPlayer invocation of a handover. */
    private static void collectFragmentContextViews(ViewGroup root, List<FragmentContextView> out) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof FragmentContextView) {
                out.add((FragmentContextView) child);
            } else if (child instanceof ViewGroup) {
                collectFragmentContextViews((ViewGroup) child, out);
            }
        }
    }

    /** Resolved once: the hot hooks ask for it on every chat-layout draw pass, and a repeated
     * getDeclaredField + setAccessible there is reflection paid for the answer "no bar". */
    private static Field fragmentField;

    private static BaseFragment getFragment(FragmentContextView fcv) {
        try {
            Field f = fragmentField;
            if (f == null) {
                f = FragmentContextView.class.getDeclaredField("fragment");
                f.setAccessible(true);
                fragmentField = f;
            }
            return (BaseFragment) f.get(fcv);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Same one-liner as {@link #fragmentField}: the layout pass may call this several times. */
    private static Field frameLayoutField;

    private static void updateTopPanelLayout(FragmentContextView fcv, BaseFragment fragment, int targetHeightDp) {
        try {
            Field f = frameLayoutField;
            if (f == null) {
                f = FragmentContextView.class.getDeclaredField("frameLayout");
                f.setAccessible(true);
                frameLayoutField = f;
            }
            View fl = (View) f.get(fcv);
            if (fl != null && fl.getLayoutParams() != null) {
                fl.getLayoutParams().height = AndroidUtilities.dp(targetHeightDp);
                fl.requestLayout();
            }
        } catch (Throwable ignored) {
        }

        ViewParent parent = fcv.getParent();
        if (parent instanceof View) {
            View pv = (View) parent;
            if (pv.getLayoutParams() != null) {
                pv.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            }
            pv.requestLayout();
            ViewParent grand = pv.getParent();
            if (grand instanceof View) {
                View gv = (View) grand;
                if (gv.getLayoutParams() != null) {
                    gv.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                }
                gv.requestLayout();
                gv.invalidate();
            }
        }

        if (fragment != null) {
            try {
                Method invMethod = fragment.getClass().getDeclaredMethod("invalidateChatListViewTopPadding");
                invMethod.setAccessible(true);
                invMethod.invoke(fragment);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Phase 114: the sweep every settings flip and navigation hook rides. It walks every FCV
     * the checkPlayer hook has recorded and re-decides its attach/deactivate state - the
     * surface gate lives in {@link #ensureMiniPlayer} (the main screen unconditional, a chat
     * under Bar in chats), so one sweep answers the Bar in chats flip and a fragment whose
     * view was rebuilt while paused.
     */
    public static void ensureMiniPlayerAttached() {
        if (!active || checkRetired()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                for (int i = knownFcvs.size() - 1; i >= 0; i--) {
                    FragmentContextView fcv = knownFcvs.get(i).get();
                    if (fcv == null) {
                        knownFcvs.remove(i);
                    } else {
                        ensureMiniPlayer(fcv);
                    }
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private static void hookPlayerAlert() {

        try {
            Method showDialogMethod = BaseFragment.class.getDeclaredMethod("showDialog", Dialog.class);
            unhooks.add(XposedBridge.hookMethod(showDialogMethod, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    if (allowClassicPlayer) {
                        return;
                    }
                    if (param.args[0] instanceof AudioPlayerAlert) {
                        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                        if (mo != null && mo.isMusic()) {
                            param.setResult(null);
                            BaseFragment fragment = (BaseFragment) param.thisObject;
                            // The transition source died with the old mini cards (Phase 114);
                            // the morph from the restyled FCV is the recorded follow-up.
                            CrescendoPlayer.open(fragment, null);
                        }
                    }
                }
            }));
        } catch (Throwable t) {

        }

        try {
            Method alertShowMethod = AudioPlayerAlert.class.getDeclaredMethod("show");
            unhooks.add(XposedBridge.hookMethod(alertShowMethod, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    if (allowClassicPlayer) {
                        return;
                    }
                    MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                    if (mo != null && mo.isMusic()) {
                        param.setResult(null);
                        if (PlayerSheet.instance == null || !PlayerSheet.instance.isShowing()) {
                            Context ctx = ((Dialog) param.thisObject).getContext();
                            if (ctx != null) {
                                PlayerSheet sheet = new PlayerSheet(ctx, null);
                                sheet.show();
                            }
                        }
                    }
                }
            }));
        } catch (Throwable t) {

        }
    }

    private static Object createPlaybackParameters(float speed, float pitch) {
        try {
            Class<?> clazz = Class.forName("androidx.media3.common.PlaybackParameters");
            Constructor<?> ctor = clazz.getConstructor(float.class, float.class);
            return ctor.newInstance(speed, pitch);
        } catch (Throwable e) {
            try {
                Class<?> clazz = Class.forName("com.google.android.exoplayer2.PlaybackParameters");
                Constructor<?> ctor = clazz.getConstructor(float.class, float.class);
                return ctor.newInstance(speed, pitch);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    // --- Equalizer -----------------------------------------------------------------------
    //
    // The audio session the equalizer is allowed to touch: the one belonging to the ExoPlayer
    // behind MediaController's shared audio player, and nothing else. Session 0 is the global
    // output mix and is never stored; a video's or a story's player is a different object and is
    // filtered out by identity, so the engine can trust whatever id it reads here. The id is
    // re-read every time the player object surfaces (both hook paths below already resolve the
    // ExoPlayer), because Telegram can hand out a fresh player at any moment and a session id
    // read off the old one is stale.
    //
    // exteraGram's media3 is R8-stripped: neither Player nor ExoPlayerImpl carries
    // getAudioSessionId(), so the id is reached the long way - the player's renderers hold the
    // audio sink, and the sink's AudioTrack is a platform object whose getAudioSessionId()
    // nobody can strip. Field names in the bundled media3 are intact (DefaultAudioSink's own
    // audioSessionId is visible in the jar), which is what makes the walk reliable; every step
    // still degrades to "no session this time" rather than throwing.

    /** The tag the device loop greps for; {@link LyricsLog} keeps the Logs-page twin. */
    private static final String LOG_TAG = "Crescendo";

    /** The captured audio session id; 0 means there is none yet, or none any more. */
    static volatile int eqAudioSessionId;
    /** The player object the id was read from, so a different object means the id went stale. */
    private static volatile Object eqSessionPlayer;
    /**
     * The last id the engine was told about. Capture repeats on every read; the engine only
     * needs to hear when the session itself moves, which is per track change.
     */
    private static volatile int notifiedEqSession;

    /** The session id the equalizer engine attaches to; 0 while no music player session exists. */
    public static int getEqAudioSessionId() {
        return eqAudioSessionId;
    }

    /**
     * True when {@code vp} is the shared audio player and the message playing on it is music.
     * Voice messages play through that same audio player, so the message type — not the player
     * identity alone — is what keeps the equalizer off them.
     */
    private static boolean isMusicAudioPlayer(Object vp) {
        try {
            MediaController mc = MediaController.getInstance();
            MessageObject mo = mc.getPlayingMessageObject();
            if (mo == null || !mo.isMusic()) {
                return false;
            }
            Field audioPlayerField = declaredFieldUp(MediaController.class, "audioPlayer");
            return audioPlayerField != null && audioPlayerField.get(mc) == vp;
        } catch (Throwable t) {
            return false;
        }
    }

    // --- Reflection memo (Phase 149 F6/F11) ---------------------------------------------------

    /**
     * The hooks' per-call reflection resolutions, memoized per declaring class: the session
     * captures ran {@code getDeclaredField} pairs and a {@code getMethods()} scan over the
     * ExoPlayer class (hundreds of entries) twice per didStart, and {@code readField} walked
     * the hierarchy per call. The resolutions are class constants for the process's lifetime
     * — the app's classes never reload under a live plugin — so they resolve once; a failed
     * lookup is remembered as a miss for that key the way {@code rewindSpeedResolved} does for
     * its pair, so a host without the surface does not re-walk per call. Keys carry the
     * owner's class name, so nothing here outlives a classloader.
     */
    private static final HashMap<String, Field> REFLECT_FIELDS = new HashMap<>();
    private static final HashMap<String, Method> REFLECT_METHODS = new HashMap<>();

    /**
     * The sink resolution per player, shared by the karaoke wrap and the EQ's session walk —
     * see {@link #audioSinkForPlayer}. Weak keys, so the entry dies with its player.
     */
    private static final WeakHashMap<Object, Object> SINK_BY_PLAYER = new WeakHashMap<>();

    /** A declared field anywhere from {@code start} up the hierarchy, resolved once per class. */
    private static Field declaredFieldUp(Class<?> start, String name) {
        String key = start.getName() + "#" + name;
        if (REFLECT_FIELDS.containsKey(key)) {
            return REFLECT_FIELDS.get(key);
        }
        Field found = null;
        try {
            for (Class<?> c = start; c != null; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    found = f;
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        REFLECT_FIELDS.put(key, found);
        return found;
    }

    /** A public method by name/arity/return shape, resolved once per class; a miss remembered. */
    private static Method publicMethod(Class<?> owner, String name, int params, Class<?> returnType) {
        String key = owner.getName() + "#" + name + "/" + params
                + (returnType != null ? "!" + returnType.getName() : "");
        if (REFLECT_METHODS.containsKey(key)) {
            return REFLECT_METHODS.get(key);
        }
        Method found = null;
        try {
            for (Method m : owner.getMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == params
                        && (returnType == null || m.getReturnType() == returnType)) {
                    found = m;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        REFLECT_METHODS.put(key, found);
        return found;
    }

    /**
     * Reads the session id off the ExoPlayer both hook paths resolve and stores it when it is a
     * real one. Every successful read is logged, so each track change and pause/resume shows in
     * the device loop as the line repeating — a stale id or a throw would show as "session lost"
     * or "walk failed" instead. A 0 (exoplayer2's "not known yet") or a -1 (media3's unset)
     * clears: the id is only worth holding once the player's audio is initialized.
     */
    private static void captureEqSession(Object exoPlayer) {
        if (exoPlayer == null) {
            clearEqSession();
            return;
        }
        int id = readEqSessionId(exoPlayer);
        if (id > 0) {
            eqAudioSessionId = id;
            eqSessionPlayer = exoPlayer;
            Log.d(LOG_TAG, "eq: session " + id);
            if (id != notifiedEqSession) {
                notifiedEqSession = id;
                PlayerEqEngine.onSession(id);
            }
        } else {
            clearEqSession();
        }
    }

    /** The player's own session id, by the direct route when a build ships it and the sink otherwise. */
    private static int readEqSessionId(Object exoPlayer) {
        try {
            // The getMethods() scan ran per capture (Phase 149 F11) — resolved once per class.
            Method m = publicMethod(exoPlayer.getClass(), "getAudioSessionId", 0, int.class);
            if (m != null) {
                return (Integer) m.invoke(exoPlayer);
            }
        } catch (Throwable ignored) {
        }
        return sessionFromRenderers(exoPlayer);
    }

    /**
     * The sink route: the player's renderers array, the one field on a renderer whose value is
     * the audio sink, then the sink's AudioTrack. The array is looked up by name first (both
     * exoplayer2 and media3 call it {@code renderers}) and by shape second, in case a build
     * renames it.
     */
    private static int sessionFromRenderers(Object exoPlayer) {
        try {
            // The per-player memo first (Phase 149 F6/F11): the id — which flips 0 → real as
            // the output opens — reads fresh off the sink every capture, and a memoized sink
            // that still reads 0 falls through to the full walk without poisoning anything.
            Object memo = SINK_BY_PLAYER.get(exoPlayer);
            if (memo != null) {
                int id = sessionFromSink(memo);
                if (id > 0) {
                    return id;
                }
            }
            Object named = readField(exoPlayer, "renderers");
            Object[] renderers = null;
            if (named instanceof Object[]) {
                renderers = (Object[]) named;
            } else {
                for (Field f : exoPlayer.getClass().getDeclaredFields()) {
                    f.setAccessible(true);
                    Object v = f.get(exoPlayer);
                    if (!(v instanceof Object[]) || ((Object[]) v).length == 0) {
                        continue;
                    }
                    Object first = ((Object[]) v)[0];
                    if (first != null && first.getClass().getName().contains("Renderer")) {
                        renderers = (Object[]) v;
                        break;
                    }
                }
            }
            if (renderers == null) {
                return 0;
            }
            for (Object renderer : renderers) {
                if (renderer == null) {
                    continue;
                }
                Object sink = findAudioSink(renderer);
                if (sink != null) {
                    int id = sessionFromSink(sink);
                    if (id > 0) {
                        // The id-bearing pick is the walk's answer and the memo's: both
                        // consumers' picks come from the same findAudioSink per renderer, so
                        // either walk's write serves the other.
                        SINK_BY_PLAYER.put(exoPlayer, sink);
                        return id;
                    }
                }
            }
        } catch (Throwable t) {
            Log.d(LOG_TAG, "eq: session walk failed: " + t);
        }
        return 0;
    }

    /**
     * The player's audio sink itself, by the same walk the session id takes. The karaoke
     * injection needs the sink object (its processor chain lives on it), not a session id, and
     * unlike {@link #sessionFromRenderers} it takes the first chain-bearing sink found — a sink
     * without a live AudioTrack still has a chain worth wrapping. Body kept separate rather than shared:
     * the session walk's pickiness (skip sinks whose id reads 0) is behaviour worth preserving
     * exactly, and the two differ in that one line.
     *
     * <p>Phase 149 F6/F11: the walk resolves once per player ({@link #SINK_BY_PLAYER}) — each
     * player serves one track and its sink never changes after construction — so the bind-time
     * wrap, the preparePlayer hook and every session capture after the first stop re-enumerating
     * the renderers' fields. Weak keys: the entry dies with the player.
     */
    static Object audioSinkForPlayer(Object exoPlayer) {
        Object memo = SINK_BY_PLAYER.get(exoPlayer);
        if (memo != null) {
            return memo;
        }
        Object sink = null;
        try {
            Object named = readField(exoPlayer, "renderers");
            Object[] renderers = null;
            if (named instanceof Object[]) {
                renderers = (Object[]) named;
            } else {
                for (Field f : exoPlayer.getClass().getDeclaredFields()) {
                    f.setAccessible(true);
                    Object v = f.get(exoPlayer);
                    if (!(v instanceof Object[]) || ((Object[]) v).length == 0) {
                        continue;
                    }
                    Object first = ((Object[]) v)[0];
                    if (first != null && first.getClass().getName().contains("Renderer")) {
                        renderers = (Object[]) v;
                        break;
                    }
                }
            }
            if (renderers == null) {
                return null;
            }
            for (Object renderer : renderers) {
                if (renderer == null) {
                    continue;
                }
                sink = findAudioSink(renderer);
                if (sink != null) {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.d(LOG_TAG, "karaoke: sink walk failed: " + t);
        }
        if (sink != null) {
            // The memo stores only a real pick; a walk that found nothing re-walks next ask,
            // so a player mid-build never freezes a not-yet-constructed sink.
            SINK_BY_PLAYER.put(exoPlayer, sink);
        }
        return sink;
    }

    /**
     * How far the sink walk follows wrappers (Phase 112): 13.1.1's media3 hands renderers the
     * app's own {@code ForwardingAudioSink} — a chain-less forwarder whose real sink sits one
     * delegate down — and a future build could stack more. Three covers a wrapper stack no
     * build has shipped; the walk degrades to the pre-112 answer beyond it.
     */
    private static final int SINK_DIVE_DEPTH = 3;

    /**
     * The audio sink on a renderer, found by value because both the field name and the sink
     * class vary — and followed through wrappers (Phase 112) until one carries the
     * {@code audioProcessorChain} both consumers need.
     */
    private static Object findAudioSink(Object renderer) throws Exception {
        return findAudioSink(renderer, 0);
    }

    /**
     * The walk's recursive half. Only a chain-bearing sink is worth returning: on 13.1.1 the
     * first sink-valued field holds the app's forwarder, whose payload sink one delegate down
     * is the real {@code DefaultAudioSink}. A non-chain-bearing candidate is therefore dove
     * into — its first sink-valued field, recursively, depth-capped — and when nothing
     * chain-bearing exists anywhere the first sink found is returned, the pre-112 answer, so
     * {@code findChainField}'s shape fallback degrades the wrap to "not wrapped this time"
     * and the session walk falls through its routes exactly as before.
     *
     * <p>The match is the interface OR the class name, not the name alone: the 1.8 walk's
     * class-name check worked because the sink on the renderer was a plain named class, but
     * 13.1.1's wrapper is the app's ANONYMOUS subclass of {@code ForwardingAudioSink} — its
     * runtime name is {@code ...player.rhythm.RhythmTap$1}, no "AudioSink" anywhere — so the
     * name-only walk missed the sink field entirely and both karaoke and the EQ died one step
     * earlier than the plan's model, silently (the probe's first device round proved it: every
     * bind read "sink none"). The interface ships in every media3 generation, so the type
     * check costs nothing on older hosts.
     */
    private static Object findAudioSink(Object node, int depth) throws Exception {
        Object first = null;
        for (Class<?> c = node.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                f.setAccessible(true);
                Object v = f.get(node);
                if (v == null || !(v.getClass().getName().contains("AudioSink") || v instanceof AudioSink)) {
                    continue;
                }
                if (first == null) {
                    first = v;
                }
                if (KaraokeController.hasChainField(v)) {
                    return v;
                }
                if (depth < SINK_DIVE_DEPTH) {
                    Object inner = findAudioSink(v, depth + 1);
                    if (inner != null) {
                        return inner;
                    }
                }
            }
        }
        return first;
    }

    /**
     * The sink's session id, newest generation first. A same-named method when the build
     * keeps one (1.8's shape, where the id lived on the sink), then the 1.9 routes — the
     * AudioOutput-split generation moved the id off the sink interface onto the output object
     * the sink delegates to — then the sink's own fields: its AudioTrack when one is live
     * (1.8's authoritative route, a platform method no build can strip) and its raw
     * {@code audioSessionId} field last, the weakest answer on 1.9 (zero until the output
     * initializes) and the pre-open state on 1.8. Every route answers only a real id; a zero
     * falls through to the next route, and the 300 ms retry covers an output that opens a
     * beat later than the walk.
     */
    private static int sessionFromSink(Object sink) {
        try {
            for (Method m : sink.getClass().getMethods()) {
                if ("getAudioSessionId".equals(m.getName()) && m.getParameterTypes().length == 0
                        && m.getReturnType() == int.class) {
                    int id = (Integer) m.invoke(sink);
                    if (id > 0) {
                        return id;
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        int id = sessionFromAudioOutput(sink);
        if (id > 0) {
            return id;
        }
        try {
            Object track = readField(sink, "audioTrack");
            if (track instanceof android.media.AudioTrack) {
                return ((android.media.AudioTrack) track).getAudioSessionId();
            }
        } catch (Throwable ignored) {
        }
        try {
            Object idField = readField(sink, "audioSessionId");
            return idField instanceof Integer ? (Integer) idField : 0;
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * The 1.9 {@code AudioOutput} interface when this media3 generation ships it, else null —
     * a 12.x host has no such class, and a direct import would fail the 12.x compat pass, so
     * the type check rides a guarded {@code Class.forName} resolved once.
     */
    private static final Class<?> AUDIO_OUTPUT_CLASS = resolveAudioOutput();

    private static Class<?> resolveAudioOutput() {
        try {
            return Class.forName("androidx.media3.exoplayer.audio.AudioOutput");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The 1.9 session id off the sink's audio output (Phase 112): the named
     * {@code audioOutput} field first — the shape {@code DefaultAudioSink} itself reads at
     * initialize — then, so a renamed field still finds the object, any field value that is
     * an {@code AudioOutput} (by the guarded interface check) or whose class name contains
     * "AudioOutput", the sink walk's own idiom. Each candidate is asked by
     * {@link #sessionFromOutput} and the scan keeps going past the ones that carry no id (the
     * provider factories, the listener), so no name needs special-casing.
     */
    private static int sessionFromAudioOutput(Object sink) {
        try {
            int id = sessionFromOutput(readField(sink, "audioOutput"));
            if (id > 0) {
                return id;
            }
            for (Class<?> c = sink.getClass(); c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    f.setAccessible(true);
                    Object v = f.get(sink);
                    if (v == null || !(v.getClass().getName().contains("AudioOutput")
                            || (AUDIO_OUTPUT_CLASS != null && AUDIO_OUTPUT_CLASS.isInstance(v)))) {
                        continue;
                    }
                    id = sessionFromOutput(v);
                    if (id > 0) {
                        return id;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * One output object's session id: its {@code getAudioSessionId()} — the interface method
     * the sink itself calls at initialize — and failing that its AudioTrack, by name first
     * and then by value: the platform class no build strips is the most durable answer there
     * is. Zero means this object has no id yet; the caller falls through.
     */
    private static int sessionFromOutput(Object output) {
        if (output == null) {
            return 0;
        }
        try {
            for (Method m : output.getClass().getMethods()) {
                if ("getAudioSessionId".equals(m.getName()) && m.getParameterTypes().length == 0
                        && m.getReturnType() == int.class) {
                    int id = (Integer) m.invoke(output);
                    if (id > 0) {
                        return id;
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object track = readField(output, "audioTrack");
            if (!(track instanceof android.media.AudioTrack)) {
                track = firstValueOfType(output, android.media.AudioTrack.class);
            }
            if (track instanceof android.media.AudioTrack) {
                int id = ((android.media.AudioTrack) track).getAudioSessionId();
                if (id > 0) {
                    return id;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** First field value in the hierarchy that is an instance of {@code type}, or null. */
    private static Object firstValueOfType(Object target, Class<?> type) {
        try {
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    f.setAccessible(true);
                    Object v = f.get(target);
                    if (type.isInstance(v)) {
                        return v;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** A named instance field from the object's class hierarchy, or null when absent/unreadable. */
    private static Object readField(Object target, String name) {
        try {
            // The resolution memoized per class (Phase 149 F11) — the walk was per call.
            Field f = declaredFieldUp(target.getClass(), name);
            return f != null ? f.get(target) : null;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Forgets the session; says so once, and only if there was one to forget. */
    private static void clearEqSession() {
        if (eqAudioSessionId != 0) {
            Log.d(LOG_TAG, "eq: session lost");
        }
        eqAudioSessionId = 0;
        eqSessionPlayer = null;
        if (notifiedEqSession != 0) {
            notifiedEqSession = 0;
            PlayerEqEngine.onSession(0);
        }
    }

    /**
     * Resolves the shared music player and re-reads its session id. Track-start alone can race
     * the audio pipeline (the sink has no AudioTrack until the codec opens), so the play-state
     * change runs this a beat later as the second chance. A play-state change that is NOT
     * music — a voice message, a video, playback stopped — clears the held session instead, so
     * the engine detaches from the dead one at once rather than carrying it through the
     * voice's playback (the scoping hardening PHASES E5 asked for).
     */
    private static void ensureEqSession() {
        try {
            MediaController mc = MediaController.getInstance();
            MessageObject mo = mc.getPlayingMessageObject();
            if (mo == null || !mo.isMusic()) {
                clearEqSession();
                return;
            }
            // The field pairs resolved once per class (Phase 149 F6/F11); a host without the
            // surface answers null here and stays silent, as the throw did.
            Field audioPlayerField = declaredFieldUp(MediaController.class, "audioPlayer");
            if (audioPlayerField == null) {
                return;
            }
            Object videoPlayer = audioPlayerField.get(mc);
            if (videoPlayer == null) {
                return;
            }
            Field playerField = declaredFieldUp(videoPlayer.getClass(), "player");
            if (playerField == null) {
                return;
            }
            captureEqSession(playerField.get(videoPlayer));
        } catch (Throwable ignored) {
        }
    }

    public static void applyPlaybackParameters() {
        try {
            MediaController mc = MediaController.getInstance();
            MessageObject mo = mc.getPlayingMessageObject();
            if (mo == null || !mo.isMusic()) {
                return;
            }
            float speed = mc.getPlaybackSpeed(true);
            float pitch = PlayerConfig.isPitchEnabled() ? speed : (speed > 1.0f ? 0.98f : 1.0f);

            Field audioPlayerField = declaredFieldUp(MediaController.class, "audioPlayer");
            if (audioPlayerField == null) {
                return;
            }
            Object videoPlayer = audioPlayerField.get(mc);
            if (videoPlayer == null) {
                return;
            }
            Field playerField = declaredFieldUp(videoPlayer.getClass(), "player");
            if (playerField == null) {
                return;
            }
            Object exoPlayer = playerField.get(videoPlayer);
            if (exoPlayer == null) {
                return;
            }
            captureEqSession(exoPlayer);

            Object params = createPlaybackParameters(speed, pitch);
            if (params != null) {
                // The getMethods() scan ran per call — twice per didStart (Phase 149 F6/F11).
                Method setPlaybackParameters = publicMethod(exoPlayer.getClass(),
                        "setPlaybackParameters", 1, null);
                if (setPlaybackParameters != null) {
                    setPlaybackParameters.invoke(exoPlayer, params);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // --- Karaoke -------------------------------------------------------------------------
    //
    // Per-song and session-only by the reader's rule: never PlayerConfig, never a stored pref.
    // Activating is a manual act every time — the messagePlayingDidStart observer above clears
    // both fields on every bind (a repeat included), so the next song — and the same song
    // coming around again — always starts clean. Pause/resume and seeks within the track keep
    // the effect. The DSP and the reflection that seats it live in KaraokeController; these
    // statics are the state the popup and the menu row read and write.

    /** Whether this song's karaoke is on; cleared on every track bind. */
    private static volatile boolean karaokeOn;

    /** This song's removal strength, 0..100; a fresh activation always starts at 100. */
    private static volatile int karaokeStrength = 100;

    /**
     * Whether this song rides the lite filter — the gentler two-pole crossover the reader kept
     * as an A/B against the aggressive three-pole default. Cleared on every track bind like the
     * switch itself; off by default.
     */
    private static volatile boolean karaokeLite;

    /**
     * This song's per-shape cutoff memory (82a): the aggressive shape remembers its own
     * low-pass boundary and the Lite shape its own, because the presets differ in both pole
     * count and cutoff and no shared default reproduces both (kept at 100 Hz, derived:
     * 3@120 = 0.453, 2@120 = 0.590, 3@150 = 0.576, 2@150 = 0.692). Flipping the pill swaps the
     * pole count AND restores that shape's last cutoff; untouched, both presets are
     * bit-identical to the pre-82a build. Cleared on every track bind like every karaoke
     * value — nothing persisted, the session-only rule holds.
     */
    private static volatile int karaokeLowHz = KaraokeProcessor.AGGRESSIVE_CROSSOVER_HZ;
    private static volatile int karaokeLowHzLite = KaraokeProcessor.LITE_CROSSOVER_HZ;

    /**
     * Whether this session rides the advanced cutoff — the popup's third pill (Phase 91, the
     * reader's design). Advanced survives track binds (unlike every other karaoke value: with
     * the cutoffs reset to the defaults by the bind itself, an untouched advanced slider is
     * audibly identical to the presets, which is exactly why the reader let it carry), but it
     * is session-only like everything else here — nothing persisted, an app restart starts
     * with it off. Off, the cutoffs sit at the shapes' defaults and the popup hides the row
     * entirely.
     */
    private static volatile boolean karaokeAdvanced;

    public static boolean isKaraokeAdvanced() {
        return karaokeAdvanced;
    }

    /**
     * The Advanced pill: any toggle resets both shapes' cutoffs to the defaults — an off→on is
     * a fresh tune (the reader's "turning it on again starts from the default value again"),
     * and off is the shipped presets exactly. The processor targets follow so a toggle mid
     * song takes at once.
     */
    public static void setKaraokeAdvanced(boolean next) {
        karaokeAdvanced = next;
        karaokeLowHz = KaraokeProcessor.AGGRESSIVE_CROSSOVER_HZ;
        karaokeLowHzLite = KaraokeProcessor.LITE_CROSSOVER_HZ;
        KaraokeController.applyLowHz(false, karaokeLowHz);
        KaraokeController.applyLowHz(true, karaokeLowHzLite);
    }

    public static boolean isKaraokeOn() {
        return karaokeOn;
    }

    public static int karaokeStrength() {
        return karaokeStrength;
    }

    /** Whether the open stream is mono — the popup's greyed-switch note; unknown reads as capable. */
    public static boolean karaokeMono() {
        return KaraokeController.isMono();
    }

    /** The popup's switch: flag, strength and processor target together. */
    public static void setKaraokeEnabled(boolean on, int strength) {
        karaokeOn = on;
        karaokeStrength = strength;
        KaraokeController.apply(on, strength);
    }

    /** The strength slider: the live target moves, the switch state stays as it is. */
    public static void setKaraokeStrength(int strength) {
        karaokeStrength = strength;
        if (karaokeOn) {
            KaraokeController.apply(true, strength);
        }
    }

    public static boolean isKaraokeLite() {
        return karaokeLite;
    }

    /**
     * The Lite pill: the filter's shape for this song, per-song like the switch itself — and
     * the shape's own cutoff rides along (82a's per-mode memory: the flip restores what this
     * mode remembered, the defaults until the slider says otherwise).
     */
    public static void setKaraokeLite(boolean lite) {
        karaokeLite = lite;
        KaraokeController.applyLite(lite);
        KaraokeController.applyLowHz(lite, lite ? karaokeLowHzLite : karaokeLowHz);
    }

    /** The active shape's cutoff, 60..400 Hz — the popup's cutoff bar reads this. */
    public static int karaokeLowHz() {
        return karaokeLite ? karaokeLowHzLite : karaokeLowHz;
    }

    /** The cutoff slider: the active shape's memory moves, the processor target follows. */
    public static void setKaraokeLowHz(int hz) {
        if (karaokeLite) {
            karaokeLowHzLite = hz;
        } else {
            karaokeLowHz = hz;
        }
        KaraokeController.applyLowHz(karaokeLite, hz);
    }

    /** The track-change reset: off, back to the activation default, the default filter and cutoffs. */
    private static void clearKaraoke() {
        karaokeOn = false;
        karaokeStrength = 100;
        karaokeLite = false;
        karaokeLowHz = KaraokeProcessor.AGGRESSIVE_CROSSOVER_HZ;
        karaokeLowHzLite = KaraokeProcessor.LITE_CROSSOVER_HZ;
        KaraokeController.clearForNewTrack();
        // The rhythm analyzer is per-song too (Phase 105): no track's tempo grid may leak into
        // the next — the flush hook covers seeks, this covers the track boundary itself. The
        // key rides along for the loudness-window handover (Phase 141 walk r6): a replay
        // starts from the song's learned window instead of re-learning it.
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        RhythmController.clearForNewTrack(playing == null ? null : PlayerArt.key(playing));
    }

    /**
     * The karaoke wrap's early hook, the Phase 112 follow-up: the bind-time wrap rode
     * {@code messagePlayingDidStart}, but a crossfaded transition builds and starts the next
     * track's player before that notification fires — the wrap landed tens of milliseconds
     * after the new sink's audio session was already live, the pipeline had been built without
     * the karaoke processor, and nothing re-consults the chain mid-track (the reader's
     * "random, persists until restart" report: every crossfaded track lost the race, the EQ
     * survived because DynamicsProcessing attaches at the session level, and a restart only
     * reset the race to a cold start, which won). {@code preparePlayer(Uri, String, int, long)}
     * is the moment the shared player is handed its new source: the exoPlayer exists (the
     * sink's chain field is set at its construction) and {@code player.prepare()} has only just
     * been invoked on the UI thread, so the playback thread's configure — the one place the
     * chain is ever consulted — is still ahead. Wrapping here wins the race for every
     * transition shape; the bind-time wrap stays as the fallback and is idempotent per sink
     * either way. The guard is instance identity against {@code MediaController.audioPlayer},
     * which {@code playMessageObject} assigns before it calls preparePlayer — deliberately not
     * the playing-message check, because mid-crossfade that is still the old track.
     */
    private static void hookVideoPlayerPrepare() {
        try {
            Class<?> vpClass = Class.forName("org.telegram.ui.Components.VideoPlayer");
            Method prepare = vpClass.getDeclaredMethod("preparePlayer",
                    android.net.Uri.class, String.class, int.class, long.class);
            unhooks.add(XposedBridge.hookMethod(prepare, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object vp = param.thisObject;
                        Field audioPlayerField = MediaController.class.getDeclaredField("audioPlayer");
                        audioPlayerField.setAccessible(true);
                        if (audioPlayerField.get(MediaController.getInstance()) != vp) {
                            return;
                        }
                        Field playerField = vp.getClass().getDeclaredField("player");
                        playerField.setAccessible(true);
                        Object exoPlayer = playerField.get(vp);
                        if (exoPlayer == null) {
                            return;
                        }
                        KaraokeController.ensureWrappedForPlayer(exoPlayer);
                    } catch (Throwable ignored) {
                    }
                }
            }));
        } catch (Throwable ignored) {
        }
    }

    private static void hookVideoPlayerSpeed() {
        try {
            Class<?> vpClass = Class.forName("org.telegram.ui.Components.VideoPlayer");
            Method speedMethod = vpClass.getDeclaredMethod("setPlaybackSpeed", float.class);
            unhooks.add(XposedBridge.hookMethod(speedMethod, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object vp = param.thisObject;
                        Field playerField = vp.getClass().getDeclaredField("player");
                        playerField.setAccessible(true);
                        Object exoPlayer = playerField.get(vp);
                        // The session capture must not depend on the pitch switch, so it sits
                        // above the pitch gate; isMusicAudioPlayer keeps it to the shared music
                        // player, never a video's or a story's own VideoPlayer.
                        if (exoPlayer != null && isMusicAudioPlayer(vp)) {
                            captureEqSession(exoPlayer);
                        }
                        if (!PlayerConfig.isPitchEnabled() || exoPlayer == null) {
                            return;
                        }
                        float f = (Float) param.args[0];
                        Object params = createPlaybackParameters(f, f);
                        if (params != null) {
                            for (Method m : exoPlayer.getClass().getMethods()) {
                                if ("setPlaybackParameters".equals(m.getName()) && m.getParameterTypes().length == 1) {
                                    m.invoke(exoPlayer, params);
                                    param.setResult(null);
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }));
        } catch (Throwable ignored) {
        }
    }

    /**
     * The crossfade's three hooks (Phase 77a), on the widest playMessage / cleanupPlayer /
     * pauseMessage overloads — ZwyLib HookUtils.find_max_args_method's rule, the source plugin's
     * own choice, proven on this app. Each body gates on the switch (the pitch hook's pattern)
     * and delegates to {@link PlayerCrossfade}.
     */
    /**
     * The host settings page's restore button (Phase 151, the reader's report):
     * {@code PluginsController.clearPluginSettingsPreferences} wipes the plugin's PYTHON store
     * — the only store the host can see — and passes reload=false (javap: iconst_0), so nothing
     * re-converges the Java half: the bridged keys keep running their old values until the next
     * load, and the translation page's rows are Java-owned outright (nothing lands in Python
     * storage), so they never reset at all. This after-hook fires when the cleared id is OUR
     * running channel and lands both stores on the defaults at once: PlayerConfig
     * .resetToDefaults() for the prefs (the API keys exempt) and the re-seeds for the state
     * that caches config outside it. No Python crossing — the wiped store's own defaults flow
     * through the next apply_settings, and the settings builders re-run fresh on every open
     * (_safe_sub), so every page re-seeds itself.
     */
    private static void hookSettingsRestore() {
        try {
            Class<?> pcCls = Class.forName("com.exteragram.messenger.plugins.PluginsController");
            Method clear = pcCls.getDeclaredMethod("clearPluginSettingsPreferences",
                    String.class, boolean.class);
            unhooks.add(XposedBridge.hookMethod(clear, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    Object id = param.args[0];
                    if (id == null || channelPluginId == null || !channelPluginId.equals(id)) {
                        return;
                    }
                    PlayerConfig.resetToDefaults();
                    // The consumers that cache config outside PlayerConfig re-seed here; the
                    // draw-time readers pick the reset up on their own frames.
                    RhythmController.setMode(PlayerConfig.getBackgroundRhythm());
                    RhythmController.setSpeedFollowsBpm(PlayerConfig.isSpeedFollowsBpm());
                    PlayerNormalizer.syncFromConfig();
                    PlayerConfig.clearSongTranslationOverride();
                    applyLyricLook();
                    retintMiniHelpers();
                }
            }));
        } catch (Throwable t) {
        }
    }

    private static void hookCrossfade() {
        try {
            Method playMessage = findMaxArgsMethod(MediaController.class, "playMessage");
            Method cleanupPlayer = findMaxArgsMethod(MediaController.class, "cleanupPlayer");
            Method pauseMessage = findMaxArgsMethod(MediaController.class, "pauseMessage");
            if (playMessage == null || cleanupPlayer == null || pauseMessage == null) {
                Log.w(LOG_TAG, "crossfade: MediaController methods not found");
                return;
            }
            unhooks.add(XposedBridge.hookMethod(playMessage, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    if (!PlayerConfig.isCrossfadeEnabled()) {
                        return;
                    }
                    PlayerCrossfade.onPlayMessageBefore(param.thisObject,
                            param.args.length > 0 ? param.args[0] : null);
                }

                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    if (!PlayerConfig.isCrossfadeEnabled()) {
                        return;
                    }
                    Object result = param.getResult();
                    boolean ok = result instanceof Boolean && (Boolean) result;
                    PlayerCrossfade.onPlayMessageAfter(param.thisObject,
                            param.args.length > 0 ? param.args[0] : null, ok);
                }
            }));
            unhooks.add(XposedBridge.hookMethod(cleanupPlayer, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    if (!PlayerConfig.isCrossfadeEnabled()) {
                        return;
                    }
                    PlayerCrossfade.onCleanupPlayerBefore(param.thisObject);
                }
            }));
            unhooks.add(XposedBridge.hookMethod(pauseMessage, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    if (!PlayerConfig.isCrossfadeEnabled()) {
                        return;
                    }
                    Object result = param.getResult();
                    PlayerCrossfade.onPauseMessageAfter(result instanceof Boolean && (Boolean) result);
                }
            }));
            // The source's load-time watcher.start (:707): with the switch on, the current
            // track is watched at once; off, nothing polls (the check idle-exits anyway).
            if (PlayerConfig.isCrossfadeEnabled()) {
                PlayerCrossfade.startWatcherForLoad();
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "crossfade: hooks failed: " + t);
        }
    }

    /** The widest overload by name, ZwyLib HookUtils.find_max_args_method's rule (source :694). */
    private static Method findMaxArgsMethod(Class<?> clazz, String name) {
        Method best = null;
        for (Method m : clazz.getDeclaredMethods()) {
            if (m.getName().equals(name)
                    && (best == null || m.getParameterTypes().length > best.getParameterTypes().length)) {
                best = m;
            }
        }
        return best;
    }

    /**
     * The normalizer's two hooks (Phase 77b), on the widest playMessage and setVolume overloads —
     * the crossfade's rule again. Each body gates on the switch and wraps everything: a hook
     * must never cost the host its own playback (source set_volume_before_hook :900-905,
     * play_message hooks :908-922).
     */
    private static void hookNormalizer() {
        try {
            Method playMessage = findMaxArgsMethod(MediaController.class, "playMessage");
            // The VideoPlayer class by name, the speed/prepare hooks' idiom (no import).
            Method setVolume = findMaxArgsMethod(
                    Class.forName("org.telegram.ui.Components.VideoPlayer"), "setVolume");
            if (playMessage == null || setVolume == null) {
                Log.w(LOG_TAG, "normalizer: hook targets not found");
                return;
            }
            unhooks.add(XposedBridge.hookMethod(playMessage, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    if (!PlayerConfig.isNormalizerEnabled()) {
                        return;
                    }
                    try {
                        Object message = param.args.length > 0 ? param.args[0] : null;
                        if (message instanceof MessageObject
                                && ((MessageObject) message).isMusic()) {
                            PlayerNormalizer.get().onTrack(message);
                        } else {
                            PlayerNormalizer.get().onOtherMedia();
                        }
                    } catch (Throwable t) {
                        Log.w(LOG_TAG, "normalizer: playMessage before failed: " + t);
                    }
                }

                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    if (!PlayerConfig.isNormalizerEnabled()) {
                        return;
                    }
                    try {
                        Object message = param.args.length > 0 ? param.args[0] : null;
                        if (message instanceof MessageObject
                                && ((MessageObject) message).isMusic()) {
                            PlayerNormalizer.get().onTrackStarted();
                        }
                    } catch (Throwable t) {
                        Log.w(LOG_TAG, "normalizer: playMessage after failed: " + t);
                    }
                }
            }));
            unhooks.add(XposedBridge.hookMethod(setVolume, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    if (!PlayerConfig.isNormalizerEnabled()) {
                        return;
                    }
                    try {
                        PlayerNormalizer.get().scaleVolumeArgs(param.thisObject, param.args);
                    } catch (Throwable t) {
                        Log.w(LOG_TAG, "normalizer: setVolume scale failed: " + t);
                    }
                }
            }));
        } catch (Throwable t) {
            Log.w(LOG_TAG, "normalizer: hooks failed: " + t);
        }
    }

    private static final LruCache<String, AudioInfo> freshAudioInfos = new LruCache<>(4);
    // AudioInfo's cover fields, resolved once. Both the 12.x jar and the 13.1.1 decompile
    // declare `protected Bitmap cover` / `protected Bitmap smallCover` on the class itself;
    // a host without them answers null and the poison-proofing skips.
    private static Field audioInfoCoverField;
    private static Field audioInfoSmallCoverField;
    private static boolean audioInfoFieldsResolved;
    // The info whose cover fields this session already replaced - a repeated proofing of the
    // same instance (every createNotification build re-enters the hook) would copy our copy
    // again for nothing. The fields are only ever written here, so identity is a sufficient
    // check; a stale WeakReference just costs one redundant proofing.
    private static WeakReference<AudioInfo> lastProofed;

    /**
     * Phase 111's host-side heal. 13.1.1's AudioInfoCache shares AudioInfo objects across
     * plays, and a cover recycled between plays is served back on every cache hit — the corpse
     * behind the reader's crash: the app's own MusicPlayerService puts the shared cover into
     * the media-notification metadata with a broken guard (`bitmap2 != null ||
     * !bitmap2.isRecycled()` — the first disjunct wins for a dead bitmap, MusicPlayerService$3
     * via jadx :705-710), and MediaMetadata's build then scales it and the framework throws
     * "cannot use a recycled source in createBitmap", killing the app. This hook sits at the
     * only choke point every consumer reads through: when get() hands back an AudioInfo whose
     * cover or small cover is dead, the result is replaced with a fresh extraction of the same
     * file — the same call the cache itself makes on a miss, on the caller's thread exactly
     * like the host's own miss path — so the notification, the app's own player and ours all
     * read a live bitmap and the poison never leaves the cache. The class exists only on
     * 13.1.1: Class.forName gates it and 12.x installs nothing (its per-play extraction never
     * shares, so there is nothing to heal). Replacements are cached per path, so a poisoned
     * track re-serves instantly instead of re-extracting on every revisit; the cache is
     * re-checked for death, because whatever recycles the host's covers can reach a
     * replacement too.
     */
    private static void hookAudioInfoCache() {
        try {
            Class<?> cacheClass = Class.forName("com.exteragram.messenger.player.AudioInfoCache");
            Method get = cacheClass.getDeclaredMethod("get", File.class);
            unhooks.add(XposedBridge.hookMethod(get, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    Object result = param.getResult();
                    if (!(result instanceof AudioInfo)
                            || param.args.length < 1 || !(param.args[0] instanceof File)) {
                        return;
                    }
                    AudioInfo info = (AudioInfo) result;
                    if (hasDeadCover(info)) {
                        File file = (File) param.args[0];
                        AudioInfo fresh = freshAudioInfo(file);
                        if (fresh != null) {
                            param.setResult(fresh);
                            info = fresh;
                            LyricsLog.info("art", "replaced a recycled cached AudioInfo for " + file.getName());
                        }
                    }
                    // Poison-proof whatever lands in MediaController. The app's notification
                    // STORES the cover bitmap inside its RemoteControlClient metadata map
                    // (MusicPlayerService, putBitmap(100, cover) on track change) and every
                    // later editMetadata(false).apply() - the delayed duration fixup, every
                    // play/pause/seek state update - rebuilds the metadata from that stored
                    // map, so a stored shared bitmap dies with the recycler and the framework
                    // throws on the next state update: the reader's back-one-song crash,
                    // MusicPlayerService$3, unreachable from the corpse swap above because the
                    // same-track replay path never calls get() at all. Our copies are invisible
                    // to every recycler, so the stored one never dies; a dead cover becomes
                    // null, which the service's own guard skips.
                    poisonProofCovers(info);
                }
            }));
            LyricsLog.debug("art", "AudioInfoCache guard installed");
        } catch (Throwable ignored) {
            // 12.x: no AudioInfoCache - nothing to hook, the shared-cache bug does not exist.
        }
        try {
            // The second line of defence, and the one that covers every bypass: the service's
            // own notification build reads MediaController.audioInfo directly at draw time, so
            // an AudioInfo that never went through get() (MediaController's fileLoaded path
            // up to 13.2.2 - 13.5.0 routes it through the cache's get() as well) would land
            // unproofed. Proofing the field right at the build's entry means the
            // bitmap the metadata stores is always ours. 12.x needs none of this - gated on
            // the same class above, whose cache is what creates the corpse class at all.
            if (Class.forName("com.exteragram.messenger.player.AudioInfoCache") != null) {
                Method createNotification = MusicPlayerService.class.getDeclaredMethod("createNotification", MessageObject.class, boolean.class);
                unhooks.add(XposedBridge.hookMethod(createNotification, new XC_MethodHook() {
                    @Override
                    public void beforeHookedMethod(MethodHookParam param) {
                        poisonProofCovers(MediaController.getInstance().getAudioInfo());
                    }
                }));
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "art: createNotification guard failed: " + t);
        }
    }

    /** §BH: the framework's metadata build is the last line against the corpse class. The
     *  239-241 guards leave one hole on 13.2.2's rapid skips: the service's metadata
     *  runnable reads an AudioInfo reference that bypassed the cache, and the audio
     *  pipeline recycles its shared cover mid-build — MediaMetadata's scaleBitmap throws
     *  and the process dies (the reader's "going through songs too fast crashed it", the
     *  crash buffer's IllegalArgumentException at createScaledBitmap, 21 ms after a
     *  proofing line). The guard sits on MediaSession.setMetadata — the single public
     *  choke every metadata update passes through, upstream of the throw, and stable
     *  across host reshuffles where the anonymous $3.run shape is not. A recycled
     *  album-art/picture bitmap swaps for a live 1×1 placeholder through the public copy
     *  constructor: the build survives, the notification flashes blank once, the next
     *  update re-carries the fresh proofed art. §BH (B1, 1.12.673): a LIVE art's owned copy is
     *  fitted once to the session's limit ({@link #ownedSessionArt}) and the build sheds the
     *  source's inherited limit (the note at the build) — the platform scales nothing per
     *  update, and the session carries the same art the host alone would give it. */
    private static Bitmap metadataPlaceholder;
    /** §BH: the art object the owned copy was made from, and the copy — the identity
     *  cache keeps a state update (play/pause/seek re-passing the SAME art object) at
     *  zero copy cost. setMetadata runs on the main thread only; no sync needed. */
    private static Bitmap lastSanitizedArt;
    private static Bitmap lastSanitizedCopy;
    private static int sessionArtLimit = -1;

    /**
     * §BH (B1): the edge MediaSession will hold the art to, in px — the DEVICE's own
     *  {@code config_mediaMetadataBitmapMaxSize} (320dp on AOSP; the session reads the same dimen
     *  in its constructor and rebuilds EVERY setMetadata with it, MediaSession.java:200-201,
     *  :499-502). 0 when the resource is not there: no fit.
     */
    private static int sessionArtLimitPx() {
        if (sessionArtLimit < 0) {
            try {
                android.content.res.Resources res = ApplicationLoader.applicationContext.getResources();
                int id = res.getIdentifier("config_mediaMetadataBitmapMaxSize", "dimen", "android");
                sessionArtLimit = id == 0 ? 0 : res.getDimensionPixelSize(id);
            } catch (Throwable t) {
                sessionArtLimit = 0;
            }
        }
        return sessionArtLimit;
    }

    /**
     * §BH (B1): the owned copy of the art, fitted ONCE to the session's limit. The platform
     *  scales a bitmap whose height OR width exceeds that limit on every setMetadata
     *  (MediaMetadata.Builder.build, MediaMetadata.java:963-975 — a 1000×1000 art is re-scaled
     *  to 880×880 on every play/pause/seek state update; the 667 session's 256 ms stall). The
     *  fit is the platform's own arithmetic, so the result is the bitmap it would have produced
     *  and its {@code > limit} check then finds nothing to do. The copy is made first and the
     *  fit scales the COPY — never the host's bitmap, which is the corpse class this guard
     *  exists for. A failed fit returns the copy unscaled: the platform scales it, as it did
     *  before this. A failed copy throws to the caller's placeholder path.
     */
    private static Bitmap ownedSessionArt(Bitmap art) {
        Bitmap owned = art.copy(Bitmap.Config.ARGB_8888, false);
        int limit = sessionArtLimitPx();
        if (limit > 0 && (owned.getWidth() > limit || owned.getHeight() > limit)) {
            try {
                float scale = Math.min((float) limit / owned.getWidth(),
                        (float) limit / owned.getHeight());
                int w = Math.max(1, Math.min(owned.getWidth(), (int) (owned.getWidth() * scale)));
                int h = Math.max(1, Math.min(owned.getHeight(), (int) (owned.getHeight() * scale)));
                Bitmap fitted = Bitmap.createScaledBitmap(owned, w, h, true);
                if (fitted != owned) {
                    owned.recycle();
                }
                owned = fitted;
            } catch (Throwable ignored) {
                // The copy stands unscaled.
            }
        }
        return owned;
    }
    // TEMP §BH probe (stripped at green): B1's metadata-art item (the 667 session's one stall
    // that is a platform cost we feed: MediaMetadata$Builder.scaleBitmap inside EVERY
    // MediaSession.setMetadata). API 33's source, android-13.0.0_r1: the session resolves
    // config_mediaMetadataBitmapMaxSize (320dp) in its constructor (MediaSession.java:200),
    // setMetadata ALWAYS rebuilds through Builder(metadata).setBitmapDimensionLimit(that)
    // (:499-501), and Builder.build scales a bitmap whose height OR width exceeds it with
    // createScaledBitmap(filter = true) (MediaMetadata.java:963-980). One line per call:
    // the art keys with WxH and the sanitizer's path, the metadata's own limit, the
    // session's, the call's whole cost and the sanitizer's share of it. The first six calls
    // of every art, then every eighth (the plugin's ring is 500 lines); an art change logs
    // the previous art's totals. The sanitizer must survive its probe: the reads run AFTER
    // the pass's swap has landed, inside the pass's own catch; inside the loop only field
    // writes and StringBuilder appends ride (nothing there can throw). The strip removes
    // every bhMd*/bhPath/bhArts/bhBuilt/bhCallS/bhLimit/bhSize/bhGetLimit/bhGetSize line, the
    // after-hook and the TEMP helper (bhMdSummary).
    private static long bhMdStart;
    private static long bhMdOwnMs;
    private static int bhMdCalls;
    private static int bhMdCacheHits;
    private static int bhMdKeys;
    private static long bhMdSpent;
    private static String bhMdArts;
    private static int bhMdOwnLimit;
    private static String bhMdBuilt;

    /** TEMP §BH probe: the previous art's totals, at the art change. */
    private static void bhMdSummary() {
        if (bhMdCalls > 0) {
            LyricsLog.debug("BH", "TEMP setMetadata art done: calls=" + bhMdCalls
                    + " cacheHits=" + bhMdCacheHits + " spent=" + bhMdSpent + " ms");
        }
        bhMdCalls = 0;
        bhMdCacheHits = 0;
        bhMdSpent = 0;
    }

    private static void hookMetadataSanitizer() {
        try {
            // The classes resolve through the HOST's classloader, and the hook body is
            // fully reflective: no compile-time MediaMetadata reference rides the dex.
            // The session class lives in android.media.session (the crash stack's own
            // name — android.media.MediaSession does not exist, which is what the first
            // two cuts got wrong); MediaMetadata is android.media.MediaMetadata. The key
            // literals mirror the framework's own constants (API 21 / API 29).
            ClassLoader cl = MediaController.class.getClassLoader();
            Class<?> sessionClass = cl.loadClass("android.media.session.MediaSession");
            Class<?> metadataClass = cl.loadClass("android.media.MediaMetadata");
            Class<?> builderClass = cl.loadClass("android.media.MediaMetadata$Builder");
            Method setMetadata = sessionClass.getDeclaredMethod("setMetadata", metadataClass);
            final Constructor<?> copyCtor = builderClass.getConstructor(metadataClass);
            final Method getBitmap = metadataClass.getMethod("getBitmap", String.class);
            final Method putBitmap = builderClass.getMethod("putBitmap", String.class, Bitmap.class);
            final Method build = builderClass.getMethod("build");
            // §BH (B1): the limit setter is API 31+. Below it there is no inherited limit to
            // shed (the pre-31 parcel constructor carries none), so unresolved is fine.
            Method setLimit = null;
            try {
                setLimit = builderClass.getMethod("setBitmapDimensionLimit", int.class);
            } catch (Throwable ignored) {
            }
            final Method limitSetter = setLimit;
            // TEMP §BH probe (stripped at green): the metadata's own limit (API 31+) and its
            // key count, reflective like the rest of this body - and each in its own catch,
            // so the probe can never keep the guard from installing.
            Method bhGetLimit = null;
            try {
                bhGetLimit = metadataClass.getMethod("getBitmapDimensionLimit");
            } catch (Throwable ignored) {
            }
            Method bhGetSize = null;
            try {
                bhGetSize = metadataClass.getMethod("size");
            } catch (Throwable ignored) {
            }
            final Method bhLimit = bhGetLimit;
            final Method bhSize = bhGetSize;
            unhooks.add(XposedBridge.hookMethod(setMetadata, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    try {
                        long bhCallS = android.os.SystemClock.elapsedRealtime();
                        bhMdStart = 0;
                        bhMdBuilt = "none";
                        // TEMP §BH probe (stripped at green): what this call carried.
                        StringBuilder bhArts = new StringBuilder();
                        Object md = param.args[0];
                        if (md == null || !md.getClass().getName()
                                .equals("android.media.MediaMetadata")) {
                            return;
                        }
                        // §BH r2: the 660 check raced the recycler — the art read alive at
                        // the entry and the framework's internal build scaled a corpse a
                        // moment later (the reader's second crash, same stack, the hook
                        // inside it). The pass now makes the bitmap the framework scales
                        // OURS: every art swaps for an owned copy (never recycled by the
                        // host), the dead one for the placeholder — the recycle becomes
                        // irrelevant. The identity cache keeps the repeated state updates
                        // (the same art object re-passed by play/pause/seek) copy-free.
                        String[] keys = {"android.media.metadata.ALBUM_ART",
                                "android.media.metadata.PICTURE"};
                        Object builder = null;
                        // TEMP §BH probe (stripped at green): bhPath marks the sanitizer's path
                        // per key; the bhMd* counters ride the branches.
                        for (String key : keys) {
                            Bitmap art = (Bitmap) getBitmap.invoke(md, key);
                            if (art == null) {
                                continue;
                            }
                            Bitmap replacement;
                            String bhPath = "copy";
                            if (art.isRecycled()) {
                                if (metadataPlaceholder == null) {
                                    metadataPlaceholder = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
                                }
                                replacement = metadataPlaceholder;
                                bhPath = "placeholder";
                                LyricsLog.info("notification", "a recycled metadata bitmap dropped (" + key + ")");
                            } else if (art == lastSanitizedArt) {
                                replacement = lastSanitizedCopy;
                                bhPath = "cache";
                                bhMdCacheHits++;
                            } else {
                                bhMdSummary();
                                try {
                                    // §BH (B1): the owned copy, fitted once to the session's limit.
                                    replacement = ownedSessionArt(art);
                                } catch (Throwable t) {
                                    // The copy raced the recycle — the placeholder stands in.
                                    if (metadataPlaceholder == null) {
                                        metadataPlaceholder = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
                                    }
                                    replacement = metadataPlaceholder;
                                    bhPath = "copy-placeholder";
                                }
                                lastSanitizedArt = art;
                                lastSanitizedCopy = replacement;
                                LyricsLog.info("notification", "the metadata art copied (owned)");
                            }
                            if (builder == null) {
                                builder = copyCtor.newInstance(md);
                            }
                            putBitmap.invoke(builder, key, replacement);
                            // TEMP §BH probe (stripped at green): the key, the WxH, the path.
                            bhArts.append(' ').append(key.substring(key.lastIndexOf('.') + 1))
                                    .append(' ').append(replacement.getWidth()).append('x')
                                    .append(replacement.getHeight()).append(' ').append(bhPath);
                        }
                        if (builder != null) {
                            if (limitSetter != null) {
                                // §BH (B1): the build's limit is shed EXPLICITLY. The copy
                                // constructor inherits the source's, and the host publishes
                                // through the legacy android.support.v4 MediaMetadataCompat, whose
                                // getMediaMetadata() is a Parcel round trip — the framework's
                                // parcel constructor reads a limit int that parcel never carries
                                // and clamps it to 1 (MediaMetadata.java:431). Inherited, that
                                // limit scaled OUR owned art to 1×1 right here in this build
                                // (the reader's session art, found by the 671 probe: ownLimit=1
                                // on every call), and the session handed a single pixel to the
                                // notification, the lock screen and every controller.
                                limitSetter.invoke(builder, Integer.MAX_VALUE);
                            }
                            param.args[0] = build.invoke(builder);
                            // TEMP §BH probe (stripped at green): the built metadata's own art —
                            // the swap's result, which the line's arts= (the replacement before
                            // the build) does not show. Its own catch: a probe fault cannot
                            // touch the swap that has just landed.
                            try {
                                StringBuilder bhBuilt = new StringBuilder();
                                for (String key : keys) {
                                    Bitmap built = (Bitmap) getBitmap.invoke(param.args[0], key);
                                    if (built != null) {
                                        bhBuilt.append(' ').append(built.getWidth()).append('x')
                                                .append(built.getHeight());
                                    }
                                }
                                bhMdBuilt = bhBuilt.length() == 0 ? "none" : bhBuilt.toString().trim();
                            } catch (Throwable ignored) {
                                bhMdBuilt = "?";
                            }
                        }
                        // TEMP §BH probe (stripped at green): the call's inputs, read AFTER the
                        // swap has landed - a probe fault cannot touch the pass. The after-hook
                        // completes the line with the call's whole cost.
                        bhMdArts = bhArts.length() == 0 ? "none" : bhArts.toString().trim();
                        bhMdOwnLimit = bhLimit == null || android.os.Build.VERSION.SDK_INT < 31
                                ? -1 : (Integer) bhLimit.invoke(md);
                        bhMdKeys = bhSize == null ? -1 : (Integer) bhSize.invoke(param.args[0]);
                        bhMdOwnMs = android.os.SystemClock.elapsedRealtime() - bhCallS;
                        bhMdStart = bhCallS;
                        bhMdCalls++;
                    } catch (Throwable t) {
                        // A sanitizer must never become the crash it guards against.
                        Log.w(LOG_TAG, "notification: the sanitizer pass failed: " + t);
                    }
                }

                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    // TEMP §BH probe (stripped at green): the call's whole cost - the sanitizer's
                    // pass, the framework's own rebuild (the scale) and the binder. The first
                    // six calls of an art, then every eighth.
                    if (bhMdStart == 0) {
                        return;
                    }
                    long bhTook = android.os.SystemClock.elapsedRealtime() - bhMdStart;
                    bhMdSpent += bhTook;
                    if (bhMdCalls > 6 && bhMdCalls % 8 != 0) {
                        return;
                    }
                    LyricsLog.debug("BH", "TEMP setMetadata #" + bhMdCalls
                            + " session=" + System.identityHashCode(param.thisObject)
                            + " keys=" + bhMdKeys + " arts=" + bhMdArts
                            + " built=" + bhMdBuilt
                            + " ownLimit=" + bhMdOwnLimit + " sessionLimit=" + sessionArtLimitPx()
                            + " ours=" + bhMdOwnMs + " took=" + bhTook + " ms");
                }
            }));
            LyricsLog.info("notification", "the metadata sanitizer installed");
        } catch (Throwable t) {
            Log.w(LOG_TAG, "notification: the metadata sanitizer failed: " + t);
        }
    }

    /** Either cover dead means the whole AudioInfo is poisoned - both feed host surfaces. */
    private static boolean hasDeadCover(AudioInfo info) {
        Bitmap cover = info.getCover();
        Bitmap small = info.getSmallCover();
        return (cover != null && cover.isRecycled()) || (small != null && small.isRecycled());
    }

    /**
     * The replacement for a poisoned cache entry: a fresh extraction of the same file, kept
     * per path so repeat visits cost nothing. A fresh instance whose covers are themselves
     * dead (or absent, or the extraction failed) answers null and the caller leaves the
     * corpse - the poison-proofing below nulls its dead covers, so leaving it is safe.
     */
    private static AudioInfo freshAudioInfo(File file) {
        String path = file.getAbsolutePath();
        AudioInfo cached = freshAudioInfos.get(path);
        if (cached != null && !hasDeadCover(cached)) {
            return cached;
        }
        try {
            AudioInfo fresh = AudioInfo.getAudioInfo(file);
            if (fresh != null && (fresh.getCover() != null || fresh.getSmallCover() != null)
                    && !hasDeadCover(fresh)) {
                freshAudioInfos.put(path, fresh);
                return fresh;
            }
        } catch (Throwable ignored) {
            // A failed extraction leaves the corpse; the poison-proofing defuses it.
        }
        return null;
    }

    private static boolean resolveAudioInfoFields() {
        if (audioInfoFieldsResolved) {
            return audioInfoCoverField != null;
        }
        audioInfoFieldsResolved = true;
        try {
            audioInfoCoverField = AudioInfo.class.getDeclaredField("cover");
            audioInfoCoverField.setAccessible(true);
            audioInfoSmallCoverField = AudioInfo.class.getDeclaredField("smallCover");
            audioInfoSmallCoverField.setAccessible(true);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "art: AudioInfo cover fields not found: " + t);
            audioInfoCoverField = null;
            audioInfoSmallCoverField = null;
        }
        return audioInfoCoverField != null;
    }

    /**
     * Replaces the info's cover bitmaps with copies we own, so the stored and captured
     * references downstream (the notification's metadata map, the app's own receivers) can
     * never be holding a bitmap the recycler kills. A dead cover becomes null - the
     * service's own null guard skips it. The copies ride PlayerArt's cap and OOM fallback;
     * a failed copy leaves the original in place, today's exposure rather than a lost cover.
     */
    private static void poisonProofCovers(AudioInfo info) {
        if (info == null || !resolveAudioInfoFields()) {
            return;
        }
        if (lastProofed != null && lastProofed.get() == info) {
            return;
        }
        lastProofed = new WeakReference<>(info);
        swapToOwned(info, audioInfoCoverField);
        swapToOwned(info, audioInfoSmallCoverField);
    }

    private static void swapToOwned(AudioInfo info, Field field) {
        try {
            Bitmap bitmap = (Bitmap) field.get(info);
            if (bitmap == null) {
                return;
            }
            if (bitmap.isRecycled()) {
                // A corpse in the field itself: null it so nothing downstream (the metadata
                // put, the app's receivers) can capture it. The service's own null guard
                // skips the put; our surfaces ride the Phase 111 guards.
                LyricsLog.warn("art", "dead cover nulled before use");
                field.set(info, null);
                return;
            }
            Bitmap owned = PlayerArt.ownedCopy(bitmap);
            if (owned != null) {
                // The lines that make the next repro decisive: if a crash still follows a
                // "poison-proofed" line for the same track, the recycler reaches our own
                // copies and the hunt moves to it with a named timeline.
                LyricsLog.info("art", "cover poison-proofed " + owned.getWidth() + "x" + owned.getHeight());
                field.set(info, owned);
            } else {
                LyricsLog.warn("art", "cover copy failed, shared bitmap stays");
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Phase 160: the host's player factory is the one entry point the takeover never
     * intercepted. The music notification's content intent is a LaunchActivity launch with
     * action {@code com.tmessages.openplayer} (MusicPlayerService builds it at :462-484), and
     * LaunchActivity.handleIntent answers it with PlayerLauncher.create(...).showDialog(...)
     * - the host's own MusicPlayerSheet (new player style) or AudioPlayerAlert. The existing
     * interception pair (hookPlayerAlert's showDialog + AudioPlayerAlert.show hooks) only
     * recognises AudioPlayerAlert instances, so the M3 sheet walked straight through - the
     * notification opened the host's player. ChatActivity (:95402) and ProfileActivity
     * (:6208, :24139) call the same factory, so this one hook takes them over too.
     *
     * <p>13.1.1-only and reflection-gated (the frozen 12 jar carries no
     * {@code com/exteragram/messenger/player/} classes at all, so a direct reference would
     * fail the compat pass); on 12.x the notification keeps the host's old player, which is
     * its pre-plugin behaviour. The swap reuses {@link CrescendoPlayer#create} verbatim -
     * music hands back a fresh PlayerSheet (the existing instance dismissed first), anything
     * else falls through untouched.
     */
    private static void hookPlayerLauncher() {
        Class<?> launcherClass;
        try {
            launcherClass = Class.forName("com.exteragram.messenger.player.PlayerLauncher");
        } catch (Throwable ignored) {
            // 12.x: no PlayerLauncher - the host's classic player stays for every entry.
            return;
        }
        try {
            Method create = launcherClass.getDeclaredMethod("create", Context.class, Theme.ResourcesProvider.class);
            unhooks.add(XposedBridge.hookMethod(create, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (allowClassicPlayer || checkRetired()) {
                            return;
                        }
                        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                        if (mo == null || !mo.isMusic()) {
                            return;
                        }
                        Context context = (Context) param.args[0];
                        Theme.ResourcesProvider provider = (Theme.ResourcesProvider) param.args[1];
                        param.setResult(CrescendoPlayer.create(context, provider));
                        LyricsLog.info("hook", "PlayerLauncher.create intercepted");
                    } catch (Throwable ignored) {
                    }
                }
            }));
            LyricsLog.debug("hook", "PlayerLauncher.create guard installed");
        } catch (Throwable t) {
            Log.w(LOG_TAG, "hook: PlayerLauncher.create not found: " + t);
        }
    }

    private static void hookFragmentContextView() {
        // Phase 114: the hook side of the app's own mini integration. On 13.1.1 the host plays
        // every call below through its `miniPlayer` field; with our stand-down guard keeping
        // that field null, the host runs classic and these hooks make the same calls on OUR
        // MiniPlayerUiHelper - checkPlayer's bind, dispatchDraw's swipe layer + ring,
        // onMeasure's shrink, the touch pair's gesture, updateColors' theme push, and
        // getStyleHeight's 48.
        try {
            Method checkPlayerMethod = fcvCheckPlayerMethod();
            if (checkPlayerMethod != null) {
                unhooks.add(XposedBridge.hookMethod(checkPlayerMethod, new XC_MethodHook() {
                    @Override
                    public void beforeHookedMethod(MethodHookParam param) {
                        // Phase 130: the retire gate - a newer generation's claim stops this
                        // one here, before any swipe upgrade or visible stash.
                        if (checkRetired()) {
                            return;
                        }
                        // The swipe-closing upgrade (FCV:2076-2078) and the pre-body visible read
                        // the app passes into bind's animated flag - both only when our helper owns
                        // this bar, so every other FCV pays one list walk.
                        FragmentContextView fcv = (FragmentContextView) param.thisObject;
                        MiniPlayerUiHelper helper = helperFor(fcv);
                        if (helper == null) {
                            return;
                        }
                        if (Boolean.FALSE.equals(param.args[0]) && helper.isSwipeClosing()) {
                            param.args[0] = Boolean.TRUE;
                        }
                        checkPlayerWasVisible.set(Boolean.valueOf(fcvVisible(fcv)));
                    }

                    @Override
                    public void afterHookedMethod(MethodHookParam param) {
                        Boolean wasVisible = checkPlayerWasVisible.get();
                        checkPlayerWasVisible.remove();
                        // Phase 130: the gate runs AFTER the ThreadLocal cleanup - a
                        // before-hook that stashed the visible must never leave it set.
                        if (checkRetired()) {
                            return;
                        }
                        FragmentContextView fcv = (FragmentContextView) param.thisObject;
                        recordFcv(fcv);
                        // The attach/deactivate decision runs first: the host's own style block has
                        // just executed inside checkPlayer (on 13.1.1 with newPlayerStyle its
                        // helper attached there, and the stand-down guard keeps ours out).
                        ensureMiniPlayer(fcv);
                        MiniPlayerUiHelper helper = helperFor(fcv);
                        if (helper == null || !helper.isActive()) {
                            return;
                        }
                        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                        if (mo == null) {
                            return;
                        }
                        // The app's bind at FCV:2294-2297: every checkPlayer ends in one, animated
                        // only when the bar was already visible and the call is not immediate.
                        helper.bind(mo, !Boolean.TRUE.equals(param.args[0]) && Boolean.TRUE.equals(wasVisible));
                    }
                }));
            }
        } catch (Throwable t) {

        }

        try {
            Method getStyleHeight = FragmentContextView.class.getDeclaredMethod("getStyleHeight");
            unhooks.add(XposedBridge.hookMethod(getStyleHeight, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    FragmentContextView fcv = (FragmentContextView) param.thisObject;
                    MiniPlayerUiHelper helper = helperFor(fcv);
                    // The app's own answer (FCV:1842-1844): 48 while the helper is on, the
                    // classic 36 otherwise. A deactivated helper must not pin the height.
                    if (helper != null && helper.isActive()) {
                        param.setResult(48);
                    }
                }
            }));
        } catch (Throwable ignored) {
        }

        try {
            Method onMeasure = FragmentContextView.class.getDeclaredMethod("onMeasure", int.class, int.class);
            unhooks.add(XposedBridge.hookMethod(onMeasure, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    FragmentContextView fcv = (FragmentContextView) param.thisObject;
                    MiniPlayerUiHelper helper = helperFor(fcv);
                    if (helper == null) {
                        return;
                    }
                    int shrink = helper.getSwipeShrink();
                    if (shrink > 0) {
                        // The app's onMeasure (FCV:1720-1722) re-measures the bar shorter while
                        // the swipe shrink is live; setMeasuredDimension is protected, so the
                        // call goes through reflection, resolved once.
                        try {
                            Method method = setMeasuredDimensionMethod;
                            if (method == null) {
                                method = View.class.getDeclaredMethod("setMeasuredDimension", int.class, int.class);
                                method.setAccessible(true);
                                setMeasuredDimensionMethod = method;
                            }
                            method.invoke(fcv, fcv.getMeasuredWidth(), Math.max(0, fcv.getMeasuredHeight() - shrink));
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }));
        } catch (Throwable ignored) {
        }


        // Phase 130: the style Field is resolved once and shared by the dispatchDraw trick
        // and the updateStyle mirror below (it was a hook-local).
        Field styleField = currentStyleField();
        if (styleField != null) {
            try {
                Method dispatchDraw = FragmentContextView.class.getDeclaredMethod("dispatchDraw", android.graphics.Canvas.class);
                unhooks.add(XposedBridge.hookMethod(dispatchDraw, new XC_MethodHook() {
                    @Override
                    public void beforeHookedMethod(MethodHookParam param) {
                        // Phase 130: the per-frame retire gate - one string compare, and the
                        // -1 trick below must never run for a dead generation.
                        if (checkRetired()) {
                            return;
                        }
                        try {
                            FragmentContextView fcv = (FragmentContextView) param.thisObject;
                            MiniPlayerUiHelper helper = helperFor(fcv);
                            // The restyled bar draws itself: the -1 trick (the Phase 29 lesson - it
                            // suppresses the host's own per-style drawing inside dispatchDraw, the
                            // classic progress line the ring replaces) is re-gated to the helper,
                            // because the classic bar must keep drawing its own when none is.
                            if (helper == null || !helper.isActive()) {
                                return;
                            }
                            int style = styleField.getInt(fcv);
                            if (style == 0) {
                                fcvPrevStyle.set(style);
                                styleField.setInt(fcv, -1);
                                // The app's shape at FCV:3313-3319: the save-layer opens before the
                                // children draw, the ring draws after them, inside it.
                                dispatchSwipeSave = helper.beginSwipeDraw((android.graphics.Canvas) param.args[0]);
                            }
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    public void afterHookedMethod(MethodHookParam param) {
                        try {
                            // No retire gate here: the -1 restore below must run for any
                            // trick a before-hook opened, retired or not.
                            Integer prev = fcvPrevStyle.get();
                            if (prev != null) {
                                fcvPrevStyle.remove();
                                FragmentContextView fcv = (FragmentContextView) param.thisObject;
                                styleField.setInt(fcv, prev);
                            }
                            // The app draws the ring whenever the helper exists (FCV:3317-3321) -
                            // the save layer is only the swipe's alpha wrapper and is usually
                            // closed (beginSwipeDraw answers -1 with no shrink), so the draw is
                            // NOT gated on it. The first cut gated both and the ring never drew.
                            boolean saved = dispatchSwipeSave >= 0;
                            int save = dispatchSwipeSave;
                            dispatchSwipeSave = -1;
                            FragmentContextView fcv = (FragmentContextView) param.thisObject;
                            MiniPlayerUiHelper helper = helperFor(fcv);
                            if (helper != null && helper.isActive()) {
                                helper.drawProgress((android.graphics.Canvas) param.args[0], MediaController.getInstance().getPlayingMessageObject());
                            }
                            if (saved) {
                                ((android.graphics.Canvas) param.args[0]).restoreToCount(save);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }));
            } catch (Throwable ignored) {
            }

            // Phase 130B: the bar click's last wire. The FCV's style-0 click runs
        // handlePlayerTouch(false) -> PlayerLauncher.create(...).show() - the app's own M3
        // player, which pre-takeover was legitimately theirs. With our helper owning the
        // bar, a click opens our PlayerSheet instead; the long-press (z=true) keeps the
        // app's scroll-to-message. The host's or classic bar keeps the app's path.
        try {
            Method handlePlayerTouch = FragmentContextView.class.getDeclaredMethod("handlePlayerTouch", boolean.class);
            unhooks.add(XposedBridge.hookMethod(handlePlayerTouch, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (checkRetired()) {
                            return;
                        }
                        if (!Boolean.FALSE.equals(param.args[0])) {
                            return;
                        }
                        FragmentContextView fcv = (FragmentContextView) param.thisObject;
                        MiniPlayerUiHelper helper = helperFor(fcv);
                        if (helper == null || !helper.isActive()) {
                            return;
                        }
                        BaseFragment fragment = getFragment(fcv);
                        MessageObject mo = MediaController.getInstance().getPlayingMessageObject();
                        if (fragment == null || mo == null || !mo.isMusic()) {
                            return;
                        }
                        param.setResult(Boolean.FALSE);
                        CrescendoPlayer.open(fragment, null);
                    } catch (Throwable ignored) {
                    }
                }
            }));
        } catch (Throwable ignored) {
        }

        // Phase 130: the excursion mirror. The host's updateStyle re-styles the classic
            // children itself and notifies only its own miniPlayer field (FCV:1608-1613) -
            // null by our stand-down - so every 0 -> X -> 0 excursion (story bar, call,
            // live-location bar, import) used to leave the classic bar sitting under ours
            // forever. This hook makes the exact call the host makes on its own helper: the
            // excursion parks our layer restore-free (the style branch just styled the
            // classic children; a play/close force would put the play button back over the
            // call panel), the return re-applies it. updateStyle is called on every
            // checkPlayer pass - its body early-returns on an unchanged style, but this hook
            // still fires - so helper.lastHostStyle is the load-bearing guard: without it
            // the re-apply's setLayoutParams churn becomes a layout storm under playback.
            try {
                Method updateStyleMethod = FragmentContextView.class.getDeclaredMethod("updateStyle", int.class, boolean.class);
                unhooks.add(XposedBridge.hookMethod(updateStyleMethod, new XC_MethodHook() {
                    @Override
                    public void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (checkRetired()) {
                                return;
                            }
                            FragmentContextView fcv = (FragmentContextView) param.thisObject;
                            MiniPlayerUiHelper helper = helperFor(fcv);
                            // Phase 130B: a real style transition is the one moment the host
                            // re-attaches its own new-player-style mini (its attach rides
                            // updateStyle(0)'s body) - the decision re-runs here so ours
                            // takes the bar back in the same frame. Gated on having a stake
                            // (our helper, or the player style) so a bare style-4 call bar
                            // never gains an attach from this hook.
                            int style = styleField.getInt(fcv);
                            if (style == 0 || helper != null) {
                                ensureMiniPlayer(fcv);
                                helper = helperFor(fcv);
                            }
                            if (helper == null) {
                                // The host-helper case stays untouched: with newPlayerStyle
                                // on and our mini not wanted, its own mini shows.
                                return;
                            }
                            if (style == helper.lastHostStyle) {
                                return;
                            }
                            helper.lastHostStyle = style;
                            applyMiniStyle(helper, fcv, style == 0, false);
                        } catch (Throwable ignored) {
                        }
                    }
                }));
            } catch (Throwable ignored) {
            }
        }

        // The swipe gesture rides the 13.1.1 host's own onInterceptTouchEvent/onTouchEvent
        // overrides; 12.x's FCV overrides neither (javap), so the lookups fail there and the
        // gesture is the port's one 13.1.1-only behaviour - everything else is both versions.
        try {
            Method onIntercept = FragmentContextView.class.getDeclaredMethod("onInterceptTouchEvent", MotionEvent.class);
            unhooks.add(XposedBridge.hookMethod(onIntercept, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    FragmentContextView fcv = (FragmentContextView) param.thisObject;
                    MiniPlayerUiHelper helper = helperFor(fcv);
                    if (helper == null || !helper.isActive()) {
                        return;
                    }
                    if (helper.onInterceptSwipe((MotionEvent) param.args[0])) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            }));
        } catch (Throwable ignored) {
        }

        try {
            Method onTouch = FragmentContextView.class.getDeclaredMethod("onTouchEvent", MotionEvent.class);
            unhooks.add(XposedBridge.hookMethod(onTouch, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    FragmentContextView fcv = (FragmentContextView) param.thisObject;
                    MiniPlayerUiHelper helper = helperFor(fcv);
                    if (helper == null || !helper.isActive()) {
                        return;
                    }
                    MotionEvent event = (MotionEvent) param.args[0];
                    boolean consumed = helper.onSwipeTouchEvent(event, cancelEvent -> {
                        // The app's predicate calls super.onTouchEvent(cancel) - through the
                        // original implementation, which re-runs nothing of ours (the host's
                        // own miniPlayer is null) and hands the cancel to the classic path.
                        try {
                            XposedBridge.invokeOriginalMethod(param.method, param.thisObject, new Object[]{cancelEvent});
                        } catch (Throwable ignored) {
                        }
                        return false;
                    });
                    if (consumed) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            }));
        } catch (Throwable ignored) {
        }

        try {
            Method updateColors = FragmentContextView.class.getDeclaredMethod("updateColors");
            unhooks.add(XposedBridge.hookMethod(updateColors, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    // The host pushes theme changes into its own helper here (FCV:1245-1247);
                    // ours rides the same push. Phase 154: the same call is the host's stomp
                    // moment - its ELSE branch (our helper can never occupy the typed
                    // miniPlayer field) re-tints the speed icon from the raw theme pair and
                    // stamps its selector over the speed button, at the control's appearance
                    // moment (the long-track bind branch -> updatePlaybackButton ->
                    // updateColors) and on every speed press - so the speed re-assert rides
                    // beside updateColors, deliberately OUTSIDE its F10 no-op gate (the gate's
                    // fingerprint cannot carry the speed or the host's stamp).
                    FragmentContextView fcv = (FragmentContextView) param.thisObject;
                    MiniPlayerUiHelper helper = helperFor(fcv);
                    if (helper != null && helper.isActive()) {
                        helper.updateColors();
                        helper.reassertSpeedButton();
                    }
                }
            }));
        } catch (Throwable ignored) {
        }
    }

    private static void hookNavigationLayout() {

        try {
            for (Method m : ActionBarLayout.class.getDeclaredMethods()) {
                String name = m.getName();
                if ("presentFragment".equals(name) || "closeLastFragment".equals(name) || "showLastFragment".equals(name) || "rebuildAllFragmentViews".equals(name)) {
                    try {
                        unhooks.add(XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            public void afterHookedMethod(MethodHookParam param) {
                                ensureMiniPlayerAttached();
                                AndroidUtilities.runOnUIThread(PlayerHook::ensureMiniPlayerAttached, 150);
                            }
                        }));
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Class<?> mainTabsClass = Class.forName("org.telegram.ui.MainTabsActivity");
            Method createView = mainTabsClass.getDeclaredMethod("createView", Context.class);
            unhooks.add(XposedBridge.hookMethod(createView, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    // Phase 114: the fresh fragment view's FCV joins the sweep immediately, so
                    // a paused track's bar exists before the first playback notification.
                    View root = (View) param.getResult();
                    if (root instanceof ViewGroup) {
                        FragmentContextView fcv = findFragmentContextView((ViewGroup) root);
                        if (fcv != null) {
                            recordFcv(fcv);
                            ensureMiniPlayer(fcv);
                        }
                    }
                }
            }));
        } catch (Throwable ignored) {
        }

        try {
            Method createView = DialogsActivity.class.getDeclaredMethod("createView", Context.class);
            unhooks.add(XposedBridge.hookMethod(createView, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    BaseFragment fragment = (BaseFragment) param.thisObject;
                    Bundle args = fragment.getArguments();
                    if (args != null && args.getBoolean("hasMainTabs", false)) {
                        return;
                    }
                    View root = (View) param.getResult();
                    if (root instanceof ViewGroup) {
                        FragmentContextView fcv = findFragmentContextView((ViewGroup) root);
                        if (fcv != null) {
                            recordFcv(fcv);
                            ensureMiniPlayer(fcv);
                        }
                    }
                }
            }));
        } catch (Throwable ignored) {
        }

        try {
            Method m = LaunchActivity.class.getDeclaredMethod("onResume");
            unhooks.add(XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    // Phase 130: the decor source for the handover sweep, and the belt that
                    // re-runs one which fired while the app was backgrounded (no resolvable
                    // activity then) on the next foreground resume.
                    if (param.thisObject instanceof LaunchActivity) {
                        lastLaunchActivity = new WeakReference<>((LaunchActivity) param.thisObject);
                    }
                    if (handoverPending) {
                        AndroidUtilities.runOnUIThread(PlayerHook::handoverSweep);
                    }
                    ensureMiniPlayerAttached();
                }
            }));
        } catch (Throwable ignored) {
        }

        try {
            Method m = LaunchActivity.class.getDeclaredMethod("onPause");
            unhooks.add(XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    activityPausing = true;
                }

                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    activityPausing = false;
                }
            }));
        } catch (Throwable ignored) {
        }
    }
}
