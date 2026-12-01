package com.talhanation.workers.compat.governor;

import com.talhanation.workers.entities.*;
import com.talhanation.workers.world.VillagerPriceTable;
import com.talhanation.workers.world.WorkersMerchantTrade;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.*;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

/**
 * Market and tools of the Governor:
 * <ul>
 *     <li>He sets the minimum stocks himself, from the workers and inhabitants of the claim.</li>
 *     <li>What lies above the minimum stock the merchant sells to villagers, important goods also to players
 *     at the villager price.</li>
 *     <li>He buys only what is needed right now: materials of a planned building, food below the minimum,
 *     tools, or the ingredients a crafter needs for them (mostly cheaper than the finished item).</li>
 *     <li>Where tools, materials and ingredients come from is planned by the {@link SupplyPlanner}.</li>
 *     <li>The specialities of the claim ({@link Specialities}): those kept in stock are never sold, the export
 *     ones are sold down to a small reserve. Goods that sell well for some days become a speciality on their own.</li>
 * </ul>
 * All trades and orders carry the key {@code gov:<claim>:...}; players can switch them off but not edit them.
 */
public final class GovernorMarket {

    /** Items the merchant also sells to players at the villager price. */
    private static final Predicate<Item> IMPORTANT = item -> isFood(item)
            || new ItemStack(item).is(ItemTags.LOGS) || new ItemStack(item).is(ItemTags.PLANKS)
            || item == Items.COBBLESTONE || item == Items.IRON_INGOT || item == Items.COAL;

    /** What stays of a speciality for export at least. */
    private static final int EXPORT_RESERVE = 8;

    private GovernorMarket() {
    }

    /** Chance from which a bad effect makes food no food (rotten flesh, spider eye, poisonous potato, pufferfish; raw chicken stays). */
    private static final float HARMFUL_CHANCE = 0.5F;

    // ------------------------------------------------------------------ minimum stocks

    /** Food the people can eat: edible and no bad effect that comes most of the time. */
    @SuppressWarnings("deprecation")
    public static boolean isFood(Item item) {
        if (!item.isEdible()) return false;
        FoodProperties food = item.getFoodProperties();
        if (food == null) return true;
        for (com.mojang.datafixers.util.Pair<net.minecraft.world.effect.MobEffectInstance, Float> effect : food.getEffects()) {
            if (effect.getFirst().getEffect().getCategory() == MobEffectCategory.HARMFUL && effect.getSecond() >= HARMFUL_CHANCE) return false;
        }
        return true;
    }

    /** Minimum stock of an item, 0 for items the claim does not need to keep. */
    public static int minimumStock(Item item, int workers, int inhabitants) {
        if (isFood(item)) return 8 + 2 * workers + inhabitants / 2;
        ItemStack stack = new ItemStack(item);
        if (stack.is(ItemTags.LOGS)) return 32;
        if (stack.is(ItemTags.PLANKS)) return 64;
        if (item == Items.COBBLESTONE) return 64;
        if (item == Items.COAL || item == Items.CHARCOAL) return 16;
        if (item == Items.IRON_INGOT) return 8;
        if (item == Items.STICK) return 16;
        if (item == Items.WHEAT_SEEDS) return 16;
        return 0;
    }

    public static int foodStock(ClaimInventory inv) {
        int food = 0;
        for (Map.Entry<Item, Integer> entry : inv.stock.entrySet()) if (isFood(entry.getKey())) food += entry.getValue();
        return food;
    }

    public static int foodMinimum(ClaimInventory inv, int inhabitants) {
        return 8 + 2 * inv.workers.size() + inhabitants / 2;
    }

    // ------------------------------------------------------------------ tools

    /** The tool a worker needs to work, null if he needs none. */
    @Nullable
    public static Class<? extends Item> toolOf(AbstractWorkerEntity worker) {
        if (worker instanceof FarmerEntity) return HoeItem.class;
        if (worker instanceof LumberjackEntity) return AxeItem.class;
        if (worker instanceof MinerEntity) return PickaxeItem.class;
        if (worker instanceof FishermanEntity) return FishingRodItem.class;
        return null;
    }

    static boolean hasTool(AbstractWorkerEntity worker, Class<? extends Item> tool) {
        if (tool.isInstance(worker.getMainHandItem().getItem())) return true;
        return worker.countMatchingItems(stack -> tool.isInstance(stack.getItem())) > 0;
    }

    // ------------------------------------------------------------------ trades

