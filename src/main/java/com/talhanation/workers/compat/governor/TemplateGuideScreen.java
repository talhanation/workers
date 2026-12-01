package com.talhanation.workers.compat.governor;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.client.gui.widgets.WorkersPanelList;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateSlot;
import com.talhanation.workers.world.template.TemplateValidator;
import com.talhanation.workers.world.template.WallLevel;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Overview of every template the Governor uses: per entry its icon, the keyword for the file name and what the
 * template must contain (work area, blocks, size). Makes it easy to build and name own templates.
 */
@OnlyIn(Dist.CLIENT)
public class TemplateGuideScreen extends Screen {

    private static final int ROW = 46;
    private static final int MAX_WIDTH = 380;
    private static final int TOP = 44;

    private final Screen parent;
    /** The template rows of the snapshot ("type" = slot, chosen, off, missing, count). */
    private final ListTag rows;
    @Nullable
    private WorkersPanelList<GuideEntry> list;
    /** Full text of the entry under the mouse, drawn after the list. */
    @Nullable
    private List<Component> tooltip;

    public TemplateGuideScreen(Screen parent, ListTag rows) {
        super(Component.translatableWithFallback("gui.workers.template_guide.title", "Templates and what they need"));
        this.parent = parent;
        this.rows = rows;
    }

