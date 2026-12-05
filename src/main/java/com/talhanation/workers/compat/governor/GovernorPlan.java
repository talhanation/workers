package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.recruits.world.RecruitsClaim;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.world.WorkAreaIndex;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * The plan of the village for the plan tab of the Governor screen: roads, plots, what stands in the claim and what
 * the villagers use in it (beds, workplaces, the bell). The ground is not sent: the client reads it from its own
 * chunks and tests there where a building would fit, with the limits of the shaping from here.
 */
public final class GovernorPlan {

    public static final int ROAD_PLANNED = 0;
    public static final int ROAD_BUILDING = 1;
    public static final int ROAD_BUILT = 2;
    /** A dirt path that gets the road template. */
    public static final int ROAD_UPGRADE = 3;

    public static final int POI_HOME = 0;
    public static final int POI_JOB = 1;
    public static final int POI_BELL = 2;

    private GovernorPlan() {
    }

    /**
     * The template a plot of the player would get for each step (path and file time for the picture): the chosen
     * one, else the one the Governor would take now. Missing: no template, or an area (field, forest).
     */
    private static CompoundTag plotTemplates(GovernorContext ctx, CompoundTag md, CompoundTag steps) {
        CompoundTag tag = new CompoundTag();
        if (ctx.getOwner() == null) return tag;
        ServerLevel level = ctx.getLevel();
        ClaimInventory inv = ClaimInventory.collect(level, ctx.getClaim(), ctx.getOwner());
        for (String step : steps.getAllKeys()) {
            if (VillageLayout.areaSize(step) > 0) continue;
            com.talhanation.workers.world.template.TemplateInfo template;
            if (step.startsWith(VillagerJobPlanner.TYPE)) {
                String job = com.talhanation.workers.world.template.TemplateSlot.job(step);
                template = job == null ? null : VillagerJobPlanner.templateFor(ctx, md, inv, job);
            } else {
                ProductionStep production = ProductionStep.fromKey(step);
                template = production == null ? null : GovernorProduction.chooseTemplate(level, ctx, md, inv, production, false);
            }
            if (template == null) continue;
            CompoundTag entry = new CompoundTag();
            entry.putString("path", template.path());
            entry.putLong("time", template.lastModified());
            tag.put(step, entry);
        }
        return tag;
    }

