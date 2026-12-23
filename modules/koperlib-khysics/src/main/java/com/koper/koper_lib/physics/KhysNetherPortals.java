package com.koper.koper_lib.physics;

import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.physics.body.KhysBody;
import com.koper.koper_lib.physics.body.KhysBodyState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

// physics builds go through nether portals: a moving assembly with a block in a portal comes out in front
// of the portal on the other side, whole, with its riders and its speed. the exit portal is found (or made)
// the way vanilla does it. a build rarely fits inside a portal frame, so it is put in the open right in
// front of it; with no room there it stays where it is and whoever rides it is told why
final class KhysNetherPortals {
    private KhysNetherPortals() {}

    private static final int EVERY = 5;
    // blocks a tick
    private static final double MIN_STEP = 0.01;
    // blocks of free air kept round every block, the same KontraTransfer asks for
    private static final double CLEARANCE = 0.37;
    // farther than this from its root a build is too big to look for room for
    private static final double MAX_EXTENT = 48;
    private static final int MAX_AWAY = 10, MAX_UP = 6, MAX_ASIDE = 3;

    // bodies that just came through or were refused: not again until they are out of every portal
    private static final Set<Long> MUST_LEAVE = new HashSet<>();
    private static final Map<Long, Integer> TOLD = new HashMap<>();

    static void clear() {
        MUST_LEAVE.clear();
        TOLD.clear();
    }

    static void tick(MinecraftServer server) {
        if (server.getTickCount() % EVERY != 0 || !KhysicsConfig.get().netherPortals) return;
        Set<Long> inside = new HashSet<>();
        Map<Long, BlockPos> entering = new HashMap<>();
        for (var e : KoperPhys.all().entrySet()) {
            ServerLevel level = KoperPhys.levelFor(e.getValue());
            if (level == null || target(level) == null) continue;
            BlockPos portal = portalTouching(level, e.getKey(), e.getValue());
            if (portal == null) continue;
            inside.add(e.getKey());
            if (!MUST_LEAVE.contains(e.getKey())) entering.put(e.getKey(), portal);
        }
        MUST_LEAVE.retainAll(inside);
        Set<Long> done = new HashSet<>();
        for (var e : entering.entrySet()) {
            if (done.contains(e.getKey())) continue;
            List<Long> assembly = KoperPhys.assemblyOf(e.getKey());
            done.addAll(assembly);
            // part of it is still in the portal it came out of
            if (assembly.stream().anyMatch(MUST_LEAVE::contains)) continue;
            if (held(assembly)) continue;
            enter(server, e.getKey(), assembly, e.getValue());
        }
    }

    private static ServerLevel target(ServerLevel level) {
        if (level.dimension() == Level.OVERWORLD) return level.getServer().getLevel(Level.NETHER);
        return level.dimension() == Level.NETHER ? level.getServer().getLevel(Level.OVERWORLD) : null;
    }

    // a joint to the world (a world bearing, a lift) keeps it where it is
    private static boolean held(List<Long> assembly) {
        for (var spec : KoperPhys.jointSpecs().values())
            if (spec.a() == 0L && assembly.contains(spec.b()) || spec.b() == 0L && assembly.contains(spec.a())) return true;
        return false;
    }

