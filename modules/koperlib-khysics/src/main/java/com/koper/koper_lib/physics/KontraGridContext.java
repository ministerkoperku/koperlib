package com.koper.koper_lib.physics;

import java.util.function.Supplier;

// Level calls made by a BE/block tick need to land back in its kontra, not in the abandoned world cells.
public final class KontraGridContext {
    // one slot per thread instead of set/remove, so the server thread can keep a direct handle on its own
    // slot: active() runs on every grid-region block read and the thread-local probe was 1.8 % of the
    // server thread. other threads still go through the ThreadLocal; both paths see the same slot
    private static final ThreadLocal<KontraGrid[]> SLOT = ThreadLocal.withInitial(() -> new KontraGrid[1]);
    private record Bound(Thread thread, KontraGrid[] slot) {}
    private static volatile Bound bound;

    private KontraGridContext() {}

    /** Lets the calling thread (the server thread, once a tick) skip the thread-local lookup. */
    public static void bindCurrentThread() {
        Thread current = Thread.currentThread();
        Bound b = bound;
        if (b == null || b.thread() != current) bound = new Bound(current, SLOT.get());
    }

    private static KontraGrid[] slot() {
        Bound b = bound;
        return b != null && b.thread() == Thread.currentThread() ? b.slot() : SLOT.get();
    }

    public static KontraGrid active() { return slot()[0]; }

    public static void run(KontraGrid grid, Runnable action) {
        KontraGrid[] slot = slot();
        KontraGrid old = slot[0];
        slot[0] = grid;
        try { action.run(); }
        finally { slot[0] = old; }
    }

    public static <T> T call(KontraGrid grid, Supplier<T> action) {
        KontraGrid[] slot = slot();
        KontraGrid old = slot[0];
        slot[0] = grid;
        try { return action.get(); }
        finally { slot[0] = old; }
    }

    public static <T> T outside(Supplier<T> action) {
        KontraGrid[] slot = slot();
        KontraGrid old = slot[0];
        slot[0] = null;
        try { return action.get(); }
        finally { slot[0] = old; }
    }
}
