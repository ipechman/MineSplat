package dev.minesplat.capture;

import dev.minesplat.pose.ColmapWriter;
import dev.minesplat.pose.Intrinsics;
import dev.minesplat.pose.Pose;
import dev.minesplat.pose.ScenePoint;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Drives a capture session: move, settle, photograph every view, advance.
 *
 * <p>Traversal is column-major on purpose. Only a change of (x, z) streams new chunks, so that is
 * the only move that pays a full settle; changing altitude or turning in place is near-free. See
 * {@link Column}.
 *
 * <p>Everything runs on the main thread from the end-of-frame hook. Minecraft ticks and renders on
 * the same thread, so moving the player from a render hook is safe and keeps the pose that was
 * rendered and the pose that was recorded trivially in sync. Only PNG encoding is handed off.
 */
public final class CaptureController {

    private static final Logger LOG = LoggerFactory.getLogger("minesplat");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** Minecraft's framerate slider treats its maximum as uncapped. */
    private static final int UNLIMITED_FPS = 260;

    private static CaptureController active;

    private enum State {
        COLUMN_SETTLE,
        LAYER_SETTLE,
        VIEW_SETTLE,
        /** Capture done; waiting for deferred framebuffer readbacks before writing the model. */
        FINALIZING,
        FINISHED
    }

    /** How long finalisation waits for outstanding readbacks before giving up on them. */
    private static final long FINALIZE_TIMEOUT_NANOS = 60L * 1_000_000_000L;

    private final MinecraftClient client;
    private final CaptureConfig config;
    private final List<Column> columns;
    private final ColmapWriter writer = new ColmapWriter();
    private final List<ScenePoint> points = new ArrayList<>();
    private final Path sessionDir;
    private final Path imagesDir;
    private final int plannedFrames;

    private final ExecutorService imageWriter;
    private final Semaphore writeSlots;
    private final AtomicInteger pendingWrites = new AtomicInteger();
    private final AtomicInteger failedWrites = new AtomicInteger();

    /** Which mode produced this run, for logs and the completion summary. */
    private String label = "boundary";
    private State state = State.COLUMN_SETTLE;
    private int columnIndex = 0;
    private int layerIndex = 0;
    private int viewIndex = 0;
    private int captured = 0;
    private int nextProgressReport;
    private List<Pose> layerPoses = Collections.emptyList();
    private Pose forcedPose;

    private int framesInState = 0;
    private long stateStartNanos = System.nanoTime();
    private long lastChunkChangeNanos = System.nanoTime();
    private int lastChunkCount = -1;
    private int timeouts = 0;
    private Matrix4f lastProjection;
    private final long startNanos = System.nanoTime();

    /**
     * Set by an encode worker when a PNG fails to write. The run then aborts instead of carrying
     * on -- a failing write is almost always a full disk, and continuing would keep filling it.
     */
    private volatile boolean writeFailed;
    private volatile String writeFailureReason = "";
    private String finishReason = "complete";
    private long finalizeDeadlineNanos;
    /** Frames whose image never landed, pruned from the model before it is written. */
    private final Set<String> failedImages = ConcurrentHashMap.newKeySet();

    // Saved so a session cannot permanently alter the user's settings. Tick freeze is excluded
    // on purpose -- see finish().
    private final boolean savedBobView;
    private final double savedFovEffect;
    private final boolean savedHudHidden;
    private final int savedMaxFps;
    private final boolean savedPauseOnLostFocus;
    private boolean warnedScreenOpen;

