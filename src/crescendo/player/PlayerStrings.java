package crescendo.player;

import java.util.Locale;

/**
 * The player's own text.
 *
 * <p>The plugin ships in English: the interface, the settings and every lyric-related message use
 * the same wording as the Spicy Lyrics plugin and its mobile port, so the two read as one product.
 */
public final class PlayerStrings {

    private PlayerStrings() {
    }

    public static String get(String key) {
        switch (key) {
            case "lyrics":
                return "Lyrics";
            case "queue":
                return "Up next";
            // Phase 107: the queue header's two literals — the app's PlayerQueueSearch hint and
            // PlayerQueueAdd description exist only in the 13.1.1-era string tables, so ours ship
            // as literals (the verified host strings, ReverseOrder among them, ride R.string).
            case "queue_search":
                return "Search in queue";
            case "queue_add":
                return "Add to music";
            case "shuffle":
                return "Shuffle";
            case "speed":
                return "Playback speed";
            case "pitch":
                return "Pitch";
            case "seek":
                return "Seek";
            case "open":
                return "Open player";
            case "classic":
                return "Classic player";
            case "settings":
                return "Player settings";
            case "equalizer":
                return "Equalizer";
            case "lyric_sources":
                return "Lyric sources";
            case "sources_organizer_title":
                return "Lyrics sources";
            case "sources_intro":
                return "The providers are asked in order: the first one that answers with "
                    + "word-timed lyrics wins, and a line-synced answer is kept as a fallback "
                    + "you can switch to from the lyrics footer.";
            case "sources_active":
                return "Active";
            case "sources_hidden":
                return "Deactivated";
            case "sources_info":
                return "Tap a source to hide it; drag to change the order the providers are asked in.";
            case "sources_hidden_info":
                return "Deactivated sources are never asked for lyrics. Tap one to bring it back "
                    + "in its old slot.";
            case "sources_reset":
                return "Reset to default";
            case "sources_configure":
                return "Configure sources";
            case "sources_online":
                return "Search lyrics online";
            case "sources_online_info":
                return "Off, the providers are never asked - only lyrics stored in the audio "
                    + "file show.";
            case "sources_key":
                return "Spicy Lyrics client key";
            case "sources_key_hint":
                return "Your own publishable sl_pk_ key from Spicy's developer catalogue. "
                    + "Leave blank to use the built-in one.";
            case "delay_entry":
                return "Lyric delay";
            case "translate_toggle":
                return "Translate lyrics";
            case "translate_started":
                return "Translating…";
            case "translate_failed":
                return "Translation failed";
            case "delay_scope_every":
                return "Every song";
            case "delay_scope_song":
                return "This song";
            case "delay_nothing_playing":
                return "Nothing is playing";
            case "search_again":
                return "Search again";
            case "automatic":
                return "Automatic";
            case "automatic_hint":
                return "Best timing first, your order as the tiebreak";
            // What each state a provider can be in reads on the quick sources page; the ids are
            // LyricsSource.Attempt's outcome names, so an unknown one falls back to the key.
            case "source_state_hit":
                return "Answered";
            case "source_state_miss":
                return "No match";
            case "source_state_failed":
                return "Failed";
            case "source_state_timeout":
                return "No answer in time";
            case "source_state_off":
                return "Turned off";
            case "source_state_skipped":
                return "Skipped";
            case "source_state_shadowed":
                return "Not used";
            case "source_state_never":
                return "Not asked yet";
            case "source_state_checking":
                return "Still checking…";
            // The marker on the row the panel is showing, after the state it is in.
            case "showing_suffix":
                return " · showing";
            // The fallback note when a pinned source has nothing for the song; %s is its name.
            case "source_fallback":
                return "%s has no lyrics for this song, so the usual pick is shown";
            case "eq_power":
                return "Power";
            case "eq_tone":
                return "Tone";
            case "eq_limiter":
                // Poweramp's own word, and the one-word register of the state pills.
                return "Limit";
            case "eq_audio_info":
                return "Audio info";
            case "eq_bass":
                return "Bass";
            case "eq_treble":
                return "Treble";
            case "eq_on":
                return "On";
            case "eq_off":
                return "Off";
            case "eq_reset_title":
                return "Reset equalizer?";
            case "eq_reset_message":
                return "All band gains and the preamp go back to 0 dB.";
            case "eq_reset":
                return "Reset";
            case "eq_cancel":
                return "Cancel";
            case "karaoke":
                return "Karaoke";
            case "karaoke_on":
                return "On";
            case "karaoke_off":
                return "Off";
            case "karaoke_stereo":
                return "Karaoke needs a stereo track";
            case "karaoke_lite":
                return "Lite";
            case "karaoke_advanced":
                return "Advanced";
            case "no_lyrics_title":
                return "No lyrics yet";
            case "no_lyrics_text":
                return "Search the enabled providers for this track.";
            case "find_lyrics":
                return "Find lyrics";
            case "lyrics_searching":
                return "Searching for lyrics…";
            case "lyrics_not_found":
                return "Lyrics not found";
            case "lyrics_not_found_text":
                return "None of the providers returned lyrics for this track.";
            case "lyrics_error":
                return "Couldn't load lyrics";
            case "lyrics_error_text":
                return "Check your connection and try again.";
            case "retry":
                return "Try again";
            case "loading_lyrics":
                return "Loading Lyrics";
            case "instrumental":
                return "Instrumental";
            case "instrumental_text":
                return "This track has no lyrics.";
            case "source_synced_file":
                return "Synced lyrics from the file";
            case "source_plain_file":
                return "Lyrics from the file";
            case "source_instrumental_file":
                return "Instrumental · from the file";
            // The Details submenu's three labels the 12.x jar has no string id for (the app's
            // PlayerInfo* ids are 13.1.1-only); the submenu's other rows ride the host's own
            // strings and localize with it. The values are the app's English exactly.
            case "details_format":
                return "Format";
            case "details_sample_rate":
                return "Sample Rate";
            case "details_bit_depth":
                return "Bit Depth";
            // The duration label's accessibility action (Phase 117): the description names what
            // the next tap shows, the app's own rule (MusicPlayerSheet seeds it at construction
            // the same way). The ids PlayerShowDuration/PlayerShowRemaining are 13.1.1-only,
            // so the English ships here like the Details labels above.
            case "time_show_duration":
                return "Show duration";
            case "time_show_remaining":
                return "Show remaining time";
            // The sleep timer (Phase 143, the reference's row and submenu): the row label,
            // the submenu's off/presets-tail entries and the three bulletin sentences. The
            // preset minutes and the remaining-left count ride format() below.
            case "timer":
                return "Sleep timer";
            case "timer_off":
                return "Turn off";
            case "timer_track":
                return "End of track";
            case "timer_hour":
                return "1 hour";
            case "timer_cancel":
                return "Sleep timer is off";
            case "timer_fired":
                return "Sleep timer: playback paused";
            default:
                return key;
        }
    }

