package com.talhanation.workers.world.simulation;

import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.ForgeHooks;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

/**
 * A furnace in the file of the simulation (kitchen, workshop): its three slots, how long it still burns and how far
 * the item in it is. It cooks like vanilla: the cooking time of the recipe, one fuel item after the other; a smoker
 * and a blast furnace cook twice as fast and burn their fuel twice as fast.
 */
public final class SimFurnace {
    public static final int FURNACE = 0;
    public static final int SMOKER = 1;
    public static final int BLAST = 2;

    private SimFurnace() {
    }

    /** The furnace as it is in the world. */
    public static CompoundTag read(BlockPos pos, AbstractFurnaceBlockEntity furnace) {
        CompoundTag saved = furnace.saveWithoutMetadata();
        CompoundTag tag = new CompoundTag();
        tag.putLong("Pos", pos.asLong());
        tag.putInt("Kind", furnace instanceof SmokerBlockEntity ? SMOKER : furnace instanceof BlastFurnaceBlockEntity ? BLAST : FURNACE);
        tag.put("Input", furnace.getItem(0).save(new CompoundTag()));
        tag.put("Fuel", furnace.getItem(1).save(new CompoundTag()));
        tag.put("Output", furnace.getItem(2).save(new CompoundTag()));
        tag.putInt("Burn", saved.getInt("BurnTime"));
        tag.putInt("Progress", saved.getInt("CookTime"));
        return tag;
    }

    public static ItemStack input(CompoundTag furnace) {
        return ItemStack.of(furnace.getCompound("Input"));
    }

    public static ItemStack fuel(CompoundTag furnace) {
        return ItemStack.of(furnace.getCompound("Fuel"));
    }

    public static ItemStack output(CompoundTag furnace) {
        return ItemStack.of(furnace.getCompound("Output"));
    }

    public static void setInput(CompoundTag furnace, ItemStack stack) {
        furnace.put("Input", stack.save(new CompoundTag()));
    }

    public static void setFuel(CompoundTag furnace, ItemStack stack) {
        furnace.put("Fuel", stack.save(new CompoundTag()));
    }

    public static void setOutput(CompoundTag furnace, ItemStack stack) {
        furnace.put("Output", stack.save(new CompoundTag()));
    }

    /** Ticks the fuel burns in this furnace (a smoker or blast furnace burns it twice as fast). */
    public static int burnTicks(ItemStack fuel, int kind) {
        if (fuel.isEmpty()) return 0;
        int ticks = ForgeHooks.getBurnTime(fuel, RecipeType.SMELTING);
        return kind == FURNACE ? ticks : ticks / 2;
    }

    /** The recipe of the furnace kind for one item: its result and its cooking time. */
    public record Cooking(ItemStack result, int ticks) {
    }

    private static final List<Map<Item, Optional<Cooking>>> CACHE = List.of(new HashMap<>(), new HashMap<>(), new HashMap<>());

    @Nullable
    public static Cooking cooking(ServerLevel level, Item item, int kind) {
        return CACHE.get(kind).computeIfAbsent(item, key -> {
            SimpleContainer input = new SimpleContainer(new ItemStack(key));
            AbstractCookingRecipe recipe = switch (kind) {
                case SMOKER -> level.getRecipeManager().getRecipeFor(RecipeType.SMOKING, input, level).orElse(null);
                case BLAST -> level.getRecipeManager().getRecipeFor(RecipeType.BLASTING, input, level).orElse(null);
                default -> level.getRecipeManager().getRecipeFor(RecipeType.SMELTING, input, level).orElse(null);
            };
            if (recipe == null) return Optional.empty();
            ItemStack result = recipe.getResultItem(level.registryAccess());
            if (result.isEmpty()) return Optional.empty();
            return Optional.of(new Cooking(result.copy(), Math.max(1, recipe.getCookingTime())));
        }).orElse(null);
    }

    /**
     * The furnace cooks for the time: what its recipe allows ({@code allowed}), while it has fuel and room in the
     * output. @param done gets the results
     */
    public static void smelt(ServerLevel level, CompoundTag furnace, long ticks, Predicate<Cooking> allowed, Map<Item, Integer> done) {
        int kind = furnace.getInt("Kind");
        ItemStack input = input(furnace);
        ItemStack fuel = fuel(furnace);
        ItemStack output = output(furnace);
        int burn = furnace.getInt("Burn");
        int progress = furnace.getInt("Progress");
        long left = ticks;
        while (left > 0) {
            Cooking recipe = input.isEmpty() ? null : cooking(level, input.getItem(), kind);
            if (recipe != null && !allowed.test(recipe)) recipe = null;
            boolean room = recipe != null && (output.isEmpty() || ItemStack.isSameItemSameTags(output, recipe.result())
                    && output.getCount() + recipe.result().getCount() <= output.getMaxStackSize());
            if (!room) {
                // nothing to cook: the fire burns down, the progress goes back
                burn = (int) Math.max(0L, burn - left);
                progress = 0;
                break;
            }
            if (burn <= 0) {
                int fuelTicks = burnTicks(fuel, kind);
                if (fuelTicks <= 0) {
                    progress = 0;
                    break;
                }
                burn = fuelTicks;
                ItemStack remainder = fuel.getCraftingRemainingItem();
                fuel.shrink(1);
                if (fuel.isEmpty() && !remainder.isEmpty()) fuel = remainder.copy();
            }
            int use = (int) Math.min(left, Math.min(burn, recipe.ticks() - progress));
            progress += use;
            burn -= use;
            left -= use;
            if (progress >= recipe.ticks()) {
                progress = 0;
                input.shrink(1);
                if (output.isEmpty()) output = recipe.result().copy();
                else output.grow(recipe.result().getCount());
                done.merge(recipe.result().getItem(), recipe.result().getCount(), Integer::sum);
            }
        }
        setInput(furnace, input);
        setFuel(furnace, fuel);
        setOutput(furnace, output);
        furnace.putInt("Burn", burn);
        furnace.putInt("Progress", progress);
    }

    /** Ticks of fuel the furnace has: what burns now and the fuel in its slot. */
    public static int fuelLeft(CompoundTag furnace) {
        ItemStack fuel = fuel(furnace);
        return furnace.getInt("Burn") + fuel.getCount() * burnTicks(fuel, furnace.getInt("Kind"));
    }

    /** The furnace in the world gets the slots, the burn time and the progress of the file. @return false if it is gone */
    public static boolean write(ServerLevel level, CompoundTag furnace) {
        BlockPos pos = BlockPos.of(furnace.getLong("Pos"));
        if (!level.isLoaded(pos)) return false;
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (!(blockEntity instanceof AbstractFurnaceBlockEntity real)) return false;
        CompoundTag saved = real.saveWithoutMetadata();
        NonNullList<ItemStack> items = NonNullList.withSize(3, ItemStack.EMPTY);
        items.set(0, input(furnace));
        items.set(1, fuel(furnace));
        items.set(2, output(furnace));
        saved.remove("Items");
        ContainerHelper.saveAllItems(saved, items);
        int burn = furnace.getInt("Burn");
        saved.putInt("BurnTime", burn);
        saved.putInt("CookTime", furnace.getInt("Progress"));
        real.load(saved);
        real.setChanged();
        BlockState state = level.getBlockState(pos);
        if (state.hasProperty(AbstractFurnaceBlock.LIT) && state.getValue(AbstractFurnaceBlock.LIT) != burn > 0) {
            level.setBlock(pos, state.setValue(AbstractFurnaceBlock.LIT, burn > 0), 3);
        }
        return true;
    }
}
