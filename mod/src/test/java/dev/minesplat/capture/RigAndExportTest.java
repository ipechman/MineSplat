package dev.minesplat.capture;

import dev.minesplat.pose.ColmapWriter;
import dev.minesplat.pose.Intrinsics;
import dev.minesplat.pose.Pose;
import dev.minesplat.pose.PoseMath;
import dev.minesplat.pose.ScenePoint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers rig layout and the exported file format.
 *
 * <p>The round-trip test is the important one: it reads the written model back the way COLMAP
 * would and checks the recovered camera centre matches the pose that went in. That catches
 * transposed rotations and sign errors in the translation, which are invisible in the file itself.
 */
class RigAndExportTest {

    private static CaptureConfig boxConfig() {
        CaptureConfig config = new CaptureConfig();
        config.minX = 0;
        config.maxX = 100;
        config.minY = 64;
        config.maxY = 128;
        config.minZ = 0;
        config.maxZ = 100;
        config.orbitCount = 0;
        return config;
    }

    @Test
    @DisplayName("a single subdivision sits at the axis centre")
    void axisPositionsSingle() {
        assertArrayEquals(new double[] { 50.0 }, PoseRig.axisPositions(0, 100, 1), 1e-9);
    }

    @Test
    @DisplayName("subdivisions span the axis inclusive of both ends")
    void axisPositionsSpan() {
        assertArrayEquals(new double[] { 0.0, 100.0 }, PoseRig.axisPositions(0, 100, 2), 1e-9);
        assertArrayEquals(new double[] { 0.0, 50.0, 100.0 }, PoseRig.axisPositions(0, 100, 3), 1e-9);
        assertArrayEquals(new double[] { 10.0, 20.0, 30.0, 40.0 },
            PoseRig.axisPositions(10, 40, 4), 1e-9);
    }

    @Test
    @DisplayName("a degenerate axis collapses to one position")
    void axisPositionsDegenerate() {
        // A selection two blocks apart in Y is legitimate; it must not produce NaNs.
        assertArrayEquals(new double[] { 70.0, 70.0 }, PoseRig.axisPositions(70, 70, 2), 1e-9);
    }

    @Test
    @DisplayName("subdivisions control the station and frame count")
    void rigCounts() {
        CaptureConfig config = boxConfig();
        config.subdivisionsX = 4;
        config.subdivisionsZ = 5;
        config.subdivisionsY = 3;
        config.yawCount = 8;
        config.pitches = new ArrayList<>(List.of(0.0, 30.0));

        List<Column> columns = PoseRig.generate(config);

        assertEquals(20, columns.size(), "4 x 5 horizontal columns");
        assertEquals(20 * 3 * 16, PoseRig.countFrames(columns), "columns x layers x views");
        assertEquals(PoseRig.countFrames(columns), config.plannedFrames(), "plan matches rig");
    }

    @Test
    @DisplayName("raising subdivisions raises the frame count")
    void moreSubdivisionsMeansMorePhotos() {
        CaptureConfig low = boxConfig();
        low.subdivisionsX = 2;
        low.subdivisionsZ = 2;
        CaptureConfig high = boxConfig();
        high.subdivisionsX = 6;
        high.subdivisionsZ = 6;

        assertTrue(PoseRig.countFrames(PoseRig.generate(high))
                 > PoseRig.countFrames(PoseRig.generate(low)),
            "more subdivisions must yield more frames");
    }

    @Test
    @DisplayName("columns run serpentine so the camera never jumps back across the district")
    void serpentineOrdering() {
        CaptureConfig config = boxConfig();
        config.subdivisionsX = 3;
        config.subdivisionsZ = 3;

        List<Column> columns = PoseRig.generate(config);
        double[] zs = { 0.5, 50.5, 100.5 };

        // Row 0 ascends, row 1 descends, row 2 ascends again.
        assertEquals(zs[0], columns.get(0).z, 1e-9);
        assertEquals(zs[1], columns.get(1).z, 1e-9);
        assertEquals(zs[2], columns.get(2).z, 1e-9);
        assertEquals(zs[2], columns.get(3).z, 1e-9);
        assertEquals(zs[1], columns.get(4).z, 1e-9);
        assertEquals(zs[0], columns.get(5).z, 1e-9);
        assertEquals(zs[0], columns.get(6).z, 1e-9);

        // The step between consecutive columns never exceeds one lattice cell.
        for (int i = 1; i < columns.size(); i++) {
            double dx = Math.abs(columns.get(i).x - columns.get(i - 1).x);
            double dz = Math.abs(columns.get(i).z - columns.get(i - 1).z);
            assertTrue(dx + dz <= 50.0 + 1e-9,
                "column " + i + " jumped " + (dx + dz) + " blocks");
        }
    }

