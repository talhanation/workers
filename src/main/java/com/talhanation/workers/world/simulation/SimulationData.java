package com.talhanation.workers.world.simulation;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraftforge.registries.ForgeRegistries;

import javax.annotation.Nullable;
import java.util.*;

/**
 * The files of the offline simulation (see {@link WorkersSimulation}): one per work area, per worker and per stock
 * (the chests of a storage, workshop or kitchen). A file holds what was there when the entity ticked last and what
 * was done to it since then. The changes are put into the real entity the next time it ticks.
 */
public class SimulationData extends SavedData {
    private static final String DATA_NAME = "workers_simulation";

    public final Map<UUID, AreaEntry> areas = new HashMap<>();
    public final Map<UUID, WorkerEntry> workers = new HashMap<>();
    public final Map<UUID, StockEntry> stocks = new HashMap<>();
    /**
     * Sum of the randomTickSpeed of every server tick. The difference between two times is how many random ticks
     * (per 4096 blocks) happened in between, also when the gamerule was changed in the meantime.
     */
    public double randomTickClock;

    public static SimulationData get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(SimulationData::load, SimulationData::new, DATA_NAME);
    }

    public void forget(UUID id) {
        boolean removed = areas.remove(id) != null;
        removed |= workers.remove(id) != null;
        removed |= stocks.remove(id) != null;
        if (removed) setDirty();
    }

    // ------------------------------------------------------------------ entries

    /** What every file has: where the entity is, whose it is and when it ticked. */
    public abstract static class Entry {
        public final UUID id;
        public String kind = "";
        public ResourceLocation dimension = new ResourceLocation("minecraft", "overworld");
        public BlockPos pos = BlockPos.ZERO;
        @Nullable public UUID owner;
        public String team = "";
        /** Game time (overworld) of the last tick of the entity. */
        public long lastTick;
        /** Game time (overworld) when a player was near the last time. */
        public long lastVisit;

        protected Entry(UUID id) {
            this.id = id;
        }

        protected void saveBase(CompoundTag tag) {
            tag.putUUID("Id", id);
            tag.putString("Kind", kind);
            tag.putString("Dimension", dimension.toString());
            tag.put("Pos", NbtUtils.writeBlockPos(pos));
            if (owner != null) tag.putUUID("Owner", owner);
            tag.putString("Team", team);
            tag.putLong("LastTick", lastTick);
            tag.putLong("LastVisit", lastVisit);
        }

        protected void loadBase(CompoundTag tag) {
            kind = tag.getString("Kind");
            dimension = new ResourceLocation(tag.getString("Dimension"));
            pos = NbtUtils.readBlockPos(tag.getCompound("Pos"));
            owner = tag.hasUUID("Owner") ? tag.getUUID("Owner") : null;
            team = tag.getString("Team");
            lastTick = tag.getLong("LastTick");
            lastVisit = tag.getLong("LastVisit");
        }
    }

    /** A work area: its state for the simulator and the changes still to be put into the world. */
    public static class AreaEntry extends Entry {
        /** Game time (overworld) up to which the area is simulated. */
        public long lastStep;
        /** {@link #randomTickClock} at {@link #lastStep}, -1 = not known (older save). */
        public double lastStepClock = -1D;
        /** Written by the simulator from the ticking area. */
        public CompoundTag state = new CompoundTag();
        /** Done out of the world, put into the area when it ticks again. Empty = nothing to do. */
        public CompoundTag pending = new CompoundTag();
        /** The area lets workers of its team (faction) work here, not only the owner's. */
        public boolean teamAccess;

        public AreaEntry(UUID id) {
            super(id);
        }

        CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            saveBase(tag);
            tag.putLong("LastStep", lastStep);
            tag.putDouble("LastStepClock", lastStepClock);
            tag.put("State", state);
            tag.put("Pending", pending);
            tag.putBoolean("TeamAccess", teamAccess);
            return tag;
        }

        static AreaEntry load(CompoundTag tag) {
            AreaEntry entry = new AreaEntry(tag.getUUID("Id"));
            entry.loadBase(tag);
            entry.lastStep = tag.getLong("LastStep");
            entry.lastStepClock = tag.contains("LastStepClock") ? tag.getDouble("LastStepClock") : -1D;
            entry.state = tag.getCompound("State");
            entry.pending = tag.getCompound("Pending");
            // older save: not known until the area ticks again, the team may work there like before
            entry.teamAccess = !tag.contains("TeamAccess") || tag.getBoolean("TeamAccess");
            return entry;
        }
    }

    /**
     * A worker as he was when he ticked the last time: his tool and the items he carries (slots 6 and up).
     * The simulation works on these copies; what changed is kept apart and put into the worker when he ticks.
     */
    public static class WorkerEntry extends Entry {
        /** Index of the {@code StorageArea.StorageType} of the worker, -1 = none. */
        public int storageType = -1;
        @Nullable public UUID lastStorage;
        public final List<UUID> areas = new ArrayList<>();
        public ItemStack mainHand = ItemStack.EMPTY;
        public final List<ItemStack> inventory = new ArrayList<>();
        public float morale = 100F;
        /** Game time (overworld) when he started to tick again after he was away. */
        public long activeSince;
        /** Ticks of work he had left over at one of his areas, his next area gets them (one step at most). */
        public double spare;
        /** Without an assignment: the areas he worked at lately -> game time of the last visit, the newest last. */
        public final Map<UUID, Long> visited = new LinkedHashMap<>();

        // changes for the real worker
        /** Tool item -> damage on the first such tool he has. */
        public final Map<Item, Integer> damage = new HashMap<>();
        public final List<ItemStack> added = new ArrayList<>();
        public final Map<Item, Integer> removed = new HashMap<>();
        /** A tool from the storage that went into his empty hand (no room in his inventory). */
        public ItemStack handAdded = ItemStack.EMPTY;

        public WorkerEntry(UUID id) {
            super(id);
        }

        public boolean hasPending() {
            return !damage.isEmpty() || !added.isEmpty() || !removed.isEmpty() || !handAdded.isEmpty();
        }

        public void clearPending() {
            damage.clear();
            added.clear();
            removed.clear();
            handAdded = ItemStack.EMPTY;
        }

        CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            saveBase(tag);
            tag.putInt("StorageType", storageType);
            if (lastStorage != null) tag.putUUID("LastStorage", lastStorage);
            ListTag list = new ListTag();
            for (UUID area : areas) list.add(NbtUtils.createUUID(area));
            tag.put("Areas", list);
            tag.put("MainHand", mainHand.save(new CompoundTag()));
            tag.put("Inventory", saveStacks(inventory));
            // the empty slots are not saved: their number, so there is room in them after a restart too
            tag.putInt("InventorySize", inventory.size());
            tag.putFloat("Morale", morale);
            tag.putLong("ActiveSince", activeSince);
            tag.putDouble("Spare", spare);
            ListTag visitedList = new ListTag();
            for (Map.Entry<UUID, Long> visit : visited.entrySet()) {
                CompoundTag visitTag = new CompoundTag();
                visitTag.putUUID("Id", visit.getKey());
                visitTag.putLong("Time", visit.getValue());
                visitedList.add(visitTag);
            }
            tag.put("Visited", visitedList);
            tag.put("Damage", saveCounts(damage));
            tag.put("Added", saveStacks(added));
            tag.put("Removed", saveCounts(removed));
            if (!handAdded.isEmpty()) tag.put("HandAdded", handAdded.save(new CompoundTag()));
            return tag;
        }

        static WorkerEntry load(CompoundTag tag) {
            WorkerEntry entry = new WorkerEntry(tag.getUUID("Id"));
            entry.loadBase(tag);
            entry.storageType = tag.getInt("StorageType");
            entry.lastStorage = tag.hasUUID("LastStorage") ? tag.getUUID("LastStorage") : null;
            for (Tag area : tag.getList("Areas", Tag.TAG_INT_ARRAY)) entry.areas.add(NbtUtils.loadUUID(area));
            entry.mainHand = ItemStack.of(tag.getCompound("MainHand"));
            entry.inventory.addAll(loadStacks(tag.getList("Inventory", Tag.TAG_COMPOUND)));
            while (entry.inventory.size() < tag.getInt("InventorySize")) entry.inventory.add(ItemStack.EMPTY);
            entry.morale = tag.getFloat("Morale");
            entry.activeSince = tag.getLong("ActiveSince");
            entry.spare = tag.getDouble("Spare");
            for (Tag visit : tag.getList("Visited", Tag.TAG_COMPOUND)) {
                CompoundTag visitTag = (CompoundTag) visit;
                if (visitTag.hasUUID("Id")) entry.visited.put(visitTag.getUUID("Id"), visitTag.getLong("Time"));
            }
            entry.damage.putAll(loadCounts(tag.getList("Damage", Tag.TAG_COMPOUND)));
            entry.added.addAll(loadStacks(tag.getList("Added", Tag.TAG_COMPOUND)));
            entry.removed.putAll(loadCounts(tag.getList("Removed", Tag.TAG_COMPOUND)));
            entry.handAdded = ItemStack.of(tag.getCompound("HandAdded"));
            return entry;
        }
    }

    /**
     * The chests of a storage, workshop or kitchen: what was in them when the area ticked the last time and what
     * the simulation put in or took out since then.
     */
    public static class StockEntry extends Entry {
        /** Storage: mask of the allowed worker types. */
        public int typeMask;
        public boolean teamAccess;
        /** Item -> {count, slots}. */
        public final Map<Item, int[]> items = new HashMap<>();
        public int freeSlots;

        public final List<ItemStack> added = new ArrayList<>();
        public final Map<Item, Integer> removed = new HashMap<>();

        public StockEntry(UUID id) {
            super(id);
        }

        public boolean hasPending() {
            return !added.isEmpty() || !removed.isEmpty();
        }

        public void clearPending() {
            added.clear();
            removed.clear();
        }

        /** How many of the item are in the stock now, with what the simulation put in and took out. */
        public int count(Item item) {
            int[] entry = items.get(item);
            int count = entry == null ? 0 : entry[0];
            for (ItemStack stack : added) if (stack.is(item)) count += stack.getCount();
            return Math.max(0, count - removed.getOrDefault(item, 0));
        }

        /** All items that are in the stock now. */
        public Set<Item> allItems() {
            Set<Item> set = new HashSet<>(items.keySet());
            for (ItemStack stack : added) set.add(stack.getItem());
            set.removeIf(item -> count(item) <= 0);
            return set;
        }

        /** Room for the item: the rest of its stacks and the free slots. Taking out frees no slot (to be safe). */
        public int space(ItemStack stack) {
            int max = Math.max(1, stack.getMaxStackSize());
            int count = count(stack.getItem());
            int[] entry = items.get(stack.getItem());
            int slots = Math.max(entry == null ? 0 : entry[1], (count + max - 1) / max);
            return Math.max(0, slots * max - count) + Math.max(0, freeSlots - extraSlots()) * max;
        }

        /** Slots the added items take beyond the slots their item had already. */
        private int extraSlots() {
            Map<Item, Integer> perItem = new HashMap<>();
            for (ItemStack stack : added) perItem.merge(stack.getItem(), stack.getCount(), Integer::sum);
            int extra = 0;
            for (Map.Entry<Item, Integer> e : perItem.entrySet()) {
                int max = Math.max(1, new ItemStack(e.getKey()).getMaxStackSize());
                int[] entry = items.get(e.getKey());
                int slotsBefore = entry == null ? 0 : entry[1];
                int countNow = count(e.getKey());
                extra += Math.max(0, (countNow + max - 1) / max - slotsBefore);
            }
            return extra;
        }

        /** Puts as much of the stack in as there is room. @return how many went in */
        public int add(ItemStack stack) {
            int amount = Math.min(stack.getCount(), space(stack));
            if (amount <= 0) return 0;
            mergeInto(added, stack.copyWithCount(amount));
            int stillRemoved = removed.getOrDefault(stack.getItem(), 0);
            if (stillRemoved > 0 && stack.getTag() == null) {
                int cancel = Math.min(stillRemoved, amount);
                // taken out and put back: nothing to do in the world for that part
                if (stillRemoved - cancel <= 0) removed.remove(stack.getItem());
                else removed.put(stack.getItem(), stillRemoved - cancel);
                shrinkAdded(stack.getItem(), cancel);
            }
            return amount;
        }

        /** Takes up to the amount of the item. @return how many were taken */
        public int take(Item item, int amount) {
            int taken = Math.min(amount, count(item));
            if (taken <= 0) return 0;
            // first from what the simulation put in, then from the chests
            int fromAdded = shrinkAdded(item, taken);
            if (taken - fromAdded > 0) removed.merge(item, taken - fromAdded, Integer::sum);
            return taken;
        }

        private int shrinkAdded(Item item, int amount) {
            int left = amount;
            Iterator<ItemStack> iterator = added.iterator();
            while (iterator.hasNext() && left > 0) {
                ItemStack stack = iterator.next();
                if (!stack.is(item)) continue;
                int shrink = Math.min(left, stack.getCount());
                stack.shrink(shrink);
                left -= shrink;
                if (stack.isEmpty()) iterator.remove();
            }
            return amount - left;
        }

        CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            saveBase(tag);
            tag.putInt("TypeMask", typeMask);
            tag.putBoolean("TeamAccess", teamAccess);
            ListTag list = new ListTag();
            for (Map.Entry<Item, int[]> entry : items.entrySet()) {
                ResourceLocation key = ForgeRegistries.ITEMS.getKey(entry.getKey());
                if (key == null) continue;
                CompoundTag item = new CompoundTag();
                item.putString("Item", key.toString());
                item.putInt("Count", entry.getValue()[0]);
                item.putInt("Slots", entry.getValue()[1]);
                list.add(item);
            }
            tag.put("Items", list);
            tag.putInt("FreeSlots", freeSlots);
            tag.put("Added", saveStacks(added));
            tag.put("Removed", saveCounts(removed));
            return tag;
        }

        static StockEntry load(CompoundTag tag) {
            StockEntry entry = new StockEntry(tag.getUUID("Id"));
            entry.loadBase(tag);
            entry.typeMask = tag.getInt("TypeMask");
            entry.teamAccess = tag.getBoolean("TeamAccess");
            for (Tag t : tag.getList("Items", Tag.TAG_COMPOUND)) {
                CompoundTag item = (CompoundTag) t;
                Item value = ForgeRegistries.ITEMS.getValue(new ResourceLocation(item.getString("Item")));
                if (value != null) entry.items.put(value, new int[]{item.getInt("Count"), item.getInt("Slots")});
            }
            entry.freeSlots = tag.getInt("FreeSlots");
            entry.added.addAll(loadStacks(tag.getList("Added", Tag.TAG_COMPOUND)));
            entry.removed.putAll(loadCounts(tag.getList("Removed", Tag.TAG_COMPOUND)));
            return entry;
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Adds the stack to the list, to a stack of the same item if there is one. */
    public static void mergeInto(List<ItemStack> list, ItemStack stack) {
        if (stack.isEmpty()) return;
        for (ItemStack other : list) {
            if (ItemStack.isSameItemSameTags(other, stack)) {
                other.grow(stack.getCount());
                return;
            }
        }
        list.add(stack.copy());
    }

    static ListTag saveStacks(List<ItemStack> stacks) {
        ListTag list = new ListTag();
        for (ItemStack stack : stacks) {
            if (stack.isEmpty()) continue;
            CompoundTag tag = stack.save(new CompoundTag());
            // more than a byte: the count is saved apart
            tag.putInt("Amount", stack.getCount());
            list.add(tag);
        }
        return list;
    }

    static List<ItemStack> loadStacks(ListTag list) {
        List<ItemStack> stacks = new ArrayList<>();
        for (Tag t : list) {
            CompoundTag tag = (CompoundTag) t;
            ItemStack stack = ItemStack.of(tag);
            if (stack.isEmpty()) continue;
            if (tag.contains("Amount")) stack.setCount(tag.getInt("Amount"));
            stacks.add(stack);
        }
        return stacks;
    }

    static ListTag saveCounts(Map<Item, Integer> counts) {
        ListTag list = new ListTag();
        for (Map.Entry<Item, Integer> entry : counts.entrySet()) {
            ResourceLocation key = ForgeRegistries.ITEMS.getKey(entry.getKey());
            if (key == null || entry.getValue() <= 0) continue;
            CompoundTag tag = new CompoundTag();
            tag.putString("Item", key.toString());
            tag.putInt("Count", entry.getValue());
            list.add(tag);
        }
        return list;
    }

    static Map<Item, Integer> loadCounts(ListTag list) {
        Map<Item, Integer> counts = new HashMap<>();
        for (Tag t : list) {
            CompoundTag tag = (CompoundTag) t;
            Item item = ForgeRegistries.ITEMS.getValue(new ResourceLocation(tag.getString("Item")));
            if (item != null) counts.merge(item, tag.getInt("Count"), Integer::sum);
        }
        return counts;
    }

    // ------------------------------------------------------------------ save

    @Override
    public CompoundTag save(CompoundTag tag) {
        ListTag areaList = new ListTag();
        for (AreaEntry entry : areas.values()) areaList.add(entry.save());
        tag.put("Areas", areaList);
        ListTag workerList = new ListTag();
        for (WorkerEntry entry : workers.values()) workerList.add(entry.save());
        tag.put("Workers", workerList);
        ListTag stockList = new ListTag();
        for (StockEntry entry : stocks.values()) stockList.add(entry.save());
        tag.put("Stocks", stockList);
        tag.putDouble("RandomTickClock", randomTickClock);
        return tag;
    }

    public static SimulationData load(CompoundTag tag) {
        SimulationData data = new SimulationData();
        data.randomTickClock = tag.getDouble("RandomTickClock");
        for (Tag t : tag.getList("Areas", Tag.TAG_COMPOUND)) {
            AreaEntry entry = AreaEntry.load((CompoundTag) t);
            data.areas.put(entry.id, entry);
        }
        for (Tag t : tag.getList("Workers", Tag.TAG_COMPOUND)) {
            WorkerEntry entry = WorkerEntry.load((CompoundTag) t);
            data.workers.put(entry.id, entry);
        }
        for (Tag t : tag.getList("Stocks", Tag.TAG_COMPOUND)) {
            StockEntry entry = StockEntry.load((CompoundTag) t);
            data.stocks.put(entry.id, entry);
        }
        return data;
    }
}
