package com.talhanation.workers.compat.governor;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.talhanation.recruits.client.api.governor.GovernorTabContext;
import com.talhanation.recruits.client.api.governor.IGovernorTab;
import com.talhanation.recruits.client.gui.governor.ClaimMapView;
import com.talhanation.recruits.client.gui.widgets.ScrollDropDownMenu;
import com.talhanation.workers.client.gui.widgets.WorkersPanelList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.client.gui.widget.ExtendedButton;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Plan tab of the Governor screen: the claim map with the plan of the village on it. Roads and plots of the layout,
 * the buildings that stand (villager homes and workplaces, found by their beds and job blocks), the work areas, and
 * on the free land where a building of the chosen size would fit: flat, after shaping, or not at all.
 * The test runs here on the client with the ground of its own chunks; over free land the mouse tests one plot.
 * All layers are on, a click on the legend hides one.
 */
@OnlyIn(Dist.CLIENT)
public class WorkersPlanTab implements IGovernorTab {

    public static final ResourceLocation ID = new ResourceLocation("workers", "plan");

    private static final int TEXT = 0x404040;
    private static final int GRAY = 0x909090;
    private static final int LEGEND_WIDTH = 80;
    private static final int LEGEND_GAP = 6;
    private static final int ROW = 10;
    private static final String[] SIZE_KEYS = {"s", "m", "l"};

    // overlay colours (ARGB)
    private static final int FLAT = 0x6650C040;
    private static final int SHAPE = 0x77E8A020;
    private static final int NONE = 0x55D03030;
    private static final int HOME = 0xC04A78C8;
    private static final int WORK = 0xC08A5AC0;
    private static final int BUILDING = 0xB0505050;
    private static final int ROAD = 0xFFC0C0B8;
    private static final int ROAD_BUILDING = 0xFFE09030;
    private static final int ROAD_PLANNED = 0xD0FFFFFF;
    private static final int ROAD_PATH = 0xFFA0703C;
    private static final int PLOT = 0xFFB39DFF;
    private static final int PLOT_SHAPING = 0xFFFFB030;
    private static final int PLOT_BUILT = 0x907F6FD0;
    private static final int AREA = 0xFF2BB59A;
    private static final int BELL = 0xFFFAC775;
    /** A plot the player placed. */
    private static final int PLOT_PLAYER = 0xFFFFD24A;
    private static final int WALL = 0xD08A7A68;
    private static final int WATER = 0xB03C7DD8;
    /** The entry of the place list that draws roads instead of placing a building. */
    private static final String ROAD_MODE = "#road";
    /** Placing gates on the wall (the border of the claim). */
    private static final String GATE_MODE = "#gate";
    private static final int GATE_AUTO = 0xFFB08040;
    private static final int GATE_PLAYER = 0xFFFFC060;
    /** The gates of the wall: chunk x, chunk z, side (2D value), player (1) or Governor (0). */
    private final List<int[]> gates = new ArrayList<>();
    /** The chunk side under the mouse in the gate mode ("chunkLong:side"), null if none. */
    @Nullable
    private String hoverGate;
    private boolean hoverGateExists;
    /** The gate under the mouse is the Governor's: a click makes it the player's, it stays there. */
    private boolean hoverGateAuto;
    /** Tiles of one drawn stretch at most (the server takes no more). */
    private static final int MAX_DRAWN = 256;
    /** Width of the list of buildings to place (it opens to the left, over the map). */
    private static final int PLACE_LIST_WIDTH = 170;
    /** The list of buildings beside the Governor window: as wide as there is room, at most this. */
    private static final int PANEL_MAX_WIDTH = 170;
    /** Less room: the button with the drop down list instead. */
    private static final int PANEL_MIN_WIDTH = 100;
    /** A row of the place panel: room for the picture of the building, like in the build list. */
    private static final int PANEL_ROW = 40;
    private static final int PICTURE_WIDTH = 51;
    private static final int PICTURE_HEIGHT = 34;
    /** Height of the title above the list in the panel. */
    private static final int PANEL_TITLE = 14;
    private static double panelScroll;
    @Nullable
    private WorkersPanelList<PlaceEntry> placePanel;

    private enum Layer {FIT, WATER, BUILDINGS, ROADS, PLOTS, AREAS}

    /** A row of the legend: its layer, colour, text. */
    private record Row(Layer layer, int color, boolean outline, String key, String fallback) {
    }

    private static final Row[] ROWS = {
            new Row(Layer.FIT, FLAT, false, "flat", "Flat"),
            new Row(Layer.FIT, SHAPE, false, "shaping", "Shaping"),
            new Row(Layer.FIT, NONE, false, "none", "Not possible"),
            new Row(Layer.WATER, WATER, false, "water", "Water"),
            new Row(Layer.BUILDINGS, HOME, false, "home", "Villager home"),
            new Row(Layer.BUILDINGS, WORK, false, "work", "Workplace"),
            new Row(Layer.BUILDINGS, BUILDING, false, "building", "Building"),
            new Row(Layer.BUILDINGS, WALL, false, "wall", "Wall"),
            new Row(Layer.ROADS, ROAD, false, "road", "Road"),
            new Row(Layer.ROADS, ROAD_PLANNED, false, "road_planned", "Planned road"),
            new Row(Layer.ROADS, ROAD_PATH, false, "path", "Path"),
            new Row(Layer.PLOTS, PLOT, true, "plot", "Plot"),
            new Row(Layer.PLOTS, PLOT_PLAYER, true, "plot_player", "Your plot"),
            new Row(Layer.AREAS, AREA, true, "area", "Work area")};

    /** Index into {@link VillageLayout#PLOT_SIZES} of the size to test: always the small plot. */
    private static final int size = 0;
    private static final EnumSet<Layer> hidden = EnumSet.noneOf(Layer.class);
    /** The building the player places on the plan, null: not planning. */
    @Nullable
    private static String planStep;

    /**
     * A building that stands: the rectangles of its columns (exactly what is built, never the open land between)
     * and what the villagers use in it.
     */
    private static final class Building {
        final List<int[]> parts = new ArrayList<>();
        int beds;
        final List<String> jobs = new ArrayList<>();

        Building(int[] part) {
            parts.add(part);
        }

        Building(List<int[]> parts) {
            this.parts.addAll(parts);
        }

        boolean contains(int x, int z) {
            for (int[] part : parts) if (inside(part, x, z)) return true;
            return false;
        }

        /** The box around all parts. */
        int[] bounds() {
            int[] b = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
            for (int[] part : parts) {
                b[0] = Math.min(b[0], part[0]);
                b[1] = Math.min(b[1], part[1]);
                b[2] = Math.max(b[2], part[2]);
                b[3] = Math.max(b[3], part[3]);
            }
            return b;
        }

        long area() {
            long area = 0;
            for (int[] part : parts) area += (long) (part[2] - part[0] + 1) * (part[3] - part[1] + 1);
            return area;
        }
    }

    private record Plot(String step, int[] box, int state, int id, boolean player, String cancel) {
    }

    /**
     * The plot the player would place: beside the road tile, its facing towards the road. A work area (field,
     * forest) has its corner "x,z" as tile, facing -1 and no road.
     */
    /** @param shift blocks a plot beside a road is moved along it */
    private record Ghost(String tile, int facing, int[] box, int[] road, byte fit, int shift) {
    }

    private record Area(String name, int[] box) {
    }

    @Nullable
    private ClaimMapView map;
    @Nullable
    private DynamicTexture overlay;
    @Nullable
    private ResourceLocation overlayId;
    /** The data the plan below was read from. */
    @Nullable
    private CompoundTag source;
    private final List<Building> buildings = new ArrayList<>();
    private final List<Plot> plots = new ArrayList<>();
    private final List<Area> areas = new ArrayList<>();
    /** Tile x, tile z, state. */
    private final List<int[]> roads = new ArrayList<>();
    /** What stands along the claim border: strips, not joined with the buildings. */
    private final List<int[]> walls = new ArrayList<>();
    /** Farmland of the players: no plot goes there. */
    private final List<int[]> fields = new ArrayList<>();
    /** Water at the surface, from the scan of the server (also where the client has no chunk loaded). */
    private final List<int[]> water = new ArrayList<>();
    /** Shifts of drawn road tiles (key like {@link RoadPlanner#key}), see {@link RoadPlanner#SHIFTS}. */
    private final Map<String, Integer> roadShifts = new HashMap<>();
    /** Road tiles the player drew (key like {@link RoadPlanner#key}). */
    private final Set<String> drawnRoads = new HashSet<>();
    /** Drawing a road: where the next stretch starts, null before the first click. */
    @Nullable
    private static long[] roadStart;
    /** The stretch the next click would draw. */
    private List<long[]> roadPreview = List.of();
    /** A drawn tile under the mouse that a right click takes away, null: none. */
    @Nullable
    private String removableRoad;
    /** An existing way under the mouse (road tool) that a right click takes away. */
    @Nullable
    private String removableWay;
    /** Tiles where a way stands already: built roads of the network and old paths. */
    private final Set<String> existingWays = new HashSet<>();
    /** The open list of buildings to place, null: closed. */
    @Nullable
    private ScrollDropDownMenu<String> placeList;
    private final List<BlockPos> bells = new ArrayList<>();
    @Nullable
    private BlockPos center;
    /** Plot size of each building the player can place (missing: no template), in the order of the server. */
    private final Map<String, int[]> plotSizes = new LinkedHashMap<>();
    /** The template a plot of the step would get: "path" and "time", for its picture. */
    private final Map<String, CompoundTag> plotTemplates = new HashMap<>();
    /** Where the mouse would place the plot, null: nowhere. */
    @Nullable
    private Ghost ghost;
    /** A plot of the player under the mouse, -1: none. */
    private int removable = -1;
    /** Building or built plot under the mouse that shift + right click takes away (null: none). */
    @Nullable
    private int[] demolishBox;
    private int demolishPlot = -1;
    /** Build area of a build under the mouse that a right click cancels (null: none). */
    @Nullable
    private String cancelArea;
    /** Order under the mouse that a right click takes back (null: none). */
    @Nullable
    private int[] undoBox;
    /** What the player ordered to be taken away. */
    private final List<int[]> demolishBoxes = new ArrayList<>();
    private static final int DEMOLISH = 0xFFFF4040;
    private static final int DEMOLISH_FILL = 0x88D03030;
    /** Max cut, max fill, tree cut, border of the plots: from the server. */
    private int[] limits = {Terraform.MAX_CUT, Terraform.MAX_FILL, 8, VillageLayout.BORDER};
    @Nullable
    private PlanGrid grid;
    @Nullable
    private byte[] fit;
    private boolean dirty;

