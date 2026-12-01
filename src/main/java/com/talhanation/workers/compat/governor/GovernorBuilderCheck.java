package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorAccess;
import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.governor.ClaimGovernorData;
import com.talhanation.recruits.governor.GovernorManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.ArrayList;

/**
 * Between the plannings every minute: every {@link GovernorProduction#BUILDER_CHECK_TICKS} ticks each claim looks
 * whether its builders have room while a road, the wall or a building waits, and then plans the build list right
 * away. The check reads only what the last planning wrote; each claim checks at its own tick.
 */
public class GovernorBuilderCheck {

    @SubscribeEvent
    public void onLevelTick(TickEvent.LevelTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !(event.level instanceof ServerLevel level) || level.dimension() != Level.OVERWORLD) return;
        GovernorManager manager = GovernorManager.get();
        if (manager == null) return;
        long now = level.getGameTime();
        for (ClaimGovernorData data : new ArrayList<>(manager.getAll())) {
            if (!data.hasGovernor()) continue;
            if (Math.floorMod(now + data.getClaimId().hashCode(), GovernorProduction.BUILDER_CHECK_TICKS) != 0) continue;
            GovernorContext ctx = GovernorAccess.forClaim(level, data.getClaimId(), WorkersGovernorModule.ID);
            if (ctx == null || !ctx.isLoaded()) continue;
            // arrived at a site: it is marked out right away
            GovernorWalk.check(ctx);
            if (GovernorProduction.buildersHaveRoom(ctx.getModuleData())) GovernorProduction.updateBuilds(ctx);
        }
    }
}
