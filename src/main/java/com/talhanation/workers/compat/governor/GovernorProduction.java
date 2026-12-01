package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.api.governor.HireOffer;
import com.talhanation.recruits.api.governor.HireRequest;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.workers.config.BuildPaymentMode;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.BuilderEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.entities.workarea.CropArea;
import com.talhanation.workers.entities.workarea.HomeArea;
import com.talhanation.workers.entities.workarea.MarketArea;
import com.talhanation.workers.entities.workarea.StorageArea;
import com.talhanation.workers.init.ModEntityTypes;
import com.talhanation.workers.world.BuildingPrice;
import com.talhanation.workers.world.template.BiomeStyle;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateIndex;
import com.talhanation.workers.world.template.TemplateInfo;
import com.talhanation.workers.world.template.TemplateSlot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;

import javax.annotation.Nullable;
import java.util.*;

/**
 * The production part of the Governor, run about once per minute (and at the daily meeting, which also counts
 * the speciality days, saves up for buildings and writes the report):
 * <ol>
 *     <li>read the land, what already stands ({@link ClaimScan}) and what the owner has in the claim,</li>
 *     <li>tools, minimum stocks and trades,</li>
 *     <li>hire workers for work areas without worker, and a builder if a noble offers one,</li>
 *     <li>roads and wall first, then the needed buildings by their score (with the player's priority),
 *     one per free builder, each on a plot of the {@link VillageLayout}.</li>
 * </ol>
 * Everything is kept in the module data of the claim ({@link GovernorContext#getModuleData()}).
 */
public final class GovernorProduction {

    public static final int STATE_DONE = 0;
    public static final int STATE_BUILDING = 1;
    public static final int STATE_BLOCKED = 2;
    public static final int STATE_IMPOSSIBLE = 3;
    public static final int STATE_WAITING = 4;

    /** Free beds a village should have, so new villagers can move in (more inhabitants, more taxes). */
    public static final int FREE_VILLAGER_BEDS = 2;
    /** Free beds while the village has to grow for its next noble (see {@link GovernorVillagers}). */
    public static final int GROWTH_FREE_BEDS = 4;
    private static final int VILLAGE_RADIUS = 48;
    private static final int MAX_EVENTS = 12;
    /** More builds than this wait for a free builder: the Governor hires one more. */
    public static final int MAX_WAITING_BUILDS = 4;
    /**
     * Build areas of the Governor that may stand at once per builder. Road segments and wall pieces are started several
     * in one planning (a builder is faster than one planning per minute), buildings one after another.
     */
    static final int BUILDS_PER_BUILDER = 3;
    /** Ticks between two quick checks of the builders of a claim (see {@link GovernorBuilderCheck}). */
    static final int BUILDER_CHECK_TICKS = 200;
    /** Least ticks between two quick plannings of the build list of a claim. */
    private static final int QUICK_PLAN_TICKS = 100;

    private GovernorProduction() {
    }

    public static boolean isBuildingEnabled(CompoundTag md) {
        return !md.contains("build") || md.getBoolean("build");
    }

    // ------------------------------------------------------------------ planning

    /**
     * The planning: hire, build, supply, trade. Runs about once per minute, when the owner opens the screen, and
     * at the daily meeting; the daily run also counts the speciality days and writes the report.
     */
    public static void update(GovernorContext ctx, boolean daily) {
        UUID owner = ctx.getOwner();
        if (owner == null || ctx.getClaim().getClaimedChunks().isEmpty()) return;
        ServerLevel level = ctx.getLevel();
        CompoundTag md = ctx.getModuleData();
        TemplateIndex templates = TemplateIndex.get();
        if (templates != null) templates.refresh(false);

        GovernorTerrain.update(level, ctx.getClaim(), md, daily);
        // what already stands in the claim: roads and buildings the layout plans around
        ClaimScan.update(level, ctx.getClaim(), md, daily);
        ClaimInventory inv = ClaimInventory.collect(level, ctx.getClaim(), owner);
        int inhabitants = ctx.getInhabitants();
        // what only changes with the work areas: read again at the meeting, when an area came or went, or a build finished
        boolean changed = areasChanged(md, inv) || md.getBoolean("replan") || daily;
        md.remove("replan");
        if (changed || !md.contains("freeBeds")) md.putInt("freeBeds", freeVillagerBeds(ctx, inv));

        // the workers no free unit and no noble can give: the next noble election of the claim prefers them
        Set<ResourceLocation> wanted = new LinkedHashSet<>();
        hireWorkers(ctx, inv, wanted);
        // what the fields grow, from the plantable items of the storages
        GovernorFields.updateSeeds(inv, md, GovernorMarket.foodStock(inv) < GovernorMarket.foodMinimum(inv, inhabitants), daily);
        // no noble offers a needed worker, or the next noble needs more inhabitants: the village has to grow
        boolean growth = GovernorVillagers.needsGrowth(ctx, md);
        md.putBoolean("growth", growth);

        // materials of the planned builds per step, then where everything comes from (tools, worker needs, builds)
        CompoundTag buildNeeds = new CompoundTag();
        List<CompoundTag> steps = isBuildingEnabled(md) ? planBuilds(ctx, md, inv, buildNeeds, inhabitants, changed) : List.of();
        ListTag list = new ListTag();
        list.addAll(steps);
        md.put("steps", list);
        for (CompoundTag step : steps) {
            if (step.getInt("state") != STATE_BLOCKED || !step.getString("reason").equals("no_worker")) continue;
            ProductionStep blocked = ProductionStep.fromKey(step.getString("type"));
            if (blocked != null && blocked.getWorker() != null) wanted.add(blocked.getWorker());
        }
        writeWanted(ctx, md, wanted);
        hireWanderers(ctx, md, inv, steps);

        SupplyPlanner supply = SupplyPlanner.run(ctx, inv, buildNeeds);
        boolean merchant = GovernorMarket.updateTrades(inv, md, supply.buy, supply.reserved, inhabitants, daily);
        // the merchant needs money for what he buys: from the treasury into the market
        int funded = GovernorMarket.fundMerchant(ctx, inv, supply.buy);
        // summed up until the next daily report
        if (funded > 0) md.putInt("fundedSinceReport", md.getInt("fundedSinceReport") + funded);
        writeStock(md, inv, inhabitants);
        writeNext(md);
        if (!daily) return;
        saveUp(ctx, md);

        // report: one bottleneck and one hint; the same request is not repeated every day
        if (!supply.missingTools.isEmpty()) {
            addEvent(md, Component.translatable("chat.workers.governor.no_tools", countOf(supply.missingTools), names(supply.missingTools)));
        }
        if (!supply.buy.isEmpty() && !merchant && askOnce(md, "askedMerchant", supply.buy)) {
            addEvent(md, Component.translatable("chat.workers.governor.no_merchant", names(supply.buy)));
        }
        if (!supply.player.isEmpty() && askOnce(md, "askedPlayer", supply.player)) {
            addEvent(md, Component.translatable("chat.workers.governor.player_needed", names(supply.player)));
        }
        if (supply.player.isEmpty()) md.remove("askedPlayer");
        if (md.getInt("fundedSinceReport") > 0) {
            addEvent(md, Component.translatable("chat.workers.governor.merchant_funded", md.getInt("fundedSinceReport")));
            md.remove("fundedSinceReport");
        }
        if (supply.buy.isEmpty() || merchant) md.remove("askedMerchant");
        for (CompoundTag step : steps) {
            if (step.getInt("state") == STATE_BLOCKED) {
                addEvent(md, Component.translatable("chat.workers.governor.blocked",
                        Component.translatable("gui.workers.governor.step." + step.getString("type")),
                        reasonText(step.getString("reason"), step.getString("arg"))));
                break;
            }
        }
    }

    /**
     * Quick planning of the build list only, between the plannings every minute: a build finished, or a builder has
     * room while something waits. Scan, terrain, hiring, seeds and the report wait for the next full planning; the
     * materials of what was started go to the supply right away. At most every {@link #QUICK_PLAN_TICKS} per claim.
     */
    public static void updateBuilds(GovernorContext ctx) {
        UUID owner = ctx.getOwner();
        if (owner == null || !ctx.isLoaded() || ctx.getClaim().getClaimedChunks().isEmpty()) return;
        CompoundTag md = ctx.getModuleData();
        if (!isBuildingEnabled(md)) return;
        ServerLevel level = ctx.getLevel();
        long now = level.getGameTime();
        long last = md.getLong("quickPlanTick");
        if (md.contains("quickPlanTick") && now - last >= 0 && now - last < QUICK_PLAN_TICKS) return;
        md.putLong("quickPlanTick", now);

        ClaimInventory inv = ClaimInventory.collect(level, ctx.getClaim(), owner);
        int inhabitants = ctx.getInhabitants();
        boolean changed = areasChanged(md, inv) || md.getBoolean("replan");
        md.remove("replan");
        if (changed || !md.contains("freeBeds")) md.putInt("freeBeds", freeVillagerBeds(ctx, inv));

        CompoundTag buildNeeds = new CompoundTag();
        List<CompoundTag> steps = planBuilds(ctx, md, inv, buildNeeds, inhabitants, changed);
        ListTag list = new ListTag();
        list.addAll(steps);
        md.put("steps", list);
        writeNext(md);
        SupplyPlanner supply = SupplyPlanner.run(ctx, inv, buildNeeds);
        GovernorMarket.updateTrades(inv, md, supply.buy, supply.reserved, inhabitants, false);
    }

