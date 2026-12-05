package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorAccess;
import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateIndex;
import com.talhanation.workers.world.template.TemplateInfo;
import com.talhanation.workers.world.template.TemplateSlot;
import com.talhanation.workers.world.template.TemplateValidator;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import javax.annotation.Nullable;
import java.util.UUID;

/** Server side of the production tab: building on/off, templates, wall style, releasing a worker, priorities, specialities. */
public final class GovernorProductionPackets {

    public static final int TOGGLE_BUILD = 0;
    /** arg: "type|path", empty path = back to the default of the biome. */
    public static final int SET_TEMPLATE = 1;
    /** arg: the wall style, see {@link WallPlanner}. */
    public static final int SET_WALL_STYLE = 2;
    /** arg: uuid of a worker of the Governor, he goes back to the player. */
    public static final int RELEASE_WORKER = 3;
    /** arg: "type|priority", priority 0 auto, 1 low, 2 medium, 3 high. */
    public static final int SET_PRIORITY = 4;
    /** arg: path of a template, the server answers with its blocks for the picture in the build list. */
    public static final int REQUEST_PREVIEW = 5;
    /** arg: "step|tile|facing", a plot the player places in the plan tab. */
    public static final int PLACE_PLOT = 6;
    /** arg: id of a planned plot (the player's or the Governor's) the player takes away. */
    public static final int REMOVE_PLOT = 7;
    /** arg: "x,z;x,z;..." road tiles the player draws in the plan tab. */
    public static final int ADD_ROADS = 8;
    /** arg: "x,z" a drawn road tile the player takes away. */
    public static final int REMOVE_ROAD = 9;
    /** Plan tab: take a building or plot away, "minX,minZ,maxX,maxZ" or "minX,minZ,maxX,maxZ|plotId". */
    public static final int DEMOLISH = 10;
    /** Build list: cancel a running build (its build area UUID), what was built of it is taken away. */
    public static final int CANCEL_BUILD = 11;
    /** Plan tab: take back an order to take something away, its box "minX,minZ,maxX,maxZ". */
    public static final int UNDO_DEMOLISH = 12;
    /** Road tool: take an existing way away (its tile key), the road blocks become dirt. */
    public static final int REMOVE_BUILT_ROAD = 13;
    /** Plan tab: a gate on a chunk side of the border, "chunkLong:side". */
    public static final int PLACE_GATE = 14;
    /** Plan tab: take a gate away again, "chunkLong:side". */
    public static final int REMOVE_GATE = 15;
    /** Supply tab: a speciality slot, "slot|item id", empty id = the slot is free again. */
    public static final int SET_SPECIAL = 16;
    /** Supply tab: stock / export of a speciality slot, arg: the slot. */
    public static final int TOGGLE_SPECIAL_EXPORT = 17;
    /** Supply tab: the Governor fills the free speciality slots himself, or not. */
    public static final int TOGGLE_SPECIAL_AUTO = 18;

    private GovernorProductionPackets() {
    }

