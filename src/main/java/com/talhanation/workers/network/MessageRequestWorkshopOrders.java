package com.talhanation.workers.network;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.entities.workarea.WorkshopArea;
import de.maxhenkel.corelib.net.Message;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.PacketDistributor;

import java.util.UUID;

/**
 * The orders button of the workshop screen: the server answers with the current order list and opens the order
 * screen. The list comes with the answer, so the screen does not depend on the synced entity data being there yet.
 */
public class MessageRequestWorkshopOrders implements Message<MessageRequestWorkshopOrders> {

    private UUID uuid;

    public MessageRequestWorkshopOrders() {}

    public MessageRequestWorkshopOrders(UUID uuid) {
        this.uuid = uuid;
    }

    @Override
    public Dist getExecutingSide() { return Dist.DEDICATED_SERVER; }

    @Override
    public void executeServerSide(NetworkEvent.Context context) {
        ServerPlayer player = context.getSender();
        if (player == null) return;

        player.getCommandSenderWorld()
                .getEntitiesOfClass(WorkshopArea.class, player.getBoundingBox().inflate(64),
                        v -> v.getUUID().equals(this.uuid))
                .stream().findAny()
                .ifPresent(workshop -> {
                    if (!workshop.canPlayerSee(player)) return;
                    WorkersMain.SIMPLE_CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
                            new MessageToClientOpenWorkshopOrders(workshop.getUUID(), workshop.getSyncedOrdersTag()));
                });
    }

    @Override
    public MessageRequestWorkshopOrders fromBytes(FriendlyByteBuf buf) {
        this.uuid = buf.readUUID();
        return this;
    }

    @Override
    public void toBytes(FriendlyByteBuf buf) {
        buf.writeUUID(uuid);
    }
}
