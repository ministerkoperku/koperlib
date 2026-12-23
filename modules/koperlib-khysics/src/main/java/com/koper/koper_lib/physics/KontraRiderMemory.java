package com.koper.koper_lib.physics;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where on a body each player was when they left: which body (a stable id kept in the body's stash), the
 * spot in the body's own frame, and whether they sat. Back in the world they are put on that spot of that
 * body wherever it went, and a seated player is handed to {@link KontraSeat#ORPHANED_RIDER} there, so the
 * addon that owns the seat sits them down again.
 */
public final class KontraRiderMemory {
    private KontraRiderMemory() {}

    // owner 2026-12-10: quit on a plane, came back standing in the air where it had been, the plane gone.
    // vanilla only keeps the world spot of the seat; the body may be 500 blocks on by then
    static final String UID = "koperlib.uid";
    private static final String FILE = "riders.dat";
    // a body is loaded with the world, so a few seconds are plenty; past that the body is gone
    private static final int RESTORE_TICKS = 100;
    private static final int REMEMBER_EVERY = 10;

    record Spot(String uid, String levelKey, double x, double y, double z, boolean seated, float yaw, float pitch) {}

    private static final Map<UUID, Spot> SPOTS = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> RESTORING = new ConcurrentHashMap<>();

    /** The body's id that survives saves and restarts, given to it the first time it is asked for. */
    public static String uid(KontraEntry entry) {
        String id = entry.stash.getStringOr(UID, "");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            entry.stash.putString(UID, id);
        }
        return id;
    }

    static void register() {
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(KontraRiderMemory::tick);
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (!RESTORING.containsKey(handler.player.getUUID())) remember(handler.player);
            RESTORING.remove(handler.player.getUUID());
        });
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            // not here: JOIN fires inside placeNewPlayer and vanilla loads the saved seat only after it
            // (PrepareSpawnTask), then puts the player back on it at the old world spot. owner 2026-12-11:
            // put on the plane at x 1776, the seat from disk pulled him back to x 1962 into the air.
            // the tick end of this same tick runs after the seat is loaded
            if (SPOTS.containsKey(handler.player.getUUID()))
                RESTORING.put(handler.player.getUUID(), (long)server.getTickCount() + RESTORE_TICKS);
        });
    }

    private static void tick(MinecraftServer server) {
        for (var waiting : Map.copyOf(RESTORING).entrySet()) {
            ServerPlayer player = server.getPlayerList().getPlayer(waiting.getKey());
            if (player == null || restore(player) || server.getTickCount() >= waiting.getValue()) {
                if (player != null && RESTORING.containsKey(waiting.getKey()) && server.getTickCount() >= waiting.getValue())
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KontraRiderMemory] the body {} left on is gone, they stay where they are",
                            player.getName().getString());
                RESTORING.remove(waiting.getKey());
            }
        }
        if (server.getTickCount() % REMEMBER_EVERY == 0)
            for (ServerPlayer player : server.getPlayerList().getPlayers())
                if (!RESTORING.containsKey(player.getUUID())) remember(player);
    }

    /** True while this player waits to be put back on the body they left on. */
    public static boolean restoring(net.minecraft.world.entity.Entity entity) {
        return RESTORING.containsKey(entity.getUUID());
    }

    static void rememberAll(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers())
            if (!RESTORING.containsKey(player.getUUID())) remember(player);
    }

    private static void remember(ServerPlayer player) {
        boolean seated = player.getVehicle() instanceof KontraSeat;
        long body = player.getVehicle() instanceof KontraSeat seat ? seat.kontraId() : KontraGlue.mind(player).deckId;
        KontraEntry entry = body == 0 ? null : KoperPhys.all().get(body);
        float[] pos = body == 0 ? null : KoperPhys.getCachedPos(body), rot = body == 0 ? null : KoperPhys.getCachedRot(body);
        if (entry == null || pos == null || rot == null || !(player.level() instanceof ServerLevel level)
                || !entry.levelKey().equals(KoperPhys.levelKey(level))) {
            SPOTS.remove(player.getUUID());
            return;
        }
        // seated: the seat's own spot. the player's world position can be far off the body when the
        // client lost the carry at speed (left-zone), and that offset would bring them back in the air
        float[] local = player.getVehicle() instanceof KontraSeat seat ? seat.localPos()
                : KoperPhys.worldToLocalPoint((float)player.getX(), (float)player.getY(), (float)player.getZ(), pos, rot);
        SPOTS.put(player.getUUID(), new Spot(uid(entry), entry.levelKey(), local[0], local[1], local[2], seated,
                player.getYRot(), player.getXRot()));
    }

    // true once the player stands (or waits to be seated) on their spot of their body
    private static boolean restore(ServerPlayer player) {
        Spot spot = SPOTS.get(player.getUUID());
        if (spot == null || !(player.level() instanceof ServerLevel level)) return true;
        if (!spot.levelKey().equals(KoperPhys.levelKey(level))) return false;
        long body = 0;
        for (var e : KoperPhys.all().entrySet())
            if (e.getValue().levelKey().equals(spot.levelKey()) && spot.uid().equals(e.getValue().stash.getStringOr(UID, ""))) {
                body = e.getKey();
                break;
            }
        float[] pos = body == 0 ? null : KoperPhys.getCachedPos(body), rot = body == 0 ? null : KoperPhys.getCachedRot(body);
        if (pos == null || rot == null) return false;
        // the seat vanilla brought back with the player rides nothing: off it first, it goes by itself
        if (player.getVehicle() instanceof KontraSeat seat && seat.kontraId() == 0L) {
            player.stopRiding();
            seat.discard();
        }
        if (player.isPassenger()) return true;
        float[] world = KoperPhys.localToWorld((float)spot.x(), (float)spot.y(), (float)spot.z(), pos, rot);
        Vec3 at = new Vec3(world[0], world[1], world[2]);
        player.teleportTo(level, at.x, at.y, at.z, java.util.Set.of(), spot.yaw(), spot.pitch(), false);
        player.setDeltaMovement(Vec3.ZERO);
        player.resetFallDistance();
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KontraRiderMemory] {} is back on body {} at {}{}",
                player.getName().getString(), body, at, spot.seated() ? ", seated" : "");
        if (spot.seated()) KontraSeat.ORPHANED_RIDER.accept(player, at);
        SPOTS.remove(player.getUUID());
        return true;
    }

    static void save(Path dir) {
        try {
            CompoundTag root = new CompoundTag();
            SPOTS.forEach((player, spot) -> {
                CompoundTag tag = new CompoundTag();
                tag.putString("uid", spot.uid());
                tag.putString("level", spot.levelKey());
                tag.putDouble("x", spot.x()); tag.putDouble("y", spot.y()); tag.putDouble("z", spot.z());
                tag.putBoolean("seated", spot.seated());
                tag.putFloat("yaw", spot.yaw()); tag.putFloat("pitch", spot.pitch());
                root.put(player.toString(), tag);
            });
            // nobody moved since the last autosave: the file on disk already says this
            if (dir.equals(savedDir) && root.equals(saved)) return;
            Files.createDirectories(dir);
            NbtIo.writeCompressed(root, dir.resolve(FILE));
            savedDir = dir;
            saved = root;
        } catch (Exception failed) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KontraRiderMemory] save failed: {}", failed.toString());
        }
    }

    private static Path savedDir;
    private static CompoundTag saved;

    static void load(Path dir, MinecraftServer server) {
        savedDir = null;
        saved = null;
        SPOTS.clear();
        RESTORING.clear();
        Path file = dir.resolve(FILE);
        if (!Files.exists(file)) return;
        try {
            CompoundTag root = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
            for (String key : root.keySet()) {
                CompoundTag tag = root.getCompoundOrEmpty(key);
                SPOTS.put(UUID.fromString(key), new Spot(tag.getStringOr("uid", ""), KoperPhys.savedLevelKey(server, tag.getStringOr("level", "")),
                        tag.getDoubleOr("x", 0), tag.getDoubleOr("y", 0), tag.getDoubleOr("z", 0),
                        tag.getBooleanOr("seated", false), tag.getFloatOr("yaw", 0), tag.getFloatOr("pitch", 0)));
            }
        } catch (Exception failed) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KontraRiderMemory] {} could not be read: {}", file, failed.toString());
        }
    }

    static void clear() {
        SPOTS.clear();
        RESTORING.clear();
    }
}
