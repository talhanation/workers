package com.talhanation.workers.world.simulation;

import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.world.BuildBlock;
import com.talhanation.workers.world.BuildBlockParse;
import com.talhanation.workers.world.Foundation;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

/**
 * Build: the blocks to clear and to place are read from the ticking build area. Away, the builder clears and
 * places them as his time and the materials of his storage allow (the finished item first, like
 * {@code BuilderWorkGoal}), the materials are taken from the storage. When the area ticks again, the blocks are
 * set in the world. The builder finishes the build himself then, so the events of the build come as always.
 */
public class BuildSimulator implements AreaSimulator {
    private static final int MAX_BLOCKS = 16384;
    /** Ticks of the builder for one block: setting it every 5 ticks, walking, fetching material. */
    private static final double PLACE_TICKS = 20D;
    private static final double WALK_TICKS = 10D;
    private static final int APPLY_PER_CALL = 512;
    /** The build area rebuilds its list after loading (restoreBuild after 20 ticks). */
    private static final int READY_TICKS = 60;

    @Override
    public String id() {
        return "build";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof BuildArea;
    }

    @Override
    public int snapshotInterval() {
        return 200;
    }

    @Override
    public boolean ready(AbstractWorkAreaEntity area) {
        return area.tickCount > READY_TICKS;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        BuildArea build = (BuildArea) area;
        if (!build.hasWork()) return null;

        // what has to be cleared first: the cut of the foundation and the clearing
        List<BlockPos> free = new ArrayList<>(build.stackToFree);
        if (free.isEmpty() && !build.getFreeAreaDone()) {
            Map<BlockPos, BlockState> structure = build.collectStructureStates();
            if (build.getFoundation()) free.addAll(Foundation.computeCut(level, structure, WorkersServerConfig.FoundationMaxCutHeight.get()));
            if (build.clearHeight > 0) {
                for (BlockPos pos : Foundation.computeClear(level, structure, build.clearHeight)) if (!free.contains(pos)) free.add(pos);
            }
        }
        free.removeIf(pos -> !level.isLoaded(pos) || level.getBlockState(pos).isAir());
        free.sort(Comparator.comparingInt((BlockPos pos) -> -pos.getY()));

        // what is placed, from the bottom up
        List<BuildBlock> place = new ArrayList<>(build.stackToPlace);
        place.sort(Comparator.comparingInt(block -> block.getPos().getY()));
        if (free.isEmpty() && place.isEmpty()) return null;
        if (free.size() > MAX_BLOCKS) free = free.subList(0, MAX_BLOCKS);
        if (place.size() > MAX_BLOCKS) place = place.subList(0, MAX_BLOCKS);

        long[] freePos = new long[free.size()];
        int[] freeStates = new int[free.size()];
        for (int i = 0; i < free.size(); i++) {
            freePos[i] = free.get(i).asLong();
            freeStates[i] = Block.getId(level.getBlockState(free.get(i)));
        }
        long[] placePos = new long[place.size()];
        ListTag materials = new ListTag();
        ListTag finished = new ListTag();
        for (int i = 0; i < place.size(); i++) {
            BuildBlock block = place.get(i);
            placePos[i] = block.getPos().asLong();
            String material = "";
            // a dirt path on grass is only flattened, it needs no material
            if (!(block.getState().is(Blocks.DIRT_PATH) && BuildArea.isPathGround(level.getBlockState(block.getPos())))) {
                Item item = BuildBlockParse.parseBlock(block.getState().getBlock(), level).getItem();
                if (item instanceof BlockItem) material = SimulationStep.id(item);
            }
            Item finishedItem = BuildBlockParse.getFinishedItem(block.getState().getBlock(), level);
            materials.add(StringTag.valueOf(material));
            finished.add(StringTag.valueOf(finishedItem != null ? SimulationStep.id(finishedItem) : ""));
        }

        CompoundTag tag = new CompoundTag();
        tag.putLongArray("FreePos", freePos);
        tag.putIntArray("FreeStates", freeStates);
        tag.putLongArray("PlacePos", placePos);
        tag.put("Materials", materials);
        tag.put("Finished", finished);
        tag.putBoolean("Paid", build.isPaidWithCurrency());
        tag.putInt("NextFree", 0);
        tag.putInt("NextPlace", 0);
        return tag;
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> builders = step.workers("builder");
        if (builders.isEmpty()) return;
        CompoundTag state = step.area.state;
        WorkerEntry builder = builders.get(0);

        double budget = 0D;
        for (WorkerEntry worker : builders) budget += step.workTicks(worker) * step.efficiency;

        // 1. clear
        long[] freePos = state.getLongArray("FreePos");
        int[] freeStates = state.getIntArray("FreeStates");
        int nextFree = state.getInt("NextFree");
        List<Long> freed = new ArrayList<>();
        while (nextFree < freePos.length) {
            BlockState block = Block.stateById(freeStates[nextFree]);
            Predicate<ItemStack> isTool = MineSimulator.toolFor(block);
            if (isTool == null && block.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE)) isTool = stack -> stack.getItem() instanceof AxeItem;
            ItemStack tool = isTool == null ? null : step.tool(builder, isTool);
            double cost = MineSimulator.breakTicks(tool, block) + WALK_TICKS;
            if (budget < cost) break;
            budget -= cost;
            ItemStack used = tool == null ? ItemStack.EMPTY : tool.copy();
            if (tool != null) step.useTool(builder, isTool, 1);
            // the builder keeps everything he breaks (BuilderEntity.finalizeBlockBreak)
            for (ItemStack drop : Block.getDrops(block, step.level, BlockPos.of(freePos[nextFree]), null, null, used)) step.store(builder, drop);
            freed.add(freePos[nextFree]);
            nextFree++;
        }
        state.putInt("NextFree", nextFree);

