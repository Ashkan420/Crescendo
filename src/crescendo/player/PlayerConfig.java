package crescendo.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Build;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;

import java.io.File;

public final class PlayerConfig {

    private static final String PREFS_NAME = "crescendo_prefs";

    public static final String COLOR_COVER = "cover";
    public static final String COLOR_THEME = "theme";

    public static final int ANIM_MORPH = 0;
    public static final int ANIM_SLIDE = 1;

    /**
     * The progress bar's two looks (Phase 69): the wavy line the plugin grew, and the app's own
     * glass capsule from TimelineRow. The Effects group's "Wavy progress" switch governs the
     * wave only; the glass draw never reads it, so nothing else has to gate on the style.
     * Walk r2 reordered the stops to the buttons row's shape — Wavy holds the MD3 position
     * (the reader: "md3 for the progress would be wavy"), then the engine stops, the
     * hand-drawn capsule last as "Legacy" (the label; the constant keeps its name).
     * A one-time migration remapped the stored values (Python side, push-then-save).
     */
    public static final int PROGRESS_WAVY = 0;
    /** The bar's liquid glass stop (walk r14): the buttons' refraction engine on the capsule. */
    public static final int PROGRESS_LIQUID = 1;
    /** The bar's frosted stop: the blur + tint without the shader. */
    public static final int PROGRESS_FROSTED = 2;
    public static final int PROGRESS_GLASS = 3;
    /** The rim override (walk r19): follow extera's own glass-edge setting, or pin one. */
    public static final int EDGES_FOLLOW = 0;
    public static final int EDGES_OFF = 1;
    public static final int EDGES_SOLID = 2;
    public static final int EDGES_GLARE = 3;

    /**
     * The portrait buttons' glass style (Phase 121; walk r2 put MD3 first so both style
     * rows read the same): 0 MD3 — the flat Phase 104 look; 1 Liquid glass — the app's AGSL
     * refraction over the blurred backdrop; 2 Frosted glass — the blurred backdrop under
     * the tint, no refraction. The stored stop is the reader's choice; the effective answer
     * demotes one rung per failed gate (see {@link #effectiveGlassStyle()}) and never
     * rewrites it. The walk-r2 reorder remapped the stored values once (Python side).
     */
    public static final int GLASS_MD3 = 0;
    public static final int GLASS_LIQUID = 1;
    public static final int GLASS_FROSTED = 2;

    /**
     * What the sheet's background is (Phase 132): 0 Fluid — the kawarp warp, today's look and
     * the default; 1 MD3 — the 13.1.1 app's flat cover-derived tone (the background role, tone
     * 10 dark / 98 light, which the Phase 110 ColorTones port already computes); 2 Amoled —
     * pure black whatever the theme, with the palette forced to its dark side so the text
     * reads (the walk r1 call). The codes match the slide row's indexes. A System stop shipped
     * in the first cut and died at the walk's r1: the sheet's own surface is palette-themed
     * (the Phase 110 overrides put the cover tone into the theme keys), so it drew exactly
     * what MD3 draws — the Python migration maps it onto MD3. The rhythm blobs are a recorded
     * future stop.
     */
    public static final int BACKGROUND_STYLE_FLUID = 0;
    public static final int BACKGROUND_STYLE_MD3 = 1;
    public static final int BACKGROUND_STYLE_AMOLED = 2;

    /**
     * The Use Apple font slider's three stops (Phase 99): 0 Off — the phone's own family
     * everywhere, the old switch-off —; 1 Full — the shipped faces on the whole page's text;
     * 2 Lyrics only — the shipped faces on the lyrics alone. The reader collapsed the first
     * cut's switch+scope pair into this one value (2026-11-01).
     */
    public static final int FONT_MODE_OFF = 0;
    public static final int FONT_MODE_FULL = 1;
    public static final int FONT_MODE_LYRICS = 2;

    /**
     * The portrait stage's three modes (Phase 107): 0 the cover, 1 the lyrics panel, 2 the
     * queue panel. The last mode survives closing the sheet the way the app's own
     * {@code playerMode} does (ExteraConfig) — a user toggle writes it, the open reads it.
     */
    public static final int STAGE_COVER = 0;
    public static final int STAGE_LYRICS = 1;
    public static final int STAGE_QUEUE = 2;

    private static int stageMode = STAGE_COVER;

