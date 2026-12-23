package com.koper.koper_lib.kui;

record KuiViewport(int height, int contentTop, int viewportHeight, int maxScroll) {
    static KuiViewport fit(int screenHeight, int authoredHeight, int contentHeight) {
        int header = 18;
        int height = Math.min(authoredHeight + header, Math.max(header + 4, screenHeight - 8));
        int viewport = height - header - 2;
        return new KuiViewport(height, header, viewport, Math.max(0, contentHeight - viewport));
    }
}
