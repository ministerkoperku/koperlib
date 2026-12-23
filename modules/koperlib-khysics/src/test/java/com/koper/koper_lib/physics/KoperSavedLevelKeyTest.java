package com.koper.koper_lib.physics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// bodies are saved under "world name/dimension", and the name changes when the world is renamed
class KoperSavedLevelKeyTest {
    @Test
    void theDimensionDecidesWhateverTheWorldWasCalled() {
        assertTrue(KoperPhys.sameDimension("Old name/minecraft:overworld", "minecraft:overworld"));
        assertTrue(KoperPhys.sameDimension("a/b: c/minecraft:overworld", "minecraft:overworld"));
        assertTrue(KoperPhys.sameDimension("w/pack:space/moon", "pack:space/moon"));
        assertFalse(KoperPhys.sameDimension("w/minecraft:the_nether", "minecraft:overworld"));
        assertFalse(KoperPhys.sameDimension("w/notminecraft:overworld", "minecraft:overworld"));
        assertFalse(KoperPhys.sameDimension("w/pack:space/moon", "pack:moon"));
    }
}
