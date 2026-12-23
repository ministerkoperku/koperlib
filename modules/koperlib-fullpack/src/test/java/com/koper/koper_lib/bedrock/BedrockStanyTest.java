package com.koper.koper_lib.bedrock;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BedrockStanyTest {
    @Test
    void customStatesRoundTripWithoutLosingValueTypes() {
        JsonObject aliases = JsonParser.parseString("""
            {"test_ns:axis":"test_ns_axis", "test_ns:phase":"test_ns_phase", "test_ns:active":"test_ns_active"}
            """).getAsJsonObject();
        JsonObject javaStates = new JsonObject();
        javaStates.addProperty(BedrockStany.javaName("test_ns:axis", aliases), "x");
        javaStates.addProperty(BedrockStany.javaName("test_ns:phase", aliases), 5);
        javaStates.addProperty(BedrockStany.javaName("test_ns:active", aliases), true);
        BedrockStany.mirror(javaStates, aliases);
        assertEquals("x", javaStates.get("test_ns:axis").getAsString());
        assertEquals(5, javaStates.get("test_ns:phase").getAsInt());
        assertTrue(javaStates.getAsJsonPrimitive("test_ns:phase").isNumber());
        assertTrue(javaStates.getAsJsonPrimitive("test_ns:active").isBoolean());
        assertTrue(javaStates.get("test_ns:active").getAsBoolean());
        assertEquals("test_ns_axis", BedrockStany.javaName("test_ns_axis", aliases));
        assertEquals("unknown:state", BedrockStany.javaName("unknown:state", aliases));
    }

    @Test
    void statesWithoutMetadataStayUnchanged() {
        JsonObject states = JsonParser.parseString("{\"facing\":\"east\"}").getAsJsonObject();
        BedrockStany.mirror(states, null);
        assertEquals(1, states.size());
        assertEquals("facing", BedrockStany.javaName("facing", null));
    }
}
