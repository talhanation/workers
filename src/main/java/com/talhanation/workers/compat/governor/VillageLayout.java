package com.talhanation.workers.compat.governor;

import com.talhanation.workers.world.template.BuildingType;

import com.talhanation.workers.world.template.TemplateSlot;

import com.talhanation.workers.world.template.TemplateInfo;

import com.talhanation.workers.world.template.TemplateIndex;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsVillage;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * The plan of the village: a road network that grows from what is there (the streets of a village, the player's
 * roads, the Governor's roads; else from the bell), and plots along the roads for the buildings.
 * <ul>
 *     <li><b>Roads</b> are searched with A* on the 2 block grid of {@link RoadPlanner}: slopes and detours cost,
 *     water and everything built is in the way. So they follow the land and go around what stands.</li>
 *     <li><b>Branches</b> grow outwards when a building finds no plot: towards a free spot of its zone at least
 *     {@link #BRANCH_SPACING} tiles (24 blocks) away from every road.</li>
 *     <li><b>Plots</b> lie beside a road tile, their front to the road with one block between. Sizes 9, 13, 17;
 *     a building that does not fit takes the next size.</li>
 *     <li><b>Zones</b> by distance to the center: market, kitchen and villager workplaces inside, houses around
 *     them, workshop, mine and pens outside.</li>
 * </ul>
 * A building waits until the road to its plot is built, then the plot is shaped if needed ({@link Terraform}),
 * then the building starts.
 */
public final class VillageLayout {

    static final int[] PLOT_SIZES = {9, 13, 17};
    /** Tiles between a new branch and every other road (12 tiles = 24 blocks). */
    static final int BRANCH_SPACING = 12;
    /** Tiles of one new branch at most. */
    static final int MAX_BRANCH = 36;
    /** Nodes of one road search at most. */
    private static final int MAX_SEARCH = 12000;
    /** Plots whose ground is read in one search at most. */
    private static final int MAX_PLOT_CHECKS = 200;
    /** Blocks kept free around a plot: none, the templates have their own margin. Plots touch each other. */
    static final int PLOT_SPACING = 0;
    /** Rounds of thinning found roads to one tile; a square of n tiles needs about n / 2. */
    private static final int MAX_THIN_ROUNDS = 50;
    /** Blocks a plot keeps from the claim border, for the wall. */
    static final int BORDER = 4;
    /** Blocks a road tile keeps from the claim border. */
    /** Blocks between a road and the border: the wall pieces are 4 deep, a road never runs into them. */
    private static final int ROAD_BORDER = 4;
    /** Height difference between two road tiles at most. */
    private static final int MAX_STEP = 2;
    /** Shapings of a plot before it is built as it is (or given up). */
    private static final int MAX_SHAPING = 2;

    public static final int RESERVED = 0;
    public static final int SHAPING = 1;
    public static final int BUILT = 2;

    /** Height of a tile a road can not go over. */
    static final int BLOCKED = Integer.MIN_VALUE;

    public enum Zone {
        INNER(0, 40),
        HOMES(12, 64),
        OUTER(32, 112);

        final int min;
        final int max;

        Zone(int min, int max) {
            this.min = min;
            this.max = max;
        }
    }

    private VillageLayout() {
    }

    public static Zone zoneOf(String stepKey) {
        return switch (stepKey) {
            case "market", "kitchen", "storage", "town_hall", VillagerJobPlanner.TYPE -> Zone.INNER;
            case "worker_house", "villager_house", "villager_house_small", "villager_house_medium", "villager_house_large" -> Zone.HOMES;
            default -> Zone.OUTER;
        };
    }

    /**
     * The middle of the village: the bell, else the storage. With several bells the one the layout grew around stays
     * the middle, else the bell of the village with the most inhabitants; the bells of villages the Governor founded
     * later ({@link VillageFounder}) never move it.
     */
    public static BlockPos center(GovernorContext ctx, ClaimInventory inv) {
        List<BlockPos> bells = GovernorManager.findBells(ctx.getLevel(), ctx.getClaim());
        if (bells.isEmpty()) return inv.anchor();
        CompoundTag md = ctx.getModuleData();
        if (md.contains("center") && bells.contains(BlockPos.of(md.getLong("center")))) return BlockPos.of(md.getLong("center"));
        Set<BlockPos> founded = VillageFounder.bells(md);
        RecruitsVillage main = GovernorManager.getMainVillage(ctx.getLevel(), ctx.getClaim());
        if (main != null && bells.contains(main.getCenter()) && !founded.contains(main.getCenter())) return main.getCenter();
        for (BlockPos bell : bells) if (!founded.contains(bell)) return bell;
        return bells.get(0);
    }

    /** Plot size for a building: the smallest that holds it, else its own size (odd). */
    static int sizeFor(int length) {
        for (int size : PLOT_SIZES) if (length <= size) return size;
        return length % 2 == 0 ? length + 1 : length;
    }

    // ------------------------------------------------------------------ what is there

    /** Road tiles of the scan that count: dirt paths and paving of 3 connected tiles or more (single bits are no road). */
    static Map<String, Integer> adoptedRoads(CompoundTag md) {
        // ways the player took away are not taken over again, even while the scan still knows them
        Map<String, Integer> found = new HashMap<>(ClaimScan.roadTiles(md));
        found.keySet().removeAll(md.getCompound("noRoad").getAllKeys());
        Map<String, Integer> adopted = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (String start : found.keySet()) {
            if (seen.contains(start)) continue;
            List<String> group = new ArrayList<>();
            ArrayDeque<String> queue = new ArrayDeque<>();
            queue.add(start);
            seen.add(start);
            while (!queue.isEmpty()) {
                String key = queue.poll();
                group.add(key);
                long[] t = RoadPlanner.parse(key);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        String n = RoadPlanner.key(new long[]{t[0] + dx, t[1] + dz});
                        if (found.containsKey(n) && seen.add(n)) queue.add(n);
                    }
                }
            }
            if (group.size() < 3) continue;
            for (String key : group) adopted.put(key, found.get(key));
        }
        thin(adopted, ClaimScan.roadWeights(md));
        return adopted;
    }

    /**
     * Roads of at most one tile (3 blocks): where found tiles lie two by two, a row (or column) of the square goes,
     * the one with less road on it; along a road the rows go, across it the columns. A 3 wide road off the grid
     * lies on two rows of tiles, a wide square becomes a road through it. Otherwise the upgraded road would take
     * twice the room the buildings could have.
     */
    private static void thin(Map<String, Integer> tiles, Map<String, Integer> weights) {
        for (int round = 0; round < MAX_THIN_ROUNDS; round++) {
            // the tiles of full squares: a road leading away from a square is none of them
            Set<String> inSquare = new HashSet<>();
            for (String key : tiles.keySet()) {
                long[] t = RoadPlanner.parse(key);
                if (!isSquare(tiles, t[0], t[1])) continue;
                inSquare.add(key);
                inSquare.add(tile(t[0] + 1, t[1]));
                inSquare.add(tile(t[0], t[1] + 1));
                inSquare.add(tile(t[0] + 1, t[1] + 1));
            }
            // all squares decide at once, so no single tiles of a removed row stay behind
            Set<String> remove = new HashSet<>();
            for (String key : tiles.keySet()) {
                long[] t = RoadPlanner.parse(key);
                long x = t[0], z = t[1];
                if (!isSquare(tiles, x, z)) continue;
                String a = key, b = tile(x + 1, z), c = tile(x, z + 1), d = tile(x + 1, z + 1);

                // where the square goes on: along x (the rows lie side by side) or along z
                int alongX = has(tiles, x - 1, z) + has(tiles, x - 1, z + 1) + has(tiles, x + 2, z) + has(tiles, x + 2, z + 1);
                int alongZ = has(tiles, x, z - 1) + has(tiles, x + 1, z - 1) + has(tiles, x, z + 2) + has(tiles, x + 1, z + 2);
                if (alongX >= alongZ) {
                    int first = weight(weights, a) + weight(weights, b);
                    int second = weight(weights, c) + weight(weights, d);
                    // equal: the row fewer roads lead away from
                    if (first == second) {
                        first = has(tiles, x, z - 1) + has(tiles, x + 1, z - 1);
                        second = has(tiles, x, z + 2) + has(tiles, x + 1, z + 2);
                    }
                    if (first < second) {
                        markRemoved(tiles, inSquare, remove, a, x, z - 1);
                        markRemoved(tiles, inSquare, remove, b, x + 1, z - 1);
                    } else {
                        markRemoved(tiles, inSquare, remove, c, x, z + 2);
                        markRemoved(tiles, inSquare, remove, d, x + 1, z + 2);
                    }
                } else {
                    int first = weight(weights, a) + weight(weights, c);
                    int second = weight(weights, b) + weight(weights, d);
                    if (first == second) {
                        first = has(tiles, x - 1, z) + has(tiles, x - 1, z + 1);
                        second = has(tiles, x + 2, z) + has(tiles, x + 2, z + 1);
                    }
                    if (first < second) {
                        markRemoved(tiles, inSquare, remove, a, x - 1, z);
                        markRemoved(tiles, inSquare, remove, c, x - 1, z + 1);
                    } else {
                        markRemoved(tiles, inSquare, remove, b, x + 2, z);
                        markRemoved(tiles, inSquare, remove, d, x + 2, z + 1);
                    }
                }
            }
            if (remove.isEmpty()) return;
            for (String key : remove) tiles.remove(key);
        }
    }

    /** The tile goes, unless a road leads away from it on that side: then it is a junction and stays. */
    private static void markRemoved(Map<String, Integer> tiles, Set<String> inSquare, Set<String> remove, String key, long outX, long outZ) {
        String out = tile(outX, outZ);
        if (tiles.containsKey(out) && !inSquare.contains(out)) return;
        remove.add(key);
    }

    private static boolean isSquare(Map<String, Integer> tiles, long x, long z) {
        return tiles.containsKey(tile(x + 1, z)) && tiles.containsKey(tile(x, z + 1)) && tiles.containsKey(tile(x + 1, z + 1));
    }

    private static String tile(long x, long z) {
        return RoadPlanner.key(new long[]{x, z});
    }

    private static int has(Map<String, Integer> tiles, long x, long z) {
        return tiles.containsKey(tile(x, z)) ? 1 : 0;
    }

    private static int weight(Map<String, Integer> weights, String key) {
        return weights.getOrDefault(key, RoadPlanner.TILE * RoadPlanner.TILE);
    }

    /** Everything that is in the way of a road or a plot, for one planning. */
    static final class Occupancy {
        final List<int[]> boxes = new ArrayList<>();
        final Set<String> network = new HashSet<>();
        /** Places the player took a plot of the Governor away from: no plot of the Governor goes there again. */
        final List<int[]> refused = new ArrayList<>();
        /** Road tiles whose way the player had taken away: no road of the Governor goes there again. */
        final Set<String> noRoad = new HashSet<>();
        /** Shifts of drawn road tiles ({@link RoadPlanner#SHIFTS}). */
        CompoundTag shifts = new CompoundTag();

        Occupancy(CompoundTag md, ClaimInventory inv) {
            shifts = md.getCompound(RoadPlanner.SHIFTS);
            boxes.addAll(ClaimScan.obstacles(md));
            ListTag refusedList = md.getCompound("layout").getList("refused", Tag.TAG_INT_ARRAY);
            for (int i = 0; i < refusedList.size(); i++) {
                int[] box = refusedList.getIntArray(i);
                if (box.length == 4) refused.add(box);
            }
            for (AbstractWorkAreaEntity area : inv.areas) boxes.add(area.getFootprint());
            ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
            for (int i = 0; i < plots.size(); i++) addPlot(plots.getCompound(i));
            CompoundTag roads = md.getCompound("roads");
            for (String key : roads.getAllKeys()) if (roads.getInt(key) != RoadPlanner.SKIPPED) network.add(key);
            // branches of the layout, but not the tiles the road planner had to skip
            for (String key : md.getCompound("layout").getCompound("net").getAllKeys()) {
                if (!roads.contains(key) || roads.getInt(key) != RoadPlanner.SKIPPED) network.add(key);
            }
            // the ways the player drew
            network.addAll(md.getCompound("playerRoads").getAllKeys());
            noRoad.addAll(md.getCompound("noRoad").getAllKeys());
            network.removeAll(noRoad);
        }

        void addPlot(CompoundTag plot) {
            int[] r = rect(plot);
            boxes.add(new int[]{r[0] - PLOT_SPACING, r[1] - PLOT_SPACING, r[2] + PLOT_SPACING, r[3] + PLOT_SPACING});
        }

        /** A place the player does not want a plot of the Governor on. */
        boolean refused(int[] r) {
            for (int[] box : refused) if (overlaps(box, r)) return true;
            return false;
        }

        boolean blocked(int minX, int minZ, int maxX, int maxZ) {
            for (int[] b : boxes) {
                if (minX <= b[2] && maxX >= b[0] && minZ <= b[3] && maxZ >= b[1]) return true;
            }
            return false;
        }

        /** True if a road tile lies in the rectangle (a plot must not cover a road). */
        boolean coversRoad(int minX, int minZ, int maxX, int maxZ) {
            // one tile more to the west and north: a shifted tile reaches one block into the next
            for (long tx = Math.floorDiv(minX - 1, RoadPlanner.TILE); tx <= Math.floorDiv(maxX, RoadPlanner.TILE); tx++) {
                for (long tz = Math.floorDiv(minZ - 1, RoadPlanner.TILE); tz <= Math.floorDiv(maxZ, RoadPlanner.TILE); tz++) {
                    long[] tile = {tx, tz};
                    if (!network.contains(RoadPlanner.key(tile))) continue;
                    if (overlaps(RoadPlanner.box(RoadPlanner.shiftedTile(shifts, tile)), new int[]{minX, minZ, maxX, maxZ})) return true;
                }
            }
            return false;
        }

        long[] tile(String key) {
            return RoadPlanner.shiftedTile(shifts, RoadPlanner.parse(key));
        }
    }

    private static int[] box(AABB box) {
        return new int[]{(int) Math.floor(box.minX), (int) Math.floor(box.minZ), (int) Math.ceil(box.maxX) - 1, (int) Math.ceil(box.maxZ) - 1};
    }

    // ------------------------------------------------------------------ the grid for roads

    /** Ground height of the road tiles, read once per planning. */
    static final class Tiles {
        private final ServerLevel level;
        private final ClaimInventory inv;
        private final Occupancy occupancy;
        private final Map<Long, Integer> heights = new HashMap<>();
        private final SiteFinder.WaterBodies water;

        Tiles(ClaimInventory inv, Occupancy occupancy) {
            this.level = inv.level;
            this.water = new SiteFinder.WaterBodies(inv.level);
            this.inv = inv;
            this.occupancy = occupancy;
        }

        /** Height of the tile's middle, {@link #BLOCKED} if a road can not go there. Road tiles are always passable. */
        int height(long tx, long tz) {
            return heights.computeIfAbsent(ChunkPos.asLong((int) tx, (int) tz), k -> read(tx, tz));
        }

        private int read(long tx, long tz) {
            int minX = (int) tx * RoadPlanner.TILE;
            int minZ = (int) tz * RoadPlanner.TILE;
            int maxX = minX + RoadPlanner.TILE - 1;
            int maxZ = minZ + RoadPlanner.TILE - 1;
            if (!insideClaim(inv, minX - ROAD_BORDER, minZ - ROAD_BORDER, maxX + ROAD_BORDER, maxZ + ROAD_BORDER)) return BLOCKED;
            String key = RoadPlanner.key(new long[]{tx, tz});
            // the player took the way away there
            if (occupancy.noRoad.contains(key)) return BLOCKED;
            boolean road = occupancy.network.contains(key);
            if (!road && occupancy.blocked(minX, minZ, maxX, maxZ)) return BLOCKED;
            int x = RoadPlanner.middle(tx);
            int z = RoadPlanner.middle(tz);
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
            BlockState state = level.getBlockState(pos.set(x, y, z));
            while (state.is(BlockTags.LOGS) && y > level.getMinBuildHeight()) {
                y--;
                state = level.getBlockState(pos.set(x, y, z));
            }
            // no road through a river or a lake (any column of the tile); a puddle is filled by the road
            if (water.bigWithin(minX, minZ, maxX, maxZ)) return BLOCKED;
            while ((!state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) && y > level.getMinBuildHeight()) {
                y--;
                state = level.getBlockState(pos.set(x, y, z));
            }
            if (!road && !SiteFinder.isNaturalGround(state) && !ClaimScan.isRoadSurface(state)) return BLOCKED;
            // a new way only where the road planner can build it (all four columns, not too steep, not on paving
            // of a building): else it plans a way the builders leave a gap in
            if (!road && RoadPlanner.ground(level, new long[]{tx, tz}, false) == null) return BLOCKED;
            return y;
        }
    }

    /** Every chunk under the rectangle is claimed and loaded. */
    static boolean insideClaim(ClaimInventory inv, int minX, int minZ, int maxX, int maxZ) {
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                if (!inv.containsChunk(cx, cz) || !inv.level.hasChunk(cx, cz)) return false;
            }
        }
        return true;
    }

    /**
     * A* on the road grid from the sources to the goal: a goal tile, or any tile of {@code goals}.
     * Each step costs 1, plus 2 x the height difference squared. Null if there is no way within {@code maxLength} tiles.
     * @return the tiles of the way, from the source tile it started at to the goal
     */
    @Nullable
    static List<long[]> search(Tiles tiles, Collection<long[]> sources, @Nullable long[] goal, @Nullable Set<String> goals, int maxLength) {
        record Node(long tx, long tz, int cost, int estimate, int length) {
        }
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingInt(n -> n.cost() + n.estimate()));
        Map<Long, Integer> best = new HashMap<>();
        Map<Long, Long> from = new HashMap<>();
        for (long[] s : sources) {
            if (tiles.height(s[0], s[1]) == BLOCKED) continue;
            long k = ChunkPos.asLong((int) s[0], (int) s[1]);
            best.put(k, 0);
            open.add(new Node(s[0], s[1], 0, estimate(s[0], s[1], goal), 0));
        }
        int expanded = 0;
        while (!open.isEmpty() && expanded++ < MAX_SEARCH) {
            Node node = open.poll();
            long k = ChunkPos.asLong((int) node.tx(), (int) node.tz());
            if (node.cost() > best.getOrDefault(k, Integer.MAX_VALUE)) continue;
            boolean reached = goal != null ? node.tx() == goal[0] && node.tz() == goal[1]
                    : goals != null && node.length() > 0 && goals.contains(RoadPlanner.key(new long[]{node.tx(), node.tz()}));
            if (reached) {
                List<long[]> path = new ArrayList<>();
                Long step = k;
                path.add(new long[]{ChunkPos.getX(step), ChunkPos.getZ(step)});
                while (from.containsKey(step)) {
                    step = from.get(step);
                    path.add(0, new long[]{ChunkPos.getX(step), ChunkPos.getZ(step)});
                }
                return path;
            }
            if (node.length() >= maxLength) continue;
            int height = tiles.height(node.tx(), node.tz());
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                long nx = node.tx() + dir.getStepX();
                long nz = node.tz() + dir.getStepZ();
                int h = tiles.height(nx, nz);
                if (h == BLOCKED) continue;
                int dh = Math.abs(h - height);
                if (dh > MAX_STEP) continue;
                int cost = node.cost() + 1 + 2 * dh * dh;
                long nk = ChunkPos.asLong((int) nx, (int) nz);
                if (cost >= best.getOrDefault(nk, Integer.MAX_VALUE)) continue;
                best.put(nk, cost);
                from.put(nk, k);
                open.add(new Node(nx, nz, cost, estimate(nx, nz, goal), node.length() + 1));
            }
        }
        return null;
    }

    private static int estimate(long tx, long tz, @Nullable long[] goal) {
        return goal == null ? 0 : (int) (Math.abs(goal[0] - tx) + Math.abs(goal[1] - tz));
    }

    // ------------------------------------------------------------------ plots

    /** minX, minZ, maxX, maxZ of a plot; a built plot of an older grid keeps the box it had. */
    static int[] rect(CompoundTag plot) {
        int[] box = plot.getIntArray("box");
        if (box.length == 4) return box;
        return rect(plotTile(plot), Direction.from2DDataValue(plot.getInt("facing")), plotWidth(plot), plotDepth(plot), RoadPlanner.TILE,
                plot.getInt("shift"));
    }

    /** The road tile of a plot, with the shift its road had when the plot was made ("ts"). */
    static long[] plotTile(CompoundTag plot) {
        long[] tile = RoadPlanner.parse(plot.getString("tile"));
        int s = plot.getInt("ts");
        return s == 0 ? tile : new long[]{tile[0], tile[1], s};
    }

    /** Blocks a building may be moved along its road from the middle of the tile (the player places to the block). */
    static final int MAX_SHIFT = 1;

    /** Width of a plot along its road (the width of its template); an older plot is a square of "size". */
    static int plotWidth(CompoundTag plot) {
        return plot.contains("w") ? plot.getInt("w") : plot.getInt("size");
    }

    /** Depth of a plot away from its road. */
    static int plotDepth(CompoundTag plot) {
        return plot.contains("d") ? plot.getInt("d") : plot.getInt("size");
    }

    /** Sets the dimensions of a plot: exactly the building it gets. */
    static void setDims(CompoundTag plot, int width, int depth) {
        plot.putInt("w", width);
        plot.putInt("d", depth);
        plot.putInt("size", Math.max(width, depth));
    }

    /**
     * The plot beside a road tile: {@code facing} points from the plot to the road, its front row lies one block
     * beside the tile, centered on it.
     */
    static int[] rect(long[] tile, Direction facing, int size) {
        return rect(tile, facing, size, size, RoadPlanner.TILE);
    }

    /** A plot of a building of this width (along the road) and depth (away from it), where it stands exactly. */
    static int[] rect(long[] tile, Direction facing, int width, int depth) {
        return rect(tile, facing, width, depth, RoadPlanner.TILE);
    }

    /**
     * Where the building stands on the plot: like {@link #buildingOrigin}, its front row one block beside the
     * road, centered on the tile, {@code depth} blocks into the plot.
     */
    static int[] rect(long[] tile, Direction facing, int width, int depth, int tileSize) {
        return rect(tile, facing, width, depth, tileSize, 0);
    }

    /** @param shift blocks the building is moved along the road (to the right of the facing), see {@link #MAX_SHIFT} */
    static int[] rect(long[] tile, Direction facing, int width, int depth, int tileSize, int shift) {
        Direction right = facing.getClockWise();
        int[] front = front(tile, facing, tileSize);
        front[0] += right.getStepX() * shift;
        front[1] += right.getStepZ() * shift;
        int toRight = (width - 1) / 2;
        int toLeft = width - 1 - toRight;
        int ax = front[0] + right.getStepX() * toRight;
        int az = front[1] + right.getStepZ() * toRight;
        int bx = front[0] - right.getStepX() * toLeft - facing.getStepX() * (depth - 1);
        int bz = front[1] - right.getStepZ() * toLeft - facing.getStepZ() * (depth - 1);
        return new int[]{Math.min(ax, bx), Math.min(az, bz), Math.max(ax, bx), Math.max(az, bz)};
    }

    /**
     * Middle block of the plot's front row: along the facing one block of space between the road and the plot,
     * across it the middle of the tile.
     */
    private static int[] front(long[] tile, Direction facing, int tileSize) {
        // a drawn road one block off the grid: the plot moves with it
        int sx = tileSize == RoadPlanner.TILE ? RoadPlanner.shift(tile) & 1 : 0;
        int sz = tileSize == RoadPlanner.TILE ? (RoadPlanner.shift(tile) >> 1) & 1 : 0;
        return new int[]{frontAxis(tile[0], facing.getStepX(), tileSize) + sx, frontAxis(tile[1], facing.getStepZ(), tileSize) + sz};
    }

    private static int frontAxis(long tile, int step, int tileSize) {
        int min = (int) tile * tileSize;
        int max = min + tileSize - 1;
        // facing points from the plot to the road: the road lies on the side of the step
        if (step > 0) return min - 2;
        if (step < 0) return max + 2;
        return min + (tileSize - 1) / 2;
    }

    /**
     * Origin of a building on the plot. Templates are scanned from the front left corner (the build area) into the
     * building, so the front of the template (z = 0, the door) comes to the road: the origin lies in the front row,
     * the building goes along {@link #buildingFacing} away from the road.
     */
    static BlockPos buildingOrigin(long[] tile, Direction facing, int width, int depth, int groundY) {
        return buildingOrigin(tile, facing, width, depth, groundY, 0);
    }

    static BlockPos buildingOrigin(long[] tile, Direction facing, int width, int depth, int groundY, int shift) {
        Direction right = facing.getClockWise();
        int[] front = front(tile, facing, RoadPlanner.TILE);
        front[0] += right.getStepX() * shift;
        front[1] += right.getStepZ() * shift;
        // the build area grows to its right, which is the left of the plot facing: start half a width to the right
        int x = front[0] + right.getStepX() * ((width - 1) / 2);
        int z = front[1] + right.getStepZ() * ((width - 1) / 2);
        return new BlockPos(x, groundY, z);
    }

    /** Facing of the build area on a plot whose {@code facing} points to the road: from the road into the plot. */
    static Direction buildingFacing(Direction facing) {
        return facing.getOpposite();
    }

    private static double distance(int[] r, BlockPos center) {
        double x = (r[0] + r[2]) / 2.0 - center.getX();
        double z = (r[1] + r[3]) / 2.0 - center.getZ();
        return Math.sqrt(x * x + z * z);
    }

    /** A free place beside the roads in the zone of the step, null if there is none. */
    @Nullable
    private static CompoundTag findPlot(ServerLevel level, ClaimInventory inv, Occupancy occupancy, BlockPos center, String stepKey,
                                        int width, int depth) {
        Zone zone = zoneOf(stepKey);
        List<long[]> tiles = new ArrayList<>();
        for (String key : occupancy.network) tiles.add(occupancy.tile(key));
        // near the inner edge of the zone first, so the village grows from the middle
        tiles.sort(Comparator.comparingDouble(t -> {
            double d = Math.hypot(RoadPlanner.middle(t[0]) - center.getX(), RoadPlanner.middle(t[1]) - center.getZ());
            return d < zone.min ? zone.min + (zone.min - d) * 4 : d;
        }));

        int checks = 0;
        for (long[] tile : tiles) {
            for (Direction facing : Direction.Plane.HORIZONTAL) {
                int[] r = rect(tile, facing, width, depth);
                double d = distance(r, center);
                if (d < zone.min || d > zone.max) continue;
                if (!insideClaim(inv, r[0] - BORDER, r[1] - BORDER, r[2] + BORDER, r[3] + BORDER)) continue;
                if (occupancy.blocked(r[0] - PLOT_SPACING, r[1] - PLOT_SPACING, r[2] + PLOT_SPACING, r[3] + PLOT_SPACING)
                        || occupancy.coversRoad(r[0], r[1], r[2], r[3]) || occupancy.refused(r)) continue;
                if (++checks > MAX_PLOT_CHECKS) return null;
                // not on the water and not beside big water (beach, river bank); puddles are filled
                if (Terraform.readAwayFromWater(level, r[0], r[1], r[2], r[3], null) == null) continue;

                CompoundTag plot = new CompoundTag();
                plot.putString("step", stepKey);
                plot.putString("tile", RoadPlanner.key(tile));
                if (RoadPlanner.shift(tile) != 0) plot.putInt("ts", RoadPlanner.shift(tile));
                plot.putInt("facing", facing.get2DDataValue());
                setDims(plot, width, depth);
                plot.putInt("state", RESERVED);
                return plot;
            }
        }
        return null;
    }

    /**
     * A new branch towards a free spot of the zone: on a ring around the center (from the middle of the zone
     * outwards), at least {@link #BRANCH_SPACING} tiles away from every road, the spot nearest to the roads first.
     * @return true if a branch was planned (its tiles are in the layout net)
     */
    private static boolean extend(ClaimInventory inv, Occupancy occupancy, CompoundTag layout, BlockPos center, Zone zone) {
        Tiles tiles = new Tiles(inv, occupancy);
        List<long[]> network = new ArrayList<>();
        for (String key : occupancy.network) network.add(RoadPlanner.parse(key));
        List<long[]> sources = new ArrayList<>(network);
        if (sources.isEmpty()) {
            // no road yet: from the passable tiles next to the bell
            for (String key : seeds(tiles, center)) sources.add(RoadPlanner.parse(key));
            if (sources.isEmpty()) return false;
        }

        for (int radius = (zone.min + zone.max) / 2; radius <= zone.max; radius += 16) {
            List<long[]> targets = new ArrayList<>();
            for (int angle = 0; angle < 360; angle += 30) {
                double a = Math.toRadians(angle);
                long[] t = RoadPlanner.tileOf((int) Math.round(center.getX() + radius * Math.cos(a)), (int) Math.round(center.getZ() + radius * Math.sin(a)));
                if (tiles.height(t[0], t[1]) == BLOCKED) continue;
                if (nearest(network, t) < BRANCH_SPACING) continue;
                targets.add(t);
            }
            targets.sort(Comparator.comparingLong(t -> nearest(sources, t)));
            int tries = 0;
            for (long[] target : targets) {
                if (tries++ >= 4) break;
                List<long[]> path = search(tiles, sources, target, null, MAX_BRANCH);
                if (path == null || path.isEmpty()) continue;
                CompoundTag net = layout.getCompound("net");
                for (long[] t : path) {
                    String key = RoadPlanner.key(t);
                    net.putInt(key, 1);
                    occupancy.network.add(key);
                }
                layout.put("net", net);
                return true;
            }
        }
        return false;
    }

    /** Passable tiles around the center (the nearest ring that has some), where the first road starts. */
    static Set<String> seeds(Tiles tiles, BlockPos center) {
        Set<String> seeds = new HashSet<>();
        long[] c = RoadPlanner.tileOf(center.getX(), center.getZ());
        for (int r = 1; r <= 4 && seeds.isEmpty(); r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    if (tiles.height(c[0] + dx, c[1] + dz) != BLOCKED) seeds.add(RoadPlanner.key(new long[]{c[0] + dx, c[1] + dz}));
                }
            }
        }
        return seeds;
    }

    /** Tiles to the nearest tile of the list (the larger of the x and z distance), large if the list is empty. */
    private static long nearest(List<long[]> list, long[] tile) {
        long best = Long.MAX_VALUE / 4;
        for (long[] t : list) best = Math.min(best, Math.max(Math.abs(t[0] - tile[0]), Math.abs(t[1] - tile[1])));
        return best;
    }

    // ------------------------------------------------------------------ preparing a plot

    /**
     * Where the building of a step goes, and what has to happen first.
     * @param site    the place to build, null while something comes first
     * @param shaping a shaping build that was started now (it takes a builder)
     */
    public record Prepared(int state, String reason, String arg, @Nullable SiteFinder.Site site, @Nullable BuildArea shaping, int plotId) {
        static Prepared state(int state, String reason, String arg) {
            return new Prepared(state, reason, arg, null, null, -1);
        }
    }

    /**
     * Reserves a plot for the step (or keeps the one it has), waits for its road, shapes it if needed.
     * Call only with a free builder: a shaping may be started.
     * @param missing materials the shaping needs from the storage
     */
    static Prepared prepare(GovernorContext ctx, CompoundTag md, ClaimInventory inv, Occupancy occupancy, CompoundTag builds,
                            BlockPos center, String stepKey, int width, int depth, Map<Item, Integer> missing,
                            @Nullable CoastLevels coastLevels) {
        ServerLevel level = ctx.getLevel();
        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);

        // a plot the player placed for the step first, then the one the Governor reserved
        CompoundTag plot = null;
        for (int pass = 0; pass < 2 && plot == null; pass++) {
            for (int i = 0; i < plots.size(); i++) {
                CompoundTag p = plots.getCompound(i);
                if (p.getBoolean("player") != (pass == 0)) continue;
                if (p.getString("step").equals(stepKey) && p.getInt("state") != BUILT) {
                    plot = p;
                    break;
                }
            }
        }
        boolean player = plot != null && plot.getBoolean("player");
        // the fisher and the harbour always stand at the water: an older plot on the land is given up (the player's
        // waits until he moves it to the water)
        if (plot != null && isCoastal(stepKey) && !plot.contains("land") && plot.getInt("state") == RESERVED) {
            if (player) return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_water", "");
            remove(plots, plot.getInt("id"));
            md.put("layout", layout);
            plot = null;
        }
        // the template changed and no longer fits: a new plot (the player's stays, he decides)
        if (plot != null && (plotWidth(plot) < width || plotDepth(plot) < depth) && plot.getInt("state") == RESERVED) {
            if (player) return Prepared.state(GovernorProduction.STATE_BLOCKED, "plot_small", "");
            remove(plots, plot.getInt("id"));
            plot = null;
        }
        // a smaller template: the Governor's plot shrinks to it (it stays on the same road tile), the plan shows the house
        if (plot != null && !player && plot.getInt("state") == RESERVED && !plot.contains("box")
                && (plotWidth(plot) != width || plotDepth(plot) != depth)) {
            setDims(plot, width, depth);
            md.put("layout", layout);
        }

        if (plot == null) {
            if (SiteFinder.isPaused(level, md, stepKey)) return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_site", "");
            if (isCoastal(stepKey)) {
                // at the shore, half over the water: no road needed, so no new branch either
                plot = findCoastPlot(level, inv, occupancy, center, stepKey, width, depth);
                if (plot == null) {
                    SiteFinder.searched(level, md, stepKey, false);
                    return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_water", "");
                }
            }
            else if (stepKey.equals(ProductionStep.MINE.getKey())) {
                // the mine over a deposit (or on free natural land): free, it needs no road and no plot of the village
                plot = findMinePlot(level, md, inv, occupancy, center, stepKey, width, depth);
                if (plot == null) {
                    SiteFinder.searched(level, md, stepKey, false);
                    return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_site", "");
                }
            }
            else plot = findPlot(level, inv, occupancy, center, stepKey, width, depth);
            if (plot == null) {
                // no place beside the roads: a new branch, the building waits for it
                boolean extended = extend(inv, occupancy, layout, center, zoneOf(stepKey));
                md.put("layout", layout);
                if (extended) {
                    md.putBoolean("replan", true);
                    return Prepared.state(GovernorProduction.STATE_WAITING, "road_first", "");
                }
                // no plot beside a road and no new branch: any free flat place of the claim (like the player would
                // place it), the road planner leads a way to it afterwards
                plot = findFreePlot(level, inv, occupancy, center, stepKey, width, depth);
                if (plot == null) {
                    SiteFinder.searched(level, md, stepKey, false);
                    return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_site", "");
                }
            }
            int id = layout.getInt("nextId") + 1;
            layout.putInt("nextId", id);
            plot.putInt("id", id);
            plots.add(plot);
            layout.put("plots", plots);
            md.put("layout", layout);
            occupancy.addPlot(plot);
            SiteFinder.searched(level, md, stepKey, true);
        }
        int id = plot.getInt("id");

        // a shaping that is still running, or one that ended
        if (plot.getInt("state") == SHAPING) {
            if (isShaping(builds, id)) return Prepared.state(GovernorProduction.STATE_BUILDING, "shaping", "");
            plot.putInt("state", RESERVED);
        }

        // the road first: the tile in front of the plot must be built (a free plot has none, e.g. the fisher at the coast)
        boolean free = plot.getBoolean("free");
        String tile = plot.getString("tile");
        CompoundTag roads = md.getCompound("roads");
        boolean planned = free || roads.contains(tile) || layout.getCompound("net").contains(tile);
        if (!planned || (!free && roads.contains(tile) && roads.getInt(tile) == RoadPlanner.SKIPPED)) {
            if (player) return Prepared.state(GovernorProduction.STATE_BLOCKED, "plot_road", "");
            // the road to the plot can not be built (or is no longer planned): another plot next time
            remove(plots, id);
            md.put("layout", layout);
            return Prepared.state(GovernorProduction.STATE_WAITING, "road_first", "");
        }
        if (!free && (!roads.contains(tile) || roads.getInt(tile) != RoadPlanner.BUILT)) {
            return Prepared.state(GovernorProduction.STATE_WAITING, "road_first", "");
        }

        int[] r = rect(plot);
        // at the coast only the land half is read and shaped, the other half stands over the water
        int[] g = plot.contains("land") ? plot.getIntArray("land") : r;
        // a building beside a road stands at the height of the road (its floor level with the road, no step up or
        // down to the door); not the fisher and the harbour at the coast, they stand at the water
        Integer roadY = !free && !isCoastal(stepKey) ? RoadPlanner.surfaceY(level, plotTile(plot)) : null;
        // at the coast with a template scanned in the water: its water layer goes onto the real water surface, the
        // land half is shaped to the height the template has there
        Integer coastOriginY = null;
        if (coastLevels != null && plot.contains("land") && isCoastal(stepKey)) {
            int[] waterHalf = coastSplit(r, Direction.from2DDataValue(plot.getInt("facing")))[1];
            int waterY = coastWaterY(level, waterHalf);
            if (waterY == Integer.MIN_VALUE) {
                if (player) return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_water", "");
                remove(plots, id);
                md.put("layout", layout);
                return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_water", "");
            }
            coastOriginY = waterY - coastLevels.water();
            roadY = coastOriginY + coastLevels.land();
        }
        // a plot of the Governor keeps away from big water; the player decides that for his own plots
        Terraform.Ground ground = !player && !free && coastOriginY == null ? Terraform.readAwayFromWater(level, g[0], g[1], g[2], g[3], roadY)
                : roadY != null ? Terraform.readAt(level, g[0], g[1], g[2], g[3], roadY)
                : Terraform.read(level, g[0], g[1], g[2], g[3]);
        if (ground == null) {
            if (player) return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_site", "");
            // the land changed (built over, flooded): another plot next time
            remove(plots, id);
            md.put("layout", layout);
            return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_site", "");
        }
        int shaped = plot.getInt("shaped");
        // at the road height: the ground must also lie at that height (one block up or down the foundation takes)
        boolean atHeight = roadY == null || (ground.minY() >= roadY - 1 && ground.maxY() <= roadY + 1);
        boolean flat = (ground.isFlat() && atHeight) || (shaped >= MAX_SHAPING && ground.range() <= Terraform.BUILDING_TOLERANCE);
        if (!flat) {
            if (shaped >= MAX_SHAPING) {
                if (player) return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_site", "");
                remove(plots, id);
                md.put("layout", layout);
                return Prepared.state(GovernorProduction.STATE_BLOCKED, "no_site", "");
            }
            List<ItemStack> materials = Terraform.netMaterials(level, g[0], g[1], g[2], g[3], ground.targetY());
            String[] cost = GovernorProduction.costProblem(ctx, materials, inv, missing);
            if (cost != null) return Prepared.state(GovernorProduction.STATE_BLOCKED, cost[0], cost[1]);

            BlockPos shapeOrigin = Terraform.origin(g[2], g[1], ground.targetY());
            // the Governor marks out the site himself
            if (!GovernorWalk.ready(ctx, shapeOrigin)) return Prepared.state(GovernorProduction.STATE_WAITING, GovernorWalk.WALKING, "");
            CompoundTag slab = Terraform.slab(level, g[0], g[1], g[2], g[3], ground.targetY());
            BuildArea area = GovernorProduction.createArea(level, ctx, inv, g[2] - g[0] + 1, 1, g[3] - g[1] + 1, slab, false, true);
            GovernorProduction.startBuild(level, area, shapeOrigin, Direction.SOUTH);
            String[] unpaid = GovernorProduction.payStarted(ctx, area);
            if (unpaid != null) return Prepared.state(GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);

            plot.putInt("state", SHAPING);
            plot.putInt("shaped", shaped + 1);
            md.put("layout", layout);
            CompoundTag build = new CompoundTag();
            build.putString("type", "terraform");
            build.putString("step", stepKey);
            build.putInt("plot", id);
            build.putLong("day", ctx.getDay());
            builds.put(area.getUUID().toString(), build);
            return new Prepared(GovernorProduction.STATE_BUILDING, "shaping", "", null, area, id);
        }

        md.put("layout", layout);
        Direction facing = Direction.from2DDataValue(plot.getInt("facing"));
        int originY = coastOriginY != null ? coastOriginY : ground.targetY();
        BlockPos origin = free ? freeOrigin(r, facing, originY) : buildingOrigin(plotTile(plot), facing, width, depth, originY, plot.getInt("shift"));
        return new Prepared(GovernorProduction.STATE_WAITING, "", "", new SiteFinder.Site(origin, buildingFacing(facing)), null, id);
    }

    /** The plot of the step is being shaped right now (that build takes a builder). */
    static boolean isShaping(CompoundTag md, CompoundTag builds, String stepKey) {
        ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag plot = plots.getCompound(i);
            if (plot.getString("step").equals(stepKey) && plot.getInt("state") == SHAPING && isShaping(builds, plot.getInt("id"))) return true;
        }
        return false;
    }

    private static boolean isShaping(CompoundTag builds, int plotId) {
        for (String key : builds.getAllKeys()) {
            CompoundTag build = builds.getCompound(key);
            if (build.getString("type").equals("terraform") && build.getInt("plot") == plotId) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ plot events

    /** The building of the plot was started. */
    static void onBuildStarted(CompoundTag md, int plotId, UUID area) {
        CompoundTag plot = find(md, plotId);
        if (plot == null) return;
        plot.putInt("state", BUILT);
        plot.putUUID("area", area);
        save(md, plot);
    }

    /** The building of the plot is gone unfinished: the plot waits for the next one of its step. */
    static void onBuildCancelled(CompoundTag md, int plotId) {
        CompoundTag plot = find(md, plotId);
        if (plot == null) return;
        plot.putInt("state", RESERVED);
        plot.remove("area");
        save(md, plot);
    }

    /** A shaping ended (finished or removed): the plot is checked again. */
    static void onShapeEnded(CompoundTag md, int plotId) {
        CompoundTag plot = find(md, plotId);
        if (plot == null || plot.getInt("state") != SHAPING) return;
        plot.putInt("state", RESERVED);
        save(md, plot);
    }

    /** The step is no longer needed: its reserved plot is free again (a running shaping stays). */
    static void release(CompoundTag md, String stepKey) {
        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        // the plots the player placed stay
        boolean changed = plots.removeIf(t -> t instanceof CompoundTag p && p.getString("step").equals(stepKey)
                && p.getInt("state") == RESERVED && !p.getBoolean("player"));
        if (!changed) return;
        layout.put("plots", plots);
        md.put("layout", layout);
    }

    // ------------------------------------------------------------------ plots of the player

    /**
     * What the player can place in the plan tab: every step of the build list (a field and a forest are work areas
     * he puts anywhere, the rest are plots beside a road), the fisher (the player puts him at the water) and the
     * workplace of every profession ("villager_work@minecraft:librarian").
     */
    static List<String> plannable() {
        List<String> list = new ArrayList<>();
        for (ProductionStep step : ProductionStep.values()) list.add(step.getKey());
        for (String job : VillagerJobPlanner.professions()) list.add(TemplateSlot.of(BuildingType.VILLAGER_WORK, job));
        return list;
    }

    /** Whether the player placed a plot for the step on which nothing is built yet. */
    static boolean hasPlayerPlot(CompoundTag md, String stepKey) {
        ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag p = plots.getCompound(i);
            if (p.getBoolean("player") && p.getString("step").equals(stepKey) && p.getInt("state") != BUILT) return true;
        }
        return false;
    }

    /**
     * Width (along the road) and depth of a plot the player places for the step: the template the claim chose for
     * it exactly; else room for the widest and the deepest template the step could take, so it fits whatever the
     * Governor picks. Null if there is no template.
     */
    @Nullable
    static int[] playerPlotDims(GovernorContext ctx, CompoundTag md, String stepKey) {
        int areaSize = areaSize(stepKey);
        if (areaSize > 0) return new int[]{areaSize, areaSize};
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return null;
        BuildingType type;
        // a workplace of one profession: only the templates with its job site
        String job = TemplateSlot.job(stepKey);
        String slot;
        if (stepKey.startsWith(VillagerJobPlanner.TYPE)) {
            type = BuildingType.VILLAGER_WORK;
            slot = stepKey;
        } else {
            // a house of one size: only the templates of that size
            ProductionStep step = ProductionStep.fromKey(stepKey);
            type = step == null ? null : step.getBuilding();
            slot = step == null ? stepKey : step.getSlot();
        }
        if (type == null) return null;
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        // the template the player chose for it: exactly its size
        TemplateInfo chosen = index.get(md.getCompound("templates").getString(slot));
        if (chosen != null && chosen.isValid() && TemplateSlot.fits(chosen, slot)) return new int[]{chosen.width(), chosen.depth()};
        int width = 0;
        int depth = 0;
        for (TemplateInfo info : index.getByType(type, faction)) {
            if (!TemplateSlot.fits(info, slot)) continue;
            width = Math.max(width, info.width());
            depth = Math.max(depth, info.depth());
        }
        // workplaces in a villager house count as well (the Governor takes them too)
        if (job != null) {
            for (TemplateInfo info : index.getByType(BuildingType.VILLAGER_HOUSE, faction)) {
                if (!info.isValid() || !info.jobs().contains(job)) continue;
                width = Math.max(width, info.width());
                depth = Math.max(depth, info.depth());
            }
        }
        return width == 0 || depth == 0 ? null : new int[]{width, depth};
    }

    /**
     * The player places a plot beside a road ("step|tile|facing", facing from the plot to the road). The same
     * checks as the Governor's own plots; reservations of the Governor under it and his plot of the same step make
     * room. The Governor builds there when he needs the building, and never moves or drops the plot himself.
     * @return the reason it is not possible, null if the plot was placed
     */
    @Nullable
    static String placePlayerPlot(GovernorContext ctx, CompoundTag md, String arg) {
        String[] parts = arg == null ? new String[0] : arg.split("\\|");
        if (parts.length == 2 && areaSize(parts[0]) > 0) return placePlayerArea(ctx, md, parts[0], parts[1]);
        if (parts.length == 4 && parts[3].equals("free") && isCoastal(parts[0]) && plannable().contains(parts[0])) {
            return placeFreePlot(ctx, md, parts[0], parts[1], parts[2]);
        }
        if ((parts.length != 3 && parts.length != 4) || !plannable().contains(parts[0]) || ctx.getOwner() == null) return "invalid";
        String stepKey = parts[0];
        long[] tile;
        Direction facing;
        int shift;
        try {
            tile = RoadPlanner.withShift(md, RoadPlanner.parse(parts[1]));
            int value = Integer.parseInt(parts[2]);
            if (value < 0 || value > 3) return "invalid";
            facing = Direction.from2DDataValue(value);
            // moved along the road to the block
            shift = parts.length == 4 ? Integer.parseInt(parts[3]) : 0;
            if (Math.abs(shift) > MAX_SHIFT) return "invalid";
        } catch (RuntimeException e) {
            return "invalid";
        }
        int[] dims = playerPlotDims(ctx, md, stepKey);
        if (dims == null) return "no_template";

        ServerLevel level = ctx.getLevel();
        ClaimInventory inv = ClaimInventory.collect(level, ctx.getClaim(), ctx.getOwner());
        Occupancy occupancy = new Occupancy(md, inv);
        if (!occupancy.network.contains(RoadPlanner.key(tile))) return "no_road";
        int[] r = rect(tile, facing, dims[0], dims[1], RoadPlanner.TILE, shift);
        if (!insideClaim(inv, r[0] - BORDER, r[1] - BORDER, r[2] + BORDER, r[3] + BORDER)) return "outside";

        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        // the Governor's reservations do not count: they make room
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag p = plots.getCompound(i);
            if (!p.getBoolean("player") && p.getInt("state") == RESERVED) occupancy.boxes.removeIf(b -> java.util.Arrays.equals(b, grow(rect(p), PLOT_SPACING)));
        }
        if (occupancy.blocked(r[0], r[1], r[2], r[3]) || occupancy.coversRoad(r[0], r[1], r[2], r[3])) return "taken";
        // the fisher and the harbour stand at the water: the half at the road on the land, the back half over the water
        int[] coastLand = null;
        if (isCoastal(stepKey)) {
            int[][] halves = coastSplit(r, facing);
            coastLand = halves[0];
            String coast = coastProblem(level, r, halves);
            if (coast != null) return coast;
        }
        else if (Terraform.read(level, r[0], r[1], r[2], r[3]) == null) return "steep";

        plots.removeIf(t -> t instanceof CompoundTag p && !p.getBoolean("player") && p.getInt("state") == RESERVED
                && (p.getString("step").equals(stepKey) || overlaps(rect(p), r)));
        // a place the player refused before: he wants it now
        ListTag refused = layout.getList("refused", Tag.TAG_INT_ARRAY);
        refused.removeIf(t -> t instanceof net.minecraft.nbt.IntArrayTag a && a.getAsIntArray().length == 4 && overlaps(a.getAsIntArray(), r));
        layout.put("refused", refused);
        CompoundTag plot = new CompoundTag();
        int id = layout.getInt("nextId") + 1;
        layout.putInt("nextId", id);
        plot.putInt("id", id);
        plot.putString("step", stepKey);
        plot.putString("tile", RoadPlanner.key(tile));
        if (RoadPlanner.shift(tile) != 0) plot.putInt("ts", RoadPlanner.shift(tile));
        if (shift != 0) plot.putInt("shift", shift);
        plot.putInt("facing", facing.get2DDataValue());
        setDims(plot, dims[0], dims[1]);
        plot.putInt("state", RESERVED);
        plot.putBoolean("player", true);
        if (coastLand != null) plot.putIntArray("land", coastLand);
        plots.add(plot);
        layout.put("plots", plots);
        md.put("layout", layout);
        md.putBoolean("replan", true);
        return null;
    }

    // ------------------------------------------------------------------ free plots of the player

    /** Water at most this many blocks behind a free fisher plot. */
    static final int COAST_REACH = 2;
    /** The half of a coast plot over the water: at least this share of it is water (the shore is not straight). */
    static final double COAST_WATER_SHARE = 0.6;
    /** A building stands mostly on land: less than this share of its whole footprint is water. */
    static final double MAX_WATER_SHARE = 0.5;

    /**
     * A coast plot in its two halves: the front half on the land (side of {@code facing}, with the door), the back
     * half over the water. The land gets the bigger half of an odd depth.
     * @return {land, water}, each minX, minZ, maxX, maxZ
     */
    static int[][] coastSplit(int[] r, Direction facing) {
        boolean alongX = facing.getAxis() == Direction.Axis.X;
        int depth = alongX ? r[2] - r[0] + 1 : r[3] - r[1] + 1;
        int landDepth = depth - depth / 2;
        int[] land = r.clone();
        int[] water = r.clone();
        if (facing.getStepX() > 0) {
            land[0] = r[2] - landDepth + 1;
            water[2] = land[0] - 1;
        } else if (facing.getStepX() < 0) {
            land[2] = r[0] + landDepth - 1;
            water[0] = land[2] + 1;
        } else if (facing.getStepZ() > 0) {
            land[1] = r[3] - landDepth + 1;
            water[3] = land[1] - 1;
        } else {
            land[3] = r[1] + landDepth - 1;
            water[1] = land[3] + 1;
        }
        return new int[][]{land, water};
    }

    /** Water surface of the water half at most this far below the floor of the building (no hut on a cliff). */
    static final int COAST_MAX_DROP = 3;
    /** Places tested at most when the Governor looks for a coast plot. */
    private static final int MAX_COAST_CHECKS = 3000;
    private static final int COAST_GRID = 2;

    /**
     * Why a coast plot does not fit, null if it does: the land half buildable, the water half over big water (a
     * river, a lake, the sea, not a puddle) and not far below the land, the building not mostly on the water.
     */
    @Nullable
    static String coastProblem(ServerLevel level, int[] r, int[][] halves) {
        int[] land = halves[0];
        int[] water = halves[1];
        if (waterShare(level, water) < COAST_WATER_SHARE) return "no_water";
        if (waterShare(level, r) >= MAX_WATER_SHARE) return "too_much_water";
        SiteFinder.WaterBodies bodies = new SiteFinder.WaterBodies(level);
        boolean big = false;
        int waterY = Integer.MIN_VALUE;
        for (int x = water[0]; x <= water[2]; x++) {
            for (int z = water[1]; z <= water[3]; z++) {
                if (!bodies.isWater(x, z)) continue;
                waterY = Math.max(waterY, bodies.surfaceY(x, z));
                if (!big && bodies.isBig(x, z)) big = true;
            }
        }
        if (!big) return "no_water";
        Terraform.Ground ground = Terraform.read(level, land[0], land[1], land[2], land[3]);
        if (ground == null) return "steep";
        if (ground.targetY() - waterY > COAST_MAX_DROP || waterY > ground.targetY()) return "steep";
        return null;
    }

    /**
     * A free plot of the Governor at the shore for the fisher or the harbour: the door on the land, the back half
     * over the water, the nearest to the center first. Null if the claim has no such shore.
     */
    @Nullable
    private static CompoundTag findCoastPlot(ServerLevel level, ClaimInventory inv, Occupancy occupancy, BlockPos center, String stepKey,
                                             int width, int depth) {
        List<long[]> places = new ArrayList<>();
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            if (!level.hasChunk(chunk.x, chunk.z)) continue;
            for (int dx = 0; dx < 16; dx += COAST_GRID) {
                for (int dz = 0; dz < 16; dz += COAST_GRID) {
                    int x = chunk.getMinBlockX() + dx;
                    int z = chunk.getMinBlockZ() + dz;
                    long dist = (long) (x - center.getX()) * (x - center.getX()) + (long) (z - center.getZ()) * (z - center.getZ());
                    places.add(new long[]{dist, x, z});
                }
            }
        }
        places.sort(Comparator.comparingLong(p -> p[0]));
        int checks = 0;
        for (long[] place : places) {
            for (Direction facing : Direction.Plane.HORIZONTAL) {
                int[] r = freeRect((int) place[1], (int) place[2], facing, width, depth);
                if (!insideClaim(inv, r[0] - BORDER, r[1] - BORDER, r[2] + BORDER, r[3] + BORDER)) continue;
                if (occupancy.blocked(r[0] - PLOT_SPACING, r[1] - PLOT_SPACING, r[2] + PLOT_SPACING, r[3] + PLOT_SPACING)
                        || occupancy.coversRoad(r[0], r[1], r[2], r[3]) || occupancy.refused(r)) continue;
                if (++checks > MAX_COAST_CHECKS) return null;
                int[][] halves = coastSplit(r, facing);
                // cheap first: the back half must be water
                if (waterShare(level, halves[1]) < COAST_WATER_SHARE) continue;
                if (overlapsArea(inv, r)) continue;
                if (coastProblem(level, r, halves) != null) continue;

                CompoundTag plot = new CompoundTag();
                plot.putString("step", stepKey);
                plot.putIntArray("box", r);
                plot.putInt("facing", facing.get2DDataValue());
                setDims(plot, width, depth);
                plot.putInt("state", RESERVED);
                plot.putBoolean("free", true);
                plot.putIntArray("land", halves[0]);
                return plot;
            }
        }
        return null;
    }

    /** Free places tested at most per search ({@link #findFreePlot}). */
    private static final int MAX_FREE_CHECKS = 500;

    /**
     * A free plot anywhere in the claim, when there is none beside the roads: on rings around the center (from the
     * inner edge of the zone of the building outwards, the zone's outer edge does not count here), not on water,
     * roads, plots, work areas or buildings, not too steep. The door faces the center.
     */
    @Nullable
    private static CompoundTag findFreePlot(ServerLevel level, ClaimInventory inv, Occupancy occupancy, BlockPos center,
                                            String stepKey, int width, int depth) {
        Zone zone = zoneOf(stepKey);
        int checks = 0;
        int reach = 0;
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            reach = Math.max(reach, (int) Math.hypot(chunk.getMiddleBlockX() - center.getX(), chunk.getMiddleBlockZ() - center.getZ()) + 16);
        }
        for (int radius = Math.max(4, zone.min); radius <= reach; radius += 4) {
            int steps = Math.max(8, (int) (2 * Math.PI * radius / 5));
            for (int i = 0; i < steps; i++) {
                double a = 2 * Math.PI * i / steps;
                int x = center.getX() + (int) Math.round(radius * Math.cos(a));
                int z = center.getZ() + (int) Math.round(radius * Math.sin(a));
                if (!inv.containsChunk(x >> 4, z >> 4) || !level.hasChunk(x >> 4, z >> 4)) continue;
                int dx = center.getX() - x, dz = center.getZ() - z;
                Direction towards = Math.abs(dx) >= Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST) : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
                for (Direction facing : new Direction[]{towards, towards.getClockWise(), towards.getCounterClockWise()}) {
                    boolean alongX = facing.getAxis() == Direction.Axis.X;
                    int sx = alongX ? depth : width;
                    int sz = alongX ? width : depth;
                    int[] r = freeRect(x - sx / 2, z - sz / 2, facing, width, depth);
                    if (!insideClaim(inv, r[0] - BORDER, r[1] - BORDER, r[2] + BORDER, r[3] + BORDER)) continue;
                    if (occupancy.blocked(r[0] - PLOT_SPACING, r[1] - PLOT_SPACING, r[2] + PLOT_SPACING, r[3] + PLOT_SPACING)
                            || occupancy.coversRoad(r[0], r[1], r[2], r[3]) || occupancy.refused(r)) continue;
                    if (overlapsArea(inv, r)) continue;
                    if (++checks > MAX_FREE_CHECKS) return null;
                    Terraform.Ground ground = Terraform.readAwayFromWater(level, r[0], r[1], r[2], r[3], null);
                    if (ground == null || ground.range() > Terraform.BUILDING_TOLERANCE + MAX_SHAPING) continue;

                    CompoundTag plot = new CompoundTag();
                    plot.putString("step", stepKey);
                    plot.putIntArray("box", r);
                    plot.putInt("facing", facing.get2DDataValue());
                    setDims(plot, width, depth);
                    plot.putInt("state", RESERVED);
                    plot.putBoolean("free", true);
                    return plot;
                }
            }
        }
        return null;
    }

    /** Mine plots tested at most per search. */
    private static final int MAX_MINE_CHECKS = 600;

    /**
     * A free plot for the mine building: over a deposit of {@link GovernorDeposits} (the biggest first, the plot
     * around its middle), else on natural land of the claim far from the middle of the village (a quarry). Never on
     * or right beside water, not on plots, roads or work areas; the door faces the village.
     */
    @Nullable
    private static CompoundTag findMinePlot(ServerLevel level, CompoundTag md, ClaimInventory inv, Occupancy occupancy, BlockPos center,
                                            String stepKey, int width, int depth) {
        int[] checks = {0};
        for (int[] deposit : GovernorDeposits.openDeposits(md)) {
            CompoundTag plot = minePlotAround(level, inv, occupancy, center, stepKey, width, depth, deposit[0], deposit[1], 3, false, checks);
            if (plot != null) {
                GovernorDeposits.setDepositState(md, deposit[2], GovernorDeposits.STATE_TAKEN);
                plot.putInt("deposit", deposit[2]);
                GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.deposit_mine",
                        "A deposit of %s at %s, %s: a mine goes down", GovernorDeposits.depositName(md, deposit[2]), deposit[0], deposit[1]));
                return plot;
            }
            GovernorDeposits.setDepositState(md, deposit[2], GovernorDeposits.STATE_SKIPPED);
        }
        // no deposit: a quarry, far from the village first
        List<ChunkPos> chunks = new ArrayList<>(inv.claim.getClaimedChunks());
        chunks.sort(Comparator.comparingDouble((ChunkPos c) -> -(Math.pow(c.getMiddleBlockX() - center.getX(), 2)
                + Math.pow(c.getMiddleBlockZ() - center.getZ(), 2))));
        for (ChunkPos chunk : chunks) {
            if (!level.hasChunk(chunk.x, chunk.z)) continue;
            CompoundTag plot = minePlotAround(level, inv, occupancy, center, stepKey, width, depth, chunk.getMiddleBlockX(), chunk.getMiddleBlockZ(),
                    0, true, checks);
            if (plot != null) return plot;
            if (checks[0] > MAX_MINE_CHECKS) return null;
        }
        return null;
    }

    /** A free mine plot with its middle near (x, z) (up to {@code reach} blocks off), or null. */
    @Nullable
    private static CompoundTag minePlotAround(ServerLevel level, ClaimInventory inv, Occupancy occupancy, BlockPos center, String stepKey,
                                              int width, int depth, int x, int z, int reach, boolean natural, int[] checks) {
        // the door towards the village first
        int dx = center.getX() - x, dz = center.getZ() - z;
        Direction towards = Math.abs(dx) >= Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST) : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
        List<Direction> facings = new ArrayList<>(List.of(towards, towards.getClockWise(), towards.getCounterClockWise(), towards.getOpposite()));
        SiteFinder.WaterBodies water = new SiteFinder.WaterBodies(level);
        for (Direction facing : facings) {
            boolean alongX = facing.getAxis() == Direction.Axis.X;
            int sx = alongX ? depth : width;
            int sz = alongX ? width : depth;
            for (int ox = -reach; ox <= reach; ox++) {
                for (int oz = -reach; oz <= reach; oz++) {
                    int[] r = freeRect(x - sx / 2 + ox, z - sz / 2 + oz, facing, width, depth);
                    if (!insideClaim(inv, r[0] - BORDER, r[1] - BORDER, r[2] + BORDER, r[3] + BORDER)) continue;
                    if (occupancy.blocked(r[0] - PLOT_SPACING, r[1] - PLOT_SPACING, r[2] + PLOT_SPACING, r[3] + PLOT_SPACING)
                            || occupancy.coversRoad(r[0], r[1], r[2], r[3]) || occupancy.refused(r)) continue;
                    if (++checks[0] > MAX_MINE_CHECKS) return null;
                    if (overlapsArea(inv, r)) continue;
                    boolean wet = false;
                    for (int wx = r[0] - 1; wx <= r[2] + 1 && !wet; wx++) {
                        for (int wz = r[1] - 1; wz <= r[3] + 1 && !wet; wz++) {
                            if (water.isWater(wx, wz)) wet = true;
                        }
                    }
                    if (wet) continue;
                    if (natural && !GovernorDeposits.naturalGround(level, r)) continue;
                    if (Terraform.read(level, r[0], r[1], r[2], r[3]) == null) continue;

                    CompoundTag plot = new CompoundTag();
                    plot.putString("step", stepKey);
                    plot.putIntArray("box", r);
                    plot.putInt("facing", facing.get2DDataValue());
                    setDims(plot, width, depth);
                    plot.putInt("state", RESERVED);
                    plot.putBoolean("free", true);
                    return plot;
                }
            }
        }
        return null;
    }

    /** A work area of the claim (a field, a building) lies on the box. */
    private static boolean overlapsArea(ClaimInventory inv, int[] r) {
        AABB box = new AABB(r[0], -64, r[1], r[2] + 1, 400, r[3] + 1);
        for (AbstractWorkAreaEntity area : inv.areas) {
            if (area.getBlockBox().intersects(box)) return true;
        }
        return false;
    }

    /**
     * Heights in a template of the fisher or the harbour, scanned standing in the water.
     * @param water layer of the template with the topmost water (its water surface)
     * @param land  layer of the top of the ground on the land side of the template
     */
    public record CoastLevels(int water, int land) {
    }

    /**
     * Where the water and the land are in a template: null if it has no water (then it is placed like a building
     * on the land). The land is the top of the natural ground on the columns without water (rising from the lowest
     * layer); a template without such columns counts as a shore one block above the water.
     */
    @Nullable
    static CoastLevels coastLevels(CompoundTag nbt) {
        ListTag blocks = nbt.getList("blocks", Tag.TAG_COMPOUND);
        int water = -1;
        Map<Long, Map<Integer, BlockState>> columns = new HashMap<>();
        Set<Long> wet = new HashSet<>();
        for (int i = 0; i < blocks.size(); i++) {
            CompoundTag b = blocks.getCompound(i);
            BlockState state = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), b.getCompound("state"));
            int x = b.getInt("x");
            int y = b.getInt("y");
            int z = b.getInt("z");
            long column = ((long) x << 32) | (z & 0xffffffffL);
            columns.computeIfAbsent(column, k -> new HashMap<>()).put(y, state);
            // the water itself and what grows in it (seagrass, kelp), not a waterlogged part of the building
            boolean isWater = state.getFluidState().is(FluidTags.WATER)
                    && (state.getBlock() instanceof LiquidBlock || !state.hasProperty(BlockStateProperties.WATERLOGGED));
            if (isWater) {
                water = Math.max(water, y);
                wet.add(column);
            }
        }
        if (water < 0) return null;
        List<Integer> tops = new ArrayList<>();
        for (Map.Entry<Long, Map<Integer, BlockState>> column : columns.entrySet()) {
            if (wet.contains(column.getKey())) continue;
            Map<Integer, BlockState> layers = column.getValue();
            int y = 0;
            while (layers.containsKey(y) && SiteFinder.isNaturalGround(layers.get(y))) y++;
            if (y > 0) tops.add(y - 1);
        }
        if (tops.isEmpty()) return new CoastLevels(water, water + 1);
        Collections.sort(tops);
        return new CoastLevels(water, tops.get(tops.size() / 2));
    }

    /** Height of the water surface over the water half of a coast plot, MIN_VALUE if there is no water. */
    static int coastWaterY(ServerLevel level, int[] waterHalf) {
        SiteFinder.WaterBodies bodies = new SiteFinder.WaterBodies(level);
        int waterY = Integer.MIN_VALUE;
        for (int x = waterHalf[0]; x <= waterHalf[2]; x++) {
            for (int z = waterHalf[1]; z <= waterHalf[3]; z++) {
                if (bodies.isWater(x, z)) waterY = Math.max(waterY, bodies.surfaceY(x, z));
            }
        }
        return waterY;
    }

    /** Share of the columns of the box with water at the surface. */
    private static double waterShare(ServerLevel level, int[] box) {
        int water = 0;
        int all = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = box[0]; x <= box[2]; x++) {
            for (int z = box[1]; z <= box[3]; z++) {
                all++;
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                int y = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                if (level.getFluidState(pos.set(x, y, z)).is(net.minecraft.tags.FluidTags.WATER)) water++;
            }
        }
        return all == 0 ? 0 : (double) water / all;
    }

    /** Placed at the coast without a road: the fisher of the workers and the workplace of the fisherman villager. */
    static boolean isCoastal(String stepKey) {
        return stepKey.equals(ProductionStep.FISHER.getKey())
                || stepKey.equals(TemplateSlot.of(BuildingType.VILLAGER_WORK, "minecraft:fisherman"));
    }

    /**
     * A plot without a road (the fisher at the coast): "x,z" its north west corner, facing the side of its front
     * (the door, away from the water); the building goes from there to the back, where the water is.
     * @return the reason it is not possible, null if it was planned
     */
    @Nullable
    private static String placeFreePlot(GovernorContext ctx, CompoundTag md, String stepKey, String corner, String facingText) {
        if (ctx.getOwner() == null) return "invalid";
        long[] xz;
        Direction facing;
        try {
            xz = RoadPlanner.parse(corner);
            int value = Integer.parseInt(facingText);
            if (value < 0 || value > 3) return "invalid";
            facing = Direction.from2DDataValue(value);
        } catch (RuntimeException e) {
            return "invalid";
        }
        int[] dims = playerPlotDims(ctx, md, stepKey);
        if (dims == null) return "no_template";
        int[] r = freeRect((int) xz[0], (int) xz[1], facing, dims[0], dims[1]);

        ServerLevel level = ctx.getLevel();
        ClaimInventory inv = ClaimInventory.collect(level, ctx.getClaim(), ctx.getOwner());
        if (!insideClaim(inv, r[0] - BORDER, r[1] - BORDER, r[2] + BORDER, r[3] + BORDER)) return "outside";
        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        Occupancy occupancy = new Occupancy(md, inv);
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag p = plots.getCompound(i);
            if (!p.getBoolean("player") && p.getInt("state") == RESERVED) occupancy.boxes.removeIf(b -> java.util.Arrays.equals(b, grow(rect(p), PLOT_SPACING)));
        }
        if (occupancy.blocked(r[0], r[1], r[2], r[3]) || occupancy.coversRoad(r[0], r[1], r[2], r[3])) return "taken";
        // half on the land (shaped like a plot), half over the water (the template stands on piles there)
        int[][] halves = coastSplit(r, facing);
        int[] land = halves[0];
        String coast = coastProblem(level, r, halves);
        if (coast != null) return coast;

        plots.removeIf(t -> t instanceof CompoundTag p && !p.getBoolean("player") && p.getInt("state") == RESERVED
                && (p.getString("step").equals(stepKey) || overlaps(rect(p), r)));
        ListTag refused = layout.getList("refused", Tag.TAG_INT_ARRAY);
        refused.removeIf(t -> t instanceof net.minecraft.nbt.IntArrayTag a && a.getAsIntArray().length == 4 && overlaps(a.getAsIntArray(), r));
        layout.put("refused", refused);
        CompoundTag plot = new CompoundTag();
        int id = layout.getInt("nextId") + 1;
        layout.putInt("nextId", id);
        plot.putInt("id", id);
        plot.putString("step", stepKey);
        plot.putIntArray("box", r);
        plot.putInt("facing", facing.get2DDataValue());
        setDims(plot, dims[0], dims[1]);
        plot.putInt("state", RESERVED);
        plot.putBoolean("player", true);
        plot.putBoolean("free", true);
        plot.putIntArray("land", land);
        plots.add(plot);
        layout.put("plots", plots);
        md.put("layout", layout);
        md.putBoolean("replan", true);
        return null;
    }

    /**
     * A free plot from its north west corner: {@code width} across its facing, {@code depth} along it.
     */
    static int[] freeRect(int x0, int z0, Direction facing, int width, int depth) {
        boolean alongX = facing.getAxis() == Direction.Axis.X;
        int sx = alongX ? depth : width;
        int sz = alongX ? width : depth;
        return new int[]{x0, z0, x0 + sx - 1, z0 + sz - 1};
    }

    /**
     * Where the build area of a free plot stands: like {@link #buildingOrigin}, its front row on the side of
     * {@code facing}, at the end to the right of the facing (the build area grows to its own right from there).
     */
    static BlockPos freeOrigin(int[] r, Direction facing, int groundY) {
        Direction right = facing.getClockWise();
        int x = facing.getStepX() > 0 ? r[2] : facing.getStepX() < 0 ? r[0] : right.getStepX() > 0 ? r[2] : r[0];
        int z = facing.getStepZ() > 0 ? r[3] : facing.getStepZ() < 0 ? r[1] : right.getStepZ() > 0 ? r[3] : r[1];
        return new BlockPos(x, groundY, z);
    }

    // ------------------------------------------------------------------ work areas of the player

    /** Side of a work area the player places himself (field, forest), 0 for buildings. */
    static int areaSize(String stepKey) {
        if (stepKey.equals(ProductionStep.FARM.getKey())) return GovernorFields.FIELD_WIDTH;
        if (stepKey.equals(ProductionStep.LUMBER.getKey())) return GovernorFields.LUMBER_WIDTH;
        return 0;
    }

    /**
     * The player marks where a field or a forest area goes ("x,z": its north west corner); it needs no road. The
     * Governor marks the area there when he needs one, before he looks for a place himself.
     * @return the reason it is not possible, null if it was planned
     */
    @Nullable
    private static String placePlayerArea(GovernorContext ctx, CompoundTag md, String stepKey, String corner) {
        if (ctx.getOwner() == null) return "invalid";
        long[] xz;
        try {
            xz = RoadPlanner.parse(corner);
        } catch (RuntimeException e) {
            return "invalid";
        }
        int size = areaSize(stepKey);
        int[] r = {(int) xz[0], (int) xz[1], (int) xz[0] + size - 1, (int) xz[1] + size - 1};
        ServerLevel level = ctx.getLevel();
        ClaimInventory inv = ClaimInventory.collect(level, ctx.getClaim(), ctx.getOwner());
        if (!insideClaim(inv, r[0] - BORDER, r[1] - BORDER, r[2] + BORDER, r[3] + BORDER)) return "outside";

        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        Occupancy occupancy = new Occupancy(md, inv);
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag p = plots.getCompound(i);
            if (!p.getBoolean("player") && p.getInt("state") == RESERVED) occupancy.boxes.removeIf(b -> java.util.Arrays.equals(b, grow(rect(p), PLOT_SPACING)));
        }
        if (occupancy.blocked(r[0], r[1], r[2], r[3]) || occupancy.coversRoad(r[0], r[1], r[2], r[3])) return "taken";
        if (!GovernorFields.fitsArea(inv, stepKey, r[0], r[1], null)) return stepKey.equals(ProductionStep.FARM.getKey()) ? "field" : "forest";

        plots.removeIf(t -> t instanceof CompoundTag p && !p.getBoolean("player") && p.getInt("state") == RESERVED && overlaps(rect(p), r));
        ListTag refused = layout.getList("refused", Tag.TAG_INT_ARRAY);
        refused.removeIf(t -> t instanceof net.minecraft.nbt.IntArrayTag a && a.getAsIntArray().length == 4 && overlaps(a.getAsIntArray(), r));
        layout.put("refused", refused);
        CompoundTag plot = new CompoundTag();
        int id = layout.getInt("nextId") + 1;
        layout.putInt("nextId", id);
        plot.putInt("id", id);
        plot.putString("step", stepKey);
        plot.putIntArray("box", r);
        plot.putInt("size", size);
        plot.putInt("state", RESERVED);
        plot.putBoolean("player", true);
        plot.putBoolean("area", true);
        plots.add(plot);
        layout.put("plots", plots);
        md.put("layout", layout);
        md.putBoolean("replan", true);
        return null;
    }

    /** The planned work areas of the player for the step, oldest first. */
    static List<CompoundTag> playerAreas(CompoundTag md, String stepKey) {
        List<CompoundTag> list = new ArrayList<>();
        ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag p = plots.getCompound(i);
            if (p.getBoolean("area") && p.getString("step").equals(stepKey) && p.getInt("state") == RESERVED) list.add(p);
        }
        return list;
    }

    /** The work area stands now: the area entity holds the place, the plan entry goes. */
    static void areaPlaced(CompoundTag md, int plotId) {
        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        remove(plots, plotId);
        layout.put("plots", plots);
        md.put("layout", layout);
    }

    /** A fisher plot of the player: water at most this many blocks from it. */
    static final int FISHER_WATER_REACH = 4;

    static int[] grow(int[] r, int by) {
        return new int[]{r[0] - by, r[1] - by, r[2] + by, r[3] + by};
    }

    /**
     * Removes a planned plot, while nothing is built or shaped on it: one the player placed, or one of the Governor.
     * The Governor plans no plot of his own on that place again (the player can place one there himself).
     */
    static boolean removePlannedPlot(CompoundTag md, String arg) {
        int id;
        try {
            id = Integer.parseInt(arg);
        } catch (RuntimeException e) {
            return false;
        }
        CompoundTag plot = find(md, id);
        if (plot == null || plot.getInt("state") != RESERVED) return false;
        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        if (!plot.getBoolean("player")) {
            ListTag refused = layout.getList("refused", Tag.TAG_INT_ARRAY);
            refused.add(new net.minecraft.nbt.IntArrayTag(rect(plot)));
            layout.put("refused", refused);
        }
        remove(plots, id);
        layout.put("plots", plots);
        md.put("layout", layout);
        md.putBoolean("replan", true);
        return true;
    }

    /**
     * The building of the plot was taken away by order of the player ({@link GovernorDemolish}): the plot is gone,
     * whatever its state. The Governor plans no plot of his own on that place again.
     */
    static void removePlot(CompoundTag md, int plotId) {
        CompoundTag plot = find(md, plotId);
        if (plot == null) return;
        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        if (!plot.getBoolean("player")) {
            ListTag refused = layout.getList("refused", Tag.TAG_INT_ARRAY);
            refused.add(new net.minecraft.nbt.IntArrayTag(rect(plot)));
            layout.put("refused", refused);
        }
        remove(plots, plotId);
        layout.put("plots", plots);
        md.put("layout", layout);
        md.putBoolean("replan", true);
    }

    private static boolean overlaps(int[] a, int[] b) {
        return a[0] <= b[2] && a[2] >= b[0] && a[1] <= b[3] && a[3] >= b[1];
    }

    @Nullable
    private static CompoundTag find(CompoundTag md, int plotId) {
        ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plots.size(); i++) if (plots.getCompound(i).getInt("id") == plotId) return plots.getCompound(i);
        return null;
    }

    private static void save(CompoundTag md, CompoundTag plot) {
        CompoundTag layout = md.getCompound("layout");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plots.size(); i++) {
            if (plots.getCompound(i).getInt("id") == plot.getInt("id")) plots.set(i, plot);
        }
        layout.put("plots", plots);
        md.put("layout", layout);
    }

    private static void remove(ListTag plots, int plotId) {
        plots.removeIf(t -> t instanceof CompoundTag p && p.getInt("id") == plotId);
    }
}
