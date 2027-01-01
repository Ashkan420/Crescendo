package crescendo.player;

import android.media.MediaExtractor;
import android.media.MediaFormat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.Locale;

/**
 * The track's quality facts behind the Details submenu: format, bitrate, sample rate and bit
 * depth, read the way the 13.1.1 player's own Details submenu reads them — its
 * {@code TrackQuality} ported class-for-class (exteraGram-13.1.1 decompile, TrackQuality.java).
 *
 * <p>Two stages. The instant answer ({@link #get}) comes from the filename's extension or the
 * mime, with the bitrate estimated from size over duration — no disk access, so the submenu can
 * build with it right away. Then {@link #load} asks a MediaExtractor on
 * {@link CrescendoQueue#QUEUE} for the file's real mime, sample rate and bitrate (and, for
 * FLAC, the bit depth parsed out of STREAMINFO), and the refined Info replaces the estimates —
 * the sheet's callback re-runs its setDetail and the rows re-write in place. Estimates and
 * probe results share one cache keyed on document.id and never evicted: session-bounded, tiny
 * objects, exactly the app's own shape.</p>
 *
 * <p>Every failure path degrades to the estimates: a probe error is logged via FileLog and the
 * extractor is released on every path; a file the extractor cannot open keeps the
 * extension/mime answer. Nothing here touches the view.</p>
 */
public abstract class TrackQuality {

    private static final HashMap<Long, Info> cache = new HashMap<>();

    /** One track's quality facts, as the Details rows print them. */
    public static final class Info {
        public int bitrateKbps;
        public int bitsPerSample;
        public String format;
        public boolean probed;
        public int sampleRate;

        public String formatBitrate() {
            if (bitrateKbps > 0) {
                return PlayerStrings.format("quality_kbps", bitrateKbps);
            }
            return null;
        }

        public String formatSampleRate() {
            if (sampleRate <= 0) {
                return null;
            }
            // A whole kHz prints as an integer ("48 kHz"), anything else one US-point decimal
            // ("44.1 kHz") — the app's own split (TrackQuality :44-46).
            float kHz = sampleRate / 1000.0f;
            int whole = (int) kHz;
            return PlayerStrings.format("quality_khz", kHz == whole
                    ? String.valueOf(whole) : String.format(Locale.US, "%.1f", kHz));
        }

        public String formatBitDepth() {
            if (bitsPerSample > 0) {
                return PlayerStrings.format("quality_bits", bitsPerSample);
            }
            return null;
        }
    }

    /** The instant answer: the cached Info when there is one, else the extension/mime estimate. */
    public static Info get(MessageObject messageObject) {
        TLRPC.Document document = messageObject != null ? messageObject.getDocument() : null;
        if (document == null) {
            return null;
        }
        Info cached = cache.get(document.id);
        return cached != null ? cached : describe(document, messageObject.getDuration(), null);
    }

    /**
     * The probe, when it is worth one: a document with a local file that exists and no probe
     * result yet. Runs on the host's global queue (one stat on the caller's thread to learn
     * that, the same single stat the app accepts), and the refined Info lands on the UI thread
     * through the callback — null-safe on the sheet's side.
     */
    public static void load(MessageObject messageObject, Utilities.Callback<Info> callback) {
        final TLRPC.Document document = messageObject != null ? messageObject.getDocument() : null;
        if (document == null || cache.containsKey(document.id)) {
            return;
        }
        final File localFile = PlayerActions.getLocalFile(messageObject);
        if (localFile == null || !localFile.exists()) {
            return;
        }
        final double duration = messageObject.getDuration();
        CrescendoQueue.QUEUE.postRunnable(() -> {
            final Probe probe = probe(localFile);
            AndroidUtilities.runOnUIThread(() -> {
                Info info = describe(document, duration, probe);
                cache.put(document.id, info);
                callback.run(info);
            });
        });
    }

    /**
     * One Info out of whatever is known: the probe's answers where it ran, the extension/mime
     * and the size-over-duration estimate where it did not. The app's describe verbatim
     * (TrackQuality :98-119).
     */
    private static Info describe(TLRPC.Document document, double duration, Probe probe) {
        Info info = new Info();
        info.probed = probe != null;
        String format = probe != null ? probe.format : null;
        if (format == null) {
            format = formatFromDocument(document);
        }
        info.format = format;
        long bps = probe != null ? probe.bitrate : 0L;
        if (bps <= 0) {
            long size = document.size;
            if (size > 0 && duration > 1.0d) {
                bps = (long) ((size * 8) / duration);
            }
        }
        info.bitrateKbps = (int) Math.round(bps / 1000.0d);
        if (probe != null) {
            info.sampleRate = probe.sampleRate;
            info.bitsPerSample = probe.bitsPerSample;
        }
        return info;
    }

