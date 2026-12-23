package com.koper.koper_lib.compat.create;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

public final class KoperCreateRelocation {
    private record Controller(Level level, BlockPos pos) {}
    private static final ThreadLocal<Controller> CURRENT = new ThreadLocal<>();

    private KoperCreateRelocation() {}

    public static boolean moving(Level level, BlockPos pos) {
        Controller current = CURRENT.get();
        return current != null && current.level() == level && current.pos().equals(pos);
    }

    public static Entered enter(Level level, BlockPos pos) {
        Controller previous = CURRENT.get();
        CURRENT.set(new Controller(level, pos.immutable()));
        return new Entered(previous);
    }

    public static final class Entered implements AutoCloseable {
        private final Controller previous;
        private final Thread owner = Thread.currentThread();
        private boolean closed;
        private Entered(Controller previous) { this.previous = previous; }
        @Override public void close() {
            if (closed || Thread.currentThread() != owner)
                throw new IllegalStateException("Invalid Create controller relocation scope close");
            closed = true;
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
