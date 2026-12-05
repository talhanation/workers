package com.talhanation.workers.entities.ai.navigation;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What workers climb: the climbable blocks of the game (ladders, vines, scaffolding: the tag minecraft:climbable),
 * and like vanilla a trapdoor right on top of a ladder with the same facing (wooden ones also closed, the climb goal
 * opens them). Only reads blocks, so the async path workers can use it.
 */
public final class WorkersClimb {

    private WorkersClimb() {
    }

    public static boolean canClimbAt(BlockGetter level, int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = level.getBlockState(pos);
        if (state.is(BlockTags.CLIMBABLE)) return true;
        if (!(state.getBlock() instanceof TrapDoorBlock)) return false;
        if (!state.getValue(TrapDoorBlock.OPEN) && !state.is(BlockTags.WOODEN_TRAPDOORS)) return false;
        BlockState below = level.getBlockState(pos.relative(Direction.DOWN));
        return below.getBlock() instanceof LadderBlock && below.getValue(LadderBlock.FACING) == state.getValue(TrapDoorBlock.FACING);
    }

    public static boolean isClosedWoodenTrapdoor(BlockState state) {
        return state.getBlock() instanceof TrapDoorBlock && state.is(BlockTags.WOODEN_TRAPDOORS) && !state.getValue(TrapDoorBlock.OPEN);
    }
}
