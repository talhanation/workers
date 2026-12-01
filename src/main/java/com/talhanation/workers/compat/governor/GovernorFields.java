package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.api.governor.GovernorContext;
import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.compat.FarmersDelight;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.CropArea;
import com.talhanation.workers.entities.workarea.LumberArea;
import com.talhanation.workers.init.ModEntityTypes;
import com.talhanation.workers.world.VillagerPriceTable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.PlantType;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fields and forest areas need no building: the Governor marks them directly on fitting ground of the claim.
 * What a field grows comes from the storages: the plantable items there (vanilla and modded crops), weighed by
 * what the claim needs, what sells, the speciality and the food.
 */
public final class GovernorFields {

    public static final int FIELD_WIDTH = 9;
    public static final int FIELD_HEIGHT = 2;
    public static final int FIELD_DEPTH = 9;
    public static final int LUMBER_WIDTH = 16;
    public static final int LUMBER_HEIGHT = 12;
    public static final int LUMBER_DEPTH = 16;
    /** Grid step of the forest search; trunks a forest area needs at least; its height at most. */
    private static final int FOREST_STEP = 4;
    static final int MIN_TRUNKS = 3;
    private static final int MAX_LUMBER_HEIGHT = 32;
    /**
     * The forest searches one after the other until one finds a place: {size, built columns allowed, trunks needed}.
     * First a whole untouched forest, then one with a path, a fence or a torch in it, then smaller ones for a claim
     * where plots and roads leave no 16x16 place.
     */
    private static final int[][] FOREST_TIERS = {{16, 0, MIN_TRUNKS}, {16, 24, 3}, {12, 14, 2}, {8, 6, 2}};
    /** Without a forest but with saplings in the storages: free ground the lumberjack plants. */
    private static final int[][] PLANTING_TIERS = {{16, 24, 0}, {12, 14, 0}, {8, 6, 0}};

    /** Water columns a forest area may have (a brook through it). */
    static final int MAX_WET_COLUMNS = 64;
    /** Blocks a column is followed down from its top to the ground (below branches and crowns). */
    private static final int MAX_DESCENT = 40;

    /** Fields of a claim at most, so the farm does not eat the whole claim. */
    public static final int MAX_FIELDS = 8;

    /** Seed -> what the field gives, for the vanilla crops whose seed is not the product. */
    private static final Map<Item, Item> PRODUCTS = new HashMap<>();

    static {
        PRODUCTS.put(Items.WHEAT_SEEDS, Items.WHEAT);
        PRODUCTS.put(Items.BEETROOT_SEEDS, Items.BEETROOT);
        PRODUCTS.put(Items.PUMPKIN_SEEDS, Items.PUMPKIN);
        PRODUCTS.put(Items.MELON_SEEDS, Items.MELON_SLICE);
        PRODUCTS.put(Items.TORCHFLOWER_SEEDS, Items.TORCHFLOWER);
    }

    private GovernorFields() {
    }

    // ------------------------------------------------------------------ how many

    /** Fields the claim should have: more inhabitants and workers eat more, the speciality and short food add some. */
    static int fieldTarget(ClaimInventory inv, int inhabitants, boolean special, boolean foodLow) {
        int target = 1 + (inhabitants + inv.workers.size()) / 6;
        if (special) target += 2;
        int fields = inv.areas(CropArea.class).size();
        if (foodLow) target = Math.max(target, fields + 1);
        return Math.min(MAX_FIELDS, target);
    }

    // ------------------------------------------------------------------ placing

