package com.talhanation.workers.world.template;

import javax.annotation.Nullable;

/**
 * What a chosen template of a claim is for: a building type ("market"), or for a villager workplace the type with
 * the profession ("villager_work@minecraft:librarian"), so every profession has a template of its own.
 */
public final class TemplateSlot {

    private static final char JOB = '@';
    /** A villager house of one size: "villager_house#small". */
    private static final char SIZE = '#';
    /** A wall piece or gate of one level: "wall_base%wooden_1" (see {@link WallLevel}). */
    private static final char LEVEL = '%';
    /** The sizes of a villager house, smallest first, with the beds each one has. */
    public static final String[] HOUSE_SIZES = {"small", "medium", "large"};
    public static final int[] HOUSE_BEDS = {1, 2, 4};

    private TemplateSlot() {
    }

    public static String of(BuildingType type, @Nullable String job) {
        return job == null || job.isEmpty() ? type.getKey() : type.getKey() + JOB + job;
    }

    /** The slot of a villager house of this size ("small", "medium", "large"). */
    public static String ofSize(BuildingType type, String size) {
        return type.getKey() + SIZE + size;
    }

    /** The slot of a wall piece or gate of this level ("wall_corner%stone_0"). */
    public static String ofLevel(BuildingType type, WallLevel level) {
        return type.getKey() + LEVEL + level.key();
    }

    /** The wall level of the slot, null if it has none. */
    @Nullable
    public static WallLevel level(String slot) {
        if (slot == null || slot.indexOf(JOB) >= 0) return null;
        int split = slot.indexOf(LEVEL);
        if (split < 0 || split == slot.length() - 1) return null;
        return WallLevel.parse(slot.substring(split + 1));
    }

    /** The building type of the slot, null if there is none. */
    @Nullable
    public static BuildingType type(String slot) {
        if (slot == null) return null;
        int split = slot.indexOf(JOB);
        if (split < 0) split = slot.indexOf(SIZE);
        if (split < 0) split = slot.indexOf(LEVEL);
        return BuildingType.fromKey(split < 0 ? slot : slot.substring(0, split));
    }

    /** The profession of the slot ("minecraft:librarian"), null if it has none. */
    @Nullable
    public static String job(String slot) {
        if (slot == null) return null;
        int split = slot.indexOf(JOB);
        if (split < 0 || split == slot.length() - 1) return null;
        return slot.substring(split + 1);
    }

    /** The house size of the slot ("small"), null if it has none. */
    @Nullable
    public static String size(String slot) {
        if (slot == null || slot.indexOf(JOB) >= 0) return null;
        int split = slot.indexOf(SIZE);
        if (split < 0 || split == slot.length() - 1) return null;
        return slot.substring(split + 1);
    }

    /** Index of the size in {@link #HOUSE_SIZES}, -1 if it is none. */
    public static int sizeIndex(@Nullable String size) {
        for (int i = 0; i < HOUSE_SIZES.length; i++) if (HOUSE_SIZES[i].equals(size)) return i;
        return -1;
    }

    /**
     * The size of a house template: by its name if it says ("plains_villager_house_large"), else by its beds:
     * 1 small, 2 or 3 medium, 4 and more large.
     */
    public static String houseSize(TemplateInfo info) {
        String name = info.name().toLowerCase(java.util.Locale.ROOT);
        for (String size : HOUSE_SIZES) if (name.contains(size)) return size;
        if (info.beds() >= HOUSE_BEDS[2]) return HOUSE_SIZES[2];
        if (info.beds() >= HOUSE_BEDS[1]) return HOUSE_SIZES[1];
        return HOUSE_SIZES[0];
    }

    /** Does the template fit the slot: valid, of the type, with the job site block of the profession, of the size. */
    public static boolean fits(TemplateInfo info, String slot) {
        BuildingType type = type(slot);
        String job = job(slot);
        String size = size(slot);
        if (info == null || !info.isValid()) return false;
        // a workplace may also be a house with the job site block in it (a bed makes a scan a villager house)
        if (job != null) {
            return (info.type() == type || (type == BuildingType.VILLAGER_WORK && info.type() == BuildingType.VILLAGER_HOUSE))
                    && info.jobs().contains(job);
        }
        if (type != null && type.isWall()) {
            // a wall piece of the level of the slot (by its name)
            // a template with a level in its name only for that level, one without for every level (the player's
            // own wall, chosen for a level by him)
            WallLevel level = level(slot);
            WallLevel named = WallLevel.ofFileName(info.name());
            return info.type() == type && (level == null || named == null || level.equals(named));
        }
        return info.type() == type && (size == null || size.equals(houseSize(info)));
    }

    /** Folder of the templates a player sent for the slot: "market", "villager_work/minecraft_librarian", "villager_house/small". */
    public static String folder(String slot) {
        BuildingType type = type(slot);
        String job = job(slot);
        String size = size(slot);
        String key = type == null ? slot : type.getKey();
        if (size != null) return key + "/" + size;
        WallLevel level = level(slot);
        if (level != null) return key + "/" + level.key();
        return job == null ? key : key + "/" + job.replace(':', '_');
    }

    /**
     * Whether a file name fits the slot by its name only (the list of the Governor screen): the type, and for a
     * profession its name in the file ("plains_villager_work_librarian").
     */
    public static boolean matchesFileName(String slot, String name) {
        BuildingType type = type(slot);
        if (type == null) return false;
        String job = job(slot);
        if (job != null) {
            // a workplace by the name of its profession ("plains_farmer"), "villager_work" need not be in the name;
            // not a file named for another type (a wall, a road ...); the content is checked by the server
            BuildingType byName = BuildingType.fromFileName(name);
            if (byName != null && byName != BuildingType.VILLAGER_WORK && byName != BuildingType.VILLAGER_HOUSE) return false;
            String path = job.substring(job.indexOf(':') + 1);
            return name.toLowerCase(java.util.Locale.ROOT).contains(path);
        }
        if (!type.matchesFileName(name)) return false;
        WallLevel level = level(slot);
        if (level != null) {
            WallLevel named = WallLevel.ofFileName(name);
            return named == null || level.equals(named);
        }
        String size = size(slot);
        if (size != null) {
            // a house named for another size is not offered; one without a size in its name is (its beds decide)
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains(size)) return true;
            for (String other : HOUSE_SIZES) if (lower.contains(other)) return false;
            return true;
        }
        return true;
    }
}
