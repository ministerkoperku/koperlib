package com.koper.koper_lib.kodel;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

class KodelTexturesTest {

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("mod", path);
    }

    @Test
    void textureNamedAfterTheModelIsItsOwnSkin() {
        assertTrue(KodelTextures.ownSkin("craftbot", id("textures/craftbot.png")));
        assertTrue(KodelTextures.ownSkin("haybot", id("textures/entity/haybot.png")));
        assertTrue(KodelTextures.ownSkin("sledgehammer", id("textures/item/sledgehammer_model.png")));
        assertTrue(KodelTextures.ownSkin("Kapoka", id("textures/entity/kapoka.png")));
        assertTrue(KodelTextures.ownSkin("bots/haybot", id("textures/entity/haybot.png")));
        assertTrue(KodelTextures.ownSkin("haybot", null));
    }

    @Test
    void differentlyNamedTextureIsAVariantSkin() {
        assertFalse(KodelTextures.ownSkin("drill", id("textures/drill_l2.png")));
        assertFalse(KodelTextures.ownSkin("fine_armor_helmet", id("textures/entity/fine_armor.png")));
    }
}
