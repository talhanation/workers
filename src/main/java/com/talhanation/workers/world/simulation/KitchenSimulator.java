package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.ai.CookWorkGoal;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.KitchenArea;
import com.talhanation.workers.world.simulation.SimulationData.StockEntry;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraftforge.common.ForgeHooks;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Kitchen, furnace by furnace, only with a cook like online. When the kitchen stops (its chunk stops ticking, or no
 * player near) every furnace is read: what is in it to cook, its fuel, its output, how long it still burns and how
 * far the item in it is. While away the furnaces cook on (vanilla times, a smoker twice as fast and burning its fuel
 * twice as fast), and the cook does his rounds like online: the cooked food out of the furnaces into the kitchen
 * chests, up to 8 raw food and the fuel for them in, raw food and fuel from his storage when the kitchen has none,
 * kitchen recipes (bread, cookies, stews) from what he carries and a quarter of the storage, cooked food to the
 * storage when he does not feed the villagers. When the kitchen ticks again the furnaces get their contents, the
 * chests get theirs through the kitchen's file. Feeding the villagers needs them, that is not simulated.
 */
public class KitchenSimulator implements AreaSimulator {
    /** A round of the cook: he looks at the furnaces, fetches, delivers. */
    private static final long ROUND = 600L;
    /** {@code CookWorkGoal}: kitchen recipes are checked every 1200 ticks, 80 ticks a craft, at most 16 a run. */
    private static final long CRAFT_EVERY = 1200L;
    private static final double CRAFT_TICKS = 80D;
    private static final int MAX_CRAFTS = 16;
    private static final int FURNACE_BATCH = 8;
    private static final int FETCH_STACKS = 4;
    private static final int STORAGE_SHARE = 4;
    private static final List<TagKey<Item>> FUEL_TAGS = List.of(ItemTags.COALS, ItemTags.PLANKS, ItemTags.LOGS_THAT_BURN);

    @Override
    public String id() {
        return "kitchen";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof KitchenArea;
    }

    // ------------------------------------------------------------------ snapshot

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        KitchenArea kitchen = (KitchenArea) area;
        if (kitchen.furnaceMap.isEmpty()) kitchen.scanArea();
        if (kitchen.furnaceMap.isEmpty()) return null;

        ListTag furnaces = new ListTag();
        for (Map.Entry<BlockPos, AbstractFurnaceBlockEntity> entry : kitchen.furnaceMap.entrySet()) {
            AbstractFurnaceBlockEntity furnace = entry.getValue();
            if (furnace == null || furnace.isRemoved()) continue;
            furnaces.add(SimFurnace.read(entry.getKey(), furnace));
        }
        if (furnaces.isEmpty()) return null;
        CompoundTag tag = new CompoundTag();
        tag.put("Furnaces", furnaces);
        tag.putBoolean("UseStorage", kitchen.getUseStorage());
        tag.putBoolean("FeedVillagers", kitchen.getFeedVillagers());
        tag.putLong("Clock", 0L);
        return tag;
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> cooks = step.workers("cook");
        if (cooks.isEmpty()) return;
        StockEntry kitchen = step.data.stocks.get(step.area.id);
        if (kitchen == null) return;
        CompoundTag state = step.area.state;
        boolean useStorage = state.getBoolean("UseStorage");
        ListTag furnaces = state.getList("Furnaces", Tag.TAG_COMPOUND);
        ServerLevel level = step.level;

        // their time in this step (the offline efficiency is the share of it): rounds of 600 ticks, each round done
        // by the cook whose turn it is, with his storage; the kitchen does not cook faster than the time that passed
        SimulationStep.Crew crew = step.crew(cooks, step.efficiency);
        long time = state.getLong("Clock") + (long) Math.min(crew.left(), step.ticks * step.efficiency);
        long craftClock = state.getLong("CraftClock");

