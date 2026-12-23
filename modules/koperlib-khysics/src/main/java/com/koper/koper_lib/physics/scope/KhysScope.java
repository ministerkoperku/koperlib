package com.koper.koper_lib.physics.scope;

import java.util.function.Supplier;

/**
 * Per-thread lookup and write contexts. Each scope counts its depth, so a nested entry keeps the
 * outer one active after it closes. The old boolean flags were reset to false by inner callers and
 * silently dropped the outer context.
 */
public enum KhysScope {
    /** Assembly or disassembly moves blocks between the world and a grid; world writes skip the overlay. */
    ASSEMBLY,
    /** Terrain collider scan; reads must not see physics blocks as terrain. */
    TERRAIN_SCAN,
    /** Vanilla entity collision; body collision is injected separately. */
    ENTITY_COLLISION,
    /** Client reads of the real client chunk, bypassing projected body blocks. */
    CLIENT_BLOCK_LOOKUP_BYPASS,
    /** Server reads and neighbor updates of the real world, bypassing the projection overlay. */
    REAL_WORLD_LOOKUP,
    /** Vanilla random chunk ticks; terrain simulation must not read the overlay. */
    WORLD_RANDOM_TICK,
    /** A player is building on a grid: unowned cells read as air and writes join the grid. */
    GRID_PLACEMENT,
    /** A vanilla placement targets a static block, so projected cells cannot intercept its writes. */
    WORLD_PLACEMENT,
    /** An entity checks the fluids around it: water on bodies is visible to this read only. */
    ENTITY_FLUID,
    /** Client: an entity applies the blocks it is inside (bubble columns, cobwebs, honey); body blocks are visible. */
    ENTITY_INSIDE;

    private static final KhysScope[] SCOPES = values();
    private static final ThreadLocal<int[]> DEPTHS = ThreadLocal.withInitial(() -> new int[SCOPES.length]);
    // the server thread's own DEPTHS array, reachable without the thread-local map. every world block
    // read asks a few of these flags, and the map probe showed up in profiles. any other thread (client,
    // workers) takes the ThreadLocal; both paths hand out the same array, so they can't disagree
    private record Bound(Thread thread, int[] depths) {}
    private static volatile Bound bound;

    /** Lets the calling thread (the server thread, once a tick) skip the thread-local lookup. */
    public static void bindCurrentThread() {
        Thread current = Thread.currentThread();
        Bound b = bound;
        if (b == null || b.thread() != current) bound = new Bound(current, DEPTHS.get());
    }

    private static int[] depths() {
        Bound b = bound;
        return b != null && b.thread() == Thread.currentThread() ? b.depths() : DEPTHS.get();
    }

    public boolean active() {
        return depths()[ordinal()] > 0;
    }

    public Entered enter() {
        depths()[ordinal()]++;
        return new Entered(this, Thread.currentThread());
    }

    public void run(Runnable action) {
        try (var ignored = enter()) { action.run(); }
    }

    public <T> T call(Supplier<T> action) {
        try (var ignored = enter()) { return action.get(); }
    }

    int depth() {
        return depths()[ordinal()];
    }

    private void leave(Thread owner) {
        if (Thread.currentThread() != owner)
            throw new IllegalStateException("Khysics scope " + this + " closed on " + Thread.currentThread().getName()
                + " but entered on " + owner.getName());
        int[] depths = depths();
        if (depths[ordinal()] <= 0)
            throw new IllegalStateException("Khysics scope " + this + " closed more times than entered");
        depths[ordinal()]--;
    }

    /** Clears every scope on this thread. Only for server shutdown, after all work has stopped. */
    public static void resetThread() {
        Bound b = bound;
        if (b != null && b.thread() == Thread.currentThread()) bound = null;
        DEPTHS.remove();
    }

    public static final class Entered implements AutoCloseable {
        private final KhysScope scope;
        private final Thread owner;
        private boolean closed;

        private Entered(KhysScope scope, Thread owner) {
            this.scope = scope;
            this.owner = owner;
        }

        @Override
        public void close() {
            if (closed) throw new IllegalStateException("Khysics scope " + scope + " closed twice");
            scope.leave(owner);
            closed = true;
        }
    }
}