    private CaptureController(MinecraftClient client, CaptureConfig config,
                              List<Column> columns, Path sessionDir) {
        this.client = client;
        this.config = config;
        this.columns = columns;
        this.sessionDir = sessionDir;
        this.imagesDir = sessionDir.resolve("images");
        this.plannedFrames = PoseRig.countFrames(columns);
        this.nextProgressReport = Math.max(1, plannedFrames / 10);

        this.writeSlots = new Semaphore(config.maxPendingWrites);
        this.imageWriter = Executors.newFixedThreadPool(config.imageWriterThreads, runnable -> {
            Thread thread = new Thread(runnable, "minesplat-png");
            thread.setDaemon(true);
            return thread;
        });

        this.savedBobView = client.options.getBobView().getValue();
        this.savedFovEffect = client.options.getFovEffectScale().getValue();
        this.savedHudHidden = client.options.hudHidden;
        this.savedMaxFps = client.options.getMaxFps().getValue();
        this.savedPauseOnLostFocus = client.options.pauseOnLostFocus;

        // View bobbing offsets the rendered view from the pose we record, and dynamic FOV changes
        // the projection mid-session. Both silently corrupt the model, so force them off here
        // rather than trusting the user's settings to be right.
        client.options.getBobView().setValue(false);
        client.options.getFovEffectScale().setValue(0.0);
        client.options.hudHidden = true;
        // Alt-tabbing away would otherwise open the pause menu, which renders into the very
        // framebuffer we photograph -- every subsequent frame would have the menu baked into it.
        client.options.pauseOnLostFocus = false;
        if (config.unlockFramerate) {
            // The state machine advances once per rendered frame, so the framerate cap is a
            // direct cap on capture throughput.
            client.options.getMaxFps().setValue(UNLIMITED_FPS);
        }
    }

    public static boolean isActive() {
        return active != null;
    }

    /** Pose the camera mixin clamps to, or {@code null} when no capture is running. */
    public static Pose getForcedPose() {
        return active == null ? null : active.forcedPose;
    }

    /** Called from the GameRenderer mixin with the projection matrix actually used this frame. */
    public static void recordProjection(Matrix4f projection) {
        if (active != null) {
            active.lastProjection = new Matrix4f(projection);
        }
    }

    public static void onFrameRendered() {
        if (active != null) {
            active.step();
        }
    }

    public static void cancel() {
        if (active != null) {
            active.finish("cancelled");
        }
    }

    /** Boundary mode: lattice over the selected box. Returns the number of frames queued. */
    public static int start(MinecraftClient client, CaptureConfig config) throws IOException {
        config.validate();
        List<Column> columns = PoseRig.generate(config);
        if (columns.isEmpty()) {
            throw new IllegalStateException("rig produced no columns; check the bounds");
        }
        return begin(client, config, columns, "boundary");
    }

    /** Path mode: a photo sphere at each station along a flown route. */
    public static int startPath(MinecraftClient client, CaptureConfig config, CameraPath path)
            throws IOException {
        config.validate();
        List<Column> columns = SphereRig.columns(path, config);
        if (columns.isEmpty()) {
            throw new IllegalStateException("path '" + path.name() + "' has no samples to capture");
        }
        return begin(client, config, columns, "path " + path.name());
    }

    /**
     * Shared entry point for both modes.
     *
     * <p>Everything past rig construction is mode-agnostic: the state machine only ever sees a
     * list of columns, which is why photo spheres needed no changes here.
     */
    private static int begin(MinecraftClient client, CaptureConfig config,
                             List<Column> columns, String label) throws IOException {
        if (isActive()) {
            throw new IllegalStateException("a capture is already running");
        }
        if (client.world == null || client.player == null) {
            throw new IllegalStateException("no world loaded");
        }

        String name = config.sessionName == null || config.sessionName.isBlank()
            ? LocalDateTime.now().format(STAMP)
            : config.sessionName;
        Path sessionDir = client.runDirectory.toPath().resolve("minesplat").resolve(name);
        Files.createDirectories(sessionDir.resolve("images"));

        if (config.checkDiskBeforeStart) {
            requireDiskSpace(client, config, sessionDir, PoseRig.countFrames(columns));
        }

        active = new CaptureController(client, config, columns, sessionDir);
        active.label = label;
        if (config.freezeTicks) {
            freezeTicks(client);
        }
        active.beginColumn();

        LOG.info("MineSplat [{}]: {} stations / {} frames -> {}",
            label, columns.size(), active.plannedFrames, sessionDir);
        return active.plannedFrames;
    }

    private static final double MB = 1024.0 * 1024.0;
    private static final double GB = MB * 1024.0;

