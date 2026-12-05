package com.talhanation.workers.compat.governor;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The ground of the claim as the client sees it, one entry per column of the box around the claim chunks.
 * Read from the client's own chunks with the same rules as {@link Terraform#read}, so the plan tab can show where
 * a building of a size would fit: flat, after shaping, or not at all. Chunks the client has not loaded stay unknown.
 */
@OnlyIn(Dist.CLIENT)
final class PlanGrid {

    static final byte UNKNOWN = 0;
    static final byte GROUND = 1;
    /** An old path or paving: ground, but the plot gets shaped. */
    static final byte PATH = 2;
    static final byte WATER = 3;
    static final byte BUILT = 4;

    /** Result of a test: nothing fits, fits after shaping, fits as it is. */
    static final byte FIT_NONE = 0;
    static final byte FIT_SHAPE = 1;
    static final byte FIT_FLAT = 2;

    /** Tested positions lie on this grid (like the road tiles). */
    private static final int STEP = 3;

    final int minX;
    final int minZ;
    final int width;
    final int depth;
    final byte[] kind;
    final int[] ground;
    /** Top of the tree on a column, the ground where there is none. */
    final int[] top;
    /** Occupied by a building, work area or plot (with the space they keep), or by a road tile. */
    final boolean[] taken;
    /** Dirt or grass without a tree: a field may lie there. */
    final boolean[] tillable;
    /** The column for a forest area, read like the server does ({@link GovernorFields#column}). */
    final byte[] forest;
    private final Set<Long> claimed = new HashSet<>();
    /** Prefix sums of the columns no plot may cover: unknown, water, built, taken. */
    private final int[] badSum;

    /** Outcome of one test. */
    record Probe(byte fit, String reason, int cut, int fill) {
    }

    private PlanGrid(List<ChunkPos> chunks) {
        int minCX = Integer.MAX_VALUE, minCZ = Integer.MAX_VALUE, maxCX = Integer.MIN_VALUE, maxCZ = Integer.MIN_VALUE;
        for (ChunkPos chunk : chunks) {
            claimed.add(chunk.toLong());
            minCX = Math.min(minCX, chunk.x);
            minCZ = Math.min(minCZ, chunk.z);
            maxCX = Math.max(maxCX, chunk.x);
            maxCZ = Math.max(maxCZ, chunk.z);
        }
        this.minX = minCX * 16;
        this.minZ = minCZ * 16;
        this.width = (maxCX - minCX + 1) * 16;
        this.depth = (maxCZ - minCZ + 1) * 16;
        this.kind = new byte[width * depth];
        this.ground = new int[width * depth];
        this.top = new int[width * depth];
        this.taken = new boolean[width * depth];
        this.tillable = new boolean[width * depth];
        this.forest = new byte[width * depth];
        this.badSum = new int[(width + 1) * (depth + 1)];
    }

    /** Reads the ground of the claim chunks the client has loaded; {@code boxes} and {@code roadTiles} are taken. */
    static PlanGrid read(ClientLevel level, List<ChunkPos> chunks, List<int[]> boxes, List<int[]> roadTiles) {
        PlanGrid grid = new PlanGrid(chunks);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (ChunkPos chunk : chunks) {
            if (!level.hasChunk(chunk.x, chunk.z)) continue;
            for (int x = chunk.getMinBlockX(); x <= chunk.getMaxBlockX(); x++) {
                for (int z = chunk.getMinBlockZ(); z <= chunk.getMaxBlockZ(); z++) grid.readColumn(level, pos, x, z);
            }
        }
        for (int[] box : boxes) grid.take(box[0], box[1], box[2], box[3]);
        // tile x, tile z and its shift (a drawn road one block off the grid)
        for (int[] tile : roadTiles) {
            int[] b = RoadPlanner.box(tile.length > 2 && tile[2] != 0 ? new long[]{tile[0], tile[1], tile[2]} : new long[]{tile[0], tile[1]});
            grid.take(b[0], b[1], b[2], b[3]);
        }
        grid.sumBad();
        return grid;
    }

