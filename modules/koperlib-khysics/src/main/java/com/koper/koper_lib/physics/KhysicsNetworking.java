package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperNetwork;
import com.koper.koper_lib.kender.KenderClientState;
import com.koper.koper_lib.kender.KenderSyncClient;
import com.koper.koper_lib.kender.KontraRideClient;
import com.koper.koper_lib.network.KenderBlockDeltaPayload;
import com.koper.koper_lib.network.KenderBlockEntityUpdatePayload;
import com.koper.koper_lib.network.KenderBlockEventPayload;
import com.koper.koper_lib.network.KenderBreakPayload;
import com.koper.koper_lib.network.KenderGridBlockUpdatePayload;
import com.koper.koper_lib.network.KenderPickPayload;
import com.koper.koper_lib.network.KenderRemovePayload;
import com.koper.koper_lib.network.KenderResyncPayload;
import com.koper.koper_lib.network.KenderSelfRightPayload;
import com.koper.koper_lib.network.KenderSpawnPayload;
import com.koper.koper_lib.network.KenderSnapshotPayload;
import com.koper.koper_lib.network.KenderStampPayload;
import com.koper.koper_lib.network.KenderStreamPayloads;
import com.koper.koper_lib.network.KenderUpdatePayload;
import com.koper.koper_lib.network.KenderUsePayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

// all kontra wire behaviour belongs to khysics, core does not need to know what a grid hit is
public final class KhysicsNetworking {
    private KhysicsNetworking() {}

    public static void init() {
        KoperNetwork.serverbound("khysics", com.koper.koper_lib.network.KontraMotionPayload.TYPE, com.koper.koper_lib.network.KontraMotionPayload.CODEC);
        KoperNetwork.clientbound("khysics", com.koper.koper_lib.network.KontraMotionFramePayload.TYPE, com.koper.koper_lib.network.KontraMotionFramePayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraMotionPayload.TYPE, (payload, context) ->
            context.server().execute(() -> com.koper.koper_lib.network.KontraMotionServer.handle(context.player(), payload)));
        KoperNetwork.onLeave("khysics", "relative-motion", (player, server) -> com.koper.koper_lib.network.KontraMotionServer.forget(player.getUUID()));
        KoperNetwork.clientbound("khysics", com.koper.koper_lib.network.KontraWreckWrenchPayload.TYPE, com.koper.koper_lib.network.KontraWreckWrenchPayload.CODEC);
        KoperNetwork.clientbound("khysics", com.koper.koper_lib.network.KontraTrainCouplingsPayload.TYPE, com.koper.koper_lib.network.KontraTrainCouplingsPayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderStreamPayloads.Start.TYPE, KenderStreamPayloads.Start.CODEC);
        KoperNetwork.clientbound("khysics", KenderStreamPayloads.Data.TYPE, KenderStreamPayloads.Data.CODEC);
        KoperNetwork.clientbound("khysics", KenderStreamPayloads.Cancel.TYPE, KenderStreamPayloads.Cancel.CODEC);
        KoperNetwork.serverbound("khysics", KenderStreamPayloads.Ack.TYPE, KenderStreamPayloads.Ack.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(KenderStreamPayloads.Ack.TYPE, (payload, context) ->
            context.server().execute(() -> KenderSyncServer.ack(context.player(),payload.sequence())));
        KoperNetwork.onLeave("khysics", "geometry", (player,server) -> KenderSyncServer.leave(player.getUUID()));

        KoperNetwork.clientbound("khysics", KenderSpawnPayload.TYPE, KenderSpawnPayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderSnapshotPayload.TYPE, KenderSnapshotPayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderUpdatePayload.TYPE, KenderUpdatePayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderRemovePayload.TYPE, KenderRemovePayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderBlockEventPayload.TYPE, KenderBlockEventPayload.CODEC);
        KoperNetwork.clientbound("khysics", com.koper.koper_lib.network.KhysTethersPayload.TYPE, com.koper.koper_lib.network.KhysTethersPayload.CODEC);
        KoperNetwork.clientbound("khysics", com.koper.koper_lib.network.KontraStandersPayload.TYPE, com.koper.koper_lib.network.KontraStandersPayload.CODEC);
        KoperNetwork.clientbound("khysics", com.koper.koper_lib.network.KhysHullFloodPayload.TYPE, com.koper.koper_lib.network.KhysHullFloodPayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderBlockEntityUpdatePayload.TYPE, KenderBlockEntityUpdatePayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderGridBlockUpdatePayload.TYPE, KenderGridBlockUpdatePayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderStampPayload.TYPE, KenderStampPayload.CODEC);
        KoperNetwork.clientbound("khysics", KenderBlockDeltaPayload.TYPE, KenderBlockDeltaPayload.CODEC);

        KoperNetwork.serverbound("khysics", KenderBreakPayload.TYPE, KenderBreakPayload.CODEC);
        KoperNetwork.serverbound("khysics", KenderSelfRightPayload.TYPE, KenderSelfRightPayload.CODEC);
        KoperNetwork.serverbound("khysics", KenderUsePayload.TYPE, KenderUsePayload.CODEC);
        KoperNetwork.serverbound("khysics", com.koper.koper_lib.network.KhysGrabPayload.TYPE, com.koper.koper_lib.network.KhysGrabPayload.CODEC);
        KoperNetwork.serverbound("khysics", com.koper.koper_lib.network.KontraPhysicalTrainPayload.TYPE, com.koper.koper_lib.network.KontraPhysicalTrainPayload.CODEC);
        KoperNetwork.serverbound("khysics", KenderPickPayload.TYPE, KenderPickPayload.CODEC);
        KoperNetwork.serverbound("khysics", KenderResyncPayload.TYPE, KenderResyncPayload.CODEC);

        KoperNetwork.clientbound("khysics", com.koper.koper_lib.network.KontraRagdollPayloads.Pose.TYPE, com.koper.koper_lib.network.KontraRagdollPayloads.Pose.CODEC);
        KoperNetwork.serverbound("khysics", com.koper.koper_lib.network.KontraRagdollPayloads.Hit.TYPE, com.koper.koper_lib.network.KontraRagdollPayloads.Hit.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraRagdollPayloads.Hit.TYPE, (payload, context) ->
            context.server().execute(() -> KontraImpact.reported(context.player(), payload.kontraId())));
        KoperNetwork.serverbound("khysics", com.koper.koper_lib.network.KontraRagdollPayloads.Skeleton.TYPE, com.koper.koper_lib.network.KontraRagdollPayloads.Skeleton.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraRagdollPayloads.Skeleton.TYPE, (payload, context) ->
            context.server().execute(() -> {
                var id = net.minecraft.resources.Identifier.tryParse(payload.entityType());
                net.minecraft.world.entity.EntityType<?> type = id == null ? null : net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null);
                if (type == null || !KontraRagdollSkeleton.offer(type, payload.skeleton()))
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KontraRagdoll] rejected skeleton for {} from {}", payload.entityType(), context.player().getName().getString());
            }));
        KoperNetwork.onLeave("khysics", "impacts", (player, server) -> KontraImpact.forget(player.getUUID()));
        KoperNetwork.onLeave("khysics", "mining", (player, server) -> forgetMiner(player.getUUID()));

