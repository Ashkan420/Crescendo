package crescendo.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessageObject;
import org.telegram.ui.Components.BackupImageView;

public class CoverImage extends BackupImageView {

    public interface Listener {
        void onSeed(MessageObject messageObject, int seed);
    }

    private final Paint placeholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final PlayerIcon note;
    private int radius;
    private String currentKey;
    private MessageObject message;
    private int fallbackSeed;
    private Listener listener;
    private Runnable revealLatch;
    // Phase 158 Part A: the widened file-cover arm is OPT-IN here. The queue cells share
    // this class and must not probe every row's file on scroll, so only the sheet's main
    // cover and small card set this; a queue cell keeps the playing-gated arm.
    private boolean probeEmbeddedAlways;

    public void setProbeEmbeddedAlways(boolean always) {
        probeEmbeddedAlways = always;
    }

    /** F7 (Phase 149's held guard, landed with the 68 revamp): the art key this view has bound
     *  — the background build's scheduleBuild guard compares it against its last SUCCESSFUL
     *  build. Package-visible: our own class, one package. */
    String getBoundArtKey() {
        return currentKey;
    }

    public CoverImage(Context context, int noteSizeDp) {
        super(context);
        note = PlayerIcon.stroke(PlayerIcon.NOTE, noteSizeDp);
        try {
            getImageReceiver().setCrossfadeWithOldImage(true);
            getImageReceiver().setForceCrossfade(true);
            getImageReceiver().setCrossfadeDuration(260);
        } catch (Throwable ignored) {
        }
        getImageReceiver().setDelegate(new org.telegram.messenger.ImageReceiver.ImageReceiverDelegate() {
            @Override
            public void didSetImage(org.telegram.messenger.ImageReceiver imageReceiver, boolean set, boolean thumb, boolean memCache) {
                if (set) {
                    AndroidUtilities.runOnUIThread(() -> {
                        try {
                            onBitmap(imageReceiver.getBitmap(), receiverKey(imageReceiver, thumb));
                        } catch (Throwable ignored) {
                        }
                    });
                }
            }

            @Override
            public void didSetImageBitmap(int type, String key, android.graphics.drawable.Drawable drawable) {
                if (drawable instanceof android.graphics.drawable.BitmapDrawable) {
                    final String sourceKey = stripKey(key);
                    AndroidUtilities.runOnUIThread(() -> {
                        try {
                            onBitmap(((android.graphics.drawable.BitmapDrawable) drawable).getBitmap(), sourceKey);
                        } catch (Throwable ignored) {
                        }
                    });
                }
            }

            @Override
            public void onAnimationReady(org.telegram.messenger.ImageReceiver imageReceiver) {
            }
        });
    }

    public void setListener(int fallbackSeed, Listener listener) {
        this.fallbackSeed = fallbackSeed;
        this.listener = listener;
    }

    /**
     * The arrival callback (Phase 155 Part D), fired on the UI thread for every real bitmap
     * delivery — thumb, full image, or the file probe's own install. Deliberately independent
     * of {@link Listener}: a listener arms the seed request, and the one subscriber here is
     * the background field's hidden receiver, which wants arrivals only.
     */
    private Runnable arrivalListener;

    /** Registers the arrival callback; a listener failure never touches the delivery path. */
    public void setArrivalListener(Runnable listener) {
        arrivalListener = listener;
    }

    /**
     * Phase 116 Part A's reveal latch: the sheet parks the cover at alpha 0 across a committed
     * cover swipe and waits for the next track's first art delivery before its re-entry starts.
     * While armed the crossfade pair is disabled and the setMessage crossfades are skipped, so
     * the delivery the latch waits on pops straight in — the old art must not fade back through
     * the slide. The latch resolves on the first delivery after the arm (usually the thumb; the
     * full image then crossfades from it as always) or on the sheet's timeout backstop, which
     * disarms through {@link #disarmRevealLatch()}.
     */
    public void armRevealLatch(Runnable onFirstArt) {
        revealLatch = onFirstArt;
        setCrossfadeEnabled(false);
    }

    /** The timeout path and the sheet's teardown: drop the latch and restore the crossfades. */
    public void disarmRevealLatch() {
        if (revealLatch == null) {
            return;
        }
        revealLatch = null;
        setCrossfadeEnabled(true);
    }

    private void fireRevealLatch() {
        Runnable latch = revealLatch;
        if (latch == null) {
            return;
        }
        revealLatch = null;
        setCrossfadeEnabled(true);
        latch.run();
    }

    private void setCrossfadeEnabled(boolean enabled) {
        try {
            getImageReceiver().setCrossfadeWithOldImage(enabled);
            getImageReceiver().setForceCrossfade(enabled);
        } catch (Throwable ignored) {
        }
    }

