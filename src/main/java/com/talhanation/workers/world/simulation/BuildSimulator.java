package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.world.BuildBlock;
import com.talhanation.workers.world.BuildBlockParse;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

/**
 * Build, block by block, only with a builder like online. When the build stops (its chunk stops ticking, or no
 * player near) its work is read as a list in his order, with the scans of the {@link BuildArea} itself: clear the
 * area (cut of the foundation, clearing, a building to take away; top down), break the blocks in the way of the
 * structure, place the blocks from the bottom up. While away the builders work down the list as their time goes:
 * clearing and breaking only with a digging tool, the drops into the storage (he keeps everything he breaks);
 * every block with its finished item or its material from him or his storage (nothing with a build paid with
 * currency), a dirt path and dirt over a path with a shovel. A block whose material is missing is left out and he
 * goes on like online, only not over it (a block on top waits for the one below). When the build ticks again the
 * done part goes into the world in its order (a part per tick, already while the player is on his way). Doors,
 * beds and other blocks of two halves, and finishing the build (its event), stay with the builder online.
 */
public class BuildSimulator implements AreaSimulator {
    private static final int MAX_ACTIONS = 16384;
    /** Ticks of the builder for one block: setting it every 5 ticks, walking, fetching material. */
    private static final double PLACE_TICKS = 20D;
    private static final double WALK_TICKS = 10D;

    /** Kinds of the work: clear, break in the way, place, dirt path or dirt over a path (with the shovel). */
    private static final byte FREE = 0;
    private static final byte BREAK = 1;
    private static final byte PLACE = 2;
    private static final byte PATH = 3;
    /** Did: 0 open, 1 done in the simulation, 2 in the world. */
    private static final byte DONE = 1;
    private static final byte APPLIED = 2;

    @Override
    public String id() {
        return "build";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof BuildArea;
    }

