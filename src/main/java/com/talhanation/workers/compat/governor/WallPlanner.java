package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateIndex;
import com.talhanation.workers.world.template.TemplateInfo;
import com.talhanation.workers.world.template.TemplateSlot;
import com.talhanation.workers.world.template.WallLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * The wall of the claim. It runs along every chunk edge whose neighbour chunk is not part of the claim, built from
 * pieces of 4x4 blocks:
 * <ul>
 *     <li><b>base</b>: a straight piece, four of them make a chunk side ({@code <material>_wall_base_<n>}),</li>
 *     <li><b>corner</b>: an L, where the wall turns around the outside of the claim ({@code _wall_corner_<n>}),</li>
 *     <li><b>inner corner</b>: where the claim goes in. The walls of the two neighbour chunks meet at the corner of
 *     the chunk between them, so the piece only joins them there ({@code _wall_inner_<n>}). Without that template
 *     the column of the corner where its two walls meet is taken,</li>
 *     <li><b>gate</b>: a whole chunk side of 16 blocks ({@code _gate_<n>}). The player places gates in the plan tab;
 *     on a side without his gate the Governor puts one where a road comes nearest to the border, else in the middle
 *     of the side. The road planner leads a way to every gate.</li>
 * </ul>
 * Base and corner pieces are turned by the planner: their wall edges (the edges with the most wall blocks, the two
 * of the L for a corner) come to lie on the outside. A corner without its template takes the base piece of its
 * level.
 * <p>
 * <b>Levels</b> ({@link WallLevel}): the wall is built in levels, one chain over all materials (wooden 0, 1 ...,
 * then stone 0, 1 ...). Level 0 is built first, all of it; then each next level up to the target, piece by piece
 * over the one before (on its place and height, so a level only adds what is new). The target is the level the
 * player chose, or in style AUTO the first level and one more after every danger (siege, raid). A level whose base
 * piece has no template is not in the chain. Pieces under a built higher piece count as replaced.
 * <p>
 * The base pieces of a chunk side are one build order if they are all still to build and the ground along them is
 * flat enough; else each piece is built on its own height (at most one block up or down from its neighbours), so
 * the wall steps down a slope instead of cutting into it.
 * <p>
 * Built pieces are checked again one per planning; missing blocks make a repair, which comes before every other
 * building.
 * <p>
 * When the claim grows, built pieces that no longer lie on the border are taken away first (everything above
 * their ground row), one after another, before the new wall is planned there.
 * <p>
 * Houses of a generated village that stand where a piece goes are taken away ({@link VillageHouses}), then the
 * piece is tried again.
 */
public final class WallPlanner {

    /** The first level, one level more after every danger (siege, raid). */
    public static final int STYLE_AUTO = 0;
    /** Up to the level the player chose ("wallTarget"). */
    public static final int STYLE_LEVEL = 1;
    /** Old style "basic wall, then the better wall": becomes STYLE_LEVEL with the second level. */
    private static final int STYLE_LEGACY_CHUNK = 2;
    public static final int STYLE_OFF = 3;
    /** Version of the keys in "walls" (piece place + "@" + level). */
    private static final int KEYS_VERSION = 2;

    private static final int CHUNK = 16;
    /** Size of a base or corner piece. */
    private static final int PIECE = 4;
    /** Height difference under one piece the foundation can still even out. */
    private static final int MAX_HEIGHT_DIFFERENCE = 6;
    /** Height difference along a whole side that still makes it one build order. */
    private static final int MERGE_HEIGHT_DIFFERENCE = 2;
    private static final int PIECES_TRIED_PER_PLANNING = 3;

    private static final int PLANNED = 0;
    private static final int BUILDING = 1;
    private static final int BUILT = 2;
    /** A piece under a built (or building) piece of a higher level. */
    private static final int REPLACED = 3;
    /** A built piece no longer on the border (the claim grew): to take away. */
    private static final int REMOVE = 4;
    private static final int REMOVING = 5;
    /**
     * A piece on water: the coast is the border there, nothing is built. Counts as finished; looked at again after
     * {@link #WATER_RECHECK_DAYS} (the player may have filled the water).
     */
    private static final int WATER = 6;
    private static final int WATER_RECHECK_DAYS = 7;
    /** Rows above a piece the removal takes away besides its own height (what was put on it). */
    private static final int REMOVE_EXTRA = 2;

    /** The pieces depend only on the claimed chunks and the gate setting: kept per claim until one of them changes. */
    private record CachedPlan(long key, List<Piece> pieces) {
    }

    private static final Map<String, CachedPlan> PLANS = new HashMap<>();

    /** Template edges: z = 0, z = depth - 1, x = width - 1, x = 0. */
    private static final int FRONT = 0, BACK = 1, LEFT = 2, RIGHT = 3;

    private enum Kind {BASE, CORNER, INNER, GATE}

    /**
     * @param sides   the outside of the piece: one side for a base piece and a gate, two for a corner
     * @param segment place of a base piece on its side (0 to 3, from the west or north end), -1 for corners and gates
     * @param level   the level of the wall the piece belongs to
     */
    private record Piece(ChunkPos chunk, Kind kind, EnumSet<Direction> sides, int segment, WallLevel level) {
        String key() {
            return place() + "@" + level.key();
        }

        /** Where the piece stands, the same for every level. Inner corners keep the place of the corners. */
        String place() {
            int mask = 0;
            for (Direction side : sides) mask |= 1 << side.get2DDataValue();
            String base = chunk.toLong() + ":" + mask;
            if (kind == Kind.GATE) return base + ":g";
            return base + ":" + (kind == Kind.CORNER || kind == Kind.INNER ? "k" : Integer.toString(segment));
        }

        Direction side() {
            return sides.iterator().next();
        }
    }

    /** The place of a key ("chunk:mask:segment@wooden_0" -> "chunk:mask:segment"). */
    private static String placeOf(String key) {
        int at = key.indexOf('@');
        return at < 0 ? key : key.substring(0, at);
    }

    /** The level of a key, null for an old key or none. */
    @Nullable
    private static WallLevel levelOf(String key) {
        int at = key.indexOf('@');
        return at < 0 ? null : WallLevel.parse(key.substring(at + 1));
    }

    /** A base or corner template and its wall edges (one, or the two of the L). */
    private record Shape(CompoundTag nbt, int[] edges) {
    }

    /**
     * The wall strip of a gate template: the rows from its wall edge that hold built blocks, in the frame of the
     * template (the other rows cut away). {@code length} blocks along the edge.
     */
    private record Strip(CompoundTag nbt, int edge, int rows, int length) {
    }

    /** A structure on its place: the corner it grows from (y not set yet), its facing and size. */
    private record Slice(CompoundTag nbt, BlockPos corner, Direction facing, int width, int depth) {
    }

    /** One wall entry a build order makes: its key and where its part of the structure stands (for the repair). */
    private record Part(String key, CompoundTag nbt, BlockPos origin, Direction facing) {
    }

    private WallPlanner() {
    }

    public static int getStyle(CompoundTag md) {
        return md.getInt("wallStyle");
    }

    // ------------------------------------------------------------------ levels

    /**
     * The levels of the wall of the claim, in the order they are built: every level with a template for its base
     * piece (chosen for the claim or on the server), not switched off. Empty: no wall.
     */
    static List<WallLevel> chain(GovernorContext ctx, CompoundTag md) {
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return List.of();
        // the base piece switched off (the X): no wall
        if (GovernorProduction.templateOff(md, BuildingType.WALL_BASE.getKey())) return List.of();
        // the player chose the base piece himself: the wall is that template, one level (the one in its name)
        TemplateInfo own = chosen(ctx, md, BuildingType.WALL_BASE);
        if (own != null) return List.of(levelOfChosen(own));
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        Set<WallLevel> levels = new HashSet<>();
        for (TemplateInfo info : index.getByType(BuildingType.WALL_BASE, faction)) {
            if (!info.isValid()) continue;
            WallLevel level = WallLevel.ofFileName(info.name());
            if (level != null) levels.add(level);
        }
        List<WallLevel> chain = new ArrayList<>(levels);
        chain.sort(WallLevel.ORDER);
        return chain;
    }

    /** Level of a wall the player chose himself without a level in its name. */
    private static final WallLevel OWN_LEVEL = new WallLevel("own", 0);

    /** The level of a template the player chose: the one in its name, else {@link #OWN_LEVEL}. */
    private static WallLevel levelOfChosen(TemplateInfo info) {
        WallLevel named = WallLevel.ofFileName(info.name());
        return named != null ? named : OWN_LEVEL;
    }

    /**
     * The template the player chose for a wall piece or the gate (slot "wall_base", "wall_corner", "wall_inner",
     * "gate", for every level), null if none is chosen, it is switched off or it no longer fits.
     */
    @Nullable
    private static TemplateInfo chosen(GovernorContext ctx, CompoundTag md, BuildingType type) {
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return null;
        String path = md.getCompound("templates").getString(type.getKey());
        if (path.isEmpty() || GovernorProduction.TEMPLATE_NONE.equals(path)) return null;
        TemplateInfo info = index.get(path);
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        return info != null && TemplateSlot.fits(info, type.getKey()) && info.fits(faction, ctx.getClaimId()) ? info : null;
    }

    /** Index in the chain of the highest level to build (the chosen one, or in AUTO by the dangers), -1 if none. */
    static int targetIndex(CompoundTag md, List<WallLevel> chain) {
        if (chain.isEmpty()) return -1;
        if (getStyle(md) == STYLE_LEVEL) {
            WallLevel target = WallLevel.parse(md.getString("wallTarget"));
            if (target == null) return 0;
            int index = 0;
            // the chosen level, or the highest one below it that there is
            for (int i = 0; i < chain.size(); i++) if (WallLevel.ORDER.compare(chain.get(i), target) <= 0) index = i;
            return index;
        }
        return Math.max(0, Math.min(md.getInt("wallAuto"), chain.size() - 1));
    }

    /** The planned wall: its chain, how far it goes, the gates and the pieces of every level up to the target. */
    private record Planned(List<WallLevel> chain, int target, Set<String> gateSides, List<List<Piece>> levels) {
    }