    /**
     * Refuses to start a run that will not fit on disk.
     *
     * <p>Worth being strict about: a capture that exhausts the drive does not merely fail, it takes
     * the game down, and Minecraft then cannot write its own crash report either. Far better to
     * decline up front with a number the user can act on.
     */
    private static void requireDiskSpace(MinecraftClient client, CaptureConfig config,
                                         Path sessionDir, int frames) throws IOException {
        Framebuffer framebuffer = client.getFramebuffer();
        long perFrame = config.estimatedBytesPerFrame(
            framebuffer.textureWidth, framebuffer.textureHeight);
        long needed = perFrame * frames;
        long reserve = config.minFreeDiskBytes();
        long usable = Files.getFileStore(sessionDir).getUsableSpace();

        if (usable >= needed + reserve) {
            LOG.info("MineSplat: {} frames need ~{} GB, {} GB free",
                frames, String.format("%.1f", needed / GB), String.format("%.1f", usable / GB));
            return;
        }
        throw new IllegalStateException(String.format(
            "not enough disk: %,d frames need ~%.1f GB (%.1f MB each at %dx%d) plus %.1f GB "
            + "reserve, but only %.1f GB is free. Lower the subdivisions, raise "
            + "screenshotDownscale, or free space.",
            frames, needed / GB, perFrame / MB,
            framebuffer.textureWidth / config.screenshotDownscale,
            framebuffer.textureHeight / config.screenshotDownscale,
            reserve / GB, usable / GB));
    }

    /**
     * Freezes the world so nothing moves between frames.
     *
     * <p>Chunk streaming is unaffected -- the freeze gates entity and block ticking, not the chunk
     * manager -- so the camera can still fly the rig. Must be submitted to the server thread.
     */
    private static void freezeTicks(MinecraftClient client) {
        IntegratedServer server = client.getServer();
        if (server == null) {
            LOG.warn("MineSplat: no integrated server, cannot freeze ticks "
                + "(run /tick freeze manually on a dedicated server)");
            return;
        }
        server.execute(() -> server.getTickManager().setFrozen(true));
        LOG.info("MineSplat: ticks frozen");
    }

    private void step() {
        if (state == State.FINISHED) {
            return;
        }
        if (state == State.FINALIZING) {
            tryFinalize();
            return;
        }
        if (client.world == null || client.player == null) {
            finish("world unloaded");
            return;
        }
        if (writeFailed) {
            finish("aborted: " + writeFailureReason);
            return;
        }
        if (captured > 0 && captured % config.diskCheckIntervalFrames == 0 && isDiskCritical()) {
            finish("aborted: free disk space below " + config.minFreeDiskMb + " MB");
            return;
        }

        if (client.currentScreen != null) {
            // Screens draw into the same framebuffer we photograph, so a frame taken now would
            // have chat or the pause menu baked into it. Stall, and restart the settle when it
            // closes so the next capture is a clean, fully converged frame.
            if (!warnedScreenOpen) {
                warnedScreenOpen = true;
                LOG.info("MineSplat: paused while a screen is open; closes will resume the capture");
            }
            framesInState = 0;
            stateStartNanos = System.nanoTime();
            return;
        }

        framesInState++;
        trackChunkStability();

        if (!isReady()) {
            return;
        }
        // Backpressure: stall rather than queue unbounded off-heap images. Each pending frame is
        // roughly 8 MB at 1080p, so an unbounded queue would exhaust memory on a large district.
        if (!writeSlots.tryAcquire()) {
            return;
        }

        captureFrame(forcedPose);
        advance();
    }

    private void trackChunkStability() {
        int chunkCount = client.world.getChunkManager().getLoadedChunkCount();
        if (chunkCount != lastChunkCount) {
            lastChunkCount = chunkCount;
            lastChunkChangeNanos = System.nanoTime();
        }
    }

