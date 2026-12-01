package com.talhanation.workers.world.simulation;

import com.talhanation.workers.world.simulation.SimulationData.AreaEntry;
import com.talhanation.workers.world.simulation.SimulationData.StockEntry;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** One step of an area: the time, the workers and what they can take and store. */
public class SimulationStep {
    /** A drop table is rolled at most this often per step; more harvests get the average. */
    private static final int MAX_ROLLS = 64;

    public final MinecraftServer server;
    public final ServerLevel level;
    public final SimulationData data;
    public final AreaEntry area;
    public final List<WorkerEntry> workers;
    /** Ticks of this step. */
    public final long ticks;
    public final double efficiency;
    public final RandomSource random;
    private final Map<UUID, Optional<StockEntry>> storages = new HashMap<>();

    // for the log (SimulationLog): what this step stored, took, could not store and used of the tools
    public final Map<Item, Integer> logStored = new LinkedHashMap<>();
    public final Map<Item, Integer> logTaken = new LinkedHashMap<>();
    public final Map<Item, Integer> logLost = new LinkedHashMap<>();
    public final Map<Item, Integer> logToolUses = new LinkedHashMap<>();
    public final Map<Item, Integer> logToolBroken = new LinkedHashMap<>();
    private final StringJoiner notes = new StringJoiner(", ");

    public SimulationStep(MinecraftServer server, ServerLevel level, SimulationData data, AreaEntry area,
                          List<WorkerEntry> workers, long ticks, double efficiency) {
        this.server = server;
        this.level = level;
        this.data = data;
        this.area = area;
        this.workers = workers;
        this.ticks = ticks;
        this.efficiency = efficiency;
        this.random = level.getRandom();
    }

    /** The workers of the given kind, e.g. "farmer". */
    public List<WorkerEntry> workers(String kind) {
        List<WorkerEntry> list = new ArrayList<>();
        for (WorkerEntry worker : workers) if (worker.kind.equals(kind)) list.add(worker);
        return list;
    }

    /** Ticks the worker has for this area in this step: a farmer with six fields has a sixth for each. */
    public double workTicks(WorkerEntry worker) {
        return (double) ticks / Math.max(1, worker.areas.size());
    }

    /** A value for the log line of this step, e.g. note("harvests", 12). */
    public void note(String key, Object value) {
        notes.add(key + "=" + value);
    }

    public String notes() {
        return notes.length() == 0 ? "-" : notes.toString();
    }

    /** Rounds by chance: 2.3 becomes 3 in 30 % of the steps. */
    public int round(double value) {
        if (value <= 0) return 0;
        int whole = (int) Math.floor(value);
        return whole + (random.nextDouble() < value - whole ? 1 : 0);
    }

    // ------------------------------------------------------------------ items

    @Nullable
    public StockEntry storage(WorkerEntry worker) {
        return storages.computeIfAbsent(worker.id, id -> Optional.ofNullable(WorkersSimulation.findStorage(data, worker))).orElse(null);
    }

    /** Into the storage of the worker, the rest into his inventory. @return how many were stored */
    public int store(WorkerEntry worker, ItemStack stack) {
        if (stack.isEmpty()) return 0;
        int stored = 0;
        StockEntry storage = storage(worker);
        if (storage != null) stored = storage.add(stack);
        if (stored < stack.getCount()) stored += addToWorker(worker, stack.copyWithCount(stack.getCount() - stored));
        if (stored > 0) logStored.merge(stack.getItem(), stored, Integer::sum);
        if (stored < stack.getCount()) logLost.merge(stack.getItem(), stack.getCount() - stored, Integer::sum);
        data.setDirty();
        return stored;
    }

    public void storeAll(WorkerEntry worker, Map<Item, Integer> items) {
        for (Map.Entry<Item, Integer> entry : items.entrySet()) {
            int left = entry.getValue();
            int max = new ItemStack(entry.getKey()).getMaxStackSize();
            while (left > 0) {
                int amount = Math.min(left, max);
                int stored = store(worker, new ItemStack(entry.getKey(), amount));
                left -= amount;
                if (stored < amount) break; // no room: the rest is not made
            }
        }
    }

    /** Into the inventory of the worker (copy), as far as there is room. */
    public int addToWorker(WorkerEntry worker, ItemStack stack) {
        int left = stack.getCount();
        for (ItemStack slot : worker.inventory) {
            if (left <= 0) break;
            if (!slot.isEmpty() && ItemStack.isSameItemSameTags(slot, stack)) {
                int add = Math.min(left, slot.getMaxStackSize() - slot.getCount());
                slot.grow(add);
                left -= add;
            }
        }
        for (int i = 0; i < worker.inventory.size() && left > 0; i++) {
            if (!worker.inventory.get(i).isEmpty()) continue;
            int add = Math.min(left, stack.getMaxStackSize());
            worker.inventory.set(i, stack.copyWithCount(add));
            left -= add;
        }
        int added = stack.getCount() - left;
        if (added > 0) SimulationData.mergeInto(worker.added, stack.copyWithCount(added));
        return added;
    }

    /** How many of the item the worker has and his storage has. */
    public int available(WorkerEntry worker, Item item) {
        int count = 0;
        for (ItemStack slot : worker.inventory) if (slot.is(item)) count += slot.getCount();
        StockEntry storage = storage(worker);
        if (storage != null) count += storage.count(item);
        return count;
    }

