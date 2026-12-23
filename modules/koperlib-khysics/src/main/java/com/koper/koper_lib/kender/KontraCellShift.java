package com.koper.koper_lib.kender;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

// a mod moving some cells of a body where they are drawn, client side only: a slack balloon envelope
// hanging lower than its cells. only what is drawn moves; collision, picking and the server keep the
// real cells. a cell whose state moves() is never baked into the body's chunk meshes (it is drawn one
// by one, so keep it to the few states that need it), and the shift is read every frame
public final class KontraCellShift {

    public interface Shift {
        /** whether cells in this state may be moved at all; asked once per state */
        boolean moves(BlockState state);

        /** body frame offset to draw the cell at, or null to draw it where it is */
        float[] shift(long body, BlockPos local, BlockState state);
    }

    private static volatile Shift shift;

    private KontraCellShift() {}

    /** one mod's shift; a second registration replaces the first and says so */
    public static void register(Shift value) {
        if (shift != null && value != null)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[Kender] a second cell shift replaces the first");
        shift = value;
    }

    static boolean moves(BlockState state) {
        Shift s = shift;
        return s != null && state != null && s.moves(state);
    }

    static float[] shift(long body, BlockPos local, BlockState state) {
        Shift s = shift;
        return s == null || !s.moves(state) ? null : s.shift(body, local, state);
    }
}
