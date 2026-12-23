package com.koper.koper_lib.bedrock;

import com.google.gson.JsonObject;

import java.util.function.Consumer;
import java.util.function.ToIntFunction;

final class BedrockZegar {
    private JsonObject timer;
    private int[] remaining;

    void update(JsonObject timer) {
        // Group changes replace the component; unrelated changes keep the same clock.
        if (this.timer != timer) remaining = null;
        this.timer = timer;
    }

    void tick(ToIntFunction<JsonObject> duration, Consumer<JsonObject> fire) {
        JsonObject current = timer;
        if (current == null) return;
        if (remaining == null) remaining = new int[] {duration.applyAsInt(current)};
        int[] left = remaining;
        if (--left[0] <= 0) {
            if (current.get("time_down_event") instanceof JsonObject down) fire.accept(down);
            left[0] = !current.has("looping") || current.get("looping").getAsBoolean()
                ? duration.applyAsInt(current) : Integer.MAX_VALUE;
        }
    }
}