    /**
     * Whether the frame on screen is safe to photograph.
     *
     * <p>Only a new column needs the full check. Capturing early bakes half-built chunks into the
     * training set, which is very hard to spot until the splat is already wrong.
     */
    private boolean isReady() {
        long now = System.nanoTime();
        long inStateMillis = (now - stateStartNanos) / 1_000_000L;

        if (inStateMillis >= config.maxSettleMillis) {
            onSettleTimeout();
            return true;
        }
        // A frame floor as well as a time floor: if the game stalls, wall time can elapse without
        // anything being redrawn, and the framebuffer would still hold the previous station.
        if (framesInState < config.minSettleFrames) {
            return false;
        }

        long required = switch (state) {
            case COLUMN_SETTLE -> config.columnSettleMillis;
            case LAYER_SETTLE -> config.layerSettleMillis;
            default -> config.viewSettleMillis;
        };
        if (inStateMillis < required) {
            return false;
        }
        if (config.requireTerrainComplete && !client.worldRenderer.isTerrainRenderComplete()) {
            return false;
        }
        // Chunk streaming only happens on a horizontal move, so this is the one state that has to
        // wait for the loaded set to stop growing.
        if (state != State.COLUMN_SETTLE) {
            return true;
        }
        return (now - lastChunkChangeNanos) / 1_000_000L >= config.chunkStableMillis;
    }

    private void onSettleTimeout() {
        timeouts++;
        if (timeouts == 1) {
            LOG.warn("MineSplat: column {} hit the {} ms settle ceiling. If this repeats, chunks "
                + "may not be streaming -- try freezeTicks=false in the config.",
                columnIndex, config.maxSettleMillis);
        }
    }

    /** Cheap enough at the configured interval; a full disk is worth a syscall to avoid. */
    private boolean isDiskCritical() {
        try {
            return Files.getFileStore(sessionDir).getUsableSpace() < config.minFreeDiskBytes();
        } catch (IOException e) {
            LOG.warn("MineSplat: could not read free disk space", e);
            return false;
        }
    }

    private void beginColumn() {
        layerIndex = 0;
        viewIndex = 0;
        layerPoses = columns.get(columnIndex).layerPoses(0);
        forcedPose = layerPoses.get(0);
        placeCamera(forcedPose);
        enterState(State.COLUMN_SETTLE);
    }

    private void advance() {
        captured++;
        reportProgress();
        viewIndex++;

        if (viewIndex < layerPoses.size()) {
            forcedPose = layerPoses.get(viewIndex);
            placeCamera(forcedPose);
            enterState(State.VIEW_SETTLE);
            return;
        }

        viewIndex = 0;
        layerIndex++;
        Column column = columns.get(columnIndex);
        if (layerIndex < column.layerCount()) {
            layerPoses = column.layerPoses(layerIndex);
            forcedPose = layerPoses.get(0);
            placeCamera(forcedPose);
            enterState(State.LAYER_SETTLE);
            return;
        }

        columnIndex++;
        if (columnIndex >= columns.size()) {
            finish("complete");
        } else {
            beginColumn();
        }
    }

    private void enterState(State next) {
        state = next;
        framesInState = 0;
        stateStartNanos = System.nanoTime();
    }

    private void placeCamera(Pose pose) {
        var player = client.player;
        // Positions the entity so chunk loading follows the camera. The mixin still overrides the
        // render camera, which removes eye-height offset and partial-tick interpolation.
        player.refreshPositionAndAngles(pose.x(), pose.y(), pose.z(),
            (float) pose.yaw(), (float) pose.pitch());
        player.setVelocity(Vec3d.ZERO);
        // Clearing the previous-tick angles too, so nothing interpolates from the old station.
        player.lastYaw = (float) pose.yaw();
        player.lastPitch = (float) pose.pitch();
    }

