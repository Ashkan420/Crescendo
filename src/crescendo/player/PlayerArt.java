package crescendo.player;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.LruCache;

import androidx.palette.graphics.Palette;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.audioinfo.AudioInfo;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;

public final class PlayerArt {

    public interface SeedCallback {
        void onSeed(int seed);
    }

    /** Delivers a freshly extracted embedded cover to a surface that bound nothing to draw. */
    public interface FileCoverCallback {
        void onFileCover(Bitmap bitmap);
    }

    private static final LruCache<String, Integer> seeds = new LruCache<>(64);
    // The app's glowCache (CoverColorExtractor :25): the four glow colours ranked beside the
    // seed, keyed the same and evicted in the same breath. Sized above seeds on purpose - the
    // app runs all four of its caches at 96, and a glow cache that never evicts before the seed
    // cache guarantees every cached seed finds its glow at bind; a miss there only falls back to
    // fromSeed's own synthesis, but the cache hit is the app's setCoverGlow path (:2338).
    private static final LruCache<String, int[]> glows = new LruCache<>(96);
    // The owned file covers, one per track, keyed by PlayerArt.key. Phase 149 F4: sized in
    // bytes now — roughly the four most recent arts at the full cap — where the old count-2
    // cache re-ran the up-to-1400² (~7.8 MB) copy on the UI thread every third track, and a
    // shuffled return paid it again. A fresh track still copies exactly once as before; only
    // re-visits stop re-paying. Evicted entries are simply dropped - the pixels live on the
    // Java heap since API 26 and the GC owns them, and an explicit recycle would risk pulling
    // them from under a receiver still drawing one.
    private static final LruCache<String, Bitmap> ownedCovers = new LruCache<String, Bitmap>(
            24 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    // The probe's DEFINITIVE burn: a complete file whose extraction yielded no embedded
    // cover (a cover-less rip) never answers, so it must not cost an extraction on every
    // visit. Survives PlayerArt.evict on purpose - the probe is art identity, not a look
    // setting a reopen should re-derive. Phase 157 split the old burn in two; Phase 158 r3
    // narrowed it to the no-art case only - a SUCCESS is guaranteed by the owned art itself
    // (the entry's ownedCovers presence check), because the byte-capped cache evicts while
    // a burn would stay and the cover would stick on the thumb until a full app restart.
    private static final LruCache<String, Boolean> coverProbed = new LruCache<>(64);
    // Phase 157, the PENDING-FILE soft state: the key's last fileless or partial attempt, in
    // elapsedRealtime ms. A streamed track's first probe used to burn the once-per-session
    // flag with it, so the download completing minutes later never re-asked and every surface
    // (and the palette with it) stayed on the thumb art until a full app restart - the
    // 1.12.501 caveat's recorded sub-case. The soft state re-arms the probe on the bind
    // cycle's next visit past PROBE_RETRY_MS; only a complete file's empty extraction (a
    // cover-less rip) stays burned.
    private static final LruCache<String, Long> coverSoftProbed = new LruCache<>(64);
    // The soft state's re-arm interval. The mini's periodic binds re-run the arming every few
    // seconds while the track plays; the interval keeps a never-downloading stream from
    // re-probing on every visit while still healing a completed download within half a
    // minute. Walk-movable dial (Phase 157, CP5 judges the flood side, CP2 the heal side).
    private static final long PROBE_RETRY_MS = 20_000L;
    // The "no local file" info line, once per key per session like the refusal warn below -
    // with the soft state re-probing, the line itself must not flood the Logs page.
    private static final java.util.HashSet<String> nofileLogged = new java.util.HashSet<>();
    // The stale-audioInfo refusal's Logs-page line, once per key per session. The check itself
    // re-runs on every rebind (the mini's periodic binds, the carousel's neighbour refreshes,
    // every sheet open) and a streamed track - whose probe can never answer, no local file -
    // repeated the same warn for the whole session and flooded the Logs page (the reader's
    // report). Session-lifetime like coverProbed; the probe's own outcome line completes the
    // story per track.
    private static final java.util.HashSet<String> refusalLogged = new java.util.HashSet<>();
    // Surfaces waiting for a probe's delivery, the requestSeed pending shape. UI-thread only:
    // registrations arrive from the bind paths, the delivery posts back through runOnUIThread.
    // Phase 158 Part C: the list PERSISTS across the soft rounds - a PENDING-FILE delivery
    // no longer releases its waiters empty, so a surface that armed during the stream window
    // still receives the recovery when the file lands, whoever's re-probe delivers it. Only
    // a recovery and the definitive burn release the list.
    private static final HashMap<String, ArrayList<FileCoverCallback>> coverPending = new HashMap<>();
    // The keys with a probe in flight (or mid-classification at the landing). Phase 158:
    // "a pending list exists" no longer means "a probe is running" - the list persists
    // across the soft rounds - so the in-flight state is its own marker. UI-thread only,
    // like coverPending.
    private static final java.util.HashSet<String> coverProbing = new java.util.HashSet<>();
    // The self-scheduled re-probes, one runnable per key whose last outcome was PENDING-FILE.
    // The old heal rode binds: some surface re-binding past PROBE_RETRY_MS re-armed the probe,
    // and while the player sheet sits open on a static track NOTHING rebinds - the mini binds
    // on FCV events and track switches only (checkPlayer, never periodically), and the sheet's
    // own fileLoaded rebind fires once at the event. A download landing within the interval of
    // the last bind joined its waiters to the pending list and left them there until a reopen
    // rebind - the reader's "newly downloaded songs stay low quality until i reopen the
    // player", and a streamed completion that never posts fileLoaded healed on no path at
    // all. Each PENDING-FILE outcome now schedules its key's re-probe past the interval; the
    // retry re-arms itself while the key still has waiters and dies with the delivery. One
    // runnable per soft key, PROBE_RETRY_MS apart - the pacing the interval already promised.
    // UI-thread only, like coverPending.
    private static final java.util.HashMap<String, Runnable> coverRetries = new java.util.HashMap<>();
    // The owned copy's size cap. CoverColorExtractor's upgrade rule only promotes a source
    // larger than 1.5x the cached one, and no other source in this pipeline (iTunes artwork,
    // document thumbs) ships above 1200 px - so a 1400 grade never loses to one and the seed's
    // grading matches the uncapped bitmap everywhere it can matter.
    private static final int COVER_CAP = 1400;
    // The upgrade machinery, CoverColorExtractor's own caches (sourceSizes/sourceKeys :26-27):
    // the biggest source a seed was derived from - its max pixel dimension and its image key -
    // is what lets a later ask tell "same art again" from "better art landed". Same capacity as
    // seeds and evicted beside it; pendingSizes/pendingKeys (:29-30) record what is in flight
    // for the key, so a newer, bigger ask supersedes an older run's delivery instead of both
    // firing. They ride the pending monitor below.
    private static final LruCache<String, Integer> sourceSizes = new LruCache<>(64);
    private static final LruCache<String, String> sourceKeys = new LruCache<>(64);
    private static final HashMap<String, Integer> pendingSizes = new HashMap<>();
    private static final HashMap<String, String> pendingKeys = new HashMap<>();
    private static final ArrayList<Pending> pending = new ArrayList<>();

    private static final class Pending {
        final String key;
        final SeedCallback callback;

        Pending(String key, SeedCallback callback) {
            this.key = key;
            this.callback = callback;
        }
    }

    private PlayerArt() {
    }

    public static String key(MessageObject messageObject) {
        if (messageObject == null) {
            return null;
        }
        TLRPC.Document document = messageObject.getDocument();
        if (document != null && document.id != 0) {
            return "d" + document.id;
        }
        return "m" + messageObject.getDialogId() + "_" + messageObject.getId();
    }

    public static Integer cachedSeed(MessageObject messageObject) {
        String key = key(messageObject);
        return key == null ? null : seeds.get(key);
    }

    /** The cached glow set for the track, or null when no extraction has ranked one yet. */
    public static int[] cachedGlow(MessageObject messageObject) {
        String key = key(messageObject);
        return key == null ? null : glows.get(key);
    }

    /**
     * Forgets a track's seed, so the next request re-derives it from the art. The player sheet
     * calls this when it goes away: a reopen must read the cover again, not replay the first
     * extraction the cache kept for the track (an art upgrade or a changed setting would
     * otherwise stay unseen until the next track).
     */
    public static void evict(MessageObject messageObject) {
        String key = key(messageObject);
        if (key != null) {
            seeds.remove(key);
            glows.remove(key);
            sourceSizes.remove(key);
            sourceKeys.remove(key);
            // pendingSizes/pendingKeys stay: a run still in flight must be able to drain and
            // deliver to the callbacks already waiting on it - clearing the maps under it would
            // strand them until the next ask for the key re-records and drains.
        }
    }

    public static boolean isPlaying(MessageObject messageObject) {
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        return playing != null && messageObject != null && TextUtils.equals(key(playing), key(messageObject));
    }

    /**
     * The track's file cover as a bitmap we own. The host's AudioInfo cover is a SHARED
     * instance: 13.1.1 caches AudioInfo objects across plays (AudioInfoCache, an LRU of 3) and
     * hands the same bitmap to every consumer, so a host-side recycle between plays poisons
     * the cache entry and every later back-skip serves the corpse - the blank square with no
     * placeholder note, and no seed either (requestSeed refuses recycled bitmaps), which is
     * the all-default-colours half. The copy is taken once per track on the first ask, so our
     * receivers and the palette read pixels nothing else can recycle. A failed copy serves the
     * raw shared bitmap - today's exposure is better than a missing cover.
     */
    public static Bitmap fileCover(MessageObject messageObject) {
        if (!isPlaying(messageObject)) {
            return null;
        }
        String key = key(messageObject);
        if (key == null) {
            return null;
        }
        Bitmap owned = ownedCovers.get(key);
        if (owned != null) {
            if (!owned.isRecycled()) {
                return owned;
            }
            // Defensive: nothing recycles our copies, but a dead entry is as good as absent.
            ownedCovers.remove(key);
        }
        AudioInfo info = MediaController.getInstance().getAudioInfo();
        Bitmap cover = info != null ? info.getCover() : null;
        if (cover == null) {
            return null;
        }
        // The host's audioInfo can be the PREVIOUS track's at a crossfade boundary — the
        // recycled AudioInfo flips its fields incrementally (the document id first, the
        // attachment after), so its cover copied under this track's key is the poisoned
        // pairing the stuck-tint report traced end to end (the mini's and the carousel's
        // "f" deliveries both read here). The AudioInfo names its own source file, and the
        // file name carries the document id — the same digits the art key carries. An info
        // whose cover file doesn't name this track answers null, and the surfaces ride the
        // per-mo-safe thumb paths until the host's info catches up.
        java.io.File coverFile = info.getCoverFile();
        if (coverFile == null || key.length() < 2 || !coverFile.getName().contains(key.substring(1))) {
            // The bind sites arm the file probe on this refusal for a playing track (Phase
            // 151, the canonical-source answer): the surfaces ride the thumb paths until the
            // per-file extraction lands and re-runs them as an "f" source. The line logs once
            // per key per session - the bind cycle re-runs this check every few seconds for as
            // long as the track plays, and a streamed track (whose probe can never answer)
            // flooded the Logs page with it.
            if (refusalLogged.add(key)) {
                LyricsLog.warn("art", "host file cover is another track's, the file probe follows for " + key);
            }
            return null;
        }
        if (cover.isRecycled()) {
            // The corpse is the 13.1.1 signature: treat it as no art and let the bind fall to
            // the thumb or the recovery probe instead of painting a blank square.
            LyricsLog.warn("art", "host file cover recycled for " + key);
            return null;
        }
        Bitmap copy = ownedCopy(cover);
        if (copy != null) {
            ownedCovers.put(key, copy);
            return copy;
        }
        return cover;
    }

    /**
     * Probes the track's file for an embedded cover when the host's AudioInfo path came up
     * empty - a recycled instance its cache kept serving (13.1.1 shares them across plays) or
     * a null one (its playMessage leaves audioInfo null when the cache's own extraction
     * throws). The extraction is the same call the host itself makes, AudioInfo.getAudioInfo,
     * run on the global queue off the UI thread; the fresh bitmap is unshared - nothing else
     * holds it - so the delivery is ours to keep and lands in the owned cache for the next
     * bind. Callbacks join a pending list per key, so every bound surface (the sheet's cover,
     * its small card, the mini, the bar) installs the same delivery. Phase 157 splits the old
     * once-per-session burn in two: a COMPLETE file's empty extraction burns the probe for the
     * session (a cover-less rip can never answer), while a fileless or still-downloading
     * track only marks PENDING-FILE - the soft state re-arms past PROBE_RETRY_MS (the
     * scheduleProbeRetry chain now owns the re-arm; the bind-cycle arms still pace past it),
     * so a download completing mid-play heals the cover and the palette in-session.
     */
    public static void requestFileCover(MessageObject messageObject, FileCoverCallback callback) {
        String key = key(messageObject);
        if (key == null || callback == null || messageObject == null || !messageObject.isMusic()) {
            return;
        }
        if (coverProbed.get(key) != null) {
            // Definitive: the no-art burn only - a complete file yielded no embedded cover,
            // nothing will ever come, so no callback is registered.
            return;
        }
        // Phase 158 r3: an owned art is its own "done" - a SUCCESS no longer burns the
        // probe, because ownedCovers is a byte-capped LRU and a fast-flip session evicts
        // the art while the burn stays: the reader's four-song test showed each refusal
        // ("host file cover is another track's") followed by NO probe, the cover stuck on
        // the thumb across reopens until a full app restart. When the art is in hand the
        // binds read it via fileCover and no probe is owed; when it has been evicted, the
        // next arm re-probes and the delivery heals every waiting surface live.
        Bitmap owned = ownedCovers.get(key);
        if (owned != null && !owned.isRecycled()) {
            return;
        }
        // Phase 158 Part C: every armed surface JOINS the pending list - inside the soft
        // interval too - and stays joined until a real delivery (a recovery or the
        // definitive burn releases it). The list is capped: each bind's lambda self-retires
        // on delivery (its key gate refuses once the surface moved on), and drop-oldest
        // keeps a never-resolving key bounded.
        ArrayList<FileCoverCallback> waiting = coverPending.get(key);
        if (waiting == null) {
            waiting = new ArrayList<>();
            coverPending.put(key, waiting);
        }
        if (waiting.size() >= 16) {
            waiting.remove(0);
        }
        waiting.add(callback);
        if (coverProbing.contains(key)) {
            // A probe is already running - it delivers to the list this entry just joined.
            return;
        }
        long now = SystemClock.elapsedRealtime();
        Long softAt = coverSoftProbed.get(key);
        if (softAt != null && now - softAt < PROBE_RETRY_MS) {
            // The soft state's interval gate, Phase 158 shape: PACED, not refused - the
            // entry joined above, and the next arm past the interval (the mini's periodic
            // binds while the track plays, the surfaces' own rebinds, or the PENDING-FILE
            // retry below) starts the re-probe that delivers to everyone waiting.
            return;
        }
        startProbe(key, messageObject);
    }

    /**
     * The probe's START, shared by the bind-time arms and the PENDING-FILE retry: a
     * re-derivation of the local file (FileLoader resolves it live, so a file that landed
     * after the last attempt is found here), the soft-state's no-local-file record and the
     * global-queue extraction. The retry path skips the interval gate on purpose - it fires
     * exactly past it.
     */
    private static void startProbe(String key, MessageObject messageObject) {
        coverProbing.add(key);
        final File file = coverFile(messageObject);
        if (file == null || !file.exists()) {
            // Nothing to read from (a streamed or not-yet-downloaded track). Phase 157: this
            // outcome is PENDING-FILE, not a burn - the soft state records the attempt and
            // the next bind past the interval re-arms, so the download completing heals the
            // cover and the palette in-session. The line reads once per key (the re-probes
            // would otherwise repeat it); deliverFileCover's "file cover recovered" line
            // completes the story when the retry lands.
            if (nofileLogged.add(key)) {
                LyricsLog.info("art", "no local file to probe for " + key + ", the thumb art stands until the download lands");
            }
            coverSoftProbed.put(key, SystemClock.elapsedRealtime());
            deliverFileCover(key, null, file, messageObject);
            return;
        }
        LyricsLog.info("art", "probing file for a cover, " + key);
        CrescendoQueue.QUEUE.postRunnable(() -> {
            Bitmap fresh = null;
            try {
                AudioInfo info = AudioInfo.getAudioInfo(file);
                fresh = info != null ? info.getCover() : null;
            } catch (Throwable ignored) {
                // A failed extraction is a null delivery; the landing's classification
                // (complete file vs still-downloading) decides burn vs retry - Phase 157.
                // getAudioInfo(File) extracts direct, no cache, so a retry really re-reads.
            }
            final Bitmap result = fresh != null && !fresh.isRecycled() ? fresh : null;
            AndroidUtilities.runOnUIThread(() -> deliverFileCover(key, result, file, messageObject));
        });
    }

    /** The probe's landing: classify the miss, cache a fresh cover as ours, hand it to every waiter. */
    private static void deliverFileCover(String key, Bitmap bitmap, File file, MessageObject messageObject) {
        coverProbing.remove(key);
        ArrayList<FileCoverCallback> waiting = coverPending.get(key);
        if (waiting == null) {
            return;
        }
        if (bitmap == null) {
            // Phase 157, the miss's three doors. The file still short of the document's full
            // size - a stream writing chunks, a download in flight - is PENDING-FILE: the
            // soft state keeps the re-arm alive and the completed file answers on a later
            // bind. A complete file that yields no cover is the definitive no-embedded-art
            // answer and burns as the old flag did (re-probing it could never answer); an
            // absent file is PENDING-FILE by definition; an unclassifiable state retries
            // rather than burns.
            boolean burned;
            try {
                if (file != null && file.exists()) {
                    long expected = 0L;
                    if (messageObject != null) {
                        TLRPC.Document document = messageObject.getDocument();
                        if (document != null) {
                            expected = document.size;
                        }
                    }
                    burned = expected <= 0L || file.length() >= expected;
                } else {
                    burned = false;
                }
            } catch (Throwable ignored) {
                burned = false;
            }
            if (burned) {
                coverProbed.put(key, Boolean.TRUE);
                cancelProbeRetry(key);
                LyricsLog.info("art", "no embedded cover in the file, the probe is done for " + key);
                // Phase 158: the definitive answer releases the waiters - their callbacks
                // no-op on the null, and the list goes so no later joiner waits on a key
                // that can never answer.
                coverPending.remove(key);
            } else {
                // Phase 158 Part C: PENDING-FILE keeps the list - the waiters stay joined
                // for the recovery a later re-probe delivers. The re-probe is no longer left
                // to a bind happening past the interval: the schedule below makes it the
                // probe's own job (the retry comment at coverRetries).
                coverSoftProbed.put(key, SystemClock.elapsedRealtime());
                scheduleProbeRetry(key, messageObject);
                return;
            }
        } else {
            // Phase 158 r3: no burn on success - the owned art IS the guarantee, and the
            // entry's presence check re-probes when eviction takes it away. Only the
            // no-art burn is definitive.
            cancelProbeRetry(key);
            coverPending.remove(key);
        }
        Bitmap owned = bitmap != null ? ownedCopy(bitmap) : null;
        if (owned != null) {
            ownedCovers.put(key, owned);
            LyricsLog.info("art", "file cover recovered " + owned.getWidth() + "x" + owned.getHeight());
        }
        Bitmap deliver = owned != null ? owned : bitmap;
        for (int i = 0; i < waiting.size(); i++) {
            waiting.get(i).onFileCover(deliver);
        }
    }

    /**
     * The PENDING-FILE re-arm's schedule: one runnable per key, posted past
     * {@link #PROBE_RETRY_MS}. At fire the retry re-runs the probe for the key while it
     * still has waiters - a download landing mid-session delivers to every bound surface
     * (the lambdas are the bind arms') with no reopen; a stream that never downloads just
     * re-arms itself every interval, at the cost of one FileLoader file-resolution and an
     * exists() check (no extraction - there is no file). The re-probe lands PENDING-FILE
     * itself and schedules the next link, so the chain lives exactly as long as the key
     * stays a pending soft state with an interested surface.
     */
    private static void scheduleProbeRetry(final String key, final MessageObject messageObject) {
        cancelProbeRetry(key);
        Runnable retry = new Runnable() {
            @Override
            public void run() {
                coverRetries.remove(key);
                ArrayList<FileCoverCallback> waiting = coverPending.get(key);
                if (waiting == null || waiting.isEmpty() || coverProbed.get(key) != null) {
                    return;
                }
                if (!isPlayingKey(key)) {
                    // The track moved on: no surface needs this key's live heal any more (a
                    // later bind re-arms it), so the waiters go and the chain ends here. Before
                    // this, every streamed song left a waiter list and this timer behind for the
                    // life of the process, each list pinning a dismissed sheet's view tree.
                    coverPending.remove(key);
                    LyricsLog.debug("art", "pending-file waiters released, the track moved on: " + key);
                    return;
                }
                Bitmap owned = ownedCovers.get(key);
                if (owned != null && !owned.isRecycled()) {
                    return;
                }
                if (coverProbing.contains(key)) {
                    // A bind-time arm's probe is in flight - its own delivery ends the
                    // chain (a success removes the list, a PENDING-FILE schedules anew).
                    return;
                }
                startProbe(key, messageObject);
            }
        };
        coverRetries.put(key, retry);
        AndroidUtilities.runOnUIThread(retry, PROBE_RETRY_MS);
    }

    /** The scheduled re-probe's cancel - a delivery (success or the definitive burn) needs
     *  no next link. Fire-time guards make a missed cancel harmless either way. */
    private static void cancelProbeRetry(String key) {
        Runnable retry = coverRetries.remove(key);
        if (retry != null) {
            AndroidUtilities.cancelRunOnUIThread(retry);
        }
    }

    /**
     * Whether {@code key} is the track playing now: the one key whose pending-file chain is
     * worth keeping, because its download landing mid-session heals the cover live. An unreadable
     * player state answers true, so an unknown moment keeps the old behaviour.
     */
    private static boolean isPlayingKey(String key) {
        if (key == null) {
            return false;
        }
        try {
            return key.equals(key(MediaController.getInstance().getPlayingMessageObject()));
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * The local file the track plays from, AudioInfoCache.getFile's own order: the recorded
     * attach path when it exists on disk, else FileLoader's resolution of the message.
     */
    private static File coverFile(MessageObject messageObject) {
        try {
            String attachPath = messageObject.messageOwner.attachPath;
            if (!TextUtils.isEmpty(attachPath)) {
                File file = new File(attachPath);
                if (file.exists()) {
                    return file;
                }
            }
            return FileLoader.getInstance(messageObject.currentAccount).getPathToMessage(messageObject.messageOwner);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * A distinct bitmap we own, scaled down to {@link #COVER_CAP} when the source is bigger.
     * The copy is the point - createScaledBitmap returns the source itself when the dimensions
     * already match, which would leave the whole exercise holding the shared instance, so the
     * identity check re-copies. A failure returns null and the caller falls back to the raw
     * bitmap rather than lose the cover. Package-visible: PlayerHook's AudioInfoCache guard
     * poison-proofs the host's AudioInfo covers with the same shape.
     */
    static Bitmap ownedCopy(Bitmap source) {
        try {
            int w = source.getWidth();
            int h = source.getHeight();
            int max = Math.max(w, h);
            Bitmap copy;
            if (max > COVER_CAP) {
                float scale = COVER_CAP / (float) max;
                copy = Bitmap.createScaledBitmap(source, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
            } else {
                copy = source.copy(Bitmap.Config.ARGB_8888, false);
            }
            if (copy == source) {
                copy = source.copy(Bitmap.Config.ARGB_8888, false);
            }
            return copy;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The document thumb as an ImageLocation at the given size ask - the app's
     * getDocumentThumbLocation (PlayerCovers.java:34-40) verbatim: the closest
     * TL_photoSize/TL_photoSizeProgressive to the ask, else null (stripped/empty sizes never
     * bind). The big cover paths ask 1280 (the app's z=true ask) and bind the answer BEFORE
     * the artwork URL, so a track whose message carries a thumbnail never reaches Apple's
     * live search - the Phase 144 order, killing the "two covers" flip. The null discipline
     * is the app's: a message without a document, an empty thumb list or a list of invalid
     * sizes all answer null and the bind falls through to the old chain unchanged.
     */
    public static ImageLocation documentThumbLocation(MessageObject messageObject, int size) {
        if (messageObject == null) {
            return null;
        }
        TLRPC.Document document = messageObject.getDocument();
        TLRPC.PhotoSize thumb = document != null ? FileLoader.getClosestPhotoSizeWithSize(document.thumbs, size) : null;
        if (!(thumb instanceof TLRPC.TL_photoSize) && !(thumb instanceof TLRPC.TL_photoSizeProgressive)) {
            return null;
        }
        return ImageLocation.getForDocument(thumb, document);
    }

    public static ImageLocation thumbLocation(MessageObject messageObject) {
        if (messageObject == null) {
            return null;
        }
        TLRPC.Document document = messageObject.getDocument();
        TLRPC.PhotoSize thumb = document != null ? FileLoader.getClosestPhotoSizeWithSize(document.thumbs, 360) : null;
        if (!(thumb instanceof TLRPC.TL_photoSize) && !(thumb instanceof TLRPC.TL_photoSizeProgressive)) {
            thumb = null;
        }
        if (thumb != null) {
            return ImageLocation.getForDocument(thumb, document);
        }
        try {
            String small = messageObject.getArtworkUrl(true);
            if (!TextUtils.isEmpty(small)) {
                return ImageLocation.getForPath(small);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static ImageLocation fullLocation(MessageObject messageObject) {
        if (messageObject == null) {
            return null;
        }
        try {
            String url = messageObject.getArtworkUrl(false);
            return TextUtils.isEmpty(url) ? null : ImageLocation.getForPath(url);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Derives the track's seed from the given bitmap, re-deriving it when the source is an
     * upgrade of what the cache already holds. The machinery is CoverColorExtractor's shape
     * verbatim (extract :59-112, the result gate :166-206): the caller names its source - the
     * image key with the @w·h suffix stripped, "f" for an embedded file cover - and the ask
     * answers from cache when it is no upgrade, joins the in-flight run when it is no upgrade
     * against what is pending, and otherwise re-records pendingSizes/pendingKeys and extracts
     * again, so a newer, bigger ask supersedes an older run's delivery. On completion the seed
     * lands only when its source is at least the cached size (a smaller source can never move
     * the palette backwards, :168-183), and the pending callbacks drain only when the finished
     * run's size and key still match what is pending (:184-205).
     */
    public static void requestSeed(MessageObject messageObject, Bitmap bitmap, String sourceKey, int fallback, SeedCallback callback) {
        String key = key(messageObject);
        if (key == null || bitmap == null || bitmap.isRecycled()) {
            return;
        }
        // The size is recorded before the sample, the way the app records iMax before its
        // 112 px downsample (:69) - it grades the source, not the sample.
        int size = Math.max(bitmap.getWidth(), bitmap.getHeight());
        synchronized (pending) {
            Integer cached = seeds.get(key);
            Integer cachedSize = sourceSizes.get(key);
            if (cached != null && (cachedSize == null || !isUpgrade(size, sourceKey, cachedSize, sourceKeys.get(key)))) {
                callback.onSeed(cached);
                return;
            }
            boolean pendingFor = false;
            for (int i = 0; i < pending.size(); i++) {
                if (pending.get(i).key.equals(key)) {
                    pendingFor = true;
                    break;
                }
            }
            if (pendingFor) {
                Integer pendingSize = pendingSizes.get(key);
                // A null-source ask joins instead of superseding (Phase 151): letting it
                // re-point the pending gate at an unverifiable source would eat the named
                // run's delivery.
                if (pendingSize != null && (sourceKey == null
                        || !isUpgrade(size, sourceKey, pendingSize, pendingKeys.get(key)))) {
                    pending.add(new Pending(key, callback));
                    return;
                }
            }
            Bitmap sample;
            try {
                sample = CoverColorExtractor.createSample(bitmap);
            } catch (Throwable e) {
                return;
            }
            if (sample == null) {
                return;
            }
            pendingSizes.put(key, size);
            pendingKeys.put(key, sourceKey);
            pending.add(new Pending(key, callback));
            CrescendoQueue.QUEUE.postRunnable(() -> {
                // The app's worker (CoverColorExtractor :115-164): Palette over the sample, the
                // seed and its glow scored off the same swatch list, the sample recycled on this
                // thread either way. A derivation that fails outright lands on the fallback with
                // no glow - the palette re-derives from the theme seed, never throws.
                int derived = fallback;
                int[] derivedGlow = null;
                try {
                    java.util.List<Palette.Swatch> swatches = CoverColorExtractor.swatches(sample);
                    derived = CoverColorExtractor.deriveSeed(swatches, fallback);
                    if (derived != fallback) {
                        derivedGlow = CoverColorExtractor.computeGlow(swatches, derived);
                    }
                } catch (Throwable e) {
                    derived = fallback;
                    derivedGlow = null;
                } finally {
                    sample.recycle();
                }
                final int seed = derived;
                final int[] glow = derivedGlow;
                AndroidUtilities.runOnUIThread(() -> {
                    ArrayList<SeedCallback> toNotify = new ArrayList<>();
                    synchronized (pending) {
                        // The write gate (:168-183): the seed lands only when no bigger source
                        // has already written one for the track. The drain gate (:184-205): the
                        // callbacks fire only for the run whose size and key still match what
                        // is pending, so a superseded run stays silent. The glow rides the seed's
                        // own write gate (the app's result lambda :178-183) - a smaller source
                        // can never move it backwards, and a null (a failed derivation) clears
                        // whatever an earlier run left.
                        Integer settled = sourceSizes.get(key);
                        // The ledger only moves under named, upgrading sources (Phase 151,
                        // the poisoned-cache report): a null-source run cannot be tied to the
                        // track — the crossfade's recycled AudioInfo pairs a new key with the
                        // old track's still-decoded bitmap — so it delivers to its own surface
                        // and never writes. A same-size named write must clear isUpgrade too,
                        // so a re-ask of the standing source cannot replay a stale pairing.
                        boolean upgrades = sourceKey != null
                                && (settled == null
                                    || isUpgrade(size, sourceKey, settled, sourceKeys.get(key)));
                        if (upgrades) {
                            seeds.put(key, seed);
                            sourceSizes.put(key, size);
                            if (sourceKey != null) {
                                sourceKeys.put(key, sourceKey);
                            } else {
                                sourceKeys.remove(key);
                            }
                            if (glow != null) {
                                glows.put(key, glow);
                            } else {
                                glows.remove(key);
                            }
                        }
                        Integer pendingSize = pendingSizes.get(key);
                        if (pendingSize != null && pendingSize == size && TextUtils.equals(pendingKeys.get(key), sourceKey)) {
                            pendingSizes.remove(key);
                            pendingKeys.remove(key);
                            for (int i = pending.size() - 1; i >= 0; i--) {
                                Pending p = pending.get(i);
                                if (p.key.equals(key)) {
                                    pending.remove(i);
                                    toNotify.add(p.callback);
                                }
                            }
                        }
                    }
                    for (SeedCallback cb : toNotify) {
                        cb.onSeed(seed);
                    }
                });
            });
        }
    }

    /**
     * CoverColorExtractor.isUpgrade (:208-213) verbatim: more than 1.5× bigger than the cached
     * source always wins; otherwise only a same-size source with a different image key is worth
     * re-extracting. A null key can never upgrade - when a host cannot name its sources, the
     * 1.5× size rule alone still carries the upgrade.
     */
    private static boolean isUpgrade(int size, String sourceKey, int cachedSize, String cachedKey) {
        if (size <= cachedSize * 1.5f) {
            return size >= cachedSize && sourceKey != null && !sourceKey.equals(cachedKey);
        }
        return true;
    }
}
