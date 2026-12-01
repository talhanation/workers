package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.workers.entities.workarea.BuildArea;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Buildings of a generated village that stand where the wall goes are taken away by the builders. The wall finds
 * them when a piece can not be placed ({@link #markBlocking}); the house is then cleared down to the ground around
 * it, one chunk part after another (only the parts inside the claim), and the wall pieces it blocked are tried again.
 * <p>
 * The middle of the village (the piece with the bell) is never taken away.
 */
public final class VillageHouses {

    /** Type of the build of one part of a house. */
    static final String BUILD_TYPE = "clear_house";
    /** Highest building the clearing takes away above the ground. */
    private static final int MAX_CLEAR_HEIGHT = 32;

    private VillageHouses() {
    }

    static String key(int[] box) {
        return box[0] + "," + box[1] + "," + box[2] + "," + box[3];
    }

    /** The house is gone: no obstacle for the layout any more. */
    public static boolean isCleared(CompoundTag md, int[] box) {
        return md.getCompound("housesCleared").getBoolean(key(box));
    }

    /**
     * A wall piece can not be placed on this footprint: the village houses under it (in the claim, not the middle of
     * the village) are noted to be taken away.
     * @return true if a house stands there
     */
    static boolean markBlocking(GovernorContext ctx, CompoundTag md, ClaimInventory inv, String pieceKey, int minX, int minZ, int maxX, int maxZ) {
        boolean found = false;
        CompoundTag houses = md.getCompound("houseClear");
        for (int[] house : ClaimScan.villageHouses(md)) {
            if (house[2] < minX || house[0] > maxX || house[3] < minZ || house[1] > maxZ) continue;
            if (isCleared(md, house) || hasBell(ctx, house)) continue;

            String key = key(house);
            CompoundTag entry = houses.getCompound(key);
            if (entry.isEmpty()) {
                CompoundTag parts = new CompoundTag();
                for (int cx = house[0] >> 4; cx <= house[2] >> 4; cx++) {
                    for (int cz = house[1] >> 4; cz <= house[3] >> 4; cz++) {
                        if (inv.containsChunk(cx, cz)) parts.putBoolean(Long.toString(ChunkPos.asLong(cx, cz)), true);
                    }
                }
                if (parts.isEmpty()) continue;
                entry.putIntArray("box", house);
                entry.put("parts", parts);
            }
            Set<String> pieces = new LinkedHashSet<>(Arrays.asList(entry.getString("pieces").split(";")));
            pieces.remove("");
            pieces.add(pieceKey);
            entry.putString("pieces", String.join(";", pieces));
            houses.put(key, entry);
            found = true;
        }
        if (found) md.put("houseClear", houses);
        return found;
    }

    /** True while houses wait to be taken away. */
    static boolean hasOpen(CompoundTag md) {
        return !md.getCompound("houseClear").isEmpty();
    }

    /**
     * Starts taking away the next part of a house if no other part is taken away right now.
     * @return the status of the wall entry if a part was started (or the cost is missing), else null
     */
    @Nullable
    static CompoundTag next(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds, CompoundTag status,
                            boolean mayStart, Map<Item, Integer> needs) {
        CompoundTag houses = md.getCompound("houseClear");
        if (houses.isEmpty() || !mayStart) return null;
        // one part at a time
        for (String key : builds.getAllKeys()) {
            if (builds.getCompound(key).getString("type").equals(BUILD_TYPE)) return null;
        }

        ServerLevel level = inv.level;
        for (String key : new ArrayList<>(houses.getAllKeys())) {
            CompoundTag entry = houses.getCompound(key);
            int[] house = entry.getIntArray("box");
            CompoundTag parts = entry.getCompound("parts");
            if (house.length != 4 || parts.isEmpty()) {
                houses.remove(key);
                continue;
            }
            if (!isLoaded(level, house)) continue;
            int targetY = groundAround(level, house);

            for (String partKey : parts.getAllKeys()) {
                ChunkPos chunk = new ChunkPos(Long.parseLong(partKey));
                int minX = Math.max(house[0], chunk.getMinBlockX());
                int minZ = Math.max(house[1], chunk.getMinBlockZ());
                int maxX = Math.min(house[2], chunk.getMaxBlockX());
                int maxZ = Math.min(house[3], chunk.getMaxBlockZ());
                int clear = clearHeight(level, minX, minZ, maxX, maxZ, targetY);

                Map<Item, Integer> missing = new LinkedHashMap<>();
                String[] cost = GovernorProduction.costProblem(ctx, materials(level, minX, minZ, maxX, maxZ, targetY), inv, missing);
                if (cost != null) {
                    for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
                    md.put("houseClear", houses);
                    return state(status, GovernorProduction.STATE_BLOCKED, cost[0], cost[1]);
                }
                BlockPos origin = Terraform.origin(maxX, minZ, targetY);
                // the Governor marks out the site himself
                if (!GovernorWalk.ready(ctx, origin)) {
                    md.put("houseClear", houses);
                    return state(status, GovernorProduction.STATE_WAITING, GovernorWalk.WALKING, "");
                }
                CompoundTag slab = Terraform.slab(level, minX, minZ, maxX, maxZ, targetY, true);
                BuildArea area = GovernorProduction.createArea(level, ctx, inv, maxX - minX + 1, 1 + clear, maxZ - minZ + 1, slab, false, true);
                area.clearHeight = clear;
                GovernorProduction.startBuild(level, area, origin, Direction.SOUTH);
                String[] unpaid = GovernorProduction.payStarted(ctx, area);
                if (unpaid != null) {
                    md.put("houseClear", houses);
                    return state(status, GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);
                }

                CompoundTag build = new CompoundTag();
                build.putString("type", BUILD_TYPE);
                build.putString("house", key);
                build.putString("part", partKey);
                build.putLong("day", ctx.getDay());
                builds.put(area.getUUID().toString(), build);
                md.put("houseClear", houses);
                GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.house_cleared",
                        "A village house at %s, %s is taken away for the wall", (house[0] + house[2]) / 2, (house[1] + house[3]) / 2));
                status.putBoolean("started", true);
                return state(status, GovernorProduction.STATE_BUILDING, "wall_clearing", "");
            }
        }
        md.put("houseClear", houses);
        return null;
    }

    /** A part is taken away. When the last one is gone, the wall pieces it blocked are tried again. */
    public static void onFinished(CompoundTag md, CompoundTag build) {
        CompoundTag houses = md.getCompound("houseClear");
        String key = build.getString("house");
        CompoundTag entry = houses.getCompound(key);
        if (entry.isEmpty()) return;
        CompoundTag parts = entry.getCompound("parts");
        parts.remove(build.getString("part"));
        entry.put("parts", parts);
        if (parts.isEmpty()) {
            houses.remove(key);
            CompoundTag cleared = md.getCompound("housesCleared");
            cleared.putBoolean(key, true);
            md.put("housesCleared", cleared);
            WallPlanner.retry(md, entry.getString("pieces"));
        }
        else houses.put(key, entry);
        md.put("houseClear", houses);
    }

    // ------------------------------------------------------------------ helpers

    /** The piece with the bell is the middle of the village: it stays. */
    private static boolean hasBell(GovernorContext ctx, int[] box) {
        for (BlockPos bell : GovernorManager.findBells(ctx.getLevel(), ctx.getClaim())) {
            if (bell.getX() >= box[0] && bell.getX() <= box[2] && bell.getZ() >= box[1] && bell.getZ() <= box[3]) return true;
        }
        return false;
    }

    /** Middle height of the natural ground just around the house: the house is cleared down to it. */
    static int groundAround(ServerLevel level, int[] house) {
        List<Integer> heights = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = house[0] - 1; x <= house[2] + 1; x++) {
            for (int z = house[1] - 1; z <= house[3] + 1; z++) {
                if (x >= house[0] && x <= house[2] && z >= house[1] && z <= house[3]) continue;
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                int y = Terraform.groundY(level, pos, x, z);
                BlockState ground = level.getBlockState(pos.set(x, y, z));
                if (SiteFinder.isNaturalGround(ground) || ClaimScan.isRoadSurface(ground)) heights.add(y);
            }
        }
        if (heights.isEmpty()) {
            // nothing natural around: the lowest column of the house
            int lowest = Integer.MAX_VALUE;
            for (int x = house[0]; x <= house[2]; x++) {
                for (int z = house[1]; z <= house[3]; z++) lowest = Math.min(lowest, Terraform.groundY(level, pos, x, z));
            }
            return lowest;
        }
        Collections.sort(heights);
        return heights.get(heights.size() / 2);
    }

    /** Blocks above the ground up to the roof of the part. */
    static int clearHeight(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY) {
        int top = targetY;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) top = Math.max(top, Terraform.groundY(level, pos, x, z));
        }
        return Math.max(1, Math.min(MAX_CLEAR_HEIGHT, top - targetY + 1));
    }

    /** Dirt for the floor of the house: everything built on the ground layer becomes dirt ({@link Terraform#slab} with clear). */
    static List<ItemStack> materials(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int targetY) {
        int need = 0;
        // the same cover the clearing slab puts there (sand in a desert)
        Item cover = Terraform.surroundingMaterial(level, minX, minZ, maxX, maxZ).getBlock().asItem();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (Terraform.groundY(level, pos, x, z) < targetY) continue;
                BlockState atTarget = level.getBlockState(pos.set(x, targetY, z));
                if (SiteFinder.isNaturalGround(atTarget)) continue;
                // a path gives its dirt back when it is broken
                if (ClaimScan.isPath(atTarget) && cover == Items.DIRT) continue;
                need++;
            }
        }
        List<ItemStack> list = new ArrayList<>();
        if (need > 0) list.add(new ItemStack(cover, need));
        return list;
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
