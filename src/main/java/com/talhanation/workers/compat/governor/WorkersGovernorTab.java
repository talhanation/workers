package com.talhanation.workers.compat.governor;

import com.mojang.blaze3d.systems.RenderSystem;
import com.talhanation.recruits.client.api.governor.GovernorTabContext;
import com.talhanation.recruits.client.api.governor.GovernorTabs;
import com.talhanation.recruits.client.api.governor.IGovernorTab;
import com.talhanation.recruits.client.gui.widgets.ScrollDropDownMenu;
import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.client.gui.widgets.WorkersPanelList;
import com.talhanation.workers.network.MessageGovernorProduction;
import com.talhanation.workers.network.MessageGovernorTemplate;
import com.talhanation.workers.world.StructureManager;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateIndex;
import com.talhanation.workers.world.template.TemplateSlot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.client.gui.widget.ExtendedButton;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** Production tab of the Governor screen: build list, templates, walls, stock and the supply overview. */
@OnlyIn(Dist.CLIENT)
public class WorkersGovernorTab implements IGovernorTab {

    private static final int TEXT = 0x404040;
    private static final int GRAY = 0x707070;
    private static final int GREEN = 0x207020;
    private static final int RED = 0xB02020;
    private static final int ORANGE = 0x9A6000;
    private static final int ROW = 12;
    private static final String DOT = " \u00B7 ";

    /** All templates are chosen in the build list: the buildings in their entry, walls and roads below theirs. */
    private enum Page {BUILD, STOCK, SUPPLY, WORKERS}

    private static final int SUPPLY_ROW = 21;

    /**
     * Template slots of the wall (every piece and the gate of every level) and the road: entries of their own below
     * the wall and the road of the build list.
     */
    private static boolean isWallRow(String slot) {
        if (slot.equals("road")) return true;
        BuildingType type = TemplateSlot.type(slot);
        return type != null && type.isWall();
    }

    private static Page page = Page.BUILD;
    private static int supplyScroll = 0;
    private static int workerScroll = 0;
    private static final int WORKER_ROW = 24;
    /** The open template list of one entry, drawn and clicked by the tab so it lies above the list. */
    @Nullable
    private ScrollDropDownMenu<String> openDropDown;
    /** Template slot of the open dropdown: its closed field in the entry is hidden meanwhile (the list lies over it). */
    @Nullable
    private String openDropDownSlot;

    /** Build page: one entry per step, the buildings with a picture of their template. */
    private static final int BUILD_ROW = 40;
    private static final int PREVIEW_WIDTH = 51;
    private static final int PREVIEW_HEIGHT = 34;
    /** Room under the build list for what the land offers and the daily report. */
    private static final int BUILD_FOOTER = 44;
    private static final int BUILDING_COLOR = 0xFFFFAA00;
    /** The template choice in a build entry, below the priority. */
    private static final int ENTRY_TEMPLATE_WIDTH = 84;
    /** Width of the open template list at most. */
    private static final int DROPDOWN_MAX_WIDTH = 240;
    private static double buildScroll = 0;
    @Nullable
    private WorkersPanelList<BuildEntry> buildList;
    /** Step under the mouse: its tooltip is drawn after the list, so it lies above it. */
    @Nullable
    private CompoundTag hoveredStep;

    /** Registers this tab and the plan tab ({@link WorkersPlanTab}), in this order. */
    public static void register() {
        GovernorTabs.register(new WorkersGovernorTab());
        GovernorTabs.register(new WorkersPlanTab());
    }

    @Override
    public ResourceLocation moduleId() {
        return WorkersGovernorModule.ID;
    }

    @Override
    public Component getTitle() {
        return Component.translatable("gui.workers.governor.tab");
    }

    @Override
    public void onClose() {
        openDropDown = null;
        buildList = null;
        buildScroll = 0;
        hoveredStep = null;
        TemplatePreviews.clear();
    }

    @Override
    public void init(GovernorTabContext ctx) {
        // the screen is rebuilt after every snapshot: keep the scroll position of the build list
        if (buildList != null) buildScroll = buildList.getScrollAmount();
        buildList = null;
        if (page != Page.BUILD) openDropDown = null;
        int x = ctx.getLeft();
        int y = ctx.getTop();
        Page[] pages = Page.values();
        int w = (ctx.getWidth() - 2 * (pages.length - 1)) / pages.length;
        for (int i = 0; i < pages.length; i++) {
            addPageButton(ctx, x + (w + 2) * i, y, w, pages[i], pages[i].name().toLowerCase(java.util.Locale.ROOT));
        }

        if (page == Page.SUPPLY) {
            initSpecialities(ctx);
            return;
        }
        // building on/off sits on the build page, above the list
        if (page != Page.BUILD) return;
        int tw = 70;
        boolean build = ctx.getData().getBoolean("build");
        ExtendedButton toggle = new ExtendedButton(x + ctx.getWidth() - tw, y + 18, tw, 14,
                Component.translatable(build ? "gui.workers.governor.build_on" : "gui.workers.governor.build_off"),
                b -> send(ctx, GovernorProductionPackets.TOGGLE_BUILD, ""));
        toggle.setTooltip(Tooltip.create(Component.translatable("gui.workers.governor.tooltip.build")));
        ctx.addWidget(toggle);

        // left of it: the overview of all templates and what they need, and choosing all of them from a folder
        int bw = Math.max(40, (ctx.getWidth() - tw - 8) / 2);
        ExtendedButton guide = new ExtendedButton(x, y + 18, bw, 14,
                Component.literal(fit(ctx.getFont(), Component.translatableWithFallback("gui.workers.governor.template_guide", "Templates").getString(), bw - 6)),
                b -> Minecraft.getInstance().setScreen(new TemplateGuideScreen(ctx.getScreen(), TemplateGuideScreen.rowsOf(ctx.getData()))));
        guide.setTooltip(Tooltip.create(Component.translatableWithFallback("gui.workers.governor.tooltip.template_guide",
                "All templates of the Governor: the keyword for the file name and what each one must contain")));
        ctx.addWidget(guide);
        ExtendedButton auto = new ExtendedButton(x + bw + 4, y + 18, bw, 14,
                Component.literal(fit(ctx.getFont(), Component.translatableWithFallback("gui.workers.governor.template_auto", "Choose all").getString(), bw - 6)),
                b -> Minecraft.getInstance().setScreen(new TemplateAutoSelectScreen(ctx.getScreen(), ctx.getClaimId(), TemplateGuideScreen.rowsOf(ctx.getData()))));
        auto.setTooltip(Tooltip.create(Component.translatableWithFallback("gui.workers.governor.tooltip.template_auto",
                "Chooses a template for every building from a folder of your scan folder at once")));
        auto.active = !ctx.getData().getList("templates", Tag.TAG_COMPOUND).isEmpty();
        ctx.addWidget(auto);
        initBuildList(ctx);
    }