    @Test
    @DisplayName("layer altitudes come from the box, not the terrain")
    void layerAltitudesFromBox() {
        CaptureConfig config = boxConfig();
        config.subdivisionsX = 1;
        config.subdivisionsZ = 1;
        config.subdivisionsY = 3;
        config.yawCount = 2;
        config.pitches = new ArrayList<>(List.of(10.0));

        Column column = PoseRig.generate(config).get(0);
        assertEquals(3, column.layerCount());
        assertEquals(2, column.viewsPerLayer());

        assertEquals(64.0, column.layerPoses(0).get(0).y(), 1e-9);
        assertEquals(96.0, column.layerPoses(1).get(0).y(), 1e-9);
        assertEquals(128.0, column.layerPoses(2).get(0).y(), 1e-9);

        for (Pose pose : column.layerPoses(1)) {
            assertEquals(50.5, pose.x(), 1e-9);
            assertEquals(50.5, pose.z(), 1e-9);
            assertEquals(10.0, pose.pitch(), 1e-9);
        }
    }

    @Test
    @DisplayName("orbit columns aim at the box centre from every altitude")
    void orbitAimsAtCentre() {
        CaptureConfig config = boxConfig();
        config.subdivisionsX = 1;
        config.subdivisionsZ = 1;
        config.subdivisionsY = 2;
        config.orbitCount = 4;

        List<Column> columns = PoseRig.generate(config);
        assertEquals(5, columns.size(), "one lattice column plus four orbit columns");

        Column orbit = columns.get(1);
        assertEquals(1, orbit.viewsPerLayer(), "aimed columns have a single view");

        double[] centre = { 50.0, 96.0, 50.0 };
        for (int layer = 0; layer < orbit.layerCount(); layer++) {
            Pose pose = orbit.layerPoses(layer).get(0);
            double[] expected = PoseMath.lookAt(new double[] { pose.x(), pose.y(), pose.z() }, centre);
            assertEquals(expected[0], pose.yaw(), 1e-6, "yaw aims at centre");
            assertEquals(expected[1], pose.pitch(), 1e-6, "pitch aims at centre");
        }
    }

    @Test
    @DisplayName("maxPoses caps the rig")
    void rigRespectsBudget() {
        CaptureConfig config = boxConfig();
        config.subdivisionsX = 20;
        config.subdivisionsZ = 20;
        config.subdivisionsY = 4;
        config.maxPoses = 500;

        List<Column> columns = PoseRig.generate(config);
        assertTrue(PoseRig.countFrames(columns) <= 500, "budget respected");
        assertFalse(columns.isEmpty(), "still produces something");
    }

    @Test
    @DisplayName("validate normalises inverted bounds on all three axes")
    void validateSwapsBounds() {
        CaptureConfig config = new CaptureConfig();
        config.minX = 100;
        config.maxX = -100;
        config.minY = 200;
        config.maxY = 50;
        config.minZ = 50;
        config.maxZ = -50;
        config.validate();

        assertEquals(-100, config.minX);
        assertEquals(100, config.maxX);
        assertEquals(50, config.minY);
        assertEquals(200, config.maxY);
        assertEquals(-50, config.minZ);
        assertEquals(50, config.maxZ);
    }