    /**
     * Marks a new field or forest area. Null when placed, else the reason ("no_site").
     */
    @Nullable
    static String place(GovernorContext ctx, CompoundTag md, ClaimInventory inv, ProductionStep step, BlockPos anchor) {
        ServerLevel level = ctx.getLevel();
        boolean field = step == ProductionStep.FARM;
        int lumberHeight = LUMBER_HEIGHT;
        int lumberSize = LUMBER_WIDTH;
        // not on the roads and plots of the village
        VillageLayout.Occupancy layout = new VillageLayout.Occupancy(md, inv);
        SiteFinder.Site site = null;
        int plannedId = -1;

        // a place the player planned for it comes first
        List<CompoundTag> planned = VillageLayout.playerAreas(md, step.getKey());
        for (CompoundTag plot : planned) {
            int[] r = VillageLayout.rect(plot);
            int[] own = VillageLayout.grow(r, VillageLayout.PLOT_SPACING);
            layout.boxes.removeIf(b -> java.util.Arrays.equals(b, own));
            if (field) site = SiteFinder.at(inv, r[0], r[1], Direction.EAST, FIELD_WIDTH, FIELD_DEPTH, FIELD_HEIGHT, SiteFinder.Requirement.TILLABLE, 1, layout);
            else {
                Forest forest = forestAt(inv, r[0], r[1], r[2] - r[0] + 1, layout);
                if (forest != null) {
                    site = new SiteFinder.Site(forest.origin(), Direction.EAST);
                    lumberHeight = forest.height();
                    lumberSize = forest.size();
                }
            }
            layout.boxes.add(own);
            if (site != null) {
                plannedId = plot.getInt("id");
                break;
            }
        }
        // the player's places do not fit (any more): he decides, the Governor does not look elsewhere
        if (site == null && !planned.isEmpty()) return "area_blocked";
        if (site == null && SiteFinder.isPaused(level, md, step.getKey())) return "no_site";

        if (site != null) {
            // planned by the player
        } else if (field) {
            // edge to edge beside a field there is, in one line with it; else a flat place, slightly uneven only if there is none
            site = besideField(inv, anchor, layout);
            if (site == null) site = SiteFinder.find(inv, anchor, FIELD_WIDTH, FIELD_DEPTH, FIELD_HEIGHT, SiteFinder.Requirement.TILLABLE, 0, layout);
            if (site == null) site = SiteFinder.find(inv, anchor, FIELD_WIDTH, FIELD_DEPTH, FIELD_HEIGHT, SiteFinder.Requirement.TILLABLE, 1, layout);
        } else {
            // a forest is not built on: the place with the most trees, hills and branches do not matter
            Forest forest = findForest(inv, anchor, layout);
            site = forest == null ? null : new SiteFinder.Site(forest.origin(), Direction.EAST);
            lumberHeight = forest == null ? LUMBER_HEIGHT : forest.height();
            lumberSize = forest == null ? LUMBER_WIDTH : forest.size();
        }
        if (plannedId < 0) SiteFinder.searched(level, md, step.getKey(), site != null);
        if (site == null) return "no_site";
        // the Governor marks out the place himself
        if (!GovernorWalk.ready(ctx, site.origin())) return GovernorWalk.WALKING;

        AbstractWorkAreaEntity area;
        if (field) {
            CropArea crop = new CropArea(ModEntityTypes.CROPAREA.get(), level);
            crop.setWidthSize(FIELD_WIDTH);
            crop.setHeightSize(FIELD_HEIGHT);
            crop.setDepthSize(FIELD_DEPTH);
            Item seed = chooseSeed(inv, md, false, Map.of());
            crop.setSeedStack(new ItemStack(seed));
            crop.updateType();
            area = crop;
        } else {
            LumberArea lumber = new LumberArea(ModEntityTypes.LUMBERAREA.get(), level);
            lumber.setWidthSize(lumberSize);
            lumber.setHeightSize(lumberHeight);
            lumber.setDepthSize(lumberSize);
            Item sapling = mostIn(inv, ItemTags.SAPLINGS);
            if (sapling != null) lumber.setSaplingStack(new ItemStack(sapling));
            area = lumber;
        }
        area.setFacing(site.facing());
        area.moveTo(site.origin().above(), 0, 0);
        area.createArea();
        area.setTeamStringID(ctx.getFactionId());
        area.setDone(false);
        area.setPlayerName(ctx.getOwnerName());
        area.setPlayerUUID(inv.owner);
        area.setCustomName(Component.literal(""));
        level.addFreshEntity(area);
        // seen by the rest of this planning, e.g. the next search for a place
        inv.areas.add(area);
        if (plannedId >= 0) VillageLayout.areaPlaced(md, plannedId);

        GovernorProduction.addEvent(md, Component.translatable(field ? "chat.workers.governor.field_placed" : "chat.workers.governor.lumber_placed",
                site.origin().getX(), site.origin().getY(), site.origin().getZ()));
        return null;
    }