    private void captureFrame(Pose pose) {
        if (lastProjection == null) {
            LOG.error("MineSplat: no projection matrix seen yet; skipping frame {}", captured);
            writeSlots.release();
            return;
        }
        Framebuffer framebuffer = client.getFramebuffer();
        int downscale = config.screenshotDownscale;
        int width = framebuffer.textureWidth;
        int height = framebuffer.textureHeight;

        // Intrinsics come from the matrix the game actually rendered with, never from the FOV
        // setting -- see Intrinsics.fromProjection for why.
        Intrinsics intrinsics = Intrinsics
            .fromProjection(lastProjection.m00(), lastProjection.m11(),
                lastProjection.m20(), lastProjection.m21(), width, height)
            .downscaled(downscale);

        String imageName = String.format("%06d.png", captured);
        writer.addFrame(imageName, pose, intrinsics);

        if (config.pointsPerPose > 0) {
            points.addAll(PointCloudSampler.sample(
                client.world, client.player, pose, config.pointsPerPose, config.maxRayDistance));
        }

        Path target = imagesDir.resolve(imageName);
        pendingWrites.incrementAndGet();
        ScreenshotRecorder.takeScreenshot(framebuffer, downscale, image ->
            submitWrite(image, target, intrinsics.width(), intrinsics.height()));
    }

    /**
     * Hands the frame to a worker for PNG encoding.
     *
     * <p>Encoding a full-resolution PNG takes far longer than rendering a frame, so doing it inline
     * would make it the bottleneck of the whole capture. The image is owned by exactly one thread
     * from here on.
     *
     * <p>Called from {@code RenderSystem.executePendingTasks} on the render thread -- Minecraft
     * defers the framebuffer readback rather than running the consumer inline -- so this must never
     * throw. An escaping exception here does not fail one frame, it crashes the game.
     */
    private void submitWrite(NativeImage image, Path target, int expectedWidth, int expectedHeight) {
        try {
            imageWriter.execute(() -> encode(image, target, expectedWidth, expectedHeight));
        } catch (RejectedExecutionException e) {
            // The pool was already shut down. Finalisation waits for outstanding captures now, so
            // this should not happen -- but the readback is asynchronous, so falling back to an
            // inline write is far better than taking the client down over the last frame.
            LOG.warn("MineSplat: encode pool closed, writing {} inline", target.getFileName());
            encode(image, target, expectedWidth, expectedHeight);
        } catch (Throwable t) {
            LOG.error("MineSplat: unexpected error queuing {}", target, t);
            recordWriteFailure(target.getFileName().toString(), String.valueOf(t.getMessage()));
            image.close();
            pendingWrites.decrementAndGet();
            writeSlots.release();
        }
    }

