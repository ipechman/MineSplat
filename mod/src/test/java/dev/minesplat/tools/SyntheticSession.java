package dev.minesplat.tools;

import dev.minesplat.capture.CameraPath;
import dev.minesplat.capture.CaptureConfig;
import dev.minesplat.capture.Column;
import dev.minesplat.capture.PoseRig;
import dev.minesplat.capture.SphereRig;
import dev.minesplat.pose.ColmapWriter;
import dev.minesplat.pose.Intrinsics;
import dev.minesplat.pose.Pose;
import dev.minesplat.pose.ScenePoint;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Writes synthetic COLMAP sessions for {@code tools/verify_poses.py} to check.
 *
 * <p>Exercises the same rig, pose and export classes the mod uses in game, so the whole
 * Minecraft-to-COLMAP chain can be validated in CI without launching Minecraft. The verifier
 * recomputes the conversion independently in Python and compares; agreement between two separate
 * implementations is what makes the extrinsics trustworthy.
 *
 * <p>Run via {@code ./gradlew generateSampleSession}.
 */
public final class SyntheticSession {

    private static final int WIDTH = 1920;
    private static final int HEIGHT = 1080;

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : "build/sample-session");
        writeBoundarySession(root.resolve("boundary"));
        writePathSession(root.resolve("path"));
    }

    private static Intrinsics intrinsics() {
        double fovY = Math.toRadians(70.0);
        double m11 = 1.0 / Math.tan(fovY / 2.0);
        double m00 = m11 / ((double) WIDTH / HEIGHT);
        return Intrinsics.fromProjection(m00, m11, 0.0, 0.0, WIDTH, HEIGHT);
    }

    /** Boundary mode: a lattice over a box, with points on the surrounding surfaces. */
    private static void writeBoundarySession(Path out) throws Exception {
        CaptureConfig config = new CaptureConfig();
        config.minX = 0;
        config.maxX = 80;
        config.minY = 64;
        config.maxY = 96;
        config.minZ = 0;
        config.maxZ = 80;
        config.subdivisionsX = 3;
        config.subdivisionsY = 2;
        config.subdivisionsZ = 3;
        config.yawCount = 4;
        config.orbitCount = 4;
        config.validate();

        ColmapWriter writer = export(PoseRig.generate(config));
        writer.addPoints(boxSurface(40.0, 80.0, 40.0, 60.0, 30.0, 4000, 11));
        write(writer, out);
        System.out.printf("boundary: %d images, %d points -> %s%n",
            writer.frameCount(), writer.pointCount(), out);
    }

    /** Path mode: photo spheres along an L-shaped route. */
    private static void writePathSession(Path out) throws Exception {
        CameraPath path = new CameraPath("corridor");
        for (double x = 0; x <= 100; x += 0.7) {
            path.tryAppend(x, 70.0 + x * 0.02, 0.0, 0.0, 0.0, 0.0);
        }
        for (double z = 0; z <= 60; z += 0.7) {
            path.tryAppend(100.0, 72.0, z, 0.0, 0.0, 0.0);
        }

        CaptureConfig config = new CaptureConfig();
        config.path.pointCount = 8;
        config.validate();

        ColmapWriter writer = export(SphereRig.columns(path, config));
        writer.addPoints(boxSurface(50.0, 72.0, 30.0, 130.0, 40.0, 4000, 23));
        write(writer, out);
        System.out.printf("path: %d images, %d points -> %s%n",
            writer.frameCount(), writer.pointCount(), out);
    }

    /** Walks columns exactly the way CaptureController does. */
    private static ColmapWriter export(List<Column> columns) {
        Intrinsics intrinsics = intrinsics();
        ColmapWriter writer = new ColmapWriter();
        int captured = 0;
        for (Column column : columns) {
            for (int layer = 0; layer < column.layerCount(); layer++) {
                for (Pose pose : column.layerPoses(layer)) {
                    writer.addFrame(String.format("%06d.png", captured++), pose, intrinsics);
                }
            }
        }
        return writer;
    }

    private static void write(ColmapWriter writer, Path out) throws Exception {
        writer.write(out.resolve("sparse").resolve("0"));
        writer.writePoseLog(out.resolve("minecraft_poses.csv"));
    }

    /** Points scattered on the faces of a box, so the cameras have surfaces to look at. */
    private static List<ScenePoint> boxSurface(double cx, double cy, double cz,
                                               double halfWidth, double halfHeight,
                                               int count, long seed) {
        List<ScenePoint> points = new ArrayList<>();
        Random rng = new Random(seed);
        for (int i = 0; i < count; i++) {
            double px = cx + (rng.nextDouble() * 2 - 1) * halfWidth;
            double py = cy + (rng.nextDouble() * 2 - 1) * halfHeight;
            double pz = cz + (rng.nextDouble() * 2 - 1) * halfWidth;
            switch (rng.nextInt(3)) {
                case 0 -> px = cx + (rng.nextBoolean() ? halfWidth : -halfWidth);
                case 1 -> py = cy + (rng.nextBoolean() ? halfHeight : -halfHeight);
                default -> pz = cz + (rng.nextBoolean() ? halfWidth : -halfWidth);
            }
            points.add(new ScenePoint(px, py, pz, 180, 150, 120));
        }
        return points;
    }
}
