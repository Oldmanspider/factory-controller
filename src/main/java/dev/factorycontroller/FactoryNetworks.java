package dev.factorycontroller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.mojang.logging.LogUtils;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** One index per save, shared by all dimensions. No references to terminals, players or their chunks. */
final class FactoryNetworks extends SavedData {
    private static final String FILE = "factory_controller_networks";
    private final Level host;
    final FactoryWork work = new FactoryWork();
    private final Map<UUID, LayoutBook> books = new HashMap<>();
    // Only accounts restored from disk. Do not run recovery on edited copies, imports or previews.
    private final Set<LayoutBook> pendingBaselines = new HashSet<>();
    private int retryBaseline;
    private final Set<String> migrated = new HashSet<>();
    private boolean stopped;
    private boolean unreadable;
    private Path upgrades;

    FactoryNetworks(Level host) { this.host = host; }

    static FactoryNetworks get(MinecraftServer server) {
        if (!server.isSameThread()) throw new IllegalStateException("Factories require the server thread");
        ServerLevel host = server.overworld();
        return host.getDataStorage().computeIfAbsent(factory(host), FILE);
    }

    private static Factory<FactoryNetworks> factory(ServerLevel host) {
        return factory(host, host.getServer().getWorldPath(LevelResource.ROOT).resolve("data"), host.registryAccess());
    }

    static Factory<FactoryNetworks> factory(Level host, Path directory, HolderLookup.Provider registries) {
        // DimensionDataStorage also invokes the empty constructor when deserialization fails.
        // Never silently overwrite an existing, unreadable factory file with a fresh account.
        return new Factory<>(() -> {
            Path file = directory.resolve(FILE + ".dat");
            FactoryNetworks data = fresh(host, file);
            if (data.unreadable) LogUtils.getLogger().error("Factory data could not be loaded. Preserving {} without writes", file);
            return data.recover(directory, registries);
        }, (tag, provider) -> load(host, tag, provider).recover(directory, provider));
    }

    static FactoryNetworks fresh(Level host, Path path) {
        FactoryNetworks data = new FactoryNetworks(host);
        data.unreadable = !Files.notExists(path);
        return data;
    }

    boolean available() { return !unreadable && !stopped; }

