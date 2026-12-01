package com.talhanation.workers.compat.governor;

import com.mojang.blaze3d.platform.NativeImage;
import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.client.gui.structureRenderer.StructureSnapshot;
import com.talhanation.workers.network.MessageGovernorProduction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pictures of the templates in the build list of the Governor screen. The client asks the server once for the
 * blocks of a template, renders them once into a texture ({@link StructureSnapshot}) and from then on only shows
 * that texture. Freed when the Governor screen closes.
 */
@OnlyIn(Dist.CLIENT)
public final class TemplatePreviews {

    /** Size of the picture in pixels, 3:2 like the box in the build list. */
    public static final int WIDTH = 192;
    public static final int HEIGHT = 128;

    /** Blocks from the server that are not rendered yet. The packet may arrive on the network thread. */
    private static final Map<String, CompoundTag> RECEIVED = new ConcurrentHashMap<>();
    private static final Set<String> FAILED = ConcurrentHashMap.newKeySet();
    private static final Set<String> REQUESTED = ConcurrentHashMap.newKeySet();
    private static final Map<String, ResourceLocation> TEXTURES = new HashMap<>();

    private TemplatePreviews() {
    }

    /** One picture per file version: a changed template file gets a new one. */
    private static String key(String path, long time) {
        return path + "#" + time;
    }

    /** The picture of the template, null while it is not there (the server is asked once) or can not be shown. */
    @Nullable
    public static ResourceLocation get(UUID claim, String path, long time) {
        if (path == null || path.isEmpty()) return null;
        String key = key(path, time);
        ResourceLocation texture = TEXTURES.get(key);
        if (texture != null) return texture;
        if (!FAILED.contains(key) && !RECEIVED.containsKey(key) && REQUESTED.add(key)) {
            WorkersMain.SIMPLE_CHANNEL.sendToServer(new MessageGovernorProduction(claim, GovernorProductionPackets.REQUEST_PREVIEW, path));
        }
        return null;
    }

    /** Answer of the server, null = it can not be shown. */
    public static void receive(String path, long time, @Nullable CompoundTag nbt) {
        String key = key(path, time);
        if (nbt == null) FAILED.add(key);
        else RECEIVED.put(key, nbt);
    }

    /**
     * Renders at most one received template per frame into its texture, so many pictures at once do not stop the
     * game for a moment. Must be called during the screen rendering, outside of a scissor (before the list).
     */
    public static void bake(GuiGraphics g) {
        if (RECEIVED.isEmpty()) return;
        Iterator<Map.Entry<String, CompoundTag>> it = RECEIVED.entrySet().iterator();
        Map.Entry<String, CompoundTag> next = it.next();
        it.remove();
        // what the screen drew so far goes into the screen, not into the picture
        g.flush();
        NativeImage image = StructureSnapshot.render(next.getValue(), WIDTH, HEIGHT);
        if (image == null) {
            FAILED.add(next.getKey());
            return;
        }
        DynamicTexture texture = new DynamicTexture(image);
        texture.setFilter(true, false);
        TEXTURES.put(next.getKey(), Minecraft.getInstance().getTextureManager().register("workers_template_preview", texture));
    }

    /** Frees all pictures; the next screen asks again. */
    public static void clear() {
        for (ResourceLocation id : TEXTURES.values()) Minecraft.getInstance().getTextureManager().release(id);
        TEXTURES.clear();
        RECEIVED.clear();
        FAILED.clear();
        REQUESTED.clear();
    }
}
