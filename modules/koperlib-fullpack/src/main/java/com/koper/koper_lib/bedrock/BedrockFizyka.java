package com.koper.koper_lib.bedrock;

import com.google.gson.JsonObject;

import java.util.Set;

final class BedrockFizyka {
    static final String ORIGINAL_GRAVITY = "bgravity:";
    record Gravity(boolean noGravity, String originalTag) {}

    private BedrockFizyka() {}

    static Gravity gravity(JsonObject components, boolean current, Set<String> tags) {
        boolean original = current;
        if (tags.contains(ORIGINAL_GRAVITY + "false")) original = false;
        else if (tags.contains(ORIGINAL_GRAVITY + "true")) original = true;
        boolean managed = components.get("minecraft:physics") instanceof JsonObject
            || components.has("minecraft:projectile");
        return new Gravity(noGravity(components, original), managed ? ORIGINAL_GRAVITY + original : null);
    }

    static boolean noGravity(JsonObject components, boolean original) {
        // BedrockPocisk integrates projectile gravity itself.
        if (components.has("minecraft:projectile")) return true;
        if (components.get("minecraft:physics") instanceof JsonObject physics)
            return physics.has("has_gravity") && !physics.get("has_gravity").getAsBoolean();
        return original;
    }
}
