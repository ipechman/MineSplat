package dev.minesplat.capture;

import dev.minesplat.pose.Pose;
import dev.minesplat.pose.PoseMath;

import java.util.ArrayList;
import java.util.List;

/**
 * One horizontal position, photographed at several altitudes and from several directions.
 *
 * <p>The nesting is deliberate and is the main reason captures are fast. A Minecraft chunk is a
 * full vertical column, so moving up or down inside one loads nothing new, and turning on the spot
 * loads nothing at all. Only a change of (x, z) forces chunk streaming. Making that the outermost
 * loop means the expensive wait happens once per column rather than once per frame.
 */
public final class Column {

    public final double x;
    public final double z;

    private final double[] yLevels;
    /** Yaw/pitch pairs, or null when this column aims at a fixed target instead. */
    private final List<double[]> views;
    /** World-space point to aim at, used by the orbit ring; null for lattice columns. */
    private final double[] aimTarget;

    private Column(double x, double z, double[] yLevels, List<double[]> views, double[] aimTarget) {
        this.x = x;
        this.z = z;
        this.yLevels = yLevels;
        this.views = views;
        this.aimTarget = aimTarget;
    }

    public static Column lattice(double x, double z, double[] yLevels, List<double[]> views) {
        return new Column(x, z, yLevels, views, null);
    }

    public static Column aimed(double x, double z, double[] yLevels, double[] aimTarget) {
        return new Column(x, z, yLevels, null, aimTarget);
    }

    public int layerCount() {
        return yLevels.length;
    }

    public int viewsPerLayer() {
        return views == null ? 1 : views.size();
    }

    public int frameCount() {
        return layerCount() * viewsPerLayer();
    }

    /**
     * Poses for one altitude of this column.
     *
     * <p>Aimed columns recompute their look direction per layer, because the direction to the
     * target depends on the altitude.
     */
    public List<Pose> layerPoses(int layerIndex) {
        double y = yLevels[layerIndex];
        List<Pose> poses = new ArrayList<>();
        if (aimTarget != null) {
            double[] look = PoseMath.lookAt(new double[] { x, y, z }, aimTarget);
            poses.add(new Pose(x, y, z, look[0], look[1]));
        } else {
            for (double[] view : views) {
                poses.add(new Pose(x, y, z, view[0], view[1]));
            }
        }
        return poses;
    }
}