    public static void handle(ServerPlayer player, UUID claim, int action, String arg) {
        // the player owns the claim, stands in or next to it, and it has a Governor
        GovernorContext ctx = GovernorAccess.forPlayer(player, claim, WorkersGovernorModule.ID);
        if (ctx == null) return;
        CompoundTag md = ctx.getModuleData();

        switch (action) {
            case TOGGLE_BUILD -> md.putBoolean("build", !GovernorProduction.isBuildingEnabled(md));
            case SET_TEMPLATE -> setTemplate(ctx, md, arg);
            case SET_WALL_STYLE -> {
                // the wall on ("auto": the levels of the server, or the player's own templates) or "off"
                if (arg.equals("off")) md.putInt("wallStyle", WallPlanner.STYLE_OFF);
                else if (arg.equals("auto") || arg.equals("on")) md.putInt("wallStyle", WallPlanner.STYLE_AUTO);
                else return;
                md.putBoolean("replan", true);
            }
            case RELEASE_WORKER -> {
                if (!releaseWorker(ctx, player, arg)) return;
            }
            case SET_PRIORITY -> {
                if (!setPriority(md, arg)) return;
            }
            case PLACE_PLOT -> {
                String problem = VillageLayout.placePlayerPlot(ctx, md, arg);
                if (problem != null) {
                    player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.plot." + problem, plotProblem(problem)));
                    return;
                }
            }
            case REMOVE_PLOT -> {
                if (!VillageLayout.removePlannedPlot(md, arg)) return;
            }
            case ADD_ROADS -> {
                if (RoadPlanner.addPlayerRoads(ctx, md, arg) == 0) {
                    player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.road.none",
                            "No road can go there: too close to the border, built over or water"));
                    return;
                }
            }
            case REMOVE_ROAD -> {
                if (!RoadPlanner.removePlayerRoad(md, arg)) return;
            }
            case DEMOLISH -> {
                String problem = GovernorDemolish.order(ctx, md, arg);
                if (problem != null) {
                    player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.demolish." + problem, demolishProblem(problem)));
                    return;
                }
                GovernorProduction.updateBuilds(ctx);
            }
            case PLACE_GATE -> {
                String problem = WallPlanner.placeGate(ctx, md, arg);
                if (problem != null) {
                    player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.gate." + problem, gateProblem(problem)));
                    return;
                }
                player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.gate.placed",
                        "Gate planned: the builders build it with the wall"));
                GovernorProduction.updateBuilds(ctx);
            }
            case REMOVE_GATE -> {
                if (!WallPlanner.removeGate(md, arg)) return;
                GovernorProduction.updateBuilds(ctx);
            }
            case REMOVE_BUILT_ROAD -> {
                String problem = RoadPlanner.orderRemoval(ctx, md, arg);
                if (problem != null) {
                    player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.demolish." + problem, demolishProblem(problem)));
                    return;
                }
                GovernorProduction.updateBuilds(ctx);
            }
            case UNDO_DEMOLISH -> {
                if (!GovernorDemolish.undo(ctx, md, arg)) return;
                GovernorProduction.updateBuilds(ctx);
            }
            case CANCEL_BUILD -> {
                if (!GovernorDemolish.cancel(ctx, md, arg)) return;
                GovernorProduction.updateBuilds(ctx);
            }
            case SET_SPECIAL -> {
                int split = arg.indexOf('|');
                if (split < 0 || !Specialities.set(md, parseSlot(arg.substring(0, split)), arg.substring(split + 1))) return;
                replanSupply(ctx, md);
            }
            case TOGGLE_SPECIAL_EXPORT -> {
                if (!Specialities.toggleExport(md, parseSlot(arg))) return;
                replanSupply(ctx, md);
            }
            case TOGGLE_SPECIAL_AUTO -> Specialities.toggleAuto(md);
            case REQUEST_PREVIEW -> {
                // only an answer to this player, nothing in the claim changes
                sendPreview(ctx, player, arg);
                return;
            }
            default -> {
                return;
            }
        }
        GovernorAccess.sendUpdate(player, claim);
    }

    /** The supply and the merchant's trades right away, not only at the next check. */
    private static void replanSupply(GovernorContext ctx, CompoundTag md) {
        md.remove("supplyTick");
        SupplyPlanner.rerun(ctx);
    }

    private static int parseSlot(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String gateProblem(String reason) {
        return switch (reason) {
            case "not_border" -> "A gate goes on the border of the claim, where the wall stands";
            case "wall_off" -> "The wall is turned off: a gate is a part of the wall";
            case "no_wall" -> "There is no wall template: choose one in the build list first";
            case "no_template" -> "There is no gate template: choose one in the build list";
            case "water" -> "A gate can not stand in the water or open onto it";
            default -> "A gate can not go there";
        };
    }

    private static String demolishProblem(String reason) {
        return switch (reason) {
            case "too_big" -> "That is too big to take away at once";
            case "outside" -> "That is not in the claim";
            case "bell" -> "The middle of the village (its bell) is never taken away";
            case "queued" -> "That is already being taken away";
            default -> "That can not be taken away";
        };
    }

    private static String plotProblem(String reason) {
        return switch (reason) {
            case "no_road" -> "The plot must lie beside a road of the village";
            case "no_template" -> "There is no template for this building";
            case "outside" -> "The plot is too close to the claim border";
            case "taken" -> "Something is in the way of the plot";
            case "steep" -> "The land there can not be shaped";
            case "no_water" -> "No water near: the fisher stands at the water";
            case "too_much_water" -> "Too much of it over the water: most of a building stands on land";
            default -> "The plot can not be placed there";
        };
    }

    /** The blocks of a template the claim may use, for the picture in the build list. */
    private static void sendPreview(GovernorContext ctx, ServerPlayer player, String path) {
        TemplateIndex index = TemplateIndex.get();
        TemplateInfo info = index == null || path == null ? null : index.get(path);
        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        if (info == null || !info.fits(faction, ctx.getClaimId())) return;
        CompoundTag nbt = index.load(info);
        com.talhanation.workers.WorkersMain.SIMPLE_CHANNEL.sendTo(
                new com.talhanation.workers.network.MessageToClientTemplatePreview(path, info.lastModified(), nbt),
                player.connection.connection, net.minecraftforge.network.NetworkDirection.PLAY_TO_CLIENT);
    }

    /** The worker stays the player's unit, the Governor no longer plans with him. */
    private static boolean releaseWorker(GovernorContext ctx, ServerPlayer player, String arg) {
        UUID id;
        try {
            id = UUID.fromString(arg);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!(ctx.getLevel().getEntity(id) instanceof AbstractWorkerEntity worker)) return false;
        if (!GovernorWorkers.isGovernorWorker(worker, ctx.getClaimId()) || !player.getUUID().equals(worker.getOwnerUUID())) return false;
        // from the garrison like a recruit (player limit checked), else he simply stops working for the Governor
        if (worker.isGarrison()) {
            if (!com.talhanation.recruits.governor.GovernorGarrison.releaseFromGarrison(player.serverLevel(), worker, player)) return false;
        }
        worker.setGovernorClaim(null);
        player.sendSystemMessage(Component.translatable("chat.workers.governor.worker_released", worker.getName()));
        return true;
    }

    /** The player's priority of a building of the build list. */
    private static boolean setPriority(CompoundTag md, String arg) {
        int split = arg == null ? -1 : arg.indexOf('|');
        if (split < 0) return false;
        ProductionStep step = ProductionStep.fromKey(arg.substring(0, split));
        if (step == null) return false;
        int priority;
        try {
            priority = Integer.parseInt(arg.substring(split + 1));
        } catch (NumberFormatException e) {
            return false;
        }
        if (priority < GovernorProduction.PRIORITY_AUTO || priority > GovernorProduction.PRIORITY_HIGH) return false;
        CompoundTag priorities = md.getCompound("priority");
        if (priority == GovernorProduction.PRIORITY_AUTO) priorities.remove(step.getKey());
        else priorities.putInt(step.getKey(), priority);
        md.put("priority", priorities);
        return true;
    }

    /** arg: "slot|path", the slot a building type or a villager workplace of one profession, see {@link TemplateSlot}. */
    private static void setTemplate(GovernorContext ctx, CompoundTag md, String arg) {
        if (arg == null) return;
        int split = arg.indexOf('|');
        if (split < 0) return;
        String slot = arg.substring(0, split);
        String path = arg.substring(split + 1);
        if (!WorkersGovernorModule.isTemplateSlot(slot)) return;

        CompoundTag templates = md.getCompound("templates");
        TemplateIndex index = TemplateIndex.get();
        if (path.isEmpty() || path.equals(GovernorProduction.TEMPLATE_NONE)) {
            // empty: the default of the biome again; "-": no template, the building is not built
            if (path.isEmpty()) templates.remove(slot);
            else templates.putString(slot, GovernorProduction.TEMPLATE_NONE);
            // the template sent for this claim is no longer needed
            if (index != null) index.deleteClaimTemplates(ctx.getClaimId(), TemplateSlot.folder(slot));
        } else {
            // never trust the client: the template must exist, fit the slot and belong to the faction or the claim
            TemplateInfo info = index == null ? null : index.get(path);
            String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
            if (info == null || !TemplateSlot.fits(info, slot) || !info.fits(faction, ctx.getClaimId())) return;
            templates.putString(slot, path);
        }
        md.put("templates", templates);
        // the picture in the build list shows the new choice right away
        GovernorProduction.refreshTemplates(ctx, md);
    }

    /**
     * A template from the player's own scan folder (Governor screen). The client lists the files by name only,
     * the content is checked here like the server checks its own scans. Is the same file already on the server
     * (singleplayer, default templates), that one is used, else it is saved for this claim.
     *
     * @param relPath path in the client's scan folder ("vanilla/plains/plains_farm.nbt")
     */
    public static void uploadTemplate(ServerPlayer player, UUID claim, String slot, String relPath, CompoundTag nbt) {
        // "!": one of many chosen at once, no chat line when it is taken (only when it is not)
        boolean quiet = slot.startsWith("!");
        if (quiet) slot = slot.substring(1);
        GovernorContext ctx = GovernorAccess.forPlayer(player, claim, WorkersGovernorModule.ID);
        if (ctx == null) return;
        BuildingType type = TemplateSlot.type(slot);
        String job = TemplateSlot.job(slot);
        TemplateIndex index = TemplateIndex.get();
        if (type == null || index == null || !WorkersGovernorModule.isTemplateSlot(slot)) return;

        String name = fileName(relPath);
        com.talhanation.workers.world.template.WallLevel wallLevel = TemplateSlot.level(slot);
        Component typeName = job != null ? VillagerJobPlanner.workplaceName(job)
                : wallLevel != null ? Component.translatable("gui.workers.governor.step." + type.getKey()).copy().append(" " + wallLevel.key())
                : Component.translatable("gui.workers.governor.step." + type.getKey());
        if (name == null || nbt == null || !nbt.contains("blocks")) {
            player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.template.broken",
                    "%s is not a building template", relPath));
            return;
        }

        String faction = ctx.getFactionId().isEmpty() ? null : ctx.getFactionId();
        // the same checks as the template index, by file name and content
        TemplateValidator.Content content = TemplateValidator.read(nbt);
        BuildingType detected = TemplateValidator.detectType(name, content);
        // a workplace must have the job site block of its profession; it may also be a house with that block
        boolean typeFits = detected == type || job != null && type == BuildingType.VILLAGER_WORK && detected == BuildingType.VILLAGER_HOUSE;
        // a wall piece or gate: of the level of the slot (by its name)
        com.talhanation.workers.world.template.WallLevel named = com.talhanation.workers.world.template.WallLevel.ofFileName(name);
        if (typeFits && wallLevel != null && named != null && !wallLevel.equals(named)) typeFits = false;
        TemplateInfo serverCopy = index.get(relPath);
        if ((!typeFits || job != null && !content.jobs.contains(job))
                && serverCopy != null && TemplateSlot.fits(serverCopy, slot) && serverCopy.fits(faction, claim)) {
            // the player's copy of a default is older than the server's (the defaults were changed): the server's is used
            CompoundTag md = ctx.getModuleData();
            CompoundTag templates = md.getCompound("templates");
            templates.putString(slot, relPath);
            md.put("templates", templates);
            index.deleteClaimTemplates(claim, TemplateSlot.folder(slot));
            GovernorProduction.refreshTemplates(ctx, md);
            if (!quiet) player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.template.set",
                    "%s: template %s chosen", typeName, name));
            GovernorAccess.sendUpdate(player, claim);
            return;
        }
        if (!typeFits || job != null && !content.jobs.contains(job)) {
            player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.template.wrong_type",
                    "%s is not a template for: %s", name, typeName));
            return;
        }
        String reason = TemplateValidator.validate(type, content, name);
        if (reason != null) {
            player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.template.invalid",
                    "%s can not be used: %s", name, Component.translatable(reason)));
            return;
        }

        String path;
        TemplateInfo known = index.get(relPath);
        if (known != null && TemplateSlot.fits(known, slot) && known.fits(faction, claim) && nbt.equals(index.load(known))) {
            path = relPath;
            index.deleteClaimTemplates(claim, TemplateSlot.folder(slot));
        } else {
            path = index.storeClaimTemplate(claim, TemplateSlot.folder(slot), name, nbt);
        }
        TemplateInfo info = path == null ? null : index.get(path);
        if (info == null || !TemplateSlot.fits(info, slot)) {
            player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.template.error",
                    "%s could not be saved", name));
            return;
        }

        CompoundTag md = ctx.getModuleData();
        CompoundTag templates = md.getCompound("templates");
        templates.putString(slot, path);
        md.put("templates", templates);
        GovernorProduction.refreshTemplates(ctx, md);
        if (!quiet) player.sendSystemMessage(Component.translatableWithFallback("chat.workers.governor.template.set",
                "%s: template %s chosen", typeName, name));
        GovernorAccess.sendUpdate(player, claim);
    }

    /** File name without folder and extension, null if it has other characters than a scan name may have. */
    @Nullable
    private static String fileName(String relPath) {
        if (relPath == null) return null;
        String name = relPath.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.endsWith(".nbt")) name = name.substring(0, name.length() - 4);
        name = name.toLowerCase(java.util.Locale.ROOT);
        if (name.isEmpty() || name.length() > 64 || !name.matches("[a-z0-9_.-]+")) return null;
        return name;
    }
}
