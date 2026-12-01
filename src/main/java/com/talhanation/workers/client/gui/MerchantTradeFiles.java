package com.talhanation.workers.client.gui;

import com.talhanation.workers.world.WorkersMerchantTrade;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Trade lists of a merchant as .nbt files in the scan folder (workers/scan/merchant_trades), to take them to another
 * merchant, world or server.
 */
@OnlyIn(Dist.CLIENT)
public final class MerchantTradeFiles {

    /** Marks a file as a trade list (the scan folder also holds the building templates). */
    public static final String MARKER = "workersMerchantTrades";
    public static final String FOLDER = "merchant_trades";
    /** The file chosen last, beside the scan folder. */
    private static final String LAST_FILE = "merchant_trades_file.txt";
    /** Larger files are building templates, not trade lists: not opened when listing. */
    private static final long MAX_SIZE = 256 * 1024;
    private static final int MAX_DEPTH = 5;

    private MerchantTradeFiles() {
    }

    public static Path scanRoot() {
        return Path.of(Minecraft.getInstance().gameDirectory.getAbsolutePath(), "workers", "scan");
    }

    /** Writes the trades into a new file, returns its path in the scan folder or null on an error. */
    @Nullable
    public static String export(String merchantName, List<WorkersMerchantTrade> trades) {
        CompoundTag root = WorkersMerchantTrade.listToNbt(trades);
        root.putInt(MARKER, 1);
        root.putString("merchant", merchantName);

        String base = merchantName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) base = "merchant";
        String name = base + "_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        Path dir = scanRoot().resolve(FOLDER);
        try {
            Files.createDirectories(dir);
            Path file = dir.resolve(name + ".nbt");
            try (OutputStream out = Files.newOutputStream(file)) {
                NbtIo.writeCompressed(root, out);
            }
            return FOLDER + "/" + name + ".nbt";
        } catch (IOException e) {
            return null;
        }
    }

    /** The trade list files of the scan folder (relative paths), those in merchant_trades first. */
    public static List<String> list() {
        List<String> out = new ArrayList<>();
        Path root = scanRoot();
        if (!Files.isDirectory(root)) return out;
        try (Stream<Path> paths = Files.walk(root, MAX_DEPTH)) {
            paths.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".nbt")).forEach(file -> {
                try {
                    if (Files.size(file) > MAX_SIZE) return;
                } catch (IOException e) {
                    return;
                }
                if (read(file) == null) return;
                out.add(root.relativize(file).toString().replace('\\', '/'));
            });
        } catch (IOException ignored) {
        }
        out.sort(Comparator.comparing((String p) -> !p.startsWith(FOLDER + "/")).thenComparing(Comparator.naturalOrder()));
        return out;
    }

    /** The trade list of a file of the scan folder, null if it is none. */
    @Nullable
    public static CompoundTag load(String relative) {
        return read(scanRoot().resolve(relative));
    }

    @Nullable
    private static CompoundTag read(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            CompoundTag tag = NbtIo.readCompressed(in);
            return tag.contains(MARKER) ? tag : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public static String readLast() {
        try {
            Path file = scanRoot().getParent().resolve(LAST_FILE);
            if (Files.isRegularFile(file)) return Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (IOException | RuntimeException ignored) {
        }
        return "";
    }

    public static void writeLast(String relative) {
        try {
            Files.writeString(scanRoot().getParent().resolve(LAST_FILE), relative, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }
}
