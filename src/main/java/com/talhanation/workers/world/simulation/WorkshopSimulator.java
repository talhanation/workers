package com.talhanation.workers.world.simulation;

import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.WorkshopArea;
import com.talhanation.workers.world.CraftOrder;
import com.talhanation.workers.world.simulation.SimulationData.StockEntry;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Workshop: the orders are worked as the craftsman does it, one after the other. Ingredients come from the
 * workshop chests first, then from the storage (both as their files), the products go to the storage when
 * "use storage" is on, else into the workshop. Crafting takes the time of {@code CraftsmanMoraleTicks} and the
 * walk to the chests and the table, smelting the furnace time with one coal per 8 items (planks: 2 per 3 items).
 * So the craftsman makes new tools from what the miner and the lumberjack bring, as long as the order stands.
 */
public class WorkshopSimulator implements AreaSimulator {
    /** Ticks for one craft beside the crafting itself: fetching the ingredients, walking to the table. */
    private static final double CRAFT_OVERHEAD = 40D;
    private static final double SMELT_TICKS = 200D;
    /** Crafts of one order per step at most. */
    private static final int MAX_CRAFTS = 256;

    @Override
    public String id() {
        return "workshop";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof WorkshopArea;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        WorkshopArea workshop = (WorkshopArea) area;
        if (!workshop.hasMinimumSetup() || workshop.getOrders().isEmpty()) return null;
        CompoundTag tag = new CompoundTag();
        tag.put("Orders", CraftOrder.listToNbt(workshop.getOrders()));
        tag.putInt("Furnaces", workshop.furnaceMap.size());
        tag.putInt("BlastFurnaces", workshop.blastFurnaceMap.size());
        tag.putBoolean("UseStorage", workshop.getUseStorage());
        return tag;
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> craftsmen = step.workers("craftsman");
        if (craftsmen.isEmpty()) return;
        WorkerEntry craftsman = craftsmen.get(0);
        CompoundTag state = step.area.state;
        StockEntry workshop = step.data.stocks.get(step.area.id);
        StockEntry storage = state.getBoolean("UseStorage") ? step.storage(craftsman) : null;
        List<StockEntry> sources = new ArrayList<>();
        if (workshop != null) sources.add(workshop);
        if (storage != null) sources.add(storage);
        if (sources.isEmpty()) return;
        StockEntry target = storage != null ? storage : workshop;

        double craftTime = craftTicks(craftsman.morale) + CRAFT_OVERHEAD;
        double budget = step.workTicks(craftsman) * step.efficiency;
        int furnaces = state.getInt("Furnaces") + state.getInt("BlastFurnaces") * 2;
        double smeltSlots = furnaces * step.ticks / SMELT_TICKS * step.efficiency;

        List<CraftOrder> orders = CraftOrder.listFromNbt(state.getCompound("Orders"));
        CompoundTag produced = step.area.pending.getCompound("Produced");
        for (CraftOrder order : orders) {
            if (!order.enabled || order.result.isEmpty() || order.isTargetReached()) continue;
            int wanted = order.mode == CraftOrder.Mode.STOCK
                    ? order.amount - count(sources, order.result.getItem())
                    : order.amount - order.produced - produced.getInt(order.uuid.toString());
            if (wanted <= 0) continue;
            int perCraft = Math.max(1, order.result.getCount());
            int crafts = Math.min(MAX_CRAFTS, (wanted + perCraft - 1) / perCraft);

            int made = 0;
            if (order.type == CraftOrder.OrderType.SMELTING) {
                Recipe<?> recipe = order.getRecipe(step.level);
                CraftOrder.SlotMatcher input = order.buildSlotMatchers(step.level)[0];
                if (recipe == null || input == null) continue;
                while (made < crafts && smeltSlots >= 1D) {
                    Item taken = takeMatching(sources, input);
                    if (taken == null) break;
                    if (!takeFuel(sources, step)) {
                        giveBack(target, new ItemStack(taken));
                        break;
                    }
                    smeltSlots -= 1D;
                    made++;
                }
            }
            else {
                CraftOrder.SlotMatcher[] matchers = order.buildSlotMatchers(step.level);
                while (made < crafts && budget >= craftTime) {
                    if (!takeAll(sources, matchers)) break;
                    budget -= craftTime;
                    made++;
                }
            }
            if (made <= 0) {
                step.note(SimulationStep.id(order.result.getItem()), "nothing (ingredients, fuel or time)");
                continue;
            }
            step.note(SimulationStep.id(order.result.getItem()), made * perCraft);
            ItemStack result = order.result.copyWithCount(made * perCraft);
            int stored = target.add(result);
            // no room: what does not fit stays in the workshop
            if (stored < result.getCount() && workshop != null && target != workshop) workshop.add(result.copyWithCount(result.getCount() - stored));
            if (order.mode == CraftOrder.Mode.ONCE) produced.putInt(order.uuid.toString(), produced.getInt(order.uuid.toString()) + made * perCraft);
        }
        if (!produced.isEmpty()) step.area.pending.put("Produced", produced);
        step.data.setDirty();
    }

