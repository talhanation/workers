package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsClaim;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import javax.annotation.Nullable;

import java.util.*;

/**
 * What already stands in the claim, read from the surface: roads and buildings, so the layout plans around them.
 * <ul>
 *     <li><b>Villages:</b> the pieces of a generated village are known exactly (its structure start): street pieces
 *     are roads, all other pieces (houses, farms, the well) are obstacles.</li>
 *     <li><b>Roads:</b> dirt path (a path, upgraded with the road template) or paving like cobblestone and stone bricks
 *     (the player's road, kept as it is).</li>
 *     <li><b>Buildings:</b> columns whose surface is not natural ground, grouped to boxes.</li>
 * </ul>
 * A few chunks per planning (all of them once, like {@link GovernorTerrain}), the chunks of finished builds again,
 * and some known ones at the daily meeting.
 */
public final class ClaimScan {

    /** A dirt path: upgraded with the road template. */
    public static final int PATH = 1;
    /** Paving of the player: a road as it is. */
    public static final int PAVED = 2;

    /** A stored road tile: kind in the low bits, its road columns above. */
    private static final int KIND_BITS = 4;
    private static final int KIND_MASK = (1 << KIND_BITS) - 1;

    private static final int NEW_CHUNKS_PER_PLANNING = 4;
    private static final int RESCANS_PER_DAY = 8;
    /** Road columns a tile needs to count as road (of its 4 columns, see {@link RoadPlanner#TILE}). */
    private static final int ROAD_COLUMNS = 2;
    /** A building needs this many columns, a single fence post or pumpkin is none. */
    private static final int MIN_BUILT_COLUMNS = 2;
    /**
     * Blocks along a chunk edge to unclaimed land where the wall stands: what is built there is wall, a thin strip
     * per edge, never one box with the houses behind it (a corner would make a box of the whole chunk). Plots and
     * roads keep more distance to the border anyway.
     */
    private static final int WALL_BAND = 5;
    /** Scans of an older version are read again: the roads were on the 3 block grid. */
    private static final int VERSION = 5;

    private ClaimScan() {
    }

    // ------------------------------------------------------------------ update

    public static void update(ServerLevel level, RecruitsClaim claim, CompoundTag md, boolean daily) {
        CompoundTag scan = md.getCompound("scan");
        CompoundTag chunks = scan.getCompound("chunks");

        // claimed chunks only: forget the ones that are no longer in the claim
        Set<String> claimed = new HashSet<>();
        Set<Long> claimedChunks = new HashSet<>();
        for (ChunkPos chunk : claim.getClaimedChunks()) {
            claimed.add(Long.toString(chunk.toLong()));
            claimedChunks.add(chunk.toLong());
        }
        for (String key : new HashSet<>(chunks.getAllKeys())) if (!claimed.contains(key)) chunks.remove(key);

        // the chunks of finished builds first, then new ones
        Set<Long> dirty = new LinkedHashSet<>();
        for (long chunk : scan.getLongArray("dirty")) dirty.add(chunk);
        if (scan.getInt("version") < VERSION) {
            // an old scan: every known chunk again
            for (String key : chunks.getAllKeys()) dirty.add(Long.parseLong(key));
            scan.remove("village");
            scan.putInt("version", VERSION);
        }
        int scanned = 0;
        for (ChunkPos chunk : claim.getClaimedChunks()) {
            boolean known = chunks.contains(Long.toString(chunk.toLong()));
            if (known && !dirty.contains(chunk.toLong())) continue;
            if (!known && scanned >= NEW_CHUNKS_PER_PLANNING) continue;
            if (!level.hasChunk(chunk.x, chunk.z)) continue;
            chunks.put(Long.toString(chunk.toLong()), scanChunk(level, chunk, claimedChunks));
            dirty.remove(chunk.toLong());
            if (!known) scanned++;
        }
        scan.put("dirty", new LongArrayTag(new ArrayList<>(dirty)));

        if (daily) {
            // some known chunks again, in turn, so changes of the players show up
            List<ChunkPos> list = claim.getClaimedChunks();
            int index = scan.getInt("rescan");
            for (int i = 0; i < RESCANS_PER_DAY && !list.isEmpty(); i++) {
                ChunkPos chunk = list.get(Math.floorMod(index++, list.size()));
                if (level.hasChunk(chunk.x, chunk.z)) chunks.put(Long.toString(chunk.toLong()), scanChunk(level, chunk, claimedChunks));
            }
            scan.putInt("rescan", index);
        }
        scan.put("chunks", chunks);
        if (daily || !scan.contains("village")) scan.put("village", scanVillages(level, claim));
        md.put("scan", scan);
    }