    private static boolean miniPlayerDialogs = true;
    // Phase 118: the colored mini's four sections. All four ship on (the reader's call at
    // the walk's close); the stored values decide from the first settings write on.
    private static boolean miniColorBackground = true;
    private static boolean miniColorControls = true;
    private static boolean miniColorArtist = true;
    private static boolean miniColorTrack = true;
    private static boolean miniPlayerTop = false;
    private static String colorSource = COLOR_COVER;
    /**
     * The progress bar's look (Phase 69, walk r14): {@link #PROGRESS_WAVY}, the hand-drawn
     * {@link #PROGRESS_GLASS} capsule, or the engine stops {@link #PROGRESS_LIQUID}/
     * {@link #PROGRESS_FROSTED} — the buttons' glass engine on the bar's capsule. What draws
     * is {@link #effectiveProgressStyle()}. Phase 151: the fresh-install default is
     * {@link #PROGRESS_LIQUID} (the reader's release call, 2026-11-19); updating installs
     * keep their stored stop.
     */
    private static int progressStyle = PROGRESS_LIQUID;
    /**
     * The buttons' glass style stop (Phase 121), as stored. The first-run default was MD3 —
     * the reader's call with the tint switch (walk r10): the flat look opens untouched, and
     * glass is a choice. The Python migration seeds the same answer once; a stored value is
     * never rewritten by either side. Phase 151: the fresh-install default flips to
     * {@link #GLASS_LIQUID} (the reader's release call, 2026-11-19); updating installs keep
     * their stored stop.
     */
    private static int glassStyle = GLASS_LIQUID;
    /**
     * The glass tint switch (walk r10): off hands Liquid and Frosted plain glass — the
     * shader's foreground at alpha 0, no Frosted overlay. MD3 never reads it: the flat look
     * IS its tint, and the settings row locks on there.
     */
    private static boolean glassTintEnabled = true;
    /**
     * The bar's loaded-amount fill (walk r16): the lighter fill from the playhead to the
     * buffered edge, on every progress style — wavy's buffer zone and the glass family's
     * white creep alike. Off leaves the bare bar.
     */
    private static boolean barLoadedFill = true;
    /**
     * The bar's tint toggle (Phase 146): the glass tint split into two show/hide switches.
     * ON is the old tinted bar — the tonal wash at the full multiplier and the accent played
     * fill; OFF is the monochrome bar (plain capsule, the fill in the icon role). The row
     * shows only on the engine stops, and the migration seeds it once from the buttons'
     * tint state so an updating install keeps the look it had.
     */
    private static boolean barTintEnabled = true;
    /**
     * The rim override (walk r19): Follow reads extera's own glass-edge setting (the
     * pre-r19 behaviour), the other three pin the rim regardless of it. Read at draw.
     */
    private static int glassEdges = EDGES_FOLLOW;
    private static volatile int animStyle = ANIM_MORPH;
    private static boolean pitchEnabled = true;
    // Phase 77a: the crossfade's switch and its durations/curve. The durations are stored as
    // raw seconds and mapped to their stop at read (the source's get_duration_index), so a
    // settings change needs no invalidation beyond the switch itself. Phase 151: the
    // fresh-install default is true (the reader's release call, 2026-11-19); updating
    // installs keep their stored value.
    private static boolean crossfadeEnabled = true;
    private static int crossfadeAutoSec = 5;
    private static int crossfadeManualSec = 1;
    private static int crossfadeCurve = 0;
    // Phase 77b: the normalizer's switch, offset (raw dB, mapped to its stop at read — the
    // source's get_offset_index) and the in-track leveling flag, the crossfade's read-at-use-site
    // shape; PlayerNormalizer.syncFromConfig pulls them and its settingsVersion invalidates curves.
    private static boolean normalizerEnabled = false;
    private static int normalizerOffsetDb = 0;
    private static boolean normalizerLeveling = true;
    /** Publishable Spicy Lyrics key ({@code sl_pk_…}); blank means the source is skipped. */
    private static String spicyKey = "";
    private static boolean showRomanization = true;
    /**
     * The current song's explicit translate answer (Phase 73): {@code null} follows {@link
     * #translateAuto}, TRUE/FALSE overrides it. Session-only — never written to prefs (a stale
     * {@code show_translation} value in old installs is simply ignored), and it dies with its
     * song (Phase 81): only a different song's lyrics load clears it, so the 3-dot toggle is
     * per-song and never carries in either direction.
     */
    private static Boolean songTranslationOverride = null;
    /** The {@link PlayerArt#key} of the song {@link #songTranslationOverride} answers for — the
     * same identity loadLyrics resets under. Null whenever the override is. */
    private static String songTranslationOverrideKey;
    /**
     * The Effects group's motion switches (Phase 65B): each names the effect it keeps, and
     * off sheds it for battery and heat. The old single Low performance switch fed all of
     * these plus the blur kill through one flag; the group splits it.
     */
    private static boolean perfRing = true;
    private static boolean perfProgress = true;
    private static boolean perfBackground = true;
    /**
     * The Effects group's "Liquid glass buttons" child (Phase 121): off — or the power saver,
     * through the same effectOn fold the other children ride — demotes the effective glass
     * style one rung (Liquid to Frosted, Frosted to MD3) at draw time, without touching the
     * stored stop. Default on: the glass is the point of the phase.
     */
    private static boolean perfGlassButtons = true;
    /**
     * The lyrics surface's frame cap in fps: 0 means Display — no gate at all, the surface
     * follows the panel's own refresh rate — and 60/40/30 cap the redraws at 1000/fps ms.
     * Default 60 (the Phase 120 walk's reader call: both framerate rows ship at 60).
     */
    private static int perfFramerate = 60;
    /**
     * The background field's frame cap in fps (Phase 120): the warp's own cap, separate
     * from the lyrics surface's — the field is the GPU item (a full-screen shader
     * re-recorded every frame). Default 60, matching the lyrics row (the walk's reader
     * call; the 30 the phase shipped with lasted one walk). Defaulting an existing
     * install's look is a recorded divergence from the reference's uncapped vsync, on the
     * reader's heat order. 0 means Display — no gate at all.
     */
    private static int backgroundFramerate = 60;
    /**
     * The Effects group's Background rhythm stop (Phase 105): 0 off, 1 the tempo orbit, 2
     * the brightness pulse, 3 Energy (Phase 141). An out-of-range stored value clamps into
     * the stop range. Phase 151: the fresh-install default is 3 (the reader's release call,
     * 2026-11-19) — the field breathes without the brightness lift; updating installs keep
     * their stored stop.
     */
    private static int backgroundRhythm = 3;
    /**
     * The tempo-follow checkbox (the walk's r2): the warp's entire base speed is the tempo
     * ratio bpm/120 — no intensity modulation — whatever the selector says. Default on (the
     * reader's r3 call); the stored value decides from the first write on.
     */
    private static boolean speedFollowsBpm = true;
    /**
     * The Effects group's Scrolling titles children (Phase 70's follow-up): whether long names
     * scroll inside the full player, and outside it (the chat bar and the mini player). Off,
     * those labels go back to the static ellipsized draw the marquee views replaced.
     */
    private static boolean marqueeInPlayer = true;
    private static boolean marqueeOutside = true;
    // Canvas (Phase 68, the §O revamp): the master switch. Off means no lookup is ever made —
    // the phase's §G decision (everything OFF) keeps an upgrade inert until the reader flips it.
    private static boolean canvasEnabled;
    // §AQ: while the canvas is up, the controls' cover tints deactivate exactly as the tint
    // switches' OFF does (the reader's walk r1); §AX: the option defaults ON — the canvas
    // master's flip seeds both options ON (the reader's walk r2 defaults call).
    private static boolean canvasTintDrop = true;
    // §AS: the auto-hide's option, 1 Instant (default) / 2 after 1 s / 3 after 3 s / 0 Off —
    // the times measure from the canvas's first frame, the same moment the tint drop lands.
    private static int canvasAutoHide = 1;
    // §BC: where the ambient band (the melt cap) shows — 0 off, 1 full only, 2 both (full
    // controls and immersive), 3 immersive only. The display order (Off, Full only,
    // Full + immersive, Immersive only). Retires the §AX all-clear switch: its effective
    // look survives the load-side migration (all-clear ON meant no band → Off; OFF meant
    // the band → Both). Default Both — the reader's own edge-to-edge-off look.
    public static final int AMBIENT_BAND_OFF = 0;
    public static final int AMBIENT_BAND_FULL = 1;
    public static final int AMBIENT_BAND_BOTH = 2;
    public static final int AMBIENT_BAND_IMMERSIVE = 3;
    private static int canvasAmbientBand = AMBIENT_BAND_BOTH;
    // §BA: the canvas immersive dock — the dwell (3 s of no touches, the reference's
    // ControlsHideDelay.Default) docks the title block and the progress bar to the bottom
    // and fades the controls, the host's own immersive shape (canvas + cover page only).
    // Default on like the canvas options (the reader's walk r2 defaults call).
    private static boolean canvasImmersive = true;
    /** Comma-separated source ids in the user's order; empty means the built-in order. */
    private static String lyricsSourceOrder = "";
    /** Comma-separated source ids the user turned off. */
    private static String lyricsSourcesDisabled = "";
    /**
     * The disabled set as it stood when the source page's online switch hid everything, so
     * switching back on restores exactly that arrangement. Empty means there is nothing to
     * restore; a manual reactivation while everything is hidden voids it.
     */
    private static String lyricsSourcesDisabledSnapshot = "";
    /**
     * The global lyric delay in ms: the highlight is held back by this much, so a positive value
     * makes the lyrics appear later. Mirrors {@code lyric_output_delays} in the mobile app, which
     * keeps one per audio output; the plugin has one player, so one value covers it.
     */
    private static int lyricsDelayMs = 0;
    /** Per-song delays as {@code key=ms} lines; a song at 0 is dropped, as the app's store does. */
    private static String lyricsSongDelays = "";
    /** Per-song source pins as {@code key=sourceId} lines; no entry means the cascade decides. */
    private static String lyricsSongSources = "";
    /** The app's "Blur distant lines" switch, now a child of the Effects group (Phase 65B). */
    private static boolean lyricsDistanceBlur = true;
    /**
     * Whether a line the song has already passed keeps the sung look: on, it stays white and sharp
     * when the reader scrolls back; off, only the line being sung is white and a heard line settles
     * to grey the way the reference draws it (Phase 47).
     */
    private static boolean lyricsKeepFinishedWhite = true;
    /**
     * The "Less pronounced motion" switch (the app's originalWordMotion, default off): off,
     * sung words grow and lift 1.25 times the desktop amount - the phone's own default - and on
     * hands back the 1.0 the desktop runs (Phase 80).
     */
    private static boolean lyricsOriginalWordMotion = false;
    /** The app's "Glow" switch, which decides whether a sung word carries its halo. */
    private static boolean lyricsGlow = true;
    /**
     * Whether the small "Synced lyrics · Spicy Lyrics" row between the lyrics box and the progress
     * bar carries text. Off, the text goes but the row keeps its fixed slot as blank space — the
     * reader chose that over collapsing the slot and letting the lyrics column eat the space
     * (Phase 60). Default off by the reader's call.
     */
    private static boolean lyricsShowSource = false;
    /**
     * The attribution footer's own switch (the walk's ask): the "Written by" and community
     * lines under the last lyric. Default on — the block is part of the app's look — and off
     * draws no block at all (the measure returns null, and the scroll range shrinks with it).
     */
    private static boolean lyricsShowCredits = true;
    /**
     * The Use Apple font slider's stop (Phase 99): the shipped lyric faces on the lyrics in
     * every mode but {@link #FONT_MODE_OFF}, and on the whole page's text in {@link
     * #FONT_MODE_FULL} — see {@link #getLyricsFont()} and PlayerSheet.applyPlayerTypeface.
     * The old {@code lyrics_font} int, the 1.12.203 switch pair and the shadow key are all
     * collapsed into this one pref; the load derives it when it was never stored.
     */
    private static int lyricsFontMode = FONT_MODE_FULL;
    /**
     * The cover's animation machine (Phase 116): {@link #COVER_ANIM_OURS} keeps the sheet's own
     * cover with the drag-and-fade swipe, {@link #COVER_ANIM_APP} runs the 13.1.1 app's cover
     * carousel (PlayerCoverCarousel) in portrait, and {@link #COVER_ANIM_GLASS} (Phase 138)
     * runs the glass strip (GlassCoverCarousel) — the cover pages through a liquid-glass lens,
     * portrait only, its demotion ladder on the Java side. Default ours (updating installs
     * keep today's behaviour until the reader flips it) until Phase 151 flipped the
     * fresh-install default to {@link #COVER_ANIM_GLASS} (the reader's release call,
     * 2026-11-19).
     */
    public static final int COVER_ANIM_OURS = 0;
    public static final int COVER_ANIM_APP = 1;
    public static final int COVER_ANIM_GLASS = 2;
    private static int coverAnimation = COVER_ANIM_GLASS;
    /**
     * The duration label's display (Phase 117): false the ticking remaining time ("−3:45",
     * today's default), true the track's total. The label itself toggles it on tap — no
     * settings row, the app's own shape (its {@code showRemaining} field, mirrored polarity:
     * its false is total, ours is remaining).
     */
    private static boolean timeShowsTotal = false;
    /**
     * Absolute paths of the two faces the plugin ships for the Default setting, written by Python
     * at load and pushed here through PlayerHook. Not a pref - the faces belong to the plugin, not
     * to the reader's choices - so they live outside the saved bundle and are null until Python
     * pushes them.
     */
    private static String lyricsFontRegularPath;
    private static String lyricsFontBoldPath;
    /**
     * The shipped faces resolved once per font push (Phase 99): the Full scope wears them on
     * the page's text. Null until first read, reset in {@link #setLyricsFontFiles} when the
     * paths move; nothing on a draw path re-resolves them.
     */
    private static Typeface playerTypeface;
    private static Typeface playerTypefaceBold;
    /**
     * Whether a background vocal folds under its line when it is not singing (the Apple Music
     * style's own behaviour, and the reference's backgroundAlpha(presence)).
     */
    private static boolean lyricsFoldBackground = true;
    /** Early scroll: aim the list this far ahead of the singer, 0 for off (AppSettings.scrollLeadMs). */
    private static int lyricsScrollLeadMs = 0;
    private static int lyricsScrollStyle = 2;
    /** The staggered scroll (Phase 128): rows past the sung one follow the scroll a step late.
     *  On by default - the app's own look, which the reader asked to port. */
    private static boolean lyricsStaggeredScroll = true;
    /** The sheet's background stop (Phase 132): Fluid by default, so today's look survives the
     *  scope retirement untouched (the Python migrations map the retired keys onto it once). */
    private static int backgroundStyle = BACKGROUND_STYLE_FLUID;
    /** The Fluid field's dimness over the shader (Phase 132), a percent 0..80. Default 0 keeps
     *  the app-exact Phase 79 look until the reader opts in; the cap lives in the range, so no
     *  value above 80 can exist to clamp off — the clamp still guards a hand-edited pref. */
    private static int backgroundDim;
    /** Percent of the reference's distance blur the lines draw: 100 is the ported strength and
     *  the default since 1.12.107; the old 67 stop is lifted once, on the Python side
     *  (migrate_blur_strength). */
    private static int lyricsBlurStrength = 100;
    /** Unsynced lyrics scroll through at the song's pace (AppSettings.staticAutoScroll). */
    private static boolean lyricsStaticAutoScroll = true;

