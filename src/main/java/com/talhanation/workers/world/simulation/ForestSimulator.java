package com.talhanation.workers.world.simulation;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.compat.DynamicTrees;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.LumberArea;
import com.talhanation.workers.world.Tree;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SaplingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Forest, tree by tree and planting spot by planting spot. When the forest stops (its chunk stops ticking, or no
 * player near) it is read: every tree that stands (logs, leaves), every sapling in the area and the planting spots of
 * the lumber area (empty, a sapling and its stage, or a tree). He plants again only on his planting spots. While it is away the saplings get their random ticks (two stages with 1/7
 * each, in the light of the day like vanilla) and become trees. The lumberjack fells as many trees as his time
 * allows, standing ones first: logs, the leaves he picks up or shears, saplings to plant again. Without a lumberjack
 * the saplings only grow. When the forest ticks again the felled trees are taken out of the world (no drops), the
 * spots get their sapling and stage, and the saplings that became trees grow into real trees (their own grower).
 * <p>
 * Dynamic Trees grow by their own rules (shape, thickness): no number can say how a tree looks after a time. The
 * steps only count the random ticks and the work time of the lumberjack; when the forest ticks again that time is
 * played in the world, round by round, and the lumberjack fells the ready trees between the rounds by his own rule
 * (their wood goes into his storage then, a seed into their place).
 */
public class ForestSimulator implements AreaSimulator {
    /** Ticks for one tree beside chopping: walking, picking up. */
    private static final double TICKS_PER_TREE = 100D;
    private static final double TICKS_PER_LEAF = 4D;
    /** Ticks for planting a sapling on an empty spot. */
    private static final double TICKS_PER_PLANT = 20D;
    /** Share of the leaf drops the lumberjack picks up. */
    private static final double LEAF_PICKUP = 0.5D;
    private static final int DEFAULT_LOGS = 5;
    private static final int DEFAULT_LEAVES = 40;
    /** Leaves further from a log than this decay (vanilla distance 7). */
    private static final int LEAF_REACH = 6;
    /** Leaves of a tree: within this many blocks of its logs, like {@code LumberArea.scanTree}. */
    private static final int LEAF_SCAN = 4;
    private static final int MAX_LOGS = 512;
    /** Vanilla: leaves with this distance to the next log decay. */
    private static final int LEAF_DECAY = 7;
    private static final int MAX_LEAVES = 8192;
    /** Rounds between two looks of the lumberjack at the trees. */
    private static final int DYNAMIC_CHECK_ROUNDS = 3;
    /** {@code LumberArea}: growth is measured over half a day (12000 ticks), as random ticks at the normal speed 3. */
    private static final int DYNAMIC_GROWTH_ROUNDS = 9;
    /** {@code LumberArea}: smaller is never felled, this big when first seen is felled at once (radius² sum). */
    private static final int DYNAMIC_MIN_VOLUME = 64;
    private static final int DYNAMIC_FOUND_VOLUME = 256;
    /** Wood of one log in Dynamic Trees: a full block, radius 8, radius² = 64. */
    private static final int DYNAMIC_LOG_VOLUME = 64;
    /** Vanilla: a sapling grows one stage with 1 / 7 per random tick, at light 9 or more. */
    private static final int SAPLING_CHANCE = 7;
    /** Stage of a spot: nothing on it, 0 and 1 a sapling, a tree. */
    private static final int EMPTY = -1;
    private static final int TREE = 2;
    /** Share of a day a spot with this sky light has light 9 or more (vanilla night, no weather). */
    private static final double[] DAY_SHARE = daylightShares();

    @Override
    public String id() {
        return "forest";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof LumberArea;
    }

    /**
     * Dynamic Trees: the time away is played in the world as soon as the forest is loaded, also while no player is
     * near yet (he sees less of it).
     */
    @Override
    public boolean applyEarly(CompoundTag pending) {
        return pending.getBoolean("Dynamic");
    }

    /** Saplings grow without a lumberjack too, only felling and planting need him. */
    @Override
    public boolean worksWithoutWorkers() {
        return true;
    }

