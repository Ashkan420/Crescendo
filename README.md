<div align="center">

<picture>
  <source
    media="(max-width: 640px)"
    srcset="assets/intro_phone.webp"
  >
  <img
    src="assets/intro.webp"
    width="840"
    alt="Crescendo's intro: the name rises out from under the logo tile and sings letter by letter over a slowly drifting fluid background."
  >
</picture>
    
<hr>

**An expressive music player for [exteraGram](https://github.com/exteraSquad/exteraGram)**<br>
Synced lyrics · Equalizer · Karaoke · Canvas · Fluid backgrounds

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-3d3d4d?style=flat-square&labelColor=2b2b38)](https://www.gnu.org/licenses/gpl-3.0.html)
[![Needs exteraGram 12.10.1 or newer](https://img.shields.io/badge/exteraGram-12.10.1%20or%20newer-3d3d4d?style=flat-square&labelColor=2b2b38)](https://github.com/exteraSquad/exteraGram)

<p align="center">
<a href="https://t.me/bichniga"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/cards/channel-dark.svg"><img src="assets/cards/channel-light.svg" alt="Telegram channel @bichniga"></picture></a>
<a href="https://t.me/dogzushi"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/cards/developer-dark.svg"><img src="assets/cards/developer-light.svg" alt="Developer @dogzushi"></picture></a>
<a href="https://github.com/Ashkan420/Crescendo/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/cards/releases-dark.svg"><img src="assets/cards/releases-light.svg" alt="Download the latest release"></picture></a>
</p>


</div>

Crescendo replaces exteraGram's music player with a full-screen Material 3 sheet and a mini
player tinted from the cover on every chat bar, and adds a lyrics panel fed by six providers.
Everything is configurable in the plugin's settings.

> [!IMPORTANT]
> Needs exteraGram **12.10.1** or newer. The fluid lyric background needs Android 13 or newer;
> on older devices it falls back to a static one.

## Install

1. Get the latest `crescendo-<version>.plugin` from
   [Releases](https://github.com/Ashkan420/Crescendo/releases/latest).
2. Open it with exteraGram and install it.
3. Enable **Crescendo** under *Settings → Plugins*, then restart the app.

<br>

<details open>
<summary><strong>Showcase</strong></summary>

<br>

<!-- Main landscape video -->
<div align="center">

  https://github.com/user-attachments/assets/7396fbde-d41e-4832-aba4-7e1801c8f5b7

</div>

<br>

<!-- Main portrait videos -->
<div align="center">
  <table>
    <tr>
      <td align="center" width="50%">
        <video src="https://github.com/user-attachments/assets/6e389699-c96d-48a6-a367-185984ea78e8" controls width="100%"></video>
      </td>
      <td align="center" width="50%">
        <video src="https://github.com/user-attachments/assets/0c5d7058-d096-4000-96dc-a56f16e4a3f4" controls width="100%"></video>
      </td>
    </tr>
  </table>
</div>

<br>

<details>
<summary><strong>See more</strong></summary>

<br>

<!-- Additional landscape video -->
<div align="center">

  https://github.com/user-attachments/assets/119942ca-6143-42fd-aa84-137c49379e66

</div>

<br>

<!-- Additional portrait videos -->
<div align="center">
  <table>
    <tr>
      <td align="center" width="50%">
        <video src="https://github.com/user-attachments/assets/7f6d9092-d4f1-44d1-b391-4d159b3f51fa" controls width="100%"></video>
      </td>
      <td align="center" width="50%">
        <video src="https://github.com/user-attachments/assets/0cd6a1ec-c701-47be-aefd-4fdd34f4d445" controls width="100%"></video>
      </td>
    </tr>
  </table>
</div>

</details>
</details>

## Features

### Player & lyrics

<img src="assets/icons/player.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Full-screen player**: A Material 3 sheet with a smooth open/close morph, artwork-derived colors, playback speed, queue, and an option to return to the stock player.

<img src="assets/icons/mini.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Colored mini player**: A cover-tinted mini player integrated into the chat bar, with swipe-to-dismiss.

<img src="assets/icons/lyrics.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Synced lyrics**: Word-by-word timing, feathered highlighting, spring-following scroll, distance blur, interlude dots, and translations.

<img src="assets/icons/sources.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Six lyric providers**: Spicy Lyrics, AMLL TTML DB, lrc.red, Unison, LRCLIB, and LRCMux, with configurable priority and a per-track source picker.

### Visual experience

<img src="assets/icons/background.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Fluid backgrounds**: Artwork-driven fluid animations that can react to the beat, alongside flat Material and AMOLED styles.

<img src="assets/icons/canvas.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Spotify Canvas**: The track's Canvas video loops behind the player. Disabled by default.

<img src="assets/icons/seek.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Seek bars**: Android 13/14 wave bar and Liquid Glass capsules, with haptic feedback.

### Audio controls

<img src="assets/icons/equalizer.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Equalizer**: A draggable frequency curve with preamp and limiter.

<img src="assets/icons/karaoke.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Karaoke**: Vocal isolation in Lite and Aggressive modes, with an adjustable strength slider.

<img src="assets/icons/crossfade.svg" width="24" align="top" alt="">&nbsp;&nbsp;**Crossfade & volume normalization**: Smooth transitions between tracks and consistent playback loudness.

Everything is configurable in the plugin's settings. The player's three-dots menu contains the per-track source picker, lyric delay, karaoke, translations, and equalizer.





## Credits

Crescendo began as a fork of **Material Player** by
[@RnPlugins](https://t.me/RnPlugins) ([@YouRooni](https://github.com/YouRooni/plugins)), itself a
port of [exteraless](https://github.com/exteraless/exteraless)' Material You player, and was rebuilt from there.

- The crossfade and the volume normalizer are ports of
  [@zwylair](https://t.me/zwylair)'s zwyCrossfade and zwyVolumeNormalizer.
- Several pieces (the mini player, the palette and tone code, the expressive controls) are
  ported from exteraGram's own source.
- The fluid background is a port of [@kawarp/core](https://github.com/better-lyrics/kawarp)
  (MIT).
- The lyrics panel follows the design of [Spicy Lyrics](https://github.com/Spikerko/spicy-lyrics)
  and [Spicy Lyrics Mobile](https://github.com/spicylyrics/mobile).

## License

Released under the [GNU General Public License v3.0](https://www.gnu.org/licenses/gpl-3.0.html).
