package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperCommands;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.Collection;
import java.util.List;

/**
 * The /koperlib physics commands that ship with Khysics: make, list, destroy, tp, pause and the
 * joint and seat testers. Koperstuff adds its own branches (giants, scenes) to the same tree.
 */
public final class KhysicsCommands {
    private KhysicsCommands() {}

    public static void install() {
        KoperCommands.register("physics", root -> root.then(Commands.literal("physics")
            .then(Commands.literal("make")
                .executes(ctx -> executePhysicsMake(ctx.getSource()))
                // wand-free variant: two corners straight from the command line, so scripts
                // and anything driving the game remotely can build one without clicking
                .then(Commands.argument("from", net.minecraft.commands.arguments.coordinates.BlockPosArgument.blockPos())
                    .then(Commands.argument("to", net.minecraft.commands.arguments.coordinates.BlockPosArgument.blockPos())
                        .executes(ctx -> executePhysicsMakeAt(ctx.getSource(),
                            net.minecraft.commands.arguments.coordinates.BlockPosArgument.getLoadedBlockPos(ctx, "from"),
                            net.minecraft.commands.arguments.coordinates.BlockPosArgument.getLoadedBlockPos(ctx, "to"))))))
            .then(Commands.literal("pos1")
                .then(Commands.argument("pos", net.minecraft.commands.arguments.coordinates.BlockPosArgument.blockPos())
                    .executes(ctx -> executePhysicsSetPos(ctx.getSource(), 0,
                        net.minecraft.commands.arguments.coordinates.BlockPosArgument.getLoadedBlockPos(ctx, "pos")))))
            .then(Commands.literal("pos2")
                .then(Commands.argument("pos", net.minecraft.commands.arguments.coordinates.BlockPosArgument.blockPos())
                    .executes(ctx -> executePhysicsSetPos(ctx.getSource(), 1,
                        net.minecraft.commands.arguments.coordinates.BlockPosArgument.getLoadedBlockPos(ctx, "pos")))))
            .then(Commands.literal("list")
                .executes(ctx -> executePhysicsList(ctx.getSource())))
            .then(Commands.literal("props")
                .executes(ctx -> executePhysicsProps(ctx.getSource())))
            .then(Commands.literal("joints")
                .executes(ctx -> executePhysicsJoints(ctx.getSource())))
            .then(idCmd("destroy", KhysicsCommands::executePhysicsDestroy))
            .then(idCmd("tp", KhysicsCommands::executePhysicsTp))
            .then(idCmd("selfright", KhysicsCommands::executePhysicsSelfRight))
            .then(Commands.literal("ragdoll")
                .then(Commands.argument("targets", net.minecraft.commands.arguments.EntityArgument.entities())
                    .executes(ctx -> executePhysicsRagdoll(ctx.getSource(),
                        net.minecraft.commands.arguments.EntityArgument.getEntities(ctx, "targets"), 12f))
                    .then(Commands.argument("speed", FloatArgumentType.floatArg(0f, 200f))
                        .executes(ctx -> executePhysicsRagdoll(ctx.getSource(),
                            net.minecraft.commands.arguments.EntityArgument.getEntities(ctx, "targets"),
                            FloatArgumentType.getFloat(ctx, "speed"))))))
            .then(Commands.literal("aero")
                .then(Commands.literal("default")
                    .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests((ctx, builder) -> { builder.suggest("low"); builder.suggest("correct"); builder.suggest("extreme"); return builder.buildFuture(); })
                        .executes(ctx -> executePhysicsAeroDefault(ctx.getSource(),
                            StringArgumentType.getString(ctx, "mode")))))
                .then(Commands.argument("id", LongArgumentType.longArg())
                    .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests((ctx, builder) -> { builder.suggest("low"); builder.suggest("correct"); builder.suggest("extreme"); return builder.buildFuture(); })
                        .executes(ctx -> executePhysicsAero(ctx.getSource(), LongArgumentType.getLong(ctx, "id"),
                            StringArgumentType.getString(ctx, "mode"))))))
            .then(Commands.literal("pause")
                .executes(ctx -> {
                    com.koper.koper_lib.physics.KoperPhys.setPaused(true);
                    ctx.getSource().sendSystemMessage(Component.literal("§6[KoperLib] Physics §cPAUSED"));
                    return 1;
                }))
            .then(Commands.literal("resume")
                .executes(ctx -> {
                    com.koper.koper_lib.physics.KoperPhys.setPaused(false);
                    ctx.getSource().sendSystemMessage(Component.literal("§6[KoperLib] Physics §aRESUMED"));
                    return 1;
                }))
            .then(Commands.literal("step")
                .executes(ctx -> {
                    if (!com.koper.koper_lib.physics.KoperPhys.isPaused()) {
                        ctx.getSource().sendSystemMessage(Component.literal("§c[KoperLib] Not paused — use §e/koperlib physics pause§c first"));
                        return 0;
                    }
                    com.koper.koper_lib.physics.KoperPhys.requestStep();
                    ctx.getSource().sendSystemMessage(Component.literal("§6[KoperLib] Stepped one tick"));
                    return 1;
                }))
            .then(idCmd("facecull", KhysicsCommands::executePhysicsFaceCull))
            .then(idCmd("land", KhysicsCommands::executePhysicsLand))
            .then(idCmd("break", KhysicsCommands::executePhysicsBreak))
            // seat/joint testery — sanity-check the khys primitives without any addon in the way
            .then(Commands.literal("seat")
                .then(Commands.argument("id", LongArgumentType.longArg())
                    .executes(ctx -> executePhysicsSeat(ctx.getSource(), LongArgumentType.getLong(ctx, "id"), 0f, 1f, 0f))
                    .then(Commands.argument("lx", FloatArgumentType.floatArg())
                        .then(Commands.argument("ly", FloatArgumentType.floatArg())
                            .then(Commands.argument("lz", FloatArgumentType.floatArg())
                                .executes(ctx -> executePhysicsSeat(ctx.getSource(),
                                    LongArgumentType.getLong(ctx, "id"),
                                    FloatArgumentType.getFloat(ctx, "lx"),
                                    FloatArgumentType.getFloat(ctx, "ly"),
                                    FloatArgumentType.getFloat(ctx, "lz"))))))))
            .then(Commands.literal("joint")
                .then(Commands.argument("a", LongArgumentType.longArg())
                    .then(Commands.argument("b", LongArgumentType.longArg())
                        .executes(ctx -> executePhysicsJoint(ctx.getSource(),
                            LongArgumentType.getLong(ctx, "a"), LongArgumentType.getLong(ctx, "b"))))))
            .then(Commands.literal("motor")
                .then(Commands.argument("jointId", LongArgumentType.longArg())
                    .then(Commands.argument("vel", FloatArgumentType.floatArg())
                        .then(Commands.argument("torque", FloatArgumentType.floatArg())
                            .executes(ctx -> executePhysicsMotor(ctx.getSource(),
                                LongArgumentType.getLong(ctx, "jointId"),
                                FloatArgumentType.getFloat(ctx, "vel"),
                                FloatArgumentType.getFloat(ctx, "torque")))))))
            .then(Commands.literal("jstate")
                .then(Commands.argument("jointId", LongArgumentType.longArg())
                    .executes(ctx -> executePhysicsJointState(ctx.getSource(), LongArgumentType.getLong(ctx, "jointId")))))
        ));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> idCmd(
            String name, java.util.function.BiFunction<CommandSourceStack, Long, Integer> handler) {
        return Commands.literal(name).then(Commands.argument("id", LongArgumentType.longArg())
            .executes(ctx -> handler.apply(ctx.getSource(), LongArgumentType.getLong(ctx, "id"))));
    }

    // same two-point selection the wand fills, set from coordinates instead
    private static int executePhysicsSetPos(CommandSourceStack source, int corner, BlockPos pos) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Player only."));
            return 0;
        }
        com.koper.koper_lib.physics.KoperPhys.getTwoPointSelection(player.getUUID())[corner] = pos;
        source.sendSystemMessage(Component.literal(
            "§a[KoperLib] Pos " + (corner + 1) + " set to " + pos.toShortString()));
        return 1;
    }

    private static int executePhysicsMakeAt(CommandSourceStack source, BlockPos from, BlockPos to) {
        ServerLevel level = source.getLevel();
        String problem = com.koper.koper_lib.physics.KoperPhys.cuboidProblem(level, from, to);
        if (problem != null) {
            source.sendFailure(Component.literal("[KoperLib] " + problem + "."));
            return 0;
        }
        List<BlockPos> list = com.koper.koper_lib.physics.KoperPhys.collectCuboidBlocks(level, from, to);
        if (list.isEmpty()) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Nothing solid between those corners."));
            return 0;
        }
        long id = com.koper.koper_lib.physics.KoperPhys.makeKontraktion(level, list);
        if (id >= 0) {
            source.sendSystemMessage(Component.literal(
                "§a[KoperLib] Kontraktion spawned! (" + list.size() + " blocks, id=" + id + ")"));
            return 1;
        }
        source.sendSystemMessage(Component.literal("§c[KoperLib] Spawn failed — check logs."));
        return 0;
    }

    private static int executePhysicsMake(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Player only."));
            return 0;
        }

        ServerLevel level = (ServerLevel) player.level();
        BlockPos[] sel = com.koper.koper_lib.physics.KoperPhys.getTwoPointSelection(player.getUUID());

        if (sel != null && sel[0] != null && sel[1] != null) {
            String problem = com.koper.koper_lib.physics.KoperPhys.cuboidProblem(level, sel[0], sel[1]);
            if (problem != null) {
                source.sendFailure(Component.literal("[KoperLib] " + problem + "."));
                return 0;
            }
            List<BlockPos> list = com.koper.koper_lib.physics.KoperPhys.collectCuboidBlocks(level, sel[0], sel[1]);

            if (list.isEmpty()) {
                source.sendSystemMessage(Component.literal("§c[KoperLib] Selected cuboid has no blocks to turn into physics!"));
                return 0;
            }

            com.koper.koper_lib.physics.KoperPhys.clearTwoPointSelection(player.getUUID());
            long id = com.koper.koper_lib.physics.KoperPhys.makeKontraktion(level, list);
            if (id >= 0) {
                source.sendSystemMessage(Component.literal("§a[KoperLib] Kontraktion spawned! (" + list.size() + " blocks, id=" + id + ")"));
            } else {
                source.sendSystemMessage(Component.literal("§c[KoperLib] Spawn failed — check logs. (id=-2 = block limit, edit maxKontraktionBlocks in config)"));
            }
            return 1;
        }

        // raycast
        net.minecraft.world.phys.HitResult hit = player.pick(20.0, 1.0f, false);
        if (hit != null && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK) {
            BlockPos clickedPos = ((net.minecraft.world.phys.BlockHitResult) hit).getBlockPos();
            if (!level.getBlockState(clickedPos).isAir() && com.koper.koper_lib.physics.KoperPhys.getBlockStateAt(level, clickedPos) == null) {
                List<BlockPos> list = List.of(clickedPos);
                source.sendSystemMessage(Component.literal("§a[KoperLib] Spawning kontraktion from block: " + clickedPos.toShortString()));
                long id = com.koper.koper_lib.physics.KoperPhys.makeKontraktion(level, list);
                if (id >= 0) {
                    source.sendSystemMessage(Component.literal("§a[KoperLib] Kontraktion spawned! (1 block, id=" + id + ")"));
                } else {
                    source.sendSystemMessage(Component.literal("§c[KoperLib] Spawn failed — check logs. (id=-2 = block limit, edit maxKontraktionBlocks in config)"));
                }
                return 1;
            }
        }

        source.sendSystemMessage(Component.literal("§c[KoperLib] No selection or looked-at block found! Use Selection Wand or look at a block."));
        return 0;
    }

    // spawn the official seat on a kontra and plop the caller onto it — sitting testable in isolation
    private static int executePhysicsSeat(CommandSourceStack source, long kontraId, float lx, float ly, float lz) {
        ServerPlayer player = source.getPlayer();
        if (player == null) { source.sendSystemMessage(Component.literal("§c[KoperLib] Player only.")); return 0; }
        var seat = com.koper.koper_lib.physics.KoperPhys.spawnSeat((ServerLevel) player.level(), kontraId, lx, ly, lz);
        if (seat == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] spawnSeat failed — kontra " + kontraId + " not in this dimension?"));
            return 0;
        }
        boolean mounted = player.startRiding(seat, true, true); // force — sneak/canRide must not veto a test
        source.sendSystemMessage(Component.literal("§6[KoperLib] seat on kontra " + kontraId + " @ local "
            + lx + "," + ly + "," + lz + " → riding=" + mounted + " (shift to get off)"));
        return mounted ? 1 : 0;
    }

    // revolute joint between two kontras, anchors auto-halfway between their centers, axis = world X
    private static int executePhysicsJoint(CommandSourceStack source, long a, long b) {
        float[] pa = com.koper.koper_lib.physics.KoperPhys.getCachedPos(a);
        float[] pb = com.koper.koper_lib.physics.KoperPhys.getCachedPos(b);
        if (pa == null || pb == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] kontra " + (pa == null ? a : b) + " has no pose yet"));
            return 0;
        }
        // midpoint in each body's local frame; axis picked along the biggest separation axis
        float mx = (pa[0]+pb[0])*0.5f, my = (pa[1]+pb[1])*0.5f, mz = (pa[2]+pb[2])*0.5f;
        float dx = pb[0]-pa[0], dy = pb[1]-pa[1], dz = pb[2]-pa[2];
        float axx = 1f, axy = 0f, axz = 0f;
        if (Math.abs(dy) >= Math.abs(dx) && Math.abs(dy) >= Math.abs(dz)) { axx = 0f; axy = 1f; }
        else if (Math.abs(dz) >= Math.abs(dx)) { axx = 0f; axz = 1f; }
        long jid = com.koper.koper_lib.physics.KoperPhys.createRevoluteJoint(a, b,
            mx-pa[0], my-pa[1], mz-pa[2], mx-pb[0], my-pb[1], mz-pb[2], axx, axy, axz);
        if (jid <= 0) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] joint failed (different worlds? bad ids?)"));
            return 0;
        }
        source.sendSystemMessage(Component.literal("§6[KoperLib] joint §e" + jid + "§6 " + a + "↔" + b
            + " axis " + axx + "," + axy + "," + axz + " — try §e/koperlib physics motor " + jid + " 6 500"));
        return 1;
    }

    private static int executePhysicsMotor(CommandSourceStack source, long jointId, float vel, float torque) {
        boolean ok = com.koper.koper_lib.physics.KoperPhys.setJointMotor(jointId, vel, torque);
        source.sendSystemMessage(Component.literal(ok
            ? "§6[KoperLib] motor on joint " + jointId + ": vel=" + vel + " rad/s, max=" + torque
            : "§c[KoperLib] joint " + jointId + " unknown"));
        return ok ? 1 : 0;
    }

    private static int executePhysicsJointState(CommandSourceStack source, long jointId) {
        float[] st = com.koper.koper_lib.physics.KoperPhys.jointState(jointId);
        source.sendSystemMessage(Component.literal(st == null
            ? "§e[KoperLib] joint " + jointId + " — no state yet (async create pending or dead)"
            : "§6[KoperLib] joint " + jointId + " angle=" + String.format("%.3f", st[0])
                + " vel=" + String.format("%.3f", st[1])));
        return st != null ? 1 : 0;
    }

    private static int executePhysicsList(CommandSourceStack source) {
        var kontras = com.koper.koper_lib.physics.KoperPhys.all();
        // get caller's level key if available — show only that dimension
        String callerLevel = null;
        if (source.getEntity() instanceof net.minecraft.server.level.ServerPlayer p) {
            callerLevel = com.koper.koper_lib.physics.KoperPhys.levelKey((net.minecraft.server.level.ServerLevel) p.level());
        }
        final String filterKey = callerLevel;
        var visible = kontras.entrySet().stream()
            .filter(e -> com.koper.koper_lib.physics.KoperPhys.getCachedPos(e.getKey()) != null) // skip orphaned
            .filter(e -> filterKey == null || e.getValue().levelKey().equals(filterKey))
            .toList();
        if (visible.isEmpty()) {
            int total = kontras.size();
            source.sendSystemMessage(Component.literal("§e[KoperLib] No kontraktions in this dimension" + (total > 0 ? " (§7" + total + " total across all dims§e)" : "") + "."));
            return 1;
        }
        source.sendSystemMessage(Component.literal("§6[KoperLib] Kontraktions in " + (filterKey != null ? filterKey : "all") + " (" + visible.size() + "):"));
        for (var entry : visible) {
            long id = entry.getKey();
            var data = entry.getValue();
            float[] pos = com.koper.koper_lib.physics.KoperPhys.getCachedPos(id);
            String posStr = pos != null ? String.format("%.1f %.1f %.1f", pos[0], pos[1], pos[2]) : "?";
            source.sendSystemMessage(Component.literal("  §eID:§f" + id + " §7blk:§f" + data.blocks.size()
                + " §7aero:§f" + data.aeroMode().key() + " §7@§f" + posStr));
        }
        return 1;
    }

    // resolve a kontraktion by id, or message the source and return null
    private static com.koper.koper_lib.physics.KontraEntry requireKontra(CommandSourceStack source, long id) {
        var data = com.koper.koper_lib.physics.KoperPhys.all().get(id);
        if (data == null)
            source.sendSystemMessage(Component.literal("§c[KoperLib] Unknown kontraktion ID: " + id));
        return data;
    }

    private static int executePhysicsDestroy(CommandSourceStack source, long id) {
        if (requireKontra(source, id) == null) return 0;
        com.koper.koper_lib.physics.KoperPhys.destroyKontraktion(source.getServer(), id);
        source.sendSystemMessage(Component.literal("§a[KoperLib] Destroyed kontraktion ID: " + id));
        return 1;
    }

    private static int executePhysicsTp(CommandSourceStack source, long id) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Player only."));
            return 0;
        }
        if (requireKontra(source, id) == null) return 0;
        float[] pos = com.koper.koper_lib.physics.KoperPhys.getCachedPos(id);
        if (pos == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Position unknown for kontraktion ID: " + id));
            return 0;
        }
        player.teleportTo(pos[0], pos[1] + 1.0, pos[2]);
        source.sendSystemMessage(Component.literal("§a[KoperLib] Teleported to kontraktion ID: " + id));
        return 1;
    }

    private static int executePhysicsSelfRight(CommandSourceStack source, long id) {
        if (requireKontra(source, id) == null) return 0;
        ServerLevel level = null;
        if (source.getEntity() instanceof ServerPlayer p)
            level = (ServerLevel) p.level();
        if (level == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Player only."));
            return 0;
        }
        com.koper.koper_lib.physics.KoperPhys.selfRight(level, id);
        source.sendSystemMessage(Component.literal("§a[KoperLib] SelfRight applied to kontraktion " + id));
        return 1;
    }

    private static int executePhysicsAeroDefault(CommandSourceStack source, String value) {
        var mode = com.koper.koper_lib.physics.AeroMode.parse(value);
        if (mode == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Aero mode: low, correct or extreme (1/2/3)."));
            return 0;
        }
        int moved = com.koper.koper_lib.physics.KoperPhys.setDefaultAeroMode(mode);
        source.sendSystemMessage(Component.literal("§a[KoperLib] Default aero → §f" + mode.key()
            + " §a(" + moved + " kontraktions follow it, ones set by id keep theirs)"));
        return 1;
    }

    private static int executePhysicsAero(CommandSourceStack source, long id, String value) {
        if (requireKontra(source, id) == null) return 0;
        if (value.equalsIgnoreCase("default")) {
            com.koper.koper_lib.physics.KoperPhys.setAeroMode(id, null);
            source.sendSystemMessage(Component.literal("§a[KoperLib] Kontraktion §f" + id + " §afollows the default aero again"));
            return 1;
        }
        var mode = com.koper.koper_lib.physics.AeroMode.parse(value);
        if (mode == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] Aero mode: low, correct or extreme (1/2/3)."));
            return 0;
        }
        com.koper.koper_lib.physics.KoperPhys.setAeroMode(id, mode);
        source.sendSystemMessage(Component.literal("§a[KoperLib] Kontraktion §f" + id + " §aaero → §f" + mode.key()));
        return 1;
    }

    private static int executePhysicsFaceCull(CommandSourceStack source, long id) {
        var data = requireKontra(source, id);
        if (data == null) return 0;
        // re-broadcast spawn payload — client will re-call setBlocks+markDirty on receive
        float[] pos = com.koper.koper_lib.physics.KoperPhys.getCachedPos(id);
        float[] rot = com.koper.koper_lib.physics.KoperPhys.getCachedRot(id);
        if (pos == null || rot == null) {
            source.sendSystemMessage(Component.literal("§c[KoperLib] No transform cached for ID: " + id));
            return 0;
        }
        var ra = data.renderArrays();
        var level = com.koper.koper_lib.physics.KoperPhys.findLevel(source.getServer(), data.levelKey());
        com.koper.koper_lib.physics.KhysicsNetworking.broadcastSpawn(source.getServer(),
            new com.koper.koper_lib.network.KenderSpawnPayload(id, pos, rot, ra.stateIds(), ra.offsets(), ra.locals(),
                level != null ? com.koper.koper_lib.physics.KoperPhys.blockEntityTags(data, level)
                    : new net.minecraft.nbt.CompoundTag[ra.stateIds().length]));
        source.sendSystemMessage(Component.literal(
            "§a[KoperLib] Forced face cull rebuild for kontraktion §f" + id + "§a (" + data.blocks.size() + " blocks)"));
        return 1;
    }

    // F7: land — convert kontraktion back to static blocks at current position
    private static int executePhysicsLand(CommandSourceStack source, long id) {
        var data = requireKontra(source, id);
        if (data == null) return 0;
        int blockCount = data.blocks.size();
        if (!com.koper.koper_lib.physics.KoperPhys.tryRestoreToWorld(source.getServer(), id)) {
            source.sendFailure(Component.literal("[KoperLib] Cannot land here. Align the body to the block grid and clear occupied destinations."));
            return 0;
        }
        source.sendSystemMessage(Component.literal(
            "§a[KoperLib] Landed §f" + blockCount + " blocks§a from kontraktion §f" + id));
        return 1;
    }

    // F7: break — drop all blocks as items, remove kontraktion
    private static int executePhysicsBreak(CommandSourceStack source, long id) {
        if (requireKontra(source, id) == null) return 0;
        int dropped = com.koper.koper_lib.physics.KoperPhys.breakToDrops(source.getServer(), id);
        source.sendSystemMessage(Component.literal(
            "§a[KoperLib] Broke kontraktion §f" + id + "§a — §f" + dropped + " block(s) dropped"));
        return 1;
    }

    // "why does this thing weigh that" used to be unanswerable in game: /koperlib physics list gives
    // a whole body's mass and nothing gives one block's. Reports the resolved properties AND which
    // rule produced them, because a pack entry and the blast-resistance guess look identical
    // from the outside and only one of them is something you chose.
    private static int executePhysicsProps(net.minecraft.commands.CommandSourceStack source) {
        net.minecraft.server.level.ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendSystemMessage(Component.literal("\u00a7c[KoperLib] /koperlib physics props needs a player"));
            return 0;
        }
        net.minecraft.server.level.ServerLevel level = player.level();
        net.minecraft.world.phys.Vec3 eye = player.getEyePosition();
        net.minecraft.world.phys.Vec3 end = eye.add(
            player.getViewVector(1f).scale(Math.max(6.0, player.blockInteractionRange())));
        net.minecraft.world.phys.BlockHitResult hit = level.clip(
            new net.minecraft.world.level.ClipContext(eye, end,
                net.minecraft.world.level.ClipContext.Block.OUTLINE,
                net.minecraft.world.level.ClipContext.Fluid.NONE, player));
        if (hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS) {
            source.sendSystemMessage(Component.literal("\u00a7c[KoperLib] Look at a block first"));
            return 0;
        }

        net.minecraft.core.BlockPos pos = hit.getBlockPos();
        // a kontraption projects its blocks into world space; the real chunk there is usually air
        net.minecraft.world.level.block.state.BlockState state =
            com.koper.koper_lib.physics.KoperPhys.getBlockStateAt(level, pos);
        String where = "kontraption";
        if (state == null || state.isAir()) {
            state = level.getBlockState(pos);
            where = "world";
        }
        if (state == null || state.isAir()) {
            source.sendSystemMessage(Component.literal("\u00a7c[KoperLib] Nothing solid there"));
            return 0;
        }

        var props = com.koper.koper_lib.physics.weight.KhysWeightBook.get(state);
        var origin = com.koper.koper_lib.physics.weight.KhysWeightBook.source(state);
        String id = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()));

        source.sendSystemMessage(Component.literal("\u00a76[KoperLib] \u00a7f" + id + " \u00a77(" + where + ")"));
        source.sendSystemMessage(Component.literal(String.format(
            "  \u00a77mass \u00a7f%.3f\u00a77  friction \u00a7f%.2f\u00a77  restitution \u00a7f%.2f\u00a77  fragility \u00a7f%.0f",
            props.mass(), props.friction(), props.restitution(), props.fragilityImpulse())));
        source.sendSystemMessage(Component.literal(String.format(
            "  \u00a77buoyancy \u00a7f%.2f\u00a77  drag \u00a7f%.2f\u00a77  lift \u00a7f%.2f\u00a77  balloon \u00a7f%.2f\u00a77  aero \u00a7f%s\u00a77  wheel \u00a7f%s",
            props.buoyancyVolume(), props.dragCoeff(), props.liftCoeff(), props.balloonLift(),
            props.aero(), props.wheel())));
        source.sendSystemMessage(Component.literal(
            "  \u00a77source: \u00a7e" + origin.rule() + "\u00a77 (" + origin.detail() + ")"));
        // mass is a relative scale, not kilograms - the Rust side says so explicitly
        source.sendSystemMessage(Component.literal(
            "  \u00a778mass is a relative scale, not kg; a plain block sits near 0.5-1.0"));
        return 1;
    }


    // a joint whose two ends do not name the same world point is a constraint the solver can never
    // satisfy, so it fights it every tick and the build wanders off or takes flight. anchorError is
    // the one number that says so, and until now nothing in game could show it.
    private static int executePhysicsJoints(net.minecraft.commands.CommandSourceStack source) {
        var specs = com.koper.koper_lib.physics.KoperPhys.jointSpecs();
        if (specs.isEmpty()) {
            source.sendSystemMessage(Component.literal("\u00a76[KoperLib] no live joints"));
            return 1;
        }
        source.sendSystemMessage(Component.literal(
            "\u00a76[KoperLib] " + specs.size() + " joint(s) \u00a77(error = how far the two ends disagree)"));
        int loud = 0;
        for (var entry : specs.entrySet()) {
            long id = entry.getKey();
            var spec = entry.getValue();
            float error = com.koper.koper_lib.physics.KoperPhys.jointAnchorError(id);
            // 0.02 is what the gametests treat as "held together"
            String colour = error > 0.2f ? "\u00a7c" : error > 0.02f ? "\u00a7e" : "\u00a7a";
            if (error > 0.02f) loud++;
            source.sendSystemMessage(Component.literal(String.format(
                "  \u00a77#%d %s %d\u00a77\u2194\u00a7f%d\u00a77  error %s%.4f\u00a77  motor %.2f/%.0f",
                id, spec.prismatic() ? "prism" : "rev", spec.a(), spec.b(),
                colour, error, spec.motorVel(), spec.motorForce())));
            // the error above only says the two anchors agree. it says NOTHING about whether the
            // anchor sits anywhere near the blocks it is supposed to hold — a joint can be perfectly
            // satisfied while the build hangs two blocks off it, which is what "error 0 but visibly
            // split" looks like. this is that missing number.
            koperlib$anchorGap(source, "A", spec.a(), spec.anchorA());
            if (spec.b() != 0L) koperlib$anchorGap(source, "B", spec.b(), spec.anchorB());
        }
        if (loud > 0)
            source.sendSystemMessage(Component.literal(
                "\u00a7c  " + loud + " joint(s) are being fought by the solver \u2014 that is what throws builds around"));
        return 1;
    }


    // distance from a joint anchor to the closest block of the body it belongs to
    private static void koperlib$anchorGap(net.minecraft.commands.CommandSourceStack source,
                                           String side, long body, float[] anchor) {
        var entry = com.koper.koper_lib.physics.KoperPhys.all().get(body);
        if (entry == null || entry.blockOffsets.isEmpty()) return;
        double best = Double.MAX_VALUE;
        for (float[] off : entry.blockOffsets.values()) {
            double dx = off[0] - anchor[0], dy = off[1] - anchor[1], dz = off[2] - anchor[2];
            double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (d < best) best = d;
        }
        // a block is 1 wide, so an anchor on its own build sits under ~0.9 from some block centre
        String colour = best > 1.5 ? "\u00a7c" : best > 0.95 ? "\u00a7e" : "\u00a7a";
        source.sendSystemMessage(Component.literal(String.format(
            "     \u00a77%s(%d) anchor is %s%.3f\u00a77 from its nearest block (%d blocks)",
            side, body, colour, best, entry.blockOffsets.size())));
    }


    // throws each living target away from the command source at `speed` blocks per second, with a
    // tumble across the throw, and ragdolls it
    private static int executePhysicsRagdoll(CommandSourceStack src, Collection<? extends net.minecraft.world.entity.Entity> targets, float speed) {
        int done = 0;
        for (var target : targets) {
            if (!(target instanceof net.minecraft.world.entity.LivingEntity living)) continue;
            var away = living.position().subtract(src.getPosition()).multiply(1, 0, 1);
            if (away.lengthSqr() < 1.0e-4) away = net.minecraft.world.phys.Vec3.directionFromRotation(0, living.getYRot());
            away = away.normalize();
            var velocity = away.scale(speed / 20.0).add(0, Math.min(0.9, speed * 0.02), 0);
            var spin = new net.minecraft.world.phys.Vec3(0, 1, 0).cross(away).scale(Math.min(0.9, 0.12 + speed * 0.015));
            if (com.koper.koper_lib.physics.KontraRagdoll.start(living, (int) Math.min(100, 20 + speed * 2), velocity, spin)) done++;
        }
        int n = done;
        src.sendSuccess(() -> Component.literal("ragdolled " + n), false);
        return n;
    }
}