    @Test
    @DisplayName("downscaling scales the principal point too")
    void downscaleScalesEverything() {
        Intrinsics full = new Intrinsics(800.0, 800.0, 960.0, 540.0, 1920, 1080);
        Intrinsics half = full.downscaled(2);

        assertEquals(400.0, half.fx(), 1e-9);
        assertEquals(400.0, half.fy(), 1e-9);
        // Forgetting cx/cy here is the classic downscaling bug: focal length looks right but the
        // optical centre ends up offset and the reconstruction shears.
        assertEquals(480.0, half.cx(), 1e-9);
        assertEquals(270.0, half.cy(), 1e-9);
        assertEquals(960, half.width());
        assertEquals(540, half.height());
        assertEquals(full.verticalFovDegrees(), half.verticalFovDegrees(), 1e-9,
            "field of view is unchanged by resolution");

        assertEquals(full, full.downscaled(1), "factor 1 is a no-op");
    }

    @Test
    @DisplayName("frame size estimate tracks resolution and downscale")
    void diskEstimateIsResolutionAware() {
        CaptureConfig config = new CaptureConfig();

        // Calibrated against real captures: 2560x1417 PNGs averaged ~8 MB, or 0.6 of raw RGBA.
        long full = config.estimatedBytesPerFrame(2560, 1417);
        assertEquals(2560L * 1417L * 4L * 6 / 10, full, "0.6 of raw RGBA");
        assertTrue(full > 8_000_000L && full < 9_000_000L,
            "should land near the 8 MB measured in practice, got " + full);

        // The old flat 3 MB guess was nearly threefold low, which is how a run filled a drive
        // while its own estimate still looked comfortable.
        assertTrue(full > 3L * 1024 * 1024 * 2, "must not repeat the old under-estimate");

        // Downscale halves each axis with integer division, so 1417 becomes 708 rather than 708.5
        // and the result is not exactly a quarter.
        config.screenshotDownscale = 2;
        assertEquals(1280L * 708L * 4L * 6 / 10, config.estimatedBytesPerFrame(2560, 1417));
        assertTrue(config.estimatedBytesPerFrame(2560, 1417) < full / 3,
            "downscaling by 2 must cut the estimate substantially");
    }

    @Test
    @DisplayName("settle ceiling cannot be shorter than the settle it bounds")
    void validateKeepsSettleCeilingAboveSettle() {
        CaptureConfig config = new CaptureConfig();
        config.columnSettleMillis = 9000;
        config.chunkStableMillis = 3000;
        config.maxSettleMillis = 100;
        config.validate();

        assertTrue(config.maxSettleMillis >= 12000,
            "ceiling must clear column settle plus chunk stability, else nothing ever settles");
        assertTrue(config.minSettleFrames >= 1, "always require at least one rendered frame");
    }

    @Test
    @DisplayName("failed images are pruned from the model")
    void removesFailedFrames(@TempDir Path tempDir) throws IOException {
        Intrinsics intrinsics = new Intrinsics(800.0, 800.0, 960.0, 540.0, 1920, 1080);
        ColmapWriter writer = new ColmapWriter();
        writer.addFrame("000000.png", new Pose(0, 70, 0, 0, 0), intrinsics);
        writer.addFrame("000001.png", new Pose(1, 70, 0, 45, 0), intrinsics);
        writer.addFrame("000002.png", new Pose(2, 70, 0, 90, 0), intrinsics);

        // A full disk leaves the pose registered but the PNG missing or zero bytes.
        assertEquals(2, writer.removeFrames(List.of("000000.png", "000002.png")));
        assertEquals(1, writer.frameCount());
        assertEquals(0, writer.removeFrames(List.of()), "nothing to do is not an error");
        assertEquals(0, writer.removeFrames(List.of("nosuch.png")), "unknown names are ignored");

        writer.write(tempDir);
        List<String> images = dataLines(tempDir.resolve("images.txt"));
        assertEquals(1, images.size(), "only the surviving frame is listed");
        assertEquals("000001.png", images.get(0).split(" ")[9]);

        // The two-lines-per-image invariant must survive the removal.
        List<String> all = Files.readAllLines(tempDir.resolve("images.txt"));
        long comments = all.stream().filter(l -> l.startsWith("#")).count();
        assertEquals(comments + 2, all.size());
    }

