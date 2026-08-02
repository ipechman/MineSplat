package dev.minesplat.capture;

import java.util.ArrayList;
import java.util.List;

/**
 * Photo-sphere tiling, and the mapping from a flown path to capture columns.
 *
 * <p>Free of Minecraft types so the layout can be asserted without a running game.
 */
public final class SphereRig {

    private SphereRig() {}

    /**
     * Yaw/pitch pairs tiling the sphere for one station.
     *
     * <p>Yaw count falls with {@code cos(pitch)}: a ring near the poles traces a smaller circle,
     * so it reaches the same angular overlap with fewer views. Holding the count constant would
     * spend frames re-photographing nearly the same thing.
     *
     * <p>Alternate rings are staggered by half a yaw step so views do not stack into vertical
     * seams, which leaves the gaps between rings unevenly covered.
     */
    public static List<double[]> sphereViews(CaptureConfig.PathConfig config) {
        List<double[]> views = new ArrayList<>();
        List<Double> rings = config.pitchRings;

        for (int ring = 0; ring < rings.size(); ring++) {
            double pitch = Math.max(-89.0, Math.min(89.0, rings.get(ring)));
            int yaws = yawCountForRing(config, pitch);
            double step = 360.0 / yaws;
            double stagger = (ring % 2 == 0) ? 0.0 : step / 2.0;
            for (int i = 0; i < yaws; i++) {
                views.add(new double[] { config.yawOffsetDeg + stagger + i * step, pitch });
            }
        }
        return views;
    }

    static int yawCountForRing(CaptureConfig.PathConfig config, double pitchDegrees) {
        if (!config.scaleYawByPitch) {
            return Math.max(1, config.yawCountAtHorizon);
        }
        double scaled = config.yawCountAtHorizon * Math.cos(Math.toRadians(pitchDegrees));
        return Math.max(1, (int) Math.round(scaled));
    }

    /** Frames captured at each station. */
    public static int framesPerStation(CaptureConfig.PathConfig config) {
        return sphereViews(config).size();
    }

    /**
     * Turns a route into capture columns, one per station.
     *
     * <p>A photo-sphere station is a {@link Column} with a single altitude and a large view list,
     * which is why the capture state machine needs no changes to support this mode.
     *
     * <p>Stations stay in flight order, which is already spatially coherent -- unlike the boundary
     * lattice, there is nothing to reorder for chunk locality.
     */
    public static List<Column> columns(CameraPath path, CaptureConfig config) {
        CaptureConfig.PathConfig pathConfig = config.path;
        List<double[]> stations = path.resample(pathConfig.pointCount);
        List<double[]> views = sphereViews(pathConfig);

        List<Column> columns = new ArrayList<>();
        long queued = 0;
        for (double[] station : stations) {
            if (queued + views.size() > config.maxPoses) {
                break;
            }
            columns.add(Column.lattice(
                station[0],
                station[2],
                new double[] { station[1] + pathConfig.heightOffset },
                views));
            queued += views.size();
        }
        return columns;
    }
}
