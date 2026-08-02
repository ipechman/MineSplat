package dev.minesplat;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import dev.minesplat.capture.CameraPath;
import dev.minesplat.capture.CaptureConfig;
import dev.minesplat.capture.CaptureController;
import dev.minesplat.capture.Column;
import dev.minesplat.capture.PathRecorder;
import dev.minesplat.capture.PoseRig;
import dev.minesplat.capture.Selection;
import dev.minesplat.capture.SphereRig;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

public class MineSplatClient implements ClientModInitializer {

    private static final Logger LOG = LoggerFactory.getLogger("minesplat");
    private static final DateTimeFormatter PATH_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final double GB = 1024.0 * 1024.0 * 1024.0;

    private static Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("minesplat.json");
    }

    @Override
    public void onInitializeClient() {
        Selection.register(MineSplatClient::onSelectionComplete, MineSplatClient::chat);
        PathRecorder.register();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) ->
            dispatcher.register(buildCommand()));
        LOG.info("MineSplat ready; config at {}", configPath());
    }

    /** Applied as soon as both corners exist, so {@code /minesplat start} needs no extra step. */
    private static void onSelectionComplete(net.minecraft.util.math.BlockPos a,
                                            net.minecraft.util.math.BlockPos b) {
        try {
            CaptureConfig config = CaptureConfig.load(configPath());
            Selection.applyTo(config, a, b);
            config.save(configPath());
            chat(String.format("MineSplat: %,d frames planned (%s)",
                config.plannedFrames(), subdivisionSummary(config)));
        } catch (IOException e) {
            LOG.error("MineSplat: failed saving selection", e);
            chat("MineSplat: failed saving selection, see log");
        }
    }

    private LiteralArgumentBuilder<FabricClientCommandSource> buildCommand() {
        return ClientCommandManager.literal("minesplat")
            .then(planCommand())
            .then(selCommand())
            .then(boundsCommand())
            .then(subdivCommand())
            .then(pathCommand())
            .then(ClientCommandManager.literal("start").executes(this::startCapture))
            .then(ClientCommandManager.literal("stop").executes(ctx -> {
                CaptureController.cancel();
                reply(ctx, "MineSplat: stopped");
                return 1;
            }))
            .then(ClientCommandManager.literal("status").executes(ctx -> {
                reply(ctx, CaptureController.status());
                return 1;
            }));
    }

    private LiteralArgumentBuilder<FabricClientCommandSource> planCommand() {
        return ClientCommandManager.literal("plan").executes(ctx -> withConfig(ctx, config -> {
            List<Column> columns = PoseRig.generate(config);
            int frames = PoseRig.countFrames(columns);
            reply(ctx, String.format("box X[%d..%d] Y[%d..%d] Z[%d..%d]",
                config.minX, config.maxX, config.minY, config.maxY, config.minZ, config.maxZ));
            reply(ctx, String.format("%s -> %d columns, %,d frames",
                subdivisionSummary(config), columns.size(), frames));
            if (frames < config.plannedFrames()) {
                reply(ctx, String.format("capped by maxPoses=%d (wanted %,d)",
                    config.maxPoses, config.plannedFrames()));
            }
            reply(ctx, diskEstimate(config, frames));
        }));
    }

    /**
     * Projected output size against actual free space.
     *
     * <p>Resolution-aware rather than a flat per-frame guess. The previous flat 3 MB estimate was
     * nearly threefold low against real captures (~8 MB at 2560x1417), so a run could look
     * comfortably sized right up until it filled the drive.
     */
    private static String diskEstimate(CaptureConfig config, int frames) {
        MinecraftClient client = MinecraftClient.getInstance();
        var framebuffer = client.getFramebuffer();
        int width = framebuffer.textureWidth / config.screenshotDownscale;
        int height = framebuffer.textureHeight / config.screenshotDownscale;
        long perFrame = config.estimatedBytesPerFrame(
            framebuffer.textureWidth, framebuffer.textureHeight);
        double needed = perFrame * (double) frames / GB;

        String free = "";
        try {
            long usable = Files.getFileStore(client.runDirectory.toPath()).getUsableSpace();
            free = String.format(", %.1f GB free%s", usable / GB,
                usable < perFrame * (double) frames + config.minFreeDiskBytes()
                    ? " - WILL NOT FIT, capture will refuse to start" : "");
        } catch (IOException ignored) {
            // Free space is advisory here; the hard check happens at start.
        }
        return String.format("~%.1f GB at %dx%d (%.1f MB/frame)%s",
            needed, width, height, perFrame / (1024.0 * 1024.0), free);
    }

    private LiteralArgumentBuilder<FabricClientCommandSource> selCommand() {
        return ClientCommandManager.literal("sel")
            .executes(ctx -> {
                reply(ctx, Selection.describe());
                return 1;
            })
            .then(ClientCommandManager.literal("clear").executes(ctx -> {
                Selection.clear();
                reply(ctx, "MineSplat: selection cleared");
                return 1;
            }));
    }

    /**
     * {@code /minesplat bounds x1 y1 z1 x2 y2 z2}.
     *
     * <p>Built from named locals rather than inline nesting; six chained brigadier arguments in
     * one expression is a paren-counting exercise with no upside.
     */
    private LiteralArgumentBuilder<FabricClientCommandSource> boundsCommand() {
        RequiredArgumentBuilder<FabricClientCommandSource, Integer> z2 =
            intArg("z2").executes(ctx -> withConfig(ctx, config -> {
                config.minX = IntegerArgumentType.getInteger(ctx, "x1");
                config.minY = IntegerArgumentType.getInteger(ctx, "y1");
                config.minZ = IntegerArgumentType.getInteger(ctx, "z1");
                config.maxX = IntegerArgumentType.getInteger(ctx, "x2");
                config.maxY = IntegerArgumentType.getInteger(ctx, "y2");
                config.maxZ = IntegerArgumentType.getInteger(ctx, "z2");
                config.validate();
                config.save(configPath());
                reply(ctx, String.format("MineSplat box: X[%d..%d] Y[%d..%d] Z[%d..%d], %,d frames",
                    config.minX, config.maxX, config.minY, config.maxY,
                    config.minZ, config.maxZ, config.plannedFrames()));
            }));

        return ClientCommandManager.literal("bounds")
            .then(intArg("x1")
                .then(intArg("y1")
                    .then(intArg("z1")
                        .then(intArg("x2")
                            .then(intArg("y2")
                                .then(z2))))));
    }

    /** {@code /minesplat subdiv x y z} -- camera stations along each axis. */
    private LiteralArgumentBuilder<FabricClientCommandSource> subdivCommand() {
        RequiredArgumentBuilder<FabricClientCommandSource, Integer> z =
            positiveArg("z").executes(ctx -> withConfig(ctx, config -> {
                config.subdivisionsX = IntegerArgumentType.getInteger(ctx, "x");
                config.subdivisionsY = IntegerArgumentType.getInteger(ctx, "y");
                config.subdivisionsZ = IntegerArgumentType.getInteger(ctx, "z");
                config.validate();
                config.save(configPath());
                reply(ctx, String.format("MineSplat: %s -> %,d frames",
                    subdivisionSummary(config), config.plannedFrames()));
            }));

        return ClientCommandManager.literal("subdiv")
            .then(positiveArg("x").then(positiveArg("y").then(z)));
    }

    /**
     * {@code /minesplat path …} -- the secondary capture mode: photo spheres along a flown route.
     * Boundary mode keeps the bare {@code /minesplat start}.
     */
    private LiteralArgumentBuilder<FabricClientCommandSource> pathCommand() {
        return ClientCommandManager.literal("path")
            .then(ClientCommandManager.literal("record")
                .executes(ctx -> startRecording(ctx, null))
                .then(ClientCommandManager.argument("name", StringArgumentType.word())
                    .executes(ctx -> startRecording(ctx, StringArgumentType.getString(ctx, "name")))))

            .then(ClientCommandManager.literal("stop").executes(ctx -> {
                CameraPath recorded = PathRecorder.stop();
                if (recorded == null) {
                    ctx.getSource().sendError(Text.literal("MineSplat: not recording"));
                    return 0;
                }
                try {
                    Path file = PathRecorder.pathsDirectory(MinecraftClient.getInstance())
                        .resolve(recorded.name() + ".json");
                    recorded.save(file);
                    reply(ctx, String.format("MineSplat: saved '%s' - %d samples, %.1f blocks",
                        recorded.name(), recorded.sampleCount(), recorded.length()));
                } catch (IOException e) {
                    LOG.error("MineSplat: failed saving path", e);
                    ctx.getSource().sendError(Text.literal("MineSplat: failed saving path"));
                    return 0;
                }
                return 1;
            }))

            .then(ClientCommandManager.literal("list").executes(ctx -> {
                try {
                    List<Path> files = CameraPath.list(
                        PathRecorder.pathsDirectory(MinecraftClient.getInstance()));
                    if (files.isEmpty()) {
                        reply(ctx, "MineSplat: no recorded paths");
                        return 1;
                    }
                    for (Path file : files) {
                        CameraPath path = CameraPath.load(file);
                        reply(ctx, String.format("  %s - %d samples, %.1f blocks",
                            path.name(), path.sampleCount(), path.length()));
                    }
                    return 1;
                } catch (IOException e) {
                    ctx.getSource().sendError(Text.literal("MineSplat: " + e.getMessage()));
                    return 0;
                }
            }))

            .then(ClientCommandManager.literal("points")
                .then(positiveArg("count").executes(ctx -> withConfig(ctx, config -> {
                    config.path.pointCount = IntegerArgumentType.getInteger(ctx, "count");
                    config.validate();
                    config.save(configPath());
                    reply(ctx, String.format("MineSplat: %d stations x %d views = %,d frames",
                        config.path.pointCount, SphereRig.framesPerStation(config.path),
                        (long) config.path.pointCount * SphereRig.framesPerStation(config.path)));
                }))))

            .then(ClientCommandManager.literal("plan").executes(ctx -> withConfig(ctx, config -> {
                CameraPath path = resolvePath(config);
                List<Column> columns = SphereRig.columns(path, config);
                int perStation = SphereRig.framesPerStation(config.path);
                double spacing = path.stationSpacing(columns.size());

                reply(ctx, String.format("path '%s': %d samples, %.1f blocks long",
                    path.name(), path.sampleCount(), path.length()));
                reply(ctx, String.format("%d stations x %d views = %,d frames, ~%.1f blocks apart",
                    columns.size(), perStation, PoseRig.countFrames(columns), spacing));
                reply(ctx, diskEstimate(config, PoseRig.countFrames(columns)));
                reply(ctx, spacingAdvice(spacing));
            })))

            .then(ClientCommandManager.literal("start").executes(ctx -> {
                try {
                    CaptureConfig config = CaptureConfig.load(configPath());
                    CameraPath path = resolvePath(config);
                    int frames = CaptureController.startPath(
                        MinecraftClient.getInstance(), config, path);
                    reply(ctx, String.format("MineSplat: capturing %,d frames along '%s'",
                        frames, path.name()));
                    return 1;
                } catch (Exception e) {
                    LOG.error("MineSplat: path start failed", e);
                    ctx.getSource().sendError(Text.literal("MineSplat: " + e.getMessage()));
                    return 0;
                }
            }));
    }

    private int startRecording(CommandContext<FabricClientCommandSource> ctx, String name) {
        if (PathRecorder.isRecording()) {
            ctx.getSource().sendError(Text.literal("MineSplat: already recording"));
            return 0;
        }
        return withConfig(ctx, config -> {
            String resolved = name == null || name.isBlank()
                ? LocalDateTime.now().format(PATH_STAMP)
                : name;
            PathRecorder.start(resolved, config.path.minSampleDistance);
            reply(ctx, "MineSplat: recording '" + resolved + "'. Fly the route, then /minesplat path stop");
        });
    }

    private static CameraPath resolvePath(CaptureConfig config) throws IOException {
        Path directory = PathRecorder.pathsDirectory(MinecraftClient.getInstance());
        String name = config.path.pathName;
        if (name != null && !name.isBlank()) {
            Path file = directory.resolve(name + ".json");
            if (!Files.exists(file)) {
                throw new IOException("no saved path named '" + name + "'");
            }
            return CameraPath.load(file);
        }
        List<Path> files = CameraPath.list(directory);
        if (files.isEmpty()) {
            throw new IOException("no recorded paths; use /minesplat path record");
        }
        return CameraPath.load(files.get(0));
    }

    /**
     * A photo sphere has no parallax of its own -- every ray leaves one point -- so reconstruction
     * depends entirely on the baseline between stations. Spacing is therefore not just a quality
     * dial, and getting it badly wrong is the easiest way to waste a whole run.
     */
    private static String spacingAdvice(double spacing) {
        if (spacing > 50.0) {
            return "WARNING: stations very far apart. Photo spheres have no parallax on their own, "
                + "so nearby geometry may never triangulate. Raise the point count.";
        }
        if (spacing < 2.0) {
            return "WARNING: stations very close. Mostly redundant frames; lower the point count.";
        }
        return "spacing looks reasonable (5-20 blocks suits interiors, 20-50 wide outdoor routes)";
    }

    private int startCapture(CommandContext<FabricClientCommandSource> ctx) {
        try {
            CaptureConfig config = CaptureConfig.load(configPath());
            int frames = CaptureController.start(MinecraftClient.getInstance(), config);
            reply(ctx, String.format("MineSplat: capturing %,d frames. /minesplat stop to abort.",
                frames));
            return 1;
        } catch (Exception e) {
            LOG.error("MineSplat: start failed", e);
            ctx.getSource().sendError(Text.literal("MineSplat: " + e.getMessage()));
            return 0;
        }
    }

    private static RequiredArgumentBuilder<FabricClientCommandSource, Integer> intArg(String name) {
        return ClientCommandManager.argument(name, IntegerArgumentType.integer());
    }

    private static RequiredArgumentBuilder<FabricClientCommandSource, Integer> positiveArg(String name) {
        return ClientCommandManager.argument(name, IntegerArgumentType.integer(1));
    }

    private static String subdivisionSummary(CaptureConfig config) {
        return String.format("%dx%dx%d stations, %d yaws, %d pitches",
            config.subdivisionsX, config.subdivisionsY, config.subdivisionsZ,
            config.yawCount, config.pitches.size());
    }

    private interface ConfigAction {
        void run(CaptureConfig config) throws IOException;
    }

    private static int withConfig(CommandContext<FabricClientCommandSource> ctx, ConfigAction action) {
        try {
            action.run(CaptureConfig.load(configPath()));
            return 1;
        } catch (IOException e) {
            LOG.error("MineSplat: config error", e);
            ctx.getSource().sendError(Text.literal("MineSplat: config error: " + e.getMessage()));
            return 0;
        }
    }

    private static void reply(CommandContext<FabricClientCommandSource> ctx, String message) {
        ctx.getSource().sendFeedback(Text.literal(message));
    }

    private static void chat(String message) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            client.player.sendMessage(Text.literal(message), false);
        }
    }
}