    @Test
    @DisplayName("pruning frames leaves the pose log consistent")
    void poseLogFollowsPruning(@TempDir Path tempDir) throws IOException {
        Intrinsics intrinsics = new Intrinsics(800.0, 800.0, 960.0, 540.0, 1920, 1080);
        ColmapWriter writer = new ColmapWriter();
        writer.addFrame("a.png", new Pose(0, 70, 0, 0, 0), intrinsics);
        writer.addFrame("b.png", new Pose(1, 70, 0, 45, 0), intrinsics);
        writer.removeFrames(List.of("a.png"));

        Path log = tempDir.resolve("minecraft_poses.csv");
        writer.writePoseLog(log);

        List<String> lines = Files.readAllLines(log);
        assertEquals(2, lines.size(), "header plus the surviving frame");
        // verify_poses.py joins the model to the log by image name, so a dropped frame must
        // disappear from both or the cross-check reports phantom mismatches.
        assertEquals("b.png", lines.get(1).split(",")[0]);
    }

    @Test
    @DisplayName("lookAt inverts forward")
    void lookAtInvertsForward() {
        for (double yaw = -170; yaw <= 170; yaw += 37.0) {
            for (double pitch = -70; pitch <= 70; pitch += 23.0) {
                double[] from = { 10.0, 70.0, -30.0 };
                double[] dir = PoseMath.forward(yaw, pitch);
                double[] to = { from[0] + dir[0] * 25.0, from[1] + dir[1] * 25.0, from[2] + dir[2] * 25.0 };

                double[] look = PoseMath.lookAt(from, to);
                assertEquals(yaw, look[0], 1.0e-6, "yaw recovered");
                assertEquals(pitch, look[1], 1.0e-6, "pitch recovered");
            }
        }
    }

    @Test
    @DisplayName("lookAt aims down at a target below the camera")
    void lookAtAimsDown() {
        double[] look = PoseMath.lookAt(new double[] { 0, 100, 0 }, new double[] { 0, 60, 0 });
        assertTrue(look[1] > 0, "positive pitch means looking down");
        assertEquals(90.0, look[1], 1.0e-6, "straight down");
    }

    @Test
    @DisplayName("exported model round-trips back to the original camera centres")
    void colmapRoundTrip(@TempDir Path tempDir) throws IOException {
        Intrinsics intrinsics = new Intrinsics(800.0, 800.0, 960.0, 540.0, 1920, 1080);
        List<Pose> poses = List.of(
            new Pose(120.5, 72.0, -240.5, 0.0, 15.0),
            new Pose(-64.25, 91.5, 33.75, 137.5, -22.0),
            new Pose(0.0, 200.0, 0.0, -90.0, 60.0)
        );

        ColmapWriter writer = new ColmapWriter();
        for (int i = 0; i < poses.size(); i++) {
            writer.addFrame(String.format("%06d.png", i), poses.get(i), intrinsics);
        }
        writer.addPoints(List.of(new ScenePoint(1.0, 2.0, 3.0, 10, 20, 30)));
        writer.write(tempDir);

        List<String> cameraLines = dataLines(tempDir.resolve("cameras.txt"));
        assertEquals(1, cameraLines.size(), "one shared camera");
        String[] cam = cameraLines.get(0).split(" ");
        assertEquals("PINHOLE", cam[1]);
        assertEquals(1920, Integer.parseInt(cam[2]));
        assertEquals(1080, Integer.parseInt(cam[3]));

        // images.txt must keep two physical lines per record or COLMAP readers desynchronise.
        List<String> allLines = Files.readAllLines(tempDir.resolve("images.txt"));
        long comments = allLines.stream().filter(l -> l.startsWith("#")).count();
        assertEquals(4, comments, "header comment lines");
        assertEquals(comments + poses.size() * 2L, allLines.size(), "two lines per image");

        List<String> imageLines = dataLines(tempDir.resolve("images.txt"));
        assertEquals(poses.size(), imageLines.size());

        for (int i = 0; i < poses.size(); i++) {
            String[] parts = imageLines.get(i).split(" ");
            assertEquals(String.format("%06d.png", i), parts[9], "image name");

            double[] q = { Double.parseDouble(parts[1]), Double.parseDouble(parts[2]),
                           Double.parseDouble(parts[3]), Double.parseDouble(parts[4]) };
            double[] t = { Double.parseDouble(parts[5]), Double.parseDouble(parts[6]),
                           Double.parseDouble(parts[7]) };

            // Recover the camera centre the way COLMAP consumers do: C = -R^T t.
            double[][] r = quaternionToMatrix(q);
            double[] centre = new double[3];
            for (int row = 0; row < 3; row++) {
                double sum = 0.0;
                for (int col = 0; col < 3; col++) {
                    sum += r[col][row] * t[col];
                }
                centre[row] = -sum;
            }

            Pose expected = poses.get(i);
            assertEquals(expected.x(), centre[0], 1.0e-6, "centre x for image " + i);
            assertEquals(expected.y(), centre[1], 1.0e-6, "centre y for image " + i);
            assertEquals(expected.z(), centre[2], 1.0e-6, "centre z for image " + i);

            double[] forward = expected.forward();
            assertEquals(forward[0], r[2][0], 1.0e-6, "forward x for image " + i);
            assertEquals(forward[1], r[2][1], 1.0e-6, "forward y for image " + i);
            assertEquals(forward[2], r[2][2], 1.0e-6, "forward z for image " + i);
        }

        List<String> pointLines = dataLines(tempDir.resolve("points3D.txt"));
        assertEquals(1, pointLines.size());
        assertEquals(8, pointLines.get(0).split(" ").length, "id, xyz, rgb, error");
    }

