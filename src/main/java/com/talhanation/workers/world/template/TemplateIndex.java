package com.talhanation.workers.world.template;

import com.talhanation.workers.WorkersMain;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.forgespi.language.IModFileInfo;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.stream.Stream;

/**
 * Server-side list of all building templates in {@code <server>/workers/scan}.
 * <p>
 * The client copies the default scans for itself, but a dedicated server does not load {@code assets/},
 * so on server start the defaults are copied from the mod file into {@code scan/vanilla/}. This happens
 * once per mod version, so deleted defaults stay deleted until the next update brings new ones.
 * <p>
 * Files are parsed once and again only when they changed. {@link #refresh} is rate limited,
 * so callers (the Governor) may call it whenever they need a template.
 */
public final class TemplateIndex {

    private static final Logger LOGGER = LogManager.getLogger();
    private static final String DEFAULTS_MARKER = ".defaults_version";
    private static final long REFRESH_INTERVAL_MS = 30_000L;
    /** Templates a player sent from his own scan folder for one claim: governor/&lt;claim&gt;/&lt;type&gt;/name.nbt */
    public static final String CLAIM_FOLDER = "governor";

    @Nullable
    private static TemplateIndex instance;

    private final Path scanRoot;
    private final Map<String, TemplateInfo> templates = new LinkedHashMap<>();
    private long lastRefresh;

    private TemplateIndex(Path scanRoot) {
        // normalized: the server directory is "." in singleplayer/dev, resolve() compares normalized paths
        this.scanRoot = scanRoot.toAbsolutePath().normalize();
    }

    @Nullable
    public static TemplateIndex get() {
        return instance;
    }

    public static Path getScanRoot(MinecraftServer server) {
        return server.getServerDirectory().toPath().toAbsolutePath().resolve("workers").resolve("scan");
    }

    // ------------------------------------------------------------------ lifecycle

    public static void onServerStarting(MinecraftServer server) {
        Path root = getScanRoot(server);
        copyDefaultsIfNewVersion(root);
        instance = new TemplateIndex(root);
        instance.refresh(true);
        LOGGER.info("Workers: {} building templates found, {} valid", instance.templates.size(),
                instance.templates.values().stream().filter(TemplateInfo::isValid).count());
    }

    public static void onServerStopped() {
        instance = null;
    }

    // ------------------------------------------------------------------ queries

    public Collection<TemplateInfo> getAll() {
        return Collections.unmodifiableCollection(templates.values());
    }

    @Nullable
    public TemplateInfo get(String path) {
        return templates.get(path);
    }

    /** All shared templates of the type, valid or not. The templates sent for a claim are not in it. */
    public List<TemplateInfo> getByType(BuildingType type, @Nullable String faction) {
        List<TemplateInfo> list = new ArrayList<>();
        for (TemplateInfo info : templates.values()) {
            if (info.type() != type || info.claim() != null) continue;
            if (info.faction() != null && !info.faction().equals(faction)) continue;
            list.add(info);
        }
        return list;
    }

    /**
     * Valid templates of the type for a biome style: the style's own first, then templates without a style
     * (custom scans), then plains as the last fallback. Empty if there is none at all.
     */
    public List<TemplateInfo> getDefaults(BuildingType type, BiomeStyle style, @Nullable String faction) {
        List<TemplateInfo> own = new ArrayList<>();
        List<TemplateInfo> any = new ArrayList<>();
        List<TemplateInfo> plains = new ArrayList<>();
        for (TemplateInfo info : getByType(type, faction)) {
            if (!info.isValid()) continue;
            if (info.style() == style) own.add(info);
            else if (info.style() == null) any.add(info);
            else if (info.style() == BiomeStyle.PLAINS) plains.add(info);
        }
        if (!own.isEmpty()) return own;
        if (!any.isEmpty()) return any;
        if (!plains.isEmpty() || !type.isInfrastructure()) return plains;
        // a gate or wall piece only some biomes have (no plains one): the one of another biome, better than none
        List<TemplateInfo> other = new ArrayList<>();
        for (TemplateInfo info : getByType(type, faction)) if (info.isValid()) other.add(info);
        other.sort(Comparator.comparing(TemplateInfo::path));
        return other;
    }

