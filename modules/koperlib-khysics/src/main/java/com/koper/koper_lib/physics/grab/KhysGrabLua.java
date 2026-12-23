package com.koper.koper_lib.physics.grab;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonPrimitive;
import com.koper.koper_lib.api.LuaModuleContext;
import com.koper.koper_lib.physics.query.KontraRay;
import com.koper.koper_lib.scripting.LuaAddonRegistry;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// koper.grab: the grab key's hold, for a pack's item. a gravity gun is a few lines of Lua on top.
// a grab a script started belongs to the item in hand then: switching away from it lets go
public final class KhysGrabLua {
    private KhysGrabLua() {}

    private static final Map<UUID, Item> BY_ITEM = new ConcurrentHashMap<>();

    public static void register() {
        LuaAddonRegistry.register("grab", m -> m
            .function("start", KhysGrabLua::start)
            .function("held", KhysGrabLua::held)
            .function("let_go", (ctx, a) -> act(ctx, a, KhysGrab::stop))
            .function("throw", (ctx, a) -> act(ctx, a, KhysGrab::throwHeld))
            .function("pocket", KhysGrabLua::pocket)
            .function("reach", (ctx, a) -> tune(ctx, a, KhysGrab::reach, KhysGrab::setReach))
            .function("strength", (ctx, a) -> tune(ctx, a, KhysGrab::strength, KhysGrab::setStrength))
            .function("grip", KhysGrabLua::grip));
        ServerTickEvents.END_SERVER_TICK.register(KhysGrabLua::tick);
    }

    // start(player): grabs the body under the crosshair, within the player's reach. nil when held,
    // else why not
    private static JsonElement start(LuaModuleContext ctx, JsonArray a) {
        ServerPlayer player = player(ctx, a);
        if (player == null) return new JsonPrimitive("No player");
        // a right click on a body runs the item inside that body's grid context; the ray and the grab
        // are world things and must not see the body's cells as the world
        String why = com.koper.koper_lib.physics.KontraGridContext.outside(() -> {
            var eye = player.getEyePosition();
            var to = eye.add(player.getLookAngle().scale(player.blockInteractionRange() + 1.0));
            KontraRay.Hit hit = KontraRay.clip((ServerLevel) player.level(), eye, to);
            return hit == null ? "Nothing to grab" : KhysGrab.start(player, hit.kontraId(), hit.getLocation());
        });
        com.koper.koper_lib.coremod.KoperCore.LOGGER.debug("[KhysGrabLua] start by {}: {}", player.getScoreboardName(), why == null ? "held" : why);
        if (why != null) return new JsonPrimitive(why);
        KhysGrab.setKeep(player, true);
        BY_ITEM.put(player.getUUID(), player.getMainHandItem().getItem());
        return JsonNull.INSTANCE;
    }

    // held(player): the id of the body in hand, or nil
    private static JsonElement held(LuaModuleContext ctx, JsonArray a) {
        ServerPlayer player = player(ctx, a);
        if (player == null || !KhysGrab.holding(player)) return JsonNull.INSTANCE;
        return new JsonPrimitive(KhysGrab.heldBody(player));
    }

    // reach(player [, value]) / strength(player [, value]): read, or set and read back the clamped
    // value. nil when nothing is held
    private static JsonElement tune(LuaModuleContext ctx, JsonArray a,
                                    java.util.function.ToDoubleFunction<ServerPlayer> get,
                                    java.util.function.ToDoubleBiFunction<ServerPlayer, Double> set) {
        ServerPlayer player = player(ctx, a);
        if (player == null || !KhysGrab.holding(player)) return JsonNull.INSTANCE;
        boolean setting = a.size() > 1 && a.get(1).isJsonPrimitive() && a.get(1).getAsJsonPrimitive().isNumber();
        return new JsonPrimitive(setting ? set.applyAsDouble(player, a.get(1).getAsDouble()) : get.applyAsDouble(player));
    }

    // grip(player): {body, x, y, z}, the held point in the body's own frame. what a KFX "body" anchor takes
    private static JsonElement grip(LuaModuleContext ctx, JsonArray a) {
        ServerPlayer player = player(ctx, a);
        if (player == null) return JsonNull.INSTANCE;
        var local = KhysGrab.gripLocal(player);
        if (local == null) return JsonNull.INSTANCE;
        var out = new com.google.gson.JsonObject();
        out.addProperty("body", KhysGrab.heldBody(player));
        out.addProperty("x", local.x);
        out.addProperty("y", local.y);
        out.addProperty("z", local.z);
        return out;
    }

    private static JsonElement pocket(LuaModuleContext ctx, JsonArray a) {
        ServerPlayer player = player(ctx, a);
        if (player == null) return new JsonPrimitive("No player");
        String why = KhysGrab.pocket(player);
        if (why == null) BY_ITEM.remove(player.getUUID());
        return why == null ? JsonNull.INSTANCE : new JsonPrimitive(why);
    }

    private static JsonElement act(LuaModuleContext ctx, JsonArray a, java.util.function.Consumer<ServerPlayer> action) {
        ServerPlayer player = player(ctx, a);
        if (player != null) {
            action.accept(player);
            BY_ITEM.remove(player.getUUID());
        }
        return JsonNull.INSTANCE;
    }

    private static void tick(MinecraftServer server) {
        if (BY_ITEM.isEmpty()) return;
        BY_ITEM.entrySet().removeIf(e -> {
            ServerPlayer player = server.getPlayerList().getPlayer(e.getKey());
            if (player == null || !KhysGrab.holding(player)) return true;
            if (player.getMainHandItem().getItem() == e.getValue()) return false;
            KhysGrab.stop(player);
            return true;
        });
    }

    private static ServerPlayer player(LuaModuleContext ctx, JsonArray a) {
        return a.isEmpty() ? null : ctx.player(a.get(0));
    }
}
