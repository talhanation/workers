package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.RecruitEvents;
import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.entities.AbstractRecruitEntity;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsClaim;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.world.NeededItem;
import com.talhanation.workers.world.WorkAreaIndex;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The workers of a claim for the Governor screen, and the hand-over of workers to the Governor.
 * A worker of the Governor carries the claim ({@link AbstractWorkerEntity#getGovernorClaim()}): the Governor plans
 * with him and gives him a work area. He stays a normal unit of the owner.
 */
public final class GovernorWorkers {

    private static final String DOT = " \u00B7 ";

    private GovernorWorkers() {
    }

    /** A worker of the Governor of this claim: hired by him or handed over (then in the garrison). */
    public static boolean isGovernorWorker(AbstractWorkerEntity worker, UUID claim) {
        return claim.equals(worker.getGovernorClaim()) || claim.equals(worker.getGarrisonClaim());
    }

    /**
     * A worker of a handed-over group becomes a worker of the claim. Recruits then puts him into the garrison
     * like a soldier: he leaves his group, takes no player commands, gets food and pay from the Governor's posts.
     */
    public static boolean handOver(GovernorContext ctx, AbstractRecruitEntity unit) {
        if (!(unit instanceof AbstractWorkerEntity worker)) return false;
        UUID owner = ctx.getOwner();
        if (owner == null || !owner.equals(worker.getOwnerUUID())) return false;
        worker.setGovernorClaim(ctx.getClaimId());
        letWork(worker);
        return true;
    }

    /**
     * A worker of the Governor works on his own: "wander freely" (0), the work goals then set "working" (6)
     * themselves. Following (1), holding a position (2, 4), going back (3) or protecting (5) would keep him from
     * his work area; working and wandering stay.
     */
    public static void letWork(AbstractWorkerEntity worker) {
        int state = worker.getFollowState();
        if (state == 0 || state == 6) return;
        worker.setFollowState(0);
    }

    /** Back to the owner (released from the garrison): the Governor no longer plans with him. */
    public static void release(AbstractRecruitEntity unit) {
        if (unit instanceof AbstractWorkerEntity worker) worker.setGovernorClaim(null);
    }

    /**
     * "workers": all workers of the owner in the claim (page Workers of the production tab),
     * "units": the ones of the Governor (shown in the garrison tab of Recruits).
     */
    public static void write(GovernorContext ctx, CompoundTag tag) {
        UUID owner = ctx.getOwner();
        RecruitsClaim claim = ctx.getClaim();
        if (owner == null || claim.getClaimedChunks().isEmpty()) return;
        ServerLevel level = ctx.getLevel();

        List<AbstractWorkerEntity> workers = new ArrayList<>(level.getEntitiesOfClass(AbstractWorkerEntity.class,
                GovernorManager.getClaimBox(level, claim, 64),
                w -> w.isAlive() && w.isOwned() && owner.equals(w.getOwnerUUID())
                        && (isGovernorWorker(w, claim.getUUID()) || GovernorManager.isInClaim(claim, w.blockPosition()))));
        // the Governor's first, then by profession
        workers.sort((a, b) -> {
            boolean ga = isGovernorWorker(a, claim.getUUID());
            boolean gb = isGovernorWorker(b, claim.getUUID());
            if (ga != gb) return ga ? -1 : 1;
            return a.getType().getDescriptionId().compareTo(b.getType().getDescriptionId());
        });

        ListTag all = new ListTag();
        ListTag units = new ListTag();
        for (AbstractWorkerEntity worker : workers) {
            boolean governor = isGovernorWorker(worker, claim.getUUID());
            CompoundTag entry = new CompoundTag();
            entry.putUUID("uuid", worker.getUUID());
            entry.putString("type", BuiltInRegistries.ENTITY_TYPE.getKey(worker.getType()).toString());
            entry.putString("name", worker.getName().getString());
            entry.putString("status", Component.Serializer.toJson(status(level, worker)));
            entry.putBoolean("gov", governor);
            if (all.size() < 64) all.add(entry);
            if (governor && units.size() < 64) units.add(entry.copy());
        }
        tag.put("workers", all);
        tag.put("units", units);
    }

    /** Work area, missing tool and what he waits for, e.g. "Farm, no tool". */
    private static Component status(ServerLevel level, AbstractWorkerEntity worker) {
        List<Component> parts = new ArrayList<>();
        List<UUID> areaIds = worker.getAssignedWorkAreas();
        UUID areaId = areaIds.isEmpty() ? null : areaIds.get(0);
        AbstractWorkAreaEntity area = areaId == null ? null : WorkAreaIndex.get(level).get(areaId, AbstractWorkAreaEntity.class);
        ProductionStep step = area == null ? null : ProductionStep.forArea(area);
        Component areaName = step != null ? Component.translatable("gui.workers.governor.step." + step.getKey())
                : area != null ? area.getName() : null;
        if (areaName == null) parts.add(Component.translatable("gui.workers.governor.worker.no_area"));
        else if (areaIds.size() > 1) parts.add(Component.translatable("gui.workers.governor.worker.areas", areaName, areaIds.size()));
        else parts.add(areaName);

        Class<? extends Item> tool = GovernorMarket.toolOf(worker);
        if (tool != null && !GovernorMarket.hasTool(worker, tool)) parts.add(Component.translatable("gui.workers.governor.worker.no_tool"));

        for (NeededItem need : worker.neededItems) {
            if (!need.required) continue;
            // the cached sample item of the request, no registry scan for the screen
            if (!(need.getMatchKey() instanceof Item item)) continue;
            parts.add(Component.translatable("gui.workers.governor.worker.waits", new ItemStack(item).getHoverName()));
            break;
        }

        MutableComponent text = Component.empty();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) text.append(DOT);
            text.append(parts.get(i));
        }
        return text;
    }
}
