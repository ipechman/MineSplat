package dev.minesplat.pose;

/**
 * Conversion from Minecraft camera angles to COLMAP camera extrinsics.
 *
 * <p>Minecraft world space is right-handed: +X east, +Y up, +Z south. Yaw is measured about the
 * Y axis with 0 facing south (+Z) and increasing toward west; pitch is positive looking down.
 *
 * <p>COLMAP stores world-to-camera rotations in OpenCV axes: +X right, +Y down, +Z forward.
 *
 * <p>Deliberately free of Minecraft and JOML types so the whole conversion chain is unit-testable
 * without launching the game.
 */
public final class PoseMath {

    private PoseMath() {}

    /**
     * Camera forward vector in world space, matching {@code Entity.getRotationVector}.
     */
    public static double[] forward(double yawDeg, double pitchDeg) {
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        double cosPitch = Math.cos(pitch);
        return new double[] {
            -Math.sin(yaw) * cosPitch,
            -Math.sin(pitch),
            Math.cos(yaw) * cosPitch
        };
    }

    /**
     * Camera right vector in world space.
     *
     * <p>Derived from the horizontal heading alone rather than {@code forward x up}, which is
     * degenerate when looking straight up or down. This closed form stays well-defined at
     * pitch = +/-90 and needs no normalization.
     */
    public static double[] right(double yawDeg) {
        double yaw = Math.toRadians(yawDeg);
        return new double[] { -Math.cos(yaw), 0.0, -Math.sin(yaw) };
    }

    /** Camera up vector in world space, completing the right-handed basis. */
    public static double[] up(double yawDeg, double pitchDeg) {
        return cross(right(yawDeg), forward(yawDeg, pitchDeg));
    }

    /**
     * Row-major 3x3 world-to-camera rotation in COLMAP/OpenCV axes.
     *
     * <p>Rows are the camera basis expressed in world coordinates: right, down (= -up), forward.
     */
    public static double[][] worldToCamera(double yawDeg, double pitchDeg) {
        double[] r = right(yawDeg);
        double[] u = up(yawDeg, pitchDeg);
        double[] f = forward(yawDeg, pitchDeg);
        return new double[][] {
            {  r[0],  r[1],  r[2] },
            { -u[0], -u[1], -u[2] },
            {  f[0],  f[1],  f[2] }
        };
    }

    /**
     * COLMAP translation: {@code t = -R_wc * C}, where C is the camera centre in world space.
     */
    public static double[] translation(double[][] rotWorldToCamera, double[] cameraCentre) {
        double[] t = new double[3];
        for (int row = 0; row < 3; row++) {
            double sum = 0.0;
            for (int col = 0; col < 3; col++) {
                sum += rotWorldToCamera[row][col] * cameraCentre[col];
            }
            t[row] = -sum;
        }
        return t;
    }

    /**
     * Rotation matrix to unit quaternion as {@code [w, x, y, z]} (Hamilton, w first), the order
     * COLMAP's {@code images.txt} expects.
     *
     * <p>Uses Shepperd's method: pivot on the largest diagonal term to avoid cancellation when the
     * trace is near -1.
     */
    public static double[] toQuaternion(double[][] m) {
        double m00 = m[0][0], m01 = m[0][1], m02 = m[0][2];
        double m10 = m[1][0], m11 = m[1][1], m12 = m[1][2];
        double m20 = m[2][0], m21 = m[2][1], m22 = m[2][2];
        double trace = m00 + m11 + m22;

        double w, x, y, z;
        if (trace > 0.0) {
            double s = Math.sqrt(trace + 1.0) * 2.0;
            w = 0.25 * s;
            x = (m21 - m12) / s;
            y = (m02 - m20) / s;
            z = (m10 - m01) / s;
        } else if (m00 > m11 && m00 > m22) {
            double s = Math.sqrt(1.0 + m00 - m11 - m22) * 2.0;
            w = (m21 - m12) / s;
            x = 0.25 * s;
            y = (m01 + m10) / s;
            z = (m02 + m20) / s;
        } else if (m11 > m22) {
            double s = Math.sqrt(1.0 + m11 - m00 - m22) * 2.0;
            w = (m02 - m20) / s;
            x = (m01 + m10) / s;
            y = 0.25 * s;
            z = (m12 + m21) / s;
        } else {
            double s = Math.sqrt(1.0 + m22 - m00 - m11) * 2.0;
            w = (m10 - m01) / s;
            x = (m02 + m20) / s;
            y = (m12 + m21) / s;
            z = 0.25 * s;
        }
        return normalizeQuaternion(new double[] { w, x, y, z });
    }

    /**
     * Yaw and pitch in degrees that aim a camera at {@code from} toward {@code to}.
     *
     * <p>Inverts {@link #forward}: yaw comes from the horizontal offset, pitch from the vertical.
     * Returns {@code {yaw, pitch}}; degenerate when the two points coincide, in which case the
     * camera is left facing south and level.
     */
    public static double[] lookAt(double[] from, double[] to) {
        double dx = to[0] - from[0];
        double dy = to[1] - from[1];
        double dz = to[2] - from[2];
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (length < 1.0e-9) {
            return new double[] { 0.0, 0.0 };
        }
        double yaw = Math.toDegrees(Math.atan2(-dx, dz));
        double pitch = Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, dy / length))));
        return new double[] { yaw, pitch };
    }

    /** Full conversion: Minecraft pose to COLMAP {@code [qw, qx, qy, qz, tx, ty, tz]}. */
    public static double[] toColmap(double x, double y, double z, double yawDeg, double pitchDeg) {
        double[][] rot = worldToCamera(yawDeg, pitchDeg);
        double[] q = toQuaternion(rot);
        double[] t = translation(rot, new double[] { x, y, z });
        return new double[] { q[0], q[1], q[2], q[3], t[0], t[1], t[2] };
    }

    /**
     * Projects a world point into pixel coordinates using the same convention as the exported
     * model. Returns {@code null} when the point falls behind the camera.
     *
     * <p>Exists so the Java side can assert its own output rather than relying solely on the
     * external Python verifier.
     */
    public static double[] project(double[][] rotWorldToCamera, double[] t,
                                   double[] worldPoint, Intrinsics intrinsics) {
        double[] cam = new double[3];
        for (int row = 0; row < 3; row++) {
            double sum = t[row];
            for (int col = 0; col < 3; col++) {
                sum += rotWorldToCamera[row][col] * worldPoint[col];
            }
            cam[row] = sum;
        }
        if (cam[2] <= 1.0e-6) {
            return null;
        }
        return new double[] {
            intrinsics.fx() * cam[0] / cam[2] + intrinsics.cx(),
            intrinsics.fy() * cam[1] / cam[2] + intrinsics.cy()
        };
    }

    static double[] cross(double[] a, double[] b) {
        return new double[] {
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0]
        };
    }

    private static double[] normalizeQuaternion(double[] q) {
        double norm = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (norm == 0.0) {
            return new double[] { 1.0, 0.0, 0.0, 0.0 };
        }
        // COLMAP tolerates either sign, but pinning w >= 0 keeps exported files diffable.
        double sign = q[0] < 0.0 ? -1.0 : 1.0;
        return new double[] { sign * q[0] / norm, sign * q[1] / norm, sign * q[2] / norm, sign * q[3] / norm };
    }
}