    private void encode(NativeImage image, Path target, int expectedWidth, int expectedHeight) {
        String imageName = target.getFileName().toString();
        try (NativeImage owned = image) {
            if (owned.getWidth() != expectedWidth || owned.getHeight() != expectedHeight) {
                // Intrinsics were computed against this size, so a mismatch puts cx/cy in the
                // wrong place. Loud error rather than a silent rescale.
                throw new IOException(String.format("%s is %dx%d but intrinsics assume %dx%d",
                    imageName, owned.getWidth(), owned.getHeight(), expectedWidth, expectedHeight));
            }
            owned.writeTo(target);
        } catch (IOException e) {
            LOG.error("MineSplat: failed writing {}", target, e);
            // First failure stops the run. Previously the capture carried on, which turned a full
            // disk into 200 zero-byte files, a model referencing them, and eventually a crash with
            // no room left even to write the crash report.
            recordWriteFailure(imageName, e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            pendingWrites.decrementAndGet();
            writeSlots.release();
        }
    }

    private void recordWriteFailure(String imageName, String reason) {
        failedWrites.incrementAndGet();
        failedImages.add(imageName);
        writeFailureReason = reason;
        writeFailed = true;
    }

    private void reportProgress() {
        if (captured < nextProgressReport) {
            return;
        }
        nextProgressReport += Math.max(1, plannedFrames / 10);
        double elapsed = (System.nanoTime() - startNanos) / 1e9;
        double rate = captured / Math.max(elapsed, 1e-6);
        double remaining = (plannedFrames - captured) / Math.max(rate, 1e-6);
        String message = String.format("MineSplat: %d/%d frames (%.0f%%), %.1f fps, ~%s left",
            captured, plannedFrames, 100.0 * captured / plannedFrames, rate, formatDuration(remaining));
        LOG.info(message);
        sendMessage(message);
    }

    private static String formatDuration(double seconds) {
        long total = (long) Math.max(0, seconds);
        if (total < 60) {
            return total + "s";
        }
        if (total < 3600) {
            return (total / 60) + "m" + (total % 60) + "s";
        }
        return (total / 3600) + "h" + ((total % 3600) / 60) + "m";
    }

    /**
     * Stops capturing and begins finalisation.
     *
     * <p>The model is not written here. Minecraft defers framebuffer readback, so the last frames
     * requested may not have reached their callbacks yet; writing now would both miss them and,
     * once the pool was closed, crash the client when they arrived. {@link #tryFinalize} polls for
     * them instead.
     */
    private void finish(String reason) {
        if (state == State.FINALIZING || state == State.FINISHED) {
            return;
        }
        state = State.FINALIZING;
        finishReason = reason;
        finalizeDeadlineNanos = System.nanoTime() + FINALIZE_TIMEOUT_NANOS;
        forcedPose = null;

        client.options.getBobView().setValue(savedBobView);
        client.options.getFovEffectScale().setValue(savedFovEffect);
        client.options.hudHidden = savedHudHidden;
        client.options.getMaxFps().setValue(savedMaxFps);
        client.options.pauseOnLostFocus = savedPauseOnLostFocus;
        // Ticks are deliberately left frozen. Use /tick unfreeze when you are done inspecting.
    }

    /**
     * Waits for outstanding readbacks, then writes the model.
     *
     * <p>Polled once per frame rather than blocking. The pending screenshot callbacks are dispatched
     * from {@code RenderSystem.executePendingTasks} on this very thread, so blocking here would
     * deadlock: the work being waited on could never run.
     */
    private void tryFinalize() {
        boolean outstanding = pendingWrites.get() > 0;
        if (outstanding && System.nanoTime() < finalizeDeadlineNanos) {
            return;
        }
        if (outstanding) {
            LOG.warn("MineSplat: {} readbacks never arrived; finalising without them",
                pendingWrites.get());
        }

        state = State.FINISHED;
        imageWriter.shutdown();
        try {
            if (!imageWriter.awaitTermination(30, TimeUnit.SECONDS)) {
                LOG.warn("MineSplat: {} image writes still pending after 30s", pendingWrites.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        String reason = finishReason;
        try {
            // Prune anything whose PNG never landed, so the model never lists a missing or
            // zero-byte image. Safe to do here: the encode pool has already drained.
            int dropped = writer.removeFrames(failedImages);
            if (dropped > 0) {
                LOG.warn("MineSplat: dropped {} frames whose image failed to write", dropped);
            }

            writer.addPoints(points);
            writer.write(sessionDir.resolve("sparse").resolve("0"));
            // Sidecar of raw Minecraft poses so verify_poses.py can check the conversion.
            writer.writePoseLog(sessionDir.resolve("minecraft_poses.csv"));

            double elapsed = (System.nanoTime() - startNanos) / 1e9;
            String summary = String.format("MineSplat [%s] %s: %d images, %d points in %s -> %s",
                label, reason, writer.frameCount(), writer.pointCount(),
                formatDuration(elapsed), sessionDir);
            LOG.info(summary);
            sendMessage(summary);
            if (failedWrites.get() > 0) {
                sendMessage(String.format(
                    "MineSplat: %d image writes FAILED and were removed from the model (%s)",
                    failedWrites.get(), writeFailureReason));
            }
            if (config.freezeTicks) {
                sendMessage("MineSplat: ticks left frozen; /tick unfreeze to resume");
            }
        } catch (IOException e) {
            LOG.error("MineSplat: failed writing COLMAP model", e);
            sendMessage("MineSplat: failed writing COLMAP model, see log");
        }
        active = null;
    }

    private void sendMessage(String message) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal(message), false);
        }
    }

    public static String status() {
        if (active == null) {
            return "MineSplat: idle";
        }
        CaptureController c = active;
        double elapsed = (System.nanoTime() - c.startNanos) / 1e9;
        return String.format("MineSplat: column %d/%d, frame %d/%d, %s, %.1f fps, %d queued",
            c.columnIndex + 1, c.columns.size(), c.captured, c.plannedFrames,
            c.state, c.captured / Math.max(elapsed, 1e-6), c.pendingWrites.get());
    }
}
