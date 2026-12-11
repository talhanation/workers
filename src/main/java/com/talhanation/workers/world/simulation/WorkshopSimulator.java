package com.talhanation.workers.world.simulation;

import com.talhanation.workers.WorkshopEvent;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.WorkshopArea;
import com.talhanation.workers.world.CraftOrder;
import com.talhanation.workers.world.simulation.SimulationData.StockEntry;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraftforge.common.MinecraftForge;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Workshop, order by order and furnace by furnace, only with a craftsman like online. When the workshop stops (its
 * chunk stops ticking, or no player near) the orders and every furnace are read (its slots, how long it still burns,
 * how far the item in it is). While away the furnaces smelt on (vanilla times, a blast furnace twice as fast and
 * burning its fuel twice as fast) and the craftsman works in rounds like online: the finished output of a smelting
 * order out of the furnaces, round robin over the orders that can be made: a crafting order is crafted at the table
 * (the time of his morale per item), a smelting order goes into a free furnace with the fuel for it (coal, planks,
 * logs; a blast furnace only what it can smelt into the product). Ingredients from the workshop and, with "use
 * storage", from the storage; the products go to the storage (else into the workshop), what a recipe gives back
 * (buckets) into the workshop. When the workshop ticks again the furnaces get their contents, the orders their
 * count; an order that got done is done like online (event, a Governor order goes).
 */
public class WorkshopSimulator implements AreaSimulator {
    /** {@code CraftsmanWorkGoal}: he plans every 200 ticks. */
    private static final long ROUND = 200L;
    /** Ticks for one craft beside the crafting itself: fetching the ingredients, walking to the table. */
    private static final double CRAFT_OVERHEAD = 40D;
    /** Ticks to load a furnace. */
    private static final double LOAD_TICKS = 40D;
    /** {@code CraftsmanWorkGoal}: fuel in a furnace at most. */
    private static final int MAX_FURNACE_FUEL = 16;
    private static final List<TagKey<Item>> FUEL_TAGS = List.of(ItemTags.COALS, ItemTags.PLANKS, ItemTags.LOGS_THAT_BURN);

    @Override
    public String id() {
        return "workshop";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof WorkshopArea;
    }

    // ------------------------------------------------------------------ snapshot

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        WorkshopArea workshop = (WorkshopArea) area;
        if (!workshop.hasMinimumSetup() || workshop.getOrders().isEmpty()) return null;
        ListTag furnaces = new ListTag();
        for (Map.Entry<BlockPos, AbstractFurnaceBlockEntity> entry : workshop.getAllFurnaces().entrySet()) {
            if (entry.getValue() == null || entry.getValue().isRemoved()) continue;
            furnaces.add(SimFurnace.read(entry.getKey(), entry.getValue()));
        }
        CompoundTag tag = new CompoundTag();
        tag.put("Orders", CraftOrder.listToNbt(workshop.getOrders()));
        tag.put("Furnaces", furnaces);
        tag.putBoolean("UseStorage", workshop.getUseStorage());
        tag.putLong("Clock", 0L);
        return tag;
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> craftsmen = step.workers("craftsman");
        if (craftsmen.isEmpty()) return;
        CompoundTag state = step.area.state;
        StockEntry workshop = step.data.stocks.get(step.area.id);
        boolean useStorage = state.getBoolean("UseStorage");
        // the furnaces' output goes where the first craftsman puts his work
        List<StockEntry> firstTargets = targets(useStorage ? step.areaStorages(craftsmen.get(0)) : List.of(), workshop);
        ServerLevel level = step.level;

        List<CraftOrder> orders = CraftOrder.listFromNbt(state.getCompound("Orders"));
        ListTag furnaces = state.getList("Furnaces", Tag.TAG_COMPOUND);
        CompoundTag pending = step.area.pending;
        CompoundTag produced = pending.getCompound("Produced");

