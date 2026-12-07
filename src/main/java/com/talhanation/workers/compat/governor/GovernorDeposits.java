package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.MinerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.MiningArea;
import com.talhanation.workers.init.ModEntityTypes;
import com.talhanation.workers.world.WorkAreaIndex;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.Tags;
import net.minecraftforge.fml.ModList;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Mines in levels ({@link MiningArea.MiningMode#LEVELS_DOWN}) of the Governor.
 * <ul>
 *     <li>Deposits of the Large Ore Deposits mod (AdLods): the Governor looks through the chunks of the claim, a few
 *     per planning, for a chunk with a large mass of one ore. The mine building (its template holds a mining area in
 *     levels) is put over a found deposit, see {@link VillageLayout}; without a deposit on free natural land, so the
 *     claim always has a source of stone.</li>
 *     <li>A mine in levels goes on down: when its area reaches the bottom, the next one starts on its floor with the
 *     same footprint and the ladder in the same corner (the ladder goes on straight down), its miners move on, until
 *     the bottom of the world.</li>
 * </ul>
 */
public final class GovernorDeposits {

    /** Mod id of Large Ore Deposits. */
    private static final String ADLODS = "adlods";
    /** Ores of one kind in a chunk from which it is a deposit. */
    static final int MIN_ORES = 160;
    /** Chunks looked through per planning (once per minute). */
    private static final int CHUNKS_PER_PLANNING = 2;
    /** Rows above the bottom of the world that stay (bedrock). */
    private static final int BOTTOM_MARGIN = 5;
    /** Times an area that was given up without being dug (no pickaxe, no ladders) is made again. */
    private static final int MAX_RETRIES = 3;

    static final int STATE_FOUND = 0;
    /** A mine building is planned or stands over it. */
    static final int STATE_TAKEN = 1;
    /** No place for a mine building over it. */
    static final int STATE_SKIPPED = 3;

    private GovernorDeposits() {
    }

    /** Every planning: a few chunks looked through, finished areas of mines in levels followed by the next one below. */
    static void update(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        ServerLevel level = inv.level;
        CompoundTag data = md.getCompound("deposits");
        if (ModList.get().isLoaded(ADLODS)) scan(level, inv, data);

        ListTag mines = data.getList("levels", Tag.TAG_COMPOUND);
        for (int i = 0; i < mines.size(); i++) {
            CompoundTag mine = mines.getCompound(i);
            if (mine.getBoolean("done")) continue;
            BlockPos pos = BlockPos.of(mine.getLong("pos"));
            if (!level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) continue;
            MiningArea area = mine.hasUUID("area") ? WorkAreaIndex.get(level).get(mine.getUUID("area"), MiningArea.class) : null;
            if (area != null && !area.isDone()) continue;
            // done (or removed): on down
            MiningArea next = next(ctx, inv, mine);
            if (next != null) {
                if (mine.hasUUID("area")) moveMiners(inv, mine.getUUID("area"), next.getUUID());
                if (area != null) area.discard();
                mine.putUUID("area", next.getUUID());
                mine.putLong("pos", next.getOnPos().asLong());
                continue;
            }
            mine.putBoolean("done", true);
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.deposit_done",
                    "The mine at %s, %s is dug down to the bottom", pos.getX(), pos.getZ()));
        }
        data.put("levels", mines);
        md.put("deposits", data);
    }

    /**
     * The mining area in levels of a mine building that stands now: from here on it goes down area after area.
     * Called by {@link GovernorMines} for an entrance whose area is in levels.
     */
    static void adopt(CompoundTag md, MiningArea entry) {
        CompoundTag data = md.getCompound("deposits");
        ListTag mines = data.getList("levels", Tag.TAG_COMPOUND);
        CompoundTag mine = new CompoundTag();
        mine.putUUID("area", entry.getUUID());
        mine.putLong("pos", entry.getOnPos().asLong());
        mine.putLong("ladder", entry.getOnPos().asLong());
        mine.putInt("facing", entry.getFacing().get2DDataValue());
        mine.putInt("width", entry.getWidthSize());
        mine.putInt("breadth", entry.getDepthSize());
        mine.putInt("ground", entry.getOnPos().getY());
        mine.putInt("depth", entry.getTotalLevels());
        mine.put("fill", entry.getFillItem().save(new CompoundTag()));
        mine.putBoolean("closeFloor", entry.getCloseFloor());
        mine.putBoolean("closeFluids", entry.getCloseFluids());
        mines.add(mine);
        data.put("levels", mines);
        md.put("deposits", data);
    }

    /** Deposits without a mine yet: {middle x, middle z, index}, the biggest first. */
    static List<int[]> openDeposits(CompoundTag md) {
        ListTag found = md.getCompound("deposits").getList("found", Tag.TAG_COMPOUND);
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < found.size(); i++) {
            CompoundTag deposit = found.getCompound(i);
            if (deposit.getInt("state") != STATE_FOUND) continue;
            int[] b = deposit.getIntArray("box");
            if (b.length != 6) continue;
            out.add(new int[]{(b[0] + b[3]) / 2, (b[2] + b[5]) / 2, i, deposit.getInt("count")});
        }
        out.sort(Comparator.comparingInt((int[] d) -> -d[3]));
        return out;
    }

    static void setDepositState(CompoundTag md, int index, int state) {
        CompoundTag data = md.getCompound("deposits");
        ListTag found = data.getList("found", Tag.TAG_COMPOUND);
        if (index < 0 || index >= found.size()) return;
        found.getCompound(index).putInt("state", state);
        data.put("found", found);
        md.put("deposits", data);
    }

    @Nullable
    static String depositName(CompoundTag md, int index) {
        ListTag found = md.getCompound("deposits").getList("found", Tag.TAG_COMPOUND);
        return index >= 0 && index < found.size() ? found.getCompound(index).getString("oreName") : null;
    }

    // ------------------------------------------------------------------ looking for deposits

    /** The next chunks of the claim (loaded ones) are looked through; every chunk once. */
    private static void scan(ServerLevel level, ClaimInventory inv, CompoundTag data) {
        Set<Long> scanned = new HashSet<>();
        for (long chunk : data.getLongArray("scanned")) scanned.add(chunk);
        ListTag found = data.getList("found", Tag.TAG_COMPOUND);
        int done = 0;
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            if (done >= CHUNKS_PER_PLANNING) break;
            if (scanned.contains(chunk.toLong()) || !level.hasChunk(chunk.x, chunk.z)) continue;
            scanned.add(chunk.toLong());
            done++;
            CompoundTag deposit = scanChunk(level, level.getChunk(chunk.x, chunk.z));
            if (deposit != null) found.add(deposit);
        }
        data.putLongArray("scanned", new ArrayList<>(scanned));
        data.put("found", found);
    }

    private static boolean allScanned(ServerLevel level, ClaimInventory inv, CompoundTag data) {
        Set<Long> scanned = new HashSet<>();
        for (long chunk : data.getLongArray("scanned")) scanned.add(chunk);
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            if (!scanned.contains(chunk.toLong())) return false;
        }
        return true;
    }

    /** The ores of the chunk: the most common one, if it is a deposit, with the box of its blocks. */
    @Nullable
    private static CompoundTag scanChunk(ServerLevel level, LevelChunk chunk) {
        Map<Block, int[]> ores = new HashMap<>();
        LevelChunkSection[] sections = chunk.getSections();
        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        for (int s = 0; s < sections.length; s++) {
            LevelChunkSection section = sections[s];
            if (section == null || section.hasOnlyAir()) continue;
            if (!section.maybeHas(state -> state.is(Tags.Blocks.ORES))) continue;
            int baseY = level.getSectionYFromSectionIndex(s) << 4;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        if (!state.is(Tags.Blocks.ORES)) continue;
                        // count, min x, min y, min z, max x, max y, max z
                        int[] box = ores.computeIfAbsent(state.getBlock(), b -> new int[]{0, Integer.MAX_VALUE, Integer.MAX_VALUE,
                                Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE});
                        int bx = minX + x, by = baseY + y, bz = minZ + z;
                        box[0]++;
                        box[1] = Math.min(box[1], bx);
                        box[2] = Math.min(box[2], by);
                        box[3] = Math.min(box[3], bz);
                        box[4] = Math.max(box[4], bx);
                        box[5] = Math.max(box[5], by);
                        box[6] = Math.max(box[6], bz);
                    }
                }
            }
        }
        Block best = null;
        int[] bestBox = null;
        for (Map.Entry<Block, int[]> entry : ores.entrySet()) {
            if (bestBox == null || entry.getValue()[0] > bestBox[0]) {
                best = entry.getKey();
                bestBox = entry.getValue();
            }
        }
        if (best == null || bestBox[0] < MIN_ORES) return null;
        CompoundTag deposit = new CompoundTag();
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(best);
        deposit.putString("kind", "deposit");
        deposit.putString("ore", id.toString());
        deposit.putString("oreName", best.getName().getString());
        deposit.putInt("count", bestBox[0]);
        // min x, min y, min z, max x, max y, max z
        deposit.putIntArray("box", new int[]{bestBox[1], bestBox[2], bestBox[3], bestBox[4], bestBox[5], bestBox[6]});
        deposit.putLong("chunk", chunk.getPos().toLong());
        deposit.putInt("state", STATE_FOUND);
        return deposit;
    }

    // ------------------------------------------------------------------ going down

    /** Levels of an area from this top row: as deep as an area goes, not into the bottom of the world. */
    private static int depthFrom(ServerLevel level, int groundY) {
        int room = groundY - (level.getMinBuildHeight() + BOTTOM_MARGIN) + 1;
        return Math.max(0, Math.min(MiningArea.MAX_LEVEL_HEIGHT, room));
    }

    /**
     * The area of the mine is at its bottom: the next one starts on its floor and goes on down, until the bottom of
     * the world. Not dug to the bottom (given up, no pickaxe or ladders): the same one once more. Null: done.
     */
    @Nullable
    private static MiningArea next(GovernorContext ctx, ClaimInventory inv, CompoundTag mine) {
        ServerLevel level = inv.level;
        BlockPos ladder = BlockPos.of(mine.getLong("ladder"));
        int ground = mine.getInt("ground");
        int depth = mine.getInt("depth");
        int bottom = ground - depth + 1;
        // the ladder reaches the bottom row: dug
        boolean dug = level.getBlockState(new BlockPos(ladder.getX(), bottom, ladder.getZ())).is(Blocks.LADDER);
        if (!dug) {
            if (mine.getInt("retries") >= MAX_RETRIES) return null;
            mine.putInt("retries", mine.getInt("retries") + 1);
            return create(ctx, inv, mine, ground, depth);
        }
        mine.putInt("retries", 0);
        int nextGround = bottom - 1;
        int nextDepth = depthFrom(level, nextGround);
        if (nextDepth < 1) return null;
        mine.putInt("ground", nextGround);
        mine.putInt("depth", nextDepth);
        return create(ctx, inv, mine, nextGround, nextDepth);
    }

    /** The next mining area in levels of the mine: same footprint, facing and ladder corner, from this top row. */
    private static MiningArea create(GovernorContext ctx, ClaimInventory inv, CompoundTag mine, int groundY, int depth) {
        ServerLevel level = inv.level;
        BlockPos ladder = BlockPos.of(mine.getLong("ladder"));
        MiningArea area = new MiningArea(ModEntityTypes.MININGAREA.get(), level);
        area.setMode(MiningArea.MiningMode.LEVELS_DOWN.getIndex());
        area.setFacing(Direction.from2DDataValue(mine.getInt("facing")));
        area.setWidthSize(mine.getInt("width"));
        area.setDepthSize(mine.getInt("breadth"));
        area.setHeightSize(depth);
        area.setHeightOffset(0);
        // as the template of the mine has it
        area.setCloseFluids(!mine.contains("closeFluids") || mine.getBoolean("closeFluids"));
        area.setCloseFloor(!mine.contains("closeFloor") || mine.getBoolean("closeFloor"));
        if (mine.contains("fill")) {
            net.minecraft.world.item.ItemStack fill = net.minecraft.world.item.ItemStack.of(mine.getCompound("fill"));
            if (!fill.isEmpty()) area.setFillItem(fill);
        }
        // the area starts at the block under the entity: the top row at the ladder corner
        area.moveTo(ladder.getX() + 0.5D, groundY + 1, ladder.getZ() + 0.5D, 0, 0);
        area.setTeamStringID(ctx.getFactionId());
        area.setDone(false);
        area.setPlayerName(ctx.getOwnerName());
        area.setPlayerUUID(inv.owner);
        area.setCustomName(Component.literal(""));
        area.createArea();
        level.addFreshEntity(area);
        inv.areas.add(area);
        return area;
    }

    /** The ground of the footprint is natural (earth, stone, sand, gravel): no house, no field. */
    static boolean naturalGround(ServerLevel level, int[] foot) {
        for (int x = foot[0]; x <= foot[2]; x++) {
            for (int z = foot[1]; z <= foot[3]; z++) {
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                BlockState state = level.getBlockState(new BlockPos(x, y, z));
                boolean natural = state.is(BlockTags.DIRT) || state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.SAND)
                        || state.is(Blocks.GRAVEL) || state.is(Blocks.SNOW_BLOCK) || state.is(Tags.Blocks.ORES);
                if (!natural || state.is(Blocks.FARMLAND) || state.is(Blocks.DIRT_PATH)) return false;
            }
        }
        return true;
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