        KoperNetwork.onJoin("khysics", "kontraptions", (player, server) -> KoperPhys.sendAllToPlayer(player));

        ServerPlayNetworking.registerGlobalReceiver(KenderSelfRightPayload.TYPE, (payload, context) ->
            context.server().execute(() -> KoperPhys.selfRightBy(context.player(), payload.kontraId()))
        );

        ServerPlayNetworking.registerGlobalReceiver(KenderResyncPayload.TYPE, (payload, context) ->
            context.server().execute(() -> KoperPhys.resyncToPlayer(context.player(), payload.kontraId()))
        );

        ServerPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraPhysicalTrainPayload.TYPE, (payload, context) ->
            context.server().execute(() -> {
                if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("create"))
                    com.koper.koper_lib.compat.create.KoperPhysicalTrains.setStationPhysical(context.player(), payload.station(), payload.physical());
            })
        );

        ServerPlayNetworking.registerGlobalReceiver(KenderUsePayload.TYPE, (payload, context) ->
            context.server().execute(() -> KoperPhys.useGridBlock(context.player(), payload.hit()))
        );

        ServerPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KhysGrabPayload.TYPE, (payload, context) ->
            context.server().execute(() -> com.koper.koper_lib.physics.grab.KhysGrabNet.handle(context.player(), payload))
        );

        ServerPlayNetworking.registerGlobalReceiver(KenderPickPayload.TYPE, (payload, context) ->
            context.server().execute(() -> pick(context.player(), payload))
        );

        ServerPlayNetworking.registerGlobalReceiver(KenderBreakPayload.TYPE, (payload, context) ->
            context.server().execute(() -> breakBlock(context.player(), payload))
        );
    }

    public static void initClient() {
        ClientPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraRagdollPayloads.Pose.TYPE, (payload, context) ->
            context.client().execute(() -> com.koper.koper_lib.kender.KontraRagdollClient.receive(payload)));
        ClientPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraStandersPayload.TYPE, (payload, context) ->
            context.client().execute(() -> com.koper.koper_lib.kender.KontraRideClient.standers(payload)));
        ClientPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KhysHullFloodPayload.TYPE, (payload, context) ->
            context.client().execute(() -> com.koper.koper_lib.kender.KhysDryHullClient.flood(payload)));
        ClientPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraMotionFramePayload.TYPE, (payload, context) ->
            context.client().execute(() -> com.koper.koper_lib.kender.KontraMotionClient.receive(payload)));
        ClientPlayNetworking.registerGlobalReceiver(KenderStreamPayloads.Start.TYPE, (payload, context) ->
            context.client().execute(() -> KenderSyncClient.start(payload)));
        ClientPlayNetworking.registerGlobalReceiver(KenderStreamPayloads.Data.TYPE, (payload, context) ->
            context.client().execute(() -> KenderSyncClient.data(payload,ClientPlayNetworking::send)));
        ClientPlayNetworking.registerGlobalReceiver(KenderStreamPayloads.Cancel.TYPE, (payload, context) ->
            context.client().execute(() -> KenderSyncClient.cancelToken(payload.token(),payload.body())));
        ClientPlayNetworking.registerGlobalReceiver(KenderSpawnPayload.TYPE, (payload, context) ->
            context.client().execute(() -> {
                KenderSyncClient.cancel(payload.kontraId());
                KenderClientState.spawn(payload.kontraId(), payload.pos(), payload.rot(), payload.blockStateIds(), payload.offsets(),
                    payload.locals(), payload.blockEntityTags());
            })
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderSnapshotPayload.TYPE, (payload, context) ->
            context.client().execute(() -> {
                var p = payload.geometry();
                KenderSyncClient.cancel(p.kontraId());
                KenderClientState.spawnSnapshot(payload.serverTick(), p.kontraId(), p.pos(), p.rot(),
                    p.blockStateIds(), p.offsets(), p.locals(), p.blockEntityTags());
            })
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderUpdatePayload.TYPE, (payload, context) ->
            context.client().execute(() -> {
                KenderClientState.noteServerTick(payload.serverTick());
                for (int i = 0; i < payload.ids().length; i++) {
                    float[] transform = payload.transforms()[i];
                    long id = payload.ids()[i];
                    float[] position = {transform[0], transform[1], transform[2]};
                    float[] rotation = {transform[3], transform[4], transform[5], transform[6]};
                    float flags = transform[7];
                    boolean aligned = flags > 0.5f;
                    boolean sleeping = flags - (aligned ? 1f : 0f) >= KenderUpdatePayload.SLEEP_MARK;
                    KenderSyncClient.notePose(id, payload.serverTick(), position, rotation, aligned);
                    KenderClientState.updateTransform(id, payload.serverTick(), position, rotation, aligned);
                    com.koper.koper_lib.kender.KontraTerrainLight.pose(context.client().level, id, sleeping, position, rotation);
                    var kontra = KenderClientState.getById(id);
                    if (kontra != null) KontraRideClient.onTransformUpdate(id, kontra.lastUpdateNanos);
                }
            })
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderBlockEventPayload.TYPE, (payload, context) ->
            context.client().execute(() -> KenderSyncClient.applyUpdate(payload.kontraId(),payload,() -> KenderClientState.blockEvent(
                payload.kontraId(), payload.localPos(), payload.eventId(), payload.eventData())))
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderBlockEntityUpdatePayload.TYPE, (payload, context) ->
            context.client().execute(() -> KenderSyncClient.applyUpdate(payload.kontraId(),payload,() -> KenderClientState.updateBlockEntity(
                payload.kontraId(), payload.localPos(), payload.tag())))
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderGridBlockUpdatePayload.TYPE, (payload, context) ->
            context.client().execute(() -> KenderSyncClient.applyUpdate(payload.kontraId(),payload,() -> KenderClientState.updateBlockState(
                payload.kontraId(), payload.localPos(), payload.blockStateId())))
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderBlockDeltaPayload.TYPE, (payload, context) ->
            context.client().execute(() -> KenderSyncClient.applyUpdate(payload.kontraId(),payload,() -> KenderClientState.applyDelta(
                payload.kontraId(), payload.local(), payload.blockStateId(), payload.ox(), payload.oy(), payload.oz(),
                payload.removed(), payload.blockEntityTag())))
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderStampPayload.TYPE, (payload, context) ->
            context.client().execute(() -> KenderClientState.checkStamps(payload.ids(), payload.stamps()))
        );

        ClientPlayNetworking.registerGlobalReceiver(KenderRemovePayload.TYPE, (payload, context) ->
            context.client().execute(() -> {
                KenderSyncClient.cancel(payload.kontraId());
                KontraRideClient.onKontraRemoved(payload.kontraId());
                KenderClientState.remove(payload.kontraId());
            })
        );
    }

    public static void sendSpawn(ServerPlayer player, KenderSpawnPayload payload) {
        if (KenderSyncServer.offer(player,payload)) return;
        if (ServerPlayNetworking.canSend(player, KenderSnapshotPayload.TYPE))
            KoperNetwork.send(player, new KenderSnapshotPayload(KoperPhys.tickCount(), payload));
        else KoperNetwork.send(player, payload);
    }

    public static void broadcastSpawn(ServerLevel level, KenderSpawnPayload payload) {
        for (ServerPlayer player : level.players()) sendSpawn(player, payload);
    }

    public static void broadcastSpawn(net.minecraft.server.MinecraftServer server, KenderSpawnPayload payload) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) sendSpawn(player, payload);
    }

    private static void pick(ServerPlayer player, KenderPickPayload payload) {
        var hit = KoperPhys.resolveGridHit(player, payload.hit());
        if (hit == null) return;
        boolean includeData = player.hasInfiniteMaterials() && payload.includeData();
        var hooked = KoperPhysicsEvents.fireGridPick(player, hit);
        var stack = hooked != null ? hooked : KontraGridContext.call(hit.grid(), () ->
            hit.state().getCloneItemStack((ServerLevel) player.level(), hit.logicalPos(), includeData));
        if (stack.isEmpty() || !stack.isItemEnabled(player.level().enabledFeatures())) return;
        if (includeData && hooked == null)
            com.koper.koper_lib.mixin.ServerGamePacketAccessor.koper$addBlockDataToItem(
                hit.state(), (ServerLevel) player.level(), hit.logicalPos(), stack);
        ((com.koper.koper_lib.mixin.ServerGamePacketAccessor) player.connection).koper$tryPickItem(stack);
    }

    // mining progress lives on the client (KenderMiningClient), the server only hears "done". so a client
    // could say done every tick: instamine obsidian, bedrock-hard blocks, and a shove per packet. no start
    // packet exists to time a dig, so pace the finishes: a block can't finish sooner after the last one
    // than 70 % of its own dig time (vanilla's slack). throughput stays honest, lag bunching still fits
    private static final java.util.Map<java.util.UUID, Long> LAST_SURVIVAL_BREAK = new java.util.concurrent.ConcurrentHashMap<>();

    static boolean miningPace(ServerPlayer player, KoperPhysicsEvents.GridHit hit, ServerLevel level) {
        float step = KontraGridContext.call(hit.grid(),
            () -> hit.state().getDestroyProgress(player, level, hit.logicalPos()));
        long now = level.getServer().getTickCount();
        return paceAllows(LAST_SURVIVAL_BREAK, player.getUUID(), step, now);
    }

    static boolean paceAllows(java.util.Map<java.util.UUID, Long> last, java.util.UUID player, float step, long now) {
        if (!(step > 0f)) return false; // unbreakable for this player (hardness -1, wrong tool rules)
        long need = step >= 1f ? 0 : (long)Math.ceil(0.7f / step);
        Long before = last.get(player);
        if (before != null && now - before < need) return false;
        last.put(player, now);
        return true;
    }

    public static void forgetMiner(java.util.UUID player) { LAST_SURVIVAL_BREAK.remove(player); }

    private static void breakBlock(ServerPlayer player, KenderBreakPayload payload) {
        ServerLevel level = (ServerLevel) player.level();
        // the shove gets the same reach/dimension/spawn-protection gate as the break, or any client
        // could fling every body on the server from anywhere
        var ref = new com.koper.koper_lib.network.KenderHitRef(payload.kontraId(),
            new net.minecraft.core.BlockPos(payload.localX(), payload.localY(), payload.localZ()),
            payload.localDirection(), payload.hitX(), payload.hitY(), payload.hitZ());
        var hit = KoperPhys.resolveGridHit(player, ref);
        if (hit == null) return;
        if (!player.isCreative() && !miningPace(player, hit, level)) return;
        KoperPhys.applyAttackImpulse(player, payload.kontraId(),
            payload.localX(), payload.localY(), payload.localZ(),
            payload.hitX(), payload.hitY(), payload.hitZ());
        KoperPhys.breakBlockAtLocal(level, player, payload.kontraId(),
            payload.localX(), payload.localY(), payload.localZ(), payload.localDirection(),
            payload.hitX(), payload.hitY(), payload.hitZ());
    }
}