    // runs for every body, so it stays on what the server already has: the poses of this tick and the
    // palettes of loaded chunk sections. no portal POI index (reads section files from disk), no native
    // state (waits for the engine)
    private static BlockPos portalTouching(ServerLevel level, long id, KontraEntry entry) {
        float[] step = KoperPhys.getKontraVelocity(id);
        if (step == null || step[0] * step[0] + step[1] * step[1] + step[2] * step[2] < MIN_STEP * MIN_STEP) return null;
        float[] pos = KoperPhys.getCachedPos(id), rot = KoperPhys.getCachedRot(id);
        if (pos == null || rot == null) return null;
        double far = 0;
        for (float[] o : entry.blockOffsets.values()) far = Math.max(far, o[0] * o[0] + o[1] * o[1] + o[2] * o[2]);
        far = Math.sqrt(far) + 0.9;
        int x0 = (int) Math.floor(pos[0] - far), y0 = Math.max(level.getMinY(), (int) Math.floor(pos[1] - far)), z0 = (int) Math.floor(pos[2] - far);
        int x1 = (int) Math.floor(pos[0] + far), y1 = Math.min(level.getMaxY(), (int) Math.floor(pos[1] + far)), z1 = (int) Math.floor(pos[2] + far);
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++)
            for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                for (int sy = y0 >> 4; sy <= y1 >> 4; sy++) {
                    var section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
                    if (section.hasOnlyAir() || !section.maybeHas(state -> state.is(Blocks.NETHER_PORTAL))) continue;
                    BlockPos found = inSection(entry, section, pos, rot, cx << 4, sy << 4, cz << 4, x0, y0, z0, x1, y1, z1);
                    if (found != null) return found;
                }
            }
        return null;
    }

    private static BlockPos inSection(KontraEntry entry, LevelChunkSection section, float[] pos, float[] rot,
                                      int bx, int by, int bz, int x0, int y0, int z0, int x1, int y1, int z1) {
        for (int y = Math.max(y0, by); y <= Math.min(y1, by + 15); y++)
            for (int x = Math.max(x0, bx); x <= Math.min(x1, bx + 15); x++)
                for (int z = Math.max(z0, bz); z <= Math.min(z1, bz + 15); z++) {
                    if (!section.getBlockState(x - bx, y - by, z - bz).is(Blocks.NETHER_PORTAL)) continue;
                    float[] l = KoperPhys.worldToLocalPoint(x + 0.5f, y + 0.5f, z + 0.5f, pos, rot);
                    for (float[] o : entry.blockOffsets.values())
                        if (Math.abs(o[0] - l[0]) < 0.8f && Math.abs(o[1] - l[1]) < 0.8f && Math.abs(o[2] - l[2]) < 0.8f) return new BlockPos(x, y, z);
                }
        return null;
    }

    private static void enter(MinecraftServer server, long root, List<Long> assembly, BlockPos portal) {
        ServerLevel source = KoperPhys.levelFor(KoperPhys.all().get(root)), target = target(source);
        BlockState portalState = source.getBlockState(portal);
        if (target == null || !portalState.hasProperty(BlockStateProperties.HORIZONTAL_AXIS)) return;
        Direction.Axis axis = portalState.getValue(BlockStateProperties.HORIZONTAL_AXIS);
        double scale = DimensionType.getTeleportationScale(source.dimensionType(), target.dimensionType());
        BlockPos near = target.getWorldBorder().clampToBounds(portal.getX() * scale, portal.getY(), portal.getZ() * scale);
        BlockUtil.FoundRectangle exit;
        Direction.Axis exitAxis;
        Optional<BlockPos> found = target.getPortalForcer().findClosestPortalPosition(near, target.dimension() == Level.NETHER, target.getWorldBorder());
        if (found.isPresent()) {
            BlockState state = target.getBlockState(found.get());
            exitAxis = state.getValue(BlockStateProperties.HORIZONTAL_AXIS);
            exit = BlockUtil.getLargestRectangleAround(found.get(), exitAxis, 21, Direction.Axis.Y, 21, p -> target.getBlockState(p) == state);
        } else {
            var made = target.getPortalForcer().createPortal(near, axis);
            if (made.isEmpty()) {
                refuse(server, assembly, "No portal can be made on the other side");
                return;
            }
            exit = made.get();
            exitAxis = axis;
        }
        BlockPos corner = exit.minCorner;
        target.getChunkSource().addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(corner), 4);

        // the way it goes through: across the portal, the way it moves
        Vec3 across = axis == Direction.Axis.X ? new Vec3(0, 0, 1) : new Vec3(1, 0, 0);
        KhysBodyState moving = KhysBody.of(root).state();
        if (new Vec3(moving.velocity().x, moving.velocity().y, moving.velocity().z).dot(across) < 0) across = across.scale(-1);
        Vec3 out = exitAxis == Direction.Axis.X ? new Vec3(0, 0, 1) : new Vec3(1, 0, 0);
        Vec3 aside = exitAxis == Direction.Axis.X ? new Vec3(1, 0, 0) : new Vec3(0, 0, 1);
        double midAside = (exitAxis == Direction.Axis.X ? corner.getX() : corner.getZ()) + exit.axis1Size / 2.0;
        double midOut = (exitAxis == Direction.Axis.X ? corner.getZ() : corner.getX()) + 0.5;
        float[] rootPos = KoperPhys.getCachedPos(root);
        double[] size = null;
        boolean waiting = false;
        // the side vanilla's facing keeps first, then the other one
        for (int side = 1; side >= -1; side -= 2) {
            Vec3 leave = out.scale(side);
            int turn = quarters(across, leave);
            double[] b = bounds(assembly, rootPos, turn);
            if (b == null) return;
            size = new double[]{b[3] - b[0], b[4] - b[1], b[5] - b[2]};
            if (Math.max(size[0], Math.max(size[1], size[2])) > MAX_EXTENT) {
                refuse(server, assembly, "Too big for a portal: " + describe(size));
                return;
            }
            int i = exitAxis == Direction.Axis.X ? 2 : 0;
            // from the root to the build's edge that faces the portal
            double back = side > 0 ? -b[i] : b[i + 3];
            for (int up = 0; up <= MAX_UP; up++)
                for (int away = 0; away <= MAX_AWAY; away++)
                    for (int s = 0; s <= MAX_ASIDE * 2; s++) {
                        int shift = (s + 1) / 2 * (s % 2 == 0 ? 1 : -1);
                        Vec3 where = aside.scale(midAside + shift - (b[i == 2 ? 0 : 2] + b[i == 2 ? 3 : 5]) / 2)
                            .add(out.scale(midOut + side * (back + 0.75 + away)))
                            .add(0, corner.getY() - b[1] + up, 0);
                        AABB box = new AABB(where.x + b[0], where.y + b[1], where.z + b[2], where.x + b[3], where.y + b[4], where.z + b[5]);
                        if (!loaded(target, box)) { waiting = true; continue; }
                        if (box.minY < target.getMinY() || box.maxY > target.getMinY() + target.getLogicalHeight() || !target.noCollision(null, box)) continue;
                        var moved = KoperPhys.transferAssembly(root, target, new float[]{(float) where.x, (float) where.y, (float) where.z}, turn);
                        if (moved == null) {
                            KoperCore.LOGGER.error("[Khysics] assembly {} did not go through the portal at {}: the transfer to {} refused a free spot", root, portal, where);
                            refuse(server, assembly, "The portal could not take this build through");
                            return;
                        }
                        MUST_LEAVE.addAll(moved.bodies().values());
                        target.playSound(null, corner, SoundEvents.PORTAL_TRAVEL, SoundSource.BLOCKS, 0.4f, 1f);
                        KoperCore.LOGGER.info("[Khysics] assembly {} went through the nether portal at {} and came out at {} as {}", root, portal, where, moved.root());
                        return;
                    }
        }
        // the chunks on the other side are still coming: asked again in a moment
        if (!waiting) refuse(server, assembly, "Not enough room in front of the portal on the other side for a build of " + describe(size));
    }

    private static String describe(double[] size) {
        return Math.round(size[0]) + " x " + Math.round(size[1]) + " x " + Math.round(size[2]) + " blocks";
    }

    // quarter turns about up that take one horizontal direction onto the other
    static int quarters(Vec3 from, Vec3 to) {
        int best = 0;
        double most = -2;
        for (int q = 0; q < 4; q++) {
            double a = q * Math.PI / 2, x = from.x * Math.cos(a) + from.z * Math.sin(a), z = -from.x * Math.sin(a) + from.z * Math.cos(a);
            double same = x * to.x + z * to.z;
            if (same > most + 1e-6) { most = same; best = q; }
        }
        return best;
    }

    // the assembly round its root's middle after the turn, with the clearance, in blocks
    private static double[] bounds(List<Long> assembly, float[] rootPos, int turn) {
        double[] out = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
        double a = turn * Math.PI / 2, cos = Math.cos(a), sin = Math.sin(a);
        for (long id : assembly) {
            var entry = KoperPhys.all().get(id);
            float[] pos = KoperPhys.getCachedPos(id), rot = KoperPhys.getCachedRot(id);
            if (entry == null || pos == null || rot == null) return null;
            for (float[] o : entry.blockOffsets.values()) {
                float[] w = KoperPhys.localToWorld(o[0], o[1], o[2], pos, rot);
                double x = w[0] - rootPos[0], y = w[1] - rootPos[1], z = w[2] - rootPos[2];
                double[] p = {x * cos + z * sin, y, -x * sin + z * cos};
                for (int i = 0; i < 3; i++) {
                    out[i] = Math.min(out[i], p[i] - 0.5 - CLEARANCE);
                    out[i + 3] = Math.max(out[i + 3], p[i] + 0.5 + CLEARANCE);
                }
            }
        }
        return out[0] > out[3] ? null : out;
    }

    private static boolean loaded(ServerLevel level, AABB box) {
        for (int x = (int) Math.floor(box.minX) >> 4; x <= (int) Math.floor(box.maxX) >> 4; x++)
            for (int z = (int) Math.floor(box.minZ) >> 4; z <= (int) Math.floor(box.maxZ) >> 4; z++)
                if (!level.hasChunk(x, z)) return false;
        return true;
    }

    private static void refuse(MinecraftServer server, List<Long> assembly, String why) {
        // asked again only after it has left the portal
        MUST_LEAVE.addAll(assembly);
        KoperCore.LOGGER.warn("[Khysics] assembly {} stays on this side of its nether portal: {}", assembly, why);
        for (ServerPlayer player : new ArrayList<>(server.getPlayerList().getPlayers())) {
            boolean aboard = player.getVehicle() instanceof KontraSeat seat && assembly.contains(seat.kontraId())
                || KontraGlue.mind(player).deckId != 0L && assembly.contains(KontraGlue.mind(player).deckId);
            if (!aboard || server.getTickCount() - TOLD.getOrDefault(player.getUUID().getLeastSignificantBits(), -1000) < 60) continue;
            TOLD.put(player.getUUID().getLeastSignificantBits(), server.getTickCount());
            player.sendOverlayMessage(Component.literal(why));
        }
    }
}
