package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.MinerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.MiningArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

/**
 * Mine: the blocks of the area are read while it ticks (the same blocks as {@code MiningArea.scanBreakArea}),
 * top down. Away, the miners break them one after the other as their time goes, with the speed of
 * {@code AbstractWorkerEntity.mineBlock}; the drops go to the storage. When the area ticks again, the broken
 * blocks are taken out of the world (without drops, they are in the storage already).
 */
public class MineSimulator implements AreaSimulator {
    /** Blocks of a mine kept in the file at most. */
    private static final int MAX_BLOCKS = 8192;
    /** Ticks to walk to the next block. */
    private static final double WALK_TICKS = 10D;
    /** Blocks put back into the world per tick of the area (every 20 ticks). */
    private static final int APPLY_PER_CALL = 512;

    @Override
    public String id() {
        return "mine";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof MiningArea;
    }

    @Override
    public int snapshotInterval() {
        return 200;
    }

    /**
     * Ticks to break the block. Like {@code AbstractWorkerEntity.mineBlock}: every 5 ticks the progress grows by
     * twice the speed of the item in use, the block needs 30 x its hardness. The workers use no item there
     * ({@code getUseItem()} is empty), so the speed is that of the hand.
     */
    public static double breakTicks(@Nullable ItemStack tool, BlockState state) {
        float hardness = state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (hardness < 0F) return Double.MAX_VALUE;
        float speed = ItemStack.EMPTY.getDestroySpeed(state) * 2F;
        int calls = (int) Math.ceil(hardness * 30F / Math.max(1F, (int) speed));
        return Math.max(1, calls) * 5D;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        MiningArea mine = (MiningArea) area;
        if (mine.isDone() && !mine.getKeepOn()) return null;
        AABB box = mine.getArea();
        boolean stairs = mine.isStairs();
        BlockPos origin = mine.getOnPos();

        List<BlockPos> positions = new ArrayList<>();
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(box)::iterator) {
            if (!level.isLoaded(pos)) continue;
            BlockState state = level.getBlockState(pos);
            FluidState fluid = level.getFluidState(pos);
            if (state.isAir() || !fluid.isEmpty() || mine.isAir(state) || mine.shouldIgnore(state)) continue;
            // the same cells as MiningArea.scanBreakArea
            if (stairs ? !mine.isStairsAir(pos) : pos.getY() == (int) box.maxY) continue;
            positions.add(pos.immutable());
        }
        if (positions.isEmpty()) return null;
        // from the top, the nearest to the entrance first
        positions.sort(Comparator.comparingInt((BlockPos pos) -> -pos.getY()).thenComparingDouble(pos -> pos.distSqr(origin)));
        if (positions.size() > MAX_BLOCKS) positions = positions.subList(0, MAX_BLOCKS);

        long[] packed = new long[positions.size()];
        int[] states = new int[positions.size()];
        for (int i = 0; i < positions.size(); i++) {
            packed[i] = positions.get(i).asLong();
            states[i] = Block.getId(level.getBlockState(positions.get(i)));
        }
        CompoundTag tag = new CompoundTag();
        tag.putLongArray("Pos", packed);
        tag.putIntArray("States", states);
        tag.putInt("Next", 0);
        return tag;
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> miners = step.workers("miner");
        if (miners.isEmpty()) return;
        CompoundTag state = step.area.state;
        long[] positions = state.getLongArray("Pos");
        int[] states = state.getIntArray("States");
        int next = state.getInt("Next");
        if (next >= positions.length) return;

        List<Long> broken = new ArrayList<>();
        int skipped = 0;
        for (WorkerEntry miner : miners) {
            double budget = step.workTicks(miner) * step.efficiency;
            while (next < positions.length) {
                BlockState block = Block.stateById(states[next]);
                BlockPos pos = BlockPos.of(positions[next]);
                Predicate<ItemStack> isTool = toolFor(block);
                ItemStack tool = isTool == null ? null : step.tool(miner, isTool);
                // a block that needs a tool he does not have stays, like MinerEntity.shouldIgnoreBlock
                if (block.requiresCorrectToolForDrops() && (tool == null || !tool.isCorrectToolForDrops(block))) {
                    next++;
                    skipped++;
                    continue;
                }
                double cost = breakTicks(tool, block) + WALK_TICKS;
                if (budget < cost) break;
                budget -= cost;

                ItemStack used = tool == null ? ItemStack.EMPTY : tool.copy();
                if (tool != null) step.useTool(miner, isTool, 1);
                for (ItemStack drop : Block.getDrops(block, step.level, pos, null, null, used)) {
                    if (MinerEntity.isPickup(drop)) step.store(miner, drop);
                }
                broken.add(positions[next]);
                next++;
            }
        }
        state.putInt("Next", next);
        step.note("broken", broken.size());
        step.note("skippedNoTool", skipped);
        step.note("done", next + "/" + positions.length);
        if (broken.isEmpty()) return;

        long[] before = step.area.pending.getLongArray("Break");
        long[] all = Arrays.copyOf(before, before.length + broken.size());
        for (int i = 0; i < broken.size(); i++) all[before.length + i] = broken.get(i);
        step.area.pending.putLongArray("Break", all);
    }

    /** Shovel or pickaxe as {@code MinerEntity.changeTool} picks it, null = by hand. */
    @Nullable
    static Predicate<ItemStack> toolFor(BlockState state) {
        if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) return stack -> stack.getItem() instanceof ShovelItem;
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)) return stack -> stack.getItem() instanceof PickaxeItem;
        return null;
    }

    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        long[] positions = pending.getLongArray("Break");
        int done = pending.getInt("Done");
        int end = Math.min(positions.length, done + APPLY_PER_CALL);
        for (int i = done; i < end; i++) {
            BlockPos pos = BlockPos.of(positions[i]);
            if (!level.isLoaded(pos) || level.getBlockState(pos).isAir()) continue;
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
        }
        SimulationLog.info("mine {}: removed blocks {} to {} of {}", area.getUUID(), done, end, positions.length);
        if (end < positions.length) {
            pending.putInt("Done", end);
            return false;
        }
        // the miner works out his blocks again from what is left
        ((MiningArea) area).resetWork();
        return true;
    }
}