    @Test
    @DisplayName("the pose log records the raw Minecraft poses for verification")
    void poseLogMatchesFrames(@TempDir Path tempDir) throws IOException {
        Intrinsics intrinsics = new Intrinsics(800.0, 800.0, 960.0, 540.0, 1920, 1080);
        ColmapWriter writer = new ColmapWriter();
        writer.addFrame("000000.png", new Pose(12.5, 70.0, -8.5, 45.0, 20.0), intrinsics);
        writer.addFrame("000001.png", new Pose(-3.0, 90.0, 4.0, -120.0, 5.0), intrinsics);

        Path log = tempDir.resolve("minecraft_poses.csv");
        writer.writePoseLog(log);

        List<String> lines = Files.readAllLines(log);
        assertEquals("image_name,x,y,z,yaw,pitch", lines.get(0));
        assertEquals(3, lines.size(), "header plus one row per frame");

        String[] first = lines.get(1).split(",");
        assertEquals("000000.png", first[0]);
        assertEquals(12.5, Double.parseDouble(first[1]), 1e-9);
        assertEquals(70.0, Double.parseDouble(first[2]), 1e-9);
        assertEquals(-8.5, Double.parseDouble(first[3]), 1e-9);
        assertEquals(45.0, Double.parseDouble(first[4]), 1e-9);
        assertEquals(20.0, Double.parseDouble(first[5]), 1e-9);
    }

    @Test
    @DisplayName("differing intrinsics create separate camera entries")
    void distinctIntrinsicsGetOwnCamera(@TempDir Path tempDir) throws IOException {
        ColmapWriter writer = new ColmapWriter();
        writer.addFrame("a.png", new Pose(0, 0, 0, 0, 0), new Intrinsics(800, 800, 960, 540, 1920, 1080));
        writer.addFrame("b.png", new Pose(1, 1, 1, 0, 0), new Intrinsics(800, 800, 960, 540, 1920, 1080));
        writer.addFrame("c.png", new Pose(2, 2, 2, 0, 0), new Intrinsics(600, 600, 640, 360, 1280, 720));
        writer.write(tempDir);

        assertEquals(3, writer.frameCount());
        assertEquals(2, dataLines(tempDir.resolve("cameras.txt")).size(), "two distinct cameras");

        List<String> images = dataLines(tempDir.resolve("images.txt"));
        assertEquals("1", images.get(0).split(" ")[8], "shared camera id");
        assertEquals("1", images.get(1).split(" ")[8], "shared camera id");
        assertEquals("2", images.get(2).split(" ")[8], "own camera id");
    }

    private static List<String> dataLines(Path file) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                out.add(trimmed);
            }
        }
        return out;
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
