package dev.minesplat.capture;

import java.util.ArrayList;
import java.util.List;

/**
 * Lays out camera columns across the capture box.
 *
 * <p>Purely geometric and free of Minecraft types, so the layout can be asserted without a running
 * game.
 */
public final class PoseRig {

    private PoseRig() {}

    /**
     * Evenly spaced station coordinates along one axis, endpoints included.
     *
     * <p>A single subdivision sits at the centre rather than at {@code min}, since one station is
     * a request for a representative viewpoint, not a corner.
     */
    public static double[] axisPositions(double min, double max, int count) {
        if (count <= 1) {
            return new double[] { (min + max) / 2.0 };
        }
        double[] positions = new double[count];
        for (int i = 0; i < count; i++) {
            positions[i] = min + (max - min) * (i / (double) (count - 1));
        }
        return positions;
    }

    /**
     * Builds the column list for a capture.
     *
     * <p>Columns are ordered serpentine: each row of Z runs in the opposite direction to the last.
     * A plain raster order would jump the camera from one edge of the district back to the other
     * at every row change, discarding the entire loaded chunk set each time.
     */
    public static List<Column> generate(CaptureConfig config) {
        config.validate();

        double[] xs = axisPositions(config.minX, config.maxX, config.subdivisionsX);
        double[] zs = axisPositions(config.minZ, config.maxZ, config.subdivisionsZ);
        double[] ys = axisPositions(config.minY, config.maxY, config.subdivisionsY);

        List<double[]> views = new ArrayList<>();
        for (int i = 0; i < config.yawCount; i++) {
            double yaw = config.yawOffsetDeg + i * (360.0 / config.yawCount);
            for (double pitch : config.pitches) {
                views.add(new double[] { yaw, pitch });
            }
        }

        List<Column> columns = new ArrayList<>();
        long queued = 0;

        for (int ix = 0; ix < xs.length; ix++) {
            for (int j = 0; j < zs.length; j++) {
                int iz = (ix % 2 == 0) ? j : zs.length - 1 - j;
                Column column = Column.lattice(xs[ix] + 0.5, zs[iz] + 0.5, ys, views);
                if (queued + column.frameCount() > config.maxPoses) {
                    return columns;
                }
                columns.add(column);
                queued += column.frameCount();
            }
        }

        columns.addAll(orbitRing(config, ys, config.maxPoses - queued));
        return columns;
    }

    /**
     * Ring of convergent views outside the box, aimed at its centre.
     *
     * <p>Off by default. The lattice gives strong local detail but every station looks outward
     * from inside the volume; a ring looking inward ties distant parts of the scene into one
     * consistent global frame.
     */
    private static List<Column> orbitRing(CaptureConfig config, double[] yLevels, long budget) {
        List<Column> ring = new ArrayList<>();
        if (config.orbitCount <= 0 || budget <= 0) {
            return ring;
        }

        double centreX = (config.minX + config.maxX) / 2.0;
        double centreY = (config.minY + config.maxY) / 2.0;
        double centreZ = (config.minZ + config.maxZ) / 2.0;
        double width = config.maxX - config.minX;
        double depth = config.maxZ - config.minZ;
        double radius = config.orbitRadiusScale * Math.sqrt(width * width + depth * depth);
        double[] target = { centreX, centreY, centreZ };

        long queued = 0;
        for (int i = 0; i < config.orbitCount; i++) {
            double angle = (2.0 * Math.PI * i) / config.orbitCount;
            Column column = Column.aimed(
                centreX + radius * Math.cos(angle),
                centreZ + radius * Math.sin(angle),
                yLevels,
                target);
            if (queued + column.frameCount() > budget) {
                break;
            }
            ring.add(column);
            queued += column.frameCount();
        }
        return ring;
    }

    /** Total frames the rig will produce, for reporting before a run starts. */
    public static int countFrames(List<Column> columns) {
        int total = 0;
        for (Column column : columns) {
            total += column.frameCount();
        }
        return total;
    }
}
