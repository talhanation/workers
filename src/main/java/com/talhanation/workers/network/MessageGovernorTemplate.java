package com.talhanation.workers.network;

import com.talhanation.workers.compat.governor.GovernorCompat;
import de.maxhenkel.corelib.net.Message;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.network.NetworkEvent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;

/** Governor screen: a template from the player's own scan folder for one building type. Checked on the server. */
public class MessageGovernorTemplate implements Message<MessageGovernorTemplate> {

    private UUID claim;
    private String type;
    private String path;
    private CompoundTag nbt;

    public MessageGovernorTemplate() {
    }

    public MessageGovernorTemplate(UUID claim, String type, String path, CompoundTag nbt) {
        this.claim = claim;
        this.type = type;
        this.path = path;
        this.nbt = nbt;
    }

    @Override
    public Dist getExecutingSide() {
        return Dist.DEDICATED_SERVER;
    }

    @Override
    public void executeServerSide(NetworkEvent.Context context) {
        ServerPlayer player = context.getSender();
        if (player == null || claim == null || nbt == null) return;
        GovernorCompat.handleTemplate(player, claim, type, path, nbt);
    }

    @Override
    public MessageGovernorTemplate fromBytes(FriendlyByteBuf buf) {
        this.claim = buf.readUUID();
        this.type = buf.readUtf(128);
        this.path = buf.readUtf(256);
        byte[] compressed = buf.readByteArray();
        try {
            this.nbt = NbtIo.readCompressed(new ByteArrayInputStream(compressed));
        } catch (IOException e) {
            this.nbt = null;
        }
        return this;
    }

    @Override
    public void toBytes(FriendlyByteBuf buf) {
        buf.writeUUID(claim);
        buf.writeUtf(type, 128);
        buf.writeUtf(path, 256);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            NbtIo.writeCompressed(nbt, out);
            buf.writeByteArray(out.toByteArray());
        } catch (IOException e) {
            buf.writeByteArray(new byte[0]);
        }
    }
}
