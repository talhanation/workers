package com.talhanation.workers.compat.governor;

import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.world.Foundation;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Shapes the land of a plot before a building: hills, old paths and trees go, holes are filled, the plot is flat.
 * It is a build order of its own for the builder: a flat layer in the size of the plot at the middle height,
 * built with the foundation of the build area (the cut removes what is above, the fill closes what is below).
 * Columns that are fine already are copied as they are, so the builder only works where something changes.
 */
public final class Terraform {

    /** Blocks the shaping removes above the middle height at most (trees: up to the foundation cut of the config). */
    public static final int MAX_CUT = 6;
    /** Blocks the shaping fills below the middle height at most. */
    public static final int MAX_FILL = 4;
    /** Height difference a building's own foundation takes without shaping. */
    public static final int BUILDING_TOLERANCE = 3;

    private Terraform() {
    }

    /** The ground of a plot: middle height, lowest and highest column, old paths on it. */
    public record Ground(int targetY, int minY, int maxY, boolean paths) {
        /** Flat enough to build on without shaping. */
        public boolean isFlat() {
            return maxY - minY <= 1 && !paths;
        }

        public int range() {
            return maxY - minY;
        }
    }

    static int maxCut() {
        return Math.min(MAX_CUT, WorkersServerConfig.FoundationMaxCutHeight.get());
    }

    static int maxFill() {
        return Math.min(MAX_FILL, WorkersServerConfig.FoundationMaxFillDepth.get());
    }

    /** Trees on a plot are felled up to the foundation cut of the config. */
    static int treeCut() {
        return WorkersServerConfig.FoundationMaxCutHeight.get();
    }

    /**
     * Reads the ground of the plot (inclusive coordinates). Null if it can not be shaped: water, something built,
     * not loaded, or a column too far above or below the middle.
     */
    @Nullable
    public static Ground read(ServerLevel level, int minX, int minZ, int maxX, int maxZ) {
        return read(level, minX, minZ, maxX, maxZ, null, 0);
    }

    /**
     * Like {@link #read}, for a building the Governor places himself: also no big water (river, lake, sea) within
     * {@link SiteFinder#BIG_WATER_MARGIN} blocks around it, so nothing stands on a beach or a river bank.
     */
    @Nullable
    public static Ground readAwayFromWater(ServerLevel level, int minX, int minZ, int maxX, int maxZ, @Nullable Integer targetY) {
        return read(level, minX, minZ, maxX, maxZ, targetY, SiteFinder.BIG_WATER_MARGIN);
    }

    /**
     * Like {@link #read}, but the plot is built at a given height (the road in front of it), not at the middle of
     * its ground: null if a column lies more than the cut above or the fill below that height.
     */
    @Nullable
    public static Ground readAt(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY) {
        return read(level, minX, minZ, maxX, maxZ, targetY, 0);
    }

