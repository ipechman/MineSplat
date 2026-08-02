package dev.minesplat.pose;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Emits a COLMAP text model: {@code cameras.txt}, {@code images.txt}, {@code points3D.txt}.
 *
 * <p>Consumed directly by the INRIA 3DGS reference implementation via {@code -s <session>}, which
 * expects the three files under {@code sparse/0/} alongside an {@code images/} directory.
 */
public final class ColmapWriter {

    /** Every number goes through Locale.ROOT: a comma decimal separator would corrupt the model. */
    private static final Locale FMT = Locale.ROOT;

    private final List<Frame> frames = new ArrayList<>();
    private final List<Intrinsics> cameras = new ArrayList<>();
    private final List<ScenePoint> points = new ArrayList<>();

    private record Frame(String name, Pose pose, int cameraId) {}

    /**
     * Registers one captured image. Frames sharing intrinsics reuse a single camera entry, which
     * is the common case; a new entry appears only if the projection genuinely changed.
     */
    public void addFrame(String imageName, Pose pose, Intrinsics intrinsics) {
        int cameraId = -1;
        for (int i = 0; i < cameras.size(); i++) {
            if (cameras.get(i).matches(intrinsics)) {
                cameraId = i + 1;
                break;
            }
        }
        if (cameraId == -1) {
            cameras.add(intrinsics);
            cameraId = cameras.size();
        }
        frames.add(new Frame(imageName, pose, cameraId));
    }

    public void addPoints(List<ScenePoint> scenePoints) {
        points.addAll(scenePoints);
    }

    /**
     * Drops frames whose image never made it to disk.
     *
     * <p>A pose is registered when the frame is captured, but the PNG is encoded on a worker and
     * can still fail afterwards -- a full disk being the obvious way. Without this, the model would
     * list images that are missing or zero bytes, and the trainer would fail partway through a run
     * that looked fine when it was written.
     *
     * <p>Unused camera entries are left in place: COLMAP tolerates them, and renumbering would
     * invalidate the camera ids already recorded on the surviving frames.
     *
     * @return how many frames were removed
     */
    public int removeFrames(Collection<String> imageNames) {
        if (imageNames.isEmpty()) {
            return 0;
        }
        Set<String> doomed = new HashSet<>(imageNames);
        int before = frames.size();
        frames.removeIf(frame -> doomed.contains(frame.name()));
        return before - frames.size();
    }

    public int frameCount() {
        return frames.size();
    }

    public int pointCount() {
        return points.size();
    }

    /** Writes the three model files into {@code sparseDir} (typically {@code sparse/0}). */
    public void write(Path sparseDir) throws IOException {
        Files.createDirectories(sparseDir);
        writeCameras(sparseDir.resolve("cameras.txt"));
        writeImages(sparseDir.resolve("images.txt"));
        writePoints(sparseDir.resolve("points3D.txt"));
    }

    /**
     * Writes the raw Minecraft pose for every frame, alongside the COLMAP model.
     *
     * <p>Not part of the COLMAP format and ignored by trainers. It exists so the verifier can
     * recompute the conversion from first principles and compare against {@code images.txt}.
     * Without it there is nothing to check the export against: a transposed rotation still yields
     * a self-consistent model that reprojects plausibly and trains into mush.
     */
    public void writePoseLog(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write("image_name,x,y,z,yaw,pitch\n");
            for (Frame frame : frames) {
                Pose pose = frame.pose();
                out.write(String.format(FMT, "%s,%.10f,%.10f,%.10f,%.10f,%.10f%n",
                    frame.name(), pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch()));
            }
        }
    }

    private void writeCameras(Path file) throws IOException {
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write("# Camera list with one line of data per camera:\n");
            out.write("#   CAMERA_ID, MODEL, WIDTH, HEIGHT, PARAMS[]\n");
            out.write(String.format(FMT, "# Number of cameras: %d%n", cameras.size()));
            for (int i = 0; i < cameras.size(); i++) {
                Intrinsics c = cameras.get(i);
                out.write(String.format(FMT, "%d PINHOLE %d %d %.10f %.10f %.10f %.10f%n",
                    i + 1, c.width(), c.height(), c.fx(), c.fy(), c.cx(), c.cy()));
            }
        }
    }

    private void writeImages(Path file) throws IOException {
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write("# Image list with two lines of data per image:\n");
            out.write("#   IMAGE_ID, QW, QX, QY, QZ, TX, TY, TZ, CAMERA_ID, NAME\n");
            out.write("#   POINTS2D[] as (X, Y, POINT3D_ID)\n");
            out.write(String.format(FMT, "# Number of images: %d, mean observations per image: 0%n",
                frames.size()));
            for (int i = 0; i < frames.size(); i++) {
                Frame frame = frames.get(i);
                double[] c = frame.pose().toColmap();
                out.write(String.format(FMT, "%d %.10f %.10f %.10f %.10f %.10f %.10f %.10f %d %s%n",
                    i + 1, c[0], c[1], c[2], c[3], c[4], c[5], c[6], frame.cameraId(), frame.name()));
                // Mandatory second line per image. We have no 2D observations, but COLMAP readers
                // advance two lines per record, so omitting it desynchronises the whole file.
                out.write("\n");
            }
        }
    }

    private void writePoints(Path file) throws IOException {
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write("# 3D point list with one line of data per point:\n");
            out.write("#   POINT3D_ID, X, Y, Z, R, G, B, ERROR, TRACK[] as (IMAGE_ID, POINT2D_IDX)\n");
            out.write(String.format(FMT, "# Number of points: %d, mean track length: 0%n", points.size()));
            for (int i = 0; i < points.size(); i++) {
                ScenePoint p = points.get(i);
                // Empty track list: readers slice elements past the error column, so zero entries
                // parse cleanly. Error 0 marks these as exact rather than triangulated.
                out.write(String.format(FMT, "%d %.6f %.6f %.6f %d %d %d 0%n",
                    i + 1, p.x(), p.y(), p.z(), p.r(), p.g(), p.b()));
            }
        }
    }
}