    /**
     * Sets the Governor trades of the merchant of the claim: sell the surplus, buy the needs. Trades that are
     * not needed any more are removed. Also counts the speciality days.
     * @param needs what the merchant buys (see {@link SupplyPlanner})
     * @param reserved what is taken from the storages for a demand, it is not sold
     * @return false if the claim has no merchant
     */
    public static boolean updateTrades(ClaimInventory inv, CompoundTag md, Map<Item, Integer> needs, Map<Item, Integer> reserved, int inhabitants,
                                       boolean daily) {
        MerchantEntity merchant = inv.workers(MerchantEntity.class).stream().findFirst().orElse(null);
        // the specialities count days, so only at the daily meeting
        if (daily) Specialities.updateAuto(inv, md, merchant);
        if (merchant == null) return false;

        String prefix = "gov:" + inv.claim.getUUID() + ":";
        Set<String> wanted = new HashSet<>();
        int workers = inv.workers.size();
        Set<Item> stockSpecials = Specialities.items(md, false);
        Set<Item> exportSpecials = Specialities.items(md, true);

        // sell what lies well above the minimum stock, the minimum stays in the storage
        for (Map.Entry<Item, Integer> entry : inv.stock.entrySet()) {
            Item item = entry.getKey();
            // a speciality kept in stock (for the player, his army, other claims) is never sold
            if (stockSpecials.contains(item)) continue;
            // the minimum stays, and what a worker, a build or the crafter needs
            int min = minimumStock(item, workers, inhabitants) + reserved.getOrDefault(item, 0);
            // a speciality for export: sold down to a small reserve
            boolean export = exportSpecials.contains(item);
            if (entry.getValue() <= (export ? Math.max(EXPORT_RESERVE, min) : Math.max(16, min * 2))) continue;
            if (needs.containsKey(item)) continue;
            VillagerPriceTable.Entry price = VillagerPriceTable.get(item);
            if (price == null) continue;
            VillagerPriceTable.Lot lot = VillagerPriceTable.getLot(item);

            if (price.buyMin >= 0 && lot != null) {
                WorkersMerchantTrade trade = villagerTrade(item, lot, WorkersMerchantTrade.VillagerTradeMode.SELL, min);
                String key = prefix + "sell:" + id(item) + "#";
                if (merchant.upsertTrade(key, trade) != null) wanted.add(key);
            }
            // important goods also for players, at the villager price
            if (IMPORTANT.test(item) && lot != null) {
                WorkersMerchantTrade trade = new WorkersMerchantTrade(VillagerPriceTable.getCurrencyStack().copyWithCount(lot.price()),
                        new ItemStack(item, lot.items()), -1, false);
                trade.useStorage = true;
                trade.storageAmount = min;
                String key = prefix + "player:" + id(item) + "#";
                if (merchant.upsertTrade(key, trade) != null) wanted.add(key);
            }
        }

        // buy only what is needed now
        for (Map.Entry<Item, Integer> entry : needs.entrySet()) {
            Item item = entry.getKey();
            if (entry.getValue() <= 0) continue;
            VillagerPriceTable.Entry price = VillagerPriceTable.get(item);
            VillagerPriceTable.Lot lot = VillagerPriceTable.getLot(item);
            if (price == null || price.sellMin < 0 || lot == null) continue;
            int target = inv.count(item) + entry.getValue();
            WorkersMerchantTrade trade = villagerTrade(item, lot, WorkersMerchantTrade.VillagerTradeMode.BUY, target);
            String key = prefix + "buy:" + id(item) + "#";
            if (merchant.upsertTrade(key, trade) != null) wanted.add(key);
        }

        for (WorkersMerchantTrade trade : new ArrayList<>(merchant.getTrades())) {
            if (trade.sourceKey != null && trade.sourceKey.startsWith(prefix) && !wanted.contains(trade.sourceKey)) {
                merchant.removeTradesBySource(trade.sourceKey);
            }
        }
        return true;
    }

    /** At most this much currency goes from the treasury into the market at once. */
    private static final int MAX_FUNDING = 256;

    /**
     * The merchant pays villagers from the market. For what he has to buy, the Governor puts the money from the
     * treasury into the market: the price of all lots plus the currency reserve of the market, minus what lies
     * there already. Counts as spending of the day (within the budget). Only if treasury and villagers use the
     * same currency.
     * @return currency put into the market
     */
    public static int fundMerchant(com.talhanation.recruits.api.governor.GovernorContext ctx, ClaimInventory inv, Map<Item, Integer> buy) {
        if (buy.isEmpty() || inv.workers(MerchantEntity.class).isEmpty()) return 0;
        com.talhanation.workers.entities.workarea.MarketArea market =
                inv.areas(com.talhanation.workers.entities.workarea.MarketArea.class).stream().findFirst().orElse(null);
        if (market == null) return 0;
        Item currency = VillagerPriceTable.getCurrency();
        if (currency != ctx.getCurrency()) return 0;

        int cost = 0;
        for (Map.Entry<Item, Integer> entry : buy.entrySet()) {
            VillagerPriceTable.Lot lot = VillagerPriceTable.getLot(entry.getKey());
            if (lot == null || lot.items() <= 0) continue;
            int lots = (entry.getValue() + lot.items() - 1) / lot.items();
            cost += lots * lot.price();
        }
        int have = market.countItemInContainers(new ItemStack(currency), false);
        int give = Math.min(MAX_FUNDING, market.getCurrencyReserve() + cost - have);
        if (give <= 0) return 0;

        int taken = ctx.withdraw(give);
        if (taken <= 0) return 0;
        int left = market.depositItemToContainers(new ItemStack(currency), taken);
        if (left > 0) ctx.deposit(left);
        return taken - left;
    }

    private static WorkersMerchantTrade villagerTrade(Item item, VillagerPriceTable.Lot lot, WorkersMerchantTrade.VillagerTradeMode mode, int storageAmount) {
        WorkersMerchantTrade trade = new WorkersMerchantTrade(VillagerPriceTable.getCurrencyStack().copyWithCount(lot.price()),
                new ItemStack(item, lot.items()), -1, false);
        trade.isVillagerTrade = true;
        trade.villagerMode = mode;
        trade.useStorage = true;
        trade.storageAmount = storageAmount;
        return trade;
    }

    public static String id(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).toString();
    }
}
