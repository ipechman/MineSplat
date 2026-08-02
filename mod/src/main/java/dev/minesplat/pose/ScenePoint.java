package dev.minesplat.pose;

/** A sparse scene point with colour, written to {@code points3D.txt}. */
public record ScenePoint(double x, double y, double z, int r, int g, int b) {

    public ScenePoint {
        r = clampChannel(r);
        g = clampChannel(g);
        b = clampChannel(b);
    }

    /** Unpacks a 0xRRGGBB integer, the form Minecraft's map colours come in. */
    public static ScenePoint fromPackedRgb(double x, double y, double z, int packed) {
        return new ScenePoint(x, y, z, (packed >> 16) & 0xFF, (packed >> 8) & 0xFF, packed & 0xFF);
    }

    private static int clampChannel(int value) {
        return Math.max(0, Math.min(255, value));
    }
}
