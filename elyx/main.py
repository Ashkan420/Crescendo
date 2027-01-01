__id__ = "crescendo"
__name__ = "Crescendo"
__description__ = "Expressive music player for exteraGram — synced lyrics, equalizer, karaoke, crossfade"
__author__ = "@dogzushi"
__version__ = "1.0"
__build__ = 1
__icon__ = "crescendoplayer/0"
__app_version__ = ">=12.10.1"
__sdk_version__ = ">=1.4.3.3"

# Phase 164 (the Elyx migration): the payload constants are gone. The dex and every shipped
# payload ride the archive's assets/ directory (refmap.yml points at it), read at load through
# the elyx assets API - no more base64 mega-constant, no more marker substitution at pack time.
# The dunder constants stay: the bridge reads them for setChannelId/setVersionString, the
# release tool rewrites both files (metainfo.yml + these), and the packer fails the cut when
# they disagree. __build__ is NOT an allowed metainfo key - it lives here only, rewritten by
# the release tool as it always did.

import gzip
import traceback
from base_plugin import BasePlugin
from java.nio import ByteBuffer
from dalvik.system import InMemoryDexClassLoader
from org.telegram.messenger import ApplicationLoader
from android_utils import run_on_ui_thread
from ui.settings import Custom, Divider, Header, Input, Selector, SimpleSettingFactory, Switch, Text

# The migration constants (Phase 164): the Elyx engine's id regex has no hyphen, so the dev
# channel's id changed crescendo-dev -> crescendo_dev, and the host's settings store is keyed
# by id - a first Elyx install would start from defaults. The one-time copy in on_plugin_load
# carries the old store over (the migrate_font_mode idiom): copy when the old store holds
# values and the new one does not, then delete the old store's keys. The public id is already
# regex-valid and unchanged, so only the dev line migrates. The Java side needs nothing -
# PlayerConfig.PREFS_NAME is not id-derived and the dex is shared.
MIGRATE_FROM_ID = "crescendo-dev"

# The asset reader (Phase 164). The documented way is the elyx facade (from elyx import
# assets), but on the deployed SDK 1.4.7.2 it is unreachable from plugin code: the facade
# resolves the caller plugin by walking the call stack and matching each frame's filename
# against the engine's plugins_dir with Path.relative_to - and Path.resolve() returns the
# /data/data/... real path while the engine holds /data/user/0/... (the symlink form), so
# every comparison fails and get_caller_plugin() answers None (get_environment raises
# "only available from plugin code"). The module's __file__ sits inside the plugin dir and
# reads fine, so assets are read from disk directly; the facade is still tried first, in
# case a future SDK fixes the resolve mismatch.
def _asset(name):
    try:
        from elyx import assets
        return assets[name].content_bytes()
    except Exception:
        # __file__ is not defined for the exec-loaded module - the code object's own
        # filename is main.py's installed path, which sits in the plugin dir.
        import sys
        return (pathlib.Path(sys._getframe(0).f_code.co_filename).parent / "assets" / name).read_bytes()


import pathlib

# The value each settings row starts from. The defaults match PlayerConfig on the Java side.
# The translation rows and the show flags are not here: they are Java-owned now — the show flags
# since Phase 52 handed them over (the 3-dot toggle and nothing else flips them), the translation
# values since they landed, and the page reads their state through PlayerHook getters at build.
# The online switch, the Wavy progress look switch and the Spicy key left the dict too: the
# first two are retired (the source page's online switch is "at least one source active", and
# Wavy progress survives only as the Effects child), the key moved into the source page and is
# Java-owned now - PlayerConfig holds the value, the organizer edits it.
SETTING_DEFAULTS = {
    "mini_player_dialogs": True,
    # The colored mini's four sections (Phase 118), the Java side's defaults mirrored:
    # all on (the reader's call at the walk's close - the default is fresh installs only;
    # existing installs keep whatever they stored).
    "mini_color_background": True,
    "mini_color_controls": True,
    "mini_color_artist": True,
    "mini_color_track": True,
    # The progress bar's look (Phase 69; walk r2 reordered to the buttons row's shape):
    # 0 the wavy line (the bar's MD3 position), 1 Liquid glass, 2 Frosted glass, 3 the
    # hand-drawn capsule ("Legacy"). Liquid/Frosted/Legacy grey the Effects group's
    # Wavy progress child - the glass bar has no wave to still - while its stored value
    # waits untouched for the style to come back. Phase 151: the fresh-install default is
    # Liquid glass (the reader's release call, 2026-11-19); updating installs keep their
    # stored stop.
    "progress_style": 1,
    # The cover's animation (Phase 116): 0 Sweep (the sheet's own cover - the slide-away-and-fade
    # swipe with the reveal latch), 1 Carousel (the 13.1.1 app's cover view - the page-snap, the
    # peeking neighbour, the tilt, the app's 0.94 pause-shrink) - portrait only. Default Sweep:
    # the carousel is the opt-in, updating installs keep today's behaviour until it is flipped.
    # Phase 151: the fresh-install default is Glass (WIP) (the reader's release call,
    # 2026-11-19); updating installs keep their stored stop.
    "cover_animation": 2,
    # The Canvas master switch (Phase 68, the §O revamp): off means no lookup is ever made —
    # the phase's §G decision (everything OFF), so an upgrade stays inert until the reader
    # flips it. §AR: the master is the feature — the old ambient switch is retired (with it
    # off nothing was ever drawn), and the section's option rows ride the conditional
    # visibility below. §AP: the section rides the Background & Effects page (the walk r1).
    "canvas_enabled": False,
    # §AQ/§AX: the auto-tint drop — while the canvas is up the controls' cover tints
    # deactivate exactly as the two tint switches' OFF does. §AX (the walk r2): the option
    # defaults ON, and the canvas master's flip seeds both options ON.
    "canvas_tint_drop": True,
    # §AS/§AX: the auto-hide option (0 Off / 1 Instant / 2 after 1 s / 3 after 3 s), times
    # measured from the canvas's first frame. Defaults Instant, ON with the master flip.
    "canvas_auto_hide": 1,
    # §AX: the all-clear hidden stop — while the cover is hidden the canvas reads
    # edge-to-edge with no melt cap; the other stops keep their shapes.
    "canvas_ambient_band": 2,
    # §BA: the immersive dock — after 3 s of no touches the title and the progress bar
    # dock to the bottom and the controls fade (the host's immersive shape, the
    # reference's dwell); canvas + cover page only.
    "canvas_immersive": True,
    # The portrait buttons' glass style (Phase 121): 0 Liquid glass — the app's AGSL
    # refraction over the blurred field; 2 Frosted glass — the blur without the shader; 0
    # MD3 — the flat Phase 104 look, first so both style rows read the same (walk r2). The
    # stored stop is the reader's choice; the migration seeds MD3 once (the reader's default
    # call with the tint switch, 2026-11-09 — the flat look opens untouched and glass is a
    # choice), and the Java side demotes the effective answer per failed gate without ever
    # rewriting it. Updating installs keep their stored stop through migrate_style_reorder;
    # either side running first agrees on MD3. Phase 151: the fresh-install default flips
    # to Liquid glass (the reader's release call, 2026-11-19); updating installs keep their
    # stored stop, and the migration's hook-less fallback seeds the same stop now.
    "glass_style": 1,
    # The bar's loaded-amount fill (walk r16): the lighter fill from the playhead to the
    # buffered edge — the wavy buffer zone and the glass family's white creep alike. On is
    # today's behaviour on every style; off leaves the bare bar.
    "bar_loaded_fill": True,
    # The rim override (walk r19): Follow extera rides the host's own glass-edge setting
    # (the pre-r19 behaviour), the other three pin the rim regardless of it. Read at draw.
    "glass_edges": 0,
    # The glass tint switch (walk r10, redefined Phase 146): the buttons' tint toggle — ON
    # keeps the reduced accent on the active dots + the play pill, OFF is the monochrome
    # look. MD3 never reads it — the flat look IS its tint, and both rows hide there.
    "glass_tint": True,
    # The bar's tint toggle (Phase 146): the glass tint split into two show/hide switches.
    # ON is the old tinted bar (the tonal capsule wash + the accent played fill), OFF the
    # monochrome bar. The migration seeds it once from the buttons' tint state, so an
    # updating install keeps the look it had.
    "bar_tint": True,
    # The Effects group (Phase 65B): every row names the effect it keeps, all on, and toggling
    # one off sheds it for battery and heat. perf_framerate stores the row's index; the fps
    # behind it goes through perf_framerate_fps(). Default 60 (the walk's reader call,
    # 2026-11-08: both framerate rows ship at 60 — Display was the pre-walk default).
    "perf_ring": True,
    "perf_progress": True,
    "perf_background": True,
    # "Liquid glass buttons" (Phase 121): off — or the power saver — demotes the effective
    # glass style one rung at draw time, the stored stop untouched.
    "perf_glass_buttons": True,
    "perf_framerate": 1,
    # The Background framerate row (Phase 120): the warp field's own cap, separate from
    # the lyrics surface's — a slow blurred drift reads identically capped. Default 60
    # (the index behind it) per the walk's reader call, matching the lyrics row; the 30
    # the phase shipped with lasted one walk. A recorded divergence from the reference's
    # uncapped vsync either way (a new key, no migration).
    "background_framerate": 1,
    # The Background rhythm stop (Phase 105): 0 off, 1 the tempo orbit, 2 the brightness
    # pulse, 3 Energy (Phase 141, appended — the loudness-flow clock and the breathing
    # zoom; Brightness owns the lift, Energy never touches it). Greyed under Animate
    # background off: every stop modulates the animated field, and with the warp frozen
    # there is nothing to modulate. Phase 151: the fresh-install default is Energy (the
    # reader's release call, 2026-11-19) — the field breathes out of the box, without the
    # brightness lift; updating installs keep their stored stop.
    "background_rhythm": 3,
    # The tempo-follow checkbox (the walk's r2): the warp's entire base speed is the tempo
    # ratio bpm/120 — whatever the selector says, independent of it by design. Default on
    # (the reader's r3 call, overriding the 77a rule on purpose).
    "speed_follows_bpm": True,
    # The Effects group's Scrolling titles children (Phase 70's follow-up): the marquee runs
    # inside the player and outside it (the chat bar and the mini player), one nested switch
    # each, both on; off, those labels go back to the static ellipsized draw.
    "marquee_in_player": True,
    "marquee_outside": True,
    # The Playback section (Phase 77a): @zwylair's zwyCrossfade as our own setting. The master
    # shipped off - the source plugin was on by being installed, and a behaviour-changing
    # default the reader never asked for is not ours to make (PLANS 77, reader decision 2).
    # Phase 151: the fresh-install default flips to on (the reader's release call,
    # 2026-11-19) - a release install is a deliberate ask, so the crossfade opens live;
    # updating installs keep their stored value.
    "crossfade_enabled": True,
    "crossfade_auto_sec": 5,
    "crossfade_manual_sec": 1,
    "crossfade_curve": 0,
    # The normalizer (Phase 77b): @zwylair's zwyVolumeNormalizer as our own setting, the same
    # off-by-default divergence as the crossfade. The offset is stored as raw dB and mapped to
    # its stop at read (the source's get_offset_index), so a stale value degrades to the closest
    # stop instead of breaking.
    "normalizer_enabled": False,
    "normalizer_offset_db": 0,
    "normalizer_leveling": True,
    # The lyric face (Phase 99): one slider, three stops — 0 Off (the phone's own family
    # everywhere, the old switch-off), 1 Full (the shipped faces on the whole page's text),
    # 2 Lyrics only (the shipped faces on the lyrics alone, everything before 1.12.203 drew
    # this way). Default Full per the original ask.
    "lyrics_font_mode": 1,
    "lyrics_glow": True,
    "lyrics_show_source": False,
    "lyrics_credits": True,
    "lyrics_distance_blur": True,
    "lyrics_blur_strength": 100,
    "lyrics_keep_finished_white": True,
    "lyrics_original_word_motion": False,
    "lyrics_fold_background": True,
    "lyrics_scroll_lead": 0,
    "lyrics_scroll_style": 2,
    # The staggered scroll (Phase 128): on by default - the app's own look the reader asked for.
    "lyrics_staggered_scroll": True,
    # The background style stop (Phase 132, renumbered at walk r1): 0 Fluid (the warp, the
    # default so the look survives the scope retirement), 1 MD3 (the app's flat tone), 2
    # Amoled. The codes match the slide row's indexes; the first cut's System stop died at
    # the walk — the sheet's surface is palette-themed and it drew exactly what MD3 draws.
    "background_style": 0,
    # The Fluid-only dimness percent (Phase 132): the old Phase 79 veil back as a reader
    # choice, 80 the "clearly dark, never full black" cap, 0 the app-exact look.
    "background_dim": 0,
    "lyrics_static_autoscroll": True,
}

# Early scroll: the reference's slider runs 0-800 ms and is off by default; these are the steps the
# settings row offers, in milliseconds.
SCROLL_LEAD_MS = (0, 150, 250, 400, 600)


def background_style(value):
    """The background's style stop: 0 Fluid, 1 MD3, 2 Amoled.

    The old per-page scope retired with Phase 132 - a stop either works or it does not, the
    reader's call - and the migrations map the retired keys onto this one. The first cut's
    System stop died at walk r1: the sheet's surface is palette-themed, so it drew exactly
    what MD3 draws.
    """
    try:
        value = int(value)
    except (TypeError, ValueError):
        return 0
    return max(0, min(value, 2))


def background_dim(value):
    """The Fluid field's dimness percent. The 80 cap is the range itself, so no stored value
    above it can exist to clamp - the clamp still answers a hand-edited store."""
    try:
        value = int(value)
    except (TypeError, ValueError):
        return 0
    return max(0, min(value, 80))


def scroll_style(value):
    """The scroll style index the Java side expects: 0 glide, 1 smooth, 2 Apple Music."""
    try:
        value = int(value)
    except (TypeError, ValueError):
        return 2
    return max(0, min(value, 2))


def scroll_lead_ms(index):
    """The milliseconds behind an index of the Early scroll row."""
    try:
        index = int(index)
    except (TypeError, ValueError):
        return 0
    return SCROLL_LEAD_MS[max(0, min(index, len(SCROLL_LEAD_MS) - 1))]


# The PlayerHook setter each switch writes through, and the type it takes. The translation
# settings are not here: they are Java-owned and handled by their own on_setting_changed branch,
# so a plugin load never pushes them (a push would invalidate the engine's in-flight pass for
# nothing).
SETTING_SETTERS = {
    "mini_player_dialogs": ("setMiniPlayerDialogs", bool),
    # The colored mini's sections (Phase 118) - the same flip story as the master.
    "mini_color_background": ("setMiniColorBackground", bool),
    "mini_color_controls": ("setMiniColorControls", bool),
    "mini_color_artist": ("setMiniColorArtist", bool),
    "mini_color_track": ("setMiniColorTrack", bool),
    # The Background rhythm pair (Phase 151, the restore report): the ONLY keys with a Java
    # pref that rode no bridge at all — the host's own settings-restore wipes the Python
    # store (PluginsController.clearPluginSettingsPreferences) and the reload's push loop
    # then converges every bridged key, but these two kept their live Java stop (the
    # reader's Brightness-after-restore). Bridging them makes a restore reach Java too;
    # the row's Java-truth read stays as the display.
    "background_rhythm": ("setLyricsBackgroundRhythm", int),
    "speed_follows_bpm": ("setSpeedFollowsBpm", bool),
    "progress_style": ("setProgressStyle", int),
    # The buttons' glass style (Phase 121): the slide row pushes it live too.
    "glass_style": ("setGlassStyle", int),
    # The glass tint switch (walk r10, the buttons' toggle since Phase 146): a draw-time
    # read on the Java side, the re-ink rides setGlassTintEnabled's onConfigChanged pass.
    "glass_tint": ("setGlassTintEnabled", bool),
    # The bar's tint toggle (Phase 146): the bar's capsule and fill read it at draw time,
    # the flip re-inks through setBarTintEnabled's onConfigChanged pass.
    "bar_tint": ("setBarTintEnabled", bool),
    # The bar's loaded-amount fill (walk r16): a draw-time read on every style.
    "bar_loaded_fill": ("setBarLoadedFill", bool),
    # The rim override (walk r19): a draw-time read in the fills, the flip re-inks live.
    "glass_edges": ("setGlassEdges", int),
    "perf_ring": ("setPerfRing", bool),
    "perf_progress": ("setPerfProgress", bool),
    "perf_background": ("setPerfBackground", bool),
    "perf_glass_buttons": ("setPerfGlassButtons", bool),
    "marquee_in_player": ("setMarqueeInPlayer", bool),
    "marquee_outside": ("setMarqueeOutside", bool),
    "crossfade_enabled": ("setCrossfadeEnabled", bool),
    "crossfade_auto_sec": ("setCrossfadeAutoSec", int),
    "crossfade_manual_sec": ("setCrossfadeManualSec", int),
    "crossfade_curve": ("setCrossfadeCurve", int),
    # The normalizer's three (Phase 77b): the flip drives PlayerNormalizer.setEnabled, the
    # offset/leveling land through its settingsVersion bump.
    "normalizer_enabled": ("setNormalizerEnabled", bool),
    "normalizer_offset_db": ("setNormalizerOffsetDb", int),
    "normalizer_leveling": ("setNormalizerLeveling", bool),
    # The Use Apple font slider's one value (Phase 99): Off / Full / Lyrics only.
    "lyrics_font_mode": ("setLyricsFontMode", int),
    # The cover's animation machine (Phase 116): Current / App.
    "cover_animation": ("setCoverAnimation", int),
    # The Canvas master switch (Phase 68, the §O revamp): the finder's only gate, checked
    # again at network time, so off keeps every canvas request off the phone.
    "canvas_enabled": ("setCanvasEnabled", bool),
    # §AQ: the auto-tint drop (the flip re-inks the open sheet's tint surfaces at once).
    "canvas_tint_drop": ("setCanvasTintDrop", bool),
    # §AS: the auto-hide's option (0 Off / 1 Instant / 2 after 1 s / 3 after 3 s); the option
    # arms at the next canvas start, so no live apply is needed.
    "canvas_auto_hide": ("setCanvasAutoHide", int),
    # §AX: the all-clear hidden stop (the melt cap reads the pref live at draw).
    "canvas_ambient_band": ("setCanvasAmbientBand", int),
    # §BA: the immersive dock (the flip un-docks or re-arms through the sheet).
    "canvas_immersive": ("setCanvasImmersive", bool),
    "lyrics_glow": ("setLyricsGlow", bool),
    "lyrics_show_source": ("setLyricsShowSource", bool),
    "lyrics_credits": ("setLyricsShowCredits", bool),
    "lyrics_distance_blur": ("setLyricsDistanceBlur", bool),
    "lyrics_blur_strength": ("setLyricsBlurStrength", int),
    "lyrics_keep_finished_white": ("setLyricsKeepFinishedWhite", bool),
    "lyrics_original_word_motion": ("setLyricsOriginalWordMotion", bool),
    "lyrics_fold_background": ("setLyricsFoldBackground", bool),
    "lyrics_staggered_scroll": ("setLyricsStaggeredScroll", bool),
    "lyrics_static_autoscroll": ("setLyricsStaticAutoScroll", bool),
}


