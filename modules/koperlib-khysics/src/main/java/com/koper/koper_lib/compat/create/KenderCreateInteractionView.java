package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.kender.KenderClientState;
import com.koper.koper_lib.kender.KenderTargeting;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.Create;
import com.zurrtum.create.client.content.redstone.link.LinkHandler;
import com.zurrtum.create.client.foundation.blockEntity.behaviour.ValueSettingsInputHandler;
import com.zurrtum.create.api.behaviour.BlockEntityBehaviour;
import com.zurrtum.create.foundation.blockEntity.behaviour.BehaviourType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Quaternionf;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.util.function.Supplier;

/** One owned block view for Create input, neighbouring-cell queries and its matching overlays. */
public final class KenderCreateInteractionView {
    public record Frame(ClientLevel level, long body) {}
    public record Revision(Frame frame, BlockPos local, BlockState state, BlockEntity entity,
                           BehaviourType<? extends BlockEntityBehaviour<?>> type, Object behaviour) {}
    private static final ThreadLocal<Frame> CURRENT = new ThreadLocal<>();

    private KenderCreateInteractionView() {}

    public static Frame current() { return CURRENT.get(); }

    public static Frame frameFor(BlockPos position) {
        return com.koper.koper_lib.physics.KontraGrid.inGridRegion(position) ? CURRENT.get() : null;
    }

    public static boolean hasWorldTarget(Minecraft mc) {
        return mc.level != null && mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
            && KenderClientState.outsideGrid(() -> !mc.level.getBlockState(hit.getBlockPos()).isAir());
    }

