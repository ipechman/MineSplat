package dev.minesplat.capture;

import dev.minesplat.pose.Pose;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers path recording, arc-length resampling, and photo-sphere tiling.
 *
 * <p>All pure -- no Minecraft types are involved, so these run without launching the game.
 */
class PathModeTest {

    /** Straight run along +X at y=64, sampled every {@code step} blocks. */
    private static CameraPath straightLine(double from, double to, double step) {
        CameraPath path = new CameraPath("line");
        for (double x = from; x <= to + 1e-9; x += step) {
            path.tryAppend(x, 64.0, 0.0, 0.0, 0.0, 0.0);
        }
        return path;
    }

    @Test
    @DisplayName("stations are evenly spaced along a straight route")
    void evenSpacingOnStraightLine() {
        List<double[]> stations = straightLine(0, 100, 1.0).resample(5);

        assertEquals(5, stations.size());
        double[] expectedX = { 0, 25, 50, 75, 100 };
        for (int i = 0; i < 5; i++) {
            assertEquals(expectedX[i], stations.get(i)[0], 1e-6, "station " + i + " x");
            assertEquals(64.0, stations.get(i)[1], 1e-9, "station " + i + " y");
            assertEquals(0.0, stations.get(i)[2], 1e-9, "station " + i + " z");
        }
    }

    @Test
    @DisplayName("uneven flight speed does not bunch the stations")
    void variableSpeedStillEvenlySpaced() {
        // First half crawled (samples every 0.5 blocks), second half flown fast (every 10).
        // Sampling by index would put four of five stations in the first half.
        CameraPath path = new CameraPath("variable");
        for (double x = 0; x <= 50; x += 0.5) {
            path.tryAppend(x, 64.0, 0.0, 0.0, 0.0, 0.0);
        }
        for (double x = 60; x <= 100; x += 10) {
            path.tryAppend(x, 64.0, 0.0, 0.0, 0.0, 0.0);
        }

        assertTrue(path.sampleCount() > 100, "first half dominates the sample list");
        assertEquals(100.0, path.length(), 1e-6, "total route length");

        List<double[]> stations = path.resample(5);
        double[] expectedX = { 0, 25, 50, 75, 100 };
        for (int i = 0; i < 5; i++) {
            assertEquals(expectedX[i], stations.get(i)[0], 1e-6,
                "station " + i + " must follow distance, not sample index");
        }
    }

    @Test
    @DisplayName("stations follow the route around a corner")
    void followsCorners() {
        CameraPath path = new CameraPath("corner");
        path.tryAppend(0, 64, 0, 0, 0, 0.0);
        path.tryAppend(10, 64, 0, 0, 0, 0.0);
        path.tryAppend(10, 64, 10, 0, 0, 0.0);

        assertEquals(20.0, path.length(), 1e-9);

        List<double[]> stations = path.resample(3);
        assertEquals(3, stations.size());
        // Midpoint sits exactly on the corner.
        assertEquals(10.0, stations.get(1)[0], 1e-6);
        assertEquals(0.0, stations.get(1)[2], 1e-6);
        // Final station at the end of the second leg.
        assertEquals(10.0, stations.get(2)[0], 1e-6);
        assertEquals(10.0, stations.get(2)[2], 1e-6);
    }

    @Test
    @DisplayName("a single station lands mid-route")
    void singleStationIsMidpoint() {
        List<double[]> stations = straightLine(0, 100, 1.0).resample(1);
        assertEquals(1, stations.size());
        // Matches PoseRig.axisPositions: one station means the middle, not an endpoint.
        assertEquals(50.0, stations.get(0)[0], 1e-6);
    }

    @Test
    @DisplayName("degenerate routes do not divide by zero")
    void degenerateRoutes() {
        assertTrue(new CameraPath("empty").resample(5).isEmpty(), "no samples yields no stations");

        CameraPath single = new CameraPath("single");
        single.tryAppend(3, 64, 7, 0, 0, 0.0);
        assertEquals(1, single.resample(5).size(), "one sample yields one station");

        // Recorded while hovering: many samples, zero length.
        CameraPath stationary = new CameraPath("stationary");
        for (int i = 0; i < 20; i++) {
            stationary.tryAppend(1.0, 64.0, 2.0, 0, 0, 0.0);
        }
        assertEquals(0.0, stationary.length(), 1e-12);
        List<double[]> stations = stationary.resample(8);
        assertEquals(1, stations.size(), "one distinct viewpoint, however many stations were asked for");
        assertEquals(1.0, stations.get(0)[0], 1e-9);
    }

    @Test
    @DisplayName("samples closer than the threshold are dropped")
    void dedupesCloseSamples() {
        CameraPath path = new CameraPath("dedupe");
        assertTrue(path.tryAppend(0, 64, 0, 0, 0, 1.0), "first sample always kept");
        assertFalse(path.tryAppend(0.5, 64, 0, 0, 0, 1.0), "half a block is below the threshold");
        assertTrue(path.tryAppend(1.5, 64, 0, 0, 0, 1.0), "a block and a half is kept");
        assertEquals(2, path.sampleCount());
    }

    @Test
    @DisplayName("station spacing is reported for the guardrail")
    void reportsSpacing() {
        CameraPath path = straightLine(0, 100, 1.0);
        assertEquals(25.0, path.stationSpacing(5), 1e-9);
        assertEquals(0.0, path.stationSpacing(1), 1e-9, "undefined for one station");
    }

