package com.koper.koper_lib.physics;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Real equipment and native ragdoll checks for the impact balance requested by the owner. */
public final class KontraImpactGameTests {
    private static ServerPlayer player(GameTestHelper helper) {
        var player = (ServerPlayer) helper.makeMockServerPlayer(GameType.SURVIVAL);
        var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
        new io.netty.channel.embedded.EmbeddedChannel(connection);
        var cookie = net.minecraft.server.network.CommonListenerCookie.createInitial(player.getGameProfile(), false);
        helper.getLevel().getServer().getPlayerList().placeNewPlayer(connection, player, cookie);
        player.setGameMode(GameType.SURVIVAL);
        player.connection.handleAcceptPlayerLoad(new net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket());
        player.setPos(Vec3.atBottomCenterOf(helper.absolutePos(new BlockPos(2, 1, 2))));
        return player;
    }

    private static void armor(ServerPlayer player, EquipmentSlot slot, boolean blast, int level) {
        var item = switch (slot) {
            case HEAD -> Items.NETHERITE_HELMET;
            case CHEST -> Items.NETHERITE_CHESTPLATE;
            case LEGS -> Items.NETHERITE_LEGGINGS;
            case FEET -> Items.NETHERITE_BOOTS;
            default -> throw new IllegalArgumentException("Not an armor slot");
        };
        var stack = new ItemStack(item);
        stack.enchant(player.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                .getOrThrow(blast ? Enchantments.BLAST_PROTECTION : Enchantments.PROTECTION), level);
        player.setItemSlot(slot, stack);
    }

    private static void fullBlast(ServerPlayer player) {
        for (var slot : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET})
            armor(player, slot, true, 4);
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 40)
    public void moderateImpactLeavesAnUnarmoredPlayerAlive(GameTestHelper helper) {
        var player = player(helper);
        try {
            KontraImpact.applyImpact(player, new Vec3(1, 0, 0));
            helper.assertTrue(Math.abs(player.getHealth() - 17.9f) < .001f,
                    "20 blocks/s should deal 2.1 HP, health was " + player.getHealth());
            KontraImpact.flush(helper.getLevel().getServer());
            helper.assertTrue(KontraRagdoll.isRagdolled(player), "unprotected impact should still ragdoll");
            helper.succeed();
        } finally { KontraRagdoll.stop(player); KontraImpact.forget(player.getUUID()); }
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 40)
    public void fullBlastArmorStopsOrdinaryRagdollButKeepsDamage(GameTestHelper helper) {
        var player = player(helper);
        fullBlast(player);
        try {
            KontraImpact.applyImpact(player, new Vec3(2, 0, 0));
            KontraImpact.flush(helper.getLevel().getServer());
            helper.assertTrue(player.isAlive() && player.getHealth() < 20, "protected impact must still cause damage");
            helper.assertFalse(KontraRagdoll.isRagdolled(player), "full Blast Protection IV failed to stop an ordinary ragdoll");
            helper.assertTrue(player.getDeltaMovement().lengthSqr() > 0, "protection incorrectly removed impact momentum");
            helper.succeed();
        } finally { KontraRagdoll.stop(player); KontraImpact.forget(player.getUUID()); }
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 40)
    public void onlyWornBlastProtectionCountsAndEachPieceIsCapped(GameTestHelper helper) {
        var player = player(helper);
        armor(player, EquipmentSlot.HEAD, true, 32);
        armor(player, EquipmentSlot.CHEST, false, 4);
        armor(player, EquipmentSlot.LEGS, false, 4);
        armor(player, EquipmentSlot.FEET, false, 4);
        player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, player.getItemBySlot(EquipmentSlot.HEAD).copy());
        player.setItemInHand(net.minecraft.world.InteractionHand.OFF_HAND, player.getItemBySlot(EquipmentSlot.HEAD).copy());
        helper.assertTrue(KontraImpact.blastProtection(player) == 4, "held items, generic Protection or overleveled armor counted as a full set");
        armor(player, EquipmentSlot.CHEST, true, 4);
        helper.assertTrue(KontraImpact.blastProtection(player) == 8, "two Blast Protection IV pieces did not combine");
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 40)
    public void aPartialBlastSetDoesNotBlockHarderRagdolls(GameTestHelper helper) {
        var player = player(helper);
        armor(player, EquipmentSlot.CHEST, true, 4);
        try {
            KontraImpact.applyImpact(player, new Vec3(1.5, 0, 0));
            KontraImpact.flush(helper.getLevel().getServer());
            helper.assertTrue(KontraRagdoll.isRagdolled(player), "one protected piece wrongly prevented a hard impact ragdoll");
            helper.succeed();
        } finally { KontraRagdoll.stop(player); KontraImpact.forget(player.getUUID()); }
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 100)
    public void extremeImpactOnlyBrieflyRagdollsAFullBlastSet(GameTestHelper helper) {
        var level = helper.getLevel();
        var player = player(helper);
        fullBlast(player);
        level.setChunkForced(4, 4, true);
        for (int x = 64; x < 73; x++) for (int z = 64; z < 73; z++)
            level.setBlock(new BlockPos(x, 180, z), Blocks.STONE.defaultBlockState(), 3);
        player.setPos(68, 181, 68);
        KontraImpact.applyImpact(player, new Vec3(4, 0, 0));
        KontraImpact.flush(level.getServer());
        helper.assertTrue(player.isAlive() && player.getHealth() < 20, "extreme impact must retain damage");
        helper.assertTrue(KontraRagdoll.isRagdolled(player), "extreme impact did not start the brief ragdoll");
        helper.runAfterDelay(40, () -> {
            if (KontraRagdoll.isRagdolled(player)) {
                KontraRagdoll.stop(player);
                helper.fail("protected extreme ragdoll outlived the short recovery deadline");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertFalse(KontraRagdoll.isRagdolled(player), "brief ragdoll has not ended yet");
            KontraImpact.forget(player.getUUID());
            level.setChunkForced(4, 4, false);
        });
    }
}
