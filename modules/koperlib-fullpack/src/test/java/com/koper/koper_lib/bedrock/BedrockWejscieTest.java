package com.koper.koper_lib.bedrock;

import net.minecraft.world.entity.player.Input;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BedrockWejscieTest {
    @Test
    void reportsMovementAndHeldActions() {
        var leftForward = BedrockWejscie.snapshot(new Input(true, false, true, false, true, false, false));
        assertEquals(1, leftForward.getAsJsonObject("move").get("x").getAsInt());
        assertEquals(1, leftForward.getAsJsonObject("move").get("y").getAsInt());
        assertTrue(leftForward.get("jump").getAsBoolean());
        assertFalse(leftForward.get("sneak").getAsBoolean());
        var rightBack = BedrockWejscie.snapshot(new Input(false, true, false, true, false, true, false));
        assertEquals(-1, rightBack.getAsJsonObject("move").get("x").getAsInt());
        assertEquals(-1, rightBack.getAsJsonObject("move").get("y").getAsInt());
        assertFalse(rightBack.get("jump").getAsBoolean());
        assertTrue(rightBack.get("sneak").getAsBoolean());
    }

    @Test
    void oppositeDirectionsCancelWithoutSuppressingActions() {
        var input = BedrockWejscie.snapshot(new Input(true, true, true, true, true, true, false));
        assertEquals(0, input.getAsJsonObject("move").get("x").getAsInt());
        assertEquals(0, input.getAsJsonObject("move").get("y").getAsInt());
        assertTrue(input.get("jump").getAsBoolean());
        assertTrue(input.get("sneak").getAsBoolean());
    }
}
