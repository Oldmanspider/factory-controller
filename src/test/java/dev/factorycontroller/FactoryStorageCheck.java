package dev.factorycontroller;

import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

final class FactoryStorageCheck {
    private static void reject(TestHost host, UUID freq, RegistryAccess registries, CompoundTag tag, String reason) {
        var original = tag.copy();
        try {
            new FactoryWorld(host, freq, tag, registries).release();
            throw new AssertionError(reason);
        } catch (IllegalArgumentException expected) {
            assert tag.equals(original) : "Failed restore changed its source";
        }
    }

    static void run(RegistryAccess registries, BlockState gauge, BlockState radio) {
        var host = new TestHost();
        var freq = UUID.randomUUID();
        candidateIndex(host, freq, registries, gauge, radio);
        var old = new FactoryWorld(host,freq);
        for (int x = -16; x < 16; x++) for (int z = 0; z < 16; z++)
            assert old.setBlock(new BlockPos(x,0,z),Blocks.STONE.defaultBlockState());
        var pos = BlockPos.ZERO;
        assert old.setBlock(pos.above(),gauge) && old.setBlock(pos.below(),radio);
        var before = old.terrain();
        var copy = old.copyForEdit(registries);
        assert copy.terrain().get(pos) == before.get(pos) && copy.boardAt(pos.above()) != old.boardAt(pos.above());
        assert copy.removeBlock(pos) && copy.terrain().get(pos) != before.get(pos);
        assert copy.terrain().get(pos.west(16)) == before.get(pos.west(16));
        assert old.getBlockState(pos).is(Blocks.STONE) && copy.positionsView().size() == 513;
        var disk = copy.save(registries);
        old.release(); copy.release();
        var back = new FactoryWorld(host,freq,disk,registries);
        assert back.positionsView().size() == 513 && back.getBlockState(pos).isAir();
        assert back.linkPositions().size() == 1 && back.boardAt(pos.above()) != null;
        assert !back.fits(pos.east(112)) && back.fits(pos.east(111));
        // Decoded axis counts must still shrink when the last cell on the outer plane goes away.
        for (int z = 0; z < 16; z++) assert back.removeBlock(new BlockPos(-16, 0, z));
        assert back.fits(pos.east(112)) && !back.fits(pos.east(113));
        assert back.positionsView().size() == 497 && back.geometryVersion() == 529;
        back.release();
        var list = disk.getList("Sections",Tag.TAG_COMPOUND);
        assert list.size() == 2;
        var truncated = disk.copy();
        truncated.getList("Sections",Tag.TAG_COMPOUND).remove(1);
        reject(host, freq, registries, truncated, "Missing section");
        var wrongCount = disk.copy();
        wrongCount.putInt("ReceiptCount", 514);
        reject(host, freq, registries, wrongCount, "More receipts than blocks");
        var badState = disk.copy();
        var properties = new CompoundTag();
        properties.putString("unknown_property", "silently ignored by vanilla");
        badState.getList("Sections", Tag.TAG_COMPOUND).getCompound(0).getList("Palette", Tag.TAG_COMPOUND)
                .getCompound(0).put("Properties", properties);
        reject(host, freq, registries, badState, "Non-canonical terrain state");
        var outside = disk.copy();
        outside.getList("Sections", Tag.TAG_COMPOUND).getCompound(0).putLong("Origin", pos.east(128).asLong());
        reject(host, freq, registries, outside, "Terrain exceeds 128 blocks");
        var overlap = disk.copy();
        for (var raw : overlap.getList("Sections", Tag.TAG_COMPOUND)) {
            var page = (CompoundTag) raw;
            if (page.getLong("Origin") != pos.asLong()) continue;
            var ids = page.getIntArray("Ids");
            ids[SectionCells.index(pos.above())] = ids[SectionCells.index(pos.east())];
            ids[SectionCells.index(pos.east())] = 0; // Preserve the advertised cell count.
            page.putIntArray("Ids", ids);
        }
        reject(host, freq, registries, overlap, "Terrain overlaps a gauge");
        list.add(list.getCompound(0).copy());
        reject(host, freq, registries, disk, "Duplicate section");
        System.out.println("PASS: shared grid, independent native devices, compact restore, negative limits and duplicate pages");
    }

    private static void candidateIndex(TestHost host, UUID freq, RegistryAccess registries, BlockState gauge, BlockState radio) {
        var source = new FactoryBlockMap();
        var a = new BlockPos(-1, 15, -1); // final bit of a section
        var b = a.west();
        var c = a.east();
        var barrel = Blocks.BARREL.defaultBlockState();
        source.put(a, barrel);
        source.put(b, barrel);
        source.put(c, Blocks.STONE.defaultBlockState());
        var edited = new FactoryBlockMap();
        edited.shareTerrainFrom(source);
        edited.put(a, gauge);
        edited.put(b, radio);
        edited.put(c, barrel);
        var seen = new java.util.HashMap<BlockPos, BlockState>();
        edited.forEachCandidate(seen::put);
        assert seen.equals(java.util.Map.of(c, barrel));
        seen.clear();
        source.forEachCandidate(seen::put);
        assert seen.equals(java.util.Map.of(a, barrel, b, barrel));
        var data = new CompoundTag();
        data.putInt("CellCount", source.size());
        data.put("Sections", source.saveSections());
        var owner = new FactoryWorld(host, freq);
        var local = new FactoryLevel(host, owner);
        local.grid.restoreTerrain(local, data, registries);
        var restored = new java.util.HashMap<BlockPos, BlockState>();
        local.grid.forEachCandidate(restored::put);
        assert restored.equals(seen);
        local.grid.remove(a);
        local.grid.put(b, Blocks.STONE.defaultBlockState());
        local.grid.forEachCandidate((pos, state) -> { throw new AssertionError("Stale ticker candidate at " + pos); });
        local.close();
        owner.release();
    }
}
