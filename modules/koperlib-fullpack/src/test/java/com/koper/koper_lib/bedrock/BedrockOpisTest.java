package com.koper.koper_lib.bedrock;

import com.mojang.serialization.JsonOps;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.*;

class BedrockOpisTest {
    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void translatedLoreStaysAComponent() {
        var line = BedrockPytajnik.opis("{\"text\":\"\",\"extra\":[{\"translate\":\"example.lore.mastery\"},{\"text\":\" 5\"}]}");
        assertEquals("example.lore.mastery 5", line.getString());
        String encoded = ComponentSerialization.CODEC.encodeStart(JsonOps.INSTANCE, line).getOrThrow().toString();
        assertTrue(encoded.contains("\"translate\":\"example.lore.mastery\""), encoded);
    }

    @Test
    void inventoryReadWritePreservesTranslationKeys() {
        Component original = Component.empty().append(Component.translatable("example.lore.mastery"))
            .append(Component.literal(" 5"));
        String exported = BedrockPytajnik.opisJson(original);
        assertEquals(original, BedrockPytajnik.opis(exported));
        assertEquals("plain", BedrockPytajnik.opisJson(Component.literal("plain")));
    }

    @Test
    void stackBridgePreservesStructuredLore() {
        var bow = net.minecraft.world.item.Items.BOW.builtInRegistryHolder();
        // Unit tests have no datapack reload to bind default item components.
        if (!bow.areComponentsBound()) bow.bindComponents(net.minecraft.core.component.DataComponents.COMMON_ITEM_COMPONENTS);
        var item = new com.google.gson.JsonObject();
        item.addProperty("typeId", "minecraft:bow");
        item.addProperty("amount", 1);
        var lore = new com.google.gson.JsonArray();
        lore.add("{\"text\":\"\",\"extra\":[{\"translate\":\"example.lore.mastery\"},{\"text\":\" 5\"}]}");
        item.add("lore", lore);
        var first = BedrockPytajnik.stackOf(item);
        var second = BedrockPytajnik.stackOf(BedrockPytajnik.itemJson(first));
        var originalLore = first.get(net.minecraft.core.component.DataComponents.LORE);
        assertNotNull(originalLore);
        assertEquals("example.lore.mastery 5", originalLore.lines().getFirst().getString());
        assertEquals(originalLore, second.get(net.minecraft.core.component.DataComponents.LORE));
    }

    @Test
    void ordinaryLoreRemainsLiteral() {
        for (String line : new String[] {"§aPower 5", "{unfinished", "[not json]", "{\"unknown\":\"value\"}"}) {
            assertEquals(line, BedrockPytajnik.opis(line).getString());
        }
    }
}
