package com.talhanation.workers.compat;

import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.material.Fluids;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.FluidType;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandlerItem;

import javax.annotation.Nullable;

/**
 * Buckets for water: the vanilla bucket and every bucket with a fluid handler, e.g. the Wooden Bucket mod
 * (BucketLib keeps the fluid in the NBT of one item). Works without a dependency on those mods.
 */
public final class WaterBuckets {

    private static final int VOLUME = FluidType.BUCKET_VOLUME;

    private WaterBuckets() {
    }

    /** A bucket with (at least) one bucket of water. */
    public static boolean isFull(ItemStack stack) {
        if (stack.isEmpty()) return false;
        if (stack.getItem() instanceof BucketItem bucket) return bucket.getFluid().isSame(Fluids.WATER);
        IFluidHandlerItem handler = handler(stack);
        if (handler == null) return false;
        return handler.drain(new FluidStack(Fluids.WATER, VOLUME), IFluidHandler.FluidAction.SIMULATE).getAmount() >= VOLUME;
    }

    /** An empty bucket that takes one bucket of water. */
    public static boolean isEmpty(ItemStack stack) {
        if (stack.isEmpty()) return false;
        if (stack.is(Items.BUCKET)) return true;
        // a vanilla bucket with something else in it
        if (stack.getItem() instanceof BucketItem) return false;
        IFluidHandlerItem handler = handler(stack);
        if (handler == null) return false;
        for (int i = 0; i < handler.getTanks(); i++) if (!handler.getFluidInTank(i).isEmpty()) return false;
        return handler.fill(new FluidStack(Fluids.WATER, VOLUME), IFluidHandler.FluidAction.SIMULATE) >= VOLUME;
    }

    /** A bucket for water at all: full or empty. */
    public static boolean isBucket(ItemStack stack) {
        return isFull(stack) || isEmpty(stack);
    }

    /** One full bucket of the stack after pouring out its water: the empty bucket (the stack itself stays as it is). */
    public static ItemStack emptied(ItemStack stack) {
        if (stack.getItem() instanceof BucketItem) return new ItemStack(Items.BUCKET);
        IFluidHandlerItem handler = handler(stack);
        if (handler == null) return ItemStack.EMPTY;
        handler.drain(new FluidStack(Fluids.WATER, VOLUME), IFluidHandler.FluidAction.EXECUTE);
        return handler.getContainer();
    }

    /** One empty bucket of the stack after filling it at a water source (the stack itself stays as it is). */
    public static ItemStack filled(ItemStack stack) {
        if (stack.is(Items.BUCKET)) return new ItemStack(Items.WATER_BUCKET);
        IFluidHandlerItem handler = handler(stack);
        if (handler == null) return ItemStack.EMPTY;
        handler.fill(new FluidStack(Fluids.WATER, VOLUME), IFluidHandler.FluidAction.EXECUTE);
        return handler.getContainer();
    }

    /** The fluid handler of one item of the stack (a copy: simulating or filling never changes the stack). */
    @Nullable
    private static IFluidHandlerItem handler(ItemStack stack) {
        return stack.copyWithCount(1).getCapability(ForgeCapabilities.FLUID_HANDLER_ITEM).orElse(null);
    }
}
