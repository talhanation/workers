package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.world.VillagerPriceTable;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateIndex;
import com.talhanation.workers.world.template.TemplateInfo;
import com.talhanation.workers.world.template.TemplateSlot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.item.Item;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Workplaces for villagers: a building with the job site block of a profession. The merchant trades with the
 * villagers around his market, so these buildings are what makes selling and buying possible. Every profession is
 * a row of its own in the build list, with a template of its own (see {@link TemplateSlot}).
 * <p>
 * Which profession comes next: first the ones whose villagers buy the surplus and the speciality of the claim or
 * sell what it misses, then the ones it could trade with at all (they buy something it has in its storages).
 * Built on a plot in the middle of the village (see {@link VillageLayout}), one at a time. There is no minimum of
 * jobless villagers: a workplace waits until a villager takes it.
 */
final class VillagerJobPlanner {

    static final String TYPE = "villager_work";
    /** Days before the same profession is built again, a villager needs time to take the job site. */
    private static final int REBUILD_DAYS = 5;

    /** Order of the rows: what happens now first, what is not needed last. */
    private static final int RANK_BUILDING = 0;
    private static final int RANK_NEXT = 1;
    private static final int RANK_LATER = 2;
    private static final int RANK_WAITING = 3;
    private static final int RANK_PRESENT = 4;
    private static final int RANK_NO_TRADE = 5;

    private VillagerJobPlanner() {
    }

    /** Professions of these mods are no trading villagers (the recruits' workplaces): no workplace for them. */
    private static final Set<String> SKIPPED_NAMESPACES = Set.of("recruits");

    /** All professions with a job site ("minecraft:librarian"), vanilla and of other mods, without the recruits. */
    static List<String> professions() {
        List<String> list = new ArrayList<>();
        for (VillagerProfession profession : BuiltInRegistries.VILLAGER_PROFESSION) {
            if (profession == VillagerProfession.NONE || profession == VillagerProfession.NITWIT) continue;
            ResourceLocation key = BuiltInRegistries.VILLAGER_PROFESSION.getKey(profession);
            if (key != null && !SKIPPED_NAMESPACES.contains(key.getNamespace())) list.add(key.toString());
        }
        return list;
    }

