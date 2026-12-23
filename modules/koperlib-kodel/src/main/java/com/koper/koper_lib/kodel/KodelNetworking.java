package com.koper.koper_lib.kodel;

import com.koper.koper_lib.api.core.KoperNetwork;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;

/** Script clips (server tells clients what to play) and bone hits (a client says which bone it struck). */
public final class KodelNetworking {
    private KodelNetworking() {}

    private static final Identifier BONE = Identifier.fromNamespaceAndPath("koper_lib", "bone_hit");

    public static void init() {
        KoperNetwork.clientbound("kodel", KodelClipPayload.TYPE, KodelClipPayload.CODEC);
        KoperNetwork.clientbound("kodel", KodelPlayerAnimPayload.TYPE, KodelPlayerAnimPayload.CODEC);
        KoperNetwork.serverbound("kodel", KodelBoneHitPayload.TYPE, KodelBoneHitPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(KodelBoneHitPayload.TYPE, (payload, context) ->
            context.server().execute(() -> boneHit(context.player(), payload.entityId(), payload.bone())));
    }

    public static void boneHit(ServerPlayer player, int entityId, String bone) {
        var target = player.level().getEntity(entityId);
        if (target == null) return;
        // the client only names the bone; how much it is worth comes from the server's own binding
        KodelEntities.Box box = KodelEntities.boxes(target.getType()).get(bone);
        float multiplier = (box != null ? box.damageMultiplier() : 1f)
            * com.koper.koper_lib.api.core.KoperGameplayBridge.damageMultiplier();
        if (!(multiplier > 0)) return;
        // the rest is a vanilla attack, through its own packet handler: reach, protection mods,
        // enchantments, crits, cooldown and weapon wear. a hit of our own had none of them, and any
        // mob within 10 blocks could be hit through a wall
        AttributeInstance damage = player.getAttribute(Attributes.ATTACK_DAMAGE);
        if (damage == null) return;
        damage.addOrUpdateTransientModifier(new AttributeModifier(BONE, multiplier - 1f,
            AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
        try {
            player.connection.handleAttack(new ServerboundAttackPacket(target.getId()));
        } finally {
            damage.removeModifier(BONE);
        }
    }
}
