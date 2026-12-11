package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.MinerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.MiningArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.Tags;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

/**
 * Mine, block by block. When the mine stops (its chunk stops ticking, or no player near) the work of the miner is
 * read as a list in his order, with the scans of the {@link MiningArea} itself: close the holes and fluids with the
 * fill block, dig the blocks (top down, the nearest first), the ores in the walls; in levels mode level after level,
 * each with its ladder first. While away the miners work down the list as their time goes, only with a pickaxe
 * like online: blocks give their drops (with the tool, what he picks up) into the storage, fill blocks and ladders
 * come from him or his storage. Without a ladder or a fill block where he needs one he waits, like online. When the
 * mine ticks again the done part of the list is put into the world in its order (a part per tick, already while
 * the player is on his way), then the miner goes on from there.
 */
public class MineSimulator implements AreaSimulator {
    /** Blocks of a mine kept in the file at most. */
    private static final int MAX_ACTIONS = 8192;
    /** Ticks from one block to the next: the next position is picked a tick after the break, a step now and then. */
    private static final double WALK_TICKS = 3D;
    /** Ticks to put a fill block or a ladder. */
    private static final double PLACE_TICKS = 10D;
    /** Wall ores: at most this far beside the area, like {@code MiningArea.scanForOresOnWalls}. */
    private static final int WALL_REACH = 3;

    /** Kinds of the work: dig a block, put the fill block, dig the cell of the ladder and put the ladder, next level. */
    private static final byte BREAK = 0;
    private static final byte FILL = 1;
    private static final byte LADDER = 2;
    /** A ladder whose wall behind is open: a fill block there first. */
    private static final byte LADDER_WALL = 3;
    private static final byte NEXT_LEVEL = 4;

    @Override
    public String id() {
        return "mine";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof MiningArea;
    }

