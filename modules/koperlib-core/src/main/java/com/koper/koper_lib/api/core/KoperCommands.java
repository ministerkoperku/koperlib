package com.koper.koper_lib.api.core;

import com.koper.koper_lib.coremod.KoperCore;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.CommandNode;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

// core owns /koperlib, every mod only bolts its own branches onto it
public final class KoperCommands {
    private static final Map<String, Consumer<LiteralArgumentBuilder<CommandSourceStack>>> PARTS = new LinkedHashMap<>();
    private static boolean initialized;
    // branches any player may use. everything else asks for an operator, so a module that forgets to
    // say so is closed, not open: reload, give and quest writing used to be open to every player
    private static final Set<String> FOR_EVERYONE = Set.of("quest", "status", "calls", "itemtypes");

    private KoperCommands() {}

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            var root = Commands.literal("koperlib").requires(CommandSourceStack::isPlayer);
            Map<String, Consumer<LiteralArgumentBuilder<CommandSourceStack>>> snapshot;
            synchronized (KoperCommands.class) {
                snapshot = new LinkedHashMap<>(PARTS);
            }
            snapshot.forEach((id, contributor) -> {
                try {
                    contributor.accept(root);
                } catch (Throwable error) {
                    KoperCore.LOGGER.error("[Commands] module '{}' failed to build its command tree", id, error);
                }
            });
            dispatcher.register(gated(root));
        });
    }

    /** Operators, and the owner of a singleplayer world even with cheats off. */
    public static boolean admin(CommandSourceStack source) {
        if (source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) return true;
        ServerPlayer player = source.getPlayer();
        return player != null && source.getServer().isSingleplayerOwner(player.nameAndId());
    }

    public static boolean admin(ServerPlayer player) {
        return admin(player.createCommandSourceStack());
    }

    static LiteralArgumentBuilder<CommandSourceStack> gated(LiteralArgumentBuilder<CommandSourceStack> root) {
        LiteralArgumentBuilder<CommandSourceStack> out = Commands.literal(root.getLiteral()).requires(root.getRequirement());
        if (root.getCommand() != null) out.executes(root.getCommand());
        for (CommandNode<CommandSourceStack> branch : root.getArguments()) {
            if (FOR_EVERYONE.contains(branch.getName())) { out.then(branch); continue; }
            var closed = branch.createBuilder().requires(branch.getRequirement().and(KoperCommands::admin));
            for (CommandNode<CommandSourceStack> child : branch.getChildren()) closed.then(child);
            out.then(closed);
        }
        return out;
    }

    public static synchronized void register(
        String moduleId,
        Consumer<LiteralArgumentBuilder<CommandSourceStack>> contributor
    ) {
        if (moduleId == null || moduleId.isBlank() || contributor == null)
            throw new IllegalArgumentException("command contributor needs an id and builder");
        if (PARTS.putIfAbsent(moduleId, contributor) != null)
            throw new IllegalStateException("command contributor already registered: " + moduleId);
    }
}