    public static String format(String key, Object... args) {
        switch (key) {
            case "source_synced":
                return String.format(Locale.getDefault(), "Synced lyrics · %1$s", args);
            case "source_plain":
                return String.format(Locale.getDefault(), "Lyrics · %1$s", args);
            case "source_instrumental":
                return String.format(Locale.getDefault(), "Instrumental · %1$s", args);
            case "tracks":
                return String.format(Locale.getDefault(), "%1$d tracks", args);
            case "track_of":
                // The app's R.string.PlayerTrackOf (its strings.xml:873) — the id exists only in
                // the 13.1.1 table, not the 12.x compile jar, so the literal ships here.
                return String.format(Locale.getDefault(), "Track %1$d of %2$d", args);
            case "source_state_hit_sync":
                return String.format(Locale.getDefault(), "Answered: %1$s", args);
            // The Details submenu's quality templates — the app's PlayerQuality* strings
            // (aapt2 dump verbatim; 13.1.1-only ids, so the formats ship here).
            case "quality_kbps":
                return String.format(Locale.getDefault(), "%1$d kbps", args);
            case "quality_khz":
                return String.format(Locale.getDefault(), "%1$s kHz", args);
            case "quality_bits":
                return String.format(Locale.getDefault(), "%1$d-bit", args);
            // The sleep timer's three templates (Phase 143, the reference's own shapes):
            // the preset row ("45 min"), the armed row's subtext ("45 min left") and the
            // set bulletin ("Sleep timer: 45 min").
            case "timer_min":
                return String.format(Locale.getDefault(), "%1$d min", args);
            case "timer_left":
                return String.format(Locale.getDefault(), "%1$d min left", args);
            case "timer_set":
                return String.format(Locale.getDefault(), "Sleep timer: %1$s", args);
            default:
                return String.format(Locale.getDefault(), key, args);
        }
    }

    /** A delay as the settings steppers print it: "+250 ms", "-100 ms", "0 ms". */
    public static String signedMs(int valueMs) {
        return (valueMs > 0 ? "+" : "") + valueMs + " ms";
    }

    /**
     * One provider's last outcome as the quick sources page prints it — the copy the settings
     * page's Python table used, moved here. {@code timing} is the document's own sync name when
     * the provider answered, empty otherwise.
     */
    public static String sourceState(String state, String timing) {
        if ("hit".equals(state)) {
            String sync;
            if (timing == null) {
                sync = "";
            } else {
                switch (timing.toUpperCase(Locale.ROOT)) {
                    case "SYLLABLE":
                        sync = "word-timed";
                        break;
                    case "LINE":
                        sync = "line-timed";
                        break;
                    case "PLAIN":
                        sync = "plain text";
                        break;
                    default:
                        sync = timing;
                        break;
                }
            }
            return sync.isEmpty() ? get("source_state_hit")
                    : format("source_state_hit_sync", sync);
        }
        return get("source_state_" + state);
    }
}