        Map<Item, Integer> cooked = new HashMap<>();
        Map<Item, Integer> crafted = new HashMap<>();
        int fetched = 0, delivered = 0;
        Set<Item> cookedFoods = cookedFoods(level);
        while (time >= ROUND) {
            time -= ROUND;
            WorkerEntry cook = crew.take(ROUND);
            boolean charged = cook != null;
            if (cook == null) cook = crew.peek();
            if (cook == null) cook = cooks.get(0);
            // the storages around the kitchen that let cooks in, nearest first
            List<StockEntry> storages = useStorage ? step.areaStorages(cook) : List.of();
            boolean deliver = !state.getBoolean("FeedVillagers");
            int movedBefore = fetched + delivered + crafted.values().stream().mapToInt(Integer::intValue).sum();
            // the furnaces cook
            for (int i = 0; i < furnaces.size(); i++) SimFurnace.smelt(level, furnaces.getCompound(i), ROUND, recipe -> recipe.result().isEdible(), cooked);

            // his round: out with the cooked food, in with raw food and fuel
            for (int i = 0; i < furnaces.size(); i++) {
                CompoundTag furnace = furnaces.getCompound(i);
                ItemStack output = ItemStack.of(furnace.getCompound("Output"));
                if (!output.isEmpty()) {
                    int stored = kitchen.add(output.copy());
                    output.shrink(stored);
                    furnace.put("Output", output.save(new CompoundTag()));
                }
                int kind = furnace.getInt("Kind");
                if (ItemStack.of(furnace.getCompound("Input")).isEmpty()) {
                    Item raw = firstRaw(level, kitchen, kind);
                    if (raw != null) {
                        int taken = kitchen.take(raw, FURNACE_BATCH);
                        if (taken > 0) furnace.put("Input", new ItemStack(raw, taken).save(new CompoundTag()));
                    }
                }
                if (ItemStack.of(furnace.getCompound("Fuel")).isEmpty()) {
                    Item fuel = firstFuel(kitchen);
                    if (fuel != null) {
                        int burn = Math.max(1, ForgeHooks.getBurnTime(new ItemStack(fuel), RecipeType.SMELTING));
                        int amount = kitchen.take(fuel, Math.max(1, (FURNACE_BATCH * 200 + burn - 1) / burn));
                        if (amount > 0) furnace.put("Fuel", new ItemStack(fuel, amount).save(new CompoundTag()));
                    }
                }
            }

            for (StockEntry storage : storages) {
                // the kitchen has no raw food or no fuel: some from the storages (food all stacks but one, fuel one)
                boolean needFood = firstRaw(level, kitchen, SimFurnace.FURNACE) == null;
                boolean needFuel = firstFuel(kitchen) == null;
                if (!needFood && !needFuel) break;
                fetched += fetch(level, storage, kitchen, needFood, needFuel);
            }
            // feeding is off: the cooked food goes to the storages, the nearest first, the next when one is full
            for (StockEntry storage : storages) {
                if (!deliver) break;
                delivered += move(kitchen, storage, cookedFoods, FETCH_STACKS);
            }

            // kitchen recipes: from what he carries and a quarter of the storage, into the kitchen
            craftClock += ROUND;
            if (!storages.isEmpty() && craftClock >= CRAFT_EVERY) {
                craftClock = 0L;
                craft(step, cook, storages, kitchen, crafted);
            }

            // nothing to cook and nothing moved: he had nothing to do, the time is his again
            boolean busy = fetched + delivered + crafted.values().stream().mapToInt(Integer::intValue).sum() > movedBefore;
            for (int i = 0; i < furnaces.size() && !busy; i++) {
                if (!ItemStack.of(furnaces.getCompound(i).getCompound("Input")).isEmpty()) busy = true;
            }
            if (!busy && charged) crew.refund(cook, ROUND);
        }
        // the time they did not need goes to their other areas
        crew.giveBack();
        state.putLong("Clock", time);
        state.putLong("CraftClock", craftClock);
        step.data.setDirty();

        CompoundTag pending = step.area.pending;
        pending.put("Kitchen", state.copy());
        SimulationLog.track(step, cooks, 0D);
        CompoundTag cookedTag = pending.getCompound("Cooked");
        cooked.forEach((item, amount) -> cookedTag.putInt(SimulationStep.id(item), cookedTag.getInt(SimulationStep.id(item)) + amount));
        pending.put("Cooked", cookedTag);
        CompoundTag craftedTag = pending.getCompound("Crafted");
        crafted.forEach((item, amount) -> craftedTag.putInt(SimulationStep.id(item), craftedTag.getInt(SimulationStep.id(item)) + amount));
        pending.put("Crafted", craftedTag);
        pending.putInt("Fetched", pending.getInt("Fetched") + fetched);
        pending.putInt("Delivered", pending.getInt("Delivered") + delivered);

