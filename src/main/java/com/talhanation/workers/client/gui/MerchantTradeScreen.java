package com.talhanation.workers.client.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import com.talhanation.recruits.client.gui.widgets.RecruitsCheckBox;
import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.client.WorkersClientManager;
import com.talhanation.workers.entities.MerchantEntity;
import com.talhanation.workers.inventory.MerchantTradeContainer;
import com.talhanation.workers.network.MessageDoTradeWithMerchant;
import com.talhanation.workers.network.MessageMoveMerchantTrade;
import com.talhanation.workers.network.MessageRequestMerchantMemory;
import com.talhanation.workers.network.MessageSetFarTrader;
import com.talhanation.workers.network.MessageUpdateMerchant;
import com.talhanation.workers.network.MessageUpdateMerchantTrade;
import com.talhanation.workers.world.VillagerPriceTable;
import com.talhanation.workers.world.WorkersMerchantTrade;
import de.maxhenkel.corelib.inventory.ScreenBase;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.gui.widget.ExtendedButton;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;

public class MerchantTradeScreen extends ScreenBase<MerchantTradeContainer> {

    private static final ResourceLocation RESOURCE_LOCATION = new ResourceLocation(WorkersMain.MOD_ID,"textures/gui/merchant.png" );
    private static final ResourceLocation ARROW_IMAGE = new ResourceLocation(WorkersMain.MOD_ID, "textures/gui/arrow.png");
    private static final MutableComponent BUTTON_ADD = Component.translatable("gui.workers.button.add");
    private static final MutableComponent BUTTON_EDIT = Component.translatable("gui.workers.button.edit");
    private static final MutableComponent BUTTON_REMOVE = Component.translatable("gui.workers.button.remove");
    private static final MutableComponent BUTTON_COPY = Component.translatable("gui.workers.button.copy");
    private static final MutableComponent BUTTON_TRADE = Component.translatable("gui.workers.button.trade");
    private static final MutableComponent TEXT_CREATIVE = Component.translatable("gui.workers.text.creative");
    private static final MutableComponent TEXT_DAILY_REFRESH = Component.translatable("gui.workers.text.dailyRefresh");
    private static final MutableComponent TEXT_FAR_TRADER = Component.translatable("gui.workers.checkbox.farTrader");
    private static final MutableComponent TOOLTIP_FAR_TRADER = Component.translatable("gui.workers.checkbox.tooltip.farTrader");
    private static final MutableComponent BUTTON_KNOWN_MARKETS = Component.translatable("gui.workers.button.knownMarkets");
    private static final MutableComponent BUTTON_EXPORT = Component.translatableWithFallback("gui.workers.button.exportTrades", "Export");
    private static final MutableComponent BUTTON_IMPORT = Component.translatableWithFallback("gui.workers.button.importTrades", "Import");
    private static final MutableComponent TOOLTIP_EXPORT = Component.translatableWithFallback("gui.workers.tooltip.exportTrades",
            "Saves all trades of this merchant as an .nbt file in workers/scan/merchant_trades");
    private static final MutableComponent TOOLTIP_IMPORT = Component.translatableWithFallback("gui.workers.tooltip.importTrades",
            "Gives this merchant the trades of an exported file of workers/scan");
    private static final int fontColor = 4210752;

    private static final int LIST_X       = 5;
    private static final int LIST_Y       = 18;
    private static final int LIST_W       = 85;
    private static final int LIST_H       = 170;
    private static final int LIST_ITEM_H  = 28;  // was 40, compacted like CourierScreen

    private final MerchantEntity merchantEntity;
    private final Player player;
    private final boolean isOwner;
    public WorkersMerchantTrade selection;
    public MerchantTradeContainer tradeContainer;
    private ExtendedButton tradeButton;
    private ExtendedButton addEditTradeButton;
    private ExtendedButton removeTradeButton;
    private RecruitsCheckBox creativeCheckbox;
    private RecruitsCheckBox dailyRefreshCheckbox;
    private ExtendedButton copyTradeButton;
    private ExtendedButton moveUpButton;
    private ExtendedButton moveDownButton;
    private boolean isCreative;
    private boolean isDailyRefresh;
    private boolean isFarTrader;
    private ItemStack hoveredTooltipStack = ItemStack.EMPTY;
    private int hoveredTooltipX = 0;
    private int hoveredTooltipY = 0;
    private TradeList tradeList;

