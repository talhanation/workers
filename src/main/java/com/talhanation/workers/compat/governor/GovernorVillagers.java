package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.config.RecruitsServerConfig;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsVillage;
import com.talhanation.workers.entities.workarea.StorageArea;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The village grows: more inhabitants mean more nobles, and nobles are where the Governor hires. Villagers breed
 * when there are free beds and they have food (the kitchen feeds them). So while the village has to grow, the
 * Governor builds villager houses first and keeps more beds free.
 */
final class GovernorVillagers {

    /** Food points a villager needs to breed. */
    private static final int BREED_FOOD = 12;
    /** Food items the Governor hands out per day at most. */
    private static final int MAX_FOOD_PER_DAY = 48;

    private GovernorVillagers() {
    }

    /**
     * The village has to grow: a building waits for a worker that no noble offers, or the village has fewer
     * inhabitants than the next noble needs.
     */
    static boolean needsGrowth(GovernorContext ctx, CompoundTag md) {
        List<RecruitsVillage> villages = ctx.getVillages();
        if (villages.isEmpty()) return false;

        ListTag steps = md.getList("steps", Tag.TAG_COMPOUND);
        for (int i = 0; i < steps.size(); i++) {
            CompoundTag step = steps.getCompound(i);
            if (step.getInt("state") == GovernorProduction.STATE_BLOCKED && step.getString("reason").equals("no_worker")) return true;
        }

        int nobles = 0;
        for (RecruitsVillage village : villages) nobles += village.nobles.size();
        if (nobles >= RecruitsServerConfig.NobleMaxPerVillage.get() * villages.size()) return false;
        int next = RecruitsServerConfig.NobleMinInhabitants.get() + RecruitsServerConfig.NobleInhabitantsPerAdditional.get() * nobles;
        return ctx.getInhabitants() < next;
    }
}
