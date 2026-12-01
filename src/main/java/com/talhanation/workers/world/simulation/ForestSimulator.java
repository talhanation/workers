package com.talhanation.workers.world.simulation;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.compat.DynamicTrees;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.LumberArea;
import com.talhanation.workers.world.Tree;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SaplingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Forest: the trees that stand when the lumberjack left, then the trees that grow again on the planting spots
 * (a sapling grows in two stages with 1/7 per random tick). The lumberjack fells as many as his time and his axe
 * allow: logs, the drops of the leaves he picks up, saplings to replant.
 * <p>
 * When the forest ticks again the standing trees he felled are taken out of the world (their wood is in the
 * storage) and planted again, then the saplings get the random ticks of the time away: a sapling that grows up was
 * felled again with the share of the lumberjack, else it is a tree now. Dynamic Trees are not felled out of the
 * world (they fall apart into items): their rooty soil and saplings get the random ticks, the trees grow, and the
 * lumberjack fells them when he is back.
 */
public class ForestSimulator implements AreaSimulator {
    /** Planting spots of a lumber area, see {@code LumberArea.scanPlantArea}. */
    private static final int SPOTS = 9;
    /** Ticks for one tree beside chopping: walking, planting. */
    private static final double TICKS_PER_TREE = 100D;
    private static final double TICKS_PER_LEAF = 4D;
    /** Share of the leaf drops the lumberjack picks up. */
    private static final double LEAF_PICKUP = 0.5D;
    /** Dynamic Trees grow differently: two days for a tree. */
    private static final double DYNAMIC_TREE_TICKS = 48000D;
    private static final int DEFAULT_LOGS = 5;
    private static final int DEFAULT_LEAVES = 40;
    /** Leaves further from a log than this decay (vanilla distance 7). */
    private static final int LEAF_REACH = 6;
    /** Vanilla: a sapling grows one stage with 1 / 7 per random tick, at light 9 or more. */
    private static final int SAPLING_CHANCE = 7;

    @Override
    public String id() {
        return "forest";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof LumberArea;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        LumberArea forest = (LumberArea) area;
        AABB box = forest.getArea();
        int logs = 0, leaves = 0, bases = 0;
        boolean dynamic = false;
        Map<BlockState, Integer> logStates = new HashMap<>();
        Map<BlockState, Integer> leafStates = new HashMap<>();
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(box)::iterator) {
            if (!level.isLoaded(pos)) continue;
            BlockState state = level.getBlockState(pos);
            boolean dynamicBranch = WorkersMain.isDynamicTreesInstalled && DynamicTrees.isDynamicTreesBranch(state.getBlock());
            if (state.is(BlockTags.LOGS) || dynamicBranch) {
                logs++;
                dynamic |= dynamicBranch;
                logStates.merge(state, 1, Integer::sum);
                BlockState below = level.getBlockState(pos.below());
                if (!below.is(BlockTags.LOGS) && !(WorkersMain.isDynamicTreesInstalled && DynamicTrees.isDynamicTreesBranch(below.getBlock()))) bases++;
            }
            else if (state.is(BlockTags.LEAVES)) {
                leaves++;
                leafStates.merge(state, 1, Integer::sum);
            }
        }

        BlockState log = mostCommon(logStates);
        BlockState leaf = mostCommon(leafStates);
        Item sapling = forest.getSaplingStack().getItem();
        if (log == null) log = blockFromSapling(sapling, "_log");
        if (leaf == null) leaf = blockFromSapling(sapling, "_leaves");
        if (log == null) return null;

        int logsPerTree = bases > 0 ? Math.max(1, logs / bases) : DEFAULT_LOGS;
        int leavesPerTree = bases > 0 ? leaves / bases : DEFAULT_LEAVES;
        double growTicks = dynamic ? DYNAMIC_TREE_TICKS : Growth.ticksFor(level, 2, 1D / 7D);

