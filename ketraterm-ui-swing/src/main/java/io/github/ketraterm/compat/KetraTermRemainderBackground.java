package io.github.ketraterm.compat;

import java.awt.Color;
import java.awt.Graphics2D;

/**
 * Shares the last visible terminal row's per-column backgrounds with the
 * below-grid remainder area, so spare pixels after cell rounding blend into
 * the full-screen TUI background instead of showing the palette default.
 */
public final class KetraTermRemainderBackground {
    private static int baseColor;
    private static int remainderTop;
    private static int runCount;
    private static int[] runX = new int[0];
    private static int[] runW = new int[0];
    private static int[] runC = new int[0];

    private KetraTermRemainderBackground() {}

    public static void begin(int top, int maxRuns, int defaultColor) {
        baseColor = defaultColor;
        remainderTop = top;
        runCount = 0;
        if (runX.length < maxRuns) {
            runX = new int[maxRuns];
            runW = new int[maxRuns];
            runC = new int[maxRuns];
        }
    }

    public static void addRun(int x, int width, int argb) {
        if (runCount >= runX.length) return;
        runX[runCount] = x;
        runW[runCount] = width;
        runC[runCount] = argb;
        runCount++;
    }

    public static int getBaseColor(int fallback) {
        return baseColor == 0 ? fallback : baseColor;
    }

    public static int getRemainderTop() {
        return remainderTop;
    }

    public static int getRunCount() {
        return runCount;
    }

    public static int getRunX(int i) {
        return runX[i];
    }

    public static int getRunWidth(int i) {
        return runW[i];
    }

    public static int getRunColor(int i) {
        return runC[i];
    }

    /**
     * Paints the latest terminal row's full-height column backgrounds, extended
     * to the right edge. Used for resize previews and stale-frame backgrounds so
     * newly exposed areas show the TUI's own background instead of the palette default.
     */
    public static void fillBackground(Graphics2D g, int width, int height, int fallback) {
        int base = getBaseColor(fallback);
        g.setColor(new Color(base, true));
        g.fillRect(0, 0, width, height);
        int count = runCount;
        if (count <= 0) return;
        for (int i = 0; i < count; i++) {
            int color = runC[i];
            if (color == base) continue;
            g.setColor(new Color(color, true));
            g.fillRect(runX[i], 0, runW[i], height);
        }
        int lastX = runX[count - 1] + runW[count - 1];
        int lastColor = runC[count - 1];
        if (lastColor != base && lastX < width) {
            g.setColor(new Color(lastColor, true));
            g.fillRect(lastX, 0, width - lastX, height);
        }
    }
}