    // Remembers the trade-list scroll position per merchant across screen rebuilds
    // and reopenings (switching to add/edit and back creates a NEW screen instance,
    // which would otherwise reset the scroll). Static so it survives that recreation.
    private static final Map<UUID, Double> SCROLL_MEMORY = new HashMap<>();

    public MerchantTradeScreen(MerchantTradeContainer tradeContainer, Inventory playerInventory, Component title) {
        super(RESOURCE_LOCATION, tradeContainer, playerInventory, Component.empty());
        this.tradeContainer = tradeContainer;
        this.merchantEntity = tradeContainer.getMerchantEntity();
        this.player = playerInventory.player;
        this.isOwner = player.getUUID().equals(merchantEntity.getOwnerUUID());
        imageWidth = 256;
        imageHeight = 197;
    }

    @Override
    protected void init() {
        super.init();
        this.isCreative = merchantEntity.isCreative();
        this.isFarTrader = merchantEntity.isFarTrader();
        this.isDailyRefresh = merchantEntity.isDailyRefresh();
        this.setWidgets();
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        // trades added or removed on the server (an import): the list is built again
        int count = merchantEntity.getTrades().size();
        if (lastTradeCount >= 0 && count != lastTradeCount) {
            lastTradeCount = count;
            this.selection = null;
            setWidgets();
        }
        lastTradeCount = count;
    }

    private int lastTradeCount = -1;

    public void setWidgets(){
        this.saveScroll();
        this.clearWidgets();

        int listLeft   = leftPos + LIST_X;
        int listTop    = topPos  + LIST_Y;
        int listBottom = listTop + LIST_H;

        this.tradeList = new TradeList(Minecraft.getInstance(), LIST_W, LIST_H, listTop, listBottom, LIST_ITEM_H, LIST_W);
        this.tradeList.setLeftPos(listLeft);
        this.tradeList.setRenderBackground(false);
        this.tradeList.setRenderTopAndBottom(false);
        this.tradeList.setRenderSelection(false);

        this.loadTrades();
        this.restoreScroll();
        this.addRenderableWidget(this.tradeList);

        if((merchantEntity.isCreative() && player.isCreative()) || isOwner){
            tradeButton = new ExtendedButton(leftPos + 88, topPos + 58, 60, 18, BUTTON_TRADE,
                    button -> {
                        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageDoTradeWithMerchant(merchantEntity.getUUID(), selection.uuid));
                        this.selection.currentTrades++;
                        this.updateButtonState();
                    });
            addRenderableWidget(tradeButton);

            addEditTradeButton = new ExtendedButton(leftPos + 186, topPos + 58, 60, 18, Component.empty(),
                    button -> {
                        if (selection == null) {
                            // Add mode: let the player choose the trade type first
                            Minecraft.getInstance().setScreen(new MerchantSelectTradeTypeScreen(merchantEntity, player));
                        } else {
                            // Edit mode: route to the appropriate editor based on the existing trade type
                            if (selection.isVillagerTrade) {
                                merchantEntity.openVillagerTradeGUI(player, selection);
                            } else {
                                merchantEntity.openAddEditTradeGUI(player, selection);
                            }
                        }
                    });
            addRenderableWidget(addEditTradeButton);

            copyTradeButton = new ExtendedButton(leftPos + 88, topPos + 77, 60, 18, BUTTON_COPY,
                    button -> {
                        WorkersMerchantTrade trade = selection == null ? new WorkersMerchantTrade() : selection.copy();
                        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchantTrade(this.merchantEntity.getUUID(), trade, false));
                        tradeList.addEntry(this.tradeList.new TradeEntry(trade));
                        this.selection = null;
                        tradeList.setSelected(null);
                        updateButtonState();
                    });
            addRenderableWidget(copyTradeButton);

