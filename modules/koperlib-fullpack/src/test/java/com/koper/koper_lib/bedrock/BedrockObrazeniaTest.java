package com.koper.koper_lib.bedrock;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BedrockObrazeniaTest {
    @Test
    void meleeCauseMatchesTheBehaviorPackShieldTrigger() {
        assertEquals("entity_attack", BedrockObrazenia.componentCause("entityAttack"));
    }

    @Test
    void compoundCausesUseComponentNames() {
        assertEquals("fire_tick", BedrockObrazenia.componentCause("fireTick"));
        assertEquals("block_explosion", BedrockObrazenia.componentCause("blockExplosion"));
        assertEquals("entity_explosion", BedrockObrazenia.componentCause("entityExplosion"));
        assertEquals("falling_block", BedrockObrazenia.componentCause("fallingBlock"));
        assertEquals("fly_into_wall", BedrockObrazenia.componentCause("flyIntoWall"));
        assertEquals("sonic_boom", BedrockObrazenia.componentCause("sonicBoom"));
    }

    @Test
    void simpleAndAlreadyNormalizedCausesKeepTheirNames() {
        assertEquals("projectile", BedrockObrazenia.componentCause("projectile"));
        assertEquals("fall", BedrockObrazenia.componentCause("fall"));
        assertEquals("entity_attack", BedrockObrazenia.componentCause("entity_attack"));
    }
}