    /** The mine and its walls are loaded: only then it is read or changed. */
    @Override
    public boolean ready(AbstractWorkAreaEntity area) {
        AABB box = area.getArea().inflate(WALL_REACH + 1);
        return area.level().hasChunksAt(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ));
    }

    /** The dug blocks go into the world a part per tick, already while the player is on his way. */
    @Override
    public boolean applyEarly(CompoundTag pending) {
        return pending.contains("To");
    }

    /**
     * Ticks to break the block. Like {@code AbstractWorkerEntity.mineBlock}, which the miner and the builder call
     * every tick while they dig: each call the progress grows by twice the speed of the item in use, the block needs
     * 30 x its hardness (cut to whole numbers like there). The workers use no item there ({@code getUseItem()} is
     * empty), so the speed is that of the hand. A block without hardness goes at the first call.
     */
    public static double breakTicks(@Nullable ItemStack tool, BlockState state) {
        float hardness = state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (hardness < 0F) return Double.MAX_VALUE;
        int needed = (int) (hardness * 30F);
        int perCall = Math.max(1, (int) (ItemStack.EMPTY.getDestroySpeed(state) * 2F));
        return Math.max(1, (needed + perCall - 1) / perCall);
    }

    // ------------------------------------------------------------------ snapshot

    /**
     * The work of the miner from here on, read with the scans of the area (its stacks and its level are put back
     * afterwards, the miner online keeps his plan).
     */
    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        MiningArea mine = (MiningArea) area;
        if (mine.isDone() && !mine.getKeepOn()) return null;
        boolean seal = mine.getCloseFloor() || mine.getCloseFluids();

        List<Long> positions = new ArrayList<>();
        List<Byte> kinds = new ArrayList<>();
        Set<Long> planned = new HashSet<>();
        Stack<BlockPos> savedBreak = copy(mine.stackToBreak);
        Stack<BlockPos> savedPlace = copy(mine.stackToPlace);
        int savedLevel = mine.getCurrentLevel();
        try {
            if (mine.isLevels()) {
                for (int l = savedLevel; l < mine.getTotalLevels() && mine.levelFits(l) && positions.size() < MAX_ACTIONS; l++) {
                    mine.setCurrentLevel(l);
                    // the ladder down to the level first
                    Direction facing = mine.ladderFacing();
                    for (BlockPos cell : mine.shaftCells(l)) {
                        if (level.getBlockState(cell).is(Blocks.LADDER)) continue;
                        BlockPos wall = cell.relative(facing.getOpposite());
                        boolean open = !level.getBlockState(wall).isFaceSturdy(level, wall, facing);
                        add(positions, kinds, planned, cell, open ? LADDER_WALL : LADDER);
                    }
                    // the holes and fluids around the level, then the level, then the ores beside it
                    if (seal) {
                        mine.stackToPlace.clear();
                        mine.scanFloorArea();
                        for (BlockPos pos : mine.stackToPlace) add(positions, kinds, planned, pos, FILL);
                    }
                    mine.stackToBreak.clear();
                    mine.scanBreakArea();
                    List<BlockPos> blocks = new ArrayList<>(mine.stackToBreak);
                    BlockPos stand = mine.standPos(l);
                    blocks.sort(Comparator.comparingDouble(pos -> pos.distSqr(stand)));
                    for (BlockPos pos : blocks) add(positions, kinds, planned, pos, BREAK);
                    if (mine.getMineWallOres()) {
                        for (BlockPos pos : wallOres(level, mine, mine.currentLevelBox(), true, blocks)) add(positions, kinds, planned, pos, BREAK);
                    }
                    if (l + 1 < mine.getTotalLevels() && mine.levelFits(l + 1)) {
                        positions.add(0L);
                        kinds.add(NEXT_LEVEL);
                    }
                }
            }
            else {
                if (seal) {
                    mine.stackToPlace.clear();
                    mine.scanFloorArea();
                    for (BlockPos pos : mine.stackToPlace) add(positions, kinds, planned, pos, FILL);
                }
                mine.stackToBreak.clear();
                mine.scanBreakArea();
                List<BlockPos> blocks = new ArrayList<>(mine.stackToBreak);
                // from the top, the nearest to the entrance first
                BlockPos origin = mine.getOnPos();
                blocks.sort(Comparator.comparingInt((BlockPos pos) -> -pos.getY()).thenComparingDouble(pos -> pos.distSqr(origin)));
                for (BlockPos pos : blocks) add(positions, kinds, planned, pos, BREAK);
                // the ores in the walls that are open when the area is dug out (never on a staircase)
                if (mine.getMineWallOres() && !mine.isStairs()) {
                    for (BlockPos pos : wallOres(level, mine, mine.getArea(), false, blocks)) add(positions, kinds, planned, pos, BREAK);
                }
            }
        } finally {
            mine.setCurrentLevel(savedLevel);
            mine.stackToBreak.clear();
            mine.stackToBreak.addAll(savedBreak);
            mine.stackToPlace.clear();
            mine.stackToPlace.addAll(savedPlace);
        }
        if (positions.isEmpty()) return null;
        int size = Math.min(positions.size(), MAX_ACTIONS);

        long[] packed = new long[size];
        byte[] kindArray = new byte[size];
        int[] states = new int[size];
        for (int i = 0; i < size; i++) {
            packed[i] = positions.get(i);
            kindArray[i] = kinds.get(i);
            states[i] = kindArray[i] == NEXT_LEVEL ? 0 : Block.getId(level.getBlockState(BlockPos.of(packed[i])));
        }
        CompoundTag tag = new CompoundTag();
        tag.putLongArray("Pos", packed);
        tag.putByteArray("Kind", kindArray);
        tag.putIntArray("States", states);
        tag.putByteArray("Did", new byte[size]);
        tag.putInt("Next", 0);
        tag.putInt("Level", savedLevel);
        tag.putBoolean("Levels", mine.isLevels());
        tag.putString("Fill", SimulationStep.id(mine.getFillItem().getItem()));
        return tag;
    }

    private static Stack<BlockPos> copy(Stack<BlockPos> stack) {
        Stack<BlockPos> copy = new Stack<>();
        copy.addAll(stack);
        return copy;
    }

    private static void add(List<Long> positions, List<Byte> kinds, Set<Long> planned, BlockPos pos, byte kind) {
        // a block once: the ladder cell is not dug again as a block of its level (what is closed now is open now,
        // what is dug is solid now, so the two never meet)
        if (!planned.add(pos.asLong())) return;
        positions.add(pos.asLong());
        kinds.add(kind);
    }

    /**
     * The ores in the walls beside the box that lie open when the blocks are dug: next to a dug block, or next to
     * such an ore (a vein), like {@code MiningArea.scanForOresOnWalls} finds them round after round.
     */
    private static List<BlockPos> wallOres(ServerLevel level, MiningArea mine, AABB box, boolean sameRows, List<BlockPos> dug) {
        Set<BlockPos> open = new HashSet<>(dug);
        AABB band = box.inflate(WALL_REACH);
        List<BlockPos> ores = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        for (BlockPos pos : dug) {
            for (Direction dir : Direction.values()) queue.add(pos.relative(dir));
        }
        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();
            if (!seen.add(pos) || open.contains(pos)) continue;
            if (!inside(band, pos) || inside(box, pos)) continue;
            if (sameRows && (pos.getY() < box.minY || pos.getY() > box.maxY)) continue;
            BlockState state = level.getBlockState(pos);
            if (!state.is(Tags.Blocks.ORES) || MiningArea.holdsLadder(level, pos)) continue;
            ores.add(pos);
            for (Direction dir : Direction.values()) queue.add(pos.relative(dir));
        }
        return ores;
    }

    /** The block lies in the box (corners are blocks, both inclusive). */
    private static boolean inside(AABB box, BlockPos pos) {
        return pos.getX() >= box.minX && pos.getX() <= box.maxX && pos.getY() >= box.minY && pos.getY() <= box.maxY
                && pos.getZ() >= box.minZ && pos.getZ() <= box.maxZ;
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> miners = step.workers("miner");
        if (miners.isEmpty()) return;
        CompoundTag state = step.area.state;
        long[] positions = state.getLongArray("Pos");
        byte[] kinds = state.getByteArray("Kind");
        int[] states = state.getIntArray("States");
        byte[] did = state.getByteArray("Did");
        int next = state.getInt("Next");
        int size = positions.length;
        if (kinds.length != size || states.length != size || did.length != size || next >= size) return;
        boolean levels = state.getBoolean("Levels");
        Item fill = SimulationStep.item(state.getString("Fill"));
        int from = next;

        int broken = 0, filled = 0, ladders = 0, skipped = 0, levelsDone = 0;
        String waits = null;
        // the time each miner did not need (mine done, waiting for material) goes to his other areas
        Map<WorkerEntry, Double> unused = new HashMap<>();
        for (WorkerEntry miner : miners) unused.put(miner, step.workTicks(miner) * step.efficiency);
        for (WorkerEntry miner : miners) {
            double budget = step.workTicks(miner) * step.efficiency;
            while (next < size && waits == null) {
                byte kind = kinds[next];
                BlockPos pos = BlockPos.of(positions[next]);
                BlockState block = Block.stateById(states[next]);

                // online he digs nothing without a pickaxe: he waits for one
                if (kind != NEXT_LEVEL && kind != FILL && !hasPickaxe(step, miner)) {
                    waits = "a pickaxe";
                    break;
                }
                if (kind == NEXT_LEVEL) {
                    levelsDone++;
                    state.putInt("Level", state.getInt("Level") + 1);
                    next++;
                    continue;
                }
                if (kind == FILL) {
                    if (budget < PLACE_TICKS) break;
                    if (fill == null || step.take(miner, fill, 1) <= 0) {
                        // a levels mine is not dug without its holes closed, else he goes on without
                        if (levels) {
                            waits = "fill blocks";
                            break;
                        }
                        next++;
                        continue;
                    }
                    budget -= PLACE_TICKS;
                    did[next++] = 1;
                    filled++;
                    continue;
                }
                if (kind == LADDER || kind == LADDER_WALL) {
                    // the cell is dug, then the ladder put in (and a fill block behind it where the wall is open)
                    double cost = PLACE_TICKS + (isSolid(block) ? breakTicks(null, block) + WALK_TICKS : 0D);
                    if (kind == LADDER_WALL) cost += PLACE_TICKS;
                    if (budget < cost) break;
                    if (step.available(miner, Items.LADDER) <= 0) {
                        waits = "ladders";
                        break;
                    }
                    if (kind == LADDER_WALL && (fill == null || step.available(miner, fill) <= 0)) {
                        waits = "fill blocks";
                        break;
                    }
                    budget -= cost;
                    if (isSolid(block)) {
                        dig(step, miner, block, pos);
                        broken++;
                    }
                    step.take(miner, Items.LADDER, 1);
                    if (kind == LADDER_WALL) step.take(miner, fill, 1);
                    did[next++] = 1;
                    ladders++;
                    continue;
                }

                // BREAK: a block that needs a tool he does not have stays, like MinerEntity.shouldIgnoreBlock
                Predicate<ItemStack> isTool = toolFor(block);
                ItemStack tool = isTool == null ? null : step.tool(miner, isTool);
                if (block.isAir() || block.requiresCorrectToolForDrops() && !hasCorrectTool(step, miner, block)) {
                    next++;
                    skipped++;
                    continue;
                }
                double cost = breakTicks(tool, block) + WALK_TICKS;
                if (budget < cost) break;
                budget -= cost;
                dig(step, miner, block, pos);
                did[next++] = 1;
                broken++;
            }
            unused.put(miner, budget);
            if (waits != null) break;
        }
        for (Map.Entry<WorkerEntry, Double> entry : unused.entrySet()) {
            if (step.efficiency > 0D) step.giveBack(entry.getKey(), entry.getValue() / step.efficiency);
        }
        state.putInt("Next", next);
        state.putByteArray("Did", did);

        CompoundTag pending = step.area.pending;
        if (next > from) {
            // the part of the list that goes into the world when the mine ticks again
            if (!pending.contains("To")) pending.putInt("From", from);
            pending.putInt("To", next);
            pending.putInt("Level", state.getInt("Level"));
        }
        SimulationLog.track(step, miners, 0D);
        pending.putInt("Broken", pending.getInt("Broken") + broken);
        pending.putInt("Filled", pending.getInt("Filled") + filled);
        pending.putInt("Ladders", pending.getInt("Ladders") + ladders);
        pending.putInt("LevelsDone", pending.getInt("LevelsDone") + levelsDone);
        if (waits != null) pending.putString("Waits", waits);
        else pending.remove("Waits");

        step.note("broken", broken);
        step.note("filled", filled);
        step.note("ladders", ladders);
        step.note("skippedNoTool", skipped);
        step.note("levels", levelsDone);
        step.note("waits", waits == null ? "-" : waits);
        step.note("done", next + "/" + size);
    }

    private static boolean isSolid(BlockState state) {
        return !state.isAir() && state.getFluidState().isEmpty() && !state.canBeReplaced();
    }

    /** A pickaxe in his hand or bag, or one in his storage he would fetch. */
    private static boolean hasPickaxe(SimulationStep step, WorkerEntry miner) {
        Predicate<ItemStack> pickaxe = stack -> stack.getItem() instanceof PickaxeItem;
        return step.tool(miner, pickaxe) != null || step.findAvailable(miner, pickaxe) != null;
    }

    /** Like {@code MinerEntity.canBreakBlock}: a tool for the drops in his hand or bag (or a spare in his storage). */
    private static boolean hasCorrectTool(SimulationStep step, WorkerEntry miner, BlockState block) {
        Predicate<ItemStack> correct = stack -> stack.isCorrectToolForDrops(block);
        return step.tool(miner, correct) != null || step.findAvailable(miner, correct) != null;
    }

    /** Digs the block with the tool for it: its drops (with the tool's enchantments) he picks up go into the storage. */
    private static void dig(SimulationStep step, WorkerEntry miner, BlockState block, BlockPos pos) {
        Predicate<ItemStack> isTool = toolFor(block);
        ItemStack tool = isTool == null ? null : step.tool(miner, isTool);
        ItemStack used = tool == null ? ItemStack.EMPTY : tool.copy();
        if (tool != null) step.useTool(miner, isTool, 1);
        for (ItemStack drop : Block.getDrops(block, step.level, pos, null, null, used)) {
            if (MinerEntity.isPickup(drop)) step.store(miner, drop);
        }
    }

    /** Shovel or pickaxe as {@code MinerEntity.changeTool} picks it, null = by hand. */
    @Nullable
    static Predicate<ItemStack> toolFor(BlockState state) {
        if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) return stack -> stack.getItem() instanceof ShovelItem;
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)) return stack -> stack.getItem() instanceof PickaxeItem;
        return null;
    }

    // ------------------------------------------------------------------ apply

    /**
     * The done part of the list into the world, in its order: fill blocks, dug blocks (no drops, they are in the
     * storage), ladders. As much per call as {@link WorkersSimulation#applyBudgetNanos} allows, the rest next tick.
     */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        MiningArea mine = (MiningArea) area;
        // a save of the older simulation: the blocks it dug, without order
        for (long packed : pending.getLongArray("Break")) {
            BlockPos pos = BlockPos.of(packed);
            if (!level.getBlockState(pos).isAir()) level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        pending.remove("Break");
        if (pending.contains("To")) {
            SimulationData.AreaEntry entry = SimulationData.get(level.getServer()).areas.get(area.getUUID());
            if (entry == null) return true;
            CompoundTag state = entry.state;
            long[] positions = state.getLongArray("Pos");
            byte[] kinds = state.getByteArray("Kind");
            byte[] did = state.getByteArray("Did");
            int to = Math.min(pending.getInt("To"), Math.min(positions.length, Math.min(kinds.length, did.length)));
            int i = pending.contains("Done") ? pending.getInt("Done") : pending.getInt("From");
            Item fillItem = SimulationStep.item(state.getString("Fill"));
            BlockState fill = fillItem instanceof BlockItem blockItem ? blockItem.getBlock().defaultBlockState() : Blocks.COBBLESTONE.defaultBlockState();
            Direction facing = mine.ladderFacing();
            long deadline = System.nanoTime() + WorkersSimulation.applyBudgetNanos();
            int changed = 0;
            for (; i < to; i++) {
                if (did[i] == 0 || kinds[i] == NEXT_LEVEL) continue;
                BlockPos pos = BlockPos.of(positions[i]);
                BlockState world = level.getBlockState(pos);
                FluidState fluid = level.getFluidState(pos);
                switch (kinds[i]) {
                    case FILL -> {
                        // like closeHoles: only where it is still open
                        if (world.isAir() || !fluid.isEmpty() || world.canBeReplaced()) level.setBlock(pos, fill, Block.UPDATE_ALL);
                    }
                    case LADDER, LADDER_WALL -> {
                        BlockPos wall = pos.relative(facing.getOpposite());
                        if (kinds[i] == LADDER_WALL && !level.getBlockState(wall).isFaceSturdy(level, wall, facing)) level.setBlock(wall, fill, Block.UPDATE_ALL);
                        if (!world.is(Blocks.LADDER)) {
                            boolean water = fluid.is(FluidTags.WATER) && fluid.isSource();
                            level.setBlock(pos, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, facing).setValue(LadderBlock.WATERLOGGED, water), Block.UPDATE_ALL);
                        }
                    }
                    default -> {
                        // dug in the simulation, its drops are in the storage
                        if (!world.isAir() && fluid.isEmpty() && !mine.shouldIgnore(world)) level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    }
                }
                changed++;
                if (System.nanoTime() > deadline) {
                    i++;
                    break;
                }
            }
            if (i < to) {
                pending.putInt("Done", i);
                SimulationLog.info("mine {}: put {} jobs into the world, {} of {} done, more next tick", area.getUUID(), changed, i, to);
                return false;
            }
            // the miner goes on from the level the simulation got to, with a new plan from what is there now
            if (mine.isLevels()) mine.setCurrentLevel(pending.getInt("Level"));
            mine.resetWork();
        }
        SimulationLog.info("mine {}: {} blocks dug, {} holes closed, {} ladders, {} levels further{}", area.getUUID(),
                pending.getInt("Broken"), pending.getInt("Filled"), pending.getInt("Ladders"), pending.getInt("LevelsDone"),
                pending.contains("Waits") ? ", waits for " + pending.getString("Waits") : "");
        SimulationLog.report(area, pending, level, "mine",
                String.format(Locale.ROOT, "dug %d blocks, closed %d holes, put %d ladders, %d levels further",
                        pending.getInt("Broken"), pending.getInt("Filled"), pending.getInt("Ladders"), pending.getInt("LevelsDone")),
                pending.contains("Waits") ? "stopped, waits for " + pending.getString("Waits") : "no stop");
        return true;
    }
}
