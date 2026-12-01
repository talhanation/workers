package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.api.governor.GovernorModules;
import com.talhanation.recruits.api.governor.GovernorReport;
import com.talhanation.recruits.api.governor.IGovernorModule;
import com.talhanation.recruits.entities.AbstractRecruitEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.world.WorkAreaIndex;
import com.talhanation.workers.world.simulation.WorkersSimulation;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateIndex;
import com.talhanation.workers.world.template.TemplateInfo;
import com.talhanation.workers.world.template.TemplateSlot;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.common.MinecraftForge;

import java.util.UUID;

/** The production part of the Governor: Workers buildings, workers, tools and the market of a claim. */
public class WorkersGovernorModule implements IGovernorModule {

    public static final ResourceLocation ID = new ResourceLocation("workers", "production");
    /**
     * Building types the player can choose a template for in the Governor screen. Fields and forest areas are
     * marked without a building, the wall has no corner pieces.
     */
    public static final BuildingType[] TEMPLATE_TYPES = {
            BuildingType.WORKER_HOUSE, BuildingType.VILLAGER_HOUSE,
            BuildingType.FISHER, BuildingType.MARKET, BuildingType.ANIMAL_PEN, BuildingType.MINE,
            BuildingType.KITCHEN, BuildingType.WORKSHOP, BuildingType.STORAGE, BuildingType.TOWN_HALL,
            BuildingType.ROAD};

    /** The wall pieces and the gate: one template each for the whole wall. */
    public static final BuildingType[] WALL_TYPES = {BuildingType.WALL_BASE, BuildingType.WALL_CORNER, BuildingType.WALL_INNER, BuildingType.GATE};

    public static void register() {
        GovernorModules.register(new WorkersGovernorModule());
        MinecraftForge.EVENT_BUS.register(new GovernorBuildEvents());
        MinecraftForge.EVENT_BUS.register(new WanderingWorkers());
        MinecraftForge.EVENT_BUS.register(new GovernorBuilderCheck());
    }

    @Override
    public ResourceLocation id() {
        return ID;
    }

    @Override
    public void onDailyCheck(GovernorContext ctx) {
        // what the workers did while nobody was there is in the chests before the Governor counts them
        WorkersSimulation.flushLoaded(ctx.getLevel());
        GovernorProduction.update(ctx, true);
    }

    /** Planning once per minute and when the owner opens the Governor screen. */
    @Override
    public void onUpdate(GovernorContext ctx) {
        WorkersSimulation.flushLoaded(ctx.getLevel());
        GovernorProduction.update(ctx, false);
    }

    /** The daily term of an unloaded claim waits until what was simulated is in the world. */
    @Override
    public boolean isBusy(GovernorContext ctx) {
        return WorkersSimulation.isBusy(ctx.getLevel(), ctx.getClaim().getClaimedChunks());
    }

    @Override
    public void appendReport(GovernorContext ctx, GovernorReport report) {
        for (Component line : GovernorProduction.drainEvents(ctx.getModuleData())) {
            if (!report.add(line)) break;
        }
    }

    /**
     * For the delivery missions of the nobles: what the supply plan of the claim waits for and gets from the
     * merchant or the player (not from its own storage, crafter or work areas). Urgent: what only the player can
     * bring (the merchant cannot buy it either).
     */
    @Override
    public void collectVillageNeeds(GovernorContext ctx, java.util.Map<ResourceLocation, Integer> needs, java.util.Set<ResourceLocation> urgent) {
        ListTag supply = ctx.getModuleData().getList("supply", Tag.TAG_COMPOUND);
        for (int i = 0; i < supply.size(); i++) {
            CompoundTag line = supply.getCompound(i);
            int source = line.getInt("src");
            if (source != SupplyPlanner.SRC_MERCHANT && source != SupplyPlanner.SRC_PLAYER) continue;
            ResourceLocation id = ResourceLocation.tryParse(line.getString("item"));
            int amount = line.getInt("n");
            if (id == null || amount <= 0) continue;
            needs.merge(id, amount, Integer::sum);
            if (source == SupplyPlanner.SRC_PLAYER) urgent.add(id);
        }
    }