    /**
     * A field edge to edge beside a field of the claim, in its row or column, so the fields lie side by side like
     * one block (all facing east: +x depth, +z width). The nearest to the anchor first, flat ground before uneven.
     */
    @Nullable
    private static SiteFinder.Site besideField(ClaimInventory inv, BlockPos anchor, VillageLayout.Occupancy layout) {
        List<int[]> places = new ArrayList<>();
        for (CropArea crop : inv.areas(CropArea.class)) {
            AABB box = crop.getArea();
            int minX = (int) Math.floor(box.minX), minZ = (int) Math.floor(box.minZ);
            int maxX = (int) Math.ceil(box.maxX) - 1, maxZ = (int) Math.ceil(box.maxZ) - 1;
            places.add(new int[]{maxX + 1, minZ});
            places.add(new int[]{minX - FIELD_DEPTH, minZ});
            places.add(new int[]{minX, maxZ + 1});
            places.add(new int[]{minX, minZ - FIELD_WIDTH});
        }
        if (places.isEmpty()) return null;
        places.sort(Comparator.comparingDouble(p -> anchor.distSqr(new BlockPos(p[0], anchor.getY(), p[1]))));
        for (int uneven = 0; uneven <= 1; uneven++) {
            for (int[] place : places) {
                SiteFinder.Site site = SiteFinder.at(inv, place[0], place[1], Direction.EAST, FIELD_WIDTH, FIELD_DEPTH, FIELD_HEIGHT,
                        SiteFinder.Requirement.TILLABLE, uneven, layout);
                if (site != null) return site;
            }
        }
        return null;
    }

    /** A forest area: its lowest ground corner (facing east: +x depth, +z width), its size and the height over its trees. */
    private record Forest(BlockPos origin, int size, int height) {
    }

    /**
     * The place for a forest area, it needs no even ground (see {@link #FOREST_TIERS}). Without any forest the
     * lumberjack can plant one: free ground, if there are saplings in the storages.
     */
    @Nullable
    private static Forest findForest(ClaimInventory inv, BlockPos anchor, VillageLayout.Occupancy layout) {
        Map<Long, int[]> columns = new HashMap<>();
        for (int[] tier : FOREST_TIERS) {
            Forest forest = findForest(inv, anchor, layout, columns, tier[0], tier[1], tier[2]);
            if (forest != null) return forest;
        }
        if (mostIn(inv, ItemTags.SAPLINGS) == null) return null;
        for (int[] tier : PLANTING_TIERS) {
            Forest forest = findForest(inv, anchor, layout, columns, tier[0], tier[1], tier[2]);
            if (forest != null) return forest;
        }
        return null;
    }

