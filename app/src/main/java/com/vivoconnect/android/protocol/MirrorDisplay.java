package com.vivoconnect.android.protocol;

/**
 * Pure-JVM aspect-fit (letterbox) geometry for full-screen mirroring.
 * The SurfaceView occupies the computed rectangle so video is never stretched;
 * touches outside the letterbox are ignored and touches inside are mapped back
 * to normalized source coordinates.
 */
public final class MirrorDisplay {
    private MirrorDisplay() {}

    /** Returns int[]{left, top, width, height} of the fitted video rectangle. */
    public static int[] fitRect(int viewW, int viewH, int srcW, int srcH) {
        if (viewW <= 0 || viewH <= 0) return new int[]{0, 0, 0, 0};
        int w = srcW > 0 ? srcW : viewW;
        int h = srcH > 0 ? srcH : viewH;
        double scale = Math.min((double) viewW / w, (double) viewH / h);
        int outW = Math.max(1, (int) Math.round(w * scale));
        int outH = Math.max(1, (int) Math.round(h * scale));
        int left = (viewW - outW) / 2;
        int top = (viewH - outH) / 2;
        return new int[]{left, top, outW, outH};
    }

    /**
     * Convert a touch inside the full-screen container into normalized source coordinates.
     * Returns null when the point lies outside the fitted video (letterbox area).
     */
    public static double[] toSourceCoords(double x, double y,
                                          int viewW, int viewH, int srcW, int srcH) {
        int[] r = fitRect(viewW, viewH, srcW, srcH);
        if (r[2] <= 0 || r[3] <= 0) return null;
        if (x < r[0] || x > r[0] + r[2] || y < r[1] || y > r[1] + r[3]) return null;
        double relX = (x - r[0]) / r[2];
        double relY = (y - r[1]) / r[3];
        return new double[]{
            Math.max(0.0, Math.min(1.0, relX)),
            Math.max(0.0, Math.min(1.0, relY))
        };
    }
}
