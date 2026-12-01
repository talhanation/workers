package com.talhanation.workers.client.gui;

import com.talhanation.recruits.client.gui.widgets.RecruitsCheckBox;
import com.talhanation.recruits.client.gui.widgets.ScrollDropDownMenu;
import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.entities.MerchantEntity;
import com.talhanation.workers.network.MessageImportMerchantTrades;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;
import java.util.List;

/** Chooses a trade list of the scan folder and gives it to the merchant (like choosing the Governor templates). */
@OnlyIn(Dist.CLIENT)
public class MerchantTradeImportScreen extends Screen {

    private static final int WIDTH = 260;

    private final Screen parent;
    private final MerchantEntity merchant;
    private List<String> files = List.of();
    private String file;
    private boolean replace;
    @Nullable
    private ScrollDropDownMenu<String> fileMenu;

    public MerchantTradeImportScreen(Screen parent, MerchantEntity merchant) {
        super(Component.translatableWithFallback("gui.workers.merchant_import.title", "Import trades"));
        this.parent = parent;
        this.merchant = merchant;
        this.file = MerchantTradeFiles.readLast();
    }

    @Override
    protected void init() {
        int left = (this.width - WIDTH) / 2;
        int y = this.height / 2 - 40;
        files = MerchantTradeFiles.list();
        if (!files.contains(file)) file = files.isEmpty() ? "" : files.get(0);
        if (!files.isEmpty()) {
            fileMenu = new ScrollDropDownMenu<>(file, left, y, WIDTH, 16, files,
                    f -> this.font.plainSubstrByWidth(f, WIDTH - 20), f -> file = f);
        }
        this.addRenderableWidget(new RecruitsCheckBox(left, y + 62, WIDTH, 20,
                Component.translatableWithFallback("gui.workers.merchant_import.replace", "Replace my trades"), replace, b -> replace = b));
        Button select = Button.builder(Component.translatableWithFallback("gui.workers.merchant_import.select", "Import"), b -> select())
                .bounds(this.width / 2 - 102, y + 100, 100, 20).build();
        select.active = !files.isEmpty();
        this.addRenderableWidget(select);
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
        g.drawString(this.font, Component.translatableWithFallback("gui.workers.merchant_import.file", "Trade file of workers/scan:"),
                left, y - 12, 0xAAAAAA, false);
        Component hint = files.isEmpty()
                ? Component.translatableWithFallback("gui.workers.merchant_import.none", "No trade files in workers/scan. Export the trades of a merchant first.")
                : Component.translatableWithFallback("gui.workers.merchant_import.hint", "The trades of the file are added to this merchant as your trades.");
        int hy = y + 22;
        for (var line : this.font.split(hint, WIDTH)) {
            g.drawString(this.font, line, left, hy, 0xAAAAAA, false);
            hy += 10;
        }
        // the list lies above everything else
        if (fileMenu != null) fileMenu.render(g, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (fileMenu != null && fileMenu.isMouseOver(mouseX, mouseY)) {
            fileMenu.onMouseClick(mouseX, mouseY);
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public void mouseMoved(double mouseX, double mouseY) {
        if (fileMenu != null) fileMenu.onMouseMove(mouseX, mouseY);
        super.mouseMoved(mouseX, mouseY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        if (fileMenu != null && fileMenu.mouseScrolled(mouseX, mouseY, delta)) return true;
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (fileMenu != null && fileMenu.mouseReleased(mouseX, mouseY, button)) return true;
        return super.mouseReleased(mouseX, mouseY, button);
    }

    private void select() {
        CompoundTag tag = file.isEmpty() ? null : MerchantTradeFiles.load(file);
        Minecraft mc = Minecraft.getInstance();
        if (tag == null) {
            if (mc.player != null) mc.player.displayClientMessage(Component.translatableWithFallback("chat.workers.merchant_import.unreadable",
                    "%s is no trade file", file).withStyle(ChatFormatting.RED), false);
            return;
        }
        MerchantTradeFiles.writeLast(file);
        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageImportMerchantTrades(merchant.getUUID(), tag, replace));
        onClose();
    }
}
