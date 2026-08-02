package dev.minesplat.capture;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A flown route, and the arc-length resampling that turns it into evenly spaced capture stations.
 *
 * <p>Free of Minecraft types so the resampling can be asserted without a running game.
 */
public final class CameraPath {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Plain mutable DTO rather than a record, so serialisation does not depend on the bundled
     * Gson version supporting record components.
     */
    private static final class Sample {
        double x;
        double y;
        double z;
        double yaw;
        double pitch;

        Sample() {}

        Sample(double x, double y, double z, double yaw, double pitch) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
        }
    }

    private static final class PathFile {
        String name;
        List<Sample> samples = new ArrayList<>();
    }

    private final PathFile data = new PathFile();

    public CameraPath(String name) {
        data.name = name;
    }

    public String name() {
        return data.name == null ? "" : data.name;
    }

    public int sampleCount() {
        return data.samples.size();
    }

    /**
     * Appends a sample unless it is closer than {@code minDistance} to the previous one.
     *
     * <p>Without this, hovering in place writes twenty samples a second that all sit on top of
     * each other, bloating the file and contributing nothing to the route.
     *
     * @return whether the sample was kept
     */
    public boolean tryAppend(double x, double y, double z, double yaw, double pitch, double minDistance) {
        if (!data.samples.isEmpty()) {
            Sample last = data.samples.get(data.samples.size() - 1);
            double dx = x - last.x;
            double dy = y - last.y;
            double dz = z - last.z;
            if (dx * dx + dy * dy + dz * dz < minDistance * minDistance) {
                return false;
            }
        }
        data.samples.add(new Sample(x, y, z, yaw, pitch));
        return true;
    }

    /** Total route length in blocks. */
    public double length() {
        double total = 0.0;
        for (int i = 1; i < data.samples.size(); i++) {
            total += distance(data.samples.get(i - 1), data.samples.get(i));
        }
        return total;
    }

    /** Distance between consecutive stations for a given station count, or 0 if undefined. */
    public double stationSpacing(int count) {
        if (count <= 1) {
            return 0.0;
        }
        return length() / (count - 1);
    }

    /**
     * Places {@code count} stations at equal arc-length intervals along the route.
     *
     * <p>Spacing by distance rather than by sample index is the whole point. Samples arrive at a
     * fixed rate, so taking every Nth one would bunch stations wherever the flight was slow and
     * thin them out wherever it was fast -- exactly backwards from what coverage wants.
     *
     * <p>Returns positions only. Heading is deliberately not interpolated: yaw wraps at +/-180, so
     * a naive lerp swings the wrong way around the circle, and photo spheres generate their own
     * look directions regardless.
     *
     * @return list of {@code {x, y, z}}, at most {@code count} entries
     */
    public List<double[]> resample(int count) {
        if (data.samples.isEmpty()) {
            return Collections.emptyList();
        }
        if (data.samples.size() == 1 || count <= 0) {
            return List.of(position(data.samples.get(0)));
        }

        double[] cumulative = new double[data.samples.size()];
        for (int i = 1; i < data.samples.size(); i++) {
            cumulative[i] = cumulative[i - 1] + distance(data.samples.get(i - 1), data.samples.get(i));
        }
        double total = cumulative[cumulative.length - 1];

        // Recorded while stationary: every sample sits at the same place, so there is one distinct
        // viewpoint no matter how many stations were asked for.
        if (total <= 1.0e-9) {
            return List.of(position(data.samples.get(0)));
        }
        if (count == 1) {
            // Matches PoseRig.axisPositions: a single station means the middle, not an endpoint.
            return List.of(interpolateAt(cumulative, total / 2.0));
        }

        List<double[]> stations = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            stations.add(interpolateAt(cumulative, total * i / (count - 1.0)));
        }
        return stations;
    }

    private double[] interpolateAt(double[] cumulative, double target) {
        int high = data.samples.size() - 1;
        if (target >= cumulative[high]) {
            return position(data.samples.get(high));
        }
        // Binary search for the segment containing target; keeps resampling cheap on long routes.
        int low = 0;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (cumulative[mid + 1] < target) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }

        Sample a = data.samples.get(low);
        Sample b = data.samples.get(low + 1);
        double segment = cumulative[low + 1] - cumulative[low];
        double t = segment <= 1.0e-12 ? 0.0 : (target - cumulative[low]) / segment;
        return new double[] {
            a.x + (b.x - a.x) * t,
            a.y + (b.y - a.y) * t,
            a.z + (b.z - a.z) * t
        };
    }

    private static double[] position(Sample sample) {
        return new double[] { sample.x, sample.y, sample.z };
    }

    private static double distance(Sample a, Sample b) {
        double dx = b.x - a.x;
        double dy = b.y - a.y;
        double dz = b.z - a.z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    // ------------------------------------------------------------------ io

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, GSON.toJson(data), StandardCharsets.UTF_8);
    }

    public static CameraPath load(Path file) throws IOException {
        String json = Files.readString(file, StandardCharsets.UTF_8);
        PathFile parsed = GSON.fromJson(json, PathFile.class);
        String name = stripExtension(file.getFileName().toString());
        CameraPath path = new CameraPath(parsed != null && parsed.name != null ? parsed.name : name);
        if (parsed != null && parsed.samples != null) {
            path.data.samples.addAll(parsed.samples);
        }
        return path;
    }

    /** Saved paths, newest first. */
    public static List<Path> list(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return Collections.emptyList();
        }
        try (var stream = Files.list(directory)) {
            List<Path> files = new ArrayList<>(stream
                .filter(p -> p.getFileName().toString().endsWith(".json"))
                .toList());
            files.sort((a, b) -> {
                try {
                    return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a));
                } catch (IOException e) {
                    return 0;
                }
            });
            return files;
        }
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? fileName : fileName.substring(0, dot);
    }
}