    @Override
    protected void init() {
        int w = Math.min(MAX_WIDTH, this.width - 20);
        int left = (this.width - w) / 2;
        int height = Math.max(ROW, this.height - TOP - 34);
        list = new WorkersPanelList<>(left, TOP, w - 8, height, ROW);
        List<GuideEntry> entries = new ArrayList<>();
        boolean wall = false;
        for (int i = 0; i < rows.size(); i++) {
            CompoundTag row = rows.getCompound(i);
            Info info = info(row.getString("type"));
            if (info != null) entries.add(new GuideEntry(row, info));
            BuildingType type = TemplateSlot.type(row.getString("type"));
            wall |= type != null && type.isWall();
        }
        // no wall row from the server (older server): the pieces of the wall anyway
        if (!wall) {
            for (BuildingType type : new BuildingType[]{BuildingType.WALL_BASE, BuildingType.WALL_CORNER, BuildingType.WALL_INNER, BuildingType.GATE}) {
                CompoundTag row = new CompoundTag();
                row.putString("type", type.getKey());
                Info info = info(row.getString("type"));
                if (info != null) entries.add(new GuideEntry(row, info));
            }
        }
        list.setEntries(entries);
        this.addRenderableWidget(list);
        this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose())
                .bounds(this.width / 2 - 50, this.height - 26, 100, 20).build());
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) this.minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(g);
        tooltip = null;
        super.render(g, mouseX, mouseY, partialTick);
        g.drawCenteredString(this.font, this.title, this.width / 2, 10, 0xFFFFFF);
        Component hint = Component.translatableWithFallback("gui.workers.template_guide.hint",
                "File name: <biome>_<keyword>.nbt in workers/scan, e.g. plains_farm.nbt. Work buildings are also known by their work area.");
        int y = 22;
        for (var line : this.font.split(hint, Math.min(MAX_WIDTH, this.width - 20))) {
            if (y > TOP - 10) break;
            g.drawCenteredString(this.font, Component.literal(toText(line)), this.width / 2, y, 0xAAAAAA);
            y += 10;
        }
        if (tooltip != null) g.renderComponentTooltip(this.font, tooltip, mouseX, mouseY);
    }

    private static String toText(net.minecraft.util.FormattedCharSequence line) {
        StringBuilder text = new StringBuilder();
        line.accept((index, style, codePoint) -> {
            text.appendCodePoint(codePoint);
            return true;
        });
        return text.toString();
    }

    // ------------------------------------------------------------------ the entries

    /** An icon: an item, or the unit icon of a worker (21x21). */
    record Icon(@Nullable ItemStack item, @Nullable ResourceLocation texture) {
        static Icon of(Item item) {
            return new Icon(new ItemStack(item), null);
        }

        static Icon of(ItemStack stack) {
            return new Icon(stack, null);
        }

        static Icon unit(String name) {
            return new Icon(null, new ResourceLocation(WorkersMain.MOD_ID, "textures/gui/image/unit/" + name + ".png"));
        }

        void draw(GuiGraphics g, int x, int y) {
            if (item != null) g.renderItem(item, x, y);
            else if (texture != null) g.blit(texture, x, y, 16, 16, 0, 0, 21, 21, 21, 21);
        }
    }

    /** One thing the template must have. */
    record Need(Icon icon, Component text) {
    }

    /** Everything the guide shows of one slot. */
    record Info(Component name, Icon icon, String keyword, List<Need> needs) {
    }

    /** The guide entry of a slot, null if it is not one. */
    @Nullable
    static Info info(String slot) {
        BuildingType type = TemplateSlot.type(slot);
        if (type == null) return null;
        String job = TemplateSlot.job(slot);
        String size = TemplateSlot.size(slot);
        List<Need> needs = new ArrayList<>();

        if (job != null) {
            ItemStack site = jobSite(job);
            Component block = site.isEmpty() ? Component.literal(job) : site.getHoverName();
            needs.add(new Need(site.isEmpty() ? Icon.of(Items.BARRIER) : Icon.of(site),
                    Component.translatableWithFallback("gui.workers.template_guide.need.block", "Block: %s", block)));
            String keyword = job.substring(job.indexOf(':') + 1);
            return new Info(VillagerJobPlanner.workplaceName(job), site.isEmpty() ? Icon.of(Items.BARRIER) : Icon.of(site), keyword, needs);
        }

        Component name = size != null ? WorkersGovernorTab.stepName("villager_house_" + size) : WorkersGovernorTab.stepName(type.getKey());
        switch (type) {
            case WORKER_HOUSE -> {
                needs.add(area("homearea"));
                needs.add(block(Items.WHITE_BED));
                needs.add(block(Items.OAK_DOOR));
                needs.add(block(Items.CHEST));
                needs.add(space());
                return new Info(name, Icon.of(Items.RED_BED), "worker_house", needs);
            }
            case VILLAGER_HOUSE -> {
                int index = Math.max(0, TemplateSlot.sizeIndex(size));
                String beds = switch (index) {
                    case 0 -> "1";
                    case 1 -> "2-3";
                    default -> "4+";
                };
                needs.add(new Need(Icon.of(Items.WHITE_BED),
                        Component.translatableWithFallback("gui.workers.template_guide.need.beds", "Beds: %s", beds)));
                needs.add(block(Items.OAK_DOOR));
                needs.add(space());
                needs.add(new Need(Icon.of(Items.BARRIER),
                        Component.translatableWithFallback("gui.workers.template_guide.need.no_home", "No home area")));
                return new Info(name, Icon.of(Items.WHITE_BED), "villager_house" + (size != null ? "_" + size : ""), needs);
            }
            case TOWN_HALL -> {
                needs.add(block(Items.CHEST));
                needs.add(block(Items.OAK_DOOR));
                return new Info(name, Icon.of(Items.BELL), "town_hall", needs);
            }
            case ROAD -> {
                needs.add(size("2 x 2", Items.DIRT_PATH));
                needs.add(new Need(Icon.of(Items.LADDER),
                        Component.translatableWithFallback("gui.workers.template_guide.need.max_height", "At most %s high", 3)));
                return new Info(name, Icon.of(Items.DIRT_PATH), "road", needs);
            }
            case WALL_BASE, WALL_CORNER, WALL_INNER, GATE -> {
                // a level of the wall: "<material>_wall_base_<n>", the gate "<material>_gate_<n>"
                WallLevel level = TemplateSlot.level(slot);
                if (level == null) level = new WallLevel(WallLevel.DEFAULT_MATERIAL, 0);
                boolean wood = level.material().equals("wooden");
                Item icon = type == BuildingType.GATE ? (wood ? Items.OAK_FENCE_GATE : Items.IRON_BARS)
                        : wood ? Items.OAK_FENCE : Items.COBBLESTONE_WALL;
                if (type == BuildingType.GATE) {
                    needs.add(new Need(Icon.of(icon),
                            Component.translatableWithFallback("gui.workers.template_guide.need.gate", "%s blocks long (one chunk side), at most %s deep",
                                    TemplateValidator.CHUNK, TemplateValidator.CHUNK)));
                } else {
                    needs.add(size(TemplateValidator.WALL_PIECE + " x " + TemplateValidator.WALL_PIECE, icon));
                }
                // every level is built over the one before: only what is new is needed
                if (level.number() > 0 || !level.material().equals(WallLevel.MATERIALS.get(0))) {
                    needs.add(new Need(Icon.of(Items.SCAFFOLDING), Component.translatableWithFallback("gui.workers.template_guide.need.upgrade",
                            "Built over the level before, on the same place: keep its blocks, add to them")));
                }
                String kind = switch (type) {
                    case WALL_CORNER -> "wall_corner";
                    case WALL_INNER -> "wall_inner";
                    case GATE -> "gate";
                    default -> "wall_base";
                };
                // the keyword is enough ("wall_corner"); a level in the name ("wooden_wall_corner_0") only orders
                // the server's own templates into the levels the Governor builds without a choice
                String keyword = TemplateSlot.level(slot) == null ? kind : level.material() + "_" + kind + "_" + level.number();
                return new Info(WorkersGovernorTab.stepName(slot), Icon.of(icon), keyword, needs);
            }
            default -> {
            }
        }
        // a work building: its work area, a few need blocks for the work
        String area = type.getWorkArea();
        if (area == null) return new Info(name, Icon.of(Items.PAPER), type.getKey(), needs);
        String areaName = area.substring(area.indexOf(':') + 1);
        needs.add(area(areaName));
        if (type == BuildingType.STORAGE) needs.add(block(Items.CHEST));
        if (type == BuildingType.WORKSHOP) {
            needs.add(block(Items.CRAFTING_TABLE));
            needs.add(block(Items.FURNACE));
        }
        return new Info(name, areaIcon(areaName), type.getKey(), needs);
    }

    /** The icon of a work area: the unit icon of the worker who works there. */
    static Icon areaIcon(String area) {
        return switch (area) {
            case "croparea" -> Icon.unit("farmer");
            case "lumberarea" -> Icon.unit("lumberjack");
            case "fishingarea" -> Icon.unit("fisherman");
            case "animalpenarea" -> Icon.unit("animal_farmer");
            case "miningarea" -> Icon.unit("miner");
            case "marketarea" -> Icon.unit("merchant");
            case "storagearea" -> Icon.unit("storekeeper");
            case "kitchenarea" -> Icon.unit("cook");
            case "workshoparea" -> Icon.unit("craftsman");
            case "homearea" -> Icon.of(Items.RED_BED);
            default -> Icon.of(Items.PAPER);
        };
    }

    private static Need area(String area) {
        Component name = Component.translatableWithFallback("gui.workers.template_guide.area." + area, areaFallback(area));
        return new Need(areaIcon(area), Component.translatableWithFallback("gui.workers.template_guide.need.area", "Work area: %s", name));
    }

    private static String areaFallback(String area) {
        return switch (area) {
            case "croparea" -> "Crop Area";
            case "lumberarea" -> "Lumber Area";
            case "fishingarea" -> "Fishing Area";
            case "animalpenarea" -> "Animal Pen";
            case "miningarea" -> "Mining Area";
            case "marketarea" -> "Market Area";
            case "storagearea" -> "Storage Area";
            case "kitchenarea" -> "Kitchen Area";
            case "workshoparea" -> "Workshop Area";
            case "homearea" -> "Home Area";
            default -> area;
        };
    }

    private static Need block(Item item) {
        return new Need(Icon.of(item), Component.translatableWithFallback("gui.workers.template_guide.need.block", "Block: %s",
                new ItemStack(item).getHoverName()));
    }

    private static Need space() {
        return new Need(Icon.of(Items.OAK_PLANKS), Component.translatableWithFallback("gui.workers.template_guide.need.space",
                "Room: %s floor blocks per bed, 2 high, under a roof", TemplateValidator.FLOOR_CELLS_PER_BED));
    }

    private static Need size(String size, Item icon) {
        return new Need(Icon.of(icon), Component.translatableWithFallback("gui.workers.template_guide.need.size", "Size: %s blocks", size));
    }

    /** The item of the job site block of a profession (barrel for the fisherman ...), empty if none is known. */
    static ItemStack jobSite(String job) {
        ResourceLocation id = ResourceLocation.tryParse(job);
        if (id == null) return ItemStack.EMPTY;
        VillagerProfession profession = BuiltInRegistries.VILLAGER_PROFESSION.get(id);
        if (profession == null || profession == VillagerProfession.NONE) return ItemStack.EMPTY;
        for (Holder.Reference<PoiType> poi : BuiltInRegistries.POINT_OF_INTEREST_TYPE.holders().toList()) {
            if (!profession.acquirableJobSite().test(poi)) continue;
            for (BlockState state : poi.value().matchingStates()) {
                Item item = state.getBlock().asItem();
                if (item != Items.AIR) return new ItemStack(item);
            }
        }
        return ItemStack.EMPTY;
    }

    private class GuideEntry extends WorkersPanelList.Entry<GuideEntry> {
        private final CompoundTag row;
        private final Info info;

        GuideEntry(CompoundTag row, Info info) {
            this.row = row;
            this.info = info;
        }

        @Override
        protected WorkersPanelList<GuideEntry> getList() {
            return TemplateGuideScreen.this.list;
        }

        @Override
        protected void renderContent(GuiGraphics g, int index, int top, int left, int width, int height, int mouseX, int mouseY, boolean hovered, float partialTick) {
            Font font = TemplateGuideScreen.this.font;
            int right = left + width - 4;
            // the big icon at the left
            g.fill(left + 3, top + 3, left + 25, top + 25, 0xFF2A2A2A);
            info.icon().draw(g, left + 6, top + 6);
            int x = left + 30;

            // first row: the name, at the right which template the claim uses now
            Component status = WorkersGovernorTab.templateInfo(row);
            boolean bad = row.getBoolean("missing") || (!row.getBoolean("off") && row.getString("chosen").isEmpty() && row.getInt("count") == 0);
            int statusWidth = Math.min(font.width(status), (right - x) / 2);
            g.drawString(font, font.plainSubstrByWidth(info.name().getString(), right - x - statusWidth - 6), x, top + 4, WorkersPanelList.TEXT_COLOR, false);
            g.drawString(font, font.plainSubstrByWidth(status.getString(), statusWidth), right - statusWidth, top + 4,
                    bad ? WorkersPanelList.TEXT_RED : row.getString("chosen").isEmpty() ? WorkersPanelList.TEXT_GRAY : WorkersPanelList.TEXT_GREEN, false);

            // second row: the keyword of the file name
            Component keyword = Component.translatableWithFallback("gui.workers.template_guide.keyword", "Keyword: %s",
                    Component.literal(info.keyword()).withStyle(ChatFormatting.YELLOW));
            g.drawString(font, keyword, x, top + 16, WorkersPanelList.TEXT_GRAY, false);

            // third row: what it needs, each with its icon, as many as fit
            int nx = x;
            int ny = top + 27;
            boolean cut = false;
            for (Need need : info.needs()) {
                String text = need.text().getString();
                int w = 18 + font.width(text) + 8;
                if (nx + w > right) {
                    cut = true;
                    break;
                }
                need.icon().draw(g, nx, ny);
                g.drawString(font, text, nx + 18, ny + 4, WorkersPanelList.TEXT_COLOR, false);
                nx += w;
            }
            if (cut && nx + 10 <= right) g.drawString(font, "...", nx, ny + 4, WorkersPanelList.TEXT_GRAY, false);

            if (hovered) {
                List<Component> lines = new ArrayList<>();
                lines.add(info.name().copy().withStyle(ChatFormatting.WHITE));
                lines.add(keyword);
                for (Need need : info.needs()) lines.add(Component.literal("• ").append(need.text()).withStyle(ChatFormatting.GRAY));
                lines.add(status.copy().withStyle(bad ? ChatFormatting.RED : ChatFormatting.DARK_GRAY));
                tooltip = lines;
            }
        }
    }

    /** The rows of a snapshot, for opening the screen from the build tab. */
    static ListTag rowsOf(CompoundTag data) {
        return data.getList("templates", Tag.TAG_COMPOUND).copy();
    }
}