    private static Planned planned(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        List<WallLevel> chain = chain(ctx, md);
        int target = targetIndex(md, chain);
        boolean anyGate = false;
        boolean[] gate = new boolean[Math.max(0, target + 1)];
        for (int i = 0; i <= target; i++) {
            gate[i] = hasTemplate(ctx, md, inv, BuildingType.GATE, chain.get(i));
            anyGate |= gate[i];
        }
        Set<String> gateSides = anyGate ? chooseGates(inv, md) : Set.of();
        List<List<Piece>> levels = new ArrayList<>();
        for (int i = 0; i <= target; i++) levels.add(cachedPlan(inv, gateSides, chain.get(i), gate[i]));
        return new Planned(chain, target, gateSides, levels);
    }

    /**
     * Saved data of the old wall (basic and better wall) to the levels: the basic pieces become the first level,
     * the better ones the second (or the first, if there is only one); the style "chunk wall" becomes the chosen
     * second level, "reinforced after danger" one level more in AUTO.
     */
    private static void migrate(CompoundTag md, CompoundTag builds, List<WallLevel> chain) {
        if (md.getBoolean("wallUpgrade")) {
            md.putInt("wallAuto", Math.max(1, md.getInt("wallAuto")));
            md.remove("wallUpgrade");
        }
        if (getStyle(md) == STYLE_LEGACY_CHUNK && !chain.isEmpty()) {
            md.putInt("wallStyle", STYLE_LEVEL);
            md.putString("wallTarget", chain.get(Math.min(1, chain.size() - 1)).key());
        }
        if (md.getInt("wallKeys") >= KEYS_VERSION || chain.isEmpty()) return;
        String first = chain.get(0).key();
        String second = chain.get(Math.min(1, chain.size() - 1)).key();
        CompoundTag walls = md.getCompound("walls");
        CompoundTag moved = new CompoundTag();
        Map<String, String> renamed = new HashMap<>();
        for (String key : walls.getAllKeys()) {
            if (key.indexOf('@') >= 0) {
                if (!moved.contains(key)) moved.put(key, walls.getCompound(key));
                continue;
            }
            String[] parts = key.split(":");
            String newKey;
            boolean better = false;
            if (parts.length == 2) newKey = key + ":g@" + first;
            else if (parts.length == 3) {
                String rest = parts[2];
                better = rest.startsWith("c");
                if (better) rest = rest.substring(1);
                newKey = parts[0] + ":" + parts[1] + ":" + rest + "@" + (better ? second : first);
            }
            else continue;
            renamed.put(key, newKey);
            // the better piece wins where both end on the same level
            if (moved.contains(newKey) && !better) continue;
            moved.put(newKey, walls.getCompound(key));
        }
        md.put("walls", moved);
        // running builds hold the keys of their pieces
        for (String id : builds.getAllKeys()) {
            CompoundTag build = builds.getCompound(id);
            if (!build.getString("type").equals("wall")) continue;
            StringBuilder keys = new StringBuilder();
            for (String key : build.getString("piece").split(";")) {
                if (keys.length() > 0) keys.append(';');
                keys.append(renamed.getOrDefault(key, key));
            }
            build.putString("piece", keys.toString());
            builds.put(id, build);
        }
        md.putInt("wallKeys", KEYS_VERSION);
    }

    // ------------------------------------------------------------------ build list entry

    /**
     * Status of the wall for the build list. Starts the next piece if {@code mayStart}, also while others are built.
     * The Governor asks again while there is room for build areas.
     */
    public static CompoundTag next(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds,
                                   @Nullable String startReason, boolean mayStart, Map<Item, Integer> needs) {
        CompoundTag status = new CompoundTag();
        status.putString("type", "wall");
        int style = getStyle(md);
        if (style == STYLE_OFF) {
            // no wall, no gates: no ways are led to them
            md.remove("gateKeys");
            return state(status, GovernorProduction.STATE_IMPOSSIBLE, "wall_off", "");
        }
        List<WallLevel> chain = chain(ctx, md);
        migrate(md, builds, chain);
        // no template for a base piece of any level: no wall at all
        if (chain.isEmpty()) {
            md.remove("gateKeys");
            boolean off = false;
            for (String slot : md.getCompound("templates").getAllKeys()) {
                if (TemplateSlot.type(slot) == BuildingType.WALL_BASE && GovernorProduction.templateOff(md, slot)) off = true;
            }
            return state(status, GovernorProduction.STATE_IMPOSSIBLE, off ? "template_none" : "no_template", "");
        }
        checkDanger(inv, md);

        Planned planned = planned(ctx, md, inv);
        // where the gates are: the road planner leads ways to them, the plan tab shows them
        ListTag gateKeys = new ListTag();
        for (String gate : planned.gateSides()) gateKeys.add(net.minecraft.nbt.StringTag.valueOf(gate));
        md.put("gateKeys", gateKeys);
        CompoundTag walls = md.getCompound("walls");
        markObsolete(walls, places(planned));
        markReplaced(walls);
        recheckWater(walls, ctx.getDay());
        md.put("walls", walls);

        // the old wall inside the claim goes first, one piece after another
        CompoundTag removal = nextRemoval(ctx, md, inv, builds, walls, status, startReason, mayStart);
        if (removal != null) return removal;

        // the lowest level not yet finished: level by level, each over the one before
        List<Piece> plan = null;
        WallLevel current = null;
        int built = 0;
        for (int i = 0; i <= planned.target(); i++) {
            List<Piece> pieces = planned.levels().get(i);
            int done = 0;
            for (Piece piece : pieces) {
                int s = walls.getCompound(piece.key()).getInt("state");
                // a higher level standing there already (the old better wall, a level the player chose lower): done
                if (s == BUILT || s == REPLACED || s == WATER || coveredByHigher(walls, piece)) done++;
            }
            if (done < pieces.size()) {
                plan = new ArrayList<>(pieces);
                current = planned.chain().get(i);
                built = done;
                break;
            }
        }
        if (plan == null) return state(status, GovernorProduction.STATE_DONE, "done", "");
        String progress = levelName(current) + " " + built + "/" + plan.size();
        boolean building = isBuilding(walls);
        if (startReason != null || !mayStart) {
            if (building) return state(status, GovernorProduction.STATE_BUILDING, "wall_building", progress);
            if (startReason != null) return state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
            return state(status, GovernorProduction.STATE_WAITING, "wall_later", progress);
        }

        // village houses in the way of the wall are taken away first
        CompoundTag clearing = VillageHouses.next(ctx, md, inv, builds, status, true, needs);
        if (clearing != null) return clearing;

        // closest pieces to the storage first, the pieces of a side in their order
        BlockPos anchor = inv.anchor();
        plan.sort(Comparator.comparingDouble((Piece p) -> p.chunk().getMiddleBlockPosition(anchor.getY()).distSqr(anchor))
                .thenComparingInt(p -> p.side().get2DDataValue()).thenComparingInt(Piece::segment));
        // nothing could be tried now (every piece left waits a few days after it found no place): say that, not
        // "no template"
        String reason = "wall_retry";
        String arg = "";
        int tried = 0;
        for (Piece piece : plan) {
            CompoundTag entry = walls.getCompound(piece.key());
            if (entry.getInt("state") != PLANNED) continue;
            if (entry.getLong("skipUntil") > ctx.getDay()) continue;
            if (coveredByHigher(walls, piece)) continue;
            if (tried++ >= PIECES_TRIED_PER_PLANNING) break;

            List<Part> parts = new ArrayList<>();
            Slice slice = null;
            Integer baseY = null;
            if (piece.kind() == Kind.GATE) {
                Strip strip = gateStrip(ctx, md, inv, piece.level());
                if (strip == null) {
                    reason = "no_template";
                    continue;
                }
                slice = cutGate(piece, strip, 0, strip.length() - 1);
                Integer lower = lowerY(walls, piece);
                if (slice != null && onWater(inv, slice, ownColumns(walls, List.of(piece)))) {
                    markWater(md, walls, piece, ctx.getDay());
                    continue;
                }
                baseY = slice == null ? null : groundLevel(inv, slice, slice.nbt().getInt("height"), ownColumns(walls, List.of(piece)), MAX_HEIGHT_DIFFERENCE);
                // over the gate of the level before: on its height, so only what is new is built
                if (baseY != null) baseY = lower != null ? lower : besideNeighbours(walls, Set.of(piece.key()), slice, baseY);
                if (baseY != null) parts.add(new Part(piece.key(), slice.nbt(), slice.corner().atY(baseY), slice.facing()));
            }
            else {
                Shape shape = shapeFor(ctx, md, inv, piece);
                if (shape == null) {
                    reason = "no_template";
                    continue;
                }
                int height = shape.nbt().getInt("height");
                // the base pieces of a side in one order if they are all to build and the ground is flat
                List<Piece> group = side(plan, walls, piece, ctx.getDay());
                // over a lower level: together only when its pieces all stand on one height, then on that height
                Integer groupLower = null;
                if (group.size() > 1) {
                    Set<Integer> lowers = new HashSet<>();
                    for (Piece member : group) lowers.add(lowerY(walls, member));
                    if (lowers.size() > 1) group = List.of(piece);
                    else groupLower = lowers.iterator().next();
                }
                if (group.size() > 1) {
                    List<Slice> slices = new ArrayList<>();
                    for (Piece member : group) {
                        Slice s = place(member, shape);
                        if (s == null) break;
                        // a piece on the water: not in one go, each piece alone (the water ones are not built)
                        if (onWater(inv, s, ownColumns(walls, List.of(member)))) break;
                        slices.add(s);
                    }
                    slice = slices.size() == group.size() ? join(slices) : null;
                    baseY = slice == null ? null : groundLevel(inv, slice, height, ownColumns(walls, group), MERGE_HEIGHT_DIFFERENCE);
                    if (baseY != null) {
                        Set<String> keys = new HashSet<>();
                        for (Piece member : group) keys.add(member.key());
                        baseY = groupLower != null ? groupLower : besideNeighbours(walls, keys, slice, baseY);
                        for (int i = 0; i < group.size(); i++) {
                            Slice s = slices.get(i);
                            parts.add(new Part(group.get(i).key(), s.nbt(), s.corner().atY(baseY), s.facing()));
                        }
                    }
                }
                if (baseY == null) {
                    parts.clear();
                    slice = place(piece, shape);
                    Map<Long, Integer> own = ownColumns(walls, List.of(piece));
                    Integer lower = lowerY(walls, piece);
                    // the coast: the water is the border, no wall in it
                    if (slice != null && onWater(inv, slice, own)) {
                        markWater(md, walls, piece, ctx.getDay());
                        continue;
                    }
                    baseY = slice == null ? null : groundLevel(inv, slice, height, own, MAX_HEIGHT_DIFFERENCE);
                    // over the piece of the level before: on its height, so only what is new is built
                    if (baseY != null) baseY = lower != null ? lower : besideNeighbours(walls, Set.of(piece.key()), slice, baseY);
                    if (baseY != null) parts.add(new Part(piece.key(), slice.nbt(), slice.corner().atY(baseY), slice.facing()));
                }
            }
            if (slice == null || baseY == null) {
                // something stands there (a house, a work area) or it is too steep: try this piece again in a few days.
                // A house of the village is taken away, then the piece is tried again right after
                entry.putLong("skipUntil", ctx.getDay() + 3);
                walls.put(piece.key(), entry);
                md.put("walls", walls);
                if (slice != null && markHouses(ctx, md, inv, piece, slice)) reason = "wall_clearing";
                else if (!reason.equals("wall_clearing")) reason = "no_site";
                continue;
            }
            Map<Item, Integer> missing = new LinkedHashMap<>();
            String[] cost = GovernorProduction.costProblem(ctx, inv.level, slice.nbt(), inv, missing);
            if (cost != null) {
                for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
                return blocked(status, building, progress, cost[0], cost[1]);
            }
            BlockPos origin = slice.corner().atY(baseY);
            // the Governor marks out the site himself
            if (!GovernorWalk.ready(ctx, origin)) return blocked(status, building, progress, GovernorWalk.WALKING, "");
            BuildArea area = GovernorProduction.createArea(inv.level, ctx, inv, slice.width(), slice.nbt().getInt("height"), slice.depth(), slice.nbt(), false, true);
            String[] unpaid = start(ctx, md, inv, builds, walls, parts, origin, slice.facing(), area, true);
            if (unpaid != null) return blocked(status, building, progress, unpaid[0], unpaid[1]);
            GovernorProduction.addEvent(md, Component.translatable("chat.workers.governor.wall_started",
                    origin.getX(), origin.getY(), origin.getZ()));
            status.putBoolean("started", true);
            return state(status, GovernorProduction.STATE_BUILDING, "wall_building", progress);
        }
        return blocked(status, building, progress, reason, arg);
    }

