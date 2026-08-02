package dev.minesplat.capture;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Capture parameters, loaded from {@code config/minesplat.json}.
 *
 * <p>Written back with defaults on first run so the file is self-documenting in place.
 */
public final class CaptureConfig {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Capture volume in absolute world coordinates, inclusive. Set with the wooden hoe or
     * {@code /minesplat bounds}.
     *
     * <p>An explicit Y range is what lets the rig skip terrain probing entirely: earlier versions
     * had to park the camera high above each column and wait for the heightmap to stream in before
     * they knew where to put it, which doubled the settle cost of every station.
     */
    public int minX = -64;
    public int minY = 64;
    public int minZ = -64;
    public int maxX = 64;
    public int maxY = 140;
    public int maxZ = 64;

    /**
     * Camera stations along each axis. Higher means more photos and better coverage.
     * A value of 1 places a single station at the centre of that axis.
     */
    public int subdivisionsX = 6;
    public int subdivisionsY = 3;
    public int subdivisionsZ = 6;

    /** Look directions per station, evenly spaced around the compass. */
    public int yawCount = 8;
    /** Rotates the yaw fan off the block grid, which improves coverage of axis-aligned walls. */
    public double yawOffsetDeg = 22.5;
    /** Degrees; positive looks down, matching Minecraft's convention. */
    public List<Double> pitches = new ArrayList<>(List.of(0.0, 25.0, 50.0));

    /**
     * Optional convergent ring outside the box aimed at its centre, for long-range consistency.
     * Zero disables it -- the lattice is what the subdivisions control, and adding unrequested
     * stations would make the frame count stop matching what you configured.
     */
    public int orbitCount = 0;
    public double orbitRadiusScale = 0.75;

    // ---------------------------------------------------------------- pacing

    /*
     * Settles are measured in wall-clock milliseconds, not frames.
     *
     * Frames are the wrong unit for "let the world stream in": chunk loading is disk and
     * generation bound, so it takes about the same wall time regardless of framerate. An earlier
     * version waited a fixed number of frames, which at the 6 fps a shader pack actually renders
     * at meant roughly a second, but on a lighter scene at 120 fps would have been 50 ms for the
     * same setting. Time makes the wait mean the same thing everywhere.
     */

    /** Wait after moving to a new (x, z) column -- the only move that streams in new chunks. */
    public int columnSettleMillis = 2500;
    /**
     * Wait after changing altitude within a column. Cheap because a chunk is a full column, so
     * vertical movement loads no new chunks.
     */
    public int layerSettleMillis = 500;
    /** Wait after turning in place. Loads nothing; only needs to cover shader response. */
    public int viewSettleMillis = 120;
    /** How long the loaded-chunk count must hold steady before a new column is considered ready. */
    public int chunkStableMillis = 1000;
    /** Rendered frames required in any state, so a stall cannot let a stale frame through. */
    public int minSettleFrames = 2;
    /** Hard ceiling on how long one station may stall waiting for terrain. */
    public int maxSettleMillis = 30000;
    /**
     * Also require the renderer to report terrain complete. Sodium bypasses vanilla's chunk build
     * queue, so this may be trivially true here; the chunk-count check is the load-bearing one.
     */
    public boolean requireTerrainComplete = true;

    // ------------------------------------------------------------------- io

    /**
     * Divides the captured resolution. Encoding cost scales with pixel count, so this is the
     * biggest single speed lever if a run is still too slow. Intrinsics are scaled to match.
     */
    public int screenshotDownscale = 1;
    /**
     * PNG encoding threads. Once settling is fast, encoding is the bottleneck: a 1920x1080 PNG
     * takes far longer to write than a frame takes to render.
     */
    public int imageWriterThreads = 4;
    /**
     * Frames allowed in the encode queue before capture stalls. Bounds memory -- each pending
     * frame holds a full off-heap image, 14 MB at 2560x1440.
     */
    public int maxPendingWrites = 8;

    /**
     * Capture aborts if free disk space falls below this. A run that fills the disk does not just
     * lose itself -- it takes the game down with it, and Minecraft cannot even write its own crash
     * report. Leaving headroom means the session still finishes cleanly and writes its model.
     */
    public long minFreeDiskMb = 4096;
    /** Refuse to start when the projected output will not fit. */
    public boolean checkDiskBeforeStart = true;
    /** Frames between free-space checks during a run. */
    public int diskCheckIntervalFrames = 25;

    // --------------------------------------------------------------- session

    /**
     * Freeze the world on start. Stops weather, the day cycle, mobs, and block ticks so nothing
     * moves between frames. Deliberately never unfrozen afterwards -- use {@code /tick unfreeze}.
     */
    public boolean freezeTicks = true;
    /** Lift the framerate cap during capture. The state machine advances per frame. */
    public boolean unlockFramerate = true;

    /** Raycasts per frame for points3D.txt. Zero disables point sampling. */
    public int pointsPerPose = 32;
    public double maxRayDistance = 160.0;

    /** Safety valve so a mis-set box cannot queue an unbounded capture. */
    public int maxPoses = 100000;

    /** Subdirectory under minesplat/ for this run; blank means timestamped. */
    public String sessionName = "";

    /** Settings for the secondary path mode. Boundary mode ignores this block entirely. */
    public PathConfig path = new PathConfig();

