package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.BuilderEntity;
import com.talhanation.workers.entities.CraftsmanEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.entities.workarea.WorkshopArea;
import com.talhanation.workers.world.CraftOrder;
import com.talhanation.workers.world.NeededItem;
import com.talhanation.workers.world.VillagerPriceTable;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Tiers;
import net.minecraft.world.item.TieredItem;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraftforge.common.Tags;

import javax.annotation.Nullable;
import java.lang.ref.WeakReference;
import java.util.*;

/**
 * Where everything the claim needs comes from. Run in every daily check and again right away when a builder or
 * crafter of the claim waits for items.
 * <p>
 * Demands: the tools of the workers (plus one spare when a crafter can make them), the required items every worker
 * asks for (lead, bucket, shears, torches, seeds ...), the remaining materials of the running builds, the materials
 * of the planned builds and the missing ingredients of blocked workshop orders of the claim.
 * <p>
 * Every demand is covered in this order:
 * <ol>
 *     <li>the storages and workshop chests of the claim,</li>
 *     <li>the crafter, with any crafting or smelting recipe; the ingredients are demands again (sticks from planks,
 *     planks from logs, iron from raw iron, fuel for the furnace),</li>
 *     <li>a work area of the claim that produces it (logs, stone, ores, crops, wool, fish); a missing one is built
 *     first,</li>
 *     <li>the merchant, if villagers sell it,</li>
 *     <li>the player, told once in the report.</li>
 * </ol>
 * The crafter is chosen over a producer only if he is faster (all ingredients there), buying the finished item
 * over buying its ingredients. A producer that delivered nothing for some days is skipped.
 * The crafter brings his products to the storage himself (workshop setting "use storage"), nothing is moved here.
 * The result is the "supply" list of the module data: what comes from where, for whom.
 */
public final class SupplyPlanner {

    public static final int SRC_STORAGE = 0;
    public static final int SRC_CRAFT = 1;
    public static final int SRC_PRODUCER = 2;
    public static final int SRC_MERCHANT = 3;
    public static final int SRC_PLAYER = 4;

    private static final int MAX_DEPTH = 6;
    /** Governor orders in the workshop, the rest stays free for the player. */
    private static final int MAX_ORDERS = 10;
    private static final int MAX_LINES = 40;
    private static final int MAX_OPTIONS = 16;
    /** Days the Governor waits for a producer before he looks for another source (twice as long while it is built). */
    private static final int PRODUCER_DAYS = 3;
    /** Ticks between two runs from events. */
    private static final int RERUN_TICKS = 200;
    /**
     * Order of the tool materials when a worker needs "any pickaxe": the one that is there or can be made soonest
     * wins, on a tie the cheaper one. Stone is not always there, so wood comes right after it.
     */
    private static final List<Tiers> TIER_ORDER = List.of(Tiers.STONE, Tiers.WOOD, Tiers.IRON, Tiers.GOLD, Tiers.DIAMOND, Tiers.NETHERITE);

