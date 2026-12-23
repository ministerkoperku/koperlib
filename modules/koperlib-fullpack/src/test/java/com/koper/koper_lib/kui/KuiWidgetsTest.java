package com.koper.koper_lib.kui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KuiWidgetsTest {
    @Test
    void aSpareButtonIsNotThereUntilItHasAText() {
        List<KuiElement> parsed = KuiLayout.parse(new KuiJson().spareButton("c0", 0, 0, 100, 16).done());
        KuiWidgets widgets = new KuiWidgets("test:spare", parsed);
        widgets.layout(0, 0);
        KuiElement spare = parsed.getFirst();
        assertTrue(spare.gone());
        assertFalse(widgets.mouseClicked(10, 5));
        assertTrue(widgets.update("c0", "[ walk away ]"));
        assertFalse(spare.gone());
        assertTrue(spare.hit(10, 5));
    }

    @Test
    void serverReadoutCannotMoveTheSliderBeingDragged() {
        KuiElement power = slider("power", 0);
        KuiElement speed = slider("speed", 20);
        KuiWidgets widgets = new KuiWidgets("test:sliders", List.of(power, speed));
        widgets.layout(0, 0);

        assertTrue(widgets.mouseClicked(24, 5));
        assertTrue(widgets.mouseDragged(84));
        assertEquals(0.8f, power.value, 0.0001f);
        assertTrue(widgets.update("power", "0.2"));
        assertEquals(0.8f, power.value, 0.0001f, "a periodic readout must not undo the drag");

        assertTrue(widgets.update("speed", "0.6"));
        assertEquals(0.6f, speed.value, 0.0001f, "other controls must still receive updates");
        assertTrue(widgets.mouseDragged(54));
        assertEquals(0.5f, power.value, 0.0001f);
    }

    @Test
    void stateRefreshCannotUndoAnActiveDrag() {
        KuiElement power = slider("power", 0);
        KuiWidgets widgets = new KuiWidgets("test:sliders", List.of(power));
        widgets.layout(0, 0);
        widgets.mouseClicked(24, 5);
        widgets.mouseDragged(104);

        widgets.applyState("{\"power\":\"0.2\"}");

        assertEquals(1f, power.value, 0.0001f);
    }

    @Test
    void idleSliderStillAcceptsAuthoritativeUpdates() {
        KuiElement power = slider("power", 0);
        KuiWidgets widgets = new KuiWidgets("test:sliders", List.of(power));
        widgets.update("power", "0.35");
        assertEquals(0.35f, power.value, 0.0001f);
        widgets.applyState("{\"power\":\"0.75\"}");
        assertEquals(0.75f, power.value, 0.0001f);
    }

    @Test
    void dragOutsideTrackClampsAndKeepsDiscreteSteps() {
        KuiElement power = slider("power", 0);
        power.min = 0;
        power.max = 10;
        power.step = 2;
        KuiWidgets widgets = new KuiWidgets("test:sliders", List.of(power));
        widgets.layout(0, 0);
        widgets.mouseClicked(24, 5);
        widgets.mouseDragged(59);
        assertEquals(0.6f, power.value, 0.0001f);
        widgets.mouseDragged(-100);
        assertEquals(0f, power.value, 0.0001f);
        widgets.mouseDragged(200);
        assertEquals(1f, power.value, 0.0001f);
    }

    // owner 2026-11-17: the lift's schematic list jumped back to the selected row on every refresh,
    // nothing below it could be scrolled to
    @Test
    void repeatedSelectionDoesNotSnapTheListBack() {
        KuiElement list = new KuiElement();
        list.type = "list";
        list.id = "schematics";
        list.w = 100;
        list.h = 28; // two rows
        KuiWidgets widgets = new KuiWidgets("test:list", List.of(list));
        widgets.layout(0, 0);
        assertTrue(widgets.update("schematics", KuiPoke.OPTIONS_PREFIX + "a\u001fb\u001fc\u001fd\u001fe"));
        assertTrue(widgets.update("schematics", "a"));
        assertTrue(widgets.mouseScrolled(10, 5, -1));
        assertTrue(widgets.mouseScrolled(10, 5, -1));
        assertEquals(2, list.scroll);
        widgets.update("schematics", "a");
        assertEquals(2, list.scroll, "the same selection again must not scroll the list");
        widgets.update("schematics", "e");
        assertEquals(3, list.scroll, "a new selection still scrolls into view");
    }

    private static KuiElement slider(String id, int y) {
        KuiElement e = new KuiElement();
        e.type = "slider";
        e.id = id;
        e.y = y;
        e.w = 108;
        e.h = 14;
        return e;
    }
}
