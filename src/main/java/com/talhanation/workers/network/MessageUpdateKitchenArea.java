package com.talhanation.workers.network;

import com.talhanation.workers.entities.workarea.KitchenArea;
import de.maxhenkel.corelib.net.Message;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.network.NetworkEvent;

import java.util.UUID;

public class MessageUpdateKitchenArea implements Message<MessageUpdateKitchenArea> {

    public UUID uuid;
    public boolean sellToVillagers;
    public boolean useStorage;
    public boolean feedRecruits;
    public boolean feedWorkers;

    public MessageUpdateKitchenArea() {}

    public MessageUpdateKitchenArea(UUID uuid, boolean sellToVillagers, boolean useStorage, boolean feedRecruits, boolean feedWorkers) {
        this.uuid            = uuid;
        this.sellToVillagers = sellToVillagers;
        this.useStorage      = useStorage;
        this.feedRecruits    = feedRecruits;
        this.feedWorkers     = feedWorkers;
    }

    @Override
    public Dist getExecutingSide() { return Dist.DEDICATED_SERVER; }

    @Override
    public void executeServerSide(NetworkEvent.Context context) {
        ServerPlayer player = context.getSender();
        if (player == null) return;

        player.getCommandSenderWorld()
                .getEntitiesOfClass(KitchenArea.class, player.getBoundingBox().inflate(64),
                        v -> v.getUUID().equals(this.uuid) && v.canPlayerSee(player))
                .stream().findAny()
                .ifPresent(kitchen -> {
                    kitchen.setFeedVillagers(sellToVillagers);
                    kitchen.setUseStorage(useStorage);
                    kitchen.setFeedRecruits(feedRecruits);
                    kitchen.setFeedWorkers(feedWorkers);
                    kitchen.scanArea();
                });
    }

    @Override
    public MessageUpdateKitchenArea fromBytes(FriendlyByteBuf buf) {
        this.uuid            = buf.readUUID();
        this.sellToVillagers = buf.readBoolean();
        this.useStorage      = buf.readBoolean();
        this.feedRecruits    = buf.readBoolean();
        this.feedWorkers     = buf.readBoolean();
        return this;
    }

    @Override
    public void toBytes(FriendlyByteBuf buf) {
        buf.writeUUID(uuid);
        buf.writeBoolean(sellToVillagers);
        buf.writeBoolean(useStorage);
        buf.writeBoolean(feedRecruits);
        buf.writeBoolean(feedWorkers);
    }
}