    @Test
    @DisplayName("sphere rings thin out toward the poles")
    void yawCountFallsWithPitch() {
        CaptureConfig.PathConfig config = new CaptureConfig.PathConfig();
        config.yawCountAtHorizon = 8;
        config.scaleYawByPitch = true;

        assertEquals(8, SphereRig.yawCountForRing(config, 0.0), "horizon keeps the full count");
        assertEquals(7, SphereRig.yawCountForRing(config, 30.0), "cos(30) * 8 rounds to 7");
        assertEquals(7, SphereRig.yawCountForRing(config, -30.0), "symmetric above and below");
        assertEquals(4, SphereRig.yawCountForRing(config, 60.0), "cos(60) * 8 is 4");
        assertEquals(1, SphereRig.yawCountForRing(config, 89.0), "never drops below one");

        config.scaleYawByPitch = false;
        assertEquals(8, SphereRig.yawCountForRing(config, 60.0), "scaling can be turned off");
    }

    @Test
    @DisplayName("the default sphere tiles without duplicates and skips the zenith")
    void defaultSphereTiling() {
        CaptureConfig.PathConfig config = new CaptureConfig.PathConfig();
        List<double[]> views = SphereRig.sphereViews(config);

        assertEquals(26, views.size(), "7 + 8 + 7 + 4 for the default rings");
        assertEquals(views.size(), SphereRig.framesPerStation(config));

        Set<String> seen = new HashSet<>();
        for (double[] view : views) {
            assertTrue(Math.abs(view[1]) <= Pose.MAX_PITCH,
                "pitch " + view[1] + " must stay inside the usable range");
            assertTrue(view[1] >= -30.0, "default rings stay out of the upper sky");
            assertTrue(seen.add(String.format("%.4f/%.4f", view[0] % 360.0, view[1])),
                "duplicate view at yaw " + view[0] + " pitch " + view[1]);
        }
    }

    @Test
    @DisplayName("alternate rings are yaw-staggered")
    void ringsAreStaggered() {
        CaptureConfig.PathConfig config = new CaptureConfig.PathConfig();
        List<double[]> views = SphereRig.sphereViews(config);

        // Ring 0 (pitch -30) starts at the base offset; ring 1 (pitch 0) is offset half a step so
        // views do not stack into vertical seams.
        double firstOfRing0 = views.get(0)[0];
        double firstOfRing1 = views.stream()
            .filter(v -> v[1] == 0.0)
            .findFirst()
            .orElseThrow()[0];

        assertEquals(0.0, firstOfRing0, 1e-9);
        assertEquals(360.0 / 8 / 2, firstOfRing1, 1e-9, "half a yaw step");
    }

    @Test
    @DisplayName("duplicate pitch rings are collapsed")
    void duplicateRingsRemoved() {
        CaptureConfig config = new CaptureConfig();
        config.path.pitchRings = new ArrayList<>(List.of(0.0, 30.0, 0.0, 30.0));
        config.validate();
        assertEquals(List.of(0.0, 30.0), config.path.pitchRings);
    }

    @Test
    @DisplayName("each station becomes a single-layer column at the recorded altitude")
    void columnsFromPath() {
        CaptureConfig config = new CaptureConfig();
        config.path.pointCount = 3;
        config.path.heightOffset = 2.0;
        config.validate();

        CameraPath path = new CameraPath("route");
        path.tryAppend(0, 70, 0, 0, 0, 0.0);
        path.tryAppend(100, 70, 0, 0, 0, 0.0);

        List<Column> columns = SphereRig.columns(path, config);
        int perStation = SphereRig.framesPerStation(config.path);

        assertEquals(3, columns.size());
        assertEquals(3 * perStation, PoseRig.countFrames(columns), "stations x sphere views");

        for (Column column : columns) {
            assertEquals(1, column.layerCount(), "a sphere station has one altitude");
            assertEquals(perStation, column.viewsPerLayer());
            List<Pose> poses = column.layerPoses(0);
            assertEquals(perStation, poses.size());
            for (Pose pose : poses) {
                assertEquals(72.0, pose.y(), 1e-9, "recorded altitude plus the offset");
            }
        }

        // Stations follow the route.
        assertEquals(0.0, columns.get(0).x, 1e-6);
        assertEquals(50.0, columns.get(1).x, 1e-6);
        assertEquals(100.0, columns.get(2).x, 1e-6);
    }

    @Test
    @DisplayName("maxPoses caps a path capture")
    void pathRespectsBudget() {
        CaptureConfig config = new CaptureConfig();
        config.path.pointCount = 100;
        config.maxPoses = 60;
        config.validate();

        CameraPath path = straightLine(0, 500, 5.0);
        List<Column> columns = SphereRig.columns(path, config);

        assertTrue(PoseRig.countFrames(columns) <= 60, "budget respected");
        assertFalse(columns.isEmpty(), "still produces something");
    }

    @Test
    @DisplayName("a saved path reloads unchanged")
    void jsonRoundTrip(@TempDir Path tempDir) throws IOException {
        CameraPath original = new CameraPath("myroute");
        original.tryAppend(1.5, 64.25, -3.75, 90.0, -10.0, 0.0);
        original.tryAppend(11.5, 70.25, -3.75, 45.0, 5.0, 0.0);

        Path file = tempDir.resolve("myroute.json");
        original.save(file);

        CameraPath loaded = CameraPath.load(file);
        assertEquals("myroute", loaded.name());
        assertEquals(original.sampleCount(), loaded.sampleCount());
        assertEquals(original.length(), loaded.length(), 1e-9);

        List<double[]> before = original.resample(4);
        List<double[]> after = loaded.resample(4);
        for (int i = 0; i < before.size(); i++) {
            assertEquals(before.get(i)[0], after.get(i)[0], 1e-9);
            assertEquals(before.get(i)[1], after.get(i)[1], 1e-9);
            assertEquals(before.get(i)[2], after.get(i)[2], 1e-9);
        }
    }
}