    public static CompoundTag write(GovernorContext ctx, CompoundTag md) {
        CompoundTag tag = new CompoundTag();
        RoadPlanner.migrateGrid(md);
        if (md.contains("center")) tag.putLong("center", md.getLong("center"));
        tag.putIntArray("roads", roads(md));
        // drawn roads one block off the grid: tile x, tile z, shift
        List<Integer> shifts = new ArrayList<>();
        CompoundTag shiftTag = md.getCompound(RoadPlanner.SHIFTS);
        for (String key : shiftTag.getAllKeys()) {
            long[] tile = RoadPlanner.parse(key);
            shifts.add((int) tile[0]);
            shifts.add((int) tile[1]);
            shifts.add(shiftTag.getInt(key));
        }
        tag.putIntArray("roadShifts", shifts);
        // old paths in the claim that are not part of the network: the road tool can take them away
        List<Integer> paths = new ArrayList<>();
        CompoundTag network = md.getCompound("roads");
        for (String key : ClaimScan.roadTiles(md).keySet()) {
            if (network.contains(key)) continue;
            long[] tile = RoadPlanner.parse(key);
            paths.add((int) tile[0]);
            paths.add((int) tile[1]);
        }
        tag.putIntArray("paths", paths);
        // the gates of the wall: chunk x, chunk z, side, 1 if the player placed it
        List<Integer> gates = new ArrayList<>();
        CompoundTag playerGates = md.getCompound("playerGates");
        ListTag gateKeys = md.getList("gateKeys", Tag.TAG_STRING);
        for (int i = 0; i < gateKeys.size(); i++) {
            Object[] gate = WallPlanner.parseGate(gateKeys.getString(i));
            if (gate == null) continue;
            net.minecraft.world.level.ChunkPos chunk = (net.minecraft.world.level.ChunkPos) gate[0];
            gates.add(chunk.x);
            gates.add(chunk.z);
            gates.add(((net.minecraft.core.Direction) gate[1]).get2DDataValue());
            gates.add(playerGates.contains(gateKeys.getString(i)) ? 1 : 0);
        }
        tag.putIntArray("gates", gates);
        // the tiles the player drew (x, z pairs)
        List<Integer> drawn = new ArrayList<>();
        for (String key : md.getCompound("playerRoads").getAllKeys()) {
            long[] tile = RoadPlanner.parse(key);
            drawn.add((int) tile[0]);
            drawn.add((int) tile[1]);
        }
        tag.putIntArray("playerRoads", drawn);
        tag.put("plots", plots(md));
        // what the player can place on the plan, with width (along the road) and depth of its plot (missing: no template)
        CompoundTag sizes = new CompoundTag();
        for (String step : VillageLayout.plannable()) {
            int[] dims = VillageLayout.playerPlotDims(ctx, md, step);
            if (dims != null) sizes.putIntArray(step, dims);
        }
        tag.put("plotDims", sizes);
        // the template each of them would be built from, for its picture in the place list
        tag.put("plotTemplates", plotTemplates(ctx, md, sizes));
        tag.put("plannable", plannableList());
        tag.putIntArray("boxes", flatten(ClaimScan.obstacles(md)));
        // the buildings for the screen: the pieces of a village one by one, the rest as the scan found it
        tag.putIntArray("houses", flatten(ClaimScan.villageHouses(md)));
        tag.putIntArray("built", flatten(ClaimScan.scannedBuildings(md)));
        // the wall along the border: its own strips, never joined with the buildings
        tag.putIntArray("walls", flatten(ClaimScan.wallBoxes(md)));
        // farmland: no building, but no plot goes there
        tag.putIntArray("fields", flatten(ClaimScan.fieldBoxes(md)));
        tag.putIntArray("water", flatten(ClaimScan.waterBoxes(md)));
        // what the player ordered to be taken away
        tag.putIntArray("demolish", flatten(GovernorDemolish.boxes(md)));
        tag.put("areas", areas(ctx));
        writePois(ctx.getLevel(), ctx.getClaim(), tag);
        tag.putIntArray("limits", new int[]{Terraform.maxCut(), Terraform.maxFill(), Terraform.treeCut(), VillageLayout.BORDER});
        return tag;
    }

    /** Tile x, tile z, state of every road tile of the network. */
    private static List<Integer> roads(CompoundTag md) {
        Map<String, Integer> found = ClaimScan.roadTiles(md);
        CompoundTag network = md.getCompound("roads");
        List<Integer> list = new ArrayList<>();
        for (String key : network.getAllKeys()) {
            int state = network.getInt(key);
            if (state == RoadPlanner.SKIPPED) continue;
            int shown;
            if (state == RoadPlanner.BUILT) shown = ROAD_BUILT;
            else if (state == RoadPlanner.BUILDING) shown = ROAD_BUILDING;
            else shown = Objects.equals(found.get(key), ClaimScan.PATH) ? ROAD_UPGRADE : ROAD_PLANNED;
            long[] tile = RoadPlanner.parse(key);
            list.add((int) tile[0]);
            list.add((int) tile[1]);
            list.add(shown);
        }
        return list;
    }

