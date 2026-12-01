package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.client.gui.widgets.ScrollDropDownMenu;
import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.network.MessageGovernorTemplate;
import com.talhanation.workers.world.StructureManager;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateIndex;
import com.talhanation.workers.world.template.TemplateInfo;
import com.talhanation.workers.world.template.TemplateSlot;
import com.talhanation.workers.world.template.TemplateValidator;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Chooses all templates of the Governor at once: the player picks a folder of his scan folder (remembered), every
 * template in it is checked like on the server and the best one per building is sent. Templates that can not be
 * used are named in the chat, with the reason.
 */
@OnlyIn(Dist.CLIENT)
public class TemplateAutoSelectScreen extends Screen {

    /** The folder chosen last, "" = the whole scan folder. Kept in a small file beside the scan folder. */
    private static final String FOLDER_FILE = "governor_template_folder.txt";
    /** Folders deeper than this are not listed. */
    private static final int MAX_DEPTH = 4;
    private static final int WIDTH = 260;

    private final Screen parent;
    private final UUID claim;
    /** The template rows of the snapshot ("type" = slot, "off" = no template on purpose). */
    private final ListTag rows;
    private String folder;
    @Nullable
    private ScrollDropDownMenu<String> folderMenu;

    public TemplateAutoSelectScreen(Screen parent, UUID claim, ListTag rows) {
        super(Component.translatableWithFallback("gui.workers.template_auto.title", "Choose all templates"));
        this.parent = parent;
        this.claim = claim;
        this.rows = rows;
        this.folder = readFolder();
    }

    private static Path scanRoot() {
        return Path.of(Minecraft.getInstance().gameDirectory.getAbsolutePath(), "workers", "scan");
    }