    /** The build has its block list again after loading, and its blocks are loaded. */
    @Override
    public boolean ready(AbstractWorkAreaEntity area) {
        if (((BuildArea) area).isRestoring()) return false;
        AABB box = area.getArea().inflate(1D);
        return area.level().hasChunksAt(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ));
    }

    /** The done blocks go into the world a part per tick, already while the player is on his way. */
    @Override
    public boolean applyEarly(CompoundTag pending) {
        return pending.getBoolean("Work");
    }

    // ------------------------------------------------------------------ snapshot

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        BuildArea build = (BuildArea) area;
        if (!build.hasWork() || build.isRestoring()) return null;

        List<Long> positions = new ArrayList<>();
        List<Byte> kinds = new ArrayList<>();
        List<Integer> states = new ArrayList<>();
        ListTag materials = new ListTag();
        ListTag finished = new ListTag();
        Set<Long> planned = new HashSet<>();

        // the scans of the area, its stacks are put back afterwards (the builder online keeps his plan)
        Stack<BlockPos> savedFree = copy(build.stackToFree);
        Stack<BlockPos> savedBreak = copy(build.stackToBreak);
        try {
            if (build.needsClearing() && !build.getFreeAreaDone()) {
                build.scanFreeArea();
                // the stack pops the highest first: top down
                List<BlockPos> free = new ArrayList<>(build.stackToFree);
                Collections.reverse(free);
                for (BlockPos pos : free) {
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir() || BuildArea.isLiquid(state) || !planned.add(pos.asLong())) continue;
                    add(positions, kinds, states, materials, finished, pos, FREE, state, "", "");
                }
            }
            build.scanBreakArea();
            List<BlockPos> breaks = new ArrayList<>(build.stackToBreak);
            breaks.sort(Comparator.comparingInt((BlockPos pos) -> -pos.getY()));
            for (BlockPos pos : breaks) {
                if (!planned.add(pos.asLong())) continue;
                add(positions, kinds, states, materials, finished, pos, BREAK, level.getBlockState(pos), "", "");
            }
        } finally {
            build.stackToFree.clear();
            build.stackToFree.addAll(savedFree);
            build.stackToBreak.clear();
            build.stackToBreak.addAll(savedBreak);
        }

        // the blocks, from the bottom up
        List<BuildBlock> place = new ArrayList<>(build.stackToPlace);
        place.sort(Comparator.comparingInt(block -> block.getPos().getY()));
        for (BuildBlock block : place) {
            if (positions.size() >= MAX_ACTIONS) break;
            BlockPos pos = block.getPos();
            BlockState target = block.getState();
            BlockState now = level.getBlockState(pos);
            // a dirt path on grass and dirt over a path: with the shovel, no material
            boolean path = target.is(Blocks.DIRT_PATH) && BuildArea.isPathGround(now) || BuildArea.isUnPath(now, target);
            String material = "", finishedItem = "";
            if (!path) {
                Item item = BuildBlockParse.parseBlock(target.getBlock(), level).getItem();
                if (item instanceof BlockItem) material = SimulationStep.id(item);
                Item done = BuildBlockParse.getFinishedItem(target.getBlock(), level);
                if (done != null) finishedItem = SimulationStep.id(done);
            }
            add(positions, kinds, states, materials, finished, pos, path ? PATH : PLACE, target, material, finishedItem);
        }
        if (positions.isEmpty()) return null;
        int size = Math.min(positions.size(), MAX_ACTIONS);

        CompoundTag tag = new CompoundTag();
        tag.putLongArray("Pos", positions.subList(0, size).stream().mapToLong(Long::longValue).toArray());
        byte[] kindArray = new byte[size];
        for (int i = 0; i < size; i++) kindArray[i] = kinds.get(i);
        tag.putByteArray("Kind", kindArray);
        tag.putIntArray("States", states.subList(0, size).stream().mapToInt(Integer::intValue).toArray());
        tag.put("Materials", materials);
        tag.put("Finished", finished);
        tag.putByteArray("Did", new byte[size]);
        tag.putBoolean("Paid", build.isPaidWithCurrency());
        return tag;
    }

    private static Stack<BlockPos> copy(Stack<BlockPos> stack) {
        Stack<BlockPos> copy = new Stack<>();
        copy.addAll(stack);
        return copy;
    }

    private static void add(List<Long> positions, List<Byte> kinds, List<Integer> states, ListTag materials, ListTag finished,
                            BlockPos pos, byte kind, BlockState state, String material, String finishedItem) {
        positions.add(pos.asLong());
        kinds.add(kind);
        states.add(Block.getId(state));
        materials.add(StringTag.valueOf(material));
        finished.add(StringTag.valueOf(finishedItem));
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> builders = step.workers("builder");
        if (builders.isEmpty()) return;
        CompoundTag state = step.area.state;
        long[] positions = state.getLongArray("Pos");
        byte[] kinds = state.getByteArray("Kind");
        int[] states = state.getIntArray("States");
        byte[] did = state.getByteArray("Did");
        ListTag materials = state.getList("Materials", Tag.TAG_STRING);
        ListTag finished = state.getList("Finished", Tag.TAG_STRING);
        int size = positions.length;
        if (kinds.length != size || states.length != size || did.length != size || materials.size() != size || finished.size() != size) return;
        boolean paid = state.getBoolean("Paid");

        // the builders one after the other, each with his time, his tools, his material and his storage
        SimulationStep.Crew crew = step.crew(builders, step.efficiency);

        // the places of the blocks to place: a block waits for an open one below it
        Map<Long, Integer> placeAt = new HashMap<>();
        for (int i = 0; i < size; i++) if (kinds[i] == PLACE || kinds[i] == PATH) placeAt.put(positions[i], i);

        int freed = 0, broken = 0, placed = 0;
        Set<String> waits = new TreeSet<>();
        for (int i = 0; i < size && crew.peek() != null; i++) {
            if (did[i] != 0) continue;
            byte kind = kinds[i];
            BlockPos pos = BlockPos.of(positions[i]);
            BlockState block = Block.stateById(states[i]);

            if (kind == FREE || kind == BREAK) {
                // online he digs only with a digging tool
                WorkerEntry next = crew.peek();
                if (!hasTool(step, next, stack -> stack.getItem() instanceof DiggerItem)) {
                    waits.add("a pickaxe");
                    break;
                }
                Predicate<ItemStack> isTool = toolFor(block);
                ItemStack nextTool = isTool == null ? null : step.tool(next, isTool);
                WorkerEntry builder = crew.take(MineSimulator.breakTicks(nextTool, block) + WALK_TICKS);
                if (builder == null) break;
                ItemStack tool = isTool == null ? null : step.tool(builder, isTool);
                ItemStack used = tool == null ? ItemStack.EMPTY : tool.copy();
                if (tool != null) step.useTool(builder, isTool, 1);
                // he keeps everything he breaks (BuilderEntity.finalizeBlockBreak)
                for (ItemStack drop : Block.getDrops(block, step.level, pos, null, null, used)) step.store(builder, drop);
                did[i] = DONE;
                if (kind == FREE) freed++;
                else broken++;
                continue;
            }
            // placing: the list has clearing and breaking first, so here everything is out of the way
            // not over a block that is still missing
            Integer below = placeAt.get(pos.below().asLong());
            if (below != null && did[below] == 0) continue;
            WorkerEntry builder = crew.take(PLACE_TICKS);
            if (builder == null) break;

            if (kind == PATH) {
                if (!paid && !hasTool(step, builder, stack -> stack.getItem() instanceof ShovelItem)) {
                    crew.refund(builder, PLACE_TICKS);
                    waits.add("a shovel");
                    continue;
                }
                if (!paid) step.useTool(builder, stack -> stack.getItem() instanceof ShovelItem, 1);
            }
            else if (!paid && !takeMaterial(step, builder, finished.getString(i), materials.getString(i))) {
                // missing: left out, he goes on with the rest like online
                crew.refund(builder, PLACE_TICKS);
                if (!materials.getString(i).isEmpty()) waits.add(materials.getString(i).replace("minecraft:", ""));
                continue;
            }
            did[i] = DONE;
            placed++;
        }
        state.putByteArray("Did", did);
        // the time they did not need goes to their other builds
        crew.giveBack();

        int open = 0, freeOpen = 0;
        for (int i = 0; i < size; i++) {
            if (did[i] == 0) open++;
            if (did[i] == 0 && kinds[i] == FREE) freeOpen++;
        }
        CompoundTag pending = step.area.pending;
        if (freed + broken + placed > 0) pending.putBoolean("Work", true);
        if (freeOpen == 0) pending.putBoolean("FreeDone", true);
        SimulationLog.track(step, builders, 0D);
        pending.putInt("Freed", pending.getInt("Freed") + freed);
        pending.putInt("Broken", pending.getInt("Broken") + broken);
        pending.putInt("Placed", pending.getInt("Placed") + placed);
        pending.putInt("Open", open);
        if (!waits.isEmpty()) pending.putString("Waits", String.join(", ", waits));
        else pending.remove("Waits");

        step.note("freed", freed);
        step.note("broken", broken);
        step.note("placed", placed);
        step.note("open", open + "/" + size);
        step.note("waits", waits.isEmpty() ? "-" : String.join(", ", waits));
    }

    private static boolean hasTool(SimulationStep step, WorkerEntry builder, Predicate<ItemStack> isTool) {
        return step.tool(builder, isTool) != null || step.findAvailable(builder, isTool) != null;
    }

    /** Pickaxe, shovel or axe for the block, null = by hand. */
    @Nullable
    private static Predicate<ItemStack> toolFor(BlockState state) {
        Predicate<ItemStack> tool = MineSimulator.toolFor(state);
        if (tool == null && state.is(BlockTags.MINEABLE_WITH_AXE)) tool = stack -> stack.getItem() instanceof AxeItem;
        return tool;
    }

    /** The finished item if the builder or his storage has it, else the material. Nothing needed = true. */
    private static boolean takeMaterial(SimulationStep step, WorkerEntry builder, String finishedId, String materialId) {
        Item finished = finishedId.isEmpty() ? null : SimulationStep.item(finishedId);
        if (finished != null && step.take(builder, finished, 1) == 1) return true;
        Item material = materialId.isEmpty() ? null : SimulationStep.item(materialId);
        if (material == null) return true;
        return step.take(builder, material, 1) == 1;
    }

    // ------------------------------------------------------------------ apply

    /**
     * The done part of the list into the world, in its order: cleared and broken blocks go (no drops, they are in
     * the storage), the blocks are placed. As much per call as {@link WorkersSimulation#applyBudgetNanos} allows.
     */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        BuildArea build = (BuildArea) area;
        // a save of the older simulation: blocks without order
        for (long packed : pending.getLongArray("Free")) {
            BlockPos pos = BlockPos.of(packed);
            if (!level.getBlockState(pos).isAir()) level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        pending.remove("Free");
        pending.remove("Place");

        int changed = 0;
        if (pending.getBoolean("Work")) {
            SimulationData.AreaEntry entry = SimulationData.get(level.getServer()).areas.get(area.getUUID());
            if (entry == null) return true;
            CompoundTag state = entry.state;
            long[] positions = state.getLongArray("Pos");
            byte[] kinds = state.getByteArray("Kind");
            int[] states = state.getIntArray("States");
            byte[] did = state.getByteArray("Did");
            int size = Math.min(positions.length, Math.min(kinds.length, Math.min(states.length, did.length)));
            long deadline = System.nanoTime() + WorkersSimulation.applyBudgetNanos();
            boolean more = false;
            for (int i = 0; i < size; i++) {
                if (did[i] != DONE) continue;
                if (System.nanoTime() > deadline) {
                    more = true;
                    break;
                }
                BlockPos pos = BlockPos.of(positions[i]);
                BlockState world = level.getBlockState(pos);
                if (kinds[i] == FREE || kinds[i] == BREAK) {
                    if (!world.isAir() && !BuildArea.isLiquid(world)) level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                }
                else {
                    BlockState target = Block.stateById(states[i]);
                    if (!world.equals(target)) level.setBlock(pos, target, Block.UPDATE_ALL);
                    build.removeBuildBlockToPlace(pos);
                }
                did[i] = APPLIED;
                changed++;
            }
            state.putByteArray("Did", did);
            if (more) {
                SimulationLog.info("build {}: put {} blocks into the world, more next tick", area.getUUID(), changed);
                return false;
            }
            freeTrapped(build, level);
        }
        if (pending.getBoolean("FreeDone")) build.setFreeAreaDone(true);

        SimulationLog.info("build {}: cleared {}, broke {}, placed {} blocks, {} open{}", area.getUUID(),
                pending.getInt("Freed"), pending.getInt("Broken"), pending.getInt("Placed"), pending.getInt("Open"),
                pending.contains("Waits") ? ", waits for " + pending.getString("Waits") : "");
        SimulationLog.report(area, pending, level, "build",
                String.format(Locale.ROOT, "cleared %d, broke %d, placed %d blocks, %d left", pending.getInt("Freed"),
                        pending.getInt("Broken"), pending.getInt("Placed"), pending.getInt("Open")),
                pending.contains("Waits") ? "waits for " + pending.getString("Waits") : "no stop");
        return true;
    }

    /** Who stands in a block now (worker, villager, animal) is put on top of it. */
    private static void freeTrapped(BuildArea build, ServerLevel level) {
        for (LivingEntity entity : level.getEntitiesOfClass(LivingEntity.class, build.getArea().inflate(1))) {
            if (!entity.isInWall()) continue;
            BlockPos top = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, entity.blockPosition());
            entity.teleportTo(top.getX() + 0.5D, top.getY(), top.getZ() + 0.5D);
        }
    }
}