    /** The column like {@link Terraform#read}: the client has no heightmap without leaves, so leaves are skipped here. */
    private void readColumn(ClientLevel level, BlockPos.MutableBlockPos pos, int x, int z) {
        int i = index(x, z);
        int minY = level.getMinBuildHeight();
        int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
        BlockState state = level.getBlockState(pos.set(x, y, z));
        while (y > minY && (state.is(BlockTags.LEAVES) || (!state.blocksMotion() && state.getFluidState().isEmpty()))) {
            y--;
            state = level.getBlockState(pos.set(x, y, z));
        }
        top[i] = y;
        while (state.is(BlockTags.LOGS) && y > minY) {
            y--;
            state = level.getBlockState(pos.set(x, y, z));
        }
        ground[i] = y;
        if (!state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) {
            kind[i] = WATER;
            return;
        }
        boolean freeAbove = SiteFinder.isFreeAbove(level.getBlockState(pos.set(x, y + 1, z)));
        if (ClaimScan.isRoadSurface(state) && freeAbove) kind[i] = PATH;
        else if (SiteFinder.isNaturalGround(state) && freeAbove) kind[i] = GROUND;
        else kind[i] = BUILT;
        tillable[i] = kind[i] == GROUND && state.is(BlockTags.DIRT) && top[i] == y;
        forest[i] = (byte) GovernorFields.column(level, x, z)[2];
    }

    private void take(int x0, int z0, int x1, int z1) {
        for (int x = Math.max(x0, minX); x <= Math.min(x1, minX + width - 1); x++) {
            for (int z = Math.max(z0, minZ); z <= Math.min(z1, minZ + depth - 1); z++) taken[index(x, z)] = true;
        }
    }

    private void sumBad() {
        for (int z = 0; z < depth; z++) {
            for (int x = 0; x < width; x++) {
                int i = z * width + x;
                boolean bad = kind[i] == UNKNOWN || kind[i] == WATER || kind[i] == BUILT || taken[i];
                badSum[(z + 1) * (width + 1) + x + 1] = (bad ? 1 : 0) + badSum[z * (width + 1) + x + 1]
                        + badSum[(z + 1) * (width + 1) + x] - badSum[z * (width + 1) + x];
            }
        }
    }

    int index(int x, int z) {
        return (z - minZ) * width + (x - minX);
    }

    /** Water within {@code reach} blocks around the box (inclusive coordinates), not under it. */
    boolean waterNear(int x0, int z0, int x1, int z1, int reach) {
        for (int x = x0 - reach; x <= x1 + reach; x++) {
            for (int z = z0 - reach; z <= z1 + reach; z++) {
                if (x >= x0 && x <= x1 && z >= z0 && z <= z1) continue;
                if (contains(x, z) && kind[index(x, z)] == WATER) return true;
            }
        }
        return false;
    }

    boolean contains(int x, int z) {
        return x >= minX && x < minX + width && z >= minZ && z < minZ + depth;
    }

    /** Free of everything a plot may not cover. Inclusive block coordinates inside the grid. */
    private boolean free(int x0, int z0, int x1, int z1) {
        int a = x0 - minX, b = z0 - minZ, c = x1 - minX + 1, d = z1 - minZ + 1;
        int w = width + 1;
        return badSum[d * w + c] - badSum[b * w + c] - badSum[d * w + a] + badSum[b * w + a] == 0;
    }

    /** All chunks of the box (with the border the plots keep) belong to the claim. */
    private boolean inClaim(int x0, int z0, int x1, int z1, int border) {
        for (int cx = (x0 - border) >> 4; cx <= (x1 + border) >> 4; cx++) {
            for (int cz = (z0 - border) >> 4; cz <= (z1 + border) >> 4; cz++) {
                if (!claimed.contains(ChunkPos.asLong(cx, cz))) return false;
            }
        }
        return true;
    }

