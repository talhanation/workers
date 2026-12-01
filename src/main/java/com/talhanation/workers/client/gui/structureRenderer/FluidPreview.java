package com.talhanation.workers.client.gui.structureRenderer;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.talhanation.workers.world.ScannedBlock;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.client.extensions.common.IClientFluidTypeExtensions;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Water (and other fluids) of a scan in the previews: a liquid block has no model, so the block renderer draws
 * nothing for it outside of a world. Drawn here as a box with the still texture of the fluid, only the faces that
 * do not touch other fluid, like the world draws a lake.
 */
@OnlyIn(Dist.CLIENT)
final class FluidPreview {

    private FluidPreview() {
    }

    /** Where the scan has fluid: a water block or a waterlogged one. */
    static Set<BlockPos> positions(List<ScannedBlock> blocks) {
        Set<BlockPos> set = new HashSet<>();
        for (ScannedBlock block : blocks) if (!block.state().getFluidState().isEmpty()) set.add(block.relativePos());
        return set;
    }

    /** The fluid of one block; the pose stands at the block already. */
    static void render(PoseStack pose, MultiBufferSource buffers, FluidState fluid, BlockPos pos, Set<BlockPos> fluids, int light) {
        if (fluid.isEmpty()) return;
        IClientFluidTypeExtensions ext = IClientFluidTypeExtensions.of(fluid);
        TextureAtlasSprite sprite = Minecraft.getInstance().getTextureAtlas(InventoryMenu.BLOCK_ATLAS).apply(ext.getStillTexture());
        int tint = ext.getTintColor();
        float r = (tint >> 16 & 255) / 255F;
        float g = (tint >> 8 & 255) / 255F;
        float b = (tint & 255) / 255F;
        float a = 0.8F;
        // under more fluid it is full, at the top as high as the fluid
        float h = fluids.contains(pos.above()) ? 1F : Math.max(0.1F, fluid.getOwnHeight());

        VertexConsumer consumer = buffers.getBuffer(RenderType.translucent());
        Matrix4f m = pose.last().pose();
        Matrix3f n = pose.last().normal();
        for (Direction side : Direction.values()) {
            if (fluids.contains(pos.relative(side))) continue;
            float[][] v = corners(side, h);
            float vMax = side.getAxis() == Direction.Axis.Y ? 1F : h;
            float[][] uv = {{0, 0}, {0, vMax}, {1, vMax}, {1, 0}};
            for (int i = 0; i < 4; i++) {
                consumer.vertex(m, v[i][0], v[i][1], v[i][2])
                        .color(r, g, b, a)
                        .uv(sprite.getU(uv[i][0] * 16), sprite.getV(uv[i][1] * 16))
                        .uv2(light)
                        .normal(n, side.getStepX(), side.getStepY(), side.getStepZ())
                        .endVertex();
            }
        }
    }

    /** The four corners of a face of the box 1 x h x 1, counter-clockwise seen from outside. */
    private static float[][] corners(Direction side, float h) {
        return switch (side) {
            case UP -> new float[][]{{0, h, 0}, {0, h, 1}, {1, h, 1}, {1, h, 0}};
            case DOWN -> new float[][]{{0, 0, 0}, {1, 0, 0}, {1, 0, 1}, {0, 0, 1}};
            case NORTH -> new float[][]{{1, h, 0}, {1, 0, 0}, {0, 0, 0}, {0, h, 0}};
            case SOUTH -> new float[][]{{0, h, 1}, {0, 0, 1}, {1, 0, 1}, {1, h, 1}};
            case WEST -> new float[][]{{0, h, 0}, {0, 0, 0}, {0, 0, 1}, {0, h, 1}};
            case EAST -> new float[][]{{1, h, 1}, {1, 0, 1}, {1, 0, 0}, {1, h, 0}};
        };
    }
}