    /** A piece on the coast: not built, the water is the border. */
    private static void markWater(CompoundTag md, CompoundTag walls, Piece piece, long day) {
        CompoundTag entry = walls.getCompound(piece.key());
        entry.putInt("state", WATER);
        entry.putLong("waterDay", day);
        entry.remove("skipUntil");
        walls.put(piece.key(), entry);
        md.put("walls", walls);
    }

    /** Coast pieces are looked at again after a while: the player may have filled the water. */
    private static void recheckWater(CompoundTag walls, long day) {
        for (String key : walls.getAllKeys()) {
            CompoundTag entry = walls.getCompound(key);
            if (entry.getInt("state") != WATER || day - entry.getLong("waterDay") < WATER_RECHECK_DAYS) continue;
            entry.putInt("state", PLANNED);
            entry.remove("waterDay");
            walls.put(key, entry);
        }
    }

    /** Notes the village houses on the footprint of the slice to be taken away. */
    private static boolean markHouses(GovernorContext ctx, CompoundTag md, ClaimInventory inv, Piece piece, Slice slice) {
        BlockPos corner = slice.corner();
        BlockPos far = corner.relative(slice.facing(), slice.depth() - 1).relative(slice.facing().getClockWise(), slice.width() - 1);
        return VillageHouses.markBlocking(ctx, md, inv, piece.key(),
                Math.min(corner.getX(), far.getX()), Math.min(corner.getZ(), far.getZ()),
                Math.max(corner.getX(), far.getX()), Math.max(corner.getZ(), far.getZ()));
    }

    /** The pieces were blocked by a village house that is gone now: they are tried again with the next planning. */
    public static void retry(CompoundTag md, String pieceKeys) {
        CompoundTag walls = md.getCompound("walls");
        for (String key : pieceKeys.split(";")) {
            CompoundTag entry = walls.getCompound(key);
            if (entry.isEmpty()) continue;
            entry.remove("skipUntil");
            walls.put(key, entry);
        }
        md.put("walls", walls);
    }

    /** No further piece: still "building" while other pieces are built, the needs are noted anyway. */
    private static CompoundTag blocked(CompoundTag status, boolean building, String progress, String reason, String arg) {
        if (building) return state(status, GovernorProduction.STATE_BUILDING, "wall_building", progress);
        return state(status, GovernorProduction.STATE_BLOCKED, reason, arg);
    }

    /** The base pieces of the side of this piece, if all of them are still to build; else only the piece. */
    private static List<Piece> side(List<Piece> plan, CompoundTag walls, Piece piece, long day) {
        if (piece.kind() != Kind.BASE) return List.of(piece);
        List<Piece> group = new ArrayList<>();
        for (Piece other : plan) {
            if (other.kind() != Kind.BASE || !other.chunk().equals(piece.chunk()) || !other.sides().equals(piece.sides())) continue;
            CompoundTag entry = walls.getCompound(other.key());
            if (entry.getInt("state") != PLANNED || entry.getLong("skipUntil") > day) return List.of(piece);
            group.add(other);
        }
        group.sort(Comparator.comparingInt(Piece::segment));
        return group;
    }

