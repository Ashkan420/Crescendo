package crescendo.player;

import org.telegram.messenger.DispatchQueue;

/**
 * The plugin's own background queue. Before exteraGram 13.2.2 the shared
 * {@code Utilities.globalQueue} (and {@code searchQueue}) served these posts, but 13.2.2
 * switched both fields from {@code DispatchQueue} to {@code DispatchQueue2} — the same-named
 * fields compile against either host jar yet resolve on only one, so every direct reference
 * became a {@code NoSuchFieldError} the moment a song was tapped (2026-11-24, the 13.2.2
 * update). One plugin-owned serial queue keeps the same FIFO background semantics without
 * touching a host field: these posts are short (cover extraction, quality probes, the canvas
 * settle, the queue search), so the dedicated thread costs one daemon.
 */
public final class CrescendoQueue {
    public static final DispatchQueue QUEUE = new DispatchQueue("crescendo-bg");

    private CrescendoQueue() {
    }
}