    /**
     * Photo spheres along a flown route -- the alternative to the boundary lattice, for scenes
     * that are long and thin rather than boxy.
     */
    public static final class PathConfig {
        /** Saved path to capture; blank uses the most recently recorded one. */
        public String pathName = "";
        /** Stations placed at equal arc-length intervals along the route. */
        public int pointCount = 24;
        /** Added to each station's recorded altitude. */
        public double heightOffset = 0.0;

        /**
         * Pitch rings, in degrees, positive looking down.
         *
         * <p>The default set stops well short of the zenith: sky holds no geometry to reconstruct,
         * so upward frames cost capture time and tend to seed floaters.
         */
        public List<Double> pitchRings = new ArrayList<>(List.of(-30.0, 0.0, 30.0, 60.0));
        /** Views in the horizon ring. Rings nearer the poles use proportionally fewer. */
        public int yawCountAtHorizon = 8;
        /** Scale each ring's yaw count by cos(pitch); see SphereRig.sphereViews. */
        public boolean scaleYawByPitch = true;
        public double yawOffsetDeg = 0.0;

        /** Minimum movement between recorded samples, in blocks. Stops hovering bloating the file. */
        public double minSampleDistance = 0.25;

        void validate() {
            pointCount = Math.max(1, pointCount);
            yawCountAtHorizon = Math.max(1, yawCountAtHorizon);
            minSampleDistance = Math.max(0.01, minSampleDistance);
            if (pitchRings == null || pitchRings.isEmpty()) {
                pitchRings = new ArrayList<>(List.of(0.0));
            } else {
                // Duplicate rings would emit identical views at identical poses.
                pitchRings = new ArrayList<>(pitchRings.stream().distinct().toList());
            }
        }
    }

    public static CaptureConfig load(Path file) throws IOException {
        if (!Files.exists(file)) {
            CaptureConfig fresh = new CaptureConfig();
            fresh.save(file);
            return fresh;
        }
        String json = Files.readString(file, StandardCharsets.UTF_8);
        CaptureConfig loaded = GSON.fromJson(json, CaptureConfig.class);
        return loaded == null ? new CaptureConfig() : loaded;
    }

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, GSON.toJson(this), StandardCharsets.UTF_8);
    }

    /** Normalises user-entered bounds and rejects values that would produce an empty rig. */
    public void validate() {
        if (minX > maxX) {
            int swap = minX;
            minX = maxX;
            maxX = swap;
        }
        if (minY > maxY) {
            int swap = minY;
            minY = maxY;
            maxY = swap;
        }
        if (minZ > maxZ) {
            int swap = minZ;
            minZ = maxZ;
            maxZ = swap;
        }
        subdivisionsX = Math.max(1, subdivisionsX);
        subdivisionsY = Math.max(1, subdivisionsY);
        subdivisionsZ = Math.max(1, subdivisionsZ);
        yawCount = Math.max(1, yawCount);
        if (pitches == null || pitches.isEmpty()) {
            pitches = new ArrayList<>(List.of(0.0));
        }
        columnSettleMillis = Math.max(0, columnSettleMillis);
        layerSettleMillis = Math.max(0, layerSettleMillis);
        viewSettleMillis = Math.max(0, viewSettleMillis);
        chunkStableMillis = Math.max(0, chunkStableMillis);
        minSettleFrames = Math.max(1, minSettleFrames);
        maxSettleMillis = Math.max(columnSettleMillis + chunkStableMillis, maxSettleMillis);
        minFreeDiskMb = Math.max(0, minFreeDiskMb);
        diskCheckIntervalFrames = Math.max(1, diskCheckIntervalFrames);
        screenshotDownscale = Math.max(1, screenshotDownscale);
        imageWriterThreads = Math.max(1, imageWriterThreads);
        maxPendingWrites = Math.max(1, maxPendingWrites);
        maxPoses = Math.max(1, maxPoses);
        if (path == null) {
            path = new PathConfig();
        }
        path.validate();
    }

    /**
     * Expected PNG size for one captured frame, in bytes.
     *
     * <p>Scaled from the raw RGBA size by a compression ratio measured on real captures: detailed
     * shader scenes came out at 0.58-0.60 of raw, or about 8 MB per frame at 2560x1417. An earlier
     * flat 3 MB guess under-reported disk use by nearly threefold, which is how a run managed to
     * fill a drive without the estimate ever looking alarming.
     */
    public long estimatedBytesPerFrame(int framebufferWidth, int framebufferHeight) {
        long width = Math.max(1, framebufferWidth / screenshotDownscale);
        long height = Math.max(1, framebufferHeight / screenshotDownscale);
        // Integer arithmetic: 0.6 has no exact binary form, and multiplying by it produced results
        // one byte off from the obvious expected value.
        return width * height * 4L * 6L / 10L;
    }

    public long minFreeDiskBytes() {
        return minFreeDiskMb * 1024L * 1024L;
    }

    /** Frames this configuration will produce, before the {@link #maxPoses} cap. */
    public long plannedFrames() {
        long lattice = (long) subdivisionsX * subdivisionsZ * subdivisionsY
            * yawCount * pitches.size();
        return lattice + (long) Math.max(0, orbitCount) * subdivisionsY;
    }
}
