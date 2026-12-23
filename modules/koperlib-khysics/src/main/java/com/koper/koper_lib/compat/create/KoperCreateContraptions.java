package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.KoperPhysicsEvents;
import com.zurrtum.create.content.trains.entity.Carriage;
import com.zurrtum.create.content.trains.entity.TravellingPoint;
import com.zurrtum.create.content.contraptions.StructureTransform;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Map;

// Create owns the child animation. Koper owns the frame that animation happens inside.
public final class KoperCreateContraptions {
    private static final KoperCreateBodyRemaps BODY_REMAPS = new KoperCreateBodyRemaps();
    private static boolean initialized;

    private KoperCreateContraptions() {}

    public static java.util.UUID remapSession() { return BODY_REMAPS.session(); }

    // body id -> its bound Create children on the server. weak: a discarded child just drops out
    private static final java.util.Map<Long, java.util.Set<Entity>> CHILDREN = new java.util.concurrent.ConcurrentHashMap<>();

    private static void track(long body, Entity child) {
        if (child.level().isClientSide()) return;
        CHILDREN.computeIfAbsent(body, k -> java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()))).add(child);
    }

    private record PendingAttachment(ServerLevel level, long body,
            com.zurrtum.create.content.contraptions.ControlledContraptionEntity child,
            BlockPos controller, net.minecraft.world.level.block.Block controllerBlock) {}
    private static final Map<Entity, PendingAttachment> PENDING_ATTACHMENTS = new java.util.LinkedHashMap<>();

    public static boolean attachmentPending(Entity child) {
        return !child.level().isClientSide() && PENDING_ATTACHMENTS.containsKey(child);
    }

    private static void retryAttachments() {
        for (var pending : new ArrayList<>(PENDING_ATTACHMENTS.values())) tryAttach(pending, false);
    }

    private static void tryAttach(PendingAttachment pending, boolean firstAttempt) {
        var child = pending.child();
        var entry = KoperPhys.all().get(pending.body());
        if (child.isRemoved() || entry == null || child.level() != pending.level()
                || ((KoperCreateContraptionAccess) child).koperlib$parentBody() != pending.body()) {
            PENDING_ATTACHMENTS.remove(child);
            return;
        }
        var grid = entry.grid(pending.body());
        BlockPos local = grid.toLocal(pending.controller());
        var state = entry.blocks.get(local);
        if (state == null || state.getBlock() != pending.controllerBlock()) {
            PENDING_ATTACHMENTS.remove(child);
            return;
        }
        if (!(entry.blockEntities.get(local)
                instanceof com.zurrtum.create.content.contraptions.IControlContraption controller)) {
            if (firstAttempt) com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                "[KhysicsCreate] Waiting for controller {} to attach child {} on body {}",
                pending.controller(), child.getUUID(), pending.body());
            return;
        }
        try {
            KontraGridContext.run(grid, () -> controller.attach(child));
            if (!controller.isAttachedTo(child)) return;
            var access = (KoperCreateContraptionAccess) child;
            access.koperlib$syncControllerFrame(pending.controller(), access.koperlib$logicalAnchor());
            PENDING_ATTACHMENTS.remove(child);
        } catch (RuntimeException error) {
            if (firstAttempt) com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                "[KhysicsCreate] Controller {} could not attach child {} on body {}; retrying next tick",
                pending.controller(), child.getUUID(), pending.body(), error);
        }
    }

    // fold a body's Create children back into its grid, so whoever captures the body next sees their blocks
    private static void disassembleChildren(net.minecraft.server.MinecraftServer server, long body) {
        var entry = KoperPhys.all().get(body);
        if (entry == null) return;
        var grid = entry.grid(body);
        java.util.List<com.zurrtum.create.content.contraptions.AbstractContraptionEntity> found = new java.util.ArrayList<>();
        for (ServerLevel level : server.getAllLevels())
            for (Entity e : level.getAllEntities())
                if (e instanceof com.zurrtum.create.content.contraptions.AbstractContraptionEntity child
                        && e instanceof KoperCreateContraptionAccess a && a.koperlib$parentBody() == body && !e.isRemoved())
                    found.add(child);
        for (var child : found) KontraGridContext.run(grid, () -> {
            if (child.isRemoved()) return;
            var access = (KoperCreateContraptionAccess) child;
            BlockPos controller = access.koperlib$controllerPos();
            var blockEntity = controller == null ? null : entry.blockEntities.get(grid.toLocal(controller));
            if (blockEntity instanceof com.zurrtum.create.content.contraptions.bearing.MechanicalBearingBlockEntity bearing
                    && bearing.getMovedContraption() == child) {
                // Capturing only the child leaves Running=true in the bearing's saved tag.
                bearing.disassemble();
            } else child.disassemble();
        });
    }

    // physics moves bodies after entities ticked, so a child followed the pose from one tick ago:
    // half a block behind at walking speed, two blocks off while turning. re-follow right after the pose lands
    private static void followChildren(long body) {
        java.util.Set<Entity> set = CHILDREN.get(body);
        if (set == null) return;
        Entity[] children;
        synchronized (set) { children = set.toArray(new Entity[0]); }
        for (Entity child : children) {
            if (child.isRemoved() || !(child instanceof KoperCreateContraptionAccess access) || access.koperlib$parentBody() != body) {
                synchronized (set) { set.remove(child); }
                continue;
            }
            Vec3 world = follow(child);
            if (world != null && child.position().distanceToSqr(world) > 1.0e-12) child.setPos(world.x, world.y, world.z);
        }
        if (set.isEmpty()) CHILDREN.remove(body, set);
    }

    public static long restoredRemapRevision(java.util.UUID session, long revision) {
        return BODY_REMAPS.restoredRevision(session, revision);
    }

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        KoperPhysicsEvents.ON_RESTORE.add(KoperCreateContraptions::rememberRemap);
        KoperPhysicsEvents.ON_TICK.add((id, pos, rot, vel) -> { followChildren(id); flushPendingGlue(id); });
        KoperPhysicsEvents.ON_SETTLE.add(KoperCreateContraptions::disassembleChildren);
        KoperPhysicsEvents.ON_LIFT_FROM_WORLD.add(KoperCreateContraptions::takeWorldContraptions);
        KoperPhysicsEvents.ON_LIFT_FROM_WORLD.add(KoperCreateContraptions::takeWorldGlue);
        KoperPhysicsEvents.ON_RETURN_TO_WORLD.add(KoperCreateContraptions::returnGlueToWorld);
        KoperPhysicsEvents.ON_DETAILED_GRID_ATTACK.add(KoperCreateContraptions::removeBodyGlue);
        KoperPhysicsEvents.ON_TRANSFER.add(KoperCreateContraptions::transferBoundEntities);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> retryAttachments());
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            BODY_REMAPS.clear();
            PENDING_ATTACHMENTS.clear();
        });
    }

    private static void takeWorldContraptions(ServerLevel level, long body,
            com.koper.koper_lib.physics.KontraEntry entry) {
        if (entry.assembledFrom.isEmpty()) return;
        var destinations = new java.util.HashMap<BlockPos, BlockPos>();
        var grid = entry.grid(body);
        entry.assembledFrom.forEach((local, world) -> destinations.put(world, grid.toGrid(local)));
        for (Entity entity : level.getAllEntities()) {
            if (!(entity instanceof com.zurrtum.create.content.contraptions.ControlledContraptionEntity child)
                    || child.isRemoved() || !(entity instanceof KoperCreateContraptionAccess access)
                    || access.koperlib$parentBody() >= 0) continue;
            BlockPos oldController = access.koperlib$controllerPos();
            BlockPos destination = destinations.get(oldController);
            if (destination == null) continue;
            Vec3 logical = KoperPhys.worldPointToBoundGridExact(grid, child.getX(), child.getY(), child.getZ());
            if (logical == null) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KhysicsCreate] Cannot carry active contraption {} onto body {}: its anchor {} could not be transformed",
                    child.getUUID(), body, child.position());
                continue;
            }
            // Its blocks are in the live entity, so relocating only the controller loses the load.
            access.koperlib$remapController(oldController, destination);
            access.koperlib$parentBody(body);
            access.koperlib$logicalAnchor(logical);
            access.koperlib$remapRevision(BODY_REMAPS.revision());
            track(body, child);
            // Bind before attachment so a transient controller failure cannot orphan the live load.
            var controllerState = entry.blocks.get(grid.toLocal(destination));
            var pending = new PendingAttachment(level, body, child, destination,
                controllerState == null ? null : controllerState.getBlock());
            PENDING_ATTACHMENTS.put(child, pending);
            tryAttach(pending, true);
        }
    }

    public static Vec3 mapSetPos(Entity entity, double x, double y, double z) {
        if (!(entity instanceof KoperCreateContraptionAccess access)) return new Vec3(x, y, z);
        if (entity.level() instanceof ServerLevel level) {
            resolveRemap(access);
            return mapServer(entity, access, level, x, y, z);
        }
        if (entity.level().isClientSide()
                && FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT)
            return KoperCreateContraptionsClient.mapSetPos(entity, access, x, y, z);
        return new Vec3(x, y, z);
    }

    /**
     * World-space offset the renderer adds so a child sits where the body is drawn this frame
     * instead of where vanilla's per-tick lerp puts it. Zero off the client or without a parent.
     */
    public static Vec3 renderCorrection(Entity entity, float partialTick, long nowNs) {
        if (!(entity instanceof KoperCreateContraptionAccess access) || !entity.level().isClientSide()
                || FabricLoader.getInstance().getEnvironmentType() != EnvType.CLIENT) return Vec3.ZERO;
        return KoperCreateContraptionsClient.renderCorrection(access, entity, partialTick, nowNs);
    }

    /**
     * Create compares a child's entity position with its controller's block position (rope length,
     * elevator floors, render bounds). On a body the controller sits at its grid address and the
     * entity in the world, so those sites get the child's grid-space anchor instead.
     */
    public static double frameY(Entity entity, double worldY) {
        Vec3 anchor = entity instanceof KoperCreateContraptionAccess access && access.koperlib$parentBody() >= 0
            ? access.koperlib$logicalAnchor() : null;
        return anchor != null ? anchor.y : worldY;
    }

    public static Vec3 framePosition(Entity entity, Vec3 world) {
        Vec3 anchor = entity instanceof KoperCreateContraptionAccess access && access.koperlib$parentBody() >= 0
            ? access.koperlib$logicalAnchor() : null;
        return anchor != null ? anchor : world;
    }

    public static boolean inParentFrame(Entity entity) {
        return entity instanceof KoperCreateContraptionAccess access && access.koperlib$parentBody() >= 0
            && access.koperlib$logicalAnchor() != null;
    }

    public static boolean applyControllerFrame(Entity entity, BlockPos controller, Vec3 anchor) {
        return entity instanceof KoperCreateContraptionAccess access && entity.level().isClientSide()
            && FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT
            && KoperCreateContraptionsClient.applyControllerFrame(access, controller, anchor);
    }

    public static void bindController(Entity entity, BlockPos controller) {
        if (!(entity instanceof KoperCreateContraptionAccess access)) return;
        if (entity.level() instanceof ServerLevel level) {
            resolveRemap(access);
            KontraGrid grid = KoperPhys.gridAtLogical(level, controller);
            if (grid != null) bindFromCurrentWorld(entity, access, grid);
            return;
        }
        if (entity.level().isClientSide()
                && FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT)
            KoperCreateContraptionsClient.bindController(entity, access, controller);
    }

    public static void bindTrain(Entity entity, Carriage carriage) {
        if (!(entity instanceof KoperCreateContraptionAccess access) || carriage == null) return;
        // belongs to the body it pulls along, whatever the track under it belongs to
        if (!Float.isNaN(access.koperlib$railRiderYaw())) return;
        // partly on a body, partly off it: the anchors are world positions now, and the entity with them.
        // it binds again the tick it is fully on the body, and stays free when it is fully off
        if (KoperCreateTrains.crossing(carriage.train)) {
            unbind(access);
            return;
        }
        if (entity.level() instanceof ServerLevel level) {
            resolveRemap(access);
            KontraGrid grid = trainGrid(level, carriage);
            if (grid != null) bindFromTrack(entity, access, grid);
            else unbind(access);
            return;
        }
        if (entity.level().isClientSide()
                && FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT) {
            boolean anyGrid = false;
            for (BlockPos probe : trainProbes(entity, carriage)) anyGrid |= KontraGrid.inGridRegion(probe);
            if (!anyGrid) { unbind(access); return; }
            for (BlockPos probe : trainProbes(entity, carriage)) {
                if (KoperCreateContraptionsClient.bindTrack(entity, access, probe)) return;
            }
        }
    }

    static void bindRailBody(com.zurrtum.create.content.trains.entity.CarriageContraptionEntity entity,
            long body, BlockPos origin) {
        var access = (KoperCreateContraptionAccess) entity;
        Vec3 anchor = Vec3.atBottomCenterOf(origin);
        if (access.koperlib$parentBody() == body && anchor.equals(access.koperlib$logicalAnchor())) return;
        access.koperlib$parentBody(body);
        access.koperlib$remapRevision(BODY_REMAPS.revision());
        access.koperlib$logicalAnchor(anchor);
        float yaw = access.koperlib$railRiderYaw();
        if (Float.isNaN(yaw)) access.koperlib$railRiderYaw(yaw = entity.yaw);
        entity.yaw = entity.prevYaw = yaw;
        entity.pitch = entity.prevPitch = 0;
        Vec3 world = follow(entity);
        if (world != null) entity.setPos(world.x, world.y, world.z);
    }

    public static Vec3 follow(Entity entity) {
        if (!(entity instanceof KoperCreateContraptionAccess access)
                || access.koperlib$logicalAnchor() == null) return null;
        if (entity.level() instanceof ServerLevel) {
            resolveRemap(access);
            var entry = KoperPhys.all().get(access.koperlib$parentBody());
            if (entry == null) return null;
            KontraGrid grid = entry.grid(access.koperlib$parentBody());
            Vec3 logical = access.koperlib$logicalAnchor();
            float[] world = KoperPhys.boundGridPointToWorld(grid, logical.x, logical.y, logical.z);
            return world != null ? new Vec3(world[0], world[1], world[2]) : null;
        }
        if (entity.level().isClientSide()
                && FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT)
            return KoperCreateContraptionsClient.follow(access);
        return null;
    }

    public static Vec3 rotateToWorld(Entity entity, Vec3 vector) {
        float[] rotation = parentRotation(entity);
        if (rotation == null) return vector;
        float[] world = KoperPhys.localToWorld((float)vector.x, (float)vector.y, (float)vector.z,
            new float[]{0f, 0f, 0f}, rotation);
        return new Vec3(world[0], world[1], world[2]);
    }

    public static Vec3 rotateToLocal(Entity entity, Vec3 vector) {
        float[] q = parentRotation(entity);
        if (q == null) return vector;
        float iqx=-q[0], iqy=-q[1], iqz=-q[2];
        float x=(float)vector.x, y=(float)vector.y, z=(float)vector.z;
        float tx=2*(iqy*z-iqz*y), ty=2*(iqz*x-iqx*z), tz=2*(iqx*y-iqy*x);
        return new Vec3(x+q[3]*tx+iqy*tz-iqz*ty,
            y+q[3]*ty+iqz*tx-iqx*tz, z+q[3]*tz+iqx*ty-iqy*tx);
    }

    public static float[] parentRotation(Entity entity) {
        if (!(entity instanceof KoperCreateContraptionAccess access)
                || access.koperlib$parentBody() < 0) return null;
        if (entity.level() instanceof ServerLevel) {
            resolveRemap(access);
            return KoperPhys.cachedRot(access.koperlib$parentBody());
        }
        if (entity.level().isClientSide()
                && FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT)
            return KoperCreateContraptionsClient.parentRotation(access);
        return null;
    }

    public static Vec3 logicalPointToWorld(Entity entity, Vec3 logical) {
        if (!(entity instanceof KoperCreateContraptionAccess access)
                || logical == null || access.koperlib$parentBody() < 0) return logical;
        if (entity.level() instanceof ServerLevel) {
            resolveRemap(access);
            var entry = KoperPhys.all().get(access.koperlib$parentBody());
            if (entry == null) return logical;
            float[] world = KoperPhys.boundGridPointToWorld(
                entry.grid(access.koperlib$parentBody()), logical.x, logical.y, logical.z);
            return world == null ? logical : new Vec3(world[0], world[1], world[2]);
        }
        if (entity.level().isClientSide()
                && FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT)
            return KoperCreateContraptionsClient.logicalPointToWorld(access, logical);
        return logical;
    }

    public static void inParentGrid(Entity entity, Runnable action) {
        if (!(entity instanceof KoperCreateContraptionAccess access)
                || !(entity.level() instanceof ServerLevel)) {
            action.run();
            return;
        }
        resolveRemap(access);
        var entry = KoperPhys.all().get(access.koperlib$parentBody());
        if (entry == null) {
            action.run();
            return;
        }
        KontraGridContext.run(entry.grid(access.koperlib$parentBody()), action);
    }

    // ── super glue on bodies ────────────────────────────────────────────────────
    // Create glues blocks with an entity box at world positions; a body's blocks live at grid
    // addresses and move, so a glue entity there was never found by assembly and would be left behind
    // by the body anyway. Glue that touches a body is kept as body-local boxes in the blocks' local
    // data instead (saved and moved with the body); isGlued answers from those for grid positions.
    private static final String GLUE = "KoperGlue";
    private static final ThreadLocal<Boolean> RETURNING_GLUE = ThreadLocal.withInitial(() -> false);

    /** True when the glue entity was absorbed into a body and must not spawn in the world. */
    public static boolean absorbGlue(ServerLevel level, com.zurrtum.create.content.contraptions.glue.SuperGlueEntity glue) {
        if (RETURNING_GLUE.get()) return false;
        net.minecraft.world.phys.AABB box = glue.getBoundingBox();
        com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "glue entity spawning, box " + box);
        BlockPos min = BlockPos.containing(box.minX + .5, box.minY + .5, box.minZ + .5);
        BlockPos max = BlockPos.containing(box.maxX - .5, box.maxY - .5, box.maxZ - .5);
        long body = -1;
        BlockPos lo = null, hi = null;
        if (KontraGrid.inGridRegion(min)) {
            // glue Create recreates while disassembling inside a grid comes in grid coordinates
            KontraGrid grid = KoperPhys.gridAtLogical(level, min);
            if (grid == null) return false;
            body = grid.kontraId();
            lo = grid.toLocal(min);
            hi = grid.toLocal(max);
        } else {
            long volume = (long) (max.getX() - min.getX() + 1) * (max.getY() - min.getY() + 1) * (max.getZ() - min.getZ() + 1);
            if (volume <= 0 || volume > 32768) return false;
            for (BlockPos p : BlockPos.betweenClosed(min, max)) {
                // exact pose mapping, not the physical index: that answers the NEAREST cell, so an empty cell
                // inside the glue box came back as a neighbouring block and the box grew the wrong way.
                // it also lags a fresh or just-moved body by a poll
                var cell = cellByPose(level, p);
                if (cell == null || (body >= 0 && cell.kontraId() != body)) continue;
                body = cell.kontraId();
                BlockPos l = cell.local();
                lo = lo == null ? l.immutable() : BlockPos.min(lo, l);
                hi = hi == null ? l.immutable() : BlockPos.max(hi, l);
            }
            if (body < 0) return false;
        }
        var entry = KoperPhys.all().get(body);
        if (entry == null) return false;
        BlockPos a = BlockPos.min(lo, hi), b = BlockPos.max(lo, hi);
        int[] packed = {a.getX(), a.getY(), a.getZ(), b.getX(), b.getY(), b.getZ()};
        // a disassembling contraption recreates its glue before its blocks are back in the grid; keep
        // the box and store it once a block inside it exists (next physics polls of that body)
        boolean now = storeGlue(level, body, packed);
        if (com.koper.koper_lib.physics.KontraCompatTrace.on)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KhysicsCreate] glue {} -> body {} local box {} stored now={}",
                box, body, java.util.Arrays.toString(packed), now);
        long absorbedBy = body;
        com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "absorb " + box + " -> body " + absorbedBy + " local box "
            + java.util.Arrays.toString(packed) + " stored now=" + now);
        if (!now) PENDING_GLUE.add(new PendingGlue(level, body, packed, 40));
        return true;
    }

    private record PendingGlue(ServerLevel level, long body, int[] box, int ticksLeft) {}
    private static final java.util.List<PendingGlue> PENDING_GLUE = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static void flushPendingGlue(long body) {
        if (PENDING_GLUE.isEmpty()) return;
        for (PendingGlue p : PENDING_GLUE) {
            if (p.body() != body) continue;
            PENDING_GLUE.remove(p);
            if (!storeGlue(p.level(), p.body(), p.box()) && p.ticksLeft() > 0 && KoperPhys.all().containsKey(body))
                PENDING_GLUE.add(new PendingGlue(p.level(), p.body(), p.box(), p.ticksLeft() - 1));
        }
    }

    /** True when at least one block inside the box carries it now. */
    private static boolean storeGlue(ServerLevel level, long body, int[] packed) {
        var entry = KoperPhys.all().get(body);
        if (entry == null) return false;
        BlockPos a = new BlockPos(packed[0], packed[1], packed[2]), b = new BlockPos(packed[3], packed[4], packed[5]);
        boolean stored = false;
        for (BlockPos local : BlockPos.betweenClosed(a, b)) {
            if (!entry.blocks.containsKey(local)) continue;
            var tag = entry.localData.computeIfAbsent(local.immutable(), k -> new net.minecraft.nbt.CompoundTag());
            var list = tag.getListOrEmpty(GLUE);
            boolean known = false;
            for (int i = 0; i < list.size(); i++)
                if (java.util.Arrays.equals(list.getIntArray(i).orElse(new int[0]), packed)) { known = true; break; }
            stored = true;
            if (known) continue;
            var copy = list.copy();
            copy.add(new net.minecraft.nbt.IntArrayTag(packed));
            tag.put(GLUE, copy);
            KoperPhys.localDataChanged(level, body, local.immutable());
        }
        return stored;
    }

    private static KoperPhys.CellRef cellByPose(ServerLevel level, BlockPos world) {
        String key = KoperPhys.levelKey(level);
        for (var e : KoperPhys.all().entrySet()) {
            var entry = e.getValue();
            if (entry == null || !key.equals(entry.levelKey())) continue;
            KontraGrid grid = entry.grid(e.getKey());
            Vec3 g = KoperPhys.worldPointToBoundGridExact(grid, world.getX() + .5, world.getY() + .5, world.getZ() + .5);
            if (g == null) continue;
            BlockPos local = grid.toLocal(BlockPos.containing(g));
            if (entry.blocks.containsKey(local)) return new KoperPhys.CellRef(e.getKey(), local);
        }
        return null;
    }

    /** null = not a body position, let Create look for glue entities as usual. */
    public static Boolean bodyGlued(net.minecraft.world.level.LevelAccessor accessor, BlockPos pos, net.minecraft.core.Direction dir,
                                    java.util.Set<com.zurrtum.create.content.contraptions.glue.SuperGlueEntity> found) {
        if (!(accessor instanceof ServerLevel level) || !KontraGrid.inGridRegion(pos)) return null;
        KontraGrid grid = KoperPhys.gridAtLogical(level, pos);
        if (grid == null) return null;
        var entry = KoperPhys.all().get(grid.kontraId());
        if (entry == null) return null;
        BlockPos local = grid.toLocal(pos), next = local.relative(dir);
        var tag = entry.localData.get(local);
        if (com.koper.koper_lib.physics.KontraCompatTrace.on)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KhysicsCreate] isGlued local {} dir {} glue {}", local, dir,
                tag == null ? "none" : tag.getListOrEmpty(GLUE));
        com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "isGlued body " + grid.kontraId() + " local " + local.toShortString()
            + " " + dir + " cell glue " + (tag == null ? "none" : tag.getListOrEmpty(GLUE)));
        if (tag == null) return false;
        var list = tag.getListOrEmpty(GLUE);
        for (int i = 0; i < list.size(); i++) {
            int[] g = list.getIntArray(i).orElse(null);
            if (g == null || g.length != 6) continue;
            if (inside(g, local) && inside(g, next)) {
                // hand Create a stand-in glue entity in grid space: it records the box in the
                // contraption and recreates real glue on disassembly, which absorbGlue takes back
                if (found != null) found.add(new com.zurrtum.create.content.contraptions.glue.SuperGlueEntity(level,
                    com.zurrtum.create.content.contraptions.glue.SuperGlueEntity.span(
                        grid.toGrid(new BlockPos(g[0], g[1], g[2])), grid.toGrid(new BlockPos(g[3], g[4], g[5])))));
                return true;
            }
        }
        return false;
    }

    /** Every distinct glue box (body-local, min xyz then max xyz) found in a body's local data. */
    public static java.util.List<int[]> glueBoxes(java.util.Map<BlockPos, net.minecraft.nbt.CompoundTag> localData) {
        var boxes = new java.util.ArrayList<int[]>();
        for (var tag : localData.values()) {
            if (tag == null) continue;
            var list = tag.getListOrEmpty(GLUE);
            next:
            for (int i = 0; i < list.size(); i++) {
                int[] g = list.getIntArray(i).orElse(null);
                if (g == null || g.length != 6) continue;
                for (int[] known : boxes) if (java.util.Arrays.equals(known, g)) continue next;
                boxes.add(g);
            }
        }
        return boxes;
    }

    // blocks glued in the world and then lifted into a body (a vehicle assembled, a lift picking a
    // build up): the glue entity stayed at the build site, glued whatever was placed there next, and
    // the body had none. the body takes the part of each box that it lifted
    private static void takeWorldGlue(ServerLevel level, long body, com.koper.koper_lib.physics.KontraEntry entry) {
        var captured = takeWorldGlue(level, java.util.List.of(entry.assembledFrom)).getFirst();
        for (int[] box : glueBoxes(captured)) storeGlue(level, body, box);
    }

    /** Capture current world glue after a snapshot's cells were removed, before spawning its bodies. */
    public static java.util.List<java.util.Map<BlockPos, net.minecraft.nbt.CompoundTag>> takeWorldGlue(
            ServerLevel level, java.util.List<java.util.Map<BlockPos, BlockPos>> liftedBodies) {
        var captured = new java.util.ArrayList<java.util.Map<BlockPos, net.minecraft.nbt.CompoundTag>>();
        net.minecraft.world.phys.AABB bounds = null;
        for (var cells : liftedBodies) {
            captured.add(new java.util.HashMap<>());
            for (BlockPos world : cells.values()) {
                var cell = new net.minecraft.world.phys.AABB(world);
                bounds = bounds == null ? cell : bounds.minmax(cell);
            }
        }
        if (bounds == null) return captured;
        for (var glue : level.getEntitiesOfClass(com.zurrtum.create.content.contraptions.glue.SuperGlueEntity.class, bounds)) {
            boolean taken = false;
            for (int body = 0; body < liftedBodies.size(); body++) {
                var cells = liftedBodies.get(body);
                BlockPos lo = null, hi = null;
                for (var cell : cells.entrySet()) {
                    if (!glue.contains(cell.getValue())) continue;
                    lo = lo == null ? cell.getKey() : BlockPos.min(lo, cell.getKey());
                    hi = hi == null ? cell.getKey() : BlockPos.max(hi, cell.getKey());
                }
                if (lo == null) continue;
                taken = true;
                if (lo.equals(hi)) continue;
                int[] packed = {lo.getX(), lo.getY(), lo.getZ(), hi.getX(), hi.getY(), hi.getZ()};
                for (BlockPos local : cells.keySet()) {
                    if (!inside(packed, local)) continue;
                    var tag = captured.get(body).computeIfAbsent(local, ignored -> new net.minecraft.nbt.CompoundTag());
                    var boxes = tag.getListOrEmpty(GLUE).copy();
                    boxes.add(new net.minecraft.nbt.IntArrayTag(packed));
                    tag.put(GLUE, boxes);
                }
            }
            if (!taken) continue;
            // Inspect all bodies before retiring a shared world box.
            var box = glue.getBoundingBox();
            int left = 0;
            for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(box.minX + .5, box.minY + .5, box.minZ + .5),
                    BlockPos.containing(box.maxX - .5, box.maxY - .5, box.maxZ - .5)))
                if (!KoperPhys.realBlockState(level, p).isAir() && ++left > 1) break;
            if (left <= 1) glue.discard();
        }
        return captured;
    }

    // the other way: a body set down as plain blocks gives its glue back as Create glue entities
    private static void returnGlueToWorld(ServerLevel level, long body, com.koper.koper_lib.physics.KontraEntry entry,
                                          java.util.Map<BlockPos, BlockPos> placed) {
        returnGlueToWorld(level, entry.localData, placed);
    }

    /** Restore snapshot glue using the exact destination cells, including rotated lift placement. */
    public static void returnGlueToWorld(ServerLevel level, java.util.Map<BlockPos, net.minecraft.nbt.CompoundTag> localData,
                                          java.util.Map<BlockPos, BlockPos> placed) {
        for (int[] g : glueBoxes(localData)) {
            BlockPos lo = null, hi = null;
            for (var cell : placed.entrySet()) {
                if (!inside(g, cell.getKey())) continue;
                lo = lo == null ? cell.getValue() : BlockPos.min(lo, cell.getValue());
                hi = hi == null ? cell.getValue() : BlockPos.max(hi, cell.getValue());
            }
            if (lo == null || lo.equals(hi)) continue;
            BlockPos from = lo, to = hi;
            com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "set-down returns glue to world "
                + from.toShortString() + " .. " + to.toShortString());
            // Lift placement runs before its old body is retired; this glue belongs to the placed cells.
            boolean returning = RETURNING_GLUE.get();
            RETURNING_GLUE.set(true);
            try {
                level.addFreshEntity(new com.zurrtum.create.content.contraptions.glue.SuperGlueEntity(level,
                    com.zurrtum.create.content.contraptions.glue.SuperGlueEntity.span(lo, hi)));
            } finally {
                RETURNING_GLUE.set(returning);
            }
        }
    }

    // punching a glued body block with glue in hand takes the glue off, like Create does in the
    // world. there is no glue entity on a body to aim at, so the block stands in for it
    private static boolean removeBodyGlue(net.minecraft.server.level.ServerPlayer player, KoperPhysicsEvents.GridHit hit) {
        if (!(player.getMainHandItem().getItem() instanceof com.zurrtum.create.content.contraptions.glue.SuperGlueItem)) return false;
        var entry = hit.entry();
        var mine = entry.localData.get(hit.local());
        var boxes = new java.util.ArrayList<int[]>();
        if (mine != null) {
            var list = mine.getListOrEmpty(GLUE);
            for (int i = 0; i < list.size(); i++) {
                int[] g = list.getIntArray(i).orElse(null);
                if (g != null && g.length == 6) boxes.add(g);
            }
        }
        // glue in hand never breaks a body block, glued or not: a miss must not cost a block
        if (boxes.isEmpty() || !player.mayBuild()) return true;
        ServerLevel level = (ServerLevel) player.level();
        var changed = new java.util.ArrayList<BlockPos>();
        for (var cell : entry.localData.entrySet()) {
            var tag = cell.getValue();
            if (tag == null) continue;
            var list = tag.getListOrEmpty(GLUE);
            if (list.isEmpty()) continue;
            var kept = new net.minecraft.nbt.ListTag();
            for (int i = 0; i < list.size(); i++) {
                int[] g = list.getIntArray(i).orElse(null);
                boolean drop = false;
                if (g != null) for (int[] box : boxes) if (java.util.Arrays.equals(box, g)) { drop = true; break; }
                if (!drop && g != null) kept.add(new net.minecraft.nbt.IntArrayTag(g));
            }
            if (kept.size() == list.size()) continue;
            if (kept.isEmpty()) tag.remove(GLUE); else tag.put(GLUE, kept);
            com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "punch removes glue from body " + hit.kontraId() + " cell " + cell.getKey().toShortString());
            changed.add(cell.getKey());
        }
        KoperPhys.localDataChanged(level, hit.kontraId(), changed);
        var at = BlockPos.containing(hit.worldPoint());
        com.zurrtum.create.AllSoundEvents.SLIME_ADDED.play(level, null, at, 0.5F, 0.5F);
        return true;
    }

    private static boolean inside(int[] g, BlockPos p) {
        return p.getX() >= g[0] && p.getY() >= g[1] && p.getZ() >= g[2] && p.getX() <= g[3] && p.getY() <= g[4] && p.getZ() <= g[5];
    }

    private static final java.util.Map<Entity, Integer> ORPHAN_TICKS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final int ORPHAN_GRACE_TICKS = 40;

    /**
     * True once a server child has had no body to belong to for two seconds (no remap either). Create
     * only discards a child whose controller chunk is loaded and gone; a grid address never has a
     * chunk, so a child whose body was destroyed or carried off hung there forever as an unbreakable
     * floating block. The grace covers restores and transfers, which remap within a tick or two.
     */
    public static boolean orphaned(Entity entity) {
        if (!(entity instanceof KoperCreateContraptionAccess access) || access.koperlib$parentBody() < 0
                || !(entity.level() instanceof ServerLevel)) return false;
        if (hasLiveParent(entity)) { ORPHAN_TICKS.remove(entity); return false; }
        int ticks = ORPHAN_TICKS.merge(entity, 1, Integer::sum);
        return ticks > ORPHAN_GRACE_TICKS;
    }

    public static boolean hasLiveParent(Entity entity) {
        if (!(entity instanceof KoperCreateContraptionAccess access)
                || !(entity.level() instanceof ServerLevel)) return false;
        resolveRemap(access);
        return KoperPhys.all().containsKey(access.koperlib$parentBody());
    }

    public static StructureTransform localizeTransform(Entity entity, StructureTransform transform) {
        if (!(entity instanceof KoperCreateContraptionAccess access)
                || access.koperlib$logicalAnchor() == null || !hasLiveParent(entity)) return transform;
        Vec3 anchor = access.koperlib$logicalAnchor();
        transform.offset = BlockPos.containing(anchor.add(0.5, 0.5, 0.5));
        return transform;
    }

    private static Vec3 mapServer(Entity entity, KoperCreateContraptionAccess access,
            ServerLevel level, double x, double y, double z) {
        KontraGrid grid = KontraGridContext.active();
        if (grid == null && access.koperlib$parentBody() >= 0) {
            var entry = KoperPhys.all().get(access.koperlib$parentBody());
            if (entry != null) grid = entry.grid(access.koperlib$parentBody());
        }
        if (grid == null) grid = KoperPhys.gridAtLogical(level, BlockPos.containing(x, y, z));
        if (grid == null) return new Vec3(x, y, z);
        if (!looksLogical(grid, x, y, z)) {
            // same trap as the client: a world position from last tick's pose read back against this
            // tick's pose walks the anchor. once bound, only grid-space positions move the child
            if (access.koperlib$parentBody() == grid.kontraId() && access.koperlib$logicalAnchor() != null) {
                track(access.koperlib$parentBody(), entity);
                Vec3 logical = access.koperlib$logicalAnchor();
                float[] world = KoperPhys.boundGridPointToWorld(grid, logical.x, logical.y, logical.z);
                return world != null ? new Vec3(world[0], world[1], world[2]) : new Vec3(x, y, z);
            }
            if (access.koperlib$parentBody() == grid.kontraId()) {
                Vec3 logical = KoperPhys.worldPointToBoundGridExact(grid, x, y, z);
                if (logical != null)
                    access.koperlib$logicalAnchor(logical);
            }
            return new Vec3(x, y, z);
        }

        access.koperlib$parentBody(grid.kontraId());
        track(grid.kontraId(), entity);
        access.koperlib$remapRevision(BODY_REMAPS.revision());
        access.koperlib$logicalAnchor(new Vec3(x, y, z));
        float[] world = KoperPhys.boundGridPointToWorld(grid, x, y, z);
        return world != null ? new Vec3(world[0], world[1], world[2]) : new Vec3(x, y, z);
    }

    private static void bindFromCurrentWorld(Entity entity, KoperCreateContraptionAccess access,
            KontraGrid grid) {
        if (access.koperlib$parentBody() == grid.kontraId()
                && access.koperlib$logicalAnchor() != null) return;
        Vec3 logical = KoperPhys.worldPointToBoundGridExact(grid,
            entity.getX(), entity.getY(), entity.getZ());
        access.koperlib$parentBody(grid.kontraId());
        access.koperlib$remapRevision(BODY_REMAPS.revision());
        if (logical != null)
            access.koperlib$logicalAnchor(logical);
    }

    private static void unbind(KoperCreateContraptionAccess access) {
        access.koperlib$parentBody(-1);
        access.koperlib$logicalAnchor(null);
    }

    private static void bindFromTrack(Entity entity, KoperCreateContraptionAccess access,
            KontraGrid grid) {
        if (access.koperlib$parentBody() == grid.kontraId()
                && access.koperlib$logicalAnchor() != null) return;
        Vec3 current = entity.position();
        access.koperlib$parentBody(grid.kontraId());
        access.koperlib$remapRevision(BODY_REMAPS.revision());
        if (looksLogical(grid, current.x, current.y, current.z)) {
            access.koperlib$logicalAnchor(current);
        } else {
            Vec3 logical = KoperPhys.worldPointToBoundGridExact(
                grid, current.x, current.y, current.z);
            if (logical != null)
                access.koperlib$logicalAnchor(logical);
        }
    }

    private static KontraGrid trainGrid(ServerLevel level, Carriage carriage) {
        for (BlockPos probe : trainProbes(level, carriage)) {
            KontraGrid grid = KoperPhys.gridAtLogical(level, probe);
            if (grid != null) return grid;
        }
        return null;
    }

    private static Iterable<BlockPos> trainProbes(Entity entity, Carriage carriage) {
        return trainProbes(entity.level(), carriage);
    }

    private static Iterable<BlockPos> trainProbes(net.minecraft.world.level.Level level,
            Carriage carriage) {
        ArrayList<BlockPos> probes = new ArrayList<>(8);
        addTrainProbes(probes, carriage.getLeadingPoint(), level);
        addTrainProbes(probes, carriage.getTrailingPoint(), level);
        return probes;
    }

    private static void addTrainProbes(ArrayList<BlockPos> probes, TravellingPoint point,
            net.minecraft.world.level.Level level) {
        if (point == null) return;
        if (point.node1 != null && point.node1.getLocation().getDimension() == level.dimension())
            probes.add(BlockPos.containing(point.node1.getLocation().getLocation()));
        if (point.node2 != null && point.node2.getLocation().getDimension() == level.dimension())
            probes.add(BlockPos.containing(point.node2.getLocation().getLocation()));
    }

    private static void rememberRemap(long oldBody, long newBody) {
        BODY_REMAPS.remember(oldBody, newBody);
    }

    private static void transferBoundEntities(Map<Long, Long> bodies,
            ServerLevel source, ServerLevel target) {
        bodies.forEach(KoperCreateContraptions::rememberRemap);
        ArrayList<Entity> entities = new ArrayList<>();
        for (Entity entity : source.getAllEntities()) entities.add(entity);
        for (Entity entity : entities) {
            if (!(entity instanceof KoperCreateContraptionAccess access)) continue;
            Long newBody = bodies.get(access.koperlib$parentBody());
            if (newBody == null) continue;
            remapAccess(access, access.koperlib$parentBody(), newBody);
            Vec3 destination = follow(entity);
            if (destination == null) continue;
            if (source == target) {
                entity.setPos(destination);
                continue;
            }
            entity.teleport(new TeleportTransition(target, destination,
                entity.getDeltaMovement(), entity.getYRot(), entity.getXRot(),
                TeleportTransition.DO_NOTHING));
        }
    }

    private static void resolveRemap(KoperCreateContraptionAccess access) {
        long previous = access.koperlib$parentBody();
        var binding = BODY_REMAPS.resolve(previous, access.koperlib$remapRevision());
        if (binding.body() != previous) remapAccess(access, previous, binding.body());
        access.koperlib$remapRevision(binding.revision());
    }

    private static void remapAccess(KoperCreateContraptionAccess access, long oldBody, long newBody) {
        Vec3 anchor = access.koperlib$logicalAnchor();
        BlockPos oldGrid = gridAnchor(oldBody);
        BlockPos newGrid = gridAnchor(newBody);
        access.koperlib$remapController(oldGrid, newGrid);
        if (anchor != null) {
            access.koperlib$logicalAnchor(anchor.add(
                newGrid.getX() - oldGrid.getX(),
                newGrid.getY() - oldGrid.getY(),
                newGrid.getZ() - oldGrid.getZ()));
        }
        access.koperlib$parentBody(newBody);
        access.koperlib$remapRevision(BODY_REMAPS.revision());
        if (access.koperlib$controllerPos() != null && access.koperlib$logicalAnchor() != null)
            access.koperlib$syncControllerFrame(access.koperlib$controllerPos(), access.koperlib$logicalAnchor());
    }

    private static BlockPos gridAnchor(long body) {
        long slot = Math.floorMod(body, 1_600_000_000L);
        int sx = (int)(slot % 40_000L);
        int sz = (int)(slot / 40_000L);
        return new BlockPos(-20_000_000 + sx * 1000, 0, -20_000_000 + sz * 1000);
    }

    private static boolean looksLogical(KontraGrid grid, double x, double y, double z) {
        BlockPos anchor = grid.anchor();
        return Math.abs(x - anchor.getX()) < 500
            && Math.abs(y - anchor.getY()) < 2048
            && Math.abs(z - anchor.getZ()) < 500;
    }
}
