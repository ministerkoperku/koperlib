package com.koper.koper_lib.kender;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;

// A torch bolted to a kontra is NOT a light source in the host world's light engine — the host has
// no block there, the kontra's blocks only exist in our grid. So sampling host light at the block's
// transformed position gives you whatever the surrounding world happens to be, and your lamps do
// nothing. That's the "kontra has no lighting" bug.
//
// This does the missing half: flood the kontra's OWN grid from its OWN emitters, in local space,
// and max it into the sampled host light. Rebuilt only when the block set changes, never per frame.
public final class KontraLightSpill {

    private static final Direction[] DIRS = Direction.values();
    record AirLight(Long2ByteOpenHashMap levels, float shiftX, float shiftY, float shiftZ) {}

    private KontraLightSpill() {}

    public static int ownEmission(KenderClientState.KontraRenderData k, int index) {
        if (!com.koper.koper_lib.physics.KhysicsConfig.get().kontraFancyLight) return 0;
        byte[] own = ensure(k);
        return index >= 0 && index < own.length ? own[index] : 0;
    }

    static AirLight airLight(KenderClientState.KontraRenderData k) {
        if (!com.koper.koper_lib.physics.KhysicsConfig.get().kontraFancyLight) return null;
        ensure(k);
        return k.ownAirLight;
    }

    private static byte[] ensure(KenderClientState.KontraRenderData k) {
        byte[] own = k.ownLight;
        if (own == null || k.ownLightDirty || own.length != k.states.length) {
            own = rebuild(k);
            k.ownLight = own;
            k.ownLightDirty = false;
        }
        return own;
    }

    /** Block light from moving emitters at an entity's light probe in the host world. */
    public static int entityLight(net.minecraft.world.phys.Vec3 probe) {
        if (KenderClientState.isEmpty() || !com.koper.koper_lib.physics.KhysicsConfig.get().kontraFancyLight) return 0;
        int light = 0;
        long now = System.nanoTime();
        for (var k : KenderClientState.all()) {
            // a body with no light of its own (most of them) is settled before its pose is even interpolated
            var known = k.ownAirLight;
            if (!k.ownLightDirty && known != null && known.levels.isEmpty()
                    && k.ownLight != null && k.ownLight.length == k.states.length) continue;
            float[] p = KenderClientState.renderPos(k, now);
            if (p == null) continue;
            double x = probe.x - p[0], y = probe.y - p[1], z = probe.z - p[2];
            double r = Math.sqrt(k.obbHalfX * k.obbHalfX + k.obbHalfY * k.obbHalfY + k.obbHalfZ * k.obbHalfZ) + 2;
            if (x * x + y * y + z * z > r * r) continue;
            ensure(k);
            var air = k.ownAirLight;
            if (air == null || air.levels.isEmpty()) continue;
            float[] q = KenderClientState.renderRot(k, now);
            if (q == null) continue;
            double tx = 2 * (q[2] * y - q[1] * z);
            double ty = 2 * (q[0] * z - q[2] * x);
            double tz = 2 * (q[1] * x - q[0] * y);
            int lx = (int) Math.floor(x + q[3] * tx - q[1] * tz + q[2] * ty - air.shiftX + 0.5);
            int ly = (int) Math.floor(y + q[3] * ty - q[2] * tx + q[0] * tz - air.shiftY + 0.5);
            int lz = (int) Math.floor(z + q[3] * tz - q[0] * ty + q[1] * tx - air.shiftZ + 0.5);
            light = Math.max(light, air.levels.get(BlockPos.asLong(lx, ly, lz)));
        }
        return light;
    }

    public static void markDirty(KenderClientState.KontraRenderData k) {
        k.ownLightDirty = true;
        KontraLightBook.invalidateAll(k);
    }

    static boolean changesPropagation(BlockState before, BlockState after) {
        return (before == null ? 0 : before.getLightEmission()) != after.getLightEmission()
            || blocksLocalLight(before) != blocksLocalLight(after);
    }

    static boolean blocksLocalLight(BlockState state) {
        return state != null && state.getLightDampening() >= 15;
    }

    private static byte[] rebuild(KenderClientState.KontraRenderData k) {
        int n = k.states.length;
        int firstEmitter = 0;
        while (firstEmitter < n) {
            BlockState state = k.states[firstEmitter];
            if (state != null && state.getLightEmission() > 0) break;
            firstEmitter++;
        }
        k.ownAirLight = null;
        if (firstEmitter == n) return new byte[n];
        int[] emission = new int[n];
        boolean[] opaque = new boolean[n];
        for (int i = 0; i < n; i++) {
            BlockState s = k.states[i];
            if (s == null || s.isAir()) continue;
            emission[i] = s.getLightEmission();
            opaque[i] = blocksLocalLight(s);
        }
        var levels = new Long2ByteOpenHashMap();
        var first = k.offsetsByLocal.entrySet().iterator();
        if (first.hasNext()) {
            var reference = first.next();
            float[] off = reference.getValue();
            var at = reference.getKey();
            k.ownAirLight = new AirLight(levels, off[0] - at.getX(), off[1] - at.getY(), off[2] - at.getZ());
        }
        return flood(k.locals, emission, opaque, levels);
    }

