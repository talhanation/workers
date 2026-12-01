package com.talhanation.workers.client.gui.structureRenderer;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.math.Axis;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.world.ScannedBlock;
import com.talhanation.workers.world.StructureManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.client.model.data.ModelData;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;

import javax.annotation.Nullable;
import java.util.List;

/**
 * A still picture of a structure template, like the preview of the build screen but without mouse and without
 * rendering every frame: the blocks are drawn once into a frame buffer of their own, seen from the front and one
 * side from above, and read back as an image. The picture is fitted to the size of the structure.
 */
@OnlyIn(Dist.CLIENT)
public final class StructureSnapshot {

    private static final Logger LOGGER = LogManager.getLogger();
    /** Look down onto the structure. */
    private static final float PITCH = 30F;
    /** 180 turns the front (z = 0, the door) to the camera, the rest shows one side as well. */
    private static final float YAW = 210F;
    /** Free space around the structure, part of the picture width. */
    private static final float PADDING = 0.04F;
    private static final int FULL_BRIGHT = 15728880;

    private StructureSnapshot() {
    }

    /** The picture of the template (rows from the top), null if it has no blocks or can not be drawn. */
    @Nullable
    public static NativeImage render(CompoundTag nbt, int width, int height) {
        List<ScannedBlock> blocks = StructureManager.parseStructureFromNBT(nbt);
        if (blocks.isEmpty()) return null;

        Direction scanFacing = Direction.byName(nbt.getString("facing"));
        if (scanFacing == null) scanFacing = Direction.SOUTH;
        // like the build screen: the states are turned to south, the positions stay as scanned
        int rotationSteps = ((Direction.SOUTH.get2DDataValue() - scanFacing.get2DDataValue()) % 4 + 4) % 4;

        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (ScannedBlock block : blocks) {
            BlockPos pos = block.relativePos();
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX() + 1);
            maxY = Math.max(maxY, pos.getY() + 1);
            maxZ = Math.max(maxZ, pos.getZ() + 1);
        }

        PoseStack pose = new PoseStack();
        pose.mulPose(Axis.XP.rotationDegrees(PITCH));
        pose.mulPose(Axis.YP.rotationDegrees(YAW));
        // the lights stand fixed in the world, so they turn with the camera
        Matrix4f rotation = new Matrix4f(pose.last().pose());
        pose.translate(-(minX + maxX) / 2F, -(minY + maxY) / 2F, -(minZ + maxZ) / 2F);

        // the box of the structure as the camera sees it: the picture is fitted to it
        Matrix4f view = pose.last().pose();
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, z0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE, z1 = -Float.MAX_VALUE;
        Vector3f corner = new Vector3f();
        for (int i = 0; i < 8; i++) {
            corner.set((i & 1) == 0 ? minX : maxX, (i & 2) == 0 ? minY : maxY, (i & 4) == 0 ? minZ : maxZ);
            view.transformPosition(corner);
            x0 = Math.min(x0, corner.x);
            y0 = Math.min(y0, corner.y);
            z0 = Math.min(z0, corner.z);
            x1 = Math.max(x1, corner.x);
            y1 = Math.max(y1, corner.y);
            z1 = Math.max(z1, corner.z);
        }
        float aspect = (float) width / height;
        float spanX = x1 - x0;
        float spanY = y1 - y0;
        if (spanX / spanY < aspect) {
            float grow = (spanY * aspect - spanX) / 2F;
            x0 -= grow;
            x1 += grow;
        } else {
            float grow = (spanX / aspect - spanY) / 2F;
            y0 -= grow;
            y1 += grow;
        }
        float padX = (x1 - x0) * PADDING;
        float padY = padX / aspect;
        x0 -= padX;
        x1 += padX;
        y0 -= padY;
        y1 += padY;
        float depth = Math.max(Math.abs(z0), Math.abs(z1)) + 16F;