    /** Reads the NBT of a template, null if the file is gone or broken. */
    @Nullable
    public CompoundTag load(TemplateInfo info) {
        Path file = resolve(info.path());
        if (file == null || !Files.isRegularFile(file)) return null;
        try (InputStream in = Files.newInputStream(file)) {
            return NbtIo.readCompressed(in);
        } catch (IOException e) {
            LOGGER.warn("Workers: could not read template {}: {}", info.path(), e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ templates of a claim

    /**
     * Saves a template the player sent from his own scan folder for one building type of a claim.
     * Only one per type and claim: the file sent before is deleted. Returns the path, null if it could not be saved.
     */
    @Nullable
    public String storeClaimTemplate(UUID claim, BuildingType type, String name, CompoundTag nbt) {
        return storeClaimTemplate(claim, type.getKey(), name, nbt);
    }

    /** Like {@link #storeClaimTemplate(UUID, BuildingType, String, CompoundTag)}, into the folder of a {@link TemplateSlot}. */
    @Nullable
    public String storeClaimTemplate(UUID claim, String folder, String name, CompoundTag nbt) {
        deleteClaimTemplates(claim, folder);
        String rel = CLAIM_FOLDER + "/" + claim + "/" + folder + "/" + name + ".nbt";
        Path file = resolve(rel);
        if (file == null) {
            LOGGER.warn("Workers: template path {} is outside of {}", rel, scanRoot);
            return null;
        }
        try {
            Files.createDirectories(file.getParent());
            try (OutputStream out = Files.newOutputStream(file)) {
                NbtIo.writeCompressed(nbt, out);
            }
        } catch (IOException e) {
            LOGGER.warn("Workers: could not save template {}: {}", rel, e.getMessage());
            return null;
        }
        refresh(true);
        if (templates.get(rel) == null) LOGGER.warn("Workers: saved template {} could not be read back", rel);
        return rel;
    }

    /** Deletes the template sent for this building type of the claim, if there is one. */
    public void deleteClaimTemplates(UUID claim, BuildingType type) {
        deleteClaimTemplates(claim, type.getKey());
    }

    /** Deletes the template sent for this folder of the claim (files directly in it, not in its sub folders). */
    public void deleteClaimTemplates(UUID claim, String folder) {
        Path dir = resolve(CLAIM_FOLDER + "/" + claim + "/" + folder);
        if (dir == null || !Files.isDirectory(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.getFileName().toString().endsWith(".nbt"))::iterator) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            LOGGER.warn("Workers: could not delete the templates of {}: {}", dir, e.getMessage());
        }
        refresh(true);
    }

    // ------------------------------------------------------------------ scanning

    /** Looks for new, changed and removed files. Without force at most every 30 seconds. */
    public void refresh(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastRefresh < REFRESH_INTERVAL_MS) return;
        lastRefresh = now;

        if (!Files.isDirectory(scanRoot)) {
            templates.clear();
            return;
        }

        Set<String> seen = new HashSet<>();
        try (Stream<Path> files = Files.walk(scanRoot)) {
            files.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".nbt")).forEach(file -> {
                String rel = scanRoot.relativize(file).toString().replace('\\', '/');
                seen.add(rel);
                long modified = lastModified(file);
                TemplateInfo known = templates.get(rel);
                if (known != null && known.lastModified() == modified) return;
                TemplateInfo info = parse(file, rel, modified);
                if (info != null) templates.put(rel, info);
                else templates.remove(rel);
            });
        } catch (IOException e) {
            LOGGER.warn("Workers: could not list templates: {}", e.getMessage());
        }
        templates.keySet().retainAll(seen);
    }

    @Nullable
    private TemplateInfo parse(Path file, String rel, long modified) {
        CompoundTag root;
        try (InputStream in = Files.newInputStream(file)) {
            root = NbtIo.readCompressed(in);
        } catch (IOException e) {
            LOGGER.warn("Workers: broken template {}: {}", rel, e.getMessage());
            return null;
        }
        if (!root.contains("blocks")) return null;

        String[] parts = rel.split("/");
        String fileName = parts[parts.length - 1].replace(".nbt", "");

        BiomeStyle style = null;
        String faction = null;
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].equals("factions") && i + 1 < parts.length - 1) faction = parts[i + 1];
            BiomeStyle s = BiomeStyle.fromKey(parts[i]);
            if (s != null) style = s;
        }
        // the biome prefix of the default names is not part of the type keyword
        if (style != null && fileName.startsWith(style.getKey() + "_")) fileName = fileName.substring(style.getKey().length() + 1);

        TemplateValidator.Content content = TemplateValidator.read(root);
        BuildingType type = TemplateValidator.detectType(fileName, content);
        String reason = type == null ? null : TemplateValidator.validate(type, content, fileName);

        return new TemplateInfo(rel, style, faction, type, reason, content.width, content.height, content.depth, content.beds,
                content.homeAreas, java.util.Set.copyOf(content.jobs), modified);
    }

    @Nullable
    private Path resolve(String rel) {
        Path file = scanRoot.resolve(rel).normalize();
        return file.startsWith(scanRoot) ? file : null;
    }

    private static long lastModified(Path file) {
        try {
            FileTime time = Files.getLastModifiedTime(file);
            return time.toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------ defaults

    /** Per default file the version last copied: "vanilla/plains/plains_farmer.nbt=1a2b3c4d". */
    private static final String DEFAULTS_HASHES = ".defaults_hashes";

    private static void copyDefaultsIfNewVersion(Path scanRoot) {
        syncDefaults(scanRoot);
    }

    /**
     * Brings the default scans of the mod file ({@code assets/workers/structures}) into a scan folder (the server's,
     * and the client's own for the Governor screen). Missing files are copied. A default the mod ships in a new
     * version replaces the old copy, unless the player changed that copy: then his file stays. A copy from before
     * this bookkeeping that differs is replaced too, the old file is kept as ".nbt.old".
     * Runs only when the mod version or a default file changed. False if the mod file could not be read.
     */
    public static boolean syncDefaults(Path scanRoot) {
        String version = ModList.get().getModContainerById(WorkersMain.MOD_ID)
                .map(c -> c.getModInfo().getVersion().toString()).orElse("dev");
        IModFileInfo modFile = ModList.get().getModFileById(WorkersMain.MOD_ID);
        if (modFile == null) return false;
        Path source = modFile.getFile().findResource("assets", WorkersMain.MOD_ID, "structures");
        if (!Files.isDirectory(source)) return false;

        // the shipped files and their hashes; the marker holds the version and all of them (the version alone
        // stays the same in a dev build)
        Map<String, Path> shipped = new TreeMap<>();
        Map<String, String> shippedHash = new HashMap<>();
        try (Stream<Path> files = Files.walk(source)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".nbt"))::iterator) {
                String rel = source.relativize(file).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
                shipped.put(rel, file);
                shippedHash.put(rel, hash(Files.readAllBytes(file)));
            }
        } catch (IOException e) {
            LOGGER.warn("Workers: could not read the default templates: {}", e.getMessage());
            return false;
        }
        StringBuilder all = new StringBuilder(version);
        for (String rel : shipped.keySet()) all.append(';').append(rel).append('=').append(shippedHash.get(rel));
        String key = version + ":" + Integer.toHexString(all.toString().hashCode());

        Path marker = scanRoot.resolve(DEFAULTS_MARKER);
        try {
            if (Files.isRegularFile(marker) && Files.readString(marker).trim().equals(key)) return true;
        } catch (IOException ignored) {
        }

        Path hashesFile = scanRoot.resolve(DEFAULTS_HASHES);
        Map<String, String> recorded = new HashMap<>();
        try {
            if (Files.isRegularFile(hashesFile)) {
                for (String line : Files.readAllLines(hashesFile)) {
                    int eq = line.lastIndexOf('=');
                    if (eq > 0) recorded.put(line.substring(0, eq), line.substring(eq + 1).trim());
                }
            }
        } catch (IOException ignored) {
        }

        int copied = 0;
        int updated = 0;
        try {
            Files.createDirectories(scanRoot);
            for (Map.Entry<String, Path> entry : shipped.entrySet()) {
                String rel = entry.getKey();
                String newHash = shippedHash.get(rel);
                Path dest = scanRoot.resolve(rel);
                if (!Files.exists(dest)) {
                    Files.createDirectories(dest.getParent());
                    Files.copy(entry.getValue(), dest);
                    recorded.put(rel, newHash);
                    copied++;
                    continue;
                }
                String current = hash(Files.readAllBytes(dest));
                if (current.equals(newHash)) {
                    recorded.put(rel, newHash);
                    continue;
                }
                String last = recorded.get(rel);
                if (last != null && !current.equals(last)) {
                    // the player changed this default: his version stays
                    continue;
                }
                if (last == null) {
                    // copied before this bookkeeping: keep the old file, it may have been changed by hand
                    Path old = dest.resolveSibling(dest.getFileName() + ".old");
                    if (!Files.exists(old)) Files.copy(dest, old);
                }
                Files.copy(entry.getValue(), dest, StandardCopyOption.REPLACE_EXISTING);
                recorded.put(rel, newHash);
                updated++;
            }
            List<String> lines = new ArrayList<>();
            for (Map.Entry<String, String> entry : new TreeMap<>(recorded).entrySet()) lines.add(entry.getKey() + "=" + entry.getValue());
            Files.write(hashesFile, lines);
            Files.writeString(marker, key);
        } catch (IOException e) {
            LOGGER.warn("Workers: could not copy the default templates: {}", e.getMessage());
            return false;
        }
        if (copied > 0 || updated > 0) {
            LOGGER.info("Workers: default building templates in {}: {} copied, {} updated", scanRoot, copied, updated);
        }
        return true;
    }

    private static String hash(byte[] bytes) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(bytes);
        return Long.toHexString(crc.getValue());
    }
}
