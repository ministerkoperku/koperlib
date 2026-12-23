package com.koper.koper_lib.kui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KuiViewportTest {
    @Test void engineLayoutFitsBelowTheTitleWithoutPhantomScrolling() {
        var view = KuiViewport.fit(240, 170, 168);
        assertEquals(188, view.height());
        assertEquals(18, view.contentTop());
        assertEquals(168, view.viewportHeight());
        assertEquals(0, view.maxScroll());
    }

    @Test void tallContentKeepsItsFirstRowAndCanReachItsLastRow() {
        var view = KuiViewport.fit(240, 300, 300);
        assertEquals(232, view.height());
        assertEquals(18, view.contentTop());
        assertEquals(212, view.viewportHeight());
        assertEquals(88, view.maxScroll());
        assertEquals(300, view.viewportHeight() + view.maxScroll());
    }

    @Test void resizingCreatesOnlyTheScrollNeededForTheContent() {
        assertEquals(0, KuiViewport.fit(480, 170, 168).maxScroll());
        assertEquals(36, KuiViewport.fit(160, 170, 168).maxScroll());
    }
}
