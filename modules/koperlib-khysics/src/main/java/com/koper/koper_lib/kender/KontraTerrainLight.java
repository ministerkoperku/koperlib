package com.koper.koper_lib.kender;

import com.koper.koper_lib.physics.KhysicsConfig;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.Arrays;

/** Transient light sources for vanilla terrain, owned by the client's current level. */
public final class KontraTerrainLight {
    private static final Direction[] FACES = Direction.values();
    private static final Long2ObjectOpenHashMap<Sleeper> SLEEPERS = new Long2ObjectOpenHashMap<>();
    private static final LongOpenHashSet RESET_SECTIONS = new LongOpenHashSet();
    private static final Long2ObjectOpenHashMap<LongOpenHashSet> SOURCE_SECTIONS = new Long2ObjectOpenHashMap<>();
    private static Long2ByteOpenHashMap combined = new Long2ByteOpenHashMap();
    private static ClientLevel level;
    private static LayerLightEventListener blockEngine;
    private static boolean changed;

    private static final class Sleeper {
        float[] position;
        float[] rotation;
        boolean poseChanged = true;
        KenderClientState.KontraRenderData geometry;
        KontraLightSpill.AirLight air;
        Long2ByteOpenHashMap sources = new Long2ByteOpenHashMap();

        Sleeper(float[] position, float[] rotation) { this.position = position; this.rotation = rotation; }
    }

    private KontraTerrainLight() {}

    public static void pose(ClientLevel world, long id, boolean asleep, float[] position, float[] rotation) {
        useLevel(world);
        if (!asleep || world == null || KenderClientState.getById(id) == null) {
            remove(id);
            return;
        }
        Sleeper sleeper = SLEEPERS.get(id);
        if (sleeper == null) SLEEPERS.put(id, new Sleeper(position, rotation));
        else if (!Arrays.equals(position, sleeper.position) || !Arrays.equals(rotation, sleeper.rotation)) {
            sleeper.position = position;
            sleeper.rotation = rotation;
            sleeper.poseChanged = true;
        }
    }

    public static void remove(long id) {
        Sleeper removed = SLEEPERS.remove(id);
        if (removed != null && !removed.sources.isEmpty()) changed = true;
    }

    static void clear() {
        SLEEPERS.clear();
        RESET_SECTIONS.clear();
        SOURCE_SECTIONS.clear();
        if (blockEngine != null)
            for (long position : combined.keySet()) blockEngine.checkBlock(BlockPos.of(position));
        combined.clear();
        changed = false;
    }

    private static void useLevel(ClientLevel world) {
        if (world == level) return;
        clear();
        level = world;
        blockEngine = world == null ? null : world.getLightEngine().getLayerListener(LightLayer.BLOCK);
    }

    public static void tick(Minecraft minecraft) {
        useLevel(minecraft.level);
        if (level == null) return;
        boolean enabled = KhysicsConfig.get().kontraFancyLight && KhysicsConfig.get().kontraSleepingTerrainLight;
        for (var entry : SLEEPERS.long2ObjectEntrySet()) {
            Sleeper sleeper = entry.getValue();
            var body = KenderClientState.getById(entry.getLongKey());
            var air = enabled && body != null ? KontraLightSpill.airLight(body) : null;
            if (body == sleeper.geometry && air == sleeper.air && !sleeper.poseChanged) continue;
            sleeper.poseChanged = false;
            sleeper.geometry = body;
            sleeper.air = air;
            var projected = air == null || air.levels().isEmpty() ? new Long2ByteOpenHashMap() : project(body, air, sleeper);
            if (!projected.equals(sleeper.sources)) {
                sleeper.sources = projected;
                changed = true;
            }
        }
        if (!changed) return;
        changed = false;
        var next = new Long2ByteOpenHashMap();
        for (Sleeper sleeper : SLEEPERS.values()) {
            for (var source : sleeper.sources.long2ByteEntrySet()) {
                long key = source.getLongKey();
                if (source.getByteValue() > next.get(key)) next.put(key, source.getByteValue());
            }
        }
        for (var old : combined.long2ByteEntrySet())
            if (old.getByteValue() != next.get(old.getLongKey())) blockEngine.checkBlock(BlockPos.of(old.getLongKey()));
        for (long key : next.keySet())
            if (!combined.containsKey(key)) blockEngine.checkBlock(BlockPos.of(key));
        combined = next;
        SOURCE_SECTIONS.clear();
        for (long source : next.keySet())
            SOURCE_SECTIONS.computeIfAbsent(SectionPos.blockToSection(source), ignored -> new LongOpenHashSet()).add(source);
    }