    // --- Translation (Phase 51) ---------------------------------------------------------------
    //
    // The engine's persistent state. Using either provider sends the lyrics to it; choosing one
    // in the settings is the consent (Phase 52's rows say so in their subtext) — nothing here asks.

    /** ISO 639-1 code of the language lyrics are translated into; blank means the device locale. */
    private static String translationTarget = "";
    /** {@code google} or {@code gemini}; anything else reads as Google, the no-key path. */
    private static String translationProvider = "google";
    /** The reader's Gemini API key (aistudio.google.com); device-local, never logged. */
    private static String geminiKey = "";
    /** Every loaded song is sent to the provider without asking when this is on. */
    private static boolean translateAuto = false;
    /**
     * Human-written translations are fetched from Genius over the machine pass when this is on.
     * Off ships, and turning it on is the consent to contact genius.com (the settings switch
     * says so in its subtext) — nothing here asks.
     */
    private static boolean humanTranslation = false;

    // --- Equalizer (PHASES.md E1) -------------------------------------------------------------
    //
    // The equalizer's whole persistent state. The engine bakes these into every DynamicsProcessing
    // it creates, so a per-track re-attach comes up already carrying the reader's curve; nothing
    // else keeps a copy. Gains ride as one comma-separated line so the ten bands are a single pref
    // that survives any future band-count change by parsing what is there and zero-filling the rest.

    /** The power switch. Ships off: the sheet's On/Off button is the switch, and the engine
     * creates no effect while it is off. */
    private static boolean eqEnabled = false;
    /** The ten band gains as "32,0,-3.5,…"; empty or short lines read as flat. */
    private static String eqGains = "";
    /** The tone stage's switch; the bass/treble corners below keep their values while it is off. */
    private static boolean eqToneEnabled = false;
    private static float eqBassDb = 0f;
    private static float eqTrebleDb = 0f;
    private static boolean eqLimiter = false;
    /** The preamp: gain ahead of everything, the vertical slider beside the curve's dB scale. */
    private static float eqPreampDb = 0f;

    /** How far either delay goes, each way: the reference's {@code MAX_DELAY_MS}. */
    public static final int MAX_DELAY_MS = 5000;

    private static boolean loaded = false;

    private PlayerConfig() {
    }

    private static int readAnimStyle(SharedPreferences prefs, int fallback) {
        try {
            return prefs.getInt("anim_style", fallback);
        } catch (Throwable e) {
            try {
                String s = prefs.getString("anim_style", null);
                if (s != null) {
                    if ("1".equals(s) || s.toLowerCase().contains("скольж") || s.toLowerCase().contains("slide")) {
                        return ANIM_SLIDE;
                    }
                    return ANIM_MORPH;
                }
            } catch (Throwable ignored) {
            }
            try {
                return prefs.getBoolean("anim_style", false) ? ANIM_SLIDE : ANIM_MORPH;
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    public static void load() {
        if (loaded) return;
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                miniPlayerDialogs = prefs.getBoolean("mini_player_dialogs", true);
                miniColorBackground = prefs.getBoolean("mini_color_background", true);
                miniColorControls = prefs.getBoolean("mini_color_controls", true);
                miniColorArtist = prefs.getBoolean("mini_color_artist", true);
                miniColorTrack = prefs.getBoolean("mini_color_track", true);
                miniPlayerTop = prefs.getBoolean("mini_player_top", false);
                colorSource = prefs.getString("color_source", COLOR_COVER);
                progressStyle = clampProgressStyle(prefs.getInt("progress_style", PROGRESS_LIQUID));
                glassStyle = clampGlassStyle(prefs.getInt("glass_style", GLASS_LIQUID));
                glassTintEnabled = prefs.getBoolean("glass_tint", true);
                barLoadedFill = prefs.getBoolean("bar_loaded_fill", true);
                barTintEnabled = prefs.getBoolean("bar_tint", true);
                glassEdges = clampEdges(prefs.getInt("glass_edges", EDGES_FOLLOW));
                animStyle = readAnimStyle(prefs, ANIM_MORPH);
                pitchEnabled = prefs.getBoolean("pitch_enabled", true);
                crossfadeEnabled = prefs.getBoolean("crossfade_enabled", true);
                crossfadeAutoSec = prefs.getInt("crossfade_auto_sec", 5);
                crossfadeManualSec = prefs.getInt("crossfade_manual_sec", 1);
                crossfadeCurve = prefs.getInt("crossfade_curve", 0);
                normalizerEnabled = prefs.getBoolean("normalizer_enabled", false);
                normalizerOffsetDb = prefs.getInt("normalizer_offset_db", 0);
                normalizerLeveling = prefs.getBoolean("normalizer_leveling", true);
                spicyKey = prefs.getString("spicy_key", "");
                showRomanization = prefs.getBoolean("show_romanization", true);
                perfRing = prefs.getBoolean("perf_ring", true);
                perfProgress = prefs.getBoolean("perf_progress", true);
                perfBackground = prefs.getBoolean("perf_background", true);
                perfGlassButtons = prefs.getBoolean("perf_glass_buttons", true);
                perfFramerate = readPerfFramerate(prefs.getInt("perf_framerate", 60));
                backgroundFramerate =
                        readPerfFramerate(prefs.getInt("background_framerate", 60));
                backgroundRhythm = Math.max(0, Math.min(3, prefs.getInt("background_rhythm", 3)));
                speedFollowsBpm = prefs.getBoolean("speed_follows_bpm", true);
                marqueeInPlayer = prefs.getBoolean("marquee_in_player", true);
                marqueeOutside = prefs.getBoolean("marquee_outside", true);
                canvasEnabled = prefs.getBoolean("canvas_enabled", false);
                canvasTintDrop = prefs.getBoolean("canvas_tint_drop", true);
                canvasAutoHide = Math.max(0, Math.min(3, prefs.getInt("canvas_auto_hide", 1)));
                // §BC: the all-clear switch retired — its stored value mapped to the band
                // scope when the int first landed (595). §BC walk r3: the Full-only stop
                // appended — the indices shifted once (the old Both 1 → 2, the old
                // Immersive 2 → 3), the v2 flag holds the shift done. §BC walk r4: the
                // key ABSENT (a fresh install, or the settings reset which removes the
                // stored keys) lands on BOTH — the Python row's own default, written back
                // so the two sides agree; the first cut's clear-hide-derived fallback read
                // Off here while the row displayed Both (the reader's reset report).
                if (prefs.contains("canvas_ambient_band")) {
                    canvasAmbientBand = prefs.getInt("canvas_ambient_band", AMBIENT_BAND_BOTH);
                    if (!prefs.getBoolean("canvas_ambient_band_v2", false)) {
                        if (canvasAmbientBand == 1) {
                            canvasAmbientBand = AMBIENT_BAND_BOTH;
                        } else if (canvasAmbientBand == 2) {
                            canvasAmbientBand = AMBIENT_BAND_IMMERSIVE;
                        }
                        prefs.edit().putInt("canvas_ambient_band", canvasAmbientBand)
                                .putBoolean("canvas_ambient_band_v2", true).apply();
                    }
                } else {
                    canvasAmbientBand = AMBIENT_BAND_BOTH;
                    prefs.edit().putInt("canvas_ambient_band", AMBIENT_BAND_BOTH)
                            .putBoolean("canvas_ambient_band_v2", true).apply();
                }
                canvasImmersive = prefs.getBoolean("canvas_immersive", true);
                lyricsSourceOrder = prefs.getString("lyrics_source_order", "");
                lyricsSourcesDisabled = prefs.getString("lyrics_sources_disabled", "");
                lyricsSourcesDisabledSnapshot = prefs.getString(
                        "lyrics_sources_disabled_snapshot", "");
                lyricsDelayMs = clampDelay(prefs.getInt("lyrics_delay_ms", 0));
                lyricsSongDelays = prefs.getString("lyrics_song_delays", "");
                lyricsSongSources = prefs.getString("lyrics_song_sources", "");
                lyricsDistanceBlur = prefs.getBoolean("lyrics_distance_blur", true);
                lyricsKeepFinishedWhite = prefs.getBoolean("lyrics_keep_finished_white", true);
                lyricsOriginalWordMotion =
                        prefs.getBoolean("lyrics_original_word_motion", false);
                lyricsGlow = prefs.getBoolean("lyrics_glow", true);
                lyricsShowSource = prefs.getBoolean("lyrics_show_source", false);
                lyricsShowCredits = prefs.getBoolean("lyrics_credits", true);
                if (prefs.contains("lyrics_font_mode")) {
                    lyricsFontMode = Math.max(FONT_MODE_OFF,
                            Math.min(FONT_MODE_LYRICS, prefs.getInt("lyrics_font_mode", FONT_MODE_FULL)));
                } else if (prefs.contains("lyrics_app_font")) {
                    // The 1.12.203 pair: unchecked was Off, checked followed the scope.
                    boolean appFont = prefs.getBoolean("lyrics_app_font", true);
                    int scope = prefs.getInt("lyrics_font_scope", FONT_MODE_FULL);
                    lyricsFontMode = !appFont ? FONT_MODE_OFF
                            : scope == 1 ? FONT_MODE_LYRICS : FONT_MODE_FULL;
                } else if (prefs.getInt("lyrics_font", 0) == 1) {
                    // The pre-99 Default/System int: System meant the phone's family everywhere,
                    // which is the slider's Off.
                    lyricsFontMode = FONT_MODE_OFF;
                } else {
                    lyricsFontMode = FONT_MODE_FULL;
                }
                // The stored stop folds through the three machine ids (Phase 138): anything
                // else lands on ours, which is also where a stale Glass stop lands on an
                // older build - the old two-way collapse was already a safe fallback.
                int storedCoverAnim = prefs.getInt("cover_animation", COVER_ANIM_GLASS);
                coverAnimation = storedCoverAnim == COVER_ANIM_APP ? COVER_ANIM_APP
                        : storedCoverAnim == COVER_ANIM_GLASS ? COVER_ANIM_GLASS : COVER_ANIM_OURS;
                timeShowsTotal = prefs.getBoolean("time_shows_total", false);
                lyricsFoldBackground = prefs.getBoolean("lyrics_fold_background", true);
                lyricsScrollLeadMs = clampLead(prefs.getInt("lyrics_scroll_lead_ms", 0));
                lyricsScrollStyle = clampScrollStyle(prefs.getInt("lyrics_scroll_style", 2));
                lyricsStaggeredScroll = prefs.getBoolean("lyrics_staggered_scroll", true);
                backgroundStyle = clampBackgroundStyle(
                        prefs.getInt("background_style", BACKGROUND_STYLE_FLUID));
                backgroundDim = clampBackgroundDim(prefs.getInt("background_dim", 0));
                stageMode = clampStage(prefs.getInt("player_stage_mode", STAGE_COVER));
                lyricsBlurStrength = Math.max(0, Math.min(100,
                        prefs.getInt("lyrics_blur_strength", 100)));
                lyricsStaticAutoScroll = prefs.getBoolean("lyrics_static_autoscroll", true);
                translationTarget = prefs.getString("translation_target", "");
                translationProvider = prefs.getString("translation_provider", "google");
                geminiKey = prefs.getString("gemini_key", "");
                translateAuto = prefs.getBoolean("translate_auto", false);
                humanTranslation = prefs.getBoolean("human_translation", false);
                eqEnabled = prefs.getBoolean("eq_enabled", false);
                eqGains = prefs.getString("eq_gains", "");
                eqToneEnabled = prefs.getBoolean("eq_tone", false);
                eqBassDb = prefs.getFloat("eq_bass_db", 0f);
                eqTrebleDb = prefs.getFloat("eq_treble_db", 0f);
                // The limiter ships ON (Phase E3b): the guard's -1.5 dB margin costs less
                // than the clipping it prevents. The migration rides beside the default
                // because save() bulk-writes every key — a stored false predates the Limit
                // pill and is a save() artifact, never a chosen off.
                eqLimiter = prefs.getBoolean("eq_limiter", true);
                if (!prefs.getBoolean("eq_limiter_migrated", false)) {
                    eqLimiter = true;
                    prefs.edit()
                            .putBoolean("eq_limiter_migrated", true)
                            .putBoolean("eq_limiter", true)
                            .apply();
                }
                eqPreampDb = prefs.getFloat("eq_preamp_db", 0f);
                loaded = true;
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Both stores land on the defaults (Phase 151, the restore report): the host's settings
     * restore wipes the plugin's PYTHON store ({@code PluginsController
     * .clearPluginSettingsPreferences}) but cannot see these prefs, so PlayerHook's restore
     * hook calls this for the Java half. The trick reuses {@link #load()} as the one default
     * table — clear the file, mark the cache dead, re-read: every read falls back to its
     * default and re-assigns the field, so there is no second field list to maintain and a
     * future pref cannot forget to join. The two API keys survive on the reader's call
     * (re-pasting keys after every restore experiment is the cost the exemption removes); the
     * shipped font paths are not prefs and the clear never touches them. The per-song source/
     * delay maps and the source arrangement reset with everything else — a restore means the
     * shipped state.
     */
    public static void resetToDefaults() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) {
                return;
            }
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String keepSpicy = spicyKey == null ? "" : spicyKey;
            String keepGemini = geminiKey == null ? "" : geminiKey;
            loaded = false;
            prefs.edit().clear().apply();
            load();
            spicyKey = keepSpicy;
            geminiKey = keepGemini;
            save();
        } catch (Throwable ignored) {
        }
    }