    public void setRadius(int r) {
        radius = r;
        setRoundRadius(r);
        invalidate();
    }

    /** The morph's radius read (PlayerSheet.morphCoverToRadius); kept through the hold revert. */
    public int getRadius() {
        return radius;
    }

    public void setColors(int background, int foreground) {
        placeholderPaint.setColor(background);
        note.setColor(foreground);
        invalidate();
    }

    public MessageObject getMessage() {
        return message;
    }

    /**
     * §007: re-runs the current bind as a transition flush. A crossfade armed while the view
     * was invisible never ticks (nothing draws), and the re-show replays it from the stale
     * old layer — the reader's "briefly shows the first song's cover which does a quick fade
     * into the new song cover" on the side pages. The re-run crossfades from the receiver's
     * own current bitmap (the decode landed offscreen), which draws identically to no fade
     * while clearing the stale layer.
     */
    public void rearmTransition() {
        MessageObject m = message;
        if (m == null) {
            return;
        }
        currentKey = null;
        setMessage(m);
    }

    public void setMessage(MessageObject messageObject) {
        if (messageObject == null) {
            currentKey = null;
            message = null;
            setImageDrawable(null);
            return;
        }
        Bitmap file = PlayerArt.fileCover(messageObject);
        String key = PlayerArt.key(messageObject) + (file != null ? ":f" : "");
        if (key.equals(currentKey)) {
            return;
        }
        currentKey = key;
        message = messageObject;

        Bitmap oldBitmap = null;
        try {
            oldBitmap = getImageReceiver().getBitmap();
        } catch (Throwable ignored) {
        }

        if (file != null) {
            if (revealLatch == null && oldBitmap != null && !oldBitmap.isRecycled()) {
                try {
                    getImageReceiver().startCrossfadeFromStaticThumb(oldBitmap);
                } catch (Throwable ignored) {
                }
            }
            setImageBitmap(file);
            // The file cover names its own source: a stable key beside the receiver's image
            // keys, so the seed's upgrade test grades it like any other.
            onBitmap(file, "f");
            return;
        }
        // Phase 144: the app's PlayerCovers.setCover order - the document thumb (closest to
        // 1280) wins over the artwork URL and stops the chain, so a thumb-bearing track never
        // reaches Apple's live search (the "two covers" flip: that match is an IP-geo search
        // result that drifts). A thumb-less track keeps today's shape: iTunes 600 as the full,
        // thumbLocation as the loading stage, the probe when neither exists.
        ImageLocation docThumb = PlayerArt.documentThumbLocation(messageObject, 1280);
        ImageLocation full = docThumb != null ? null : PlayerArt.fullLocation(messageObject);
        ImageLocation thumb = PlayerArt.thumbLocation(messageObject);
        if (revealLatch == null && oldBitmap != null && !oldBitmap.isRecycled()) {
            try {
                getImageReceiver().startCrossfadeFromStaticThumb(oldBitmap);
            } catch (Throwable ignored) {
            }
        }
        try {
            boolean locationBound;
            if (docThumb != null) {
                setImage(docThumb, null, thumb, null, null, 0L, 1, messageObject);
                locationBound = true;
            } else if (full != null) {
                setImage(full, null, thumb, null, null, 0L, 1, messageObject);
                locationBound = true;
            } else if (thumb != null) {
                setImage(null, null, thumb, null, null, 0L, 1, messageObject);
                locationBound = true;
            } else {
                setImageDrawable(null);
                locationBound = false;
                // Nothing will draw on its own: the host's file cover is recycled or absent
                // and the track carries no thumb or artwork location. One probe re-extracts
                // the embedded cover ourselves; the callback installs only while this view
                // still shows the probed track (the key comparison, the recycled-object
                // lesson - the bind can churn mid-flight without the track changing).
                final MessageObject probed = messageObject;
                PlayerArt.requestFileCover(messageObject, fresh -> {
                    if (fresh == null || message == null || probed == null
                            || !android.text.TextUtils.equals(PlayerArt.key(message), PlayerArt.key(probed))) {
                        return;
                    }
                    installFileCover(fresh);
                });
            }
            if (locationBound && (probeEmbeddedAlways || PlayerArt.isPlaying(messageObject))) {
                // Phase 151, the canonical-source answer: the embedded cover is the palette's
                // standing source - it has been since the first session (this pipeline reads
                // it first, the playing-era upgrade promotes it), and under an instant
                // transition it answered right here, so the seed was embedded-derived from
                // the first ask. The crossfade window is the one era where it cannot answer:
                // the host's live audioInfo still names the previous track, fileCover refuses
                // it (the 1.12.500 guard), and without this ask the thumb-derived seed stood
                // for the whole song - the same-song variance the reader reported. The probe
                // reads the track's own file (per-file fresh, nothing to poison) and its
                // delivery re-runs the pipeline as an "f" source, letting the seed's upgrade
                // ladder land the embedded palette - the playing-era resample, given back its
                // input. One extraction per track per session; requestFileCover fans it out
                // to every surface that asked.
                final MessageObject probed = messageObject;
                PlayerArt.requestFileCover(messageObject, fresh -> {
                    if (fresh == null || message == null || probed == null
                            || !android.text.TextUtils.equals(PlayerArt.key(message), PlayerArt.key(probed))) {
                        return;
                    }
                    installFileCover(fresh);
                });
            }
        } catch (Throwable t) {
            try {
                setImageDrawable(null);
            } catch (Throwable ignored) {
            }
        }
    }