    /**
     * The rows of the build list, one per profession; starts a workplace if one is worth it and a builder is free.
     * "started" is set in the row of the profession whose build was started.
     */
    static List<CompoundTag> next(GovernorContext ctx, CompoundTag md, ClaimInventory inv, VillageLayout.Occupancy occupancy, CompoundTag builds,
                                  BlockPos center, @Nullable String startReason, boolean mayStart, Map<Item, Integer> needs) {
        ServerLevel level = inv.level;
        List<String> professions = professions();
        Map<String, CompoundTag> rows = new LinkedHashMap<>();
        Map<String, Integer> ranks = new HashMap<>();
        Map<String, TemplateInfo> templates = new HashMap<>();
        for (String job : professions) {
            CompoundTag row = new CompoundTag();
            row.putString("type", TYPE);
            row.putString("job", job);
            TemplateInfo template = templateFor(ctx, md, inv, job);
            if (template != null) {
                templates.put(job, template);
                row.putString("template", template.path());
                row.putLong("templateTime", template.lastModified());
            }
            rows.put(job, row);
        }

        // a workplace being built: only one at a time
        String running = null;
        for (BuildArea area : inv.governorBuilds()) {
            CompoundTag build = builds.getCompound(area.getUUID().toString());
            if (!build.getString("type").equals(TYPE)) continue;
            running = build.getString("job");
            CompoundTag row = rows.get(running);
            if (row == null) continue;
            if (!build.getString("path").isEmpty()) {
                row.putString("template", build.getString("path"));
                row.putLong("templateTime", build.getLong("pathTime"));
            }
            state(row, GovernorProduction.STATE_BUILDING, "building", Integer.toString(Math.round(area.getProgress() * 100)));
            // the player can cancel it in the build list
            row.putString("area", area.getUUID().toString());
            ranks.put(running, RANK_BUILDING);
        }

        // the workplaces the player planned a plot for are built in any case: with or without village and trade
        Set<String> planned = new HashSet<>();
        for (String job : professions) {
            if (!ranks.containsKey(job) && VillageLayout.hasPlayerPlot(md, TemplateSlot.of(BuildingType.VILLAGER_WORK, job))) planned.add(job);
        }
        boolean noVillage = ctx.getVillages().isEmpty();
        if (noVillage && planned.isEmpty()) {
            if (running == null) VillageLayout.release(md, TYPE);
            for (String job : professions) {
                if (!ranks.containsKey(job)) state(rows.get(job), GovernorProduction.STATE_WAITING, "no_village", "");
            }
            return sorted(rows, ranks);
        }

        // the professions the villagers of the claim have already
        Set<String> present = new HashSet<>();
        for (Villager villager : level.getEntitiesOfClass(Villager.class, GovernorManager.getClaimBox(level, ctx.getClaim(), 16),
                v -> v.isAlive() && !v.isBaby() && GovernorManager.isInClaim(ctx.getClaim(), v.blockPosition()))) {
            VillagerProfession profession = villager.getVillagerData().getProfession();
            if (profession != VillagerProfession.NONE) present.add(String.valueOf(BuiltInRegistries.VILLAGER_PROFESSION.getKey(profession)));
        }

        Map<String, Integer> score = tradeScore(ctx, md, inv);
        Map<String, Integer> potential = tradePotential(ctx, md, inv);
        CompoundTag built = md.getCompound("jobBuilt");

        // the candidates: the trade they bring first, then what could be traded with them
        List<String> candidates = new ArrayList<>();
        for (String job : professions) {
            if (ranks.containsKey(job)) continue;
            CompoundTag row = rows.get(job);
            if (planned.contains(job)) {
                candidates.add(job);
            } else if (noVillage) {
                state(row, GovernorProduction.STATE_WAITING, "no_village", "");
            } else if (present.contains(job)) {
                state(row, GovernorProduction.STATE_DONE, "job_present", "");
                ranks.put(job, RANK_PRESENT);
            } else if (built.contains(job) && ctx.getDay() - built.getLong(job) < REBUILD_DAYS) {
                state(row, GovernorProduction.STATE_WAITING, "job_waiting", "");
                ranks.put(job, RANK_WAITING);
            } else if (score.getOrDefault(job, 0) + potential.getOrDefault(job, 0) <= 0) {
                state(row, GovernorProduction.STATE_WAITING, "no_trade", "");
                ranks.put(job, RANK_NO_TRADE);
            } else {
                candidates.add(job);
            }
        }
        candidates.sort(Comparator.<String, Boolean>comparing(job -> !planned.contains(job))
                .thenComparing(Comparator.<String>comparingInt(job -> score.getOrDefault(job, 0)).reversed())
                .thenComparing(Comparator.<String>comparingInt(job -> potential.getOrDefault(job, 0)).reversed()));

        if (candidates.isEmpty() && running == null) {
            // no workplace needed: a reserved plot is free again
            VillageLayout.release(md, TYPE);
            return sorted(rows, ranks);
        }

        // the best candidate with a template is built, the others wait for it
        String next = null;
        for (String job : candidates) {
            CompoundTag row = rows.get(job);
            if (GovernorProduction.templateOff(md, TemplateSlot.of(BuildingType.VILLAGER_WORK, job))) {
                // the player wants no workplace of this profession
                state(row, GovernorProduction.STATE_WAITING, "template_none", "");
                ranks.put(job, RANK_NO_TRADE);
            } else if (!templates.containsKey(job)) {
                state(row, GovernorProduction.STATE_BLOCKED, "no_job_template", job);
                ranks.put(job, RANK_LATER);
            } else if (next == null && running == null) {
                next = job;
                ranks.put(job, RANK_NEXT);
            } else {
                state(row, GovernorProduction.STATE_WAITING, "job_later", "");
                ranks.put(job, RANK_LATER);
            }
        }
        if (next != null) start(ctx, md, inv, occupancy, builds, center, startReason, mayStart, needs, rows.get(next), next, templates.get(next), built);
        return sorted(rows, ranks);
    }