        CompoundTag tag = new CompoundTag();
        tag.putInt("Grown", bases);
        tag.putBoolean("Dynamic", dynamic);
        tag.putInt("Logs", logsPerTree);
        tag.putInt("Leaves", leavesPerTree);
        tag.putDouble("GrowTicks", growTicks);
        tag.put("Log", NbtUtils.writeBlockState(log));
        if (leaf != null) tag.put("Leaf", NbtUtils.writeBlockState(leaf));
        if (!(sapling instanceof net.minecraft.world.item.AirItem)) tag.putString("Sapling", SimulationStep.id(sapling));
        tag.putBoolean("Replant", forest.getReplant());
        tag.putBoolean("Shear", forest.getShearLeaves());
        tag.putBoolean("Strip", forest.getStripLogs());
        return tag;
    }

    @Nullable
    private static BlockState mostCommon(Map<BlockState, Integer> states) {
        return states.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    /** oak_sapling -> oak_log / oak_leaves of the same mod. */
    @Nullable
    private static BlockState blockFromSapling(Item sapling, String suffix) {
        net.minecraft.resources.ResourceLocation id = BuiltInRegistries.ITEM.getKey(sapling);
        if (!id.getPath().endsWith("_sapling")) return null;
        net.minecraft.resources.ResourceLocation blockId = new net.minecraft.resources.ResourceLocation(id.getNamespace(), id.getPath().replace("_sapling", suffix));
        Block block = BuiltInRegistries.BLOCK.get(blockId);
        return block == net.minecraft.world.level.block.Blocks.AIR ? null : block.defaultBlockState();
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> lumberjacks = step.workers("lumberjack");
        if (lumberjacks.isEmpty()) return;
        CompoundTag state = step.area.state;
        BlockState log = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), state.getCompound("Log"));
        int logsPerTree = state.getInt("Logs");
        int leavesPerTree = state.getInt("Leaves");
        boolean shear = state.getBoolean("Shear") && state.contains("Leaf");

        // for the world when the forest ticks again: how long it grew
        CompoundTag pending = step.area.pending;
        pending.putLong("Grow", pending.getLong("Grow") + step.ticks);
        if (state.getBoolean("Dynamic")) {
            step.note("dynamic", "the trees grow, felled when the lumberjack is back");
            return;
        }

        int grown = state.getInt("Grown");
        double regrow = 0D;
        if (state.getBoolean("Replant") && state.getDouble("GrowTicks") > 0D) regrow = SPOTS * step.ticks / state.getDouble("GrowTicks");
        double supply = grown + regrow;

        WorkerEntry lumberjack = lumberjacks.get(0);
        double capacity = 0D;
        for (WorkerEntry worker : lumberjacks) {
            double perTree = TICKS_PER_TREE + logsPerTree * MineSimulator.breakTicks(step.tool(worker, stack -> stack.getItem() instanceof AxeItem), log);
            if (shear) perTree += leavesPerTree * TICKS_PER_LEAF;
            capacity += step.workTicks(worker) / perTree;
        }
        int trees = step.round(Math.min(supply, capacity) * step.efficiency);
        // standing trees first: they come out of the world, the rest grew and was felled out of it
        int cut = Math.min(grown, trees);
        pending.putInt("Cut", pending.getInt("Cut") + cut);
        pending.putDouble("Regrow", pending.getDouble("Regrow") + regrow);
        pending.putInt("Regrown", pending.getInt("Regrown") + trees - cut);
        step.note("standing", grown);
        step.note("treesReady", String.format(java.util.Locale.ROOT, "%.1f", supply));
        step.note("lumberjackCan", String.format(java.util.Locale.ROOT, "%.1f", capacity));
        step.note("trees", trees);
        step.note("logsPerTree", logsPerTree);
        if (trees <= 0) return;

        // the axe: one use per log, without one he chops by hand
        int logs = trees * logsPerTree;
        if (step.tool(lumberjack, stack -> stack.getItem() instanceof AxeItem) != null) {
            step.useTool(lumberjack, stack -> stack.getItem() instanceof AxeItem, logs);
        }
        state.putInt("Grown", Math.max(0, grown - trees));

        Map<Item, Integer> drops = new HashMap<>();
        BlockState dropped = log;
        if (state.getBoolean("Strip")) {
            Block stripped = LumberArea.getStrippedBlock(log);
            if (stripped != null) dropped = stripped.defaultBlockState();
        }
        BlockPos pos = step.area.pos;
        BlockState logDrop = dropped;
        for (Map.Entry<Item, Integer> entry : step.roll(logs, () -> Block.getDrops(logDrop, step.level, pos, null)).entrySet()) {
            drops.merge(entry.getKey(), entry.getValue(), Integer::sum);
        }
        if (state.contains("Leaf")) {
            BlockState leaf = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), state.getCompound("Leaf"));
            int leaves = trees * leavesPerTree;
            if (shear && step.tool(lumberjack, stack -> stack.getItem() instanceof ShearsItem) != null) {
                int sheared = step.useTool(lumberjack, stack -> stack.getItem() instanceof ShearsItem, leaves);
                drops.merge(leaf.getBlock().asItem(), sheared, Integer::sum);
            }
            else {
                int picked = step.round(leaves * LEAF_PICKUP);
                for (Map.Entry<Item, Integer> entry : step.roll(picked, () -> Block.getDrops(leaf, step.level, pos, null)).entrySet()) {
                    drops.merge(entry.getKey(), entry.getValue(), Integer::sum);
                }
            }
        }

        if (state.getBoolean("Replant") && state.contains("Sapling")) {
            Item sapling = SimulationStep.item(state.getString("Sapling"));
            if (sapling != null) {
                int missing = trees - SimulationStep.takeFrom(drops, sapling, trees);
                if (missing > 0) step.take(lumberjack, sapling, missing);
            }
        }
        drops.remove(net.minecraft.world.item.Items.AIR);
        step.storeAll(lumberjack, drops);
    }

    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        LumberArea forest = (LumberArea) area;
        RandomSource random = level.getRandom();

        // the standing trees he felled: out of the world without drops, planted again
        int cut = pending.getInt("Cut");
        int felled = 0, planted = 0;
        if (cut > 0) {
            forest.scanForTrees();
            BlockState sapling = forest.getSaplingStack().getItem() instanceof BlockItem blockItem ? blockItem.getBlock().defaultBlockState() : null;
            for (Tree tree : new ArrayList<>(forest.stackOfTrees)) {
                if (felled >= cut) break;
                if (tree.isDynamicTree()) continue;
                removeTree(level, tree);
                forest.stackOfTrees.remove(tree);
                felled++;
                BlockPos base = tree.getPosition();
                if (forest.getReplant() && sapling != null && level.isEmptyBlock(base) && sapling.canSurvive(level, base)) {
                    level.setBlock(base, sapling, 3);
                    planted++;
                }
            }
        }

        // the saplings and the rooty soil of Dynamic Trees: the random ticks of the time away
        long grow = pending.getLong("Grow");
        double regrow = pending.getDouble("Regrow");
        double share = regrow > 0D ? Math.min(1D, pending.getInt("Regrown") / regrow) : 0D;
        int grownUp = 0, keptSapling = 0, dynamicTicks = 0;
        if (grow > 0L) {
            for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(forest.getArea())::iterator) {
                if (!level.isLoaded(pos)) continue;
                BlockState state = level.getBlockState(pos);
                boolean dynamicSoil = WorkersMain.isDynamicTreesInstalled && DynamicTrees.isDynamicTreesRootySoil(state.getBlock());
                boolean dynamicSapling = WorkersMain.isDynamicTreesInstalled && DynamicTrees.isDynamicTreesSapling(state.getBlock());
                if (!dynamicSoil && !dynamicSapling && !state.is(BlockTags.SAPLINGS)) continue;
                BlockPos at = pos.immutable();
                int ticks = Growth.randomTicks(level, grow, random);

                if (state.getBlock() instanceof SaplingBlock saplingBlock) {
                    switch (growSapling(level, at, state, saplingBlock, ticks, share, random)) {
                        case 1 -> grownUp++;
                        case 2 -> keptSapling++;
                    }
                    continue;
                }
                // Dynamic Trees and saplings of mods: their own block grows them
                Block block = state.getBlock();
                for (int i = 0; i < ticks; i++) {
                    state.randomTick(level, at, random);
                    if (dynamicSoil) dynamicTicks++;
                    state = level.getBlockState(at);
                    if (state.getBlock() != block) {
                        if (!dynamicSoil) grownUp++;
                        break;
                    }
                }
            }
        }
        SimulationLog.info("forest {}: felled {} of {} standing trees out of the world, planted {}, {} ticks of growth: {} saplings grew up, {} felled again as saplings (share {}), {} random ticks for Dynamic Trees",
                area.getUUID(), felled, cut, planted, grow, grownUp, keptSapling, String.format(java.util.Locale.ROOT, "%.2f", share), dynamicTicks);
        return true;
    }

    /**
     * A vanilla sapling over its random ticks: two stages with 1/7 each. When it would grow up the lumberjack had
     * felled it again with the share, it starts as a sapling again; else the tree grows (its own grower, events).
     * @return 1 grew up, 2 grew up and was felled again, 0 still growing
     */
    private static int growSapling(ServerLevel level, BlockPos pos, BlockState state, SaplingBlock sapling, int ticks, double share, RandomSource random) {
        int result = 0;
        for (int i = 0; i < ticks; i++) {
            if (level.getRawBrightness(pos.above(), 0) < 9 || random.nextInt(SAPLING_CHANCE) != 0) continue;
            if (state.getValue(SaplingBlock.STAGE) == 0) {
                state = state.setValue(SaplingBlock.STAGE, 1);
                level.setBlock(pos, state, 4);
                continue;
            }
            if (random.nextDouble() < share) {
                state = state.setValue(SaplingBlock.STAGE, 0);
                level.setBlock(pos, state, 4);
                result = 2;
                continue;
            }
            sapling.advanceTree(level, pos, state, random);
            return level.getBlockState(pos).getBlock() == sapling ? result : 1;
        }
        return result;
    }

    /**
     * Takes a felled tree out of the world without drops: its logs, and its leaves that no log holds anymore.
     * No shape updates, so the leaves around do not decay into drops.
     */
    private static void removeTree(ServerLevel level, Tree tree) {
        BlockState air = Blocks.AIR.defaultBlockState();
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos pos : tree.getStackToBreak()) {
            if (level.getBlockState(pos).is(BlockTags.LOGS)) level.setBlock(pos, air, 2 | 16);
        }
        for (BlockPos pos : tree.getStackToShear()) {
            minX = Math.min(minX, pos.getX()); minY = Math.min(minY, pos.getY()); minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX()); maxY = Math.max(maxY, pos.getY()); maxZ = Math.max(maxZ, pos.getZ());
        }
        if (minX == Integer.MAX_VALUE) return;

        // the logs that are left around the leaves (other trees, a house of logs)
        List<BlockPos> logs = new ArrayList<>();
        BlockPos from = new BlockPos(minX - LEAF_REACH, minY - LEAF_REACH, minZ - LEAF_REACH);
        BlockPos to = new BlockPos(maxX + LEAF_REACH, maxY + LEAF_REACH, maxZ + LEAF_REACH);
        for (BlockPos pos : BlockPos.betweenClosed(from, to)) {
            if (level.isLoaded(pos) && level.getBlockState(pos).is(BlockTags.LOGS)) logs.add(pos.immutable());
        }
        for (BlockPos pos : tree.getStackToShear()) {
            BlockState state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof LeavesBlock) || state.getValue(LeavesBlock.PERSISTENT)) continue;
            boolean held = false;
            for (BlockPos log : logs) {
                if (log.distManhattan(pos) <= LEAF_REACH) {
                    held = true;
                    break;
                }
            }
            if (!held) level.setBlock(pos, air, 2 | 16);
        }
    }
}