        Minecraft mc = Minecraft.getInstance();
        TextureTarget target = new TextureTarget(width, height, true, Minecraft.ON_OSX);
        PoseStack modelView = RenderSystem.getModelViewStack();
        // a scissor of the screen would cut the picture: off while drawing, back afterwards
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        int[] scissorBox = new int[4];
        if (scissor) GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, scissorBox);
        RenderSystem.disableScissor();
        RenderSystem.backupProjectionMatrix();
        modelView.pushPose();
        NativeImage image = null;
        try {
            target.setClearColor(0F, 0F, 0F, 0F);
            target.clear(Minecraft.ON_OSX);
            target.bindWrite(true);

            RenderSystem.setProjectionMatrix(new Matrix4f().setOrtho(x0, x1, y0, y1, -depth, depth), VertexSorting.ORTHOGRAPHIC_Z);
            modelView.setIdentity();
            RenderSystem.applyModelViewMatrix();
            Lighting.setupLevel(rotation);
            RenderSystem.enableDepthTest();

            MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
            renderBlocks(mc, pose, buffers, blocks, rotationSteps);
            buffers.endBatch();

            image = new NativeImage(width, height, false);
            RenderSystem.bindTexture(target.getColorTextureId());
            image.downloadTexture(0, false);
            // the frame buffer starts at the bottom row
            image.flipY();
        } catch (RuntimeException e) {
            LOGGER.warn("Workers: could not draw the picture of a template: {}", e.getMessage());
            if (image != null) image.close();
            image = null;
        } finally {
            modelView.popPose();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.restoreProjectionMatrix();
            Lighting.setupFor3DItems();
            target.destroyBuffers();
            mc.getMainRenderTarget().bindWrite(true);
            if (scissor) RenderSystem.enableScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
        }
        return image;
    }

    /** The blocks like {@link StructurePreviewWidget}: models, and block entities (chests, beds) by their renderer. */
    @SuppressWarnings("unchecked")
    private static void renderBlocks(Minecraft mc, PoseStack pose, MultiBufferSource buffers, List<ScannedBlock> blocks, int rotationSteps) {
        BlockRenderDispatcher dispatcher = mc.getBlockRenderer();
        java.util.Set<BlockPos> fluids = FluidPreview.positions(blocks);
        for (ScannedBlock block : blocks) {
            BlockState state = BuildArea.rotateBlockState(block.state(), rotationSteps);
            if (state == null) state = block.state();
            if (state.isAir()) continue;
            BlockPos pos = block.relativePos();

            pose.pushPose();
            pose.translate(pos.getX(), pos.getY(), pos.getZ());
            try {
                if (state.getRenderShape() == RenderShape.MODEL) {
                    FluidState fluid = state.getFluidState();
                    RenderType renderType = fluid.isEmpty() ? null : ItemBlockRenderTypes.getRenderLayer(fluid);
                    ModelData modelData = ModelData.EMPTY;
                    if (state.getBlock() instanceof EntityBlock entityBlock) {
                        BlockEntity be = entityBlock.newBlockEntity(BlockPos.ZERO, state);
                        if (be != null) modelData = be.getModelData();
                    }
                    dispatcher.renderSingleBlock(state, pose, buffers, FULL_BRIGHT, OverlayTexture.NO_OVERLAY, modelData, renderType);
                } else if (state.getBlock() instanceof EntityBlock entityBlock) {
                    BlockEntity be = entityBlock.newBlockEntity(pos, state);
                    if (be != null) {
                        if (mc.level != null) be.setLevel(mc.level);
                        BlockEntityRenderer<BlockEntity> renderer = (BlockEntityRenderer<BlockEntity>) mc.getBlockEntityRenderDispatcher().getRenderer(be);
                        if (renderer != null) renderer.render(be, 0F, pose, buffers, FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
                    }
                }
                // water and waterlogged blocks: the fluid on its own
                FluidPreview.render(pose, buffers, state.getFluidState(), pos, fluids, FULL_BRIGHT);
            } catch (RuntimeException ignored) {
                // a block a mod can not draw outside of a world stays out of the picture
            }
            pose.popPose();
        }
    }
}
