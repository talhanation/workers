package com.talhanation.workers.network;

import com.talhanation.workers.compat.governor.TemplatePreviews;
import de.maxhenkel.corelib.net.Message;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.network.NetworkEvent;

import javax.annotation.Nullable;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * Governor screen: the blocks of a template for the picture in the build list. Only what the picture needs
 * (size, facing, block states), compressed. Empty data = the template can not be shown.
 */
public class MessageToClientTemplatePreview implements Message<MessageToClientTemplatePreview> {

    /** A packet to the client may not be larger than about 1 MB. */
    private static final int MAX_BYTES = 1_000_000;

    private String path;
    private long time;
    private byte[] data = new byte[0];

    public MessageToClientTemplatePreview() {
    }

    public MessageToClientTemplatePreview(String path, long time, @Nullable CompoundTag nbt) {
        this.path = path;
        this.time = time;
        if (nbt == null) return;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            NbtIo.writeCompressed(strip(nbt), out);
            byte[] bytes = out.toByteArray();
            if (bytes.length <= MAX_BYTES) this.data = bytes;
        } catch (IOException ignored) {
        }
    }

    /** Size, facing and the block states: no block entities, no work areas, no names. */
    private static CompoundTag strip(CompoundTag nbt) {
        CompoundTag out = new CompoundTag();
        out.putInt("width", nbt.getInt("width"));
        out.putInt("height", nbt.getInt("height"));
        out.putInt("depth", nbt.getInt("depth"));
        out.putString("facing", nbt.getString("facing"));
        ListTag blocks = new ListTag();
        for (Tag t : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) t;
            CompoundTag copy = new CompoundTag();
            copy.putInt("x", block.getInt("x"));
            copy.putInt("y", block.getInt("y"));
            copy.putInt("z", block.getInt("z"));
            copy.put("state", block.getCompound("state"));
            blocks.add(copy);
        }
        out.put("blocks", blocks);
        return out;
    }

    @Override
    public Dist getExecutingSide() {
        return Dist.CLIENT;
    }

    @Override
    @OnlyIn(Dist.CLIENT)
    public void executeClientSide(NetworkEvent.Context context) {
        CompoundTag nbt = null;
        if (data.length > 0) {
            try {
                nbt = NbtIo.readCompressed(new ByteArrayInputStream(data));
            } catch (IOException ignored) {
            }
        }
        TemplatePreviews.receive(path, time, nbt);
    }

    @Override
    public MessageToClientTemplatePreview fromBytes(FriendlyByteBuf buf) {
        this.path = buf.readUtf(256);
        this.time = buf.readLong();
        this.data = buf.readByteArray(MAX_BYTES + 16);
        return this;
    }

    @Override
    public void toBytes(FriendlyByteBuf buf) {
        buf.writeUtf(path, 256);
        buf.writeLong(time);
        buf.writeByteArray(data);
    }
}