    /**
     * @param margin around the plot no big water may lie this far (0: only not on the plot itself); a puddle on
     *               the plot is filled: its column counts with the ground under the water
     */
    @Nullable
    private static Ground read(ServerLevel level, int minX, int minZ, int maxX, int maxZ, @Nullable Integer forcedY, int margin) {
        SiteFinder.WaterBodies water = new SiteFinder.WaterBodies(level);
        if (water.bigWithin(minX - margin, minZ - margin, maxX + margin, maxZ + margin)) return null;
        int[] heights = new int[(maxX - minX + 1) * (maxZ - minZ + 1)];
        int[] treeTops = new int[heights.length];
        int count = 0;
        boolean paths = false;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!level.hasChunk(x >> 4, z >> 4)) return null;
                int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                int y = top;
                BlockState state = level.getBlockState(pos.set(x, y, z));
                while (state.is(BlockTags.LOGS) && y > level.getMinBuildHeight()) {
                    y--;
                    state = level.getBlockState(pos.set(x, y, z));
                }
                if (!state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) {
                    // a puddle (big water was ruled out above): filled, the ground under it counts
                    while ((!state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) && y > level.getMinBuildHeight()) {
                        y--;
                        state = level.getBlockState(pos.set(x, y, z));
                    }
                    if (!SiteFinder.isNaturalGround(state) && !ClaimScan.isRoadSurface(state)) return null;
                    heights[count] = y;
                    treeTops[count] = y;
                    count++;
                    continue;
                }
                boolean road = ClaimScan.isRoadSurface(state);
                if (!road && !SiteFinder.isNaturalGround(state)) return null;
                if (!SiteFinder.isFreeAbove(level.getBlockState(pos.set(x, y + 1, z)))) return null;
                if (road) paths = true;
                heights[count] = y;
                treeTops[count] = top;
                count++;
            }
        }
        if (forcedY != null) return checkAt(heights, treeTops, paths, forcedY, maxCut(), maxFill(), treeCut());
        return check(heights, treeTops, paths, maxCut(), maxFill(), treeCut());
    }

    /** {@link #check} with a given height instead of the middle of the columns. */
    @Nullable
    static Ground checkAt(int[] heights, int[] treeTops, boolean paths, int target, int cut, int fill, int treeCut) {
        if (heights.length == 0) return null;
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < heights.length; i++) {
            if (heights[i] - target > cut || target - heights[i] > fill) return null;
            if (treeTops[i] - target > treeCut) return null;
            min = Math.min(min, heights[i]);
            max = Math.max(max, heights[i]);
        }
        return new Ground(target, min, max, paths);
    }

    /**
     * The rule of {@link #read} on columns read before: ground heights, the tops of the trees on them (the ground
     * where there is none) and old paths on the plot. Null if a column lies too far above or below the middle.
     * The plan tab of the client uses it too, with the limits the server sent.
     */
    @Nullable
    public static Ground check(int[] heights, int[] treeTops, boolean paths, int cut, int fill, int treeCut) {
        if (heights.length == 0) return null;
        int[] sorted = heights.clone();
        Arrays.sort(sorted);
        int target = sorted[sorted.length / 2];
        for (int i = 0; i < heights.length; i++) {
            if (heights[i] - target > cut || target - heights[i] > fill) return null;
            // a tree that is taller than the cut would stay half in the air
            if (treeTops[i] - target > treeCut) return null;
        }
        return new Ground(target, sorted[0], sorted[sorted.length - 1], paths);
    }

    /**
     * The flat layer at {@code targetY}, scanned facing south: built with facing south and the origin
     * ({@code maxX}, targetY - 1, {@code minZ}), see {@link #origin}.
     */
    public static CompoundTag slab(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY) {
        return slab(level, minX, minZ, maxX, maxZ, targetY, false);
    }

    /**
     * @param clear everything on the layer that is no natural ground becomes dirt too (a village field: farmland,
     *              water, its log frame); above it the foundation cuts the crops and the rest. Lower ground stays as it
     *              is (air on the layer, nothing to fill), so taking a field away needs no material from the storage
     */
    public static CompoundTag slab(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY, boolean clear) {
        int width = maxX - minX + 1;
        int depth = maxZ - minZ + 1;
        // old paths and what is taken away become the ground around (sand in a desert), not always dirt
        BlockState cover = surroundingMaterial(level, minX, minZ, maxX, maxZ);
        ListTag blocks = new ListTag();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int y = groundY(level, pos, x, z);
                BlockState ground = level.getBlockState(pos.set(x, y, z));
                BlockState state;
                if (y < targetY && clear) {
                    state = Blocks.AIR.defaultBlockState();
                } else if (y < targetY) {
                    // a hole: the foundation fills it, the top gets the material of the ground
                    state = Foundation.materialFor(ground);
                } else {
                    // at or above the middle: the block there stays, an old path becomes dirt
                    BlockState atTarget = level.getBlockState(pos.set(x, targetY, z));
                    if (ClaimScan.isRoadSurface(atTarget) || atTarget.isAir() || !atTarget.getFluidState().isEmpty()
                            || (clear && !SiteFinder.isNaturalGround(atTarget))) {
                        state = cover;
                    } else {
                        state = atTarget;
                    }
                }
                CompoundTag block = new CompoundTag();
                block.putInt("x", x - minX);
                block.putInt("y", 0);
                block.putInt("z", z - minZ);
                block.put("state", NbtUtils.writeBlockState(state));
                blocks.add(block);
            }
        }
        CompoundTag nbt = new CompoundTag();
        nbt.putInt("width", width);
        nbt.putInt("height", 1);
        nbt.putInt("depth", depth);
        nbt.putString("facing", "south");
        nbt.put("blocks", blocks);
        return nbt;
    }

    /** Origin of the slab for {@code GovernorProduction.startBuild} (facing south): the layer lies at targetY. */
    public static BlockPos origin(int maxX, int minZ, int targetY) {
        return new BlockPos(maxX, targetY - 1, minZ);
    }

    /**
     * What the shaping needs from the storage: the fill minus what the cut gives back (dirt for dirt, cobblestone
     * for stone), because the builder keeps what he breaks.
     */
    public static List<ItemStack> netMaterials(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY) {
        Map<Item, Integer> need = new LinkedHashMap<>();
        Item cover = surroundingMaterial(level, minX, minZ, maxX, maxZ).getBlock().asItem();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int y = groundY(level, pos, x, z);
                BlockState ground = level.getBlockState(pos.set(x, y, z));
                Item material = Foundation.materialFor(ground).getBlock().asItem();
                if (y < targetY) {
                    need.merge(material, targetY - y, Integer::sum);
                } else if (ClaimScan.isRoadSurface(ground) && y == targetY) {
                    // a path gives its dirt back when it is broken
                    if (!(ClaimScan.isPath(ground) && cover == Items.DIRT)) need.merge(cover, 1, Integer::sum);
                } else {
                    // the cut: what it breaks above the middle comes back
                    for (int cy = targetY + 1; cy <= y; cy++) {
                        Item back = Foundation.materialFor(level.getBlockState(pos.set(x, cy, z))).getBlock().asItem();
                        need.merge(back, -1, Integer::sum);
                    }
                }
            }
        }
        List<ItemStack> list = new ArrayList<>();
        for (Map.Entry<Item, Integer> entry : need.entrySet()) {
            if (entry.getValue() > 0) list.add(new ItemStack(entry.getKey(), entry.getValue()));
        }
        return list;
    }

    /** Width of the ring around a box that {@link #surroundingMaterial} looks at. */
    private static final int RING = 3;

    /**
     * The ground most of the land around the box is made of (a ring of {@link #RING} blocks): sand in a desert, red
     * sand in a badlands, dirt on grass. Roads and buildings around do not count; dirt if nothing natural is there.
     */
    public static BlockState surroundingMaterial(ServerLevel level, int minX, int minZ, int maxX, int maxZ) {
        Map<BlockState, Integer> counts = new HashMap<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX - RING; x <= maxX + RING; x++) {
            for (int z = minZ - RING; z <= maxZ + RING; z++) {
                if (x >= minX && x <= maxX && z >= minZ && z <= maxZ) continue;
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                BlockState ground = level.getBlockState(pos.set(x, groundY(level, pos, x, z), z));
                if (!SiteFinder.isNaturalGround(ground) || ClaimScan.isRoadSurface(ground)) continue;
                counts.merge(Foundation.materialFor(ground), 1, Integer::sum);
            }
        }
        BlockState best = Blocks.DIRT.defaultBlockState();
        int bestCount = 0;
        for (Map.Entry<BlockState, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount) {
                bestCount = entry.getValue();
                best = entry.getKey();
            }
        }
        // stone around (a mountain): dirt still looks better on a way than cobblestone
        if (best.is(Blocks.COBBLESTONE)) return Blocks.DIRT.defaultBlockState();
        return best;
    }

    /** The most common ground height of the box (inclusive coordinates), water counts with its surface. */
    static int middleY(ServerLevel level, int minX, int minZ, int maxX, int maxZ) {
        int[] heights = new int[(maxX - minX + 1) * (maxZ - minZ + 1)];
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int n = 0;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) heights[n++] = groundY(level, pos, x, z);
        }
        Arrays.sort(heights);
        return heights[heights.length / 2];
    }

    /** Ground height of a column, under the trunk of a tree and under a pile of hay. */
    static int groundY(ServerLevel level, BlockPos.MutableBlockPos pos, int x, int z) {
        int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
        BlockState state = level.getBlockState(pos.set(x, y, z));
        while ((state.is(BlockTags.LOGS) || state.is(Blocks.HAY_BLOCK)) && y > level.getMinBuildHeight()) {
            y--;
            state = level.getBlockState(pos.set(x, y, z));
        }
        return y;
    }
}
