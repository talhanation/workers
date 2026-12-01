package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.workarea.BuildArea;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The fields and the piles of hay of a generated village take much room: the builders take them away, one after
 * another, and the ground is free for plots (the hay is full of wheat for the storage). A field becomes a layer of
 * dirt at its middle height (farmland, water and the log frame become dirt), above it everything up to
 * {@link #CLEAR_HEIGHT} blocks goes: crops, fences, the hay.
 * Until then the field stands in the way of the layout like a building ({@link ClaimScan#obstacles}).
 */
public final class VanillaFarms {

    /** Entry of the build list. */
    public static final String TYPE = "clear_farms";
    /** Type of the build of one field. */
    static final String BUILD_TYPE = "clear_farm";
    /** Blocks above the ground the clearing takes away (piles of hay are up to 3 high). */
    public static final int CLEAR_HEIGHT = 4;

    private VanillaFarms() {
    }

    static String key(int[] box) {
        return box[0] + "," + box[1] + "," + box[2] + "," + box[3];
    }

    static boolean isCleared(CompoundTag md, int[] box) {
        return md.getCompound("farmsCleared").getBoolean(key(box));
    }

    /** The field is gone: the layout may use the ground (the chunks are scanned again after the build). */
    public static void onFinished(CompoundTag md, CompoundTag build) {
        CompoundTag cleared = md.getCompound("farmsCleared");
        cleared.putBoolean(build.getString("farm"), true);
        md.put("farmsCleared", cleared);
    }

    /** Status of the village fields for the build list. Starts taking the next one away if {@code mayStart}. */
    public static CompoundTag next(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds,
                                   @Nullable String startReason, boolean mayStart, Map<Item, Integer> needs) {
        CompoundTag status = new CompoundTag();
        status.putString("type", TYPE);

        List<int[]> open = new ArrayList<>();
        int total = 0;
        for (int[] farm : ClaimScan.villageFarms(md)) {
            if (!inClaim(inv, farm)) continue;
            total++;
            if (!isCleared(md, farm)) open.add(farm);
        }
        String progress = (total - open.size()) + "/" + total;
        if (total == 0) return state(status, GovernorProduction.STATE_DONE, "not_needed", "");
        if (open.isEmpty()) return state(status, GovernorProduction.STATE_DONE, "done", "");
        // one field at a time
        for (String key : builds.getAllKeys()) {
            if (builds.getCompound(key).getString("type").equals(BUILD_TYPE)) {
                return state(status, GovernorProduction.STATE_BUILDING, "clearing", progress);
            }
        }
        if (startReason != null) return state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
        if (!mayStart) return state(status, GovernorProduction.STATE_WAITING, "builder_busy", progress);

        ServerLevel level = inv.level;
        for (int[] farm : open) {
            if (!isLoaded(level, farm)) continue;
            int targetY = Terraform.middleY(level, farm[0], farm[1], farm[2], farm[3]);
            Map<Item, Integer> missing = new LinkedHashMap<>();
            String[] cost = GovernorProduction.costProblem(ctx, materials(level, farm, targetY), inv, missing);
            if (cost != null) {
                for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
                return state(status, GovernorProduction.STATE_BLOCKED, cost[0], cost[1]);
            }
            // the Governor marks out the site himself
            if (!GovernorWalk.ready(ctx, Terraform.origin(farm[2], farm[1], targetY))) {
                return state(status, GovernorProduction.STATE_WAITING, GovernorWalk.WALKING, progress);
            }
            CompoundTag slab = Terraform.slab(level, farm[0], farm[1], farm[2], farm[3], targetY, true);
            BuildArea area = GovernorProduction.createArea(level, ctx, inv, farm[2] - farm[0] + 1, 1 + CLEAR_HEIGHT, farm[3] - farm[1] + 1, slab, false, true);
            area.clearHeight = CLEAR_HEIGHT;
            GovernorProduction.startBuild(level, area, Terraform.origin(farm[2], farm[1], targetY), Direction.SOUTH);
            String[] unpaid = GovernorProduction.payStarted(ctx, area);
            if (unpaid != null) return state(status, GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);

            CompoundTag build = new CompoundTag();
            build.putString("type", BUILD_TYPE);
            build.putString("farm", key(farm));
            build.putLong("day", ctx.getDay());
            builds.put(area.getUUID().toString(), build);
            status.putBoolean("started", true);
            return state(status, GovernorProduction.STATE_BUILDING, "clearing", progress);
        }
        return state(status, GovernorProduction.STATE_WAITING, "not_loaded", progress);
    }

    /**
     * Dirt for the water; lower ground is not filled ({@link Terraform#slab} with clear). Farmland gives its dirt
     * back when broken (the builder keeps what he breaks), so mostly nothing has to come from the storage.
     */
    private static List<ItemStack> materials(ServerLevel level, int[] farm, int targetY) {
        int need = 0;
        int back = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = farm[0]; x <= farm[2]; x++) {
            for (int z = farm[1]; z <= farm[3]; z++) {
                int y = Terraform.groundY(level, pos, x, z);
                BlockState ground = level.getBlockState(pos.set(x, y, z));
                if (y < targetY) continue;
                if (!ground.getFluidState().isEmpty()) need++;
                else if (ground.is(Blocks.FARMLAND)) back++;
            }
        }
        List<ItemStack> list = new ArrayList<>();
        if (need > back) list.add(new ItemStack(Items.DIRT, need - back));
        return list;
    }

    private static boolean inClaim(ClaimInventory inv, int[] box) {
        for (int cx = box[0] >> 4; cx <= box[2] >> 4; cx++) {
            for (int cz = box[1] >> 4; cz <= box[3] >> 4; cz++) {
                if (!inv.containsChunk(cx, cz)) return false;
            }
        }
        return true;
    }

    private static boolean isLoaded(ServerLevel level, int[] box) {
        for (int cx = box[0] >> 4; cx <= box[2] >> 4; cx++) {
            for (int cz = box[1] >> 4; cz <= box[3] >> 4; cz++) {
                if (!level.hasChunk(cx, cz)) return false;
            }
        }
        return true;
    }

    private static CompoundTag state(CompoundTag status, int state, String reason, String arg) {
        status.putInt("state", state);
        status.putString("reason", reason);
        status.putString("arg", arg);
        return status;
    }
}
