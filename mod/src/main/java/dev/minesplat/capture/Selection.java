package dev.minesplat.capture;

import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.item.Items;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.BlockPos;

import java.util.function.BiConsumer;

/**
 * WorldEdit-style capture-box selection with a wooden hoe.
 *
 * <p>Right-clicking a block alternates between the two corners, so a box is two clicks. Because
 * the corners are real block positions they carry a Y coordinate, which is what lets the capture
 * volume have a height instead of being derived from terrain.
 */
public final class Selection {

    private Selection() {}

    private static BlockPos first;
    private static BlockPos second;
    /** Which corner the next click sets. Alternating keeps it to one button. */
    private static boolean nextIsFirst = true;

    /** Registers the hoe handler. The callback fires whenever both corners are set. */
    public static void register(BiConsumer<BlockPos, BlockPos> onBoxComplete,
                                java.util.function.Consumer<String> feedback) {
        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (!world.isClient()) {
                return ActionResult.PASS;
            }
            if (!player.getStackInHand(hand).isOf(Items.WOODEN_HOE)) {
                return ActionResult.PASS;
            }

            BlockPos pos = hitResult.getBlockPos();
            String which;
            if (nextIsFirst) {
                first = pos;
                which = "pos1";
            } else {
                second = pos;
                which = "pos2";
            }
            nextIsFirst = !nextIsFirst;

            if (first != null && second != null) {
                onBoxComplete.accept(first, second);
                feedback.accept(String.format("MineSplat %s: (%d, %d, %d) | box %dx%dx%d",
                    which, pos.getX(), pos.getY(), pos.getZ(),
                    sizeX(), sizeY(), sizeZ()));
            } else {
                feedback.accept(String.format("MineSplat %s: (%d, %d, %d) - right-click again for %s",
                    which, pos.getX(), pos.getY(), pos.getZ(), nextIsFirst ? "pos1" : "pos2"));
            }

            // Cancel the vanilla interaction so the hoe does not till the ground underfoot.
            return ActionResult.FAIL;
        });
    }

    public static boolean isComplete() {
        return first != null && second != null;
    }

    public static BlockPos first() {
        return first;
    }

    public static BlockPos second() {
        return second;
    }

    public static void clear() {
        first = null;
        second = null;
        nextIsFirst = true;
    }

    public static int sizeX() {
        return span(first == null ? 0 : first.getX(), second == null ? 0 : second.getX());
    }

    public static int sizeY() {
        return span(first == null ? 0 : first.getY(), second == null ? 0 : second.getY());
    }

    public static int sizeZ() {
        return span(first == null ? 0 : first.getZ(), second == null ? 0 : second.getZ());
    }

    private static int span(int a, int b) {
        return Math.abs(a - b) + 1;
    }

    public static String describe() {
        if (first == null && second == null) {
            return "MineSplat: no selection. Right-click two blocks with a wooden hoe.";
        }
        if (!isComplete()) {
            BlockPos set = first != null ? first : second;
            return String.format("MineSplat: only %s set at (%d, %d, %d)",
                first != null ? "pos1" : "pos2", set.getX(), set.getY(), set.getZ());
        }
        return String.format("MineSplat selection: (%d, %d, %d) to (%d, %d, %d), box %dx%dx%d",
            first.getX(), first.getY(), first.getZ(),
            second.getX(), second.getY(), second.getZ(),
            sizeX(), sizeY(), sizeZ());
    }

    /** Copies the selection into the config, normalising corner order. */
    public static void applyTo(CaptureConfig config, BlockPos a, BlockPos b) {
        config.minX = Math.min(a.getX(), b.getX());
        config.minY = Math.min(a.getY(), b.getY());
        config.minZ = Math.min(a.getZ(), b.getZ());
        config.maxX = Math.max(a.getX(), b.getX());
        config.maxY = Math.max(a.getY(), b.getY());
        config.maxZ = Math.max(a.getZ(), b.getZ());
        config.validate();
    }
}
