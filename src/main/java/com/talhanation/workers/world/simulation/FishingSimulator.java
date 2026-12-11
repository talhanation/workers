package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.FishingArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

/**
 * Fishing like {@code FishermanWorkGoal}: the water of the area is read when it stops ticking (its depth at the
 * middle, where he casts). While away each fisherman casts with his own rod as long as his time goes: a cast takes
 * {@link #TICKS_PER_CATCH} ticks (20 rounds of 5 ticks to get ready, 130 rounds of 5 ticks for the bite, pulling in),
 * the catch is rolled from the fishing table with the luck of his rod and the depth, and it goes into his storages.
 * The rod loses one durability every second catch; a broken one is replaced from his inventory or his storages. A
 * fisherman without a rod catches nothing, his time goes to his other areas. The water itself does not change, so
 * nothing is put into the world, only the report is given when the area ticks again.
 */
public class FishingSimulator implements AreaSimulator {
    /** Ticks of one cast: getting ready (100), waiting for the bite (655), pulling in. */
    private static final double TICKS_PER_CATCH = 760D;
    /** Deepest water that counts for the luck, like {@code FishermanWorkGoal.spawnFishingLoot}. */
    private static final int MAX_DEPTH = 25;

    private static final Predicate<ItemStack> IS_ROD = stack -> stack.getItem() instanceof FishingRodItem;

    @Override
    public String id() {
        return "fishing";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof FishingArea;
    }

    @Override
    public boolean ready(AbstractWorkAreaEntity area) {
        return area.level().hasChunkAt(BlockPos.containing(area.getArea().getCenter()));
    }

    // ------------------------------------------------------------------ snapshot

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        AABB box = area.getArea();
        Vec3 center = box.getCenter();
        // the water below the middle of the area, where the bobber falls in (the middle is often above the
        // surface: the box goes up from the block the area stands on)
        int top = (int) Math.floor(box.maxY);
        int bottom = (int) Math.floor(box.minY) - MAX_DEPTH;
        BlockPos surface = findWater(level, BlockPos.containing(center.x, top, center.z), bottom);
        if (surface == null) return null;
        CompoundTag tag = new CompoundTag();
        tag.putInt("Depth", depth(level, surface));
        tag.putDouble("X", center.x);
        tag.putDouble("Y", surface.getY() + 1D);
        tag.putDouble("Z", center.z);
        return tag;
    }

    /** The first water block going down from the position, null if there is none down to the bottom. */
    @Nullable
    private static BlockPos findWater(ServerLevel level, BlockPos from, int bottom) {
        for (BlockPos pos = from; pos.getY() >= bottom && pos.getY() >= level.getMinBuildHeight(); pos = pos.below()) {
            if (!level.isLoaded(pos)) return null;
            if (level.getFluidState(pos).is(FluidTags.WATER)) return pos;
        }
        return null;
    }

    /** Water blocks from the position down, at most {@link #MAX_DEPTH}. */
    private static int depth(ServerLevel level, BlockPos from) {
        int depth = 0;
        for (BlockPos water = from; depth < MAX_DEPTH && level.isLoaded(water) && level.getFluidState(water).is(FluidTags.WATER); water = water.below()) depth++;
        return depth;
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> fishermen = step.workers("fisherman");
        if (fishermen.isEmpty()) return;
        CompoundTag state = step.area.state;
        Vec3 origin = new Vec3(state.getDouble("X"), state.getDouble("Y"), state.getDouble("Z"));
        double luckFromDepth = Math.min(MAX_DEPTH, state.getInt("Depth")) / 10F;
        LootTable table = step.server.getLootData().getLootTable(BuiltInLootTables.FISHING);

        int catches = 0;
        Set<String> waits = new TreeSet<>();
        for (WorkerEntry fisherman : fishermen) {
            double time = step.workTicks(fisherman);
            // no rod with him and none in his storages: online he waits for one, here his time goes elsewhere
            if (step.tool(fisherman, IS_ROD) == null && step.findAvailable(fisherman, IS_ROD) == null) {
                waits.add("a fishing rod");
                step.giveBack(fisherman, time);
                continue;
            }
            int casts = step.round(time / TICKS_PER_CATCH * step.efficiency);
            int his = 0;
            Map<Item, Integer> loot = new HashMap<>();
            for (int c = 0; c < casts; c++) {
                // the rod as it is now (a new one from the storage once the old one broke)
                ItemStack rod = step.toolOrFetch(fisherman, IS_ROD);
                if (rod == null) {
                    waits.add("a fishing rod");
                    break;
                }
                ItemStack tool = rod.copy();
                double luckFromTool = EnchantmentHelper.getFishingLuckBonus(tool);
                double luck = 0.1D + luckFromTool + luckFromDepth;
                LootParams params = new LootParams.Builder(step.level)
                        .withParameter(LootContextParams.ORIGIN, origin)
                        .withParameter(LootContextParams.TOOL, tool)
                        .withLuck((float) (luck + luckFromTool))
                        .create(LootContextParamSets.FISHING);
                for (ItemStack stack : table.getRandomItems(params)) loot.merge(stack.getItem(), stack.getCount(), Integer::sum);
                his++;
                // the rod: one durability every second catch
                if (step.random.nextBoolean() && step.useTool(fisherman, IS_ROD, 1) <= 0) {
                    waits.add("a fishing rod");
                    break;
                }
            }
            // the casts he could not make without a rod: that time goes to his other areas
            if (his < casts && step.efficiency > 0D) step.giveBack(fisherman, (casts - his) * TICKS_PER_CATCH / step.efficiency);
            if (!loot.isEmpty()) step.storeAll(fisherman, loot);
            catches += his;
            step.note("catches " + fisherman.id, his);
        }

        CompoundTag pending = step.area.pending;
        SimulationLog.track(step, fishermen, 0D);
        pending.putInt("Catches", pending.getInt("Catches") + catches);
        if (!waits.isEmpty()) pending.putString("Waits", String.join(", ", waits));
        else pending.remove("Waits");
        step.note("depth", state.getInt("Depth"));
        step.note("waits", waits.isEmpty() ? "-" : String.join(", ", waits));
    }

    // ------------------------------------------------------------------ apply

    /** Nothing in the world changed: only the report. */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        SimulationLog.report(area, pending, level, "fishing",
                String.format(Locale.ROOT, "catches %d", pending.getInt("Catches")),
                pending.contains("Waits") ? "stopped, waits for " + pending.getString("Waits") : "no stop");
        return true;
    }
}