    // what the mouse is over, found while drawing the map
    private final List<Component> hoverLines = new ArrayList<>();
    @Nullable
    private int[] probeBox;
    private int probeColor;

    @Override
    public ResourceLocation moduleId() {
        return WorkersGovernorModule.ID;
    }

    @Override
    public ResourceLocation tabId() {
        return ID;
    }

    @Override
    public Component getTitle() {
        return Component.translatableWithFallback("gui.workers.governor.plan.tab", "Plan");
    }

    @Override
    public boolean isVisible(CompoundTag data) {
        return data.contains("plan");
    }

    @Override
    public void init(GovernorTabContext ctx) {
        int x = legendX(ctx);
        // the free land is tested for the small plot only (the size buttons are gone)
        // planning: which building the player places on the map
        if (ctx.getData() != source) {
            source = ctx.getData();
            read(source.getCompound("plan"));
            grid = null;
        }
        if (planStep != null && !plotSizes.containsKey(planStep) && !ROAD_MODE.equals(planStep) && !GATE_MODE.equals(planStep)) planStep = null;
        if (!ROAD_MODE.equals(planStep)) roadStart = null;
        // the list beside the window, where there is room for it
        if (placePanel != null) panelScroll = placePanel.getScrollAmount();
        placePanel = null;
        int panelWidth = Math.min(PANEL_MAX_WIDTH, ctx.getLeft() - 8 - 12);
        if (panelWidth >= PANEL_MIN_WIDTH) {
            initPlacePanel(ctx, panelWidth);
            return;
        }
        Component label = planStep == null
                ? Component.translatableWithFallback("gui.workers.governor.plan.place_off", "Place: off")
                : Component.translatableWithFallback("gui.workers.governor.plan.place", "Place: %s", planName(planStep));
        ExtendedButton place = new ExtendedButton(x, rowY(ctx, ROWS.length - 1) + ROW + 8, LEGEND_WIDTH, 14,
                Component.literal(ctx.getFont().plainSubstrByWidth(label.getString(), LEGEND_WIDTH - 6)), b -> openPlaceList(ctx, (ExtendedButton) b));
        place.active = !plotSizes.isEmpty();
        place.setTooltip(Tooltip.create(Component.translatableWithFallback("gui.workers.governor.plan.tooltip.place",
                "Choose a building, then click beside a road on the map: the Governor builds it there when he needs it. "
                        + "Right click on your plot removes it.")));
        ctx.addWidget(place);
    }

    /**
     * The list of what can be placed, in a panel left of the Governor window: nothing, drawing a road and every
     * building with a template (with the size of its plot). As high as the window, it scrolls.
     */
    private void initPlacePanel(GovernorTabContext ctx, int panelWidth) {
        int x = ctx.getLeft() - 8 - 6 - panelWidth;
        int top = ctx.getTop() + PANEL_TITLE;
        int height = ctx.getHeight() - PANEL_TITLE;
        placePanel = new WorkersPanelList<>(x, top, panelWidth - 8, height, PANEL_ROW);
        List<PlaceEntry> entries = new ArrayList<>();
        entries.add(new PlaceEntry(ctx, ""));
        entries.add(new PlaceEntry(ctx, ROAD_MODE));
        entries.add(new PlaceEntry(ctx, GATE_MODE));
        for (String step : plotSizes.keySet()) entries.add(new PlaceEntry(ctx, step));
        placePanel.setEntries(entries);
        placePanel.setScrollAmount(panelScroll);
        ctx.addWidget(new PanelWidget(placePanel, x - 4, ctx.getTop() - 4, panelWidth + 8, ctx.getHeight() + 8,
                ctx.getFont(), Component.translatableWithFallback("gui.workers.governor.plan.place_title", "Place")));
    }

    /** One line of the place panel: what it places, the size of its plot; a click chooses it. */
    private final class PlaceEntry extends WorkersPanelList.Entry<PlaceEntry> {
        private final GovernorTabContext ctx;
        /** Empty: place nothing. */
        private final String key;

        PlaceEntry(GovernorTabContext ctx, String key) {
            this.ctx = ctx;
            this.key = key;
        }

        @Override
        protected WorkersPanelList<PlaceEntry> getList() {
            return placePanel;
        }

        @Override
        protected boolean isSelected() {
            return key.isEmpty() ? planStep == null : key.equals(planStep);
        }

        @Override
        protected void renderContent(GuiGraphics g, int index, int top, int left, int width, int height, int mouseX, int mouseY, boolean hovered, float partialTick) {
            Font font = ctx.getFont();
            Component name = key.isEmpty()
                    ? Component.translatableWithFallback("gui.workers.governor.plan.place_none", "Do not place")
                    : planName(key);
            int color = key.equals(ROAD_MODE) || key.equals(GATE_MODE) ? PLOT_PLAYER : WorkersPanelList.TEXT_COLOR;
            if (!plotSizes.containsKey(key)) {
                g.drawString(font, font.plainSubstrByWidth(name.getString(), width - 8), left + 4, top + (height - 8) / 2, color, false);
                return;
            }
            // a building: its picture at the left like in the build list, the name and the size of the plot beside it
            int x = left + 4;
            int py = top + (height - PICTURE_HEIGHT) / 2;
            g.fill(x - 1, py - 1, x + PICTURE_WIDTH + 1, py + PICTURE_HEIGHT + 1, 0xFF555555);
            g.fill(x, py, x + PICTURE_WIDTH, py + PICTURE_HEIGHT, 0xFF222222);
            CompoundTag template = plotTemplates.get(key);
            if (template != null) {
                ResourceLocation picture = TemplatePreviews.get(ctx.getClaimId(), template.getString("path"), template.getLong("time"));
                if (picture != null) {
                    RenderSystem.enableBlend();
                    RenderSystem.defaultBlendFunc();
                    g.blit(picture, x, py, PICTURE_WIDTH, PICTURE_HEIGHT, 0, 0, TemplatePreviews.WIDTH, TemplatePreviews.HEIGHT,
                            TemplatePreviews.WIDTH, TemplatePreviews.HEIGHT);
                    RenderSystem.disableBlend();
                }
            }
            int textX = x + PICTURE_WIDTH + 5;
            int textWidth = left + width - 4 - textX;
            g.drawString(font, font.plainSubstrByWidth(name.getString(), textWidth), textX, top + height / 2 - 9, color, false);
            g.drawString(font, dimsText(plotSizes.get(key)), textX, top + height / 2 + 2, WorkersPanelList.TEXT_GRAY, false);
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            if (button != 0) return false;
            planStep = key.isEmpty() ? null : key;
            ghost = null;
            roadStart = null;
            ctx.getScreen().init(Minecraft.getInstance(), ctx.getScreen().width, ctx.getScreen().height);
            return true;
        }
    }

    /** The place panel in the screen: a frame like the window's, the title, the list. */
    private static final class PanelWidget extends AbstractWidget {
        private final WorkersPanelList<?> list;
        private final Font font;
        private final Component title;

        PanelWidget(WorkersPanelList<?> list, int x, int y, int width, int height, Font font, Component title) {
            super(x, y, width, height, Component.empty());
            this.list = list;
            this.font = font;
            this.title = title;
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
            int x = getX();
            int y = getY();
            int x1 = x + width;
            int y1 = y + height;
            g.fill(x, y, x1, y1, 0xFF000000);
            g.fill(x + 1, y + 1, x1 - 1, y1 - 1, 0xFFFFFFFF);
            g.fill(x + 3, y + 3, x1 - 1, y1 - 1, 0xFF555555);
            g.fill(x + 3, y + 3, x1 - 3, y1 - 3, 0xFFC6C6C6);
            g.drawString(font, title, x + 6, y + 6, 0xFF404040, false);
            // the pictures are rendered outside of the scissor of the list, one per frame
            TemplatePreviews.bake(g);
            list.render(g, mouseX, mouseY, partialTick);
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            return list.mouseClicked(mouseX, mouseY, button);
        }

        @Override
        public boolean mouseReleased(double mouseX, double mouseY, int button) {
            return list.mouseReleased(mouseX, mouseY, button);
        }