    private void onBitmap(Bitmap bitmap, String sourceKey) {
        // A recycled delivery derives nothing - requestSeed refuses it at the door anyway, but
        // refusing here says so in one place and skips the machinery.
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        if (arrivalListener != null) {
            try {
                arrivalListener.run();
            } catch (Throwable ignored) {
                // A listener failure must never kill the delivery.
            }
        }
        // The latch resolves on the first non-null delivery after the arm — the thumb usually,
        // the full image then crossfading from it as always (Phase 116 Part A).
        fireRevealLatch();
        final MessageObject target = message;
        if (target == null || listener == null) {
            return;
        }
        PlayerArt.requestSeed(target, bitmap, sourceKey, fallbackSeed, seed -> {
            // The seed rides the track key, not the object identity (Phase 151, the
            // stuck-tint report): the crossfade's recycled AudioInfo swaps the bound object
            // mid-flight (the Phase 112 churn), and an identity check dropped the delivery
            // before the sheet's onSeed could ask for the palette. The key comparison keeps
            // the moved-on guard — a delivery for a track the view has left still refuses.
            boolean forMessage = target == message
                    || (target != null && message != null
                        && android.text.TextUtils.equals(PlayerArt.key(target), PlayerArt.key(message)));
            if (forMessage && listener != null) {
                listener.onSeed(target, seed);
            }
        });
    }

    /**
     * The recovery probe's landing. The view bound nothing to draw (the host's file cover was
     * recycled or absent, no thumb or artwork location either), so the fresh bitmap goes
     * straight into the static slot and through the seed path as an "f" source. Naming the
     * ":f" state in currentKey makes the key dedupe treat this as a state change - a later
     * bind of the same track re-reads it from the owned cache instead of re-probing.
     */
    private void installFileCover(Bitmap bitmap) {
        final MessageObject target = message;
        if (bitmap == null || bitmap.isRecycled() || target == null) {
            return;
        }
        currentKey = PlayerArt.key(target) + ":f";
        try {
            setImageBitmap(bitmap);
        } catch (Throwable ignored) {
        }
        onBitmap(bitmap, "f");
    }

    /**
     * The source identity the seed's upgrade test compares (CoverColorExtractor's key2 cut,
     * :70-74): the receiver's keys carry a @w·h size suffix, and the identity is the key
     * without it. The read is guarded because a compiled call to the getters would
     * NoSuchMethodError on a host older than they landed instead of falling back - with a null
     * key the 1.5× size rule alone still carries the upgrade.
     */
    private static String receiverKey(org.telegram.messenger.ImageReceiver imageReceiver, boolean thumb) {
        try {
            return stripKey(thumb ? imageReceiver.getThumbKey() : imageReceiver.getImageKey());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String stripKey(String raw) {
        if (raw == null) {
            return null;
        }
        int at = raw.indexOf('@');
        return at >= 0 ? raw.substring(0, at) : raw;
    }

    @Override
    public void onDraw(Canvas canvas) {
        // hasBitmapImage() only checks for non-null drawables - a recycled bitmap reads true,
        // which used to suppress the placeholder and paint nothing: the blank shadowy square.
        // A dead current bitmap counts as no image, so the note shows and the probe re-fills
        // the slot.
        Bitmap drawn = getImageReceiver().getBitmap();
        boolean deadImage = drawn != null && drawn.isRecycled();
        boolean hasImage = !deadImage
                && (getImageReceiver().hasBitmapImage() || getImageReceiver().getThumbBitmap() != null);
        if (!hasImage) {
            rect.set(0, 0, getWidth(), getHeight());
            canvas.drawRoundRect(rect, radius, radius, placeholderPaint);
            note.setBounds(0, 0, getWidth(), getHeight());
            note.draw(canvas);
        }
        super.onDraw(canvas);
    }
}
