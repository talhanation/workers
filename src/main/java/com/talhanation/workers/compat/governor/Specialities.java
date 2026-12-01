package com.talhanation.workers.compat.governor;

import com.talhanation.workers.entities.MerchantEntity;
import com.talhanation.workers.world.WorkersMerchantTrade;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import javax.annotation.Nullable;
import java.util.*;

/**
 * The specialities of a claim: up to {@link #SLOTS} items the claim makes more of than it needs.
 * <p>
 * A slot is set by the player (Governor screen, supply tab) or filled by the Governor himself with goods that sell
 * well. The player's slots are never changed by the Governor. Each slot is either
 * <ul>
 *     <li><b>stock</b> (Vorrat): made and kept in the storages, never sold; for the player, his army or other
 *     claims (armour, food to deliver, fish ...), or</li>
 *     <li><b>export</b>: made and sold by the merchant, only a small reserve stays.</li>
 * </ul>
 * The player's slots are made to a stock amount ({@link #target}): the {@link SupplyPlanner} plans them like any
 * other demand, so the crafter makes them, a missing producer is built, and missing ingredients are bought.
 * The Governor's own slots are export: they come from the sales, the production building gets more weight.
 * <p>
 * The Governor's choice changes slowly: an item becomes a speciality after {@link #AUTO_DAYS} days with buyers, it
 * is kept at least {@link #AUTO_MIN_DAYS} days and lost only after {@link #AUTO_QUIET_DAYS} days without buyers.
 * <p>
 * Saved in the module data as "specials" (a list of {item, own, export, since}) and "specialsAuto" (the Governor may
 * fill the free slots). The old "special" (one item) becomes the first slot.
 */
public final class Specialities {

    public static final int SLOTS = 3;
    /** Weight of the building that makes the speciality, per slot: the first one counts most. */
    private static final int[] WEIGHTS = {20, 14, 8};

    /** Days with buyers until the Governor makes an item a speciality. */
    public static final int AUTO_DAYS = 5;
    /** Days without buyers until the Governor drops it again. */
    public static final int AUTO_QUIET_DAYS = 7;
    /** Days the Governor keeps a speciality at least. */
    public static final int AUTO_MIN_DAYS = 10;

    /** One slot. {@code item} empty: free. */
    public record Special(String item, boolean own, boolean export, long since) {
        public boolean isEmpty() {
            return item.isEmpty();
        }

        CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            tag.putString("item", item);
            tag.putBoolean("own", own);
            tag.putBoolean("export", export);
            tag.putLong("since", since);
            return tag;
        }