    static void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        // Post runs after the vanilla tick-rate manager has processed /tick freeze and /tick step.
        FactoryNetworks data = get(server);
        if (server.tickRateManager().runsNormally()) data.tick();
        else if (data.available() && !data.books.isEmpty()) data.setDirty();
        if (data.available()) data.work.tick(event.hasTime());
    }

    static void onLevelUnload(LevelEvent.Unload event) {
        // Minecraft posts this after its final save. Never dispose a network on *chunk* unload.
        if (event.getLevel() instanceof ServerLevel level && level == level.getServer().overworld()) {
            FactoryNetworks data = level.getDataStorage().get(factory(level), FILE);
            if (data != null) data.stop();
        }
    }

    LayoutBook book(UUID frequency) {
        if (!available()) throw new IllegalStateException("Factory server data is unavailable");
        return books.computeIfAbsent(frequency, key -> new LayoutBook(host, key, this::setDirty));
    }

    void tick() {
        if (!available()) return;
        if (!pendingBaselines.isEmpty() && host instanceof ServerLevel level && retryBaseline-- == 0) {
            retryBaseline = 19;
            pendingBaselines.removeIf(book -> {
                try { return FactoryLogistics.restoreFluidBaseline(book, level); }
                catch (RuntimeException ex) {
                    LogUtils.getLogger().warn("Skipping fluid arrival baseline; leaving orders to native logistics", ex);
                    return true;
                }
            });
        }
        for (LayoutBook book : books.values()) {
            if (book.size() == 0) continue;
            book.tickWorlds();
            setDirty(); // A clock tick changes the next autosave, not an immediate disk write.
        }
    }

    void stop() {
        if (stopped) return;
        stopped = true;
        setDirty(false); // The normal shutdown save has completed. Never serialize the cleared index.
        pendingBaselines.clear();
        work.clear();
        books.values().forEach(LayoutBook::releaseWorlds);
        books.clear();
    }

    // Upgrade 0.1–0.3 exactly once per old block, even if the network was saved before its chunk.
    // The position is only a migration receipt, never a lookup key or an access credential.
    boolean migrate(UUID frequency, String origin, CompoundTag legacy, HolderLookup.Provider registries) {
        if (!available() || origin.isEmpty() || !legacy.hasUUID("Freq") || !frequency.equals(legacy.getUUID("Freq"))) return false;
        var upgrade = new LegacyUpgrade(frequency, origin, legacy);
        if (migrated.contains(upgrade.receipt())) return true;
        if (upgrades == null) return false;
        try {
            publish(upgrade, registries, false);
            return true;
        } catch (IOException | RuntimeException failure) {
            LogUtils.getLogger().error("Retaining legacy factory at {}: upgrade failed", origin, failure);
            return false;
        }
    }

    // Decode off-book: neither a bad last row nor a failed write may expose the first schematic.
    private void publish(LegacyUpgrade upgrade, HolderLookup.Provider registries, boolean replay) throws IOException {
        var staged = new LayoutBook(host, upgrade.frequency(), () -> {});
        try {
            staged.append(upgrade.legacy(), registries, true);
            if (staged.size() == 0) {
                if (replay) throw new IOException("Empty factory upgrade");
                return; // An empty legacy terminal needs no receipt.
            }
            if (!replay) upgrade.commit(upgrades);
            book(upgrade.frequency()).adopt(staged);
            migrated.add(upgrade.receipt());
            setDirty();
        } finally {
            staged.releaseWorlds();
        }
    }

    // Only a receipt loaded from disk proves that the asynchronous SavedData write succeeded.
    // An unreadable record stays in place and prevents overwriting that receipt, not other accounts.
    private FactoryNetworks recover(Path directory, HolderLookup.Provider registries) {
        if (unreadable) return this;
        upgrades = directory.resolve("factory_controller_upgrades");
        if (Files.notExists(upgrades)) return this;
        try (var files = Files.newDirectoryStream(upgrades, "*.dat")) {
            for (Path file : files) {
                try {
                    var upgrade = LegacyUpgrade.read(file);
                    if (migrated.contains(upgrade.receipt())) Files.delete(file);
                    else publish(upgrade, registries, true);
                } catch (IOException | RuntimeException failure) {
                    LogUtils.getLogger().error("Preserving factory upgrade {} for recovery", file, failure);
                }
            }
        } catch (IOException | RuntimeException failure) {
            LogUtils.getLogger().error("Could not scan factory upgrades at {}", upgrades, failure);
        }
        return this;
    }

    @Override public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag networks = new ListTag();
        books.forEach((frequency, book) -> {
            if (book.size() == 0) return;
            CompoundTag entry = new CompoundTag();
            entry.putUUID("Freq", frequency);
            book.write(entry, registries);
            networks.add(entry);
        });
        tag.put("Networks", networks);
        ListTag receipts = new ListTag();
        migrated.forEach(key -> receipts.add(StringTag.valueOf(key)));
        tag.put("Migrated", receipts);
        return tag;
    }

    private static boolean validList(CompoundTag tag, String key, int type) {
        return tag.get(key) instanceof ListTag list && (list.isEmpty() || list.getElementType() == type);
    }

    static FactoryNetworks load(Level host, CompoundTag tag, HolderLookup.Provider registries) {
        if (!validList(tag, "Networks", Tag.TAG_COMPOUND) || !validList(tag, "Migrated", Tag.TAG_STRING))
            throw new IllegalArgumentException("Invalid factory network index");
        FactoryNetworks data = new FactoryNetworks(host);
        for (Tag value : tag.getList("Networks", Tag.TAG_COMPOUND)) {
            CompoundTag entry = (CompoundTag) value;
            if (!entry.hasUUID("Freq") || !validList(entry, "FactoryLayouts", Tag.TAG_COMPOUND)
                    || data.books.containsKey(entry.getUUID("Freq")))
                throw new IllegalArgumentException("Invalid factory network record");
            var book = data.book(entry.getUUID("Freq"));
            book.append(entry, registries, false);
            if (host instanceof ServerLevel && AddonCompatibility.FLUID.installed()) {
                for (int i = 0; i < book.size(); i++) {
                    if (FluidGauges.pausedOutput(book.world(i), item -> true)) {
                        data.pendingBaselines.add(book);
                        break;
                    }
                }
            }
        }
        for (Tag key : tag.getList("Migrated", Tag.TAG_STRING)) data.migrated.add(key.getAsString());
        return data;
    }
}