# --- The Effects group (Phase 65B) --------------------------------------------------------------

# The six checkbox children in their expansion order: each names the effect it keeps, so off
# sheds it. Distance blur and Glow keep their old keys - only their rows moved in from the
# Lyrics section. The Framerate selector and the blur slider follow the children in the
# expansion and are not counted by the parent's "{on}/6".
PERF_CHILDREN = (
    ("perf_ring", "Wavy ring"),
    ("perf_progress", "Wavy progress"),
    ("perf_background", "Animate background"),
    ("perf_glass_buttons", "Liquid glass buttons"),
    ("lyrics_distance_blur", "Distance blur"),
    ("lyrics_glow", "Glow"),
)

# The Scrolling titles group nested inside the Effects expansion (Phase 70's follow-up): one
# switch per surface, in the player and outside it. Its own expandable row with its own
# counter; the Effects master's switch flips only its five direct children above.
MARQUEE_CHILDREN = (
    ("marquee_in_player", "In the player"),
    ("marquee_outside", "Outside the player"),
)

# The colored mini player's four sections (Phase 118): the one tint switch split the reader's
# way - the background wash, the controls' accent, the artist line (derived one secondary-
# text step below the controls on the Java side, chroma uncapped) and the track title (the
# controls' color). All four ship on (the reader's call at the walk's close).
MINI_COLOR_CHILDREN = (
    ("mini_color_background", "Background tint"),
    ("mini_color_controls", "Controls"),
    ("mini_color_artist", "Artist"),
    ("mini_color_track", "Track"),
)

# The Framerate row's items and the fps behind each index; 0 means Display - the surface
# follows the panel's own refresh rate with no gate at all.
PERF_FPS_ITEMS = ("Display", "60 fps", "40 fps", "30 fps")
PERF_FPS_VALUES = (0, 60, 40, 30)


def perf_framerate_fps(index):
    """The fps a Framerate row index pushes to Java; anything odd lands uncapped."""
    try:
        index = int(index)
    except (TypeError, ValueError):
        return 0
    return PERF_FPS_VALUES[max(0, min(index, len(PERF_FPS_VALUES) - 1))]


# The Background framerate row's items (Phase 120), the same stops as the lyrics
# Framerate above; 0 means Display - the warp follows the panel's refresh rate.
BACKGROUND_FPS_ITEMS = ("Display", "60 fps", "40 fps", "30 fps")
BACKGROUND_FPS_VALUES = (0, 60, 40, 30)


def background_framerate_fps(index):
    """The fps a Background framerate row index pushes to Java; anything odd lands uncapped."""
    try:
        index = int(index)
    except (TypeError, ValueError):
        return 0
    return BACKGROUND_FPS_VALUES[max(0, min(index, len(BACKGROUND_FPS_VALUES) - 1))]


def _power_saving():
    """Telegram's own power saving (Settings - Chats - Animations), as the host holds it.

    While it is applied every effect reads off at draw time (PlayerConfig.effectOn) and the
    frame cap applies, so the page only renders the children greyed-off and deaf to taps -
    nothing is written, and the reader's own values come back the moment power saving ends.
    """
    try:
        from org.telegram.messenger import LiteMode
        return bool(LiteMode.isPowerSaverApplied())
    except Exception:
        return False


def _distance_blur_on(plugin):
    """Whether the blur slider may respond: its own switch, unless power saving has the say."""
    return bool(plugin.get_setting("lyrics_distance_blur", True)) and not _power_saving()




# How each line of the log is tinted, by the level letter it starts with. A miss is detail and
# stays grey; a hit and the answer are green; a provider that was off or broken is amber or red.
# These are ARGB, so they are above 0x7fffffff: stray Chaquopy hands a Python int to Java as a
# 64-bit value and Java refuses to narrow it ("value too large to convert to int32_t"), which is
# why the Logs page threw on its first span and never opened. They go through _signed_color.
LOG_COLORS = {
    "I": 0xFF34C759,
    "W": 0xFFE0A030,
    "E": 0xFFFF453A,
}


def _signed_color(value):
    """An ARGB literal as the signed 32-bit int a Java colour parameter expects."""
    return value - 0x100000000 if value > 0x7FFFFFFF else value


# --- Colour and metrics helpers for the hand-built settings blocks -----------------------------
#
# The factories below are built once, at module level, because the SDK keeps every factory it is
# handed alive until the plugin unloads; building one per create_settings() call leaks.

_ACTIVE_PLUGIN = None


def _dp(value):
    from org.telegram.messenger import AndroidUtilities
    return AndroidUtilities.dp(value)


def _text_color():
    """The settings list's primary text colour; a bare TextView would keep the platform default."""
    from org.telegram.ui.ActionBar import Theme
    return Theme.getColor(Theme.key_windowBackgroundWhiteBlackText)


def _hint_color():
    from org.telegram.ui.ActionBar import Theme
    return Theme.getColor(Theme.key_windowBackgroundWhiteGrayText)


def _create_logs_view(context, list_view, current_account, class_guid, resources_provider):
    """A fresh log block for each attach; see build_logs_page for why this is not a fixed view."""
    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return None
    return plugin.build_logs_view()


def _bind_logs_view(view, item, divider, adapter, list_view):
    """Rebuilds the block in place, so a recycled row shows the current buffer."""
    plugin = _ACTIVE_PLUGIN
    if plugin is None or view is None or not hasattr(view, "setText"):
        return
    fresh = plugin.build_logs_view()
    view.setText(fresh.getText())


LogsFactory = SimpleSettingFactory(_create_logs_view, _bind_logs_view)


# --- The Blur strength slider ------------------------------------------------------------------
#
# The SDK has no Slider row (plugin-settings.md's Supported Controls), so the row is Telegram's
# own SeekBarView under a title/value pair, through SimpleSettingFactory - the shape the other
# plugins' sliders use. The factory is built once at module level for the same reason as the
# logs one; only the per-attach delegate goes into _BLUR_SLIDER_REFS, cleared when the page is
# rebuilt, so a recycled row's callback outlives create_view.

_BLUR_SLIDER_REFS = []


def _blur_slider_current(plugin):
    """The stored percent, clamped: a hand-edited or partial value must not widen the ladder."""
    try:
        value = int(plugin.get_setting("lyrics_blur_strength", 100))
    except (TypeError, ValueError):
        value = 100
    return max(0, min(100, value))


def _blur_slider_text(value):
    return "%d %%" % value


def _apply_blur_slider_state(view, on):
    """The slider's dead look while Distance blur is effectively off.

    The page reuses factory rows on a rebuild, so this runs from bind as well as create -
    1.12.109 greyed the row only at create time, and a recycled one went deaf without ever
    changing colour. Grey texts, a deaf bar and a dimmed row; the value underneath is kept.
    """
    try:
        from org.telegram.ui.ActionBar import Theme
        black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText)
        blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText)
        gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText)
        row = view.getChildAt(0)
        row.getChildAt(0).setTextColor(black if on else gray)
        row.getChildAt(1).setTextColor(blue if on else gray)
        seek = view.getChildAt(1)
        seek.setEnabled(on)
        view.setAlpha(1.0 if on else 0.55)
    except Exception:
        pass


def _create_blur_slider_view(context, list_view, current_account, class_guid, resources_provider):
    from android.view import Gravity
    from android.widget import LinearLayout, TextView
    from android.util import TypedValue
    from org.telegram.messenger import AndroidUtilities
    from org.telegram.ui.ActionBar import Theme
    from org.telegram.ui.Components import LayoutHelper, SeekBarView
    from java import dynamic_proxy, jclass

    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return None

    def color(key):
        if resources_provider is not None:
            return Theme.getColor(key, resources_provider)
        return Theme.getColor(key)

    def text_view(string, size_dp, paint_color, bold=False):
        view = TextView(context)
        view.setText(str(string))
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, int(size_dp))
        view.setTextColor(paint_color)
        if bold:
            view.setTypeface(AndroidUtilities.bold())
        return view

    root = LinearLayout(context)
    root.setOrientation(LinearLayout.VERTICAL)
    root.setPadding(AndroidUtilities.dp(21), AndroidUtilities.dp(10),
                    AndroidUtilities.dp(21), AndroidUtilities.dp(12))

    # The slider lives under Distance blur in the Effects expansion and is dead while blur is
    # effectively off (the switch, or power saving): _apply_blur_slider_state owns the look.
    on = _distance_blur_on(plugin)

    row = LinearLayout(context)
    row.setOrientation(LinearLayout.HORIZONTAL)
    row.setGravity(Gravity.CENTER_VERTICAL)
    title = text_view("Blur strength", 16, color(Theme.key_windowBackgroundWhiteBlackText))
    row.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0))
    value_view = text_view(_blur_slider_text(_blur_slider_current(plugin)), 14,
                           color(Theme.key_windowBackgroundWhiteBlueText), True)
    row.addView(value_view, LayoutHelper.createLinear(-2, -2))
    root.addView(row, LayoutHelper.createLinear(-1, -2))

    seek = SeekBarView(context, resources_provider)
    seek.setReportChanges(True)
    try:
        seek.setColors(color(Theme.key_switchTrack),
                       color(Theme.key_windowBackgroundWhiteBlueText))
    except Exception:
        # Older SeekBarView builds sign setColors differently; the bar then keeps its defaults.
        pass
    root.addView(seek, LayoutHelper.createLinear(-1, 38, 0, 2, 0, 0, 0))
    _apply_blur_slider_state(root, on)

    Delegate = jclass("org.telegram.ui.Components.SeekBarView$SeekBarViewDelegate")

    class _Delegate(dynamic_proxy(Delegate)):
        def onSeekBarDrag(self, stop, progress):
            if not _distance_blur_on(plugin):
                return
            value = max(0, min(100, int(round(100.0 * float(progress)))))
            value_view.setText(_blur_slider_text(value))
            plugin.set_setting("lyrics_blur_strength", value)
            # Straight through the hook rather than on_setting_changed: a look value needs the
            # open panel re-applied, not a lookup refresh.
            plugin.push("setLyricsBlurStrength", value)

        def onSeekBarPressed(self, pressed):
            return None

        def getContentDescription(self):
            return "Blur strength: %s" % _blur_slider_text(_blur_slider_current(plugin))

        def getStepsCount(self):
            return 100

        def needVisuallyDivideSteps(self):
            return False

    delegate = _Delegate()
    _BLUR_SLIDER_REFS.append(delegate)
    seek.setDelegate(delegate)
    return root


def _bind_blur_slider_view(view, item, divider, adapter, list_view):
    """A recycled row shows the stored value again, bar included, without animating."""
    plugin = _ACTIVE_PLUGIN
    if plugin is None or view is None:
        return
    value = _blur_slider_current(plugin)
    try:
        view.getChildAt(0).getChildAt(1).setText(_blur_slider_text(value))
        view.getChildAt(1).setProgress(value / 100.0)
    except Exception:
        pass
    _apply_blur_slider_state(view, _distance_blur_on(plugin))


BlurSliderFactory = SimpleSettingFactory(_create_blur_slider_view, _bind_blur_slider_view,
                                         is_clickable=False, is_shadow=False)


# --- The Background dimness slider (Phase 132) ---------------------------------------------------
#
# The Blur-strength SeekBarView shape again, one section over: the Fluid field's dimness, 0-80,
# where 0 is the app-exact Phase 79 look and 80 is "clearly dark, never full black". The row
# greys and goes deaf under every stop but Fluid — the dim is a property of that stop, and the
# grey rule reads the Java style live (the two-store lesson), from bind as well as create so a
# recycled row re-greys with the page (the 1.12.109 lesson).

_DIM_SLIDER_REFS = []


def _dim_slider_current(plugin):
    """The stored percent, clamped: a hand-edited or partial value must not pass the cap."""
    try:
        value = int(plugin.get_setting("background_dim",
                                       SETTING_DEFAULTS["background_dim"]))
    except (TypeError, ValueError):
        value = SETTING_DEFAULTS["background_dim"]
    return max(0, min(80, value))


def _dim_slider_text(value):
    return "%d %%" % value


def _apply_dim_slider_state(view, on):
    """The slider's dead look while the style is not Fluid — the blur-slider's exact shape,
    run from bind as well as create; the value underneath is kept."""
    try:
        from org.telegram.ui.ActionBar import Theme
        black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText)
        blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText)
        gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText)
        row = view.getChildAt(0)
        row.getChildAt(0).setTextColor(black if on else gray)
        row.getChildAt(1).setTextColor(blue if on else gray)
        seek = view.getChildAt(1)
        seek.setEnabled(on)
        view.setAlpha(1.0 if on else 0.55)
    except Exception:
        pass


def _create_dim_slider_view(context, list_view, current_account, class_guid, resources_provider):
    from android.view import Gravity
    from android.widget import LinearLayout, TextView
    from android.util import TypedValue
    from org.telegram.messenger import AndroidUtilities
    from org.telegram.ui.ActionBar import Theme
    from org.telegram.ui.Components import LayoutHelper, SeekBarView
    from java import dynamic_proxy, jclass

    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return None

    def color(key):
        if resources_provider is not None:
            return Theme.getColor(key, resources_provider)
        return Theme.getColor(key)

    def text_view(string, size_dp, paint_color, bold=False):
        view = TextView(context)
        view.setText(str(string))
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, int(size_dp))
        view.setTextColor(paint_color)
        if bold:
            view.setTypeface(AndroidUtilities.bold())
        return view

    root = LinearLayout(context)
    root.setOrientation(LinearLayout.VERTICAL)
    root.setPadding(AndroidUtilities.dp(21), AndroidUtilities.dp(10),
                    AndroidUtilities.dp(21), AndroidUtilities.dp(12))

    on = _background_style_is_fluid(plugin)

    row = LinearLayout(context)
    row.setOrientation(LinearLayout.HORIZONTAL)
    row.setGravity(Gravity.CENTER_VERTICAL)
    title = text_view("Background dimness", 16, color(Theme.key_windowBackgroundWhiteBlackText))
    row.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0))
    value_view = text_view(_dim_slider_text(_dim_slider_current(plugin)), 14,
                           color(Theme.key_windowBackgroundWhiteBlueText), True)
    row.addView(value_view, LayoutHelper.createLinear(-2, -2))
    root.addView(row, LayoutHelper.createLinear(-1, -2))

    seek = SeekBarView(context, resources_provider)
    seek.setReportChanges(True)
    try:
        seek.setColors(color(Theme.key_switchTrack),
                       color(Theme.key_windowBackgroundWhiteBlueText))
    except Exception:
        # Older SeekBarView builds sign setColors differently; the bar then keeps its defaults.
        pass
    root.addView(seek, LayoutHelper.createLinear(-1, 38, 0, 2, 0, 0, 0))
    _apply_dim_slider_state(root, on)

    Delegate = jclass("org.telegram.ui.Components.SeekBarView$SeekBarViewDelegate")

    class _Delegate(dynamic_proxy(Delegate)):
        def onSeekBarDrag(self, stop, progress):
            if not _background_style_is_fluid(plugin):
                return
            value = max(0, min(80, int(round(80.0 * float(progress)))))
            value_view.setText(_dim_slider_text(value))
            plugin.set_setting("background_dim", value)
            # Straight through the hook: the fields re-alpha live, no rebuild, no refetch.
            plugin.push("setBackgroundDim", value)

        def onSeekBarPressed(self, pressed):
            return None

        def getContentDescription(self):
            return "Background dimness: %s" % _dim_slider_text(_dim_slider_current(plugin))

        def getStepsCount(self):
            return 80

        def needVisuallyDivideSteps(self):
            return False

    delegate = _Delegate()
    _DIM_SLIDER_REFS.append(delegate)
    seek.setDelegate(delegate)
    return root


def _bind_dim_slider_view(view, item, divider, adapter, list_view):
    """A recycled row shows the stored value again, bar included, without animating."""
    plugin = _ACTIVE_PLUGIN
    if plugin is None or view is None:
        return
    value = _dim_slider_current(plugin)
    try:
        view.getChildAt(0).getChildAt(1).setText(_dim_slider_text(value))
        view.getChildAt(1).setProgress(value / 80.0)
    except Exception:
        pass
    _apply_dim_slider_state(view, _background_style_is_fluid(plugin))


DimSliderFactory = SimpleSettingFactory(_create_dim_slider_view, _bind_dim_slider_view,
                                        is_clickable=False, is_shadow=False)


# --- The Background rhythm row (Phase 105) -------------------------------------------------------
#
# The Effects group's Off / Speed / Brightness / Energy picker. The SDK's Selector row cannot grey (no
# enabled flag, and the host jar has no UItem.asSelector — the Phase 99 finding), so the row is
# the blur-slider's SimpleSettingFactory shape: a title/value pair, a tap opening the SDK's
# AlertDialogBuilder picker. Greyed under power saving or Animate background off — both stops
# modulate the animated field, and with the warp frozen there is nothing to modulate; the
# stored value waits untouched for the switch to come back (the Wavy-progress child's rule).
# The Energy stop (Phase 141) is APPENDED, never inserted: item order is storage, so every
# stored index on every device stays the stop it was saved as.

