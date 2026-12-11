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
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityTeleportEvent;
import net.minecraftforge.event.entity.EntityTravelToDimensionEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.ChunkTicketLevelUpdatedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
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
 *     <li>Only an area with a worker works. Areas without a worker are just not simulated, fields only grow.</li>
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

    /** Random ticks (growth) only happen within this many blocks of a player (vanilla: 128 from the chunk middle). */
    private static final double RANDOM_TICK_RANGE = 128.0D;

    /**
     * No player near enough for random ticks: a loaded chunk there (the spawn chunks, a chunk loader) lets the
     * entities tick, but no sapling or crop grows. Workers and areas there stop and count as away, the simulation
     * works for them (with the growth of the time) until a player comes near.
     */
    public static boolean isUnattended(ServerLevel level, double x, double z) {
        double middleX = (net.minecraft.util.Mth.floor(x) >> 4 << 4) + 8.0D;
        double middleZ = (net.minecraft.util.Mth.floor(z) >> 4 << 4) + 8.0D;
        for (net.minecraft.server.level.ServerPlayer player : level.players()) {
            if (player.isSpectator()) continue;
            double dx = player.getX() - middleX, dz = player.getZ() - middleZ;
            if (dx * dx + dz * dz < RANDOM_TICK_RANGE * RANDOM_TICK_RANGE) return false;
        }
        return true;
    }

    /**
     * The area stops because no player is near any more, or it is unloaded with its chunk: it is read now, the
     * simulation starts from what is there when the player left (else from the last copy). Only when all of its
     * blocks are still loaded; else the last copy stays.
     */
    public static void onAreaLeft(AbstractWorkAreaEntity area) {
        if (!(area.level() instanceof ServerLevel level) || !isEnabled()) return;
        AreaSimulator simulator = AreaSimulator.of(area);
        if (simulator == null || !simulator.ready(area)) return;
        SimulationData data = SimulationData.get(level.getServer());
        AreaEntry entry = data.areas.get(area.getUUID());
        // not known yet, or what was simulated before is not in the world yet: the copy would not fit it
        if (entry == null || !entry.pending.isEmpty()) return;
        try {
            CompoundTag state = simulator.snapshot(area, level);
            entry.state = state != null ? state : new CompoundTag();
            data.setDirty();
            SimulationLog.info("area {} {} left, read: {}", entry.kind, entry.id, state == null ? "nothing to simulate" : describe(entry.state));
        } catch (RuntimeException e) {
            WorkersMain.LOGGER.error("Workers: could not read area {} for the simulation", area.getUUID(), e);
        }
    }

    /** The worker stops because no player is near any more: his copy now. */
    public static void onWorkerLeft(AbstractWorkerEntity worker) {
        if (!(worker.level() instanceof ServerLevel level) || !isEnabled()) return;
        SimulationData data = SimulationData.get(level.getServer());
        WorkerEntry entry = data.workers.get(worker.getUUID());
        if (entry == null || entry.hasPending()) return;
        copyWorker(worker, entry);
        data.setDirty();
        SimulationLog.info("worker {} {} left, copied", entry.kind, entry.id);
    }

    /** Ticks after the last visit of a player in which an area still works. */
    public static long getMaxAway() {
        return WorkersServerConfig.SimulationMaxDays.get() * 24000L;
    }

    private static long now(MinecraftServer server) {
        return server.overworld().getGameTime();
    }

    // ------------------------------------------------------------------ hooks of the entities

    /** Time an area may use per tick to put its changes into the world: while the player is on his way, when he is near. */
    private static final long AWAY_BUDGET_NANOS = 4_000_000L;
    private static final long NEAR_BUDGET_NANOS = 10_000_000L;
    private static long applyBudgetNanos = NEAR_BUDGET_NANOS;

    /** Time the {@link AreaSimulator#apply} running now may use, see {@link AreaSimulator#applyEarly}. */
    public static long applyBudgetNanos() {
        return applyBudgetNanos;
    }

    /**
     * Every tick of a loaded work area, also while no player is near (then it does not tick otherwise): changes
     * that take many ticks ({@link AreaSimulator#applyEarly}) go into the world a part per tick, while the player
     * is still on his way.
     */
    public static void onAreaLoadedTick(AbstractWorkAreaEntity area, boolean near) {
        if (!(area.level() instanceof ServerLevel level) || !isEnabled()) return;
        SimulationData data = SimulationData.get(level.getServer());
        AreaEntry entry = data.areas.get(area.getUUID());
        if (entry == null || entry.pending.isEmpty()) return;
        AreaSimulator simulator = AreaSimulator.of(area);
        if (simulator == null || !simulator.applyEarly(entry.pending) || !simulator.ready(area)) return;
        applyBudgetNanos = near ? NEAR_BUDGET_NANOS : AWAY_BUDGET_NANOS;
        try {
            if (simulator.apply(area, entry.pending, level)) {
                SimulationLog.info("area {} {} booked into the world ({})", entry.kind, entry.id, near ? "player near" : "before the player is near");
                entry.pending = new CompoundTag();
                CompoundTag state = simulator.snapshot(area, level);
                entry.state = state != null ? state : new CompoundTag();
            }
        } catch (RuntimeException e) {
            WorkersMain.LOGGER.error("Workers: could not put the simulation into area {}", area.getUUID(), e);
            entry.pending = new CompoundTag();
        } finally {
            applyBudgetNanos = NEAR_BUDGET_NANOS;
        }
        data.setDirty();
    }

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
            entry.lastStepClock = data.randomTickClock;
            entry.lastVisit = now;
            data.areas.put(entry.id, entry);
        }
        entry.kind = simulator.id();
        fillBase(entry, level, area.getOnPos(), area.getPlayerUUID(), area.getTeamStringID());
        entry.teamAccess = area.getTeamAccess();

        boolean wasAway = !created && now - entry.lastTick > INACTIVE;
        // the time since the last step, before anything of the real area is used again
        if (wasAway) {
            SimulationLog.info("area {} {} at {} ticks again after {} ticks away", entry.kind, entry.id, entry.pos.toShortString(), now - entry.lastTick);
            simulate(server, data, entry, now);
        }
        entry.lastTick = now;
        entry.lastStep = now;
        entry.lastStepClock = data.randomTickClock;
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
            // without an assignment he goes from area to area: the ones he worked at lately, the one now newest
            UUID current = worker.getCurrentWorkArea().getUUID();
            entry.visited.remove(current);
            entry.visited.put(current, now);
            entry.visited.values().removeIf(time -> now - time > RECENT_AREA_TICKS);
            Iterator<UUID> oldest = entry.visited.keySet().iterator();
            while (entry.visited.size() > MAX_RECENT_AREAS && oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
            entry.areas.clear();
            entry.areas.addAll(entry.visited.keySet());
        }
        else if (entry.areas.isEmpty()) {
            // he has not started yet (hungry, no tool, night): the area he would work at, so he is simulated there
            AbstractWorkAreaEntity near = nearestArea(level, worker);
            if (near != null) entry.areas.add(near.getUUID());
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
            else if (value instanceof net.minecraft.nbt.ByteArrayTag array) joiner.add(key + "=" + array.size());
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
            if (server == null || !isEnabled()) return;
            // random ticks of this tick, with the rule as it is now
            SimulationData data = SimulationData.get(server);
            data.randomTickClock += server.getGameRules().getInt(net.minecraft.world.level.GameRules.RULE_RANDOMTICKING);
            if (server.getTickCount() % 20 == 0) data.setDirty();
            if (!STOPPED_CHUNKS.isEmpty()) readStoppedChunks(server);
            if (server.getTickCount() % 20 != 0) return;
            tick(server);
        }

        /**
         * A chunk stops ticking its entities (the player walked away): its areas stop now. They are read at the end
         * of the tick, then the chunk is a border chunk and its blocks are still loaded.
         */
        @SubscribeEvent
        public void onTicketLevel(ChunkTicketLevelUpdatedEvent event) {
            if (!isEnabled() || event.getOldTicketLevel() > ENTITY_TICKING_LEVEL || event.getNewTicketLevel() <= ENTITY_TICKING_LEVEL) return;
            STOPPED_CHUNKS.computeIfAbsent(event.getLevel().dimension(), key -> new HashSet<>()).add(event.getChunkPos());
        }

        /** The chunks of the player unload at once (no border chunks): the areas around him are read before. */
        @SubscribeEvent
        public void onLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
            if (event.getEntity() instanceof ServerPlayer player) readAround(player.serverLevel(), player.blockPosition());
        }

        @SubscribeEvent
        public void onChangeDimension(EntityTravelToDimensionEvent event) {
            if (event.getEntity() instanceof ServerPlayer player) readAround(player.serverLevel(), player.blockPosition());
        }

        @SubscribeEvent
        public void onTeleport(EntityTeleportEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            double dx = event.getTargetX() - player.getX(), dz = event.getTargetZ() - player.getZ();
            if (dx * dx + dz * dz > VISIT_RANGE * VISIT_RANGE) readAround(player.serverLevel(), player.blockPosition());
        }

        /** The game time stops with the server: the areas are read as they are now. */
        @SubscribeEvent
        public void onServerStopping(ServerStoppingEvent event) {
            if (!isEnabled()) return;
            SimulationData data = SimulationData.get(event.getServer());
            List<UUID> ids = new ArrayList<>(data.areas.keySet());
            for (ServerLevel level : event.getServer().getAllLevels()) {
                WorkAreaIndex index = WorkAreaIndex.get(level);
                for (UUID id : ids) {
                    AbstractWorkAreaEntity area = index.get(id);
                    if (area != null) onAreaLeft(area);
                }
            }
            STOPPED_CHUNKS.clear();
        }
    }

    /** Highest ticket level at which a chunk ticks its entities (vanilla 1.20.1). */
    private static final int ENTITY_TICKING_LEVEL = 31;
    /** Chunks that stopped ticking their entities in this tick, read at its end. */
    private static final Map<ResourceKey<net.minecraft.world.level.Level>, Set<Long>> STOPPED_CHUNKS = new HashMap<>();

    private static void readStoppedChunks(MinecraftServer server) {
        for (Map.Entry<ResourceKey<net.minecraft.world.level.Level>, Set<Long>> entry : STOPPED_CHUNKS.entrySet()) {
            ServerLevel level = server.getLevel(entry.getKey());
            if (level == null) continue;
            List<ChunkPos> chunks = new ArrayList<>();
            for (long chunk : entry.getValue()) chunks.add(new ChunkPos(chunk));
            for (AbstractWorkAreaEntity area : WorkAreaIndex.get(level).inChunks(AbstractWorkAreaEntity.class, chunks)) {
                // a chunk that ticks again in the same tick (player came back) needs no copy
                if (!level.isPositionEntityTicking(area.blockPosition())) onAreaLeft(area);
            }
        }
        STOPPED_CHUNKS.clear();
    }

    /** Reads the areas in the view distance around the position, before their chunks unload all at once. */
    private static void readAround(ServerLevel level, BlockPos pos) {
        if (!isEnabled()) return;
        int range = (level.getServer().getPlayerList().getViewDistance() + 1) * 16;
        for (AbstractWorkAreaEntity area : WorkAreaIndex.get(level).inRange(AbstractWorkAreaEntity.class, pos, range)) {
            onAreaLeft(area);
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

        List<WorkerEntry> workers = workersOf(server, data, entry, now);
        if (ticks > 0 && simulator != null && !entry.state.isEmpty() && (!workers.isEmpty() || simulator.worksWithoutWorkers())) {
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
        // without a worker nothing happens (fields still grow), and that time is not made up later
        entry.lastStep = now;
        entry.lastStepClock = data.randomTickClock;
        data.setDirty();
    }

    /**
     * A step for booking now, at the area (the time away of Dynamic Trees is played in the world at load): items go
     * into the storage of the workers and tools wear like in a step.
     */
    public static SimulationStep bookingStep(ServerLevel level, UUID areaId, Collection<UUID> workerIds) {
        MinecraftServer server = level.getServer();
        SimulationData data = SimulationData.get(server);
        AreaEntry entry = data.areas.get(areaId);
        if (entry == null) entry = new AreaEntry(areaId);
        List<WorkerEntry> workers = new ArrayList<>();
        for (UUID id : workerIds) {
            WorkerEntry worker = data.workers.get(id);
            if (worker != null) workers.add(worker);
        }
        return new SimulationStep(server, level, data, entry, workers, 0L, getEfficiency());
    }

    /** A worker without an assignment works offline at the areas he worked at in this time, at most this many. */
    private static final long RECENT_AREA_TICKS = 24000L;
    private static final int MAX_RECENT_AREAS = 4;

    /**
     * The workers of the area that were away since its last step and may still work there like
     * {@code AbstractWorkAreaEntity.canWorkHere}: the owner's, or of its team (faction) when it gives the team access.
     */
    private static List<WorkerEntry> workersOf(MinecraftServer server, SimulationData data, AreaEntry area, long now) {
        List<WorkerEntry> list = new ArrayList<>();
        for (WorkerEntry worker : data.workers.values()) {
            if (!worker.areas.contains(area.id) || !worker.dimension.equals(area.dimension)) continue;
            if (!mayAccess(area, area.teamAccess, worker, teamOf(server, worker))) continue;
            boolean away = now - worker.lastTick > INACTIVE || worker.activeSince > area.lastStep;
            if (away) list.add(worker);
        }
        return list;
    }

    // ------------------------------------------------------------------ workers

    /** The nearest work area of his kind within 48 blocks that he may work at, null if there is none. */
    @Nullable
    private static AbstractWorkAreaEntity nearestArea(ServerLevel level, AbstractWorkerEntity worker) {
        AbstractWorkAreaEntity best = null;
        double bestDistance = Double.MAX_VALUE;
        for (AbstractWorkAreaEntity area : level.getEntitiesOfClass(AbstractWorkAreaEntity.class, worker.getBoundingBox().inflate(48.0D))) {
            if (area.isRemoved() || !fits(worker, area) || !area.canWorkHere(worker)) continue;
            double distance = area.distanceToSqr(worker);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = area;
            }
        }
        return best;
    }

    private static boolean fits(AbstractWorkerEntity worker, AbstractWorkAreaEntity area) {
        return worker instanceof com.talhanation.workers.entities.LumberjackEntity && area instanceof com.talhanation.workers.entities.workarea.LumberArea
                || worker instanceof com.talhanation.workers.entities.FarmerEntity && area instanceof com.talhanation.workers.entities.workarea.CropArea
                || worker instanceof com.talhanation.workers.entities.MinerEntity && area instanceof com.talhanation.workers.entities.workarea.MiningArea
                || worker instanceof com.talhanation.workers.entities.FishermanEntity && area instanceof com.talhanation.workers.entities.workarea.FishingArea
                || worker instanceof com.talhanation.workers.entities.AnimalFarmerEntity && area instanceof com.talhanation.workers.entities.workarea.AnimalPenArea
                || worker instanceof com.talhanation.workers.entities.CookEntity && area instanceof com.talhanation.workers.entities.workarea.KitchenArea
                || worker instanceof com.talhanation.workers.entities.CraftsmanEntity && area instanceof com.talhanation.workers.entities.workarea.WorkshopArea;
    }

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
        if (!entry.handAdded.isEmpty()) SimulationLog.info("worker {} {} booked: into his hand {}", entry.kind, entry.id, entry.handAdded);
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
        // a tool from the storage he took into his empty hand (his bag was full)
        if (!entry.handAdded.isEmpty()) {
            if (worker.getMainHandItem().isEmpty()) worker.setItemInHand(InteractionHand.MAIN_HAND, entry.handAdded.copy());
            else {
                ItemStack rest = worker.addItem(entry.handAdded.copy());
                if (!rest.isEmpty()) Containers.dropItemStack(worker.level(), worker.getX(), worker.getY(), worker.getZ(), rest);
            }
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
     * The storages of the worker in the order he goes to them, like {@code AbstractChestGoal.scanAvailableStorageAreas}:
     * the one he used last, then the others in range that are set for his job, the nearest first. With anyType also
     * the other storages he may take from (his owner's or his team's), after those.
     */
    public static List<StockEntry> findStorages(MinecraftServer server, SimulationData data, WorkerEntry worker, boolean anyType) {
        String team = teamOf(server, worker);
        StockEntry last = worker.lastStorage != null ? data.stocks.get(worker.lastStorage) : null;
        double range = (double) AbstractWorkerEntity.STORAGE_RANGE * AbstractWorkerEntity.STORAGE_RANGE;
        List<StockEntry> forJob = new ArrayList<>();
        List<StockEntry> other = new ArrayList<>();
        for (StockEntry stock : data.stocks.values()) {
            if (!stock.kind.equals("storage") || !stock.dimension.equals(worker.dimension)) continue;
            if (stock != last && stock.pos.distSqr(worker.pos) > range) continue;
            if (!mayAccess(stock, stock.teamAccess, worker, team)) continue;
            if (allowsJob(stock, worker)) forJob.add(stock);
            else if (anyType) other.add(stock);
        }
        Comparator<StockEntry> nearest = Comparator.comparingDouble(stock -> stock.pos.distSqr(worker.pos));
        forJob.sort(Comparator.comparing((StockEntry stock) -> stock != last).thenComparing(nearest));
        other.sort(nearest);
        forJob.addAll(other);
        return forJob;
    }

    /**
     * The storages around a kitchen or workshop the worker may use for his job, nearest to it first, like
     * {@code CookWorkGoal.findStorages} and {@code CraftsmanWorkGoal.refreshStorages}.
     */
    public static List<StockEntry> findStoragesAt(MinecraftServer server, SimulationData data, WorkerEntry worker, AreaEntry area) {
        String team = teamOf(server, worker);
        double range = (double) AbstractWorkerEntity.STORAGE_RANGE * AbstractWorkerEntity.STORAGE_RANGE;
        List<StockEntry> list = new ArrayList<>();
        for (StockEntry stock : data.stocks.values()) {
            if (!stock.kind.equals("storage") || !stock.dimension.equals(area.dimension)) continue;
            if (stock.pos.distSqr(area.pos) > range) continue;
            if (mayAccess(stock, stock.teamAccess, worker, team) && allowsJob(stock, worker)) list.add(stock);
        }
        list.sort(Comparator.comparingDouble(stock -> stock.pos.distSqr(area.pos)));
        return list;
    }

    /** The type of the worker is ticked at the storage (the storekeeper works at every one). */
    private static boolean allowsJob(StockEntry stock, WorkerEntry worker) {
        if ("storekeeper".equals(worker.kind)) return true;
        return worker.storageType >= 0 && (stock.typeMask & (1 << worker.storageType)) != 0;
    }

    /**
     * Like {@code AbstractWorkAreaEntity.canWorkHere}: an owned worker of the same owner, or of the area's team
     * (faction) when the area gives its team access.
     */
    private static boolean mayAccess(SimulationData.Entry area, boolean teamAccess, WorkerEntry worker, String team) {
        if (worker.owner == null) return false;
        if (worker.owner.equals(area.owner)) return true;
        return teamAccess && !area.team.isEmpty() && area.team.equals(team);
    }

    /**
     * The team (faction) of the worker as it is now: the scoreboard keeps it for unloaded workers too, so leaving or
     * disbanding a faction while he is away counts at once. Empty without a team.
     */
    private static String teamOf(MinecraftServer server, WorkerEntry worker) {
        PlayerTeam team = server.getScoreboard().getPlayersTeam(worker.id.toString());
        return team != null ? team.getName() : "";
    }
}