    /** Starts the workplace of the profession if it can be paid and placed; the row says why not. */
    private static void start(GovernorContext ctx, CompoundTag md, ClaimInventory inv, VillageLayout.Occupancy occupancy, CompoundTag builds,
                              BlockPos center, @Nullable String startReason, boolean mayStart, Map<Item, Integer> needs,
                              CompoundTag status, String job, TemplateInfo template, CompoundTag built) {
        ServerLevel level = inv.level;
        if (startReason != null) {
            state(status, GovernorProduction.STATE_BLOCKED, startReason, "");
            return;
        }
        // a plot the player planned for this profession, else a plot for any workplace
        String jobKey = TemplateSlot.of(BuildingType.VILLAGER_WORK, job);
        // the fisherman's workplace (the harbour) always at the water, never on a plot of the village
        String plotKey = VillageLayout.hasPlayerPlot(md, jobKey) || VillageLayout.isCoastal(jobKey) ? jobKey : TYPE;
        if (VillageLayout.isShaping(md, builds, plotKey)) {
            state(status, GovernorProduction.STATE_BUILDING, "shaping", "");
            return;
        }
        if (!mayStart) {
            state(status, GovernorProduction.STATE_WAITING, "builder_busy", "");
            return;
        }

        GovernorProduction.TemplateCost templateCost = GovernorProduction.templateCost(level, template);
        if (templateCost == null) {
            state(status, GovernorProduction.STATE_BLOCKED, "no_template", "");
            return;
        }
        Map<Item, Integer> missing = new LinkedHashMap<>();
        String[] cost = GovernorProduction.costProblem(ctx, templateCost, inv, missing);
        if (cost != null) {
            for (Map.Entry<Item, Integer> e : missing.entrySet()) needs.merge(e.getKey(), e.getValue(), Integer::sum);
            state(status, GovernorProduction.STATE_BLOCKED, cost[0], cost[1]);
            return;
        }
        // a plot in the middle of the village: the road first, then shaping the land if needed
        // the workplace of the fisherman (the harbour): as deep into the water as its template was scanned
        VillageLayout.CoastLevels coastLevels = null;
        if (VillageLayout.isCoastal(plotKey)) {
            CompoundTag coastNbt = GovernorProduction.loadTemplate(template);
            if (coastNbt != null) coastLevels = VillageLayout.coastLevels(coastNbt);
        }
        VillageLayout.Prepared prepared = VillageLayout.prepare(ctx, md, inv, occupancy, builds, center, plotKey, template.width(), template.depth(), needs, coastLevels);
        if (prepared.shaping() != null) {
            status.putBoolean("started", true);
            state(status, GovernorProduction.STATE_BUILDING, "shaping", "");
            return;
        }
        if (prepared.site() == null) {
            state(status, prepared.state(), prepared.reason(), prepared.arg());
            return;
        }
        SiteFinder.Site site = prepared.site();
        CompoundTag nbt = GovernorProduction.loadTemplate(template);
        if (nbt == null) {
            state(status, GovernorProduction.STATE_BLOCKED, "no_template", "");
            return;
        }

        BuildArea area = GovernorProduction.createArea(level, ctx, inv, template.width(), template.height(), template.depth(), nbt, false, true);
        GovernorProduction.startBuilding(level, area, site.origin(), site.facing());
        String[] unpaid = GovernorProduction.payStarted(ctx, area);
        if (unpaid != null) {
            state(status, GovernorProduction.STATE_BLOCKED, unpaid[0], unpaid[1]);
            return;
        }

        CompoundTag build = new CompoundTag();
        build.putString("type", TYPE);
        build.putString("job", job);
        build.putLong("day", ctx.getDay());
        build.putString("template", template.name());
        build.putString("path", template.path());
        build.putLong("pathTime", template.lastModified());
        build.putInt("plot", prepared.plotId());
        builds.put(area.getUUID().toString(), build);
        VillageLayout.onBuildStarted(md, prepared.plotId(), area.getUUID());
        built.putLong(job, ctx.getDay());
        md.put("jobBuilt", built);
        GovernorProduction.addEvent(md, Component.translatable("chat.workers.governor.job_started", professionName(job),
                site.origin().getX(), site.origin().getY(), site.origin().getZ()));
        status.putBoolean("started", true);
        state(status, GovernorProduction.STATE_BUILDING, "building", "0");
    }

