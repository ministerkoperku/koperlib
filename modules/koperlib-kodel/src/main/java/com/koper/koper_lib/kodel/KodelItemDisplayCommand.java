package com.koper.koper_lib.kodel;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.koper.koper_lib.KoperLib;
import com.koper.koper_lib.data.KoperItemData;
import com.koper.koper_lib.loader.ContentRegistry;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.resources.Identifier;

/**
 * {@code /kodelitem}: place the held .kodel item in hand, on the ground, in the gui... live, the way
 * Blockbench's display editor does for plain models. Every change reloads the resources and prints
 * the item json's {@code display} block, click it to copy, paste it into the item json.
 *
 * <pre>
 * /kodelitem display &lt;context&gt; rotation|translation|scale &lt;x&gt; &lt;y&gt; &lt;z&gt;
 * /kodelitem display &lt;context&gt; reset
 * /kodelitem show
 * </pre>
 * Contexts: thirdperson_righthand, thirdperson_lefthand, firstperson_righthand,
 * firstperson_lefthand, gui, ground, fixed, head.
 */
final class KodelItemDisplayCommand {
    private KodelItemDisplayCommand() {}

    private static final String[] CONTEXTS = {"thirdperson_righthand", "thirdperson_lefthand", "firstperson_righthand",
        "firstperson_lefthand", "gui", "ground", "fixed", "head"};
    private static final String[] PARTS = {"rotation", "translation", "scale"};

    static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var display = ClientCommands.literal("display");
            for (String context : CONTEXTS) {
                var c = ClientCommands.literal(context);
                for (String part : PARTS)
                    c.then(ClientCommands.literal(part)
                        .then(ClientCommands.argument("x", FloatArgumentType.floatArg())
                            .then(ClientCommands.argument("y", FloatArgumentType.floatArg())
                                .then(ClientCommands.argument("z", FloatArgumentType.floatArg())
                                    .executes(ctx -> set(ctx, context, part))))));
                c.then(ClientCommands.literal("reset").executes(ctx -> reset(ctx, context)));
                display.then(c);
            }
            dispatcher.register(ClientCommands.literal("kodelitem")
                .then(display)
                .then(ClientCommands.literal("show").executes(ctx -> {
                    Held held = held(ctx.getSource());
                    return held == null ? 0 : show(ctx.getSource(), held);
                })));
        });
    }

    private record Held(Identifier id, KoperItemData data) {}

    private static Held held(FabricClientCommandSource source) {
        var player = Minecraft.getInstance().player;
        var stack = player == null ? null : player.getMainHandItem();
        if (stack == null || stack.isEmpty()) {
            source.sendError(Component.literal("[kodelitem] hold the item in your main hand"));
            return null;
        }
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        KoperItemData data = ContentRegistry.getAllItemData().get(id);
        if (data == null || data.model == null || !"model".equals(data.itemDisplay)) {
            source.sendError(Component.literal("[kodelitem] " + id + " is not a pack item drawn by its .kodel (\"item_display\": \"model\")"));
            return null;
        }
        return new Held(id, data);
    }

    private static int set(CommandContext<FabricClientCommandSource> ctx, String context, String part) {
        Held held = held(ctx.getSource());
        if (held == null) return 0;
        JsonArray v = new JsonArray();
        v.add(FloatArgumentType.getFloat(ctx, "x"));
        v.add(FloatArgumentType.getFloat(ctx, "y"));
        v.add(FloatArgumentType.getFloat(ctx, "z"));
        if (held.data.display == null) held.data.display = new JsonObject();
        if (!held.data.display.has(context)) held.data.display.add(context, new JsonObject());
        held.data.display.getAsJsonObject(context).add(part, v);
        return apply(ctx.getSource(), held);
    }

    private static int reset(CommandContext<FabricClientCommandSource> ctx, String context) {
        Held held = held(ctx.getSource());
        if (held == null) return 0;
        if (held.data.display != null) held.data.display.remove(context);
        return apply(ctx.getSource(), held);
    }

    private static int apply(FabricClientCommandSource source, Held held) {
        KoperLib.VIRTUAL_PACK.addGeoItemModel(held.id, held.data.itemBase, held.data.display);
        Minecraft.getInstance().reloadResourcePacks();
        return show(source, held);
    }

    private static int show(FabricClientCommandSource source, Held held) {
        JsonObject out = new JsonObject();
        out.add("display", held.data.display == null ? new JsonObject() : held.data.display);
        String json = new GsonBuilder().create().toJson(out);
        String body = json.substring(1, json.length() - 1);
        source.sendFeedback(Component.literal("[kodelitem] " + held.id + " (click to copy): ").withStyle(ChatFormatting.GOLD)
            .append(Component.literal(body).withStyle(s -> s.withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent.CopyToClipboard(body))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal("copy, then paste into the item json"))))));
        return 1;
    }
}
