package dev.minesplat.pose;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins down every sign convention in the Minecraft -> COLMAP chain.
 *
 * <p>A flipped axis here produces a model that looks structurally plausible but trains into
 * garbage, and the failure is nearly impossible to diagnose from splat output. Cheaper to assert.
 */
class PoseMathTest {

    private static final double EPS = 1.0e-9;

    private static void assertVec(double[] expected, double[] actual, String what) {
        assertEquals(expected[0], actual[0], 1.0e-9, what + " x");
        assertEquals(expected[1], actual[1], 1.0e-9, what + " y");
        assertEquals(expected[2], actual[2], 1.0e-9, what + " z");
    }

    @Test
    @DisplayName("yaw maps to the documented compass directions")
    void forwardCardinals() {
        assertVec(new double[] { 0, 0, 1 }, PoseMath.forward(0, 0), "yaw 0 faces south");
        assertVec(new double[] { -1, 0, 0 }, PoseMath.forward(90, 0), "yaw 90 faces west");
        assertVec(new double[] { 0, 0, -1 }, PoseMath.forward(180, 0), "yaw 180 faces north");
        assertVec(new double[] { 1, 0, 0 }, PoseMath.forward(-90, 0), "yaw -90 faces east");
    }

    @Test
    @DisplayName("positive pitch looks down")
    void pitchSign() {
        assertVec(new double[] { 0, -1, 0 }, PoseMath.forward(0, 90), "pitch +90 looks down");
        assertVec(new double[] { 0, 1, 0 }, PoseMath.forward(0, -90), "pitch -90 looks up");
    }

    @Test
    @DisplayName("right vector stays defined at the vertical poles")
    void rightAtPoles() {
        // forward x up would be a zero vector here; the closed form must survive it.
        assertVec(new double[] { -1, 0, 0 }, PoseMath.right(0), "yaw 0 right is west");
        assertVec(new double[] { 0, 0, -1 }, PoseMath.right(90), "yaw 90 right is north");

        double[][] straightUp = PoseMath.worldToCamera(0, -90);
        assertOrthonormal(straightUp, "looking straight up");
        double[][] straightDown = PoseMath.worldToCamera(0, 90);
        assertOrthonormal(straightDown, "looking straight down");
    }

    @Test
    @DisplayName("world-to-camera is a proper rotation for a spread of angles")
    void rotationIsProper() {
        for (double yaw = -180; yaw <= 180; yaw += 22.5) {
            for (double pitch = -89; pitch <= 89; pitch += 17.0) {
                assertOrthonormal(PoseMath.worldToCamera(yaw, pitch), "yaw " + yaw + " pitch " + pitch);
            }
        }
    }

    @Test
    @DisplayName("camera axes land in OpenCV order: right, down, forward")
    void openCvAxisOrder() {
        double[][] m = PoseMath.worldToCamera(0, 0);
        assertVec(new double[] { -1, 0, 0 }, m[0], "row 0 is right (west at yaw 0)");
        assertVec(new double[] { 0, -1, 0 }, m[1], "row 1 is down");
        assertVec(new double[] { 0, 0, 1 }, m[2], "row 2 is forward (south at yaw 0)");
    }

    @Test
    @DisplayName("translation places the camera centre at the camera-space origin")
    void translationCentresCamera() {
        double[] centre = { 123.5, 64.25, -87.75 };
        for (double yaw : new double[] { 0, 37, 90, 180, -120 }) {
            for (double pitch : new double[] { 0, -30, 45 }) {
                double[][] rot = PoseMath.worldToCamera(yaw, pitch);
                double[] t = PoseMath.translation(rot, centre);
                for (int row = 0; row < 3; row++) {
                    double v = t[row];
                    for (int col = 0; col < 3; col++) {
                        v += rot[row][col] * centre[col];
                    }
                    assertEquals(0.0, v, 1.0e-9, "camera centre maps to origin");
                }
            }
        }
    }

