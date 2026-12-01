package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorAccess;
import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.api.governor.HireRequest;
import com.talhanation.workers.BuildEvent;
import com.talhanation.workers.WorkshopEvent;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import javax.annotation.Nullable;
import java.util.UUID;

/**
 * The Governor reacts right away instead of waiting for the next day: a finished build makes the next one start
 * (see {@link GovernorProduction#updateBuilds}), a finished building gets its workers,
 * a builder or crafter waiting for materials gets them planned again (made, produced or bought).
 */
public class GovernorBuildEvents {

    @SubscribeEvent
    public void onBuildFinished(BuildEvent.Finished event) {
        BuildArea area = event.getBuildArea();
        GovernorContext ctx = context(area);
        if (ctx == null) return;

        CompoundTag md = ctx.getModuleData();
        CompoundTag builds = md.getCompound("builds");
        // not a build of the Governor (any more): a second builder of the same area, or the build was forgotten
        if (!builds.contains(area.getUUID().toString())) return;
        CompoundTag build = builds.getCompound(area.getUUID().toString());
        String type = build.getString("type");
        builds.remove(area.getUUID().toString());
        md.put("builds", builds);
        // new beds, new work areas: the next planning reads them again, the scan sees the new building
        md.putBoolean("replan", true);
        net.minecraft.world.phys.AABB box = area.getArea();
        ClaimScan.markDirty(md, (int) Math.floor(box.minX), (int) Math.floor(box.minZ), (int) Math.ceil(box.maxX), (int) Math.ceil(box.maxZ));
        if (type.equals("terraform")) {
            // the plot is shaped: its building comes next
            VillageLayout.onShapeEnded(md, build.getInt("plot"));
            GovernorProduction.updateBuilds(ctx);
            return;
        }
        if (type.equals("wall")) {
            // new pieces of the wall: the village is grateful (before onFinished, which forgets the removed ones)
            BuildReputation.onWall(ctx, md, build.getString("piece"), area);
            WallPlanner.onFinished(md, build.getString("piece"));
            GovernorProduction.updateBuilds(ctx);
            return;
        }
        if (type.equals("road")) {
            RoadPlanner.onBuildEnded(md, build, true);
            GovernorProduction.updateBuilds(ctx);
            return;
        }
        if (type.equals(VillageHouses.BUILD_TYPE)) {
            // a part of a village house in the way of the wall is gone
            VillageHouses.onFinished(md, build);
            GovernorProduction.updateBuilds(ctx);
            return;
        }
        if (type.equals(GovernorDemolish.BUILD_TYPE)) {
            // a part of what the player ordered to be taken away
            GovernorDemolish.onFinished(md, build);
            GovernorProduction.updateBuilds(ctx);
            return;
        }
        if (type.equals(VanillaFarms.BUILD_TYPE)) {
            // the village field is gone: its ground is free for plots
            VanillaFarms.onFinished(md, build);
            GovernorProduction.updateBuilds(ctx);
            return;
        }
        // the square of a new village: its bell becomes the middle of the village
        if (type.equals(VillageFounder.TYPE)) VillageFounder.onBuildFinished(ctx, md, build, area);
        // the town hall: its chest is the treasury from now on
        if (type.equals(ProductionStep.TOWN_HALL.getKey())) onTownHallBuilt(ctx, md, area);
        GovernorProduction.addEvent(md, Component.translatable("chat.workers.governor.finished",
                Component.translatable("gui.workers.governor.step." + (type.isEmpty() ? "building" : type))));
        // a new villager house or workplace: the village is grateful
        BuildReputation.onBuilding(ctx, md, type, area);

        // workers for the new work areas right away
        UUID owner = ctx.getOwner();
        if (!ctx.isLoaded() || owner == null) return;
        GovernorProduction.hireWorkers(ctx, ClaimInventory.collect(ctx.getLevel(), ctx.getClaim(), owner));
        // the builder is free: the next build right away
        GovernorProduction.updateBuilds(ctx);
    }

    /**
     * The town hall is built: its chest (the one nearest to its middle, a chest before a barrel) becomes the
     * treasury of the claim, the coins of the old treasury move into it.
     */
    private static void onTownHallBuilt(GovernorContext ctx, CompoundTag md, BuildArea area) {
        net.minecraft.world.level.Level level = area.getCommandSenderWorld();
        net.minecraft.world.phys.AABB box = area.getArea();
        net.minecraft.core.BlockPos center = net.minecraft.core.BlockPos.containing(box.getCenter());
        net.minecraft.core.BlockPos best = null;
        boolean bestIsChest = false;
        double bestDistance = Double.MAX_VALUE;
        for (net.minecraft.core.BlockPos pos : net.minecraft.core.BlockPos.betweenClosed(
                (int) Math.floor(box.minX), (int) Math.floor(box.minY), (int) Math.floor(box.minZ),
                (int) Math.ceil(box.maxX) - 1, (int) Math.ceil(box.maxY) - 1, (int) Math.ceil(box.maxZ) - 1)) {
            net.minecraft.world.level.block.Block block = level.getBlockState(pos).getBlock();
            boolean chest = block instanceof net.minecraft.world.level.block.ChestBlock;
            if (!chest && !(block instanceof net.minecraft.world.level.block.BarrelBlock)) continue;
            double distance = pos.distSqr(center);
            if (best != null && (bestIsChest && !chest || bestIsChest == chest && distance >= bestDistance)) continue;
            best = pos.immutable();
            bestIsChest = chest;
            bestDistance = distance;
        }
        md.putLong("townHall", (best != null ? best : center).asLong());
        if (best != null && ctx.setTreasury(best)) {
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.town_hall_treasury",
                    "The town hall is built: its chest at %s, %s, %s is the treasury now", best.getX(), best.getY(), best.getZ()));
        } else {
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.town_hall_no_chest",
                    "The town hall is built, but it has no chest for the treasury"));
        }
    }

    @SubscribeEvent
    public void onBuildStatus(BuildEvent.StatusChanged event) {
        if (event.getNewStatus() != BuildArea.BuildStatus.WAITING_FOR_MATERIALS) return;
        GovernorContext ctx = context(event.getBuildArea());
        if (ctx != null) SupplyPlanner.rerun(ctx);
    }

    /** An order of a workshop in a claim waits for items: the Governor plans where they come from. */
    @SubscribeEvent
    public void onOrderBlocked(WorkshopEvent.OrderBlocked event) {
        if (!(event.getWorkshop().getCommandSenderWorld() instanceof ServerLevel level)) return;
        UUID claim = claimOf(event.getOrder().sourceKey);
        if (claim == null) return;
        GovernorContext ctx = GovernorAccess.forClaim(level.getServer().overworld(), claim, WorkersGovernorModule.ID);
        if (ctx != null) SupplyPlanner.rerun(ctx);
    }

    /** The claim in a source key like "gov:<claim>:craft:..." or "loadout:<claim>:...", null if there is none. */
    @Nullable
    private static UUID claimOf(@Nullable String key) {
        if (key == null) return null;
        for (String part : key.split(":")) {
            if (part.length() != 36) continue;
            try {
                return UUID.fromString(part);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    @Nullable
    private static GovernorContext context(BuildArea area) {
        if (area.governorClaim == null || !(area.getCommandSenderWorld() instanceof ServerLevel level)) return null;
        return GovernorAccess.forClaim(level.getServer().overworld(), area.governorClaim, WorkersGovernorModule.ID);
    }
}
