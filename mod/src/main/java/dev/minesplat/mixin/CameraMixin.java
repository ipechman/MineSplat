package dev.minesplat.mixin;

import dev.minesplat.capture.CaptureController;
import dev.minesplat.pose.Pose;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Clamps the render camera to the exact pose being captured.
 *
 * <p>Positioning the player entity alone is not enough: the camera it derives adds eye height,
 * interpolates across partial ticks, and applies view bobbing. Any of those would leave the
 * rendered image a few centimetres or degrees away from the pose written to {@code images.txt},
 * which shows up later as a splat that will not converge and gives no clue why.
 *
 * <p>Runs at TAIL so vanilla finishes its own update first and this is the last word.
 */
@Mixin(Camera.class)
public abstract class CameraMixin {

    @Shadow
    protected abstract void setPos(Vec3d pos);

    @Shadow
    protected abstract void setRotation(float yaw, float pitch);

    @Inject(method = "update", at = @At("TAIL"))
    private void minesplat$forceCapturePose(CallbackInfo ci) {
        Pose pose = CaptureController.getForcedPose();
        if (pose == null) {
            return;
        }
        // setRotation also refreshes the quaternion and the billboard plane vectors, so it must be
        // called rather than writing the yaw/pitch fields directly.
        this.setRotation((float) pose.yaw(), (float) pose.pitch());
        this.setPos(new Vec3d(pose.x(), pose.y(), pose.z()));
    }
}
