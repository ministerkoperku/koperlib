package com.koper.koper_lib.mixin;

import com.koper.koper_lib.network.KontraMotionServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// owner 2026-12-10 (KL-156), MechanikaCraft server: terrain came in late flying a body, and just as late
// flying in creative. the server sat idle (IO and worker threads ~95% idle) and sent ~100 KB/s over a link
// good for ~700. vanilla sends what the client asks for, and the client asks for 7 ms of work a tick
// measured from batch start to batch end, which over the internet is mostly the transfer itself: it
// settles at about 7/50 of the bandwidth whatever the bandwidth is. on localhost the transfer is free,
// which is why it never showed there.
// here: never fewer than koperlib.chunkSendFloor chunks a tick (default 4, 0 = vanilla), vanilla's cap of
// 10 unacknowledged batches still holds a slow client back, and a moving player gets the chunks ahead first
@Mixin(PlayerChunkSender.class)
public abstract class KontraChunkSenderMixin {
    @Shadow private float desiredChunksPerTick;
    @Shadow @org.spongepowered.asm.mixin.Final private it.unimi.dsi.fastutil.longs.LongSet pendingChunks;
    @Shadow private int unacknowledgedBatches;
    // -Dkoperlib.chunkSendLog=true: every 5 s while moving, what waits, what went, what the client asked for
    @Unique private int koper$sent, koper$ticks, koper$blocked, koper$pendingSum;
    @Unique private float koper$clientAsked = -1;
    @Unique private ServerPlayer koper$player;
    @Unique private Vec3 koper$lastPos;
    // no initializer: mixin field initializers did not run here and the server crashed on a null
    @Unique private Vec3 koper$velocity;

    @Unique private static final float KOPER_SPARE = 1.5f, KOPER_CEILING = 16f;
    @Unique private static final double KOPER_LEAD_SECONDS = 1.0, KOPER_MOVING = 6.0;

    @Unique
    private static float koper$floor() {
        try { return Math.max(0f, Math.min(64f, Float.parseFloat(System.getProperty("koperlib.chunkSendFloor", "4")))); }
        catch (NumberFormatException e) { return 4f; }
    }

    @Inject(method = "sendNextChunks", at = @At("HEAD"))
    private void koper$rate(ServerPlayer player, CallbackInfo ci) {
        koper$player = player;
        // the player's own movement, a tick apart, smoothed: a ridden body reports its own velocity below
        Vec3 now = player.position();
        if (koper$lastPos != null) {
            Vec3 step = now.subtract(koper$lastPos).multiply(20, 0, 20);
            Vec3 was = koper$velocity == null ? Vec3.ZERO : koper$velocity;
            koper$velocity = step.lengthSqr() > 400 * 400 ? Vec3.ZERO : was.scale(0.8).add(step.scale(0.2));
        }
        koper$lastPos = now;
        float floor = koper$floor();
        var v = koper$heading(player);
        if (v != null) {
            // a new row of 2 * view + 1 chunks every 16 blocks
            int view = player.level().getServer().getPlayerList().getViewDistance();
            floor = Math.max(floor, Math.min((float) (v.horizontalDistance() / 16.0 * (2 * view + 1) / 20.0) * KOPER_SPARE, KOPER_CEILING));
        }
        koper$report(player, v);
        if (desiredChunksPerTick < floor) desiredChunksPerTick = floor;
    }

    @Inject(method = "onChunkBatchReceivedByClient", at = @At("TAIL"))
    private void koper$asked(float desired, CallbackInfo ci) { koper$clientAsked = desired; }

    @Inject(method = "collectChunksToSend", at = @At("RETURN"))
    private void koper$count(net.minecraft.server.level.ChunkMap map, ChunkPos pos,
                             org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<java.util.List<?>> cir) {
        koper$sent += cir.getReturnValue().size();
    }

    @Unique
    private void koper$report(ServerPlayer player, Vec3 heading) {
        if (!Boolean.getBoolean("koperlib.chunkSendLog")) return;
        koper$ticks++;
        koper$pendingSum += pendingChunks.size();
        if (unacknowledgedBatches >= 10) koper$blocked++;
        if (koper$ticks < 100) return;
        if (heading != null || koper$sent > 0)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[ChunkSend] {} speed {} b/s: sent {}/s, pending avg {} now {}, ticks held by unacked batches {}%, unacked {}, rate {}/tick (client asked {})",
                player.getName().getString(), heading == null ? 0 : Math.round(heading.horizontalDistance()), koper$sent / 5,
                koper$pendingSum / koper$ticks, pendingChunks.size(), koper$blocked * 100 / koper$ticks, unacknowledgedBatches,
                String.format(java.util.Locale.ROOT, "%.1f", desiredChunksPerTick), String.format(java.util.Locale.ROOT, "%.2f", koper$clientAsked));
        koper$ticks = koper$sent = koper$blocked = koper$pendingSum = 0;
    }

    @Unique
    private Vec3 koper$heading(ServerPlayer player) {
        var ridden = KontraMotionServer.aheadOf(player);
        if (ridden != null) return ridden;
        var v = koper$velocity;
        return v != null && v.horizontalDistance() >= KOPER_MOVING ? v : null;
    }

    @ModifyArg(method = "sendNextChunks", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/network/PlayerChunkSender;collectChunksToSend(Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;"),
        index = 1)
    private ChunkPos koper$sortFromAhead(ChunkPos around) {
        var player = koper$player;
        if (player == null) return around;
        var v = koper$heading(player);
        if (v == null) return around;
        int view = player.level().getServer().getPlayerList().getViewDistance();
        double lead = Math.min(v.horizontalDistance() * KOPER_LEAD_SECONDS, Math.max(0, view - 3) * 16.0);
        var at = player.position().add(v.normalize().scale(lead));
        return new ChunkPos(((int) Math.floor(at.x)) >> 4, ((int) Math.floor(at.z)) >> 4);
    }
}
