# Crescendo

A port and rework of the full-featured Material 3 (Material You) music player from exteraless for
exteraGram, with a Spicy Lyrics–style lyrics panel:

- **PlayerSheet**: a full-screen Material Design 3 bottom-sheet player, with a smooth open/close
  morph, a blurred backdrop, dynamic colors from the artwork, save-to-profile, playback speed, the
  queue stage, and a way into the stock player.
- **MiniPlayerUiHelper**: the app's own new-style mini player, restyled in place on every chat's
  context bar — the cover ring, the swipe-to-dismiss, the shrink on scroll. The bar's tap opens
  this player instead of the app's; the long-press keeps the app's scroll-to-message.
- **LyricsView**: the lyrics panel. Word-by-word timing with a feathered wipe across each word, a
  spring-following scroll, the distance blur ladder, held-word letter motion, interlude dots, an
  edge fade under the song card, CJK-aware wrapping, RTL fills, per-line translations — fed by a
  six-provider cascade, see below.
- **The background**: the reference's Kawarp field on API 33 and up (an AGSL domain-warp pass over
  a blurred cover texture, with safe fallbacks), a style row — Fluid (the warp) / MD3 (the app's
  flat cover tone) / Amoled (pure black) — with a Fluid-only dimness slider, and an optional
  beat-follow mode: a 24-band analyzer reads the playing audio and drives the field's brightness
  and the wave bar's tempo.
- **WavySeekBar**: the animated wave seek bar from Android 13/14, plus the app's Liquid Glass
  capsule as a second style, with tap/drag haptics.
- **PlayerColors**: palette generation from the artwork (Material Color Utilities: Monet, Celebi,
  Score) through the app's own tone roles, so every surface keeps the seed's hue without going
  grey or neon.
- **Equalizer**: a DynamicsProcessing engine on the playing session — a draggable curve with
  preamp, and a Poweramp-style Limit pill that guards the sum so boosting cannot clip.
- **Karaoke**: a vocal-isolation processor on the audio sink — Lite and Aggressive shapes, an
  Advanced low-cutoff control, a live strength slider.
- **PlayerCrossfade**: the ending track fades out while the next one fades in — on a track's own
  end or on a manual switch, with equal-power or linear curves and per-switch durations.
- **Volume normalization**: every track is brought to about the same loudness — quiet ones louder,
  loud ones quieter. Each track is analyzed while it plays (cached for the next time), with an
  optional volume offset, and the boost rides the equalizer's input gain so the Limit pill still
  guards it.

## Credits