    /** Buyers for the surplus and the speciality, sellers for what the claim misses: the trade it needs now. */
    private static Map<String, Integer> tradeScore(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        Map<String, Integer> score = new HashMap<>();
        Set<Item> stockSpecials = Specialities.items(md, false);
        Set<Item> exportSpecials = Specialities.items(md, true);
        int workers = inv.workers.size();
        for (Map.Entry<Item, Integer> entry : inv.stock.entrySet()) {
            Item item = entry.getKey();
            int min = GovernorMarket.minimumStock(item, workers, ctx.getInhabitants());
            if (entry.getValue() <= Math.max(16, min * 2)) continue;
            VillagerPriceTable.Entry price = VillagerPriceTable.get(item);
            if (price == null || price.buyMin < 0) continue;
            // a speciality for export counts more; one kept in stock is not sold at all
            if (stockSpecials.contains(item)) continue;
            add(score, professionOf(price.buyTrader), exportSpecials.contains(item) ? 5 : 2);
        }
        ListTag supply = md.getList("supply", Tag.TAG_COMPOUND);
        for (int i = 0; i < supply.size(); i++) {
            CompoundTag line = supply.getCompound(i);
            int src = line.getInt("src");
            if (src != SupplyPlanner.SRC_MERCHANT && src != SupplyPlanner.SRC_PLAYER) continue;
            Item item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(line.getString("item")));
            VillagerPriceTable.Entry price = VillagerPriceTable.get(item);
            if (price == null || price.sellMin < 0) continue;
            add(score, professionOf(price.sellTrader), src == SupplyPlanner.SRC_PLAYER ? 4 : 2);
        }
        return score;
    }

    /**
     * What the claim could trade with a profession at all: one point for each item of its storages the
     * profession buys, more for the speciality. Decides when no profession is needed right now.
     */
    private static Map<String, Integer> tradePotential(GovernorContext ctx, CompoundTag md, ClaimInventory inv) {
        Map<String, Integer> potential = new HashMap<>();
        Set<Item> stockSpecials = Specialities.items(md, false);
        Set<Item> exportSpecials = Specialities.items(md, true);
        for (Map.Entry<Item, VillagerPriceTable.Entry> entry : VillagerPriceTable.getPrices().entrySet()) {
            VillagerPriceTable.Entry price = entry.getValue();
            if (price.buyMin < 0) continue;
            Item item = entry.getKey();
            if (stockSpecials.contains(item)) continue;
            boolean speciality = exportSpecials.contains(item);
            if (inv.stock.getOrDefault(item, 0) <= 0 && !speciality) continue;
            add(potential, professionOf(price.buyTrader), speciality ? 3 : 1);
        }
        return potential;
    }

    private static List<CompoundTag> sorted(Map<String, CompoundTag> rows, Map<String, Integer> ranks) {
        List<String> jobs = new ArrayList<>(rows.keySet());
        // stable: the order of the trade stays inside a rank
        jobs.sort(Comparator.comparingInt(job -> ranks.getOrDefault(job, RANK_NO_TRADE)));
        List<CompoundTag> list = new ArrayList<>();
        for (String job : jobs) list.add(rows.get(job));
        return list;
    }

    private static void add(Map<String, Integer> score, @Nullable String job, int points) {
        if (job != null) score.merge(job, points, Integer::sum);
    }

    /** "entity.minecraft.villager.farmer" -> "minecraft:farmer", null for other traders. */
    @Nullable
    static String professionOf(String traderKey) {
        if (traderKey == null || !traderKey.startsWith("entity.")) return null;
        String rest = traderKey.substring("entity.".length());
        int dot = rest.indexOf('.');
        if (dot < 0) return null;
        String namespace = rest.substring(0, dot);
        String path = rest.substring(dot + 1);
        if (!path.startsWith("villager.")) return null;
        return namespace + ":" + path.substring("villager.".length());
    }

    /** Name of a profession id, e.g. "Librarian". */
    static Component professionName(String job) {
        ResourceLocation id = ResourceLocation.tryParse(job);
        if (id == null) return Component.literal(job);
        return Component.translatable("entity." + id.getNamespace() + ".villager." + id.getPath());
    }

    /** "Workplace: Librarian", the name of a row of the build list. */
    static Component workplaceName(String job) {
        return Component.translatableWithFallback("gui.workers.governor.step.villager_work_of", "Workplace: %s", professionName(job));
    }

    /**
     * The template of the profession's workplace: the one the player chose for it, else a default with its job site
     * block (own style first, workplaces before houses). Null if there is none.
     */
    @Nullable
    static TemplateInfo templateFor(GovernorContext ctx, CompoundTag md, ClaimInventory inv, String job) {
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return null;
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        String slot = TemplateSlot.of(BuildingType.VILLAGER_WORK, job);
        String path = md.getCompound("templates").getString(slot);
        if (path.equals(GovernorProduction.TEMPLATE_NONE)) return null;
        if (!path.isEmpty()) {
            TemplateInfo chosen = index.get(path);
            if (chosen != null && TemplateSlot.fits(chosen, slot) && chosen.fits(faction, ctx.getClaimId())) return chosen;
        }
        for (BuildingType type : new BuildingType[]{BuildingType.VILLAGER_WORK, BuildingType.VILLAGER_HOUSE}) {
            for (TemplateInfo info : index.getDefaults(type, GovernorProduction.styleOf(inv.level, inv), faction)) {
                if (info.jobs().contains(job)) return info;
            }
        }
        return null;
    }

    private static CompoundTag state(CompoundTag status, int state, String reason, String arg) {
        status.putInt("state", state);
        status.putString("reason", reason);
        status.putString("arg", arg);
        return status;
    }
}
