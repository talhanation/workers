package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.entities.workarea.StorageArea;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * The roads of the claim, made of the 2x2 road template on a 2 block grid (an old 3x3 template is cut to 2x2).
 * The network is:
 * <ul>
 *     <li>what was there: built Governor tiles, the player's paving (kept as it is) and dirt paths like the
 *     streets of a village (upgraded with the road template), see {@link ClaimScan};</li>
 *     <li>the branches of the {@link VillageLayout} to the plots of new buildings;</li>
 *     <li>a way from every work area to the nearest road, found with A* (it follows the land and goes around
 *     what is built), the areas nearest to the center first, so the roads grow like branches.</li>
 * </ul>
 * Up to 7 tiles in a row with the same height are one build order, the tiles nearest to the center first. Every
 * tile lies at its own ground (see {@link #buildY}), so the road follows the land in steps of one block.
 * The tiles are planned again only when the work areas changed, a build finished or at the daily meeting.
 */
public final class RoadPlanner {

    /** Blocks of a road tile: the roads are this wide. */
    static final int TILE = 2;
    /** The grid of claims planned before: their tiles are moved to the new grid ({@link #migrateGrid}). */
    private static final int OLD_TILE = 3;
    private static final int MAX_TILES = 900;
    private static final int MAX_SEGMENT = 7;
    /** Tiles of the way from a work area to the roads at most. */
    private static final int MAX_CONNECT = 60;
    /** Tiles the player draws at once at most. */
    private static final int MAX_DRAWN = 256;
    /** Blocks a column of a tile may lie above the tile at most: the foundation cuts them, the tile stays 2x2. */
    private static final int MAX_TILE_CUT = 3;
    /** Blocks a column of a tile may lie below the tile at most: the foundation fills them. */
    private static final int MAX_TILE_FILL = 2;

    static final int PLANNED = 0;
    static final int BUILDING = 1;
    static final int BUILT = 2;
    static final int SKIPPED = 3;

    private RoadPlanner() {
    }

    /**
     * Status of the roads for the build list. Starts one more segment if {@code mayStart}, also while others are built;
     * "started" tells if it did. The Governor asks again while there is room for build areas.
     * @param replan the work areas changed (or the daily meeting): the tiles are planned again
     */
    public static CompoundTag next(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds,
                                   @Nullable String startReason, boolean mayStart, boolean replan, Map<Item, Integer> needs) {
        CompoundTag status = new CompoundTag();
        status.putString("type", "road_net");

        migrateGrid(md);
        TemplateInfo template = GovernorProduction.chooseTemplate(inv.level, ctx, md, inv, BuildingType.ROAD, false);
        if (template == null) return state(status, GovernorProduction.STATE_IMPOSSIBLE, GovernorProduction.noTemplateReason(md, BuildingType.ROAD.getKey()), "");
        BlockPos center = VillageLayout.center(ctx, inv);
        // a tile that could not be built after all (built over, too steep): planned again, the way goes around it
        boolean dirty = md.getBoolean(ROADS_DIRTY);
        md.remove(ROADS_DIRTY);
        CompoundTag roads = replan || dirty || !md.contains("roads") ? plan(inv, md, center, builds) : md.getCompound("roads");
        int built = 0;
        int open = 0;
        for (String key : roads.getAllKeys()) {
            int s = roads.getInt(key);
            if (s == BUILT) built++;
            else if (s == PLANNED || s == BUILDING) open++;
        }
        String progress = built + "/" + (built + open);
        if (open == 0) return state(status, GovernorProduction.STATE_DONE, built == 0 ? "not_needed" : "done", "");
        boolean building = false;
        for (String key : roads.getAllKeys()) {
            if (roads.getInt(key) == BUILDING) building = true;
        }
        if (startReason != null || !mayStart) {
            if (building) return state(status, GovernorProduction.STATE_BUILDING, "road_building", progress);
            if (startReason != null) return state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
            return state(status, GovernorProduction.STATE_WAITING, "road_later", progress);
        }

        CompoundTag tile = GovernorProduction.loadTemplate(template);
        if (tile == null) return blocked(status, building, progress, "no_template", "");

        List<long[]> planned = new ArrayList<>();
        for (String key : roads.getAllKeys()) {
            if (roads.getInt(key) == PLANNED) planned.add(withShift(md, parse(key)));
        }
        // the tile nearest to the center first, so the roads grow outwards
        planned.sort(Comparator.comparingDouble(t -> sqr(middle(t[0]) - center.getX()) + sqr(middle(t[1]) - center.getZ())));

        Blockers blockers = new Blockers(md, inv, builds);
        for (long[] first : planned) {
            // something was built there since the planning (a house, the wall, a field): no road on it or through it
            Integer firstY = blockers.blocks(first) ? null : buildY(inv.level, roads, md, first, blockers.paved(first));
            if (firstY == null) {
                roads.putInt(key(first), SKIPPED);
                md.putBoolean(ROADS_DIRTY, true);
                continue;
            }
            // extend along x or z with planned tiles of the same height: a segment is built flat
            List<long[]> segment = new ArrayList<>();
            Direction facing = Direction.EAST;
            for (Direction dir : new Direction[]{Direction.EAST, Direction.WEST, Direction.SOUTH, Direction.NORTH}) {
                List<long[]> run = new ArrayList<>();
                run.add(first);
                for (int i = 1; i < MAX_SEGMENT; i++) {
                    long[] t = withShift(md, new long[]{first[0] + (long) dir.getStepX() * i, first[1] + (long) dir.getStepZ() * i});
                    if (roads.getInt(key(t)) != PLANNED || !roads.contains(key(t))) break;
                    // one segment lies on one line: a tile shifted otherwise starts its own
                    if (shift(t) != shift(first)) break;
                    if (blockers.blocks(t)) break;
                    Integer y = buildY(inv.level, roads, md, t, blockers.paved(t));
                    if (y == null || y.intValue() != firstY.intValue()) break;
                    run.add(t);
                }
                if (run.size() > segment.size()) {
                    segment = run;
                    facing = dir;
                }
            }

            CompoundTag nbt = repeat(tile, segment.size());
            int width = nbt.getInt("width");
            int depth = nbt.getInt("depth");
            int height = Math.max(1, nbt.getInt("height"));
            Direction right = facing.getClockWise();
            int minX = minX(first);
            int minZ = minZ(first);
            int x = start(minX, minX + TILE - 1, facing.getStepX(), right.getStepX());
            int z = start(minZ, minZ + TILE - 1, facing.getStepZ(), right.getStepZ());
            BlockPos origin = new BlockPos(x, firstY, z);

            Map<Item, Integer> missing = new LinkedHashMap<>();
            String[] cost = GovernorProduction.costProblem(ctx, inv.level, nbt, inv, missing);
            if (cost != null) {
                for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
                md.put("roads", roads);
                return blocked(status, building, progress, cost[0], cost[1]);
            }
            // the Governor marks out the site himself
            if (!GovernorWalk.ready(ctx, origin)) {
                md.put("roads", roads);
                return blocked(status, building, progress, GovernorWalk.WALKING, "");
            }
            BuildArea area = GovernorProduction.createArea(inv.level, ctx, inv, width, height, depth, nbt, false, true);
            GovernorProduction.startBuild(inv.level, area, origin, facing);
            String[] unpaid = GovernorProduction.payStarted(ctx, area);
            if (unpaid != null) {
                md.put("roads", roads);
                return blocked(status, building, progress, unpaid[0], unpaid[1]);
            }

            ListTag tiles = new ListTag();
            for (long[] t : segment) {
                roads.putInt(key(t), BUILDING);
                tiles.add(StringTag.valueOf(key(t)));
            }
            md.put("roads", roads);
            CompoundTag build = new CompoundTag();
            build.putString("type", "road");
            build.put("tiles", tiles);
            build.putLong("day", ctx.getDay());
            builds.put(area.getUUID().toString(), build);
            status.putBoolean("started", true);
            return state(status, GovernorProduction.STATE_BUILDING, "road_building", progress);
        }
        md.put("roads", roads);
        return blocked(status, building, progress, "no_site", "");
    }

    /** No further segment: still "building" while other segments are built, the needs are noted anyway. */
    private static CompoundTag blocked(CompoundTag status, boolean building, String progress, String reason, String arg) {
        if (building) return state(status, GovernorProduction.STATE_BUILDING, "road_building", progress);
        return state(status, GovernorProduction.STATE_BLOCKED, reason, arg);
    }

    /** Marks the tiles of a road build as built, or planned again if it was removed unfinished. */
    public static void onBuildEnded(CompoundTag md, CompoundTag build, boolean finished) {
        CompoundTag roads = md.getCompound("roads");
        ListTag tiles = build.getList("tiles", Tag.TAG_STRING);
        for (int i = 0; i < tiles.size(); i++) {
            String key = tiles.getString(i);
            if (roads.contains(key)) roads.putInt(key, finished ? BUILT : PLANNED);
        }
        md.put("roads", roads);
    }

    // ------------------------------------------------------------------ plan

    /**
     * The network: built tiles, the roads that were there, the branches of the layout, and the ways from the
     * work areas to it. Known tiles keep their state, planned tiles that are on no way any more are dropped.
     */
    private static CompoundTag plan(ClaimInventory inv, CompoundTag md, BlockPos center, CompoundTag builds) {
        CompoundTag old = md.getCompound("roads");
        CompoundTag roads = new CompoundTag();
        // where the player took a way away (or is taking it away) the Governor plans none, until he draws one there
        Set<String> noRoad = md.getCompound("noRoad").getAllKeys();
        Map<String, Integer> found = ClaimScan.roadTiles(md);
        Map<String, Integer> adopted = VillageLayout.adoptedRoads(md);
        // built and building tiles stay: they are real roads; except found paving the thinning left out (a wide road)
        for (String key : old.getAllKeys()) {
            int s = old.getInt(key);
            // (a drawn road off the grid stays: the scan sees it on two rows of tiles and may keep the other one)
            if (s == BUILT && found.containsKey(key) && !adopted.containsKey(key) && !md.getCompound(SHIFTS).contains(key)) continue;
            if ((s == BUILT || s == BUILDING) && inClaim(inv, parse(key))) roads.putInt(key, s);
        }
        // what was there before the Governor: paving stays as it is, dirt paths get the road template
        for (Map.Entry<String, Integer> entry : adopted.entrySet()) {
            String key = entry.getKey();
            if (roads.contains(key) || !inClaim(inv, parse(key))) continue;
            roads.putInt(key, entry.getValue() == ClaimScan.PAVED ? BUILT : keep(old, key));
        }
        // the branches of the layout to the plots
        for (String key : md.getCompound("layout").getCompound("net").getAllKeys()) {
            if (!roads.contains(key) && !noRoad.contains(key)) roads.putInt(key, keep(old, key));
        }
        // the ways the player drew: they stay until he takes them away
        for (String key : md.getCompound("playerRoads").getAllKeys()) {
            if (!roads.contains(key) && inClaim(inv, parse(key))) roads.putInt(key, keep(old, key));
        }
        // what can not be built is no road of the network: no plot goes beside it and the ways go around it
        Blockers blockers = new Blockers(md, inv, builds);
        CompoundTag playerRoads = md.getCompound("playerRoads");
        for (String key : new ArrayList<>(roads.getAllKeys())) {
            if (roads.getInt(key) != PLANNED || playerRoads.contains(key)) continue;
            long[] tile = withShift(md, parse(key));
            if (blockers.blocks(tile) || buildY(inv.level, roads, md, tile, blockers.paved(tile)) == null) roads.putInt(key, SKIPPED);
        }
        md.put("roads", roads);

        // every work area joins the network, the areas nearest to the center first
        VillageLayout.Occupancy occupancy = new VillageLayout.Occupancy(md, inv);
        VillageLayout.Tiles tiles = new VillageLayout.Tiles(inv, occupancy);
        List<AbstractWorkAreaEntity> sources = new ArrayList<>();
        for (AbstractWorkAreaEntity area : inv.areas) {
            if (!(area instanceof BuildArea) && !(area instanceof StorageArea)) sources.add(area);
        }
        sources.sort(Comparator.comparingDouble(area -> area.distanceToSqr(center.getX(), center.getY(), center.getZ())));

        for (AbstractWorkAreaEntity area : sources) {
            if (roads.size() >= MAX_TILES) break;
            List<long[]> around = around(tiles, area.getArea());
            if (around.isEmpty()) continue;
            boolean connected = false;
            for (long[] t : around) if (occupancy.network.contains(key(t))) connected = true;
            if (connected) continue;
            // no road yet: the way leads to the bell (the tiles around it)
            Set<String> goals = occupancy.network.isEmpty() ? VillageLayout.seeds(tiles, center) : occupancy.network;
            if (goals.isEmpty()) continue;
            List<long[]> way = VillageLayout.search(tiles, around, null, goals, MAX_CONNECT);
            if (way == null) continue;
            for (long[] tile : way) {
                String key = key(tile);
                if (roads.contains(key)) continue;
                roads.putInt(key, keep(old, key));
                occupancy.network.add(key);
            }
        }
        // a way to every gate of the wall (the gates do not need one: a gate is built without it)
        ListTag gateKeys = md.getList("gateKeys", Tag.TAG_STRING);
        for (int i = 0; i < gateKeys.size() && roads.size() < MAX_TILES; i++) {
            List<long[]> inside = insideGate(tiles, gateKeys.getString(i));
            if (inside.isEmpty()) continue;
            boolean connected = false;
            for (long[] t : inside) if (occupancy.network.contains(key(t))) connected = true;
            if (connected) continue;
            Set<String> goals = occupancy.network.isEmpty() ? VillageLayout.seeds(tiles, center) : occupancy.network;
            if (goals.isEmpty()) continue;
            List<long[]> way = VillageLayout.search(tiles, inside, null, goals, MAX_CONNECT);
            if (way == null) continue;
            for (long[] tile : way) {
                String key = key(tile);
                if (roads.contains(key)) continue;
                roads.putInt(key, keep(old, key));
                occupancy.network.add(key);
            }
        }
        connectParts(tiles, occupancy, roads, old, center);
        md.put("roads", roads);
        return roads;
    }

    /**
     * The network in one piece: a part cut off from the rest (a tile in between could not be built, a branch that
     * ends nowhere) gets a way to the part at the center. A planned part without any way to it is not built.
     */
    private static void connectParts(VillageLayout.Tiles tiles, VillageLayout.Occupancy occupancy, CompoundTag roads,
                                     CompoundTag old, BlockPos center) {
        List<Set<String>> parts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String key : roads.getAllKeys()) {
            if (roads.getInt(key) == SKIPPED || !seen.add(key)) continue;
            Set<String> part = new HashSet<>();
            ArrayDeque<String> open = new ArrayDeque<>();
            open.add(key);
            part.add(key);
            while (!open.isEmpty()) {
                long[] t = parse(open.poll());
                for (Direction dir : Direction.Plane.HORIZONTAL) {
                    String n = key(new long[]{t[0] + dir.getStepX(), t[1] + dir.getStepZ()});
                    if (!roads.contains(n) || roads.getInt(n) == SKIPPED || !seen.add(n)) continue;
                    part.add(n);
                    open.add(n);
                }
            }
            parts.add(part);
        }
        if (parts.size() < 2) return;
        // the main part: the one nearest to the center
        Set<String> main = null;
        double best = Double.MAX_VALUE;
        for (Set<String> part : parts) {
            for (String key : part) {
                long[] t = parse(key);
                double d = sqr(middle(t[0]) - center.getX()) + sqr(middle(t[1]) - center.getZ());
                if (d < best) {
                    best = d;
                    main = part;
                }
            }
        }
        parts.remove(main);
        parts.sort(Comparator.comparingInt((Set<String> p) -> -p.size()));
        for (Set<String> part : parts) {
            if (roads.size() >= MAX_TILES) break;
            List<long[]> sources = new ArrayList<>();
            for (String key : part) sources.add(parse(key));
            List<long[]> way = VillageLayout.search(tiles, sources, null, main, MAX_CONNECT);
            if (way != null) {
                for (long[] tile : way) {
                    String key = key(tile);
                    if (!roads.contains(key) || roads.getInt(key) == SKIPPED) roads.putInt(key, keep(old, key));
                    occupancy.network.add(key);
                    main.add(key);
                }
                main.addAll(part);
                continue;
            }
            // no way to the rest: a road that leads nowhere is not built (what is built already stays)
            for (String key : part) {
                if (roads.getInt(key) == PLANNED) {
                    roads.putInt(key, SKIPPED);
                    occupancy.network.remove(key);
                }
            }
        }
    }

    /** Blocks along the border kept free of roads: the wall pieces are 4 deep. */
    private static final int WALL_STRIP = 4;

    /** md: the roads are planned again with the next call, a tile could not be built. */
    private static final String ROADS_DIRTY = "roadsDirty";

    /**
     * What a road must not be built on: buildings found by the scan, walls, fields and village houses, work and
     * build areas (not the road's own), the plots of the layout and the wall strip along the border. Paving
     * (cobblestone, stone bricks...) counts as ground only where the scan found a road or the player drew one:
     * else it is the roof or the floor of a building.
     */
    static final class Blockers {
        private final List<int[]> boxes = new ArrayList<>();
        private final Set<String> paved = new HashSet<>();
        private final ClaimInventory inv;

        Blockers(CompoundTag md, ClaimInventory inv, CompoundTag builds) {
            this.inv = inv;
            boxes.addAll(ClaimScan.obstacles(md));
            for (AbstractWorkAreaEntity area : inv.areas) {
                CompoundTag build = builds.getCompound(area.getUUID().toString());
                if (build.getString("type").equals("road")) continue;
                boxes.add(area.getFootprint());
            }
            ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
            for (int i = 0; i < plots.size(); i++) boxes.add(VillageLayout.rect(plots.getCompound(i)));
            paved.addAll(ClaimScan.roadTiles(md).keySet());
            paved.addAll(VillageLayout.adoptedRoads(md).keySet());
            paved.addAll(md.getCompound("playerRoads").getAllKeys());
        }

        boolean blocks(long[] tile) {
            if (paved.contains(key(tile))) return false;
            int[] b = box(tile);
            // the strip of the wall along the border
            if (!VillageLayout.insideClaim(inv, b[0] - WALL_STRIP, b[1] - WALL_STRIP, b[2] + WALL_STRIP, b[3] + WALL_STRIP)) return true;
            for (int[] o : boxes) {
                if (b[0] <= o[2] && b[2] >= o[0] && b[1] <= o[3] && b[3] >= o[1]) return true;
            }
            return false;
        }

        boolean paved(long[] tile) {
            return paved.contains(key(tile));
        }
    }

    /** Passable tiles just inside a gate ("chunkLong:side"): where the way to it starts (behind the gate strip). */
    private static List<long[]> insideGate(VillageLayout.Tiles tiles, String gateKey) {
        Object[] gate = WallPlanner.parseGate(gateKey);
        List<long[]> list = new ArrayList<>();
        if (gate == null) return list;
        net.minecraft.world.level.ChunkPos chunk = (net.minecraft.world.level.ChunkPos) gate[0];
        net.minecraft.core.Direction side = (net.minecraft.core.Direction) gate[1];
        double[] mid = WallPlanner.sideMiddle(chunk, side);
        Set<String> seen = new HashSet<>();
        // a few blocks in from the edge (the gate strip and the border keep-out), across the middle of the gate
        for (int in = 4; in <= 9; in++) {
            for (int across = -2; across <= 2; across++) {
                net.minecraft.core.Direction along = side.getClockWise();
                int x = (int) Math.floor(mid[0] - side.getStepX() * in + along.getStepX() * across);
                int z = (int) Math.floor(mid[1] - side.getStepZ() * in + along.getStepZ() * across);
                long[] tile = tileOf(x, z);
                if (!seen.add(key(tile))) continue;
                if (tiles.height(tile[0], tile[1]) == VillageLayout.BLOCKED) continue;
                list.add(tile);
            }
            if (!list.isEmpty()) break;
        }
        return list;
    }

    /** The state a tile of the new plan keeps: a tile that was skipped is tried again, the land may have changed. */
    private static int keep(CompoundTag old, String key) {
        if (!old.contains(key)) return PLANNED;
        int s = old.getInt(key);
        return s == SKIPPED ? PLANNED : s;
    }

    /** Passable tiles right outside a work area, where its way to the roads starts. */
    private static List<long[]> around(VillageLayout.Tiles tiles, AABB box) {
        List<long[]> list = new ArrayList<>();
        long minX = Math.floorDiv((int) Math.floor(box.minX) - 2, TILE);
        long maxX = Math.floorDiv((int) Math.ceil(box.maxX) + 1, TILE);
        long minZ = Math.floorDiv((int) Math.floor(box.minZ) - 2, TILE);
        long maxZ = Math.floorDiv((int) Math.ceil(box.maxZ) + 1, TILE);
        for (long tx = minX; tx <= maxX; tx++) {
            for (long tz = minZ; tz <= maxZ; tz++) {
                if (tx != minX && tx != maxX && tz != minZ && tz != maxZ) continue;
                if (tiles.height(tx, tz) != VillageLayout.BLOCKED) list.add(new long[]{tx, tz});
            }
        }
        return list;
    }

    private static boolean inClaim(ClaimInventory inv, long[] tile) {
        int minX = minX(tile);
        int minZ = minZ(tile);
        return inv.containsChunk(minX >> 4, minZ >> 4) && inv.containsChunk((minX + TILE - 1) >> 4, (minZ + TILE - 1) >> 4);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Height a tile is built at: its ground, one lower where a neighbour of the road lies two or more below, so a
     * slope gets steps of one block instead of a step of two (the road cuts a little into the hill, it never floats).
     * Null if the tile can not be built, see {@link #ground}.
     */
    @Nullable
    private static Integer buildY(ServerLevel level, CompoundTag roads, CompoundTag md, long[] tile, boolean paved) {
        Integer y = ground(level, tile, paved);
        if (y == null) return null;
        int lowest = Integer.MAX_VALUE;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            long[] n = withShift(md, new long[]{tile[0] + dir.getStepX(), tile[1] + dir.getStepZ()});
            String key = key(n);
            if (!roads.contains(key) || roads.getInt(key) == SKIPPED) continue;
            Integer ny = ground(level, n);
            if (ny != null) lowest = Math.min(lowest, ny);
        }
        if (lowest == Integer.MAX_VALUE) return y;
        return Math.max(y - 1, Math.min(y, lowest + 1));
    }

    /**
     * Ground height of a tile, null if it is built over, water or not loaded. Old paths count as ground.
     * On uneven ground the lower middle: the foundation cuts the higher columns and fills the lower ones, so
     * every tile is a full flat 2x2 also on a slope, and lies in the land and not a block above it.
     */
    /** Height of the surface of a built road tile (the top block of the road), null if it can not be read. */
    @Nullable
    static Integer surfaceY(ServerLevel level, long[] tile) {
        return ground(level, tile);
    }

    @Nullable
    private static Integer ground(ServerLevel level, long[] tile) {
        return ground(level, tile, true);
    }

    /**
     * @param paved paving counts as ground (a road found or drawn there); else only natural ground does, a tile on
     *              cobblestone or stone bricks is on a building (its roof, its floor, the wall)
     */
    @Nullable
    static Integer ground(ServerLevel level, long[] tile, boolean paved) {
        int minX = minX(tile);
        int minZ = minZ(tile);
        List<Integer> heights = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        SiteFinder.WaterBodies water = new SiteFinder.WaterBodies(level);
        for (int dx = 0; dx < TILE; dx++) {
            for (int dz = 0; dz < TILE; dz++) {
                int x = minX + dx;
                int z = minZ + dz;
                if (!level.hasChunk(x >> 4, z >> 4)) return null;
                // a river or a lake: no road; a puddle is filled, the ground under it counts
                if (water.isBig(x, z)) return null;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                BlockState state = level.getBlockState(pos.set(x, y, z));
                while ((state.is(BlockTags.LOGS) || !state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) && y > level.getMinBuildHeight()) {
                    y--;
                    state = level.getBlockState(pos.set(x, y, z));
                }
                if (!SiteFinder.isNaturalGround(state) && !(ClaimScan.isPath(state) || paved && ClaimScan.isRoadSurface(state))) return null;
                if (!SiteFinder.isFreeAbove(level.getBlockState(pos.set(x, y + 1, z)))) return null;
                heights.add(y);
            }
        }
        Collections.sort(heights);
        int y = heights.get((heights.size() - 1) / 2);
        int cut = Math.min(MAX_TILE_CUT, Terraform.maxCut());
        int fill = Math.min(MAX_TILE_FILL, Terraform.maxFill());
        if (heights.get(heights.size() - 1) - y > cut || y - heights.get(0) > fill) return null;
        return y;
    }

    /** The tile repeated n times along its depth; a bigger template (the old 3x3) is cut to the tile size. */
    private static CompoundTag repeat(CompoundTag tile, int n) {
        CompoundTag out = new CompoundTag();
        int width = Math.min(TILE, tile.getInt("width"));
        int depth = Math.min(TILE, tile.getInt("depth"));
        out.putInt("width", width);
        out.putInt("height", tile.getInt("height"));
        out.putInt("depth", depth * n);
        out.putString("facing", tile.getString("facing"));
        ListTag blocks = new ListTag();
        for (int i = 0; i < n; i++) {
            for (Tag t : tile.getList("blocks", Tag.TAG_COMPOUND)) {
                CompoundTag block = ((CompoundTag) t).copy();
                if (block.getInt("x") >= width || block.getInt("z") >= depth) continue;
                block.putInt("z", block.getInt("z") + depth * i);
                blocks.add(block);
            }
        }
        out.put("blocks", blocks);
        return out;
    }

    private static int start(int min, int max, int facingStep, int rightStep) {
        if (facingStep > 0) return min;
        if (facingStep < 0) return max;
        return rightStep > 0 ? min : max;
    }

    /** The block in the middle of a tile along one axis (the lower one of the two middle blocks). */
    static int middle(long tile) {
        return (int) tile * TILE + (TILE - 1) / 2;
    }

    // ------------------------------------------------------------------ the player's ways

    /**
     * The player drew a way in the plan tab ("x,z;x,z;..." tiles). Tiles outside the claim (with the distance to
     * its border) or on something built are left out.
     * @return how many tiles were taken
     */
    static int addPlayerRoads(GovernorContext ctx, CompoundTag md, String arg) {
        if (arg == null || arg.isEmpty() || ctx.getOwner() == null) return 0;
        migrateGrid(md);
        ClaimInventory inv = ClaimInventory.collect(ctx.getLevel(), ctx.getClaim(), ctx.getOwner());
        VillageLayout.Occupancy occupancy = new VillageLayout.Occupancy(md, inv);
        VillageLayout.Tiles tiles = new VillageLayout.Tiles(inv, occupancy);
        CompoundTag drawn = md.getCompound("playerRoads");
        CompoundTag roads = md.getCompound("roads");
        int added = 0;
        String[] parts = arg.split(";");
        for (int i = 0; i < parts.length && i < MAX_DRAWN; i++) {
            long[] tile;
            int shift;
            try {
                String[] values = parts[i].split(",");
                tile = new long[]{Long.parseLong(values[0]), Long.parseLong(values[1])};
                shift = values.length > 2 ? Integer.parseInt(values[2]) & 3 : 0;
            } catch (RuntimeException e) {
                continue;
            }
            String key = key(tile);
            // a tile that stands (or is being built) keeps its blocks; else the drawn road decides where they lie
            boolean standing = roads.contains(key) && (roads.getInt(key) == BUILT || roads.getInt(key) == BUILDING);
            if (!standing) tile = shift == 0 ? tile : new long[]{tile[0], tile[1], shift};
            else tile = withShift(md, tile);
            if (!inClaim(inv, tile)) continue;
            if (!occupancy.network.contains(key) && tiles.height(tile[0], tile[1]) == VillageLayout.BLOCKED) continue;
            drawn.putInt(key, 1);
            if (!standing) {
                CompoundTag shifts = md.getCompound(SHIFTS);
                if (shift == 0) shifts.remove(key);
                else shifts.putInt(key, shift);
                md.put(SHIFTS, shifts);
            }
            // drawn again where the player had taken a way away: allowed again
            CompoundTag noRoad = md.getCompound("noRoad");
            if (noRoad.contains(key)) {
                noRoad.remove(key);
                md.put("noRoad", noRoad);
            }
            // shown and used right away, the next planning keeps it
            if (!roads.contains(key) || roads.getInt(key) == SKIPPED) roads.putInt(key, PLANNED);
            added++;
        }
        md.put("playerRoads", drawn);
        md.put("roads", roads);
        if (added > 0) md.putBoolean("replan", true);
        return added;
    }

    /**
     * The player takes an existing way away (road tool, right click on a built road or an old path): the builders
     * dig the road blocks out with the shovel and put dirt there ({@link GovernorDemolish}). No road of the
     * Governor goes there again, until the player draws one there himself.
     * @return why not (a key of chat.workers.governor.demolish.*), null if it was ordered
     */
    @Nullable
    static String orderRemoval(GovernorContext ctx, CompoundTag md, String key) {
        long[] tile;
        try {
            tile = withShift(md, parse(key));
        } catch (RuntimeException e) {
            return "invalid";
        }
        Integer y = surfaceY(ctx.getLevel(), tile);
        if (y == null) return "invalid";
        int minX = minX(tile);
        int minZ = minZ(tile);
        String problem = GovernorDemolish.orderRoad(ctx, md, new int[]{minX, minZ, minX + TILE - 1, minZ + TILE - 1}, key(tile), y);
        if (problem == null) {
            // from now on no road of the Governor goes there, also not while it is being taken away
            CompoundTag noRoad = md.getCompound("noRoad");
            noRoad.putInt(key(tile), 1);
            md.put("noRoad", noRoad);
            // a planned piece of a road there is dropped (a built one stays until it is taken away)
            CompoundTag roads = md.getCompound("roads");
            if (roads.contains(key(tile)) && (roads.getInt(key(tile)) == PLANNED || roads.getInt(key(tile)) == SKIPPED)) roads.remove(key(tile));
            md.put("roads", roads);
        }
        return problem;
    }

    /** The player took his order to take the way away back: the Governor may plan a road there again. */
    static void onRemovalUndone(CompoundTag md, String key) {
        CompoundTag noRoad = md.getCompound("noRoad");
        noRoad.remove(key);
        md.put("noRoad", noRoad);
        md.putBoolean("replan", true);
    }

    /** The way of the tile is gone: out of the network, and the Governor plans no road there again. */
    static void onRemoved(CompoundTag md, String key) {
        CompoundTag roads = md.getCompound("roads");
        roads.remove(key);
        md.put("roads", roads);
        CompoundTag drawn = md.getCompound("playerRoads");
        drawn.remove(key);
        md.put("playerRoads", drawn);
        CompoundTag shifts = md.getCompound(SHIFTS);
        shifts.remove(key);
        md.put(SHIFTS, shifts);
        CompoundTag layout = md.getCompound("layout");
        CompoundTag net = layout.getCompound("net");
        net.remove(key);
        layout.put("net", net);
        md.put("layout", layout);
        CompoundTag noRoad = md.getCompound("noRoad");
        noRoad.putInt(key, 1);
        md.put("noRoad", noRoad);
        md.putBoolean("replan", true);
    }

    /** Takes a drawn tile away again, while it is not built. */
    static boolean removePlayerRoad(CompoundTag md, String key) {
        CompoundTag drawn = md.getCompound("playerRoads");
        if (key == null || !drawn.contains(key)) return false;
        CompoundTag roads = md.getCompound("roads");
        if (roads.contains(key) && roads.getInt(key) != PLANNED && roads.getInt(key) != SKIPPED) return false;
        drawn.remove(key);
        roads.remove(key);
        md.put("playerRoads", drawn);
        md.put("roads", roads);
        CompoundTag shifts = md.getCompound(SHIFTS);
        shifts.remove(key);
        md.put(SHIFTS, shifts);
        md.putBoolean("replan", true);
        return true;
    }

    // ------------------------------------------------------------------ grid of older plans

    /**
     * Claims planned on the old 3 block grid: their tile keys mean other places now. The network is planned anew
     * from what stands (the scan finds the built roads again), the Governor's free plots go, the other plots get the
     * tile of the new grid at their road; a built plot keeps its box as it was.
     */
    static void migrateGrid(CompoundTag md) {
        int grid = md.contains("roadGrid") ? md.getInt("roadGrid") : OLD_TILE;
        if (grid == TILE) return;
        md.putInt("roadGrid", TILE);
        md.remove("roads");
        CompoundTag layout = md.getCompound("layout");
        layout.remove("net");
        ListTag plots = layout.getList("plots", Tag.TAG_COMPOUND);
        ListTag kept = new ListTag();
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag plot = plots.getCompound(i);
            int state = plot.getInt("state");
            if (state == VillageLayout.RESERVED && !plot.getBoolean("player")) continue;
            long[] oldTile = parse(plot.getString("tile"));
            Direction facing = Direction.from2DDataValue(plot.getInt("facing"));
            if (state == VillageLayout.BUILT) plot.putIntArray("box", VillageLayout.rect(oldTile, facing, plot.getInt("size"), plot.getInt("size"), grid));
            // the middle of the old road tile lies in the new tile
            int x = (int) oldTile[0] * grid + (grid - 1) / 2;
            int z = (int) oldTile[1] * grid + (grid - 1) / 2;
            plot.putString("tile", key(tileOf(x, z)));
            kept.add(plot);
        }
        layout.put("plots", kept);
        md.put("layout", layout);
        md.putBoolean("replan", true);
    }

    // ------------------------------------------------------------------ shifted tiles

    /**
     * A drawn road can lie one block off the 2 block grid (the player places it to the block): bit 1 = one block
     * east, bit 2 = one block south. Kept per tile in md "roadShift"; the tile key stays the grid key, so the
     * network is the same, only the blocks of the tile move. Tiles of the Governor have no shift.
     */
    static final String SHIFTS = "roadShift";

    /** The tile with its shift as a third value (none: the plain tile). */
    static long[] withShift(CompoundTag md, long[] tile) {
        return shiftedTile(md.getCompound(SHIFTS), tile);
    }

    /** Like {@link #withShift(CompoundTag, long[])}, with the shifts compound itself (md "roadShift"). */
    static long[] shiftedTile(CompoundTag shifts, long[] tile) {
        int s = shifts.getInt(key(tile));
        return s == 0 ? new long[]{tile[0], tile[1]} : new long[]{tile[0], tile[1], s};
    }

    static int shift(long[] tile) {
        return tile.length > 2 ? (int) tile[2] : 0;
    }

    /** West edge of the blocks of the tile. */
    static int minX(long[] tile) {
        return (int) tile[0] * TILE + (shift(tile) & 1);
    }

    /** North edge of the blocks of the tile. */
    static int minZ(long[] tile) {
        return (int) tile[1] * TILE + ((shift(tile) >> 1) & 1);
    }

    /** The blocks of the tile: minX, minZ, maxX, maxZ. */
    static int[] box(long[] tile) {
        int x = minX(tile);
        int z = minZ(tile);
        return new int[]{x, z, x + TILE - 1, z + TILE - 1};
    }

    /** The tile and shift whose blocks start at this block (its north west block). */
    static long[] tileAt(int x, int z) {
        int s = Math.floorMod(x, TILE) | (Math.floorMod(z, TILE) << 1);
        long tx = Math.floorDiv(x, TILE);
        long tz = Math.floorDiv(z, TILE);
        return s == 0 ? new long[]{tx, tz} : new long[]{tx, tz, s};
    }

    static long[] tileOf(int x, int z) {
        return new long[]{Math.floorDiv(x, TILE), Math.floorDiv(z, TILE)};
    }

    static String key(long[] tile) {
        return tile[0] + "," + tile[1];
    }

    static long[] parse(String key) {
        String[] parts = key.split(",");
        return new long[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])};
    }

    private static double sqr(double v) {
        return v * v;
    }

    private static CompoundTag state(CompoundTag status, int state, String reason, String arg) {
        status.putInt("state", state);
        status.putString("reason", reason);
        status.putString("arg", arg);
        return status;
    }
}
