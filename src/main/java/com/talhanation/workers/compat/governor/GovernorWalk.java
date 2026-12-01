package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.entities.GovernorEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * The Governor marks out every build site himself: before a build area is placed he walks there (he holds his
 * position at the site) and only within {@link #REACH} blocks it is placed. One site at a time; the others wait
 * until he marked it out. He stays at the last site until no site is asked for a while, then he goes back to his post.
 * <p>
 * Kept in {@code md.visit}: pos (the site), since (game time he was sent), asked (game time a planning last asked
 * for it), done (marked out).
 */
public final class GovernorWalk {

    /** Reason of a build that waits for the Governor to come. */
    static final String WALKING = "governor_walking";
    /** Blocks (horizontal) from the site at which the Governor marks it out. */
    static final int REACH = 10;
    /** Ticks the Governor may take to a site; then he marks it out from where he is (stuck, no way). */
    private static final int MAX_WALK_TICKS = 2400;
    /** Ticks a site is held without a planning asking for it again: then another site may be visited. */
    private static final int FORGET_TICKS = 600;
    /** Ticks after the last site until the Governor goes back to his post. */
    private static final int RETURN_TICKS = 1200;

    private GovernorWalk() {
    }

    /**
     * True if the Governor is near enough to mark out the site now. Else he is sent there, or he is still on the way
     * to another site: the caller tries again at the next planning.
     */
    public static boolean ready(GovernorContext ctx, BlockPos site) {
        GovernorEntity governor = ctx.getGovernor();
        // the simulation of an unloaded claim has no Governor to walk
        if (governor == null) return true;
        CompoundTag md = ctx.getModuleData();
        long now = ctx.getLevel().getGameTime();
        CompoundTag visit = md.getCompound("visit");
        boolean open = visit.contains("pos") && !visit.getBoolean("done");
        boolean same = visit.contains("pos") && near(BlockPos.of(visit.getLong("pos")), site);
        // on the way to another site
        if (open && !same && now - visit.getLong("asked") < FORGET_TICKS) return false;
        if (!same || visit.getBoolean("done")) {
            visit = new CompoundTag();
            visit.putLong("pos", site.asLong());
            visit.putLong("since", now);
        }
        visit.putLong("asked", now);
        if (near(governor.blockPosition(), site) || now - visit.getLong("since") > MAX_WALK_TICKS) {
            visit.putBoolean("done", true);
            md.put("visit", visit);
            return true;
        }
        md.put("visit", visit);
        ctx.setVisitTarget(standPos(ctx.getLevel(), site));
        return false;
    }

    /**
     * From the builder check: arrived at the site, the planning comes right away instead of at the next minute.
     * Back to the post when no site was asked for a while.
     */
    static void check(GovernorContext ctx) {
        GovernorEntity governor = ctx.getGovernor();
        CompoundTag md = ctx.getModuleData();
        CompoundTag visit = md.getCompound("visit");
        if (governor == null || !visit.contains("pos")) return;
        long now = ctx.getLevel().getGameTime();
        if (now - visit.getLong("asked") > RETURN_TICKS) {
            md.remove("visit");
            ctx.setVisitTarget(null);
            return;
        }
        if (!visit.getBoolean("done") && near(governor.blockPosition(), BlockPos.of(visit.getLong("pos")))) {
            GovernorProduction.updateBuilds(ctx);
        }
    }

    private static boolean near(BlockPos a, BlockPos b) {
        int dx = a.getX() - b.getX();
        int dz = a.getZ() - b.getZ();
        return dx * dx + dz * dz <= REACH * REACH;
    }

    /** The ground at the site, where he can stand. */
    private static BlockPos standPos(ServerLevel level, BlockPos site) {
        if (!level.isLoaded(site)) return site;
        return new BlockPos(site.getX(), level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, site.getX(), site.getZ()), site.getZ());
    }
}