        static Special load(CompoundTag tag) {
            return new Special(tag.getString("item"), tag.getBoolean("own"), tag.getBoolean("export"), tag.getLong("since"));
        }
    }

    private static final Special EMPTY = new Special("", false, true, 0);

    private Specialities() {
    }

    // ------------------------------------------------------------------ reading

    /** The slots, always {@link #SLOTS} of them (free ones empty). */
    public static List<Special> get(CompoundTag md) {
        migrate(md);
        ListTag list = md.getList("specials", Tag.TAG_COMPOUND);
        List<Special> slots = new ArrayList<>(SLOTS);
        for (int i = 0; i < SLOTS; i++) slots.add(i < list.size() ? Special.load(list.getCompound(i)) : EMPTY);
        return slots;
    }

    private static void put(CompoundTag md, List<Special> slots) {
        ListTag list = new ListTag();
        for (Special special : slots) list.add(special.save());
        md.put("specials", list);
    }

    /** The old single speciality of the Governor ("special") becomes his first slot. */
    private static void migrate(CompoundTag md) {
        if (md.contains("specials") || !md.contains("special")) return;
        String old = md.getString("special");
        md.remove("special");
        List<Special> slots = new ArrayList<>(Collections.nCopies(SLOTS, EMPTY));
        if (!old.isEmpty()) slots.set(0, new Special(old, false, true, md.getLong("specialDay")));
        put(md, slots);
    }

    /** May the Governor fill the free slots? By default yes, until the player sets a slot himself. */
    public static boolean autoFill(CompoundTag md) {
        if (md.contains("specialsAuto")) return md.getBoolean("specialsAuto");
        for (Special special : get(md)) if (special.own()) return false;
        return true;
    }

    /** The slot of the item, null if it is no speciality. */
    @Nullable
    public static Special of(CompoundTag md, String id) {
        for (Special special : get(md)) if (!special.isEmpty() && special.item().equals(id)) return special;
        return null;
    }

    public static boolean isSpeciality(CompoundTag md, Item item) {
        return of(md, GovernorMarket.id(item)) != null;
    }

    /** Kept in the storage, never sold. */
    public static boolean isStock(CompoundTag md, Item item) {
        Special special = of(md, GovernorMarket.id(item));
        return special != null && !special.export();
    }

    /** Sold by the merchant, only a small reserve stays. */
    public static boolean isExport(CompoundTag md, Item item) {
        Special special = of(md, GovernorMarket.id(item));
        return special != null && special.export();
    }

    /** The items of the slots kept in stock ({@code export} false) or for export ({@code export} true). */
    public static Set<Item> items(CompoundTag md, boolean export) {
        Set<Item> items = new HashSet<>();
        for (Special special : get(md)) {
            Item item = item(special);
            if (item != null && special.export() == export) items.add(item);
        }
        return items;
    }

    @Nullable
    public static Item item(Special special) {
        ResourceLocation id = ResourceLocation.tryParse(special.item());
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return null;
        Item item = BuiltInRegistries.ITEM.get(id);
        return item == Items.AIR ? null : item;
    }

    /**
     * How many of a speciality of the player the claim keeps in the storages: a stack of what stacks, a few of the
     * rest (armour, tools).
     */
    public static int target(Item item) {
        int stack = new ItemStack(item).getMaxStackSize();
        return stack <= 1 ? 4 : stack;
    }

    // ------------------------------------------------------------------ buildings

    /**
     * The buildings that make the specialities, with their weight (the first slot counts most; one building for
     * several slots: the highest).
     */
    public static Map<ProductionStep, Integer> steps(CompoundTag md, ServerLevel level) {
        Map<ProductionStep, Integer> steps = new EnumMap<>(ProductionStep.class);
        List<Special> slots = get(md);
        for (int i = 0; i < slots.size(); i++) {
            Item item = item(slots.get(i));
            if (item == null) continue;
            ProductionStep step = stepOf(item, level);
            if (step != null) steps.merge(step, WEIGHTS[Math.min(i, WEIGHTS.length - 1)], Math::max);
        }
        return steps;
    }

    /** The building that makes the item: its work area, else the workshop for a crafted item, null if none. */
    @Nullable
    public static ProductionStep stepOf(Item item, @Nullable ServerLevel level) {
        if (item == Items.BREAD) return ProductionStep.FARM;
        if (new ItemStack(item).is(ItemTags.PLANKS)) return ProductionStep.LUMBER;
        if (item == Items.IRON_INGOT || item == Items.COPPER_INGOT || item == Items.GOLD_INGOT) return ProductionStep.MINE;
        // the rest like the supply: the work area that brings it (modded ores and crops by their forge tags)
        ProductionStep step = SupplyPlanner.producerOf(item);
        if (step != null) return step;
        // cooked food from the kitchen, the rest from the crafter
        if (level != null && SupplyPlanner.craftable(item, level)) return GovernorMarket.isFood(item) ? ProductionStep.KITCHEN : ProductionStep.WORKSHOP;
        return null;
    }

    // ------------------------------------------------------------------ the player

    /** The player sets a slot (index 0 to 2) to an item; it is stock first. Empty id: the slot is free again. */
    public static boolean set(CompoundTag md, int index, String id) {
        if (index < 0 || index >= SLOTS) return false;
        List<Special> slots = get(md);
        if (id.isEmpty()) {
            slots.set(index, EMPTY);
        } else {
            ResourceLocation location = ResourceLocation.tryParse(id);
            if (location == null || !BuiltInRegistries.ITEM.containsKey(location) || BuiltInRegistries.ITEM.get(location) == Items.AIR) return false;
            // the same item in another slot goes there
            for (int i = 0; i < SLOTS; i++) if (i != index && slots.get(i).item().equals(id)) slots.set(i, EMPTY);
            Special old = slots.get(index);
            boolean export = old.own() && old.item().equals(id) && old.export();
            slots.set(index, new Special(id, true, export, md.getLong("specialDay")));
            // the first own slot: the Governor no longer fills the others, unless the player wants it
            if (!md.contains("specialsAuto")) md.putBoolean("specialsAuto", false);
        }
        put(md, slots);
        if (!autoFill(md)) clearAuto(md);
        return true;
    }

    /** Stock / export of a slot. A slot of the Governor becomes the player's with it. */
    public static boolean toggleExport(CompoundTag md, int index) {
        if (index < 0 || index >= SLOTS) return false;
        List<Special> slots = get(md);
        Special old = slots.get(index);
        if (old.isEmpty()) return false;
        slots.set(index, new Special(old.item(), true, !old.export(), old.own() ? old.since() : md.getLong("specialDay")));
        if (!md.contains("specialsAuto")) md.putBoolean("specialsAuto", false);
        put(md, slots);
        return true;
    }

    /** The Governor may fill the free slots, or not (his slots are freed). */
    public static void toggleAuto(CompoundTag md) {
        md.putBoolean("specialsAuto", !autoFill(md));
        if (!autoFill(md)) clearAuto(md);
    }

    private static void clearAuto(CompoundTag md) {
        List<Special> slots = get(md);
        for (int i = 0; i < SLOTS; i++) if (!slots.get(i).own()) slots.set(i, EMPTY);
        put(md, slots);
    }

    // ------------------------------------------------------------------ the Governor

    /**
     * Once a day: counts the days with buyers of every good the merchant sells for the claim, and fills or frees
     * the Governor's slots, slowly. The player's slots stay as they are.
     */
    static void updateAuto(ClaimInventory inv, CompoundTag md, @Nullable MerchantEntity merchant) {
        long day = md.getLong("specialDay") + 1;
        md.putLong("specialDay", day);

        CompoundTag days = md.getCompound("surplusDays");
        CompoundTag quiet = md.getCompound("quietDays");
        CompoundTag sold = md.getCompound("soldCount");
        CompoundTag nextDays = new CompoundTag();
        CompoundTag nextQuiet = new CompoundTag();
        CompoundTag nextSold = new CompoundTag();
        String prefix = "gov:" + inv.claim.getUUID() + ":sell:";
        if (merchant != null) {
            for (WorkersMerchantTrade trade : merchant.getTrades()) {
                if (trade.sourceKey == null || !trade.sourceKey.startsWith(prefix)) continue;
                String item = trade.sourceKey.substring(prefix.length(), trade.sourceKey.length() - 1);
                // buyers: the trade sold more since yesterday
                boolean buyers = trade.currentTrades > sold.getInt(item);
                nextSold.putInt(item, trade.currentTrades);
                if (buyers) {
                    nextDays.putInt(item, days.getInt(item) + 1);
                } else if (days.getInt(item) > 0) {
                    // a day without buyers does not undo the days before: only a long quiet time does
                    int q = quiet.getInt(item) + 1;
                    if (q < AUTO_QUIET_DAYS) {
                        nextDays.putInt(item, days.getInt(item));
                        nextQuiet.putInt(item, q);
                    }
                }
            }
        }
        // the Governor's specialities no longer offered (sold out, not made): quiet days as well
        List<Special> slots = get(md);
        for (Special special : slots) {
            if (special.isEmpty() || special.own() || nextSold.contains(special.item())) continue;
            int q = quiet.getInt(special.item()) + 1;
            if (q < AUTO_QUIET_DAYS) {
                nextDays.putInt(special.item(), days.getInt(special.item()));
                nextQuiet.putInt(special.item(), q);
            }
        }
        md.put("surplusDays", nextDays);
        md.put("quietDays", nextQuiet);
        md.put("soldCount", nextSold);

        boolean fill = autoFill(md);
        // his slots: dropped after a long quiet time, and not before they were kept a while
        for (int i = 0; i < SLOTS; i++) {
            Special special = slots.get(i);
            if (special.isEmpty() || special.own()) continue;
            boolean gone = !nextDays.contains(special.item());
            if (!fill || (gone && day - special.since() >= AUTO_MIN_DAYS)) slots.set(i, EMPTY);
        }
        if (fill) {
            // the free slots: the goods with the most days with buyers
            List<String> candidates = new ArrayList<>();
            for (String item : nextDays.getAllKeys()) {
                if (nextDays.getInt(item) < AUTO_DAYS || nextQuiet.contains(item)) continue;
                boolean taken = false;
                for (Special special : slots) taken |= special.item().equals(item);
                if (!taken) candidates.add(item);
            }
            candidates.sort(Comparator.comparingInt((String item) -> nextDays.getInt(item)).reversed().thenComparing(item -> item));
            Iterator<String> next = candidates.iterator();
            for (int i = 0; i < SLOTS && next.hasNext(); i++) {
                if (slots.get(i).isEmpty()) slots.set(i, new Special(next.next(), false, true, day));
            }
        }
        put(md, slots);
    }

    // ------------------------------------------------------------------ screen

    /** For the Governor screen: the slots, whether the Governor fills the free ones, and the building of each. */
    static void write(CompoundTag tag, CompoundTag md, ServerLevel level) {
        ListTag list = new ListTag();
        for (Special special : get(md)) {
            CompoundTag entry = special.save();
            entry.remove("since");
            Item item = item(special);
            if (item != null) {
                ProductionStep step = stepOf(item, level);
                entry.putString("step", step == null ? "" : step.getKey());
            }
            list.add(entry);
        }
        tag.put("specials", list);
        tag.putBoolean("specialsAuto", autoFill(md));
    }
}
