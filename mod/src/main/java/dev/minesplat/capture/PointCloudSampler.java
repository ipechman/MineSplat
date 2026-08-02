package dev.minesplat.capture;

import dev.minesplat.pose.Pose;
import dev.minesplat.pose.PoseMath;
import dev.minesplat.pose.ScenePoint;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Builds the sparse cloud for {@code points3D.txt} by raycasting from each captured pose.
 *
 * <p>COLMAP models normally get this from triangulated SfM features -- exactly what fails on
 * Minecraft's repetitive textures. Since the geometry is known exactly, casting rays against it is
 * both cheaper and more accurate, and gives 3DGS real surfaces to initialise Gaussians on instead
 * of an empty file.
 *
 * <p>Colours come from each block's map colour rather than its texture. That is an approximation --
 * a flat average per block type, ignoring the texture detail and any biome tint -- but it puts
 * initial Gaussians in roughly the right part of colour space, and training corrects the rest.
 */
public final class PointCloudSampler {

    private PointCloudSampler() {}

    /**
     * Casts {@code count} rays spread across the camera frustum and returns the surface hits.
     *
     * <p>Directions are jittered deterministically per pose: a fixed pattern would sample the same
     * relative angles from every station and leave visible gaps, while an unseeded random pattern
     * would make runs non-reproducible.
     */
    public static List<ScenePoint> sample(ClientWorld world, Entity viewer, Pose pose,
                                          int count, double maxDistance) {
        List<ScenePoint> points = new ArrayList<>();
        if (world == null || viewer == null || count <= 0) {
            return points;
        }

        Vec3d origin = new Vec3d(pose.x(), pose.y(), pose.z());
        long seed = Double.doubleToLongBits(pose.x())
            ^ (Double.doubleToLongBits(pose.y()) * 31L)
            ^ (Double.doubleToLongBits(pose.z()) * 131L)
            ^ (Double.doubleToLongBits(pose.yaw()) * 8191L)
            ^ (Double.doubleToLongBits(pose.pitch()) * 524287L);
        Random random = new Random(seed);

        // Roughly the vanilla 70-degree frustum; exact coverage does not matter for initialisation.
        double halfFovRad = Math.toRadians(35.0);
        double[] forward = PoseMath.forward(pose.yaw(), pose.pitch());
        double[] right = PoseMath.right(pose.yaw());
        double[] up = PoseMath.up(pose.yaw(), pose.pitch());

        for (int i = 0; i < count; i++) {
            double u = (random.nextDouble() * 2.0 - 1.0) * Math.tan(halfFovRad) * (16.0 / 9.0);
            double v = (random.nextDouble() * 2.0 - 1.0) * Math.tan(halfFovRad);

            Vec3d direction = new Vec3d(
                forward[0] + right[0] * u + up[0] * v,
                forward[1] + right[1] * u + up[1] * v,
                forward[2] + right[2] * u + up[2] * v
            ).normalize();

            Vec3d end = origin.add(direction.multiply(maxDistance));
            BlockHitResult hit = world.raycast(new RaycastContext(
                origin, end,
                RaycastContext.ShapeType.COLLIDER,
                // Fluids are excluded: water surfaces are animated and translucent, so seeding
                // Gaussians on them adds floaters rather than structure.
                RaycastContext.FluidHandling.NONE,
                viewer
            ));

            if (hit == null || hit.getType() != HitResult.Type.BLOCK) {
                continue;
            }
            BlockPos blockPos = hit.getBlockPos();
            BlockState state = world.getBlockState(blockPos);
            if (state.isAir()) {
                continue;
            }
            int packed = state.getMapColor(world, blockPos).color;
            Vec3d p = hit.getPos();
            points.add(ScenePoint.fromPackedRgb(p.x, p.y, p.z, packed));
        }
        return points;
    }
}