    /** The forest and the leaves around its trees are loaded: only then it is read or changed. */
    @Override
    public boolean ready(AbstractWorkAreaEntity area) {
        AABB box = area.getArea().inflate(LEAF_REACH + LEAF_SCAN, 0D, LEAF_REACH + LEAF_SCAN);
        return area.level().hasChunksAt(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ));
    }

    // ------------------------------------------------------------------ snapshot

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        LumberArea forest = (LumberArea) area;
        Item sapling = forest.getSaplingStack().getItem();
        boolean dynamic = WorkersMain.isDynamicTreesInstalled && DynamicTrees.isDynamicTreesSeed(new ItemStack(sapling));
        if (!dynamic && WorkersMain.isDynamicTreesInstalled) {
            for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(forest.getArea())::iterator) {
                if (DynamicTrees.isDynamicTreesBranch(level.getBlockState(pos).getBlock())) {
                    dynamic = true;
                    break;
                }
            }
        }
        CompoundTag tag = dynamic ? snapshotDynamic(forest, level, sapling) : snapshotTrees(forest, level, sapling);
        if (tag == null) return null;
        tag.putBoolean("Dynamic", dynamic);
        if (!(sapling instanceof net.minecraft.world.item.AirItem)) tag.putString("Sapling", SimulationStep.id(sapling));
        tag.putBoolean("Replant", forest.getReplant());
        tag.putBoolean("Shear", forest.getShearLeaves());
        tag.putBoolean("Strip", forest.getStripLogs());
        return tag;
    }

    /** Vanilla trees and the planting spots. */
    @Nullable
    private static CompoundTag snapshotTrees(LumberArea forest, ServerLevel level, Item sapling) {
        List<BlockState> palette = new ArrayList<>();
        ListTag trees = new ListTag();
        Map<Long, Integer> treeAtBase = new HashMap<>();
        Set<BlockPos> seen = new HashSet<>();
        int logSum = 0, leafSum = 0;
        Map<Integer, Integer> logKinds = new HashMap<>();
        Map<Integer, Integer> leafKinds = new HashMap<>();
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(forest.getArea())::iterator) {
            if (seen.contains(pos) || !level.getBlockState(pos).is(BlockTags.LOGS)) continue;
            Set<BlockPos> logs = logsOf(level, pos.immutable(), seen);
            Map<BlockPos, BlockState> leaves = leavesOf(level, logs);
            // no natural leaves: a building of logs, not a tree
            if (leaves.isEmpty()) continue;
            BlockPos base = lowest(logs);
            int log = index(palette, level.getBlockState(base));
            int leaf = index(palette, mostCommon(leaves.values()));

            CompoundTag tree = new CompoundTag();
            tree.putLong("Base", base.asLong());
            tree.putInt("Logs", logs.size());
            tree.putInt("Leaves", leaves.size());
            tree.putInt("Log", log);
            tree.putInt("Leaf", leaf);
            treeAtBase.put(base.asLong(), trees.size());
            trees.add(tree);
            logSum += logs.size();
            leafSum += leaves.size();
            logKinds.merge(log, 1, Integer::sum);
            leafKinds.merge(leaf, 1, Integer::sum);
        }

        // the sapling the lumberjack plants, and what its trees are like
        BlockState plant = sapling instanceof BlockItem blockItem && isSapling(blockItem.getBlock().defaultBlockState()) ? blockItem.getBlock().defaultBlockState() : null;
        BlockState plantLog = blockFromSapling(sapling, "_log");
        BlockState plantLeaf = blockFromSapling(sapling, "_leaves");
        int virtualLog = plantLog != null ? index(palette, plantLog) : mostCommonKey(logKinds);
        int virtualLeaf = plantLeaf != null ? index(palette, plantLeaf) : mostCommonKey(leafKinds);

        ListTag spots = new ListTag();
        AABB box = forest.getArea();
        int minY = (int) box.minY, maxY = (int) box.maxY;
        for (BlockPos column : plantSpots(forest)) {
            for (int y = minY; y <= maxY; y++) {
                BlockPos pos = new BlockPos(column.getX(), y, column.getZ());
                if (!level.getBlockState(pos.below()).is(BlockTags.DIRT)) continue;
                BlockState state = level.getBlockState(pos);
                CompoundTag spot = new CompoundTag();
                spot.putLong("Pos", pos.asLong());
                spot.putBoolean("Plant", true);
                spot.putInt("Tree", -1);
                spot.putInt("Sapling", plant != null ? index(palette, plant) : -1);
                spot.putDouble("Light", lightShare(level, pos.above()));
                if (state.is(BlockTags.LOGS)) {
                    Integer tree = treeAtBase.get(pos.asLong());
                    if (tree == null) break;
                    spot.putInt("Stage", TREE);
                    spot.putInt("Tree", tree);
                }
                else if (isSapling(state)) {
                    spot.putInt("Stage", state.hasProperty(SaplingBlock.STAGE) ? state.getValue(SaplingBlock.STAGE) : 0);
                    spot.putInt("Sapling", index(palette, state.getBlock().defaultBlockState()));
                }
                // empty, or only grass and the like that he clears
                else if (LumberArea.isFree(level, pos) && hasSpace(level, pos)) spot.putInt("Stage", EMPTY);
                else continue;
                spots.add(spot);
                break;
            }
        }
        // every other sapling in the area grows too (planted by a player, dropped and grown); he fells its tree
        // but plants only on his spots again
        Set<Long> known = new HashSet<>();
        for (int s = 0; s < spots.size(); s++) known.add(spots.getCompound(s).getLong("Pos"));
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(box)::iterator) {
            BlockState state = level.getBlockState(pos);
            if (!isSapling(state) || !known.add(pos.asLong())) continue;
            CompoundTag spot = new CompoundTag();
            spot.putLong("Pos", pos.asLong());
            spot.putBoolean("Plant", false);
            spot.putInt("Tree", -1);
            spot.putInt("Stage", state.hasProperty(SaplingBlock.STAGE) ? state.getValue(SaplingBlock.STAGE) : 0);
            spot.putInt("Sapling", index(palette, state.getBlock().defaultBlockState()));
            spot.putDouble("Light", lightShare(level, pos.above()));
            spots.add(spot);
        }
        if (trees.isEmpty() && spots.isEmpty()) return null;

        ListTag paletteTag = new ListTag();
        for (BlockState state : palette) paletteTag.add(NbtUtils.writeBlockState(state));
        CompoundTag tag = new CompoundTag();
        tag.put("Palette", paletteTag);
        tag.put("Trees", trees);
        tag.put("Spots", spots);
        // a tree that grows from a sapling: like the trees that stand, else like a small oak
        tag.putInt("GrownLogs", trees.isEmpty() ? DEFAULT_LOGS : Math.max(1, logSum / trees.size()));
        tag.putInt("GrownLeaves", trees.isEmpty() ? DEFAULT_LEAVES : leafSum / trees.size());
        tag.putInt("GrownLog", virtualLog);
        tag.putInt("GrownLeaf", virtualLeaf);
        return tag;
    }

    /** The places the lumberjack plants on, like {@code LumberArea.scanPlantArea}: the middle, 4 sides and 4 corners. */
    private static List<BlockPos> plantSpots(LumberArea forest) {
        AABB box = forest.getArea();
        BlockPos center = new BlockPos((int) box.getCenter().x(), forest.getOnPos().getY(), (int) box.getCenter().z());
        List<BlockPos> list = new ArrayList<>();
        for (Direction dir : Direction.Plane.HORIZONTAL) list.add(center.relative(dir, 5));
        list.add(center);
        list.add(center.offset(-5, 0, -5));
        list.add(center.offset(-5, 0, 5));
        list.add(center.offset(5, 0, -5));
        list.add(center.offset(5, 0, 5));
        return list;
    }

    private static boolean hasSpace(ServerLevel level, BlockPos pos) {
        for (int i = 1; i <= 4; i++) if (!LumberArea.isFree(level, pos.above(i))) return false;
        return true;
    }

    private static boolean isSapling(BlockState state) {
        return state.getBlock() instanceof SaplingBlock || state.is(BlockTags.SAPLINGS);
    }

    /** The logs of the tree, all logs connected to the start (6 sides). */
    private static Set<BlockPos> logsOf(ServerLevel level, BlockPos start, Set<BlockPos> seen) {
        Set<BlockPos> logs = new HashSet<>();
        ArrayDeque<BlockPos> open = new ArrayDeque<>();
        open.add(start);
        while (!open.isEmpty() && logs.size() < MAX_LOGS) {
            BlockPos pos = open.poll();
            if (!seen.add(pos) || !level.isLoaded(pos) || !level.getBlockState(pos).is(BlockTags.LOGS)) continue;
            logs.add(pos);
            for (Direction dir : Direction.values()) open.add(pos.relative(dir));
        }
        return logs;
    }

    /** The natural leaves around the logs, like {@code LumberArea.scanTree}. */
    private static Map<BlockPos, BlockState> leavesOf(ServerLevel level, Set<BlockPos> logs) {
        Map<BlockPos, BlockState> leaves = new HashMap<>();
        for (BlockPos log : logs) {
            for (BlockPos pos : BlockPos.betweenClosed(log.offset(-LEAF_SCAN, -LEAF_SCAN, -LEAF_SCAN), log.offset(LEAF_SCAN - 1, LEAF_SCAN - 1, LEAF_SCAN - 1))) {
                if (leaves.containsKey(pos) || !level.isLoaded(pos)) continue;
                BlockState state = level.getBlockState(pos);
                if (!state.is(BlockTags.LEAVES)) continue;
                if (state.hasProperty(LeavesBlock.PERSISTENT) && state.getValue(LeavesBlock.PERSISTENT)) continue;
                leaves.put(pos.immutable(), state);
            }
        }
        return leaves;
    }

    private static BlockPos lowest(Set<BlockPos> logs) {
        return logs.stream().min(Comparator.comparingInt(BlockPos::getY)).orElseThrow();
    }

    private static int index(List<BlockState> palette, BlockState state) {
        int index = palette.indexOf(state);
        if (index >= 0) return index;
        palette.add(state);
        return palette.size() - 1;
    }

    private static BlockState mostCommon(Collection<BlockState> states) {
        Map<BlockState, Integer> counts = new HashMap<>();
        for (BlockState state : states) counts.merge(state, 1, Integer::sum);
        return counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElseThrow();
    }

    private static int mostCommonKey(Map<Integer, Integer> counts) {
        return counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(-1);
    }

    /** oak_sapling -> oak_log / oak_leaves of the same mod. */
    @Nullable
    private static BlockState blockFromSapling(Item sapling, String suffix) {
        net.minecraft.resources.ResourceLocation id = BuiltInRegistries.ITEM.getKey(sapling);
        if (!id.getPath().endsWith("_sapling")) return null;
        net.minecraft.resources.ResourceLocation blockId = new net.minecraft.resources.ResourceLocation(id.getNamespace(), id.getPath().replace("_sapling", suffix));
        Block block = BuiltInRegistries.BLOCK.get(blockId);
        return block == Blocks.AIR ? null : block.defaultBlockState();
    }

    /**
     * Share of the time a sapling at this light can grow: vanilla asks for light 9 or more with the darkness of
     * the night, a torch (block light 9) lets it grow all the time.
     */
    private static double lightShare(ServerLevel level, BlockPos pos) {
        if (level.getBrightness(LightLayer.BLOCK, pos) >= 9) return 1D;
        return DAY_SHARE[Mth.clamp(level.getBrightness(LightLayer.SKY, pos), 0, 15)];
    }

    /** For every sky light the share of a day in which sky light minus the darkness of the time is 9 or more. */
    private static double[] daylightShares() {
        double[] shares = new double[16];
        int samples = 0;
        int[] counts = new int[16];
        for (long time = 0; time < 24000L; time += 20L) {
            // DimensionType.timeOfDay and Level.updateSkyBrightness, without rain and thunder
            double day = Mth.frac(time / 24000.0D - 0.25D);
            double angle = (day * 2.0D + (0.5D - Math.cos(day * Math.PI) / 2.0D)) / 3.0D;
            double brightness = 0.5D + 2.0D * Mth.clamp(Math.cos(angle * Math.PI * 2D), -0.25D, 0.25D);
            int darken = (int) ((1.0D - brightness) * 11.0D);
            for (int sky = 0; sky < 16; sky++) if (sky - darken >= 9) counts[sky]++;
            samples++;
        }
        for (int sky = 0; sky < 16; sky++) shares[sky] = (double) counts[sky] / samples;
        return shares;
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        if (step.area.state.getBoolean("Dynamic")) stepDynamic(step);
        else stepTrees(step);
    }

    private static List<BlockState> readPalette(CompoundTag state) {
        List<BlockState> palette = new ArrayList<>();
        for (Tag t : state.getList("Palette", Tag.TAG_COMPOUND)) palette.add(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), (CompoundTag) t));
        return palette;
    }

    @Nullable
    private static BlockState at(List<BlockState> palette, int index) {
        return index >= 0 && index < palette.size() ? palette.get(index) : null;
    }

    /** What one lumberjack felled in a step: logs and leaves per block of the palette, the spots he plants. */
    private static final class Haul {
        final Map<Integer, Integer> logs = new HashMap<>();
        final Map<Integer, Integer> leaves = new HashMap<>();
        final List<CompoundTag> needSapling = new ArrayList<>();
    }

    private static boolean hasShears(SimulationStep step, WorkerEntry lumberjack) {
        return step.tool(lumberjack, stack -> stack.getItem() instanceof ShearsItem) != null;
    }

    private static void stepTrees(SimulationStep step) {
        List<WorkerEntry> lumberjacks = step.workers("lumberjack");
        CompoundTag state = step.area.state;
        List<BlockState> palette = readPalette(state);
        ListTag trees = state.getList("Trees", Tag.TAG_COMPOUND);
        ListTag spots = state.getList("Spots", Tag.TAG_COMPOUND);
        boolean replant = state.getBoolean("Replant");
        boolean shear = state.getBoolean("Shear");
        RandomSource random = step.random;
        double randomTicks = step.randomTicksPerBlock();

        // the lumberjacks one after the other, each with his time, his tools, his saplings and his storage
        SimulationStep.Crew crew = step.crew(lumberjacks, 1D);
        Map<WorkerEntry, Haul> hauls = new LinkedHashMap<>();
        int felledStanding = 0, felledGrown = 0, grewUp = 0, planted = 0, stages = 0;

        // the standing trees first: they were there when he left
        for (int i = 0; i < trees.size() && !crew.isEmpty(); i++) {
            CompoundTag tree = trees.getCompound(i);
            if (tree.getBoolean("Felled")) continue;
            WorkerEntry next = crew.peek();
            if (next == null) break;
            double cost = treeTicks(step.tool(next, stack -> stack.getItem() instanceof AxeItem), at(palette, tree.getInt("Log")), tree.getInt("Logs"), tree.getInt("Leaves"), shear && hasShears(step, next));
            WorkerEntry lumberjack = crew.take(cost);
            if (lumberjack == null) break;
            tree.putBoolean("Felled", true);
            Haul haul = hauls.computeIfAbsent(lumberjack, l -> new Haul());
            haul.logs.merge(tree.getInt("Log"), tree.getInt("Logs"), Integer::sum);
            haul.leaves.merge(tree.getInt("Leaf"), tree.getInt("Leaves"), Integer::sum);
            felledStanding++;
            // a tree on a planting spot: the spot is free for a new sapling
            for (int s = 0; s < spots.size(); s++) {
                CompoundTag spot = spots.getCompound(s);
                if (spot.getInt("Tree") != i) continue;
                spot.putInt("Tree", -1);
                spot.putBoolean("Picked", true);
                spot.putInt("Stage", EMPTY);
            }
        }

        int grownLogs = state.getInt("GrownLogs"), grownLeaves = state.getInt("GrownLeaves");
        BlockState grownLog = at(palette, state.getInt("GrownLog"));
        for (int s = 0; s < spots.size(); s++) {
            CompoundTag spot = spots.getCompound(s);
            int stage = spot.getInt("Stage");
            // a standing tree he had no time for
            if (stage == TREE && spot.getInt("Tree") >= 0) continue;
            if (stage == EMPTY) {
                // he plants only on his planting spots
                if (!spot.getBoolean("Plant") || !replant || at(palette, spot.getInt("Sapling")) == null) continue;
                WorkerEntry lumberjack = crew.take(TICKS_PER_PLANT);
                if (lumberjack == null) continue;
                stage = 0;
                spot.putBoolean("Picked", true);
                hauls.computeIfAbsent(lumberjack, l -> new Haul()).needSapling.add(spot);
                planted++;
            }
            double chance = spot.getDouble("Light") / SAPLING_CHANCE;
            int ticks = Growth.randomTicks(randomTicks, random);
            for (int t = 0; ; t++) {
                if (stage == TREE) {
                    // grown from a sapling: he fells it if he has the time, else it stands
                    WorkerEntry next = crew.peek();
                    if (next == null) break;
                    WorkerEntry lumberjack = crew.take(treeTicks(step.tool(next, stack -> stack.getItem() instanceof AxeItem), grownLog, grownLogs, grownLeaves, shear && hasShears(step, next)));
                    if (lumberjack == null) break;
                    Haul haul = hauls.computeIfAbsent(lumberjack, l -> new Haul());
                    if (grownLog != null) haul.logs.merge(state.getInt("GrownLog"), grownLogs, Integer::sum);
                    haul.leaves.merge(state.getInt("GrownLeaf"), grownLeaves, Integer::sum);
                    felledGrown++;
                    spot.putBoolean("Picked", true);
                    if (replant && spot.getBoolean("Plant")) {
                        stage = 0;
                        haul.needSapling.add(spot);
                    }
                    else {
                        stage = EMPTY;
                        break;
                    }
                }
                if (t >= ticks) break;
                if (random.nextDouble() >= chance) continue;
                stage++;
                stages++;
                spot.putBoolean("Picked", true);
                if (stage == TREE) grewUp++;
            }
            spot.putInt("Stage", stage);
        }

        // per lumberjack: the wood and the leaves (logs with his axe, one use each; leaves sheared or picked up),
        // his saplings for the spots from the leaves first, then from him and his storage, the rest into his storage
        BlockPos pos = step.area.pos;
        Item sapling = state.contains("Sapling") ? SimulationStep.item(state.getString("Sapling")) : null;
        int logCount = 0, noSapling = 0;
        for (Map.Entry<WorkerEntry, Haul> entry : hauls.entrySet()) {
            WorkerEntry lumberjack = entry.getKey();
            Haul haul = entry.getValue();
            Map<Item, Integer> drops = new HashMap<>();
            int logs = haul.logs.values().stream().mapToInt(Integer::intValue).sum();
            logCount += logs;
            if (logs > 0 && step.tool(lumberjack, stack -> stack.getItem() instanceof AxeItem) != null) {
                step.useTool(lumberjack, stack -> stack.getItem() instanceof AxeItem, logs);
            }
            for (Map.Entry<Integer, Integer> log : haul.logs.entrySet()) {
                BlockState block = at(palette, log.getKey());
                if (block == null) continue;
                BlockState dropped = block;
                if (state.getBoolean("Strip")) {
                    Block stripped = LumberArea.getStrippedBlock(block);
                    if (stripped != null) dropped = stripped.defaultBlockState();
                }
                BlockState logDrop = dropped;
                step.roll(log.getValue(), () -> Block.getDrops(logDrop, step.level, pos, null)).forEach((item, amount) -> drops.merge(item, amount, Integer::sum));
            }
            boolean shears = shear && hasShears(step, lumberjack);
            for (Map.Entry<Integer, Integer> leafEntry : haul.leaves.entrySet()) {
                BlockState leaf = at(palette, leafEntry.getKey());
                if (leaf == null) continue;
                int count = leafEntry.getValue();
                if (shears) {
                    int sheared = step.useTool(lumberjack, stack -> stack.getItem() instanceof ShearsItem, count);
                    drops.merge(leaf.getBlock().asItem(), sheared, Integer::sum);
                    count -= sheared;
                }
                int picked = step.round(count * LEAF_PICKUP);
                step.roll(picked, () -> Block.getDrops(leaf, step.level, pos, null)).forEach((item, amount) -> drops.merge(item, amount, Integer::sum));
            }
            List<CompoundTag> needSapling = haul.needSapling;
            if (!needSapling.isEmpty()) {
                int got = 0;
                if (sapling != null) {
                    got = SimulationStep.takeFrom(drops, sapling, needSapling.size());
                    if (got < needSapling.size()) got += step.take(lumberjack, sapling, needSapling.size() - got);
                }
                // without one the spot stays empty
                for (int k = needSapling.size() - 1; k >= got; k--) {
                    needSapling.get(k).putInt("Stage", EMPTY);
                    noSapling++;
                }
            }
            // of what is left, the share of the offline efficiency reaches his storage
            drops.remove(Items.AIR);
            Map<Item, Integer> stored = new HashMap<>();
            for (Map.Entry<Item, Integer> drop : drops.entrySet()) {
                int amount = step.round(drop.getValue() * step.efficiency);
                if (amount > 0) stored.put(drop.getKey(), amount);
            }
            if (!stored.isEmpty()) step.storeAll(lumberjack, stored);
        }
        // the time they did not need goes to their other forests
        crew.giveBack();

        CompoundTag pending = step.area.pending;
        // the forest as it is now, put into the world when it ticks again
        if (felledStanding > 0 || felledGrown > 0 || stages > 0 || planted > 0) pending.put("Forest", state.copy());
        SimulationLog.track(step, lumberjacks, randomTicks);
        pending.putInt("FelledStanding", pending.getInt("FelledStanding") + felledStanding);
        pending.putInt("FelledGrown", pending.getInt("FelledGrown") + felledGrown);
        pending.putInt("GrewUp", pending.getInt("GrewUp") + grewUp);
        pending.putInt("Planted", pending.getInt("Planted") + planted);
        pending.putInt("NoSapling", pending.getInt("NoSapling") + noSapling);

        step.note("trees", trees.size());
        step.note("spots", spots.size());
        step.note("randomTicks", String.format(Locale.ROOT, "%.1f", randomTicks));
        step.note("felledStanding", felledStanding);
        step.note("grewUp", grewUp);
        step.note("felledGrown", felledGrown);
        step.note("planted", planted);
        step.note("noSapling", noSapling);
        step.note("logs", logCount);
    }

    /** Ticks of the lumberjack for one tree: walking, chopping its logs (and shearing its leaves). */
    private static double treeTicks(@Nullable ItemStack axe, @Nullable BlockState log, int logs, int leaves, boolean shear) {
        double ticks = TICKS_PER_TREE + (log != null ? logs * MineSimulator.breakTicks(axe, log) : 0D);
        if (shear) ticks += leaves * TICKS_PER_LEAF;
        return ticks;
    }

    // ------------------------------------------------------------------ apply

    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        LumberArea forest = (LumberArea) area;
        if (pending.contains("Dynamic")) return applyDynamic(forest, pending, level);

        int removed = 0, leavesGone = 0, saplings = 0, cleared = 0, grown = 0, notGrown = 0;
        if (pending.contains("Forest")) {
            CompoundTag state = pending.getCompound("Forest");
            List<BlockState> palette = readPalette(state);
            ListTag trees = state.getList("Trees", Tag.TAG_COMPOUND);
            ListTag spots = state.getList("Spots", Tag.TAG_COMPOUND);
            RandomSource random = level.getRandom();

            // the felled standing trees: out of the world without drops
            for (int i = 0; i < trees.size(); i++) {
                CompoundTag tree = trees.getCompound(i);
                if (!tree.getBoolean("Felled")) continue;
                BlockPos base = BlockPos.of(tree.getLong("Base"));
                if (!level.getBlockState(base).is(BlockTags.LOGS)) continue;
                leavesGone += removeTree(level, logsOf(level, base, new HashSet<>()));
                removed++;
            }

            // the spots: their sapling and stage, the trees that grew from saplings
            for (int s = 0; s < spots.size(); s++) {
                CompoundTag spot = spots.getCompound(s);
                BlockPos pos = BlockPos.of(spot.getLong("Pos"));
                int stage = spot.getInt("Stage");
                boolean picked = spot.getBoolean("Picked");
                BlockState world = level.getBlockState(pos);
                BlockState sapling = at(palette, spot.getInt("Sapling"));

                if (stage == EMPTY) {
                    if (picked && isSapling(world)) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                        cleared++;
                    }
                    continue;
                }
                // a standing tree he did not fell
                if (stage == TREE && spot.getInt("Tree") >= 0) continue;
                if (sapling == null) continue;

                if (world.isAir() || LumberArea.isClearable(world, level, pos)) {
                    // grass and the like: cleared like he does it (its drops are not counted offline)
                    if (!LumberArea.clearForSapling(level, pos, false) || !sapling.canSurvive(level, pos)) continue;
                    world = sapling;
                    level.setBlock(pos, world, Block.UPDATE_ALL);
                    saplings++;
                }
                if (!isSapling(world)) continue;

                if (stage == TREE) {
                    // grew up in the simulation: the real tree grows now
                    if (growTree(level, pos, world, random)) grown++;
                    else notGrown++;
                }
                else if (world.hasProperty(SaplingBlock.STAGE)) {
                    int now = world.getValue(SaplingBlock.STAGE);
                    int target = picked ? stage : Math.max(stage, now);
                    if (target != now) level.setBlock(pos, world.setValue(SaplingBlock.STAGE, Mth.clamp(target, 0, 1)), 4);
                }
            }
            // the lumberjack scans again, his list has trees that are gone
            forest.stackOfTrees.clear();
        }
        SimulationLog.info("forest {}: {} ticks, felled {} standing and {} grown trees | world: {} trees taken out with {} leaves, {} saplings planted, {} spots cleared, {} trees grew ({} had no room)",
                area.getUUID(), pending.getLong("Time"), pending.getInt("FelledStanding"), pending.getInt("FelledGrown"),
                removed, leavesGone, saplings, cleared, grown, notGrown);
        SimulationLog.report(area, pending, level, "forest",
                String.format(Locale.ROOT, "felled %d standing and %d grown trees, %d saplings grew up", pending.getInt("FelledStanding"), pending.getInt("FelledGrown"), pending.getInt("GrewUp")),
                String.format(Locale.ROOT, "planted %d, no sapling %d | world: %d trees grew, %d had no room", pending.getInt("Planted"), pending.getInt("NoSapling"), grown, notGrown));
        return true;
    }

    /** Lets the sapling grow into its tree (its own grower, events and room checks). @return true if it is a tree now */
    private static boolean growTree(ServerLevel level, BlockPos pos, BlockState state, RandomSource random) {
        Block block = state.getBlock();
        if (block instanceof SaplingBlock sapling) {
            // a few tries like random ticks: a grower can fail by chance (e.g. a big variant without room)
            for (int i = 0; i < 4 && level.getBlockState(pos).is(block); i++) {
                sapling.advanceTree(level, pos, level.getBlockState(pos).setValue(SaplingBlock.STAGE, 1), random);
            }
            return !level.getBlockState(pos).is(block);
        }
        // a sapling of a mod: its own random tick grows it
        for (int i = 0; i < 64 && level.getBlockState(pos).is(block); i++) level.getBlockState(pos).randomTick(level, pos, random);
        return !level.getBlockState(pos).is(block);
    }

    // ------------------------------------------------------------------ Dynamic Trees

    /**
     * Dynamic Trees: nothing to read beside the wood they drop. Their shape and growth are Dynamic Trees' own, so
     * the time away is played in the world when the forest ticks again (see {@link #applyDynamic}).
     */
    @Nullable
    private static CompoundTag snapshotDynamic(LumberArea forest, ServerLevel level, Item sapling) {
        Map<BlockState, Integer> branchStates = new HashMap<>();
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(forest.getArea())::iterator) {
            BlockState state = level.getBlockState(pos);
            if (DynamicTrees.isDynamicTreesBranch(state.getBlock())) branchStates.merge(state, 1, Integer::sum);
        }
        BlockState branch = branchStates.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        BlockState log = dynamicLog(branch, sapling);
        CompoundTag tag = new CompoundTag();
        if (log != null) tag.put("Log", NbtUtils.writeBlockState(log));
        return tag;
    }

    /**
     * Dynamic Trees: a step only counts the time. The random ticks of the trees and the work time of the
     * lumberjacks add up, at load they are played in the world.
     */
    private static void stepDynamic(SimulationStep step) {
        List<WorkerEntry> lumberjacks = step.workers("lumberjack");
        CompoundTag pending = step.area.pending;
        double randomTicks = step.randomTicksPerBlock();
        double work = 0D;
        for (WorkerEntry worker : lumberjacks) work += step.workTicks(worker);
        pending.putBoolean("Dynamic", true);
        pending.putDouble("WorkTicks", pending.getDouble("WorkTicks") + work);
        SimulationLog.track(step, lumberjacks, randomTicks);
        step.note("dynamic", true);
        step.note("randomTicks", String.format(Locale.ROOT, "%.1f", randomTicks));
        step.note("lumberjackTicks", String.format(Locale.ROOT, "%.0f", work));
    }

    /**
     * Dynamic Trees: the time away is played in the world, in rounds. Each round every rooty soil and sapling of
     * the forest gets one random tick (Dynamic Trees grows them, its own rules), as many rounds as the trees got
     * random ticks while away. Between the rounds the lumberjack fells the trees that are ready by his own rule
     * (like {@code LumberArea.readyToFell}, the time in random ticks), as far as his work time of the time away
     * goes: the tree goes out of the world without drops, its wood into his storage, a seed in its place.
     * As much per call as {@link WorkersSimulation#applyBudgetNanos} allows, the rest on the next ticks. This
     * already runs while the player is still on his way (see {@link #applyEarly}), so most of it is done before he
     * is near.
     * @return false while rounds are left
     */
    private static boolean applyDynamic(LumberArea forest, CompoundTag pending, ServerLevel level) {
        int total = Math.min(Growth.MAX_CATCH_UP_TICKS, (int) Math.round(pending.getDouble("RandomTicks")));
        int done = pending.getInt("Rounds");
        if (WorkersMain.isDynamicTreesInstalled && done < total) {
            RandomSource random = level.getRandom();
            List<UUID> ids = new ArrayList<>();
            for (Tag tag : pending.getList("Workers", Tag.TAG_INT_ARRAY)) ids.add(NbtUtils.loadUUID(tag));
            SimulationStep booking = WorkersSimulation.bookingStep(level, forest.getUUID(), ids);
            // the wood the trees drop, read when the forest stopped
            CompoundTag state = booking.area.state;
            BlockState log = state.contains("Log") ? NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), state.getCompound("Log")) : null;
            List<WorkerEntry> lumberjacks = booking.workers("lumberjack");
            WorkerEntry lumberjack = lumberjacks.isEmpty() ? null : lumberjacks.get(0);
            Item seed = forest.getSaplingStack().getItem();
            boolean replant = forest.getReplant() && DynamicTrees.isDynamicTreesSeed(new ItemStack(seed));
            CompoundTag growth = pending.getCompound("Growth");

            // what grows: the rooty soil of the trees and the saplings (searched once, then kept between the calls)
            List<BlockPos> growing = new ArrayList<>();
            if (pending.contains("Growing")) {
                for (long pos : pending.getLongArray("Growing")) growing.add(BlockPos.of(pos));
            }
            else {
                for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(forest.getArea())::iterator) {
                    Block block = level.getBlockState(pos).getBlock();
                    if (DynamicTrees.isDynamicTreesRootySoil(block) || DynamicTrees.isDynamicTreesSapling(block)) growing.add(pos.immutable());
                }
            }
            // the empty planting spots get a seed first (only once, at the start)
            if (done == 0 && replant && lumberjack != null) {
                for (BlockPos column : plantSpots(forest)) {
                    if (pending.getDouble("WorkTicks") < TICKS_PER_PLANT || booking.available(lumberjack, seed) <= 0) break;
                    BlockPos spot = emptySpot(level, forest, column);
                    if (spot == null || booking.take(lumberjack, seed, 1) <= 0) continue;
                    if (DynamicTrees.plantSeed(level, spot, new ItemStack(seed))) {
                        pending.putDouble("WorkTicks", pending.getDouble("WorkTicks") - TICKS_PER_PLANT);
                        pending.putInt("Planted", pending.getInt("Planted") + 1);
                        growing.add(spot);
                    }
                    else booking.store(lumberjack, new ItemStack(seed));
                }
            }

            // as many rounds as the time of this call allows (at least one), the rest on the next tick
            long deadline = System.nanoTime() + WorkersSimulation.applyBudgetNanos();
            while (done < total) {
                for (BlockPos pos : new ArrayList<>(growing)) {
                    BlockState block = level.getBlockState(pos);
                    boolean sapling = DynamicTrees.isDynamicTreesSapling(block.getBlock());
                    if (!sapling && !DynamicTrees.isDynamicTreesRootySoil(block.getBlock())) continue;
                    block.randomTick(level, pos, random);
                    // a sapling became a tree: from now on its rooty soil grows it
                    if (sapling && level.getBlockState(pos).getBlock() != block.getBlock()) {
                        pending.putInt("GrewUp", pending.getInt("GrewUp") + 1);
                        BlockPos below = pos.below();
                        if (DynamicTrees.isDynamicTreesRootySoil(level.getBlockState(below).getBlock()) && !growing.contains(below)) growing.add(below);
                    }
                }
                done++;
                if (lumberjack != null && log != null && (done % DYNAMIC_CHECK_ROUNDS == 0 || done == total)) {
                    fellReadyDynamic(forest, level, booking, lumberjack, log, seed, replant, growing, growth, done, pending);
                }
                if (System.nanoTime() > deadline) break;
            }
            growing.removeIf(pos -> {
                Block block = level.getBlockState(pos).getBlock();
                return !DynamicTrees.isDynamicTreesRootySoil(block) && !DynamicTrees.isDynamicTreesSapling(block);
            });
            pending.putLongArray("Growing", growing.stream().mapToLong(BlockPos::asLong).toArray());
            pending.put("Growth", growth);
            pending.putInt("Rounds", done);
            // what the storage got in this call, for the report
            CompoundTag stored = pending.getCompound("Stored");
            booking.logStored.forEach((item, amount) -> stored.putInt(SimulationStep.id(item), stored.getInt(SimulationStep.id(item)) + amount));
            pending.put("Stored", stored);
            CompoundTag lost = pending.getCompound("NoRoom");
            booking.logLost.forEach((item, amount) -> lost.putInt(SimulationStep.id(item), lost.getInt(SimulationStep.id(item)) + amount));
            pending.put("NoRoom", lost);
            booking.data.setDirty();
            if (done < total) {
                SimulationLog.info("forest {}: Dynamic Trees, round {} of {}, more next time", forest.getUUID(), done, total);
                return false;
            }
        }
        // the lumberjack scans again, his list has trees that are gone
        forest.stackOfTrees.clear();
        SimulationLog.info("forest {}: Dynamic Trees, {} rounds of growth, felled {} trees, {} saplings grew up, planted {}",
                forest.getUUID(), done, pending.getInt("Felled"), pending.getInt("GrewUp"), pending.getInt("Planted"));
        SimulationLog.report(forest, pending, level, "forest (Dynamic Trees)",
                String.format(Locale.ROOT, "%d rounds of growth (random ticks per tree), %d saplings grew up", done, pending.getInt("GrewUp")),
                String.format(Locale.ROOT, "felled %d trees, planted %d, no seed %d", pending.getInt("Felled"), pending.getInt("Planted"), pending.getInt("NoSeed")));
        return true;
    }

    /** A planting spot of the column without anything on it, null if there is none. */
    @Nullable
    private static BlockPos emptySpot(ServerLevel level, LumberArea forest, BlockPos column) {
        AABB box = forest.getArea();
        for (int y = (int) box.minY; y <= (int) box.maxY; y++) {
            BlockPos pos = new BlockPos(column.getX(), y, column.getZ());
            if (!level.getBlockState(pos.below()).is(BlockTags.DIRT)) continue;
            if (LumberArea.isFree(level, pos) && hasSpace(level, pos)) return LumberArea.clearForSapling(level, pos, false) ? pos : null;
            if (!level.getBlockState(pos).isAir()) return null;
        }
        return null;
    }

    /** The lumberjack fells the trees that are ready, as far as his work time goes. */
    private static void fellReadyDynamic(LumberArea forest, ServerLevel level, SimulationStep booking, WorkerEntry lumberjack, BlockState log,
                                         Item seed, boolean replant, List<BlockPos> growing, CompoundTag growth, int round, CompoundTag pending) {
        for (BlockPos rooty : new ArrayList<>(growing)) {
            BlockState soil = level.getBlockState(rooty);
            if (!DynamicTrees.isDynamicTreesRootySoil(soil.getBlock())) continue;
            Set<BlockPos> branches = dynamicBranches(level, rooty.above());
            if (branches.isEmpty()) branches = dynamicBranches(level, rooty.above(2));
            if (branches.isEmpty()) continue;
            int volume = DynamicTrees.woodVolume(new ArrayList<>(branches), level);
            if (!readyToFellDynamic(growth, rooty, volume, DynamicTrees.getSoilFertility(soil), round)) continue;

            // like Dynamic Trees: a log per full block of wood (radius 8 = 64), a stick per 1/8 log of the rest
            int logs = volume / DYNAMIC_LOG_VOLUME;
            int sticks = volume % DYNAMIC_LOG_VOLUME * 8 / DYNAMIC_LOG_VOLUME;
            ItemStack axe = booking.tool(lumberjack, stack -> stack.getItem() instanceof AxeItem);
            double cost = treeTicks(axe, log, logs, 0, false);
            if (pending.getDouble("WorkTicks") < cost) return;
            pending.putDouble("WorkTicks", pending.getDouble("WorkTicks") - cost);

            List<BlockState> leaves = new ArrayList<>();
            BlockPos spot = removeDynamicTree(level, branches, leaves);
            growing.remove(rooty);
            growth.remove(Long.toString(rooty.asLong()));
            pending.putInt("Felled", pending.getInt("Felled") + 1);
            if (axe != null && logs > 0) booking.useTool(lumberjack, stack -> stack.getItem() instanceof AxeItem, logs);

            // the wood: logs and sticks
            BlockState dropped = log;
            if (forest.getStripLogs()) {
                Block stripped = LumberArea.getStrippedBlock(log);
                if (stripped != null) dropped = stripped.defaultBlockState();
            }
            BlockState logDrop = dropped;
            Map<Item, Integer> drops = new HashMap<>();
            booking.roll(logs, () -> Block.getDrops(logDrop, level, rooty, null)).forEach((item, amount) -> drops.merge(item, amount, Integer::sum));
            if (sticks > 0) drops.merge(Items.STICK, sticks, Integer::sum);
            // the leaves: their own loot (Dynamic Trees: seeds, sticks, apples with their chances)
            Map<BlockState, Integer> leafKinds = new HashMap<>();
            for (BlockState leaf : leaves) leafKinds.merge(leaf, 1, Integer::sum);
            for (Map.Entry<BlockState, Integer> kind : leafKinds.entrySet()) {
                BlockState leaf = kind.getKey();
                booking.roll(kind.getValue(), () -> Block.getDrops(leaf, level, rooty, null)).forEach((item, amount) -> drops.merge(item, amount, Integer::sum));
            }
            // a seed for its place: from its drops first, else from him and his storage
            if (replant && spot != null) {
                boolean got = SimulationStep.takeFrom(drops, seed, 1) > 0 || booking.take(lumberjack, seed, 1) > 0;
                if (got && DynamicTrees.plantSeed(level, spot, new ItemStack(seed))) {
                    growing.add(spot);
                    pending.putInt("Planted", pending.getInt("Planted") + 1);
                }
                else {
                    if (got) drops.merge(seed, 1, Integer::sum);
                    pending.putInt("NoSeed", pending.getInt("NoSeed") + 1);
                }
            }
            drops.remove(Items.AIR);
            Map<Item, Integer> stored = new HashMap<>();
            for (Map.Entry<Item, Integer> drop : drops.entrySet()) {
                int amount = booking.round(drop.getValue() * booking.efficiency);
                if (amount > 0) stored.put(drop.getKey(), amount);
            }
            if (!stored.isEmpty()) booking.storeAll(lumberjack, stored);
        }
    }

    /**
     * The rule of {@code LumberArea.readyToFell} with random ticks as time: fell when the tree now grows slower
     * than on average since it was first seen (the most wood per time), when its soil has no fertility left, or at
     * once when it is big when first seen.
     */
    private static boolean readyToFellDynamic(CompoundTag growth, BlockPos rooty, int volume, int fertility, int round) {
        if (fertility <= 0) return true;
        String key = Long.toString(rooty.asLong());
        if (growth.contains(key) && volume < growth.getCompound(key).getInt("Volume")) growth.remove(key);
        if (!growth.contains(key)) {
            CompoundTag entry = new CompoundTag();
            entry.putInt("Seen", round);
            entry.putInt("Time", round);
            entry.putInt("Volume", volume);
            growth.put(key, entry);
            return volume >= DYNAMIC_FOUND_VOLUME;
        }
        CompoundTag entry = growth.getCompound(key);
        int last = entry.getInt("Time");
        if (round - last < DYNAMIC_GROWTH_ROUNDS) return false;
        double average = (double) volume / Math.max(1, round - entry.getInt("Seen"));
        double recent = (double) (volume - entry.getInt("Volume")) / (round - last);
        entry.putInt("Time", round);
        entry.putInt("Volume", volume);
        return volume >= DYNAMIC_MIN_VOLUME && recent <= average;
    }

    /** The branch blocks of a Dynamic Trees tree, from its lowest one. */
    private static Set<BlockPos> dynamicBranches(ServerLevel level, BlockPos base) {
        Set<BlockPos> branches = new HashSet<>();
        ArrayDeque<BlockPos> open = new ArrayDeque<>();
        open.add(base);
        while (!open.isEmpty() && branches.size() < 4096) {
            BlockPos pos = open.poll();
            if (branches.contains(pos) || !level.isLoaded(pos)) continue;
            if (!DynamicTrees.isDynamicTreesBranch(level.getBlockState(pos).getBlock())) continue;
            branches.add(pos);
            for (Direction dir : Direction.values()) open.add(pos.relative(dir));
        }
        return branches;
    }

    /** The plain log a branch of Dynamic Trees drops: oak_branch -> minecraft:oak_log, else from the seed. */
    @Nullable
    private static BlockState dynamicLog(@Nullable BlockState branch, Item seed) {
        List<String> names = new ArrayList<>();
        if (branch != null) {
            net.minecraft.resources.ResourceLocation id = BuiltInRegistries.BLOCK.getKey(branch.getBlock());
            String path = id.getPath().replace("stripped_", "").replace("_branch", "");
            names.add("minecraft:" + path + "_log");
            names.add(id.getNamespace() + ":" + path + "_log");
            names.add("minecraft:" + path + "_stem");
        }
        net.minecraft.resources.ResourceLocation seedId = BuiltInRegistries.ITEM.getKey(seed);
        if (seedId.getPath().endsWith("_seed")) {
            String path = seedId.getPath().replace("_seed", "");
            names.add("minecraft:" + path + "_log");
            names.add(seedId.getNamespace() + ":" + path + "_log");
        }
        for (String name : names) {
            net.minecraft.resources.ResourceLocation id = net.minecraft.resources.ResourceLocation.tryParse(name);
            if (id == null) continue;
            Block block = BuiltInRegistries.BLOCK.get(id);
            if (block != Blocks.AIR && block.defaultBlockState().is(BlockTags.LOGS)) return block.defaultBlockState();
        }
        return null;
    }

    /**
     * Takes a grown Dynamic Trees tree out of the world without drops: its branches, its leaves that no branch or
     * log holds anymore, the rooty soil under it becomes dirt again.
     * @return the place to plant the next seed (where the trunk stood), null if there was no tree
     */
    @Nullable
    private static BlockPos removeDynamicTree(ServerLevel level, Set<BlockPos> branches, List<BlockState> removedLeaves) {
        if (branches.isEmpty()) return null;
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockPos lowest = null;
        Set<BlockPos> leaves = new HashSet<>();
        for (BlockPos pos : branches) {
            if (lowest == null || pos.getY() < lowest.getY()) lowest = pos;
            for (BlockPos near : BlockPos.betweenClosed(pos.offset(-LEAF_SCAN, -LEAF_SCAN, -LEAF_SCAN), pos.offset(LEAF_SCAN, LEAF_SCAN, LEAF_SCAN))) {
                if (leaves.contains(near) || !level.isLoaded(near)) continue;
                BlockState state = level.getBlockState(near);
                boolean leaf = state.is(BlockTags.LEAVES) || state.getBlock().getDescriptionId().contains("leaves");
                if (leaf && !(state.hasProperty(LeavesBlock.PERSISTENT) && state.getValue(LeavesBlock.PERSISTENT))) leaves.add(near.immutable());
            }
        }
        for (BlockPos pos : branches) level.setBlock(pos, air, 2 | 16);
        for (int dy = 1; dy <= 2; dy++) {
            BlockPos below = lowest.below(dy);
            if (DynamicTrees.isDynamicTreesRootySoil(level.getBlockState(below).getBlock())) {
                level.setBlock(below, Blocks.DIRT.defaultBlockState(), 2 | 16);
                break;
            }
        }
        for (BlockPos pos : leaves) {
            if (heldByWood(level, pos)) continue;
            removedLeaves.add(level.getBlockState(pos));
            level.setBlock(pos, air, 2 | 16);
        }
        return lowest;
    }

    /** A log or a branch of another tree within the reach of the leaves. */
    private static boolean heldByWood(ServerLevel level, BlockPos leaf) {
        for (BlockPos pos : BlockPos.betweenClosed(leaf.offset(-LEAF_REACH, -LEAF_REACH, -LEAF_REACH), leaf.offset(LEAF_REACH, LEAF_REACH, LEAF_REACH))) {
            if (pos.distManhattan(leaf) > LEAF_REACH || !level.isLoaded(pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (state.is(BlockTags.LOGS) || DynamicTrees.isDynamicTreesBranch(state.getBlock())) return true;
        }
        return false;
    }

    /**
     * Takes a felled tree out of the world without drops (its wood is in the storage): its logs, then the leaves
     * that would decay now. Their distance to the next log is worked out like vanilla does it (through the leaves,
     * 7 = no log): those without a log go (decayed, their drops were picked up in the simulation), the others get
     * their new distance. Without shape updates, so nothing drops and no leaf is left floating with an old distance.
     * @return how many leaves were taken out
     */
    private static int removeTree(ServerLevel level, Set<BlockPos> logs) {
        if (logs.isEmpty()) return 0;
        BlockState air = Blocks.AIR.defaultBlockState();
        for (BlockPos pos : logs) level.setBlock(pos, air, 2 | 16);

        // the leaves whose distance came through these logs: up to 6 leaves away from them
        Map<BlockPos, Integer> reach = new HashMap<>();
        ArrayDeque<BlockPos> open = new ArrayDeque<>();
        for (BlockPos log : logs) {
            for (Direction dir : Direction.values()) {
                BlockPos side = log.relative(dir);
                if (reach.containsKey(side) || logs.contains(side) || !level.isLoaded(side) || !isLeaf(level.getBlockState(side))) continue;
                reach.put(side, 1);
                open.add(side);
            }
        }
        while (!open.isEmpty() && reach.size() < MAX_LEAVES) {
            BlockPos pos = open.poll();
            int next = reach.get(pos) + 1;
            if (next >= LEAF_DECAY) continue;
            for (Direction dir : Direction.values()) {
                BlockPos side = pos.relative(dir);
                if (reach.containsKey(side) || !level.isLoaded(side) || !isLeaf(level.getBlockState(side))) continue;
                reach.put(side, next);
                open.add(side);
            }
        }
        Set<BlockPos> leaves = reach.keySet();

        // their distance like vanilla: 1 next to a log, +1 for every leaf on the way; the leaves around them that
        // did not hang on these logs keep their distance and hold them too
        Map<BlockPos, Integer> distance = new HashMap<>();
        List<BlockPos> sources = new ArrayList<>();
        for (BlockPos pos : leaves) {
            int best = LEAF_DECAY;
            for (Direction dir : Direction.values()) {
                BlockPos side = pos.relative(dir);
                BlockState state = level.getBlockState(side);
                if (state.is(BlockTags.LOGS)) best = 1;
                else if (!leaves.contains(side) && isLeaf(state) && state.hasProperty(LeavesBlock.DISTANCE)) {
                    best = Math.min(best, state.getValue(LeavesBlock.DISTANCE) + 1);
                }
            }
            if (best < LEAF_DECAY) {
                distance.put(pos, best);
                sources.add(pos);
            }
        }
        sources.sort(Comparator.comparingInt(distance::get));
        ArrayDeque<BlockPos> queue = new ArrayDeque<>(sources);
        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();
            int next = distance.get(pos) + 1;
            if (next >= LEAF_DECAY) continue;
            for (Direction dir : Direction.values()) {
                BlockPos side = pos.relative(dir);
                if (!leaves.contains(side) || distance.getOrDefault(side, LEAF_DECAY) <= next) continue;
                distance.put(side, next);
                queue.add(side);
            }
        }

        int gone = 0;
        for (BlockPos pos : leaves) {
            BlockState state = level.getBlockState(pos);
            int value = distance.getOrDefault(pos, LEAF_DECAY);
            boolean persistent = state.hasProperty(LeavesBlock.PERSISTENT) && state.getValue(LeavesBlock.PERSISTENT);
            if (value >= LEAF_DECAY && !persistent) {
                level.setBlock(pos, air, 2 | 16);
                gone++;
            }
            else if (state.hasProperty(LeavesBlock.DISTANCE) && state.getValue(LeavesBlock.DISTANCE) != value) {
                level.setBlock(pos, state.setValue(LeavesBlock.DISTANCE, Math.min(value, LEAF_DECAY)), 2 | 16);
            }
        }
        return gone;
    }

    private static boolean isLeaf(BlockState state) {
        return state.is(BlockTags.LEAVES) || state.getBlock() instanceof LeavesBlock;
    }
}