BACKGROUND_RHYTHM_LABELS = ("Off", "Speed", "Brightness", "Energy")

_RHYTHM_ROW_REFS = []

# The live value views, one per attach: the settings list is built once and reused across
# opens (the Phase 99 lesson), so a pick must write the label itself — the blur slider's drag
# does exactly that with its own value view. Cleared with the row refs on a page rebuild.
_RHYTHM_VALUE_REFS = []


def _background_rhythm_current(plugin):
    """The live stop, clamped: a hand-edited or partial value must not widen the row.

    Read from the JAVA side first (the glass-tint lock's shape, the r15 walk's two-store
    lesson): the Java pref is what the surfaces run from, and the Python store resets
    independently of it — the Phase 151 report was exactly that divergence showing through
    this row: the store said Off while a walk's Brightness pref still drove the surge, and
    the pick's same-value early-return below kept a re-pick of Off from ever reaching Java.
    A read failure falls back to the Python store (the old shape) rather than locking the
    row. Since the restore report the pair also rides SETTING_SETTERS, so the load-time
    push converges the stores after a host-side settings restore too; the Java-first read
    stays the display either way.
    """
    try:
        return max(0, min(3, int(plugin.invoke_hook("getBackgroundRhythm"))))
    except Exception:
        pass
    try:
        value = int(plugin.get_setting("background_rhythm",
                                       SETTING_DEFAULTS["background_rhythm"]))
    except (TypeError, ValueError):
        value = SETTING_DEFAULTS["background_rhythm"]
    return max(0, min(3, value))


def _background_style_is_fluid(plugin):
    """Whether the stored style stop is Fluid (0) — the only stop with a warp to feature.

    Read from the JAVA side (the glass-tint lock's shape, the r15 walk's two-store lesson):
    the Java pref is what the surfaces draw from, so a Python store reset must not re-grey a
    live row. A read failure leaves the gate open rather than locked.
    """
    try:
        return int(plugin.invoke_hook("getBackgroundStyle")) == 0
    except Exception:
        return True


def _background_rhythm_row_on(plugin):
    """Whether the row is live: power saving runs nothing, a still field has no beat, and the
    beat features are warp features — any style but Fluid sleeps them (Phase 132)."""
    return (not _power_saving()
            and bool(plugin.get_setting("perf_background",
                                        SETTING_DEFAULTS["perf_background"]))
            and _background_style_is_fluid(plugin))


def _apply_rhythm_row_state(view, on):
    """The row's dead look — the blur-slider's exact shape: both texts recolored each way,
    the row dimmed, taps refused in the picker."""
    try:
        from org.telegram.ui.ActionBar import Theme
        black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText)
        blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText)
        gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText)
        row = view.getChildAt(0)
        row.getChildAt(0).setTextColor(black if on else gray)
        row.getChildAt(1).setTextColor(blue if on else gray)
        view.setAlpha(1.0 if on else 0.55)
    except Exception:
        pass


def _toggle_speed_follows_bpm(plugin):
    """The tempo-follow checkbox's flip: store (with the page reload the Effects children use
    — the list is built once and reused, so the checkmark only re-renders through a reload,
    the Phase 99 lesson twice over) and push.

    The flip's basis is the JAVA side (Phase 151, the rhythm row's two-store fix): the
    checkbox's push and the load-time push are the Java pref's only writers, so a
    store-read flip could re-write the value the surfaces already live with.
    """
    if not _background_rhythm_row_on(plugin):
        return
    hooked = plugin.invoke_hook("isSpeedFollowsBpm")
    if hooked is None:
        current = bool(plugin.get_setting("speed_follows_bpm",
                                          SETTING_DEFAULTS["speed_follows_bpm"]))
    else:
        current = bool(hooked)
    value = not current
    plugin.set_setting("speed_follows_bpm", value, reload_settings=True)
    plugin.push("setSpeedFollowsBpm", bool(value))


def _background_rhythm_pick(value):
    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return
    value = max(0, min(3, int(value)))
    if value == _background_rhythm_current(plugin):
        return
    plugin.set_setting("background_rhythm", value)
    # The row's own label is a view the page reuses across opens, so it cannot wait for a
    # rebind (the walk's first round: the text only moved after a close-and-open).
    label = BACKGROUND_RHYTHM_LABELS[value]
    for view in _RHYTHM_VALUE_REFS:
        try:
            view.setText(label)
        except Exception:
            pass
    # Straight through the hook rather than on_setting_changed: the mode reaches the open
    # panel's next frame and the feed's gate directly, no lookup refresh involved.
    plugin.push("setLyricsBackgroundRhythm", value)


def _create_rhythm_row_view(context, list_view, current_account, class_guid, resources_provider):
    from android.view import Gravity
    from android.widget import LinearLayout, TextView
    from android.util import TypedValue
    from org.telegram.messenger import AndroidUtilities
    from org.telegram.ui.ActionBar import Theme
    from org.telegram.ui.Components import LayoutHelper
    from java import dynamic_proxy, jclass

    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return None

    def color(key):
        if resources_provider is not None:
            return Theme.getColor(key, resources_provider)
        return Theme.getColor(key)

    def text_view(string, size_dp, paint_color, bold=False):
        view = TextView(context)
        view.setText(str(string))
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, int(size_dp))
        view.setTextColor(paint_color)
        if bold:
            view.setTypeface(AndroidUtilities.bold())
        return view

    root = LinearLayout(context)
    root.setOrientation(LinearLayout.VERTICAL)
    root.setPadding(AndroidUtilities.dp(21), AndroidUtilities.dp(10),
                    AndroidUtilities.dp(21), AndroidUtilities.dp(12))

    row = LinearLayout(context)
    row.setOrientation(LinearLayout.HORIZONTAL)
    row.setGravity(Gravity.CENTER_VERTICAL)
    row.setClickable(True)
    title = text_view("Background rhythm", 16, color(Theme.key_windowBackgroundWhiteBlackText))
    row.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0))
    value_view = text_view(BACKGROUND_RHYTHM_LABELS[_background_rhythm_current(plugin)], 14,
                           color(Theme.key_windowBackgroundWhiteBlueText), True)
    row.addView(value_view, LayoutHelper.createLinear(-2, -2))
    _RHYTHM_VALUE_REFS.clear()
    _RHYTHM_VALUE_REFS.append(value_view)
    root.addView(row, LayoutHelper.createLinear(-1, -2))

    def open_picker(_view):
        # A dead row's taps land nowhere: power saving runs nothing, and under Animate
        # background off the stored value only comes back with the switch.
        if not _background_rhythm_row_on(plugin):
            return
        from client_utils import get_last_fragment
        from ui.alert import AlertDialogBuilder
        fragment = get_last_fragment()
        activity = fragment.getParentActivity() if fragment is not None else None
        if activity is None:
            return
        builder = AlertDialogBuilder(activity)
        builder.set_title("Background rhythm")
        builder.set_items(list(BACKGROUND_RHYTHM_LABELS),
                          lambda bld, which: _background_rhythm_pick(which))
        builder.set_negative_button("Cancel", lambda bld, which: bld.dismiss())
        builder.show()

    ClickListener = jclass("android.view.View$OnClickListener")

    class _Click(dynamic_proxy(ClickListener)):
        def onClick(self, view):
            open_picker(view)

    click = _Click()
    _RHYTHM_ROW_REFS.append(click)
    row.setOnClickListener(click)
    _apply_rhythm_row_state(root, _background_rhythm_row_on(plugin))
    return root


def _bind_rhythm_row_view(view, item, divider, adapter, list_view):
    """A recycled row shows the stored stop again and re-reads its dead look."""
    plugin = _ACTIVE_PLUGIN
    if plugin is None or view is None:
        return
    try:
        view.getChildAt(0).getChildAt(1).setText(
            BACKGROUND_RHYTHM_LABELS[_background_rhythm_current(plugin)])
    except Exception:
        pass
    _apply_rhythm_row_state(view, _background_rhythm_row_on(plugin))


RhythmRowFactory = SimpleSettingFactory(_create_rhythm_row_view, _bind_rhythm_row_view,
                                        is_clickable=False, is_shadow=False)


# --- The inline lyrics preview (Phase 100) --------------------------------------------------------
#
# A fixed-height row of the real renderer playing a Homecoming slice on loop: the reader's shape
# after the first cut floated as a window over the page - shorter, part of the list, and scrolled
# and tap-seeked like the player it demonstrates. The view is pure Java (the fake clock, the
# palette and the attach-cycle run-gates all live in LyricsPreviewView); Python only hands it the
# row slot. The factory is built once, at module level, like every other factory here.

