package com.koper.koper_lib.kui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KuiLabelColorTest {
    @Test void untintedTextFollowsTheActiveThemeInsteadOfUsingDarkInk() {
        KuiElement label = new KuiElement();
        int previous = KuiPaint.TITLE;
        try {
            KuiPaint.TITLE = 0xFFE7EBF2;
            assertEquals(0xFFE7EBF2, KuiPaint.labelColor(label));
            KuiPaint.TITLE = 0xFF171A1F;
            assertEquals(0xFF171A1F, KuiPaint.labelColor(label));
        } finally {
            KuiPaint.TITLE = previous;
        }
    }

    @Test void explicitPackColorsArePreserved() {
        KuiElement label = new KuiElement();
        label.color = 0xFF98C379;
        label.tinted = true;
        assertEquals(0xFF98C379, KuiPaint.labelColor(label));
    }

    @Test void secondaryAndAccentLabelsFollowTheirThemeRoles() {
        KuiElement label = new KuiElement();
        label.role = "muted";
        assertEquals(KuiPaint.MUTED, KuiPaint.labelColor(label));
        label.role = "accent";
        assertEquals(KuiPaint.BAR, KuiPaint.labelColor(label));
    }
}
