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
    /** Per worker: the storages he brings his things to, and the ones he takes from (these and his other ones). */
    private final Map<UUID, List<StockEntry>> storages = new HashMap<>();
    private final Map<UUID, List<StockEntry>> sources = new HashMap<>();
    private final Map<UUID, List<StockEntry>> areaStorages = new HashMap<>();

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

    /** {@link #workTicks} of the workers in this step, worked out once. */
    private final Map<WorkerEntry, Double> granted = new HashMap<>();

    /**
     * Ticks the worker has for this area in this step: a farmer with six fields has a sixth for each (areas that
     * are gone do not count), and what he had left over at his other areas.
     */
    public double workTicks(WorkerEntry worker) {
        return granted.computeIfAbsent(worker, w -> {
            int areas = areaCount(w);
            double spare = areas > 1 ? w.spare : 0D;
            w.spare = 0D;
            return (double) ticks / Math.max(1, areas) + spare;
        });
    }

    private int areaCount(WorkerEntry worker) {
        int count = 0;
        for (UUID id : worker.areas) if (data.areas.containsKey(id)) count++;
        return count;
    }

    /**
     * Ticks the worker did not need here (nothing left to do, waiting for material): the next step of one of his
     * other areas gets them, at most one step long. A worker with one area keeps nothing.
     */
    public void giveBack(WorkerEntry worker, double unused) {
        if (unused <= 0D || areaCount(worker) <= 1) return;
        worker.spare = Math.min(worker.spare + unused, (double) ticks);
    }

    public Crew crew(List<WorkerEntry> workers, double factor) {
        return new Crew(workers, factor);
    }

    /**
     * The workers of an area one after the other, each with his own time: a job is done by the one whose turn it
     * is, with his tools, his items and his storage. Who has no time left hands over to the next.
     */
    public final class Crew {
        private final List<WorkerEntry> members;
        private final double[] left;
        private final double factor;
        private int current;

        private Crew(List<WorkerEntry> members, double factor) {
            this.members = members;
            this.factor = factor;
            this.left = new double[members.size()];
            for (int i = 0; i < left.length; i++) left[i] = workTicks(members.get(i)) * factor;
        }

        public boolean isEmpty() {
            return members.isEmpty();
        }

        /** Whose turn it is (the first with time left), null if nobody has time left. */
        @Nullable
        public WorkerEntry peek() {
            for (int n = 0; n < left.length; n++) {
                int i = (current + n) % left.length;
                if (left[i] > 0D) return members.get(i);
            }
            return null;
        }

        /** The worker who does a job of so many ticks now, the time is his. Null if nobody has that much left. */
        @Nullable
        public WorkerEntry take(double cost) {
            for (int n = 0; n < left.length; n++) {
                int i = (current + n) % left.length;
                if (left[i] < cost) continue;
                left[i] -= cost;
                current = i;
                return members.get(i);
            }
            return null;
        }

        /** The job did not happen (no material): he gets the time back. */
        public void refund(WorkerEntry worker, double cost) {
            int i = members.indexOf(worker);
            if (i >= 0) left[i] += cost;
        }

        public boolean hasTime(double cost) {
            for (double time : left) if (time >= cost) return true;
            return false;
        }

        /** Time of all of them that is left. */
        public double left() {
            double sum = 0D;
            for (double time : left) sum += time;
            return sum;
        }

        /** What they did not need goes to their other areas. */
        public void giveBack() {
            for (int i = 0; i < left.length; i++) {
                SimulationStep.this.giveBack(members.get(i), left[i] / (factor <= 0D ? 1D : factor));
                left[i] = 0D;
            }
        }
    }

    /**
     * Mean random ticks one block got in this step, with the randomTickSpeed of every tick of it (it may have been
     * changed in the meantime). Steps capped at the days after the last visit count only their share of the time.
     */
    public double randomTicksPerBlock() {
        if (area.lastStepClock < 0D) return ticks * Growth.randomTicksPerTick(level); // older save: the rule of now
        long span = server.overworld().getGameTime() - area.lastStep;
        double delta = data.randomTickClock - area.lastStepClock;
        if (span <= 0L || delta <= 0D) return 0D;
        return delta * Math.min(1D, (double) ticks / span) / 4096D;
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

    /** The storage he goes to first (the one he used last, else the nearest for his job), null if there is none. */
    @Nullable
    public StockEntry storage(WorkerEntry worker) {
        List<StockEntry> list = storages(worker);
        return list.isEmpty() ? null : list.get(0);
    }

    /** The storages he brings his things to, in his order: when one is full he goes on to the next. */
    public List<StockEntry> storages(WorkerEntry worker) {
        return storages.computeIfAbsent(worker.id, id -> WorkersSimulation.findStorages(server, data, worker, false));
    }

    /** The storages he takes from: the ones for his job first, then the other ones of his owner or his team. */
    public List<StockEntry> sources(WorkerEntry worker) {
        return sources.computeIfAbsent(worker.id, id -> WorkersSimulation.findStorages(server, data, worker, true));
    }

    /** The storages around this area (kitchen, workshop) he may use for his job, nearest to it first. */
    public List<StockEntry> areaStorages(WorkerEntry worker) {
        return areaStorages.computeIfAbsent(worker.id, id -> WorkersSimulation.findStoragesAt(server, data, worker, area));
    }

    /** Into the storages of the worker one after the other, the rest into his inventory. @return how many were stored */
    public int store(WorkerEntry worker, ItemStack stack) {
        if (stack.isEmpty()) return 0;
        int stored = 0;
        for (StockEntry storage : storages(worker)) {
            if (stored >= stack.getCount()) break;
            stored += storage.add(stack.copyWithCount(stack.getCount() - stored));
        }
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
        for (StockEntry storage : sources(worker)) count += storage.count(item);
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
        for (StockEntry storage : sources(worker)) {
            if (left <= 0) break;
            left -= storage.take(item, left);
        }
        if (amount - left > 0) logTaken.merge(item, amount - left, Integer::sum);
        data.setDirty();
        return amount - left;
    }

    /** An item the worker or his storage has that matches, null if there is none. */
    @Nullable
    public Item findAvailable(WorkerEntry worker, Predicate<ItemStack> predicate) {
        for (ItemStack slot : worker.inventory) if (!slot.isEmpty() && predicate.test(slot)) return slot.getItem();
        for (StockEntry storage : sources(worker)) {
            for (Item item : storage.allItems()) if (storage.count(item) > 0 && predicate.test(new ItemStack(item))) return item;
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
     * The tool the worker would use; without one a spare from his storages, like GetNeededItemsFromStorage would
     * fetch it. Null if there is none anywhere.
     */
    @Nullable
    public ItemStack toolOrFetch(WorkerEntry worker, Predicate<ItemStack> isTool) {
        ItemStack tool = tool(worker, isTool);
        if (tool != null) return tool;
        StockEntry storage = null;
        Item spare = null;
        for (StockEntry source : sources(worker)) {
            for (Item item : source.allItems()) {
                if (source.count(item) > 0 && isTool.test(new ItemStack(item))) {
                    storage = source;
                    spare = item;
                    break;
                }
            }
            if (spare != null) break;
        }
        if (spare == null || storage.take(spare, 1) <= 0) return null;
        logTaken.merge(spare, 1, Integer::sum);
        if (addToWorker(worker, new ItemStack(spare)) > 0) return tool(worker, isTool);
        // his bag is full (what he caught or harvested): the tool goes into his empty hand, like he takes it to work
        if (worker.mainHand.isEmpty() && worker.handAdded.isEmpty()) {
            worker.mainHand = new ItemStack(spare);
            worker.handAdded = worker.mainHand.copy();
            data.setDirty();
            return worker.mainHand;
        }
        storage.add(new ItemStack(spare)); // no room for it: it stays in the storage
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
            ItemStack tool = toolOrFetch(worker, isTool);
            if (tool == null) break;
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
        if (!worker.handAdded.isEmpty() && worker.handAdded.is(item)) {
            worker.handAdded = ItemStack.EMPTY;
            return true;
        }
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