    private static Long2ByteOpenHashMap project(KenderClientState.KontraRenderData body,
                                                KontraLightSpill.AirLight air, Sleeper sleeper) {
        var out = new Long2ByteOpenHashMap();
        var columnsX = new Long2LongOpenHashMap();
        var columnsY = new Long2LongOpenHashMap();
        var columnsZ = new Long2LongOpenHashMap();
        for (var block : body.localMap.entrySet()) {
            if (!KontraLightSpill.blocksLocalLight(block.getValue())) continue;
            var pos = block.getKey();
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            include(columnsX, BlockPos.asLong(0, y, z), x);
            include(columnsY, BlockPos.asLong(x, 0, z), y);
            include(columnsZ, BlockPos.asLong(x, y, 0), z);
        }
        var rot = new Quaternionf(sleeper.rotation[0], sleeper.rotation[1], sleeper.rotation[2], sleeper.rotation[3]);
        var point = new Vector3f();
        var local = new BlockPos.MutableBlockPos();
        var entries = air.levels().long2ByteEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            long key = entry.getLongKey();
            int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
            // Only seed cells that can see outside in at least one direction. Use opaque columns so
            // a tall mast does not hide a lamp on an open deck below it.
            if (!outside(columnsX, BlockPos.asLong(0, y, z), x)
                && !outside(columnsY, BlockPos.asLong(x, 0, z), y)
                && !outside(columnsZ, BlockPos.asLong(x, y, 0), z)) continue;
            var state = body.localMap.get(local.set(x, y, z));
            if (KontraLightSpill.blocksLocalLight(state)) continue;
            boolean source = state != null && state.getLightEmission() > 0;
            for (Direction face : FACES) {
                if (source) break;
                source = body.localMap.containsKey(local.set(x + face.getStepX(), y + face.getStepY(), z + face.getStepZ()));
            }
            if (!source) continue;
            rot.transform(point.set(x + air.shiftX(), y + air.shiftY(), z + air.shiftZ()));
            var at = BlockPos.containing(point.x + sleeper.position[0], point.y + sleeper.position[1], point.z + sleeper.position[2]);
            if (entry.getByteValue() > out.get(at.asLong())) out.put(at.asLong(), entry.getByteValue());
        }
        return out;
    }

    private static void include(Long2LongOpenHashMap columns, long key, int coordinate) {
        long range = columns.getOrDefault(key, Long.MIN_VALUE);
        int min = range == Long.MIN_VALUE ? coordinate : Math.min((int)(range >> 32), coordinate);
        int max = range == Long.MIN_VALUE ? coordinate : Math.max((int)range, coordinate);
        columns.put(key, (long)min << 32 | (max & 0xffffffffL));
    }

    private static boolean outside(Long2LongOpenHashMap columns, long key, int coordinate) {
        long range = columns.getOrDefault(key, Long.MIN_VALUE);
        return range == Long.MIN_VALUE || coordinate < (int)(range >> 32) || coordinate > (int)range;
    }

    public static int emission(Object engine, long position) {
        return engine == blockEngine ? combined.get(position) : 0;
    }

    public static void sectionReceived(LevelLightEngine engine, LightLayer layer, SectionPos section) {
        if (level != null && engine == level.getLightEngine() && layer == LightLayer.BLOCK && !combined.isEmpty())
            RESET_SECTIONS.add(section.asLong());
    }

    public static void recheckReceivedSections(LevelLightEngine engine) {
        if (level == null || engine != level.getLightEngine() || RESET_SECTIONS.isEmpty()) return;
        var affected = new LongOpenHashSet();
        for (long section : RESET_SECTIONS) {
            int sx = SectionPos.x(section), sy = SectionPos.y(section), sz = SectionPos.z(section);
            for (int x = sx - 1; x <= sx + 1; x++)
                for (int y = sy - 1; y <= sy + 1; y++)
                    for (int z = sz - 1; z <= sz + 1; z++) {
                        long neighbor = SectionPos.asLong(x, y, z);
                        if (SOURCE_SECTIONS.containsKey(neighbor)) affected.add(neighbor);
                    }
        }
        for (long section : affected)
            for (long source : SOURCE_SECTIONS.get(section)) blockEngine.checkBlock(BlockPos.of(source));
        RESET_SECTIONS.clear();
    }
}