    private static String readFolder() {
        Path file = scanRoot().getParent().resolve(FOLDER_FILE);
        try {
            if (Files.isRegularFile(file)) {
                String text = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (text.isEmpty() || Files.isDirectory(scanRoot().resolve(text))) return text;
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return "";
    }

    private static void writeFolder(String folder) {
        try {
            Files.writeString(scanRoot().getParent().resolve(FOLDER_FILE), folder, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    /** The folders of the scan folder, "" for the whole one; the templates the server saved for claims are left out. */
    private static List<String> folders() {
        List<String> list = new ArrayList<>();
        list.add("");
        Path root = scanRoot();
        if (!Files.isDirectory(root)) return list;
        try (Stream<Path> paths = Files.walk(root, MAX_DEPTH)) {
            paths.filter(Files::isDirectory).filter(p -> !p.equals(root)).forEach(dir -> {
                String rel = root.relativize(dir).toString().replace('\\', '/');
                if (rel.equals(TemplateIndex.CLAIM_FOLDER) || rel.startsWith(TemplateIndex.CLAIM_FOLDER + "/")) return;
                if (rel.startsWith(".") || rel.contains("/.")) return;
                list.add(rel);
            });
        } catch (IOException ignored) {
        }
        list.sort(Comparator.naturalOrder());
        return list;
    }

    private static String folderLabel(String folder) {
        return folder.isEmpty()
                ? Component.translatableWithFallback("gui.workers.template_auto.all", "workers/scan (all)").getString()
                : folder;
    }

    @Override
    protected void init() {
        int left = (this.width - WIDTH) / 2;
        int y = this.height / 2 - 40;
        List<String> options = folders();
        if (!options.contains(folder)) folder = "";
        folderMenu = new ScrollDropDownMenu<>(folder, left, y, WIDTH, 16, options,
                f -> this.font.plainSubstrByWidth(folderLabel(f), WIDTH - 20), f -> folder = f);
        this.addRenderableWidget(Button.builder(Component.translatableWithFallback("gui.workers.template_auto.select", "Select"), b -> select())
                .bounds(this.width / 2 - 102, y + 100, 100, 20).build());
        this.addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
                .bounds(this.width / 2 + 2, y + 100, 100, 20).build());
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) this.minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(g);
        super.render(g, mouseX, mouseY, partialTick);
        int left = (this.width - WIDTH) / 2;
        int y = this.height / 2 - 40;
        g.drawCenteredString(this.font, this.title, this.width / 2, y - 34, 0xFFFFFF);
        g.drawString(this.font, Component.translatableWithFallback("gui.workers.template_auto.folder", "Folder with the templates:"),
                left, y - 12, 0xAAAAAA, false);
        Component hint = Component.translatableWithFallback("gui.workers.template_auto.hint",
                "Every template in the folder is checked. For each building the fitting one is chosen; what can not be used is named in the chat with the reason.");
        int hy = y + 26;
        for (var line : this.font.split(hint, WIDTH)) {
            g.drawString(this.font, line, left, hy, 0xAAAAAA, false);
            hy += 10;
        }
        // the list lies above everything else
        if (folderMenu != null) folderMenu.render(g, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (folderMenu != null && folderMenu.isMouseOver(mouseX, mouseY)) {
            folderMenu.onMouseClick(mouseX, mouseY);
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public void mouseMoved(double mouseX, double mouseY) {
        if (folderMenu != null) folderMenu.onMouseMove(mouseX, mouseY);
        super.mouseMoved(mouseX, mouseY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        if (folderMenu != null && folderMenu.mouseScrolled(mouseX, mouseY, delta)) return true;
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (folderMenu != null && folderMenu.mouseReleased(mouseX, mouseY, button)) return true;
        return super.mouseReleased(mouseX, mouseY, button);
    }

    // ------------------------------------------------------------------ choosing

    /** A template of the folder that can be used. */
    private record Candidate(String path, TemplateInfo info, CompoundTag nbt) {
    }

    private void select() {
        writeFolder(folder);
        Minecraft mc = Minecraft.getInstance();
        // back to the Governor first: his screen takes the answers of the server
        mc.setScreen(parent);
        if (mc.player == null) return;

        Path root = scanRoot();
        Path dir = folder.isEmpty() ? root : root.resolve(folder);
        List<String> files = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> paths = Files.walk(dir)) {
                paths.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".nbt")).forEach(file -> {
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    if (rel.startsWith(TemplateIndex.CLAIM_FOLDER + "/")) return;
                    files.add(rel);
                });
            } catch (IOException ignored) {
            }
        }
        files.sort(Comparator.comparing(TemplateAutoSelectScreen::fileName));
        if (files.isEmpty()) {
            message(Component.translatableWithFallback("chat.workers.template_auto.empty", "No templates in %s", folderLabel(folder))
                    .withStyle(ChatFormatting.RED));
            return;
        }

        // every file checked like on the server: readable, a type by name or content, its content complete
        List<Candidate> candidates = new ArrayList<>();
        int unusable = 0;
        for (String rel : files) {
            String name = fileName(rel);
            CompoundTag nbt = StructureManager.loadScanNbt(rel.substring(0, rel.length() - ".nbt".length()));
            if (nbt == null || !nbt.contains("blocks")) {
                unusable++;
                reject(name, Component.translatableWithFallback("chat.workers.template_auto.unreadable", "can not be read"));
                continue;
            }
            TemplateValidator.Content content = TemplateValidator.read(nbt);
            BuildingType type = TemplateValidator.detectType(name, content);
            if (type == null) {
                unusable++;
                reject(name, Component.translatableWithFallback("chat.workers.template_auto.unknown",
                        "not recognised: no keyword in the name and no work area, bed or job site block in it"));
                continue;
            }
            String reason = TemplateValidator.validate(type, content, name);
            if (reason != null) {
                unusable++;
                reject(name, Component.translatable(reason));
                continue;
            }
            TemplateInfo info = new TemplateInfo(rel, null, null, type, null, content.width, content.height, content.depth,
                    content.beds, content.homeAreas, content.jobs, 0L);
            candidates.add(new Candidate(rel, info, nbt));
        }

        // per building the best template: named for it, not yet used for another, then by name
        Map<String, Candidate> chosen = new LinkedHashMap<>();
        Set<String> used = new HashSet<>();
        List<String> slots = new ArrayList<>();
        Set<String> off = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            CompoundTag row = rows.getCompound(i);
            if (row.getBoolean("off")) off.add(row.getString("type"));
            else slots.add(row.getString("type"));
        }
        for (String slot : slots) {
            Candidate best = null;
            int bestScore = -1;
            for (Candidate candidate : candidates) {
                if (!TemplateSlot.fits(candidate.info(), slot)) continue;
                int score = (TemplateSlot.matchesFileName(slot, candidate.info().name()) ? 2 : 0) + (used.contains(candidate.path()) ? 0 : 1);
                // a wall piece or gate: of several, the one of the lowest level in its name (the Governor's first wall)
                if (score > bestScore || score == bestScore && best != null && lowerWallLevel(candidate, best)) {
                    bestScore = score;
                    best = candidate;
                }
            }
            if (best == null) continue;
            chosen.put(slot, best);
            used.add(best.path());
        }

        // the valid ones that got no building: why
        for (Candidate candidate : candidates) {
            if (used.contains(candidate.path())) continue;
            Component why = Component.translatableWithFallback("chat.workers.template_auto.not_needed",
                    "fits no building of the Governor, or another template was chosen for it");
            for (Map.Entry<String, Candidate> entry : chosen.entrySet()) {
                if (!TemplateSlot.fits(candidate.info(), entry.getKey())) continue;
                why = Component.translatableWithFallback("chat.workers.template_auto.other", "%s takes %s",
                        slotName(entry.getKey()), entry.getValue().info().name());
                break;
            }
            message(Component.literal(candidate.info().name() + ": ").append(why).withStyle(ChatFormatting.GRAY));
        }

        // sent to the server, which checks them again; "!" = no chat line per template
        for (Map.Entry<String, Candidate> entry : chosen.entrySet()) {
            Candidate candidate = entry.getValue();
            WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageGovernorTemplate(claim, "!" + entry.getKey(), candidate.path(), candidate.nbt()));
        }
        message(Component.translatableWithFallback("chat.workers.template_auto.done",
                "%s templates sent to the Governor, %s of %s files can not be used", chosen.size(), unusable, files.size())
                .withStyle(chosen.isEmpty() ? ChatFormatting.RED : ChatFormatting.GREEN));
    }

    private static Component slotName(String slot) {
        TemplateGuideScreen.Info info = TemplateGuideScreen.info(slot);
        return info != null ? info.name() : Component.literal(slot);
    }

    private static void reject(String name, Component reason) {
        message(Component.literal(name + ": ").append(reason).withStyle(ChatFormatting.RED));
    }

    private static void message(Component text) {
        if (Minecraft.getInstance().player != null) Minecraft.getInstance().player.displayClientMessage(text, false);
    }

    /** File name without folder and extension. */
    private static String fileName(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.endsWith(".nbt") ? name.substring(0, name.length() - 4) : name;
    }

    /** Has {@code a} a lower wall level in its name than {@code b} (one without a level comes last)? */
    private static boolean lowerWallLevel(Candidate a, Candidate b) {
        BuildingType type = a.info().type();
        if (type == null || !type.isWall()) return false;
        com.talhanation.workers.world.template.WallLevel la = com.talhanation.workers.world.template.WallLevel.ofFileName(a.info().name());
        com.talhanation.workers.world.template.WallLevel lb = com.talhanation.workers.world.template.WallLevel.ofFileName(b.info().name());
        if (la == null) return false;
        return lb == null || com.talhanation.workers.world.template.WallLevel.ORDER.compare(la, lb) < 0;
    }
}