    public static void save() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                prefs.edit()
                        .remove("anim_style")
                        .putBoolean("mini_player_dialogs", miniPlayerDialogs)
                        .putBoolean("mini_color_background", miniColorBackground)
                        .putBoolean("mini_color_controls", miniColorControls)
                        .putBoolean("mini_color_artist", miniColorArtist)
                        .putBoolean("mini_color_track", miniColorTrack)
                        .putBoolean("mini_player_top", miniPlayerTop)
                        .putString("color_source", colorSource)
                        .putInt("progress_style", progressStyle)
                        .putInt("glass_style", glassStyle)
                        .putBoolean("glass_tint", glassTintEnabled)
                        .putBoolean("bar_loaded_fill", barLoadedFill)
                        .putBoolean("bar_tint", barTintEnabled)
                        .putInt("glass_edges", glassEdges)
                        .putInt("anim_style", animStyle)
                        .putBoolean("pitch_enabled", pitchEnabled)
                        .putBoolean("crossfade_enabled", crossfadeEnabled)
                        .putInt("crossfade_auto_sec", crossfadeAutoSec)
                        .putInt("crossfade_manual_sec", crossfadeManualSec)
                        .putInt("crossfade_curve", crossfadeCurve)
                        .putBoolean("normalizer_enabled", normalizerEnabled)
                        .putInt("normalizer_offset_db", normalizerOffsetDb)
                        .putBoolean("normalizer_leveling", normalizerLeveling)
                        .putString("spicy_key", spicyKey == null ? "" : spicyKey)
                        .putBoolean("show_romanization", showRomanization)
                        .putBoolean("perf_ring", perfRing)
                        .putBoolean("perf_progress", perfProgress)
                        .putBoolean("perf_glass_buttons", perfGlassButtons)
                        .putBoolean("perf_background", perfBackground)
                        .putInt("perf_framerate", perfFramerate)
                        .putInt("background_framerate", backgroundFramerate)
                        .putInt("background_rhythm", backgroundRhythm)
                        .putBoolean("speed_follows_bpm", speedFollowsBpm)
                        .putBoolean("marquee_in_player", marqueeInPlayer)
                        .putBoolean("marquee_outside", marqueeOutside)
                        .putBoolean("canvas_enabled", canvasEnabled)
                        .putBoolean("canvas_tint_drop", canvasTintDrop)
                        .putInt("canvas_auto_hide", canvasAutoHide)
                        .putInt("canvas_ambient_band", canvasAmbientBand)
                        .remove("canvas_clear_hide")
                        .putBoolean("canvas_immersive", canvasImmersive)
                        .putString("lyrics_source_order", lyricsSourceOrder == null ? "" : lyricsSourceOrder)
                        .putString("lyrics_sources_disabled", lyricsSourcesDisabled == null ? "" : lyricsSourcesDisabled)
                        .putString("lyrics_sources_disabled_snapshot",
                                lyricsSourcesDisabledSnapshot == null ? "" : lyricsSourcesDisabledSnapshot)
                        .putInt("lyrics_delay_ms", lyricsDelayMs)
                        .putString("lyrics_song_delays", lyricsSongDelays == null ? "" : lyricsSongDelays)
                        .putString("lyrics_song_sources", lyricsSongSources == null ? "" : lyricsSongSources)
                        .putBoolean("lyrics_distance_blur", lyricsDistanceBlur)
                        .putBoolean("lyrics_keep_finished_white", lyricsKeepFinishedWhite)
                        .putBoolean("lyrics_original_word_motion", lyricsOriginalWordMotion)
                        .putBoolean("lyrics_glow", lyricsGlow)
                        .putBoolean("lyrics_show_source", lyricsShowSource)
                        .putBoolean("lyrics_credits", lyricsShowCredits)
                        .putInt("lyrics_font_mode", lyricsFontMode)
                        .putInt("cover_animation", coverAnimation)
                        .putBoolean("time_shows_total", timeShowsTotal)
                        .putBoolean("lyrics_fold_background", lyricsFoldBackground)
                        .putInt("lyrics_scroll_lead_ms", lyricsScrollLeadMs)
                .putInt("lyrics_scroll_style", lyricsScrollStyle)
                .putBoolean("lyrics_staggered_scroll", lyricsStaggeredScroll)
                .putInt("background_style", backgroundStyle)
                .putInt("background_dim", backgroundDim)
                        .putInt("lyrics_blur_strength", lyricsBlurStrength)
                        .putBoolean("lyrics_static_autoscroll", lyricsStaticAutoScroll)
                        .putString("translation_target", translationTarget == null ? "" : translationTarget)
                        .putString("translation_provider", translationProvider == null ? "google" : translationProvider)
                        .putString("gemini_key", geminiKey == null ? "" : geminiKey)
                        .putBoolean("translate_auto", translateAuto)
                        .putBoolean("human_translation", humanTranslation)
                        .putBoolean("eq_enabled", eqEnabled)
                        .putString("eq_gains", eqGains == null ? "" : eqGains)
                        .putBoolean("eq_tone", eqToneEnabled)
                        .putFloat("eq_bass_db", eqBassDb)
                        .putFloat("eq_treble_db", eqTrebleDb)
                        .putBoolean("eq_limiter", eqLimiter)
                        .putFloat("eq_preamp_db", eqPreampDb)
                        .apply();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void setAnimStyle(int style) {
        loaded = true;
        animStyle = (style == ANIM_SLIDE) ? ANIM_SLIDE : ANIM_MORPH;
        save();
    }

