package com.talhanation.workers.world.template;

import javax.annotation.Nullable;

/**
 * What a building template is for. Detected from the file name (keywords) or, for work buildings,
 * from the work areas stored in the scan. Each type has its own required content, see {@link TemplateValidator}.
 */
public enum BuildingType {
    // work buildings: detected by their work area
    WORKER_HOUSE("worker_house", "workers:homearea"),
    VILLAGER_HOUSE("villager_house", null),
    FARM("farm", "workers:croparea"),
    LUMBER("lumber", "workers:lumberarea"),
    FISHER("fisher", "workers:fishingarea"),
    ANIMAL_PEN("animal_pen", "workers:animalpenarea"),
    MINE("mine", "workers:miningarea"),
    MARKET("market", "workers:marketarea"),
    STORAGE("storage", "workers:storagearea"),
    KITCHEN("kitchen", "workers:kitchenarea"),
    WORKSHOP("workshop", "workers:workshoparea"),
    // a job site block for a villager (composter, lectern, smithing table ...), detected by the block
    VILLAGER_WORK("villager_work", null),
    // the middle of the claim: town hall or village center, its chest becomes the treasury; only by file name
    TOWN_HALL("town_hall", null),
    // infrastructure: only by file name
    ROAD("road", null),
    // the wall, in levels (see WallLevel): "<material>_wall_base_<n>" ... a straight piece of 4x4
    WALL_BASE("wall_base", null),
    // an L of 4x4 where the wall turns around the outside of the claim
    WALL_CORNER("wall_corner", null),
    // where the claim goes in: joins the walls of two neighbour chunks at the corner of a third one
    WALL_INNER("wall_inner", null),
    // a whole chunk side, 16 blocks
    GATE("gate", null);

    private final String key;
    @Nullable
    private final String workArea;

    BuildingType(String key, @Nullable String workArea) {
        this.key = key;
        this.workArea = workArea;
    }

    public String getKey() {
        return key;
    }

    /** Entity id of the work area this building must contain, null if it needs none. */
    @Nullable
    public String getWorkArea() {
        return workArea;
    }

    /** A piece of the wall or a gate: its templates come in levels ({@link WallLevel}). */
    public boolean isWall() {
        return this == WALL_BASE || this == WALL_CORNER || this == WALL_INNER || this == GATE;
    }

    /** Wall pieces, gates and roads are placed on a grid and need an exact footprint. */
    public boolean isInfrastructure() {
        return this.ordinal() >= ROAD.ordinal();
    }

    @Nullable
    public static BuildingType fromKey(String key) {
        for (BuildingType type : values()) if (type.key.equals(key)) return type;
        return null;
    }

    /**
     * Whether a file name fits the type by its name only (the list of the Governor screen): the keyword of
     * {@link #fromFileName}, else the key of the type in the name ("plains_farm_2" -> FARM). The content is
     * checked later on the server.
     */
    public boolean matchesFileName(String name) {
        BuildingType byName = fromFileName(name);
        if (byName != null) return byName == this;
        return name.toLowerCase(java.util.Locale.ROOT).contains(key);
    }

    /**
     * Type from the file name, without the biome prefix ("plains_stone_wall_corner_2" -> WALL_CORNER).
     * The more specific keywords are checked first. Null = decide by content.
     */
    @Nullable
    public static BuildingType fromFileName(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.contains("town_hall") || n.contains("townhall") || n.contains("village_center") || n.contains("village_centre")) return TOWN_HALL;
        // the wall in levels: "plains_wooden_gate_0", "plains_wooden_wall_inner_0" (also "wall_corner_inner"),
        // "plains_wooden_wall_corner_0", "plains_wooden_wall_base_0"; the level is read by WallLevel
        if (n.contains("gate")) return GATE;
        if (n.contains("wall")) {
            if (n.contains("inner")) return WALL_INNER;
            if (n.contains("corner")) return WALL_CORNER;
            return WALL_BASE;
        }
        if (n.contains("road") || n.contains("path")) return ROAD;
        if (n.contains("villager_house")) return VILLAGER_HOUSE;
        if (n.contains("villager_work")) return VILLAGER_WORK;
        if (n.contains("worker_house")) return WORKER_HOUSE;
        return null;
    }
}