        cooked.forEach((item, amount) -> step.note(SimulationStep.id(item), amount));
        crafted.forEach((item, amount) -> step.note("crafted " + SimulationStep.id(item), amount));
        step.note("fetched", fetched);
        step.note("delivered", delivered);
    }

    /** Raw food in the stock the furnace can cook. */
    @Nullable
    private static Item firstRaw(ServerLevel level, StockEntry stock, int kind) {
        for (Item item : stock.allItems()) {
            if (stock.count(item) > 0 && cooksToFood(level, item, kind)) return item;
        }
        return null;
    }

    /** The furnace kind cooks the item into food. */
    private static boolean cooksToFood(ServerLevel level, Item item, int kind) {
        SimFurnace.Cooking recipe = SimFurnace.cooking(level, item, kind);
        return recipe != null && recipe.result().isEdible();
    }

    /** Fuel of the cook in the stock: coal and charcoal, planks, logs, in this order. */
    @Nullable
    private static Item firstFuel(StockEntry stock) {
        for (TagKey<Item> tag : FUEL_TAGS) {
            for (Item item : stock.allItems()) {
                ItemStack stack = new ItemStack(item);
                if (stock.count(item) > 0 && stack.is(tag) && ForgeHooks.getBurnTime(stack, RecipeType.SMELTING) > 0) return item;
            }
        }
        return null;
    }

    /** Raw food and fuel from the storage into the kitchen, like {@code CookWorkGoal.tryStartFetch}. @return items moved */
    private static int fetch(ServerLevel level, StockEntry storage, StockEntry kitchen, boolean needFood, boolean needFuel) {
        int moved = 0;
        int fuelStacks = 0;
        if (needFuel) {
            Item fuel = firstFuel(storage);
            if (fuel != null) {
                moved += transfer(storage, kitchen, fuel, new ItemStack(fuel).getMaxStackSize());
                fuelStacks = 1;
            }
        }
        if (needFood) {
            int stacks = FETCH_STACKS - fuelStacks;
            for (Item item : new ArrayList<>(storage.allItems())) {
                if (stacks <= 0) break;
                if (storage.count(item) <= 0 || !cooksToFood(level, item, SimFurnace.FURNACE)) continue;
                int max = new ItemStack(item).getMaxStackSize();
                int amount = Math.min(storage.count(item), stacks * max);
                int done = transfer(storage, kitchen, item, amount);
                moved += done;
                stacks -= (done + max - 1) / max;
            }
        }
        return moved;
    }

    /** Items of the set from one stock to the other, up to so many stacks. @return items moved */
    private static int move(StockEntry from, StockEntry to, Set<Item> items, int stacks) {
        int moved = 0;
        for (Item item : new ArrayList<>(from.allItems())) {
            if (stacks <= 0) break;
            if (!items.contains(item) || from.count(item) <= 0) continue;
            int max = new ItemStack(item).getMaxStackSize();
            int done = transfer(from, to, item, Math.min(from.count(item), stacks * max));
            moved += done;
            stacks -= (done + max - 1) / max;
        }
        return moved;
    }

    private static int transfer(StockEntry from, StockEntry to, Item item, int amount) {
        int room = to.space(new ItemStack(item));
        int taken = from.take(item, Math.min(amount, room));
        if (taken <= 0) return 0;
        int stored = to.add(new ItemStack(item, taken));
        // what did not fit after all goes back
        if (stored < taken) from.add(new ItemStack(item, taken - stored));
        return stored;
    }

    /**
     * Kitchen recipes like {@code CookWorkGoal.tryStartCraft}: round robin over the recipes, what he carries can be
     * used completely, of each storage only a quarter. The food goes into the kitchen.
     */
    private static void craft(SimulationStep step, WorkerEntry cook, List<StockEntry> storages, StockEntry kitchen, Map<Item, Integer> crafted) {
        ServerLevel level = step.level;
        List<CraftingRecipe> recipes = kitchenRecipes(level);
        if (recipes.isEmpty()) return;
        Map<Item, Integer> carried = new HashMap<>();
        for (ItemStack stack : cook.inventory) {
            if (!stack.isEmpty() && CookWorkGoal.isKitchenIngredient(stack)) carried.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
        Map<Item, Integer> stored = new HashMap<>();
        for (StockEntry storage : storages) {
            for (Item item : storage.allItems()) {
                if (CookWorkGoal.isKitchenIngredient(new ItemStack(item))) stored.merge(item, storage.count(item) / STORAGE_SHARE, Integer::sum);
            }
        }

        int crafts = 0;
        boolean progress = true;
        while (progress && crafts < MAX_CRAFTS) {
            progress = false;
            for (CraftingRecipe recipe : recipes) {
                if (crafts >= MAX_CRAFTS) break;
                Map<Item, Integer> fromCook = new HashMap<>();
                Map<Item, Integer> fromStorage = new HashMap<>();
                if (!reserve(recipe, carried, stored, fromCook, fromStorage)) continue;
                ItemStack result = recipe.getResultItem(level.registryAccess());
                if (kitchen.space(result) < result.getCount()) continue;
                // the ingredients go: from him, then from the storages, the nearest first
                fromCook.forEach((item, amount) -> step.take(cook, item, amount));
                fromStorage.forEach((item, amount) -> {
                    int left = amount;
                    for (StockEntry storage : storages) {
                        if (left <= 0) break;
                        left -= storage.take(item, left);
                    }
                });
                kitchen.add(result.copy());
                for (Ingredient ingredient : recipe.getIngredients()) {
                    // bowls and buckets come back (stews, cakes)
                    if (ingredient.isEmpty() || ingredient.getItems().length == 0) continue;
                    ItemStack remainder = ingredient.getItems()[0].getCraftingRemainingItem();
                    if (!remainder.isEmpty()) kitchen.add(remainder.copy());
                }
                crafted.merge(result.getItem(), result.getCount(), Integer::sum);
                crafts++;
                progress = true;
            }
        }
    }

    /** One craft of the recipe: what he carries first, then the storage share. False if something is missing. */
    private static boolean reserve(CraftingRecipe recipe, Map<Item, Integer> carried, Map<Item, Integer> stored,
                                   Map<Item, Integer> fromCook, Map<Item, Integer> fromStorage) {
        Map<Item, Integer> carriedCopy = new HashMap<>(carried);
        Map<Item, Integer> storedCopy = new HashMap<>(stored);
        Map<Item, Integer> cookUse = new HashMap<>();
        Map<Item, Integer> storageUse = new HashMap<>();
        for (Ingredient ingredient : recipe.getIngredients()) {
            if (ingredient.isEmpty()) continue;
            boolean found = false;
            for (ItemStack option : ingredient.getItems()) {
                Item item = option.getItem();
                if (carriedCopy.getOrDefault(item, 0) > 0) {
                    carriedCopy.merge(item, -1, Integer::sum);
                    cookUse.merge(item, 1, Integer::sum);
                    found = true;
                    break;
                }
            }
            if (!found) {
                for (ItemStack option : ingredient.getItems()) {
                    Item item = option.getItem();
                    if (storedCopy.getOrDefault(item, 0) > 0) {
                        storedCopy.merge(item, -1, Integer::sum);
                        storageUse.merge(item, 1, Integer::sum);
                        found = true;
                        break;
                    }
                }
            }
            if (!found) return false;
        }
        carried.clear();
        carried.putAll(carriedCopy);
        stored.clear();
        stored.putAll(storedCopy);
        fromCook.putAll(cookUse);
        fromStorage.putAll(storageUse);
        return true;
    }

    private static List<CraftingRecipe> kitchenRecipes;
    private static Set<Item> cookedFoods;

    /** Crafting recipes with an edible result of kitchen ingredients only, like the cook online. */
    private static List<CraftingRecipe> kitchenRecipes(ServerLevel level) {
        if (kitchenRecipes == null) {
            kitchenRecipes = new ArrayList<>();
            for (CraftingRecipe recipe : level.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING)) {
                if (recipe.isSpecial()) continue;
                ItemStack result = recipe.getResultItem(level.registryAccess());
                if (result.isEmpty() || !result.isEdible()) continue;
                if (CookWorkGoal.isKitchenRecipe(recipe)) kitchenRecipes.add(recipe);
            }
        }
        return kitchenRecipes;
    }

    /** What the cook counts as cooked food: edible furnace results and the kitchen recipes. */
    private static Set<Item> cookedFoods(ServerLevel level) {
        if (cookedFoods == null) {
            cookedFoods = new HashSet<>();
            for (SmeltingRecipe recipe : level.getRecipeManager().getAllRecipesFor(RecipeType.SMELTING)) {
                ItemStack result = recipe.getResultItem(level.registryAccess());
                if (!result.isEmpty() && result.getItem().isEdible()) cookedFoods.add(result.getItem());
            }
            for (CraftingRecipe recipe : kitchenRecipes(level)) cookedFoods.add(recipe.getResultItem(level.registryAccess()).getItem());
        }
        return cookedFoods;
    }

    // ------------------------------------------------------------------ apply

    /** The furnaces get their contents, how long they still burn and how far the item in them is. */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        int set = 0;
        if (pending.contains("Kitchen")) {
            ListTag furnaces = pending.getCompound("Kitchen").getList("Furnaces", Tag.TAG_COMPOUND);
            for (int i = 0; i < furnaces.size(); i++) {
                if (SimFurnace.write(level, furnaces.getCompound(i))) set++;
            }
        }
        SimulationLog.info("kitchen {}: {} furnaces set", area.getUUID(), set);
        SimulationLog.report(area, pending, level, "kitchen",
                "cooked: " + items(pending.getCompound("Cooked")),
                "crafted: " + items(pending.getCompound("Crafted")),
                String.format(Locale.ROOT, "fetched %d from the storage, delivered %d to it", pending.getInt("Fetched"), pending.getInt("Delivered")));
        return true;
    }

    private static String items(CompoundTag tag) {
        if (tag.isEmpty()) return "-";
        StringJoiner joiner = new StringJoiner(", ");
        for (String key : tag.getAllKeys()) joiner.add(tag.getInt(key) + "x " + key.replace("minecraft:", ""));
        return joiner.toString();
    }
}
