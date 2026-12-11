package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;

import javax.annotation.Nullable;
import java.util.List;

/**
 * Simulation of one kind of work area, see {@link WorkersSimulation}.
 * <ul>
 *     <li>{@link #snapshot} reads what is there from the ticking area (plants, animals, blocks to break).</li>
 *     <li>{@link #step} works out what the workers did in the time away, only from that state.</li>
 *     <li>{@link #apply} puts the changes of the world (blocks, animals) into the area when it ticks again.</li>
 * </ul>
 */
public interface AreaSimulator {

    List<AreaSimulator> ALL = List.of(
            new FieldSimulator(),
            new ForestSimulator(),
            new FishingSimulator(),
            new PenSimulator(),
            new MineSimulator(),
            new BuildSimulator(),
            new WorkshopSimulator(),
            new KitchenSimulator());

    @Nullable
    static AreaSimulator of(AbstractWorkAreaEntity area) {
        for (AreaSimulator simulator : ALL) if (simulator.handles(area)) return simulator;
        return null;
    }

    @Nullable
    static AreaSimulator byId(String id) {
        for (AreaSimulator simulator : ALL) if (simulator.id().equals(id)) return simulator;
        return null;
    }

    String id();

    boolean handles(AbstractWorkAreaEntity area);

    /** Ticks between two snapshots of the ticking area. Short where the real worker changes the list quickly. */
    default int snapshotInterval() {
        return 1200;
    }

    /** True if the area goes on without a worker (plants grow), the step then runs with no workers. */
    default boolean worksWithoutWorkers() {
        return false;
    }

    /**
     * True if the pending changes go into the world every tick as soon as the area is loaded, also while no player
     * is near yet (it is not ticking then), a part per tick: for changes that take many ticks (Dynamic Trees).
     */
    default boolean applyEarly(CompoundTag pending) {
        return false;
    }

    /** False while the area is not ready to be read or changed (e.g. just loaded). */
    default boolean ready(AbstractWorkAreaEntity area) {
        return true;
    }

    /** The state of the ticking area for the simulation, null = nothing to simulate there. */
    @Nullable
    CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level);

    void step(SimulationStep step);

    /**
     * Puts what was done out of the world into the ticking area.
     * @return false to try again later (the area is not ready yet)
     */
    default boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        return true;
    }
}
