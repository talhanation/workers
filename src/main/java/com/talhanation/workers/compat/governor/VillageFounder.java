package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.VillageEvents;
import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.config.RecruitsServerConfig;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsVillage;
import com.talhanation.recruits.world.RecruitsVillageManager;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * New villages in the claim. A village elects only a few nobles (NobleMaxPerVillage of Recruits), and the nobles are
 * where the Governor hires. When every village of the claim has all its nobles and he still lacks workers that no
 * noble offers, he founds a new village on free land of the claim, 64 to 100 blocks from the village with the most
 * inhabitants:
 * <ol>
 *     <li>a square with a bell (the builder needs a bell: from the storage, the merchant or the player),</li>
 *     <li>villager houses beside it, until there are beds for the settlers and for children,</li>
 *     <li>settlers: up to three jobless villagers of the old village get the new beds and walk there themselves.
 *     The old village keeps enough jobless villagers for its nobles.</li>
 * </ol>
 * The villagers breed there and elect their own nobles once they are enough. One village at a time.
 */
final class VillageFounder {

    static final String TYPE = "settlement";
    private static final String PART_SQUARE = "square";
    private static final String PART_HOUSE = "house";
    private static final String HOUSE_SEARCH = TYPE + "_house";

    /** The new bell lies outside the radius of every village (48), but close enough to walk there. */
    private static final int MIN_DISTANCE = 64;
    /** Villagers forget a home farther than 150 blocks away; they stand at most 48 from their old bell. */
    private static final int MAX_DISTANCE = 100;
    /** Houses stand this close to the new bell, so their beds belong to the new village. */
    private static final int HOUSE_RANGE = 20;
    /** Beds of the new village are searched this far around its bell. */
    private static final int BED_RANGE = HOUSE_RANGE + 16;
    static final int SETTLERS = 3;
    /** Beds the new village gets: the settlers and room for children. */
    private static final int BEDS = SETTLERS + 3;
    private static final int MAX_HOUSES = 3;
    private static final int SQUARE_SIZE = 5;

    static final int PHASE_SQUARE = 0;
    static final int PHASE_HOUSES = 1;
    static final int PHASE_DONE = 2;

    private VillageFounder() {
    }

