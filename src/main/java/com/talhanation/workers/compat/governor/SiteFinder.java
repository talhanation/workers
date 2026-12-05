package com.talhanation.workers.compat.governor;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.Tags;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/**
 * Looks for a building site: natural ground (at most 3 blocks height difference, the foundation mode of the build
 * area fills and cuts the rest), above only air, plants, natural leaves or trees, never anything built, no
 * overlap with other work areas ({@link #SPACING}) and {@link VillageLayout#BORDER} blocks free along the claim
 * border for the wall. The whole claim is searched (loaded chunks), the places nearest to the anchor first;
 * each place is tried with the front (the door) to the anchor and turned by 90 degrees.
 */
public final class SiteFinder {

    /** Height difference allowed inside the footprint. */
    public static final int MAX_HEIGHT_DIFFERENCE = 3;
    /** Way kept free around a building, field or forest: none, the templates have their own margin. */
    public static final int SPACING = 0;
    /** Distance between two tested places. */
    private static final int GRID_STEP = 3;
    private static final int MAX_CANDIDATES = 900;

    /**
     * @param origin ground block of the origin corner (the build area entity stands one above)
     * @param facing direction the depth of the template points to
     */
    public record Site(BlockPos origin, Direction facing) {
    }

    public enum Requirement {
        NONE,
        /** Water at most 3 blocks from the footprint (fisher hut). */
        WATER_NEAR,
        /** Only dirt or grass as ground and no trees (field). */
        TILLABLE,
        /** Some trees inside the footprint (forest area). */
        TREES
    }

    /** Tree columns a forest area needs at least. */
    private static final int MIN_TREE_COLUMNS = 3;
    /** After a failed search the next one for the same building waits this long (the planning runs every minute). */
    public static final long SEARCH_PAUSE = 6000L;

    private SiteFinder() {
    }

    @Nullable
    public static Site find(ClaimInventory inv, BlockPos anchor, int width, int depth, int height, Requirement requirement) {
        return find(inv, anchor, width, depth, height, requirement, MAX_HEIGHT_DIFFERENCE);
    }

    /** @param maxHeightDifference height difference allowed inside the footprint (a field needs flat ground) */
    @Nullable
    public static Site find(ClaimInventory inv, BlockPos anchor, int width, int depth, int height, Requirement requirement, int maxHeightDifference) {
        return find(inv, anchor, width, depth, height, requirement, maxHeightDifference, null);
    }

    /** @param layout the roads and plots of the village, a place must not lie on them (null: not checked) */
    @Nullable
    public static Site find(ClaimInventory inv, BlockPos anchor, int width, int depth, int height, Requirement requirement, int maxHeightDifference,
                            @Nullable VillageLayout.Occupancy layout) {
        return find(inv, anchor, width, depth, height, requirement, maxHeightDifference, layout, null);
    }

    /** @param allowed only places whose origin corner it accepts, e.g. far enough from a village (null: all) */
    @Nullable
    public static Site find(ClaimInventory inv, BlockPos anchor, int width, int depth, int height, Requirement requirement, int maxHeightDifference,
                            @Nullable VillageLayout.Occupancy layout, @Nullable Predicate<BlockPos> allowed) {
        ServerLevel level = inv.level;
        // every place of the claim on a grid, the nearest to the anchor first
        List<long[]> places = new ArrayList<>();
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            if (!level.hasChunk(chunk.x, chunk.z)) continue;
            for (int dx = 0; dx < 16; dx += GRID_STEP) {
                for (int dz = 0; dz < 16; dz += GRID_STEP) {
                    int x = chunk.getMinBlockX() + dx;
                    int z = chunk.getMinBlockZ() + dz;
                    long dist = (long) (x - anchor.getX()) * (x - anchor.getX()) + (long) (z - anchor.getZ()) * (z - anchor.getZ());
                    places.add(new long[]{dist, x, z});
                }
            }
        }
        places.sort(Comparator.comparingLong(p -> p[0]));