def _create_preview_view(context, list_view, current_account, class_guid, resources_provider):
    """Builds the preview row's shell and has Java fill it; the shell is always returned.

    The shell indirection (1.12.256): the dex-loaded view class never crosses into Python -
    Chaquopy binds its class wrappers to the first classloader that served a name, so after
    any in-process reload (every DevServer write is one) a direct return answered "cannot
    create proxy from instance" and the row went empty or, before 1.12.255, crashed the
    adapter. A plain FrameLayout is an app-loader class no reload can poison; a populate
    failure leaves an empty shell - the page loses the preview, not the process.
    """
    from android.view import ViewGroup
    from android.widget import FrameLayout
    shell = FrameLayout(context)
    shell.setLayoutParams(ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    plugin = _ACTIVE_PLUGIN
    if plugin is not None:
        try:
            plugin.invoke_hook("populateLyricsPreview", shell)
        except Exception as e:
            plugin.log(f"[Crescendo] Could not build the lyrics preview: {e}")
    return shell


def _bind_preview_view(view, item, divider, adapter, list_view):
    """Re-applies the look on rebind through the shell hook, so a recycled row catches up with
    every knob from PlayerConfig and the dex-loaded class still never reaches Python."""
    if view is not None:
        plugin = _ACTIVE_PLUGIN
        if plugin is not None:
            try:
                plugin.invoke_hook("applyLyricsPreview", view)
            except Exception:
                pass


PreviewFactory = SimpleSettingFactory(_create_preview_view, _bind_preview_view,
                                      is_clickable=False, is_shadow=False)


# --- The launcher's hero header (Phase 152) -------------------------------------------------------
#
# The launcher's first row: the plugin icon playing its one flip cycle (full → flip → blank
# tile → wave rebirth → full), "Crescendo" singing the panel's letter-by-letter lift once, and
# the running version under it — all drawn in Java from the shipped artwork's geometry
# (SettingsHeaderView), zero payload, zero runtime assets. The shell is the Phase 256
# indirection again: a plain FrameLayout Java fills, so no dex-loaded class crosses back into
# Python. A build failure logs and leaves the empty shell — the page loses the header row,
# never the six categories.

def _create_header_view(context, list_view, current_account, class_guid, resources_provider):
    from android.view import ViewGroup
    from android.widget import FrameLayout
    shell = FrameLayout(context)
    shell.setLayoutParams(ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    plugin = _ACTIVE_PLUGIN
    if plugin is not None:
        try:
            plugin.invoke_hook("populateSettingsHeader", shell)
        except Exception as e:
            plugin.log(f"[Crescendo] Could not build the settings header: {e}")
    return shell


def _bind_header_view(view, item, divider, adapter, list_view):
    """Re-reads the theme colours, the face and the version string on rebind — the list is
    built once and reused across opens, so a recycled row catches up the way the preview's
    does."""
    if view is not None:
        plugin = _ACTIVE_PLUGIN
        if plugin is not None:
            try:
                plugin.invoke_hook("applySettingsHeader", view)
            except Exception:
                pass


HeaderFactory = SimpleSettingFactory(_create_header_view, _bind_header_view,
                                     is_clickable=False, is_shadow=False)


# --- The Use Apple font slide row (Phase 99) ----------------------------------------------------
#
# One row, three stops: Off / Full / Lyrics only (the reader's simplification of the first
# cut's switch+scope pair, 2026-11-01, refined to the host's own slide control the same
# evening). Off is the phone's own family everywhere — the old switch-off —; Full wears the
# shipped faces on the whole page's text; Lyrics only keeps them on the lyrics alone. The row
# is the host's UItem.asSlideView — its SlideChooseView draws the options above the track and
# snaps to them, so there is no free-rest thumb (the first cut's SeekBarView mapping could
# rest anywhere in Full's half-bar and read Full at two spots) and no value text to keep in
# step: the selected label highlights in place.

FONT_MODE_LABELS = ("Off", "Full", "Lyrics only")


def _font_mode_current(plugin):
    """The stored stop, clamped: a hand-edited or partial value must not widen the row."""
    try:
        value = int(plugin.get_setting("lyrics_font_mode",
                                       SETTING_DEFAULTS["lyrics_font_mode"]))
    except (TypeError, ValueError):
        value = SETTING_DEFAULTS["lyrics_font_mode"]
    return max(0, min(2, value))


def _font_mode_pick(value):
    """The slide row's pick: the stored value, the live-apply, and the item's write-back.

    The page's settings list is built once and reused across opens, so the row rebinds from
    its own UItem — whose intValue was fixed at build time. The pick writes the chosen index
    back into that item (before any early return: even a no-op pick must leave the item
    truthful), or the next open re-shows the stop the row was built with — the reader's
    "visually it goes back to full".
    """
    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return
    value = max(0, min(2, int(value)))
    item = plugin._font_mode_item
    if item is not None:
        item.intValue = value
    if value == _font_mode_current(plugin):
        return
    plugin.set_setting("lyrics_font_mode", value)
    # Straight through the hook rather than on_setting_changed: a look value needs the open
    # panel re-applied, not a lookup refresh.
    plugin.push("setLyricsFontMode", value)


_font_mode_pick_proxy = None


def _font_mode_callback():
    """The Utilities.Callback the slide row calls on a pick, built once for the plugin's life."""
    global _font_mode_pick_proxy
    if _font_mode_pick_proxy is None:
        from java import dynamic_proxy, jclass
        Callback = jclass("org.telegram.messenger.Utilities$Callback")

        class _Pick(dynamic_proxy(Callback)):
            def run(self, value):
                _font_mode_pick(value)

        _font_mode_pick_proxy = _Pick()
    return _font_mode_pick_proxy


# --- The buttons' glass style slide row (Phase 121) ----------------------------------------------
#
# The same one-row SlideChooseView shape as the font row above: MD3 is the flat Phase 104
# look, Liquid glass runs the 13.1.1 app's refraction over the blurred field, Frosted keeps
# the blur without the shader. Walk r2 put MD3 first so both style rows read the same
# (MD3-position first, then the engine stops) — the constant renumber rode the Java side and
# migrate_style_reorder remapped the stored values once. The stored stop is the reader's
# choice — the Java side's effectiveGlassStyle demotes one rung per failed gate (below API 33
# no shader, below 31 no backdrop pipeline, the Effects child off or the power saver, a
# refused shader) and never rewrites it, so the pick survives every fallback that demotes
# what draws.

GLASS_STYLE_LABELS = ("MD3", "Liquid glass", "Frosted glass")


def _glass_style_current(plugin):
    """The stored stop, clamped: a hand-edited or partial value must not widen the row."""
    try:
        value = int(plugin.get_setting("glass_style",
                                       SETTING_DEFAULTS["glass_style"]))
    except (TypeError, ValueError):
        value = SETTING_DEFAULTS["glass_style"]
    return max(0, min(2, value))


def _glass_style_pick(value):
    """The slide row's pick: the stored value, the live re-ink, and the item's write-back.

    The write-back is the font row's 1.12.206 lesson — the settings list is built once and
    reused across opens, so the pick must leave the UItem truthful before any early return,
    or the next open re-shows the stop the row was built with.
    """
    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return
    value = max(0, min(2, int(value)))
    item = plugin._glass_style_item
    if item is not None:
        item.intValue = value
    if value == _glass_style_current(plugin):
        return
    # Straight through the hook like the font row: setGlassStyle re-inks the open sheet's
    # glass surfaces through onConfigChanged and never refetches a lookup. The push rides
    # BEFORE the reload (Phase 146): the rebuilt page's tint-row visibility reads
    # getGlassStyle Java live, so Java must hold the new stop before the rebuild, or the
    # row shows one step behind — the stale-read race the reader's dead refresh rode. The
    # reload still re-creates the page's rows (the r27 lifecycle data: the first-open row
    # is dead-for-clicks until a rebuild).
    plugin.push("setGlassStyle", value)
    plugin.set_setting("glass_style", value, reload_settings=True)


_glass_style_pick_proxy = None


def _glass_style_callback():
    """The Utilities.Callback the slide row calls on a pick, built once for the plugin's life."""
    global _glass_style_pick_proxy
    if _glass_style_pick_proxy is None:
        from java import dynamic_proxy, jclass
        Callback = jclass("org.telegram.messenger.Utilities$Callback")

        class _Pick(dynamic_proxy(Callback)):
            def run(self, value):
                _glass_style_pick(value)

        _glass_style_pick_proxy = _Pick()
    return _glass_style_pick_proxy


# --- The progress bar style slide row (Phase 69; walk r2 gave it the buttons row's shape) --------
#
# The Progress Bar card's Selector became the same SlideChooseView, so both style rows feel
# uniform (the reader's ask) with named checkpoints: Wavy holds the MD3 position (the
# reader: "md3 for the progress would be wavy so on buttons its named md3 and on progress
# its wavy"), then the engine stops, and the hand-drawn capsule reads "Legacy". The
# pick is the glass row's shape verbatim — write-back, push-before-reload (the tint row's
# Java-live visibility reads the stop), the reload, and the Effects child's grey rebuild.

PROGRESS_STYLE_LABELS = ("Wavy", "Liquid glass", "Frosted glass", "Legacy")


def _progress_style_current(plugin):
    """The stored stop, clamped: a hand-edited or partial value must not widen the row."""
    try:
        value = int(plugin.get_setting("progress_style",
                                       SETTING_DEFAULTS["progress_style"]))
    except (TypeError, ValueError):
        value = SETTING_DEFAULTS["progress_style"]
    return max(0, min(3, value))


def _progress_style_pick(value):
    """The slide row's pick — the glass row's shape: write-back, push, reload, rebuild.

    The push rides BEFORE the reload (Phase 146): the rebuilt page's tint-row visibility
    reads getProgressStyle Java live, so Java must hold the new stop before the rebuild.
    The Effects rebuild follows the reload so the Wavy-progress child's grey flips the
    moment the row settles (the whole non-Wavy family has no wave to still).
    """
    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return
    value = max(0, min(3, int(value)))
    item = plugin._progress_style_item
    if item is not None:
        item.intValue = value
    if value == _progress_style_current(plugin):
        return
    plugin.push("setProgressStyle", value)
    plugin.set_setting("progress_style", value, reload_settings=True)
    plugin._perf_rebuild()


_progress_style_pick_proxy = None


def _progress_style_callback():
    """The Utilities.Callback the slide row calls on a pick, built once for the plugin's life."""
    global _progress_style_pick_proxy
    if _progress_style_pick_proxy is None:
        from java import dynamic_proxy, jclass
        Callback = jclass("org.telegram.messenger.Utilities$Callback")

        class _Pick(dynamic_proxy(Callback)):
            def run(self, value):
                _progress_style_pick(value)

        _progress_style_pick_proxy = _Pick()
    return _progress_style_pick_proxy


# --- The tint toggles' live visibility (Phase 146) -----------------------------------------------
#
# The two tint rows show and hide with the style stop they follow (the reader's call: "lets
# just make it show and hide") — the buttons' row on the Liquid/Frosted glass stops, the
# bar's row on the engine stops. The read is Java live per the r15 single-source lesson (the
# pref the surfaces draw from is the truth; the Python store can sit a crash behind it), the
# stored stop is the fallback, and a failed read SHOWS the row — a missing toggle is worse
# than one the reader can see on a demoted surface (the plan's accepted edge).


def _live_style_stop(plugin, hook, store_key, top):
    """The style stop read from the Java side, the store as the fallback, None on failure."""
    try:
        return max(0, min(top, int(plugin.invoke_hook(hook))))
    except Exception:
        pass
    try:
        return max(0, min(top, int(plugin.get_setting(store_key,
                                                      SETTING_DEFAULTS[store_key]))))
    except Exception:
        return None


def _buttons_tint_visible(plugin):
    """The Tinted-buttons row shows on Liquid (1) or Frosted (2) glass; None shows."""
    stop = _live_style_stop(plugin, "getGlassStyle", "glass_style", 2)
    return stop is None or stop >= 1


def _bar_tint_visible(plugin):
    """The Tinted-progress-bar row shows on Liquid (1) or Frosted (2); None shows."""
    stop = _live_style_stop(plugin, "getProgressStyle", "progress_style", 3)
    return stop is None or stop in (1, 2)

def _canvas_master_live(plugin):
    """The canvas master read from the Java side, None on failure — the Canvas section's
    conditional rows fall back to the store when the getter cannot answer (the r15 shape)."""
    try:
        value = plugin.invoke_hook("getCanvasEnabled")
        if value is not None:
            return bool(value)
    except Exception:
        pass
    return None


# --- The background style slide row (Phase 132) ---------------------------------------------------
#
# The Cover Background section's multistop: Fluid · MD3 · Amoled, the scope dropdown's
# successor. Fluid is today's warp, MD3 the 13.1.1 app's flat cover tone, Amoled pure black
# with the palette forced to its dark side so the text reads (walk r1). A System stop shipped
# in the first cut and died at the walk: the sheet's own surface is palette-themed (the Phase
# 110 overrides put the cover tone into the theme keys), so it drew exactly what MD3 draws.
# The row is the font/glass SlideChooseView shape: the section header names it, the selected
# label highlights in place, and the item order is storage once shipped — the codes match the
# row's indexes. The pick reloads the page because the rhythm, tempo-follow and dimness rows
# grey under every stop but Fluid, and the list is built once and reused across opens.

BACKGROUND_STYLE_LABELS = ("Fluid", "MD3", "Amoled")


def _background_style_current(plugin):
    """The stored stop, clamped: a hand-edited or partial value must not widen the row."""
    try:
        value = int(plugin.get_setting("background_style",
                                       SETTING_DEFAULTS["background_style"]))
    except (TypeError, ValueError):
        value = SETTING_DEFAULTS["background_style"]
    return max(0, min(2, value))


def _background_style_pick(value):
    """The slide row's pick: the item's write-back first (the font row's lesson), then the
    store with the reload that re-greys the dependent rows, then the push."""
    plugin = _ACTIVE_PLUGIN
    if plugin is None:
        return
    value = max(0, min(2, int(value)))
    item = plugin._background_style_item
    if item is not None:
        item.intValue = value
    if value == _background_style_current(plugin):
        return
    plugin.set_setting("background_style", value, reload_settings=True)
    # Straight through the hook rather than on_setting_changed: the open sheet re-applies
    # through onLyricsLookChanged inside the setter.
    plugin.push("setLyricsBackgroundStyle", value)


_background_style_pick_proxy = None


def _background_style_callback():
    """The Utilities.Callback the slide row calls on a pick, built once for the plugin's life."""
    global _background_style_pick_proxy
    if _background_style_pick_proxy is None:
        from java import dynamic_proxy, jclass
        Callback = jclass("org.telegram.messenger.Utilities$Callback")

        class _Pick(dynamic_proxy(Callback)):
            def run(self, value):
                _background_style_pick(value)

        _background_style_pick_proxy = _Pick()
    return _background_style_pick_proxy


# --- The Crossfade duration sliders (Phase 77a) -------------------------------------------------
#
# The Blur-strength shape again (Telegram's SeekBarView through SimpleSettingFactory), but
# stopped: the delegate snaps to @zwylair's stop arrays (zwyCrossfade :171-172) and the bar's
# getStepsCount divides the track into the same stops, so a drag always lands on one. Values are
# stored as raw seconds; the Java side maps them to the nearest stop at read (the source's
# get_duration_index), so a stale or hand-edited value degrades to the closest stop instead of
# breaking. The factories are built once at module level for the same reason as the logs one;
# the per-attach delegates go into _CROSSFADE_SLIDER_REFS, cleared when the page is rebuilt.

_CROSSFADE_SLIDER_REFS = []

# The source's stop arrays (source :171-172), seconds; 0 turns the manual switch's fade off.
CROSSFADE_AUTO_STOPS = (1, 2, 3, 5, 8, 12)
CROSSFADE_MANUAL_STOPS = (0, 1, 2, 3, 4, 5)

# The normalizer's offset stops in dB (zwyVolumeNormalizer :176), stored as raw dB.
NORMALIZER_OFFSET_STOPS = (-6, -4, -2, 0, 2, 4, 6)


def _make_crossfade_slider(key, default, stops, labels, setter, title):
    def current(plugin):
        try:
            value = int(plugin.get_setting(key, default))
        except (TypeError, ValueError):
            value = default
        # The nearest stop, the source's get_duration_index (:199-201).
        return min(range(len(stops)), key=lambda i: abs(stops[i] - value))

    def create(context, list_view, current_account, class_guid, resources_provider):
        from android.view import Gravity
        from android.widget import LinearLayout, TextView
        from android.util import TypedValue
        from org.telegram.messenger import AndroidUtilities
        from org.telegram.ui.ActionBar import Theme
        from org.telegram.ui.Components import LayoutHelper, SeekBarView
        from java import dynamic_proxy, jclass

        plugin = _ACTIVE_PLUGIN
        if plugin is None:
            return None

        def color(paint_key):
            if resources_provider is not None:
                return Theme.getColor(paint_key, resources_provider)
            return Theme.getColor(paint_key)

        def text_view(string, size_dp, paint_color, bold=False):
            view = TextView(context)
            view.setText(str(string))
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, int(size_dp))
            view.setTextColor(paint_color)
            if bold:
                view.setTypeface(AndroidUtilities.bold())
            return view

        index = current(plugin)
        last = len(stops) - 1

        root = LinearLayout(context)
        root.setOrientation(LinearLayout.VERTICAL)
        root.setPadding(AndroidUtilities.dp(21), AndroidUtilities.dp(10),
                        AndroidUtilities.dp(21), AndroidUtilities.dp(12))

        row = LinearLayout(context)
        row.setOrientation(LinearLayout.HORIZONTAL)
        row.setGravity(Gravity.CENTER_VERTICAL)
        title_view = text_view(title, 16, color(Theme.key_windowBackgroundWhiteBlackText))
        row.addView(title_view,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0))
        value_view = text_view(labels[index], 14,
                               color(Theme.key_windowBackgroundWhiteBlueText), True)
        row.addView(value_view, LayoutHelper.createLinear(-2, -2))
        root.addView(row, LayoutHelper.createLinear(-1, -2))

        seek = SeekBarView(context, resources_provider)
        seek.setReportChanges(True)
        try:
            seek.setColors(color(Theme.key_switchTrack),
                           color(Theme.key_windowBackgroundWhiteBlueText))
        except Exception:
            # Older SeekBarView builds sign setColors differently; the bar then keeps its defaults.
            pass
        seek.setProgress(index / float(last))
        root.addView(seek, LayoutHelper.createLinear(-1, 38, 0, 2, 0, 0, 0))

        Delegate = jclass("org.telegram.ui.Components.SeekBarView$SeekBarViewDelegate")

        class _Delegate(dynamic_proxy(Delegate)):
            def onSeekBarDrag(self, stop, progress):
                chosen = max(0, min(last, int(round(float(progress) * last))))
                value_view.setText(labels[chosen])
                plugin.set_setting(key, stops[chosen])
                plugin.push(setter, stops[chosen])

            def onSeekBarPressed(self, pressed):
                return None

            def getContentDescription(self):
                return "%s: %s" % (title, labels[current(plugin)])

            def getStepsCount(self):
                return last

            def needVisuallyDivideSteps(self):
                return False

        delegate = _Delegate()
        _CROSSFADE_SLIDER_REFS.append(delegate)
        seek.setDelegate(delegate)
        return root

    def bind(view, item, divider, adapter, list_view):
        # A recycled row shows its stored stop again, bar included, without animating.
        plugin = _ACTIVE_PLUGIN
        if plugin is None or view is None:
            return
        index = current(plugin)
        try:
            view.getChildAt(0).getChildAt(1).setText(labels[index])
            view.getChildAt(1).setProgress(index / float(len(stops) - 1))
        except Exception:
            pass

    return SimpleSettingFactory(create, bind, is_clickable=False, is_shadow=False)


CrossfadeAutoSliderFactory = _make_crossfade_slider(
    "crossfade_auto_sec", 5, CROSSFADE_AUTO_STOPS,
    ["%d s" % s for s in CROSSFADE_AUTO_STOPS],
    "setCrossfadeAutoSec", "Transition duration")

CrossfadeManualSliderFactory = _make_crossfade_slider(
    "crossfade_manual_sec", 1, CROSSFADE_MANUAL_STOPS,
    ["Off" if s == 0 else "%d s" % s for s in CROSSFADE_MANUAL_STOPS],
    "setCrossfadeManualSec", "On manual switch")

# The normalizer's offset (Phase 77b), the crossfade sliders' factory again — the drag saves with
# no reload and pushes straight down (source build_offset_slider :925-939).
NormalizerOffsetSliderFactory = _make_crossfade_slider(
    "normalizer_offset_db", 0, NORMALIZER_OFFSET_STOPS,
    ["%+d dB" % s if s else "0 dB" for s in NORMALIZER_OFFSET_STOPS],
    "setNormalizerOffsetDb", "Volume offset")