        // the time of each craftsman in this step (the offline efficiency is the share of it), in rounds like online:
        // in a round each works for himself, with his morale, his storage; the furnaces smelt once per round
        double[] left = new double[craftsmen.size()];
        double most = 0D;
        for (int c = 0; c < left.length; c++) {
            left[c] = step.workTicks(craftsmen.get(c)) * step.efficiency;
            most = Math.max(most, left[c]);
        }
        long time = state.getLong("Clock") + (long) Math.min(most, step.ticks * step.efficiency);
        int next = state.getInt("Next");
        Map<Item, Integer> made = new HashMap<>();
        int crafts = 0, loaded = 0;
        while (time >= ROUND) {
            time -= ROUND;

            // the furnaces smelt, the finished output of an order comes out
            Map<Item, Integer> smelted = new HashMap<>();
            for (int i = 0; i < furnaces.size(); i++) SimFurnace.smelt(level, furnaces.getCompound(i), ROUND, recipe -> true, smelted);
            for (int i = 0; i < furnaces.size(); i++) {
                CompoundTag furnace = furnaces.getCompound(i);
                ItemStack output = SimFurnace.output(furnace);
                CraftOrder order = output.isEmpty() ? null : smeltOrderFor(orders, output);
                if (order == null) continue;
                if (firstTargets.isEmpty()) continue;
                int stored = store(firstTargets, output.copy());
                if (stored <= 0) continue;
                output.shrink(stored);
                SimFurnace.setOutput(furnace, output);
                count(order, produced, stored);
                made.merge(output.getItem(), stored, Integer::sum);
            }

            for (int c = 0; c < craftsmen.size(); c++) {
                if (left[c] < ROUND) continue;
                WorkerEntry craftsman = craftsmen.get(c);
                // the storages around the workshop that let him in, nearest first
                List<StockEntry> storages = useStorage ? step.areaStorages(craftsman) : List.of();
                List<StockEntry> sources = new ArrayList<>();
                if (workshop != null) sources.add(workshop);
                sources.addAll(storages);
                if (sources.isEmpty()) continue;
                List<StockEntry> targets = targets(storages, workshop);
                StockEntry leftovers = workshop != null ? workshop : storages.get(0);
                double craftTime = craftTicks(craftsman.morale) + CRAFT_OVERHEAD;
                left[c] -= ROUND;
                double budget = ROUND;

                // round robin over the orders that can be made, as long as his time in this round goes
                boolean progress = true;
                while (progress && budget > 0) {
                    progress = false;
                    for (int n = 0; n < orders.size() && budget > 0; n++) {
                        int index = (next + n) % Math.max(1, orders.size());
                        CraftOrder order = orders.get(index);
                        int wanted = wanted(order, produced, sources, furnaces, level);
                        if (wanted <= 0) continue;
                        if (order.type == CraftOrder.OrderType.SMELTING) {
                            if (budget < LOAD_TICKS) continue;
                            int put = loadFurnace(level, order, wanted, furnaces, sources);
                            if (put <= 0) continue;
                            budget -= LOAD_TICKS;
                            loaded += put;
                        }
                        else {
                            if (budget < craftTime) continue;
                            ItemStack result = craftOnce(level, order, sources, leftovers);
                            if (result.isEmpty()) continue;
                            budget -= craftTime;
                            int stored = store(targets, result);
                            count(order, produced, stored);
                            made.merge(result.getItem(), stored, Integer::sum);
                            crafts++;
                        }
                        next = index + 1;
                        progress = true;
                    }
                }
                // what he did not need of this round (nothing left to make): the time is his again
                left[c] += budget;
            }
        }
        // the time they did not need goes to their other areas
        for (int c = 0; c < left.length && step.efficiency > 0D; c++) step.giveBack(craftsmen.get(c), left[c] / step.efficiency);
        state.putLong("Clock", time);
        state.putInt("Next", next);
        step.data.setDirty();

        pending.put("Produced", produced);
        pending.put("Furnaces", furnaces.copy());
        SimulationLog.track(step, craftsmen, 0D);
        CompoundTag madeTag = pending.getCompound("Made");
        made.forEach((item, amount) -> madeTag.putInt(SimulationStep.id(item), madeTag.getInt(SimulationStep.id(item)) + amount));
        pending.put("Made", madeTag);