    /**
     * The quick check, from what the last planning wrote (no entities are searched): the builders have room for one
     * more build area, and a road, the wall or a building waits for it.
     */
    static boolean buildersHaveRoom(CompoundTag md) {
        if (!isBuildingEnabled(md)) return false;
        int builders = md.getInt("builders");
        if (builders <= 0) return false;
        CompoundTag builds = md.getCompound("builds");
        int buildings = 0;
        for (String key : builds.getAllKeys()) {
            String type = builds.getCompound(key).getString("type");
            if (!type.equals("road") && !type.equals("wall")) buildings++;
        }
        if (builders * BUILDS_PER_BUILDER - builds.size() <= 0) return false;
        boolean buildingRoom = builders - buildings > 0;

        ListTag steps = md.getList("steps", Tag.TAG_COMPOUND);
        for (int i = 0; i < steps.size(); i++) {
            CompoundTag step = steps.getCompound(i);
            String type = step.getString("type");
            int state = step.getInt("state");
            if (type.equals("road_net") || type.equals("wall")) {
                // more segments or pieces may start next to the ones being built
                if (state == STATE_WAITING || state == STATE_BUILDING) return true;
            }
            else if (buildingRoom && step.getString("reason").equals("builder_busy")) return true;
        }
        return false;
    }

    /**
     * The next step for the info tab of the Governor screen: the first building of the list that is not done,
     * with why it waits. Empty if everything is done.
     */
    private static void writeNext(CompoundTag md) {
        ListTag steps = md.getList("steps", Tag.TAG_COMPOUND);
        for (int i = 0; i < steps.size(); i++) {
            CompoundTag step = steps.getCompound(i);
            int state = step.getInt("state");
            if (state == STATE_DONE || state == STATE_IMPOSSIBLE) continue;
            if (state == STATE_WAITING && step.getString("reason").equals("not_needed")) continue;
            // the workplaces of the other professions wait on purpose
            if (state == STATE_WAITING && step.contains("job")) continue;
            Component name = step.contains("job") ? VillagerJobPlanner.workplaceName(step.getString("job"))
                    : Component.translatable("gui.workers.governor.step." + step.getString("type"));
            Component line = Component.translatable("gui.workers.governor.next", name, reasonText(step.getString("reason"), step.getString("arg")));
            md.putString("next", Component.Serializer.toJson(line));
            return;
        }
        md.remove("next");
    }

    /** Workers the claim needs but can not hire: for the noble election (Recruits) and the founding of villages. */
    private static void writeWanted(GovernorContext ctx, CompoundTag md, Set<ResourceLocation> wanted) {
        ctx.setWantedUnits(wanted);
        ListTag list = new ListTag();
        for (ResourceLocation id : wanted) list.add(StringTag.valueOf(id.toString()));
        md.put("wanted", list);
    }

    /** True if these items were not asked for yet; the items are remembered until the request changes. */
    private static boolean askOnce(CompoundTag md, String key, Map<Item, Integer> items) {
        List<String> ids = new ArrayList<>();
        for (Item item : items.keySet()) ids.add(GovernorMarket.id(item));
        Collections.sort(ids);
        String text = String.join(";", ids);
        if (text.equals(md.getString(key))) return false;
        md.putString(key, text);
        return true;
    }

    /** True if work areas or claimed chunks changed since the last planning (order does not matter). */
    private static boolean areasChanged(CompoundTag md, ClaimInventory inv) {
        long hash = inv.claim.getClaimedChunks().size();
        for (ChunkPos chunk : inv.claim.getClaimedChunks()) hash += chunk.toLong() * 31;
        for (AbstractWorkAreaEntity area : inv.areas) hash += area.getUUID().getMostSignificantBits() ^ area.getUUID().getLeastSignificantBits();
        if (md.contains("areasHash") && md.getLong("areasHash") == hash) return false;
        md.putLong("areasHash", hash);
        return true;
    }

    // ------------------------------------------------------------------ hiring

    /** Work areas one worker of this step serves: a farmer and an animal farmer up to six, the others one. */
    static int areasPerWorker(ProductionStep step) {
        return step == ProductionStep.FARM || step == ProductionStep.ANIMAL_PEN ? 6 : 1;
    }

    /**
     * Hires a builder if there is none or more than {@link #MAX_WAITING_BUILDS} builds wait for one, and workers
     * for the work areas no worker serves yet. A farmer or an animal farmer of the Governor takes up to six areas
     * (the nearest free ones), the others one each.
     * Workers of the Governor join the garrison: he pays and supplies them.
     */
    public static void hireWorkers(GovernorContext ctx, ClaimInventory inv) {
        hireWorkers(ctx, inv, null);
    }

    /** @param wanted gets the workers that are needed, but no free unit and no noble can give (null: not collected) */
    public static void hireWorkers(GovernorContext ctx, ClaimInventory inv, @Nullable Set<ResourceLocation> wanted) {
        if (!ctx.isLoaded()) return;
        UUID claim = ctx.getClaimId();
        // the Governor's workers must be free to go to their work areas (not following or holding a position)
        for (AbstractWorkerEntity worker : inv.workers) {
            if (GovernorWorkers.isGovernorWorker(worker, claim)) GovernorWorkers.letWork(worker);
        }

        ResourceLocation builder = new ResourceLocation("workers", "builder");
        boolean noBuilder = inv.workers(BuilderEntity.class).isEmpty();
        // one more builder: a free one or from a noble, the builders of the claim are all busy
        boolean moreBuilders = !noBuilder && waitingForBuilder(ctx.getModuleData()) > MAX_WAITING_BUILDS
                && (hasFree(inv, builder) || hasOffer(ctx, builder));
        if (noBuilder || moreBuilders) {
            if (moreBuilders || hasSource(ctx, inv, builder)) {
                ctx.requestHire(new HireRequest("workers:builder", builder, 5, 1, unit -> {
                    if (unit instanceof AbstractWorkerEntity worker) {
                        worker.setGovernorClaim(claim);
                        GovernorWorkers.letWork(worker);
                    }
                }).asGarrison());
            }
            else if (noBuilder && wanted != null) wanted.add(builder);
        }

        for (ProductionStep step : ProductionStep.values()) {
            ResourceLocation workerId = step.getWorker();
            if (workerId == null || step.getArea() == null) continue;
            List<? extends AbstractWorkAreaEntity> areas = inv.areas(step.getArea());
            if (areas.isEmpty()) continue;
            int perWorker = areasPerWorker(step);

            Set<UUID> served = new HashSet<>();
            List<AbstractWorkerEntity> mine = new ArrayList<>();
            int free = 0;
            for (AbstractWorkerEntity worker : inv.workers) {
                if (!workerId.equals(BuiltInRegistries.ENTITY_TYPE.getKey(worker.getType()))) continue;
                List<UUID> assigned = worker.getAssignedWorkAreas();
                served.addAll(assigned);
                if (claim.equals(worker.getGovernorClaim())) mine.add(worker);
                else if (assigned.isEmpty()) free++;
            }
            List<AbstractWorkAreaEntity> open = new ArrayList<>();
            for (AbstractWorkAreaEntity area : areas) if (!served.contains(area.getUUID())) open.add(area);

            // the Governor's own workers of this kind take more areas, up to their limit
            for (AbstractWorkerEntity worker : mine) {
                if (open.isEmpty()) break;
                List<UUID> assigned = new ArrayList<>(worker.getAssignedWorkAreas());
                if (assigned.size() >= perWorker) continue;
                open.sort(Comparator.comparingDouble(area -> area.distanceToSqr(worker)));
                while (assigned.size() < perWorker && !open.isEmpty()) assigned.add(open.remove(0).getUUID());
                worker.setAssignedWorkAreas(assigned);
            }
            // a worker of the player without assignment works the nearest areas anyway
            for (int i = 0; i < free * perWorker && !open.isEmpty(); i++) open.remove(0);

            // the rest: one new worker per group of nearby areas
            if (!open.isEmpty() && wanted != null && !hasFree(inv, workerId) && !hasOffer(ctx, workerId)) wanted.add(workerId);
            while (!open.isEmpty()) {
                AbstractWorkAreaEntity first = open.remove(0);
                List<UUID> group = new ArrayList<>();
                group.add(first.getUUID());
                open.sort(Comparator.comparingDouble(area -> area.distanceToSqr(first)));
                while (group.size() < perWorker && !open.isEmpty()) group.add(open.remove(0).getUUID());
                ctx.requestHire(new HireRequest("workers:area:" + first.getUUID(), workerId, 3, 1, unit -> {
                    if (unit instanceof AbstractWorkerEntity worker) {
                        worker.setGovernorClaim(claim);
                        worker.setAssignedWorkAreas(group);
                        GovernorWorkers.letWork(worker);
                    }
                }).asGarrison());
            }
        }
    }

    /**
     * A work area of the step has no worker (none assigned, no free worker of the player for it): the status of its
     * hire request (key below {@code gui.recruits.governor.recruit_status}), "waiting" if there is none yet.
     * Null if every area is served.
     */
    @Nullable
    private static String missingWorker(GovernorContext ctx, ClaimInventory inv, ProductionStep step) {
        ResourceLocation workerId = step.getWorker();
        if (workerId == null || step.getArea() == null) return null;
        Set<UUID> served = new HashSet<>();
        int free = 0;
        for (AbstractWorkerEntity worker : inv.workers) {
            if (!workerId.equals(BuiltInRegistries.ENTITY_TYPE.getKey(worker.getType()))) continue;
            List<UUID> assigned = worker.getAssignedWorkAreas();
            served.addAll(assigned);
            if (assigned.isEmpty() && !ctx.getClaimId().equals(worker.getGovernorClaim())) free++;
        }
        List<AbstractWorkAreaEntity> open = new ArrayList<>();
        for (AbstractWorkAreaEntity area : inv.areas(step.getArea())) if (!served.contains(area.getUUID())) open.add(area);
        // like the hiring: a free worker of the player works the nearest areas
        if (open.size() <= free * areasPerWorker(step)) return null;
        for (AbstractWorkAreaEntity area : open) {
            HireRequest request = ctx.getHireRequest("workers:area:" + area.getUUID());
            if (request != null) return request.getStatus();
        }
        return "waiting";
    }

