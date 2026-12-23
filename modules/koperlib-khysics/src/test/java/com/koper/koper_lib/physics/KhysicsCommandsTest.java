package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperCommands;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertNotNull;

// the physics commands ship with khysics; a second "physics" branch (koperstuff) adds to it
class KhysicsCommandsTest {
    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    @SuppressWarnings("unchecked")
    void physicsTreeShipsWithKhysicsAndMergesWithOtherBranches() throws Exception {
        var field = KoperCommands.class.getDeclaredField("PARTS");
        field.setAccessible(true);
        var parts = (Map<String, Consumer<LiteralArgumentBuilder<CommandSourceStack>>>) field.get(null);
        if (!parts.containsKey("physics")) KhysicsCommands.install();

        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("koperlib");
        parts.get("physics").accept(root);
        root.then(Commands.literal("physics").then(Commands.literal("giants")));
        var physics = root.build().getChild("physics");

        assertNotNull(physics, "no /koperlib physics");
        for (String sub : new String[] {"make", "pos1", "pos2", "list", "destroy", "tp", "land", "pause", "resume", "step", "joint", "motor", "giants"})
            assertNotNull(physics.getChild(sub), "missing /koperlib physics " + sub);
        assertNotNull(physics.getChild("make").getCommand(), "make has no command of its own");
    }
}