class CrescendoPlayerPlugin(BasePlugin):
    def on_plugin_load(self):
        global _ACTIVE_PLUGIN
        _ACTIVE_PLUGIN = self
        self.dex_class = None
        self.dex_loader = None
        try:
            self.migrate_elyx_id()
            dex_bytes = _asset("crescendo.dex")
            buffer = ByteBuffer.wrap(dex_bytes)
            parent_cl = ApplicationLoader.applicationContext.getClassLoader()
            self.dex_loader = InMemoryDexClassLoader(buffer, parent_cl)
            self.dex_class = self.dex_loader.loadClass("crescendo.player.PlayerHook")

            start_method = self.dex_class.getMethod("start")
            start_method.invoke(None)
            # The channel id rides the bridge (Phase 151): the dex is shared by both plugin
            # ids, so only Python knows which one is live - PlayerSheet's settings-page
            # lookup reads it back to open the running channel's own page.
            self.push("setChannelId", __id__)
            # The version rides the same bridge (Phase 152): the settings header's caption
            # reads it back, so the dev line shows its 1.12.x counter and a release cut shows
            # the rewritten metadata version. Display-only - no SETTING_SETTERS entry, no
            # pref key; a dex without the setter means invoke_hook's silent null and the
            # header simply omits the caption.
            self.push("setVersionString", __version__)

            self.ship_lyric_fonts()
            self.ship_preview_payload()
            self.ship_player_payloads()
            self.apply_settings()
        except Exception as e:
            self.log(f"Failed to load Java Crescendo module: {e}\n{traceback.format_exc()}")

    def migrate_elyx_id(self):
        """Copies the pre-Elyx settings store to this id once, then deletes the old store.

        The host's settings file is keyed by plugin id, and this channel's id changed with the
        format (no hyphen in the Elyx regex), so a first Elyx install would otherwise start
        from defaults while the old store sat orphaned. Runs before anything reads a setting;
        flag-gated and one-time, the migrate_font_mode idiom. The public channel's id is
        unchanged (crescendo both formats), so its MIGRATE_FROM_ID is None and this is a
        no-op there.
        """
        if not MIGRATE_FROM_ID or MIGRATE_FROM_ID == __id__:
            return
        try:
            flag = "migrate_elyx_id"
            if self.get_setting(flag, False):
                return
            import plugin_settings
            old_store = plugin_settings.get_all_settings(MIGRATE_FROM_ID)
            if isinstance(old_store, dict) and old_store:
                new_store = plugin_settings.get_all_settings(__id__)
                if not isinstance(new_store, dict) or not new_store:
                    for key, value in old_store.items():
                        plugin_settings.set_setting(__id__, key, value)
                    self.log(f"[Crescendo] Migrated {len(old_store)} settings from "
                             f"{MIGRATE_FROM_ID} to {__id__}")
            plugin_settings.clear_settings(MIGRATE_FROM_ID)
            self.set_setting(flag, True)
        except Exception as e:
            # A failed migration must not block the load: the old store stays for a retry
            # (the flag is only set on the clean path).
            self.log(f"[Crescendo] Settings migration from {MIGRATE_FROM_ID} failed: {e}")

    def ship_lyric_fonts(self):
        """Writes the shipped lyric faces to the app's files dir and hands the paths to the hook.

        The faces ride the archive's assets/ as gz files (Phase 164 - they used to be base64
        constants inside plugin.py) and become real files here, on every load: the directory
        is ours alone, and a file left half-written by a killed process is simply overwritten.
        The Java side re-resolves the Default face from these paths whenever they arrive. The
        write goes through Java's FileOutputStream rather than Python's open(): the name is a
        literal under the app's own files dir, and keeping the IO on the Java side keeps that
        obvious.
        """
        try:
            from java.io import File, FileOutputStream
            base = ApplicationLoader.applicationContext.getFilesDir()
            fonts_dir = File(base, "crescendo_fonts")
            if not fonts_dir.exists() and not fonts_dir.mkdirs():
                raise RuntimeError(f"could not create {fonts_dir.getAbsolutePath()}")
            paths = []
            for name, payload in (
                ("lyrics_regular.ttf", gzip.decompress(_asset("lyrics_regular.ttf.gz"))),
                ("lyrics_bold.ttf", gzip.decompress(_asset("lyrics_bold.ttf.gz"))),
            ):
                target = File(fonts_dir, name)
                stream = FileOutputStream(target)
                try:
                    stream.write(payload)
                finally:
                    stream.close()
                paths.append(target.getAbsolutePath())
            self.invoke_hook("setLyricsFontFiles", paths[0], paths[1])
        except Exception as e:
            self.log(f"Failed to write the shipped lyric fonts: {e}")

    def ship_preview_payload(self):
        """Writes the settings preview's demo payload beside the fonts and hands the paths over.

        The slice rides the archive's assets/ as a gz file like the fonts (Phase 164 - it used
        to be a base64 constant): six verbatim Spicy entries of Homecoming's hook, wrapped in
        the Body shape LyricsParser detects - a bare Content array would fall through to the
        LRC/plain readers and come out an unsynced garble, not an error. The cover is a plain
        JPEG asset (the pack already downscaled it to 256 px). Written on every load under the
        same overwrite rule as the fonts; the preview card reads the files only when it opens,
        so a failed write costs nothing until the row is tapped.
        """
        try:
            from java.io import File, FileOutputStream
            base = ApplicationLoader.applicationContext.getFilesDir()
            preview_dir = File(base, "crescendo_preview")
            if not preview_dir.exists() and not preview_dir.mkdirs():
                raise RuntimeError(f"could not create {preview_dir.getAbsolutePath()}")
            paths = []
            for name, payload in (
                ("lyrics_homecoming.json", gzip.decompress(_asset("lyrics_homecoming.json.gz"))),
                ("homecoming_cover.jpg", _asset("preview_cover.jpg")),
            ):
                target = File(preview_dir, name)
                stream = FileOutputStream(target)
                try:
                    stream.write(payload)
                finally:
                    stream.close()
                paths.append(target.getAbsolutePath())
            self.invoke_hook("setPreviewPayload", paths[0], paths[1])
        except Exception as e:
            self.log(f"Failed to write the preview payload: {e}")

    def ship_player_payloads(self):
        """Writes the portrait controls' shipped payloads beside the fonts and hands the paths over.

        Four files ride the archive's assets/ as gz files like the faces (Phase 164 - they
        used to be base64 constants): the skip buttons' entrance lottie (the app's own
        player_prev.json, three vector-keyframed shape layers, 25 frames @60 fps, loaded
        through the host's RLottieDrawable(File, null-json) entry - a plugin has no res dir
        to carry any of this in) and the heart's two faces plus the header's down arrow as
        the app's xxhdpi webps, decoded by the sheet and tinted by the palette. Written on
        every load under the same overwrite rule as the fonts; a missing file costs only the
        drawn-glyph fallback, never a crash.
        """
        try:
            from java.io import File, FileOutputStream
            base = ApplicationLoader.applicationContext.getFilesDir()
            payloads_dir = File(base, "crescendo_payloads")
            if not payloads_dir.exists() and not payloads_dir.mkdirs():
                raise RuntimeError(f"could not create {payloads_dir.getAbsolutePath()}")
            paths = []
            for name, payload in (
                ("player_prev.json", gzip.decompress(_asset("player_prev.json.gz"))),
                ("media_like.webp", gzip.decompress(_asset("media_like.webp.gz"))),
                ("media_like_active.webp", gzip.decompress(_asset("media_like_active.webp.gz"))),
                ("arrow_more.webp", gzip.decompress(_asset("arrow_more.webp.gz"))),
            ):
                target = File(payloads_dir, name)
                stream = FileOutputStream(target)
                try:
                    stream.write(payload)
                finally:
                    stream.close()
                paths.append(target.getAbsolutePath())
            self.invoke_hook("setPlayerPayloads", *paths)
        except Exception as e:
            self.log(f"Failed to write the player payloads: {e}")

    def on_plugin_unload(self):
        global _ACTIVE_PLUGIN
        _ACTIVE_PLUGIN = None
        try:
            if hasattr(self, "dex_class") and self.dex_class is not None:
                stop_method = self.dex_class.getMethod("stop")
                stop_method.invoke(None)
            self.dex_class = None
            self.dex_loader = None
        except Exception as e:
            self.log(f"Failed to unload Java Crescendo module: {e}")

    # --- The Java bridge ----------------------------------------------------------------------

    def invoke_hook(self, name, *args):
        """Calls a static PlayerHook method, matched by name and parameter count.

        The plugin cannot name Java parameter types from Python, so the method is picked out of
        getMethods() instead of getMethod(name, types).
        """
        if self.dex_class is None:
            return None
        for method in self.dex_class.getMethods():
            if method.getName() != name:
                continue
            types = method.getParameterTypes()
            if len(types) != len(args):
                continue
            return method.invoke(None, *self.coerce_args(types, args))
        return None

    @staticmethod
    def coerce_args(types, args):
        """Matches each Python argument to the Java parameter type it is about to be boxed into.

        Chaquopy boxes a Python int as java.lang.Long, and reflection will not unbox a Long into a
        primitive int, so numbers bound for an int parameter are wrapped as java.lang.Integer here.
        """
        if not args:
            return ()
        from java.lang import Integer
        out = []
        for java_type, value in zip(types, args):
            name = str(java_type.getName())
            if name in ("int", "java.lang.Integer") and not isinstance(value, bool):
                out.append(Integer(int(value)))
            elif name in ("java.lang.String",) and not isinstance(value, str):
                out.append(str(value))
            else:
                # Booleans and strings already arrive as the boxed types reflection expects.
                out.append(value)
        return tuple(out)

    def push(self, name, value):
        try:
            self.invoke_hook(name, value)
        except Exception as e:
            self.log(f"[Crescendo] Could not call {name}: {e}")

    # --- Settings -----------------------------------------------------------------------------

    # Switching these changes the player itself; the page only needs rebuilding when a lyric
    # setting changes what the provider sub-page shows.
    # Switching these used to rebuild the page because the provider sub-page showed their
    # state; the online switch and the key live on the Java source page now, so nothing left
    # here needs one - the Effects rows rebuild themselves through their own handlers.
    LYRICS_KEYS = frozenset()

    # The Java-owned translation rows: their truth lives in PlayerConfig, so nothing is stored
    # here and the page re-reads the values from the hooks at every build.
    TRANSLATION_KEYS = frozenset((
        "translation_target", "translation_provider", "gemini_key", "translate_auto",
        "human_translation",
    ))

    def on_setting_changed(self, key, value):
        try:
            if key in self.TRANSLATION_KEYS:
                self.on_translation_setting_changed(key, value)
                return
            # The crossfade flip reveals its sliders and the fade curve in place (Phase 101's
            # Playback sub-page gates them on the master), so the flip reloads like the
            # lyric-look keys do. The background style joins it (Phase 132): the flip re-greys
            # the rhythm, tempo-follow and dimness rows, and the list is built once and reused,
            # so only a reload re-renders them. Phase 146: the style picks join too — they must
            # re-reveal the two conditional tint rows in place (the dead-refresh fix; the
            # Progress Bar card's pick had no reload at all). §AP: the canvas master joins —
            # the Canvas page's two option rows are conditionally included on it.
            reload = (key in self.LYRICS_KEYS or key == "crossfade_enabled"
                      or key == "normalizer_enabled" or key == "background_style"
                      or key == "progress_style" or key == "glass_style"
                      or key == "canvas_enabled")
            self.set_setting(key, self.unwrap(value), reload_settings=reload)
            # §AX (the walk r2's defaults call): turning the canvas master ON seeds both
            # option rows ON — the untint and the auto-hide (Instant) — pushing them down
            # so the open sheet converges with the store.
            if key == "canvas_enabled" and self.unwrap(value):
                self.set_setting("canvas_tint_drop", True)
                self.set_setting("canvas_auto_hide", 1)
                self.push("setCanvasTintDrop", True)
                self.push("setCanvasAutoHide", 1)
            if key == "color_source":
                self.push("setColorSource", self.color_source())
            elif key == "anim_style":
                self.push("setAnimStyle", self.anim_style())
            elif key == "lyrics_scroll_lead":
                self.push("setLyricsScrollLead", scroll_lead_ms(self.unwrap(value)))
            elif key == "lyrics_scroll_style":
                self.push("setLyricsScrollStyle", scroll_style(self.unwrap(value)))
            elif key == "background_style":
                self.push("setLyricsBackgroundStyle",
                          background_style(self.unwrap(value)))
            elif key == "background_dim":
                # No reload: the slider's own row shows the value, and the fields re-alpha
                # live through setBackgroundDim.
                self.push("setBackgroundDim", background_dim(self.unwrap(value)))
            elif key == "perf_framerate":
                # The row stores its index; Java takes the fps behind it (0 = Display).
                self.push("setPerfFramerate", perf_framerate_fps(self.unwrap(value)))
            elif key == "background_framerate":
                # The Background framerate (Phase 120), the same index-to-fps shape.
                self.push("setBackgroundFramerate",
                          background_framerate_fps(self.unwrap(value)))
            elif key in SETTING_SETTERS:
                setter, kind = SETTING_SETTERS[key]
                self.push(setter, kind(self.get_setting(key, SETTING_DEFAULTS[key])))
        except Exception as e:
            self.log(f"[Crescendo] Setting change error for {key}: {e}")

    @staticmethod
    def unwrap(value):
        """Turns the Java boxed value a settings control hands back into a Python value."""
        if hasattr(value, "booleanValue"):
            return value.booleanValue()
        if hasattr(value, "intValue"):
            return value.intValue()
        if isinstance(value, (bool, int, str)):
            return value
        try:
            return int(value)
        except Exception:
            return value

    def color_source(self):
        raw = self.get_setting("color_source", 0)
        return "theme" if str(raw).lower() in ("1", "theme") else "cover"

    def anim_style(self):
        raw = self.get_setting("anim_style", 0)
        return 1 if str(raw).lower() in ("1", "slide") else 0

    # The source page owns the Spicy key now, so nothing on this page stores or pushes it.

    # --- Translations (Java-owned; the hooks and the language list live in PlayerHook) ---------

    def translation_languages(self):
        """The picker's languages as (code, name) pairs, read from the Java list so the picker
        and the engine that consumes the codes cannot disagree."""
        raw = self.invoke_hook("translationLanguages") or ""
        pairs = []
        for line in str(raw).split("\n"):
            if "|" in line:
                code, name = line.split("|", 1)
                pairs.append((code, name))
        return pairs

    def translation_target_index(self):
        """The row the stored target sits on. A code the list does not carry (a device locale
        outside the reference's 79) shows on English without touching the stored value."""
        target = str(self.invoke_hook("getTranslationTarget") or "en")
        languages = self.translation_languages()
        for index, (code, _) in enumerate(languages):
            if code == target:
                return index
        for index, (code, _) in enumerate(languages):
            if code == "en":
                return index
        return 0

    def on_translation_setting_changed(self, key, value):
        try:
            if key == "translation_target":
                languages = self.translation_languages()
                index = self.unwrap(value)
                code = languages[index][0] if 0 <= index < len(languages) else "en"
                self.push("setTranslationTarget", code)
            elif key == "translation_provider":
                self.push("setTranslationProvider",
                          "gemini" if self.unwrap(value) == 1 else "google")
                # The Gemini key row rides the provider pick on the same screen (Phase 101's
                # Translations sub-page): one watched write re-runs the page's builder and the
                # open list diff-updates, inserting or removing the key row in place. The
                # stored key survives hidden, untouched.
                self._perf_rebuild()
            elif key == "gemini_key":
                self.push("setGeminiKey", str(value or ""))
            elif key == "translate_auto":
                self.push("setTranslateAuto", bool(self.unwrap(value)))
            elif key == "human_translation":
                self.push("setHumanTranslation", bool(self.unwrap(value)))
        except Exception as e:
            self.log(f"[Crescendo] Translation setting error for {key}: {e}")

    def migrate_source_order(self):
        """Resets the stored provider order to the default once.

        The reorder UI is gone, so an order moved back when the arrows existed is a dead
        customisation nothing can undo anymore — the reader asked for the default back (Spicy
        first). An empty order is exactly the default: that is what the Java side's normalizer
        turns it into.
        """
        if self.get_setting("source_order_defaulted", False):
            return
        self.push("setLyricsSourceOrder", "")
        self.set_setting("source_order_defaulted", True)

    def migrate_background_style(self):
        """Maps the retired per-page scope onto the style stop, once (Phase 132).

        The old key's stored value decides: 0 (both pages) or 1 (lyrics page only) kept the
        animated field page-wide — both land on Fluid, the default, so today's look survives
        untouched; 2 (none) showed the sheet's own surface — System. The lyrics-page-only look
        has no successor: the per-page split died with the scope, the reader's recorded
        divergence. The flag is the E3b lesson — a value-gated migration fights bulk save()'s
        side-effect writes, a flag runs once. The old key itself is never deleted, so a
        rollback to a pre-132 build finds its prefs intact.
        """
        if self.get_setting("background_style_migrated", False):
            return
        stored = self.get_setting("lyrics_background_scope", None)
        if stored is not None:
            try:
                # 2 (none) is System — stop 0; MD3 is stop 2 and is nobody's migration target.
                self.set_setting("background_style", 0 if int(stored) == 2 else 1)
            except (TypeError, ValueError):
                pass
        self.set_setting("background_style_migrated", True)

    def migrate_background_style_renumber(self):
        """Re-codes the style stop after walk r1 dropped System (Phase 132).

        The first cut stored System=0, Fluid=1, MD3=2, Amoled=3; the walk's removal renumbers
        to Fluid=0, MD3=1, Amoled=2 so the codes match the slide row's indexes. The map is
        unambiguous — old System and old MD3 both drew the same tone and both land on the new
        MD3. Flag-gated like its sibling: a fresh install has nothing to map, and a 1.12.361+
        store must never be re-mapped (its 1 means MD3 now, not Fluid)."""
        if self.get_setting("background_style_renumbered", False):
            return
        stored = self.get_setting("background_style", None)
        if stored is not None:
            try:
                # Old codes: 0 System, 1 Fluid, 2 MD3, 3 Amoled (the 1.12.360 first cut).
                self.set_setting("background_style",
                                 {0: 1, 1: 0, 2: 1, 3: 2}.get(int(stored), 0))
            except (TypeError, ValueError):
                pass
        self.set_setting("background_style_renumbered", True)

    def migrate_blur_strength(self):
        """Lifts the old 67 default to the ladder's full strength, once.

        The slider's value is a stored setting, so a stored 67 survives a changed default
        forever - and every other settings write saved it as a side effect (PlayerConfig.save
        dumps the whole field set). The reader asked for 100 as the default (2026-10-27); the
        flag makes this a single nudge that never fights a 67 he later picks on purpose.
        """
        if self.get_setting("blur_strength_defaulted_100", False):
            return
        try:
            stored = int(self.get_setting("lyrics_blur_strength", 100))
        except (TypeError, ValueError):
            stored = 100
        if stored == 67:
            self.set_setting("lyrics_blur_strength", 100)
        self.set_setting("blur_strength_defaulted_100", True)

    def migrate_performance_group(self):
        """Seeds the Effects group from the old Low performance switch, once.

        The master did five things the group now splits: stilled both waves, froze the
        background, killed the distance blur and capped the surface at 60 fps. Its own subtext
        promised "turns off blur and background motion", so the faithful seed turns all of that
        off - blur included, because the reader with the switch on had never seen blur draw; a
        seed that left the blur switch on would make blur appear after the update. Glow was
        never the master's, so it keeps its value. The stored old key stays in the file, unread.
        """
        if self.get_setting("perf_group_migrated", False):
            return
        if self.get_setting("lyrics_low_performance", False):
            self.set_setting("perf_ring", False)
            self.set_setting("perf_progress", False)
            self.set_setting("perf_background", False)
            self.set_setting("lyrics_distance_blur", False)
            self.set_setting("perf_framerate", 1)
        self.set_setting("perf_group_migrated", True)

    def migrate_wavy_progress(self):
        """Carries a stored Wavy-progress-off into the Effects group, once.

        The Style section's Wavy progress switch and the Effects child did the same job, so the
        Style row is gone and the child is the one switch - but a reader who had switched the
        old one off has that stored here, and the child's ON default would hand the wave back.
        The flag makes this a single read of the dead key.
        """
        if self.get_setting("perf_wavy_migrated", False):
            return
        try:
            stored = self.get_setting("wavy_seekbar", True)
        except Exception:
            stored = True
        if not stored:
            self.set_setting("perf_progress", False)
        self.set_setting("perf_wavy_migrated", True)

    def migrate_font_mode(self):
        """Collapses the font settings into the one Use Apple font slider value, once.

        1.12.203 stored a switch (lyrics_app_font) plus a scope (lyrics_font_scope); before
        that, the Default/System selector stored lyrics_font. The slider's one value says all
        of it: Off is the switch unchecked (the old System), Full and Lyrics only are the
        scope's 0 and 1 with the switch checked. A fresh install reads the default (Full)
        without writing anything. The stale keys stay in the file, unread; the Java side
        derives the same answer from its own copies, so the choice survives whichever side
        runs first.
        """
        if self.get_setting("font_mode_migrated", False):
            return
        if self.get_setting("lyrics_font_mode", None) is None:
            app_font = self.get_setting("lyrics_app_font", None)
            if app_font is None:
                try:
                    system = int(self.get_setting("lyrics_font", 0)) == 1
                except (TypeError, ValueError):
                    system = False
                self.set_setting("lyrics_font_mode", 0 if system else 1)
            else:
                try:
                    scope = int(self.get_setting("lyrics_font_scope", 0))
                except (TypeError, ValueError):
                    scope = 0
                mode = 0 if not app_font else (2 if scope == 1 else 1)
                self.set_setting("lyrics_font_mode", mode)
        self.set_setting("font_mode_migrated", True)

    def migrate_glass_style(self):
        """Seeds the buttons' glass style once: MD3 (the reader's default call, 2026-11-09).

        The tint switch locked the flat look in as the starting stop — MD3 is what an
        untouched install opens on, glass is a choice made in the Style section. The old
        Telegram liquid-glass-flag seed (Liquid for flag-on, Frosted otherwise) rode until
        this call; a stored value is never rewritten. The seed reads the JAVA side first:
        the r15 walk's divergence (the r13 crash reset the Python store, the migration
        seeded MD3 under a live Liquid Java pref, and the tint row locked over glass
        buttons) — the Java pref is what the surfaces draw from, so an existing answer
        there wins and the stores re-converge on the next load. Phase 151: the hook-less
        fallback seeds the new Liquid-glass default (the seeds were MD3's).
        """
        if self.get_setting("glass_style_migrated", False):
            return
        if self.get_setting("glass_style", None) is None:
            seed = 1
            try:
                seed = max(0, min(2, int(self.invoke_hook("getGlassStyle"))))
            except Exception:
                seed = 1
            self.set_setting("glass_style", seed)
        self.set_setting("glass_style_migrated", True)

    def migrate_style_reorder(self):
        """Remaps the two style stops once into the walk-r2 order (MD3 position first).

        The renumber moved the constants under both rows — glass_style's MD3 now sits at 0
        (Liquid 1, Frosted 2) and progress_style's Legacy at 3 (Wavy 0 stays, Liquid 1,
        Frosted 2) — so a value stored under the old numbering reads as the wrong stop until
        this maps it: glass 0→1, 1→2, 2→0; progress 0→0, 1→3, 2→1, 3→2. One-time,
        flag-gated, BEFORE the push loop so both stores re-converge on the mapped answer
        (the Java prefs get rewritten by the push; the Python store here). A fresh install
        stores nothing and skips the map; the Java seed default (MD3/Wavy) is already the
        new numbering.
        """
        if self.get_setting("style_reorder_migrated", False):
            return
        glass_map = {0: 1, 1: 2, 2: 0}
        progress_map = {0: 0, 1: 3, 2: 1, 3: 2}
        for key, mapping in (("glass_style", glass_map),
                             ("progress_style", progress_map)):
            stored = self.get_setting(key, None)
            if stored is None:
                continue
            try:
                stored = int(stored)
            except (TypeError, ValueError):
                continue
            if stored in mapping:
                self.set_setting(key, mapping[stored])
        self.set_setting("style_reorder_migrated", True)

    def migrate_bar_tint(self):
        """Seeds the bar's tint toggle once from today's tint state (Phase 146).

        The bar's ON is the old tinted bar, so an updating install keeps the look it had:
        the seed reads the JAVA side first (the migrate_glass_style r15 shape — the Python
        store was crash-reset once and seeded wrong while Java kept the truth), the stored
        glass_tint is the fallback, and a failed read leaves the ON default. One-time,
        flag-gated; a stored bar_tint is never rewritten, and glass_tint itself keeps its
        key, value and default — no migration there.
        """
        if self.get_setting("bar_tint_migrated", False):
            return
        if self.get_setting("bar_tint", None) is None:
            try:
                seed = bool(self.invoke_hook("getGlassTintEnabled"))
            except Exception:
                try:
                    seed = bool(self.get_setting("glass_tint",
                                                 SETTING_DEFAULTS["glass_tint"]))
                except Exception:
                    seed = True
            self.set_setting("bar_tint", seed)
            self.set_setting("bar_tint_migrated", True)

    def migrate_canvas_ambient(self):
        """Drops the retired canvas-ambient switch, preserving each install's effective
        state (§AR).

        The retired switch's OFF suppressed the whole canvas (the audit's confirmed-dead
        shape: with it off the ambient detached the only on-screen consumer and nothing was
        ever drawn), so the effective canvas was the master AND the switch. The new model
        makes the master the feature — which would turn a stored (master ON, ambient OFF)
        install's invisible canvas on unasked. Preserving the effective state instead: an
        install that never saw canvas keeps it that way (master reads OFF after the
        migration; flipping it on is the reader's one flip). One-time, flag-gated; the
        stored canvas_ambient key stays in the file unread (the migrate_font_mode idiom).
        """
        if self.get_setting("canvas_ambient_migrated", False):
            return
        # §BH: the kill only fires when the retired switch was ACTUALLY STORED off. The key is
        # retired — absent on every modern install — where the old default-False read killed a
        # working master at every re-run: the settings snapshot-restore can lose the one-time
        # flag, and the two channel stores (crescendo / crescendo-dev) migrate on their own
        # schedules — the reader's canvas died on the dev line while 1.0 kept working, and
        # the shared crescendo_prefs carried the kill across both.
        stored_ambient = self.get_setting("canvas_ambient", None)
        killed = False
        if self.get_setting("canvas_enabled", False) \
                and stored_ambient is not None and not bool(stored_ambient):
            self.set_setting("canvas_enabled", False)
            killed = True
        self.set_setting("canvas_ambient_migrated", True)
        self.log("[Crescendo] canvas-ambient migration ran; the kill "
                 + ("fired" if killed else "skipped (the switch was never stored off)"))

    def apply_settings(self):
        """Pushes every setting down to the Java side; called once when the plugin loads."""
        try:
            self.migrate_source_order()
            self.migrate_background_style()
            self.migrate_background_style_renumber()
            self.migrate_blur_strength()
            self.migrate_performance_group()
            self.migrate_wavy_progress()
            self.migrate_font_mode()
            self.migrate_glass_style()
            self.migrate_style_reorder()
            self.migrate_bar_tint()
            self.migrate_canvas_ambient()
            for key, (setter, kind) in SETTING_SETTERS.items():
                self.push(setter, kind(self.get_setting(key, SETTING_DEFAULTS[key])))
            self.push("setColorSource", self.color_source())
            self.push("setAnimStyle", self.anim_style())
            self.push("setLyricsScrollLead",
                      scroll_lead_ms(self.get_setting("lyrics_scroll_lead", 0)))
            self.push("setLyricsScrollStyle",
                      scroll_style(self.get_setting("lyrics_scroll_style", 2)))
            self.push("setLyricsBackgroundStyle",
                      background_style(self.get_setting("background_style", 0)))
            self.push("setBackgroundDim",
                      background_dim(self.get_setting("background_dim", 0)))
            self.push("setPerfFramerate",
                      perf_framerate_fps(self.get_setting("perf_framerate", 0)))
            self.push("setBackgroundFramerate",
                      background_framerate_fps(self.get_setting("background_framerate", 3)))
            # The source order and the disabled set live in PlayerConfig and are edited by the
            # organizer page now; loading must not re-derive the disabled set from the old
            # per-source switches, or it would silently re-enable hidden sources.
        except Exception as e:
            self.log(f"[Crescendo] Apply settings error: {e}\n{traceback.format_exc()}")

    # --- The Effects group (Phase 65B) ------------------------------------------------------

    # Whether the group's children are on the page. Instance state on purpose: the reference
    # plugins keep it per plugin object too, and the page starts collapsed every session.
    _perf_expanded = False
    # The nested Scrolling titles group's expansion, same shape one level down.
    _marquee_expanded = False
    # The colored mini group's expansion (Phase 118), the same instance-state shape; the
    # page starts collapsed every session.
    _mini_expanded = False
    # The Use Apple font slide row's current UItem, set at every page build: the pick writes
    # the chosen index back into it, because the settings list is built once and reused
    # across opens (see _font_mode_pick).
    _font_mode_item = None
    # The glass style slide row's current UItem — the same story as _font_mode_item.
    _glass_style_item = None
    # The progress bar style slide row's current UItem (walk r2) — the same story again.
    _progress_style_item = None
    # The background style slide row's current UItem (Phase 132) — the same story again.
    _background_style_item = None

    def _font_mode_row(self):
        """The Use Apple font slide row, built with its UItem in the instance's reach."""
        from org.telegram.ui.Components import UItem
        self._font_mode_item = UItem.asSlideView(list(FONT_MODE_LABELS),
                                                 _font_mode_current(self),
                                                 _font_mode_callback())
        return Custom(item=self._font_mode_item)

    def _background_style_row(self):
        """The background style slide row (Phase 132), built with its UItem in the reach."""
        from org.telegram.ui.Components import UItem
        self._background_style_item = UItem.asSlideView(list(BACKGROUND_STYLE_LABELS),
                                                        _background_style_current(self),
                                                        _background_style_callback())
        return Custom(item=self._background_style_item)

    def _glass_style_row(self):
        """The buttons' glass style slide row, built with its UItem in the instance's reach."""
        from org.telegram.ui.Components import UItem
        self._glass_style_item = UItem.asSlideView(list(GLASS_STYLE_LABELS),
                                                   _glass_style_current(self),
                                                   _glass_style_callback())
        return Custom(item=self._glass_style_item)

    def _progress_style_row(self):
        """The bar's style slide row (walk r2), built with its UItem in the instance's reach."""
        from org.telegram.ui.Components import UItem
        self._progress_style_item = UItem.asSlideView(list(PROGRESS_STYLE_LABELS),
                                                      _progress_style_current(self),
                                                      _progress_style_callback())
        return Custom(item=self._progress_style_item)

    def _glass_tint_row(self):
        """The buttons' tint switch (Phase 146), only on the engine glass stops.

        The plain SDK Switch moves its own check (the loaded-amount row's behaviour): the
        flip pushes through SETTING_SETTERS with no reload, and the open sheet re-inks
        through the push's onConfigChanged. The r27 dead-first-row bug was the factory's
        listener; plain rows do not have it.
        """
        if not _buttons_tint_visible(self):
            return []
        return [Switch(
            key="glass_tint",
            text="Tinted buttons",
            subtext="Tints the play pill and the active dots with the cover's accent",
            default=SETTING_DEFAULTS["glass_tint"],
            icon="msg_customize",
            on_change=lambda v: self.on_setting_changed("glass_tint", v),
        )]

    def _bar_tint_row(self):
        """The bar's tint switch (Phase 146), only on the engine stops — the same shape."""
        if not _bar_tint_visible(self):
            return []
        return [Switch(
            key="bar_tint",
            text="Tinted progress bar",
            subtext="Tints the bar's capsule and played fill with the cover's accent",
            default=SETTING_DEFAULTS["bar_tint"],
            icon="msg_customize",
            on_change=lambda v: self.on_setting_changed("bar_tint", v),
        )]

    def _perf_push(self, key):
        setter, kind = SETTING_SETTERS[key]
        self.push(setter, kind(self.get_setting(key, SETTING_DEFAULTS[key])))

    def _perf_rebuild(self):
        # The ui_tweaks dummy-key bump: one watched write reloads the page once, so the
        # counter, the expansion and the dependent rows all come back in step.
        self.set_setting("_perf_dummy", not self.get_setting("_perf_dummy", False),
                         reload_settings=True)

    def _tempo_follow_row(self):
        """The tempo-follow checkbox (Phase 105's walk r2), extracted for the Cover Background
        card (Phase 101).

        It rides whatever the rhythm picker says, Off included, so it is a row of its own
        rather than a selector stop. The same grey conditions as the picker (power saving,
        Animate background off, and any style but Fluid — Phase 132). No .pad(): the row is a
        card sibling of the rhythm factory row now, not a child under an expansion, so both
        share the card's 21 dp left axis.
        """
        from org.telegram.ui.Components import UItem
        row_on = _background_rhythm_row_on(self)
        follow = UItem.asRoundCheckbox(hash("speed_follows_bpm") & 0x7FFFFFFF,
                                       "Match drift speed to the tempo")
        follow.setChecked(bool(self.get_setting("speed_follows_bpm",
                                                SETTING_DEFAULTS["speed_follows_bpm"]))
                          and row_on)
        follow.setEnabled(row_on)
        return Custom(item=follow,
                      on_click=lambda view: _toggle_speed_follows_bpm(self))

    def _effects_group_rows(self):
        """The Effects parent row and, while expanded, its six toggles (Phase 101's shape).

        The parent is the zwylib ExpandableSwitchDispatcher shape: its switch flips all six
        children at once, its tap expands, and its subtext counts the checked children only.
        The group keeps only its own family now — the plan's Effects decomposition: the
        marquee group moved to Player & Style's Mini Player & Titles card, the rhythm picker
        and the tempo checkbox to Cover Background, the blur slider to Lyrics & Preview's
        Appearance & Motion, and the two framerate selectors out beside the card caption in
        Background & Effects, always visible outside the expansion. Under Telegram's power
        saving the children render greyed-off and ignore taps, because the player runs
        nothing anyway; the caption on the sub-page says so instead of the per-row subtext
        the round checkboxes cannot carry.
        """
        from android_utils import OnClickListener
        from org.telegram.ui.Components import UItem

        saving = _power_saving()
        # Liquid Glass has no wave for the Wavy progress switch to still (Phase 69): the child
        # renders greyed-off like the power-saving rows and ignores taps, while its stored value
        # waits untouched for the style to come back.
        glass = self.get_setting("progress_style",
                                 SETTING_DEFAULTS["progress_style"]) in (1, 2, 3)

        def dead_row(key):
            return saving or (key == "perf_progress" and glass)

        on_count = sum(1 for key, _ in PERF_CHILDREN
                       if self.get_setting(key, SETTING_DEFAULTS[key]) and not dead_row(key))
        parent = UItem.asExteraExpandableSwitch(
            hash("crescendo_effects") & 0x7FFFFFFF, "Effects",
            "%d/%d" % (on_count, len(PERF_CHILDREN)),
            OnClickListener(lambda view: self._effects_toggle_all()))
        parent.setChecked(on_count == len(PERF_CHILDREN))
        parent.setCollapsed(not self._perf_expanded)
        rows = [Custom(item=parent, on_click=self._effects_toggle_expanded)]
        if not self._perf_expanded:
            return rows

        for key, text in PERF_CHILDREN:
            item = UItem.asRoundCheckbox(hash(key) & 0x7FFFFFFF, text)
            item.setChecked(bool(self.get_setting(key, SETTING_DEFAULTS[key])) and not dead_row(key))
            item.setEnabled(not dead_row(key))
            item.pad()
            rows.append(Custom(item=item,
                               on_click=lambda view, k=key: self._effects_toggle_child(k)))
        return rows

    def _effects_toggle_all(self):
        if _power_saving():
            return
        target = not all(self.get_setting(key, SETTING_DEFAULTS[key])
                         for key, _ in PERF_CHILDREN)
        for key, _ in PERF_CHILDREN:
            self.set_setting(key, target, reload_settings=False)
            self._perf_push(key)
        self._perf_rebuild()

    def _effects_toggle_child(self, key):
        # The greyed row's taps land nowhere: power saving runs nothing, and under Liquid Glass
        # the Wavy progress child's stored value only comes back with the style.
        if _power_saving() or (key == "perf_progress"
                               and self.get_setting("progress_style",
                                                    SETTING_DEFAULTS["progress_style"]) in (1, 2, 3)):
            return
        self.set_setting(key, not self.get_setting(key, SETTING_DEFAULTS[key]),
                         reload_settings=False)
        self._perf_push(key)
        self._perf_rebuild()

    def _effects_toggle_expanded(self, view):
        from java import cast
        from org.telegram.ui.Cells import TextCheckCell2
        self._perf_expanded = not self._perf_expanded
        try:
            cast(TextCheckCell2, view).setCollapsed(self._perf_expanded)
        except Exception:
            # A host build whose cell refuses the flip still rebuilds, which redraws the row
            # with the right chevron from the item's own state.
            pass
        self._perf_rebuild()

    # --- Scrolling titles, the Effects group's nested child (Phase 70's follow-up) ----------

    def _marquee_group_rows(self, saving):
        """The nested group's parent row and, while expanded, its two switch children.

        The same expandable shape as the Effects parent, one level down: the switch flips both
        children at once, the tap expands, the subtext counts the checked ones. Under Telegram's
        power saving the marquee runs nothing (the view's own gate), so the children render
        greyed-off like the Effects children and the switch ignores taps.
        """
        from android_utils import OnClickListener
        from org.telegram.ui.Components import UItem

        on_count = sum(1 for key, _ in MARQUEE_CHILDREN
                       if self.get_setting(key, SETTING_DEFAULTS[key]))
        parent = UItem.asExteraExpandableSwitch(
            hash("crescendo_marquee") & 0x7FFFFFFF, "Scrolling titles",
            "%d/2" % on_count,
            OnClickListener(lambda view: self._marquee_toggle_all()))
        parent.setChecked(on_count == len(MARQUEE_CHILDREN))
        parent.setCollapsed(not self._marquee_expanded)
        rows = [Custom(item=parent, on_click=self._marquee_toggle_expanded)]
        if not self._marquee_expanded:
            return rows

        for key, text in MARQUEE_CHILDREN:
            item = UItem.asRoundCheckbox(hash(key) & 0x7FFFFFFF, text)
            item.setChecked(bool(self.get_setting(key, SETTING_DEFAULTS[key])) and not saving)
            item.setEnabled(not saving)
            item.pad()
            rows.append(Custom(item=item,
                               on_click=lambda view, k=key: self._marquee_toggle_child(k)))
        return rows

    def _marquee_toggle_all(self):
        if _power_saving():
            return
        target = not all(self.get_setting(key, SETTING_DEFAULTS[key])
                         for key, _ in MARQUEE_CHILDREN)
        for key, _ in MARQUEE_CHILDREN:
            self.set_setting(key, target, reload_settings=False)
            self._perf_push(key)
        self._perf_rebuild()

    def _marquee_toggle_child(self, key):
        if _power_saving():
            return
        self.set_setting(key, not self.get_setting(key, SETTING_DEFAULTS[key]),
                         reload_settings=False)
        self._perf_push(key)
        self._perf_rebuild()

    def _marquee_toggle_expanded(self, view):
        from java import cast
        from org.telegram.ui.Cells import TextCheckCell2
        self._marquee_expanded = not self._marquee_expanded
        try:
            cast(TextCheckCell2, view).setCollapsed(self._marquee_expanded)
        except Exception:
            pass
        self._perf_rebuild()

    # --- The colored mini player's four sections (Phase 118) --------------------------------

    def _mini_push(self, key):
        setter, kind = SETTING_SETTERS[key]
        self.push(setter, kind(self.get_setting(key, SETTING_DEFAULTS[key])))

    def _mini_rebuild(self):
        # The Effects group's dummy-key bump, its own key: one watched write reloads the
        # page once, so the counter, the expansion and the child states come back in step.
        self.set_setting("_mini_dummy", not self.get_setting("_mini_dummy", False),
                         reload_settings=True)

    def _mini_group_rows(self):
        """The colored mini player's group: the parent row and, while expanded, its four
        section switches (Background tint / Controls / Artist / Track).

        The Effects group's shape verbatim: the parent's switch flips all four children at
        once, its tap expands, and its subtext counts the checked children - the counter
        took the old switch's subtext slot (the cell carries one line, the corpus
        precedent). The children are four INDEPENDENT switches: the plan's master AND-gate
        died in the walk's first round - a master-off rendered the children greyed and
        tap-refusing and left the flip-all the only lever (the reader's "not clickable /
        all on or all off"), so nothing gates anything but its own color and
        mini_player_dialogs rides along as a derived cache (all-children-on) kept in step
        by every write below. Phase 114's job comment rides here too: the group keeps the
        old "On the main screen" switch's place, and none of the four sections gates the
        restyle's existence (the chat bar is unconditional since Phase 151 — the
        Bar-in-chats toggle is gone). These are color
        switches, not animation gates: no power-saving greying anywhere.
        """
        from android_utils import OnClickListener
        from org.telegram.ui.Components import UItem

        on_count = sum(1 for key, _ in MINI_COLOR_CHILDREN
                       if self.get_setting(key, SETTING_DEFAULTS[key]))
        parent = UItem.asExteraExpandableSwitch(
            hash("crescendo_minicolor") & 0x7FFFFFFF, "Colored mini player",
            "%d/4" % on_count,
            OnClickListener(lambda view: self._mini_toggle_all()))
        parent.setChecked(on_count == len(MINI_COLOR_CHILDREN))
        parent.setCollapsed(not self._mini_expanded)
        rows = [Custom(item=parent, on_click=self._mini_toggle_expanded)]
        if not self._mini_expanded:
            return rows

        for key, text in MINI_COLOR_CHILDREN:
            item = UItem.asRoundCheckbox(hash(key) & 0x7FFFFFFF, text)
            item.setChecked(bool(self.get_setting(key, SETTING_DEFAULTS[key])))
            item.pad()
            rows.append(Custom(item=item,
                               on_click=lambda view, k=key: self._mini_toggle_child(k)))
        return rows

    def _mini_sync_master(self):
        # The derived master cache: mini_player_dialogs stays stored (no migration on
        # update, the old key's "fully colored mini" meaning survives) and reads all-
        # children-on, the parent checkbox's own display. Nothing in the dex gates on it
        # since the walk's first round - kept coherent so no future reader meets a stale
        # value.
        target = all(self.get_setting(key, SETTING_DEFAULTS[key])
                     for key, _ in MINI_COLOR_CHILDREN)
        if self.get_setting("mini_player_dialogs",
                            SETTING_DEFAULTS["mini_player_dialogs"]) != target:
            self.set_setting("mini_player_dialogs", target, reload_settings=False)
            self._mini_push("mini_player_dialogs")

    def _mini_toggle_all(self):
        # The Effects parent's flip-all: all-on turns every section off, anything short of
        # that turns every section on. A stored mix like the shipping [off, on, off, off]
        # is erased by one parent touch and must be re-picked by hand - that is the Effects
        # shape the reader chose (recorded in the plan so the walk knows it is not a bug).
        target = not all(self.get_setting(key, SETTING_DEFAULTS[key])
                         for key, _ in MINI_COLOR_CHILDREN)
        for key, _ in MINI_COLOR_CHILDREN:
            self.set_setting(key, target, reload_settings=False)
            self._mini_push(key)
        self._mini_sync_master()
        self._mini_rebuild()

    def _mini_toggle_child(self, key):
        self.set_setting(key, not self.get_setting(key, SETTING_DEFAULTS[key]),
                         reload_settings=False)
        self._mini_push(key)
        self._mini_sync_master()
        self._mini_rebuild()

    def _mini_toggle_expanded(self, view):
        from java import cast
        from org.telegram.ui.Cells import TextCheckCell2
        self._mini_expanded = not self._mini_expanded
        try:
            cast(TextCheckCell2, view).setCollapsed(self._mini_expanded)
        except Exception:
            pass
        self._mini_rebuild()

    def open_sources_organizer(self, _=None):
        """Opens the Java-side source manager over the fragment stack."""
        try:
            self.invoke_hook("showSourcesOrganizer")
        except Exception as e:
            self.log(f"[Crescendo] Could not open the source organizer: {e}")

    def show_debug_info(self, _=None):
        try:
            text = self.invoke_hook("lyricsDebug")
            if not text:
                text = "No lookup has run yet."
            from client_utils import get_last_fragment
            from ui.alert import AlertDialogBuilder
            fragment = get_last_fragment()
            activity = fragment.getParentActivity() if fragment is not None else None
            if activity is None:
                self.log("[Crescendo] No activity to show the lookup info in")
                return
            builder = AlertDialogBuilder(activity)
            builder.set_title("Last lookup")
            builder.set_message(str(text))
            builder.set_positive_button("OK", lambda dialog, which: dialog.dismiss())
            builder.show()
        except Exception as e:
            self.log(f"[Crescendo] Could not show lookup info: {e}\n{traceback.format_exc()}")

    def copy_logs(self, _=None):
        try:
            from android_utils import copy_to_clipboard
            text = self.invoke_hook("logs")
            copy_to_clipboard(str(text) if text else "Nothing has been looked up yet.")
        except Exception as e:
            self.log(f"[Crescendo] Could not copy the log: {e}\n{traceback.format_exc()}")

    def clear_logs(self, _=None):
        try:
            self.invoke_hook("clearLogs")
        except Exception as e:
            self.log(f"[Crescendo] Could not clear the log: {e}")
            return
        try:
            from ui.bulletin import BulletinHelper
            # The page is built from the buffer when it opens, so it empties on the next visit
            # rather than while the reader is looking at it.
            BulletinHelper.show_info("Log cleared")
        except Exception as e:
            self.log(f"[Crescendo] Could not show the cleared notice: {e}")

    def build_logs_view(self):
        """The buffer as one selectable monospaced block, tinted a line at a time by its level."""
        from android.graphics import Typeface
        from android.text import SpannableString, Spanned
        from android.text.style import ForegroundColorSpan
        from android.widget import TextView
        from org.telegram.messenger import AndroidUtilities, ApplicationLoader

        text = self.invoke_hook("logs")
        text = str(text) if text else "Nothing has been looked up yet."
        view = TextView(ApplicationLoader.applicationContext)
        view.setTextSize(12)
        view.setTypeface(Typeface.MONOSPACE)
        view.setTextColor(_text_color())
        view.setTextIsSelectable(True)
        view.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(8),
                        AndroidUtilities.dp(16), AndroidUtilities.dp(24))
        span = SpannableString(text)
        offset = 0
        for line in text.split("\n"):
            color = LOG_COLORS.get(line[:1])
            if color is not None:
                span.setSpan(ForegroundColorSpan(_signed_color(color)), offset, offset + 1,
                             Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            offset += len(line) + 1
        view.setText(span)
        return view

    def build_logs_page(self):
        """Sub-page 6: Diagnostics & Logs — the cascade's answers, the log, the exports.

        The launcher row opens this page directly (the old Settings → Debugging → Logs hop
        is gone): the three action rows sit in their own card and the scrolling log surface
        in the one below.
        """
        return [
            Header(text="Diagnostics"),
            Text(
                text="Last lookup summary",
                subtext="Which providers answered, and why the others did not",
                icon="msg_info",
                on_click=self.show_debug_info,
            ),
            Text(
                text="Copy log",
                subtext="Put the whole log on the clipboard",
                icon="msg_copy",
                on_click=self.copy_logs,
            ),
            Text(
                text="Clear log",
                subtext="Empty the buffer; the page refills as lookups run",
                icon="msg_delete",
                on_click=self.clear_logs,
            ),
            Divider(),
            # The block is as tall as it needs to be and the settings list scrolls it; a second
            # scroll container inside the list would fight the page for the gesture.
            #
            # A factory rather than a fixed view: a ready-made view cannot be attached to a second
            # page, so the Logs entry stopped opening once it had been opened once. A factory builds
            # a fresh block per attach, which is how the order block and the steppers work too.
            Header(text="Lookup Log"),
            Custom(factory=LogsFactory.instance.java),
            Divider(text="Live ring buffer of lyrics cascade queries, provider responses, and parser "
                         "timing."),
        ]

    # --- Cache and notices ---------------------------------------------------------------------

    def notice(self, text):
        """A one-line bulletin, used by the rows that change something without a page of their own."""
        try:
            from ui.bulletin import BulletinHelper
            BulletinHelper.show_info(text)
        except Exception as e:
            self.log(f"[Crescendo] Could not show a notice: {e}")

    def clear_lyrics_cache(self, _=None):
        """Empties the stored lookups, in memory and on disk, and says how many went."""
        try:
            removed = int(self.invoke_hook("clearLyricsCache") or 0)
        except Exception as e:
            self.log(f"[Crescendo] Could not clear the lyrics cache: {e}")
            return
        self.notice("Cleared %d stored lookup%s" % (removed, "" if removed == 1 else "s"))

    def clear_translation_cache(self, _=None):
        """Empties the stored translations, machine and human alike, and says how many went."""
        try:
            removed = int(self.invoke_hook("clearTranslationCaches") or 0)
        except Exception as e:
            self.log(f"[Crescendo] Could not clear the translation cache: {e}")
            return
        self.notice("Cleared %d stored translation%s" % (removed, "" if removed == 1 else "s"))

    def clear_canvas_cache(self, _=None):
        """Empties the canvas memo, its resolved ids and the cached MP4s; the next song asks again."""
        try:
            removed = int(self.invoke_hook("clearCanvasCaches") or 0)
        except Exception as e:
            self.log(f"[Crescendo] Could not clear the canvas cache: {e}")
            return
        self.notice("Cleared the canvas state and %d cached video%s"
                    % (removed, "" if removed == 1 else "s"))

    # --- The settings page --------------------------------------------------------------------

    #
    # Phase 101's revamp: the flat 44-setting page became a category launcher plus six
    # focused sub-pages (create_sub_fragment, the host's own ui_tweaks pattern). Every
    # sub-page's cards open with a Header and close with a Divider so setSections() draws
    # separated rounded cards in both header modes; the stored keys, defaults, stop lists
    # and push paths are all untouched — a row move is never a list reorder (item order is
    # storage). Every sub-page runs under _safe_sub, so a build error logs and lands on a
    # fallback card instead of throwing into the host activity.

    def _safe_sub(self, title, build):
        """A sub-page callback that cannot take the host activity down with it.

        The callback runs fresh on every open on the plugins queue (settings_styles.md
        Addendum 2 §3); a throw inside it would otherwise surface straight into the
        settings list, where one TypeError empties every row of the page. A builder error
        logs and lands on a one-row fallback card instead — the rest of the plugin, and
        the host activity, carry on.
        """

        def page():
            try:
                return build()
            except Exception as e:
                self.log(f"[Crescendo] {title} sub-page failed to build: {e}\n"
                         f"{traceback.format_exc()}")
                return [
                    Header(text=title),
                    Text(
                        text="This page failed to load",
                        subtext="The error is in the log; the rest of the plugin is unaffected",
                        red=True,
                    ),
                    Divider(),
                ]

        return page

    def build_style_page(self):
        """Sub-page 1: Player & Style — the sheet's own looks.

        Card 1 the sheet-and-cover picks, card 2 the glass buttons (the slide row is the
        section's sole slide control), card 3 the progress bar, card 4 the mini player's
        tint group with the marquee group beside it.
        """
        saving = _power_saving()
        return [
            Header(text="Sheet & Cover"),
            Selector(
                key="color_source",
                text="Colors",
                default=0,
                items=[
                    "Track artwork",
                    "Telegram theme",
                ],
                icon="msg_palette",
                on_change=lambda v: self.on_setting_changed("color_source", v),
            ),
            Selector(
                key="anim_style",
                text="Sheet transition",
                default=0,
                items=[
                    "Morph",
                    "Slide",
                ],
                icon="msg_customize",
                on_change=lambda v: self.on_setting_changed("anim_style", v),
            ),
            # The cover's animation (Phase 116), the dropdown shape per the reader's walk
            # call: Sweep keeps the sheet's own cover (the slide-away-and-fade swipe with
            # the reveal latch), Carousel runs the 13.1.1 app's cover view (the page-snap,
            # the peeking neighbour, the tilt, the app's pause-shrink), Glass (Phase 138)
            # runs the glass strip - the cover pages through a liquid-glass lens, the rim
            # slivers refracting - portrait only.
            Selector(
                key="cover_animation",
                text="Cover animation",
                default=SETTING_DEFAULTS["cover_animation"],
                items=[
                    "Sweep",
                    "Carousel",
                    "Glass (WIP)",
                ],
                icon="msg_customize",
                on_change=lambda v: self.on_setting_changed("cover_animation", v),
            ),
            # §AP: the canvas rows moved to their own top-level section (the Canvas page).
            Divider(text="Choose whether the player derives its palette from the album art or the active "
                         "Telegram theme, and how the sheet and cover art animate."),
            # The buttons' glass style (Phase 121), its own one-row card: the host's
            # SlideChooseView carries no title of its own, so the card header is the label.
            # The demotion ladder (below-33 APIs, the Effects child, the power saver, a
            # refused shader) lives on the Java side and never rewrites this stop.
            Header(text="Buttons"),
            self._glass_style_row(),
            # The buttons' tint toggle (Phase 146): the r10-r27 factory/lock machinery deleted
            # for a plain conditional Switch in the loaded-amount row's shape — visible only
            # on the engine glass stops (the ones it affects), no lock, no grey. ON keeps the
            # reduced accent on the active dots + the play pill; OFF is the monochrome look.
            # The stored value rides invisibly while the row hides, like the Effects group's
            # Wavy-progress child.
            *self._glass_tint_row(),
            # The glass edges (walk r19): the rim's own override, applying to every engine
            # surface (the buttons and the bar's Liquid/Frosted stops). Follow extera rides
            # the host's glass-edge setting — the pre-r19 behaviour — and the other three pin
            # it: Off is bare glass, Solid the divider ring, Glare the shadow depth + lines.
            Selector(
                key="glass_edges",
                text="Glass edges",
                default=SETTING_DEFAULTS["glass_edges"],
                items=[
                    "Follow extera",
                    "Off",
                    "Solid",
                    "Glare",
                ],
                icon="msg_customize",
                on_change=lambda v: self.on_setting_changed("glass_edges", v),
            ),
            Divider(text="Liquid refracts the cover backdrop through a lens shader; Frosted blurs it; "
                         "MD3 uses solid tonal surfaces."),
            Header(text="Progress Bar"),
            # The old Style-section Wavy progress switch retired into the Effects group; this
            # row picks the bar's whole look instead (Phase 69) — walk r2 gave it the buttons
            # row's slide shape with the stops in the same order: Wavy holds the MD3 position
            # ("md3 for the progress would be wavy"), then the engine stops, the hand-drawn
            # capsule last as "Legacy". The demotion ladder (below-31/33 APIs, the
            # Effects child, the power saver, a refused shader) lives on the Java side and
            # never rewrites this stop. The non-Wavy stops grey the Effects child - none of
            # them has a wave to still.
            self._progress_style_row(),
            # The bar's tint toggle (Phase 146): the bar's own show/hide switch beside the
            # style row it follows, visible only on the engine stops. ON is the old tinted
            # bar (the tonal capsule wash + the accent played fill); OFF the monochrome bar.
            *self._bar_tint_row(),
            # The bar's loaded-amount fill (walk r16), beside the style row it applies to:
            # the lighter fill from the playhead to the buffered edge gates off on every
            # style — wavy's buffer zone and the glass family's white creep alike. A plain
            # Switch (no lock, no grey — it is a look toggle, not an effect cost).
            Switch(
                key="bar_loaded_fill",
                text="Show loaded amount",
                subtext="Fills the bar with a lighter colour toward the buffered edge, in "
                        "every style",
                default=SETTING_DEFAULTS["bar_loaded_fill"],
                icon="msg_customize",
                on_change=lambda v: self.on_setting_changed("bar_loaded_fill", v),
            ),
            Divider(),
            Header(text="Mini Player & Titles"),
            # The colored mini player's group (Phase 118): the master plus its four
            # section switches - Background tint / Controls / Artist / Track, the Effects
            # group's expandable shape. The subtext slot now carries the "n/4" counter
            # (the cell carries one line); Phase 114's job comment moved into
            # _mini_group_rows.
            *self._mini_group_rows(),
            # The Scrolling titles group (Phase 70's follow-up) beside it: its own expandable
            # row with an "in the player" and an "outside the player" child, greyed like the
            # mini group under Telegram's power saving (the master switch flips only its two
            # children). The same expandable card shape, so the two groups stack cleanly.
            *self._marquee_group_rows(saving),
            # The Bar-in-chats toggle is gone (Phase 151, the reader's release call): the
            # compact player above the conversation is unconditional. The stored keys go
            # inert by construction — apply_settings only iterates SETTING_SETTERS, and the
            # Java side lost the pref with the gate.
            Divider(text="Tint parts of the pinned mini player from the cover palette and choose where "
                         "long track titles scroll."),
        ]

    def build_lyrics_page(self):
        """Sub-page 2: Lyrics & Preview — the renderer's looks, motion and sources."""
        return [
            # The inline lyrics preview (Phase 100) at the top: the real renderer at a fixed
            # row height playing the Homecoming hook on loop, so every look flip below lands
            # on it live - the look wires poke the attached row directly, and the page pays
            # exactly one row of height. Its run-gates are the view's own attach/visibility
            # aggregates, so the move to the page's top cannot break its liveness.
            Header(text="Live Preview"),
            Custom(factory=PreviewFactory.instance.java),
            Divider(text="Changes to font, motion, vocal folding, blur, and scroll style below update "
                         "this preview live."),
            # The Use Apple font slide row, its own one-row card (the reader's call, Phase
            # 99): the host's SlideChooseView carries no title of its own — the options live
            # above the track, nothing names the control — so the card header is the label.
            # Off is the phone's family everywhere, Full wears the shipped faces on the whole
            # page, Lyrics only keeps them on the lyrics. Built through _font_mode_row so the
            # pick can write its index back into the item (the settings list outlives the
            # visit).
            Header(text="Use Apple Font"),
            self._font_mode_row(),
            Divider(text="Apply the bundled faces to the lyrics surface, the track header, or the whole "
                         "player."),
            Header(text="Appearance & Motion"),
            Switch(
                key="lyrics_keep_finished_white",
                text="Keep finished lines white",
                subtext="Off, only the line being sung is white, the way the app draws it",
                default=SETTING_DEFAULTS["lyrics_keep_finished_white"],
                icon="msg_brightness_high",
                on_change=lambda v: self.on_setting_changed("lyrics_keep_finished_white", v),
            ),
            Switch(
                key="lyrics_original_word_motion",
                text="Less pronounced motion",
                subtext="Sung words grow and lift a little less than the default",
                default=SETTING_DEFAULTS["lyrics_original_word_motion"],
                icon="msg2_animations",
                on_change=lambda v: self.on_setting_changed("lyrics_original_word_motion", v),
            ),
            Switch(
                key="lyrics_fold_background",
                text="Fold background vocals",
                subtext="A background vocal tucks under its line and folds away when it is not "
                        "singing, giving its room back to the lines below",
                default=SETTING_DEFAULTS["lyrics_fold_background"],
                icon="ic_group_collapse_00",
                on_change=lambda v: self.on_setting_changed("lyrics_fold_background", v),
            ),
            # The show flags left the old page in Phase 52: translation has its own section
            # and a checkmark in the player's 3-dot menu, and romanization is parked as a
            # whole until its phases come back — the Java flag stays as it shipped, nothing
            # new reads it, and the rows return with that work.
            Switch(
                key="lyrics_show_source",
                text="Show source under lyrics",
                subtext="The 'Synced lyrics · Spicy Lyrics' line under the lyrics panel",
                default=SETTING_DEFAULTS["lyrics_show_source"],
                icon="msg_text_outlined",
                on_change=lambda v: self.on_setting_changed("lyrics_show_source", v),
            ),
            Switch(
                key="lyrics_credits",
                text="Show credits",
                subtext="The 'Written by' and community lines under the last lyric",
                default=SETTING_DEFAULTS["lyrics_credits"],
                icon="msg_text_outlined",
                on_change=lambda v: self.on_setting_changed("lyrics_credits", v),
            ),
            Custom(factory=BlurSliderFactory.instance.java),
            Divider(),
            Header(text="Scrolling"),
            # Selector takes no subtext (plugin-docs/plugin-settings.md): passing one raised
            # inside the settings list builder and took every row of the page down with it.
            Selector(
                key="lyrics_scroll_style",
                text="Scroll style",
                default=SETTING_DEFAULTS["lyrics_scroll_style"],
                items=[
                    "Glide",
                    "Smooth",
                    "Apple Music",
                ],
                icon="arrows_select",
                on_change=lambda v: self.on_setting_changed("lyrics_scroll_style", v),
            ),
            Selector(
                key="lyrics_scroll_lead",
                text="Early scroll",
                default=0,
                items=[
                    "Off",
                    "150 ms",
                    "250 ms",
                    "400 ms",
                    "600 ms",
                ],
                icon="arrows_select",
                on_change=lambda v: self.on_setting_changed("lyrics_scroll_lead", v),
            ),
            # The stagger sits below Early scroll (the reader's call, 2026-11-11): the timing
            # rows read before the shape toggle they feed. A row move only - the key, its
            # default and the push are untouched; the subtext describes the cascade locally.
            Switch(
                key="lyrics_staggered_scroll",
                text="Staggered scroll",
                subtext="Lines below the one being sung follow the scroll a beat later, each "
                        "50 ms after the one above it",
                default=SETTING_DEFAULTS["lyrics_staggered_scroll"],
                icon="arrows_select",
                on_change=lambda v: self.on_setting_changed("lyrics_staggered_scroll", v),
            ),
            Switch(
                key="lyrics_static_autoscroll",
                text="Auto-scroll unsynced lyrics",
                subtext="Lyrics without timing scroll through at the song's pace, from top to "
                        "bottom",
                default=SETTING_DEFAULTS["lyrics_static_autoscroll"],
                icon="arrows_select",
                on_change=lambda v: self.on_setting_changed("lyrics_static_autoscroll", v),
            ),
            Divider(),
            Header(text="Sources & Cache"),
            Text(
                text="Preferred lyrics sources",
                subtext="Reorder active providers or disable sources you do not use",
                icon="msg_list",
                on_click=self.open_sources_organizer,
            ),
            Text(
                text="Clear lyrics cache",
                subtext="Remove cached lyrics from disk and re-fetch on the next play",
                icon="msg_delete",
                on_click=self.clear_lyrics_cache,
            ),
            Divider(),
        ]

    def build_effects_page(self):
        """Sub-page 3: Background & Effects — the cover field's looks and the perf budget."""
        saving = _power_saving()
        return [
            # The Background section (Phase 132): the scope dropdown retired for the style
            # slide row — the SlideChooseView carries no title of its own (the 1.12.205
            # lesson), so the section header names it and the stop order is storage once
            # shipped: Fluid · MD3 · Amoled (System died at walk r1 — it drew what MD3
            # draws). The dimness slider rides under it, Fluid-only, and the beat rows keep
            # their places.
            Header(text="Background"),
            self._background_style_row(),
            Custom(factory=DimSliderFactory.instance.java),
            # The Background rhythm picker (Phase 105): a factory row rather than a Selector,
            # because a Selector cannot grey. Its gate now also reads the style (Phase 132) —
            # the beat features are warp features and sleep on every static stop.
            Custom(factory=RhythmRowFactory.instance.java),
            self._tempo_follow_row(),
            Divider(text="The background's style and dimness, how it reacts to the track's "
                         "beat and BPM, and the canvas videos behind it."),
            # §AP (walk r1): the Canvas section rides this page as its own card — the master
            # and its two option rows (the option rows conditionally included on the master).
            *self.build_canvas_page(),
            # The Effects group (Phase 65B, decomposed by Phase 101): the parent keeps only
            # its six toggles, and the two framerate selectors sit OUTSIDE the expansion so
            # the caps are always reachable. The artistic tuning rows live on their feature
            # pages now (the plan's decomposition).
            Header(text="Effects & Performance"),
            *self._effects_group_rows(),
            # Selector takes no subtext (the AGENTS blank-page trap); the caption below
            # carries the trade-offs for the whole group.
            Selector(
                key="perf_framerate",
                text="Lyrics framerate",
                default=SETTING_DEFAULTS["perf_framerate"],
                items=list(PERF_FPS_ITEMS),
                icon="msg_info",
                on_change=lambda v: self.on_setting_changed("perf_framerate", v),
            ),
            # The Background framerate (Phase 120), the warp's own cap beside the lyrics one:
            # the row gained its "Lyrics" sibling naming the same day (the reader's walk
            # call) — two framerate rows need names that say which is which.
            Selector(
                key="background_framerate",
                text="Background framerate",
                default=SETTING_DEFAULTS["background_framerate"],
                items=list(BACKGROUND_FPS_ITEMS),
                icon="msg_info",
                on_change=lambda v: self.on_setting_changed("background_framerate", v),
            ),
            Divider(text="Telegram's power saving is on - effects are off until it ends." if saving else
                         "Everything on costs battery and heat - switch off what you can live without. "
                         "Telegram's power saving turns it all off until it ends."),
        ]

    def build_canvas_page(self):
        """§AP (walk r1): the Canvas section's rows, folded into the Background & Effects
        page (the reader: "just give it its own section in background and effects").

        The master and its two option rows. The option rows are conditionally included on
        the master's live state (the _live_style_stop shape — Java live, store fallback, so
        a failed getter falls back to the store rather than showing rows the master hides),
        and the flip reloads the page in place (the crossfade children's shape — the reload
        list gates on canvas_enabled). Called from build_effects_page after its rows.
        """
        master = _canvas_master_live(self)
        if master is None:
            master = bool(self.get_setting("canvas_enabled",
                                           SETTING_DEFAULTS["canvas_enabled"]))
        rows = [
            # The Canvas master switch (Phase 68, the §O revamp): the finder's only gate.
            # Off — the default, the phase's §G decision — means no request ever leaves the
            # phone; on, the track's canvas is looked up once and memoised (misses included,
            # 24 h). §AR: the master is the feature — the old ambient switch is retired (with
            # it off nothing was ever drawn, so its meaning did not survive the row).
            Header(text="Canvas"),
            Switch(
                key="canvas_enabled",
                text="Canvas background",
                subtext="Looks up Spotify's short canvas videos and paints them behind the player",
                default=SETTING_DEFAULTS["canvas_enabled"],
                icon="msg_customize",
                on_change=lambda v: self.on_setting_changed("canvas_enabled", v),
            ),
        ]
        if master:
            rows.extend([
                # §AQ: the auto-tint drop — while the canvas is up the controls' cover tints
                # deactivate exactly as the two tint switches' OFF does, and return when the
                # canvas stops. Defaults off like everything canvas.
                Switch(
                    key="canvas_tint_drop",
                    text="Untint controls on reveal",
                    subtext="Deactivates the controls' cover tint while the canvas is up",
                    default=SETTING_DEFAULTS["canvas_tint_drop"],
                    icon="msg_customize",
                    on_change=lambda v: self.on_setting_changed("canvas_tint_drop", v),
                ),
                # §AS (walk r1): the auto-hide — the cover hides with the tap-hide's own
                # animation, measured from the canvas's first frame (the tint drop's own
                # moment), once per seat (a manual un-hide changes nothing until the next
                # song). Defaults Instant.
                Selector(
                    key="canvas_auto_hide",
                    text="Auto-hide cover",
                    default=SETTING_DEFAULTS["canvas_auto_hide"],
                    items=[
                        "Off",
                        "Instant",
                        "1 s",
                        "3 s",
                    ],
                    icon="msg_customize",
                    on_change=lambda v: self.on_setting_changed("canvas_auto_hide", v),
                ),
                # §BC: the ambient band's scope — where the bottom's ambient melt shows.
                # Retires the all-clear switch (its stored value migrates on the Java
                # load side: ON = edge-to-edge = Off, OFF = the band = Both).
                Selector(
                    key="canvas_ambient_band",
                    text="Ambient band",
                    default=SETTING_DEFAULTS["canvas_ambient_band"],
                    items=[
                        "Off",
                        "Full only",
                        "Full + immersive",
                        "Immersive only",
                    ],
                    icon="msg_customize",
                    on_change=lambda v: self.on_setting_changed("canvas_ambient_band", v),
                ),
                # §BA: the immersive dock — the host's own immersive shape (the title and
                # the bar dock to the bottom, the controls fade) on the reference's idle
                # dwell; any touch brings the chrome back.
                Switch(
                    key="canvas_immersive",
                    text="Immersive on idle",
                    subtext="After a few seconds the title and progress bar dock to the "
                            "bottom and the controls fade — canvas only",
                    default=SETTING_DEFAULTS["canvas_immersive"],
                    icon="msg_customize",
                    on_change=lambda v: self.on_setting_changed("canvas_immersive", v),
                ),
            ])
        # §BH: the clear sits OUTSIDE the master's gate — a stuck canvas state is exactly
        # what the reader reaches for while the feature is off or misbehaving.
        rows.append(Text(
            text="Clear canvas cache",
            subtext="Forget remembered canvases and cached videos; the next song asks again",
            icon="msg_delete",
            on_click=self.clear_canvas_cache,
        ))
        rows.append(Divider(text=(
            "Canvas videos come from Spotify for the playing track only; the options "
            "below shape how the canvas presents." if master else
            "Enable Canvas background to look up the playing track's short canvas video."
        )))
        return rows

    def build_playback_page(self):
        """Sub-page 4: Playback — the crossfade (Phase 77a) and the normalizer (Phase 77b).

        The masters shipped off - the source plugins were on by being installed, and a
        behaviour-changing default the reader never asked for is not ours to make (PLANS 77,
        decision 2); Phase 151 flipped the crossfade's fresh-install default to on. Off, each
        card shows the switch and a hint caption only; flipping it on reveals its children in
        place (the reload gate rides crossfade_enabled / normalizer_enabled in
        on_setting_changed).
        """
        crossfade_on = bool(self.get_setting("crossfade_enabled",
                                             SETTING_DEFAULTS["crossfade_enabled"]))
        rows = [
            Header(text="Crossfade"),
            # The crossfade, @zwylair's zwyCrossfade ported into our dex (credit per its
            # header). Audio behaviour apart from everything visual.
            Switch(
                key="crossfade_enabled",
                text="Crossfade",
                subtext="Blend the end of one track into the beginning of the next",
                default=SETTING_DEFAULTS["crossfade_enabled"],
                icon="player",
                on_change=lambda v: self.on_setting_changed("crossfade_enabled", v),
            ),
        ]
        if crossfade_on:
            rows.extend([
                Custom(factory=CrossfadeAutoSliderFactory.instance.java),
                Custom(factory=CrossfadeManualSliderFactory.instance.java),
                # Selector takes no subtext (the AGENTS blank-page trap).
                Selector(
                    key="crossfade_curve",
                    text="Fade curve",
                    default=SETTING_DEFAULTS["crossfade_curve"],
                    items=["Equal power", "Linear"],
                    icon="msg_photo_curve",
                    on_change=lambda v: self.on_setting_changed("crossfade_curve", v),
                ),
            ])
        rows.append(Divider(text=(
            "Transition duration applies when a track finishes on its own; On manual switch "
            "applies when you tap next, previous, or a queue row."
            if crossfade_on else
            "Enable Crossfade to configure automatic and manual transition durations and the fade curve."
        )))
        normalizer_on = bool(self.get_setting("normalizer_enabled",
                                              SETTING_DEFAULTS["normalizer_enabled"]))
        rows.extend([
            Header(text="Volume normalization"),
            # The normalizer, @zwylair's zwyVolumeNormalizer ported into our dex (credit per
            # its header); settings-only per the reader's call, no 3-dots entry.
            Switch(
                key="normalizer_enabled",
                text="Volume normalization",
                subtext="Bring every track to about the same loudness",
                default=SETTING_DEFAULTS["normalizer_enabled"],
                icon="ic_vol_unmute",
                on_change=lambda v: self.on_setting_changed("normalizer_enabled", v),
            ),
        ])
        if normalizer_on:
            rows.append(Custom(factory=NormalizerOffsetSliderFactory.instance.java))
            rows.append(Switch(
                key="normalizer_leveling",
                text="Level volume inside a track",
                subtext="Bring the quiet and loud parts of one track closer together",
                default=SETTING_DEFAULTS["normalizer_leveling"],
                on_change=lambda v: self.on_setting_changed("normalizer_leveling", v),
            ))
        rows.append(Divider(text=(
            "The offset makes every track louder or quieter than its normalized loudness, and "
            "leveling evens out the quiet and loud parts of one track. Tracks that are not "
            "downloaded yet are not analyzed - only the offset applies to them."
            if normalizer_on else
            "Enable Volume normalization to even out loudness across tracks. Tracks are analyzed "
            "while they play and cached for the next time."
        )))
        return rows

    def build_translations_page(self):
        """Sub-page 5: Translations — the Java-owned engine settings and the cache.

        All the preference rows are Java-owned: the defaults are read from PlayerHook at
        build, the changes push straight back, and nothing lands in Python storage — so the
        page can never disagree with the engine about the target, the provider or the key.
        Consent is the card itself: picking a provider sends the lyrics to it, and the key
        row says so.
        """
        gemini = str(self.invoke_hook("getTranslationProvider") or "") == "gemini"
        rows = [
            Header(text="Translation"),
            Selector(
                key="translation_target",
                text="Translate into",
                default=self.translation_target_index(),
                items=[name for _, name in self.translation_languages()],
                icon="msg_translate",
                on_change=lambda v: self.on_setting_changed("translation_target", v),
            ),
            Selector(
                key="translation_provider",
                text="Translation provider",
                default=1 if gemini else 0,
                items=[
                    "Google Translate",
                    "Gemini",
                ],
                icon="msg_customize",
                on_change=lambda v: self.on_setting_changed("translation_provider", v),
            ),
        ]
        # The key row shows only while Gemini is picked; the stored key survives hidden,
        # untouched (the reveal rides the _perf_rebuild in the provider branch).
        if gemini:
            rows.append(Input(
                key="gemini_key",
                text="Gemini API key",
                default=str(self.invoke_hook("getGeminiKey") or ""),
                subtext="The lyrics are sent to the provider you pick. Get a key free at "
                        "aistudio.google.com; leave blank to stay on Google.",
                icon="msg_edit",
                on_change=lambda v: self.on_setting_changed("gemini_key", v),
            ))
        rows.extend([
            Switch(
                key="translate_auto",
                text="Translate automatically",
                subtext="Every loaded song is sent to the provider without asking",
                default=bool(self.invoke_hook("isTranslateAuto")),
                icon="msg_premium_translate",
                on_change=lambda v: self.on_setting_changed("translate_auto", v),
            ),
            Switch(
                key="human_translation",
                text="Human translations from Genius",
                subtext="Genius.com's human-written translations replace the machine's where "
                        "they match; turning this on contacts genius.com",
                default=bool(self.invoke_hook("isHumanTranslation")),
                icon="msg_premium_translate",
                on_change=lambda v: self.on_setting_changed("human_translation", v),
            ),
            Divider(text="Translations appear beneath each lyric line when enabled from the player menu "
                         "or automatically."),
            Header(text="Cache"),
            Text(
                text="Clear translation cache",
                subtext="Forget every stored translation; the next song asks the provider again",
                icon="msg_delete",
                on_click=self.clear_translation_cache,
            ),
            Divider(),
        ])
        return rows

    def create_settings(self):
        # The page being rebuilt discards every view the last build made, and with them the
        # slider delegates this list was keeping alive. Phase 101 leaves the clears alone:
        # the suspected live-ref wipe is probe-gated (the plan's Implementation §2) — the
        # rhythm-pick label check runs during the walk, and the clears stay unless it
        # reproduces.
        _BLUR_SLIDER_REFS.clear()
        _CROSSFADE_SLIDER_REFS.clear()
        _RHYTHM_ROW_REFS.clear()
        _RHYTHM_VALUE_REFS.clear()
        try:
            # The category launcher: the hero header card, then the six-row card. The header
            # and the closing Divider stay as EMPTY rows (the reader's call, 1.12.491: no
            # "Categories" title, no closing caption) — they are what setSections() breaks
            # the rounded cards on (AGENTS §8), so they keep their slots and drop their
            # text; the empty title band also reads as the bit of space the reader asked
            # for between the header and the categories. The sub-pages build on demand
            # (Addendum 2 §3: the callback runs fresh on every open, with an activity
            # context behind it).
            return [
                # The hero header (Phase 152): display-only — nothing in it is a setting,
                # and a header build failure leaves an empty first row, not a broken page
                # (the factory's own try/except plus this list's fallback below).
                Custom(factory=HeaderFactory.instance.java),
                Header(text=""),
                Text(
                    text="Player & Style",
                    # The launcher subtexts stay short (the walk r1 call): on a narrow screen
                    # a long list cuts mid-word, so each row names its headliners only.
                    subtext="Colors, cover, glass & mini player",
                    icon="msg_theme",
                    link_alias="cat_style",
                    create_sub_fragment=self._safe_sub("Player & Style", self.build_style_page),
                ),
                Text(
                    text="Lyrics & Preview",
                    subtext="Preview, font, motion & sources",
                    icon="msg_photo_text2",
                    link_alias="cat_lyrics",
                    create_sub_fragment=self._safe_sub("Lyrics & Preview", self.build_lyrics_page),
                ),
                Text(
                    text="Background & Effects",
                    subtext="Cover field, canvas, rhythm & framerates",
                    icon="msg_blur_radial",
                    link_alias="cat_effects",
                    create_sub_fragment=self._safe_sub("Background & Effects", self.build_effects_page),
                ),
                Text(
                    text="Playback",
                    subtext="Crossfade durations & fade curve",
                    icon="msg_filled_data_music",
                    link_alias="cat_playback",
                    create_sub_fragment=self._safe_sub("Playback", self.build_playback_page),
                ),
                Text(
                    text="Translations",
                    subtext="Language, provider & Genius",
                    icon="msg_translate",
                    link_alias="cat_translations",
                    create_sub_fragment=self._safe_sub("Translations", self.build_translations_page),
                ),
                Text(
                    text="Diagnostics & Logs",
                    subtext="Lookup report, log & clipboard",
                    icon="msg_log",
                    link_alias="cat_logs",
                    create_sub_fragment=self._safe_sub("Diagnostics & Logs", self.build_logs_page),
                ),
                Divider(),
            ]
        except Exception as e:
            # A launcher build error must not empty the host's settings list: log and land
            # on the fallback card.
            self.log(f"[Crescendo] Launcher settings page failed to build: {e}\n"
                     f"{traceback.format_exc()}")
            return [
                Header(text="Crescendo"),
                Text(
                    text="Settings failed to load",
                    subtext="The error is in the log; the player itself is unaffected",
                    red=True,
                ),
                Divider(),
            ]
