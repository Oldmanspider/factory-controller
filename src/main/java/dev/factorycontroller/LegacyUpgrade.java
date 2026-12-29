package dev.factorycontroller;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import com.google.common.hash.Hashing;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

/** One durable handoff per old block. Never serialize unrelated transactions to upgrade a terminal. */
record LegacyUpgrade(UUID frequency, String origin, CompoundTag legacy) {
    String receipt() { return frequency + "/" + origin; }

    private Path path(Path directory) {
        // Dimension names can contain slashes and colons. Only the existing receipt is significant.
        return directory.resolve(Hashing.sha256().hashString(receipt(), StandardCharsets.UTF_8) + ".dat");
    }

    void commit(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path target = path(directory);
        if (!Files.notExists(target)) throw new IOException("Unrecovered factory upgrade: " + target);
        var record = new CompoundTag();
        record.putString("Origin", origin);
        record.put("Legacy", legacy);
        Path temp = Files.createTempFile(directory, "upgrade-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE);
                 var out = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))) {
                NbtIo.writeUnnamedTag(record, out);
                out.flush();
                channel.force(true);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(temp);
            throw failure;
        }
    }

    static LegacyUpgrade read(Path file) throws IOException {
        var tag = NbtIo.read(file);
        if (tag == null || tag.getString("Origin").isEmpty()
                || !(tag.get("Legacy") instanceof CompoundTag legacy) || !legacy.hasUUID("Freq"))
            throw new IOException("Invalid factory upgrade");
        var upgrade = new LegacyUpgrade(legacy.getUUID("Freq"), tag.getString("Origin"), legacy);
        if (!file.equals(upgrade.path(file.getParent()))) throw new IOException("Factory upgrade receipt mismatch");
        return upgrade;
    }
}