    /**
     * Tests a plot (inclusive coordinates) with the limits of the server: max cut, max fill, tree cut, border.
     * The reason says what is in the way: outside, unknown, water, built, taken, steep; or flat / shaping.
     */
    Probe probe(int x0, int z0, int x1, int z1, int[] limits) {
        if (!contains(x0, z0) || !contains(x1, z1) || !inClaim(x0, z0, x1, z1, limits[3])) return new Probe(FIT_NONE, "outside", 0, 0);
        if (!free(x0, z0, x1, z1)) {
            // the first thing in the way names the reason
            String reason = "taken";
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    int i = index(x, z);
                    if (kind[i] == UNKNOWN) return new Probe(FIT_NONE, "unknown", 0, 0);
                    if (kind[i] == WATER) reason = "water";
                    else if (kind[i] == BUILT && !reason.equals("water")) reason = "built";
                }
            }
            return new Probe(FIT_NONE, reason, 0, 0);
        }
        Terraform.Ground g = ground(x0, z0, x1, z1, limits);
        if (g == null) return new Probe(FIT_NONE, "steep", 0, 0);
        if (g.isFlat()) return new Probe(FIT_FLAT, "flat", 0, 0);
        return new Probe(FIT_SHAPE, "shaping", g.maxY() - g.targetY(), g.targetY() - g.minY());
    }

    @Nullable
    private Terraform.Ground ground(int x0, int z0, int x1, int z1, int[] limits) {
        int[] heights = new int[(x1 - x0 + 1) * (z1 - z0 + 1)];
        int[] tops = new int[heights.length];
        boolean paths = false;
        int n = 0;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                int i = index(x, z);
                if (kind[i] == PATH) paths = true;
                heights[n] = ground[i];
                tops[n] = top[i];
                n++;
            }
        }
        return Terraform.check(heights, tops, paths, limits[0], limits[1], limits[2]);
    }

    /**
     * A field like the server places it (inclusive coordinates): dirt or grass without trees, at most 1 block
     * height difference, nothing in the way. FIT_FLAT when even, FIT_SHAPE when 1 block uneven.
     */
    Probe probeField(int x0, int z0, int x1, int z1) {
        if (!contains(x0, z0) || !contains(x1, z1) || !inClaim(x0, z0, x1, z1, 0)) return new Probe(FIT_NONE, "outside", 0, 0);
        // the most important thing in the way names the reason
        String[] order = {"unknown", "taken", "built", "water", "trees", "not_tillable"};
        int worst = order.length;
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                int i = index(x, z);
                int problem = kind[i] == UNKNOWN ? 0 : taken[i] ? 1 : kind[i] == BUILT ? 2 : kind[i] == WATER ? 3
                        : top[i] != ground[i] ? 4 : !tillable[i] ? 5 : order.length;
                worst = Math.min(worst, problem);
                min = Math.min(min, ground[i]);
                max = Math.max(max, ground[i]);
            }
        }
        if (worst < order.length) return new Probe(FIT_NONE, order[worst], 0, 0);
        if (max - min > 1) return new Probe(FIT_NONE, "steep", 0, 0);
        return new Probe(max == min ? FIT_FLAT : FIT_SHAPE, "field", 0, 0);
    }

    /**
     * A forest area like the server places it (inclusive coordinates): no built column, little water, enough trunks.
     * {@code cut} of the result holds the trunks.
     */
    Probe probeForest(int x0, int z0, int x1, int z1) {
        if (!contains(x0, z0) || !contains(x1, z1) || !inClaim(x0, z0, x1, z1, 0)) return new Probe(FIT_NONE, "outside", 0, 0);
        int trunks = 0;
        int wet = 0;
        boolean taken = false;
        boolean built = false;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                int i = index(x, z);
                if (kind[i] == UNKNOWN) return new Probe(FIT_NONE, "unknown", 0, 0);
                if (this.taken[i]) taken = true;
                if (forest[i] == GovernorFields.COLUMN_BUILT) built = true;
                else if (forest[i] == GovernorFields.COLUMN_WET) wet++;
                else if (forest[i] == GovernorFields.COLUMN_TRUNK) trunks++;
            }
        }
        if (taken) return new Probe(FIT_NONE, "taken", trunks, 0);
        if (built) return new Probe(FIT_NONE, "built", trunks, 0);
        if (wet > GovernorFields.MAX_WET_COLUMNS) return new Probe(FIT_NONE, "wet", trunks, 0);
        if (trunks < GovernorFields.MIN_TRUNKS) return new Probe(FIT_NONE, "few_trees", trunks, 0);
        return new Probe(FIT_FLAT, "forest", trunks, 0);
    }

    /** Per column the best test of all plots of this size that cover it. */
    byte[] fit(int size, int[] limits) {
        byte[] fit = new byte[width * depth];
        int x0 = Math.floorDiv(minX, STEP) * STEP;
        int z0 = Math.floorDiv(minZ, STEP) * STEP;
        for (int x = x0; x + size - 1 < minX + width; x += STEP) {
            for (int z = z0; z + size - 1 < minZ + depth; z += STEP) {
                if (x < minX || z < minZ) continue;
                int x1 = x + size - 1;
                int z1 = z + size - 1;
                if (!inClaim(x, z, x1, z1, limits[3]) || !free(x, z, x1, z1)) continue;
                Terraform.Ground g = ground(x, z, x1, z1, limits);
                if (g == null) continue;
                byte result = g.isFlat() ? FIT_FLAT : FIT_SHAPE;
                for (int bx = x; bx <= x1; bx++) {
                    for (int bz = z; bz <= z1; bz++) {
                        int i = index(bx, bz);
                        if (fit[i] < result) fit[i] = result;
                    }
                }
            }
        }
        return fit;
    }
}
