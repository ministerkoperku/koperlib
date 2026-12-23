package com.koper.koper_lib.physics.dim;

import com.koper.koper_lib.api.core.KoperPerWorld;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// the weather the bodies fly in. every few ticks each body gets the wind of its dimension's JSON, scaled
// by the biome under it, the rain and thunder, a slow gust mix and its height above sea level. the
// engine eases each body toward that, so a 4 tick update never lands as a jolt. no "wind" in the
// dimension file = no wind at all, and a body that had some is handed back to calm air
public final class KhysicsWind {
    private KhysicsWind() {}

    private static final int EVERY = 4;
    // bodies that currently fly in their own wind, so dropping the config calms them again
    private static final Set<Long> WINDY = KoperPerWorld.all(ConcurrentHashMap.newKeySet());
    private static boolean reported;
    // -Dkoperlib.calmAir=true: no wind anywhere, for test runs that must repeat exactly. a test that
    // wants weather switches it back on with setCalm(false)
    private static volatile boolean calm = Boolean.getBoolean("koperlib.calmAir");

    public static void setCalm(boolean value) { calm = value; }
    public static boolean calm() { return calm; }

    public static void tick(MinecraftServer server) {
        if (KhysDimensions.pendingApply()) KhysDimensions.applyAll(server);
        if (server.getTickCount() % EVERY != 0) return;
        WINDY.removeIf(id -> !KoperPhys.all().containsKey(id));
        // a part hanging on a joint can only turn: all the wind did to a light part on a free bearing
        // was swing it round like a weather vane, so that part is out of the wind. the body it hangs
        // from (a) keeps its wind and carries the part along; only a body pinned to the world (b = 0)
        // has nowhere to drift. this used to drop both ends, so a ship with one bearing felt no wind
        // and just coasted to a stop (owner 2026-12-17)
        Set<Long> hung = new java.util.HashSet<>();
        for (var joint : KoperPhys.jointSpecs().values()) {
            if (joint.b() == 0L) hung.add(joint.a());
            else hung.add(joint.b());
        }
        for (ServerLevel level : server.getAllLevels()) {
            var cfg = KhysDimensions.getFor(level.dimension().identifier().toString());
            String key = KoperPhys.levelKey(level);
            double seconds = level.getGameTime() / 20.0;
            for (var body : KoperPhys.all().entrySet()) {
                var entry = body.getValue();
                if (!key.equals(entry.levelKey())) continue;
                long id = body.getKey();
                if (calm || hung.contains(id) || !com.koper.koper_lib.physics.KhysicsConfig.get().wind
                        || cfg.wind() == null || cfg.universalDrag() <= 0f) {
                    if (WINDY.remove(id)) KoperPhysBridge.setBodyWind(entry.worldHandle(), id, Float.NaN, Float.NaN, Float.NaN);
                    continue;
                }
                float[] pos = KoperPhys.getCachedPos(id);
                if (pos == null) continue;
                float[] wind = windAt(level, cfg.wind(), cfg.air(), pos, seconds);
                if (KoperPhysBridge.setBodyWind(entry.worldHandle(), id, wind[0], wind[1], wind[2])) {
                    WINDY.add(id);
                } else if (!reported) {
                    reported = true;
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KhysicsWind] wind does not work: the physics backend has no per body wind");
                }
            }
        }
    }

    /** blocks per second, world axes */
    public static float[] windAt(ServerLevel level, KhysDimensions.Wind wind, KhysDimensions.Air air,
                                 float[] pos, double seconds) {
        BlockPos at = BlockPos.containing(pos[0], pos[1], pos[2]);
        return windAt(wind, air, wind.biome(level.getBiome(at)), level.getRainLevel(1f), level.getThunderLevel(1f), pos, seconds);
    }

    /** the same with the biome factor and weather given, for tests and tools without a level */
    public static float[] windAt(KhysDimensions.Wind wind, KhysDimensions.Air air, float biome, float rain, float thunder,
                                 float[] pos, double seconds) {
        // one factor for everything local, so an updraft scales with the weather like the wind does
        float height = Math.clamp(1f + wind.heightGain() * (pos[1] - air.seaLevel()), 0f, wind.maxHeightFactor());
        float local = biome * height;
        float speed = local;
        speed *= 1f + (wind.rain() - 1f) * rain;
        speed *= 1f + (wind.thunder() - 1f) * thunder;
        // gusts drift across the land: the phase moves with position, so a fleet does not all lurch at once
        double phase = pos[0] * 0.004 + pos[2] * 0.006;
        double t = seconds / wind.gustPeriod() + phase;
        double mix = 0.55 * Math.sin(Math.PI * 2 * t) + 0.30 * Math.sin(Math.PI * 2 * t * 2.71 + 1.3)
            + 0.15 * Math.sin(Math.PI * 2 * t * 6.13 + 4.1);
        float gust = wind.gust() * (1f + (wind.stormGust() - 1f) * thunder);
        speed *= (float)Math.max(0.0, 1.0 + gust * mix);
        double degrees = wind.direction() + wind.veer() * Math.sin(Math.PI * 2 * seconds / wind.veerPeriod());
        float vertical = wind.vertical() * speed;
        if (thunder > 0f) {
            // a storm has no one direction: the heading swings far and fast, and the air rises and sinks.
            // smooth noise, so the engine's half second easing never sees a jump, and it changes over
            // tens of blocks, so two ships side by side are not thrown the same way
            degrees += thunder * wind.stormVeer() * stormNoise(seconds / wind.stormVeerPeriod(), pos[0] / 48.0, pos[2] / 48.0, 0.0);
            vertical += thunder * wind.stormUpdraft() * local
                * (float) stormNoise(seconds / (wind.stormVeerPeriod() * 0.7), pos[0] / 48.0, pos[2] / 48.0, 7.3);
        }
        double heading = Math.toRadians(degrees);
        // clockwise from north: 0 blows toward -z, 90 toward +x
        float horizontal = wind.speed() * speed;
        return new float[]{(float)(Math.sin(heading) * horizontal), vertical, (float)(-Math.cos(heading) * horizontal)};
    }

    // three sines at unrelated rates, with a phase that walks with position: wanders between -1 and 1
    // without repeating in any way a player would notice
    static double stormNoise(double t, double x, double z, double seed) {
        double p = x * 1.7 + z * 2.3 + seed;
        return 0.5 * Math.sin(Math.PI * 2 * (t + p))
             + 0.3 * Math.sin(Math.PI * 2 * (t * 2.31 + p * 1.3 + 0.4 + seed))
             + 0.2 * Math.sin(Math.PI * 2 * (t * 3.1 + p * 0.7 + 2.9 + seed * 2));
    }
}