    /** The chunks under a finished build are read again with the next planning. */
    public static void markDirty(CompoundTag md, int minX, int minZ, int maxX, int maxZ) {
        CompoundTag scan = md.getCompound("scan");
        Set<Long> dirty = new LinkedHashSet<>();
        for (long chunk : scan.getLongArray("dirty")) dirty.add(chunk);
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) dirty.add(ChunkPos.asLong(cx, cz));
        }
        scan.put("dirty", new LongArrayTag(new ArrayList<>(dirty)));
        md.put("scan", scan);
    }

    // ------------------------------------------------------------------ results

    /** Road tiles found in the claim (key like {@link RoadPlanner}) -> {@link #PATH} or {@link #PAVED}. */
    public static Map<String, Integer> roadTiles(CompoundTag md) {
        Map<String, Integer> tiles = new HashMap<>();
        CompoundTag scan = md.getCompound("scan");
        CompoundTag chunks = scan.getCompound("chunks");
        for (String key : chunks.getAllKeys()) readTiles(chunks.getCompound(key).getIntArray("roads"), tiles);
        // the streets of a village are paths, whatever the chunk scan saw
        readTiles(scan.getCompound("village").getIntArray("roads"), tiles);
        return tiles;
    }

    /**
     * Road columns of the 9 of each found tile (key like {@link RoadPlanner}): how much of the road lies on it.
     * A road off the grid lies on two rows of tiles, the one with more of it is the road.
     */
    public static Map<String, Integer> roadWeights(CompoundTag md) {
        Map<String, Integer> weights = new HashMap<>();
        CompoundTag scan = md.getCompound("scan");
        CompoundTag chunks = scan.getCompound("chunks");
        for (String key : chunks.getAllKeys()) readWeights(chunks.getCompound(key).getIntArray("roads"), weights);
        readWeights(scan.getCompound("village").getIntArray("roads"), weights);
        return weights;
    }

    private static void readWeights(int[] data, Map<String, Integer> weights) {
        for (int i = 0; i + 2 < data.length; i += 3) {
            // scans from before the weight was stored: a full tile
            int count = data[i + 2] >> KIND_BITS;
            weights.merge(data[i] + "," + data[i + 1], count == 0 ? RoadPlanner.TILE * RoadPlanner.TILE : count, Math::max);
        }
    }

    /** Boxes of everything built in the claim: minX, minZ, maxX, maxZ. */
    public static List<int[]> obstacles(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        CompoundTag scan = md.getCompound("scan");
        CompoundTag chunks = scan.getCompound("chunks");
        for (String key : chunks.getAllKeys()) readBoxes(chunks.getCompound(key).getIntArray("boxes"), boxes);
        boxes.addAll(wallBoxes(md));
        boxes.addAll(fieldBoxes(md));
        boxes.addAll(villageHouses(md));
        // the village fields until the builders took them away
        for (int[] farm : villageFarms(md)) if (!VanillaFarms.isCleared(md, farm)) boxes.add(farm);
        return boxes;
    }

    /** Houses (and the other pieces) of the generated villages of the claim, each one building: minX, minZ, maxX, maxZ. */
    public static List<int[]> villageHouses(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        readBoxes(md.getCompound("scan").getCompound("village").getIntArray("boxes"), boxes);
        // houses the builders took away for the wall
        boxes.removeIf(box -> VillageHouses.isCleared(md, box));
        return boxes;
    }

    /** What the surface scan found built: rectangles covering exactly the built columns (a house is several). */
    public static List<int[]> scannedBuildings(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        CompoundTag chunks = md.getCompound("scan").getCompound("chunks");
        for (String key : chunks.getAllKeys()) readBoxes(chunks.getCompound(key).getIntArray("boxes"), boxes);
        return boxes;
    }

    /** What stands along the claim border (the wall): rectangles covering exactly its columns. */
    public static List<int[]> wallBoxes(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        CompoundTag chunks = md.getCompound("scan").getCompound("chunks");
        for (String key : chunks.getAllKeys()) readBoxes(chunks.getCompound(key).getIntArray("walls"), boxes);
        return boxes;
    }

    /** Water at the surface (exact rectangles): rivers, lakes, the sea; for the fisher and the plan. */
    public static List<int[]> waterBoxes(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        CompoundTag chunks = md.getCompound("scan").getCompound("chunks");
        for (String key : chunks.getAllKeys()) readBoxes(chunks.getCompound(key).getIntArray("water"), boxes);
        return boxes;
    }

    /** Farmland of the players (exact rectangles): no building, but in the way of plots and roads. */
    public static List<int[]> fieldBoxes(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        CompoundTag chunks = md.getCompound("scan").getCompound("chunks");
        for (String key : chunks.getAllKeys()) readBoxes(chunks.getCompound(key).getIntArray("fields"), boxes);
        return boxes;
    }

    /** Boxes of the fields of the generated villages of the claim: minX, minZ, maxX, maxZ. */
    public static List<int[]> villageFarms(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        readBoxes(md.getCompound("scan").getCompound("village").getIntArray("farms"), boxes);
        return boxes;
    }

    private static void readTiles(int[] data, Map<String, Integer> tiles) {
        for (int i = 0; i + 2 < data.length; i += 3) {
            String key = data[i] + "," + data[i + 1];
            // a path in one chunk and paving in the other: the path wins, it gets upgraded
            tiles.merge(key, data[i + 2] & KIND_MASK, Math::min);
        }
    }

    private static void readBoxes(int[] data, List<int[]> boxes) {
        for (int i = 0; i + 3 < data.length; i += 4) boxes.add(new int[]{data[i], data[i + 1], data[i + 2], data[i + 3]});
    }

    // ------------------------------------------------------------------ surfaces

    /** A dirt path, the street of a village or a trampled path. */
    public static boolean isPath(BlockState state) {
        return state.is(Blocks.DIRT_PATH);
    }

    /** A road surface: a path or the paving of a player. */
    public static boolean isRoadSurface(BlockState state) {
        return isPath(state) || state.is(Blocks.COBBLESTONE) || state.is(Blocks.MOSSY_COBBLESTONE)
                || state.is(Blocks.STONE_BRICKS) || state.is(Blocks.MOSSY_STONE_BRICKS) || state.is(Blocks.CRACKED_STONE_BRICKS)
                || state.is(Blocks.SMOOTH_SANDSTONE) || state.is(Blocks.PACKED_MUD) || state.is(Blocks.MUD_BRICKS);
    }

    /** Frozen water counts as water, not as a building. */
    private static boolean isIce(BlockState state) {
        return state.is(BlockTags.ICE);
    }

    // ------------------------------------------------------------------ scanning

    /**
     * Road tiles (tile x, tile z, kind), building boxes and wall strips of one chunk. Built columns near an edge to
     * unclaimed land are wall: a strip per edge, not part of a building box.
     */
    private static CompoundTag scanChunk(ServerLevel level, ChunkPos chunk, Set<Long> claimed) {
        boolean[] built = new boolean[256];
        // farmland of the players: in the way of plots, but no building
        boolean[] field = new boolean[256];
        // water at the surface (frozen too)
        boolean[] water = new boolean[256];
        // per column: the edge of the wall it belongs to (2D data value of the direction), -1 none
        int[] wallSide = new int[256];
        java.util.Arrays.fill(wallSide, -1);
        int[] openDistance = new int[4];
        Direction[] sides = {Direction.SOUTH, Direction.WEST, Direction.NORTH, Direction.EAST};
        boolean[] open = new boolean[4];
        for (Direction side : sides) {
            open[side.get2DDataValue()] = !claimed.contains(ChunkPos.asLong(chunk.x + side.getStepX(), chunk.z + side.getStepZ()));
        }
        Map<Long, int[]> tileCounts = new HashMap<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                int x = chunk.getMinBlockX() + dx;
                int z = chunk.getMinBlockZ() + dz;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                BlockState state = level.getBlockState(pos.set(x, y, z));
                // trees are no buildings: the ground under the trunk counts
                while (state.is(BlockTags.LOGS) && y > level.getMinBuildHeight()) {
                    y--;
                    state = level.getBlockState(pos.set(x, y, z));
                }
                BlockState above = level.getBlockState(pos.set(x, y + 1, z));
                if (!state.getFluidState().isEmpty() || isIce(state)) {
                    if (state.getFluidState().is(FluidTags.WATER) || isIce(state)) water[dx * 16 + dz] = true;
                    continue;
                }
                if (isRoadSurface(state) && SiteFinder.isFreeAbove(above)) {
                    long tile = ChunkPos.asLong(Math.floorDiv(x, RoadPlanner.TILE), Math.floorDiv(z, RoadPlanner.TILE));
                    int[] counts = tileCounts.computeIfAbsent(tile, t -> new int[2]);
                    counts[isPath(state) ? 0 : 1]++;
                    continue;
                }
                if (state.is(Blocks.FARMLAND)) {
                    field[dx * 16 + dz] = true;
                    continue;
                }
                if (!SiteFinder.isNaturalGround(state) || !SiteFinder.isFreeAbove(above)) {
                    // the nearest edge to unclaimed land, if the column lies in the band of the wall
                    openDistance[Direction.SOUTH.get2DDataValue()] = 15 - dz;
                    openDistance[Direction.WEST.get2DDataValue()] = dx;
                    openDistance[Direction.NORTH.get2DDataValue()] = dz;
                    openDistance[Direction.EAST.get2DDataValue()] = 15 - dx;
                    int side = -1;
                    for (int s = 0; s < 4; s++) {
                        if (open[s] && openDistance[s] < WALL_BAND && (side < 0 || openDistance[s] < openDistance[side])) side = s;
                    }
                    if (side >= 0) wallSide[dx * 16 + dz] = side;
                    else built[dx * 16 + dz] = true;
                }
            }
        }

        List<Integer> roads = new ArrayList<>();
        for (Map.Entry<Long, int[]> entry : tileCounts.entrySet()) {
            int[] counts = entry.getValue();
            if (counts[0] + counts[1] < ROAD_COLUMNS) continue;
            roads.add(ChunkPos.getX(entry.getKey()));
            roads.add(ChunkPos.getZ(entry.getKey()));
            roads.add((counts[0] >= counts[1] ? PATH : PAVED) | (counts[0] + counts[1]) << KIND_BITS);
        }

        // the exact footprint as rectangles: a building never covers the open land between its parts
        removeSmall(built);
        List<Integer> boxes = new ArrayList<>();
        addRects(built, chunk, boxes);
        boolean[] wall = new boolean[256];
        for (int i = 0; i < 256; i++) wall[i] = wallSide[i] >= 0;
        removeSmall(wall);
        List<Integer> walls = new ArrayList<>();
        addRects(wall, chunk, walls);
        removeSmall(field);
        List<Integer> fields = new ArrayList<>();
        addRects(field, chunk, fields);

        CompoundTag tag = new CompoundTag();
        tag.putIntArray("roads", roads);
        tag.putIntArray("boxes", boxes);
        tag.putIntArray("walls", walls);
        tag.putIntArray("fields", fields);
        removeSmall(water);
        List<Integer> waters = new ArrayList<>();
        addRects(water, chunk, waters);
        tag.putIntArray("water", waters);
        return tag;
    }

    /** Takes away groups of connected columns (4 neighbours) smaller than {@link #MIN_BUILT_COLUMNS}: a fence post is no building. */
    private static void removeSmall(boolean[] cells) {
        boolean[] seen = new boolean[256];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        List<Integer> group = new ArrayList<>();
        for (int start = 0; start < 256; start++) {
            if (!cells[start] || seen[start]) continue;
            group.clear();
            queue.add(start);
            seen[start] = true;
            while (!queue.isEmpty()) {
                int i = queue.poll();
                group.add(i);
                int cx = i / 16;
                int cz = i % 16;
                int[][] next = {{cx + 1, cz}, {cx - 1, cz}, {cx, cz + 1}, {cx, cz - 1}};
                for (int[] n : next) {
                    if (n[0] < 0 || n[0] > 15 || n[1] < 0 || n[1] > 15) continue;
                    int j = n[0] * 16 + n[1];
                    if (cells[j] && !seen[j]) {
                        seen[j] = true;
                        queue.add(j);
                    }
                }
            }
            if (group.size() < MIN_BUILT_COLUMNS) for (int i : group) cells[i] = false;
        }
    }

    /**
     * The columns of the chunk as rectangles that cover exactly them (minX, minZ, maxX, maxZ in blocks): each
     * rectangle as long along z, then as wide along x as the columns allow.
     */
    private static void addRects(boolean[] cells, ChunkPos chunk, List<Integer> out) {
        boolean[] left = cells.clone();
        for (int i = 0; i < 256; i++) {
            if (!left[i]) continue;
            int x0 = i / 16;
            int z0 = i % 16;
            int z1 = z0;
            while (z1 + 1 < 16 && left[x0 * 16 + z1 + 1]) z1++;
            int x1 = x0;
            grow:
            while (x1 + 1 < 16) {
                for (int z = z0; z <= z1; z++) if (!left[(x1 + 1) * 16 + z]) break grow;
                x1++;
            }
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) left[x * 16 + z] = false;
            out.add(chunk.getMinBlockX() + x0);
            out.add(chunk.getMinBlockZ() + z0);
            out.add(chunk.getMinBlockX() + x1);
            out.add(chunk.getMinBlockZ() + z1);
        }
    }

    /** Streets and buildings of the generated villages of the claim, from their structure pieces. */
    private static CompoundTag scanVillages(ServerLevel level, RecruitsClaim claim) {
        List<Integer> roads = new ArrayList<>();
        List<Integer> boxes = new ArrayList<>();
        List<Integer> farms = new ArrayList<>();
        Set<StructureStart> done = Collections.newSetFromMap(new IdentityHashMap<>());
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (BlockPos bell : GovernorManager.findBells(level, claim)) {
            if (!level.isLoaded(bell)) continue;
            StructureStart start = level.structureManager().getStructureWithPieceAt(bell, StructureTags.VILLAGE);
            if (start == null || !start.isValid() || !done.add(start)) continue;
            for (StructurePiece piece : start.getPieces()) {
                BoundingBox box = piece.getBoundingBox();
                String name = piece instanceof PoolElementStructurePiece pool ? pool.getElement().toString() : "";
                // a pile of hay of the village (decor): much wheat, taken away like a field
                if (name.contains("pile_hay")) {
                    int[] pile = hayPile(level, pos, box);
                    if (pile != null) for (int v : pile) farms.add(v);
                    continue;
                }
                // the fields of the village: taken away by the builders (VanillaFarms), until then in the way
                if (name.contains("/houses/") && name.contains("farm")) {
                    farms.add(box.minX());
                    farms.add(box.minZ());
                    farms.add(box.maxX());
                    farms.add(box.maxZ());
                    continue;
                }
                if (!name.contains("/streets/")) {
                    boxes.add(box.minX());
                    boxes.add(box.minZ());
                    boxes.add(box.maxX());
                    boxes.add(box.maxZ());
                    continue;
                }
                // the tiles of the street that show a road surface (the box also holds the grass beside it)
                for (int tx = Math.floorDiv(box.minX(), RoadPlanner.TILE); tx <= Math.floorDiv(box.maxX(), RoadPlanner.TILE); tx++) {
                    for (int tz = Math.floorDiv(box.minZ(), RoadPlanner.TILE); tz <= Math.floorDiv(box.maxZ(), RoadPlanner.TILE); tz++) {
                        int columns = roadColumns(level, pos, tx, tz);
                        if (columns == 0) continue;
                        roads.add(tx);
                        roads.add(tz);
                        roads.add(PATH | columns << KIND_BITS);
                    }
                }
            }
        }
        CompoundTag tag = new CompoundTag();
        tag.putIntArray("roads", roads);
        tag.putIntArray("boxes", boxes);
        tag.putIntArray("farms", farms);
        return tag;
    }

    /** Blocks around a hay decor piece looked at for its hay. */
    private static final int HAY_RADIUS = 4;

    /** The pile of hay of a decor piece: the box of the columns around it with hay on top, null if it is gone. */
    @Nullable
    private static int[] hayPile(ServerLevel level, BlockPos.MutableBlockPos pos, BoundingBox box) {
        int centerX = (box.minX() + box.maxX()) >> 1;
        int centerZ = (box.minZ() + box.maxZ()) >> 1;
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (int x = centerX - HAY_RADIUS; x <= centerX + HAY_RADIUS; x++) {
            for (int z = centerZ - HAY_RADIUS; z <= centerZ + HAY_RADIUS; z++) {
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                if (!level.getBlockState(pos.set(x, y, z)).is(Blocks.HAY_BLOCK)) continue;
                minX = Math.min(minX, x);
                minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x);
                maxZ = Math.max(maxZ, z);
            }
        }
        if (minX == Integer.MAX_VALUE) return null;
        return new int[]{minX, minZ, maxX, maxZ};
    }

    /** Columns of the tile that show a road surface. */
    private static int roadColumns(ServerLevel level, BlockPos.MutableBlockPos pos, int tx, int tz) {
        int count = 0;
        for (int dx = 0; dx < RoadPlanner.TILE; dx++) {
            for (int dz = 0; dz < RoadPlanner.TILE; dz++) {
                int x = tx * RoadPlanner.TILE + dx;
                int z = tz * RoadPlanner.TILE + dz;
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                if (isRoadSurface(level.getBlockState(pos.set(x, y, z)))) count++;
            }
        }
        return count;
    }
}
