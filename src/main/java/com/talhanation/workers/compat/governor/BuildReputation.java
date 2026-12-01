package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.VillageEvents;
import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.world.NobleReputation;
import com.talhanation.recruits.world.RecruitsVillage;
import com.talhanation.recruits.world.RecruitsVillageManager;
import com.talhanation.workers.entities.workarea.BuildArea;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;

import javax.annotation.Nullable;
import java.util.UUID;

/**
 * The village thanks the claim for what the Governor builds for it (also what the player planned in the plan tab,
 * the Governor builds that too): reputation of the owner in the nearest village of the claim, his faction half of it
 * (see {@link RecruitsVillageManager#addReputation}).
 * <ul>
 *     <li>a villager house: {@link #PER_BED} per bed (small 2, medium 4, large 8),</li>
 *     <li>a workplace for a villager profession: {@link #WORKPLACE},</li>
 *     <li>a wall piece: {@link #WALL_PIECE}, a gate {@link #GATE}.</li>
 * </ul>
 * At most {@link #DAILY_CAP} per village and day. Every place counts once: taking a building away and building it
 * again, a repair or a higher level of the wall on the same place give nothing.
 */
public final class BuildReputation {

    public static final int PER_BED = 2;
    public static final int WORKPLACE = 3;
    public static final int WALL_PIECE = 1;
    public static final int GATE = 2;
    public static final int DAILY_CAP = 10;

    private BuildReputation() {
    }

    /** A finished house or workplace of the Governor. */
    static void onBuilding(GovernorContext ctx, CompoundTag md, String type, BuildArea area) {
        int points;
        if (type.equals(VillagerJobPlanner.TYPE)) {
            points = WORKPLACE;
        } else {
            int beds = bedsOf(type);
            if (beds <= 0) return;
            points = PER_BED * beds;
        }
        BlockPos pos = BlockPos.containing(area.getArea().getCenter());
        give(ctx, md, "b:" + pos.getX() + "," + pos.getZ(), points, pos);
    }

    /** Finished wall pieces of the Governor (keys "place@level"; gates end their place with ":g"). Not the ones taken away. */
    static void onWall(GovernorContext ctx, CompoundTag md, String pieceKeys, BuildArea area) {
        CompoundTag walls = md.getCompound("walls");
        BlockPos pos = BlockPos.containing(area.getArea().getCenter());
        for (String key : pieceKeys.split(";")) {
            if (key.isEmpty()) continue;
            CompoundTag entry = walls.getCompound(key);
            // a piece being taken away (the claim grew) is no gift to the village
            if (entry.isEmpty() || WallPlanner.isRemoving(entry)) continue;
            int at = key.indexOf('@');
            String place = at < 0 ? key : key.substring(0, at);
            give(ctx, md, "w:" + place, place.endsWith(":g") ? GATE : WALL_PIECE, pos);
        }
    }

    /** Beds of a villager house by its step key ("villager_house_medium"), 0 for other buildings. */
    private static int bedsOf(String type) {
        for (ProductionStep step : new ProductionStep[]{ProductionStep.HOUSE_SMALL, ProductionStep.HOUSE_MEDIUM, ProductionStep.HOUSE_LARGE}) {
            if (!step.getKey().equals(type)) continue;
            int index = com.talhanation.workers.world.template.TemplateSlot.sizeIndex(step.getSize());
            return index < 0 ? 0 : com.talhanation.workers.world.template.TemplateSlot.HOUSE_BEDS[index];
        }
        return 0;
    }

    private static void give(GovernorContext ctx, CompoundTag md, String place, int points, BlockPos pos) {
        RecruitsVillageManager manager = VillageEvents.villageManager;
        UUID owner = ctx.getOwner();
        if (manager == null || owner == null || points <= 0 || !RecruitsVillageManager.isReputationEnabled()) return;

        // every place once
        CompoundTag places = md.getCompound("repPlaces");
        if (places.contains(place)) return;
        RecruitsVillage village = nearestVillage(ctx, pos);
        if (village == null) return;
        places.putBoolean(place, true);
        md.put("repPlaces", places);

        // at most DAILY_CAP per village and day
        CompoundTag today = md.getCompound("repToday");
        long day = ctx.getDay();
        if (today.getLong("day") != day) {
            today = new CompoundTag();
            today.putLong("day", day);
        }
        String id = village.getId().toString();
        int given = today.getInt(id);
        int add = Math.min(points, DAILY_CAP - given);
        if (add <= 0) return;
        today.putInt(id, given + add);
        md.put("repToday", today);

        String faction = ctx.getFactionId();
        manager.addReputation(village, new RecruitsVillageManager.Actor(owner, faction == null || faction.isEmpty() ? null : faction), add);
        GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.reputation_build",
                "The village is grateful for the new building: reputation %s", NobleReputation.format(add)));
    }

    /** The village of the claim nearest to the building, null if the claim has none. */
    @Nullable
    private static RecruitsVillage nearestVillage(GovernorContext ctx, BlockPos pos) {
        RecruitsVillage best = null;
        double bestDistance = Double.MAX_VALUE;
        for (RecruitsVillage village : ctx.getVillages()) {
            double distance = village.getCenter().distSqr(pos);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = village;
            }
        }
        return best;
    }
}
