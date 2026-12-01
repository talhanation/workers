package com.talhanation.workers.network;

import com.talhanation.workers.client.gui.WorkshopOrderScreen;
import com.talhanation.workers.entities.workarea.WorkshopArea;
import de.maxhenkel.corelib.net.Message;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.network.NetworkEvent;

import javax.annotation.Nullable;
import java.util.UUID;

/** Opens the order list of the workshop the clicked craftsman works in. */
public class MessageToClientOpenWorkshopOrders implements Message<MessageToClientOpenWorkshopOrders> {

    private UUID uuid;
    /** The order list as the server has it right now, null = take the synced one. */
    @Nullable private CompoundTag orders;

    public MessageToClientOpenWorkshopOrders() {

    }

    public MessageToClientOpenWorkshopOrders(UUID uuid) {
        this(uuid, null);
    }

    public MessageToClientOpenWorkshopOrders(UUID uuid, @Nullable CompoundTag orders) {
        this.uuid = uuid;
        this.orders = orders;
    }

    @Override
    public Dist getExecutingSide() {
        return Dist.CLIENT;
    }

    @Override
    @OnlyIn(Dist.CLIENT)
    public void executeClientSide(NetworkEvent.Context context) {
        Player player = Minecraft.getInstance().player;
        if (player == null) return;
        player.getCommandSenderWorld().getEntitiesOfClass(WorkshopArea.class, player.getBoundingBox()
                        .inflate(64.0D), v -> v
                        .getUUID()
                        .equals(this.uuid))
                .stream()
                .findAny()
                .ifPresent(area -> {
                    if (orders != null) area.setClientOrders(orders);
                    Minecraft.getInstance().setScreen(new WorkshopOrderScreen(area, player));
                });
    }

    @Override
    public MessageToClientOpenWorkshopOrders fromBytes(FriendlyByteBuf buf) {
        this.uuid = buf.readUUID();
        this.orders = buf.readBoolean() ? buf.readNbt() : null;
        return this;
    }

    @Override
    public void toBytes(FriendlyByteBuf buf) {
        buf.writeUUID(uuid);
        buf.writeBoolean(orders != null);
        if (orders != null) buf.writeNbt(orders);
    }
}
