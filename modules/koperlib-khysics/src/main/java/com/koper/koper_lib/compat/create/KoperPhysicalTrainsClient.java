package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.network.KontraPhysicalTrainPayload;
import com.zurrtum.create.AllBlocks;
import com.zurrtum.create.AllItems;
import com.zurrtum.create.client.content.contraptions.ContraptionHandlerClient;
import com.zurrtum.create.client.content.trains.station.AssemblyScreen;
import com.zurrtum.create.content.trains.entity.CarriageContraptionEntity;
import com.zurrtum.create.infrastructure.packet.c2s.ContraptionInteractionPacket;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;

import java.util.HashSet;
import java.util.Set;

/** The switch on the station's assembly screen. The server forgets it once the train is built. */
public final class KoperPhysicalTrainsClient {
    private static final Set<BlockPos> PHYSICAL = new HashSet<>();

    private KoperPhysicalTrainsClient() {}

    public static void install() {
        // a wreck has no carriage entity for Create's wrench to hit. the rest of the relocation is Create's own:
        // the outline along the track, the messages, and the packet on the click
        ClientPlayNetworking.registerGlobalReceiver(com.koper.koper_lib.network.KontraWreckWrenchPayload.TYPE, (payload, context) -> {
            var player = context.client().player;
            if (player == null) return;
            com.koper.koper_lib.mixin.KontraCreateTrainRelocatorClientAccess.koperlib$train(payload.train());
            com.koper.koper_lib.mixin.KontraCreateTrainRelocatorClientAccess.koperlib$origin(player.position());
            com.koper.koper_lib.mixin.KontraCreateTrainRelocatorClientAccess.koperlib$entityId(-1);
        });
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof AssemblyScreen)) return;
            BlockPos station = ((com.koper.koper_lib.mixin.KontraCreateContraptionStationScreenAccess) screen).koperlib$station().getBlockPos();
            ClientPlayNetworking.send(new KontraPhysicalTrainPayload(station, PHYSICAL.contains(station)));
            Screens.getWidgets(screen).add(Button.builder(label(station), button -> {
                    boolean physical = !PHYSICAL.contains(station);
                    if (physical) PHYSICAL.add(station); else PHYSICAL.remove(station);
                    ClientPlayNetworking.send(new KontraPhysicalTrainPayload(station, physical));
                    button.setMessage(label(station));
                })
                .bounds(width / 2 - 70, height - 26, 140, 20)
                .tooltip(Tooltip.create(Component.literal(
                    "Every carriage becomes a physics body that rides the rails. It can collide, come off the track and tip over.")))
                .build());
        });
    }

    public static boolean useControls(Minecraft mc, float gridReach) {
        var player = mc.player;
        if (player == null || mc.level == null || player.isSpectator()
                || player.getMainHandItem().is(AllItems.WRENCH)) return false;

        var ray = ContraptionHandlerClient.getRayInputs(mc, player);
        Vec3 start = ray.getFirst();
        Vec3 end = ray.getSecond();
        double reach = Math.min(gridReach, start.distanceTo(end));
        end = start.add(end.subtract(start).normalize().scale(reach));
        AABB search = new AABB(start, end).inflate(1);
        double closestDistance = reach * reach;
        CarriageContraptionEntity closestEntity = null;
        BlockHitResult closestHit = null;
        for (var reference : ContraptionHandlerClient.loadedContraptions.get(mc.level).values()) {
            if (!(reference.get() instanceof CarriageContraptionEntity entity) || entity.isRemoved()
                    || !entity.getBoundingBox().intersects(search)
                    || Float.isNaN(((KoperCreateContraptionAccess) entity).koperlib$railRiderYaw())
                    || entity.getContraption() == null) continue;
            Vec3 localStart = entity.toLocalVector(start, 1);
            Vec3 localEnd = entity.toLocalVector(end, 1);
            var contraption = entity.getContraption();
            for (var cell : contraption.getBlocks().entrySet()) {
                BlockPos pos = cell.getKey();
                if (!cell.getValue().state().is(AllBlocks.TRAIN_CONTROLS) || contraption.isHiddenInPortal(pos)) continue;
                BlockHitResult hit = Shapes.block().clip(localStart, localEnd, pos);
                if (hit == null) continue;
                double distance = hit.getLocation().distanceToSqr(localStart);
                if (distance > closestDistance) continue;
                closestDistance = distance;
                closestEntity = entity;
                closestHit = hit;
            }
        }

        // Use the same client prediction and packet as Create's carriage interaction.
        if (closestEntity == null) return false;
        InteractionHand hand = InteractionHand.MAIN_HAND;
        var pos = closestHit.getBlockPos();
        var face = closestHit.getDirection();
        if (!closestEntity.handlePlayerInteraction(player, pos, face, hand)) return false;
        player.connection.send(new ContraptionInteractionPacket(closestEntity, hand, pos, face));
        return true;
    }

    private static Component label(BlockPos station) {
        return Component.literal("Physical train: " + (PHYSICAL.contains(station) ? "ON" : "OFF"));
    }
}