    /**
     * The format from the filename: aac/m4a and oga/ogg are named outright, any other
     * extension of four characters or fewer is the name upper-cased, a longer one is a
     * filename suffix nobody named a codec after and falls to the mime. The app's
     * formatFromDocument (TrackQuality :121-144).
     */
    private static String formatFromDocument(TLRPC.Document document) {
        String fileName = FileLoader.getDocumentFileName(document);
        int dot = fileName != null ? fileName.lastIndexOf('.') : -1;
        if (dot >= 0 && dot < fileName.length() - 1) {
            String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
            switch (ext) {
                case "aac":
                case "m4a":
                    return "AAC";
                case "oga":
                case "ogg":
                    return "OGG";
                default:
                    return ext.length() <= 4 ? ext.toUpperCase(Locale.ROOT) : null;
            }
        }
        return formatFromMime(document.mime_type);
    }

    /** The format from the mime, the app's switch verbatim (TrackQuality :146-184). */
    private static String formatFromMime(String mime) {
        if (mime == null) {
            return null;
        }
        switch (mime.toLowerCase(Locale.ROOT)) {
            case "audio/x-flac":
            case "audio/flac":
                return "FLAC";
            case "audio/vorbis":
                return "Vorbis";
            case "audio/x-m4a":
            case "audio/mp4a-latm":
            case "audio/aac":
            case "audio/mp4":
                return "AAC";
            case "audio/x-wav":
            case "audio/wav":
            case "audio/vnd.wave":
            case "audio/wave":
                return "WAV";
            case "audio/ac3":
                return "AC3";
            case "audio/mp3":
            case "audio/mpeg":
                return "MP3";
            case "audio/ogg":
                return "OGG";
            case "audio/alac":
                return "ALAC";
            case "audio/eac3":
                return "E-AC3";
            case "audio/opus":
                return "Opus";
            default:
                return null;
        }
    }

    /**
     * The extractor walk: the first audio/* track's mime decides the format ("audio/raw"
     * falls to the 12-byte header magic — raw PCM containers), with the sample rate and the
     * bitrate off the same MediaFormat. The extractor is released on every path — the app's
     * release structure as written (TrackQuality :186-219).
     */
    private static Probe probe(File file) {
        Probe probe = new Probe();
        MediaExtractor extractor = new MediaExtractor();
        try {
            try {
                extractor.setDataSource(file.getAbsolutePath());
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat trackFormat = extractor.getTrackFormat(i);
                    String mime = trackFormat.getString("mime");
                    if (mime != null && mime.startsWith("audio/")) {
                        probe.format = "audio/raw".equals(mime) ? formatFromHeader(file) : formatFromMime(mime);
                        if (trackFormat.containsKey("sample-rate")) {
                            probe.sampleRate = trackFormat.getInteger("sample-rate");
                        }
                        if (!trackFormat.containsKey("bitrate")) {
                            break;
                        }
                        probe.bitrate = trackFormat.getInteger("bitrate");
                        break;
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            extractor.release();
            if ("FLAC".equals(probe.format)) {
                probe.bitsPerSample = readFlacBitsPerSample(file);
            }
            return probe;
        } catch (Throwable t) {
            extractor.release();
            throw t;
        }
    }

    /**
     * The 12-byte header magic for raw tracks: fLaC, RIFF…WAVE, FORM…AIFF. The app's
     * formatFromHeader (TrackQuality :221-257) with its try-with-resources restored from the
     * decompile's expanded form.
     */
    private static String formatFromHeader(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] header = new byte[12];
            if (in.read(header) != 12) {
                return null;
            }
            if (header[0] == 'f' && header[1] == 'L' && header[2] == 'a' && header[3] == 'C') {
                return "FLAC";
            }
            if (header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                    && header[8] == 'W' && header[9] == 'A' && header[10] == 'V' && header[11] == 'E') {
                return "WAV";
            }
            if (header[0] == 'F' && header[1] == 'O' && header[2] == 'R' && header[3] == 'M'
                    && header[8] == 'A' && header[9] == 'I' && header[10] == 'F') {
                return "AIFF";
            }
            return null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * FLAC's bit depth, parsed out of STREAMINFO: the file's first 26 bytes after the "fLaC"
     * marker are the streaminfo block (its first byte's high bits zero — block type 0, not the
     * last block), and bits-per-sample spans bytes 20-21's high five bits, stored one less
     * than the real width. The app's formula verbatim (TrackQuality :259-283).
     */
    private static int readFlacBitsPerSample(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] block = new byte[26];
            if (in.read(block) != 26 || block[0] != 'f' || block[1] != 'L' || block[2] != 'a'
                    || block[3] != 'C' || (block[4] & 0x7F) != 0) {
                return 0;
            }
            return ((((block[21] & 0xFF) | ((block[20] & 0xFF) << 8)) >> 4) & 0x1F) + 1;
        } catch (Exception e) {
            FileLog.e(e);
            return 0;
        }
    }

    /** The extractor's answers; every field degrades to zero/null when the probe did not run. */
    public static final class Probe {
        long bitrate;
        int bitsPerSample;
        String format;
        int sampleRate;

        private Probe() {
        }
    }
}