    /**
     * A siege of the claim or a raid near it: in style AUTO the wall is built one level higher, once per danger
     * (when it begins).
     */
    private static void checkDanger(ClaimInventory inv, CompoundTag md) {
        boolean danger = inv.claim.isUnderSiege || inv.level.getRaidAt(inv.anchor()) != null;
        boolean before = md.getBoolean("wallDanger");
        md.putBoolean("wallDanger", danger);
        if (!danger || before) return;
        md.putInt("wallAuto", md.getInt("wallAuto") + 1);
        if (getStyle(md) == STYLE_AUTO) {
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.wall_upgrade",
                    "The claim is in danger: the wall will be reinforced."));
        }
    }

    /** "wooden 1" for the status. */
    private static String levelName(WallLevel level) {
        return level.material() + " " + level.number();
    }

    /**
     * Pieces under a built or building piece of a higher level on the same place are replaced (no repair, no new
     * build). If that piece is gone again (cancelled), they are built pieces again and the repair fixes what is
     * missing.
     */
    private static void markReplaced(CompoundTag walls) {
        Map<String, List<String>> byPlace = new HashMap<>();
        for (String key : walls.getAllKeys()) {
            if (levelOf(key) != null) byPlace.computeIfAbsent(placeOf(key), k -> new ArrayList<>()).add(key);
        }
        for (List<String> keys : byPlace.values()) {
            for (String key : keys) {
                WallLevel level = levelOf(key);
                boolean covered = false;
                for (String other : keys) {
                    if (other.equals(key) || WallLevel.ORDER.compare(levelOf(other), level) <= 0) continue;
                    int s = walls.getCompound(other).getInt("state");
                    if (s == BUILT || s == BUILDING) covered = true;
                }
                CompoundTag entry = walls.getCompound(key);
                int state = entry.getInt("state");
                if (covered && state != REPLACED) {
                    // a piece that is still being built goes on, the higher one comes over it later; an old piece to
                    // take away or being taken away stays that
                    if (state == BUILDING || state == REMOVE || state == REMOVING) continue;
                    entry.putInt("state", REPLACED);
                    walls.put(key, entry);
                }
                else if (!covered && state == REPLACED) {
                    entry.putInt("state", entry.contains("nbt") ? BUILT : PLANNED);
                    walls.put(key, entry);
                }
            }
        }
    }

    /**
     * The y of the highest piece of a lower level on the place of this one (built, replaced or being built), null
     * if there is none: a higher level is built over it on the same height.
     */
    @Nullable
    private static Integer lowerY(CompoundTag walls, Piece piece) {
        CompoundTag lower = lowerEntry(walls, piece);
        return lower == null ? null : BlockPos.of(lower.getLong("origin")).getY();
    }

    /** A piece of a higher level stands or is being built on the place of this one: this one is not built. */
    private static boolean coveredByHigher(CompoundTag walls, Piece piece) {
        String place = piece.place();
        for (String key : walls.getAllKeys()) {
            if (!placeOf(key).equals(place)) continue;
            WallLevel level = levelOf(key);
            if (level == null || WallLevel.ORDER.compare(level, piece.level()) <= 0) continue;
            int s = walls.getCompound(key).getInt("state");
            if (s == BUILT || s == BUILDING) return true;
        }
        return false;
    }

    @Nullable
    private static CompoundTag lowerEntry(CompoundTag walls, Piece piece) {
        String place = piece.place();
        CompoundTag best = null;
        WallLevel bestLevel = null;
        for (String key : walls.getAllKeys()) {
            if (!placeOf(key).equals(place)) continue;
            WallLevel level = levelOf(key);
            if (level == null || WallLevel.ORDER.compare(level, piece.level()) >= 0) continue;
            CompoundTag entry = walls.getCompound(key);
            int s = entry.getInt("state");
            if (s != BUILT && s != REPLACED && s != BUILDING) continue;
            if (!entry.contains("origin") || !entry.contains("nbt")) continue;
            if (bestLevel == null || WallLevel.ORDER.compare(level, bestLevel) > 0) {
                best = entry;
                bestLevel = level;
            }
        }
        return best;
    }

    /** The pieces of one level, from the cache while the claimed chunks and the gates stay the same. */
    private static List<Piece> cachedPlan(ClaimInventory inv, Set<String> gateSides, WallLevel level, boolean gates) {
        long key = inv.claim.getClaimedChunks().size() * 4L + (gates ? 2 : 0);
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) key += chunk.toLong() * 31;
        key = key * 31 + new TreeSet<>(gateSides).hashCode();
        String id = inv.claim.getUUID() + ":" + level.key();
        CachedPlan known = PLANS.get(id);
        if (known != null && known.key() == key) return new ArrayList<>(known.pieces());
        List<Piece> pieces = plan(inv, gates ? gateSides : Set.of(), gateSides, level);
        PLANS.put(id, new CachedPlan(key, List.copyOf(pieces)));
        return new ArrayList<>(pieces);
    }

    /** The places of all pieces of the planned levels. */
    private static Set<String> places(Planned planned) {
        Set<String> places = new HashSet<>();
        for (List<Piece> pieces : planned.levels()) for (Piece piece : pieces) places.add(piece.place());
        return places;
    }

    /**
     * The status while old pieces inside the claim are taken away, null if there are none. Starts the next removal:
     * a build area with only the ground row of the piece, everything above it (the height of the piece and a bit)
     * is cleared.
     */
    /** The places of the pieces on the border of the claim now. */
    private static Set<String> borderPlaces(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        return places(planned(ctx, md, inv));
    }

    /**
     * Pieces that are no longer on the border (the claim grew): what was built is taken away (never repaired),
     * the rest is forgotten. A piece still being built is taken away when it is finished.
     */
    private static void markObsolete(CompoundTag walls, Set<String> places) {
        for (String key : new HashSet<>(walls.getAllKeys())) {
            // on the border: kept, also a level higher than the one built now (the player chose a lower one)
            if (places.contains(placeOf(key))) continue;
            CompoundTag entry = walls.getCompound(key);
            int s = entry.getInt("state");
            if (s == BUILDING || s == REMOVE || s == REMOVING) continue;
            if (s == BUILT && !entry.getCompound("nbt").isEmpty()) {
                entry.putInt("state", REMOVE);
                walls.put(key, entry);
            }
            else walls.remove(key);
        }
    }

    @Nullable
    private static CompoundTag nextRemoval(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds, CompoundTag walls,
                                           CompoundTag status, @Nullable String startReason, boolean mayStart) {
        List<String> open = new ArrayList<>();
        for (String key : walls.getAllKeys()) {
            int s = walls.getCompound(key).getInt("state");
            if (s == REMOVING) return state(status, GovernorProduction.STATE_BUILDING, "wall_removing", "");
            if (s == REMOVE) open.add(key);
        }
        if (open.isEmpty()) return null;
        if (startReason != null) return state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
        if (!mayStart) return state(status, GovernorProduction.STATE_WAITING, "wall_removing", "");

        Collections.sort(open);
        for (String key : open) {
            CompoundTag entry = walls.getCompound(key);
            CompoundTag nbt = entry.getCompound("nbt");
            BlockPos origin = BlockPos.of(entry.getLong("origin"));
            Direction facing = Direction.from2DDataValue(entry.getInt("facing"));
            if (!inv.level.isLoaded(origin)) continue;
            // the Governor marks out the site himself
            if (!GovernorWalk.ready(ctx, origin)) return state(status, GovernorProduction.STATE_WAITING, GovernorWalk.WALKING, "");

            int clear = nbt.getInt("height") + REMOVE_EXTRA;
            CompoundTag ground = groundRow(nbt);
            BuildArea area = GovernorProduction.createArea(inv.level, ctx, inv, nbt.getInt("width"), 1 + clear, nbt.getInt("depth"), ground, false, true);
            area.clearHeight = clear;
            area.setFoundation(true);
            GovernorProduction.startBuild(inv.level, area, origin, facing);
            String[] unpaid = GovernorProduction.payStarted(ctx, area);
            if (unpaid != null) return state(status, GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);

            entry.putInt("state", REMOVING);
            walls.put(key, entry);
            md.put("walls", walls);
            CompoundTag build = new CompoundTag();
            build.putString("type", "wall");
            build.putString("piece", key);
            build.putLong("day", ctx.getDay());
            builds.put(area.getUUID().toString(), build);
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.wall_removed",
                    "The old wall at %s, %s, %s is taken away, the claim grew", origin.getX(), origin.getY(), origin.getZ()));
            status.putBoolean("started", true);
            return state(status, GovernorProduction.STATE_BUILDING, "wall_removing", "");
        }
        return state(status, GovernorProduction.STATE_WAITING, "not_loaded", "");
    }

    /**
     * The ground row (y = 0) of a piece, as natural ground: what the wall stood on stays, a built block there becomes
     * dirt. Height 1, the removal clears above it.
     */
    private static CompoundTag groundRow(CompoundTag nbt) {
        CompoundTag out = new CompoundTag();
        out.putInt("width", nbt.getInt("width"));
        out.putInt("depth", nbt.getInt("depth"));
        out.putInt("height", 1);
        out.putString("facing", nbt.getString("facing"));
        ListTag blocks = new ListTag();
        CompoundTag dirt = NbtUtils.writeBlockState(net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState());
        for (Tag t : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) t;
            if (block.getInt("y") != 0) continue;
            BlockState state = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), block.getCompound("state"));
            if (state.isAir()) continue;
            CompoundTag copy = block.copy();
            if (!SiteFinder.isNaturalGround(state)) {
                copy.put("state", dirt.copy());
                copy.putString("block", "minecraft:dirt");
            }
            blocks.add(copy);
        }
        out.put("blocks", blocks);
        return out;
    }

    private static boolean isBuilding(CompoundTag walls) {
        for (String key : walls.getAllKeys()) if (walls.getCompound(key).getInt("state") == BUILDING) return true;
        return false;
    }

    private static CompoundTag state(CompoundTag status, int state, String reason, String arg) {
        status.putInt("state", state);
        status.putString("reason", reason);
        status.putString("arg", arg);
        return status;
    }

    /** Called when a wall build is finished (or removed). A build of a whole side holds the keys of its pieces. */
    /** A piece that is taken away (the claim grew), no new piece of the wall. */
    static boolean isRemoving(CompoundTag entry) {
        int state = entry.getInt("state");
        return state == REMOVE || state == REMOVING;
    }

    public static void onFinished(CompoundTag md, String pieceKeys) {
        CompoundTag walls = md.getCompound("walls");
        for (String key : pieceKeys.split(";")) {
            CompoundTag entry = walls.getCompound(key);
            if (entry.isEmpty()) continue;
            // an old piece is taken away: gone
            if (entry.getInt("state") == REMOVING) {
                walls.remove(key);
                continue;
            }
            entry.putInt("state", BUILT);
            walls.put(key, entry);
        }
        md.put("walls", walls);
    }

    // ------------------------------------------------------------------ repair

    /**
     * Checks one built piece per day. If blocks are missing, the piece is built again on the same place
     * (the build area only places what is missing) and this comes before every other building.
     * @return true if a repair was started
     */
    public static boolean startRepair(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds) {
        CompoundTag walls = md.getCompound("walls");
        // old pieces inside a grown claim are not repaired, they are taken away
        // without a chain (no templates found) nothing is on the border: nothing is marked to take away then
        Set<String> places = borderPlaces(ctx, md, inv);
        if (!places.isEmpty()) markObsolete(walls, places);
        md.put("walls", walls);
        List<String> builtKeys = new ArrayList<>();
        for (String key : walls.getAllKeys()) {
            CompoundTag entry = walls.getCompound(key);
            if (entry.getInt("state") == BUILT && !entry.getCompound("nbt").isEmpty()) builtKeys.add(key);
        }
        if (builtKeys.isEmpty() || isBuilding(walls)) return false;
        Collections.sort(builtKeys);
        int index = Math.floorMod(md.getInt("wallCheckIndex"), builtKeys.size());
        md.putInt("wallCheckIndex", index + 1);

        String key = builtKeys.get(index);
        CompoundTag entry = walls.getCompound(key);
        CompoundTag nbt = entry.getCompound("nbt");
        BlockPos origin = BlockPos.of(entry.getLong("origin"));
        Direction facing = Direction.from2DDataValue(entry.getInt("facing"));
        if (!inv.level.isLoaded(origin)) return false;

        int missing = countMissing(inv.level, nbt, origin, facing);
        if (missing <= 0) return false;
        // the Governor marks out the site himself; the piece is checked again when he is there
        if (!GovernorWalk.ready(ctx, origin)) {
            md.putInt("wallCheckIndex", index);
            return false;
        }

        BuildArea area = GovernorProduction.createArea(inv.level, ctx, inv, nbt.getInt("width"), nbt.getInt("height"), nbt.getInt("depth"), nbt, false, false);
        // CURRENCY: only the missing blocks are paid; without the money the repair waits for the next day
        if (start(ctx, md, inv, builds, walls, List.of(new Part(key, nbt, origin, facing)), origin, facing, area, false) != null) return false;
        GovernorProduction.addEvent(md, Component.translatable("chat.workers.governor.wall_repair", missing, origin.getX(), origin.getY(), origin.getZ()));
        return true;
    }

    /** Blocks of the piece that are gone (air where the template has a block). */
    private static int countMissing(ServerLevel level, CompoundTag nbt, BlockPos origin, Direction facing) {
        int width = nbt.getInt("width");
        Direction right = facing.getClockWise();
        int missing = 0;
        for (Tag t : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) t;
            BlockState state = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), block.getCompound("state"));
            if (state.isAir()) continue;
            BlockPos pos = origin.relative(facing, block.getInt("z")).relative(right, width - 1 - block.getInt("x")).above(block.getInt("y"));
            if (level.getBlockState(pos).isAir()) missing++;
        }
        return missing;
    }

    /** Starts the build and pays it in CURRENCY mode. @return null if started, else {reason, arg} (the build is removed) */
    @Nullable
    private static String[] start(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds, CompoundTag walls,
                                  List<Part> parts, BlockPos origin, Direction facing, BuildArea area, boolean foundation) {
        area.setFoundation(foundation);
        // a puddle under the piece is filled, no water stays under the wall
        area.setFillWater(true);
        GovernorProduction.startBuild(inv.level, area, origin, facing);
        String[] unpaid = GovernorProduction.payStarted(ctx, area);
        if (unpaid != null) return unpaid;

        StringBuilder keys = new StringBuilder();
        for (Part part : parts) {
            CompoundTag entry = walls.getCompound(part.key());
            entry.putInt("state", BUILDING);
            if (!foundation) entry.putBoolean("wasBuilt", true);
            entry.putLong("origin", part.origin().asLong());
            entry.putInt("facing", part.facing().get2DDataValue());
            entry.put("nbt", part.nbt());
            walls.put(part.key(), entry);
            if (keys.length() > 0) keys.append(';');
            keys.append(part.key());
        }
        md.put("walls", walls);

        CompoundTag build = new CompoundTag();
        build.putString("type", "wall");
        build.putString("piece", keys.toString());
        build.putLong("day", ctx.getDay());
        builds.put(area.getUUID().toString(), build);
        return null;
    }

    /** A wall build area was removed without being finished: plan its pieces again. */
    public static void onCancelled(CompoundTag md, String pieceKeys) {
        CompoundTag walls = md.getCompound("walls");
        for (String key : pieceKeys.split(";")) {
            CompoundTag entry = walls.getCompound(key);
            // the removal was stopped: it is taken away again
            if (entry.getInt("state") == REMOVING) {
                entry.putInt("state", REMOVE);
                walls.put(key, entry);
                continue;
            }
            if (entry.getInt("state") != BUILDING) continue;
            entry.putInt("state", entry.contains("nbt") && entry.getBoolean("wasBuilt") ? BUILT : PLANNED);
            walls.put(key, entry);
        }
        md.put("walls", walls);
    }

    // ------------------------------------------------------------------ plan

    // ------------------------------------------------------------------ plan

    /**
     * All pieces along the border of the claim. Per chunk side four places of 4 blocks: the north and south rows
     * take a corner where the claim turns, the west and east rows leave that place out. Where the claim goes in,
     * the chunk inside the turn gets a corner too. The chunk sides of {@code gateSides} get a gate instead; a level
     * without a gate template leaves them open ({@code allGates}: the gates of all levels, no corner next to them).
     */
    private static List<Piece> plan(ClaimInventory inv, Set<String> gateSides, Set<String> allGates, WallLevel level) {
        Map<Direction, List<ChunkPos>> bySide = new EnumMap<>(Direction.class);
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            for (Direction side : Direction.Plane.HORIZONTAL) {
                if (!inv.containsChunk(chunk.x + side.getStepX(), chunk.z + side.getStepZ())) {
                    bySide.computeIfAbsent(side, s -> new ArrayList<>()).add(chunk);
                }
            }
        }
        List<Piece> pieces = new ArrayList<>();
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            for (Direction side : Direction.Plane.HORIZONTAL) {
                if (inv.containsChunk(chunk.x + side.getStepX(), chunk.z + side.getStepZ())) continue;
                if (allGates.contains(chunk.toLong() + ":" + side)) {
                    if (gateSides.contains(chunk.toLong() + ":" + side)) pieces.add(new Piece(chunk, Kind.GATE, EnumSet.of(side), -1, level));
                    continue;
                }
                boolean xRow = side == Direction.NORTH || side == Direction.SOUTH;
                // the ends of the row: west and east for a north/south row, north and south for a west/east row
                Direction startEnd = xRow ? Direction.WEST : Direction.NORTH;
                Direction endEnd = xRow ? Direction.EAST : Direction.SOUTH;
                for (int segment = 0; segment < CHUNK / PIECE; segment++) {
                    Direction end = segment == 0 ? startEnd : segment == CHUNK / PIECE - 1 ? endEnd : null;
                    boolean turn = end != null && !inv.containsChunk(chunk.x + end.getStepX(), chunk.z + end.getStepZ());
                    if (!turn) {
                        pieces.add(new Piece(chunk, Kind.BASE, EnumSet.of(side), segment, level));
                        continue;
                    }
                    // the corner belongs to the north or south row, not where a gate stands
                    if (!xRow || allGates.contains(chunk.toLong() + ":" + end)) continue;
                    pieces.add(new Piece(chunk, Kind.CORNER, EnumSet.of(side, end), -1, level));
                }
            }
            // inner corners: both neighbours belong to the claim, the chunk between them on the diagonal does not
            for (Direction ns : new Direction[]{Direction.NORTH, Direction.SOUTH}) {
                for (Direction ew : new Direction[]{Direction.WEST, Direction.EAST}) {
                    if (!inv.containsChunk(chunk.x + ns.getStepX(), chunk.z + ns.getStepZ())) continue;
                    if (!inv.containsChunk(chunk.x + ew.getStepX(), chunk.z + ew.getStepZ())) continue;
                    if (inv.containsChunk(chunk.x + ew.getStepX(), chunk.z + ns.getStepZ())) continue;
                    pieces.add(new Piece(chunk, Kind.INNER, EnumSet.of(ns, ew), -1, level));
                }
            }
        }
        return pieces;
    }

    // ------------------------------------------------------------------ gates

    /** A road tile this close to the side (blocks) puts the Governor's gate of that side there. */
    private static final int GATE_ROAD_REACH = 32;

    /** The outer chunk sides of the claim per direction, sorted along the side. */
    private static Map<Direction, List<ChunkPos>> borderSides(ClaimInventory inv) {
        Map<Direction, List<ChunkPos>> bySide = new EnumMap<>(Direction.class);
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            for (Direction side : Direction.Plane.HORIZONTAL) {
                if (!inv.containsChunk(chunk.x + side.getStepX(), chunk.z + side.getStepZ())) {
                    bySide.computeIfAbsent(side, s -> new ArrayList<>()).add(chunk);
                }
            }
        }
        for (Map.Entry<Direction, List<ChunkPos>> entry : bySide.entrySet()) {
            Direction along = entry.getKey().getClockWise();
            entry.getValue().sort(Comparator.comparingInt(c -> c.x * along.getStepX() + c.z * along.getStepZ()));
        }
        return bySide;
    }

    /**
     * The chunk sides that get a gate ("chunkLong:side"): the player's gates, and on every side of the claim
     * without one of his (and that he did not clear of the Governor's gate) the Governor's gate: at the chunk where
     * a road comes nearest to the border, else in the middle of the side.
     */
    static Set<String> chooseGates(ClaimInventory inv, CompoundTag md) {
        Set<String> gates = new HashSet<>();
        Map<Direction, List<ChunkPos>> bySide = borderSides(inv);
        CompoundTag player = md.getCompound("playerGates");
        CompoundTag noAuto = md.getCompound("noAutoGate");
        CompoundTag autoGates = md.getCompound(AUTO_GATES);
        // one water check for all sides: a coast is flooded once, not once per chunk side
        SiteFinder.WaterBodies water = new SiteFinder.WaterBodies(inv.level);
        // the middles of the road tiles, parsed once (not once per chunk of the border)
        CompoundTag roads = md.getCompound("roads");
        List<double[]> roadMiddles = new ArrayList<>(roads.size());
        for (String key : roads.getAllKeys()) {
            if (roads.getInt(key) == RoadPlanner.SKIPPED) continue;
            long[] tile = RoadPlanner.parse(key);
            roadMiddles.add(new double[]{RoadPlanner.middle(tile[0]), RoadPlanner.middle(tile[1])});
        }
        for (Map.Entry<Direction, List<ChunkPos>> entry : bySide.entrySet()) {
            Direction side = entry.getKey();
            boolean own = false;
            for (ChunkPos chunk : entry.getValue()) {
                String key = chunk.toLong() + ":" + side;
                // a gate of the player that stands in the water now (or was placed before the check) is left out
                if (player.contains(key) && !gateOnWater(water, inv.level, chunk, side)) {
                    gates.add(key);
                    own = true;
                }
            }
            if (own || noAuto.contains(side.toString())) continue;
            // never on the water: of the dry chunk sides the one in the middle, else none on this side
            List<ChunkPos> dry = new ArrayList<>();
            for (ChunkPos chunk : entry.getValue()) {
                if (!gateOnWater(water, inv.level, chunk, side)) dry.add(chunk);
            }
            if (dry.isEmpty()) continue;
            // the gate chosen before stays where it is while it can: a road that comes nearer later must not move
            // it, else the wall built there is torn down for the gate (and the road to it)
            String kept = autoGates.getString(side.toString());
            ChunkPos keptChunk = null;
            if (!kept.isEmpty()) {
                try {
                    long pos = Long.parseLong(kept);
                    for (ChunkPos chunk : dry) if (chunk.toLong() == pos) keptChunk = chunk;
                } catch (NumberFormatException ignored) {
                }
            }
            if (keptChunk != null) {
                gates.add(keptChunk.toLong() + ":" + side);
                continue;
            }
            ChunkPos best = dry.get(dry.size() / 2);
            double bestDistance = (double) GATE_ROAD_REACH * GATE_ROAD_REACH;
            for (ChunkPos chunk : dry) {
                double[] mid = sideMiddle(chunk, side);
                for (double[] road : roadMiddles) {
                    double dx = road[0] - mid[0];
                    double dz = road[1] - mid[1];
                    double d = dx * dx + dz * dz;
                    if (d < bestDistance) {
                        bestDistance = d;
                        best = chunk;
                    }
                }
            }
            gates.add(best.toLong() + ":" + side);
            autoGates.putString(side.toString(), Long.toString(best.toLong()));
            md.put(AUTO_GATES, autoGates);
        }
        return gates;
    }

    /** md: the chunk of the Governor's gate per side of the claim ("north" -> chunk long), so it does not move. */
    private static final String AUTO_GATES = "autoGates";

    /** Columns along the side around the middle of the edge, and how far out and in, that the gate needs dry. */
    private static final int GATE_HALF_WIDTH = 4;
    private static final int GATE_OUTSIDE = 2;
    private static final int GATE_INSIDE = 3;

    /**
     * Would the gate of this chunk side stand in big water (river, lake, sea), or open onto it? Checks the middle
     * of the edge, a few blocks outside and inside. An unloaded chunk counts as dry (it is checked again later).
     */
    static boolean gateOnWater(ServerLevel level, ChunkPos chunk, Direction side) {
        return gateOnWater(new SiteFinder.WaterBodies(level), level, chunk, side);
    }

    /** Like {@link #gateOnWater(ServerLevel, ChunkPos, Direction)}, with a water check shared by several sides. */
    static boolean gateOnWater(SiteFinder.WaterBodies water, ServerLevel level, ChunkPos chunk, Direction side) {
        double[] mid = sideMiddle(chunk, side);
        int mx = Mth.floor(mid[0]);
        int mz = Mth.floor(mid[1]);
        Direction along = side.getClockWise();
        for (int a = -GATE_HALF_WIDTH; a <= GATE_HALF_WIDTH; a++) {
            // d > 0: outside the claim, d < 0: inside
            for (int d = -GATE_INSIDE; d <= GATE_OUTSIDE; d++) {
                int x = mx + along.getStepX() * a + side.getStepX() * d;
                int z = mz + along.getStepZ() * a + side.getStepZ() * d;
                if (!level.hasChunk(x >> 4, z >> 4)) return false;
                if (water.isBig(x, z)) return true;
            }
        }
        return false;
    }

    /** The middle of the outer edge of the chunk on that side (block coordinates). */
    static double[] sideMiddle(ChunkPos chunk, Direction side) {
        double x = chunk.getMinBlockX() + 8;
        double z = chunk.getMinBlockZ() + 8;
        x += side.getStepX() * 7.5;
        z += side.getStepZ() * 7.5;
        return new double[]{x, z};
    }

    /** Parses "chunkLong:side", null if it is not one. */
    @Nullable
    static Object[] parseGate(String key) {
        int colon = key.indexOf(':');
        if (colon <= 0) return null;
        try {
            ChunkPos chunk = new ChunkPos(Long.parseLong(key.substring(0, colon)));
            Direction side = Direction.byName(key.substring(colon + 1));
            if (side == null || side.getAxis().isVertical()) return null;
            return new Object[]{chunk, side};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The player places a gate on a chunk side of the border ("chunkLong:side"). It replaces the Governor's gate
     * of that side of the claim.
     * @return why not (chat.workers.governor.gate.*), null if it was placed
     */
    @Nullable
    static String placeGate(GovernorContext ctx, CompoundTag md, String arg) {
        Object[] gates = parseGate(arg);
        if (gates == null) return "invalid";
        ChunkPos chunk = (ChunkPos) gates[0];
        Direction side = (Direction) gates[1];
        // a gate is a part of the wall: without the wall there is none
        if (getStyle(md) == STYLE_OFF) return "wall_off";
        ClaimInventory inv = ClaimInventory.collect(ctx.getLevel(), ctx.getClaim(), ctx.getOwner());
        List<WallLevel> chain = chain(ctx, md);
        if (chain.isEmpty()) return "no_wall";
        if (!inv.containsChunk(chunk.x, chunk.z) || inv.containsChunk(chunk.x + side.getStepX(), chunk.z + side.getStepZ())) return "not_border";
        // no gate in the water or onto it
        if (gateOnWater(ctx.getLevel(), chunk, side)) return "water";
        boolean gate = false;
        for (WallLevel level : chain) gate |= hasTemplate(ctx, md, inv, BuildingType.GATE, level);
        if (!gate) return "no_template";
        CompoundTag player = md.getCompound("playerGates");
        player.putInt(chunk.toLong() + ":" + side, 1);
        md.put("playerGates", player);
        md.putBoolean("replan", true);
        return null;
    }

    /**
     * The player takes a gate away: his own goes; the Governor's gate of that side is not put again (until the
     * player places one there himself). The wall closes the place again.
     */
    static boolean removeGate(CompoundTag md, String arg) {
        Object[] gate = parseGate(arg);
        if (gate == null) return false;
        String key = ((ChunkPos) gate[0]).toLong() + ":" + gate[1];
        CompoundTag player = md.getCompound("playerGates");
        if (player.contains(key)) {
            player.remove(key);
            md.put("playerGates", player);
        } else {
            CompoundTag noAuto = md.getCompound("noAutoGate");
            noAuto.putInt(gate[1].toString(), 1);
            md.put("noAutoGate", noAuto);
        }
        md.putBoolean("replan", true);
        return true;
    }

    // ------------------------------------------------------------------ templates

    private static boolean hasTemplate(GovernorContext ctx, CompoundTag md, ClaimInventory inv, BuildingType type, WallLevel level) {
        return template(ctx, md, inv, type, level) != null;
    }

    /**
     * The template of a wall piece or gate of a level: the one chosen for the claim, else one of the server for the
     * biome of the claim, then one without a biome, then plains, then any other. Null if there is none or the
     * player switched it off.
     */
    @Nullable
    static TemplateInfo template(GovernorContext ctx, CompoundTag md, ClaimInventory inv, BuildingType type, WallLevel level) {
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return null;
        // the player's choice for the piece counts for every level; the X: none
        if (GovernorProduction.templateOff(md, type.getKey())) return null;
        TemplateInfo own = chosen(ctx, md, type);
        if (own != null) return own;
        String slot = TemplateSlot.ofLevel(type, level);
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        com.talhanation.workers.world.template.BiomeStyle style = GovernorProduction.styleOf(inv.level, inv);
        TemplateInfo best = null;
        int bestRank = Integer.MAX_VALUE;
        for (TemplateInfo info : index.getByType(type, faction)) {
            // of the server only templates named for this level
            if (!TemplateSlot.fits(info, slot) || WallLevel.ofFileName(info.name()) == null) continue;
            int rank = info.style() == style ? 0 : info.style() == null ? 1
                    : info.style() == com.talhanation.workers.world.template.BiomeStyle.PLAINS ? 2 : 3;
            if (rank < bestRank || rank == bestRank && best != null && info.path().compareTo(best.path()) < 0) {
                best = info;
                bestRank = rank;
            }
        }
        // the player's own wall (his base piece) and the server has no gate of its level: a gate of any level,
        // better than a wall without a way in (corners fall back to the base piece on their own)
        if (best == null && type == BuildingType.GATE && chosen(ctx, md, BuildingType.WALL_BASE) != null) {
            for (TemplateInfo info : index.getByType(type, faction)) {
                if (!info.isValid() || info.type() != type) continue;
                int rank = info.style() == style ? 0 : info.style() == null ? 1
                        : info.style() == com.talhanation.workers.world.template.BiomeStyle.PLAINS ? 2 : 3;
                if (rank < bestRank || rank == bestRank && best != null && info.path().compareTo(best.path()) < 0) {
                    best = info;
                    bestRank = rank;
                }
            }
        }
        return best;
    }

    /** The template of a level as a shape, null if there is none. */
    @Nullable
    private static Shape load(GovernorContext ctx, CompoundTag md, ClaimInventory inv, BuildingType type, WallLevel level, boolean corner) {
        TemplateInfo info = template(ctx, md, inv, type, level);
        CompoundTag nbt = info == null ? null : GovernorProduction.loadTemplate(info);
        return nbt == null ? null : shape(nbt, corner);
    }

    /**
     * The template for a base or corner piece of its level, null if there is none. A corner without its own takes
     * the base piece; an inner corner without its own the column of the corner where its walls meet.
     */
    @Nullable
    private static Shape shapeFor(GovernorContext ctx, CompoundTag md, ClaimInventory inv, Piece piece) {
        if (piece.kind() == Kind.INNER) {
            Shape inner = load(ctx, md, inv, BuildingType.WALL_INNER, piece.level(), true);
            if (inner != null) return inner;
            // without one: an outer corner would stand into the claim, only its column where the walls meet
            Shape outer = shapeFor(ctx, md, inv, new Piece(piece.chunk(), Kind.CORNER, piece.sides(), -1, piece.level()));
            return outer == null ? null : meetingColumn(outer);
        }
        if (piece.kind() == Kind.CORNER) {
            Shape corner = load(ctx, md, inv, BuildingType.WALL_CORNER, piece.level(), true);
            if (corner != null) return corner;
        }
        return load(ctx, md, inv, BuildingType.WALL_BASE, piece.level(), false);
    }

    /**
     * The wall edges of a piece: the edge with the most wall blocks on it, for a corner the two edges of the L
     * (the pair with the most). A 1x1 column becomes a row of 4.
     */
    private static Shape shape(CompoundTag nbt, boolean corner) {
        if (nbt.getInt("width") == 1 && nbt.getInt("depth") == 1) nbt = basicRow(nbt, PIECE);
        int width = nbt.getInt("width");
        int depth = nbt.getInt("depth");
        int[] counts = new int[4];
        for (Tag t : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) t;
            if (!isWallBlock(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), block.getCompound("state")))) continue;
            int x = block.getInt("x");
            int z = block.getInt("z");
            if (z == 0) counts[FRONT]++;
            if (z == depth - 1) counts[BACK]++;
            if (x == width - 1) counts[LEFT]++;
            if (x == 0) counts[RIGHT]++;
        }
        if (!corner) {
            int edge = FRONT;
            for (int e = 1; e < 4; e++) if (counts[e] > counts[edge]) edge = e;
            return new Shape(nbt, new int[]{edge});
        }
        int[] best = {FRONT, LEFT};
        for (int[] pair : new int[][]{{FRONT, RIGHT}, {BACK, LEFT}, {BACK, RIGHT}}) {
            if (counts[pair[0]] + counts[pair[1]] > counts[best[0]] + counts[best[1]]) best = pair;
        }
        return new Shape(nbt, best);
    }

    /**
     * The column of a piece where its two wall edges meet, alone in a piece of 4x4 with the front and the left edge as
     * wall edges. With one wall edge (a base piece) the column at the end of that edge.
     */
    private static Shape meetingColumn(Shape shape) {
        CompoundTag nbt = shape.nbt();
        int width = nbt.getInt("width");
        int depth = nbt.getInt("depth");
        int x;
        int z;
        if (shape.edges().length >= 2) {
            Set<Integer> edges = new HashSet<>();
            for (int edge : shape.edges()) edges.add(edge);
            x = edges.contains(LEFT) ? width - 1 : 0;
            z = edges.contains(FRONT) ? 0 : depth - 1;
        }
        else {
            int edge = shape.edges()[0];
            x = edge == RIGHT ? 0 : width - 1;
            z = edge == BACK ? depth - 1 : 0;
        }
        CompoundTag out = header(nbt, PIECE, PIECE);
        ListTag blocks = new ListTag();
        for (Tag t : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) t;
            if (block.getInt("x") != x || block.getInt("z") != z) continue;
            CompoundTag copy = block.copy();
            copy.putInt("x", PIECE - 1);
            copy.putInt("z", 0);
            blocks.add(copy);
        }
        out.put("blocks", blocks);
        return new Shape(out, new int[]{FRONT, LEFT});
    }

    /** The 1x1 column as an L of 4x4: along the front row and the left column. */
    private static CompoundTag cornerColumn(CompoundTag column) {
        CompoundTag out = header(column, PIECE, PIECE);
        ListTag blocks = new ListTag();
        for (int x = 0; x < PIECE; x++) copyColumn(column, blocks, x, 0);
        for (int z = 1; z < PIECE; z++) copyColumn(column, blocks, PIECE - 1, z);
        out.put("blocks", blocks);
        return out;
    }

    /** The strip of the gate template of the level, null if there is none. */
    @Nullable
    private static Strip gateStrip(GovernorContext ctx, CompoundTag md, ClaimInventory inv, WallLevel level) {
        TemplateInfo gate = template(ctx, md, inv, BuildingType.GATE, level);
        CompoundTag nbt = gate == null ? null : GovernorProduction.loadTemplate(gate);
        return nbt == null ? null : strip(nbt);
    }

    /**
     * The wall strip of a gate template: the edge with the most built blocks on it, and the rows from there inward
     * as long as they hold built blocks. The rest of the chunk in the template (its ground) is not built.
     * Only blocks above the lowest layer count: a path on the ground leading to the gate (through the whole chunk)
     * does not make the strip the whole chunk.
     */
    @Nullable
    private static Strip strip(CompoundTag nbt) {
        int width = nbt.getInt("width");
        int depth = nbt.getInt("depth");
        if (width <= 0 || depth <= 0) return null;

        // built blocks per row (z) and per column (x)
        int[] perZ = new int[depth];
        int[] perX = new int[width];
        for (Tag t : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) t;
            int x = block.getInt("x");
            int z = block.getInt("z");
            if (x < 0 || x >= width || z < 0 || z >= depth) continue;
            // the ground layer: grass, the path through the gate
            if (block.getInt("y") <= 0) continue;
            if (!isWallBlock(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), block.getCompound("state")))) continue;
            perZ[z]++;
            perX[x]++;
        }
        int[] counts = {perZ[0], perZ[depth - 1], perX[width - 1], perX[0]};
        int edge = FRONT;
        for (int e = 1; e < 4; e++) if (counts[e] > counts[edge]) edge = e;
        boolean alongX = edge == FRONT || edge == BACK;
        int[] lines = alongX ? perZ : perX;
        int rows = 0;
        for (int i = 0; i < lines.length; i++) {
            int line = switch (edge) {
                case FRONT -> i;
                case BACK -> depth - 1 - i;
                case LEFT -> width - 1 - i;
                default -> i;
            };
            if (lines[line] == 0) break;
            rows++;
        }
        rows = Math.max(1, rows);
        int length = alongX ? width : depth;
        if (length != CHUNK) return null;
        return switch (edge) {
            case FRONT -> new Strip(crop(nbt, 0, 0, width - 1, rows - 1), edge, rows, length);
            case BACK -> new Strip(crop(nbt, 0, depth - rows, width - 1, depth - 1), edge, rows, length);
            case LEFT -> new Strip(crop(nbt, width - rows, 0, width - 1, depth - 1), edge, rows, length);
            default -> new Strip(crop(nbt, 0, 0, rows - 1, depth - 1), edge, rows, length);
        };
    }

    /** A wall block: built, not the ground of the template, not a plant on it. */
    private static boolean isWallBlock(BlockState state) {
        return !state.isAir() && !SiteFinder.isNaturalGround(state) && !SiteFinder.isFreeAbove(state);
    }

    /** The blocks of a box of the template (inclusive), moved to start at 0. */
    private static CompoundTag crop(CompoundTag nbt, int x0, int z0, int x1, int z1) {
        CompoundTag out = new CompoundTag();
        out.putInt("width", x1 - x0 + 1);
        out.putInt("depth", z1 - z0 + 1);
        out.putInt("height", nbt.getInt("height"));
        out.putString("facing", nbt.getString("facing"));
        ListTag blocks = new ListTag();
        for (Tag t : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) t;
            int x = block.getInt("x");
            int z = block.getInt("z");
            if (x < x0 || x > x1 || z < z0 || z > z1) continue;
            CompoundTag copy = block.copy();
            copy.putInt("x", x - x0);
            copy.putInt("z", z - z0);
            blocks.add(copy);
        }
        out.put("blocks", blocks);
        return out;
    }

    /** The 1x1 column repeated to a straight piece of this length, 1 block deep. */
    private static CompoundTag basicRow(CompoundTag column, int length) {
        CompoundTag out = header(column, length, 1);
        ListTag blocks = new ListTag();
        for (int x = 0; x < length; x++) copyColumn(column, blocks, x, 0);
        out.put("blocks", blocks);
        return out;
    }

    private static CompoundTag header(CompoundTag column, int width, int depth) {
        CompoundTag out = new CompoundTag();
        out.putInt("width", width);
        out.putInt("depth", depth);
        out.putInt("height", column.getInt("height"));
        out.putString("facing", column.getString("facing"));
        return out;
    }

    private static void copyColumn(CompoundTag column, ListTag out, int x, int z) {
        for (Tag t : column.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = ((CompoundTag) t).copy();
            block.putInt("x", x);
            block.putInt("z", z);
            out.add(block);
        }
    }

    // ------------------------------------------------------------------ placement

    // ------------------------------------------------------------------ placement

    /** The side of the chunk a template edge comes to lie on when built with this facing. */
    private static Direction sideOf(int edge, Direction facing) {
        Direction right = facing.getClockWise();
        return switch (edge) {
            case FRONT -> facing.getOpposite();
            case BACK -> facing;
            case LEFT -> right.getOpposite();
            default -> right;
        };
    }

    /**
     * A base or corner piece on its place: turned so that its wall edges lie on the outside sides of the piece,
     * in the corner of the chunk or at its place along the side. A corner with the base template only has its
     * wall on the north or south side.
     */
    @Nullable
    private static Slice place(Piece piece, Shape shape) {
        CompoundTag nbt = shape.nbt();
        int width = nbt.getInt("width");
        int depth = nbt.getInt("depth");
        EnumSet<Direction> wanted = piece.sides();
        if (shape.edges().length < wanted.size()) {
            wanted = EnumSet.noneOf(Direction.class);
            for (Direction side : piece.sides()) if (side.getAxis() == Direction.Axis.Z) wanted.add(side);
        }
        for (Direction facing : Direction.Plane.HORIZONTAL) {
            EnumSet<Direction> sides = EnumSet.noneOf(Direction.class);
            for (int edge : shape.edges()) sides.add(sideOf(edge, facing));
            if (!sides.equals(wanted)) continue;
            int xSize = facing.getAxis() == Direction.Axis.X ? depth : width;
            int zSize = facing.getAxis() == Direction.Axis.X ? width : depth;
            ChunkPos chunk = piece.chunk();
            int x0 = piece.sides().contains(Direction.WEST) ? chunk.getMinBlockX()
                    : piece.sides().contains(Direction.EAST) ? chunk.getMaxBlockX() - xSize + 1
                    : chunk.getMinBlockX() + piece.segment() * PIECE;
            int z0 = piece.sides().contains(Direction.NORTH) ? chunk.getMinBlockZ()
                    : piece.sides().contains(Direction.SOUTH) ? chunk.getMaxBlockZ() - zSize + 1
                    : chunk.getMinBlockZ() + piece.segment() * PIECE;
            BlockPos start = corner(x0, z0, x0 + xSize - 1, z0 + zSize - 1, facing, facing.getClockWise());
            return new Slice(nbt, start, facing, width, depth);
        }
        return null;
    }

    /** The pieces of one side as one structure: the blocks of each moved into the frame of the whole row. */
    private static Slice join(List<Slice> slices) {
        Direction facing = slices.get(0).facing();
        Direction right = facing.getClockWise();
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (Slice s : slices) {
            BlockPos far = s.corner().relative(facing, s.depth() - 1).relative(right, s.width() - 1);
            minX = Math.min(minX, Math.min(s.corner().getX(), far.getX()));
            maxX = Math.max(maxX, Math.max(s.corner().getX(), far.getX()));
            minZ = Math.min(minZ, Math.min(s.corner().getZ(), far.getZ()));
            maxZ = Math.max(maxZ, Math.max(s.corner().getZ(), far.getZ()));
        }
        BlockPos start = corner(minX, minZ, maxX, maxZ, facing, right);
        int xSize = maxX - minX + 1;
        int zSize = maxZ - minZ + 1;
        int width = facing.getAxis() == Direction.Axis.X ? zSize : xSize;
        int depth = facing.getAxis() == Direction.Axis.X ? xSize : zSize;
        CompoundTag out = header(slices.get(0).nbt(), width, depth);
        ListTag blocks = new ListTag();
        for (Slice s : slices) {
            for (Tag t : s.nbt().getList("blocks", Tag.TAG_COMPOUND)) {
                CompoundTag block = ((CompoundTag) t).copy();
                BlockPos pos = s.corner().relative(facing, block.getInt("z")).relative(right, s.width() - 1 - block.getInt("x"));
                int along = (pos.getX() - start.getX()) * right.getStepX() + (pos.getZ() - start.getZ()) * right.getStepZ();
                int in = (pos.getX() - start.getX()) * facing.getStepX() + (pos.getZ() - start.getZ()) * facing.getStepZ();
                block.putInt("x", width - 1 - along);
                block.putInt("z", in);
                blocks.add(block);
            }
        }
        out.put("blocks", blocks);
        return new Slice(out, start, facing, width, depth);
    }

    /**
     * The part of a gate strip that lies from {@code from} to {@code to} along the side of the piece (blocks from
     * the west or north end of the chunk), turned so that its wall edge lies on the outside of the chunk.
     * The structure is turned by the build (its facing); the cut is made in the frame of the template.
     */
    @Nullable
    private static Slice cutGate(Piece piece, Strip strip, int from, int to) {
        CompoundTag nbt = strip.nbt();
        int width = nbt.getInt("width");
        int depth = nbt.getInt("depth");
        Direction side = piece.side();
        Direction facing = null;
        for (Direction f : Direction.Plane.HORIZONTAL) {
            Direction r = f.getClockWise();
            Direction edgeSide = switch (strip.edge()) {
                case FRONT -> f.getOpposite();
                case BACK -> f;
                case LEFT -> r.getOpposite();
                default -> r;
            };
            if (edgeSide == side) {
                facing = f;
                break;
            }
        }
        if (facing == null) return null;
        Direction right = facing.getClockWise();

        // the rows of the strip on the border of the chunk, the whole side and the part of it in world blocks
        ChunkPos chunk = piece.chunk();
        boolean xRow = side == Direction.NORTH || side == Direction.SOUTH;
        int rowMin = switch (side) {
            case NORTH -> chunk.getMinBlockZ();
            case SOUTH -> chunk.getMaxBlockZ() - strip.rows() + 1;
            case WEST -> chunk.getMinBlockX();
            default -> chunk.getMaxBlockX() - strip.rows() + 1;
        };
        int rowMax = rowMin + strip.rows() - 1;
        int sideMin = xRow ? chunk.getMinBlockX() : chunk.getMinBlockZ();
        BlockPos whole = xRow ? corner(sideMin, rowMin, sideMin + CHUNK - 1, rowMax, facing, right)
                : corner(rowMin, sideMin, rowMax, sideMin + CHUNK - 1, facing, right);

        // template blocks along the side: x for a front or back edge (along "right"), else z (along "facing")
        boolean alongX = strip.edge() == FRONT || strip.edge() == BACK;
        int wholeAlong = xRow ? whole.getX() : whole.getZ();
        int step = alongX ? (xRow ? right.getStepX() : right.getStepZ()) : (xRow ? facing.getStepX() : facing.getStepZ());
        int a = alongX ? width - 1 - (sideMin + from - wholeAlong) * step : (sideMin + from - wholeAlong) * step;
        int b = alongX ? width - 1 - (sideMin + to - wholeAlong) * step : (sideMin + to - wholeAlong) * step;
        int lo = Math.min(a, b);
        int hi = Math.max(a, b);
        CompoundTag part = alongX ? crop(nbt, lo, 0, hi, depth - 1) : crop(nbt, 0, lo, width - 1, hi);
        BlockPos start = xRow ? corner(sideMin + from, rowMin, sideMin + to, rowMax, facing, right)
                : corner(rowMin, sideMin + from, rowMax, sideMin + to, facing, right);
        return new Slice(part, start, facing, part.getInt("width"), part.getInt("depth"));
    }

    /** The corner of a box (x and z inclusive) the structure grows from: along its facing and to its right. */
    private static BlockPos corner(int minX, int minZ, int maxX, int maxZ, Direction facing, Direction right) {
        int x = facing.getStepX() > 0 ? minX : facing.getStepX() < 0 ? maxX : right.getStepX() > 0 ? minX : maxX;
        int z = facing.getStepZ() > 0 ? minZ : facing.getStepZ() < 0 ? maxZ : right.getStepZ() > 0 ? minZ : maxZ;
        return new BlockPos(x, 0, z);
    }


    /**
     * The columns of the pieces of a lower level under these pieces (x/z packed like a chunk pos -> their ground
     * height). The higher level stands on them, it is built over them.
     */
    private static Map<Long, Integer> ownColumns(CompoundTag walls, List<Piece> pieces) {
        Map<Long, Integer> columns = new HashMap<>();
        for (Piece piece : pieces) {
            CompoundTag entry = lowerEntry(walls, piece);
            if (entry == null) continue;
            BlockPos origin = BlockPos.of(entry.getLong("origin"));
            Direction facing = Direction.from2DDataValue(entry.getInt("facing"));
            Direction right = facing.getClockWise();
            CompoundTag nbt = entry.getCompound("nbt");
            for (int d = 0; d < nbt.getInt("depth"); d++) {
                for (int w = 0; w < nbt.getInt("width"); w++) {
                    BlockPos column = origin.relative(facing, d).relative(right, w);
                    columns.put(ChunkPos.asLong(column.getX(), column.getZ()), origin.getY());
                }
            }
        }
        return columns;
    }


    /** Height steps between two wall pieces side by side: units on the wall walk over one block, not more. */
    private static final int MAX_STEP = 1;

    /**
     * The height for a new piece next to the pieces that stand or are being built: at most {@link #MAX_STEP} up or
     * down from each piece it touches, as near to its own ground as that allows (the foundation fills or cuts the
     * rest). Between two pieces that differ too much it goes in the middle.
     * @param own the pieces of this order, they are not their own neighbours
     */
    private static int besideNeighbours(CompoundTag walls, Set<String> own, Slice slice, int baseY) {
        int[] mine = footprint(slice.corner(), slice.facing(), slice.width(), slice.depth());
        int lo = Integer.MIN_VALUE;
        int hi = Integer.MAX_VALUE;
        for (String key : walls.getAllKeys()) {
            if (own.contains(key)) continue;
            CompoundTag entry = walls.getCompound(key);
            int state = entry.getInt("state");
            if (state != BUILT && state != BUILDING) continue;
            if (!entry.contains("origin") || !entry.contains("nbt")) continue;
            CompoundTag nbt = entry.getCompound("nbt");
            BlockPos origin = BlockPos.of(entry.getLong("origin"));
            int[] other = footprint(origin, Direction.from2DDataValue(entry.getInt("facing")), nbt.getInt("width"), nbt.getInt("depth"));
            // the same place (an old wall that is replaced) is no neighbour; one that touches the side is
            boolean overlaps = other[0] <= mine[2] && other[2] >= mine[0] && other[1] <= mine[3] && other[3] >= mine[1];
            boolean touches = other[0] <= mine[2] + 1 && other[2] >= mine[0] - 1 && other[1] <= mine[3] + 1 && other[3] >= mine[1] - 1;
            if (overlaps || !touches) continue;
            lo = Math.max(lo, origin.getY() - MAX_STEP);
            hi = Math.min(hi, origin.getY() + MAX_STEP);
        }
        if (lo > hi) return (int) (((long) lo + hi) / 2);
        return Math.max(lo, Math.min(hi, baseY));
    }

    /** minX, minZ, maxX, maxZ of a footprint from its corner, the facing (depth) and its right (width). */
    private static int[] footprint(BlockPos corner, Direction facing, int width, int depth) {
        BlockPos far = corner.relative(facing, Math.max(0, depth - 1)).relative(facing.getClockWise(), Math.max(0, width - 1));
        return new int[]{Math.min(corner.getX(), far.getX()), Math.min(corner.getZ(), far.getZ()),
                Math.max(corner.getX(), far.getX()), Math.max(corner.getZ(), far.getZ())};
    }

    /**
     * Whether the footprint of the slice lies on big water (a river, a lake, the sea): one column of it is enough,
     * the water is the border there. A puddle does not count, it is built over. Columns of the own lower level
     * count as land.
     * Not loaded counts as land, the piece is tried later.
     */
    private static boolean onWater(ClaimInventory inv, Slice slice, Map<Long, Integer> ownColumns) {
        ServerLevel level = inv.level;
        Direction facing = slice.facing();
        Direction right = facing.getClockWise();
        // any column of big water (river, lake, sea) and the piece is not built; a puddle is filled by it
        SiteFinder.WaterBodies water = new SiteFinder.WaterBodies(level);
        for (int d = 0; d < slice.depth(); d++) {
            for (int w = 0; w < slice.width(); w++) {
                int cx = slice.corner().getX() + facing.getStepX() * d + right.getStepX() * w;
                int cz = slice.corner().getZ() + facing.getStepZ() * d + right.getStepZ() * w;
                if (!level.hasChunk(cx >> 4, cz >> 4)) return false;
                if (ownColumns.containsKey(ChunkPos.asLong(cx, cz))) continue;
                if (water.isBig(cx, cz)) return true;
            }
        }
        return false;
    }

    @Nullable
    private static Integer groundLevel(ClaimInventory inv, Slice slice, int height, Map<Long, Integer> ownColumns, int maxDifference) {
        return groundLevel(inv, slice.corner().getX(), slice.corner().getZ(), slice.facing(), slice.facing().getClockWise(),
                slice.width(), slice.depth(), height, ownColumns, maxDifference);
    }

    /**
     * Middle ground height of the footprint, null if something built stands there or the ground differs more
     * than {@code maxDifference}.
     * @param ownColumns columns of the own lower level (ground height), they count as free
     */
    @Nullable
    private static Integer groundLevel(ClaimInventory inv, int x, int z, Direction facing, Direction right, int width, int depth, int height,
                                       Map<Long, Integer> ownColumns, int maxDifference) {
        ServerLevel level = inv.level;
        List<Integer> heights = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int d = 0; d < depth; d++) {
            for (int w = 0; w < width; w++) {
                int cx = x + facing.getStepX() * d + right.getStepX() * w;
                int cz = z + facing.getStepZ() * d + right.getStepZ() * w;
                if (!level.hasChunk(cx >> 4, cz >> 4)) return null;
                Integer own = ownColumns.get(ChunkPos.asLong(cx, cz));
                if (own != null) {
                    heights.add(own);
                    continue;
                }
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz) - 1;
                BlockState ground = level.getBlockState(pos.set(cx, y, cz));
                // a lily pad (or another plant) on the water: the water counts
                if (ground.getFluidState().isEmpty() && (ground.is(Blocks.LILY_PAD) || ground.canBeReplaced())
                        && !level.getBlockState(pos.set(cx, y - 1, cz)).getFluidState().isEmpty()) {
                    y--;
                    ground = level.getBlockState(pos.set(cx, y, cz));
                }
                while (ground.is(BlockTags.LOGS) && y > level.getMinBuildHeight()) {
                    y--;
                    ground = level.getBlockState(pos.set(cx, y, cz));
                }
                // a puddle under the wall is filled by its foundation; big water is the border (see onWater).
                // Built blocks are in the way
                if (ground.getFluidState().isEmpty() && !SiteFinder.isNaturalGround(ground)) return null;
                for (int up = 1; up <= Math.min(height, 4); up++) {
                    BlockState above = level.getBlockState(pos.set(cx, y + up, cz));
                    if (above.getFluidState().isEmpty() && !SiteFinder.isFreeAbove(above)) return null;
                }
                heights.add(y);
            }
        }
        Collections.sort(heights);
        if (heights.isEmpty() || heights.get(heights.size() - 1) - heights.get(0) > maxDifference) return null;

        int baseY = heights.get(heights.size() / 2);
        Direction r = right;
        AABB box = new AABB(new BlockPos(x, baseY, z), new BlockPos(x, baseY, z).relative(facing, depth - 1).relative(r, width - 1).above(height));
        for (AbstractWorkAreaEntity area : inv.areas) {
            if (area.getArea().intersects(box)) return null;
        }
        return baseY;
    }
}