        @Override
        public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
            return list.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }

        @Override
        public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
            return list.mouseScrolled(mouseX, mouseY, delta);
        }

        @Override
        public boolean isMouseOver(double mouseX, double mouseY) {
            return list.isMouseOver(mouseX, mouseY);
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput output) {
        }
    }

    /**
     * The list of the buildings to place: "off" and every building with a template, with the size of its plot.
     * Wider than the legend, so it opens to the left over the map.
     */
    private void openPlaceList(GovernorTabContext ctx, ExtendedButton button) {
        List<String> options = new ArrayList<>();
        options.add("");
        options.add(ROAD_MODE);
        options.add(GATE_MODE);
        options.addAll(plotSizes.keySet());
        Font font = ctx.getFont();
        int x = button.getX() + button.getWidth() - PLACE_LIST_WIDTH;
        ScrollDropDownMenu<String> menu = new ScrollDropDownMenu<>(planStep == null ? "" : planStep, x, button.getY(), PLACE_LIST_WIDTH, button.getHeight(), options,
                step -> font.plainSubstrByWidth(step.isEmpty()
                        ? Component.translatableWithFallback("gui.workers.governor.plan.place_none", "Do not place").getString()
                        : step.equals(ROAD_MODE) || step.equals(GATE_MODE) ? planName(step).getString()
                        : Component.translatableWithFallback("gui.workers.governor.plan.place_entry", "%s (%s)", planName(step), dimsText(plotSizes.get(step))).getString(),
                        PLACE_LIST_WIDTH - 16),
                step -> {
                    placeList = null;
                    planStep = step.isEmpty() ? null : step;
                    ghost = null;
                    roadStart = null;
                    ctx.getScreen().init(Minecraft.getInstance(), ctx.getScreen().width, ctx.getScreen().height);
                });
        // a click on the closed box opens the list
        menu.onMouseClick(menu.getX() + 1, menu.getY() + 1);
        placeList = menu;
    }

    /** The hint how a planned plot goes: the player's, or the Governor's (he then looks for another place). */
    /** A building under the mouse: it can be taken away, or it is already. */
    private void demolishHover(int[] box, int plotId) {
        for (int[] queued : demolishBoxes) {
            if (overlaps(queued, box)) {
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.demolish_queued", "Is being taken away")
                        .withStyle(ChatFormatting.RED));
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.demolish_undo", "Right click: keep it")
                        .withStyle(ChatFormatting.GRAY));
                undoBox = queued;
                return;
            }
        }
        demolishBox = box;
        demolishPlot = plotId;
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.demolish_hint", "Right click: take it away")
                .withStyle(ChatFormatting.GRAY));
    }

    private static Component removeHint(Plot plot) {
        return plot.player()
                ? Component.translatableWithFallback("gui.workers.governor.plan.remove", "Right click: remove your plot").withStyle(ChatFormatting.GRAY)
                : Component.translatableWithFallback("gui.workers.governor.plan.remove_governor",
                "Right click: not here (the Governor looks for another place)").withStyle(ChatFormatting.GRAY);
    }

    /** Name of a building of the plan; a workplace with its profession. */
    private static Component planName(String step) {
        String job = com.talhanation.workers.world.template.TemplateSlot.job(step);
        if (job != null) return VillagerJobPlanner.workplaceName(job);
        return switch (step) {
            case ROAD_MODE -> Component.translatableWithFallback("gui.workers.governor.plan.draw_road", "Draw a road");
            case GATE_MODE -> Component.translatableWithFallback("gui.workers.governor.plan.place_gate", "Place a gate");
            case "town_hall" -> Component.translatableWithFallback("gui.workers.governor.step." + step, "Town hall");
            case "storage" -> Component.translatableWithFallback("gui.workers.governor.step." + step, "Storage");
            case "villager_house_small", "villager_house_medium", "villager_house_large" -> WorkersGovernorTab.stepName(step);
            default -> Component.translatable("gui.workers.governor.step." + step);
        };
    }

    @Override
    public void onClose() {
        TemplatePreviews.clear();
        if (map != null) map.close();
        map = null;
        if (overlayId != null) Minecraft.getInstance().getTextureManager().release(overlayId);
        overlay = null;
        overlayId = null;
        source = null;
        grid = null;
        fit = null;
        ghost = null;
        placeList = null;
    }

    // ------------------------------------------------------------------ data

    /** Reads the plan of a new snapshot, the ground once per snapshot, the test once per size. */
    private void update(GovernorTabContext ctx) {
        if (ctx.getData() != source) {
            source = ctx.getData();
            read(source.getCompound("plan"));
            grid = null;
        }
        if (grid == null) {
            if (Minecraft.getInstance().level == null || ctx.getClaimChunks().isEmpty()) return;
            grid = PlanGrid.read(Minecraft.getInstance().level, ctx.getClaimChunks(), takenBoxes(), roadTiles());
            fit = null;
        }
        if (fit == null) {
            fit = grid.fit(VillageLayout.PLOT_SIZES[size], limits);
            dirty = true;
        }
        if (dirty) drawOverlay();
    }

    private void read(CompoundTag plan) {
        buildings.clear();
        plots.clear();
        areas.clear();
        roads.clear();
        bells.clear();
        walls.clear();
        walls.addAll(boxes(plan.getIntArray("walls")));
        fields.clear();
        fields.addAll(boxes(plan.getIntArray("fields")));
        water.clear();
        water.addAll(boxes(plan.getIntArray("water")));
        drawnRoads.clear();
        int[] drawn = plan.getIntArray("playerRoads");
        for (int i = 0; i + 1 < drawn.length; i += 2) drawnRoads.add(RoadPlanner.key(new long[]{drawn[i], drawn[i + 1]}));
        center = plan.contains("center") ? BlockPos.of(plan.getLong("center")) : null;
        int[] l = plan.getIntArray("limits");
        if (l.length == 4) limits = l;

        roadShifts.clear();
        int[] rs = plan.getIntArray("roadShifts");
        for (int i = 0; i + 2 < rs.length; i += 3) roadShifts.put(RoadPlanner.key(new long[]{rs[i], rs[i + 1]}), rs[i + 2]);
        int[] r = plan.getIntArray("roads");
        // tile x, tile z, state, shift
        for (int i = 0; i + 2 < r.length; i += 3) {
            roads.add(new int[]{r[i], r[i + 1], r[i + 2], roadShifts.getOrDefault(RoadPlanner.key(new long[]{r[i], r[i + 1]}), 0)});
        }
        existingWays.clear();
        for (int i = 0; i + 2 < r.length; i += 3) {
            if (r[i + 2] == GovernorPlan.ROAD_BUILT || r[i + 2] == GovernorPlan.ROAD_UPGRADE) {
                existingWays.add(RoadPlanner.key(new long[]{r[i], r[i + 1]}));
            }
        }
        gates.clear();
        int[] g = plan.getIntArray("gates");
        for (int i = 0; i + 3 < g.length; i += 4) gates.add(new int[]{g[i], g[i + 1], g[i + 2], g[i + 3]});
        int[] oldPaths = plan.getIntArray("paths");
        for (int i = 0; i + 1 < oldPaths.length; i += 2) existingWays.add(RoadPlanner.key(new long[]{oldPaths[i], oldPaths[i + 1]}));
        demolishBoxes.clear();
        demolishBoxes.addAll(boxes(plan.getIntArray("demolish")));

        ListTag plotList = plan.getList("plots", Tag.TAG_COMPOUND);
        for (int i = 0; i < plotList.size(); i++) {
            CompoundTag p = plotList.getCompound(i);
            int[] box = p.getIntArray("box");
            if (box.length == 4) plots.add(new Plot(p.getString("step"), box, p.getInt("state"), p.getInt("id"), p.getBoolean("player"), p.getString("cancel")));
        }
        plotSizes.clear();
        CompoundTag sizes = plan.getCompound("plotDims");
        ListTag order = plan.getList("plannable", Tag.TAG_STRING);
        for (int i = 0; i < order.size(); i++) {
            String step = order.getString(i);
            int[] dims = sizes.getIntArray(step);
            if (dims.length == 2 && dims[0] > 0 && dims[1] > 0) plotSizes.put(step, dims);
        }
        plotTemplates.clear();
        CompoundTag templates = plan.getCompound("plotTemplates");
        for (String step : templates.getAllKeys()) plotTemplates.put(step, templates.getCompound(step));
        ListTag areaList = plan.getList("areas", Tag.TAG_COMPOUND);
        for (int i = 0; i < areaList.size(); i++) {
            CompoundTag a = areaList.getCompound(i);
            int[] box = a.getIntArray("box");
            if (box.length == 4) areas.add(new Area(a.getString("name"), box));
        }

        // the pieces of a generated village are known exactly: each one is a building of its own
        List<int[]> houses = boxes(plan.getIntArray("houses"));
        for (int[] house : houses) buildings.add(new Building(house));
        // the rest as the scan found it, without what lies in a village piece: the rectangles that touch are one building
        List<int[]> found = new ArrayList<>();
        for (int[] box : boxes(plan.getIntArray("built"))) {
            boolean inHouse = false;
            for (int[] house : houses) if (overlaps(box, house)) inHouse = true;
            if (!inHouse) found.add(box);
        }
        for (List<int[]> group : touching(found)) buildings.add(new Building(group));

        // what the villagers use in them
        int[] pois = plan.getIntArray("pois");
        ListTag jobs = plan.getList("jobs", Tag.TAG_STRING);
        int job = 0;
        for (int i = 0; i + 2 < pois.length; i += 3) {
            int x = pois[i];
            int z = pois[i + 1];
            int kind = pois[i + 2];
            if (kind == GovernorPlan.POI_BELL) {
                bells.add(new BlockPos(x, 0, z));
                continue;
            }
            String profession = kind == GovernorPlan.POI_JOB && job < jobs.size() ? jobs.getString(job++) : null;
            Building building = buildingAt(x, z);
            if (building == null) continue;
            if (kind == GovernorPlan.POI_HOME) building.beds++;
            else if (profession != null && !building.jobs.contains(profession)) building.jobs.add(profession);
        }
    }

    private static List<int[]> boxes(int[] b) {
        List<int[]> boxes = new ArrayList<>();
        for (int i = 0; i + 3 < b.length; i += 4) boxes.add(new int[]{b[i], b[i + 1], b[i + 2], b[i + 3]});
        return boxes;
    }

    private static boolean overlaps(int[] a, int[] c) {
        return a[0] <= c[2] && c[0] <= a[2] && a[1] <= c[3] && c[1] <= a[3];
    }

    /** Two rectangles share an edge (side by side, also across a chunk border): parts of one building. */
    private static boolean touch(int[] a, int[] c) {
        boolean zOverlap = a[1] <= c[3] && c[1] <= a[3];
        boolean xOverlap = a[0] <= c[2] && c[0] <= a[2];
        if (zOverlap && (a[2] + 1 == c[0] || c[2] + 1 == a[0])) return true;
        return xOverlap && (a[3] + 1 == c[1] || c[3] + 1 == a[1]) || zOverlap && xOverlap;
    }

    /** The rectangles grouped by touching: each group one building. The groups keep their rectangles, no box around. */
    private static List<List<int[]>> touching(List<int[]> rects) {
        int n = rects.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (!touch(rects.get(i), rects.get(j))) continue;
                int a = root(parent, i);
                int b = root(parent, j);
                if (a != b) parent[a] = b;
            }
        }
        Map<Integer, List<int[]>> groups = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) groups.computeIfAbsent(root(parent, i), k -> new ArrayList<>()).add(rects.get(i));
        return new ArrayList<>(groups.values());
    }

    private static int root(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    /** What a plot keeps distance to, like the layout: buildings and work areas the spacing, other plots twice. */
    private List<int[]> takenBoxes() {
        List<int[]> list = new ArrayList<>();
        for (Building building : buildings) for (int[] part : building.parts) list.add(grow(part, VillageLayout.PLOT_SPACING));
        for (Area area : areas) list.add(grow(area.box, VillageLayout.PLOT_SPACING));
        for (Plot plot : plots) list.add(grow(plot.box, 2 * VillageLayout.PLOT_SPACING));
        list.addAll(walls);
        list.addAll(fields);
        return list;
    }

    private List<int[]> roadTiles() {
        List<int[]> list = new ArrayList<>();
        for (int[] road : roads) list.add(new int[]{road[0], road[1], road[3]});
        return list;
    }

    private static int[] grow(int[] box, int by) {
        return new int[]{box[0] - by, box[1] - by, box[2] + by, box[3] + by};
    }

    private static boolean inside(int[] box, int x, int z) {
        return x >= box[0] && x <= box[2] && z >= box[1] && z <= box[3];
    }

    @Nullable
    /** The smallest building at the place: village pieces may lie in each other. */
    private Building buildingAt(int x, int z) {
        Building best = null;
        long bestSize = Long.MAX_VALUE;
        for (Building building : buildings) {
            if (!building.contains(x, z)) continue;
            long size = building.area();
            if (size < bestSize) {
                best = building;
                bestSize = size;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ overlay texture

    /** Draws all layers into one texture, one pixel per block, laid over the terrain of the map. */
    private void drawOverlay() {
        dirty = false;
        if (grid == null || fit == null) return;
        NativeImage image = overlay != null ? overlay.getPixels() : null;
        if (image == null || image.getWidth() != grid.width || image.getHeight() != grid.depth) {
            if (overlayId != null) Minecraft.getInstance().getTextureManager().release(overlayId);
            overlay = new DynamicTexture(grid.width, grid.depth, true);
            overlayId = Minecraft.getInstance().getTextureManager().register("workers_plan", overlay);
            image = overlay.getPixels();
            if (image == null) return;
        }
        image.fillRect(0, 0, grid.width, grid.depth, 0);

        if (!hidden.contains(Layer.FIT)) {
            for (int i = 0; i < fit.length; i++) {
                byte kind = grid.kind[i];
                if ((kind != PlanGrid.GROUND && kind != PlanGrid.PATH) || grid.taken[i]) continue;
                int color = fit[i] == PlanGrid.FIT_FLAT ? FLAT : fit[i] == PlanGrid.FIT_SHAPE ? SHAPE : NONE;
                image.setPixelRGBA(i % grid.width, i / grid.width, abgr(color));
            }
        }
        if (!hidden.contains(Layer.WATER)) {
            // the scan of the server, and what the client sees itself (the scan may be older)
            for (int[] box : water) fill(image, box, WATER, 0);
            for (int i = 0; i < grid.kind.length; i++) {
                if (grid.kind[i] == PlanGrid.WATER) image.setPixelRGBA(i % grid.width, i / grid.width, abgr(WATER));
            }
        }
        if (!hidden.contains(Layer.BUILDINGS)) {
            for (int[] wall : walls) fill(image, wall, WALL, 0);
            for (Building building : buildings) for (int[] part : building.parts) fill(image, part, colorOf(building), 0);
        }
        if (!hidden.contains(Layer.ROADS)) {
            for (int[] road : roads) {
                int[] box = tileBox(road);
                switch (road[2]) {
                    case GovernorPlan.ROAD_BUILT -> fill(image, box, ROAD, 0);
                    case GovernorPlan.ROAD_BUILDING -> fill(image, box, ROAD_BUILDING, 0);
                    case GovernorPlan.ROAD_UPGRADE -> fill(image, box, ROAD_PATH, 0);
                    // a way the player drew: in his colour until it is built
                    default -> fill(image, box, drawnRoads.contains(RoadPlanner.key(new long[]{road[0], road[1]})) ? PLOT_PLAYER : ROAD_PLANNED, 2);
                }
            }
        }
        if (!hidden.contains(Layer.PLOTS)) {
            for (Plot plot : plots) {
                if (plot.state() == VillageLayout.BUILT) fill(image, plot.box(), PLOT_BUILT, 0);
                if (plot.state() == VillageLayout.SHAPING) fill(image, plot.box(), PLOT_SHAPING, 4);
                outline(image, plot.box(), plot.state() == VillageLayout.SHAPING ? PLOT_SHAPING : plot.player() ? PLOT_PLAYER : PLOT);
            }
        }
        if (!hidden.contains(Layer.AREAS)) {
            for (Area area : areas) outline(image, area.box(), AREA);
        }
        overlay.upload();
    }

    private static int colorOf(Building building) {
        return !building.jobs.isEmpty() ? WORK : building.beds > 0 ? HOME : BUILDING;
    }

    /** Fills a box; with a pattern every n-th diagonal only (planned roads dashed, shaping striped). */
    private void fill(NativeImage image, int[] box, int color, int pattern) {
        for (int x = box[0]; x <= box[2]; x++) {
            for (int z = box[1]; z <= box[3]; z++) {
                if (pattern > 0 && Math.floorMod(x + z, pattern * 2) >= pattern / 2 + 1) continue;
                set(image, x, z, color);
            }
        }
    }

    private void outline(NativeImage image, int[] box, int color) {
        for (int x = box[0]; x <= box[2]; x++) {
            set(image, x, box[1], color);
            set(image, x, box[3], color);
        }
        for (int z = box[1]; z <= box[3]; z++) {
            set(image, box[0], z, color);
            set(image, box[2], z, color);
        }
    }

    private void set(NativeImage image, int x, int z, int color) {
        if (grid != null && grid.contains(x, z)) image.setPixelRGBA(x - grid.minX, z - grid.minZ, abgr(color));
    }

    /** NativeImage keeps the colour as ABGR. */
    private static int abgr(int argb) {
        return (argb & 0xFF00FF00) | ((argb >> 16) & 0xFF) | ((argb & 0xFF) << 16);
    }

    // ------------------------------------------------------------------ rendering

    private static int mapSize(GovernorTabContext ctx) {
        return Math.min(ctx.getHeight(), ctx.getWidth() - LEGEND_WIDTH - LEGEND_GAP);
    }

    private static int legendX(GovernorTabContext ctx) {
        return ctx.getLeft() + mapSize(ctx) + LEGEND_GAP;
    }

    /** Top of a legend row: a small gap between the layers. */
    private static int rowY(GovernorTabContext ctx, int row) {
        int y = ctx.getTop() + 2;
        for (int i = 1; i <= row; i++) y += ROW + (ROWS[i].layer() != ROWS[i - 1].layer() ? 4 : 0);
        return y;
    }

    @Override
    public void render(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        update(ctx);
        hoverLines.clear();
        probeBox = null;
        ghost = null;
        removable = -1;
        demolishBox = null;
        demolishPlot = -1;
        cancelArea = null;
        undoBox = null;
        int mapSize = mapSize(ctx);
        if (map == null) map = new ClaimMapView();
        map.render(g, ctx.getFont(), ctx.getLeft(), ctx.getTop(), mapSize, mapSize, ctx.getClaimChunks(), List.of(),
                (graphics, frame) -> renderOverlay(graphics, ctx, frame, mouseX, mouseY), mouseX, mouseY);
        renderLegend(g, ctx, mouseX, mouseY);
        if (placeList != null) {
            // the list lies above everything; it closes when the mouse leaves it
            if (!placeList.isMouseOver(mouseX, mouseY)) placeList = null;
            else {
                placeList.renderWidget(g, mouseX, mouseY, 0);
                return;
            }
        }
        if (!hoverLines.isEmpty()) g.renderComponentTooltip(ctx.getFont(), hoverLines, mouseX, mouseY);
    }

    private void renderOverlay(GuiGraphics g, GovernorTabContext ctx, ClaimMapView.Frame frame, int mouseX, int mouseY) {
        if (overlayId != null && grid != null) {
            g.pose().pushPose();
            g.pose().translate(frame.screenX(grid.minX), frame.screenZ(grid.minZ), 0);
            g.pose().scale((float) frame.scale(), (float) frame.scale(), 1F);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            g.blit(overlayId, 0, 0, 0, 0, grid.width, grid.depth, grid.width, grid.depth);
            RenderSystem.disableBlend();
            g.pose().popPose();
        }
        if (center != null) marker(g, frame, center.getX(), center.getZ());
        for (BlockPos bell : bells) marker(g, frame, bell.getX(), bell.getZ());
        // the gates of the wall: the strip along the border
        for (int[] gate : gates) {
            int[] box = gateBox(gate[0], gate[1], Direction.from2DDataValue(gate[2]));
            screenOutline(g, frame, box, gate[3] == 1 ? GATE_PLAYER : GATE_AUTO);
        }
        // ordered to be taken away: red, like a building in work is orange
        for (int[] box : demolishBoxes) {
            int x0 = (int) Math.round(frame.screenX(box[0]));
            int z0 = (int) Math.round(frame.screenZ(box[1]));
            int x1 = (int) Math.round(frame.screenX(box[2] + 1));
            int z1 = (int) Math.round(frame.screenZ(box[3] + 1));
            g.fill(x0, z0, Math.max(x0 + 1, x1), Math.max(z0 + 1, z1), DEMOLISH_FILL);
            screenOutline(g, frame, box, DEMOLISH);
        }

        int mapSize = mapSize(ctx);
        if (mouseX < ctx.getLeft() || mouseX >= ctx.getLeft() + mapSize || mouseY < ctx.getTop() || mouseY >= ctx.getTop() + mapSize) return;
        int x = frame.blockX(mouseX);
        int z = frame.blockZ(mouseY);
        if (!frame.contains(x, z)) return;
        if (GATE_MODE.equals(planStep)) {
            gateHover(ctx, x, z);
            if (hoverGate != null) {
                Object[] parsed = parseGateKey(hoverGate);
                if (parsed != null) {
                    int[] box = gateBox(((ChunkPos) parsed[0]).x, ((ChunkPos) parsed[0]).z, (Direction) parsed[1]);
                    screenOutline(g, frame, box, hoverGateExists ? NONE | 0xFF000000 : 0xFF000000 | FLAT);
                }
            }
            return;
        }
        if (ROAD_MODE.equals(planStep)) {
            roadHover(x, z);
            for (long[] tile : roadPreview) screenOutline(g, frame, RoadPlanner.box(tile), 0xFF000000 | PLOT_PLAYER);
            return;
        }
        if (planStep != null) {
            planHover(x, z);
            if (ghost != null) {
                int color = 0xFF000000 | (ghost.fit() == PlanGrid.FIT_FLAT ? FLAT : ghost.fit() == PlanGrid.FIT_SHAPE ? SHAPE : NONE);
                screenOutline(g, frame, ghost.box(), color);
                if (ghost.road() != null) screenOutline(g, frame, ghost.road(), color);
            }
            return;
        }
        hover(ctx, x, z);
        if (probeBox != null) {
            int x0 = (int) Math.round(frame.screenX(probeBox[0]));
            int z0 = (int) Math.round(frame.screenZ(probeBox[1]));
            int x1 = (int) Math.round(frame.screenX(probeBox[2] + 1));
            int z1 = (int) Math.round(frame.screenZ(probeBox[3] + 1));
            g.renderOutline(x0, z0, x1 - x0, z1 - z0, probeColor);
        }
    }

    private static void screenOutline(GuiGraphics g, ClaimMapView.Frame frame, int[] box, int color) {
        int x0 = (int) Math.round(frame.screenX(box[0]));
        int z0 = (int) Math.round(frame.screenZ(box[1]));
        int x1 = (int) Math.round(frame.screenX(box[2] + 1));
        int z1 = (int) Math.round(frame.screenZ(box[3] + 1));
        g.renderOutline(x0, z0, Math.max(1, x1 - x0), Math.max(1, z1 - z0), color);
    }

    /** The strip of a gate on the map: the chunk side along the border, a few blocks deep. */
    private static int[] gateBox(int cx, int cz, Direction side) {
        int minX = cx << 4;
        int minZ = cz << 4;
        int maxX = minX + 15;
        int maxZ = minZ + 15;
        switch (side) {
            case NORTH -> maxZ = minZ + 3;
            case SOUTH -> minZ = maxZ - 3;
            case WEST -> maxX = minX + 3;
            default -> minX = maxX - 3;
        }
        return new int[]{minX, minZ, maxX, maxZ};
    }

    @Nullable
    private static Object[] parseGateKey(String key) {
        int colon = key.indexOf(':');
        if (colon <= 0) return null;
        try {
            Direction side = Direction.byName(key.substring(colon + 1));
            if (side == null) return null;
            return new Object[]{new ChunkPos(Long.parseLong(key.substring(0, colon))), side};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Placing gates: the border side of the claim nearest to the mouse (within a few blocks of it), with a hint
     * what a click does there.
     */
    private void gateHover(GovernorTabContext ctx, int x, int z) {
        hoverGate = null;
        hoverGateExists = false;
        hoverGateAuto = false;
        hoverLines.add(planName(GATE_MODE));
        // the chunk under the mouse, or, just outside the claim, the claimed chunk beside it: on the map the
        // border is a thin line, the whole border chunk counts
        ChunkPos chunk = new ChunkPos(x >> 4, z >> 4);
        Direction best = null;
        if (ctx.getClaimChunks().contains(chunk)) {
            int bestDistance = Integer.MAX_VALUE;
            for (Direction side : Direction.Plane.HORIZONTAL) {
                if (ctx.getClaimChunks().contains(new ChunkPos(chunk.x + side.getStepX(), chunk.z + side.getStepZ()))) continue;
                int distance = borderDistance(chunk, side, x, z);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = side;
                }
            }
        } else {
            int bestDistance = 9;
            ChunkPos inside = null;
            for (Direction side : Direction.Plane.HORIZONTAL) {
                ChunkPos next = new ChunkPos(chunk.x + side.getStepX(), chunk.z + side.getStepZ());
                if (!ctx.getClaimChunks().contains(next)) continue;
                // the side of the claimed chunk that faces the mouse
                Direction facing = side.getOpposite();
                int distance = -borderDistance(next, facing, x, z);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = facing;
                    inside = next;
                }
            }
            if (inside != null) chunk = inside;
        }
        if (best == null) {
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.gate_border", "Point at the border of the claim (the wall)")
                    .withStyle(ChatFormatting.GRAY));
            return;
        }
        hoverGate = chunk.toLong() + ":" + best;
        for (int[] gate : gates) {
            if (gate[0] == chunk.x && gate[1] == chunk.z && gate[2] == best.get2DDataValue()) {
                hoverGateExists = true;
                hoverGateAuto = gate[3] == 0;
            }
        }
        if (hoverGateAuto) hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.gate_keep",
                "Click: keep the Governor's gate here").withStyle(ChatFormatting.GRAY));
        hoverLines.add((hoverGateExists
                ? Component.translatableWithFallback("gui.workers.governor.plan.gate_remove", "Right click: take the gate away (wall again)")
                : Component.translatableWithFallback("gui.workers.governor.plan.gate_place", "Click: a gate here"))
                .withStyle(ChatFormatting.GRAY));
    }

    /** Blocks from (x, z) to the outer edge of the chunk on that side, negative outside of the chunk. */
    private static int borderDistance(ChunkPos chunk, Direction side, int x, int z) {
        return switch (side) {
            case NORTH -> z - chunk.getMinBlockZ();
            case SOUTH -> chunk.getMaxBlockZ() - z;
            case WEST -> x - chunk.getMinBlockX();
            default -> chunk.getMaxBlockX() - x;
        };
    }

    /** A road tile on the map: minX, minZ, maxX, maxZ. */
    private static int[] tileBox(long tx, long tz) {
        int x = (int) tx * RoadPlanner.TILE;
        int z = (int) tz * RoadPlanner.TILE;
        return new int[]{x, z, x + RoadPlanner.TILE - 1, z + RoadPlanner.TILE - 1};
    }

    /** A road of the plan ({tile x, tile z, state, shift}) as the tile with its shift. */
    private static long[] roadTile(int[] road) {
        return road.length > 3 && road[3] != 0 ? new long[]{road[0], road[1], road[3]} : new long[]{road[0], road[1]};
    }

    /** The blocks of a road of the plan. */
    private static int[] tileBox(int[] road) {
        return RoadPlanner.box(roadTile(road));
    }

    /** Key of the road tile (of the network, or an old path) whose blocks hold this block, null: none. */
    @Nullable
    private String roadKeyAt(int x, int z) {
        for (int[] road : roads) if (inside(tileBox(road), x, z)) return RoadPlanner.key(new long[]{road[0], road[1]});
        String key = RoadPlanner.key(RoadPlanner.tileOf(x, z));
        return existingWays.contains(key) ? key : null;
    }

    /**
     * Drawing a road: the stretch from the last click to the tile under the mouse, or the tile where it starts.
     * A drawn tile under the mouse can be taken away.
     */
    private void roadHover(int x, int z) {
        roadPreview = List.of();
        removableRoad = null;
        removableWay = null;
        // the road starts with its north west block under the mouse: to the block, one block off the grid if so
        long[] tile = RoadPlanner.tileAt(x, z);
        hoverLines.add(planName(ROAD_MODE));
        if (roadStart == null) {
            roadPreview = List.of(tile);
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.road_start", "Click: start of the road").withStyle(ChatFormatting.GRAY));
            String under = roadKeyAt(x, z);
            String key = under != null ? under : RoadPlanner.key(tile);
            int[] box = RoadPlanner.box(tile);
            boolean queued = demolishBoxes.stream().anyMatch(q -> overlaps(q, box));
            if (queued) {
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.demolish_queued", "Is being taken away").withStyle(ChatFormatting.RED));
            } else if (existingWays.contains(key)) {
                // a way stands there: the builders dig it out and put dirt there
                removableWay = key;
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.way_remove",
                        "Right click: take this way away (dirt again)").withStyle(ChatFormatting.GRAY));
            } else if (drawnRoads.contains(key)) {
                removableRoad = key;
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.road_remove", "Right click: take this piece away").withStyle(ChatFormatting.GRAY));
            }
            return;
        }
        // the whole stretch lies on the line of its start (the same shift)
        int shift = RoadPlanner.shift(roadStart);
        long[] end = RoadPlanner.tileOf(x - (shift & 1), z - ((shift >> 1) & 1));
        List<long[]> stretch = new ArrayList<>();
        for (long[] t : line(roadStart, end)) stretch.add(shift == 0 ? t : new long[]{t[0], t[1], shift});
        roadPreview = stretch;
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.road_length", "%s blocks", roadPreview.size() * RoadPlanner.TILE).withStyle(ChatFormatting.GRAY));
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.road_next", "Click: draw to here, right click: stop").withStyle(ChatFormatting.GRAY));
    }

    /**
     * The tiles from one tile to another, side by side (no diagonal steps, the road stays walkable): along the
     * straight line between them, a step on the axis that is behind.
     */
    private static List<long[]> line(long[] from, long[] to) {
        List<long[]> tiles = new ArrayList<>();
        long dx = to[0] - from[0];
        long dz = to[1] - from[1];
        long stepX = Long.signum(dx);
        long stepZ = Long.signum(dz);
        long ax = Math.abs(dx);
        long az = Math.abs(dz);
        long x = from[0];
        long z = from[1];
        long doneX = 0;
        long doneZ = 0;
        tiles.add(new long[]{x, z});
        while ((doneX < ax || doneZ < az) && tiles.size() < MAX_DRAWN) {
            // the axis whose share of the way is smaller goes next
            if (doneZ >= az || (doneX < ax && (doneX + 1) * az <= (doneZ + 1) * ax)) {
                x += stepX;
                doneX++;
            } else {
                z += stepZ;
                doneZ++;
            }
            tiles.add(new long[]{x, z});
        }
        return tiles;
    }

    /**
     * Planning: a plot of the player under the mouse can be removed; else the plot of the chosen building beside
     * the road whose side the mouse is on, tested like the server does it.
     */
    private void planHover(int x, int z) {
        String step = planStep;
        if (step == null) return;
        for (Plot plot : plots) {
            if (!inside(plot.box(), x, z)) continue;
            hoverLines.add(planName(plot.step()));
            hoverLines.add(plotState(plot.state()).copy().withStyle(ChatFormatting.GRAY));
            if (plot.state() == VillageLayout.RESERVED) {
                removable = plot.id();
                hoverLines.add(removeHint(plot));
            }
            return;
        }
        int[] dims = plotSizes.get(step);
        if (dims == null) return;
        int blocks = Math.max(dims[0], dims[1]);
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.place_dims", "%1$s (%2$s x %3$s)", planName(step), dims[0], dims[1]));
        if (grid == null) return;
        if (VillageLayout.areaSize(step) > 0) {
            areaHover(step, x, z, blocks);
            return;
        }
        // the fisher needs no road: he snaps to the coast
        if (VillageLayout.isCoastal(step)) {
            coastHover(x, z, dims);
            return;
        }

        // the road tile whose plot on this side lies under the mouse, the nearest one
        int tx = Math.floorDiv(x, RoadPlanner.TILE);
        int tz = Math.floorDiv(z, RoadPlanner.TILE);
        int reach = blocks / RoadPlanner.TILE + 3;
        int[] bestRoad = null;
        net.minecraft.core.Direction bestFacing = null;
        int[] bestBox = null;
        int bestShift = 0;
        double bestDistance = Double.MAX_VALUE;
        for (int[] road : roads) {
            if (Math.abs(road[0] - tx) > reach || Math.abs(road[1] - tz) > reach) continue;
            for (net.minecraft.core.Direction facing : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                // width along the road, depth away from it: turned with the side of the road
                long[] roadTile = roadTile(road);
                int[] plain = VillageLayout.rect(roadTile, facing, dims[0], dims[1]);
                // along the road the building follows the mouse to the block (at most MAX_SHIFT from the tile)
                net.minecraft.core.Direction right = facing.getClockWise();
                int along = right.getStepX() != 0 ? x : z;
                int middleAlong = right.getStepX() != 0 ? (plain[0] + plain[2]) / 2 : (plain[1] + plain[3]) / 2;
                int sign = right.getStepX() + right.getStepZ();
                int shift = Math.max(-VillageLayout.MAX_SHIFT, Math.min(VillageLayout.MAX_SHIFT, (along - middleAlong) * sign));
                int[] box = VillageLayout.rect(roadTile, facing, dims[0], dims[1], RoadPlanner.TILE, shift);
                if (!inside(box, x, z) && !inside(plain, x, z)) continue;
                int[] roadBox = RoadPlanner.box(roadTile);
                double dx = (roadBox[0] + roadBox[2]) / 2.0 - x;
                double dz = (roadBox[1] + roadBox[3]) / 2.0 - z;
                double distance = dx * dx + dz * dz;
                if (distance >= bestDistance) continue;
                bestDistance = distance;
                bestRoad = road;
                bestFacing = facing;
                bestBox = box;
                bestShift = shift;
            }
        }
        if (bestBox == null) {
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.place_road", "Point beside a road").withStyle(ChatFormatting.GRAY));
            return;
        }
        PlanGrid.Probe probe = grid.probe(bestBox[0], bestBox[1], bestBox[2], bestBox[3], limits);
        // the fisher stands at the water, like the server checks it
        if (probe.fit() != PlanGrid.FIT_NONE && step.equals(ProductionStep.FISHER.getKey())
                && !grid.waterNear(bestBox[0], bestBox[1], bestBox[2], bestBox[3], VillageLayout.FISHER_WATER_REACH)) {
            probe = new PlanGrid.Probe(PlanGrid.FIT_NONE, "no_water", 0, 0);
        }
        int[] roadBox = tileBox(bestRoad);
        ghost = new Ghost(RoadPlanner.key(new long[]{bestRoad[0], bestRoad[1]}), bestFacing.get2DDataValue(), bestBox, roadBox, probe.fit(), bestShift);
        ChatFormatting color = probe.fit() == PlanGrid.FIT_FLAT ? ChatFormatting.GREEN : probe.fit() == PlanGrid.FIT_SHAPE ? ChatFormatting.GOLD : ChatFormatting.RED;
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.result." + probe.reason(), resultFallback(probe.reason()),
                probe.cut(), probe.fill()).withStyle(color));
        if (probe.fit() != PlanGrid.FIT_NONE) {
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.place_click", "Click: plan it here").withStyle(ChatFormatting.GRAY));
        }
    }

    /** Blocks the fisher is moved at most from the mouse to find the shore. */
    private static final int COAST_SNAP = 8;

    /**
     * The fisher at the coast: the plot nearest to the mouse, half on the land (the front with the door) and half
     * over the water (the back), like the templates are made. No road needed.
     */
    private void coastHover(int x, int z, int[] dims) {
        int[] best = null;
        net.minecraft.core.Direction bestFacing = null;
        PlanGrid.Probe bestProbe = null;
        int bestShift = Integer.MAX_VALUE;
        for (net.minecraft.core.Direction facing : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            net.minecraft.core.Direction back = facing.getOpposite();
            boolean alongX = facing.getAxis() == net.minecraft.core.Direction.Axis.X;
            int sx = alongX ? dims[1] : dims[0];
            int sz = alongX ? dims[0] : dims[1];
            int x0 = x - sx / 2;
            int z0 = z - sz / 2;
            search:
            for (int shift = 0; shift <= COAST_SNAP && shift < bestShift; shift++) {
                for (int sign = 1; sign >= -1; sign -= 2) {
                    if (shift == 0 && sign < 0) continue;
                    int bx = x0 + back.getStepX() * shift * sign;
                    int bz = z0 + back.getStepZ() * shift * sign;
                    int[] box = {bx, bz, bx + sx - 1, bz + sz - 1};
                    int[][] halves = VillageLayout.coastSplit(box, facing);
                    if (waterShare(halves[1]) < VillageLayout.COAST_WATER_SHARE) continue;
                    PlanGrid.Probe probe = grid.probe(halves[0][0], halves[0][1], halves[0][2], halves[0][3], limits);
                    if (probe.fit() == PlanGrid.FIT_NONE) continue;
                    best = box;
                    bestFacing = facing;
                    bestProbe = probe;
                    bestShift = shift;
                    break search;
                }
            }
        }
        if (best == null) {
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.place_coast", "Point at the shore: the fisher stands half on the land, half over the water")
                    .withStyle(ChatFormatting.GRAY));
            return;
        }
        ghost = new Ghost(best[0] + "," + best[1], bestFacing.get2DDataValue(), best, null, bestProbe.fit(), 0);
        ChatFormatting color = bestProbe.fit() == PlanGrid.FIT_FLAT ? ChatFormatting.GREEN : ChatFormatting.GOLD;
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.result." + bestProbe.reason(), resultFallback(bestProbe.reason()),
                bestProbe.cut(), bestProbe.fill()).withStyle(color));
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.place_click", "Click: plan it here").withStyle(ChatFormatting.GRAY));
    }

    /** Share of the columns of the box with water (as the client sees them). */
    private double waterShare(int[] box) {
        int water = 0;
        int all = 0;
        for (int x = box[0]; x <= box[2]; x++) {
            for (int z = box[1]; z <= box[3]; z++) {
                all++;
                if (grid.contains(x, z) && grid.kind[grid.index(x, z)] == PlanGrid.WATER) water++;
            }
        }
        return all == 0 ? 0 : (double) water / all;
    }

    /** "11×7": width along the road times depth. */
    private static String dimsText(int[] dims) {
        return dims[0] + "\u00d7" + dims[1];
    }

    /** A field or forest area the player plans: anywhere, centered on the mouse, tested like the hover does. */
    private void areaHover(String step, int x, int z, int blocks) {
        int x0 = x - blocks / 2;
        int z0 = z - blocks / 2;
        int[] box = {x0, z0, x0 + blocks - 1, z0 + blocks - 1};
        boolean field = step.equals(ProductionStep.FARM.getKey());
        PlanGrid.Probe probe = field ? grid.probeField(box[0], box[1], box[2], box[3]) : grid.probeForest(box[0], box[1], box[2], box[3]);
        byte fit = probe.fit();
        // a forest without trees is fine for the player: the lumberjack plants saplings
        if (!field && probe.reason().equals("few_trees")) fit = PlanGrid.FIT_SHAPE;
        ghost = new Ghost(x0 + "," + z0, -1, box, null, fit, 0);
        ChatFormatting color = fit == PlanGrid.FIT_FLAT ? ChatFormatting.GREEN : fit == PlanGrid.FIT_SHAPE ? ChatFormatting.GOLD : ChatFormatting.RED;
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.result." + probe.reason(), resultFallback(probe.reason()), probe.cut())
                .withStyle(color));
        if (!field && probe.reason().equals("few_trees")) {
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.plant", "The lumberjack plants saplings there").withStyle(ChatFormatting.GRAY));
        }
        if (fit != PlanGrid.FIT_NONE) {
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.place_click", "Click: plan it here").withStyle(ChatFormatting.GRAY));
        }
    }

    private static void marker(GuiGraphics g, ClaimMapView.Frame frame, int x, int z) {
        int sx = (int) Math.floor(frame.screenX(x + 0.5D));
        int sz = (int) Math.floor(frame.screenZ(z + 0.5D));
        g.fill(sx - 2, sz - 2, sx + 3, sz + 3, 0xFF000000);
        g.fill(sx - 1, sz - 1, sx + 2, sz + 2, BELL);
    }

    /** Tooltip of what lies under the mouse; over free land the test of a plot of the chosen size. */
    private void hover(GovernorTabContext ctx, int x, int z) {
        if (!hidden.contains(Layer.PLOTS)) {
            for (Plot plot : plots) {
                if (!inside(plot.box(), x, z)) continue;
                hoverLines.add(planName(plot.step()));
                hoverLines.add(plotState(plot.state()).copy().withStyle(ChatFormatting.GRAY));
                if (plot.player()) hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.plot.player", "Planned by you").withStyle(ChatFormatting.GOLD));
                Component reason = stepReason(ctx, plot.step());
                if (reason != null && plot.state() != VillageLayout.BUILT) hoverLines.add(reason.copy().withStyle(ChatFormatting.GRAY));
                // a planned plot (nothing built or shaped yet) can be taken away
                if (!plot.cancel().isEmpty()) {
                    // being built: a right click stops it, what was built of it is taken away
                    cancelArea = plot.cancel();
                    hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.cancel_hint",
                            "Right click: cancel the build").withStyle(ChatFormatting.GRAY));
                } else if (plot.state() == VillageLayout.RESERVED) {
                    removable = plot.id();
                    hoverLines.add(removeHint(plot));
                } else if (plot.state() == VillageLayout.BUILT) {
                    demolishHover(plot.box(), plot.id());
                }
                return;
            }
        }
        if (!hidden.contains(Layer.ROADS)) {
            for (int[] road : roads) {
                if (!inside(tileBox(road), x, z)) continue;
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.road." + road[2], roadFallback(road[2])));
                return;
            }
        }
        if (!hidden.contains(Layer.BUILDINGS)) {
            for (int[] wall : walls) {
                if (!inside(wall, x, z)) continue;
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.wall", "Wall"));
                return;
            }
            Building building = buildingAt(x, z);
            if (building != null) {
                if (!building.jobs.isEmpty()) {
                    hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.work", "Workplace"));
                    for (String job : building.jobs) hoverLines.add(professionName(job).copy().withStyle(ChatFormatting.GRAY));
                } else if (building.beds > 0) {
                    hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.home", "Villager home"));
                    hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.beds", "Beds: %s", building.beds).withStyle(ChatFormatting.GRAY));
                } else {
                    hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.building", "Building"));
                }
                demolishHover(building.bounds(), -1);
                return;
            }
        }
        if (!hidden.contains(Layer.AREAS)) {
            for (Area area : areas) {
                if (!inside(area.box(), x, z)) continue;
                hoverLines.add(Component.translatable(area.name()));
                return;
            }
        }
        if (!hidden.contains(Layer.WATER)) {
            boolean wet = grid != null && grid.contains(x, z) && grid.kind[grid.index(x, z)] == PlanGrid.WATER;
            for (int[] box : water) if (inside(box, x, z)) wet = true;
            if (wet) {
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.water", "Water"));
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.water_hint", "A fisher can stand beside it")
                        .withStyle(ChatFormatting.GRAY));
                return;
            }
        }
        if (grid == null || !grid.contains(x, z)) return;
        if (grid.kind[grid.index(x, z)] == PlanGrid.UNKNOWN) {
            hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.unknown", "Not loaded: come closer").withStyle(ChatFormatting.GRAY));
            return;
        }
        if (!hidden.contains(Layer.FIT)) hoverPlot(x, z);
        // always: could a field or a forest area lie here (the mine is a building on a plot, see the test above)
        int fx = x - GovernorFields.FIELD_WIDTH / 2;
        int fz = z - GovernorFields.FIELD_DEPTH / 2;
        PlanGrid.Probe field = grid.probeField(fx, fz, fx + GovernorFields.FIELD_WIDTH - 1, fz + GovernorFields.FIELD_DEPTH - 1);
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.field", "Field %s x %s",
                GovernorFields.FIELD_WIDTH, GovernorFields.FIELD_DEPTH));
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.result." + field.reason(), resultFallback(field.reason()))
                .withStyle(field.fit() == PlanGrid.FIT_NONE ? ChatFormatting.RED : ChatFormatting.GREEN));
        int lx = x - GovernorFields.LUMBER_DEPTH / 2;
        int lz = z - GovernorFields.LUMBER_WIDTH / 2;
        PlanGrid.Probe forest = grid.probeForest(lx, lz, lx + GovernorFields.LUMBER_DEPTH - 1, lz + GovernorFields.LUMBER_WIDTH - 1);
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.forest", "Forest %s x %s",
                GovernorFields.LUMBER_DEPTH, GovernorFields.LUMBER_WIDTH));
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.result." + forest.reason(), resultFallback(forest.reason()), forest.cut())
                .withStyle(forest.fit() == PlanGrid.FIT_NONE ? ChatFormatting.RED : ChatFormatting.GREEN));
    }

    /** The test of a plot of the chosen size around the mouse. */
    private void hoverPlot(int x, int z) {
        int blocks = VillageLayout.PLOT_SIZES[size];
        int x0 = x - blocks / 2;
        int z0 = z - blocks / 2;
        PlanGrid.Probe probe = grid.probe(x0, z0, x0 + blocks - 1, z0 + blocks - 1, limits);
        probeBox = new int[]{x0, z0, x0 + blocks - 1, z0 + blocks - 1};
        probeColor = 0xFF000000 | (probe.fit() == PlanGrid.FIT_FLAT ? FLAT : probe.fit() == PlanGrid.FIT_SHAPE ? SHAPE : NONE);
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.test", "Plot %1$s x %1$s", blocks));
        ChatFormatting color = probe.fit() == PlanGrid.FIT_FLAT ? ChatFormatting.GREEN : probe.fit() == PlanGrid.FIT_SHAPE ? ChatFormatting.GOLD : ChatFormatting.RED;
        hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.result." + probe.reason(), resultFallback(probe.reason()),
                probe.cut(), probe.fill()).withStyle(color));
    }

    private static Component plotState(int state) {
        return switch (state) {
            case VillageLayout.SHAPING -> Component.translatableWithFallback("gui.workers.governor.plan.plot.shaping", "Shaping the land");
            case VillageLayout.BUILT -> Component.translatableWithFallback("gui.workers.governor.plan.plot.built", "Built");
            default -> Component.translatableWithFallback("gui.workers.governor.plan.plot.reserved", "Reserved");
        };
    }

    /** Why the building of a plot waits, from the build list of the snapshot. */
    @Nullable
    private static Component stepReason(GovernorTabContext ctx, String step) {
        ListTag steps = ctx.getData().getList("steps", Tag.TAG_COMPOUND);
        for (int i = 0; i < steps.size(); i++) {
            CompoundTag entry = steps.getCompound(i);
            if (entry.getString("type").equals(step) && !entry.getString("reason").isEmpty()) {
                return GovernorProduction.reasonText(entry.getString("reason"), entry.getString("arg"));
            }
        }
        return null;
    }

    /** Name like a villager of the profession has it (with the namespace of mods, like Forge does). */
    private static Component professionName(String id) {
        ResourceLocation key = ResourceLocation.tryParse(id);
        if (key == null) return Component.literal(id);
        String namespace = key.getNamespace().equals("minecraft") ? "" : key.getNamespace() + ".";
        return Component.translatable("entity.minecraft.villager." + namespace + key.getPath());
    }

    private static void send(GovernorTabContext ctx, int action, String arg) {
        com.talhanation.workers.WorkersMain.SIMPLE_CHANNEL.sendToServer(new com.talhanation.workers.network.MessageGovernorProduction(ctx.getClaimId(), action, arg));
    }

    private static String roadFallback(int state) {
        return switch (state) {
            case GovernorPlan.ROAD_BUILT -> "Road";
            case GovernorPlan.ROAD_BUILDING -> "Road, being built";
            case GovernorPlan.ROAD_UPGRADE -> "Path, gets paved";
            default -> "Planned road";
        };
    }

    private static String resultFallback(String reason) {
        return switch (reason) {
            case "flat" -> "Fits, the ground is flat";
            case "shaping" -> "Fits after shaping: %s down, %s up";
            case "outside" -> "Too close to the claim border";
            case "unknown" -> "Not loaded: come closer";
            case "water" -> "Water in the way";
            case "no_water" -> "No water near: the fisher stands at the water";
            case "built" -> "Something built in the way";
            case "taken" -> "A road, plot or work area in the way";
            case "trees" -> "Trees in the way";
            case "not_tillable" -> "No dirt or grass";
            case "field" -> "Fits";
            case "wet" -> "Too much water";
            case "few_trees" -> "Too few trees (%s)";
            case "forest" -> "Fits: %s trees";
            default -> "Too steep to shape";
        };
    }

    private void renderLegend(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        Font font = ctx.getFont();
        int x = legendX(ctx);
        for (int i = 0; i < ROWS.length; i++) {
            Row row = ROWS[i];
            int y = rowY(ctx, i);
            boolean off = hidden.contains(row.layer());
            int color = off ? 0xFFA0A0A0 : 0xFF000000 | row.color();
            if (row.outline()) g.renderOutline(x, y, 8, 8, color);
            else {
                g.fill(x, y, x + 8, y + 8, 0xFF000000);
                g.fill(x + 1, y + 1, x + 7, y + 7, color);
            }
            String text = Component.translatableWithFallback("gui.workers.governor.plan.legend." + row.key(), row.fallback()).getString();
            g.drawString(font, font.plainSubstrByWidth(text, LEGEND_WIDTH - 11), x + 11, y, off ? GRAY : TEXT, false);
            if (mouseX >= x && mouseX < x + LEGEND_WIDTH && mouseY >= y - 1 && mouseY < y + ROW - 1) {
                hoverLines.add(Component.literal(text));
                hoverLines.add(Component.translatableWithFallback("gui.workers.governor.plan.tooltip.legend", "Click to hide or show").withStyle(ChatFormatting.GRAY));
            }
        }
    }

    @Override
    public boolean mouseScrolled(GovernorTabContext ctx, double mouseX, double mouseY, double delta) {
        return placeList != null && placeList.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean mouseClicked(GovernorTabContext ctx, double mouseX, double mouseY, int button) {
        if (placeList != null) {
            ScrollDropDownMenu<String> menu = placeList;
            boolean onBox = mouseX >= menu.getX() && mouseX < menu.getX() + menu.getWidth() && mouseY >= menu.getY() && mouseY < menu.getY() + menu.getHeight();
            if (!onBox && menu.isMouseOver(mouseX, mouseY)) {
                menu.onMouseClick(mouseX, mouseY);
                return true;
            }
            // a click on the box closes it, a click somewhere else goes on
            placeList = null;
            if (onBox) return true;
        }
        // planning on the map: left click places the plot, right click removes one of the player's
        int mapSize = mapSize(ctx);
        boolean onMap = mouseX >= ctx.getLeft() && mouseX < ctx.getLeft() + mapSize && mouseY >= ctx.getTop() && mouseY < ctx.getTop() + mapSize;
        if (GATE_MODE.equals(planStep) && onMap) {
            if (hoverGate != null) {
                if (button == 0 && (!hoverGateExists || hoverGateAuto)) send(ctx, GovernorProductionPackets.PLACE_GATE, hoverGate);
                else if (button == 1 && hoverGateExists) send(ctx, GovernorProductionPackets.REMOVE_GATE, hoverGate);
            }
            return true;
        }
        if (ROAD_MODE.equals(planStep) && onMap) {
            // drawing a road: first click the start, every next click draws on to there; right click stops or takes away
            if (button == 1) {
                if (roadStart != null) roadStart = null;
                else if (removableWay != null) send(ctx, GovernorProductionPackets.REMOVE_BUILT_ROAD, removableWay);
                else if (removableRoad != null) send(ctx, GovernorProductionPackets.REMOVE_ROAD, removableRoad);
                return true;
            }
            if (button == 0 && !roadPreview.isEmpty()) {
                long[] end = roadPreview.get(roadPreview.size() - 1);
                if (roadStart != null) {
                    StringBuilder arg = new StringBuilder();
                    for (long[] tile : roadPreview) {
                        if (arg.length() > 0) arg.append(';');
                        arg.append(RoadPlanner.key(tile));
                        if (RoadPlanner.shift(tile) != 0) arg.append(',').append(RoadPlanner.shift(tile));
                    }
                    send(ctx, GovernorProductionPackets.ADD_ROADS, arg.toString());
                }
                roadStart = end;
                return true;
            }
        }
        // right click on a building: a build is cancelled, a building is taken away (red), a red one is kept again
        if (onMap && button == 1 && planStep == null) {
            if (cancelArea != null) {
                send(ctx, GovernorProductionPackets.CANCEL_BUILD, cancelArea);
                return true;
            }
            if (undoBox != null) {
                send(ctx, GovernorProductionPackets.UNDO_DEMOLISH, undoBox[0] + "," + undoBox[1] + "," + undoBox[2] + "," + undoBox[3]);
                return true;
            }
            if (demolishBox != null) {
                String arg = demolishBox[0] + "," + demolishBox[1] + "," + demolishBox[2] + "," + demolishBox[3]
                        + (demolishPlot >= 0 ? "|" + demolishPlot : "");
                send(ctx, GovernorProductionPackets.DEMOLISH, arg);
                return true;
            }
        }
        // right click on a planned plot takes it away, also without placing
        if (onMap && button == 1 && removable >= 0) {
            send(ctx, GovernorProductionPackets.REMOVE_PLOT, Integer.toString(removable));
            return true;
        }
        if (planStep != null && onMap) {
            if (button == 0 && ghost != null && ghost.fit() != PlanGrid.FIT_NONE) {
                // a work area: its corner only; a plot: road tile and facing; at the coast: corner and facing, no road
                String arg = ghost.facing() < 0 ? planStep + "|" + ghost.tile()
                        : ghost.road() == null ? planStep + "|" + ghost.tile() + "|" + ghost.facing() + "|free"
                        : planStep + "|" + ghost.tile() + "|" + ghost.facing() + (ghost.shift() != 0 ? "|" + ghost.shift() : "");
                send(ctx, GovernorProductionPackets.PLACE_PLOT, arg);
                return true;
            }
        }
        int x = legendX(ctx);
        if (mouseX < x || mouseX >= x + LEGEND_WIDTH) return false;
        for (int i = 0; i < ROWS.length; i++) {
            int y = rowY(ctx, i);
            if (mouseY < y - 1 || mouseY >= y + ROW - 1) continue;
            Layer layer = ROWS[i].layer();
            if (!hidden.remove(layer)) hidden.add(layer);
            dirty = true;
            return true;
        }
        return false;
    }
}