    /**
     * Of all places of this size of the claim on a grid of 4, the one with the most trunks, the nearest to the
     * anchor when equal. Every column is followed down below branches and crowns to its ground, the area reaches
     * from the lowest ground over the highest tree, so hills and slopes do not matter. A few built columns (a path,
     * a fence) are allowed, not the roads and plots of the village or other work areas.
     */
    @Nullable
    private static Forest findForest(ClaimInventory inv, BlockPos anchor, VillageLayout.Occupancy layout, Map<Long, int[]> columns,
                                     int size, int maxBuilt, int minTrunks) {
        ServerLevel level = inv.level;
        Forest best = null;
        int bestTrunks = 0;
        double bestDistance = Double.MAX_VALUE;

        for (ChunkPos chunk : inv.claim.getClaimedChunks()) {
            if (!level.hasChunk(chunk.x, chunk.z)) continue;
            for (int dx = 0; dx < 16; dx += FOREST_STEP) {
                for (int dz = 0; dz < 16; dz += FOREST_STEP) {
                    int x0 = chunk.getMinBlockX() + dx;
                    int z0 = chunk.getMinBlockZ() + dz;
                    int x1 = x0 + size - 1;
                    int z1 = z0 + size - 1;

                    int trunks = 0;
                    int wet = 0;
                    int built = 0;
                    int minGround = Integer.MAX_VALUE;
                    int maxTop = Integer.MIN_VALUE;
                    boolean ok = true;
                    for (int x = x0; x <= x1 && ok; x++) {
                        for (int z = z0; z <= z1; z++) {
                            if (!inv.containsChunk(x >> 4, z >> 4) || !level.hasChunk(x >> 4, z >> 4)) {
                                ok = false;
                                break;
                            }
                            int[] column = columns.computeIfAbsent(ChunkPos.asLong(x, z), key -> column(level, (int) ChunkPos.getX(key), (int) ChunkPos.getZ(key)));
                            if (column[2] == COLUMN_BUILT && ++built > maxBuilt) {
                                ok = false;
                                break;
                            }
                            if (column[2] == COLUMN_WET && ++wet > MAX_WET_COLUMNS) {
                                ok = false;
                                break;
                            }
                            if (column[2] == COLUMN_TRUNK) trunks++;
                            minGround = Math.min(minGround, column[0]);
                            maxTop = Math.max(maxTop, column[1]);
                        }
                    }
                    if (!ok || trunks < minTrunks || trunks < bestTrunks) continue;
                    // the strip along the claim border stays free for the wall
                    int border = VillageLayout.BORDER;
                    if (!VillageLayout.insideClaim(inv, x0 - border, z0 - border, x1 + border, z1 + border)) continue;

                    double distance = anchor.distSqr(new BlockPos(x0 + size / 2, anchor.getY(), z0 + size / 2));
                    if (trunks == bestTrunks && distance >= bestDistance) continue;

                    int height = Math.max(LUMBER_HEIGHT, Math.min(MAX_LUMBER_HEIGHT, maxTop - minGround + 2));
                    AABB box = new AABB(x0, minGround, z0, x1 + 1, minGround + height + 1, z1 + 1).inflate(SiteFinder.SPACING);
                    if (overlapsArea(inv, box)) continue;
                    int bx0 = (int) Math.floor(box.minX), bz0 = (int) Math.floor(box.minZ);
                    int bx1 = (int) Math.ceil(box.maxX) - 1, bz1 = (int) Math.ceil(box.maxZ) - 1;
                    if (layout.blocked(bx0, bz0, bx1, bz1) || layout.coversRoad(bx0, bz0, bx1, bz1)) continue;

                    best = new Forest(new BlockPos(x0, minGround, z0), size, height);
                    bestTrunks = trunks;
                    bestDistance = distance;
                }
            }
        }
        return best;
    }

    /**
     * Whether a field or a forest area of the step can lie with its north west corner here (the test of a place the
     * player plans). The roads and plots are checked by the caller.
     */
    static boolean fitsArea(ClaimInventory inv, String stepKey, int x0, int z0, @Nullable VillageLayout.Occupancy layout) {
        if (stepKey.equals(ProductionStep.FARM.getKey())) {
            return SiteFinder.at(inv, x0, z0, Direction.EAST, FIELD_WIDTH, FIELD_DEPTH, FIELD_HEIGHT, SiteFinder.Requirement.TILLABLE, 1, layout) != null;
        }
        return forestAt(inv, x0, z0, LUMBER_WIDTH, layout) != null;
    }

