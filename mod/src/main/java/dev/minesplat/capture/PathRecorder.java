package dev.minesplat.capture;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.Vec3d;

import java.nio.file.Path;

/**
 * Records the route the player flies, for later capture by {@link SphereRig}.
 *
 * <p>Samples on the client tick rather than per frame: 20 Hz is far denser than the station
 * spacing needs, and it keeps the file size independent of framerate.
 *
 * <p>Works with ticks frozen -- players are exempt from the freeze -- so a route can be flown under
 * exactly the conditions it will later be captured under.
 */
public final class PathRecorder {

    private PathRecorder() {}

    private static CameraPath recording;
    private static double minSampleDistance = 0.25;

    public static void register() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (recording == null || client.player == null) {
                return;
            }
            // Eye position, not feet: the capture camera is placed exactly here, so recording the
            // eye keeps the spheres where the view actually was during the flight.
            Vec3d eye = client.player.getEyePos();
            recording.tryAppend(eye.x, eye.y, eye.z,
                client.player.getYaw(), client.player.getPitch(), minSampleDistance);
        });
    }

    public static void start(String name, double minDistance) {
        recording = new CameraPath(name);
        minSampleDistance = minDistance;
    }

    /** Stops recording and returns the route, or {@code null} if none was in progress. */
    public static CameraPath stop() {
        CameraPath finished = recording;
        recording = null;
        return finished;
    }

    public static boolean isRecording() {
        return recording != null;
    }

    public static CameraPath current() {
        return recording;
    }

    public static Path pathsDirectory(MinecraftClient client) {
        return client.runDirectory.toPath().resolve("minesplat").resolve("paths");
    }
}