        int tested = 0;
        for (long[] place : places) {
            int x = (int) place[1];
            int z = (int) place[2];
            if (allowed != null && !allowed.test(new BlockPos(x, anchor.getY(), z))) continue;
            // the front of the template (z = 0, the door) is at the origin: the building goes away from the anchor,
            // so the door points to it; else turned by 90 degrees
            Direction toAnchor = x == anchor.getX() && z == anchor.getZ() ? Direction.NORTH : Direction.getNearest(anchor.getX() - x, 0, anchor.getZ() - z);
            Direction away = toAnchor.getOpposite();
            for (Direction facing : new Direction[]{away, away.getClockWise()}) {
                if (++tested > MAX_CANDIDATES) return null;
                Site site = check(inv, level, x, z, facing, width, depth, height, requirement, maxHeightDifference, layout);
                if (site != null) return site;
            }
        }
        return null;
    }

    /** The place at exactly this origin corner and facing, null if it does not fit. */
    @Nullable
    public static Site at(ClaimInventory inv, int x, int z, Direction facing, int width, int depth, int height,
                          Requirement requirement, int maxHeightDifference, @Nullable VillageLayout.Occupancy layout) {
        return check(inv, inv.level, x, z, facing, width, depth, height, requirement, maxHeightDifference, layout);
    }

    @Nullable
    private static Site check(ClaimInventory inv, ServerLevel level, int x, int z, Direction facing, int width, int depth, int height,
                              Requirement requirement, int maxHeightDifference, @Nullable VillageLayout.Occupancy layout) {
        Direction right = facing.getClockWise();
        // the strip along the claim border stays free for the wall
        int farX = x + facing.getStepX() * (depth - 1) + right.getStepX() * (width - 1);
        int farZ = z + facing.getStepZ() * (depth - 1) + right.getStepZ() * (width - 1);
        int border = VillageLayout.BORDER;
        if (!VillageLayout.insideClaim(inv, Math.min(x, farX) - border, Math.min(z, farZ) - border,
                Math.max(x, farX) + border, Math.max(z, farZ) + border)) return null;
        int columns = width * depth;
        int[] heights = new int[columns];
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        int n = 0;
        int trees = 0;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int d = 0; d < depth; d++) {
            for (int w = 0; w < width; w++) {
                int cx = x + facing.getStepX() * d + right.getStepX() * w;
                int cz = z + facing.getStepZ() * d + right.getStepZ() * w;
                if (!inv.containsChunk(cx >> 4, cz >> 4) || !level.hasChunk(cx >> 4, cz >> 4)) return null;

                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz) - 1;
                BlockState ground = level.getBlockState(pos.set(cx, y, cz));
                // trees: the trunk is the top, look for the ground below it
                boolean tree = false;
                while (ground.is(BlockTags.LOGS) && y > level.getMinBuildHeight()) {
                    tree = true;
                    y--;
                    ground = level.getBlockState(pos.set(cx, y, cz));
                }
                if (!isNaturalGround(ground)) return null;
                if (tree) trees++;
                if (requirement == Requirement.TILLABLE && (tree || !ground.is(BlockTags.DIRT))) return null;
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                if (maxY - minY > maxHeightDifference) return null;
                for (int up = 1; up <= height; up++) {
                    if (!isFreeAbove(level.getBlockState(pos.set(cx, y + up, cz)))) return null;
                }
                heights[n++] = y;
            }
        }

        // the most common height in the middle: the foundation fills below and cuts above
        Arrays.sort(heights);
        int baseY = heights[columns / 2];

        BlockPos origin = new BlockPos(x, baseY, z);
        BlockPos far = origin.relative(facing, depth - 1).relative(right, width - 1).above(height);
        // whole blocks, from the origin corner to the far corner
        AABB box = new AABB(Math.min(origin.getX(), far.getX()), origin.getY(), Math.min(origin.getZ(), far.getZ()),
                Math.max(origin.getX(), far.getX()) + 1, far.getY() + 1, Math.max(origin.getZ(), far.getZ()) + 1).inflate(SPACING);
        for (AbstractWorkAreaEntity area : inv.areas) {
            if (area.getBlockBox().intersects(box)) return null;
        }
        if (layout != null) {
            int minX = (int) Math.floor(box.minX), minZ = (int) Math.floor(box.minZ);
            int maxX = (int) Math.ceil(box.maxX) - 1, maxZ = (int) Math.ceil(box.maxZ) - 1;
            if (layout.blocked(minX, minZ, maxX, maxZ) || layout.coversRoad(minX, minZ, maxX, maxZ)) return null;
        }
        if (requirement == Requirement.WATER_NEAR && !hasWaterNear(level, box.inflate(1))) return null;
        if (requirement == Requirement.TREES && trees < MIN_TREE_COLUMNS) return null;
        return new Site(origin, facing);
    }

    /** True while the search for this building waits after a failed one. */
    static boolean isPaused(ServerLevel level, net.minecraft.nbt.CompoundTag md, String key) {
        return level.getGameTime() < md.getLong("sitePause:" + key);
    }

    /** Remembers the result of a search: a failed one pauses the next, a found place ends the pause. */
    static void searched(ServerLevel level, net.minecraft.nbt.CompoundTag md, String key, boolean found) {
        if (found) md.remove("sitePause:" + key);
        else md.putLong("sitePause:" + key, level.getGameTime() + SEARCH_PAUSE);
    }

    // ------------------------------------------------------------------ water

    /** Water of at most this many columns (connected at the surface) is a puddle: it is filled, not built around. */
    public static final int PUDDLE_MAX = 16;
    /** A puddle is at most this deep. */
    public static final int PUDDLE_DEPTH = 2;
    /** Buildings of the Governor keep this far from big water (a river, a lake, the sea, its beach). */
    public static final int BIG_WATER_MARGIN = 3;

    /**
     * Water at the surface of the land, sorted into puddles (small and shallow: filled when something is built
     * there) and big water (rivers, lakes, the sea: never built on). Remembers the bodies it has looked at, so
     * one per check of a place.
     */
    public static final class WaterBodies {
        private final ServerLevel level;
        private final java.util.Map<Long, Boolean> big = new java.util.HashMap<>();

        public WaterBodies(ServerLevel level) {
            this.level = level;
        }

        /**
         * The top of the column (without leaves) is water, ice or another fluid: also water plants and waterlogged
         * blocks (seagrass, kelp, mangrove roots) and what floats on the water (lily pads).
         */
        public boolean isWater(int x, int z) {
            BlockState state = level.getBlockState(new BlockPos(x, surfaceY(x, z), z));
            return !state.getFluidState().isEmpty() || state.is(BlockTags.ICE);
        }

        /** Height of the top of the column; under a lily pad (or another plant on the water) the water. */
        public int surfaceY(int x, int z) {
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
            BlockState state = level.getBlockState(new BlockPos(x, y, z));
            if (state.getFluidState().isEmpty() && (state.is(Blocks.LILY_PAD) || state.canBeReplaced())
                    && !level.getBlockState(new BlockPos(x, y - 1, z)).getFluidState().isEmpty()) return y - 1;
            return y;
        }

        /**
         * The column is water of a big body: more than {@link #PUDDLE_MAX} columns, deeper than
         * {@link #PUDDLE_DEPTH}, not water (lava) or reaching into chunks that are not loaded. False on land.
         */
        public boolean isBig(int x, int z) {
            if (!level.hasChunk(x >> 4, z >> 4)) return true;
            if (!isWater(x, z)) return false;
            Boolean known = big.get(ChunkPos.asLong(x, z));
            if (known != null) return known;
            // the body around the column, until it is too big for a puddle
            java.util.ArrayDeque<long[]> open = new java.util.ArrayDeque<>();
            java.util.Set<Long> seen = new java.util.HashSet<>();
            open.add(new long[]{x, z});
            seen.add(ChunkPos.asLong(x, z));
            boolean isBig = false;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            while (!open.isEmpty() && !isBig) {
                long[] c = open.poll();
                int cx = (int) c[0];
                int cz = (int) c[1];
                int y = surfaceY(cx, cz);
                BlockState state = level.getBlockState(pos.set(cx, y, cz));
                if (!state.getFluidState().isEmpty() && !state.getFluidState().is(FluidTags.WATER)) isBig = true;
                // deeper than a puddle
                if (!level.getBlockState(pos.set(cx, y - PUDDLE_DEPTH, cz)).getFluidState().isEmpty()) isBig = true;
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    int nx = cx + d.getStepX();
                    int nz = cz + d.getStepZ();
                    long key = ChunkPos.asLong(nx, nz);
                    if (seen.contains(key)) continue;
                    if (!level.hasChunk(nx >> 4, nz >> 4)) {
                        isBig = true;
                        break;
                    }
                    if (!isWater(nx, nz)) continue;
                    Boolean other = big.get(key);
                    if (other != null && other) {
                        isBig = true;
                        break;
                    }
                    seen.add(key);
                    if (seen.size() > PUDDLE_MAX) {
                        isBig = true;
                        break;
                    }
                    open.add(new long[]{nx, nz});
                }
            }
            for (long key : seen) big.put(key, isBig);
            return isBig;
        }

        /** Some column of the box (inclusive coordinates) is big water. */
        public boolean bigWithin(int minX, int minZ, int maxX, int maxZ) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (isBig(x, z)) return true;
                }
            }
            return false;
        }
    }

    static boolean isNaturalGround(BlockState state) {
        if (!state.getFluidState().isEmpty()) return false;
        return state.is(Blocks.GRASS_BLOCK) || state.is(BlockTags.DIRT) || state.is(BlockTags.SAND)
                || state.is(Tags.Blocks.GRAVEL) || state.is(BlockTags.BASE_STONE_OVERWORLD)
                || state.is(BlockTags.TERRACOTTA) || state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.SANDSTONE)
                || state.is(Blocks.RED_SANDSTONE) || state.is(Blocks.CLAY) || state.is(Blocks.MUD)
                || state.is(Blocks.CALCITE) || state.is(Blocks.DRIPSTONE_BLOCK) || state.is(Blocks.POWDER_SNOW);
    }

    /** Above the ground only air, plants, snow, natural leaves or trees. Everything else counts as built. */
    static boolean isFreeAbove(BlockState state) {
        if (state.isAir()) return true;
        if (!state.getFluidState().isEmpty()) return false;
        if (state.getBlock() instanceof LeavesBlock) {
            return !state.hasProperty(LeavesBlock.PERSISTENT) || !state.getValue(LeavesBlock.PERSISTENT);
        }
        if (state.is(BlockTags.LOGS)) return true;
        // what grows by itself: bushes, crops, mushrooms, sugar cane, cactus, bamboo, pumpkins and melons
        net.minecraft.world.level.block.Block block = state.getBlock();
        if (block instanceof net.minecraft.world.level.block.BushBlock || block instanceof net.minecraft.world.level.block.SugarCaneBlock
                || block instanceof net.minecraft.world.level.block.CactusBlock || block instanceof net.minecraft.world.level.block.BambooStalkBlock
                || block instanceof net.minecraft.world.level.block.VineBlock || state.is(Blocks.PUMPKIN) || state.is(Blocks.MELON)
                || state.is(Blocks.BEE_NEST)) return true;
        return state.canBeReplaced() || state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS) || state.is(Blocks.SNOW);
    }

    /**
     * Water at the surface within {@code reach} blocks around the box (inclusive coordinates), not under it: a
     * fisher or a harbour planned by the player must stand at the water.
     */
    public static boolean waterNear(ServerLevel level, int x0, int z0, int x1, int z1, int reach) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = x0 - reach; x <= x1 + reach; x++) {
            for (int z = z0 - reach; z <= z1 + reach; z++) {
                if (x >= x0 && x <= x1 && z >= z0 && z <= z1) continue;
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                if (level.getFluidState(pos.set(x, y, z)).is(FluidTags.WATER)) return true;
            }
        }
        return false;
    }

    private static boolean hasWaterNear(ServerLevel level, AABB box) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int minX = (int) Math.floor(box.minX);
        int maxX = (int) Math.floor(box.maxX);
        int minZ = (int) Math.floor(box.minZ);
        int maxZ = (int) Math.floor(box.maxZ);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                // only the ring around the box, not the inside
                if (x != minX && x != maxX && z != minZ && z != maxZ) continue;
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                if (level.getFluidState(pos.set(x, y, z)).is(FluidTags.WATER)) return true;
            }
        }
        return false;
    }
}
