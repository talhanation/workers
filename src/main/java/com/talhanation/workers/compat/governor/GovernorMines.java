package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.MinerEntity;
import com.talhanation.workers.entities.workarea.MiningArea;
import com.talhanation.workers.init.ModEntityTypes;
import com.talhanation.workers.world.WorkAreaIndex;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The mines of the Governor. The mine building is only the entrance: its template (type mine) holds a mining area
 * where the stairs begin, facing the way they go. Once the entrance stands, the Governor makes that area stairs down
 * to {@link #STAIRS_DEPTH} blocks below the surface. When the stairs are dug, tunnels of 3x3 follow at the bottom,
 * one after another: a main tunnel towards where the claim reaches farthest (straight on, left or right), then side
 * tunnels every {@link #BRANCH_SPACING} blocks to the left and the right, and a second main tunnel with its side
 * tunnels in the next best direction. Tunnels are cut to the claim, so a small claim gets shorter tunnels instead of
 * none. When the level is dug out, the next stairs goes down from the place of the level with the most room (the
 * start or the end of a tunnel), as deep as the claim allows, and so on until the bottom of the world.
 * The miners of the mine move on to the next area; a finished one is removed, the last one stays, so the mine
 * counts as built.
 */
public final class GovernorMines {

    /** Blocks the stairs go down from the surface. */
    static final int STAIRS_DEPTH = 40;
    private static final int STAIRS_WIDTH = 3;
    private static final int TUNNEL_SIZE = 3;
    private static final int MAIN_LENGTH = 32;
    private static final int BRANCH_LENGTH = 16;
    private static final int BRANCH_SPACING = 6;
    /** Stairs less deep than this are not worth it: the mine is done. */
    private static final int MIN_STAIRS_DEPTH = 8;
    /** Blocks looked ahead for the room of the claim in a direction. */
    private static final int MAX_ROOM = 256;
    /** Tunnels shorter than this (cut at the claim border) are left out. */
    private static final int MIN_TUNNEL = 4;
    /** A second main tunnel needs this much room. */
    private static final int MIN_SECOND_MAIN = 8;
    /** Version of the mine plan: mines finished by an older version go on with this one. */
    private static final int PLAN_VERSION = 2;

    private static final int STAGE_STAIRS = 0;
    private static final int STAGE_TUNNELS = 1;
    private static final int STAGE_DONE = 2;
    /** The entrance holds a mining area in levels: it goes straight down, see {@link GovernorDeposits}. */
    private static final int STAGE_LEVELS = 3;
    /** Times an area that was given up without being dug (no pickaxe, no way) is made again before the mine goes on. */
    private static final int MAX_RETRIES = 3;

    /** One tunnel: the corner it starts from (the floor row), the way it goes, its length. */
    private record Tunnel(BlockPos origin, Direction facing, int length) {
    }

    private GovernorMines() {
    }

    /** Every planning: the mines whose entrance stands get their stairs, then tunnel after tunnel. */
    static void update(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        CompoundTag mines = md.getCompound("mines");
        ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag plot = plots.getCompound(i);
            if (!plot.getString("step").equals(ProductionStep.MINE.getKey()) || plot.getInt("state") != VillageLayout.BUILT) continue;
            String id = Integer.toString(plot.getInt("id"));
            CompoundTag mine = mines.getCompound(id);
            update(ctx, md, inv, plot, mine, mines);
            mines.put(id, mine);
        }
        md.put("mines", mines);
    }

    private static void update(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag plot, CompoundTag mine, CompoundTag mines) {
        ServerLevel level = inv.level;
        if (!mine.contains("stage")) {
            // the area of the entrance template becomes the stairs
            MiningArea entry = entryArea(inv, VillageLayout.rect(plot), mines);
            if (entry == null) return;
            if (entry.isLevels()) {
                // a mine in levels (over a deposit or a quarry): no stairs and tunnels, it goes down level by level
                GovernorDeposits.adopt(md, entry);
                mine.putInt("stage", STAGE_LEVELS);
                mine.putUUID("area", entry.getUUID());
                mine.putLong("pos", entry.getOnPos().asLong());
                GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.mine_levels",
                        "The mine at %s, %s, %s goes down level by level", entry.getBlockX(), entry.getBlockY(), entry.getBlockZ()));
                return;
            }
            makeStairs(level, entry, stairsRoom(inv, entry.getOnPos(), entry.getFacing()));
            mine.putInt("version", PLAN_VERSION);
            mine.putInt("stage", STAGE_STAIRS);
            mine.putUUID("area", entry.getUUID());
            mine.putLong("pos", entry.getOnPos().asLong());
            mine.putLong("origin", entry.getOnPos().asLong());
            mine.putInt("facing", entry.getFacing().get2DDataValue());
            mine.putInt("height", entry.getHeightSize());
            mine.putInt("width", entry.getWidthSize());
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.mine_stairs",
                    "The mine at %s, %s, %s goes down", entry.getBlockX(), entry.getBlockY(), entry.getBlockZ()));
            return;
        }
        // levels: GovernorDeposits takes it down
        if (mine.getInt("stage") == STAGE_LEVELS) return;
        BlockPos pos = BlockPos.of(mine.getLong("pos"));
        if (!level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) return;
        if (mine.getInt("stage") == STAGE_DONE && mine.getInt("version") < PLAN_VERSION && stairsDug(level, mine)) {
            // finished by an older version (tunnels that did not fit the claim, no room for the next stairs):
            // the level is planned again with tunnels cut to the claim, dug tunnels are left out
            mine.putInt("version", PLAN_VERSION);
            mine.putInt("retries", 0);
            mine.putInt("stage", STAGE_STAIRS);
            mine.putInt("next", 0);
            mine.remove("tunnel");
            mine.remove("tunnel2");
        }
        if (mine.getInt("stage") == STAGE_DONE) {
            // "dug out" without stairs (older versions gave the areas up without a pickaxe): once more from the top
            if (!stairsDug(level, mine) && mine.getInt("retries") < MAX_RETRIES) retryStairs(ctx, md, inv, mine, null);
            return;
        }

        // the area being dug; unloaded: wait, removed by a player: go on
        MiningArea current = mine.hasUUID("area") ? WorkAreaIndex.get(level).get(mine.getUUID("area"), MiningArea.class) : null;
        if (current != null && !current.isDone()) return;

        // done or gone, but not dug (given up): made again a few times before the mine goes on
        if (mine.getInt("stage") == STAGE_STAIRS && !stairsDug(level, mine) && mine.getInt("retries") < MAX_RETRIES) {
            retryStairs(ctx, md, inv, mine, current);
            return;
        }
        List<Tunnel> planned = mine.getInt("stage") == STAGE_TUNNELS ? tunnels(inv, mine) : List.of();
        if (mine.getInt("stage") == STAGE_TUNNELS && mine.getInt("next") > 0 && !planned.isEmpty() && mine.getInt("retries") < MAX_RETRIES) {
            Tunnel last = planned.get(Math.min(mine.getInt("next"), planned.size()) - 1);
            if (!tunnelDug(level, last) && fits(inv, last)) {
                MiningArea again = createTunnel(ctx, inv, last);
                if (mine.hasUUID("area")) moveMiners(inv, mine.getUUID("area"), again.getUUID());
                if (current != null) current.discard();
                mine.putUUID("area", again.getUUID());
                mine.putLong("pos", again.getOnPos().asLong());
                mine.putInt("retries", mine.getInt("retries") + 1);
                return;
            }
        }
        mine.putInt("retries", 0);

        // the stairs are dug: where the tunnels of this level go
        if (mine.getInt("stage") == STAGE_STAIRS) startTunnels(inv, mine);
        List<Tunnel> tunnels = tunnels(inv, mine);
        int next = mine.getInt("next");
        while (next < tunnels.size()) {
            Tunnel tunnel = tunnels.get(next++);
            if (!fits(inv, tunnel) || dugOut(level, tunnel)) continue;
            MiningArea area = createTunnel(ctx, inv, tunnel);
            // also when a player removed the last area: its miners keep working for the mine
            if (mine.hasUUID("area")) moveMiners(inv, mine.getUUID("area"), area.getUUID());
            if (current != null) current.discard();
            mine.putInt("stage", STAGE_TUNNELS);
            mine.putUUID("area", area.getUUID());
            mine.putLong("pos", area.getOnPos().asLong());
            mine.putInt("next", next);
            return;
        }
        mine.putInt("next", next);

        // the level is dug out: a second stairs further down
        MiningArea stairs = nextStairs(ctx, inv, mine);
        if (stairs != null) {
            if (mine.hasUUID("area")) moveMiners(inv, mine.getUUID("area"), stairs.getUUID());
            if (current != null) current.discard();
            mine.putInt("stage", STAGE_STAIRS);
            mine.putInt("level", mine.getInt("level") + 1);
            mine.putUUID("area", stairs.getUUID());
            mine.putLong("pos", stairs.getOnPos().asLong());
            mine.putLong("origin", stairs.getOnPos().asLong());
            mine.putInt("facing", stairs.getFacing().get2DDataValue());
            mine.putInt("height", stairs.getHeightSize());
            mine.putInt("width", stairs.getWidthSize());
            mine.putInt("next", 0);
            mine.remove("tunnel");
            mine.remove("tunnel2");
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.mine_stairs",
                    "The mine at %s, %s, %s goes down", stairs.getBlockX(), stairs.getBlockY(), stairs.getBlockZ()));
            return;
        }
        mine.putInt("stage", STAGE_DONE);
        GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.mine_done",
                "The mine at %s, %s, %s is dug out", pos.getX(), pos.getY(), pos.getZ()));
    }

    /** The last step of the stairs is free: they were dug, not given up. */
    private static boolean stairsDug(ServerLevel level, CompoundTag mine) {
        BlockPos origin = BlockPos.of(mine.getLong("origin"));
        Direction facing = Direction.from2DDataValue(mine.getInt("facing"));
        int bottomY = origin.getY() + 3 - (mine.getInt("height") - 1);
        BlockPos last = new BlockPos(origin.getX(), bottomY, origin.getZ()).relative(facing, mine.getInt("width"));
        if (!level.isLoaded(last)) return true;
        return level.getBlockState(last).isAir() && level.getBlockState(last.above()).isAir();
    }

    /** The start of the tunnel is free: it was dug, not given up. */
    private static boolean tunnelDug(ServerLevel level, Tunnel tunnel) {
        BlockPos start = tunnel.origin();
        if (!level.isLoaded(start)) return true;
        return level.getBlockState(start).isAir() && level.getBlockState(start.above()).isAir();
    }

    /** Start and end of the tunnel are free: nothing left to dig (a mine planned again by a newer version). */
    private static boolean dugOut(ServerLevel level, Tunnel tunnel) {
        BlockPos end = tunnel.origin().relative(tunnel.facing(), tunnel.length() - 1)
                .relative(tunnel.facing().getClockWise(), TUNNEL_SIZE - 1);
        if (!level.isLoaded(end)) return false;
        return tunnelDug(level, tunnel) && level.getBlockState(end).isAir() && level.getBlockState(end.above()).isAir();
    }

    /** The stairs of this level once more, from the same place: the miners of the mine take them. */
    private static void retryStairs(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag mine, @Nullable MiningArea current) {
        BlockPos origin = BlockPos.of(mine.getLong("origin"));
        if (!inv.level.isLoaded(origin)) return;
        MiningArea area = new MiningArea(ModEntityTypes.MININGAREA.get(), inv.level);
        area.setFacing(Direction.from2DDataValue(mine.getInt("facing")));
        area.moveTo(origin.above(), 0, 0);
        area.setTeamStringID(ctx.getFactionId());
        area.setDone(false);
        area.setPlayerName(ctx.getOwnerName());
        area.setPlayerUUID(inv.owner);
        area.setCustomName(Component.literal(""));
        makeStairs(inv.level, area, stairsRoom(inv, origin, area.getFacing()));
        inv.level.addFreshEntity(area);
        inv.areas.add(area);

        if (mine.hasUUID("area")) moveMiners(inv, mine.getUUID("area"), area.getUUID());
        if (current != null) current.discard();
        mine.putInt("stage", STAGE_STAIRS);
        mine.putUUID("area", area.getUUID());
        mine.putLong("pos", area.getOnPos().asLong());
        mine.putInt("height", area.getHeightSize());
        mine.putInt("width", area.getWidthSize());
        mine.putInt("next", 0);
        mine.remove("tunnel");
        mine.remove("tunnel2");
        mine.putInt("retries", mine.getInt("retries") + 1);
        GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.mine_stairs",
                "The mine at %s, %s, %s goes down", origin.getX(), origin.getY(), origin.getZ()));
    }

    /** The mining area of the entrance on the plot that no mine uses yet. */
    @Nullable
    private static MiningArea entryArea(ClaimInventory inv, int[] rect, CompoundTag mines) {
        List<UUID> used = new ArrayList<>();
        for (String key : mines.getAllKeys()) if (mines.getCompound(key).hasUUID("area")) used.add(mines.getCompound(key).getUUID("area"));
        for (MiningArea area : inv.areas(MiningArea.class)) {
            BlockPos pos = area.blockPosition();
            if (pos.getX() < rect[0] || pos.getX() > rect[2] || pos.getZ() < rect[1] || pos.getZ() > rect[3]) continue;
            if (!used.contains(area.getUUID())) return area;
        }
        return null;
    }

    /**
     * Stairs down from where the area stands: {@link #STAIRS_DEPTH} blocks deep (less near the bottom of the world
     * and where the claim ends before the run, see {@link #stairsRoom}), {@link #STAIRS_WIDTH} wide. The stairs keep
     * 4 blocks of room above the steps, so the run is the depth long.
     */
    private static void makeStairs(ServerLevel level, MiningArea area, int room) {
        int surface = area.getOnPos().getY();
        int depth = Math.max(4, Math.min(Math.min(STAIRS_DEPTH, room - 3), surface - level.getMinBuildHeight() - 6));
        int height = depth + 4;
        area.setMode(MiningArea.MiningMode.STAIRS_DOWN.getIndex());
        area.setHeightSize(height);
        // the last column of the run reaches the bottom row
        area.setWidthSize(height - 2);
        // the sizes of a mining area count the end block too
        area.setDepthSize(STAIRS_WIDTH - 1);
        area.setHeightOffset(0);
        area.setCloseFluids(true);
        area.resetWork();
        area.createArea();
    }

    /**
     * Where the tunnels of the level start, at the bottom of the stairs: the main tunnel goes where the claim reaches
     * farthest, straight on or to the left or the right (not back under the stairs). Its width lies to its right.
     */
    private static void startTunnels(ClaimInventory inv, CompoundTag mine) {
        BlockPos origin = BlockPos.of(mine.getLong("origin"));
        Direction facing = Direction.from2DDataValue(mine.getInt("facing"));
        Direction side = facing.getClockWise();
        int height = mine.getInt("height");
        int width = mine.getInt("width");
        // the lowest row of the stairs: they carve from 3 above the entrance down to the bottom of the box
        int bottomY = origin.getY() + 3 - (height - 1);
        // the last step: its 3 columns lie to the right of the run
        BlockPos last = new BlockPos(origin.getX(), bottomY, origin.getZ()).relative(facing, width);

        Direction best = null;
        Direction second = null;
        int bestRoom = -1;
        int secondRoom = -1;
        for (Direction d : new Direction[]{facing, side, side.getOpposite()}) {
            int room = tunnelRoom(inv, tunnelStart(last, facing, d), d);
            if (room > bestRoom) {
                second = best;
                secondRoom = bestRoom;
                best = d;
                bestRoom = room;
            } else if (room > secondRoom) {
                second = d;
                secondRoom = room;
            }
        }
        mine.putLong("tunnel", tunnelStart(last, facing, best).asLong());
        mine.putInt("tunnelFacing", best.get2DDataValue());
        // a second main tunnel makes the level wider
        if (second != null && secondRoom >= MIN_SECOND_MAIN) {
            mine.putLong("tunnel2", tunnelStart(last, facing, second).asLong());
            mine.putInt("tunnelFacing2", second.get2DDataValue());
        } else {
            mine.remove("tunnel2");
        }
        mine.putInt("stage", STAGE_TUNNELS);
        mine.putInt("next", 0);
    }

    /** Where a main tunnel in the direction starts beside the last step of the stairs. */
    private static BlockPos tunnelStart(BlockPos last, Direction facing, Direction direction) {
        Direction side = facing.getClockWise();
        if (direction == facing) return last.relative(facing, 1);
        // to the right: beside the last step, its width runs back along the stairs
        if (direction == side) return last.relative(side, STAIRS_WIDTH);
        // to the left: beside the last step, its width runs along the stairs up to the last step
        return last.relative(facing, -(TUNNEL_SIZE - 1)).relative(side, -1);
    }

    /** Blocks a tunnel from the start in the direction can go in the claim, on both of its edges. */
    private static int tunnelRoom(ClaimInventory inv, BlockPos start, Direction direction) {
        if (!inv.containsChunk(start.getX() >> 4, start.getZ() >> 4)) return 0;
        BlockPos edge = start.relative(direction.getClockWise(), TUNNEL_SIZE - 1);
        if (!inv.containsChunk(edge.getX() >> 4, edge.getZ() >> 4)) return 0;
        return 1 + Math.min(room(inv, start, direction), room(inv, edge, direction));
    }

    /** Blocks the claim goes on from the position in the direction, on both edges of a stairs there. */
    private static int stairsRoom(ClaimInventory inv, BlockPos pos, Direction direction) {
        return Math.min(room(inv, pos, direction), room(inv, pos.relative(direction.getClockWise(), STAIRS_WIDTH - 1), direction));
    }

    /** Blocks the claim goes on from the position in the direction (its chunks). */
    private static int room(ClaimInventory inv, BlockPos pos, Direction direction) {
        int room = 0;
        while (room < MAX_ROOM) {
            BlockPos next = pos.relative(direction, room + 1);
            if (!inv.containsChunk(next.getX() >> 4, next.getZ() >> 4)) break;
            room++;
        }
        return room;
    }

    /**
     * The tunnels of the level: the main tunnel from its start, the side tunnels every {@link #BRANCH_SPACING}
     * blocks to the left and the right, the nearest first; then the second main tunnel with its side tunnels.
     * Every tunnel is cut where the claim ends, too short ones are left out.
     */
    private static List<Tunnel> tunnels(ClaimInventory inv, CompoundTag mine) {
        List<Tunnel> list = new ArrayList<>();
        if (!mine.contains("tunnel")) return list;
        addLevel(inv, list, BlockPos.of(mine.getLong("tunnel")), Direction.from2DDataValue(mine.getInt("tunnelFacing")));
        if (mine.contains("tunnel2")) {
            addLevel(inv, list, BlockPos.of(mine.getLong("tunnel2")), Direction.from2DDataValue(mine.getInt("tunnelFacing2")));
        }
        return list;
    }

    private static void addLevel(ClaimInventory inv, List<Tunnel> list, BlockPos start, Direction facing) {
        Direction side = facing.getClockWise();
        int mainLength = Math.min(MAIN_LENGTH, tunnelRoom(inv, start, facing));
        if (mainLength < MIN_TUNNEL) return;
        list.add(new Tunnel(start, facing, mainLength));
        for (int k = BRANCH_SPACING; k + 1 < mainLength; k += BRANCH_SPACING) {
            // left: goes against the side, its width to its right runs along the main tunnel
            add(inv, list, start.relative(facing, k - 1).relative(side, -1), side.getOpposite(), BRANCH_LENGTH);
            // right: starts beside the main tunnel, its width to its right runs back along it
            add(inv, list, start.relative(facing, k + 1).relative(side, TUNNEL_SIZE), side, BRANCH_LENGTH);
        }
    }

    private static void add(ClaimInventory inv, List<Tunnel> list, BlockPos start, Direction facing, int length) {
        int fit = Math.min(length, tunnelRoom(inv, start, facing));
        if (fit >= MIN_TUNNEL) list.add(new Tunnel(start, facing, fit));
    }

    /**
     * The next stairs from the place of the level with the most room: the start of the main tunnel or the start
     * or end of a tunnel, towards where the claim reaches farthest. As deep as that room allows (at most
     * {@link #STAIRS_DEPTH}); null if the world is not deep enough any more or no place has room for
     * {@link #MIN_STAIRS_DEPTH} blocks.
     */
    @Nullable
    private static MiningArea nextStairs(GovernorContext ctx, ClaimInventory inv, CompoundTag mine) {
        if (!mine.contains("tunnel")) return null;
        ServerLevel level = inv.level;
        List<BlockPos> places = new ArrayList<>();
        places.add(BlockPos.of(mine.getLong("tunnel")));
        for (Tunnel tunnel : tunnels(inv, mine)) {
            places.add(tunnel.origin());
            places.add(tunnel.origin().relative(tunnel.facing(), tunnel.length() - 1));
        }

        BlockPos floor = null;
        Direction best = null;
        int bestDepth = 0;
        for (BlockPos place : places) {
            // the entrance stands on the floor of the tunnel, like the first one on the ground
            BlockPos below = place.below();
            int worldDepth = below.getY() - level.getMinBuildHeight() - 6;
            for (Direction d : Direction.Plane.HORIZONTAL) {
                int depth = Math.min(Math.min(STAIRS_DEPTH, worldDepth), stairsRoom(inv, below, d) - 3);
                if (depth > bestDepth) {
                    floor = below;
                    best = d;
                    bestDepth = depth;
                }
            }
        }
        if (best == null || bestDepth < MIN_STAIRS_DEPTH) return null;
        int run = bestDepth + 2;
        BlockPos far = floor.relative(best, run).relative(best.getClockWise(), STAIRS_WIDTH - 1);
        if (!level.hasChunk(far.getX() >> 4, far.getZ() >> 4) || !level.hasChunk(floor.getX() >> 4, floor.getZ() >> 4)) return null;

        MiningArea area = new MiningArea(ModEntityTypes.MININGAREA.get(), level);
        area.setFacing(best);
        area.moveTo(floor.above(), 0, 0);
        area.setTeamStringID(ctx.getFactionId());
        area.setDone(false);
        area.setPlayerName(ctx.getOwnerName());
        area.setPlayerUUID(inv.owner);
        area.setCustomName(Component.literal(""));
        makeStairs(level, area, stairsRoom(inv, floor, best));
        level.addFreshEntity(area);
        inv.areas.add(area);
        return area;
    }

    /** The tunnel lies in loaded chunks of the claim, from its start to its far end. */
    private static boolean fits(ClaimInventory inv, Tunnel tunnel) {
        Direction right = tunnel.facing().getClockWise();
        BlockPos[] corners = {tunnel.origin(), tunnel.origin().relative(tunnel.facing(), tunnel.length() - 1),
                tunnel.origin().relative(right, TUNNEL_SIZE - 1),
                tunnel.origin().relative(tunnel.facing(), tunnel.length() - 1).relative(right, TUNNEL_SIZE - 1)};
        for (BlockPos corner : corners) {
            if (!inv.containsChunk(corner.getX() >> 4, corner.getZ() >> 4)) return false;
            if (!inv.level.hasChunk(corner.getX() >> 4, corner.getZ() >> 4)) return false;
        }
        return true;
    }

    private static MiningArea createTunnel(GovernorContext ctx, ClaimInventory inv, Tunnel tunnel) {
        MiningArea area = new MiningArea(ModEntityTypes.MININGAREA.get(), inv.level);
        area.setMode(MiningArea.MiningMode.CUSTOM.getIndex());
        area.setFacing(tunnel.facing());
        // the sizes of a mining area count the end block too: 3 blocks are size 2, the height is the rows dug
        area.setWidthSize(tunnel.length() - 1);
        area.setDepthSize(TUNNEL_SIZE - 1);
        area.setHeightSize(TUNNEL_SIZE);
        area.setHeightOffset(0);
        area.setCloseFluids(true);
        // the area starts at the block under the entity: the floor row of the tunnel
        area.moveTo(tunnel.origin().above(), 0, 0);
        area.setTeamStringID(ctx.getFactionId());
        area.setDone(false);
        area.setPlayerName(ctx.getOwnerName());
        area.setPlayerUUID(inv.owner);
        area.setCustomName(Component.literal(""));
        area.createArea();
        inv.level.addFreshEntity(area);
        inv.areas.add(area);
        return area;
    }

    /** The miners of the finished area take the next one (no new miner is hired for it). */
    private static void moveMiners(ClaimInventory inv, UUID from, UUID to) {
        for (AbstractWorkerEntity worker : inv.workers) {
            if (!(worker instanceof MinerEntity)) continue;
            List<UUID> assigned = new ArrayList<>(worker.getAssignedWorkAreas());
            int index = assigned.indexOf(from);
            if (index < 0) continue;
            assigned.set(index, to);
            worker.setAssignedWorkAreas(assigned);
        }
    }
}
