package com.talhanation.workers.world.template;

import javax.annotation.Nullable;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * A level of the wall: its material and its number ("wooden_0", "wooden_1", "stone_0"). Wall and gate templates
 * carry it in their name: {@code <biome>_<material>_wall_base_<n>}, {@code _wall_corner_<n>},
 * {@code _wall_inner_<n>}, {@code _gate_<n>} ("plains_wooden_wall_base_0", "taiga_stone_gate_1").
 * <p>
 * The levels make one chain the Governor builds up step by step: all levels of the first material in their
 * order, then those of the next one (wooden 0, 1, 2, then stone 0, 1 ...). Each level is built over the one
 * before, so a level only needs to add what is new.
 */
public record WallLevel(String material, int number) {

    /** Materials in the order of the chain; others come after them, by name. */
    public static final List<String> MATERIALS = List.of("wooden", "stone");
    /** Without a material in the name ("plains_wall_base_0") it is wooden. */
    public static final String DEFAULT_MATERIAL = "wooden";

    public static final Comparator<WallLevel> ORDER = Comparator
            .comparingInt((WallLevel l) -> materialRank(l.material()))
            .thenComparing(WallLevel::material)
            .thenComparingInt(WallLevel::number);

    /** "wooden_1": the key in slots and saved data. */
    public String key() {
        return material + "_" + number;
    }

    private static int materialRank(String material) {
        int i = MATERIALS.indexOf(material);
        return i < 0 ? MATERIALS.size() : i;
    }

    /** Parses a key ("stone_1"), null if it is none. */
    @Nullable
    public static WallLevel parse(@Nullable String key) {
        if (key == null) return null;
        int split = key.lastIndexOf('_');
        if (split <= 0 || split == key.length() - 1) return null;
        try {
            int number = Integer.parseInt(key.substring(split + 1));
            if (number < 0) return null;
            return new WallLevel(normalize(key.substring(0, split)), number);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The level in the name of a wall or gate template: the word before "wall" or "gate" is the material, the
     * number at the end the level. Null if the name has no number after "wall" / "gate".
     */
    @Nullable
    public static WallLevel ofFileName(String name) {
        String[] tokens = name.toLowerCase(Locale.ROOT).split("_");
        int kind = -1;
        for (int i = 0; i < tokens.length; i++) {
            if (tokens[i].equals("wall") || tokens[i].equals("gate")) {
                kind = i;
                break;
            }
        }
        if (kind < 0) return null;
        Integer number = null;
        for (int i = tokens.length - 1; i > kind; i--) {
            try {
                number = Integer.parseInt(tokens[i]);
                break;
            } catch (NumberFormatException ignored) {
            }
        }
        if (number == null || number < 0) return null;
        String material = kind > 0 ? tokens[kind - 1] : DEFAULT_MATERIAL;
        // a biome before "wall" ("plains_wall_base_0") is no material
        if (material.isEmpty() || BiomeStyle.fromKey(material) != null) material = DEFAULT_MATERIAL;
        return new WallLevel(normalize(material), number);
    }

    /** "wood" and "wooden" are the same material. */
    private static String normalize(String material) {
        String m = material.toLowerCase(Locale.ROOT);
        return m.equals("wood") ? "wooden" : m;
    }
}