    // BFS over the grid's local volume, the empty cells between blocks included. the old flood only
    // walked cells the kontra owns, so a torch on a deck reached the block under it and nothing else,
    // the air next to it was not a cell. light drops by 1 per step like vanilla. opaque blocks stop it
    // and take the brightest light touching any of their faces, same as a world block's lit face.
    static byte[] flood(int[] locals, int[] emission, boolean[] opaque) {
        return flood(locals, emission, opaque, new Long2ByteOpenHashMap());
    }

    static byte[] flood(int[] locals, int[] emission, boolean[] opaque, Long2ByteOpenHashMap light) {
        int n = emission.length;
        byte[] out = new byte[n];
        var index = new Long2IntOpenHashMap(n * 2);
        index.defaultReturnValue(-1);
        var queue = new LongArrayFIFOQueue();
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            int x = locals[i * 3], y = locals[i * 3 + 1], z = locals[i * 3 + 2];
            long key = BlockPos.asLong(x, y, z);
            index.put(key, i);
            minX = Math.min(minX, x); minY = Math.min(minY, y); minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x); maxY = Math.max(maxY, y); maxZ = Math.max(maxZ, z);
            if (emission[i] > 0) {
                light.put(key, (byte) Math.min(15, emission[i]));
                queue.enqueue(key);
            }
        }
        if (queue.isEmpty()) return out;
        // one cell of air around the hull is enough to carry light over its outer faces
        minX--; minY--; minZ--; maxX++; maxY++; maxZ++;

        while (!queue.isEmpty()) {
            long key = queue.dequeueLong();
            int next = light.get(key) - 1;
            if (next <= 0) continue;
            int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
            for (Direction d : DIRS) {
                int nx = x + d.getStepX(), ny = y + d.getStepY(), nz = z + d.getStepZ();
                if (nx < minX || ny < minY || nz < minZ || nx > maxX || ny > maxY || nz > maxZ) continue;
                long nk = BlockPos.asLong(nx, ny, nz);
                int at = index.get(nk);
                if (at >= 0 && opaque[at]) continue;
                if (light.get(nk) >= next) continue;
                light.put(nk, (byte) next);
                queue.enqueue(nk);
            }
        }

        for (int i = 0; i < n; i++) {
            int x = locals[i * 3], y = locals[i * 3 + 1], z = locals[i * 3 + 2];
            int best = Math.min(15, emission[i]);
            if (!opaque[i]) best = Math.max(best, light.get(BlockPos.asLong(x, y, z)));
            else for (Direction d : DIRS)
                best = Math.max(best, light.get(BlockPos.asLong(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ())));
            out[i] = (byte) best;
        }
        return out;
    }

    static int bakedFaceLight(Long2ByteOpenHashMap light, int x, int y, int z, Direction face,
                              int emission, int cellLight, boolean opaque) {
        if (!opaque) return cellLight;
        int neighbor = light.get(BlockPos.asLong(x + face.getStepX(), y + face.getStepY(), z + face.getStepZ()));
        return Math.max(emission, neighbor);
    }

    static int bakedCornerLight(Long2ByteOpenHashMap light, int x, int y, int z, Direction face,
                                float vx, float vy, float vz, int emission) {
        x += face.getStepX();
        y += face.getStepY();
        z += face.getStepZ();
        int dx = vx < 0.5f ? -1 : 1;
        int dy = vy < 0.5f ? -1 : 1;
        int dz = vz < 0.5f ? -1 : 1;
        // All four probes lie in the plane of air in front of this face.
        int first = light.get(BlockPos.asLong(x, y, z));
        int other = switch (face.getAxis()) {
            case X -> light.get(BlockPos.asLong(x, y + dy, z))
                + light.get(BlockPos.asLong(x, y, z + dz))
                + light.get(BlockPos.asLong(x, y + dy, z + dz));
            case Y -> light.get(BlockPos.asLong(x + dx, y, z))
                + light.get(BlockPos.asLong(x, y, z + dz))
                + light.get(BlockPos.asLong(x + dx, y, z + dz));
            case Z -> light.get(BlockPos.asLong(x + dx, y, z))
                + light.get(BlockPos.asLong(x, y + dy, z))
                + light.get(BlockPos.asLong(x + dx, y + dy, z));
        };
        return Math.max(emission, (first + other + 2) / 4);
    }

    static int coarseFaceLight(Long2ByteOpenHashMap light, int x, int y, int z, int sizeX, int sizeY, int sizeZ,
                               Direction face, float[] vertices, int emission) {
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            int vertex = corner * 3;
            float vx = vertices[vertex], vy = vertices[vertex + 1], vz = vertices[vertex + 2];
            // Coarse faces use unit-cube corners. Start in the block touching that corner before stepping out.
            int sampleX = x + (vx == 0f ? 0 : sizeX - 1);
            int sampleY = y + (vy == 0f ? 0 : sizeY - 1);
            int sampleZ = z + (vz == 0f ? 0 : sizeZ - 1);
            int level = bakedCornerLight(light, sampleX, sampleY, sampleZ, face, vx, vy, vz, emission);
            packed |= level << (corner * 4);
        }
        return packed;
    }
}