    /** The plots of the layout: building, box and state. */
    private static ListTag plots(CompoundTag md) {
        ListTag list = new ListTag();
        CompoundTag builds = md.getCompound("builds");
        ListTag plots = md.getCompound("layout").getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plots.size(); i++) {
            CompoundTag plot = plots.getCompound(i);
            CompoundTag out = new CompoundTag();
            out.putString("step", plot.getString("step"));
            out.putIntArray("box", VillageLayout.rect(plot));
            out.putInt("state", plot.getInt("state"));
            out.putInt("id", plot.getInt("id"));
            if (plot.getBoolean("player")) out.putBoolean("player", true);
            // being built or shaped right now: the build the player can cancel with a right click
            String running = runningBuild(builds, plot);
            if (running != null) out.putString("cancel", running);
            list.add(out);
        }
        return list;
    }

    /** The build running on the plot (its building, or the shaping of its land), null if there is none. */
    @javax.annotation.Nullable
    private static String runningBuild(CompoundTag builds, CompoundTag plot) {
        if (plot.hasUUID("area") && builds.contains(plot.getUUID("area").toString())) return plot.getUUID("area").toString();
        int id = plot.getInt("id");
        for (String key : builds.getAllKeys()) {
            CompoundTag build = builds.getCompound(key);
            if (build.contains("plot") && build.getInt("plot") == id) return key;
        }
        return null;
    }

    /** The order of the buildings in the plan tab. */
    private static ListTag plannableList() {
        ListTag list = new ListTag();
        for (String step : VillageLayout.plannable()) list.add(net.minecraft.nbt.StringTag.valueOf(step));
        return list;
    }

    /** The owner's work areas in the claim: name (entity description id) and box. */
    private static ListTag areas(GovernorContext ctx) {
        ListTag list = new ListTag();
        UUID owner = ctx.getOwner();
        if (owner == null) return list;
        for (AbstractWorkAreaEntity area : WorkAreaIndex.get(ctx.getLevel()).inChunks(AbstractWorkAreaEntity.class, ctx.getClaim().getClaimedChunks())) {
            if (!area.isAlive() || !owner.equals(area.getPlayerUUID())) continue;
            CompoundTag out = new CompoundTag();
            out.putString("name", area.getType().getDescriptionId());
            // all its blocks: the corners of the area are blocks themselves (before, the map showed one row less)
            out.putIntArray("box", area.getFootprint());
            list.add(out);
        }
        return list;
    }

    /**
     * Beds, workplaces and bells of the loaded claim chunks: x, z, kind in "pois", the profession of each
     * workplace in "jobs" (in the same order as the workplaces).
     */
    private static void writePois(ServerLevel level, RecruitsClaim claim, CompoundTag tag) {
        List<Integer> pois = new ArrayList<>();
        ListTag jobs = new ListTag();
        PoiManager manager = level.getPoiManager();
        for (ChunkPos chunk : claim.getClaimedChunks()) {
            if (!level.hasChunk(chunk.x, chunk.z)) continue;
            for (PoiRecord record : manager.getInChunk(type -> true, chunk, PoiManager.Occupancy.ANY).toList()) {
                Holder<PoiType> type = record.getPoiType();
                boolean home = type.is(PoiTypes.HOME);
                boolean bell = type.is(PoiTypes.MEETING);
                ResourceLocation job = home || bell ? null : professionOf(type);
                if (!home && !bell && job == null) continue;
                int kind = home ? POI_HOME : bell ? POI_BELL : POI_JOB;
                pois.add(record.getPos().getX());
                pois.add(record.getPos().getZ());
                pois.add(kind);
                if (job != null) jobs.add(StringTag.valueOf(job.toString()));
            }
        }
        tag.putIntArray("pois", pois);
        tag.put("jobs", jobs);
    }

    /** The profession that works at this job site, null if it is none. */
    @Nullable
    private static ResourceLocation professionOf(Holder<PoiType> type) {
        if (!VillagerProfession.ALL_ACQUIRABLE_JOBS.test(type)) return null;
        for (VillagerProfession profession : BuiltInRegistries.VILLAGER_PROFESSION) {
            if (profession != VillagerProfession.NONE && profession.heldJobSite().test(type)) {
                return BuiltInRegistries.VILLAGER_PROFESSION.getKey(profession);
            }
        }
        return null;
    }

    private static int[] flatten(List<int[]> boxes) {
        int[] data = new int[boxes.size() * 4];
        for (int i = 0; i < boxes.size(); i++) System.arraycopy(boxes.get(i), 0, data, i * 4, 4);
        return data;
    }
}
