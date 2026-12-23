package com.koper.koper_lib.bedrock;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BedrockOdpowiedzTest {
    @Test
    void legacyRunCommandExecutesEveryCommandAsSelfByDefault() {
        var event = JsonParser.parseString("""
            {"run_command":{"command":["say phase started","event entity @s sample:next"]}}
            """).getAsJsonObject();
        List<String> executed = new ArrayList<>();
        BedrockOdpowiedz.commands(event, (target, command) -> executed.add(target + ":" + command));
        assertEquals(List.of("self:say phase started", "self:event entity @s sample:next"), executed);
    }

    @Test
    void legacyRunCommandPreservesExplicitTargetAndSingleCommand() {
        var event = JsonParser.parseString("""
            {"run_command":{"target":"other","command":"say triggered"}}
            """).getAsJsonObject();
        List<String> executed = new ArrayList<>();
        BedrockOdpowiedz.commands(event, (target, command) -> executed.add(target + ":" + command));
        assertEquals(List.of("other:say triggered"), executed);
    }

    @Test
    void queueCommandKeepsItsTargetAndArrayOrder() {
        var event = JsonParser.parseString("""
            {"queue_command":{"target":"other","command":["say first","say second"]}}
            """).getAsJsonObject();
        List<String> executed = new ArrayList<>();
        BedrockOdpowiedz.commands(event, (target, command) -> executed.add(target + ":" + command));
        assertEquals(List.of("other:say first", "other:say second"), executed);
    }
}
