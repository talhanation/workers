package com.talhanation.workers.client;

import com.talhanation.recruits.client.ClientManager;
import com.talhanation.recruits.world.RecruitsClaim;
import com.talhanation.recruits.world.RecruitsClaimManager;
import com.talhanation.workers.WorkAreaTypes;
import com.talhanation.workers.config.BuildMode;
import com.talhanation.workers.config.BuildPaymentMode;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.world.VillagerPriceTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;

public class WorkersClientManager {

    public static boolean configValueWorkAreaOnlyInFactionClaim;
    public static BuildMode buildMode = BuildMode.FREE;
    public static BuildPaymentMode buildPaymentMode = BuildPaymentMode.MATERIALS;
    public static ItemStack currency = new ItemStack(Items.EMERALD);
    public static List<String> serverBuildingPresetNames = new ArrayList<>();
    public static boolean configValueOnlyBuildings;
    public static Map<Item, VillagerPriceTable.Entry> villagerPrices = new HashMap<>();
    /** Work areas are drawn and can be clicked; off: hidden like the areas of someone else. Only for this client. */
    public static boolean showAreas = true;
    /** The area is drawn for this player: "Show Areas" on and he is the owner, of its faction or an admin. */
    public static boolean canSee(AbstractWorkAreaEntity area) {
        Player player = Minecraft.getInstance().player;
        return player != null && showAreas && area.canPlayerSee(player);
    }

    /** The area can be aimed at: seen, and the hand is empty (with a block or an item the click goes to the block behind). */
    public static boolean canPick(AbstractWorkAreaEntity area) {
        if (!canSee(area)) return false;
        Player player = Minecraft.getInstance().player;
        return player.getMainHandItem().isEmpty();
    }

    public static boolean isInFactionClaim(BlockPos pos, WorkAreaTypes type){
        if(configValueOnlyBuildings && type != WorkAreaTypes.BUILDING) return false;

        if(!configValueWorkAreaOnlyInFactionClaim) return true;

        if (pos == null) return false;
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);
        RecruitsClaim claim = RecruitsClaimManager.getClaimAt(chunkPos, ClientManager.recruitsClaims);
        if (claim == null) return false;
        if(ClientManager.ownFaction == null) return false;

        return claim.containsChunk(chunkPos) && claim.getOwnerFaction().getStringID().equals(ClientManager.ownFaction.getStringID());
    }
}
