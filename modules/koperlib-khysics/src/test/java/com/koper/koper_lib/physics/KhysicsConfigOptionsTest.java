package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.config.KoperConfigOptions;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class KhysicsConfigOptionsTest {
    @Test
    void everyFieldHasARow() {
        assertEquals(Set.of(), KhysicsConfigOptions.table().missing(KhysicsConfigOptions.UNUSED));
    }

    @Test
    void everyDefaultIsAValueItsRowTakes() {
        for (var option : KhysicsConfigOptions.table().all()) {
            Object initial = option.initial();
            switch (option.kind) {
                case TOGGLE -> assertInstanceOf(Boolean.class, initial, option.name);
                case CHOICE -> assertTrue(option.choices.contains(String.valueOf(initial)), option.name);
                case NUMBER -> assertEquals(initial, option.parse(option.show(initial)), option.name);
            }
        }
    }

    @Test
    void textThatIsNoValueIsRefused() {
        var table = KhysicsConfigOptions.table();
        assertNull(table.option("propellerReaction").parse("1.5"));
        assertNull(table.option("propellerReaction").parse("a lot"));
        assertNull(table.option("propellerReaction").parse("NaN"));
        assertNull(table.option("kontraFluidCellLimit").parse("2.5"));
        assertEquals(0.5f, table.option("propellerReaction").parse("0,5"));
        assertEquals(12, table.option("kontraFluidCellLimit").parse("12"));
    }

    @Test
    void aRowNamesARealField() {
        var options = new KoperConfigOptions<>(KhysicsConfig.class, KhysicsConfig::new, KhysicsConfig::new, () -> {});
        assertThrows(IllegalArgumentException.class, () -> options.toggle("noSuchOption", "", ""));
    }
}
