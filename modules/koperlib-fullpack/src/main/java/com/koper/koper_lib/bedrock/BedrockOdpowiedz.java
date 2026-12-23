package com.koper.koper_lib.bedrock;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.function.BiConsumer;

final class BedrockOdpowiedz {
    private BedrockOdpowiedz() {}

    static void commands(JsonObject node, BiConsumer<String, String> run) {
        if (node.get("run_command") instanceof JsonObject legacy) response(legacy, run);
        if (node.get("queue_command") instanceof JsonObject queued) response(queued, run);
    }

    private static void response(JsonObject response, BiConsumer<String, String> run) {
        if (response == null || !response.has("command")) return;
        String target = response.has("target") ? response.get("target").getAsString() : "self";
        JsonElement command = response.get("command");
        if (command.isJsonArray()) command.getAsJsonArray().forEach(c -> run.accept(target, c.getAsString()));
        else run.accept(target, command.getAsString());
    }
}
