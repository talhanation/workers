package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.client.gui.component.UnitIcons;
import com.talhanation.recruits.entities.AbstractRecruitEntity;
import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.entities.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

/**
 * Unit icons of the workers for the screens of Recruits (inventory, Governor garrison, lists), in the style of
 * the Recruits unit icons. Only called with a Recruits that has the Governor API (and with it {@link UnitIcons#register}).
 */
@OnlyIn(Dist.CLIENT)
public final class WorkersUnitIcons {

    private WorkersUnitIcons() {
    }

    public static void register() {
        icon(FarmerEntity.class, "farmer");
        icon(LumberjackEntity.class, "lumberjack");
        icon(MinerEntity.class, "miner");
        icon(BuilderEntity.class, "builder");
        icon(MerchantEntity.class, "merchant");
        icon(FishermanEntity.class, "fisherman");
        icon(AnimalFarmerEntity.class, "animal_farmer");
        icon(CookEntity.class, "cook");
        icon(CraftsmanEntity.class, "craftsman");
        icon(StorekeeperEntity.class, "storekeeper");
        icon(CourierEntity.class, "courier");
    }

    private static void icon(Class<? extends AbstractRecruitEntity> type, String name) {
        UnitIcons.register(type, new ResourceLocation(WorkersMain.MOD_ID, name),
                new ResourceLocation(WorkersMain.MOD_ID, "textures/gui/image/unit/" + name + ".png"));
    }
}