    public static boolean isSlideAnimation() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                animStyle = readAnimStyle(prefs, animStyle);
            }
        } catch (Throwable ignored) {
        }
        return animStyle == ANIM_SLIDE;
    }

    public static int getAnimStyle() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                animStyle = readAnimStyle(prefs, animStyle);
            }
        } catch (Throwable ignored) {
        }
        return animStyle;
    }

    public static boolean isMiniPlayerDialogs() {
        load();
        return miniPlayerDialogs;
    }

    public static boolean isMiniPlayerTop() {
        load();
        return miniPlayerTop;
    }

    public static void setMiniPlayerTop(boolean top) {
        miniPlayerTop = top;
        save();
    }

    public static void setMiniPlayerDialogs(boolean dialogs) {
        loaded = true;
        miniPlayerDialogs = dialogs;
        save();
    }

    // The colored mini's four sections (Phase 118). The getters feed the AND-gate in
    // MiniPlayerUiHelper.resolveColors - the master off forces every section off whatever
    // the stored child says.
    public static boolean isMiniColorBackground() {
        load();
        return miniColorBackground;
    }

    public static boolean isMiniColorControls() {
        load();
        return miniColorControls;
    }

    public static boolean isMiniColorArtist() {
        load();
        return miniColorArtist;
    }

    public static boolean isMiniColorTrack() {
        load();
        return miniColorTrack;
    }

    public static void setMiniColorBackground(boolean enabled) {
        loaded = true;
        miniColorBackground = enabled;
        save();
    }

    public static void setMiniColorControls(boolean enabled) {
        loaded = true;
        miniColorControls = enabled;
        save();
    }

    public static void setMiniColorArtist(boolean enabled) {
        loaded = true;
        miniColorArtist = enabled;
        save();
    }

    public static void setMiniColorTrack(boolean enabled) {
        loaded = true;
        miniColorTrack = enabled;
        save();
    }

    public static String getColorSource() {
        load();
        return colorSource;
    }

    public static void setColorSource(String source) {
        loaded = true;
        colorSource = source != null ? source : COLOR_COVER;
        save();
    }

    public static boolean isColorFromCover() {
        load();
        return COLOR_COVER.equals(colorSource);
    }

    /** The progress bar's look, clamped: anything odd lands the default (Liquid, Phase 151). */
    public static int getProgressStyle() {
        load();
        return progressStyle;
    }

    public static void setProgressStyle(int style) {
        loaded = true;
        progressStyle = clampProgressStyle(style);
        save();
    }

    /** Anything odd lands the default stop — Liquid glass since Phase 151; the draw-side
     * ladder ({@link #effectiveProgressStyle()}) demotes it wherever its gates fail. */
    private static int clampProgressStyle(int style) {
        return style >= PROGRESS_WAVY && style <= PROGRESS_GLASS ? style : PROGRESS_LIQUID;
    }

    /**
     * The bar's effective style (walk r14): the stored stop demoted per failed gate, never
     * rewritten — the buttons' {@link #effectiveGlassStyle()} ladder on the bar's stops.
     * Liquid needs 33 (the shader) and Frosted 31 (RenderEffect); below 31 both land back on
     * the hand-drawn glass capsule, and the Effects child off (or the power saver) demotes
     * one rung for the same draw-cost reason it gates the buttons.
     */
    public static int effectiveProgressStyle() {
        int style = getProgressStyle();
        if (style != PROGRESS_LIQUID && style != PROGRESS_FROSTED) {
            return style;
        }
        if (Build.VERSION.SDK_INT < 31) {
            return PROGRESS_GLASS;
        }
        if (!effectOn(perfGlassButtons)) {
            return PROGRESS_GLASS;
        }
        if (style == PROGRESS_LIQUID && Build.VERSION.SDK_INT < 33) {
            style = PROGRESS_FROSTED;
        }
        if (style == PROGRESS_LIQUID && GlassFillDrawable.shaderBroken) {
            style = PROGRESS_FROSTED;
        }
        return style;
    }

    /** The stored glass style stop; what the buttons actually draw is {@link #effectiveGlassStyle()}. */
    public static int getGlassStyle() {
        load();
        return glassStyle;
    }

    public static void setGlassStyle(int style) {
        loaded = true;
        glassStyle = clampGlassStyle(style);
        save();
    }

    /** Anything odd lands the default stop — Liquid glass since Phase 151 (the flat look
     * nothing can break stays one demotion rung away). */
    private static int clampGlassStyle(int style) {
        return style >= GLASS_MD3 && style <= GLASS_FROSTED ? style : GLASS_LIQUID;
    }

    /** The glass tint switch (walk r10); the fills read it at draw time, never stored per fill. */
    public static boolean isGlassTintEnabled() {
        if (!loaded) {
            load();
        }
        return glassTintEnabled;
    }

    public static void setGlassTintEnabled(boolean enabled) {
        loaded = true;
        glassTintEnabled = enabled;
        save();
    }

    /** The bar's loaded-amount fill (walk r16); the bar reads it per draw, on every style. */
    public static boolean isBarLoadedFillEnabled() {
        if (!loaded) {
            load();
        }
        return barLoadedFill;
    }

    public static void setBarLoadedFill(boolean enabled) {
        loaded = true;
        barLoadedFill = enabled;
        save();
    }

    /** The bar's tint toggle (Phase 146); the bar's fill and capsule read it at draw time. */
    public static boolean isBarTintEnabled() {
        if (!loaded) {
            load();
        }
        return barTintEnabled;
    }

    public static void setBarTintEnabled(boolean enabled) {
        loaded = true;
        barTintEnabled = enabled;
        save();
    }

    /** The rim override (walk r19); the fills read it per record. */
    public static int getGlassEdges() {
        if (!loaded) {
            load();
        }
        return glassEdges;
    }

    public static void setGlassEdges(int edges) {
        loaded = true;
        glassEdges = clampEdges(edges);
        save();
    }

    /** Anything odd lands Follow — the host's own setting is the neutral answer. */
    private static int clampEdges(int edges) {
        return edges >= EDGES_FOLLOW && edges <= EDGES_GLARE ? edges : EDGES_FOLLOW;
    }

    public static boolean isPerfGlassButtons() {
        if (!loaded) {
            load();
        }
        return perfGlassButtons;
    }

    public static void setPerfGlassButtons(boolean enabled) {
        loaded = true;
        perfGlassButtons = enabled;
        save();
    }

    /**
     * The effective glass style (Phase 121 §6): the stored stop demoted one rung per failed
     * gate, never rewritten. API 31 is the backdrop pipeline's floor (RenderEffect) and 33 the
     * shader's (RuntimeShader — the KawarpField.isSupported rule); the Effects child off or
     * the power saver demotes one rung, the same fold the other children ride at draw time;
     * a refused shader demotes Liquid for the session ({@code GlassFillDrawable.shaderBroken}).
     * Draw sites read this per frame, so a settings flip re-inks through the next draw and
     * rebuilds nothing — the effectOn() shape.
     */
    public static int effectiveGlassStyle() {
        int style = getGlassStyle();
        if (Build.VERSION.SDK_INT < 31) {
            return GLASS_MD3;
        }
        if (style == GLASS_LIQUID && Build.VERSION.SDK_INT < 33) {
            style = GLASS_FROSTED;
        }
        if (!effectOn(perfGlassButtons)) {
            if (style == GLASS_LIQUID) {
                style = GLASS_FROSTED;
            } else if (style == GLASS_FROSTED) {
                style = GLASS_MD3;
            }
        }
        if (style == GLASS_LIQUID && GlassFillDrawable.shaderBroken) {
            style = GLASS_FROSTED;
        }
        return style;
    }

    public static boolean isPitchEnabled() {
        if (!loaded) {
            load();
        }
        return pitchEnabled;
    }

    public static void setPitchEnabled(boolean enabled) {
        loaded = true;
        pitchEnabled = enabled;
        save();
    }

    public static boolean isCrossfadeEnabled() {
        if (!loaded) {
            load();
        }
        return crossfadeEnabled;
    }

    public static void setCrossfadeEnabled(boolean enabled) {
        loaded = true;
        crossfadeEnabled = enabled;
        save();
    }

    public static int getCrossfadeAutoSec() {
        if (!loaded) {
            load();
        }
        return crossfadeAutoSec;
    }

    public static void setCrossfadeAutoSec(int seconds) {
        loaded = true;
        crossfadeAutoSec = seconds;
        save();
    }

    public static int getCrossfadeManualSec() {
        if (!loaded) {
            load();
        }
        return crossfadeManualSec;
    }

    public static void setCrossfadeManualSec(int seconds) {
        loaded = true;
        crossfadeManualSec = seconds;
        save();
    }

    public static int getCrossfadeCurve() {
        if (!loaded) {
            load();
        }
        return crossfadeCurve;
    }

    public static void setCrossfadeCurve(int curve) {
        loaded = true;
        crossfadeCurve = curve == 1 ? 1 : 0;
        save();
    }

    public static boolean isNormalizerEnabled() {
        if (!loaded) {
            load();
        }
        return normalizerEnabled;
    }

    public static void setNormalizerEnabled(boolean enabled) {
        loaded = true;
        normalizerEnabled = enabled;
        save();
    }

    public static int getNormalizerOffsetDb() {
        if (!loaded) {
            load();
        }
        return normalizerOffsetDb;
    }

    public static void setNormalizerOffsetDb(int db) {
        loaded = true;
        normalizerOffsetDb = db;
        save();
    }

    public static boolean isNormalizerLeveling() {
        if (!loaded) {
            load();
        }
        return normalizerLeveling;
    }

    public static void setNormalizerLeveling(boolean enabled) {
        loaded = true;
        normalizerLeveling = enabled;
        save();
    }

    // The source page's online switch: off hides every source, on restores the arrangement that
    // stood when it went off. The old standalone onlineLyrics flag is gone - "nothing active"
    // is what off means now, and the gate reads exactly that.

    /** Remembers the current disabled set as the one a later switch-on restores. */
    public static void snapshotSourcesDisabled() {
        load();
        lyricsSourcesDisabledSnapshot = lyricsSourcesDisabled == null ? "" : lyricsSourcesDisabled;
        save();
    }

    /** Puts the remembered arrangement back and forgets it; nothing remembered means all on. */
    public static void restoreSourcesDisabled() {
        load();
        lyricsSourcesDisabled = lyricsSourcesDisabledSnapshot == null ? "" : lyricsSourcesDisabledSnapshot;
        lyricsSourcesDisabledSnapshot = "";
        save();
    }

    /** A manual reactivation while everything is hidden voids the hide-all snapshot. */
    public static void clearSourcesSnapshot() {
        load();
        if (lyricsSourcesDisabledSnapshot != null && !lyricsSourcesDisabledSnapshot.isEmpty()) {
            lyricsSourcesDisabledSnapshot = "";
            save();
        }
    }

    /**
     * One-time, from {@code PlayerHook.start()}: the retired online-lyrics switch's off state
     * becomes "every source hidden", with the arrangement remembered for a later switch-on.
     * Runs here rather than in {@code load()} because hiding everything needs the source ids,
     * and the source classes read this config - loading them from inside the config's own
     * class-init would be a cycle.
     */
    public static void migrateOnlineSources(String allIds) {
        load();
        SharedPreferences prefs = null;
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
        } catch (Throwable ignored) {
        }
        if (prefs == null || prefs.getBoolean("online_sources_migrated", false)) {
            return;
        }
        if (!prefs.getBoolean("online_lyrics", true)) {
            lyricsSourcesDisabledSnapshot = lyricsSourcesDisabled == null ? "" : lyricsSourcesDisabled;
            lyricsSourcesDisabled = allIds == null ? "" : allIds;
            save();
        }
        prefs.edit().putBoolean("online_sources_migrated", true).apply();
    }

    /** The publishable key the Spicy Lyrics source is asked with. Never a secret {@code sl_sk_} key. */
    public static String getSpicyKey() {
        load();
        return spicyKey == null ? "" : spicyKey;
    }

    public static void setSpicyKey(String key) {
        loaded = true;
        spicyKey = key == null ? "" : key.trim();
        save();
    }

    public static boolean isShowRomanization() {
        load();
        return showRomanization;
    }

    public static void setShowRomanization(boolean show) {
        loaded = true;
        showRomanization = show;
        save();
    }

    /**
     * The effective per-song answer (Phase 73): the song's own override when one stands, the
     * auto switch otherwise. Every reader of the old persisted flag answers per-song through
     * this — the menu tick, the arrival branch, the pass guards, the measure gate.
     */
    public static boolean isShowTranslation() {
        load();
        return songTranslationOverride != null ? songTranslationOverride : translateAuto;
    }

    /** Whether the open song is under the standing consent alone — "automatic" keeps that meaning. */
    public static boolean isAutoDriving() {
        load();
        return translateAuto && songTranslationOverride == null;
    }

    /** The current song's explicit translate answer; {@code null} follows the auto switch again. */
    public static void setSongTranslationOverride(Boolean show, String songKey) {
        loaded = true;
        songTranslationOverride = show;
        songTranslationOverrideKey = show == null ? null : songKey;
    }

    /** The song on screen changed: a per-song answer never carries to the next track, either way. */
    public static void clearSongTranslationOverride() {
        songTranslationOverride = null;
        songTranslationOverrideKey = null;
    }

    /** Phase 81: the per-song answer dies when a different song's lyrics load — not when the sheet
     *  is reborn on the same one. A fresh sheet's null lyricsKey used to read as a track change
     *  and killed the answer before the document ever arrived (the close/reopen bug). */
    public static void clearSongTranslationOverrideUnlessFor(String songKey) {
        if (songTranslationOverride != null
                && !TextUtils.equals(songTranslationOverrideKey, songKey)) {
            clearSongTranslationOverride();
        }
    }

    // --- The Effects group (Phase 65B) ----------------------------------------------------------

    public static boolean isPerfRing() {
        load();
        return perfRing;
    }

    public static void setPerfRing(boolean on) {
        loaded = true;
        perfRing = on;
        save();
    }

    public static boolean isPerfProgress() {
        load();
        return perfProgress;
    }

    public static void setPerfProgress(boolean on) {
        loaded = true;
        perfProgress = on;
        save();
    }

    public static boolean isPerfBackground() {
        load();
        return perfBackground;
    }

    public static void setPerfBackground(boolean on) {
        loaded = true;
        perfBackground = on;
        save();
    }

    /** The Background rhythm stop (Phase 105): 0 off, 1 speed, 2 brightness, 3 energy. */
    public static int getBackgroundRhythm() {
        load();
        return backgroundRhythm;
    }

    public static void setBackgroundRhythm(int mode) {
        loaded = true;
        backgroundRhythm = Math.max(0, Math.min(3, mode));
        save();
    }

    /** The tempo-follow checkbox (the walk's r2): the warp's base speed rides bpm/120. */
    public static boolean isSpeedFollowsBpm() {
        load();
        return speedFollowsBpm;
    }

    public static void setSpeedFollowsBpm(boolean on) {
        loaded = true;
        speedFollowsBpm = on;
        save();
    }

    public static int getPerfFramerate() {
        load();
        return perfFramerate;
    }

    public static void setPerfFramerate(int fps) {
        loaded = true;
        perfFramerate = readPerfFramerate(fps);
        save();
    }

    public static int getBackgroundFramerate() {
        load();
        return backgroundFramerate;
    }

    public static void setBackgroundFramerate(int fps) {
        loaded = true;
        backgroundFramerate = readPerfFramerate(fps);
        save();
    }

    public static boolean isMarqueeInPlayer() {
        load();
        return marqueeInPlayer;
    }

    public static void setMarqueeInPlayer(boolean on) {
        loaded = true;
        marqueeInPlayer = on;
        save();
    }

    public static boolean isMarqueeOutside() {
        load();
        return marqueeOutside;
    }

    public static void setMarqueeOutside(boolean on) {
        loaded = true;
        marqueeOutside = on;
        save();
    }

    // The Canvas master switch (Phase 68, the §O revamp): the finder consults nothing while it
    // is off, so the setting's whole effect is "no request leaves the phone".
    public static boolean isCanvasEnabled() {
        load();
        return canvasEnabled;
    }

    public static void setCanvasEnabled(boolean enabled) {
        loaded = true;
        canvasEnabled = enabled;
        save();
    }

    // §AQ: the reveal-driven tint drop. Its master is the drop switch; the two standing tint
    // switches keep their governing roles — the drop only scales what they resolve.
    public static boolean isCanvasTintDropEnabled() {
        load();
        return canvasTintDrop;
    }

    public static void setCanvasTintDrop(boolean enabled) {
        loaded = true;
        canvasTintDrop = enabled;
        save();
    }

    /** The auto-hide's option index (§AS): 0 Off / 1 Instant / 2 after 1 s / 3 after 3 s. */
    public static int getCanvasAutoHide() {
        load();
        return canvasAutoHide;
    }

    public static void setCanvasAutoHide(int option) {
        loaded = true;
        canvasAutoHide = Math.max(0, Math.min(3, option));
        save();
    }

    /** §BC: where the ambient band shows — {@link #AMBIENT_BAND_OFF},
     *  {@link #AMBIENT_BAND_BOTH} or {@link #AMBIENT_BAND_IMMERSIVE}. */
    public static int getCanvasAmbientBand() {
        load();
        return canvasAmbientBand;
    }

    public static void setCanvasAmbientBand(int scope) {
        loaded = true;
        canvasAmbientBand = Math.max(AMBIENT_BAND_OFF, Math.min(AMBIENT_BAND_IMMERSIVE, scope));
        save();
    }

    /** §BA: the immersive dock's master (canvas + cover page only at the sheet's gate). */
    public static boolean isCanvasImmersive() {
        load();
        return canvasImmersive;
    }

    public static void setCanvasImmersive(boolean enabled) {
        loaded = true;
        canvasImmersive = enabled;
        save();
    }

    /**
     * Telegram's own power saving (the slider in Settings → Chats → Animations): while the host
     * holds it applied, every effect reads off and the frame cap applies, whatever the switches
     * say. Read at draw time, so nothing is ever written on its account and the reader's own
     * values come back untouched the moment it ends.
     */
    public static boolean powerSaving() {
        try {
            return org.telegram.messenger.LiteMode.isPowerSaverApplied();
        } catch (Throwable ignored) {
            // A host build without LiteMode must never take the effects down over a class miss.
            return false;
        }
    }

    /**
     * Whether an effect runs: the reader's switch, unless power saving has the say. Every
     * Effects consumer reads its flag through this, so the override lives in exactly one place.
     */
    public static boolean effectOn(boolean setting) {
        return setting && !powerSaving();
    }

    /**
     * The lyrics surface's frame cap in ms, 0 for none. A picked number caps at 1000/fps;
     * Display (0) stays uncapped unless power saving is on, which holds Part B's 60 — the cap
     * the old master switch shipped.
     */
    public static int fpsCapMs() {
        if (powerSaving()) {
            return 1000 / 60;
        }
        return perfFramerate > 0 ? 1000 / perfFramerate : 0;
    }

    /**
     * The background field's frame cap in ms, 0 for none (Phase 120). No power-saver fold,
     * unlike the surface's cap above: power saver stills the field outright through
     * effectOn, so no cap of ours can ever matter there. The thermal floor (Phase 120's
     * status ≥ LIGHT rung) is folded in the view's own per-frame read, not here — this
     * stays the stored pick, and the view's static is the one place that knows the tier.
     */
    public static int backgroundFpsCapMs() {
        return backgroundFramerate > 0 ? 1000 / backgroundFramerate : 0;
    }

    /** Only Display (0) and the picker's numbers are legal; anything else lands uncapped. */
    private static int readPerfFramerate(int value) {
        return value == 30 || value == 40 || value == 60 ? value : 0;
    }

    public static String getLyricsSourceOrder() {
        load();
        return lyricsSourceOrder == null ? "" : lyricsSourceOrder;
    }

    public static void setLyricsSourceOrder(String order) {
        loaded = true;
        lyricsSourceOrder = order == null ? "" : order;
        save();
    }

    public static String getLyricsSourcesDisabled() {
        load();
        return lyricsSourcesDisabled == null ? "" : lyricsSourcesDisabled;
    }

    public static void setLyricsSourcesDisabled(String disabled) {
        loaded = true;
        lyricsSourcesDisabled = disabled == null ? "" : disabled;
        save();
    }

    /** {@code SongDelays.clampDelay}: both delays stay inside one reach, either way. */
    public static int clampDelay(int delayMs) {
        return Math.max(-MAX_DELAY_MS, Math.min(MAX_DELAY_MS, delayMs));
    }

    /** The delay every song gets, on top of which a song's own delay is added. */
    public static int getLyricsDelayMs() {
        load();
        return lyricsDelayMs;
    }

    public static void setLyricsDelayMs(int delayMs) {
        loaded = true;
        lyricsDelayMs = clampDelay(delayMs);
        save();
    }

    /**
     * The key a song's own delay is stored under: normalized artist and title, so a re-upload of
     * the same recording keeps its delay. Duration is left out on purpose, because the same song
     * can be reported a second shorter by a different client.
     */
    public static String songKey(String artist, String title) {
        String a = artist == null ? "" : artist.trim().toLowerCase(java.util.Locale.ROOT);
        String t = title == null ? "" : title.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.isEmpty()) {
            return null;
        }
        return a.isEmpty() ? t : a + " - " + t;
    }

    /** This song's own delay, added to the global one; 0 when the song has none. */
    public static int getSongDelayMs(String key) {
        load();
        if (key == null || key.isEmpty() || lyricsSongDelays == null) {
            return 0;
        }
        for (String line : lyricsSongDelays.split("\n")) {
            int split = line.lastIndexOf('=');
            if (split <= 0 || !line.substring(0, split).equals(key)) {
                continue;
            }
            try {
                return clampDelay(Integer.parseInt(line.substring(split + 1).trim()));
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** Saves this song's delay; 0 forgets the song so only the ones that need one are kept. */
    public static void setSongDelayMs(String key, int delayMs) {
        loaded = true;
        if (key == null || key.isEmpty()) {
            return;
        }
        int clamped = clampDelay(delayMs);
        StringBuilder sb = new StringBuilder();
        if (lyricsSongDelays != null) {
            for (String line : lyricsSongDelays.split("\n")) {
                int split = line.lastIndexOf('=');
                if (split <= 0 || line.substring(0, split).equals(key)) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
        }
        if (clamped != 0) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(key).append('=').append(clamped);
        }
        lyricsSongDelays = sb.toString();
        save();
    }

    /** The source this song was pinned to, or null when the cascade decides. */
    public static String getSongSource(String key) {
        load();
        if (key == null || key.isEmpty() || TextUtils.isEmpty(lyricsSongSources)) {
            return null;
        }
        for (String line : lyricsSongSources.split("\n")) {
            int split = line.lastIndexOf('=');
            if (split > 0 && line.substring(0, split).equals(key)) {
                String value = line.substring(split + 1).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /** Pins this song to one source; an empty id lets the cascade decide again. */
    public static void setSongSource(String key, String sourceId) {
        loaded = true;
        if (key == null || key.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (lyricsSongSources != null) {
            for (String line : lyricsSongSources.split("\n")) {
                int split = line.lastIndexOf('=');
                if (split <= 0 || line.substring(0, split).equals(key)) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
        }
        if (!TextUtils.isEmpty(sourceId)) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(key).append('=').append(sourceId.trim());
        }
        lyricsSongSources = sb.toString();
        save();
    }

    public static boolean isLyricsDistanceBlur() {
        load();
        return lyricsDistanceBlur;
    }

    public static void setLyricsDistanceBlur(boolean blur) {
        loaded = true;
        lyricsDistanceBlur = blur;
        save();
    }

    public static boolean isLyricsKeepFinishedWhite() {
        load();
        return lyricsKeepFinishedWhite;
    }

    public static void setLyricsKeepFinishedWhite(boolean keep) {
        loaded = true;
        lyricsKeepFinishedWhite = keep;
        save();
    }

    public static boolean isLyricsOriginalWordMotion() {
        load();
        return lyricsOriginalWordMotion;
    }

    public static void setLyricsOriginalWordMotion(boolean original) {
        loaded = true;
        lyricsOriginalWordMotion = original;
        save();
    }

    public static boolean isLyricsGlow() {
        load();
        return lyricsGlow;
    }

    public static void setLyricsGlow(boolean glow) {
        loaded = true;
        lyricsGlow = glow;
        save();
    }

    public static boolean isLyricsShowSource() {
        load();
        return lyricsShowSource;
    }

    public static void setLyricsShowSource(boolean show) {
        loaded = true;
        lyricsShowSource = show;
        save();
    }

    public static boolean isShowCredits() {
        load();
        return lyricsShowCredits;
    }

    public static void setLyricsShowCredits(boolean show) {
        loaded = true;
        lyricsShowCredits = show;
        save();
    }

    /**
     * The face style the lyrics surface draws with: 0 the shipped faces, 1 the phone's own.
     * Derived from the slider (Phase 99) — the surface's API and both paints are untouched.
     */
    public static int getLyricsFont() {
        load();
        return lyricsFontMode == FONT_MODE_OFF ? 1 : 0;
    }

    public static int getLyricsFontMode() {
        load();
        return lyricsFontMode;
    }

    public static void setLyricsFontMode(int mode) {
        loaded = true;
        lyricsFontMode = Math.max(FONT_MODE_OFF, Math.min(FONT_MODE_LYRICS, mode));
        save();
    }

    /** The cover's animation machine (Phase 116): see the {@link #coverAnimation} javadoc. */
    public static int getCoverAnimation() {
        load();
        return coverAnimation;
    }

    public static void setCoverAnimation(int mode) {
        loaded = true;
        coverAnimation = mode == COVER_ANIM_APP ? COVER_ANIM_APP
                : mode == COVER_ANIM_GLASS ? COVER_ANIM_GLASS : COVER_ANIM_OURS;
        save();
    }

    /** The duration label's display (Phase 117): see the {@link #timeShowsTotal} javadoc. */
    public static boolean isTimeShowsTotal() {
        load();
        return timeShowsTotal;
    }

    public static void setTimeShowsTotal(boolean total) {
        loaded = true;
        timeShowsTotal = total;
        save();
    }

    /** The shipped regular face, resolved once per font push; DEFAULT while the files have not
     *  landed (the push comes a moment after start) or cannot be read — the same guard the
     *  surface's {@code fontFile} runs for the lyrics themselves. */
    public static Typeface playerTypeface() {
        load();
        if (playerTypeface == null) {
            playerTypeface = faceAt(lyricsFontRegularPath, Typeface.DEFAULT);
        }
        return playerTypeface;
    }

    /** The shipped bold face, same shape as {@link #playerTypeface()}: the page's bold labels
     *  wear the file the lyrics' own bold paint wears, not a synthesized weight. */
    public static Typeface playerTypefaceBold() {
        load();
        if (playerTypefaceBold == null) {
            playerTypefaceBold = faceAt(lyricsFontBoldPath, Typeface.DEFAULT_BOLD);
        }
        return playerTypefaceBold;
    }

    private static Typeface faceAt(String path, Typeface fallback) {
        if (path == null) {
            return fallback;
        }
        try {
            File file = new File(path);
            if (!file.exists()) {
                return fallback;
            }
            return Typeface.createFromFile(file);
        } catch (Throwable t) {
            return fallback;
        }
    }

    public static String lyricsFontRegularPath() {
        return lyricsFontRegularPath;
    }

    public static String lyricsFontBoldPath() {
        return lyricsFontBoldPath;
    }

    public static void setLyricsFontFiles(String regular, String bold) {
        lyricsFontRegularPath = regular;
        lyricsFontBoldPath = bold;
        // The next read resolves from the new paths; the open sheet re-applies through
        // PlayerHook's look path, which lands in applyPlayerTypeface.
        playerTypeface = null;
        playerTypefaceBold = null;
    }

    public static boolean isLyricsFoldBackground() {
        load();
        return lyricsFoldBackground;
    }

    public static void setLyricsFoldBackground(boolean fold) {
        loaded = true;
        lyricsFoldBackground = fold;
        save();
    }

    /** Percent of the reference's distance blur the lines draw: 100 is the ported strength. */
    public static int getLyricsBlurStrength() {
        load();
        return lyricsBlurStrength;
    }

    public static void setLyricsBlurStrength(int percent) {
        loaded = true;
        lyricsBlurStrength = Math.max(0, Math.min(100, percent));
        save();
    }

    /** 0 = the app's glide, 1 = smooth spring, 2 = Apple Music's spring (the default). */
    public static int getLyricsScrollStyle() {
        return lyricsScrollStyle;
    }

    public static void setLyricsScrollStyle(int style) {
        lyricsScrollStyle = clampScrollStyle(style);
    }

    /** The staggered scroll switch (Phase 128); the Java store is the draw's truth. */
    public static boolean isLyricsStaggeredScroll() {
        load();
        return lyricsStaggeredScroll;
    }

    public static void setLyricsStaggeredScroll(boolean value) {
        loaded = true;
        lyricsStaggeredScroll = value;
        save();
    }

    private static int clampScrollStyle(int style) {
        return style < 0 ? 0 : (style > 2 ? 2 : style);
    }

    public static int getBackgroundStyle() {
        load();
        return backgroundStyle;
    }

    public static void setBackgroundStyle(int style) {
        loaded = true;
        backgroundStyle = clampBackgroundStyle(style);
        save();
    }

    public static int getBackgroundDim() {
        load();
        return backgroundDim;
    }

    public static void setBackgroundDim(int percent) {
        loaded = true;
        backgroundDim = clampBackgroundDim(percent);
        save();
    }

    /** The stage's last side mode (Phase 107); only a user toggle writes it, the open reads it. */
    public static int getStageMode() {
        load();
        return stageMode;
    }

    public static void setStageMode(int value) {
        loaded = true;
        stageMode = clampStage(value);
        save();
    }

    private static int clampStage(int mode) {
        return mode < STAGE_COVER ? STAGE_COVER
                : (mode > STAGE_QUEUE ? STAGE_QUEUE : mode);
    }

    private static int clampBackgroundStyle(int style) {
        return style < BACKGROUND_STYLE_FLUID ? BACKGROUND_STYLE_FLUID
                : (style > BACKGROUND_STYLE_AMOLED ? BACKGROUND_STYLE_AMOLED : style);
    }

    private static int clampBackgroundDim(int percent) {
        return percent < 0 ? 0 : (percent > 80 ? 80 : percent);
    }

    public static int getLyricsScrollLeadMs() {
        load();
        return lyricsScrollLeadMs;
    }

    public static void setLyricsScrollLeadMs(int ms) {
        loaded = true;
        lyricsScrollLeadMs = clampLead(ms);
        save();
    }

    /** The reference's slider runs 0-800 ms. */
    public static int clampLead(int ms) {
        return Math.max(0, Math.min(800, ms));
    }

    public static boolean isLyricsStaticAutoScroll() {
        load();
        return lyricsStaticAutoScroll;
    }

    public static void setLyricsStaticAutoScroll(boolean value) {
        loaded = true;
        lyricsStaticAutoScroll = value;
        save();
    }

    // --- Translation --------------------------------------------------------------------------

    /** The language lyrics are translated into, as an ISO 639-1 code; blank means the device locale. */
    public static String getTranslationTarget() {
        load();
        if (translationTarget != null && !translationTarget.trim().isEmpty()) {
            return translationTarget.trim();
        }
        // The reference's default (TranslationPreferences): the phone's own language, normalised
        // into a code the picker lists; a two/three-letter regional device locale lands on its base.
        try {
            String language = java.util.Locale.getDefault().getLanguage();
            return language == null || language.isEmpty() ? "en" : language.toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable e) {
            return "en";
        }
    }

    public static void setTranslationTarget(String target) {
        loaded = true;
        translationTarget = target == null ? "" : target.trim().toLowerCase(java.util.Locale.ROOT);
        save();
    }

    /** {@code google} or {@code gemini}; Google is the no-key path. */
    public static String getTranslationProvider() {
        load();
        return "gemini".equals(translationProvider) ? "gemini" : "google";
    }

    public static void setTranslationProvider(String provider) {
        loaded = true;
        translationProvider = "gemini".equals(provider) ? "gemini" : "google";
        save();
    }

    /** The reader's Gemini key. Never logged, never in a URL — the engine sends it as a header. */
    public static String getGeminiKey() {
        load();
        return geminiKey == null ? "" : geminiKey;
    }

    public static void setGeminiKey(String key) {
        loaded = true;
        geminiKey = key == null ? "" : key.trim();
        save();
    }

    /** Whether every loaded song is translated without asking. */
    public static boolean isTranslateAuto() {
        load();
        return translateAuto;
    }

    public static void setTranslateAuto(boolean value) {
        loaded = true;
        translateAuto = value;
        save();
    }

    /** Whether Genius's human translations ride over the machine pass. */
    public static boolean isHumanTranslation() {
        load();
        return humanTranslation;
    }

    public static void setHumanTranslation(boolean value) {
        loaded = true;
        humanTranslation = value;
        save();
    }

    // --- Equalizer ---------------------------------------------------------------------------

    /** The equalizer's power switch; the engine creates no effect while it is off. */
    public static boolean isEqEnabled() {
        load();
        return eqEnabled;
    }

    public static void setEqEnabled(boolean enabled) {
        loaded = true;
        eqEnabled = enabled;
        save();
    }

    /** The ten band gains; a short or malformed stored line reads as flat from wherever it breaks. */
    public static float[] getEqGains() {
        load();
        float[] out = new float[PlayerEqEngine.BAND_HZ.length];
        if (eqGains != null && !eqGains.isEmpty()) {
            String[] parts = eqGains.split(",");
            for (int i = 0; i < out.length && i < parts.length; i++) {
                try {
                    out[i] = Float.parseFloat(parts[i].trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return out;
    }

    public static void setEqGains(float[] gains) {
        loaded = true;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < PlayerEqEngine.BAND_HZ.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(gains == null || i >= gains.length ? 0f : gains[i]);
        }
        eqGains = sb.toString();
        save();
    }

    public static boolean isEqToneEnabled() {
        load();
        return eqToneEnabled;
    }

    public static float getEqBassDb() {
        load();
        return eqBassDb;
    }

    public static float getEqTrebleDb() {
        load();
        return eqTrebleDb;
    }

    /** The tone pair and its switch land together, the way the engine applies them. */
    public static void setEqTone(float bassDb, float trebleDb, boolean enabled) {
        loaded = true;
        eqBassDb = bassDb;
        eqTrebleDb = trebleDb;
        eqToneEnabled = enabled;
        save();
    }

    public static boolean isEqLimiter() {
        load();
        return eqLimiter;
    }

    public static void setEqLimiter(boolean enabled) {
        loaded = true;
        eqLimiter = enabled;
        save();
    }

    /** The preamp gain ahead of the stages; the curve view's slider owns the value while dragging. */
    public static float getEqPreampDb() {
        load();
        return eqPreampDb;
    }

    public static void setEqPreampDb(float preampDb) {
        loaded = true;
        eqPreampDb = preampDb;
        save();
    }
}
