package dev.minesplat.pose;

/**
 * A camera station in Minecraft world coordinates.
 *
 * @param yaw   degrees, 0 = facing south (+Z), increasing toward west
 * @param pitch degrees, positive looking down
 */
public record Pose(double x, double y, double z, double yaw, double pitch) {

    /** Guards against the pitch = +/-90 pole; the rig never needs a perfectly vertical view. */
    public static final double MAX_PITCH = 89.0;

    public Pose {
        pitch = Math.max(-MAX_PITCH, Math.min(MAX_PITCH, pitch));
        yaw = wrapDegrees(yaw);
    }

    public double[] centre() {
        return new double[] { x, y, z };
    }

    /** COLMAP {@code [qw, qx, qy, qz, tx, ty, tz]} for this pose. */
    public double[] toColmap() {
        return PoseMath.toColmap(x, y, z, yaw, pitch);
    }

    public double[] forward() {
        return PoseMath.forward(yaw, pitch);
    }

    private static double wrapDegrees(double degrees) {
        double wrapped = degrees % 360.0;
        if (wrapped >= 180.0) {
            wrapped -= 360.0;
        }
        if (wrapped < -180.0) {
            wrapped += 360.0;
        }
        return wrapped;
    }
}
