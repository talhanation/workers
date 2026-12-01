package com.talhanation.workers.mixin;

import com.talhanation.recruits.entities.VillagerNobleEntity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Empty: the Noble's extra progress for workers is now a trade rule (WorkersServerConfig.WorkerTradeExperience,
 * registered in VillagerEvents.registerWorkerTrades). Can be removed together with its entry in the mixin config.
 */
@Mixin(value = VillagerNobleEntity.class, remap = false)
public abstract class MixinVillagerNoble {
}
