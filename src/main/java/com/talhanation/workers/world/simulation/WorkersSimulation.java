package com.talhanation.workers.world.simulation;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.KitchenArea;
import com.talhanation.workers.entities.workarea.StorageArea;
import com.talhanation.workers.entities.workarea.WorkshopArea;
import com.talhanation.workers.world.WorkAreaIndex;
import com.talhanation.workers.world.simulation.SimulationData.AreaEntry;
import com.talhanation.workers.world.simulation.SimulationData.StockEntry;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.Containers;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Offline simulation of the workers. A work area and its worker that do not tick (nobody is near, or their chunks
 * are unloaded) go on working as numbers: every {@link #STEP} ticks their {@link AreaSimulator} works out what
 * they would have done in that time, at most {@code SimulationEfficiency} of it, from what is there (plants,
 * animals, blocks, tools). Items go into the stock of the storage of the worker, or into his inventory.
 * <p>
 * Nothing of the world is read or written while they are away. Every entity has a file in the
 * {@link SimulationData}: the area its state, the worker his tool and items, a storage the items in its chests.
 * The changes of the simulation are kept in these files and put into the real entity when it ticks again.
 * <ul>
 *     <li>Only an area with a worker works. Areas without a worker are just not simulated.</li>
 *     <li>At most {@code SimulationMaxDays} days after a player was near the last time.</li>
 *     <li>The step of the time since the last step is done when the area ticks again, so no time is lost.</li>
 * </ul>
 */
public final class WorkersSimulation {
    /** Ticks between two steps of an area that does not tick: 3 minutes. */
    public static final long STEP = 3600L;
    /** An entity that did not tick for this long counts as away. It reports every 20 ticks while it ticks. */
    public static final long INACTIVE = 100L;
    /** A player this close counts as a visit. */
    private static final double VISIT_RANGE = 128.0D;
    /** Areas stepped per server tick at most, the others wait a second. */
    private static final int STEPS_PER_TICK = 8;
    /** Ticks between two copies of the state of a ticking area or stock. */
    private static final int SNAPSHOT_INTERVAL = 1200;
    private static final int WORKER_SNAPSHOT_INTERVAL = 100;
    /** Areas whose state changed (e.g. new orders): copied again on their next tick. */
    private static final Set<UUID> SNAPSHOT_DUE = new HashSet<>();
    /** Last reason of isBusy, logged only when it changes. */
    @Nullable
    private static String lastBusyReason;

    private WorkersSimulation() {
    }

    public static boolean isEnabled() {
        return WorkersServerConfig.WorkersSimulation.get();
    }

    public static double getEfficiency() {
        return WorkersServerConfig.SimulationEfficiency.get();
    }

    /** Ticks after the last visit of a player in which an area still works. */
    public static long getMaxAway() {
        return WorkersServerConfig.SimulationMaxDays.get() * 24000L;
    }

    private static long now(MinecraftServer server) {
        return server.overworld().getGameTime();
    }

    // ------------------------------------------------------------------ hooks of the entities

    /** Every 20 ticks of a ticking work area (server). */
    public static void onAreaTick(AbstractWorkAreaEntity area) {
        if (!(area.level() instanceof ServerLevel level) || !isEnabled()) return;
        MinecraftServer server = level.getServer();
        SimulationData data = SimulationData.get(server);
        long now = now(server);
        boolean visited = level.getNearestPlayer(area.getX(), area.getY(), area.getZ(), VISIT_RANGE, false) != null;

        String stockKind = stockKind(area);
        if (stockKind != null) syncStock(level, data, area, stockKind, now, visited);

        AreaSimulator simulator = AreaSimulator.of(area);
        if (simulator == null) return;

        AreaEntry entry = data.areas.get(area.getUUID());
        boolean created = entry == null;
        if (created) {
            entry = new AreaEntry(area.getUUID());
            entry.lastTick = now;
            entry.lastStep = now;
            entry.lastVisit = now;
            data.areas.put(entry.id, entry);
        }
        entry.kind = simulator.id();
        fillBase(entry, level, area.getOnPos(), area.getPlayerUUID(), area.getTeamStringID());

        boolean wasAway = !created && now - entry.lastTick > INACTIVE;
        // the time since the last step, before anything of the real area is used again
        if (wasAway) {
            SimulationLog.info("area {} {} at {} ticks again after {} ticks away", entry.kind, entry.id, entry.pos.toShortString(), now - entry.lastTick);
            simulate(server, data, entry, now);
        }
        entry.lastTick = now;
        entry.lastStep = now;
        if (visited) entry.lastVisit = now;

        if (!simulator.ready(area)) {
            data.setDirty();
            return;
        }
        boolean snapshot = SNAPSHOT_DUE.remove(area.getUUID()) | created || wasAway || isSnapshotTick(area, simulator.snapshotInterval());
        if (!entry.pending.isEmpty()) {
            try {
                String booked = SimulationLog.enabled() ? describe(entry.pending) : "";
                if (simulator.apply(area, entry.pending, level)) {
                    SimulationLog.info("area {} {} booked into the world: {}", entry.kind, entry.id, booked);
                    entry.pending = new CompoundTag();
                    snapshot = true; // what is in the world now
                }
                else {
                    SimulationLog.info("area {} {} booked a part, more next time: {}", entry.kind, entry.id, booked);
                    snapshot = false;
                }
            } catch (RuntimeException e) {
                WorkersMain.LOGGER.error("Workers: could not put the simulation into area {}", area.getUUID(), e);
                entry.pending = new CompoundTag();
            }
        }
        if (snapshot) {
            try {
                CompoundTag state = simulator.snapshot(area, level);
                entry.state = state != null ? state : new CompoundTag();
                if (wasAway || created) SimulationLog.info("area {} {} read: {}", entry.kind, entry.id, state == null ? "nothing to simulate" : describe(entry.state));
            } catch (RuntimeException e) {
                WorkersMain.LOGGER.error("Workers: could not read area {} for the simulation", area.getUUID(), e);
            }
        }
        data.setDirty();
    }

    /** Every 20 ticks of a ticking worker (server). */
    public static void onWorkerTick(AbstractWorkerEntity worker) {
        if (!(worker.level() instanceof ServerLevel level) || !isEnabled()) return;
        MinecraftServer server = level.getServer();
        SimulationData data = SimulationData.get(server);
        long now = now(server);

        WorkerEntry entry = data.workers.get(worker.getUUID());
        boolean created = entry == null;
        if (created) {
            entry = new WorkerEntry(worker.getUUID());
            entry.lastTick = now;
            entry.lastVisit = now;
            entry.activeSince = now;
            data.workers.put(entry.id, entry);
        }
        entry.kind = workerKind(worker);
        fillBase(entry, level, worker.blockPosition(), worker.getOwnerUUID(), worker.getTeam() != null ? worker.getTeam().getName() : "");
        StorageArea.StorageType type = StorageArea.typeOf(worker);
        entry.storageType = type != null ? type.getIndex() : -1;
        entry.lastStorage = worker.lastStorage;
        entry.morale = worker.getMorale();

        List<UUID> areas = worker.getAssignedWorkAreas();
        if (!areas.isEmpty()) {
            entry.areas.clear();
            entry.areas.addAll(areas);
        }
        else if (worker.getCurrentWorkArea() != null) {
            entry.areas.clear();
            entry.areas.add(worker.getCurrentWorkArea().getUUID());
        }

        boolean wasAway = !created && now - entry.lastTick > INACTIVE;
        if (wasAway) {
            entry.activeSince = now;
            // hunger, meals, morale and pay of the time away, like after a journey of Recruits
            long away = Math.min(now - entry.lastTick, getMaxAway());
            SimulationLog.info("worker {} {} ticks again after {} ticks away, catching up {} ticks (hunger, morale, pay)", entry.kind, entry.id, now - entry.lastTick, away);
            worker.catchUpAwayTime(away);
        }
        entry.lastTick = now;
        if (level.getNearestPlayer(worker, VISIT_RANGE) != null) entry.lastVisit = now;

        if (entry.hasPending()) {
            applyWorker(worker, entry);
            copyWorker(worker, entry);
        }
        else if (created || wasAway || worker.tickCount % WORKER_SNAPSHOT_INTERVAL < 20) {
            copyWorker(worker, entry);
        }
        data.setDirty();
    }

    /**
     * Something the simulation reads changed (e.g. the orders of a workshop): the area is copied again on its
     * next tick, so it does not work with the old state when it is unloaded right after.
     */
    public static void onStateChanged(AbstractWorkAreaEntity area) {
        if (!area.level().isClientSide()) SNAPSHOT_DUE.add(area.getUUID());
    }

    /**
     * Books what the simulation did into the loaded areas now, without waiting for their next tick. The Governor
     * calls this before he plans: right after his claim was loaded he counts the real chests already.
     */
    public static void flushLoaded(ServerLevel level) {
        if (!isEnabled()) return;
        SimulationData data = SimulationData.get(level.getServer());
        long now = now(level.getServer());
        Set<UUID> ids = new HashSet<>();
        for (StockEntry stock : data.stocks.values()) if (stock.hasPending() || now - stock.lastTick > INACTIVE) ids.add(stock.id);
        for (AreaEntry area : data.areas.values()) if (!area.pending.isEmpty() || now - area.lastTick > INACTIVE) ids.add(area.id);
        WorkAreaIndex index = WorkAreaIndex.get(level);
        for (UUID id : ids) {
            AbstractWorkAreaEntity area = index.get(id);
            // only areas that tick anyway: a loaded area far away that does not tick goes on as simulation
            if (area != null && !area.isRemoved() && level.isPositionEntityTicking(area.blockPosition())) onAreaTick(area);
        }
    }

    /**
     * True while something of the simulation in these chunks still has to go into the world: an area, a worker or
     * a storage there has open changes, or a loaded area has not ticked since it came back. The daily term of the
     * Governor keeps the claim loaded until then.
     */
    public static boolean isBusy(ServerLevel level, Collection<ChunkPos> chunks) {
        if (!isEnabled()) return false;
        SimulationData data = SimulationData.get(level.getServer());
        long now = now(level.getServer());
        Set<Long> inClaim = new HashSet<>();
        for (ChunkPos chunk : chunks) inClaim.add(chunk.toLong());
        ResourceLocation dimension = level.dimension().location();
        WorkAreaIndex index = WorkAreaIndex.get(level);

        String reason = null;
        for (AreaEntry area : data.areas.values()) {
            if (reason != null) break;
            if (!inside(area, dimension, inClaim)) continue;
            if (!area.pending.isEmpty()) reason = "area " + area.kind + " " + area.id + " has changes to book";
            else if (now - area.lastTick > INACTIVE && index.get(area.id) != null) reason = "area " + area.kind + " " + area.id + " did not tick yet";
        }
        for (StockEntry stock : data.stocks.values()) {
            if (reason == null && inside(stock, dimension, inClaim) && stock.hasPending()) reason = stock.kind + " " + stock.id + " has items to book";
        }
        for (WorkerEntry worker : data.workers.values()) {
            if (reason == null && inside(worker, dimension, inClaim) && worker.hasPending() && level.getEntity(worker.id) != null) {
                reason = "worker " + worker.kind + " " + worker.id + " has items to book";
            }
        }
        if (!Objects.equals(reason, lastBusyReason)) {
            SimulationLog.info("daily term: {}", reason == null ? "everything booked" : "waits, " + reason);
            lastBusyReason = reason;
        }
        return reason != null;
    }

    private static boolean inside(SimulationData.Entry entry, ResourceLocation dimension, Set<Long> chunks) {
        return entry.dimension.equals(dimension) && chunks.contains(ChunkPos.asLong(entry.pos.getX() >> 4, entry.pos.getZ() >> 4));
    }

    /** The entity is gone for good (killed, removed by the player, a finished build). */
    public static void forget(Entity entity) {
        if (!(entity.level() instanceof ServerLevel level)) return;
        SimulationData.get(level.getServer()).forget(entity.getUUID());
    }

    /** Short form of a tag for the log: arrays as their length, the rest as it is. */
    private static String describe(CompoundTag tag) {
        StringJoiner joiner = new StringJoiner(", ");
        for (String key : tag.getAllKeys()) {
            net.minecraft.nbt.Tag value = tag.get(key);
            if (value instanceof net.minecraft.nbt.LongArrayTag array) joiner.add(key + "=" + array.size() + " blocks");
            else if (value instanceof net.minecraft.nbt.IntArrayTag array) joiner.add(key + "=" + array.size());
            else if (value instanceof net.minecraft.nbt.ListTag list) joiner.add(key + "=" + list.size() + " entries");
            else if (value instanceof CompoundTag compound && compound.size() > 4) joiner.add(key + "={" + compound.size() + " keys}");
            else joiner.add(key + "=" + value);
        }
        return joiner.length() == 0 ? "-" : joiner.toString();
    }

    private static boolean isSnapshotTick(Entity entity, int interval) {
        // spread over the interval, not all areas in the same tick
        int offset = Math.floorMod(entity.getUUID().hashCode(), interval / 20) * 20;
        return Math.floorMod(entity.tickCount - offset, interval) < 20;
    }

    private static void fillBase(SimulationData.Entry entry, ServerLevel level, BlockPos pos, @Nullable UUID owner, @Nullable String team) {
        entry.dimension = level.dimension().location();
        entry.pos = pos.immutable();
        entry.owner = owner;
        entry.team = team != null ? team : "";
    }

    // ------------------------------------------------------------------ steps

    public static class Events {
        @SubscribeEvent
        public void onServerTick(TickEvent.ServerTickEvent event) {
            if (event.phase != TickEvent.Phase.END) return;
            MinecraftServer server = event.getServer();
            if (server == null || server.getTickCount() % 20 != 0 || !isEnabled()) return;
            tick(server);
        }
    }

    /** Steps the areas that are away and due, the longest waiting first. */
    private static void tick(MinecraftServer server) {
        SimulationData data = SimulationData.get(server);
        if (data.areas.isEmpty()) return;
        long now = now(server);

        List<AreaEntry> due = new ArrayList<>();
        for (AreaEntry entry : data.areas.values()) {
            if (now - entry.lastTick > INACTIVE && now - entry.lastStep >= STEP) due.add(entry);
        }
        if (due.isEmpty()) return;
        due.sort(Comparator.comparingLong(entry -> entry.lastStep));
        for (int i = 0; i < due.size() && i < STEPS_PER_TICK; i++) simulate(server, data, due.get(i), now);
    }

    /** Works out what happened at the area from its last step to now. */
    private static void simulate(MinecraftServer server, SimulationData data, AreaEntry entry, long now) {
        long end = Math.min(now, entry.lastVisit + getMaxAway());
        long ticks = end - entry.lastStep;
        AreaSimulator simulator = AreaSimulator.byId(entry.kind);
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, entry.dimension));
        if (level == null) return; // try again when the dimension is there

        List<WorkerEntry> workers = workersOf(data, entry, now);
        if (ticks > 0 && simulator != null && !entry.state.isEmpty() && !workers.isEmpty()) {
            SimulationStep step = new SimulationStep(server, level, data, entry, workers, ticks, getEfficiency());
            try {
                simulator.step(step);
            } catch (RuntimeException e) {
                WorkersMain.LOGGER.error("Workers: simulation of area {} failed", entry.id, e);
            }
            if (SimulationLog.enabled()) {
                StringJoiner kinds = new StringJoiner(", ");
                for (WorkerEntry worker : workers) kinds.add(worker.kind + " " + worker.id);
                SimulationLog.info("step {} {} at {}: {} ticks, workers [{}] | {} | stored: {} | taken: {} | no room: {} | tool uses: {} | broken: {}",
                        entry.kind, entry.id, entry.pos.toShortString(), ticks, kinds, step.notes(),
                        SimulationLog.items(step.logStored), SimulationLog.items(step.logTaken), SimulationLog.items(step.logLost),
                        SimulationLog.items(step.logToolUses), SimulationLog.items(step.logToolBroken));
            }
        }
        else if (SimulationLog.enabled()) {
            String reason = ticks <= 0 ? "more than " + WorkersServerConfig.SimulationMaxDays.get() + " days without a visit"
                    : simulator == null ? "no simulator" : entry.state.isEmpty() ? "nothing to simulate there" : "no worker away";
            SimulationLog.info("step {} {} at {}: skipped, {}", entry.kind, entry.id, entry.pos.toShortString(), reason);
        }
        // without a worker nothing happens, and that time is not made up later
        entry.lastStep = now;
        data.setDirty();
    }

    /** The workers of the area that were away since its last step. */
    private static List<WorkerEntry> workersOf(SimulationData data, AreaEntry area, long now) {
        List<WorkerEntry> list = new ArrayList<>();
        for (WorkerEntry worker : data.workers.values()) {
            if (!worker.areas.contains(area.id) || !worker.dimension.equals(area.dimension)) continue;
            boolean away = now - worker.lastTick > INACTIVE || worker.activeSince > area.lastStep;
            if (away) list.add(worker);
        }
        return list;
    }

    // ------------------------------------------------------------------ workers

    /** Kind of the worker as the simulators know it, the entity name without "_entity". */
    public static String workerKind(AbstractWorkerEntity worker) {
        String name = worker.getClass().getSimpleName();
        if (name.endsWith("Entity")) name = name.substring(0, name.length() - "Entity".length());
        return name.toLowerCase(Locale.ROOT);
    }

    private static void copyWorker(AbstractWorkerEntity worker, WorkerEntry entry) {
        entry.mainHand = worker.getMainHandItem().copy();
        entry.inventory.clear();
        for (int i = 6; i < worker.getInventory().getContainerSize(); i++) {
            entry.inventory.add(worker.getInventory().getItem(i).copy());
        }
    }

    /** Puts what the simulation did into the real worker: broken tools out, new items in, damage on the tools. */
    private static void applyWorker(AbstractWorkerEntity worker, WorkerEntry entry) {
        SimulationLog.info("worker {} {} booked: removed {} | added {} | tool damage {}", entry.kind, entry.id,
                SimulationLog.items(entry.removed), SimulationLog.stacks(entry.added), SimulationLog.items(entry.damage));
        for (Map.Entry<Item, Integer> removed : entry.removed.entrySet()) {
            int left = removed.getValue();
            for (int i = 6; i < worker.getInventory().getContainerSize() && left > 0; i++) {
                ItemStack stack = worker.getInventory().getItem(i);
                if (!stack.is(removed.getKey())) continue;
                int shrink = Math.min(left, stack.getCount());
                stack.shrink(shrink);
                left -= shrink;
            }
            ItemStack hand = worker.getMainHandItem();
            if (left > 0 && hand.is(removed.getKey())) {
                int shrink = Math.min(left, hand.getCount());
                hand.shrink(shrink);
                if (hand.isEmpty()) worker.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            }
        }
        for (ItemStack stack : entry.added) {
            ItemStack rest = worker.addItem(stack.copy());
            if (!rest.isEmpty()) Containers.dropItemStack(worker.level(), worker.getX(), worker.getY(), worker.getZ(), rest);
        }
        for (Map.Entry<Item, Integer> damage : entry.damage.entrySet()) {
            ItemStack tool = worker.getMainHandItem().is(damage.getKey()) ? worker.getMainHandItem() : null;
            for (int i = 6; tool == null && i < worker.getInventory().getContainerSize(); i++) {
                ItemStack stack = worker.getInventory().getItem(i);
                if (stack.is(damage.getKey())) tool = stack;
            }
            if (tool == null || !tool.isDamageableItem()) continue;
            tool.setDamageValue(Math.min(tool.getMaxDamage() - 1, tool.getDamageValue() + damage.getValue()));
        }
        entry.clearPending();
    }

    // ------------------------------------------------------------------ stocks

    @Nullable
    private static String stockKind(AbstractWorkAreaEntity area) {
        if (area instanceof StorageArea) return "storage";
        if (area instanceof WorkshopArea) return "workshop";
        if (area instanceof KitchenArea) return "kitchen";
        return null;
    }

    /** The chests of the area, without the ones that were broken. */
    public static List<Container> containersOf(AbstractWorkAreaEntity area) {
        Collection<Container> found;
        if (area instanceof StorageArea storage) {
            if (storage.storageMap.isEmpty()) storage.scanStorageBlocks();
            found = storage.storageMap.values();
        }
        else if (area instanceof WorkshopArea workshop) found = workshop.containerMap.values();
        else if (area instanceof KitchenArea kitchen) found = kitchen.containerMap.values();
        else found = List.of();

        List<Container> list = new ArrayList<>();
        for (Container container : found) {
            if (container instanceof BlockEntity blockEntity && blockEntity.isRemoved()) continue;
            list.add(container);
        }
        return list;
    }

    private static void syncStock(ServerLevel level, SimulationData data, AbstractWorkAreaEntity area, String kind, long now, boolean visited) {
        StockEntry entry = data.stocks.get(area.getUUID());
        boolean created = entry == null;
        if (created) {
            entry = new StockEntry(area.getUUID());
            entry.lastVisit = now;
            data.stocks.put(entry.id, entry);
        }
        entry.kind = kind;
        fillBase(entry, level, area.getOnPos(), area.getPlayerUUID(), area.getTeamStringID());
        entry.teamAccess = area.getTeamAccess();
        if (area instanceof StorageArea storage) {
            int mask = 0;
            for (StorageArea.StorageType type : storage.getStorageTypes()) mask |= 1 << type.getIndex();
            entry.typeMask = mask;
        }
        boolean wasAway = !created && now - entry.lastTick > INACTIVE;
        entry.lastTick = now;
        if (visited) entry.lastVisit = now;

        if (entry.hasPending()) {
            applyStock(area, entry);
            copyStock(area, entry);
        }
        else if (created || wasAway || isSnapshotTick(area, SNAPSHOT_INTERVAL / 4)) {
            copyStock(area, entry);
        }
    }

    private static void copyStock(AbstractWorkAreaEntity area, StockEntry entry) {
        entry.items.clear();
        entry.freeSlots = 0;
        for (Container container : containersOf(area)) {
            for (int i = 0; i < container.getContainerSize(); i++) {
                ItemStack stack = container.getItem(i);
                if (stack.isEmpty()) {
                    entry.freeSlots++;
                    continue;
                }
                int[] counts = entry.items.computeIfAbsent(stack.getItem(), item -> new int[2]);
                counts[0] += stack.getCount();
                counts[1]++;
            }
        }
    }

    /** Takes out what the simulation took and puts in what it made. What does not fit is dropped at the area. */
    private static void applyStock(AbstractWorkAreaEntity area, StockEntry entry) {
        List<Container> containers = containersOf(area);
        for (Map.Entry<Item, Integer> removed : entry.removed.entrySet()) {
            int left = removed.getValue();
            for (Container container : containers) {
                for (int i = 0; i < container.getContainerSize() && left > 0; i++) {
                    ItemStack stack = container.getItem(i);
                    if (!stack.is(removed.getKey())) continue;
                    int shrink = Math.min(left, stack.getCount());
                    stack.shrink(shrink);
                    left -= shrink;
                    container.setChanged();
                }
            }
        }
        List<ItemStack> dropped = new ArrayList<>();
        for (ItemStack stack : entry.added) {
            ItemStack rest = stack.copy();
            for (Container container : containers) {
                if (rest.isEmpty()) break;
                WorkshopArea.insertInto(container, rest);
            }
            if (!rest.isEmpty()) {
                dropped.add(rest.copy());
                Containers.dropItemStack(area.level(), area.getX(), area.getY() + 1, area.getZ(), rest);
            }
        }
        SimulationLog.info("{} {} booked into {} chests: put in {} | taken out {} | no room, dropped {}", entry.kind, entry.id, containers.size(),
                SimulationLog.stacks(entry.added), SimulationLog.items(entry.removed), SimulationLog.stacks(dropped));
        entry.clearPending();
    }

    /**
     * The storage the worker brings his things to: the one he used last, else the nearest one in range that lets
     * him in. Null if there is none.
     */
    @Nullable
    public static StockEntry findStorage(SimulationData data, WorkerEntry worker) {
        if (worker.lastStorage != null) {
            StockEntry last = data.stocks.get(worker.lastStorage);
            if (last != null && allows(last, worker)) return last;
        }
        StockEntry best = null;
        double bestDistance = (double) AbstractWorkerEntity.STORAGE_RANGE * AbstractWorkerEntity.STORAGE_RANGE;
        for (StockEntry stock : data.stocks.values()) {
            if (!allows(stock, worker)) continue;
            double distance = stock.pos.distSqr(worker.pos);
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = stock;
            }
        }
        return best;
    }

    /** Like {@code StorageArea.canWorkHere}: owner or team, and the type of the worker is ticked. */
    private static boolean allows(StockEntry stock, WorkerEntry worker) {
        if (!stock.kind.equals("storage") || !stock.dimension.equals(worker.dimension) || worker.storageType < 0) return false;
        boolean owner = stock.owner != null && stock.owner.equals(worker.owner);
        boolean team = stock.teamAccess && !stock.team.isEmpty() && stock.team.equals(worker.team);
        if (!owner && !team) return false;
        if ("storekeeper".equals(worker.kind)) return true;
        return (stock.typeMask & (1 << worker.storageType)) != 0;
    }
}
