package com.koper.koper_lib.bedrock;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BedrockZegarTest {
    private static JsonObject timer(int ticks, boolean looping, String event) {
        JsonObject timer = JsonParser.parseString("{\"looping\":" + looping
            + ",\"time_down_event\":{\"event\":\"" + event + "\"}}").getAsJsonObject();
        timer.addProperty("ticks", ticks);
        return timer;
    }

    @Test
    void expiryStartsTheReplacementPhaseWithItsOwnDuration() {
        BedrockZegar clock = new BedrockZegar();
        JsonObject first = timer(20, true, "first"), second = timer(2, true, "second");
        List<String> fired = new ArrayList<>();
        clock.update(first);
        for (int tick = 0; tick < 22; tick++) {
            clock.tick(t -> t.get("ticks").getAsInt(), event -> {
                String name = event.get("event").getAsString();
                fired.add(name);
                if (name.equals("first")) clock.update(second);
            });
            if (tick == 20) assertEquals(List.of("first"), fired);
        }
        assertEquals(List.of("first", "second"), fired);
    }

    @Test
    void oneShotExpiryDoesNotFreezeItsReplacement() {
        BedrockZegar clock = new BedrockZegar();
        JsonObject first = timer(1, false, "first"), second = timer(2, false, "second");
        List<String> fired = new ArrayList<>();
        clock.update(first);
        for (int tick = 0; tick < 10; tick++) clock.tick(t -> t.get("ticks").getAsInt(), event -> {
            String name = event.get("event").getAsString();
            fired.add(name);
            if (name.equals("first")) clock.update(second);
        });
        assertEquals(List.of("first", "second"), fired);
    }

    @Test
    void unrelatedComponentApplicationPreservesTheCurrentCountdown() {
        BedrockZegar clock = new BedrockZegar();
        JsonObject timer = timer(3, true, "elapsed");
        List<String> fired = new ArrayList<>();
        clock.update(timer);
        for (int tick = 0; tick < 3; tick++) {
            clock.update(timer);
            clock.tick(t -> t.get("ticks").getAsInt(), event -> fired.add(event.get("event").getAsString()));
        }
        assertEquals(List.of("elapsed"), fired);
    }
}