        // 2. place, only when everything is cleared
        List<Long> placed = new ArrayList<>();
        if (nextFree >= freePos.length) {
            long[] placePos = state.getLongArray("PlacePos");
            ListTag materials = state.getList("Materials", Tag.TAG_STRING);
            ListTag finished = state.getList("Finished", Tag.TAG_STRING);
            boolean paid = state.getBoolean("Paid");
            int nextPlace = state.getInt("NextPlace");
            while (nextPlace < placePos.length && budget >= PLACE_TICKS) {
                if (!paid && !takeMaterial(step, builder, finished.getString(nextPlace), materials.getString(nextPlace))) {
                    step.note("waitsFor", materials.getString(nextPlace));
                    break; // waits for material
                }
                budget -= PLACE_TICKS;
                placed.add(placePos[nextPlace]);
                nextPlace++;
            }
            state.putInt("NextPlace", nextPlace);
            step.note("placed", placed.size());
            step.note("placeDone", nextPlace + "/" + placePos.length);
        }
        step.note("freed", freed.size());
        step.note("freeDone", nextFree + "/" + freePos.length);

        CompoundTag pending = step.area.pending;
        append(pending, "Free", freed);
        append(pending, "Place", placed);
        if (nextFree >= freePos.length && freePos.length > 0) pending.putBoolean("FreeDone", true);
    }

    /** The finished item if the builder or his storage has it, else the material. Nothing needed = true. */
    private static boolean takeMaterial(SimulationStep step, WorkerEntry builder, String finishedId, String materialId) {
        Item finished = finishedId.isEmpty() ? null : SimulationStep.item(finishedId);
        if (finished != null && step.available(builder, finished) > 0 && step.take(builder, finished, 1) == 1) return true;
        Item material = materialId.isEmpty() ? null : SimulationStep.item(materialId);
        if (material == null) return true;
        return step.available(builder, material) > 0 && step.take(builder, material, 1) == 1;
    }

    private static void append(CompoundTag pending, String key, List<Long> positions) {
        if (positions.isEmpty()) return;
        long[] before = pending.getLongArray(key);
        long[] all = Arrays.copyOf(before, before.length + positions.size());
        for (int i = 0; i < positions.size(); i++) all[before.length + i] = positions.get(i);
        pending.putLongArray(key, all);
    }

    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        BuildArea build = (BuildArea) area;
        int budget = APPLY_PER_CALL;

        long[] free = pending.getLongArray("Free");
        int doneFree = pending.getInt("DoneFree");
        while (doneFree < free.length && budget > 0) {
            BlockPos pos = BlockPos.of(free[doneFree++]);
            budget--;
            if (level.isLoaded(pos) && !level.getBlockState(pos).isAir()) level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
        }
        pending.putInt("DoneFree", doneFree);

        long[] place = pending.getLongArray("Place");
        int donePlace = pending.getInt("DonePlace");
        if (doneFree >= free.length) {
            Map<BlockPos, BuildBlock> byPos = new HashMap<>();
            for (BuildBlock block : build.stackToPlace) byPos.put(block.getPos(), block);
            while (donePlace < place.length && budget > 0) {
                BlockPos pos = BlockPos.of(place[donePlace++]);
                budget--;
                BuildBlock block = byPos.get(pos);
                if (block == null || !level.isLoaded(pos)) continue;
                level.setBlock(pos, block.getState(), 3);
                build.removeBuildBlockToPlace(pos);
            }
            pending.putInt("DonePlace", donePlace);
        }
        SimulationLog.info("build {}: cleared {}/{}, placed {}/{} blocks", area.getUUID(), doneFree, free.length, donePlace, place.length);
        if (doneFree < free.length || donePlace < place.length) return false;

        if (pending.getBoolean("FreeDone")) build.setFreeAreaDone(true);
        freeTrapped(build, level);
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