    /**
     * A forest area of the player at exactly this place: no matter how many trees (he may want the lumberjack to
     * plant), only not too wet, not on other work areas, roads or plots. Height over the highest tree.
     */
    @Nullable
    private static Forest forestAt(ClaimInventory inv, int x0, int z0, int size, @Nullable VillageLayout.Occupancy layout) {
        ServerLevel level = inv.level;
        int x1 = x0 + size - 1;
        int z1 = z0 + size - 1;
        int wet = 0;
        int minGround = Integer.MAX_VALUE;
        int maxTop = Integer.MIN_VALUE;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                if (!inv.containsChunk(x >> 4, z >> 4) || !level.hasChunk(x >> 4, z >> 4)) return null;
                int[] column = column(level, x, z);
                if (column[2] == COLUMN_WET && ++wet > MAX_WET_COLUMNS) return null;
                minGround = Math.min(minGround, column[0]);
                maxTop = Math.max(maxTop, column[1]);
            }
        }
        int height = Math.max(LUMBER_HEIGHT, Math.min(MAX_LUMBER_HEIGHT, maxTop - minGround + 2));
        if (overlapsArea(inv, new AABB(x0, minGround, z0, x1 + 1, minGround + height + 1, z1 + 1))) return null;
        if (layout != null && (layout.blocked(x0, z0, x1, z1) || layout.coversRoad(x0, z0, x1, z1))) return null;
        return new Forest(new BlockPos(x0, minGround, z0), size, height);
    }

    private static boolean overlapsArea(ClaimInventory inv, AABB box) {
        for (AbstractWorkAreaEntity area : inv.areas) {
            if (area.getArea().intersects(box)) return true;
        }
        return false;
    }

    static final int COLUMN_OPEN = 0;
    static final int COLUMN_TRUNK = 1;
    static final int COLUMN_WET = 2;
    static final int COLUMN_BUILT = 3;

    /**
     * One column: {ground y, top y, kind}. From the top (logs count, leaves not) down through logs, leaves, air,
     * plants, mushroom blocks and bee nests to natural ground. A trunk stands on the ground; water is wet; anything
     * else on the way (planks, glass, a path) is built. Only the heightmap the client has too, so the plan tab
     * of the Governor screen reads the columns the same way.
     */
    static int[] column(Level level, int x, int z) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
        int y = top;
        int lowest = Math.max(level.getMinBuildHeight(), y - MAX_DESCENT);
        for (; y > lowest; y--) {
            BlockState state = level.getBlockState(pos.set(x, y, z));
            if (!state.getFluidState().isEmpty()) return new int[]{y, top, COLUMN_WET};
            if (SiteFinder.isNaturalGround(state)) {
                boolean trunk = level.getBlockState(pos.set(x, y + 1, z)).is(BlockTags.LOGS);
                return new int[]{y, Math.max(top, y), trunk ? COLUMN_TRUNK : COLUMN_OPEN};
            }
            if (!isPartOfForest(state)) return new int[]{y, top, COLUMN_BUILT};
        }
        return new int[]{y, top, COLUMN_BUILT};
    }

    /** What a forest has above its ground: trees, their crowns, plants, huge mushrooms, bee nests. */
    static boolean isPartOfForest(BlockState state) {
        if (SiteFinder.isFreeAbove(state)) return true;
        return state.is(Blocks.BROWN_MUSHROOM_BLOCK) || state.is(Blocks.RED_MUSHROOM_BLOCK) || state.is(Blocks.MUSHROOM_STEM)
                || state.is(Blocks.BEE_NEST) || state.is(Blocks.COCOA) || state.is(BlockTags.LEAVES)
                || state.is(Blocks.MANGROVE_ROOTS) || state.is(Blocks.MUDDY_MANGROVE_ROOTS) || state.is(Blocks.MOSS_BLOCK);
    }

    @Nullable
    private static Item mostIn(ClaimInventory inv, net.minecraft.tags.TagKey<Item> tag) {
        Item best = null;
        int count = 0;
        for (Map.Entry<Item, Integer> entry : inv.stock.entrySet()) {
            if (entry.getValue() > count && new ItemStack(entry.getKey()).is(tag)) {
                best = entry.getKey();
                count = entry.getValue();
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ seeds

    /**
     * Sets what the fields grow. A field with nothing set gets a seed at once, the others are checked at the daily
     * meeting, so the farmers are not sent back and forth. With several fields the crops are spread: the best crop
     * takes the first field, the next ones are weighed down by how many fields grow them already.
     */
    static void updateSeeds(ClaimInventory inv, CompoundTag md, boolean foodLow, boolean daily) {
        List<CropArea> fields = inv.areas(CropArea.class);
        if (fields.isEmpty()) return;
        Map<Item, Integer> assigned = new HashMap<>();
        for (CropArea field : fields) {
            if (!field.getSeedStack().isEmpty() && (!daily || field.isPlayerSeed())) assigned.merge(field.getSeedStack().getItem(), 1, Integer::sum);
        }
        for (CropArea field : fields) {
            ItemStack current = field.getSeedStack();
            // what the player chose stays
            if (field.isPlayerSeed()) continue;
            if (!current.isEmpty() && !daily) continue;
            Item seed = chooseSeed(inv, md, foodLow, assigned);
            assigned.merge(seed, 1, Integer::sum);
            if (!current.isEmpty() && current.is(seed)) continue;
            // a set crop that is still in the storages stays, unless another one is clearly better
            if (!current.isEmpty() && isPlantable(current.getItem()) && inv.stock.getOrDefault(current.getItem(), 0) > 0
                    && score(inv, md, current.getItem(), foodLow) + 2 >= score(inv, md, seed, foodLow)) {
                assigned.merge(seed, -1, Integer::sum);
                assigned.merge(current.getItem(), 1, Integer::sum);
                continue;
            }
            field.setSeedStack(new ItemStack(seed));
            field.updateType();
        }
    }

    /** The best plantable item of the storages; wheat seeds if there is none. */
    static Item chooseSeed(ClaimInventory inv, CompoundTag md, boolean foodLow, Map<Item, Integer> assigned) {
        Item best = Items.WHEAT_SEEDS;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Map.Entry<Item, Integer> entry : inv.stock.entrySet()) {
            Item item = entry.getKey();
            if (entry.getValue() <= 0 || !isPlantable(item)) continue;
            double score = score(inv, md, item, foodLow) / (1 + assigned.getOrDefault(item, 0));
            if (score > bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    /** Need, sale value, speciality and food of what the seed gives. */
    static double score(ClaimInventory inv, CompoundTag md, Item seed, boolean foodLow) {
        Item product = productOf(seed);
        double score = 1;
        // the claim needs it (supply plan of the last run)
        Map<Item, Integer> needs = GovernorProduction.decode(md.getString("needs"));
        int need = needs.getOrDefault(product, 0) + (product != seed ? needs.getOrDefault(seed, 0) : 0);
        // what the supply plan waits for from the fields (flax for rope ...)
        Map<Item, Integer> farm = GovernorProduction.decode(md.getString("farmNeeds"));
        need += farm.getOrDefault(product, 0) + (product != seed ? farm.getOrDefault(seed, 0) : 0);
        if (need > 0) score += 3 + Math.min(64, need) / 16D;
        // it sells
        double value = VillagerPriceTable.getValue(product);
        if (value > 0) score += 1 + Math.min(3, value * 2);
        // the speciality of the claim
        if (GovernorMarket.id(product).equals(md.getString("special"))) score += 4;
        // food, wheat is bread for the kitchen
        boolean food = GovernorMarket.isFood(product) || product == Items.WHEAT;
        if (food) score += foodLow ? 3 : 1;
        // full storages and nobody needs it: something else
        int stock = inv.stock.getOrDefault(product, 0);
        if (need == 0 && stock > 256) score -= 2;
        return score;
    }

    /** What a field of this seed gives. */
    static Item productOf(Item seed) {
        Item known = PRODUCTS.get(seed);
        if (known != null) return known;
        if (seed instanceof BlockItem blockItem && blockItem.getBlock() instanceof StemBlock stem) {
            Item fruit = stem.getFruit().asItem();
            if (fruit != Items.AIR) return fruit;
        }
        // modded crops: "flax_seeds" gives "flax" of the same mod
        net.minecraft.resources.ResourceLocation id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(seed);
        for (String suffix : new String[]{"_seeds", "_seed"}) {
            if (!id.getPath().endsWith(suffix)) continue;
            net.minecraft.resources.ResourceLocation productId = new net.minecraft.resources.ResourceLocation(id.getNamespace(),
                    id.getPath().substring(0, id.getPath().length() - suffix.length()));
            Item product = net.minecraft.core.registries.BuiltInRegistries.ITEM.get(productId);
            if (product != Items.AIR && net.minecraft.core.registries.BuiltInRegistries.ITEM.containsKey(productId)) return product;
        }
        return seed;
    }

    /** Product of a field -> its seed, for every plantable item of all mods; built once. */
    private static Map<Item, Item> seeds;

    /** The seed whose field gives this item (flax_seeds for flax, the potato for potatoes), null if none does. */
    @Nullable
    static Item seedOf(Item product) {
        if (seeds == null) {
            Map<Item, Item> map = new HashMap<>();
            for (Item item : net.minecraft.core.registries.BuiltInRegistries.ITEM) {
                if (!isPlantable(item)) continue;
                map.putIfAbsent(productOf(item), item);
                map.putIfAbsent(item, item);
            }
            seeds = map;
        }
        return seeds.get(product);
    }

    /** Items a farmer plants on farmland: crops, stems, berry bushes and modded crops, and rice. */
    static boolean isPlantable(Item item) {
        if (WorkersMain.isFarmersDelightInstalled && FarmersDelight.isRiceSeedItem(new ItemStack(item))) return true;
        if (!(item instanceof BlockItem blockItem)) return false;
        Block block = blockItem.getBlock();
        if (block instanceof CropBlock || block instanceof StemBlock || block instanceof SweetBerryBushBlock) return true;
        // other bushes only if they say they grow like crops (flowers, saplings and mushrooms do not)
        if (!(block instanceof BushBlock bush)) return false;
        try {
            return bush.getPlantType(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) == PlantType.CROP;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
