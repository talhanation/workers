package com.talhanation.workers.world.template;

import javax.annotation.Nullable;

/**
 * One scan file as the server sees it. Only the summary is kept, the NBT is read again when a building is started.
 *
 * @param path          path relative to the scan folder, with '/' ("vanilla/plains/plains_farmer.nbt")
 * @param style         biome style from the folder, null = fits every biome
 * @param faction       faction folder ("factions/&lt;team&gt;/..."), null = for everyone
 * @param type          detected type, null = not a governor building (ignored)
 * @param invalidReason translation key why the template does not fulfil its type, null = valid
 * @param beds          beds in the template (foot parts)
 * @param homes         home areas in the template: workers who live there
 * @param jobs          professions whose job site block is in the template ("minecraft:librarian")
 * @param lastModified  file time, used to parse a file again only when it changed
 */
public record TemplateInfo(String path,
                           @Nullable BiomeStyle style,
                           @Nullable String faction,
                           @Nullable BuildingType type,
                           @Nullable String invalidReason,
                           int width, int height, int depth,
                           int beds,
                           int homes,
                           java.util.Set<String> jobs,
                           long lastModified) {

    public boolean isValid() {
        return type != null && invalidReason == null;
    }

    /**
     * Claim of a template the player sent from his own scan folder ("governor/&lt;claim&gt;/&lt;type&gt;/name.nbt"),
     * null = a shared template of the server.
     */
    @Nullable
    public String claim() {
        if (!path.startsWith(TemplateIndex.CLAIM_FOLDER + "/")) return null;
        String[] parts = path.split("/");
        return parts.length >= 3 ? parts[1] : null;
    }

    /** May the claim use it: its own sent templates, shared ones for everyone or for its faction. */
    public boolean fits(@Nullable String faction, java.util.UUID claimId) {
        String claim = claim();
        if (claim != null) return claim.equals(claimId.toString());
        return this.faction == null || this.faction.equals(faction);
    }

    /**
     * How many live in it: the workers of the home areas of a worker house, the beds of the other houses.
     */
    public int capacity() {
        return type == BuildingType.WORKER_HOUSE && homes > 0 ? homes : beds;
    }

    /** File name without folder and extension. */
    public String name() {
        String n = path.substring(path.lastIndexOf('/') + 1);
        return n.endsWith(".nbt") ? n.substring(0, n.length() - 4) : n;
    }
}