    public static boolean inFrame(Minecraft mc, Frame frame, Runnable action) {
        if (frame.level() != mc.level) return false;
        var grid = KenderClientState.getById(frame.body());
        if (grid == null) return false;
        Frame previous = CURRENT.get();
        CURRENT.set(frame);
        try {
            KenderClientState.inGrid(grid, () -> { action.run(); return null; });
            return true;
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    public static Revision revision(Minecraft mc, BlockPos logical, BehaviourType<? extends BlockEntityBehaviour<?>> type) {
        Frame frame = CURRENT.get();
        var cell = KenderTargeting.targetedCell();
        if (frame == null || cell == null || cell.body() != frame.body() || cell.blockEntity() == null) return null;
        var grid = KenderClientState.getById(cell.body());
        if (grid == null || !grid.toGrid(cell.local()).equals(logical)) return null;
        Object behaviour = BlockEntityBehaviour.get(mc.level, logical, type);
        return behaviour == null ? null : new Revision(frame, cell.local(), cell.state(), cell.blockEntity(), type, behaviour);
    }

    public static boolean current(Minecraft mc, Revision revision) {
        if (revision.frame().level() != mc.level) return false;
        var cell = KenderTargeting.targetedCell();
        if (cell == null || cell.body() != revision.frame().body() || !cell.local().equals(revision.local())
                || cell.state() != revision.state() || cell.blockEntity() != revision.entity()) return false;
        var grid = KenderClientState.getById(cell.body());
        return grid != null && BlockEntityBehaviour.get(mc.level, grid.toGrid(cell.local()), revision.type()) == revision.behaviour();
    }

    public static <T> T targeted(Minecraft mc, Supplier<T> action) {
        if (CURRENT.get() != null) return action.get();
        var hit = KenderTargeting.getHit();
        var cell = KenderTargeting.targetedCell();
        if (hit == null || cell == null || mc.level == null || !(mc.hitResult instanceof BlockHitResult previous))
            return action.get();
        var grid = KenderClientState.getById(cell.body());
        if (grid == null) return action.get();
        BlockPos logical = grid.toGrid(cell.local());
        Vec3 point = Vec3.atLowerCornerOf(logical).add(hit.blockPoint());
        HitResult saved = mc.hitResult;
        CURRENT.set(new Frame(mc.level, grid.id));
        try {
            mc.hitResult = new BlockHitResult(point, hit.localFace(), logical, previous.isInside());
            return KenderClientState.inGrid(grid, action);
        } finally {
            mc.hitResult = saved;
            CURRENT.remove();
        }
    }

    public static boolean tryUse(Minecraft mc) {
        return targeted(mc, () -> {
            if (Create.GLUE_HANDLER.onMouseInput(mc, false)) return true;
            if (mc.player == null || mc.level == null || !(mc.hitResult instanceof BlockHitResult hit)) return false;
            // Link slots send their own settings packet; the server use-item path cannot set them.
            if (LinkHandler.onBlockActivated(mc.level, mc.player, InteractionHand.MAIN_HAND, hit) != null) return true;
            return ValueSettingsInputHandler.onBlockActivated(mc.level, mc.player, InteractionHand.MAIN_HAND, hit) != null;
        });
    }

    // the blocks whose screen only ever opens on the client. the server half of the click still goes out.
    private static boolean opensClientScreen(net.minecraft.world.level.block.Block block) {
        return block instanceof com.zurrtum.create.content.trains.station.StationBlock
            || block instanceof com.zurrtum.create.content.kinetics.transmission.sequencer.SequencedGearshiftBlock
            || block instanceof com.zurrtum.create.content.redstone.displayLink.DisplayLinkBlock
            || block instanceof com.zurrtum.create.content.redstone.thresholdSwitch.ThresholdSwitchBlock
            || block instanceof com.zurrtum.create.content.contraptions.elevator.ElevatorContactBlock
            || block instanceof com.zurrtum.create.content.equipment.clipboard.ClipboardBlock;
    }

    public static void openClientScreen(Minecraft mc) {
        targeted(mc, () -> {
            if (mc.player == null || mc.level == null || !(mc.hitResult instanceof BlockHitResult hit)) return null;
            BlockState state = mc.level.getBlockState(hit.getBlockPos());
            if (!opensClientScreen(state.getBlock())) return null;
            var stack = mc.player.getMainHandItem();
            boolean sneakPass = mc.player.isSecondaryUseActive()
                && !(stack.isEmpty() && mc.player.getOffhandItem().isEmpty());
            if (sneakPass) return null;
            var result = state.useItemOn(stack, mc.level, mc.player, InteractionHand.MAIN_HAND, hit);
            if (result instanceof net.minecraft.world.InteractionResult.TryEmptyHandInteraction)
                state.useWithoutItem(mc.level, mc.player, hit);
            return null;
        });
    }

    /**
     * Glue on a body is body data, not a Create glue entity, so Create's own "outline every glue
     * nearby while holding glue" never saw it and glued bodies looked unglued. Same outline, drawn
     * in the body's frame. Returns how many boxes were shown.
     */
    private static int lastBodyGlueShown;

    public static int showBodyGlue(Minecraft mc) {
        if (mc.player == null || mc.level == null) return 0;
        int shown = 0;
        for (var grid : KenderClientState.all()) {
            float[] at = grid.currPos;
            if (at == null || mc.player.distanceToSqr(at[0], at[1], at[2]) > 64 * 64) continue;
            var boxes = KoperCreateContraptions.glueBoxes(grid.localData);
            if (boxes.isEmpty()) continue;
            BlockPos anchor = grid.gridAnchor;
            boolean drawn = inFrame(mc, new Frame(mc.level, grid.id), () -> {
                for (int[] g : boxes) {
                    var box = new net.minecraft.world.phys.AABB(anchor.getX() + g[0], anchor.getY() + g[1], anchor.getZ() + g[2],
                        anchor.getX() + g[3] + 1, anchor.getY() + g[4] + 1, anchor.getZ() + g[5] + 1);
                    com.zurrtum.create.client.catnip.outliner.Outliner.getInstance()
                        .showAABB("koperlib_glue:" + grid.id + ":" + java.util.Arrays.toString(g), box)
                        .colored(0x4D9162).disableLineNormals().lineWidth(1 / 64.0f);
                }
            });
            if (drawn) shown += boxes.size();
        }
        if (shown != lastBodyGlueShown) {
            int now = shown, was = lastBodyGlueShown;
            lastBodyGlueShown = shown;
            com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "client outlines body glue boxes " + was + " -> " + now);
        }
        return shown;
    }

    @FunctionalInterface public interface OutlineSubmit { void submit(Vec3 camera); }

    public static void outline(Frame frame, Minecraft mc, PoseStack pose, Vec3 camera, OutlineSubmit submit) {
        if (frame == null) { submit.submit(camera); return; }
        if (frame.level() != mc.level) return;
        var grid = KenderClientState.getById(frame.body());
        if (grid == null) return;
        long now = System.nanoTime();
        float[] q = KenderClientState.renderRot(grid, now);
        if (q == null) return;
        BlockPos anchor = grid.gridAnchor;
        double[] origin = KenderClientState.boundGridPointToRender(grid, anchor.getX(), anchor.getY(), anchor.getZ(), now);
        if (origin == null) return;
        var localCamera = new Vector3d(camera.x - origin[0], camera.y - origin[1], camera.z - origin[2]);
        new Quaterniond(q[0], q[1], q[2], q[3]).conjugate().transform(localCamera);
        pose.pushPose();
        try {
            pose.rotate(new Quaternionf(q[0], q[1], q[2], q[3]));
            submit.submit(new Vec3(anchor.getX() + localCamera.x, anchor.getY() + localCamera.y,
                anchor.getZ() + localCamera.z));
        } finally { pose.popPose(); }
    }
}
