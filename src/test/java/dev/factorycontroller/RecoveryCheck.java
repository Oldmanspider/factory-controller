package dev.factorycontroller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.neoforged.neoforge.common.IOUtilities;

/** Exercise the real save factory across both orderings of chunk and network saves. */
final class RecoveryCheck {
    static void run(RegistryAccess registries, Item schematic) throws Exception {
        var host = new TestHost();
        Path directory = Files.createTempDirectory(Path.of("."), "recovery-");
        Path journal = directory.resolve("factory_controller_upgrades");
        String index = "factory_controller_networks";
        var factory = FactoryNetworks.factory(host, directory, registries);
        var data = factory.constructor().get();
        var terminal = new FactoryControllerBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
        UUID frequency = terminal.frequency();
        String origin = "minecraft:overworld/0";
        var old = new CompoundTag();
        old.putUUID("Freq", frequency);
        var rows = new ListTag();
        var row = new CompoundTag();
        row.putString("Name", "original");
        row.put("Item", new ItemStack(schematic).save(registries));
        rows.add(row);
        old.put("FactoryLayouts", rows);

        // Even a valid prefix must remain inaccessible if the next item cannot be decoded.
        var broken = old.copy();
        var invalid = row.copy();
        invalid.putString("Item", "not a stack");
        broken.getList("FactoryLayouts", Tag.TAG_COMPOUND).add(invalid);
        terminal.read(broken, registries, false);
        terminal.migrate(data, origin, registries);
        var book = data.book(frequency);
        assert !terminal.mayRemove() && book.size() == 0 && !data.isDirty();
        assert broken.get("FactoryLayouts").equals(terminal.saveCustomOnly(registries).get("FactoryLayouts"));
        assert Files.notExists(journal);
        var unbound = old.copy();
        unbound.remove("Freq");
        terminal.read(unbound, registries, false);
        terminal.migrate(data, origin, registries);
        assert !terminal.mayRemove() && !terminal.saveCustomOnly(registries).contains("Freq");

        Files.createFile(journal); // Deterministic I/O failure, even when running with write privileges.
        terminal.read(old, registries, false);
        terminal.migrate(data, origin, registries);
        assert !terminal.mayRemove() && book.size() == 0 && !data.isDirty();
        assert rows.equals(terminal.saveCustomOnly(registries).get("FactoryLayouts"));
        var packet = new CompoundTag();
        terminal.write(packet, registries, true);
        assert packet.getUUID("Freq").equals(frequency) && !packet.contains("FactoryLayouts");
        Files.delete(journal);

        UUID unrelated = UUID.randomUUID();
        var draft = new LayoutBook.Layout();
        draft.setStackInSlot(0, new ItemStack(schematic));
        data.book(unrelated).keep(draft);
        terminal.migrate(data, origin, registries);
        assert terminal.mayRemove() && book.size() == 1 && !terminal.saveCustomOnly(registries).contains("FactoryLayouts");
        assert Files.notExists(directory.resolve(index + ".dat"));
        Path record;
        try (var paths = Files.list(journal)) {
            record = paths.findFirst().orElseThrow();
        }
        assert LegacyUpgrade.read(record).legacy().equals(old);
        data.stop(); // Simulate a crash before the first world save. No BE needs to load for replay.

        var storage = new DimensionDataStorage(directory.toFile(), null, registries);
        data = storage.computeIfAbsent(factory, index);
        assert data.isDirty() && data.book(unrelated).size() == 0;
        book = data.book(frequency);
        assert book.size() == 1 && book.entries().getFirst().extractItem(0, 1, false).is(schematic);
        terminal.read(old, registries, false);
        terminal.migrate(data, origin, registries);
        assert terminal.mayRemove() && book.size() == 1 && book.entries().getFirst().getStackInSlot(0).isEmpty();
        storage.save();
        IOUtilities.waitUntilIOWorkerComplete();
        assert Files.exists(record);
        data.stop();

        // Main file saved first: the stale chunk and stale journal cannot repopulate the empty slot.
        data = new DimensionDataStorage(directory.toFile(), null, registries).computeIfAbsent(factory, index);
        assert Files.notExists(record);
        terminal.read(old, registries, false);
        terminal.migrate(data, origin, registries);
        book = data.book(frequency);
        assert terminal.mayRemove() && book.size() == 1 && book.entries().getFirst().getStackInSlot(0).isEmpty();
        data.stop();
        System.out.println("PASS: failed handoff isolation, journal-only recovery, durable receipt and no double refund");
    }
}