    /** Takes the item, from the worker first, then from his storage. @return how many were taken */
    public int take(WorkerEntry worker, Item item, int amount) {
        int left = amount;
        for (ItemStack slot : worker.inventory) {
            if (left <= 0) break;
            if (!slot.is(item)) continue;
            int shrink = Math.min(left, slot.getCount());
            slot.shrink(shrink);
            left -= shrink;
            worker.removed.merge(item, shrink, Integer::sum);
        }
        StockEntry storage = storage(worker);
        if (left > 0 && storage != null) left -= storage.take(item, left);
        if (amount - left > 0) logTaken.merge(item, amount - left, Integer::sum);
        data.setDirty();
        return amount - left;
    }

    /** An item the worker or his storage has that matches, null if there is none. */
    @Nullable
    public Item findAvailable(WorkerEntry worker, Predicate<ItemStack> predicate) {
        for (ItemStack slot : worker.inventory) if (!slot.isEmpty() && predicate.test(slot)) return slot.getItem();
        StockEntry storage = storage(worker);
        if (storage != null) {
            for (Item item : storage.allItems()) if (predicate.test(new ItemStack(item))) return item;
        }
        return null;
    }

    // ------------------------------------------------------------------ tools

    /** The tool the worker would use: in his hand, else in his inventory. Null if he has none. */
    @Nullable
    public ItemStack tool(WorkerEntry worker, Predicate<ItemStack> isTool) {
        if (!worker.mainHand.isEmpty() && isTool.test(worker.mainHand)) return worker.mainHand;
        for (ItemStack slot : worker.inventory) if (!slot.isEmpty() && isTool.test(slot)) return slot;
        return null;
    }

    /**
     * Uses the tool of the worker that often (one damage each, Unbreaking counts). A broken tool is replaced from
     * his inventory or his storage, like he would fetch one.
     * @return how often the tool could be used, less than asked when he ran out of tools
     */
    public int useTool(WorkerEntry worker, Predicate<ItemStack> isTool, int uses) {
        int done = 0;
        while (done < uses) {
            ItemStack tool = tool(worker, isTool);
            if (tool == null) {
                // a spare from the storage, like GetNeededItemsFromStorage would fetch it
                StockEntry storage = storage(worker);
                Item spare = null;
                if (storage != null) {
                    for (Item item : storage.allItems()) if (isTool.test(new ItemStack(item))) { spare = item; break; }
                }
                if (spare == null || storage.take(spare, 1) <= 0) break;
                logTaken.merge(spare, 1, Integer::sum);
                if (addToWorker(worker, new ItemStack(spare)) <= 0) {
                    storage.add(new ItemStack(spare)); // no room for it: it stays in the storage
                    break;
                }
                continue;
            }
            if (!tool.isDamageableItem()) return uses;

            Item item = tool.getItem();
            while (done < uses) {
                done++;
                logToolUses.merge(item, 1, Integer::sum);
                if (tool.hurt(1, random, null)) {
                    logToolBroken.merge(item, 1, Integer::sum);
                    // broken: out of the inventory, its damage does not matter any more
                    if (tool == worker.mainHand) worker.mainHand = ItemStack.EMPTY;
                    else {
                        for (int i = 0; i < worker.inventory.size(); i++) {
                            if (worker.inventory.get(i) == tool) worker.inventory.set(i, ItemStack.EMPTY);
                        }
                    }
                    worker.removed.merge(item, 1, Integer::sum);
                    worker.damage.remove(item);
                    // the copy of a tool that came from the storage is in "added": out of there instead
                    if (cancelAdded(worker, item)) worker.removed.merge(item, -1, Integer::sum);
                    worker.removed.values().removeIf(count -> count <= 0);
                    break;
                }
                worker.damage.merge(item, 1, Integer::sum);
            }
        }
        data.setDirty();
        return done;
    }

    private static boolean cancelAdded(WorkerEntry worker, Item item) {
        for (Iterator<ItemStack> iterator = worker.added.iterator(); iterator.hasNext(); ) {
            ItemStack stack = iterator.next();
            if (!stack.is(item)) continue;
            stack.shrink(1);
            if (stack.isEmpty()) iterator.remove();
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ drops

    /** Rolls a drop table for n harvests: up to {@link #MAX_ROLLS} real rolls, scaled to n. */
    public Map<Item, Integer> roll(int n, Supplier<List<ItemStack>> drops) {
        Map<Item, Integer> total = new HashMap<>();
        if (n <= 0) return total;
        int rolls = Math.min(n, MAX_ROLLS);
        Map<Item, Integer> rolled = new HashMap<>();
        for (int i = 0; i < rolls; i++) {
            for (ItemStack stack : drops.get()) {
                if (!stack.isEmpty()) rolled.merge(stack.getItem(), stack.getCount(), Integer::sum);
            }
        }
        double scale = (double) n / rolls;
        for (Map.Entry<Item, Integer> entry : rolled.entrySet()) {
            int amount = round(entry.getValue() * scale);
            if (amount > 0) total.put(entry.getKey(), amount);
        }
        return total;
    }

    /** Takes the given amount of the item out of the drops, as far as they have it. @return how many */
    public static int takeFrom(Map<Item, Integer> drops, Item item, int amount) {
        int have = drops.getOrDefault(item, 0);
        int taken = Math.min(have, amount);
        if (have - taken <= 0) drops.remove(item);
        else drops.put(item, have - taken);
        return taken;
    }

    @Nullable
    public static Item item(String id) {
        Item item = ForgeRegistries.ITEMS.getValue(new net.minecraft.resources.ResourceLocation(id));
        return item == null || item == net.minecraft.world.item.Items.AIR ? null : item;
    }

    public static String id(Item item) {
        net.minecraft.resources.ResourceLocation key = ForgeRegistries.ITEMS.getKey(item);
        return key == null ? "minecraft:air" : key.toString();
    }
}