    private static boolean hasSource(GovernorContext ctx, ClaimInventory inv, ResourceLocation workerId) {
        return hasSource(ctx, inv, workerId, 1);
    }

    /**
     * A wandering worker (no owner) stands in the claim and a step of high priority that is not done needs him: he is
     * hired right away, before he leaves again. Without area he waits as a worker of the Governor, the building
     * of the step gets built (he counts as source) and he gets its area when it stands.
     */
    private static void hireWanderers(GovernorContext ctx, CompoundTag md, ClaimInventory inv, List<CompoundTag> steps) {
        if (!ctx.isLoaded()) return;
        UUID claim = ctx.getClaimId();
        Set<ResourceLocation> asked = new HashSet<>();
        for (CompoundTag status : steps) {
            if (status.getInt("state") == STATE_DONE || status.getInt("state") == STATE_IMPOSSIBLE) continue;
            ProductionStep step = ProductionStep.fromKey(status.getString("type"));
            if (step == null || step.getWorker() == null || getPriority(md, step.getKey()) != PRIORITY_HIGH) continue;
            ResourceLocation workerId = step.getWorker();
            if (!hasFree(inv, workerId) || hasWaiting(inv, claim, workerId) || !asked.add(workerId)) continue;
            ctx.requestHire(new HireRequest("workers:wanderer:" + workerId, workerId, 4, 1, unit -> {
                if (unit instanceof AbstractWorkerEntity worker) {
                    worker.setGovernorClaim(claim);
                    GovernorWorkers.letWork(worker);
                }
            }).asGarrison());
        }
    }

    /** A worker of the Governor of this kind without area: he takes the next area of his kind. */
    private static boolean hasWaiting(ClaimInventory inv, UUID claim, ResourceLocation workerId) {
        for (AbstractWorkerEntity worker : inv.workers) {
            if (!workerId.equals(BuiltInRegistries.ENTITY_TYPE.getKey(worker.getType()))) continue;
            if (claim.equals(worker.getGovernorClaim()) && worker.getAssignedWorkAreas().isEmpty()) return true;
        }
        return false;
    }

    /** Builds of the last planning that only wait for a free builder. */
    private static int waitingForBuilder(CompoundTag md) {
        int waiting = 0;
        ListTag steps = md.getList("steps", Tag.TAG_COMPOUND);
        for (int i = 0; i < steps.size(); i++) {
            if (steps.getCompound(i).getString("reason").equals("builder_busy")) waiting++;
        }
        return waiting;
    }

    private static boolean hasOffer(GovernorContext ctx, ResourceLocation workerId) {
        for (HireOffer offer : ctx.getNobleOffers(workerId)) {
            if (!offer.isLocked() && offer.uses() > 0) return true;
        }
        return false;
    }

    /** A worker without owner in the claim (e.g. a wandering worker) the Governor can hire. */
    private static boolean hasFree(ClaimInventory inv, ResourceLocation workerId) {
        for (AbstractWorkerEntity worker : inv.freeWorkers) {
            if (workerId.equals(BuiltInRegistries.ENTITY_TYPE.getKey(worker.getType()))) return true;
        }
        return false;
    }

    /**
     * A free worker of the owner, a worker of the Governor who can take one more area, a worker without owner in the
     * claim, or a noble who offers one.
     */
    private static boolean hasSource(GovernorContext ctx, ClaimInventory inv, ResourceLocation workerId, int perWorker) {
        for (AbstractWorkerEntity worker : inv.workers) {
            if (!workerId.equals(BuiltInRegistries.ENTITY_TYPE.getKey(worker.getType()))) continue;
            if (worker.getAssignedWorkArea() == null) return true;
            if (ctx.getClaimId().equals(worker.getGovernorClaim()) && worker.getAssignedWorkAreas().size() < perWorker) return true;
        }
        return hasFree(inv, workerId) || hasOffer(ctx, workerId);
    }

    // ------------------------------------------------------------------ build list

    /** Roads and wall of one planning: their status, what they still need and whether they may start more. */
    private static class Infra {
        @Nullable
        CompoundTag road;
        @Nullable
        CompoundTag wall;
        boolean roadOpen = true;
        boolean wallOpen = true;
        boolean replan;
        final Map<Item, Integer> roadNeeds = new LinkedHashMap<>();
        final Map<Item, Integer> wallNeeds = new LinkedHashMap<>();

        Infra(boolean replan) {
            this.replan = replan;
        }
    }

    /**
     * Starts road segments and wall pieces in turn while there is room. A planner that could not start one (blocked,
     * nothing left) is not asked again in this planning, so its needs count once. Returns how many were started.
     */
    private static int startInfra(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag builds, @Nullable String startReason,
                                  Infra infra, int room) {
        int started = 0;
        while (true) {
            boolean any = false;
            int left = room - started;
            // asked once without room for the status, after that only with room
            if (infra.roadOpen && (infra.road == null || left > 0)) {
                infra.road = RoadPlanner.next(ctx, md, inv, builds, startReason, left > 0, infra.replan, infra.roadNeeds);
                infra.replan = false;
                if (infra.road.getBoolean("started")) {
                    started++;
                    any = true;
                }
                else if (left > 0) infra.roadOpen = false;
            }
            left = room - started;
            if (infra.wallOpen && (infra.wall == null || left > 0)) {
                infra.wall = WallPlanner.next(ctx, md, inv, builds, startReason, left > 0, infra.wallNeeds);
                if (infra.wall.getBoolean("started")) {
                    started++;
                    any = true;
                }
                else if (left > 0) infra.wallOpen = false;
            }
            if (!any || room - started <= 0) return started;
        }
    }

    /** Running Governor builds that are no road segment or wall piece. */
    private static int runningBuildings(List<BuildArea> running, CompoundTag builds) {
        int count = 0;
        for (BuildArea area : running) {
            String type = builds.getCompound(area.getUUID().toString()).getString("type");
            if (!type.equals("road") && !type.equals("wall")) count++;
        }
        return count;
    }

