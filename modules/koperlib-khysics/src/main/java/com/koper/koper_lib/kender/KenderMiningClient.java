package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.KenderBreakPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

public final class KenderMiningClient {

    // vanilla MultiPlayerGameMode.destroyDelay between consecutive breaks
    private static final int DESTROY_DELAY = 5;

    private static long body = -1L;
    private static BlockPos local;
    private static ItemStack tool = ItemStack.EMPTY;
    private static float progress;
    private static int ticks;
    private static int destroyDelay;

    private KenderMiningClient() {}

    public static void begin(Minecraft mc, KenderTargeting.PhysHit hit) {
        if (same(hit)) return;
        body = hit.kontraId();
        local = hit.localPos().immutable();
        tool = mc.player == null ? ItemStack.EMPTY : mc.player.getMainHandItem().copy();
        progress = 0f;
        ticks = 0;
        destroyDelay = 0;
        if (mc.player == null || mc.level == null) return;
        BlockState state = KenderTargeting.targetedState();
        if (state == null || state.isAir()) return;
        if (mc.player.isCreative()) {
            mc.player.swing(InteractionHand.MAIN_HAND, mc.player.getMainHandItem().getAttackAnimation(), false);
            ClientPlayNetworking.send(new KenderBreakPayload(hit.networkRef()));
            destroyDelay = DESTROY_DELAY;
            return;
        }
        float step = state.getDestroyProgress(mc.player, mc.level, hit.logicalPos());
        mc.player.swing(InteractionHand.MAIN_HAND, mc.player.getMainHandItem().getAttackAnimation(), false);
        spawnHitParticles(mc, state);
        if (step >= 1f) {
            ClientPlayNetworking.send(new KenderBreakPayload(hit.networkRef()));
            progress = 0f;
            destroyDelay = DESTROY_DELAY;
            return;
        }
        if (step > 0f) {
            progress = step;
            playHitSound(mc, state);
        }
    }

    public static boolean continueMining(Minecraft mc, boolean attackDown) {
        boolean wasActive = active();
        if (!attackDown || mc.player == null || mc.level == null) {
            if (wasActive) cancel();
            return wasActive;
        }

        KenderTargeting.PhysHit hit = KenderTargeting.getHit();
        if (hit == null) {
            if (wasActive) cancel();
            return wasActive;
        }

        if (mc.player.isCreative()) {
            if (!wasActive) {
                begin(mc, hit);
                return true;
            }
            if (destroyDelay > 0) {
                destroyDelay--;
                return true;
            }
            body = hit.kontraId();
            local = hit.localPos().immutable();
            mc.player.swing(InteractionHand.MAIN_HAND, mc.player.getMainHandItem().getAttackAnimation(), false);
            ClientPlayNetworking.send(new KenderBreakPayload(hit.networkRef()));
            destroyDelay = DESTROY_DELAY;
            return true;
        }

        if (destroyDelay > 0) {
            destroyDelay--;
            return true;
        }
        if (!same(hit)) {
            begin(mc, hit);
            return true;
        }

        if (!ItemStack.isSameItemSameComponents(tool, mc.player.getMainHandItem())) {
            tool = mc.player.getMainHandItem().copy();
            progress = 0f;
            ticks = 0;
        }

        BlockState state = KenderTargeting.targetedState();
        if (state == null || state.isAir()) {
            cancel();
            return true;
        }

        float step = state.getDestroyProgress(mc.player, mc.level, hit.logicalPos());
        if (step <= 0f) return true;
        progress = Math.min(1f, progress + step);
        ticks++;
        mc.player.swing(InteractionHand.MAIN_HAND, mc.player.getMainHandItem().getAttackAnimation(), false);
        spawnHitParticles(mc, state);

        if ((ticks & 3) == 0) playHitSound(mc, state);

        if (progress >= 1f) {
            ClientPlayNetworking.send(new KenderBreakPayload(hit.networkRef()));
            progress = 0f;
            ticks = 0;
            destroyDelay = DESTROY_DELAY;
        }
        return true;
    }

    private static void playHitSound(Minecraft mc, BlockState state) {
        if (mc.level == null || !(mc.hitResult instanceof BlockHitResult worldHit)) return;
        var sound = state.getSoundType();
        Vec3 point = worldHit.getLocation();
        mc.level.playLocalSound(point.x, point.y, point.z, sound.getHitSound(),
            SoundSource.BLOCKS, (sound.getVolume() + 1f) / 8f,
            sound.getPitch() * 0.5f, false);
    }

    private static void spawnHitParticles(Minecraft mc, BlockState state) {
        if (mc.level == null || !(mc.hitResult instanceof BlockHitResult worldHit)) return;
        Vec3 point = worldHit.getLocation();
        var dir = worldHit.getDirection();
        var rand = mc.level.getRandom();
        double ox = (rand.nextDouble() - 0.5) * 0.35 + dir.getStepX() * 0.08;
        double oy = (rand.nextDouble() - 0.5) * 0.35 + dir.getStepY() * 0.08;
        double oz = (rand.nextDouble() - 0.5) * 0.35 + dir.getStepZ() * 0.08;
        mc.level.addParticle(new BlockParticleOption(ParticleTypes.BLOCK, state),
            point.x + ox, point.y + oy, point.z + oz,
            dir.getStepX() * 0.08, dir.getStepY() * 0.08 + 0.05, dir.getStepZ() * 0.08);
    }

    public static int stage(long kontraId, BlockPos localPos) {
        if (body != kontraId || local == null || !local.equals(localPos)
                || destroyDelay > 0 || progress <= 0f)
            return -1;
        return Math.min(9, (int)(progress * 10f));
    }

    /** The block being mined on this body, or null. */
    public static BlockPos target(long kontraId) {
        return body == kontraId ? local : null;
    }

    public static boolean active() {
        return body >= 0L && local != null;
    }

    public static void cancel() {
        body = -1L;
        local = null;
        tool = ItemStack.EMPTY;
        progress = 0f;
        ticks = 0;
        destroyDelay = 0;
    }

    private static boolean same(KenderTargeting.PhysHit hit) {
        return hit != null && body == hit.kontraId() && local != null && local.equals(hit.localPos());
    }
}
