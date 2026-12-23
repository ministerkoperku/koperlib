package com.koper.koper_lib.kender;

import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

// -Dkoperlib.chunkSendLog=true on the client: every 5 s, what the player actually sees ahead.
// the server's [ChunkSend] line says what it sent; this says whether it arrived in time
public final class ChunkViewProbe {
    private static Vec3 last;
    private static double distance;
    private static int ticks, aheadSum, aheadMin = Integer.MAX_VALUE, samples;
    private static java.lang.reflect.Field calculator;

    private ChunkViewProbe() {}

    public static void tick(Minecraft mc) {
        if (!Boolean.getBoolean("koperlib.chunkSendLog")) return;
        var player = mc.player;
        if (player == null || mc.level == null) { last = null; return; }
        Vec3 pos = player.position();
        Vec3 step = last == null ? Vec3.ZERO : pos.subtract(last);
        last = pos;
        if (step.horizontalDistance() > 20) step = Vec3.ZERO; // a teleport, not flight
        distance += step.horizontalDistance();
        ticks++;
        int view = mc.options.getEffectiveRenderDistance();
        if (step.horizontalDistance() > 0.3) {
            // chunks present in a straight line ahead, counted until the first hole
            Vec3 dir = new Vec3(step.x, 0, step.z).normalize();
            int ahead = 0;
            for (int k = 1; k <= view - 1; k++) {
                Vec3 at = pos.add(dir.scale(k * 16.0));
                if (!mc.level.getChunkSource().hasChunk(((int) Math.floor(at.x)) >> 4, ((int) Math.floor(at.z)) >> 4)) break;
                ahead++;
            }
            aheadSum += ahead;
            aheadMin = Math.min(aheadMin, ahead);
            samples++;
        }
        if (ticks < 100) return;
        String asked = "?";
        try {
            if (calculator == null) {
                calculator = net.minecraft.client.multiplayer.ClientPacketListener.class.getDeclaredField("chunkBatchSizeCalculator");
                calculator.setAccessible(true);
            }
            var c = (net.minecraft.client.multiplayer.ChunkBatchSizeCalculator) calculator.get(player.connection);
            asked = String.format(java.util.Locale.ROOT, "%.2f", c.getDesiredChunksPerTick());
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
        if (samples > 0)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[ChunkView] speed {} b/s, chunks ahead avg {} min {} of {}, asks {} chunks/tick",
                Math.round(distance * 20 / ticks), String.format(java.util.Locale.ROOT, "%.1f", aheadSum / (double) samples),
                aheadMin, view - 1, asked);
        ticks = samples = aheadSum = 0;
        aheadMin = Integer.MAX_VALUE;
        distance = 0;
    }
}
