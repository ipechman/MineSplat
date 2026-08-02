package dev.minesplat.mixin;

import dev.minesplat.capture.CaptureController;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Two hooks: the real projection matrix, and end-of-frame to drive the capture state machine.
 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {

    /**
     * Captures the projection matrix the game actually rendered with.
     *
     * <p>Intrinsics are derived from this rather than the FOV setting, so they stay correct
     * whatever the aspect ratio, FOV encoding, or interfering mod.
     */
    @Inject(method = "getProjectionMatrix", at = @At("RETURN"))
    private void minesplat$captureProjection(float fovDegrees, CallbackInfoReturnable<Matrix4f> cir) {
        CaptureController.recordProjection(cir.getReturnValue());
    }

    /**
     * Advances the capture one step per rendered frame.
     *
     * <p>Frames are the right clock here, not ticks: settling is about the renderer catching up
     * with chunk uploads and shader convergence, and the framebuffer only holds a complete image
     * at this point.
     */
    @Inject(method = "render", at = @At("TAIL"))
    private void minesplat$onFrameRendered(RenderTickCounter tickCounter, boolean tick, CallbackInfo ci) {
        CaptureController.onFrameRendered();
    }
}