        made.forEach((item, amount) -> step.note(SimulationStep.id(item), amount));
        step.note("crafts", crafts);
        step.note("intoFurnaces", loaded);
    }

    /** Ticks of one craft by the morale, like {@code CraftsmanEntity.getTicksPerItem}. */
    private static int craftTicks(float morale) {
        List<? extends Integer> ticks = WorkersServerConfig.CraftsmanMoraleTicks.get();
        int index = morale >= 80 ? 0 : morale >= 60 ? 1 : morale >= 40 ? 2 : morale >= 20 ? 3 : 4;
        if (ticks == null || ticks.isEmpty()) return 1;
        return Math.max(1, ticks.get(Math.min(index, ticks.size() - 1)));
    }

    /** What the order still wants: the rest of a ONCE order, a STOCK order up to its amount (what is in the furnaces counts). */
    private static int wanted(CraftOrder order, CompoundTag produced, List<StockEntry> sources, ListTag furnaces, ServerLevel level) {
        if (!order.enabled || order.result.isEmpty() || order.getRecipe(level) == null) return 0;
        int have = order.mode == CraftOrder.Mode.STOCK
                ? count(sources, order.result.getItem())
                : order.produced + produced.getInt(order.uuid.toString());
        int inFurnaces = 0;
        if (order.type == CraftOrder.OrderType.SMELTING) {
            CraftOrder.SlotMatcher input = order.buildSlotMatchers(level)[0];
            for (int i = 0; i < furnaces.size(); i++) {
                CompoundTag furnace = furnaces.getCompound(i);
                ItemStack in = SimFurnace.input(furnace);
                ItemStack out = SimFurnace.output(furnace);
                if (input != null && !in.isEmpty() && input.test(in)) inFurnaces += in.getCount() * Math.max(1, order.result.getCount());
                if (!out.isEmpty() && ItemStack.isSameItemSameTags(out, order.result)) inFurnaces += out.getCount();
            }
        }
        return order.amount - have - inFurnaces;
    }

    private static void count(CraftOrder order, CompoundTag produced, int amount) {
        if (amount <= 0) return;
        String key = order.uuid.toString();
        produced.putInt(key, produced.getInt(key) + amount);
    }

    /** The smelting order the furnace output belongs to: not finished ones first. */
    @Nullable
    private static CraftOrder smeltOrderFor(List<CraftOrder> orders, ItemStack output) {
        CraftOrder fallback = null;
        for (CraftOrder order : orders) {
            if (order.type != CraftOrder.OrderType.SMELTING || !ItemStack.isSameItemSameTags(order.result, output)) continue;
            if (!order.isTargetReached()) return order;
            if (fallback == null) fallback = order;
        }
        return fallback;
    }

    /** Where his work goes: the storages one after the other when one is full, then the workshop. */
    private static List<StockEntry> targets(List<StockEntry> storages, @Nullable StockEntry workshop) {
        List<StockEntry> list = new ArrayList<>(storages);
        if (workshop != null) list.add(workshop);
        return list;
    }

    /** Into the targets one after the other. @return how many went somewhere */
    private static int store(List<StockEntry> targets, ItemStack stack) {
        int stored = 0;
        for (StockEntry target : targets) {
            if (stored >= stack.getCount()) break;
            stored += target.add(stack.copyWithCount(stack.getCount() - stored));
        }
        return stored;
    }

    /** One craft of the order: one item per slot of the grid from the sources (exact slots first). @return the result, empty if something is missing */
    private static ItemStack craftOnce(ServerLevel level, CraftOrder order, List<StockEntry> sources, @Nullable StockEntry leftovers) {
        Recipe<?> recipe = order.getRecipe(level);
        if (!(recipe instanceof CraftingRecipe)) return ItemStack.EMPTY;
        CraftOrder.SlotMatcher[] matchers = order.buildSlotMatchers(level);
        Map<Item, Integer> need = new HashMap<>();
        for (int pass = 0; pass < 2; pass++) {
            for (CraftOrder.SlotMatcher matcher : matchers) {
                if (matcher == null || matcher.isExact() != (pass == 0)) continue;
                Item item = find(sources, matcher, need);
                if (item == null) return ItemStack.EMPTY;
                need.merge(item, 1, Integer::sum);
            }
        }
        for (Map.Entry<Item, Integer> entry : need.entrySet()) {
            take(sources, entry.getKey(), entry.getValue());
            // what the recipe gives back (a bucket of milk gives the bucket)
            ItemStack remainder = new ItemStack(entry.getKey()).getCraftingRemainingItem();
            if (!remainder.isEmpty() && leftovers != null) leftovers.add(remainder.copyWithCount(entry.getValue()));
        }
        return order.result.copy();
    }

    /**
     * A smelting order into a furnace that is free or already smelts it, with the fuel for it, like {@code
     * CraftsmanWorkGoal.evaluateSmelting}: a blast furnace first if it can smelt the item into the product.
     * @return items put in
     */
    private static int loadFurnace(ServerLevel level, CraftOrder order, int wanted, ListTag furnaces, List<StockEntry> sources) {
        CraftOrder.SlotMatcher input = order.buildSlotMatchers(level)[0];
        if (input == null) return 0;
        CompoundTag chosen = null;
        int capacity = 0;
        boolean chosenBlast = false;
        Item inputItem = null;
        for (int i = 0; i < furnaces.size(); i++) {
            CompoundTag furnace = furnaces.getCompound(i);
            int kind = furnace.getInt("Kind");
            if (kind == SimFurnace.SMOKER) continue;
            ItemStack in = SimFurnace.input(furnace);
            ItemStack out = SimFurnace.output(furnace);
            if (!out.isEmpty() && !ItemStack.isSameItemSameTags(out, order.result)) continue;
            if (!in.isEmpty() && !input.test(in)) continue;
            Item item = !in.isEmpty() ? in.getItem() : find(sources, input, Map.of());
            if (item == null) continue;
            // only where the furnace makes the product of this order of it
            SimFurnace.Cooking recipe = SimFurnace.cooking(level, item, kind);
            if (recipe == null || !ItemStack.isSameItem(recipe.result(), order.result)) continue;
            int space = in.isEmpty() ? new ItemStack(item).getMaxStackSize() : in.getMaxStackSize() - in.getCount();
            if (space <= 0) continue;
            boolean blast = kind == SimFurnace.BLAST;
            if (chosen == null || (blast && !chosenBlast) || (blast == chosenBlast && space > capacity)) {
                chosen = furnace;
                capacity = space;
                chosenBlast = blast;
                inputItem = item;
            }
        }
        if (chosen == null) return 0;

        int perOutput = Math.max(1, order.result.getCount());
        int amount = Math.min(capacity, (wanted + perOutput - 1) / perOutput);
        amount = Math.min(amount, count(sources, inputItem));
        if (amount <= 0) return 0;

        // fuel for the batch: what burns and lies in it counts, more of it or else coal, planks, logs
        int kind = chosen.getInt("Kind");
        SimFurnace.Cooking recipe = SimFurnace.cooking(level, inputItem, kind);
        ItemStack in = SimFurnace.input(chosen);
        int required = (in.getCount() + amount) * recipe.ticks() - SimFurnace.fuelLeft(chosen);
        ItemStack fuel = SimFurnace.fuel(chosen);
        if (required > 0) {
            Item fuelItem = fuel.isEmpty() ? chooseFuel(sources) : fuel.getItem();
            int burn = fuelItem == null ? 0 : SimFurnace.burnTicks(new ItemStack(fuelItem), kind);
            if (burn > 0) {
                int room = Math.max(0, Math.min(new ItemStack(fuelItem).getMaxStackSize(), MAX_FURNACE_FUEL) - fuel.getCount());
                int fuelAmount = Math.min(room, (required + burn - 1) / burn);
                fuelAmount = take(sources, fuelItem, fuelAmount);
                if (fuelAmount > 0) {
                    if (fuel.isEmpty()) fuel = new ItemStack(fuelItem, fuelAmount);
                    else fuel.grow(fuelAmount);
                    SimFurnace.setFuel(chosen, fuel);
                }
            }
            // only as much as the fuel cooks
            amount = Math.min(amount, Math.max(0, SimFurnace.fuelLeft(chosen) / recipe.ticks() - in.getCount()));
            if (amount <= 0) return 0;
        }
        amount = take(sources, inputItem, amount);
        if (amount <= 0) return 0;
        if (in.isEmpty()) in = new ItemStack(inputItem, amount);
        else in.grow(amount);
        SimFurnace.setInput(chosen, in);
        return amount;
    }

    /** Coal and charcoal, then planks, then logs: of each kind the one there is most of. */
    @Nullable
    private static Item chooseFuel(List<StockEntry> sources) {
        for (TagKey<Item> tag : FUEL_TAGS) {
            Item best = null;
            int bestCount = 0;
            for (StockEntry source : sources) {
                for (Item item : source.allItems()) {
                    ItemStack stack = new ItemStack(item);
                    if (!stack.is(tag) || SimFurnace.burnTicks(stack, SimFurnace.FURNACE) <= 0) continue;
                    int amount = count(sources, item);
                    if (amount > bestCount) {
                        bestCount = amount;
                        best = item;
                    }
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    private static int count(List<StockEntry> sources, Item item) {
        int count = 0;
        for (StockEntry source : sources) count += source.count(item);
        return count;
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

    /** Takes from the workshop first, then the storage. @return how many were taken */
    private static int take(List<StockEntry> sources, Item item, int amount) {
        int left = amount;
        for (StockEntry source : sources) {
            if (left <= 0) break;
            left -= source.take(item, left);
        }
        return amount - left;
    }

    // ------------------------------------------------------------------ apply

    /**
     * The furnaces get their contents, the orders their count. An order that got done is done like online: the
     * event, a ONCE order of the Governor goes.
     */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        WorkshopArea workshop = (WorkshopArea) area;
        int furnacesSet = 0;
        ListTag furnaces = pending.getList("Furnaces", Tag.TAG_COMPOUND);
        for (int i = 0; i < furnaces.size(); i++) {
            if (SimFurnace.write(level, furnaces.getCompound(i))) furnacesSet++;
        }

        CompoundTag produced = pending.getCompound("Produced");
        List<CraftOrder> done = new ArrayList<>();
        for (CraftOrder order : workshop.getOrders()) {
            int made = produced.getInt(order.uuid.toString());
            if (made <= 0) continue;
            boolean before = order.isTargetReached();
            order.produced = order.mode == CraftOrder.Mode.ONCE ? Math.min(order.amount, order.produced + made) : order.produced + made;
            if (order.mode == CraftOrder.Mode.STOCK) order.stock += made;
            if (!before && order.mode == CraftOrder.Mode.ONCE && order.isTargetReached()) done.add(order);
        }
        for (CraftOrder order : done) {
            order.status = CraftOrder.Status.DONE;
            order.missing.clear();
            MinecraftForge.EVENT_BUS.post(new WorkshopEvent.OrderCompleted(workshop, order));
            if (order.isGovernorOrder()) workshop.removeOrder(order.uuid);
        }
        workshop.onOrdersChanged(true);

        SimulationLog.info("workshop {}: {} furnaces set, {} orders done", area.getUUID(), furnacesSet, done.size());
        SimulationLog.report(area, pending, level, "workshop",
                "made: " + items(pending.getCompound("Made")),
                String.format(Locale.ROOT, "%d orders done", done.size()));
        return true;
    }

    private static String items(CompoundTag tag) {
        if (tag.isEmpty()) return "-";
        StringJoiner joiner = new StringJoiner(", ");
        for (String key : tag.getAllKeys()) joiner.add(tag.getInt(key) + "x " + key.replace("minecraft:", ""));
        return joiner.toString();
    }
}
