package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.KitchenArea;
import com.talhanation.workers.world.simulation.SimulationData.StockEntry;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SmeltingRecipe;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Kitchen: the cook cooks raw food in the furnaces, 200 ticks per item and furnace, from the kitchen chests and,
 * with "use storage", at most a quarter of what the storage has (like the cook). The cooked food goes into the
 * kitchen chests. Feeding the villagers and crafting bread or soup are not simulated.
 */
public class KitchenSimulator implements AreaSimulator {
    private static final double SMELT_TICKS = 200D;
    private static final int STORAGE_SHARE = 4;

    @Override
    public String id() {
        return "kitchen";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof KitchenArea;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        KitchenArea kitchen = (KitchenArea) area;
        if (kitchen.furnaceMap.isEmpty()) return null;
        CompoundTag tag = new CompoundTag();
        tag.putInt("Furnaces", kitchen.furnaceMap.size());
        tag.putBoolean("UseStorage", kitchen.getUseStorage());
        return tag;
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> cooks = step.workers("cook");
        if (cooks.isEmpty()) return;
        WorkerEntry cook = cooks.get(0);
        StockEntry kitchen = step.data.stocks.get(step.area.id);
        if (kitchen == null) return;
        StockEntry storage = step.area.state.getBoolean("UseStorage") ? step.storage(cook) : null;

        int slots = step.round(step.area.state.getInt("Furnaces") * step.ticks / SMELT_TICKS * step.efficiency);
        // what the storage gives: a quarter of each raw food
        Map<Item, Integer> fromStorage = new HashMap<>();
        if (storage != null) for (Item item : storage.allItems()) fromStorage.put(item, storage.count(item) / STORAGE_SHARE);

        Set<Item> raw = new HashSet<>(kitchen.allItems());
        raw.addAll(fromStorage.keySet());
        for (Item item : raw) {
            if (slots <= 0) break;
            ItemStack input = new ItemStack(item);
            if (!input.isEdible()) continue;
            Optional<SmeltingRecipe> recipe = step.level.getRecipeManager().getRecipeFor(RecipeType.SMELTING, new SimpleContainer(input), step.level);
            if (recipe.isEmpty()) continue;
            ItemStack result = recipe.get().getResultItem(step.level.registryAccess());
            if (result.isEmpty() || !result.isEdible()) continue;

            int have = kitchen.count(item) + fromStorage.getOrDefault(item, 0);
            int cook1 = Math.min(have, slots);
            int cooked = 0;
            for (int i = 0; i < cook1; i++) {
                if (!takeFuel(kitchen, storage, step)) break;
                if (kitchen.take(item, 1) < 1) {
                    if (storage == null || fromStorage.getOrDefault(item, 0) <= 0 || storage.take(item, 1) < 1) break;
                    fromStorage.merge(item, -1, Integer::sum);
                }
                cooked++;
            }
            slots -= cooked;
            if (cooked <= 0) continue;
            step.note(SimulationStep.id(item), cooked);
            ItemStack out = result.copyWithCount(cooked * Math.max(1, result.getCount()));
            int stored = kitchen.add(out);
            if (stored < out.getCount() && storage != null) storage.add(out.copyWithCount(out.getCount() - stored));
        }
        step.data.setDirty();
    }

    /** Fuel for one item: an eighth coal, or two thirds of a plank or log, by chance. */
    private static boolean takeFuel(StockEntry kitchen, @Nullable StockEntry storage, SimulationStep step) {
        for (StockEntry source : storage == null ? List.of(kitchen) : List.of(kitchen, storage)) {
            for (Item item : source.allItems()) {
                ItemStack stack = new ItemStack(item);
                if (stack.is(ItemTags.COALS)) {
                    if (step.random.nextInt(8) == 0) source.take(item, 1);
                    return true;
                }
                if (stack.is(ItemTags.PLANKS) || stack.is(ItemTags.LOGS_THAT_BURN)) {
                    if (step.random.nextInt(3) < 2) source.take(item, 1);
                    return true;
                }
            }
        }
        return false;
    }
}
