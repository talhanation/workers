package com.talhanation.workers.compat.governor;

import com.talhanation.workers.entities.workarea.*;
import com.talhanation.workers.world.template.BuildingType;
import com.talhanation.workers.world.template.TemplateSlot;
import net.minecraft.resources.ResourceLocation;

import javax.annotation.Nullable;

/**
 * The buildings of the build list. The Governor checks them every day and starts the first one that is
 * missing and can be built (see {@link GovernorProduction#planBuilds}).
 */
public enum ProductionStep {
    FARM(BuildingType.FARM, CropArea.class, "farmer"),
    LUMBER(BuildingType.LUMBER, LumberArea.class, "lumberjack"),
    WORKER_HOUSE(BuildingType.WORKER_HOUSE, HomeArea.class, null),
    FISHER(BuildingType.FISHER, FishingArea.class, "fisherman"),
    MARKET(BuildingType.MARKET, MarketArea.class, "merchant"),
    ANIMAL_PEN(BuildingType.ANIMAL_PEN, AnimalPenArea.class, "animal_farmer"),
    MINE(BuildingType.MINE, MiningArea.class, "miner"),
    KITCHEN(BuildingType.KITCHEN, KitchenArea.class, "cook"),
    /** A storage building: the first one the player sets up, another one when the storages get full. */
    STORAGE(BuildingType.STORAGE, StorageArea.class, null),
    WORKSHOP(BuildingType.WORKSHOP, WorkshopArea.class, "craftsman"),
    /** Villager houses in three sizes, each its own building with its own template: 1, 2 and 4 beds. */
    HOUSE_SMALL(BuildingType.VILLAGER_HOUSE, "small"),
    HOUSE_MEDIUM(BuildingType.VILLAGER_HOUSE, "medium"),
    HOUSE_LARGE(BuildingType.VILLAGER_HOUSE, "large"),
    /** Town hall or village center: built once, its chest becomes the treasury of the claim. */
    TOWN_HALL(BuildingType.TOWN_HALL, null, null);

    /** Order of the list. With little food the food buildings come first. */
    public static final ProductionStep[] NORMAL_ORDER = {FARM, LUMBER, WORKER_HOUSE, STORAGE, TOWN_HALL, FISHER, MARKET, ANIMAL_PEN, MINE, KITCHEN, WORKSHOP, HOUSE_SMALL, HOUSE_MEDIUM, HOUSE_LARGE};
    public static final ProductionStep[] FOOD_ORDER = {FARM, FISHER, ANIMAL_PEN, LUMBER, WORKER_HOUSE, KITCHEN, STORAGE, TOWN_HALL, MARKET, MINE, WORKSHOP, HOUSE_SMALL, HOUSE_MEDIUM, HOUSE_LARGE};

    private final BuildingType building;
    @Nullable
    private final Class<? extends AbstractWorkAreaEntity> area;
    @Nullable
    private final String worker;
    /** Size of a villager house ("small"), null for the others. */
    @Nullable
    private final String size;

    ProductionStep(BuildingType building, @Nullable Class<? extends AbstractWorkAreaEntity> area, @Nullable String worker) {
        this.building = building;
        this.area = area;
        this.worker = worker;
        this.size = null;
    }

    ProductionStep(BuildingType building, String size) {
        this.building = building;
        this.area = null;
        this.worker = null;
        this.size = size;
    }

    /** A villager house of one of the sizes. */
    public boolean isHouse() {
        return building == BuildingType.VILLAGER_HOUSE;
    }

    @Nullable
    public String getSize() {
        return size;
    }

    /** The template slot of the step: its building type, a house with its size ("villager_house#small"). */
    public String getSlot() {
        return size == null ? building.getKey() : TemplateSlot.ofSize(building, size);
    }

    public BuildingType getBuilding() {
        return building;
    }

    /** Work area the building brings, null for villager houses. */
    @Nullable
    public Class<? extends AbstractWorkAreaEntity> getArea() {
        return area;
    }

    /** Entity id of the worker for the work area, null if the building needs none. */
    @Nullable
    public ResourceLocation getWorker() {
        return worker == null ? null : new ResourceLocation("workers", worker);
    }

    /** Key of the step: the building type, a house with its size ("villager_house_small"). */
    public String getKey() {
        return size == null ? building.getKey() : building.getKey() + "_" + size;
    }

    @Nullable
    public static ProductionStep fromKey(String key) {
        for (ProductionStep step : values()) if (step.getKey().equals(key)) return step;
        return null;
    }

    /** The step whose building brings this work area, null for areas the Governor does not build. */
    @Nullable
    public static ProductionStep forArea(AbstractWorkAreaEntity area) {
        for (ProductionStep step : values()) {
            if (step.area != null && step.area.isInstance(area)) return step;
        }
        return null;
    }
}