    @Test
    @DisplayName("quaternion round-trips back to the rotation matrix")
    void quaternionRoundTrip() {
        for (double yaw = -180; yaw <= 180; yaw += 30.0) {
            for (double pitch = -80; pitch <= 80; pitch += 20.0) {
                double[][] expected = PoseMath.worldToCamera(yaw, pitch);
                double[][] actual = quaternionToMatrix(PoseMath.toQuaternion(expected));
                for (int r = 0; r < 3; r++) {
                    for (int c = 0; c < 3; c++) {
                        assertEquals(expected[r][c], actual[r][c], 1.0e-9,
                            "element [" + r + "][" + c + "] at yaw " + yaw + " pitch " + pitch);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("quaternion is unit length with non-negative w")
    void quaternionNormalised() {
        for (double yaw = -180; yaw <= 180; yaw += 15.0) {
            double[] q = PoseMath.toQuaternion(PoseMath.worldToCamera(yaw, -25));
            double norm = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
            assertEquals(1.0, norm, 1.0e-9, "unit quaternion");
            assertTrue(q[0] >= 0.0, "w pinned non-negative for stable output");
        }
    }

    @Test
    @DisplayName("a point straight ahead projects to the principal point")
    void projectsForwardToCentre() {
        Intrinsics k = new Intrinsics(800, 800, 960, 540, 1920, 1080);
        Pose pose = new Pose(10, 70, 20, 0, 0);
        double[][] rot = PoseMath.worldToCamera(pose.yaw(), pose.pitch());
        double[] t = PoseMath.translation(rot, pose.centre());

        // yaw 0 faces south, so +Z is straight ahead.
        double[] px = PoseMath.project(rot, t, new double[] { 10, 70, 45 }, k);
        assertNotNull(px);
        assertEquals(960.0, px[0], 1.0e-6, "centred horizontally");
        assertEquals(540.0, px[1], 1.0e-6, "centred vertically");
    }

    @Test
    @DisplayName("image axes point right and down")
    void imageAxisDirections() {
        Intrinsics k = new Intrinsics(800, 800, 960, 540, 1920, 1080);
        Pose pose = new Pose(0, 0, 0, 0, 0);
        double[][] rot = PoseMath.worldToCamera(pose.yaw(), pose.pitch());
        double[] t = PoseMath.translation(rot, pose.centre());

        // At yaw 0 the camera's right is west (-X), so a point to the west lands right of centre.
        double[] west = PoseMath.project(rot, t, new double[] { -5, 0, 20 }, k);
        assertNotNull(west);
        assertTrue(west[0] > 960.0, "west of centre appears on the right");

        // Higher in the world means a smaller v, because image +Y runs downward.
        double[] above = PoseMath.project(rot, t, new double[] { 0, 5, 20 }, k);
        assertNotNull(above);
        assertTrue(above[1] < 540.0, "above centre appears higher in the image");
    }

    @Test
    @DisplayName("points behind the camera are rejected")
    void rejectsPointsBehind() {
        Intrinsics k = new Intrinsics(800, 800, 960, 540, 1920, 1080);
        double[][] rot = PoseMath.worldToCamera(0, 0);
        double[] t = PoseMath.translation(rot, new double[] { 0, 0, 0 });
        assertNull(PoseMath.project(rot, t, new double[] { 0, 0, -20 }, k), "behind camera");
    }

    @Test
    @DisplayName("intrinsics invert a known perspective matrix")
    void intrinsicsFromProjection() {
        int w = 1920;
        int h = 1080;
        double fovY = Math.toRadians(70.0);
        double m11 = 1.0 / Math.tan(fovY / 2.0);
        double m00 = m11 / ((double) w / h);

        Intrinsics k = Intrinsics.fromProjection(m00, m11, 0.0, 0.0, w, h);
        assertEquals(960.0, k.cx(), 1.0e-9, "centred principal point x");
        assertEquals(540.0, k.cy(), 1.0e-9, "centred principal point y");
        assertEquals(70.0, k.verticalFovDegrees(), 1.0e-6, "recovers the vertical FOV");
        assertEquals(k.fx(), k.fy(), 1.0e-6, "square pixels for a 16:9 frustum at 16:9");
    }

    @Test
    @DisplayName("pitch is clamped away from the pole")
    void poseClampsPitch() {
        assertEquals(Pose.MAX_PITCH, new Pose(0, 0, 0, 0, 90).pitch(), EPS);
        assertEquals(-Pose.MAX_PITCH, new Pose(0, 0, 0, 0, -120).pitch(), EPS);
    }

    @Test
    @DisplayName("yaw wraps into [-180, 180)")
    void poseWrapsYaw() {
        assertEquals(-90.0, new Pose(0, 0, 0, 270, 0).yaw(), EPS);
        assertEquals(0.0, new Pose(0, 0, 0, 720, 0).yaw(), EPS);
        assertEquals(-180.0, new Pose(0, 0, 0, 180, 0).yaw(), EPS);
    }

    private static void assertOrthonormal(double[][] m, String what) {
        for (int i = 0; i < 3; i++) {
            assertEquals(1.0, dot(m[i], m[i]), 1.0e-9, what + ": row " + i + " is unit length");
            for (int j = i + 1; j < 3; j++) {
                assertEquals(0.0, dot(m[i], m[j]), 1.0e-9, what + ": rows " + i + "," + j + " orthogonal");
            }
        }
        assertEquals(1.0, determinant(m), 1.0e-9, what + ": proper rotation, not a reflection");
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double determinant(double[][] m) {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
             - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
             + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    }

    private static double[][] quaternionToMatrix(double[] q) {
        double w = q[0], x = q[1], y = q[2], z = q[3];
        return new double[][] {
            { 1 - 2 * (y * y + z * z),     2 * (x * y - w * z),     2 * (x * z + w * y) },
            {     2 * (x * y + w * z), 1 - 2 * (x * x + z * z),     2 * (y * z - w * x) },
            {     2 * (x * z - w * y),     2 * (y * z + w * x), 1 - 2 * (x * x + y * y) }
        };
    }
}
