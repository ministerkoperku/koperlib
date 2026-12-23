package com.koper.koper_lib.kodel.bedrock;

import net.minecraft.world.entity.EquipmentSlot;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BrHandSlotTest {
    private EquipmentSlot querySlot(String argument) throws Exception {
        var args = BrPytania.args(argument);
        var slot = BrPytania.class.getDeclaredMethod("slot", String.class);
        slot.setAccessible(true);
        return (EquipmentSlot) slot.invoke(null, args.isEmpty() ? "" : String.valueOf(args.getFirst()));
    }

    @Test
    void numericEquippedItemQueriesDistinguishBothHands() throws Exception {
        assertEquals(EquipmentSlot.MAINHAND, querySlot(""));
        assertEquals(EquipmentSlot.MAINHAND, querySlot("0"));
        assertEquals(EquipmentSlot.OFFHAND, querySlot("1"));
        assertEquals(EquipmentSlot.OFFHAND, querySlot("1.0"));
    }

    @Test
    void namedSlotsKeepTheirMeaning() throws Exception {
        assertEquals(EquipmentSlot.MAINHAND, querySlot("'slot.weapon.mainhand'"));
        assertEquals(EquipmentSlot.OFFHAND, querySlot("'slot.weapon.offhand'"));
        assertEquals(EquipmentSlot.CHEST, querySlot("'slot.armor.chest'"));
    }
}
