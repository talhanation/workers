package com.talhanation.workers.world.simulation;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Log of the offline simulation, to check it in a test: every step, what was booked into the world and when an
 * area or worker came back. Only with {@code SimulationLog} in the server config, else nothing is written.
 */
public final class SimulationLog {
    private static final String PREFIX = "[Workers-Sim] ";

    private SimulationLog() {
    }

    public static boolean enabled() {
        return WorkersServerConfig.SimulationLog.get();
    }

    public static void info(String message, Object... args) {
        if (enabled()) WorkersMain.LOGGER.info(PREFIX + message, args);
    }

    /** "minecraft:wheat x12, minecraft:wheat_seeds x3", "-" if empty. */
    public static String items(Map<Item, Integer> items) {
        if (items.isEmpty()) return "-";
        StringJoiner joiner = new StringJoiner(", ");
        for (Map.Entry<Item, Integer> entry : items.entrySet()) {
            if (entry.getValue() != 0) joiner.add(SimulationStep.id(entry.getKey()) + " x" + entry.getValue());
        }
        return joiner.length() == 0 ? "-" : joiner.toString();
    }

    public static String stacks(Iterable<ItemStack> stacks) {
        StringJoiner joiner = new StringJoiner(", ");
        for (ItemStack stack : stacks) if (!stack.isEmpty()) joiner.add(SimulationStep.id(stack.getItem()) + " x" + stack.getCount());
        return joiner.length() == 0 ? "-" : joiner.toString();
    }

    // ------------------------------------------------------------------ report

    /**
     * Adds the step to the pending of its area for the report when the area ticks again: the time, the random
     * ticks per block, what the workers stored or had no room for, and who worked.
     */
    public static void track(SimulationStep step, List<WorkerEntry> workers, double randomTicks) {
        CompoundTag pending = step.area.pending;
        pending.putLong("Time", pending.getLong("Time") + step.ticks);
        pending.putDouble("RandomTicks", pending.getDouble("RandomTicks") + randomTicks);
        CompoundTag stored = pending.getCompound("Stored");
        step.logStored.forEach((item, amount) -> stored.putInt(SimulationStep.id(item), stored.getInt(SimulationStep.id(item)) + amount));
        pending.put("Stored", stored);
        CompoundTag lost = pending.getCompound("NoRoom");
        step.logLost.forEach((item, amount) -> lost.putInt(SimulationStep.id(item), lost.getInt(SimulationStep.id(item)) + amount));
        pending.put("NoRoom", lost);
        ListTag ids = pending.getList("Workers", Tag.TAG_INT_ARRAY);
        for (WorkerEntry worker : workers) {
            Tag id = NbtUtils.createUUID(worker.id);
            if (!ids.contains(id)) ids.add(id);
        }
        pending.put("Workers", ids);
    }

    /**
     * Debug report (SimulationLog on) in the chat of the owner of the area if he is online: who worked, how long it
     * was simulated, the lines of the simulator, what was stored.
     */
    public static void report(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level, String what, String... lines) {
        if (!enabled() || area.getPlayerUUID() == null) return;
        ServerPlayer owner = level.getServer().getPlayerList().getPlayer(area.getPlayerUUID());
        if (owner == null) return;

        StringJoiner names = new StringJoiner(", ");
        for (Tag tag : pending.getList("Workers", Tag.TAG_INT_ARRAY)) {
            Entity worker = level.getEntity(NbtUtils.loadUUID(tag));
            names.add(worker != null ? worker.getName().getString() : "Worker");
        }
        long ticks = pending.getLong("Time");
        String time = String.format(Locale.ROOT, "%d min %d s", ticks / 1200L, ticks % 1200L / 20L);

        owner.sendSystemMessage(Component.literal(PREFIX + (names.length() == 0 ? "No worker" : names) + " - " + what + " "
                + area.getName().getString() + " at " + area.blockPosition().toShortString()).withStyle(ChatFormatting.GOLD));
        owner.sendSystemMessage(Component.literal(String.format(Locale.ROOT, " simulated %s (%d ticks, %.1f random ticks per block)",
                time, ticks, pending.getDouble("RandomTicks"))).withStyle(ChatFormatting.YELLOW));
        for (String line : lines) owner.sendSystemMessage(Component.literal(" " + line).withStyle(ChatFormatting.YELLOW));
        owner.sendSystemMessage(Component.literal(" stored: " + reportItems(pending.getCompound("Stored"))).withStyle(ChatFormatting.YELLOW));
        CompoundTag lost = pending.getCompound("NoRoom");
        if (!lost.isEmpty()) owner.sendSystemMessage(Component.literal(" no room: " + reportItems(lost)).withStyle(ChatFormatting.RED));
    }

    private static String reportItems(CompoundTag tag) {
        if (tag.isEmpty()) return "-";
        StringJoiner joiner = new StringJoiner(", ");
        for (String key : tag.getAllKeys()) joiner.add(tag.getInt(key) + "x " + key.replace("minecraft:", ""));
        return joiner.toString();
    }
}
