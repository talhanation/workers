package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsClaim;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What the land of the claim offers, read from the surface only (heightmaps, no scan into the depth).
 * All chunks once when the Governor starts, then a few per day, so changes are noticed without load spikes.
 */
public final class GovernorTerrain {

    public static final int WATER = 0;
    public static final int DEEP_WATER = 1;
    public static final int LEAVES = 2;
    public static final int GROUND = 3;

    /** Water source blocks on the surface for a fisher. */
    public static final int WATER_THRESHOLD = 64;
    /** Of those, water at least 3 deep (a deep pond or a river, not a puddle). */
    public static final int DEEP_WATER_THRESHOLD = 16;
    /** Natural leaves (not placed by players), so built log walls do not count as forest. */
    public static final int LEAVES_THRESHOLD = 40;
    /** Grass and dirt on the surface for a farm. */
    public static final int GROUND_THRESHOLD = 128;
    /** Animals of one kind for an animal pen. */
    public static final int ANIMALS_THRESHOLD = 2;

    private static final int CHUNKS_PER_DAY = 4;

    private GovernorTerrain() {
    }

    /**
     * Updates the counts of the claim in the module data. Only loaded chunks are read.
     * @param daily the animals are counted at the daily meeting only (and the first time)
     */
    public static void update(ServerLevel level, RecruitsClaim claim, CompoundTag md, boolean daily) {
        CompoundTag terrain = md.getCompound("terrain");
        List<ChunkPos> chunks = claim.getClaimedChunks();
        boolean first = !md.getBoolean("terrainDone");
        int budget = CHUNKS_PER_DAY;

        Set<String> keep = new HashSet<>();
        for (ChunkPos chunk : chunks) {
            String key = Long.toString(chunk.toLong());
            keep.add(key);
            if (terrain.contains(key) || !level.hasChunk(chunk.x, chunk.z)) continue;
            if (!first && budget-- <= 0) continue;
            terrain.putIntArray(key, scanChunk(level, chunk));
        }
        // one known chunk per planning again, so new fields, felled forests and ponds show up (cheap: surface only)
        if (!first && !chunks.isEmpty()) {
            int index = Math.floorMod(md.getInt("terrainIndex"), chunks.size());
            ChunkPos chunk = chunks.get(index);
            if (level.hasChunk(chunk.x, chunk.z)) terrain.putIntArray(Long.toString(chunk.toLong()), scanChunk(level, chunk));
            md.putInt("terrainIndex", index + 1);
        }
        for (String key : new HashSet<>(terrain.getAllKeys())) {
            if (!keep.contains(key)) terrain.remove(key);
        }
        md.put("terrain", terrain);
        md.putBoolean("terrainDone", true);
        if (daily || !md.contains("animals")) md.putIntArray("animals", countAnimals(level, claim));
    }

    /** Sum over all chunks: water, deep water, leaves, ground. */
    public static int[] totals(CompoundTag md) {
        int[] sum = new int[4];
        CompoundTag terrain = md.getCompound("terrain");
        for (String key : terrain.getAllKeys()) {
            int[] counts = terrain.getIntArray(key);
            for (int i = 0; i < Math.min(4, counts.length); i++) sum[i] += counts[i];
        }
        return sum;
    }

    /** The chunk with the most of one count, null if no chunk has any. */
    public static ChunkPos best(CompoundTag md, int index) {
        CompoundTag terrain = md.getCompound("terrain");
        ChunkPos best = null;
        int max = 0;
        for (String key : terrain.getAllKeys()) {
            int[] counts = terrain.getIntArray(key);
            if (counts.length > index && counts[index] > max) {
                max = counts[index];
                try {
                    best = new ChunkPos(Long.parseLong(key));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return best;
    }

    public static boolean canFish(int[] totals) {
        return totals[WATER] >= WATER_THRESHOLD && totals[DEEP_WATER] >= DEEP_WATER_THRESHOLD;
    }

    public static boolean canFarm(int[] totals) {
        return totals[GROUND] >= GROUND_THRESHOLD;
    }

    public static boolean canLumber(int[] totals) {
        return totals[LEAVES] >= LEAVES_THRESHOLD;
    }

    /** Cows, sheep, chickens, pigs: at least two of one kind. */
    public static boolean canKeepAnimals(CompoundTag md) {
        for (int count : md.getIntArray("animals")) if (count >= ANIMALS_THRESHOLD) return true;
        return false;
    }

    private static int[] scanChunk(ServerLevel level, ChunkPos chunk) {
        int[] counts = new int[4];
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                int x = chunk.getMinBlockX() + dx;
                int z = chunk.getMinBlockZ() + dz;

                // top of everything: water and leaves
                int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                BlockState state = level.getBlockState(pos.set(x, top, z));
                if (state.getFluidState().is(FluidTags.WATER) && state.getFluidState().isSource()) {
                    counts[WATER]++;
                    if (level.getFluidState(pos.set(x, top - 1, z)).is(FluidTags.WATER)
                            && level.getFluidState(pos.set(x, top - 2, z)).is(FluidTags.WATER)) {
                        counts[DEEP_WATER]++;
                    }
                    continue;
                }
                if (state.getBlock() instanceof LeavesBlock && state.hasProperty(LeavesBlock.PERSISTENT) && !state.getValue(LeavesBlock.PERSISTENT)) {
                    counts[LEAVES]++;
                }

                // ground under grass, flowers and leaves
                int ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                BlockState groundState = level.getBlockState(pos.set(x, ground, z));
                if (groundState.is(Blocks.GRASS_BLOCK) || groundState.is(BlockTags.DIRT)) counts[GROUND]++;
            }
        }
        return counts;
    }

    /** Cows, sheep, chickens and pigs in the claim. */
    private static int[] countAnimals(ServerLevel level, RecruitsClaim claim) {
        int[] counts = new int[4];
        for (Animal animal : level.getEntitiesOfClass(Animal.class, GovernorManager.getClaimBox(level, claim, 0))) {
            if (!claim.containsChunk(new ChunkPos(animal.blockPosition()))) continue;
            EntityType<?> type = animal.getType();
            if (type == EntityType.COW) counts[0]++;
            else if (type == EntityType.SHEEP) counts[1]++;
            else if (type == EntityType.CHICKEN) counts[2]++;
            else if (type == EntityType.PIG) counts[3]++;
        }
        return counts;
    }
}