    private static final Set<Item> MINED = Set.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.COAL, Items.RAW_IRON,
            Items.RAW_COPPER, Items.RAW_GOLD, Items.REDSTONE, Items.LAPIS_LAZULI, Items.GRAVEL, Items.FLINT, Items.DIRT,
            Items.ANDESITE, Items.DIORITE, Items.GRANITE, Items.TUFF);
    private static final Set<Item> FARMED = Set.of(Items.WHEAT, Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO,
            Items.BEETROOT, Items.BEETROOT_SEEDS, Items.PUMPKIN, Items.MELON_SLICE);
    private static final Set<Item> ANIMAL = Set.of(Items.LEATHER, Items.BEEF, Items.PORKCHOP, Items.CHICKEN, Items.MUTTON,
            Items.EGG, Items.FEATHER);

    private static WeakReference<RecipeManager> cachedManager = new WeakReference<>(null);
    private static int cachedCount = -1;
    private static Map<Item, List<Recipe<?>>> cachedRecipes = Map.of();

    private record Choice(int source, @Nullable Recipe<?> recipe, String detail, @Nullable ProductionStep step) {
    }

    private static final Choice PLAYER = new Choice(SRC_PLAYER, null, "", null);

    private static final class Line {
        final Item item;
        final int source;
        final String detail;
        int amount;
        final Set<String> fors = new LinkedHashSet<>();

        Line(Item item, int source, String detail) {
            this.item = item;
            this.source = source;
            this.detail = detail;
        }
    }

    private final GovernorContext ctx;
    private final ClaimInventory inv;
    private final CompoundTag md;
    private final long day;
    private final RegistryAccess access;
    @Nullable
    private final WorkshopArea workshop;
    private final boolean furnace;
    private final int[] terrain;
    private final CompoundTag waitSince;
    private final Map<Item, List<Recipe<?>>> recipes;

    /** Items in the storages and workshop chests at the start. */
    private final Map<Item, Integer> present = new HashMap<>();
    /** What is still free of it. */
    private final Map<Item, Integer> available = new HashMap<>();
    private final Map<Item, Choice> choices = new HashMap<>();
    private final Set<Item> computing = new HashSet<>();
    /** Items being crafted right now, up the chain: one of them is never made for its own ingredients (a circle). */
    private final Set<Item> crafting = new HashSet<>();
    private final Map<String, Line> lines = new LinkedHashMap<>();
    private final Map<Item, Integer> topLevel = new LinkedHashMap<>();
    private final Map<Item, Integer> craft = new LinkedHashMap<>();
    private final Map<Item, Recipe<?>> craftRecipe = new HashMap<>();

    /** Taken from the storages for a demand, the merchant does not sell it. */
    final Map<Item, Integer> reserved = new HashMap<>();
    /** The merchant buys it. */
    final Map<Item, Integer> buy = new LinkedHashMap<>();
    /** Only the player can bring it. */
    final Map<Item, Integer> player = new LinkedHashMap<>();
    /** A work area of the claim brings it. */
    final Map<Item, Integer> waiting = new LinkedHashMap<>();
    /** Buildings the supply waits for, built before the others. */
    final Set<ProductionStep> wantedSteps = new LinkedHashSet<>();
    /** Tools the workers miss right now, for the report. */
    final Map<Item, Integer> missingTools = new LinkedHashMap<>();

    private SupplyPlanner(GovernorContext ctx, ClaimInventory inv) {
        this.ctx = ctx;
        this.inv = inv;
        this.md = ctx.getModuleData();
        this.day = ctx.getDay();
        this.access = inv.level.registryAccess();
        this.terrain = GovernorTerrain.totals(md);
        this.waitSince = md.getCompound("waitSince");
        this.recipes = recipes(inv.level.getRecipeManager(), access);

        WorkshopArea chosen = null;
        if (!inv.workers(CraftsmanEntity.class).isEmpty()) chosen = inv.areas(WorkshopArea.class).stream().findFirst().orElse(null);
        this.workshop = chosen;
        this.furnace = chosen != null && (chosen.getFurnaceCount() > 0 || !chosen.getAllFurnaces().isEmpty());

        for (Map.Entry<Item, Integer> entry : inv.stock.entrySet()) present.merge(entry.getKey(), entry.getValue(), Integer::sum);
        if (chosen != null) for (ItemStack stack : chosen.snapshotContents()) present.merge(stack.getItem(), stack.getCount(), Integer::sum);
        available.putAll(present);
    }

    // ------------------------------------------------------------------ entry points

    /**
     * Plans the supply of the claim and applies it: workshop orders and merchant trades.
     * @param buildNeeds materials of the planned builds per step key, null = the ones of the last daily check
     */
    public static SupplyPlanner run(GovernorContext ctx, ClaimInventory inv, @Nullable CompoundTag buildNeeds) {
        CompoundTag md = ctx.getModuleData();
        if (buildNeeds != null) md.put("buildNeeds", buildNeeds);
        else buildNeeds = md.getCompound("buildNeeds");
        md.putLong("supplyTick", inv.level.getGameTime());

        SupplyPlanner planner = new SupplyPlanner(ctx, inv);
        planner.collectDemands(buildNeeds);
        planner.applyOrders();
        planner.write();
        return planner;
    }

    /** Run again right away, e.g. a builder waits for materials. At most every few seconds per claim. */
    public static void rerun(GovernorContext ctx) {
        UUID owner = ctx.getOwner();
        if (owner == null || ctx.getClaim().getClaimedChunks().isEmpty()) return;
        CompoundTag md = ctx.getModuleData();
        long now = ctx.getLevel().getGameTime();
        if (md.contains("supplyTick") && now - md.getLong("supplyTick") >= 0 && now - md.getLong("supplyTick") < RERUN_TICKS) return;
        ClaimInventory inv = ClaimInventory.collect(ctx.getLevel(), ctx.getClaim(), owner);
        SupplyPlanner planner = run(ctx, inv, null);
        GovernorMarket.updateTrades(inv, md, planner.buy, planner.reserved, ctx.getInhabitants(), false);
    }

    // ------------------------------------------------------------------ demands

    private void collectDemands(CompoundTag buildNeeds) {
        // tools of the workers, one spare of each when the crafter can make them
        Set<Class<? extends Item>> inUse = new LinkedHashSet<>();
        for (AbstractWorkerEntity worker : inv.workers) {
            Class<? extends Item> tool = GovernorMarket.toolOf(worker);
            if (tool == null) continue;
            inUse.add(tool);
            if (!GovernorMarket.hasTool(worker, tool)) {
                Item item = demandAny(toolOptions(tool), 1, "e:" + worker.getType().getDescriptionId());
                if (item != null) missingTools.merge(item, 1, Integer::sum);
            }
        }
        if (workshop != null) for (Class<? extends Item> tool : inUse) demandAny(toolOptions(tool), 1, "t");

        // what the workers ask for
        for (AbstractWorkerEntity worker : inv.workers) {
            Class<? extends Item> tool = GovernorMarket.toolOf(worker);
            boolean builder = worker instanceof BuilderEntity;
            for (NeededItem need : new ArrayList<>(worker.neededItems)) {
                if (!need.required || need.count <= 0) continue;
                List<Item> options = toolOptions(need);
                if (options.isEmpty()) continue;
                // the tool is above, the materials of a build below
                if (tool != null && tool.isInstance(options.get(0))) continue;
                if (builder && options.get(0) instanceof BlockItem) continue;
                demandAny(options, need.count, "e:" + worker.getType().getDescriptionId());
            }
        }

        // running builds: what is not placed yet and not carried by a builder
        CompoundTag builds = md.getCompound("builds");
        for (BuildArea area : inv.areas(BuildArea.class)) {
            // a build paid in currency needs no materials
            if (area.isDone() || area.isPaidWithCurrency()) continue;
            BuildArea.BuildStatus status = area.getBuildStatus();
            if (!status.isWorking() && status != BuildArea.BuildStatus.WAITING_FOR_BUILDER) continue;
            String forKey;
            if (inv.claim.getUUID().equals(area.governorClaim)) {
                String type = builds.getCompound(area.getUUID().toString()).getString("type");
                forKey = "s:" + (type.isEmpty() ? "building" : type.equals("road") ? "road_net" : type);
            }
            else {
                forKey = "p";
            }
            for (Map.Entry<Item, Integer> entry : area.getRemainingMaterialMap().entrySet()) {
                Item item = entry.getKey();
                int carried = 0;
                for (BuilderEntity builder : inv.workers(BuilderEntity.class)) carried += builder.countMatchingItems(stack -> stack.is(item));
                demand(item, entry.getValue() - carried, forKey);
            }
        }

        // planned builds that wait for materials
        for (String key : buildNeeds.getAllKeys()) {
            for (Map.Entry<Item, Integer> entry : GovernorProduction.decode(buildNeeds.getString(key)).entrySet()) {
                demand(entry.getKey(), entry.getValue(), "s:" + key);
            }
        }

        // the specialities the player set: kept in stock (see Specialities)
        for (Specialities.Special special : Specialities.get(md)) {
            if (!special.own()) continue;
            Item item = Specialities.item(special);
            if (item != null) specialDemand(item, special.export());
        }

        // blocked orders of the workshops in the claim (player orders, other modules), not the own ones
        String own = prefix() + "craft:";
        for (WorkshopArea area : inv.areas(WorkshopArea.class)) {
            for (CraftOrder order : area.getOrders()) {
                if (!order.enabled || order.status != CraftOrder.Status.MISSING_ITEMS) continue;
                if (order.sourceKey != null && order.sourceKey.startsWith(own)) continue;
                String forKey = "o:" + GovernorMarket.id(order.result.getItem());
                for (ItemStack stack : order.missing) demand(stack.getItem(), stack.getCount(), forKey);
            }
        }
    }

    /**
     * A speciality of the player: made up to its stock amount, like any other demand (the crafter makes it, a
     * missing producer is built, missing ingredients are bought). One for export is not bought finished (that
     * would only pass money through the merchant), and what lies in the storage is not held back from the sale.
     */
    private void specialDemand(Item item, boolean export) {
        if (export && choose(item, 0).source() == SRC_MERCHANT) return;
        int held = reserved.getOrDefault(item, 0);
        demand(item, Specialities.target(item), "x:" + GovernorMarket.id(item));
        if (export) {
            if (held > 0) reserved.put(item, held);
            else reserved.remove(item);
        }
    }

    /** Options per tool class and per request of a worker, so the item registry is not searched every minute. */
    private static final Map<Class<? extends Item>, List<Item>> TOOL_OPTIONS = new HashMap<>();
    private static final Map<NeededItem, List<Item>> NEED_OPTIONS = new WeakHashMap<>();

    static List<Item> toolOptions(Class<? extends Item> tool) {
        // the class is checked against the item, not the stack
        return TOOL_OPTIONS.computeIfAbsent(tool, t -> Collections.unmodifiableList(toolOptions(stack -> t.isInstance(stack.getItem()))));
    }

    /** A request stays on the worker until it is fulfilled, so its options are kept as long as the request lives. */
    static List<Item> toolOptions(NeededItem need) {
        return NEED_OPTIONS.computeIfAbsent(need, n -> Collections.unmodifiableList(toolOptions(n::matches)));
    }

    /**
     * The items that fulfil a request, best first: tools by their material (see {@link #TIER_ORDER}), modded
     * materials after the vanilla ones, other items in registry order.
     */
    static List<Item> toolOptions(java.util.function.Predicate<ItemStack> matcher) {
        List<Item> items = new ArrayList<>();
        for (Item item : net.minecraft.core.registries.BuiltInRegistries.ITEM) {
            if (item == Items.AIR || !matcher.test(new ItemStack(item))) continue;
            items.add(item);
        }
        items.sort(Comparator.comparingInt(SupplyPlanner::tierRank));
        return items.size() > MAX_OPTIONS ? new ArrayList<>(items.subList(0, MAX_OPTIONS)) : items;
    }

    private static int tierRank(Item item) {
        if (!(item instanceof TieredItem tiered) || !(tiered.getTier() instanceof Tiers tier)) return item instanceof TieredItem ? TIER_ORDER.size() : 0;
        return TIER_ORDER.indexOf(tier);
    }

    /**
     * A demand any of the items fulfils (any pickaxe): one from the storage, else the one that can be supplied
     * soonest, from stone over wood up to iron.
     * @return the item it is covered with, null if there is none
     */
    @Nullable
    private Item demandAny(List<Item> options, int amount, String forKey) {
        if (amount <= 0 || options.isEmpty()) return null;
        Item used = null;
        for (Item option : options) {
            if (amount <= 0) return used;
            int taken = take(option, amount, forKey);
            if (taken > 0) {
                topLevel.merge(option, taken, Integer::sum);
                amount -= taken;
                used = option;
            }
        }
        if (amount <= 0) return used;
        // the one that is ready soonest: a stone pickaxe waits for the mine (that needs the pickaxe), wood is there
        Item best = options.get(0);
        int score = Integer.MAX_VALUE;
        for (Item option : options) {
            int s = readiness(option);
            if (s < score) {
                score = s;
                best = option;
            }
        }
        topLevel.merge(best, amount, Integer::sum);
        supply(best, amount, forKey, 0, false);
        return best;
    }

    private void demand(Item item, int amount, String forKey) {
        if (amount <= 0 || item == Items.AIR) return;
        topLevel.merge(item, amount, Integer::sum);
        supply(item, amount, forKey, 0, true);
    }

    // ------------------------------------------------------------------ resolving

    /** Covers the amount: from the storages, then from the best source. */
    private void supply(Item item, int amount, String forKey, int depth, boolean fromStorage) {
        if (fromStorage) amount -= take(item, amount, forKey);
        if (amount <= 0) return;

        // a circle (coal smelted from coal ore needs coal as fuel ...) or a chain too long: the player brings it
        if (crafting.contains(item) || depth > MAX_DEPTH + 2) {
            line(item, SRC_PLAYER, "", forKey, amount);
            player.merge(item, amount, Integer::sum);
            return;
        }
        Choice choice = choose(item, depth);
        line(item, choice.source(), choice.detail(), forKey, amount);
        switch (choice.source()) {
            case SRC_CRAFT -> craft(item, amount, Objects.requireNonNull(choice.recipe()), depth);
            case SRC_PRODUCER -> {
                waiting.merge(item, amount, Integer::sum);
                if (producerOf(item) == ProductionStep.FARM) seedFor(item, forKey);
            }
            case SRC_MERCHANT -> buy.merge(item, amount, Integer::sum);
            default -> player.merge(item, amount, Integer::sum);
        }
        if (choice.step() != null) wantedSteps.add(choice.step());
    }

    /** Seeds a field starts with when the claim has none of a crop it needs. */
    private static final int SEEDS_TO_START = 4;

    /**
     * A field can only grow it from its seed: none in the claim, then a few seeds are needed first, from the
     * merchant if villagers sell them, else from the player (wild flax ...).
     */
    private void seedFor(Item product, String forKey) {
        Item seed = GovernorFields.seedOf(product);
        if (seed == null || inv.stock.getOrDefault(seed, 0) > 0 || seedsAsked.contains(seed)) return;
        seedsAsked.add(seed);
        int amount = SEEDS_TO_START - take(seed, SEEDS_TO_START, forKey);
        if (amount <= 0) return;
        if (buyable(seed)) {
            line(seed, SRC_MERCHANT, hasMerchant() ? "" : "no_merchant", forKey, amount);
            buy.merge(seed, amount, Integer::sum);
        }
        else {
            line(seed, SRC_PLAYER, "", forKey, amount);
            player.merge(seed, amount, Integer::sum);
        }
    }

    private final Set<Item> seedsAsked = new HashSet<>();

    private int take(Item item, int amount, String forKey) {
        int take = Math.min(amount, available.getOrDefault(item, 0));
        if (take <= 0) return 0;
        available.merge(item, -take, Integer::sum);
        reserved.merge(item, take, Integer::sum);
        line(item, SRC_STORAGE, "", forKey, take);
        return take;
    }

    /** The best source of an item, the same for all demands of one run. */
    private Choice choose(Item item, int depth) {
        Choice known = choices.get(item);
        if (known != null) return known;
        // a recipe that needs its own result (blocks and ingots) is no way
        if (!computing.add(item)) return PLAYER;

        Choice best = null;
        ProductionStep step = producerOf(item);
        if (step != null) best = producerChoice(item, step);
        if (best == null && buyable(item)) {
            boolean merchant = hasMerchant();
            best = new Choice(SRC_MERCHANT, null, merchant ? "" : "no_merchant", merchant ? null : ProductionStep.MARKET);
        }

        List<Recipe<?>> list = recipes.getOrDefault(item, List.of());
        if (!list.isEmpty() && depth < MAX_DEPTH) {
            Recipe<?> recipe = null;
            int score = SRC_PLAYER;
            boolean noFurnace = false;
            for (Recipe<?> candidate : list) {
                if (candidate instanceof SmeltingRecipe && workshop != null && !furnace) {
                    noFurnace = true;
                    continue;
                }
                int s = recipeScore(candidate, depth);
                if (s < score) {
                    score = s;
                    recipe = candidate;
                }
            }
            if (recipe != null) {
                int craftScore = Math.max(SRC_CRAFT, score);
                if (workshop == null) {
                    if (best == null) best = new Choice(SRC_PLAYER, null, "no_crafter", ProductionStep.WORKSHOP);
                }
                else if (best == null || craftScore < best.source()) {
                    best = new Choice(SRC_CRAFT, recipe, "", null);
                }
            }
            else if (noFurnace && best == null) {
                best = new Choice(SRC_PLAYER, null, "no_furnace", null);
            }
        }
        if (best == null) best = PLAYER;
        computing.remove(item);
        // a choice without looking at the recipes (too deep) is not kept, a shallower demand looks again
        if (list.isEmpty() || depth < MAX_DEPTH) choices.put(item, best);
        return best;
    }

    @Nullable
    private Choice producerChoice(Item item, ProductionStep step) {
        boolean exists = step.getArea() != null && !inv.areas(step.getArea()).isEmpty();
        if (!exists && GovernorProduction.impossibleReason(step, md, terrain, inv) != null) return null;
        // no template for its building: it will not be built, the next source right away (merchant, player);
        // fields and forests are marked without a template
        if (!exists && step != ProductionStep.FARM && step != ProductionStep.LUMBER
                && GovernorProduction.chooseTemplate(inv.level, ctx, md, inv, step, false) == null) return null;
        String id = GovernorMarket.id(item);
        // nothing came for days: look for another source
        if (waitSince.contains(id) && day - waitSince.getLong(id) >= (exists ? PRODUCER_DAYS : 2L * PRODUCER_DAYS)) return null;
        return exists ? new Choice(SRC_PRODUCER, null, step.getKey(), null) : new Choice(SRC_PRODUCER, null, "planned:" + step.getKey(), step);
    }

    /** The worst source among the ingredients of a recipe. */
    private int recipeScore(Recipe<?> recipe, int depth) {
        int worst = SRC_STORAGE;
        for (Ingredient ingredient : groups(recipe).keySet()) {
            worst = Math.max(worst, ingredientScore(options(ingredient), depth));
            if (worst >= SRC_PLAYER) return worst;
        }
        if (recipe instanceof SmeltingRecipe) worst = Math.max(worst, fuelScore(depth));
        return worst;
    }

    private int ingredientScore(List<Item> options, int depth) {
        int best = SRC_PLAYER;
        for (Item option : options) {
            if (available.getOrDefault(option, 0) > 0) return SRC_STORAGE;
        }
        for (Item option : options) best = Math.min(best, choose(option, depth + 1).source());
        return best;
    }

    private int fuelScore(int depth) {
        if (countTag(ItemTags.COALS) > 0 || countTag(ItemTags.PLANKS) > 0 || countTag(ItemTags.LOGS_THAT_BURN) > 0) return SRC_STORAGE;
        return Math.min(choose(Items.COAL, depth + 1).source(), ingredientScore(tagItems(ItemTags.PLANKS), depth));
    }

    private void craft(Item item, int amount, Recipe<?> recipe, int depth) {
        int out = Math.max(1, recipe.getResultItem(access).getCount());
        int runs = (amount + out - 1) / out;
        craft.merge(item, amount, Integer::sum);
        craftRecipe.putIfAbsent(item, recipe);
        String forKey = "c:" + GovernorMarket.id(item);
        crafting.add(item);
        for (Map.Entry<Ingredient, Integer> group : groups(recipe).entrySet()) {
            supplyIngredient(options(group.getKey()), group.getValue() * runs, forKey, depth + 1);
        }
        if (recipe instanceof SmeltingRecipe) supplyFuel(runs, forKey, depth + 1);
        crafting.remove(item);
    }

    /** The crafter takes any variant (all planks for "planks"), the rest comes from the best variant. */
    private void supplyIngredient(List<Item> options, int need, String forKey, int depth) {
        for (Item option : options) {
            if (need <= 0) return;
            need -= take(option, need, forKey);
        }
        if (need <= 0 || options.isEmpty()) return;
        // not one that is crafted further up for this very item: that would be a circle
        List<Item> free = new ArrayList<>();
        for (Item option : options) if (!crafting.contains(option)) free.add(option);
        if (free.isEmpty()) {
            line(options.get(0), SRC_PLAYER, "", forKey, need);
            player.merge(options.get(0), need, Integer::sum);
            return;
        }
        supply(bestOption(free, depth), need, forKey, depth, false);
    }

    /** One coal per 8 items, else planks (1.5 items each). */
    private void supplyFuel(int runs, String forKey, int depth) {
        int coal = (runs + 7) / 8;
        for (Item option : tagItems(ItemTags.COALS)) {
            if (coal <= 0) return;
            coal -= take(option, coal, forKey);
        }
        if (coal <= 0) return;
        Choice coalChoice = choose(Items.COAL, depth);
        List<Item> planks = tagItems(ItemTags.PLANKS);
        // while coal itself is smelted, its fuel are planks: coal for coal would never end
        boolean coalCircle = crafting.contains(Items.COAL);
        if (!coalCircle && (coalChoice.source() <= SRC_PRODUCER || planks.isEmpty())) {
            supply(Items.COAL, coal, forKey, depth, false);
            return;
        }
        supplyIngredient(planks, (coal * 16 + 2) / 3, forKey, depth);
    }

    /**
     * How soon a tool can be had: its own source, for a crafted one the slowest of its materials that is not in the
     * storage (cobblestone from the mine comes later than planks).
     */
    private int readiness(Item option) {
        Choice choice = choose(option, 0);
        if (choice.source() != SRC_CRAFT || choice.recipe() == null) return choice.source();
        int worst = SRC_CRAFT;
        for (Ingredient ingredient : groups(choice.recipe()).keySet()) {
            List<Item> items = options(ingredient);
            boolean inStorage = false;
            int soonest = SRC_PLAYER;
            for (Item item : items) {
                if (available.getOrDefault(item, 0) > 0) inStorage = true;
                soonest = Math.min(soonest, choose(item, 1).source());
            }
            if (!inStorage) worst = Math.max(worst, soonest);
        }
        return worst;
    }

    private Item bestOption(List<Item> options, int depth) {
        Item best = options.get(0);
        int score = Integer.MAX_VALUE;
        for (Item option : options) {
            int s = choose(option, depth).source();
            if (s < score) {
                score = s;
                best = option;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ applying

    private String prefix() {
        return "gov:" + inv.claim.getUUID() + ":";
    }

    /** Craft orders of the Governor in the workshop: keep the needed amount in stock until the next check. */
    private void applyOrders() {
        // no craftsman counted right now (away, out of the claim, not loaded): the orders stay as they are, else
        // the order list of the workshop is empty until he is back
        if (workshop == null && !inv.areas(WorkshopArea.class).isEmpty()) return;
        String craftPrefix = prefix() + "craft:";
        Set<String> wanted = new HashSet<>();
        if (workshop != null) {
            int foreign = 0;
            for (CraftOrder order : workshop.getOrders()) {
                if (order.sourceKey == null || !order.sourceKey.startsWith(craftPrefix)) foreign++;
            }
            int limit = Math.min(MAX_ORDERS, WorkshopArea.MAX_ORDERS - foreign);
            for (Map.Entry<Item, Integer> entry : craft.entrySet()) {
                if (wanted.size() >= limit) break;
                Item item = entry.getKey();
                Recipe<?> recipe = craftRecipe.get(item);
                if (recipe == null) continue;
                CraftOrder order = CraftOrder.fromRecipe(recipe, access);
                order.mode = CraftOrder.Mode.STOCK;
                order.amount = Math.min(CraftOrder.MAX_AMOUNT, present.getOrDefault(item, 0) + entry.getValue());
                order.source = CraftOrder.Source.GOVERNOR;
                order.enabled = true;
                String key = craftPrefix + GovernorMarket.id(item) + "#";
                if (workshop.upsertOrder(key, order) != null) wanted.add(key);
            }
        }
        // orders that are not needed any more, in every workshop of the claim (also the tool orders of older versions)
        for (WorkshopArea area : inv.areas(WorkshopArea.class)) {
            for (CraftOrder order : new ArrayList<>(area.getOrders())) {
                String key = order.sourceKey;
                if (key == null || wanted.contains(key)) continue;
                if (key.startsWith(craftPrefix) || key.startsWith(prefix() + "tool:")) area.removeOrdersBySource(key);
            }
        }
    }

    private void write() {
        List<Line> sorted = new ArrayList<>(lines.values());
        sorted.sort((a, b) -> a.source != b.source ? Integer.compare(b.source, a.source) : Integer.compare(b.amount, a.amount));
        ListTag list = new ListTag();
        for (Line line : sorted) {
            if (list.size() >= MAX_LINES) break;
            CompoundTag tag = new CompoundTag();
            tag.putString("item", GovernorMarket.id(line.item));
            tag.putInt("n", line.amount);
            tag.putInt("src", line.source);
            tag.putString("d", line.detail);
            ListTag fors = new ListTag();
            for (String f : line.fors) fors.add(StringTag.valueOf(f));
            tag.put("f", fors);
            list.add(tag);
        }
        md.put("supply", list);
        md.putString("needs", GovernorProduction.encode(buy));
        // what the fields should grow for the supply (the fields weigh their crops with it)
        Map<Item, Integer> farmNeeds = new LinkedHashMap<>();
        for (Map.Entry<Item, Integer> entry : waiting.entrySet()) {
            if (producerOf(entry.getKey()) == ProductionStep.FARM) farmNeeds.put(entry.getKey(), entry.getValue());
        }
        md.putString("farmNeeds", GovernorProduction.encode(farmNeeds));

        ListTag steps = new ListTag();
        for (ProductionStep step : wantedSteps) steps.add(StringTag.valueOf(step.getKey()));
        md.put("supplySteps", steps);

        // since when the Governor waits for a producer; kept while the item is still needed, so he does not go back
        CompoundTag since = new CompoundTag();
        for (Item item : waiting.keySet()) {
            String id = GovernorMarket.id(item);
            since.putLong(id, waitSince.contains(id) ? waitSince.getLong(id) : day);
        }
        for (String id : waitSince.getAllKeys()) {
            if (since.contains(id)) continue;
            Item item = net.minecraft.core.registries.BuiltInRegistries.ITEM.get(net.minecraft.resources.ResourceLocation.tryParse(id));
            if (buy.containsKey(item) || player.containsKey(item) || craft.containsKey(item)) since.putLong(id, waitSince.getLong(id));
        }
        md.put("waitSince", since);
    }

    private void line(Item item, int source, String detail, String forKey, int amount) {
        Line line = lines.computeIfAbsent(GovernorMarket.id(item) + "|" + source + "|" + detail, k -> new Line(item, source, detail));
        line.amount += amount;
        if (line.fors.size() < 4) line.fors.add(forKey);
    }

    // ------------------------------------------------------------------ sources

    /** The work area that brings this item, null if none does. Forge tags, so modded ores and crops count too. */
    @Nullable
    static ProductionStep producerOf(Item item) {
        ItemStack stack = new ItemStack(item);
        if (stack.is(ItemTags.LOGS) || stack.is(ItemTags.SAPLINGS) || item == Items.APPLE) return ProductionStep.LUMBER;
        if (MINED.contains(item) || stack.is(Tags.Items.ORES) || stack.is(Tags.Items.RAW_MATERIALS) || stack.is(Tags.Items.COBBLESTONE)) return ProductionStep.MINE;
        // nether wart grows on soul sand, not on a field
        if (FARMED.contains(item) || (stack.is(Tags.Items.CROPS) || stack.is(Tags.Items.SEEDS)) && item != Items.NETHER_WART) return ProductionStep.FARM;
        // what any plantable item of a mod gives on a field (flax from flax seeds ...)
        if (item != Items.NETHER_WART && GovernorFields.seedOf(item) != null) return ProductionStep.FARM;
        if (stack.is(ItemTags.WOOL) || ANIMAL.contains(item) || stack.is(Tags.Items.LEATHER) || stack.is(Tags.Items.FEATHERS) || stack.is(Tags.Items.EGGS)) return ProductionStep.ANIMAL_PEN;
        if (stack.is(ItemTags.FISHES)) return ProductionStep.FISHER;
        return null;
    }

    /** The claim's crafter (or kitchen) could make it: there is a crafting or smelting recipe for it. */
    static boolean craftable(Item item, net.minecraft.server.level.ServerLevel level) {
        return !recipes(level.getRecipeManager(), level.registryAccess()).getOrDefault(item, List.of()).isEmpty();
    }

    /** Villagers sell it, so the merchant can buy it. */
    static boolean buyable(Item item) {
        VillagerPriceTable.Entry price = VillagerPriceTable.get(item);
        return price != null && price.sellMin >= 0 && VillagerPriceTable.getLot(item) != null;
    }

    private boolean hasMerchant() {
        return !inv.workers(com.talhanation.workers.entities.MerchantEntity.class).isEmpty();
    }

    private int countTag(TagKey<Item> tag) {
        int count = 0;
        for (Map.Entry<Item, Integer> entry : available.entrySet()) {
            if (entry.getValue() > 0 && new ItemStack(entry.getKey()).is(tag)) count += entry.getValue();
        }
        return count;
    }

    private static List<Item> tagItems(TagKey<Item> tag) {
        List<Item> items = new ArrayList<>();
        for (var holder : net.minecraft.core.registries.BuiltInRegistries.ITEM.getTagOrEmpty(tag)) {
            items.add(holder.value());
            if (items.size() >= MAX_OPTIONS) break;
        }
        return items;
    }

    // ------------------------------------------------------------------ recipes

    /** Ingredients of a recipe with their count per craft, empty grid slots left out. */
    private static Map<Ingredient, Integer> groups(Recipe<?> recipe) {
        Map<String, Ingredient> byKey = new LinkedHashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        for (Ingredient ingredient : recipe.getIngredients()) {
            if (ingredient.isEmpty()) continue;
            StringBuilder key = new StringBuilder();
            for (Item item : options(ingredient)) key.append(GovernorMarket.id(item)).append(',');
            String k = key.toString();
            byKey.putIfAbsent(k, ingredient);
            counts.merge(k, 1, Integer::sum);
        }
        Map<Ingredient, Integer> result = new LinkedHashMap<>();
        for (Map.Entry<String, Ingredient> entry : byKey.entrySet()) result.put(entry.getValue(), counts.get(entry.getKey()));
        return result;
    }

    private static List<Item> options(Ingredient ingredient) {
        List<Item> items = new ArrayList<>();
        for (ItemStack stack : ingredient.getItems()) {
            Item item = stack.getItem();
            if (item != Items.AIR && !items.contains(item)) items.add(item);
            if (items.size() >= MAX_OPTIONS) break;
        }
        return items;
    }

    /** Crafting and smelting recipes by result, built once per recipe reload. */
    /**
     * A recipe that uses up tools or armor (smelting them back to nuggets) is no way to make anything: it eats what
     * was made from its own result (iron pickaxe -> nuggets -> ingot -> iron pickaxe).
     */
    private static boolean recycles(Recipe<?> recipe) {
        for (Ingredient ingredient : recipe.getIngredients()) {
            for (ItemStack stack : ingredient.getItems()) {
                if (stack.isDamageableItem()) return true;
            }
        }
        return false;
    }

    private static Map<Item, List<Recipe<?>>> recipes(RecipeManager manager, RegistryAccess access) {
        int count = manager.getRecipes().size();
        if (cachedManager.get() == manager && cachedCount == count) return cachedRecipes;
        Map<Item, List<Recipe<?>>> map = new HashMap<>();
        for (CraftingRecipe recipe : manager.getAllRecipesFor(RecipeType.CRAFTING)) {
            if (recipe.isSpecial() || recycles(recipe)) continue;
            add(map, recipe, access);
        }
        for (SmeltingRecipe recipe : manager.getAllRecipesFor(RecipeType.SMELTING)) {
            if (recycles(recipe)) continue;
            add(map, recipe, access);
        }
        cachedManager = new WeakReference<>(manager);
        cachedCount = count;
        cachedRecipes = map;
        return map;
    }

    private static void add(Map<Item, List<Recipe<?>>> map, Recipe<?> recipe, RegistryAccess access) {
        ItemStack result = recipe.getResultItem(access);
        if (result.isEmpty() || recipe.getIngredients().stream().allMatch(Ingredient::isEmpty)) return;
        map.computeIfAbsent(result.getItem(), k -> new ArrayList<>()).add(recipe);
    }
}
