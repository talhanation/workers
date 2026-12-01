package com.talhanation.workers.network;

import com.talhanation.workers.compat.governor.GovernorCompat;
import de.maxhenkel.corelib.net.Message;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.network.NetworkEvent;

import java.util.UUID;

/** Production tab of the Governor screen: building on/off, template choice. Checked on the server. */
public class MessageGovernorProduction implements Message<MessageGovernorProduction> {

    private UUID claim;
    private int action;
    private String arg;

    public MessageGovernorProduction() {
    }

    public MessageGovernorProduction(UUID claim, int action, String arg) {
        this.claim = claim;
        this.action = action;
        this.arg = arg == null ? "" : arg;
    }

    @Override
    public Dist getExecutingSide() {
        return Dist.DEDICATED_SERVER;
    }

    @Override
    public void executeServerSide(NetworkEvent.Context context) {
        ServerPlayer player = context.getSender();
        if (player == null || claim == null) return;
        GovernorCompat.handlePacket(player, claim, action, arg);
    }

    @Override
    public MessageGovernorProduction fromBytes(FriendlyByteBuf buf) {
        this.claim = buf.readUUID();
        this.action = buf.readVarInt();
        // long enough for a drawn road (up to 256 tiles "x,z;")
        this.arg = buf.readUtf(4096);
        return this;
    }

    @Override
    public void toBytes(FriendlyByteBuf buf) {
        buf.writeUUID(claim);
        buf.writeVarInt(action);
        buf.writeUtf(arg, 4096);
    }
}
