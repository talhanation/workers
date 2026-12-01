package com.talhanation.workers.network;

import com.talhanation.workers.entities.MerchantEntity;
import com.talhanation.workers.world.VillagerPriceTable;
import com.talhanation.workers.world.WorkersMerchantTrade;
import de.maxhenkel.corelib.net.Message;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** The trades of an exported trade file for a merchant: added as player trades, or in place of them. */
public class MessageImportMerchantTrades implements Message<MessageImportMerchantTrades> {

    /** At most this many trades per file. */
    private static final int MAX_TRADES = 64;

    private UUID merchantUuid;
    private CompoundTag nbt;
    private boolean replace;

    public MessageImportMerchantTrades() {}

    public MessageImportMerchantTrades(UUID merchantUuid, CompoundTag nbt, boolean replace) {
        this.merchantUuid = merchantUuid;
        this.nbt = nbt;
        this.replace = replace;
    }

    @Override
    public Dist getExecutingSide() {
        return Dist.DEDICATED_SERVER;
    }

    @Override
    public void executeServerSide(NetworkEvent.Context context) {
        ServerPlayer player = context.getSender();
        if (player == null || nbt == null) return;

        player.getCommandSenderWorld().getEntitiesOfClass(MerchantEntity.class, player.getBoundingBox().inflate(32.0D),
                        v -> v.getUUID().equals(this.merchantUuid))
                .stream().findAny()
                .ifPresent(merchant -> this.apply(player, merchant));
    }

    private void apply(ServerPlayer player, MerchantEntity merchant) {
        // only creative merchants (their trades cost the owner nothing), by the owner or a player in creative
        if (!merchant.isCreative()) return;
        boolean owner = merchant.isOwned() && player.getUUID().equals(merchant.getOwnerUUID());
        if (!owner && !player.isCreative()) return;

        List<WorkersMerchantTrade> trades = new ArrayList<>();
        // Governor trades stay, the player trades are replaced if wanted
        for (WorkersMerchantTrade trade : merchant.getTrades()) {
            if (!replace || trade.isGovernorTrade()) trades.add(trade);
        }

        int added = 0;
        int skipped = 0;
        for (WorkersMerchantTrade trade : WorkersMerchantTrade.listFromNbt(nbt)) {
            if (added >= MAX_TRADES || !prepare(trade)) {
                skipped++;
                continue;
            }
            trades.add(trade);
            added++;
        }
        merchant.setTrades(trades);
        player.sendSystemMessage(Component.translatableWithFallback("chat.workers.merchant_import.done",
                "%s trades imported, %s skipped", added, skipped).withStyle(added > 0 ? ChatFormatting.GREEN : ChatFormatting.RED));
    }

    /** A trade of the file as a new trade of the player, like one made in the trade screen. False = not usable. */
    private static boolean prepare(WorkersMerchantTrade trade) {
        if (trade.tradeItem == null || trade.tradeItem.isEmpty()) return false;
        trade.uuid = UUID.randomUUID();
        trade.currentTrades = 0;
        trade.source = WorkersMerchantTrade.Source.PLAYER;
        trade.sourceKey = null;
        if (trade.isVillagerTrade) {
            // the villager currency can not be the trade item, villager trades always pay with it
            if (trade.tradeItem.is(VillagerPriceTable.getCurrency())) return false;
            trade.currencyItem = VillagerPriceTable.getCurrencyStack();
            trade.allowDamagedCurrency = false;
            trade.useStorage = true;
            trade.tradeItem = trade.tradeItem.copyWithCount(1);
        }
        else if (trade.currencyItem == null || trade.currencyItem.isEmpty()) return false;
        return true;
    }

    @Override
    public MessageImportMerchantTrades fromBytes(FriendlyByteBuf buf) {
        this.merchantUuid = buf.readUUID();
        this.nbt = buf.readNbt();
        this.replace = buf.readBoolean();
        return this;
    }

    @Override
    public void toBytes(FriendlyByteBuf buf) {
        buf.writeUUID(this.merchantUuid);
        buf.writeNbt(this.nbt);
        buf.writeBoolean(this.replace);
    }
}