    /**
     * The build list. First what always has high priority: repairs of the wall, the roads (a building waits for the
     * road to its plot), the wall. Then the buildings the claim needs, the highest score first (see {@link #score}),
     * one per free builder. Roads and wall pieces fill up to {@link #BUILDS_PER_BUILDER} build areas per builder, one place
     * per free builder stays for the buildings. Every step notes why it stands as it stands.
     */
    public static List<CompoundTag> planBuilds(GovernorContext ctx, CompoundTag md, ClaimInventory inv, CompoundTag buildNeeds, int inhabitants,
                                               boolean changed) {
        List<CompoundTag> result = new ArrayList<>();
        ServerLevel level = ctx.getLevel();
        // a claim planned on the old road grid: moved to the new one first
        RoadPlanner.migrateGrid(md);
        int[] terrain = GovernorTerrain.totals(md);
        boolean foodLow = GovernorMarket.foodStock(inv) < GovernorMarket.foodMinimum(inv, inhabitants);
        // the buildings that make the specialities, with their weight
        Map<ProductionStep, Integer> special = Specialities.steps(md, level);
        List<BuildArea> running = inv.governorBuilds();
        int builders = inv.workers(BuilderEntity.class).size();
        CompoundTag builds = md.getCompound("builds");
        // mines whose entrance stands: stairs down, then tunnel after tunnel
        GovernorMines.update(ctx, md, inv);
        // places for build areas: up to BUILDS_PER_BUILDER per builder
        int room = Math.max(0, builders * BUILDS_PER_BUILDER - running.size());
        // buildings one after another: one per builder, road segments and wall pieces do not count
        int freeBuilders = Math.min(room, Math.max(0, builders - runningBuildings(running, builds)));
        String startReason = inv.storages.isEmpty() ? "no_storage" : builders == 0 ? "no_builder" : null;
        BlockPos center = VillageLayout.center(ctx, inv);
        // for the plan tab
        md.putLong("center", center.asLong());

        // repairs of the wall come first
        if (room > 0 && startReason == null && WallPlanner.startRepair(ctx, md, inv, builds)) {
            room--;
            freeBuilders = Math.min(freeBuilders, room);
        }

        // then the roads and the wall: always high priority, several pieces at once, a place per free builder stays for the buildings
        Infra infra = new Infra(changed);
        room -= startInfra(ctx, md, inv, builds, startReason, infra, room - freeBuilders);
        freeBuilders = Math.min(freeBuilders, room);
        int buildersBefore = freeBuilders;

        // the fields of a generated village: taken away, the ground is for plots
        Map<Item, Integer> farmNeeds = new LinkedHashMap<>();
        CompoundTag farms = VanillaFarms.next(ctx, md, inv, builds, startReason, freeBuilders > 0, farmNeeds);
        if (farms.getBoolean("started")) freeBuilders--;
        if (!farmNeeds.isEmpty()) buildNeeds.putString(VanillaFarms.TYPE, encode(farmNeeds));

        // what the player ordered to be taken away (plan tab, cancelled builds): before new buildings
        Map<Item, Integer> demolishNeeds = new LinkedHashMap<>();
        CompoundTag demolish = GovernorDemolish.next(ctx, md, inv, builds, startReason, freeBuilders > 0, demolishNeeds);
        if (demolish != null && demolish.getBoolean("started")) freeBuilders--;
        if (!demolishNeeds.isEmpty()) buildNeeds.putString(GovernorDemolish.TYPE, encode(demolishNeeds));

        // the buildings: the needed ones by their score, the others after them in the order of the list
        VillageLayout.Occupancy occupancy = new VillageLayout.Occupancy(md, inv);
        Map<ProductionStep, CompoundTag> scores = new EnumMap<>(ProductionStep.class);
        for (ProductionStep step : ProductionStep.NORMAL_ORDER) {
            // what the player planned is built in any case: needed or not, with or without its worker
            boolean planned = VillageLayout.hasPlayerPlot(md, step.getKey());
            if ((!planned && impossibleReason(step, md, terrain, inv) != null) || runningFor(running, builds, step) != null) continue;
            if (!planned && !isNeeded(step, ctx, md, inv, special, foodLow)) continue;
            scores.put(step, score(step, ctx, md, inv, special, foodLow, inhabitants));
        }
        List<ProductionStep> order = new ArrayList<>(scores.keySet());
        order.sort(Comparator.comparingInt((ProductionStep step) -> scores.get(step).getInt("score")).reversed());
        for (ProductionStep step : ProductionStep.NORMAL_ORDER) if (!scores.containsKey(step)) order.add(step);

        int materialBuilds = 0;
        for (ProductionStep step : order) {
            CompoundTag status = new CompoundTag();
            status.putString("type", step.getKey());
            status.putInt("priority", getPriority(md, step.getKey()));
            if (scores.containsKey(step)) {
                status.putInt("score", scores.get(step).getInt("score"));
                status.putString("parts", scores.get(step).getString("parts"));
            }
            result.add(status);
            putTemplate(status, level, ctx, md, inv, step);
            boolean planned = VillageLayout.hasPlayerPlot(md, step.getKey());

            String impossible = planned ? null : impossibleReason(step, md, terrain, inv);
            if (impossible != null) {
                setState(status, STATE_IMPOSSIBLE, impossible, "");
                continue;
            }

            BuildArea inProgress = runningFor(running, builds, step);
            if (inProgress != null) {
                // the picture shows what is being built, not the template the next build would take
                CompoundTag runningBuild = builds.getCompound(inProgress.getUUID().toString());
                if (!runningBuild.getString("path").isEmpty()) {
                    status.putString("template", runningBuild.getString("path"));
                    status.putLong("templateTime", runningBuild.getLong("pathTime"));
                }
                setState(status, STATE_BUILDING, "building", Integer.toString(Math.round(inProgress.getProgress() * 100)));
                // the player can cancel it in the build list
                status.putString("area", inProgress.getUUID().toString());
                continue;
            }

            if (!scores.containsKey(step)) {
                // not needed (any more): a reserved plot is free again
                VillageLayout.release(md, step.getKey());
                boolean exists = step == ProductionStep.TOWN_HALL ? md.contains("townHall")
                        : step.getArea() != null && !inv.areas(step.getArea()).isEmpty();
                // built, but done only once its worker is there
                String hire = exists ? missingWorker(ctx, inv, step) : null;
                if (hire != null) setState(status, STATE_WAITING, "waiting_worker", hire);
                else if (exists) setState(status, STATE_DONE, "done", "");
                else setState(status, STATE_WAITING, "not_needed", "");
                continue;
            }
            if (step == ProductionStep.FARM || step == ProductionStep.LUMBER) {
                // fields and forest areas need no building and no builder: marked directly
                if (inv.storages.isEmpty()) {
                    setState(status, STATE_BLOCKED, "no_storage", "");
                    continue;
                }
                if (!planned && !hasSource(ctx, inv, step.getWorker(), areasPerWorker(step))) {
                    setState(status, STATE_BLOCKED, "no_worker", "");
                    continue;
                }
                String placeProblem = GovernorFields.place(ctx, md, inv, step, anchorFor(step, ctx, md, inv));
                if (GovernorWalk.WALKING.equals(placeProblem)) setState(status, STATE_WAITING, placeProblem, "");
                else if (placeProblem != null) setState(status, STATE_BLOCKED, placeProblem, "");
                else setState(status, STATE_DONE, "placed", "");
                continue;
            }
            if (startReason != null) {
                setState(status, STATE_BLOCKED, startReason, "");
                continue;
            }
            ResourceLocation worker = step.getWorker();
            // a farmer or animal farmer of the Governor with room for one more area counts as source
            if (worker != null && !planned && !hasSource(ctx, inv, worker, areasPerWorker(step))) {
                setState(status, STATE_BLOCKED, "no_worker", "");
                continue;
            }
            TemplateInfo template = chooseTemplate(level, ctx, md, inv, step);
            if (template == null) {
                // no template chosen on purpose: not built, nothing to do about it
                if (templateOff(md, step.getSlot())) setState(status, STATE_WAITING, "template_none", "");
                else setState(status, STATE_BLOCKED, "no_template", "");
                continue;
            }
            if (VillageLayout.isShaping(md, builds, step.getKey())) {
                setState(status, STATE_BUILDING, "shaping", "");
                continue;
            }
            if (freeBuilders <= 0) {
                setState(status, STATE_WAITING, "builder_busy", "");
                continue;
            }
            TemplateCost templateCost = templateCost(level, template);
            if (templateCost == null) {
                setState(status, STATE_BLOCKED, "no_template", "");
                continue;
            }

            Map<Item, Integer> missing = new LinkedHashMap<>();
            String[] cost = costProblem(ctx, templateCost, inv, missing);
            if (cost != null) {
                // materials are made or bought only for the builds the free builders start next
                if (!missing.isEmpty() && materialBuilds++ < Math.max(1, freeBuilders)) buildNeeds.putString(step.getKey(), encode(missing));
                setState(status, STATE_BLOCKED, cost[0], cost[1]);
                continue;
            }

            SiteFinder.Site site;
            int plotId = -1;
            if (step == ProductionStep.FISHER && !VillageLayout.hasPlayerPlot(md, step.getKey())) {
                // the fisher goes to the water, not to a plot of the village (unless the player planned where)
                if (SiteFinder.isPaused(level, md, step.getKey())) {
                    setState(status, STATE_BLOCKED, "no_site", "");
                    continue;
                }
                site = SiteFinder.find(inv, anchorFor(step, ctx, md, inv), template.width(), template.depth(), template.height(),
                        SiteFinder.Requirement.WATER_NEAR, SiteFinder.MAX_HEIGHT_DIFFERENCE, occupancy);
                SiteFinder.searched(level, md, step.getKey(), site != null);
                if (site == null) {
                    setState(status, STATE_BLOCKED, "no_site", "");
                    continue;
                }
            } else {
                // a plot beside the road: the road first, then shaping the land if needed, then the building
                Map<Item, Integer> shapeNeeds = new LinkedHashMap<>();
                VillageLayout.Prepared prepared = VillageLayout.prepare(ctx, md, inv, occupancy, builds, center, step.getKey(),
                        template.width(), template.depth(), shapeNeeds);
                if (!shapeNeeds.isEmpty()) buildNeeds.putString(step.getKey(), encode(shapeNeeds));
                if (prepared.shaping() != null) {
                    freeBuilders--;
                    setState(status, STATE_BUILDING, "shaping", "");
                    continue;
                }
                if (prepared.site() == null) {
                    setState(status, prepared.state(), prepared.reason(), prepared.arg());
                    continue;
                }
                site = prepared.site();
                plotId = prepared.plotId();
            }
            CompoundTag nbt = loadTemplate(template);
            if (nbt == null) {
                setState(status, STATE_BLOCKED, "no_template", "");
                continue;
            }
            // the Governor marks out the site himself
            if (!GovernorWalk.ready(ctx, site.origin())) {
                setState(status, STATE_WAITING, GovernorWalk.WALKING, "");
                continue;
            }

            BuildArea area = createArea(level, ctx, inv, template.width(), template.height(), template.depth(), nbt,
                    !step.isHouse(), true);
            startBuilding(level, area, site.origin(), site.facing());
            String[] unpaid = payStarted(ctx, area);
            if (unpaid != null) {
                setState(status, STATE_BLOCKED, unpaid[0], unpaid[1]);
                continue;
            }
            templateUsed(md, step.getBuilding());
            md.putString("lastStarted", step.getKey());
            CompoundTag build = new CompoundTag();
            build.putString("type", step.getKey());
            build.putLong("day", ctx.getDay());
            build.putString("template", template.name());
            build.putString("path", template.path());
            build.putLong("pathTime", template.lastModified());
            if (plotId >= 0) {
                build.putInt("plot", plotId);
                VillageLayout.onBuildStarted(md, plotId, area.getUUID());
            }
            builds.put(area.getUUID().toString(), build);
            freeBuilders--;
            setState(status, STATE_BUILDING, "building", "0");
            status.putString("area", area.getUUID().toString());
            addEvent(md, Component.translatable("chat.workers.governor.started",
                    Component.translatable("gui.workers.governor.step." + step.getKey()), site.origin().getX(), site.origin().getY(), site.origin().getZ()));
        }

        // a workplace for villagers who buy what the claim makes or sell what it needs
        Map<Item, Integer> jobNeeds = new LinkedHashMap<>();
        List<CompoundTag> jobs = VillagerJobPlanner.next(ctx, md, inv, occupancy, builds, center, startReason, freeBuilders > 0, jobNeeds);
        for (CompoundTag job : jobs) if (job.getBoolean("started")) freeBuilders--;
        if (!jobNeeds.isEmpty()) buildNeeds.putString(VillagerJobPlanner.TYPE, encode(jobNeeds));
        result.addAll(jobs);

        // a new village when the villages of the claim have all their nobles and still no noble offers a needed worker
        Map<Item, Integer> settleNeeds = new LinkedHashMap<>();
        CompoundTag settlement = VillageFounder.next(ctx, md, inv, occupancy, builds, startReason, freeBuilders > 0, settleNeeds);
        if (settlement.getBoolean("started")) freeBuilders--;
        if (!settleNeeds.isEmpty()) buildNeeds.putString(VillageFounder.TYPE, encode(settleNeeds));
        result.add(settlement);
        result.add(farms);
        if (demolish != null) result.add(demolish);

        // the places no building took: more road segments and wall pieces
        room -= buildersBefore - freeBuilders;
        startInfra(ctx, md, inv, builds, startReason, infra, room);
        if (!infra.roadNeeds.isEmpty()) buildNeeds.putString("road_net", encode(infra.roadNeeds));
        if (!infra.wallNeeds.isEmpty()) buildNeeds.putString("wall", encode(infra.wallNeeds));
        result.add(infra.road);
        result.add(infra.wall);

        // forget builds whose area is gone (finished, removed by a player)
        Set<String> alive = new HashSet<>();
        for (BuildArea area : running) alive.add(area.getUUID().toString());
        for (String key : new HashSet<>(builds.getAllKeys())) {
            // builds started today are not in the list of running areas yet
            CompoundTag build = builds.getCompound(key);
            if (!alive.contains(key) && build.getLong("day") < ctx.getDay()) {
                String type = build.getString("type");
                if (type.equals("wall")) WallPlanner.onCancelled(md, build.getString("piece"));
                else if (type.equals("road")) RoadPlanner.onBuildEnded(md, build, false);
                else if (type.equals("terraform")) VillageLayout.onShapeEnded(md, build.getInt("plot"));
                else if (build.contains("plot")) VillageLayout.onBuildCancelled(md, build.getInt("plot"));
                builds.remove(key);
            }
        }
        md.put("builds", builds);
        return result;
    }