            removeTradeButton = new ExtendedButton(leftPos + 186, topPos + 77, 60, 18, BUTTON_REMOVE,
                    button -> {
                        // Governor trades can not be removed, only switched on and off
                        if (selection.isGovernorTrade()) {
                            selection.enabled = !selection.enabled;
                            WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchantTrade(merchantEntity.getUUID(), selection, false));
                            return;
                        }
                        tradeList.children().removeIf(tradeEntry -> tradeEntry.trade.uuid.equals(selection.uuid));
                        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchantTrade(merchantEntity.getUUID(), selection, true));
                        this.selection = null;
                        tradeList.setSelected(null);
                        updateButtonState();
                    });
            addRenderableWidget(removeTradeButton);

            moveUpButton = new ExtendedButton(leftPos + 158, topPos + 58, 18, 18, Component.literal("\u21E7"),//do not replace
                    button -> {
                        if (selection == null) return;
                        UUID selectedUuid = selection.uuid;
                        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageMoveMerchantTrade(merchantEntity.getUUID(), selectedUuid, true));
                        List<WorkersMerchantTrade> list = new java.util.ArrayList<>(merchantEntity.getTrades());
                        for (int i = 1; i < list.size(); i++) {
                            if (list.get(i).uuid.equals(selectedUuid)) {
                                WorkersMerchantTrade tmp = list.get(i - 1);
                                list.set(i - 1, list.get(i));
                                list.set(i, tmp);
                                break;
                            }
                        }
                        merchantEntity.setTrades(list);
                        loadTrades();
                        restoreSelection(selectedUuid);
                    });
            addRenderableWidget(moveUpButton);

            moveDownButton = new ExtendedButton(leftPos + 158, topPos + 77, 18, 18, Component.literal("\u21E9"),//do not replace
                    button -> {
                        if (selection == null) return;
                        UUID selectedUuid = selection.uuid;
                        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageMoveMerchantTrade(merchantEntity.getUUID(), selectedUuid, false));
                        List<WorkersMerchantTrade> list = new java.util.ArrayList<>(merchantEntity.getTrades());
                        for (int i = 0; i < list.size() - 1; i++) {
                            if (list.get(i).uuid.equals(selectedUuid)) {
                                WorkersMerchantTrade tmp = list.get(i + 1);
                                list.set(i + 1, list.get(i));
                                list.set(i, tmp);
                                break;
                            }
                        }
                        merchantEntity.setTrades(list);
                        loadTrades();
                        restoreSelection(selectedUuid);
                    });
            addRenderableWidget(moveDownButton);

            if(isOwner) {
                // travelling merchant: visits the markets of other players
                RecruitsCheckBox farTraderCheckBox = new RecruitsCheckBox(leftPos + 256, topPos + 5, 100, 20, TEXT_FAR_TRADER,
                        this.isFarTrader,
                        (bool) -> {
                            this.isFarTrader = bool;
                            WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageSetFarTrader(merchantEntity.getUUID(), bool));
                            setWidgets(); // the markets button only exists for travelling merchants
                        });
                farTraderCheckBox.setTooltip(Tooltip.create(TOOLTIP_FAR_TRADER));
                addRenderableWidget(farTraderCheckBox);

                if(this.isFarTrader) {
                    addRenderableWidget(new ExtendedButton(leftPos + 256, topPos + 27, 100, 20, BUTTON_KNOWN_MARKETS,
                            button -> WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageRequestMerchantMemory(merchantEntity.getUUID()))));
                }
            }

            // creative merchants only: all trades into a file of the scan folder, and back from one
            if(this.isCreative) {
                ExtendedButton exportButton = new ExtendedButton(leftPos + 256, topPos + 52, 100, 20, BUTTON_EXPORT,
                        button -> exportTrades());
                exportButton.setTooltip(Tooltip.create(TOOLTIP_EXPORT));
                addRenderableWidget(exportButton);
                ExtendedButton importButton = new ExtendedButton(leftPos + 256, topPos + 74, 100, 20, BUTTON_IMPORT,
                        button -> Minecraft.getInstance().setScreen(new MerchantTradeImportScreen(this, merchantEntity)));
                importButton.setTooltip(Tooltip.create(TOOLTIP_IMPORT));
                addRenderableWidget(importButton);
            }

            if(player.isCreative()) {
                this.creativeCheckbox = new RecruitsCheckBox(leftPos + 256, topPos + 172, 100, 20, TEXT_CREATIVE,
                        this.isCreative,
                        (bool) -> {
                            this.isCreative = bool;
                            WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchant(merchantEntity.getUUID(), isCreative, true, isDailyRefresh));
                            setWidgets(); // rebuild so daily-refresh checkbox shows/hides
                        }
                );
                addRenderableWidget(creativeCheckbox);

                if (this.isCreative) {
                    this.dailyRefreshCheckbox = new RecruitsCheckBox(leftPos + 256, topPos + 192, 100, 20, TEXT_DAILY_REFRESH,
                            this.isDailyRefresh,
                            (bool) -> {
                                this.isDailyRefresh = bool;
                                WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchant(merchantEntity.getUUID(), isCreative, true, isDailyRefresh));
                            }
                    );
                    addRenderableWidget(dailyRefreshCheckbox);
                }
            }
        }
        else{
            if(player.isCreative()) {
                this.creativeCheckbox = new RecruitsCheckBox(leftPos + 256, topPos + 172, 100, 20, TEXT_CREATIVE,
                        this.isCreative,
                        (bool) -> {
                            this.isCreative = bool;
                            WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchant(merchantEntity.getUUID(), isCreative, true, isDailyRefresh));
                            setWidgets(); // rebuild so daily-refresh checkbox shows/hides
                        }
                );
                addRenderableWidget(creativeCheckbox);

                if (this.isCreative) {
                    this.dailyRefreshCheckbox = new RecruitsCheckBox(leftPos + 256, topPos + 192, 100, 20, TEXT_DAILY_REFRESH,
                            this.isDailyRefresh,
                            (bool) -> {
                                this.isDailyRefresh = bool;
                                WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchant(merchantEntity.getUUID(), isCreative, true, isDailyRefresh));
                            }
                    );
                    addRenderableWidget(dailyRefreshCheckbox);
                }
            }

            tradeButton = new ExtendedButton(leftPos + 97, topPos + 66, 140, 20, BUTTON_TRADE,
                    button -> {
                        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageDoTradeWithMerchant(merchantEntity.getUUID(), selection.uuid));
                        this.selection.currentTrades++;
                        this.updateButtonState();
                    });
            addRenderableWidget(tradeButton);
        }
        this.updateButtonState();
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        boolean clicked = super.mouseClicked(mouseX, mouseY, button);

        boolean overAddEdit = this.addEditTradeButton != null && this.addEditTradeButton.isHovered();
        boolean overTrade = this.tradeButton != null && this.tradeButton.isHovered();
        boolean overTradeList = this.tradeList != null && this.tradeList.isMouseOver(mouseX, mouseY);
        boolean overCopy = this.copyTradeButton != null && this.copyTradeButton.isMouseOver(mouseX, mouseY);
        boolean overUp = this.moveUpButton != null && this.moveUpButton.isMouseOver(mouseX, mouseY);
        boolean overDown = this.moveDownButton != null && this.moveDownButton.isMouseOver(mouseX, mouseY);

        if (!overAddEdit && !overTrade && !overTradeList && !overCopy && !overUp && !overDown) {
            this.selection = null;
            if (this.tradeList != null)
                this.tradeList.setSelected(null);
            this.updateButtonState();
        }

        return clicked;
    }

    private void restoreSelection(UUID tradeUuid) {
        for (TradeList.TradeEntry entry : tradeList.children()) {
            if (entry.trade.uuid.equals(tradeUuid)) {
                this.tradeList.setSelected(entry);
                this.selection = entry.trade;
                return;
            }
        }
        this.selection = null;
        tradeList.setSelected(null);
        updateButtonState();
    }

    public void loadTrades(){
        this.tradeList.clearEntries();
        List<WorkersMerchantTrade> trades = merchantEntity.getTrades();
        for(WorkersMerchantTrade merchantTrade : trades){
            if(!merchantTrade.enabled && !isOwner) continue;
            if(merchantTrade.isVillagerTrade && !isOwner) continue;
            tradeList.addEntry(this.tradeList.new TradeEntry(merchantTrade));
        }
    }

    private void exportTrades() {
        List<WorkersMerchantTrade> trades = merchantEntity.getTrades();
        String name = merchantEntity.getName().getString();
        String path = trades.isEmpty() ? null : MerchantTradeFiles.export(name, trades);
        Component text = trades.isEmpty()
                ? Component.translatableWithFallback("chat.workers.merchant_export.empty", "This merchant has no trades").withStyle(net.minecraft.ChatFormatting.RED)
                : path == null
                ? Component.translatableWithFallback("chat.workers.merchant_export.error", "The trades could not be saved").withStyle(net.minecraft.ChatFormatting.RED)
                : Component.translatableWithFallback("chat.workers.merchant_export.done", "%s trades saved to workers/scan/%s", trades.size(), path).withStyle(net.minecraft.ChatFormatting.GREEN);
        player.displayClientMessage(text, false);
    }

    private void saveScroll(){
        if(this.tradeList != null){
            SCROLL_MEMORY.put(merchantEntity.getUUID(), this.tradeList.getScroll());
        }
    }

    private void restoreScroll(){
        if(this.tradeList != null){
            Double amount = SCROLL_MEMORY.get(merchantEntity.getUUID());
            if(amount != null){
                this.tradeList.setScroll(amount);
            }
        }
    }

    public void onSelected(TradeList.TradeEntry entry){
        this.selection = entry.trade;
        this.updateButtonState();
    }

    public void updateButtonState(){
        boolean governorTrade = selection != null && selection.isGovernorTrade();
        if(addEditTradeButton != null){
            this.addEditTradeButton.setMessage(selection != null ? BUTTON_EDIT : BUTTON_ADD);
            this.addEditTradeButton.active = !governorTrade;
        }
        if(removeTradeButton != null){
            removeTradeButton.active = selection != null;
            removeTradeButton.setMessage(governorTrade ? Component.translatable("gui.workers.button.onOff") : BUTTON_REMOVE);
            removeTradeButton.setTooltip(governorTrade ? Tooltip.create(Component.translatable("gui.workers.merchant.tooltip.governorTrade")) : null);
        }
        if(copyTradeButton != null){
            copyTradeButton.active = selection != null;
        }
        if(moveUpButton != null){
            moveUpButton.active = selection != null;
        }
        if(moveDownButton != null){
            moveDownButton.active = selection != null;
        }

        this.tradeButton.active = false;

        if(selection != null){
            boolean playerFreeSlot = player.getInventory().getFreeSlot() != -1;
            boolean withinLimit = selection.maxTrades == -1 || selection.currentTrades < selection.maxTrades;
            this.tradeButton.active = playerFreeSlot && withinLimit && selection.enabled && !selection.isVillagerTrade;
        }
    }

    @Override
    public void render(GuiGraphics guiGraphics, int x, int y, float partialTicks) {
        this.hoveredTooltipStack = ItemStack.EMPTY;
        super.render(guiGraphics, x, y, partialTicks);
        if (!this.hoveredTooltipStack.isEmpty()) {
            this.renderItemStackTooltip(guiGraphics, this.hoveredTooltipStack, this.hoveredTooltipX, this.hoveredTooltipY);
        }
    }

    @Override
    protected void renderLabels(GuiGraphics guiGraphics, int mouseX, int mouseY) {
        guiGraphics.drawString(font, title, 8, 5, fontColor, false);

        // Show "MerchantName - MarketName" if merchant is in a market, else just merchant name
        String marketName = merchantEntity.getCurrentMarketName();
        Component nameLabel = marketName.isEmpty()
                ? merchantEntity.getDisplayName()
                : Component.literal(merchantEntity.getDisplayName().getString() + " - " + marketName);
        guiGraphics.drawString(font, nameLabel, 92, 5, fontColor, false);

        // Trade count for quick reference (helpful with long, scrollable lists).
        int tradeCount = getAvailableTrades();
        Component countLabel = Component.translatable("gui.workers.merchant.tradeCount", tradeCount);
        guiGraphics.drawString(font, countLabel, LIST_X, LIST_Y - 10, fontColor, false);

        guiGraphics.drawString(font, player.getInventory().getDisplayName().getVisualOrderText(), 92, this.imageHeight - 96 + 2, fontColor, false);
    }

    public int getAvailableTrades(){
        if(player.getUUID().equals(merchantEntity.getOwnerUUID()) || player.isCreative() && player.hasPermissions(4)) {
            return merchantEntity.getTrades().size();
        }
        int i = 0;
        for(WorkersMerchantTrade trade : merchantEntity.getTrades()){
            if(trade.isVillagerTrade) continue;

            if(!trade.enabled) continue;

            i++;
        }

        return i;
    }

    protected void renderItemStackTooltip(GuiGraphics guiGraphics, ItemStack itemstack, int mouseX, int mouseY) {
        guiGraphics.renderTooltip(this.font, this.getTooltipFromContainerItem(itemstack), itemstack.getTooltipImage(), itemstack, mouseX, mouseY);
    }

    // ── TradeList ─────────────────────────────────────────────────────────────

    private class TradeList extends ObjectSelectionList<TradeList.TradeEntry> {

        final int itemWidth;

        TradeList(Minecraft mc, int width, int height, int top, int bottom, int itemHeight, int itemWidth) {
            super(mc, width, height, top, bottom, itemHeight);
            this.itemWidth = itemWidth;
        }

        @Override protected int addEntry(TradeList.TradeEntry entry) { return super.addEntry(entry); }
        @Override protected void clearEntries() { super.clearEntries(); }

        // Bridge the (protected) scroll API so the screen can save/restore position.
        public double getScroll() { return this.getScrollAmount(); }
        public void setScroll(double amount) { this.setScrollAmount(amount); }

        /** Scrollbar sits flush against the right edge of the list area. */
        @Override
        protected int getScrollbarPosition() {
            // leftPos + LIST_X + LIST_W - 6  →  right edge of list minus scrollbar width
            return MerchantTradeScreen.this.leftPos + LIST_X + LIST_W - 14;
        }

        @Override
        public int getRowLeft() {
            return MerchantTradeScreen.this.leftPos + LIST_X + 2;
        }

        @Override
        public int getRowWidth() {
            // Full list width minus scrollbar (6px) minus small gap (4px)
            return LIST_W - 18;
        }

        public void setSelected(@Nullable TradeList.TradeEntry entry) {
            super.setSelected(entry);
            if(entry == null) return;
            MerchantTradeScreen.this.onSelected(entry);
        }

        // ── TradeEntry ────────────────────────────────────────────────────────

        public class TradeEntry extends ObjectSelectionList.Entry<TradeList.TradeEntry> {

            private final WorkersMerchantTrade trade;

            TradeEntry(WorkersMerchantTrade trade) {
                this.trade = trade;
            }

            @Override
            public void render(GuiGraphics guiGraphics, int index, int top, int left, int entryWidth, int entryHeight, int mouseX, int mouseY, boolean hovered, float partialTicks) {
                int rowLeft  = TradeList.this.getRowLeft();
                int rowWidth = TradeList.this.getRowWidth();
                boolean selected = (TradeList.this.getSelected() == this);
                boolean out      = trade.maxTrades != -1 && trade.currentTrades >= trade.maxTrades;
                boolean disabled = !trade.enabled;
                int textureY     = getButtonTextureY(hovered, selected, out || disabled);

                float alpha = disabled ? 0.45f : 1.0f;
                RenderSystem.enableBlend();
                RenderSystem.enableDepthTest();
                guiGraphics.setColor(1.0F, 1.0F, 1.0F, alpha);
                guiGraphics.blitNineSliced(AbstractButton.WIDGETS_LOCATION, rowLeft, top, rowWidth, entryHeight, 20, 4, 200, 20, 0, textureY);

                // Vertically centre items in the compacted entry height (28px)
                final int itemY = top + (entryHeight - 16) / 2;

                if(!trade.isVillagerTrade) {
                    final int item1X = rowLeft + 2;
                    final int arrowX = rowLeft + rowWidth / 2 - 9;
                    final int item2X = rowLeft + rowWidth - 18;

                    guiGraphics.setColor(1.0F, 1.0F, 1.0F, alpha);

                    guiGraphics.blit(ARROW_IMAGE, arrowX, itemY - 3, 0, 0, 21, 21, 21, 21);

                    guiGraphics.renderFakeItem(trade.currencyItem, item1X, itemY);
                    guiGraphics.renderItemDecorations(font, trade.currencyItem, item1X, itemY);

                    guiGraphics.renderFakeItem(trade.tradeItem, item2X, itemY);
                    guiGraphics.renderItemDecorations(font, trade.tradeItem, item2X, itemY);

                    // Tooltips
                    if (!trade.currencyItem.isEmpty() && mouseX >= item1X && mouseX < item1X + 16 && mouseY >= top && mouseY < top + entryHeight) {
                        MerchantTradeScreen.this.hoveredTooltipStack = trade.currencyItem;
                        MerchantTradeScreen.this.hoveredTooltipX = mouseX;
                        MerchantTradeScreen.this.hoveredTooltipY = mouseY;
                    } else if (!trade.tradeItem.isEmpty() && mouseX >= item2X && mouseX < item2X + 16 && mouseY >= top && mouseY < top + entryHeight) {
                        MerchantTradeScreen.this.hoveredTooltipStack = trade.tradeItem;
                        MerchantTradeScreen.this.hoveredTooltipX = mouseX;
                        MerchantTradeScreen.this.hoveredTooltipY = mouseY;
                    }
                }
                else {
                    // Villager trade: green tint = sell to villagers, blue tint = buy from villagers
                    boolean buy = trade.isVillagerBuy();
                    guiGraphics.fill(rowLeft, top, rowLeft + rowWidth, top + entryHeight, buy ? 0x553366CC : 0x5500AA44);

                    // what the merchant gives -> what the merchant gets
                    // the amount comes from the villager, the ghost item count means nothing
                    ItemStack tradeItem = trade.tradeItem.copyWithCount(1);
                    ItemStack currency = VillagerPriceTable.getCurrencyStack();
                    ItemStack given    = buy ? currency : tradeItem;
                    ItemStack received = buy ? tradeItem : currency;

                    final int item1X = rowLeft + 2;
                    final int arrowX = rowLeft + rowWidth / 2 - 9;
                    final int item2X = rowLeft + rowWidth - 18;

                    guiGraphics.setColor(1.0F, 1.0F, 1.0F, alpha);
                    guiGraphics.blit(ARROW_IMAGE, arrowX, itemY - 3, 0, 0, 21, 21, 21, 21);

                    guiGraphics.renderFakeItem(given, item1X, itemY);
                    guiGraphics.renderFakeItem(received, item2X, itemY);

                    // vanilla price, e.g. 20 clay -> 1 emerald; "?" when no villager trades the item this way
                    VillagerPriceTable.Rate rate = VillagerPriceTable.getRate(WorkersClientManager.villagerPrices.get(trade.tradeItem.getItem()), buy);
                    String itemsText = rate == null ? null : rate.items();
                    String priceText = rate == null ? "?" : rate.price();
                    guiGraphics.renderItemDecorations(font, given, item1X, itemY, countText(buy ? priceText : itemsText));
                    guiGraphics.renderItemDecorations(font, received, item2X, itemY, countText(buy ? itemsText : priceText));

                    ItemStack hoveredStack = ItemStack.EMPTY;
                    if (mouseX >= item1X && mouseX < item1X + 16 && mouseY >= top && mouseY < top + entryHeight) hoveredStack = given;
                    else if (mouseX >= item2X && mouseX < item2X + 16 && mouseY >= top && mouseY < top + entryHeight) hoveredStack = received;
                    if (!hoveredStack.isEmpty()) {
                        MerchantTradeScreen.this.hoveredTooltipStack = hoveredStack;
                        MerchantTradeScreen.this.hoveredTooltipX = mouseX;
                        MerchantTradeScreen.this.hoveredTooltipY = mouseY;
                    }
                }

                guiGraphics.setColor(1.0F, 1.0F, 1.0F, 1.0F);

                // Governor trades: small gold mark in the corner
                if (trade.isGovernorTrade()) {
                    guiGraphics.drawString(font, "G", rowLeft + rowWidth - 7, top + 1, 0xFFD700, true);
                }
            }

            @Override
            public boolean mouseClicked(double mouseX, double mouseY, int button) {
                TradeList.this.setSelected(this);
                MerchantTradeScreen.this.selection = this.trade;
                MerchantTradeScreen.this.updateButtonState();
                return true;
            }

            @Override
            public Component getNarration() { return Component.empty(); }

            @Nullable
            private String countText(@Nullable String text) {
                return "1".equals(text) ? null : text;
            }

            private int getButtonTextureY(boolean hovered, boolean selected, boolean out) {
                final int BUTTON_Y_OUT     = 46;
                final int BUTTON_Y_NORMAL  = 66;
                final int BUTTON_Y_HOVER   = 86;
                final int BUTTON_Y_PRESSED = 86;

                if (out)      return BUTTON_Y_OUT;
                if (selected) return BUTTON_Y_PRESSED;
                if (hovered)  return BUTTON_Y_HOVER;
                return BUTTON_Y_NORMAL;
            }
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        if (tradeList != null && tradeList.isMouseOver(mouseX, mouseY))
            return tradeList.mouseScrolled(mouseX, mouseY, delta);
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (tradeList != null)
            tradeList.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public void onClose() {
        this.saveScroll();
        super.onClose();
        WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageUpdateMerchant(merchantEntity.getUUID(), isCreative, false, isDailyRefresh));
    }
}