    /**
     * The status row of the build list; starts the square or a house of the new village if a builder is free,
     * and moves settlers into new beds. "started" is set in the returned tag when a build was started.
     */
    static CompoundTag next(GovernorContext ctx, CompoundTag md, ClaimInventory inv, VillageLayout.Occupancy occupancy, CompoundTag builds,
                            @Nullable String startReason, boolean mayStart, Map<Item, Integer> needs) {
        CompoundTag status = new CompoundTag();
        status.putString("type", TYPE);
        ServerLevel level = inv.level;
        ListTag settlements = md.getList("settlements", Tag.TAG_COMPOUND);

        CompoundTag active = null;
        for (int i = 0; i < settlements.size(); i++) {
            if (settlements.getCompound(i).getInt("phase") != PHASE_DONE) active = settlements.getCompound(i);
        }
        // a build of the new village: by the list of builds, a build started a moment ago is not among the areas yet
        String runningKey = null;
        for (String key : builds.getAllKeys()) {
            if (builds.getCompound(key).getString("type").equals(TYPE)) runningKey = key;
        }
        BuildArea running = null;
        for (BuildArea area : inv.governorBuilds()) {
            if (area.getUUID().toString().equals(runningKey)) running = area;
        }

        if (active != null && active.getInt("phase") == PHASE_SQUARE && runningKey == null && !active.contains("bell")) {
            // the square was removed before it was finished: try again later
            settlements.remove(active);
            md.put("settlements", settlements);
            active = null;
        }

        if (active != null && active.getInt("phase") == PHASE_HOUSES) {
            BlockPos bell = BlockPos.of(active.getLong("bell"));
            if (level.isLoaded(bell) && !(level.getBlockState(bell).getBlock() instanceof BellBlock)) {
                // the bell is gone: the village is given up, its settlers stay where they are
                settlements.remove(active);
                md.put("settlements", settlements);
                return state(status, GovernorProduction.STATE_WAITING, "not_needed", "");
            }
            if (level.isLoaded(bell)) settle(ctx, level, active, bell);
        }

        if (runningKey != null) {
            String progress = running == null ? "0" : Integer.toString(Math.round(running.getProgress() * 100));
            return state(status, GovernorProduction.STATE_BUILDING, "building", progress);
        }

        if (active == null) {
            String reason = whyNot(ctx, md, settlements);
            if (reason != null) {
                int state = reason.equals("done") ? GovernorProduction.STATE_DONE : GovernorProduction.STATE_WAITING;
                return state(status, state, reason, "");
            }
            RecruitsVillageManager manager = VillageEvents.villageManager;
            RecruitsVillage source = GovernorManager.getMainVillage(level, ctx.getClaim());
            if (manager == null || source == null) return state(status, GovernorProduction.STATE_WAITING, "no_village", "");
            if (manager.findJoblessResidents(level, source).size() <= RecruitsVillageManager.MIN_JOBLESS_FOR_HIRE) {
                return state(status, GovernorProduction.STATE_BLOCKED, "no_settlers", "");
            }
            if (startReason != null) return state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
            if (!mayStart) return state(status, GovernorProduction.STATE_WAITING, "builder_busy", "");
            return startSquare(ctx, md, inv, occupancy, builds, settlements, source, status, needs);
        }

        if (active.getInt("phase") != PHASE_HOUSES) return state(status, GovernorProduction.STATE_BUILDING, "building", "0");
        BlockPos bell = BlockPos.of(active.getLong("bell"));
        if (!level.isLoaded(bell)) return state(status, GovernorProduction.STATE_WAITING, "settling", settlersText(active));

        int beds = (int) level.getPoiManager().getCountInRange(holder -> holder.is(PoiTypes.HOME), bell, BED_RANGE, PoiManager.Occupancy.ANY);
        int houses = active.getInt("houses");
        int settlers = active.getInt("settlers");
        if (settlers >= Math.min(SETTLERS, beds) && (beds >= BEDS || houses >= MAX_HOUSES) && beds > 0) {
            active.putInt("phase", PHASE_DONE);
            md.put("settlements", settlements);
            GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.settlement_done",
                    "A new village was founded, %s settlers moved in", settlers));
            return state(status, GovernorProduction.STATE_DONE, "done", "");
        }
        if (beds < BEDS && houses < MAX_HOUSES) {
            if (startReason != null) return state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
            if (!mayStart) return state(status, GovernorProduction.STATE_WAITING, "builder_busy", "");
            return startHouse(ctx, md, inv, occupancy, builds, settlements, active, bell, status, needs);
        }
        // all houses stand: the settlers still have to come
        return state(status, GovernorProduction.STATE_BLOCKED, "no_settlers", "");
    }

    /** Why no new village is founded now, null if one should be. */
    @Nullable
    private static String whyNot(GovernorContext ctx, CompoundTag md, ListTag settlements) {
        if (!WorkersServerConfig.GovernorFoundVillages.get() || !RecruitsServerConfig.NobleVillagerSpawn.get()) return "not_needed";
        List<RecruitsVillage> villages = ctx.getVillages();
        if (villages.isEmpty()) return "no_village";
        if (settlements.size() >= WorkersServerConfig.GovernorMaxFoundedVillages.get()) return settlements.isEmpty() ? "not_needed" : "done";
        // a village that can still elect a noble comes first
        for (RecruitsVillage village : villages) {
            if (village.nobles.size() < RecruitsServerConfig.NobleMaxPerVillage.get()) return "not_needed";
        }
        // only for workers the nobles of the claim do not offer
        if (md.getList("wanted", Tag.TAG_STRING).isEmpty()) return "not_needed";
        return null;
    }

    private static CompoundTag startSquare(GovernorContext ctx, CompoundTag md, ClaimInventory inv, VillageLayout.Occupancy occupancy,
                                           CompoundTag builds, ListTag settlements, RecruitsVillage source, CompoundTag status,
                                           Map<Item, Integer> needs) {
        ServerLevel level = inv.level;
        CompoundTag nbt = square();
        Map<Item, Integer> missing = new LinkedHashMap<>();
        String[] cost = GovernorProduction.costProblem(ctx, level, nbt, inv, missing);
        if (cost != null) {
            for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
            return state(status, GovernorProduction.STATE_BLOCKED, cost[0], cost[1]);
        }
        if (SiteFinder.isPaused(level, md, TYPE)) return state(status, GovernorProduction.STATE_BLOCKED, "no_site", "");

        // far enough from every village and every bell of the claim, close enough to the old village
        BlockPos from = source.getCenter();
        List<BlockPos> centers = new ArrayList<>(GovernorManager.findBells(level, ctx.getClaim()));
        for (RecruitsVillage village : ctx.getVillages()) centers.add(village.getCenter());
        SiteFinder.Site site = SiteFinder.find(inv, from, SQUARE_SIZE, SQUARE_SIZE, 3, SiteFinder.Requirement.NONE, 1, occupancy, pos -> {
            BlockPos middle = pos.offset(SQUARE_SIZE / 2, 0, SQUARE_SIZE / 2);
            double distance = flatDistance(middle, from);
            if (distance < MIN_DISTANCE || distance > MAX_DISTANCE) return false;
            for (BlockPos center : centers) if (flatDistance(middle, center) < MIN_DISTANCE) return false;
            return true;
        });
        SiteFinder.searched(level, md, TYPE, site != null);
        if (site == null) return state(status, GovernorProduction.STATE_BLOCKED, "no_site", "");

        BuildArea area = GovernorProduction.createArea(level, ctx, inv, SQUARE_SIZE, 2, SQUARE_SIZE, nbt, false, true);
        GovernorProduction.startBuild(level, area, site.origin(), site.facing());
        String[] unpaid = GovernorProduction.payStarted(ctx, area);
        if (unpaid != null) return state(status, GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);

        CompoundTag settlement = new CompoundTag();
        String id = UUID.randomUUID().toString();
        settlement.putString("id", id);
        settlement.putInt("phase", PHASE_SQUARE);
        settlement.putUUID("source", source.getId());
        settlement.putLong("day", ctx.getDay());
        settlements.add(settlement);
        md.put("settlements", settlements);

        CompoundTag build = new CompoundTag();
        build.putString("type", TYPE);
        build.putString("part", PART_SQUARE);
        build.putString("settlement", id);
        build.putLong("day", ctx.getDay());
        builds.put(area.getUUID().toString(), build);
        GovernorProduction.addEvent(md, Component.translatableWithFallback("chat.workers.governor.settlement_started",
                "Started: square of a new village at %s, %s, %s", site.origin().getX(), site.origin().getY(), site.origin().getZ()));
        status.putBoolean("started", true);
        return state(status, GovernorProduction.STATE_BUILDING, "building", "0");
    }

    private static CompoundTag startHouse(GovernorContext ctx, CompoundTag md, ClaimInventory inv, VillageLayout.Occupancy occupancy,
                                          CompoundTag builds, ListTag settlements, CompoundTag settlement, BlockPos bell,
                                          CompoundTag status, Map<Item, Integer> needs) {
        ServerLevel level = inv.level;
        TemplateInfo template = GovernorProduction.chooseTemplate(level, ctx, md, inv, BuildingType.VILLAGER_HOUSE);
        if (template == null) return state(status, GovernorProduction.STATE_BLOCKED, "no_template", "");
        GovernorProduction.TemplateCost templateCost = GovernorProduction.templateCost(level, template);
        if (templateCost == null) return state(status, GovernorProduction.STATE_BLOCKED, "no_template", "");
        Map<Item, Integer> missing = new LinkedHashMap<>();
        String[] cost = GovernorProduction.costProblem(ctx, templateCost, inv, missing);
        if (cost != null) {
            for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
            return state(status, GovernorProduction.STATE_BLOCKED, cost[0], cost[1]);
        }
        if (SiteFinder.isPaused(level, md, HOUSE_SEARCH)) return state(status, GovernorProduction.STATE_BLOCKED, "no_site", "");

        // beside the new bell, outside the radius of the other villages
        List<BlockPos> others = new ArrayList<>();
        for (RecruitsVillage village : ctx.getVillages()) {
            if (flatDistance(village.getCenter(), bell) > 1) others.add(village.getCenter());
        }
        int width = template.width();
        int depth = template.depth();
        SiteFinder.Site site = SiteFinder.find(inv, bell, width, depth, template.height(), SiteFinder.Requirement.NONE,
                SiteFinder.MAX_HEIGHT_DIFFERENCE, occupancy, pos -> {
                    if (flatDistance(pos, bell) > HOUSE_RANGE) return false;
                    for (BlockPos center : others) if (flatDistance(pos, center) < RecruitsVillage.RADIUS + Math.max(width, depth)) return false;
                    return true;
                });
        SiteFinder.searched(level, md, HOUSE_SEARCH, site != null);
        if (site == null) return state(status, GovernorProduction.STATE_BLOCKED, "no_site", "");
        CompoundTag nbt = GovernorProduction.loadTemplate(template);
        if (nbt == null) return state(status, GovernorProduction.STATE_BLOCKED, "no_template", "");

        BuildArea area = GovernorProduction.createArea(level, ctx, inv, width, template.height(), depth, nbt, false, true);
        GovernorProduction.startBuilding(level, area, site.origin(), site.facing());
        String[] unpaid = GovernorProduction.payStarted(ctx, area);
        if (unpaid != null) return state(status, GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);
        GovernorProduction.templateUsed(md, BuildingType.VILLAGER_HOUSE);

        settlement.putInt("houses", settlement.getInt("houses") + 1);
        md.put("settlements", settlements);
        CompoundTag build = new CompoundTag();
        build.putString("type", TYPE);
        build.putString("part", PART_HOUSE);
        build.putString("settlement", settlement.getString("id"));
        build.putLong("day", ctx.getDay());
        build.putString("template", template.name());
        builds.put(area.getUUID().toString(), build);
        GovernorProduction.addEvent(md, Component.translatable("chat.workers.governor.started",
                Component.translatable("gui.workers.governor.step." + BuildingType.VILLAGER_HOUSE.getKey()),
                site.origin().getX(), site.origin().getY(), site.origin().getZ()));
        status.putBoolean("started", true);
        return state(status, GovernorProduction.STATE_BUILDING, "building", "0");
    }

    /** The square is finished: its bell is the middle of the new village. */
    static void onBuildFinished(GovernorContext ctx, CompoundTag md, CompoundTag build, BuildArea area) {
        if (!build.getString("part").equals(PART_SQUARE)) return;
        ListTag settlements = md.getList("settlements", Tag.TAG_COMPOUND);
        CompoundTag settlement = null;
        for (int i = 0; i < settlements.size(); i++) {
            if (settlements.getCompound(i).getString("id").equals(build.getString("settlement"))) settlement = settlements.getCompound(i);
        }
        if (settlement == null) return;

        ServerLevel level = ctx.getLevel();
        BlockPos bell = null;
        AABB box = area.getArea();
        for (BlockPos pos : BlockPos.betweenClosed((int) Math.floor(box.minX), (int) Math.floor(box.minY), (int) Math.floor(box.minZ),
                (int) Math.ceil(box.maxX), (int) Math.ceil(box.maxY), (int) Math.ceil(box.maxZ))) {
            if (level.getBlockState(pos).getBlock() instanceof BellBlock) {
                bell = pos.immutable();
                break;
            }
        }
        // no bell (the player took it away): the settlement is given up at the next planning
        if (bell == null) return;
        settlement.putLong("bell", bell.asLong());
        settlement.putInt("phase", PHASE_HOUSES);
        RecruitsVillageManager manager = VillageEvents.villageManager;
        if (manager != null) {
            RecruitsVillage village = manager.foundVillage(level, bell);
            if (village != null) settlement.putUUID("village", village.getId());
        }
        md.put("settlements", settlements);
    }

    /**
     * Jobless villagers of the old village get free beds of the new one and its bell as meeting point. They walk
     * there themselves (home at night, the bell at the meeting). The old village keeps enough jobless villagers.
     */
    private static void settle(GovernorContext ctx, ServerLevel level, CompoundTag settlement, BlockPos bell) {
        int settlers = settlement.getInt("settlers");
        if (settlers >= SETTLERS) return;
        RecruitsVillageManager manager = VillageEvents.villageManager;
        if (manager == null || !settlement.hasUUID("source")) return;
        RecruitsVillage source = manager.getVillage(settlement.getUUID("source"));
        if (source == null || !level.isLoaded(source.getCenter())) return;
        RecruitsVillage target = settlement.hasUUID("village") ? manager.getVillage(settlement.getUUID("village")) : null;
        if (target == null) {
            target = manager.foundVillage(level, bell);
            if (target == null) target = manager.findVillage(level.dimension(), bell);
            if (target == null) return;
            settlement.putUUID("village", target.getId());
        }
        RecruitsVillage newVillage = target;

        List<Villager> jobless = manager.findJoblessResidents(level, source);
        jobless.sort(Comparator.comparingDouble(villager -> villager.distanceToSqr(bell.getX(), bell.getY(), bell.getZ())));
        PoiManager poi = level.getPoiManager();
        long day = ctx.getDay();
        while (settlers < SETTLERS && jobless.size() > RecruitsVillageManager.MIN_JOBLESS_FOR_HIRE) {
            // only a bed that belongs to the new village (its bell is the nearest)
            Optional<BlockPos> bed = poi.take(holder -> holder.is(PoiTypes.HOME),
                    (holder, pos) -> manager.findVillage(level.dimension(), pos) == newVillage, bell, BED_RANGE);
            if (bed.isEmpty()) break;
            Villager villager = jobless.remove(0);
            villager.releasePoi(MemoryModuleType.HOME);
            villager.releasePoi(MemoryModuleType.MEETING_POINT);
            villager.getBrain().setMemory(MemoryModuleType.HOME, GlobalPos.of(level.dimension(), bed.get()));
            poi.take(holder -> holder.is(PoiTypes.MEETING), (holder, pos) -> pos.equals(bell), bell, 1)
                    .ifPresent(pos -> villager.getBrain().setMemory(MemoryModuleType.MEETING_POINT, GlobalPos.of(level.dimension(), pos)));
            source.residents.remove(villager.getUUID());
            newVillage.residents.put(villager.getUUID(), day);
            newVillage.lastResidentSeenTime = level.getGameTime();
            settlers++;
        }
        settlement.putInt("settlers", settlers);
    }

    /** Bells of the villages the Governor founded, they never become the middle of the layout. */
    static Set<BlockPos> bells(CompoundTag md) {
        Set<BlockPos> set = new HashSet<>();
        ListTag settlements = md.getList("settlements", Tag.TAG_COMPOUND);
        for (int i = 0; i < settlements.size(); i++) {
            if (settlements.getCompound(i).contains("bell")) set.add(BlockPos.of(settlements.getCompound(i).getLong("bell")));
        }
        return set;
    }

    /** The square: a 5x5 floor of cobblestone with a bell standing in the middle. */
    private static CompoundTag square() {
        ListTag blocks = new ListTag();
        for (int x = 0; x < SQUARE_SIZE; x++) {
            for (int z = 0; z < SQUARE_SIZE; z++) blocks.add(block(x, 0, z, Blocks.COBBLESTONE.defaultBlockState()));
        }
        blocks.add(block(SQUARE_SIZE / 2, 1, SQUARE_SIZE / 2, Blocks.BELL.defaultBlockState()));
        CompoundTag nbt = new CompoundTag();
        nbt.putString("name", TYPE);
        nbt.putInt("width", SQUARE_SIZE);
        nbt.putInt("height", 2);
        nbt.putInt("depth", SQUARE_SIZE);
        nbt.putString("facing", Direction.NORTH.getName());
        nbt.put("blocks", blocks);
        nbt.put("entities", new ListTag());
        return nbt;
    }

    private static CompoundTag block(int x, int y, int z, BlockState state) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("x", x);
        tag.putInt("y", y);
        tag.putInt("z", z);
        tag.putString("block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        tag.put("state", NbtUtils.writeBlockState(state));
        return tag;
    }

    private static double flatDistance(BlockPos a, BlockPos b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    private static String settlersText(CompoundTag settlement) {
        return settlement.getInt("settlers") + "/" + SETTLERS;
    }

    private static CompoundTag state(CompoundTag status, int state, String reason, String arg) {
        status.putInt("state", state);
        status.putString("reason", reason);
        status.putString("arg", arg);
        return status;
    }
}
