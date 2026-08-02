package dev.minesplat.pose;

/**
 * Pinhole intrinsics in pixels.
 *
 * <p>Always derived from the projection matrix Minecraft actually rendered with, never from the
 * {@code fov} value in {@code options.txt}. That setting's encoding is ambiguous across versions
 * (a normalized slider in some, degrees in others), and any mod or status effect that alters the
 * projection would silently invalidate it. Inverting the real matrix is exact by construction.
 */
public record Intrinsics(double fx, double fy, double cx, double cy, int width, int height) {

    /**
     * Recovers intrinsics from an OpenGL-style perspective matrix.
     *
     * <p>Element names follow JOML's {@code mCOLUMN_ROW} convention, so {@code m20} is column 2 of
     * row 0 -- the horizontal principal-point offset, which is zero for a centred frustum but is
     * honoured here so off-centre projections still export correctly.
     */
    public static Intrinsics fromProjection(double m00, double m11, double m20, double m21,
                                            int width, int height) {
        double halfW = width / 2.0;
        double halfH = height / 2.0;
        return new Intrinsics(
            halfW * m00,
            halfH * m11,
            halfW * (1.0 - m20),
            halfH * (1.0 + m21),
            width,
            height
        );
    }

    /**
     * Intrinsics for an image downscaled by an integer factor.
     *
     * <p>Every term scales uniformly, principal point included. Forgetting to scale {@code cx/cy}
     * is the classic downscaling bug: focal length looks right, but the optical centre sits in the
     * wrong place and the whole reconstruction shears.
     */
    public Intrinsics downscaled(int factor) {
        if (factor <= 1) {
            return this;
        }
        return new Intrinsics(
            fx / factor,
            fy / factor,
            cx / factor,
            cy / factor,
            width / factor,
            height / factor
        );
    }

    /** Vertical field of view in degrees, for cross-checking against the in-game setting. */
    public double verticalFovDegrees() {
        return Math.toDegrees(2.0 * Math.atan(height / (2.0 * fy)));
    }

    /** COLMAP {@code PINHOLE} parameter list: fx, fy, cx, cy. */
    public double[] colmapParams() {
        return new double[] { fx, fy, cx, cy };
    }

    /** True when another frame's intrinsics differ enough to need a separate COLMAP camera entry. */
    public boolean matches(Intrinsics other) {
        double eps = 1.0e-4;
        return width == other.width
            && height == other.height
            && Math.abs(fx - other.fx) < eps
            && Math.abs(fy - other.fy) < eps
            && Math.abs(cx - other.cx) < eps
            && Math.abs(cy - other.cy) < eps;
    }
}