    /**
     * The build list: as high as its entries, at most down to the room for the land and the report.
     * The pictures are rendered before the list ({@link TemplatePreviews#bake}), outside of its scissor.
     */
    private void initBuildList(GovernorTabContext ctx) {
        CompoundTag data = ctx.getData();
        ListTag steps = data.getList("steps", Tag.TAG_COMPOUND);
        if (!data.getBoolean("checked") || steps.isEmpty()) return;
        int top = ctx.getTop() + 36;
        int room = ctx.getHeight() - 36 - BUILD_FOOTER;
        // the template choice of each building type
        java.util.Map<String, CompoundTag> templates = new java.util.HashMap<>();
        for (CompoundTag row : templateRows(ctx, false)) templates.put(row.getString("type"), row);
        // the templates of the wall below the wall, the one of the road below the road
        java.util.List<CompoundTag> wallTemplates = new java.util.ArrayList<>();
        java.util.List<CompoundTag> roadTemplates = new java.util.ArrayList<>();
        for (CompoundTag row : templateRows(ctx, true)) (row.getString("type").equals("road") ? roadTemplates : wallTemplates).add(row);

        java.util.List<BuildEntry> entries = new java.util.ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            CompoundTag step = steps.getCompound(i);
            entries.add(new BuildEntry(ctx, step, templates.get(slotOf(step))));
            String type = step.getString("type");
            if (type.equals("wall")) wallTemplates = addTemplateEntries(ctx, entries, wallTemplates);
            if (type.equals("road_net")) roadTemplates = addTemplateEntries(ctx, entries, roadTemplates);
        }
        addTemplateEntries(ctx, entries, wallTemplates);
        addTemplateEntries(ctx, entries, roadTemplates);