- The crossfade and the volume normalizer are ports of [@zwylair](https://t.me/zwylair)'s
  zwyCrossfade and zwyVolumeNormalizer plugins, per their headers' credit request.

## Lyrics pipeline

`PlayerSheet` parses what the file carries (`LyricsParser.parse`, TTML or LRC or plain) but shows
it only as the fallback: the cascade answers first, and the file's lyrics appear when no provider
knows the track, or straight away when online lookups are off. `LyricsRepository` runs the cascade:

1. `LyricsQueryBuilder` normalizes artist, title and album, and `LyricsSource.LyricsQuery` keys the
   result on artist, title and duration.
2. `LyricsSources` applies the reader's order and switches from `PlayerConfig`.
3. The first provider is asked alone; after 1000 ms the rest are asked in parallel.
4. Each provider has 15000 ms — the reference's own deadline, raised past the old 3500 ms that was
   shorter than a cold TLS handshake on mobile data. The lookup settles as soon as the best answer
   has word timing and nothing ranked above it is still pending.
5. Answers are ranked by sync quality first — syllable, then line, then plain — and by the
   provider order only as a tiebreak, which is what the mobile app's `RemoteLyricsSource.select()`
   does. `LyricsStore` caches the lookup on disk under `cacheDir/lyrics`, keyed by the provider
   order and switches.
6. The three-dots menu picks a per-track source: tapping a provider pins it for that song, asks it
   alone, and shows what it got; an empty pin falls back to Automatic with a bulletin.
7. Every step is written to `LyricsLog`, a 500-line ring buffer that the settings page shows; see
   **Diagnostics & Logs** under Settings. It is what replaced diagnosing a track through adb.

Providers: `SpicyLyricsSource` (`sl_pk_…` key, Spotify id resolved through `SpotifyCatalog`),
`AmllSource` (AMLL TTML DB), `LrcRedSource` (lrc.red, ISRC where possible), `UnisonSource`,
`LrclibSource`, `LrcMuxSource`.

Translations: `TranslationEngine` swaps each lyric line for its translation with the original kept
in the markup — machine translations through the configured provider, plus Genius's human
translations when the song page carries them. The **Translations** settings section holds the
provider, the target language and the display mode; the three-dots menu toggles it per song.

The renderer is a plain hardware-accelerated `View` — `LyricsSurface` draws with precomputed
`StaticLayout`s, a cached `LinearGradient` positioned by a reused `Matrix` for the word wipe, and
`BlurMaskFilter` for the distance blur. Nothing is allocated in `onDraw`: `LyricsMeasure` lays the
document out once per size and setting change, `LyricsMotion` holds the constants ported from the
reference apps, and `LyricsScroll` runs the spring that anchors the active line on the app's
anchors (a compact mode reads the line at the top of the box).

The motion follows the reference's `AppleMusicMotion` rather than approximating it:

- a word rises on the reference's critically damped spring as it starts to be sung, and the whole
  line drops together when the line ends;
- a held word (1000 ms or longer) is split into its letters, and each letter swells, pushes away
  from the middle, glows and bobs in turn;
- a line that has just been sung settles back over `LINE_SETTLE_MS`, the distance blur fades over
  `BLUR_FADE_MS` instead of stepping, and an instrumental break's three dots run the
  `AppleMusicMotion.Dots` envelope — fade in, breathe, dip and rise, pop away;
- a line-synced document fills top to bottom as one block at the same text size as a word-synced
  one, with a glow that peaks mid-line, instead of being drawn small and static.

## Settings

The launcher is six category rows, each opening its own sub-page:

- **Player** — the mini player (with its four colored sections), the bar in chats, the header's
  texts, the duration label (remaining vs total), the scrolling titles (marquee).
- **Lyrics** — online lookups, the font (the shipped lyric faces or the phone's family, full or
  lyrics-only scope), the source organizer (the pill-stack page that orders and enables the
  providers), the lyric delay, translations, the Spicy key.
- **Style** — the background style row and its dimness, the glass style of the buttons, the blur
  strength, the glow, the lyric column.
- **Effects** — per-effect switches (ring wave, progress wave, background motion, distance blur,
  glow), a framerate cap, and the beat-following background row.
- **Playback** — crossfade (master, durations, curve), the volume normalizer and its offset.
- **Diagnostics & Logs** — the `LyricsLog` buffer, the per-source view of the last lookup, the
  cache clears.

The three-dots menu in the player carries the quick rows: the per-track source picker, the lyric
delay, the karaoke popup, translations, and the equalizer sheet.

## Files

`PlayerSheet` (the sheet, its lyrics panel and the morph), `MiniPlayerUiHelper` (the chat bar's
mini), `PlayerActions`, `PlayerTransitionSource`, `CrescendoPlayer`, `PlayerHook` (the static entry
point and the hooks) for the player itself; `PlayerColors`, `ColorTones`, `CoverColorExtractor`,
`PlayerArt`, `PlayerIcon`, `CoverImage`, `MorphButton`, `ExpressiveStateDrawable`,
`GlassBackdrop`, `GlassFillDrawable`, `LiquidGlassEffect`, `WavySeekBar`, `ControlsRow`,
`PlayerCoverCarousel` for the look; `PlayerQueueView` (the queue stage), `PlayerQueueSheet`,
`PlayerSpeedSheet`, `PlayerDelayView`, `PlayerEqSheet`, `PlayerEqCurveView`, `PlayerEqEngine`,
`PlayerNormalizer`, `KaraokeController`, `KaraokeProcessor`, `PlayerKaraokeView`, `PlayerCrossfade`
for the sound and the extras; `LyricsSource`, `LyricsSources`, `LyricsQueryBuilder`,
`SpotifyCatalog` and one file per provider (`SpicyLyricsSource`, `AmllSource`, `LrcRedSource`,
`UnisonSource`, `LrclibSource`, `LrcMuxSource`) for the fetch side; `LyricsRepository`,
`LyricsStore`, `LyricsHttp`, `LyricsLog`, `LyricsDocument`, `LyricsParser` for the pipeline;
`LyricsView`, `LyricsSurface`, `LyricsMeasure`, `LyricsMotion`, `LyricsScroll`, `LyricsScrollTrail`,
`LyricsBackgroundView`, `KawarpField`, `RhythmAnalyzer`, `RhythmController`, `StackBlur`,
`MarqueeTextView`, `CjkDetector`, `GraphemeSegmenter`, `LyricsPreviewView` for the renderer; and
the `translation/` package (engine, caches, providers) for the translated lines.

## Hooks

- `BaseFragment.showDialog(Dialog)` and `AudioPlayerAlert.show()` — intercept Telegram's audio
  player and open `PlayerSheet` instead.
- `FragmentContextView.checkPlayer(boolean)` — inserts and drives the chat bar's mini player
  (the app's own helper ported); `handlePlayerTouch(boolean)` — the bar's tap opens the sheet.
- `VideoPlayer.preparePlayer(...)` — wraps the fresh audio sink at bind time so the karaoke
  processor and the equalizer survive the app's crossfade rebuilds.
- `MediaController`'s play/pause/cleanup paths — the crossfade's fade jobs and the host's own
  fade suppression.
