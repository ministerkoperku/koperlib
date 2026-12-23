package com.koper.koper_lib.bedrock;

import com.google.gson.JsonObject;

final class BedrockStany {
    private BedrockStany() {}

    static String javaName(String name, JsonObject aliases) {
        return aliases != null && aliases.has(name) ? aliases.get(name).getAsString() : name;
    }

    static void mirror(JsonObject states, JsonObject aliases) {
        if (aliases == null) return;
        for (var alias : aliases.entrySet()) {
            String javaName = alias.getValue().getAsString();
            if (states.has(javaName) && !states.has(alias.getKey()))
                states.add(alias.getKey(), states.get(javaName));
        }
    }
}