        int height = Math.max(BUILD_ROW, Math.min(entries.size() * BUILD_ROW + 4, room));
        buildList = new WorkersPanelList<>(ctx.getLeft(), top, ctx.getWidth() - 8, height, BUILD_ROW);
        buildList.setEntries(entries);
        buildList.setScrollAmount(buildScroll);
        ctx.addWidget(new ListWidget(buildList, ctx.getLeft(), top, ctx.getWidth(), height, TemplatePreviews::bake));
    }

    /** Entries with only the template choice (wall pieces, gates, road), below the step they belong to. */
    private java.util.List<CompoundTag> addTemplateEntries(GovernorTabContext ctx, java.util.List<BuildEntry> entries, java.util.List<CompoundTag> rows) {
        for (CompoundTag row : rows) {
            CompoundTag step = new CompoundTag();
            step.putString("type", row.getString("type"));
            step.putBoolean("templateOnly", true);
            entries.add(new BuildEntry(ctx, step, row));
        }
        return java.util.List.of();
    }

    private void addPageButton(GovernorTabContext ctx, int x, int y, int w, Page target, String key) {
        Component title = Component.translatable("gui.workers.governor.page." + key);
        ExtendedButton button = new ExtendedButton(x, y, w, 14, title, b -> {
            page = target;
            openDropDown = null;
            // rebuild the screen, so the widgets of the new page are added
            ctx.getScreen().init(net.minecraft.client.Minecraft.getInstance(), ctx.getScreen().width, ctx.getScreen().height);
        });
        button.active = page != target;
        if (ctx.getFont().width(title) > w - 4) button.setTooltip(Tooltip.create(title));
        ctx.addWidget(button);
    }

    /** Template rows: the ones of the wall and the road, or all others. */
    private static java.util.List<CompoundTag> templateRows(GovernorTabContext ctx, boolean walls) {
        java.util.List<CompoundTag> rows = new java.util.ArrayList<>();
        ListTag templates = ctx.getData().getList("templates", Tag.TAG_COMPOUND);
        for (int i = 0; i < templates.size(); i++) {
            CompoundTag entry = templates.getCompound(i);
            if (isWallRow(entry.getString("type")) == walls) rows.add(entry);
        }
        return rows;
    }

    /**
     * Opens the list of the entry: the default of the biome and the templates of the player's own scan folder whose
     * name fits the building type. The content is checked by the server after choosing.
     */
    private void openTemplateDropDown(GovernorTabContext ctx, CompoundTag data, AbstractWidget button) {
        // the building type, or the workplace of one profession ("villager_work@minecraft:librarian")
        String type = data.getString("type");
        java.util.List<String> options = new java.util.ArrayList<>();
        options.add("");
        options.addAll(localTemplates(type));

        String selected = null;
        if (data.getString("chosen").isEmpty()) selected = "";
        else for (String option : options) if (!option.isEmpty() && templateName(option).equals(data.getString("name"))) selected = option;

        Font font = ctx.getFont();
        // as wide as the longest name (within the screen), so the names can be read; it grows to the left from the button
        java.util.function.Function<String, String> label = path -> path.isEmpty()
                ? Component.translatable("gui.workers.governor.template.default").getString() : templateName(path);
        int longest = 0;
        for (String option : options) longest = Math.max(longest, font.width(label.apply(option)));
        int right = button.getX() + button.getWidth();
        int width = Math.max(button.getWidth(), Math.min(DROPDOWN_MAX_WIDTH, longest + 20));
        width = Math.min(width, right - ctx.getLeft());
        int menuWidth = width;
        ScrollDropDownMenu<String> menu = new ScrollDropDownMenu<>(selected, right - width, button.getY(), width, button.getHeight(), options,
                path -> fit(font, label.apply(path), menuWidth - 16),
                path -> {
                    openDropDown = null;
                    chooseTemplate(ctx, type, path);
                });
        // a click on the closed box opens the list
        menu.onMouseClick(menu.getX() + 1, menu.getY() + 1);
        openDropDown = menu;
        openDropDownSlot = type;
    }

    private static void chooseTemplate(GovernorTabContext ctx, String type, String path) {
        if (path.isEmpty()) {
            send(ctx, GovernorProductionPackets.SET_TEMPLATE, type + "|");
            return;
        }
        CompoundTag nbt = StructureManager.loadScanNbt(path.substring(0, path.length() - ".nbt".length()));
        if (nbt == null) {
            if (Minecraft.getInstance().player != null) {
                Minecraft.getInstance().player.displayClientMessage(Component.translatableWithFallback("chat.workers.governor.template.unreadable",
                        "%s could not be read", templateName(path)).withStyle(ChatFormatting.RED), false);
            }
            return;
        }
        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageGovernorTemplate(ctx.getClaimId(), type, path, nbt));
    }

    /**
     * Templates in the own scan folder whose file name fits the slot, paths relative to the folder
     * ("vanilla/plains/plains_farm.nbt"). A workplace: the profession in the name ("plains_villager_work_librarian").
     */
    private static java.util.List<String> localTemplates(String slot) {
        java.util.List<String> list = new java.util.ArrayList<>();
        if (TemplateSlot.type(slot) == null) return list;
        Path root = Path.of(Minecraft.getInstance().gameDirectory.getAbsolutePath(), "workers", "scan");
        if (!Files.isDirectory(root)) return list;
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".nbt")).forEach(file -> {
                String rel = root.relativize(file).toString().replace('\\', '/');
                // the templates the server saved for claims (singleplayer: same folder)
                if (rel.startsWith(TemplateIndex.CLAIM_FOLDER + "/")) return;
                if (TemplateSlot.matchesFileName(slot, templateName(rel))) list.add(rel);
            });
        } catch (IOException e) {
            return list;
        }
        list.sort(java.util.Comparator.comparing(WorkersGovernorTab::templateName));
        return list;
    }

    /** File name without folder and extension. */
    private static String templateName(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.endsWith(".nbt") ? name.substring(0, name.length() - 4) : name;
    }

    /** The template slot of a row of the build list: its type, a villager workplace with its profession. */
    private static String slotOf(CompoundTag step) {
        if (!step.contains("job")) {
            // a villager house: the slot of its size ("villager_house#small")
            ProductionStep production = ProductionStep.fromKey(step.getString("type"));
            return production != null ? production.getSlot() : step.getString("type");
        }
        return TemplateSlot.of(BuildingType.VILLAGER_WORK, step.getString("job"));
    }

    /** A level of the wall for the screen: "wooden_1" -> "Wooden 1" (the material translated). */
    static Component levelName(String key) {
        com.talhanation.workers.world.template.WallLevel level = com.talhanation.workers.world.template.WallLevel.parse(key);
        if (level == null) return Component.literal(key);
        String material = level.material();
        String fallback = material.isEmpty() ? material : Character.toUpperCase(material.charAt(0)) + material.substring(1);
        return Component.translatableWithFallback("gui.workers.governor.wall_material." + material, fallback).copy()
                .append(" " + level.number());
    }

    /** Which template a building type uses: none on purpose, own, biome default (and how many), missing. */
    static Component templateInfo(CompoundTag data) {
        if (data.getBoolean("off")) return Component.translatableWithFallback("gui.workers.governor.template.info.off", "No template: not built");
        boolean chosen = !data.getString("chosen").isEmpty();
        int count = data.getInt("count");
        if (data.getBoolean("missing")) return Component.translatableWithFallback("gui.workers.governor.template.info.missing", "Template missing or invalid, default is used");
        if (chosen) return Component.translatableWithFallback("gui.workers.governor.template.info.own", "Own template");
        if (count == 0) return Component.translatableWithFallback("gui.workers.governor.template.info.none", "No template on the server");
        return Component.translatableWithFallback("gui.workers.governor.template.info.default", "Biome default (%s on the server)", count);
    }

    /**
     * Text of the template field: none (the X), the own template, or the template the default takes now
     * ("default/plains/plains_farmer"), else just "default".
     */
    private static String fieldLabel(CompoundTag template, @Nullable CompoundTag step) {
        if (template.getBoolean("off")) return Component.translatableWithFallback("gui.workers.governor.template.off", "None").getString();
        if (!template.getString("chosen").isEmpty()) {
            String name = template.getString("name");
            return template.getBoolean("missing") ? "\u00a7c" + name : name;
        }
        String used = step == null ? "" : step.getString("template");
        if (!used.isEmpty()) return used.endsWith(".nbt") ? used.substring(0, used.length() - 4) : used;
        return Component.translatable("gui.workers.governor.template.default").getString();
    }

    /**
     * One step of the build list. Buildings: the picture of their template at the left, name, priority, status
     * and the progress of a running build. Roads, walls and the rest: name and status.
     */
    private class BuildEntry extends WorkersPanelList.Entry<BuildEntry> {
        private final GovernorTabContext ctx;
        private final CompoundTag step;
        private final boolean building;
        /**
         * Choice of the template, the closed dropdown of Recruits: a click opens the list of the templates
         * (null: the step has no template, e.g. fields and the forest).
         */
        @Nullable
        private final ScrollDropDownMenu<String> chooseTemplate;
        /** Width of the template field as drawn last: the text is cut to it. */
        private int fieldWidth = ENTRY_TEMPLATE_WIDTH;
        /** X: no template, the building is not built. */
        @Nullable
        private ExtendedButton clearTemplate;
        /** The wall: on or off. */
        @Nullable
        private ExtendedButton wallStyle;
        /** A running build: cancel it (shift click), what was built of it is taken away. */
        @Nullable
        private ExtendedButton cancelBuild;
        /** Only the template of a wall piece, a gate or the road, below the wall or the road. */
        private final boolean templateOnly;
        /** The template row of the snapshot for this entry (null: none). */
        @Nullable
        private final CompoundTag templateRow;
        /** Box of the priority as drawn last, for clicks (width 0: none). */
        private int priorityX;
        private int priorityY;
        private int priorityWidth;

        BuildEntry(GovernorTabContext ctx, CompoundTag step, @Nullable CompoundTag template) {
            this.ctx = ctx;
            this.step = step;
            this.building = ProductionStep.fromKey(step.getString("type")) != null;
            this.templateOnly = step.getBoolean("templateOnly");
            this.templateRow = template;
            Font font = ctx.getFont();
            if (!templateOnly && step.getString("type").equals("wall")) {
                // only on / off; which templates the wall uses is chosen in the rows below it
                boolean on = ctx.getData().getInt("wallStyle") != WallPlanner.STYLE_OFF;
                Component label = on ? Component.translatableWithFallback("gui.workers.governor.wall_on", "Wall: on")
                        : Component.translatableWithFallback("gui.workers.governor.wall_off", "Wall: off");
                this.wallStyle = new ExtendedButton(0, 0, ENTRY_TEMPLATE_WIDTH, 14,
                        Component.literal(fit(font, label.getString(), ENTRY_TEMPLATE_WIDTH - 8)),
                        b -> send(ctx, GovernorProductionPackets.SET_WALL_STYLE, on ? "off" : "auto"));
                this.wallStyle.setTooltip(Tooltip.create(Component.translatableWithFallback("gui.workers.governor.tooltip.wall_toggle",
                        "Turns the wall on or off. Below it: the template of the wall piece, the corner, the inner corner "
                                + "and the gate. Every template with the keyword in its name can be chosen. Without a "
                                + "choice the Governor uses the wall levels of the server.")));
                this.children.add(wallStyle);
            }
            String runningArea = step.getString("area");
            if (!templateOnly && !runningArea.isEmpty()) {
                this.cancelBuild = new ExtendedButton(0, 0, 14, 14, Component.literal("\u25A0").withStyle(ChatFormatting.RED), b -> {
                    // a click by mistake must not throw away a build: only with shift
                    if (net.minecraft.client.gui.screens.Screen.hasShiftDown()) {
                        send(ctx, GovernorProductionPackets.CANCEL_BUILD, runningArea);
                    } else if (Minecraft.getInstance().player != null) {
                        Minecraft.getInstance().player.displayClientMessage(Component.translatableWithFallback("gui.workers.governor.cancel_shift",
                                "Hold shift and click to cancel the build").withStyle(ChatFormatting.GRAY), true);
                    }
                });
                this.cancelBuild.setTooltip(Tooltip.create(Component.translatableWithFallback("gui.workers.governor.tooltip.cancel_build",
                        "Shift + click: cancel this build. The build area is removed, what was built of it is taken away again, "
                                + "and the Governor does not plan it on this place again.")));
                this.children.add(cancelBuild);
            }
            if (template == null) {
                this.chooseTemplate = null;
                return;
            }
            String slot = template.getString("type");
            String label = fieldLabel(template, templateOnly ? null : step);
            this.chooseTemplate = new ScrollDropDownMenu<>(label, 0, 0, ENTRY_TEMPLATE_WIDTH, 14, java.util.List.of(label),
                    text -> fit(font, text, fieldWidth - 20), text -> {
            }) {
                @Override
                public void onClick(double mouseX, double mouseY) {
                    openTemplateDropDown(ctx, template, this);
                }
            };
            this.clearTemplate = new ExtendedButton(0, 0, 14, 14, Component.literal("\u2715").withStyle(ChatFormatting.RED),
                    b -> send(ctx, GovernorProductionPackets.SET_TEMPLATE, slot + "|" + GovernorProduction.TEMPLATE_NONE));
            this.clearTemplate.active = !template.getBoolean("off");
            this.children.add(clearTemplate);
            this.chooseTemplate.setTooltip(Tooltip.create(templateInfo(template).copy().append("\n")
                    .append(Component.translatableWithFallback("gui.workers.governor.tooltip.template_pick",
                            "Choose a template from your scan folder (workers/scan). Listed by name, the server checks the content."))));
            this.children.add(chooseTemplate);
        }

        @Override
        protected WorkersPanelList<BuildEntry> getList() {
            return buildList;
        }

        boolean isOnPriority(double mouseX, double mouseY) {
            return priorityWidth > 0 && mouseX >= priorityX && mouseX < priorityX + priorityWidth && mouseY >= priorityY && mouseY < priorityY + 12;
        }

        /** The second row from {@code left} to {@code right}: the template field with its X at the end, or the wall style. */
        private void placeButtons(int top, int left, int right) {
            int y = top + 19;
            if (cancelBuild != null) {
                // at the right end, the other buttons left of it
                cancelBuild.setX(right - 14);
                cancelBuild.setY(y);
                right -= 16;
            }
            if (chooseTemplate != null) {
                // the open list lies over the field: not both texts at once
                chooseTemplate.visible = openDropDown == null || templateRow == null
                        || !templateRow.getString("type").equals(openDropDownSlot);
                int fieldRight = clearTemplate != null ? right - 16 : right;
                fieldWidth = Math.max(20, fieldRight - left);
                chooseTemplate.setX(left);
                chooseTemplate.setY(y);
                chooseTemplate.setWidth(fieldWidth);
                if (clearTemplate != null) {
                    clearTemplate.setX(right - 14);
                    clearTemplate.setY(y);
                }
            }
            if (wallStyle != null) {
                wallStyle.setX(left);
                wallStyle.setY(y);
                wallStyle.setWidth(Math.max(20, right - left));
            }
        }

        private boolean isOverButton(int mouseX, int mouseY) {
            for (AbstractWidget button : new AbstractWidget[]{chooseTemplate, clearTemplate, wallStyle, cancelBuild}) {
                if (button != null && button.isMouseOver(mouseX, mouseY)) return true;
            }
            return false;
        }

        @Override
        protected void renderContent(GuiGraphics g, int index, int top, int left, int width, int height, int mouseX, int mouseY, boolean hovered, float partialTick) {
            Font font = ctx.getFont();
            int x = left + 3;
            int right = left + width - 4;

            if (templateOnly) {
                // indented below its wall, road or house: the piece, which template it uses (at the right), the field below
                x += 12;
                g.fill(left + 6, top + 2, left + 8, top + height - 2, 0xFF555555);
                Component name = stepName(step.getString("type"));
                CompoundTag row = templateRow;
                Component info = Component.empty();
                int infoColor = WorkersPanelList.TEXT_GRAY;
                if (row != null) {
                    boolean bad = row.getBoolean("missing") || (!row.getBoolean("off") && row.getString("chosen").isEmpty() && row.getInt("count") == 0);
                    info = templateInfo(row);
                    if (bad) infoColor = WorkersPanelList.TEXT_RED;
                }
                drawNameAndStatus(g, font, name, info, infoColor, x, right, top + 5);
                placeButtons(top, x, right);
                return;
            }

            String template = step.getString("template");
            if (!template.isEmpty()) {
                int py = top + (height - PREVIEW_HEIGHT) / 2;
                g.fill(x - 1, py - 1, x + PREVIEW_WIDTH + 1, py + PREVIEW_HEIGHT + 1, 0xFF555555);
                g.fill(x, py, x + PREVIEW_WIDTH, py + PREVIEW_HEIGHT, 0xFF222222);
                ResourceLocation picture = TemplatePreviews.get(ctx.getClaimId(), template, step.getLong("templateTime"));
                if (picture != null) {
                    RenderSystem.enableBlend();
                    RenderSystem.defaultBlendFunc();
                    g.blit(picture, x, py, PREVIEW_WIDTH, PREVIEW_HEIGHT, 0, 0, TemplatePreviews.WIDTH, TemplatePreviews.HEIGHT,
                            TemplatePreviews.WIDTH, TemplatePreviews.HEIGHT);
                    RenderSystem.disableBlend();
                }
                x += PREVIEW_WIDTH + 6;
            }

            // first row: the name, the status at the right
            Component name = step.contains("job") ? VillagerJobPlanner.workplaceName(step.getString("job")) : stepName(step.getString("type"));
            Component status = GovernorProduction.reasonText(step.getString("reason"), step.getString("arg"));
            drawNameAndStatus(g, font, name, status, listColorOf(step.getInt("state")), x, right, top + 5);

            // second row: the player's priority (buildings of the list only: left click next, right click back),
            // then the template field with its X, or the wall style
            int fieldLeft = x;
            priorityWidth = 0;
            if (building) {
                int priority = step.getInt("priority");
                Component label = priorityName(priority);
                priorityWidth = font.width(label) + 8;
                priorityX = x;
                priorityY = top + 20;
                boolean over = isOnPriority(mouseX, mouseY);
                g.fill(priorityX, priorityY, priorityX + priorityWidth, priorityY + 12, over ? 0xFF8B8B8B : 0xFF2A2A2A);
                g.renderOutline(priorityX, priorityY, priorityWidth, 12, 0xFF8B8B8B);
                g.drawString(font, label, priorityX + 4, priorityY + 2, priority == 0 ? WorkersPanelList.TEXT_GRAY : WorkersPanelList.TEXT_COLOR, false);
                fieldLeft = priorityX + priorityWidth + 4;
            }
            placeButtons(top, fieldLeft, right);

            // the buttons have their own tooltip; elsewhere on the entry: what is missing, the score, the priority.
            // Drawn after the list (renderBuild), so it lies above the entries below
            if (hovered && !isOverButton(mouseX, mouseY)) hoveredStep = step;
        }
    }

    /** A row of an entry: the name at the left, the status right-aligned; the name gives way when both do not fit. */
    private static void drawNameAndStatus(GuiGraphics g, Font font, Component name, Component status, int statusColor, int x, int right, int y) {
        int room = right - x;
        int nameWidth = Math.min(font.width(name), room / 2);
        String statusText = fit(font, status.getString(), room - nameWidth - 6);
        int statusWidth = font.width(statusText);
        g.drawString(font, fit(font, name.getString(), room - statusWidth - 6), x, y, WorkersPanelList.TEXT_COLOR, false);
        if (!statusText.isEmpty()) g.drawString(font, statusText, right - statusWidth, y, statusColor, false);
    }

    /** Colours of the state on the dark entries of a list. */
    private static int listColorOf(int state) {
        return switch (state) {
            case GovernorProduction.STATE_DONE -> WorkersPanelList.TEXT_GREEN;
            case GovernorProduction.STATE_BUILDING -> BUILDING_COLOR;
            case GovernorProduction.STATE_BLOCKED -> WorkersPanelList.TEXT_RED;
            default -> WorkersPanelList.TEXT_GRAY;
        };
    }

    /** Puts the list into the screen: {@link GovernorTabContext#addWidget} takes widgets only. */
    private static class ListWidget extends AbstractWidget {
        private final WorkersPanelList<?> list;
        /** Runs before the list is drawn, outside of its scissor (null: nothing). */
        @Nullable
        private final java.util.function.Consumer<GuiGraphics> before;

        ListWidget(WorkersPanelList<?> list, int x, int y, int width, int height, @Nullable java.util.function.Consumer<GuiGraphics> before) {
            super(x, y, width, height, Component.empty());
            this.list = list;
            this.before = before;
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
            if (before != null) before.accept(g);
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

    private static void send(GovernorTabContext ctx, int action, String arg) {
        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageGovernorProduction(ctx.getClaimId(), action, arg));
    }

    // ------------------------------------------------------------------ rendering

    @Override
    public void render(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        switch (page) {
            case BUILD -> renderBuild(g, ctx, mouseX, mouseY);
            case STOCK -> renderStock(g, ctx, mouseX, mouseY);
            case SUPPLY -> renderSupply(g, ctx, mouseX, mouseY);
            case WORKERS -> renderWorkers(g, ctx, mouseX, mouseY);
        }
    }

    // ------------------------------------------------------------------ workers

    /** All workers of the owner in the claim: the Governor's (with "x" to give them back) and the player's own. */
    private void renderWorkers(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        Font font = ctx.getFont();
        int x = ctx.getLeft();
        int y = ctx.getTop() + 20;
        ListTag workers = ctx.getData().getList("workers", Tag.TAG_COMPOUND);
        if (workers.isEmpty()) {
            wrap(g, font, Component.translatable("gui.workers.governor.workers.empty"), x, y, ctx.getWidth(), GRAY, 4);
            return;
        }
        int rows = workerRows(ctx);
        workerScroll = Math.min(workerScroll, Math.max(0, workers.size() - rows));
        int width = ctx.getWidth();
        for (int i = workerScroll; i < workers.size() && i < workerScroll + rows; i++) {
            CompoundTag entry = workers.getCompound(i);
            boolean governor = entry.getBoolean("gov");
            com.talhanation.recruits.client.gui.component.UnitIcons.render(g,
                    com.talhanation.recruits.client.gui.component.UnitIcons.ofEntityId(ResourceLocation.tryParse(entry.getString("type"))), x, y + 1);
            Component owner = Component.translatable(governor ? "gui.workers.governor.workers.governor" : "gui.workers.governor.workers.player");
            int ownerWidth = font.width(owner);
            g.drawString(font, fit(font, entry.getString("name"), width - 24 - ownerWidth - 22), x + 24, y + 2, TEXT, false);
            g.drawString(font, owner, x + width - 18 - ownerWidth, y + 2, governor ? GREEN : GRAY, false);
            Component status = GovernorProduction.parse(entry.getString("status"));
            if (status != null) g.drawString(font, fit(font, status.getString(), width - 24), x + 24, y + 12, GRAY, false);
            if (governor) {
                // give back: small "x" box at the right
                int bx = x + width - 12;
                boolean hover = mouseX >= bx && mouseX < bx + 11 && mouseY >= y + 1 && mouseY < y + 12;
                g.fill(bx, y + 1, bx + 11, y + 12, hover ? 0xFFB05050 : 0xFF8B8B8B);
                g.drawString(font, "x", bx + 3, y + 2, 0xFFFFFF, false);
            }
            y += WORKER_ROW;
        }
    }

    private int workerRows(GovernorTabContext ctx) {
        return Math.max(1, (ctx.getHeight() - 20) / WORKER_ROW);
    }

    @Override
    public boolean mouseClicked(GovernorTabContext ctx, double mouseX, double mouseY, int button) {
        if (openDropDown != null) {
            ScrollDropDownMenu<String> menu = openDropDown;
            boolean onBox = mouseX >= menu.getX() && mouseX < menu.getX() + menu.getWidth() && mouseY >= menu.getY() && mouseY < menu.getY() + menu.getHeight();
            if (!onBox && menu.isMouseOver(mouseX, mouseY)) {
                menu.onMouseClick(mouseX, mouseY);
                return true;
            }
            // a click on the box closes it, a click somewhere else goes on to the screen
            openDropDown = null;
            if (onBox) return true;
        }
        if (page == Page.BUILD) return clickPriority(ctx, mouseX, mouseY, button);
        if (page == Page.SUPPLY) return clickSpeciality(ctx, mouseX, mouseY, button);
        if (page != Page.WORKERS || button != 0) return false;
        ListTag workers = ctx.getData().getList("workers", Tag.TAG_COMPOUND);
        int bx = ctx.getLeft() + ctx.getWidth() - 12;
        if (mouseX < bx || mouseX >= bx + 11) return false;
        int y = ctx.getTop() + 20;
        for (int i = workerScroll; i < workers.size() && i < workerScroll + workerRows(ctx); i++) {
            CompoundTag entry = workers.getCompound(i);
            if (entry.getBoolean("gov") && entry.hasUUID("uuid") && mouseY >= y + 1 && mouseY < y + 12) {
                send(ctx, GovernorProductionPackets.RELEASE_WORKER, entry.getUUID("uuid").toString());
                return true;
            }
            y += WORKER_ROW;
        }
        return false;
    }

    /** Click on the priority of an entry. Left click: the next priority (auto, low, medium, high), right click: the one before. */
    private boolean clickPriority(GovernorTabContext ctx, double mouseX, double mouseY, int button) {
        if ((button != 0 && button != 1) || buildList == null) return false;
        if (mouseY < buildList.getListTop() || mouseY >= buildList.getListBottom()) return false;
        BuildEntry entry = buildList.getEntryAt(mouseX, mouseY);
        if (entry == null || !entry.isOnPriority(mouseX, mouseY)) return false;
        int next = Math.floorMod(entry.step.getInt("priority") + (button == 0 ? 1 : -1), 4);
        send(ctx, GovernorProductionPackets.SET_PRIORITY, entry.step.getString("type") + "|" + next);
        return true;
    }

    @Override
    public boolean mouseScrolled(GovernorTabContext ctx, double mouseX, double mouseY, double delta) {
        if (openDropDown != null) return openDropDown.mouseScrolled(mouseX, mouseY, delta);
        if (page == Page.SUPPLY) {
            supplyScroll = Math.max(0, supplyScroll - (int) Math.signum(delta));
            return true;
        }
        if (page == Page.WORKERS) {
            workerScroll = Math.max(0, workerScroll - (int) Math.signum(delta));
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ specialities (supply page)

    /** Height of the frame of the specialities at the top of the supply page. */
    private static final int SPECIAL_FRAME = 46;
    private static final int SPECIAL_SLOT = 18;

    private static int specialTop(GovernorTabContext ctx) {
        return ctx.getTop() + 18;
    }

    /** Left edge of a speciality slot: three columns in the frame. */
    private static int specialSlotX(GovernorTabContext ctx, int slot) {
        int column = (ctx.getWidth() - 8) / 3;
        return ctx.getLeft() + 4 + slot * column;
    }

    private static int specialSlotY(GovernorTabContext ctx) {
        return specialTop(ctx) + 20;
    }

    private static CompoundTag specialSlot(GovernorTabContext ctx, int slot) {
        ListTag specials = ctx.getData().getList("specials", Tag.TAG_COMPOUND);
        return slot < specials.size() ? specials.getCompound(slot) : new CompoundTag();
    }

    /** The buttons of the frame: whether the Governor fills the free slots, stock or export of each slot. */
    private void initSpecialities(GovernorTabContext ctx) {
        Font font = ctx.getFont();
        boolean auto = ctx.getData().getBoolean("specialsAuto");
        int aw = 90;
        Component autoLabel = auto ? Component.translatableWithFallback("gui.workers.governor.special.auto_on", "Rest: automatic")
                : Component.translatableWithFallback("gui.workers.governor.special.auto_off", "Rest: empty");
        ExtendedButton autoButton = new ExtendedButton(ctx.getLeft() + ctx.getWidth() - aw - 4, specialTop(ctx) + 3, aw, 12,
                Component.literal(fit(font, autoLabel.getString(), aw - 6)), b -> send(ctx, GovernorProductionPackets.TOGGLE_SPECIAL_AUTO, ""));
        autoButton.setTooltip(Tooltip.create(Component.translatableWithFallback("gui.workers.governor.tooltip.special_auto",
                "Automatic: the Governor fills the free slots with goods that sell well for some days (export). "
                        + "Empty: the free slots stay free, the claim only makes what you set.")));
        ctx.addWidget(autoButton);

        int column = (ctx.getWidth() - 8) / 3;
        for (int i = 0; i < 3; i++) {
            CompoundTag special = specialSlot(ctx, i);
            if (special.getString("item").isEmpty()) continue;
            int slot = i;
            boolean export = special.getBoolean("export");
            Component label = export ? Component.translatableWithFallback("gui.workers.governor.special.export", "Export")
                    : Component.translatableWithFallback("gui.workers.governor.special.stock", "Stock");
            int bx = specialSlotX(ctx, i) + SPECIAL_SLOT + 4;
            int bw = Math.max(20, column - SPECIAL_SLOT - 8);
            ExtendedButton mode = new ExtendedButton(bx, specialSlotY(ctx) + 3, bw, 12,
                    Component.literal(fit(font, label.getString(), bw - 6)), b -> send(ctx, GovernorProductionPackets.TOGGLE_SPECIAL_EXPORT, Integer.toString(slot)));
            mode.setTooltip(Tooltip.create(Component.translatableWithFallback("gui.workers.governor.tooltip.special_mode",
                    "Stock: made and kept in the storages, never sold (for you, your army, other claims). "
                            + "Export: made and sold by the merchant, a small reserve stays. Click to switch.")));
            ctx.addWidget(mode);
        }
    }

    /** The frame with the three slots. Returns the y below it. */
    private int renderSpecialities(GuiGraphics g, GovernorTabContext ctx) {
        Font font = ctx.getFont();
        int left = ctx.getLeft();
        int top = specialTop(ctx);
        int right = left + ctx.getWidth();
        g.renderOutline(left, top, ctx.getWidth(), SPECIAL_FRAME, 0xFF8B8B8B);
        g.drawString(font, Component.translatableWithFallback("gui.workers.governor.special.title", "Speciality"), left + 4, top + 5, TEXT, false);

        int sy = specialSlotY(ctx);
        for (int i = 0; i < 3; i++) {
            CompoundTag special = specialSlot(ctx, i);
            int sx = specialSlotX(ctx, i);
            String id = special.getString("item");
            boolean set = !id.isEmpty();
            boolean own = special.getBoolean("own");
            // red: no worker of the claim can make it
            boolean impossible = set && special.getString("step").isEmpty();
            g.fill(sx, sy, sx + SPECIAL_SLOT, sy + SPECIAL_SLOT, 0xFF8B8B8B);
            g.fill(sx + 1, sy + 1, sx + SPECIAL_SLOT - 1, sy + SPECIAL_SLOT - 1, 0xFF373737);
            if (impossible) g.renderOutline(sx, sy, SPECIAL_SLOT, SPECIAL_SLOT, 0xFFB02020);
            if (!set) {
                g.drawString(font, "+", sx + 7, sy + 5, 0xFFA0A0A0, false);
                continue;
            }
            Item item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(id));
            g.renderFakeItem(new ItemStack(item), sx + 1, sy + 1);
            if (!own) {
                // the Governor's choice: dimmed, with an "A"
                g.pose().pushPose();
                g.pose().translate(0, 0, 200);
                g.fill(sx + 1, sy + 1, sx + SPECIAL_SLOT - 1, sy + SPECIAL_SLOT - 1, 0x80373737);
                g.drawString(font, "A", sx + SPECIAL_SLOT - 6, sy + SPECIAL_SLOT - 8, 0xFFFFAA00, true);
                g.pose().popPose();
            }
        }
        return top + SPECIAL_FRAME + 4;
    }

    /** The slot under the mouse, -1 if none. */
    private static int specialSlotAt(GovernorTabContext ctx, double mouseX, double mouseY) {
        int sy = specialSlotY(ctx);
        if (mouseY < sy || mouseY >= sy + SPECIAL_SLOT) return -1;
        for (int i = 0; i < 3; i++) {
            int sx = specialSlotX(ctx, i);
            if (mouseX >= sx && mouseX < sx + SPECIAL_SLOT) return i;
        }
        return -1;
    }

    private void renderSpecialityTooltip(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        int slot = specialSlotAt(ctx, mouseX, mouseY);
        if (slot < 0) return;
        CompoundTag special = specialSlot(ctx, slot);
        String id = special.getString("item");
        List<Component> lines = new java.util.ArrayList<>();
        if (id.isEmpty()) {
            lines.add(Component.translatableWithFallback("gui.workers.governor.special.empty", "Free speciality slot"));
        } else {
            lines.add(itemName(id));
            lines.add(special.getBoolean("own")
                    ? Component.translatableWithFallback("gui.workers.governor.special.own", "Set by you: the Governor does not change it").withStyle(ChatFormatting.GRAY)
                    : Component.translatableWithFallback("gui.workers.governor.special.governor", "Chosen by the Governor: it sells well").withStyle(ChatFormatting.GOLD));
            String step = special.getString("step");
            lines.add(step.isEmpty()
                    ? Component.translatableWithFallback("gui.workers.governor.special.no_step", "No worker of the claim can make this").withStyle(ChatFormatting.RED)
                    : Component.translatableWithFallback("gui.workers.governor.special.step", "Made by: %s", stepName(step)).withStyle(ChatFormatting.GRAY));
        }
        lines.add(Component.translatableWithFallback("gui.workers.governor.special.click", "Left click: choose an item").withStyle(ChatFormatting.DARK_GRAY));
        if (!id.isEmpty()) lines.add(Component.translatableWithFallback("gui.workers.governor.special.right_click", "Right click: remove").withStyle(ChatFormatting.DARK_GRAY));
        g.renderComponentTooltip(ctx.getFont(), lines, mouseX, mouseY);
    }

    /** Left click: the item search for the slot; right click: the slot is free again. */
    private boolean clickSpeciality(GovernorTabContext ctx, double mouseX, double mouseY, int button) {
        int slot = specialSlotAt(ctx, mouseX, mouseY);
        if (slot < 0) return false;
        if (button == 0) {
            Minecraft.getInstance().setScreen(new SpecialityPickScreen(ctx.getScreen(), ctx.getClaimId(), slot));
            return true;
        }
        if (button == 1 && !specialSlot(ctx, slot).getString("item").isEmpty()) {
            send(ctx, GovernorProductionPackets.SET_SPECIAL, slot + "|");
            return true;
        }
        return false;
    }

    /** What the claim needs and where it comes from: storage, crafter, a work area, the merchant or the player. */
    private void renderSupply(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        Font font = ctx.getFont();
        int x = ctx.getLeft();
        int y = renderSpecialities(g, ctx);
        ListTag supply = ctx.getData().getList("supply", Tag.TAG_COMPOUND);
        if (supply.isEmpty()) {
            wrap(g, font, Component.translatable("gui.workers.governor.supply.empty"), x, y, ctx.getWidth(), GRAY, 3);
            renderSpecialityTooltip(g, ctx, mouseX, mouseY);
            return;
        }
        int rows = Math.max(1, (ctx.getTop() + ctx.getHeight() - y) / SUPPLY_ROW);
        supplyScroll = Math.min(supplyScroll, Math.max(0, supply.size() - rows));
        int width = ctx.getWidth() - 20;
        for (int i = supplyScroll; i < supply.size() && i < supplyScroll + rows; i++) {
            CompoundTag entry = supply.getCompound(i);
            Item item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(entry.getString("item")));
            if (item == Items.AIR) continue;
            ItemStack stack = new ItemStack(item);
            int src = entry.getInt("src");
            String detail = entry.getString("d");
            g.renderItem(stack, x, y + 1);

            Component source = sourceText(src, detail);
            int sourceWidth = Math.min(font.width(source), width / 2);
            String name = entry.getInt("n") + "x " + stack.getHoverName().getString();
            g.drawString(font, fit(font, name, width - sourceWidth - 6), x + 20, y + 1, TEXT, false);
            g.drawString(font, fit(font, source.getString(), sourceWidth), x + 20 + width - sourceWidth, y + 1, sourceColor(src, detail), false);

            ListTag fors = entry.getList("f", Tag.TAG_STRING);
            net.minecraft.network.chat.MutableComponent who = Component.empty();
            for (int f = 0; f < fors.size(); f++) {
                if (f > 0) who.append(", ");
                who.append(forText(fors.getString(f)));
            }
            g.drawString(font, fit(font, Component.translatable("gui.workers.governor.supply.for", who).getString(), width), x + 20, y + 11, GRAY, false);
            y += SUPPLY_ROW;
        }
        renderSpecialityTooltip(g, ctx, mouseX, mouseY);
    }

    private static Component sourceText(int src, String detail) {
        if (src == SupplyPlanner.SRC_PRODUCER) {
            if (detail.startsWith("planned:")) {
                return Component.translatable("gui.workers.governor.supply.producer_planned", stepName(detail.substring("planned:".length())));
            }
            return Component.translatable("gui.workers.governor.supply.producer", stepName(detail));
        }
        Component source = Component.translatable("gui.workers.governor.supply.source." + src);
        if (detail.isEmpty()) return source;
        return Component.translatable("gui.workers.governor.supply.with_detail", source, Component.translatable("gui.workers.governor.supply.detail." + detail));
    }

    private static int sourceColor(int src, String detail) {
        if (src == SupplyPlanner.SRC_STORAGE) return GREEN;
        if (src == SupplyPlanner.SRC_PLAYER) return RED;
        // the merchant would buy it, but there is none
        if (src == SupplyPlanner.SRC_MERCHANT && !detail.isEmpty()) return RED;
        return ORANGE;
    }

    static Component stepName(String key) {
        // a wall piece or gate of a level: "Wall corner · Wooden 1"
        com.talhanation.workers.world.template.WallLevel level = TemplateSlot.level(key);
        if (level != null) {
            BuildingType type = TemplateSlot.type(key);
            if (type != null) return stepName(type.getKey()).copy().append(DOT).append(levelName(level.key()));
        }
        return switch (key) {
            case "wall_base" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Wall piece");
            case "wall_corner" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Wall corner");
            case "wall_inner" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Inner wall corner");
            case "gate" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Gate");
            case "villager_house_small" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Small villager house (1 bed)");
            case "villager_house_medium" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Medium villager house (2 beds)");
            case "villager_house_large" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Large villager house (4 beds)");
            case "clear_farms" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Village fields");
            case "town_hall" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Town hall");
            case "storage" -> Component.translatableWithFallback("gui.workers.governor.step." + key, "Storage");
            default -> Component.translatable("gui.workers.governor.step." + key);
        };
    }

    /** Who needs it: a worker, a build, the crafter for a product, a workshop order. */
    private static Component forText(String key) {
        if (key.startsWith("e:")) return Component.translatable(key.substring(2));
        if (key.startsWith("s:")) return stepName(key.substring(2));
        if (key.startsWith("c:")) return itemName(key.substring(2));
        if (key.startsWith("o:")) return Component.translatable("gui.workers.governor.supply.for.order", itemName(key.substring(2)));
        if (key.equals("t")) return Component.translatable("gui.workers.governor.supply.for.spare");
        if (key.equals("p")) return Component.translatable("gui.workers.governor.supply.for.player_build");
        if (key.equals("v")) return Component.translatable("gui.workers.governor.supply.for.villagers");
        if (key.startsWith("x:")) return Component.translatableWithFallback("gui.workers.governor.supply.for.speciality", "Speciality %s", itemName(key.substring(2)));
        return Component.literal(key);
    }

    private static Component itemName(String id) {
        ResourceLocation location = ResourceLocation.tryParse(id);
        if (location == null) return Component.literal(id);
        return new ItemStack(BuiltInRegistries.ITEM.get(location)).getHoverName();
    }

    private void renderBuild(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        Font font = ctx.getFont();
        CompoundTag data = ctx.getData();
        int x = ctx.getLeft();
        int y = ctx.getTop() + 36;

        if (!data.getBoolean("checked")) {
            y = wrap(g, font, Component.translatable("gui.workers.governor.not_checked"), x, y, ctx.getWidth(), GRAY, 2);
        }
        // the list itself is a widget, drawn before this
        if (buildList != null) y = buildList.getListBottom() + 2;
        CompoundTag hovered = hoveredStep;
        hoveredStep = null;
        if (buildList == null || mouseY < buildList.getListTop() || mouseY >= buildList.getListBottom()) hovered = null;

        // what the land offers
        y += 4;
        int[] terrain = data.getIntArray("terrain");
        int[] thresholds = data.getIntArray("thresholds");
        if (terrain.length >= 4 && thresholds.length >= 5) {
            boolean animals = false;
            for (int count : data.getIntArray("animals")) if (count >= thresholds[4]) animals = true;
            String line = Component.translatable("gui.workers.governor.potential.water", terrain[1], thresholds[1]).getString() + DOT
                    + Component.translatable("gui.workers.governor.potential.forest", terrain[2], thresholds[2]).getString() + DOT
                    + Component.translatable("gui.workers.governor.potential.ground", terrain[3], thresholds[3]).getString() + DOT
                    + Component.translatable(animals ? "gui.workers.governor.potential.animals_yes" : "gui.workers.governor.potential.animals_no").getString();
            y = wrap(g, font, Component.literal(line), x, y, ctx.getWidth(), GRAY, 2);
        }

        // the last daily report
        ListTag report = data.getList("report", Tag.TAG_STRING);
        int bottom = ctx.getTop() + ctx.getHeight();
        for (int i = 0; i < report.size() && y + 10 <= bottom; i++) {
            Component line = GovernorProduction.parse(report.getString(i));
            if (line != null) y = wrap(g, font, line, x, y, ctx.getWidth(), TEXT, Math.max(1, (bottom - y) / 10));
        }
        // last, so it lies above the rest: all materials (the text shows four), the score, the priority
        if (openDropDown != null) renderDropDown(g, mouseX, mouseY);
        else if (hovered != null) renderStepTooltip(g, font, hovered, mouseX, mouseY);
    }

    private static Component priorityName(int priority) {
        String[] fallback = {"Auto", "Low", "Medium", "High"};
        int p = Math.max(0, Math.min(3, priority));
        return Component.translatableWithFallback("gui.workers.governor.priority." + p, fallback[p]);
    }

    private static void renderStepTooltip(GuiGraphics g, Font font, CompoundTag step, int mouseX, int mouseY) {
        List<Component> lines = new java.util.ArrayList<>();
        String reason = step.getString("reason");
        if (reason.equals("materials")) {
            // the status shows four items, the tooltip all of them
            lines.add(Component.translatableWithFallback("gui.workers.governor.tooltip.missing", "Missing:").withStyle(net.minecraft.ChatFormatting.GOLD));
            for (java.util.Map.Entry<Item, Integer> entry : GovernorProduction.decode(step.getString("arg")).entrySet()) {
                lines.add(Component.literal("  " + entry.getValue() + "x ").append(new ItemStack(entry.getKey()).getHoverName()));
            }
        } else if (!reason.isEmpty()) {
            // the status at the right of the entry is cut when it is long: here in full
            lines.add(GovernorProduction.reasonText(reason, step.getString("arg")));
        }
        if (step.contains("score")) {
            lines.add(Component.translatableWithFallback("gui.workers.governor.score", "Score: %s", step.getInt("score")));
            for (String part : step.getString("parts").split(";")) {
                int eq = part.indexOf('=');
                if (eq < 0) continue;
                String key = part.substring(0, eq);
                String value = part.substring(eq + 1);
                if (!value.startsWith("-")) value = "+" + value;
                lines.add(Component.literal("  " + value + " ").append(Component.translatableWithFallback("gui.workers.governor.score." + key, key)));
            }
        }
        if (ProductionStep.fromKey(step.getString("type")) != null) {
            lines.add(Component.translatableWithFallback("gui.workers.governor.tooltip.priority", "Click: change the priority"));
        }
        if (!lines.isEmpty()) g.renderComponentTooltip(font, lines, mouseX, mouseY);
    }

    /** Last, above the list. Closes when the mouse leaves it, like the group list of the garrison. */
    private void renderDropDown(GuiGraphics g, int mouseX, int mouseY) {
        if (openDropDown == null) return;
        if (!openDropDown.isMouseOver(mouseX, mouseY)) {
            openDropDown = null;
            return;
        }
        openDropDown.renderWidget(g, mouseX, mouseY, 0);
    }

    private void renderStock(GuiGraphics g, GovernorTabContext ctx, int mouseX, int mouseY) {
        Font font = ctx.getFont();
        CompoundTag data = ctx.getData();
        int x = ctx.getLeft();
        int y = ctx.getTop() + 20;

        int food = data.getInt("food");
        int foodMin = data.getInt("foodMin");
        g.drawString(font, Component.translatable("gui.workers.governor.food", food, foodMin), x, y, food < foodMin ? RED : GREEN, false);
        y += ROW;
        ListTag specials = data.getList("specials", Tag.TAG_COMPOUND);
        net.minecraft.network.chat.MutableComponent specialNames = Component.empty();
        boolean anySpecial = false;
        for (int i = 0; i < specials.size(); i++) {
            String special = specials.getCompound(i).getString("item");
            if (special.isEmpty()) continue;
            if (anySpecial) specialNames.append(", ");
            specialNames.append(itemName(special));
            anySpecial = true;
        }
        if (anySpecial) {
            g.drawString(font, fit(font, Component.translatable("gui.workers.governor.special", specialNames).getString(), ctx.getWidth()), x, y, GREEN, false);
            y += ROW;
        }
        String needs = data.getString("needs");
        boolean hoverNeeds = false;
        if (!needs.isEmpty()) {
            int top = y;
            y = wrap(g, font, Component.translatable("gui.workers.governor.needs", GovernorProduction.names(GovernorProduction.decode(needs))), x, y, ctx.getWidth(), ORANGE, 2);
            hoverNeeds = mouseX >= x && mouseX < x + ctx.getWidth() && mouseY >= top && mouseY < y;
        }
        if (!data.getBoolean("storage")) {
            g.drawString(font, Component.translatable("gui.workers.governor.reason.no_storage"), x, y, RED, false);
            if (hoverNeeds) renderItemTooltip(g, font, needs, mouseX, mouseY);
            return;
        }

        // two columns: item, count / minimum stock
        ListTag stock = data.getList("stock", Tag.TAG_COMPOUND);
        int colWidth = ctx.getWidth() / 2;
        int rows = Math.max(1, (ctx.getTop() + ctx.getHeight() - y) / 18);
        for (int i = 0; i < stock.size() && i < rows * 2; i++) {
            CompoundTag entry = stock.getCompound(i);
            Item item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(entry.getString("item")));
            if (item == Items.AIR) continue;
            int cx = x + (i / rows) * colWidth;
            int cy = y + (i % rows) * 18;
            ItemStack stack = new ItemStack(item);
            g.renderItem(stack, cx, cy);
            int count = entry.getInt("count");
            int min = entry.getInt("min");
            String text = min > 0 ? count + " / " + min : Integer.toString(count);
            g.drawString(font, fit(font, stack.getHoverName().getString(), colWidth - 70), cx + 20, cy + 4, TEXT, false);
            g.drawString(font, text, cx + colWidth - 8 - font.width(text), cy + 4, min > 0 && count < min ? RED : GRAY, false);
        }
        // the text shows four items, the tooltip all of them
        if (hoverNeeds) renderItemTooltip(g, font, needs, mouseX, mouseY);
    }

    /** All items of an encoded list ("64 minecraft:oak_planks;12 minecraft:glass"), one per line. */
    private static void renderItemTooltip(GuiGraphics g, Font font, String encoded, int mouseX, int mouseY) {
        List<Component> lines = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Item, Integer> entry : GovernorProduction.decode(encoded).entrySet()) {
            lines.add(Component.literal(entry.getValue() + "x ").append(new ItemStack(entry.getKey()).getHoverName()));
        }
        if (!lines.isEmpty()) g.renderComponentTooltip(font, lines, mouseX, mouseY);
    }

    private static int colorOf(int state) {
        return switch (state) {
            case GovernorProduction.STATE_DONE -> GREEN;
            case GovernorProduction.STATE_BUILDING -> ORANGE;
            case GovernorProduction.STATE_BLOCKED -> RED;
            default -> GRAY;
        };
    }

    private static String fit(Font font, String text, int width) {
        if (font.width(text) <= width) return text;
        return font.plainSubstrByWidth(text, width - font.width("\u2026")) + "\u2026";
    }

    private static int wrap(GuiGraphics g, Font font, Component text, int x, int y, int width, int color, int maxLines) {
        List<FormattedCharSequence> lines = font.split(text, width);
        for (int i = 0; i < Math.min(maxLines, lines.size()); i++) {
            g.drawString(font, lines.get(i), x, y, color, false);
            y += 10;
        }
        return y + 2;
    }
}