    // ------------------------------------------------------------------ score and priority

    public static final int PRIORITY_AUTO = 0;
    public static final int PRIORITY_LOW = 1;
    public static final int PRIORITY_MEDIUM = 2;
    public static final int PRIORITY_HIGH = 3;
    private static final int[] PRIORITY_POINTS = {0, -40, 20, 60};

    /** The player's priority of a building type, {@link #PRIORITY_AUTO} if he set none. */
    public static int getPriority(CompoundTag md, String stepKey) {
        int priority = md.getCompound("priority").getInt(stepKey);
        return priority < PRIORITY_AUTO || priority > PRIORITY_HIGH ? PRIORITY_AUTO : priority;
    }

    /**
     * How much the claim needs a building now: the needs it covers minus what it costs, plus the player's priority.
     * @return "score" and "parts" (key=points;... for the tooltip)
     */
    private static CompoundTag score(ProductionStep step, GovernorContext ctx, CompoundTag md, ClaimInventory inv,
                                     Map<ProductionStep, Integer> special, boolean foodLow, int inhabitants) {
        Map<String, Integer> parts = new LinkedHashMap<>();
        if (supplySteps(md).contains(step)) parts.put("supply", 50);
        boolean food = step == ProductionStep.FARM || step == ProductionStep.FISHER || step == ProductionStep.ANIMAL_PEN || step == ProductionStep.KITCHEN;
        if (foodLow && food) {
            int minimum = Math.max(1, GovernorMarket.foodMinimum(inv, inhabitants));
            double lack = 1.0 - Math.min(1.0, GovernorMarket.foodStock(inv) / (double) minimum);
            parts.put("food", (int) Math.round(40 * lack));
        }
        if (md.getBoolean("growth") && (step.isHouse() || step == ProductionStep.KITCHEN)) parts.put("growth", 30);
        // without a treasury the Governor can not pay anything: the town hall brings one
        if (step == ProductionStep.TOWN_HALL && ctx.getTreasuryPos() == null) parts.put("treasury", 25);
        if (step == ProductionStep.WORKER_HOUSE) {
            int homeless = inv.workers.size() - inv.areas(HomeArea.class).size();
            if (homeless > 0) parts.put("homes", 8 * homeless);
        }
        Integer specialWeight = special.get(step);
        if (specialWeight != null) parts.put("special", specialWeight);
        if (step == ProductionStep.MARKET) parts.put("market", 15);
        // planned by the player: he wants it now
        if (VillageLayout.hasPlayerPlot(md, step.getKey())) parts.put("planned", 40);
        parts.put("base", 5);

        TemplateInfo template = step.getBuilding() == null ? null : chooseTemplate(ctx.getLevel(), ctx, md, inv, step);
        TemplateCost cost = template == null ? null : templateCost(ctx.getLevel(), template);
        if (cost != null && !currencyMode()) {
            int total = 0;
            int lacking = 0;
            for (ItemStack stack : cost.materials()) total += stack.getCount();
            for (int count : missingMaterials(cost.materials(), inv).values()) lacking += count;
            if (total > 0 && lacking > 0) parts.put("materials", -(int) Math.round(20.0 * lacking / total));
        }
        if (cost != null && currencyMode() && cost.price() > ctx.getRemainingBudget()) {
            int budget = Math.max(1, ctx.getRemainingBudget() + getSavings(md));
            parts.put("price", -Math.min(30, (int) Math.round(10.0 * cost.price() / budget)));
        }
        if (step.getWorker() != null) parts.put("wage", -5);
        if (step.getKey().equals(md.getString("lastStarted"))) parts.put("last", 10);
        int priority = PRIORITY_POINTS[getPriority(md, step.getKey())];
        if (priority != 0) parts.put("priority", priority);

        int score = 0;
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, Integer> part : parts.entrySet()) {
            score += part.getValue();
            if (text.length() > 0) text.append(';');
            text.append(part.getKey()).append('=').append(part.getValue());
        }
        CompoundTag tag = new CompoundTag();
        tag.putInt("score", score);
        tag.putString("parts", text.toString());
        return tag;
    }

    /**
     * Puts the player's priority as it is now into a step of the last build list, with its points in the score.
     * So a click on the priority shows at once; the order of the list follows with the next planning.
     */
    public static void applyPriority(CompoundTag md, CompoundTag step) {
        String key = step.getString("type");
        if (ProductionStep.fromKey(key) == null) return;
        int priority = getPriority(md, key);
        step.putInt("priority", priority);
        if (!step.contains("score")) return;
        int score = 0;
        StringBuilder text = new StringBuilder();
        for (String part : step.getString("parts").split(";")) {
            int split = part.indexOf('=');
            if (split < 0 || part.startsWith("priority=")) continue;
            try {
                score += Integer.parseInt(part.substring(split + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (text.length() > 0) text.append(';');
            text.append(part);
        }
        int points = PRIORITY_POINTS[priority];
        if (points != 0) {
            score += points;
            if (text.length() > 0) text.append(';');
            text.append("priority=").append(points);
        }
        step.putInt("score", score);
        step.putString("parts", text.toString());
    }

    /** Buildings the supply waits for (a mine for stone, a workshop for tools), from the last supply plan. */
    private static Set<ProductionStep> supplySteps(CompoundTag md) {
        Set<ProductionStep> steps = EnumSet.noneOf(ProductionStep.class);
        ListTag list = md.getList("supplySteps", Tag.TAG_STRING);
        for (int i = 0; i < list.size(); i++) {
            ProductionStep step = ProductionStep.fromKey(list.getString(i));
            if (step != null) steps.add(step);
        }
        return steps;
    }

    /**
     * The template the building of the step would be built from, for the picture in the build list of the screen:
     * "template" (path in the scan folder) and "templateTime" (file time, a changed file gets a new picture).
     * Fields and forests have no building.
     */
    private static void putTemplate(CompoundTag status, ServerLevel level, GovernorContext ctx, CompoundTag md, ClaimInventory inv, ProductionStep step) {
        if (step == ProductionStep.FARM || step == ProductionStep.LUMBER) return;
        TemplateInfo template = chooseTemplate(level, ctx, md, inv, step);
        if (template == null) return;
        status.putString("template", template.path());
        status.putLong("templateTime", template.lastModified());
    }

    /**
     * The player chose another template: the pictures of the build list follow right away, not only at the next
     * planning. A building that is being built keeps the template it is built from.
     */
    public static void refreshTemplates(GovernorContext ctx, CompoundTag md) {
        UUID owner = ctx.getOwner();
        if (owner == null || !md.contains("steps")) return;
        ServerLevel level = ctx.getLevel();
        ClaimInventory inv = ClaimInventory.collect(level, ctx.getClaim(), owner);
        ListTag steps = md.getList("steps", Tag.TAG_COMPOUND);
        for (int i = 0; i < steps.size(); i++) {
            CompoundTag status = steps.getCompound(i);
            if (status.getInt("state") == STATE_BUILDING && status.getString("reason").equals("building")) continue;
            ProductionStep step = ProductionStep.fromKey(status.getString("type"));
            boolean job = status.contains("job");
            if (step == null && !job) continue;
            status.remove("template");
            status.remove("templateTime");
            if (job) {
                TemplateInfo template = VillagerJobPlanner.templateFor(ctx, md, inv, status.getString("job"));
                if (template != null) {
                    status.putString("template", template.path());
                    status.putLong("templateTime", template.lastModified());
                }
            } else {
                putTemplate(status, level, ctx, md, inv, step);
            }
        }
        md.put("steps", steps);
    }

    private static void setState(CompoundTag status, int state, String reason, String arg) {
        status.putInt("state", state);
        status.putString("reason", reason);
        status.putString("arg", arg);
    }

    @Nullable
    private static BuildArea runningFor(List<BuildArea> running, CompoundTag builds, ProductionStep step) {
        for (BuildArea area : running) {
            if (builds.getCompound(area.getUUID().toString()).getString("type").equals(step.getKey())) return area;
        }
        return null;
    }

    /** Why the land does not allow the building, null if it does. */
    @Nullable
    static String impossibleReason(ProductionStep step, CompoundTag md, int[] terrain, ClaimInventory inv) {
        return switch (step) {
            case FARM -> GovernorTerrain.canFarm(terrain) ? null : "no_ground";
            case LUMBER -> GovernorTerrain.canLumber(terrain) ? null : "no_forest";
            case FISHER -> GovernorTerrain.canFish(terrain) ? null : "no_water";
            case ANIMAL_PEN -> GovernorTerrain.canKeepAnimals(md) ? null : "no_animals";
            default -> null;
        };
    }

    /** True if the claim still lacks this building. */
    private static boolean isNeeded(ProductionStep step, GovernorContext ctx, CompoundTag md, ClaimInventory inv, Map<ProductionStep, Integer> special, boolean foodLow) {
        boolean isSpecial = special.containsKey(step);
        int wanted = isSpecial ? 2 : 1;
        return switch (step) {
            case WORKER_HOUSE -> inv.areas(HomeArea.class).size() < inv.workers.size();
            // once per claim: its chest becomes the treasury (see GovernorBuildEvents)
            case TOWN_HALL -> !md.contains("townHall");
            // free beds are counted with the work areas (see update), not every minute
            case HOUSE_SMALL, HOUSE_MEDIUM, HOUSE_LARGE -> step == wantedHouse(ctx, md, inv);
            // a market only when there is something to sell
            case MARKET -> inv.areas(MarketArea.class).isEmpty() && (hasSurplus(inv, ctx.getInhabitants()) || supplySteps(md).contains(ProductionStep.MARKET));
            case FARM -> inv.areas(CropArea.class).size() < GovernorFields.fieldTarget(inv, ctx.getInhabitants(), isSpecial, foodLow);
            // the kitchen when food runs short or the village has to grow (the villagers need food to breed)
            case KITCHEN -> (foodLow || md.getBoolean("growth")) && inv.areas(step.getArea()).isEmpty();
            // a mine only when stone or ores are needed, or it is the speciality
            case MINE -> inv.areas(step.getArea()).size() < wanted && (isSpecial || supplySteps(md).contains(ProductionStep.MINE));
            default -> step.getArea() != null && inv.areas(step.getArea()).size() < wanted;
        };
    }

    private static boolean hasSurplus(ClaimInventory inv, int inhabitants) {
        for (Map.Entry<Item, Integer> entry : inv.stock.entrySet()) {
            int min = GovernorMarket.minimumStock(entry.getKey(), inv.workers.size(), inhabitants);
            if (entry.getValue() > Math.max(16, min * 2)) return true;
        }
        return false;
    }

    /** Beds of the villages in the claim that nobody sleeps in. */
    public static int freeVillagerBeds(GovernorContext ctx, ClaimInventory inv) {
        PoiManager poi = ctx.getLevel().getPoiManager();
        int free = 0;
        for (BlockPos bell : GovernorManager.findBells(ctx.getLevel(), ctx.getClaim())) {
            free += (int) poi.getCountInRange(holder -> holder.is(PoiTypes.HOME), bell, VILLAGE_RADIUS, PoiManager.Occupancy.HAS_SPACE);
        }
        return free;
    }

    private static BlockPos anchorFor(ProductionStep step, GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        ChunkPos chunk = switch (step) {
            case FARM -> GovernorTerrain.best(md, GovernorTerrain.GROUND);
            case LUMBER -> GovernorTerrain.best(md, GovernorTerrain.LEAVES);
            case FISHER -> GovernorTerrain.best(md, GovernorTerrain.DEEP_WATER);
            default -> null;
        };
        if (step.isHouse()) {
            List<BlockPos> bells = GovernorManager.findBells(ctx.getLevel(), ctx.getClaim());
            if (!bells.isEmpty()) return bells.get(0);
        }
        if (chunk == null) return inv.anchor();
        int x = chunk.getMiddleBlockX();
        int z = chunk.getMiddleBlockZ();
        return new BlockPos(x, ctx.getLevel().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
    }

    // ------------------------------------------------------------------ templates

    /**
     * The template the player chose for the claim, else a default of the claim's biome style.
     * Several defaults are used in turn, so the village does not look like copies: the next one only after a
     * build was started ({@link #templateUsed}), so a waiting build keeps its template and its materials.
     */
    @Nullable
    public static TemplateInfo chooseTemplate(ServerLevel level, GovernorContext ctx, CompoundTag md, ClaimInventory inv, BuildingType type) {
        return chooseTemplate(level, ctx, md, inv, type, true);
    }

    /** A build of this type was started: the next build of the type takes the next default template. */
    public static void templateUsed(CompoundTag md, BuildingType type) {
        CompoundTag use = md.getCompound("templateUse");
        use.putInt(type.getKey(), use.getInt(type.getKey()) + 1);
        md.put("templateUse", use);
    }

    /** Chosen as template of a slot: none, what needs it is not built (the X in the Governor screen). */
    public static final String TEMPLATE_NONE = "-";

    /** The player chose no template for the slot (a building type or a workplace, see {@link TemplateSlot}). */
    public static boolean templateOff(CompoundTag md, String slot) {
        CompoundTag templates = md.getCompound("templates");
        // villager houses: off when every size is off
        if (slot.equals(BuildingType.VILLAGER_HOUSE.getKey())) {
            for (String size : TemplateSlot.HOUSE_SIZES) {
                if (!TEMPLATE_NONE.equals(templates.getString(TemplateSlot.ofSize(BuildingType.VILLAGER_HOUSE, size)))) return false;
            }
            return true;
        }
        return TEMPLATE_NONE.equals(templates.getString(slot));
    }

    /** Why there is no template: none chosen on purpose, or none found. */
    public static String noTemplateReason(CompoundTag md, String slot) {
        return templateOff(md, slot) ? "template_none" : "no_template";
    }

    @Nullable
    public static TemplateInfo chooseTemplate(ServerLevel level, GovernorContext ctx, CompoundTag md, ClaimInventory inv, BuildingType type, boolean rotate) {
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return null;
        if (type == BuildingType.VILLAGER_HOUSE) return chooseHouse(level, ctx, md, inv, index, rotate);
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        String chosen = md.getCompound("templates").getString(type.getKey());
        if (TEMPLATE_NONE.equals(chosen)) return null;
        if (!chosen.isEmpty()) {
            TemplateInfo info = index.get(chosen);
            if (info != null && info.isValid() && info.type() == type && info.fits(faction, ctx.getClaimId())) return info;
        }
        List<TemplateInfo> defaults = index.getDefaults(type, styleOf(level, inv), faction);
        if (defaults.isEmpty()) return null;
        // several without a home: a house where they all fit, the smallest of those (or the biggest there is)
        int wanted = homesWanted(ctx, md, inv, type);
        if (wanted > 1) defaults = bySize(defaults, wanted);
        if (!rotate) return defaults.get(0);
        int used = md.getCompound("templateUse").getInt(type.getKey());
        return defaults.get(Math.floorMod(used, defaults.size()));
    }

    /**
     * A villager house of the size the villages need: small (1 bed) for one villager without a free bed, medium
     * (2 beds) for two or three, large (4 beds) for four and more. Each size has its own template (chosen, or the
     * defaults of the biome of that size). A size switched off or without a template: the next bigger, then the
     * smaller ones.
     */
    @Nullable
    private static TemplateInfo chooseHouse(ServerLevel level, GovernorContext ctx, CompoundTag md, ClaimInventory inv, TemplateIndex index, boolean rotate) {
        for (ProductionStep step : houseOrder(ctx, md, inv)) {
            TemplateInfo info = chooseSlot(level, ctx, md, inv, index, step.getSlot(), step.getBuilding(), rotate);
            if (info != null) return info;
        }
        return null;
    }

    /** The template of the step: a house of its size, the others by their building type. */
    @Nullable
    public static TemplateInfo chooseTemplate(ServerLevel level, GovernorContext ctx, CompoundTag md, ClaimInventory inv, ProductionStep step) {
        return chooseTemplate(level, ctx, md, inv, step, true);
    }

    @Nullable
    public static TemplateInfo chooseTemplate(ServerLevel level, GovernorContext ctx, CompoundTag md, ClaimInventory inv, ProductionStep step, boolean rotate) {
        if (step.getSize() == null) return chooseTemplate(level, ctx, md, inv, step.getBuilding(), rotate);
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return null;
        return chooseSlot(level, ctx, md, inv, index, step.getSlot(), step.getBuilding(), rotate);
    }

    /** The template of a slot: the chosen one, else the defaults of the biome that fit it in turn; null when off. */
    @Nullable
    private static TemplateInfo chooseSlot(ServerLevel level, GovernorContext ctx, CompoundTag md, ClaimInventory inv, TemplateIndex index,
                                           String slot, BuildingType type, boolean rotate) {
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        String chosen = md.getCompound("templates").getString(slot);
        if (TEMPLATE_NONE.equals(chosen)) return null;
        if (!chosen.isEmpty()) {
            TemplateInfo info = index.get(chosen);
            if (TemplateSlot.fits(info, slot) && info.fits(faction, ctx.getClaimId())) return info;
        }
        List<TemplateInfo> fitting = new ArrayList<>();
        for (TemplateInfo info : index.getDefaults(type, styleOf(level, inv), faction)) if (TemplateSlot.fits(info, slot)) fitting.add(info);
        if (fitting.isEmpty()) return null;
        if (!rotate) return fitting.get(0);
        int used = md.getCompound("templateUse").getInt(type.getKey());
        return fitting.get(Math.floorMod(used, fitting.size()));
    }

    /**
     * The house sizes in the order the villages need them: small (1 bed) for one villager without a free bed,
     * medium (2 beds) for two or three, large (4 beds) for four and more; then the next bigger, then the smaller.
     */
    private static List<ProductionStep> houseOrder(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        int wanted = homesWanted(ctx, md, inv, BuildingType.VILLAGER_HOUSE);
        if (wanted >= TemplateSlot.HOUSE_BEDS[2]) return List.of(ProductionStep.HOUSE_LARGE, ProductionStep.HOUSE_MEDIUM, ProductionStep.HOUSE_SMALL);
        if (wanted >= TemplateSlot.HOUSE_BEDS[1]) return List.of(ProductionStep.HOUSE_MEDIUM, ProductionStep.HOUSE_LARGE, ProductionStep.HOUSE_SMALL);
        return List.of(ProductionStep.HOUSE_SMALL, ProductionStep.HOUSE_MEDIUM, ProductionStep.HOUSE_LARGE);
    }

    /**
     * The house the villages need now (free beds are counted with the work areas, see update): the size for the
     * villagers without a free bed, or the next one with a template. Null if no house is needed.
     */
    @Nullable
    private static ProductionStep wantedHouse(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        if (ctx.getVillages().isEmpty()) return null;
        if (md.getInt("freeBeds") >= (md.getBoolean("growth") ? GROWTH_FREE_BEDS : FREE_VILLAGER_BEDS)) return null;
        List<ProductionStep> order = houseOrder(ctx, md, inv);
        for (ProductionStep step : order) {
            if (chooseTemplate(ctx.getLevel(), ctx, md, inv, step, false) != null) return step;
        }
        return order.get(0);
    }

    /**
     * How many need a home of this house type: workers without a home area, missing free beds of the villages.
     * 0 for the other types.
     */
    private static int homesWanted(GovernorContext ctx, CompoundTag md, ClaimInventory inv, BuildingType type) {
        if (type == BuildingType.WORKER_HOUSE) return inv.workers.size() - inv.areas(HomeArea.class).size();
        if (type == BuildingType.VILLAGER_HOUSE && !ctx.getVillages().isEmpty()) {
            int target = md.getBoolean("growth") ? GROWTH_FREE_BEDS : FREE_VILLAGER_BEDS;
            return target - md.getInt("freeBeds");
        }
        return 0;
    }

    /**
     * The templates of the size that fits: the smallest with room for {@code wanted}, else the biggest. All of that
     * size, so the defaults still take turns.
     */
    private static List<TemplateInfo> bySize(List<TemplateInfo> templates, int wanted) {
        int fitting = Integer.MAX_VALUE;
        int biggest = 0;
        for (TemplateInfo info : templates) {
            int capacity = info.capacity();
            biggest = Math.max(biggest, capacity);
            if (capacity >= wanted) fitting = Math.min(fitting, capacity);
        }
        int size = fitting == Integer.MAX_VALUE ? biggest : fitting;
        List<TemplateInfo> result = new ArrayList<>();
        for (TemplateInfo info : templates) if (info.capacity() == size) result.add(info);
        return result.isEmpty() ? templates : result;
    }

    public static BiomeStyle styleOf(ServerLevel level, ClaimInventory inv) {
        BlockPos anchor = inv.anchor();
        return BiomeStyle.of(level.getBiome(anchor));
    }

    /** Materials and price of a template, read once per file version (the planning checks them every minute). */
    record TemplateCost(long modified, List<ItemStack> materials, int price) {
    }

    private record CachedTemplate(long modified, CompoundTag nbt) {
    }

    private static final Map<String, CachedTemplate> TEMPLATES = new HashMap<>();
    private static final Map<String, TemplateCost> TEMPLATE_COSTS = new HashMap<>();

    /** The NBT of a template, from the file only when it changed. A copy, the build area may change it. */
    @Nullable
    static CompoundTag loadTemplate(TemplateInfo template) {
        CachedTemplate known = TEMPLATES.get(template.path());
        if (known == null || known.modified() != template.lastModified()) {
            TemplateIndex index = TemplateIndex.get();
            CompoundTag nbt = index == null ? null : index.load(template);
            if (nbt == null) {
                TEMPLATES.remove(template.path());
                return null;
            }
            known = new CachedTemplate(template.lastModified(), nbt);
            TEMPLATES.put(template.path(), known);
        }
        return known.nbt().copy();
    }

    @Nullable
    static TemplateCost templateCost(ServerLevel level, TemplateInfo template) {
        TemplateCost known = TEMPLATE_COSTS.get(template.path());
        if (known != null && known.modified() == template.lastModified()) return known;
        CompoundTag nbt = loadTemplate(template);
        if (nbt == null) {
            TEMPLATE_COSTS.remove(template.path());
            return null;
        }
        List<ItemStack> materials = BuildArea.requiredMaterials(nbt, level);
        TemplateCost cost = new TemplateCost(template.lastModified(), materials, price(materials));
        TEMPLATE_COSTS.put(template.path(), cost);
        return cost;
    }

    private static int price(List<ItemStack> materials) {
        Map<Item, Integer> map = new HashMap<>();
        for (ItemStack stack : materials) map.merge(stack.getItem(), stack.getCount(), Integer::sum);
        return BuildingPrice.calculate(map);
    }

    // ------------------------------------------------------------------ build areas

    static BuildArea createArea(ServerLevel level, GovernorContext ctx, ClaimInventory inv, int width, int height, int depth, CompoundTag nbt,
                                boolean spawnWorkAreas, boolean foundation) {
        BuildArea area = new BuildArea(ModEntityTypes.BUILDAREA.get(), level);
        area.setWidthSize(width);
        area.setHeightSize(height);
        area.setDepthSize(depth);
        area.setTeamStringID(ctx.getFactionId());
        area.setDone(false);
        area.setPlayerName(ctx.getOwnerName());
        area.setPlayerUUID(inv.owner);
        area.setCustomName(Component.literal(""));
        area.setStructureNBT(nbt);
        area.setFoundation(foundation);
        area.spawnWorkAreas = spawnWorkAreas;
        area.governorClaim = ctx.getClaimId();
        return area;
    }

    /**
     * A building from a template on a site of {@link SiteFinder} or {@link VillageLayout}: their origin is the ground
     * block. Like a build area the player places on the ground: the templates are scanned with their floor, so the
     * lowest layer of the template takes the place of the ground block.
     */
    static void startBuilding(ServerLevel level, BuildArea area, BlockPos ground, net.minecraft.core.Direction facing) {
        startBuild(level, area, ground, facing);
    }

    /** The lowest layer of the structure (y = 0) is placed at {@code origin}, the build area stands one above. */
    static void startBuild(ServerLevel level, BuildArea area, BlockPos origin, net.minecraft.core.Direction facing) {
        area.setFacing(facing);
        area.moveTo(origin.above(), 0, 0);
        area.createArea();
        level.addFreshEntity(area);
        area.setStartBuild(false);
    }

    // ------------------------------------------------------------------ paying

    /** BuildPaymentMode CURRENCY: builds are paid in currency, the builder needs no materials. */
    static boolean currencyMode() {
        return WorkersServerConfig.BuildPaymentModeConfig.get() == BuildPaymentMode.CURRENCY;
    }

    /**
     * Why a build can not start yet, null if it can. MATERIALS: the storages hold all materials, the missing ones
     * are put into {@code missing}. CURRENCY: the treasury holds the price, within the day's budget and the savings.
     * @return {reason, arg} or null
     */
    @Nullable
    static String[] costProblem(GovernorContext ctx, TemplateCost cost, ClaimInventory inv, Map<Item, Integer> missing) {
        return costProblem(ctx, cost.materials(), cost.price(), inv, missing);
    }

    /** The same for a list of materials (the shaping of a plot). */
    @Nullable
    static String[] costProblem(GovernorContext ctx, List<ItemStack> materials, ClaimInventory inv, Map<Item, Integer> missing) {
        return costProblem(ctx, materials, currencyMode() ? price(materials) : 0, inv, missing);
    }

    /** The same for a structure that is put together (wall pieces, road segments). */
    @Nullable
    static String[] costProblem(GovernorContext ctx, ServerLevel level, CompoundTag nbt, ClaimInventory inv, Map<Item, Integer> missing) {
        List<ItemStack> materials = BuildArea.requiredMaterials(nbt, level);
        return costProblem(ctx, materials, currencyMode() ? price(materials) : 0, inv, missing);
    }

    @Nullable
    private static String[] costProblem(GovernorContext ctx, List<ItemStack> materials, int price, ClaimInventory inv, Map<Item, Integer> missing) {
        if (!currencyMode()) {
            missing.putAll(missingMaterials(materials, inv));
            return missing.isEmpty() ? null : new String[]{"materials", encode(missing)};
        }
        return priceProblem(ctx, price);
    }

    @Nullable
    private static String[] priceProblem(GovernorContext ctx, int price) {
        if (price < 0) return new String[]{"blocked_material", ""};
        if (price > ctx.getTreasuryCoins()) return new String[]{"no_coins", Integer.toString(price)};
        int savings = getSavings(ctx.getModuleData());
        if (price > ctx.getRemainingBudget() + savings) {
            // more than a day's budget: saved up at the daily meeting, see saveUp
            if (savings <= 0 && ctx.getRemainingBudget() <= 0) return new String[]{"no_budget", Integer.toString(price)};
            return new String[]{"saving", savings + "/" + price};
        }
        return null;
    }

    // ------------------------------------------------------------------ saving up

    /** Budget the Governor put aside on earlier days for a building that costs more than one day's budget. */
    public static int getSavings(CompoundTag md) {
        return Math.max(0, md.getInt("savings"));
    }

    /**
     * At the daily meeting: a building waits for its price, so half of what is left of today's budget is put aside
     * (the coins stay in the treasury, only the budget is reserved). The rest of the day stays for hiring and upkeep.
     */
    private static void saveUp(GovernorContext ctx, CompoundTag md) {
        if (!currencyMode()) return;
        int price = 0;
        ListTag steps = md.getList("steps", Tag.TAG_COMPOUND);
        for (int i = 0; i < steps.size(); i++) {
            CompoundTag step = steps.getCompound(i);
            if (!step.getString("reason").equals("saving")) continue;
            String arg = step.getString("arg");
            try {
                price = Integer.parseInt(arg.substring(arg.indexOf('/') + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            break;
        }
        int need = price - getSavings(md);
        if (need <= 0) return;
        int reserved = ctx.reserveBudget(Math.min(need, ctx.getRemainingBudget() / 2));
        if (reserved > 0) md.putInt("savings", getSavings(md) + reserved);
    }

    /**
     * CURRENCY: the Governor pays a started build from the treasury, like a player only for the blocks that are still
     * missing in the world; the builder then needs no materials. If he can not pay, the build is removed again.
     * @return null if paid (or MATERIALS mode), else {reason, arg}
     */
    @Nullable
    static String[] payStarted(GovernorContext ctx, BuildArea area) {
        if (!currencyMode()) return null;
        int price = BuildingPrice.calculate(area.getRemainingMaterialMap());
        String[] problem = priceProblem(ctx, price);
        // the savings pay only what today's budget can not, they were taken from the budget of earlier days already
        int saved = Math.min(getSavings(ctx.getModuleData()), Math.max(0, price - ctx.getRemainingBudget()));
        if (problem == null && !ctx.spend(price, saved)) problem = new String[]{"no_coins", Integer.toString(price)};
        if (problem != null) {
            area.cancelBuild();
            area.discard();
            return problem;
        }
        if (saved > 0) ctx.getModuleData().putInt("savings", getSavings(ctx.getModuleData()) - saved);
        area.setPaidWithCurrency(true);
        return null;
    }

    /** Materials of the template that the storages do not hold. */
    static Map<Item, Integer> missingMaterials(List<ItemStack> materials, ClaimInventory inv) {
        Map<Item, Integer> missing = new LinkedHashMap<>();
        for (ItemStack stack : materials) {
            int lack = stack.getCount() - inv.count(stack.getItem());
            if (lack > 0) missing.put(stack.getItem(), lack);
        }
        return missing;
    }

    // ------------------------------------------------------------------ stock for the screen

    private static void writeStock(CompoundTag md, ClaimInventory inv, int inhabitants) {
        List<Map.Entry<Item, Integer>> entries = new ArrayList<>(inv.stock.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        ListTag list = new ListTag();
        for (Map.Entry<Item, Integer> entry : entries) {
            if (list.size() >= 24) break;
            CompoundTag tag = new CompoundTag();
            tag.putString("item", GovernorMarket.id(entry.getKey()));
            tag.putInt("count", entry.getValue());
            tag.putInt("min", GovernorMarket.minimumStock(entry.getKey(), inv.workers.size(), inhabitants));
            list.add(tag);
        }
        md.put("stock", list);
        md.putInt("food", GovernorMarket.foodStock(inv));
        md.putInt("foodMin", GovernorMarket.foodMinimum(inv, inhabitants));
        md.putInt("workers", inv.workers.size());
        md.putInt("builders", inv.workers(BuilderEntity.class).size());
        md.putBoolean("storage", !inv.storages.isEmpty());
    }

    // ------------------------------------------------------------------ report

    /** Notes a line for the next daily report (JSON of the component). */
    public static void addEvent(CompoundTag md, Component line) {
        ListTag events = md.getList("events", Tag.TAG_STRING);
        if (events.size() >= MAX_EVENTS) events.remove(0);
        events.add(StringTag.valueOf(Component.Serializer.toJson(line)));
        md.put("events", events);
    }

    /** The lines of the report and empties the list. The last report stays for the screen. */
    public static List<Component> drainEvents(CompoundTag md) {
        ListTag events = md.getList("events", Tag.TAG_STRING);
        List<Component> lines = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            Component line = parse(events.getString(i));
            if (line != null) lines.add(line);
        }
        md.put("lastReport", events.copy());
        md.remove("events");
        return lines;
    }

    @Nullable
    public static Component parse(String json) {
        try {
            return Component.Serializer.fromJson(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static int countOf(Map<Item, Integer> items) {
        int count = 0;
        for (int value : items.values()) count += value;
        return count;
    }

    /** "2x Stone Axe, 1x Stone Hoe", with item names translated on the client. */
    public static Component names(Map<Item, Integer> items) {
        net.minecraft.network.chat.MutableComponent text = Component.empty();
        int shown = 0;
        for (Map.Entry<Item, Integer> entry : items.entrySet()) {
            if (shown > 0) text.append(", ");
            if (shown++ >= 4) {
                text.append("...");
                break;
            }
            text.append(entry.getValue() + "x ").append(new ItemStack(entry.getKey()).getHoverName());
        }
        return text;
    }

    /** Items as text for the screen: "64 minecraft:oak_planks;12 minecraft:glass". */
    public static String encode(Map<Item, Integer> items) {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<Item, Integer> entry : items.entrySet()) {
            if (text.length() > 0) text.append(';');
            text.append(entry.getValue()).append(' ').append(GovernorMarket.id(entry.getKey()));
        }
        return text.toString();
    }

    public static Map<Item, Integer> decode(String text) {
        Map<Item, Integer> items = new LinkedHashMap<>();
        if (text == null || text.isEmpty()) return items;
        for (String part : text.split(";")) {
            String[] pieces = part.split(" ", 2);
            if (pieces.length != 2) continue;
            ResourceLocation id = ResourceLocation.tryParse(pieces[1]);
            if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) continue;
            try {
                items.put(BuiltInRegistries.ITEM.get(id), Integer.parseInt(pieces[0]));
            } catch (NumberFormatException ignored) {
            }
        }
        return items;
    }

    /** Text of a step reason, materials with their names. */
    public static Component reasonText(String reason, String arg) {
        if (reason.equals("materials")) return Component.translatable("gui.workers.governor.reason.materials", names(decode(arg)));
        if (reason.equals("saving")) return Component.translatableWithFallback("gui.workers.governor.reason.saving", "Saving up: %s", arg);
        if (reason.equals("road_first")) return Component.translatableWithFallback("gui.workers.governor.reason.road_first", "Waits for the road");
        if (reason.equals("shaping")) return Component.translatableWithFallback("gui.workers.governor.reason.shaping", "Shaping the land");
        if (reason.equals("building")) return Component.translatable("gui.workers.governor.reason.building", arg);
        if (reason.equals("waiting_worker")) return Component.translatableWithFallback("gui.workers.governor.reason.waiting_worker",
                "Waits for its worker: %s", Component.translatable("gui.recruits.governor.recruit_status." + arg));
        if (reason.equals(GovernorWalk.WALKING)) return Component.translatableWithFallback("gui.workers.governor.reason.governor_walking",
                "The Governor walks to the site");
        if (reason.equals("wall_removing")) return Component.translatableWithFallback("gui.workers.governor.reason.wall_removing",
                "Taking away the old wall");
        if (reason.equals("wall_clearing")) return Component.translatableWithFallback("gui.workers.governor.reason.wall_clearing",
                "Taking away a village house for the wall");
        if (reason.equals("clearing")) return Component.translatableWithFallback("gui.workers.governor.reason.clearing", "Taking it away: %s", arg);
        if (reason.equals("demolishing")) return Component.translatableWithFallback("gui.workers.governor.reason.demolishing",
                "Taking it away (%s ordered)", arg);
        if (reason.equals("not_loaded")) return Component.translatableWithFallback("gui.workers.governor.reason.not_loaded", "Not loaded");
        if (reason.equals("no_job_template")) return Component.translatable("gui.workers.governor.reason.no_job_template", VillagerJobPlanner.professionName(arg));
        if (reason.equals("job_present")) return Component.translatableWithFallback("gui.workers.governor.reason.job_present", "A villager of the claim has this job");
        if (reason.equals("job_waiting")) return Component.translatableWithFallback("gui.workers.governor.reason.job_waiting", "Built, waits for a villager to take it");
        if (reason.equals("job_later")) return Component.translatableWithFallback("gui.workers.governor.reason.job_later", "Later, one workplace at a time");
        if (reason.equals("plot_small")) return Component.translatableWithFallback("gui.workers.governor.reason.plot_small", "Your plot is too small for the template");
        if (reason.equals("area_blocked")) return Component.translatableWithFallback("gui.workers.governor.reason.area_blocked", "Your planned area does not fit any more");
        if (reason.equals("plot_road")) return Component.translatableWithFallback("gui.workers.governor.reason.plot_road", "No road can be built to your plot");
        if (reason.equals("template_none")) return Component.translatableWithFallback("gui.workers.governor.reason.template_none", "No template chosen, not built");
        if (reason.equals("no_trade")) return Component.translatableWithFallback("gui.workers.governor.reason.no_trade", "Nothing to trade with them yet");
        return Component.translatable("gui.workers.governor.reason." + reason, arg);
    }
}
