package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperCommands;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// a branch nobody marked as harmless is for operators
class KoperCommandsGateTest {
    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static CommandSourceStack source(PermissionSet permissions) {
        return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, permissions, null, (net.minecraft.world.entity.Entity) null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void onlyHarmlessBranchesAreOpen() throws Exception {
        var gated = KoperCommands.class.getDeclaredMethod("gated", LiteralArgumentBuilder.class);
        gated.setAccessible(true);
        var root = Commands.literal("koperlib")
            .then(Commands.literal("reload").executes(c -> 1).then(Commands.literal("deep").executes(c -> 1)))
            .then(Commands.literal("quest").executes(c -> 1));
        var tree = ((LiteralArgumentBuilder<CommandSourceStack>) gated.invoke(null, root)).build();

        var player = source(PermissionSet.NO_PERMISSIONS);
        var operator = source(PermissionSet.ALL_PERMISSIONS);
        assertTrue(tree.getChild("quest").canUse(player));
        assertFalse(tree.getChild("reload").canUse(player));
        assertTrue(tree.getChild("reload").canUse(operator));
        assertNotNull(tree.getChild("reload").getCommand());
        assertNotNull(tree.getChild("reload").getChild("deep"));
    }
}
