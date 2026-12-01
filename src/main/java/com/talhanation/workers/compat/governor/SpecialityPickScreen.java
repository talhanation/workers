package com.talhanation.workers.compat.governor;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.client.gui.widgets.ItemSearchWidget;
import com.talhanation.workers.network.MessageGovernorProduction;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.client.gui.widget.ExtendedButton;

import java.util.UUID;

/**
 * Chooses the item of a speciality slot of the Governor (supply tab): the item search, and quick buttons for the
 * kinds of work (mining, wood, farming, fishing) that put in a typical item of them.
 */
@OnlyIn(Dist.CLIENT)
public class SpecialityPickScreen extends Screen {

    /** The kinds of work and the item that stands for them. */
    private static final Object[][] QUICK = {
            {"mining", "Mining", Items.IRON_INGOT},
            {"wood", "Wood", Items.OAK_LOG},
            {"farming", "Farming", Items.WHEAT},
            {"fishing", "Fishing", Items.COD},
    };
    private static final int QUICK_HEIGHT = 16;

    private final Screen parent;
    private final UUID claim;
    private final int slot;
    private ItemSearchWidget search;

    public SpecialityPickScreen(Screen parent, UUID claim, int slot) {
        super(Component.translatableWithFallback("gui.workers.governor.special.pick", "Choose a speciality"));
        this.parent = parent;
        this.claim = claim;
        this.slot = slot;
    }

    private int left() {
        return (this.width - ItemSearchWidget.WIDTH) / 2;
    }

    private int top() {
        int height = 20 + QUICK_HEIGHT * 2 + 4 + 18 + ItemSearchWidget.ROWS * ItemSearchWidget.CELL + 26;
        return Math.max(4, (this.height - height) / 2);
    }

    @Override
    protected void init() {
        int left = left();
        int y = top() + 14;
        // the kinds of work, two per row
        int half = (ItemSearchWidget.WIDTH - 2) / 2;
        for (int i = 0; i < QUICK.length; i++) {
            String key = (String) QUICK[i][0];
            Item item = (Item) QUICK[i][2];
            int bx = left + (i % 2) * (half + 2);
            int by = y + (i / 2) * (QUICK_HEIGHT + 2);
            ExtendedButton button = new ExtendedButton(bx, by, half, QUICK_HEIGHT,
                    Component.translatableWithFallback("gui.workers.governor.special.kind." + key, (String) QUICK[i][1]), b -> choose(item));
            button.setTooltip(Tooltip.create(new ItemStack(item).getHoverName()));
            this.addRenderableWidget(button);
        }
        y += 2 * (QUICK_HEIGHT + 2) + 4;

        if (search == null) search = new ItemSearchWidget(this.font, left, y, item -> true);
        else search.setPosition(left, y);
        this.addRenderableWidget(search.getBox());
        this.setInitialFocus(search.getBox());

        int bottom = y + 18 + ItemSearchWidget.ROWS * ItemSearchWidget.CELL + 6;
        this.addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
                .bounds(this.width / 2 - 50, bottom, 100, 20).build());
    }

    private void choose(Item item) {
        if (item == null || item == Items.AIR) return;
        String id = BuiltInRegistries.ITEM.getKey(item).toString();
        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageGovernorProduction(claim, GovernorProductionPackets.SET_SPECIAL, slot + "|" + id));
        onClose();
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(g);
        g.drawCenteredString(this.font, this.title, this.width / 2, top(), 0xFFFFFF);
        super.render(g, mouseX, mouseY, partialTick);
        search.render(g, mouseX, mouseY);
        search.renderTooltip(g, mouseX, mouseY, Component.translatableWithFallback("gui.workers.governor.special.pick_hint",
                "Click: make it a speciality of the claim"));
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        ItemStack stack = search.getItemAt(mouseX, mouseY);
        if (stack != null && button == 0) {
            choose(stack.getItem());
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        if (search.mouseScrolled(mouseX, mouseY, delta)) return true;
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (search.keyPressed(keyCode, scanCode, modifiers)) return true;
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) this.minecraft.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
