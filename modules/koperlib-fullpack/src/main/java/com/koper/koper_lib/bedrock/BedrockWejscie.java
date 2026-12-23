package com.koper.koper_lib.bedrock;

import com.google.gson.JsonObject;
import net.minecraft.world.entity.player.Input;

final class BedrockWejscie {
    private BedrockWejscie() {}

    static JsonObject snapshot(Input input) {
        JsonObject move = new JsonObject();
        move.addProperty("x", (input.left() ? 1 : 0) - (input.right() ? 1 : 0));
        move.addProperty("y", (input.forward() ? 1 : 0) - (input.backward() ? 1 : 0));
        JsonObject out = new JsonObject();
        out.add("move", move);
        out.addProperty("jump", input.jump());
        out.addProperty("sneak", input.shift());
        return out;
    }
}
