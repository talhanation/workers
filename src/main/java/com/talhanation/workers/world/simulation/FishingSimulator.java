package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.FishingArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;

import javax.annotation.Nullable;
import java.util.List;

/**
 * Fishing: one catch per cast, a cast takes about {@link #TICKS_PER_CATCH} ticks ({@code catchTime} 130 every
 * 5 ticks, throwing and pulling in). The catch is rolled from the fishing table with the luck of the rod and the
 * water depth, like {@code FishermanWorkGoal.spawnFishingLoot}. The rod loses one durability every second catch.
 */
public class FishingSimulator implements AreaSimulator {
    private static final double TICKS_PER_CATCH = 750D;

    @Override
    public String id() {
        return "fishing";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof FishingArea;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        Vec3 center = area.getArea().getCenter();
        BlockPos pos = BlockPos.containing(center);
        int depth = 0;
        for (BlockPos water = pos; depth < 25 && level.isLoaded(water) && level.getFluidState(water).is(FluidTags.WATER); water = water.below()) depth++;
        if (depth == 0) {
            // the center may be just above the water
            for (BlockPos water = pos.below(); depth < 25 && level.isLoaded(water) && level.getFluidState(water).is(FluidTags.WATER); water = water.below()) depth++;
        }
        if (depth == 0) return null;
        CompoundTag tag = new CompoundTag();
        tag.putInt("Depth", depth);
        tag.putDouble("X", center.x);
        tag.putDouble("Y", center.y);
        tag.putDouble("Z", center.z);
        return tag;
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> fishermen = step.workers("fisherman");
        if (fishermen.isEmpty()) return;
        CompoundTag state = step.area.state;
        Vec3 origin = new Vec3(state.getDouble("X"), state.getDouble("Y"), state.getDouble("Z"));
        LootTable table = step.server.getLootData().getLootTable(BuiltInLootTables.FISHING);

        for (WorkerEntry fisherman : fishermen) {
            ItemStack rod = step.tool(fisherman, stack -> stack.getItem() instanceof FishingRodItem);
            if (rod == null) {
                step.note("noRod " + fisherman.id, true);
                continue;
            }
            int catches = step.round(step.workTicks(fisherman) / TICKS_PER_CATCH * step.efficiency);
            // the rod: one durability every second catch
            int uses = step.useTool(fisherman, stack -> stack.getItem() instanceof FishingRodItem, (catches + 1) / 2);
            catches = Math.min(catches, uses * 2);
            step.note("catches " + fisherman.id, catches);
            if (catches <= 0) continue;

            ItemStack tool = rod.copy();
            double luckFromTool = EnchantmentHelper.getFishingLuckBonus(tool);
            double luck = 0.1D + luckFromTool + Math.min(25, state.getInt("Depth")) / 10F;
            step.storeAll(fisherman, step.roll(catches, () -> {
                LootParams params = new LootParams.Builder(step.level)
                        .withParameter(LootContextParams.ORIGIN, origin)
                        .withParameter(LootContextParams.TOOL, tool)
                        .withLuck((float) (luck + luckFromTool))
                        .create(LootContextParamSets.FISHING);
                return table.getRandomItems(params);
            }));
        }
    }
}
