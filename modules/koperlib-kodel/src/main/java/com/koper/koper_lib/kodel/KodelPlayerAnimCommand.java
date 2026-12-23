package com.koper.koper_lib.kodel;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

/**
 * {@code /kodelanim}: try a player animation on yourself while making it. Client side only, nobody
 * else sees it. {@code reload} reads every .kodel again from disk, so an export from Blockbench
 * shows without restarting or reloading resource packs.
 *
 * <pre>
 * /kodelanim play &lt;model&gt; &lt;clip&gt; [once|loop|hold]
 * /kodelanim stop
 * /kodelanim clips &lt;model&gt;
 * /kodelanim reload
 * </pre>
 */
final class KodelPlayerAnimCommand {
    private KodelPlayerAnimCommand() {}

    static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
            ClientCommands.literal("kodelanim")
                .then(ClientCommands.literal("play")
                    .then(ClientCommands.argument("model", StringArgumentType.word())
                        .then(ClientCommands.argument("clip", StringArgumentType.word())
                            .suggests((ctx, builder) -> {
                                KodelBook.Entry entry = KodelBook.get(StringArgumentType.getString(ctx, "model"));
                                if (entry != null) entry.clips().stream()
                                    .map(c -> c.name.replaceAll("_(fp|tp)$", "")).distinct().forEach(builder::suggest);
                                return builder.buildFuture();
                            })
                            .executes(ctx -> play(ctx, KodelPlayerAnims.LOOP))
                            .then(ClientCommands.literal("once").executes(ctx -> play(ctx, KodelPlayerAnims.ONCE)))
                            .then(ClientCommands.literal("loop").executes(ctx -> play(ctx, KodelPlayerAnims.LOOP)))
                            .then(ClientCommands.literal("hold").executes(ctx -> play(ctx, KodelPlayerAnims.HOLD))))))
                .then(ClientCommands.literal("stop").executes(ctx -> {
                    var player = ctx.getSource().getPlayer();
                    KodelPlayerAnim.play(player.getId(), "", "", 0);
                    return say(ctx.getSource(), "stopped");
                }))
                .then(ClientCommands.literal("clips")
                    .then(ClientCommands.argument("model", StringArgumentType.word()).executes(ctx -> {
                        String model = StringArgumentType.getString(ctx, "model");
                        KodelBook.Entry entry = KodelBook.get(model);
                        if (entry == null) return fail(ctx.getSource(), "no " + model + ".kodel in any enabled pack");
                        return say(ctx.getSource(), model + ": " + String.join(", ",
                            entry.clips().stream().map(c -> c.name + " (" + c.length + " s" + (c.loop ? ", loop" : "") + ")").toList()));
                    })))
                .then(ClientCommands.literal("reload").executes(ctx -> {
                    KodelBook.clear();
                    KodelTextures.clear();
                    KodelPlayerAnim.clear();
                    return say(ctx.getSource(), "models read again from disk");
                }))));
    }

    private static int play(CommandContext<FabricClientCommandSource> ctx, int mode) {
        String model = StringArgumentType.getString(ctx, "model");
        String clip = StringArgumentType.getString(ctx, "clip");
        KodelBook.Entry entry = KodelBook.get(model);
        if (entry == null) return fail(ctx.getSource(), "no " + model + ".kodel in any enabled pack");
        if (entry.clip(clip) == null && entry.clip(clip + KodelPlayerAnim.FP) == null && entry.clip(clip + KodelPlayerAnim.TP) == null)
            return fail(ctx.getSource(), model + " has no clip " + clip);
        KodelPlayerAnim.play(ctx.getSource().getPlayer().getId(), model, clip, mode);
        return say(ctx.getSource(), "playing " + model + " / " + clip + " (F5 to watch)");
    }

    private static int say(FabricClientCommandSource source, String text) {
        source.sendFeedback(Component.literal("[kodelanim] ").withStyle(ChatFormatting.GOLD)
            .append(Component.literal(text).withStyle(ChatFormatting.WHITE)));
        return 1;
    }

    private static int fail(FabricClientCommandSource source, String text) {
        source.sendError(Component.literal("[kodelanim] " + text));
        return 0;
    }
}