    /**
     * What the Governor must not give away for missions: everything the supply plan holds for builds, workers and
     * the crafter (all its lines, from wherever they come), and the specialities the claim keeps in stock.
     */
    @Override
    public void collectReservedItems(GovernorContext ctx, java.util.Map<ResourceLocation, Integer> reserved) {
        CompoundTag md = ctx.getModuleData();
        ListTag supply = md.getList("supply", Tag.TAG_COMPOUND);
        for (int i = 0; i < supply.size(); i++) {
            CompoundTag line = supply.getCompound(i);
            ResourceLocation id = ResourceLocation.tryParse(line.getString("item"));
            int amount = line.getInt("n");
            if (id != null && amount > 0) reserved.merge(id, amount, Integer::sum);
        }
        // a speciality in stock is made to be kept (for the player, his army, other claims)
        for (net.minecraft.world.item.Item item : Specialities.items(md, false)) {
            ResourceLocation id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item);
            reserved.merge(id, Specialities.target(item), Integer::sum);
        }
    }

    /** A worker of a group the owner hands over becomes a worker of the claim. */
    @Override
    public boolean onUnitHandedOver(GovernorContext ctx, AbstractRecruitEntity unit) {
        return GovernorWorkers.handOver(ctx, unit);
    }

    @Override
    public void onUnitReleased(GovernorContext ctx, AbstractRecruitEntity unit) {
        GovernorWorkers.release(unit);
    }

    @Override
    public void writeSnapshot(GovernorContext ctx, CompoundTag tag) {
        CompoundTag md = ctx.getModuleData();
        tag.putBoolean("build", GovernorProduction.isBuildingEnabled(md));
        tag.putBoolean("checked", md.contains("steps"));
        tag.putInt("wallStyle", WallPlanner.getStyle(md));
        // the levels of the wall in their order, and the one it is built up to (chosen, or in AUTO by the dangers)
        java.util.List<com.talhanation.workers.world.template.WallLevel> chain = WallPlanner.chain(ctx, md);
        ListTag wallLevels = new ListTag();
        for (com.talhanation.workers.world.template.WallLevel level : chain) wallLevels.add(net.minecraft.nbt.StringTag.valueOf(level.key()));
        tag.put("wallLevels", wallLevels);
        int target = WallPlanner.targetIndex(md, chain);
        tag.putString("wallTarget", target < 0 ? "" : chain.get(target).key());

        // progress of the running builds is live, the rest is from the last daily check
        ListTag steps = md.getList("steps", Tag.TAG_COMPOUND).copy();
        CompoundTag builds = md.getCompound("builds");
        WorkAreaIndex index = WorkAreaIndex.get(ctx.getLevel());
        for (String key : builds.getAllKeys()) {
            BuildArea area;
            try {
                area = index.get(UUID.fromString(key), BuildArea.class);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (area == null) continue;
            String type = builds.getCompound(key).getString("type");
            // a villager workplace: the row of its profession
            String job = builds.getCompound(key).getString("job");
            for (int i = 0; i < steps.size(); i++) {
                CompoundTag step = steps.getCompound(i);
                if (step.contains("job") && !step.getString("job").equals(job)) continue;
                if (step.getString("type").equals(type) && step.getInt("state") == GovernorProduction.STATE_BUILDING) {
                    step.putString("arg", Integer.toString(Math.round(area.getProgress() * 100)));
                }
            }
        }
        // the priority as the player set it last, not as it was at the planning
        for (int i = 0; i < steps.size(); i++) GovernorProduction.applyPriority(md, steps.getCompound(i));
        tag.put("steps", steps);

        tag.putIntArray("terrain", GovernorTerrain.totals(md));
        tag.putIntArray("thresholds", new int[]{GovernorTerrain.WATER_THRESHOLD, GovernorTerrain.DEEP_WATER_THRESHOLD,
                GovernorTerrain.LEAVES_THRESHOLD, GovernorTerrain.GROUND_THRESHOLD, GovernorTerrain.ANIMALS_THRESHOLD});
        tag.putIntArray("animals", md.getIntArray("animals"));
        tag.put("stock", md.getList("stock", Tag.TAG_COMPOUND));
        tag.putInt("food", md.getInt("food"));
        tag.putInt("foodMin", md.getInt("foodMin"));
        tag.putInt("workers", md.getInt("workers"));
        tag.putInt("builders", md.getInt("builders"));
        tag.putBoolean("storage", md.getBoolean("storage"));
        Specialities.write(tag, md, ctx.getLevel());
        tag.putString("needs", md.getString("needs"));
        // the next step for the info tab of Recruits
        if (!md.getString("next").isEmpty()) tag.putString("next", md.getString("next"));
        tag.put("supply", md.getList("supply", Tag.TAG_COMPOUND));
        tag.put("report", md.getList("lastReport", Tag.TAG_STRING));
        tag.put("templates", templateOptions(ctx, md));
        tag.put("plan", GovernorPlan.write(ctx, md));
        GovernorWorkers.write(ctx, tag);
    }

    /**
     * Per building type: the chosen template ("chosen" path, "name", "missing" if it is gone or no longer fits)
     * and how many valid shared templates the server has for the default ("count").
     * The player chooses from his own scan folder, so the server sends no list to choose from.
     */
    private static ListTag templateOptions(GovernorContext ctx, CompoundTag md) {
        ListTag list = new ListTag();
        TemplateIndex index = TemplateIndex.get();
        if (index == null) return list;
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        CompoundTag chosen = md.getCompound("templates");
        java.util.List<String> slots = new java.util.ArrayList<>();
        for (BuildingType type : TEMPLATE_TYPES) {
            // villager houses: a template per size
            if (type == BuildingType.VILLAGER_HOUSE) {
                for (String size : TemplateSlot.HOUSE_SIZES) slots.add(TemplateSlot.ofSize(type, size));
            } else {
                slots.add(type.getKey());
            }
        }
        // a workplace per profession, each with its own template
        for (String job : VillagerJobPlanner.professions()) slots.add(TemplateSlot.of(BuildingType.VILLAGER_WORK, job));
        // the wall: base, corner, inner corner and gate, one template each for the whole wall (any template with
        // the keyword in its name, the level in the name does not matter); without a choice the server's levels
        for (BuildingType type : WALL_TYPES) slots.add(type.getKey());
        for (String slot : slots) {
            CompoundTag entry = new CompoundTag();
            entry.putString("type", slot);
            String path = chosen.getString(slot);
            entry.putString("chosen", path);
            // no template on purpose (the X): nothing to look up
            if (path.equals(GovernorProduction.TEMPLATE_NONE)) entry.putBoolean("off", true);
            else if (!path.isEmpty()) {
                TemplateInfo info = index.get(path);
                boolean usable = info != null && TemplateSlot.fits(info, slot) && info.fits(faction, ctx.getClaimId());
                entry.putString("name", info != null ? info.name() : path.substring(path.lastIndexOf('/') + 1).replace(".nbt", ""));
                if (!usable) entry.putBoolean("missing", true);
            }
            int count = 0;
            for (TemplateInfo info : index.getByType(TemplateSlot.type(slot), faction)) if (TemplateSlot.fits(info, slot)) count++;
            entry.putInt("count", count);
            list.add(entry);
        }
        return list;
    }

    public static boolean isTemplateType(BuildingType type) {
        for (BuildingType t : TEMPLATE_TYPES) if (t == type) return true;
        return false;
    }

    /** A building type of the list, or the workplace of a known profession. */
    public static boolean isTemplateSlot(String slot) {
        BuildingType type = TemplateSlot.type(slot);
        String job = TemplateSlot.job(slot);
        if (type == null) return false;
        String size = TemplateSlot.size(slot);
        if (size != null) return type == BuildingType.VILLAGER_HOUSE && TemplateSlot.sizeIndex(size) >= 0;
        // a wall piece or gate: one slot per piece, without a level
        if (type.isWall()) return TemplateSlot.level(slot) == null && TemplateSlot.job(slot) == null && TemplateSlot.size(slot) == null;
        if (job == null) return isTemplateType(type);
        return type == BuildingType.VILLAGER_WORK && VillagerJobPlanner.professions().contains(job);
    }
}
