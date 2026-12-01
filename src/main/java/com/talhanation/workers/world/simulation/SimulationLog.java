package com.talhanation.workers.world.simulation;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.config.WorkersServerConfig;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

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
}
