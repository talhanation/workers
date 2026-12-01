package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.VillageEvents;
import com.talhanation.recruits.config.RecruitsServerConfig;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsClaim;
import com.talhanation.recruits.world.RecruitsVillage;
import com.talhanation.recruits.world.RecruitsVillageManager;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.workarea.HomeArea;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Wandering workers: now and then a worker without owner comes to a village in the morning and looks for work.
 * Everybody can hire him like a free recruit, and a Governor hires him when his claim needs that worker (he stands
 * in the claim). He comes more likely where a worker house has a free bed, and in a claim with a Governor mostly as
 * one of the workers the Governor can not hire otherwise. Nobody hires him: he leaves after a few days.
 */
public class WanderingWorkers {

    private static final int CHECK_INTERVAL = 200;
    /** Arrival in the morning, after the villagers got up, until the meeting. */
    private static final long ARRIVAL_START = 1000L;
    private static final long ARRIVAL_END = 9000L;
    /** Percent of the arrivals in a claim with a Governor that are one of the workers he lacks. */
    private static final int WANTED_PERCENT = 60;
    /** Distance of the arrival from the bell. */
    private static final int MIN_ARRIVAL = 16;
    private static final int MAX_ARRIVAL = 32;
    private static final String[] TYPES = {"farmer", "lumberjack", "miner", "fisherman", "animal_farmer", "builder", "cook",
            "courier", "craftsman", "storekeeper", "merchant"};

    /** Village -> day of its last check, so every village rolls once per day. */
    private final Map<UUID, Long> checked = new HashMap<>();
    private final RandomSource random = RandomSource.create();

    @SubscribeEvent
    public void onLevelTick(TickEvent.LevelTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !(event.level instanceof ServerLevel level)) return;
        if (level.getGameTime() % CHECK_INTERVAL != 0 || !WorkersServerConfig.WanderingWorkers.get()) return;
        RecruitsVillageManager manager = VillageEvents.villageManager;
        if (manager == null) return;
        long time = level.getDayTime() % 24000L;
        if (time < ARRIVAL_START || time >= ARRIVAL_END) return;

        long day = level.getDayTime() / 24000L;
        List<RecruitsVillage> villages = new ArrayList<>();
        for (RecruitsVillage village : manager.getVillages()) {
            if (!village.getDimension().equals(level.dimension()) || !level.isPositionEntityTicking(village.getCenter())) continue;
            Long last = checked.get(village.getId());
            if (last != null && last == day) continue;
            checked.put(village.getId(), day);
            villages.add(village);
        }
        for (RecruitsVillage village : villages) tryArrive(level, village, day);
    }

    private void tryArrive(ServerLevel level, RecruitsVillage village, long day) {
        // a real village only, and one wandering worker at a time
        if (village.getInhabitants(day) < RecruitsServerConfig.NobleMinInhabitants.get()) return;
        BlockPos center = village.getCenter();
        AABB box = new AABB(center).inflate(RecruitsVillage.RADIUS);
        if (!level.getEntitiesOfClass(AbstractWorkerEntity.class, box, worker -> worker.isAlive() && !worker.isOwned()).isEmpty()) return;

        int chance = WorkersServerConfig.WanderingWorkerChance.get();
        if (hasFreeWorkerBed(level, box)) chance *= 2;
        if (random.nextInt(100) >= chance) return;

        RecruitsClaim claim = GovernorManager.getClaimAt(level, center);
        BlockPos pos = findArrival(level, center, claim);
        if (pos == null) return;
        if (!(BuiltInRegistries.ENTITY_TYPE.get(pickType(claim)).create(level) instanceof AbstractWorkerEntity worker)) return;

        worker.moveTo(pos.getX() + 0.5D, pos.getY(), pos.getZ() + 0.5D, random.nextFloat() * 360F, 0F);
        worker.finalizeSpawn(level, level.getCurrentDifficultyAt(pos), MobSpawnType.EVENT, null, null);
        // without owner he leaves again after a few days, like a free recruit
        worker.despawnTimer = WorkersServerConfig.WanderingWorkerDays.get() * 24000;
        level.addFreshEntity(worker);

        if (claim != null) {
            GovernorManager.notifyPlayer(level, GovernorManager.getClaimOwner(claim), Component.translatableWithFallback("chat.workers.wandering_worker",
                    "A wandering %s arrived at %s, %s, %s and looks for work", worker.getName(), pos.getX(), pos.getY(), pos.getZ()));
        }
    }

    /** One of the workers the Governor of the claim lacks, else any worker. */
    private ResourceLocation pickType(@Nullable RecruitsClaim claim) {
        List<ResourceLocation> wanted = new ArrayList<>();
        for (String id : GovernorManager.getWantedUnits(claim)) {
            ResourceLocation location = ResourceLocation.tryParse(id);
            if (location != null && location.getNamespace().equals("workers") && Arrays.asList(TYPES).contains(location.getPath())) wanted.add(location);
        }
        if (!wanted.isEmpty() && random.nextInt(100) < WANTED_PERCENT) return wanted.get(random.nextInt(wanted.size()));
        return new ResourceLocation("workers", TYPES[random.nextInt(TYPES.length)]);
    }

    /** A worker house near the village that a worker could move into. */
    private static boolean hasFreeWorkerBed(ServerLevel level, AABB box) {
        for (HomeArea home : level.getEntitiesOfClass(HomeArea.class, box.inflate(32))) {
            if (home.isAlive() && !home.isOccupied() && !home.isPlayerHome() && home.canMoveIn()) return true;
        }
        return false;
    }

    /** Dry ground 16 to 32 blocks from the bell, in the same claim as the bell. */
    @Nullable
    private BlockPos findArrival(ServerLevel level, BlockPos center, @Nullable RecruitsClaim claim) {
        for (int attempt = 0; attempt < 10; attempt++) {
            double angle = random.nextDouble() * Math.PI * 2D;
            int distance = MIN_ARRIVAL + random.nextInt(MAX_ARRIVAL - MIN_ARRIVAL + 1);
            int x = center.getX() + (int) Math.round(Math.cos(angle) * distance);
            int z = center.getZ() + (int) Math.round(Math.sin(angle) * distance);
            if (!level.hasChunk(x >> 4, z >> 4)) continue;
            BlockPos pos = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
            if (claim != null && !GovernorManager.isInClaim(claim, pos)) continue;
            BlockState ground = level.getBlockState(pos.below());
            if (!ground.getFluidState().isEmpty() || !ground.isSolid()) continue;
            if (!level.getBlockState(pos).isAir() || !level.getBlockState(pos.above()).isAir()) continue;
            return pos;
        }
        return null;
    }
}
