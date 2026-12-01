package com.talhanation.workers.compat.governor;

import com.talhanation.workers.WorkersMain;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.fml.ModList;

import java.util.UUID;

/**
 * Gate for the Governor of Recruits. The Governor API exists only from Recruits 1.16.0 on, so nothing in this
 * class touches its types: the module classes are only loaded when the API is there. With an older Recruits
 * Workers runs as before, without the production part of the Governor.
 */
public final class GovernorCompat {

    private static final String API_CLASS = "com.talhanation.recruits.api.governor.GovernorAccess";
    private static Boolean apiPresent;

    private GovernorCompat() {
    }

    public static boolean isApiPresent() {
        if (apiPresent == null) {
            boolean present = false;
            if (ModList.get().isLoaded("recruits")) {
                try {
                    Class.forName(API_CLASS, false, GovernorCompat.class.getClassLoader());
                    present = true;
                } catch (ClassNotFoundException | LinkageError ignored) {
                }
            }
            apiPresent = present;
        }
        return apiPresent;
    }

    /** Common setup: registers the production module of the Governor. */
    public static void init() {
        if (!isApiPresent()) {
            WorkersMain.LOGGER.info("[Workers] Recruits without Governor API, the Governor production module is off");
            return;
        }
        WorkersGovernorModule.register();
    }

    /** Server side of {@link com.talhanation.workers.network.MessageGovernorProduction}. */
    public static void handlePacket(ServerPlayer player, UUID claim, int action, String arg) {
        if (isApiPresent()) GovernorProductionPackets.handle(player, claim, action, arg);
    }

    /** Server side of {@link com.talhanation.workers.network.MessageGovernorTemplate}. */
    public static void handleTemplate(ServerPlayer player, UUID claim, String type, String path, net.minecraft.nbt.CompoundTag nbt) {
        if (isApiPresent()) GovernorProductionPackets.uploadTemplate(player, claim, type, path, nbt);
    }
}
