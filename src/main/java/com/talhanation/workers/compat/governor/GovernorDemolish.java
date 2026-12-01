package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.workarea.BuildArea;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * What the player orders to be taken away: a building or plot in the plan tab (right click), or a Governor build
 * he cancels (its half built part). The builders break the blocks of the building, top-down, one chunk part after
 * another; the land around it stays as it is (no hill is cut). Where the building stood on the ground, the ground
 * layer becomes dirt again. A plot that is cleared is free again; a plot of the Governor is not planned on that
 * place again.
 * <p>
 * md "demolish": list of {id, box [minX, minZ, maxX, maxZ], plot (-1: none), parts [chunk longs still to clear]}.
 */
final class GovernorDemolish {

    static final String BUILD_TYPE = "demolish";
    /** Row of the build list while something is taken away. */
    static final String TYPE = "demolish";
    /** Larger boxes are not taken away by a click (a whole quarter by mistake). */
    private static final int MAX_SIZE = 64;
    /** Blocks above the ground a building is looked for. */
    private static final int MAX_HEIGHT = 48;

    private GovernorDemolish() {
    }

    // ------------------------------------------------------------------ orders of the player

    /**
     * The player orders a box to be taken away (plan tab): "minX,minZ,maxX,maxZ" or "minX,minZ,maxX,maxZ|plotId".
     * @return why not (a key of chat.workers.governor.demolish.*), null if it was queued
     */
    @Nullable
    static String order(GovernorContext ctx, CompoundTag md, String arg) {
        String[] split = arg.split("\\|");
        String[] parts = split[0].split(",");
        if (parts.length != 4) return "invalid";
        int[] box = new int[4];
        int plot = -1;
        try {
            for (int i = 0; i < 4; i++) box[i] = Integer.parseInt(parts[i].trim());
            if (split.length > 1) plot = Integer.parseInt(split[1].trim());
        } catch (NumberFormatException e) {
            return "invalid";
        }
        if (box[2] < box[0] || box[3] < box[1]) return "invalid";
        if (box[2] - box[0] >= MAX_SIZE || box[3] - box[1] >= MAX_SIZE) return "too_big";
        if (!inClaim(ctx, box)) return "outside";
        if (protectsBell(ctx, box)) return "bell";
        if (overlapsQueued(md, box)) return "queued";
        queue(md, box, plot);
        GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.demolish.ordered",
                "Ordered: the building at %s, %s is taken away", (box[0] + box[2]) / 2, (box[1] + box[3]) / 2));
        md.putBoolean("replan", true);
        return null;
    }

    /**
     * The player cancels a running Governor build: its build area is removed, what was built of it already is taken
     * away. The plot of the building is free again, the Governor does not plan it on that place again.
     * @return false if there is no such build of this claim
     */
    static boolean cancel(GovernorContext ctx, CompoundTag md, String uuidText) {
        UUID uuid;
        try {
            uuid = UUID.fromString(uuidText.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        CompoundTag builds = md.getCompound("builds");
        String key = uuid.toString();
        if (!builds.contains(key)) return false;
        CompoundTag build = builds.getCompound(key);
        String type = build.getString("type");

        ServerLevel level = ctx.getLevel();
        Entity entity = level.getEntity(uuid);
        int[] box = null;
        if (entity instanceof BuildArea area && ctx.getClaimId().equals(area.governorClaim)) {
            AABB aabb = area.getArea();
            box = new int[]{(int) Math.floor(aabb.minX), (int) Math.floor(aabb.minZ), (int) Math.ceil(aabb.maxX) - 1, (int) Math.ceil(aabb.maxZ) - 1};
            area.setBeingWorkedOn(false);
            area.discard();
        }

        // what the build held is free again, like a build whose area is gone
        if (type.equals("wall")) WallPlanner.onCancelled(md, build.getString("piece"));
        else if (type.equals("road")) RoadPlanner.onBuildEnded(md, build, false);
        else if (type.equals("terraform")) {
            VillageLayout.onShapeEnded(md, build.getInt("plot"));
            VillageLayout.removePlannedPlot(md, Integer.toString(build.getInt("plot")));
        }
        else if (build.contains("plot")) {
            VillageLayout.onBuildCancelled(md, build.getInt("plot"));
            // not on this place again: the player did not want it here
            VillageLayout.removePlannedPlot(md, Integer.toString(build.getInt("plot")));
        }
        if (type.equals(BUILD_TYPE)) {
            // a part of a demolition: the whole order is given up
            dropEntry(md, build.getInt("entry"));
        }
        builds.remove(key);
        md.put("builds", builds);

        // the half built part is taken away (not for a demolition or a clearing: that takes away itself)
        boolean clearing = type.equals(BUILD_TYPE) || type.equals(VillageHouses.BUILD_TYPE) || type.equals(VanillaFarms.BUILD_TYPE)
                || type.equals("terraform");
        if (box != null && !clearing && box[2] >= box[0] && box[3] >= box[1] && inClaim(ctx, box) && !overlapsQueued(md, box)) {
            queue(md, box, -1);
        }
        GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.demolish.cancelled",
                "Build cancelled: %s", Component.translatable("gui.workers.governor.step." + (type.isEmpty() ? "building" : type))));
        md.putBoolean("replan", true);
        return true;
    }

    /** A way of the road network or an old path (road tool): its road blocks become dirt again. */
    @Nullable
    static String orderRoad(GovernorContext ctx, CompoundTag md, int[] box, String roadKey, int surfaceY) {
        if (!inClaim(ctx, box)) return "outside";
        if (overlapsQueued(md, box)) return "queued";
        queue(md, box, -1);
        ListTag list = md.getList("demolish", Tag.TAG_COMPOUND);
        CompoundTag entry = list.getCompound(list.size() - 1);
        entry.putString("road", roadKey);
        entry.putInt("y", surfaceY);
        list.set(list.size() - 1, entry);
        md.put("demolish", list);
        md.putBoolean("replan", true);
        return null;
    }

    private static void queue(CompoundTag md, int[] box, int plot) {
        ListTag list = md.getList("demolish", Tag.TAG_COMPOUND);
        int id = md.getInt("demolishId") + 1;
        md.putInt("demolishId", id);
        CompoundTag entry = new CompoundTag();
        entry.putInt("id", id);
        entry.putIntArray("box", box);
        entry.putInt("plot", plot);
        ListTag parts = new ListTag();
        for (int cx = box[0] >> 4; cx <= box[2] >> 4; cx++) {
            for (int cz = box[1] >> 4; cz <= box[3] >> 4; cz++) parts.add(LongTag.valueOf(ChunkPos.asLong(cx, cz)));
        }
        entry.put("parts", parts);
        list.add(entry);
        md.put("demolish", list);
    }

    // ------------------------------------------------------------------ planning

    /** Ways (2x2 tiles of the road tool) taken away at the same time; buildings go one part after another. */
    private static final int MAX_ROAD_AREAS = 4;

    /**
     * Starts taking away what is ordered: up to {@link #MAX_ROAD_AREAS} ways at once, else the next part of a
     * building, one at a time. Null if nothing is ordered.
     */
    @Nullable
    static CompoundTag next(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds, @Nullable String startReason,
                            boolean mayStart, Map<Item, Integer> needs) {
        ListTag list = md.getList("demolish", Tag.TAG_COMPOUND);
        if (list.isEmpty()) return null;
        CompoundTag status = new CompoundTag();
        status.putString("type", TYPE);

        int roadsRunning = 0;
        boolean buildingRunning = false;
        String running = null;
        for (String key : builds.getAllKeys()) {
            CompoundTag build = builds.getCompound(key);
            if (!build.getString("type").equals(BUILD_TYPE)) continue;
            running = key;
            if (build.getBoolean("road")) roadsRunning++;
            else buildingRunning = true;
        }
        if (running != null) status.putString("area", running);
        if (startReason != null) {
            return running != null ? state(status, GovernorProduction.STATE_BUILDING, "demolishing", Integer.toString(list.size()))
                    : state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
        }

        // the ways first: several at once, the builders are quick with a 2x2 tile
        String[] roadProblem = null;
        int started = 0;
        if (mayStart && !buildingRunning) {
            for (int i = 0; i < list.size() && roadsRunning + started < MAX_ROAD_AREAS; i++) {
                CompoundTag entry = list.getCompound(i);
                if (!entry.contains("road")) continue;
                RoadStart result = startRoad(ctx, md, inv, builds, entry, needs);
                if (result.finished()) {
                    // nothing of the way left: done without a builder
                    finish(md, entry);
                    list = md.getList("demolish", Tag.TAG_COMPOUND);
                    i--;
                    continue;
                }
                if (result.area() != null) {
                    started++;
                    status.putString("area", result.area());
                } else if (result.problem() != null && roadProblem == null) {
                    roadProblem = result.problem();
                }
            }
        }
        if (list.isEmpty()) return null;
        if (started > 0) status.putBoolean("started", true);
        if (started > 0 || roadsRunning > 0 || buildingRunning) {
            return state(status, GovernorProduction.STATE_BUILDING, "demolishing", Integer.toString(list.size()));
        }
        if (!mayStart) return state(status, GovernorProduction.STATE_WAITING, "builder_busy", "");

        ServerLevel level = inv.level;
        for (int i = 0; i < list.size(); i++) {
            CompoundTag entry = list.getCompound(i);
            // ways are started above
            if (entry.contains("road")) continue;
            int[] box = entry.getIntArray("box");
            ListTag parts = entry.getList("parts", Tag.TAG_LONG);
            if (box.length != 4 || parts.isEmpty()) {
                finish(md, entry);
                return next(ctx, md, inv, builds, startReason, mayStart, needs);
            }
            // a building: the ground around it
            int targetY = entry.contains("y") ? entry.getInt("y") : VillageHouses.groundAround(level, box);
            for (int p = 0; p < parts.size(); p++) {
                ChunkPos chunk = new ChunkPos(((LongTag) parts.get(p)).getAsLong());
                if (!inv.containsChunk(chunk.x, chunk.z)) {
                    // outside the claim: not taken away
                    parts.remove(p--);
                    continue;
                }
                if (!level.hasChunk(chunk.x, chunk.z)) continue;
                int minX = Math.max(box[0], chunk.getMinBlockX());
                int minZ = Math.max(box[1], chunk.getMinBlockZ());
                int maxX = Math.min(box[2], chunk.getMaxBlockX());
                int maxZ = Math.min(box[3], chunk.getMaxBlockZ());
                List<BlockPos> targets = buildingBlocks(level, minX, minZ, maxX, maxZ, targetY);
                List<net.minecraft.world.item.ItemStack> materials = new ArrayList<>();
                // the ground layer and below it: a floor, the foundation on a slope, a cellar are broken; every column
                // is filled up to the ground around, so no hole stays where the building stood
                net.minecraft.world.level.block.state.BlockState cover = Terraform.surroundingMaterial(level, minX, minZ, maxX, maxZ);
                Below below = below(level, minX, minZ, maxX, maxZ, targetY);
                targets.addAll(below.built());
                if (!below.fill().isEmpty()) addMaterial(materials, cover.getBlock().asItem(), below.fill().size());
                if (targets.isEmpty() && materials.isEmpty()) {
                    // nothing built on this part
                    parts.remove(p--);
                    continue;
                }

                Map<Item, Integer> missing = new LinkedHashMap<>();
                String[] cost = GovernorProduction.costProblem(ctx, materials, inv, missing);
                if (cost != null) {
                    for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
                    save(md, list, entry, parts);
                    return state(status, GovernorProduction.STATE_BLOCKED, cost[0], cost[1]);
                }
                BlockPos origin = Terraform.origin(maxX, minZ, targetY - below.depth());
                if (!GovernorWalk.ready(ctx, origin)) {
                    save(md, list, entry, parts);
                    return state(status, GovernorProduction.STATE_WAITING, GovernorWalk.WALKING, "");
                }
                // the ground layer: what the building put there becomes the ground around; above it its blocks are broken,
                // below it what it built into the ground, filled up with the ground around
                CompoundTag slab = fillTemplate(below, minX, minZ, maxX, maxZ, targetY, cover);
                BuildArea area = GovernorProduction.createArea(level, ctx, inv, maxX - minX + 1, below.depth() + 1, maxZ - minZ + 1, slab, false, false);
                area.setDemolishTargets(targets);
                GovernorProduction.startBuild(level, area, origin, Direction.SOUTH);
                String[] unpaid = GovernorProduction.payStarted(ctx, area);
                if (unpaid != null) {
                    save(md, list, entry, parts);
                    return state(status, GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);
                }

                CompoundTag build = new CompoundTag();
                build.putString("type", BUILD_TYPE);
                build.putInt("entry", entry.getInt("id"));
                build.putLong("part", chunk.toLong());
                build.putLong("day", ctx.getDay());
                builds.put(area.getUUID().toString(), build);
                save(md, list, entry, parts);
                status.putBoolean("started", true);
                status.putString("area", area.getUUID().toString());
                return state(status, GovernorProduction.STATE_BUILDING, "demolishing", Integer.toString(list.size()));
            }
            save(md, list, entry, parts);
            if (parts.isEmpty()) {
                finish(md, entry);
                return next(ctx, md, inv, builds, startReason, mayStart, needs);
            }
        }
        if (roadProblem != null) return state(status, GovernorProduction.STATE_BLOCKED, roadProblem[0], roadProblem[1]);
        return state(status, GovernorProduction.STATE_WAITING, "not_loaded", "");
    }

    /** What starting a way did: a build area, nothing left there, or why not. */
    private record RoadStart(@Nullable String area, boolean finished, @Nullable String[] problem) {
    }

    /**
     * Starts taking away a way (a tile of the road tool) if it is not being taken away already. The Governor does
     * not walk there first: nothing is marked out, the way is known.
     */
    private static RoadStart startRoad(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds, CompoundTag entry,
                                       Map<Item, Integer> needs) {
        int id = entry.getInt("id");
        for (String key : builds.getAllKeys()) {
            CompoundTag build = builds.getCompound(key);
            if (build.getString("type").equals(BUILD_TYPE) && build.getInt("entry") == id) return new RoadStart(null, false, null);
        }
        ServerLevel level = inv.level;
        int[] box = entry.getIntArray("box");
        if (box.length != 4) return new RoadStart(null, true, null);
        if (!level.hasChunk(box[0] >> 4, box[1] >> 4) || !level.hasChunk(box[2] >> 4, box[3] >> 4)) {
            return new RoadStart(null, false, new String[]{"not_loaded", ""});
        }
        int targetY = entry.getInt("y");
        List<BlockPos> targets = buildingBlocks(level, box[0], box[1], box[2], box[3], targetY);
        // the paving itself: the ground around comes in its place. A dirt path on dirt ground is turned back with the
        // shovel (not broken, no material); other paving is broken first
        boolean dirtCover = Terraform.surroundingMaterial(level, box[0], box[1], box[2], box[3]).is(net.minecraft.world.level.block.Blocks.DIRT);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        boolean paving = false;
        for (int x = box[0]; x <= box[2]; x++) {
            for (int z = box[1]; z <= box[3]; z++) {
                net.minecraft.world.level.block.state.BlockState surface = level.getBlockState(pos.set(x, targetY, z));
                if (!ClaimScan.isRoadSurface(surface)) continue;
                paving = true;
                if (!(dirtCover && ClaimScan.isPath(surface))) targets.add(pos.immutable());
            }
        }
        if (targets.isEmpty() && !paving) return new RoadStart(null, true, null);

        List<net.minecraft.world.item.ItemStack> materials = VillageHouses.materials(level, box[0], box[1], box[2], box[3], targetY);
        Map<Item, Integer> missing = new LinkedHashMap<>();
        String[] cost = GovernorProduction.costProblem(ctx, materials, inv, missing);
        if (cost != null) {
            for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
            return new RoadStart(null, false, cost);
        }
        CompoundTag slab = Terraform.slab(level, box[0], box[1], box[2], box[3], targetY, true);
        BuildArea area = GovernorProduction.createArea(level, ctx, inv, box[2] - box[0] + 1, 1, box[3] - box[1] + 1, slab, false, false);
        area.setDemolishTargets(targets);
        GovernorProduction.startBuild(level, area, Terraform.origin(box[2], box[1], targetY), Direction.SOUTH);
        String[] unpaid = GovernorProduction.payStarted(ctx, area);
        if (unpaid != null) return new RoadStart(null, false, unpaid);

        CompoundTag build = new CompoundTag();
        build.putString("type", BUILD_TYPE);
        build.putBoolean("road", true);
        build.putInt("entry", id);
        ListTag parts = entry.getList("parts", Tag.TAG_LONG);
        build.putLong("part", parts.isEmpty() ? ChunkPos.asLong(box[0] >> 4, box[1] >> 4) : ((LongTag) parts.get(0)).getAsLong());
        build.putLong("day", ctx.getDay());
        builds.put(area.getUUID().toString(), build);
        return new RoadStart(area.getUUID().toString(), false, null);
    }

    /** A part is cleared: off the list; the last part frees the plot. */
    static void onFinished(CompoundTag md, CompoundTag build) {
        ListTag list = md.getList("demolish", Tag.TAG_COMPOUND);
        int id = build.getInt("entry");
        long part = build.getLong("part");
        for (int i = 0; i < list.size(); i++) {
            CompoundTag entry = list.getCompound(i);
            if (entry.getInt("id") != id) continue;
            ListTag parts = entry.getList("parts", Tag.TAG_LONG);
            parts.removeIf(t -> t instanceof LongTag l && l.getAsLong() == part);
            entry.put("parts", parts);
            list.set(i, entry);
            md.put("demolish", list);
            if (parts.isEmpty()) finish(md, entry);
            return;
        }
    }

    /**
     * The blocks of the building above the ground layer: everything that is not natural ground, no fluid and no
     * plant (a hill in the box stays).
     */
    /** How deep under the ground layer the blocks of a building are taken away (foundation, cellar). */
    private static final int MAX_BELOW = 8;

    /** What a building left at and under the ground layer: its blocks, the positions to fill, the depth below the layer. */
    private record Below(int depth, List<BlockPos> built, List<BlockPos> fill) {
    }

    /**
     * The ground layer and what is under it, column by column down to the natural ground (at most
     * {@link #MAX_BELOW}): blocks that are not natural ground (planks, cobblestone of a foundation, stairs, an old
     * path) are broken, and everything from the natural ground up to the ground layer is filled, cellar air and
     * hollows included. So the place ends flat at the height of the ground around. Water stops the search.
     */
    private static Below below(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY) {
        List<BlockPos> built = new ArrayList<>();
        List<BlockPos> fill = new ArrayList<>();
        int depth = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int bottom = targetY + 1;
                for (int y = targetY; y >= targetY - MAX_BELOW && y > level.getMinBuildHeight(); y--) {
                    net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos.set(x, y, z));
                    if (!state.getFluidState().isEmpty() || SiteFinder.isNaturalGround(state)) break;
                    if (!state.isAir() && !state.canBeReplaced()) {
                        if (state.getDestroySpeed(level, pos) < 0) break;
                        built.add(pos.immutable());
                    }
                    bottom = y;
                }
                for (int y = bottom; y <= targetY; y++) fill.add(new BlockPos(x, y, z));
                if (bottom <= targetY) depth = Math.max(depth, targetY - bottom);
            }
        }
        return new Below(depth, built, fill);
    }

    /**
     * The template of a taken away part: the ground around at every position to fill, nothing else (the blocks of
     * the building are broken as demolish targets). Its lowest layer is {@code targetY - below.depth()}.
     */
    private static CompoundTag fillTemplate(Below below, int minX, int minZ, int maxX, int maxZ, int targetY,
                                            net.minecraft.world.level.block.state.BlockState cover) {
        int bottom = targetY - below.depth();
        ListTag blocks = new ListTag();
        for (BlockPos p : below.fill()) {
            CompoundTag block = new CompoundTag();
            block.putInt("x", p.getX() - minX);
            block.putInt("y", p.getY() - bottom);
            block.putInt("z", p.getZ() - minZ);
            block.put("state", net.minecraft.nbt.NbtUtils.writeBlockState(cover));
            blocks.add(block);
        }
        CompoundTag nbt = new CompoundTag();
        nbt.putInt("width", maxX - minX + 1);
        nbt.putInt("height", below.depth() + 1);
        nbt.putInt("depth", maxZ - minZ + 1);
        nbt.putString("facing", "south");
        nbt.put("blocks", blocks);
        return nbt;
    }

    /** Adds to the stack of that item in the list, or a new stack. */
    private static void addMaterial(List<net.minecraft.world.item.ItemStack> materials, Item item, int count) {
        for (net.minecraft.world.item.ItemStack stack : materials) {
            if (stack.is(item)) {
                stack.grow(count);
                return;
            }
        }
        materials.add(new net.minecraft.world.item.ItemStack(item, count));
    }

    private static List<BlockPos> buildingBlocks(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY) {
        List<BlockPos> list = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int top = Math.min(level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) - 1, targetY + MAX_HEIGHT);
                for (int y = top; y > targetY; y--) {
                    net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos.set(x, y, z));
                    if (state.isAir() || !state.getFluidState().isEmpty() || state.canBeReplaced()) continue;
                    if (SiteFinder.isNaturalGround(state) || state.getDestroySpeed(level, pos) < 0) continue;
                    list.add(pos.immutable());
                }
            }
        }
        return list;
    }

    /**
     * The player takes back an order (right click on the red box in the plan tab): a part being taken away right
     * now stops, what is gone stays gone.
     */
    static boolean undo(GovernorContext ctx, CompoundTag md, String arg) {
        String[] parts = arg.split(",");
        if (parts.length != 4) return false;
        int[] box = new int[4];
        try {
            for (int i = 0; i < 4; i++) box[i] = Integer.parseInt(parts[i].trim());
        } catch (NumberFormatException e) {
            return false;
        }
        ListTag list = md.getList("demolish", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            CompoundTag entry = list.getCompound(i);
            if (!java.util.Arrays.equals(entry.getIntArray("box"), box)) continue;
            int id = entry.getInt("id");
            // a way that stays: the Governor may plan a road there again
            if (entry.contains("road")) RoadPlanner.onRemovalUndone(md, entry.getString("road"));
            CompoundTag builds = md.getCompound("builds");
            for (String key : new ArrayList<>(builds.getAllKeys())) {
                CompoundTag build = builds.getCompound(key);
                if (!build.getString("type").equals(BUILD_TYPE) || build.getInt("entry") != id) continue;
                try {
                    Entity entity = ctx.getLevel().getEntity(UUID.fromString(key));
                    if (entity != null) entity.discard();
                } catch (IllegalArgumentException ignored) {
                }
                builds.remove(key);
            }
            md.put("builds", builds);
            dropEntry(md, id);
            md.putBoolean("replan", true);
            return true;
        }
        return false;
    }

    /** The boxes ordered to be taken away, for the plan tab. */
    static List<int[]> boxes(CompoundTag md) {
        List<int[]> boxes = new ArrayList<>();
        ListTag list = md.getList("demolish", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            int[] box = list.getCompound(i).getIntArray("box");
            if (box.length == 4) boxes.add(box);
        }
        return boxes;
    }

    // ------------------------------------------------------------------ helpers

    private static void finish(CompoundTag md, CompoundTag entry) {
        int plot = entry.getInt("plot");
        if (plot >= 0) VillageLayout.removePlot(md, plot);
        dropEntry(md, entry.getInt("id"));
        int[] box = entry.getIntArray("box");
        if (entry.contains("road")) {
            RoadPlanner.onRemoved(md, entry.getString("road"));
        } else if (box.length == 4) {
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.demolish.done",
                    "Taken away: the building at %s, %s", (box[0] + box[2]) / 2, (box[1] + box[3]) / 2));
        }
        md.putBoolean("replan", true);
    }

    private static void dropEntry(CompoundTag md, int id) {
        ListTag list = md.getList("demolish", Tag.TAG_COMPOUND);
        list.removeIf(t -> t instanceof CompoundTag c && c.getInt("id") == id);
        md.put("demolish", list);
    }

    private static void save(CompoundTag md, ListTag list, CompoundTag entry, ListTag parts) {
        entry.put("parts", parts);
        for (int i = 0; i < list.size(); i++) {
            if (list.getCompound(i).getInt("id") == entry.getInt("id")) list.set(i, entry);
        }
        md.put("demolish", list);
    }

    private static boolean inClaim(GovernorContext ctx, int[] box) {
        Set<ChunkPos> chunks = new HashSet<>(ctx.getClaim().getClaimedChunks());
        for (int cx = box[0] >> 4; cx <= box[2] >> 4; cx++) {
            for (int cz = box[1] >> 4; cz <= box[3] >> 4; cz++) {
                if (chunks.contains(new ChunkPos(cx, cz))) return true;
            }
        }
        return false;
    }

    /** The middle of a village (its bell) is never taken away. */
    private static boolean protectsBell(GovernorContext ctx, int[] box) {
        for (BlockPos bell : com.talhanation.recruits.governor.GovernorManager.findBells(ctx.getLevel(), ctx.getClaim())) {
            if (bell.getX() >= box[0] && bell.getX() <= box[2] && bell.getZ() >= box[1] && bell.getZ() <= box[3]) return true;
        }
        return false;
    }

    private static boolean overlapsQueued(CompoundTag md, int[] box) {
        for (int[] other : boxes(md)) {
            if (box[0] <= other[2] && box[2] >= other[0] && box[1] <= other[3] && box[3] >= other[1]) return true;
        }
        return false;
    }

    private static CompoundTag state(CompoundTag status, int state, String reason, String arg) {
        status.putInt("state", state);
        status.putString("reason", reason);
        status.putString("arg", arg);
        return status;
    }
}