    /** Ticks of one craft by the morale, like the CraftsmanWorkGoal. */
    private static int craftTicks(float morale) {
        List<? extends Integer> ticks = WorkersServerConfig.CraftsmanMoraleTicks.get();
        int index = morale >= 80 ? 0 : morale >= 60 ? 1 : morale >= 40 ? 2 : morale >= 20 ? 3 : 4;
        return index < ticks.size() ? ticks.get(index) : 8;
    }

    private static int count(List<StockEntry> sources, Item item) {
        int count = 0;
        for (StockEntry source : sources) count += source.count(item);
        return count;
    }

    /** One item per slot of the grid, all or none. */
    private static boolean takeAll(List<StockEntry> sources, CraftOrder.SlotMatcher[] matchers) {
        Map<Item, Integer> need = new HashMap<>();
        for (CraftOrder.SlotMatcher matcher : matchers) {
            if (matcher == null) continue;
            Item item = find(sources, matcher, need);
            if (item == null) return false;
            need.merge(item, 1, Integer::sum);
        }
        for (Map.Entry<Item, Integer> entry : need.entrySet()) take(sources, entry.getKey(), entry.getValue());
        return true;
    }

    @Nullable
    private static Item takeMatching(List<StockEntry> sources, CraftOrder.SlotMatcher matcher) {
        Item item = find(sources, matcher, Map.of());
        if (item != null) take(sources, item, 1);
        return item;
    }

    /** An item for the slot that is still there after what is planned already. */
    @Nullable
    private static Item find(List<StockEntry> sources, CraftOrder.SlotMatcher matcher, Map<Item, Integer> planned) {
        Set<Item> seen = new HashSet<>();
        for (StockEntry source : sources) {
            for (Item item : source.allItems()) {
                if (!seen.add(item)) continue;
                if (!matcher.test(new ItemStack(item))) continue;
                if (count(sources, item) > planned.getOrDefault(item, 0)) return item;
            }
        }
        return null;
    }

    private static void take(List<StockEntry> sources, Item item, int amount) {
        int left = amount;
        for (StockEntry source : sources) {
            if (left <= 0) break;
            left -= source.take(item, left);
        }
    }

    /** Fuel for one item: an eighth coal, or two thirds of a plank, by chance. */
    private static boolean takeFuel(List<StockEntry> sources, SimulationStep step) {
        for (StockEntry source : sources) {
            for (Item item : source.allItems()) {
                ItemStack stack = new ItemStack(item);
                if (stack.is(ItemTags.COALS)) {
                    if (step.random.nextInt(8) == 0) source.take(item, 1);
                    return true;
                }
            }
        }
        for (StockEntry source : sources) {
            for (Item item : source.allItems()) {
                ItemStack stack = new ItemStack(item);
                if (stack.is(ItemTags.PLANKS) || stack.is(ItemTags.LOGS_THAT_BURN)) {
                    if (step.random.nextInt(3) < 2) source.take(item, 1);
                    return true;
                }
            }
        }
        return false;
    }

    private static void giveBack(@Nullable StockEntry target, ItemStack stack) {
        if (target != null && !stack.isEmpty()) target.add(stack.copyWithCount(1));
    }

    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        WorkshopArea workshop = (WorkshopArea) area;
        CompoundTag produced = pending.getCompound("Produced");
        if (produced.isEmpty()) return true;
        for (CraftOrder order : workshop.getOrders()) {
            int made = produced.getInt(order.uuid.toString());
            if (made > 0) order.produced = Math.min(order.amount, order.produced + made);
        }
        workshop.onOrdersChanged(true);
        return true;
    }
}
