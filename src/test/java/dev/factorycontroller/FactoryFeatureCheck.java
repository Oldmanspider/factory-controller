package dev.factorycontroller;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkNetworkHandler.Frequency;
import io.netty.buffer.Unpooled;
import net.createmod.catnip.data.Couple;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

final class FactoryFeatureCheck {
    static FactorySnapshot.Update roundTrip(RegistryAccess registries, FactorySnapshot.Update update) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            FactorySnapshot.Update.CODEC.encode(buf, update);
            assert buf.readableBytes() < 1_000_000;
            var decoded = FactorySnapshot.Update.CODEC.decode(buf);
            assert buf.readableBytes() == 0 && update.equals(decoded) : update + " decoded as " + decoded;
            return decoded;
        } finally { buf.release(); }
    }

    static void registerStates(BlockState gauge, BlockState link) {
        // The isolated fixture registers Create blocks after Minecraft's normal ID allocation pass.
        for (var block : List.of(net.minecraft.world.level.block.Blocks.AIR, net.minecraft.world.level.block.Blocks.STONE,
                net.minecraft.world.level.block.Blocks.BARREL, gauge.getBlock(), link.getBlock())) {
            for (var state : block.getStateDefinition().getPossibleStates()) {
                if (Block.BLOCK_STATE_REGISTRY.getId(state) == -1) Block.BLOCK_STATE_REGISTRY.add(state);
                assert Block.stateById(Block.getId(state)) == state;
            }
        }
    }

    static void run(RegistryAccess registries, BlockState gauge, BlockState link) {
        projections();
        registerStates(gauge, link);
        FactoryLogisticsCheck.wireless(gauge, link);
        var host = new TestHost();
        var frequency = UUID.randomUUID();
        var world = new FactoryWorld(host, frequency);
        var o = BlockPos.ZERO;
        var input = new FactoryPanelPosition(o, PanelSlot.TOP_LEFT);
        var output = new FactoryPanelPosition(o.east(), PanelSlot.BOTTOM_LEFT);
        var receive = o.west();
        var send = o.east(2);
        assert world.setBlock(o, gauge) && world.setBlock(o.east(), gauge);
        assert world.setBlock(receive, link.setValue(RedstoneLinkBlock.RECEIVER, true));
        assert world.setBlock(send, link.setValue(RedstoneLinkBlock.RECEIVER, false));
        assert world.enablePanel(input) && world.enablePanel(output);
        var iron = new ItemStack(Items.IRON_INGOT);
        var gold = new ItemStack(Items.GOLD_INGOT);
        assert !world.configureLink(o, iron, gold);
        assert world.configureLink(receive, iron, gold) && world.configureLink(send, gold, iron);
        var inKey = Couple.create(Frequency.of(iron), Frequency.of(gold));
        var outKey = Couple.create(Frequency.of(gold), Frequency.of(iron));
        var panel = world.panelAt(output);
        assert panel.setFilter(gold.copy());
        panel.upTo = true;
        panel.count = 20;
        world.panelAt(input).targeting.add(output);
        panel.targetedBy.put(input, new FactoryPanelConnection(input, 1));
        for (var pos : List.of(receive, send))
            panel.targetedByLinks.put(pos, new FactoryPanelConnection(new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT), 1));
        var radio = ((FactoryLevel) world.boardAt(o).getLevel()).radio;
        radio.receive(world.boards(), inKey::equals);
        assert panel.redstonePowered && !world.panelAt(input).redstonePowered;
        radio.receive(world.boards(), outKey::equals);
        assert !panel.redstonePowered;
        panel.satisfied = false;
        panel.promisedSatisfied = true;
        assert radio.outputs(world.boards()).isEmpty();
        panel.satisfied = true;
        panel.waitingForNetwork = false;
        assert radio.outputs(world.boards()).equals(Set.of(outKey));
        var real = Create.REDSTONE_LINK_NETWORK_HANDLER;
        real.onLoadWorld(host);
        try {
            var idle = send.east();
            assert world.setBlock(idle, link.setValue(RedstoneLinkBlock.RECEIVER, false));
            assert world.configureLink(idle, gold, iron);
            assert !real.hasAnyLoadedPower(outKey);
            radio.publish(world.boards(), host, BlockPos.ZERO);
            int version = real.globalPowerVersion.get();
            assert radio.powered(send) && real.hasAnyLoadedPower(outKey) && !real.hasAnyLoadedPower(inKey);
            assert !radio.powered(idle) && world.removeBlock(idle);
            radio.publish(world.boards(), host, BlockPos.ZERO);
            assert real.globalPowerVersion.get() == version;
            radio.stop();
            assert !real.hasAnyLoadedPower(outKey) && real.globalPowerVersion.get() != version;
        } finally { real.onUnloadWorld(host); }
        System.out.println("PASS: Create native wireless registration, no duplicate publisher and last-node withdrawal");
        panel.waitingForNetwork = true;
        assert radio.outputs(world.boards()).isEmpty();
        assert !world.running();
        world.start(Level.NETHER, new BlockPos(-30, 31, 99));
        world.tick();
        var full = roundTrip(registries, new FactorySnapshot.Update(7, 21, true, FactorySnapshot.capture(world, true)));
        assert full.view().cells().size() == 4 && full.view().gauges().size() == 2;
        var row = full.view().gauges().stream().filter(g -> g.key().equals(output)).findFirst().orElseThrow();
        assert row.target() == 20 && row.item() == Items.GOLD_INGOT && row.inputs().equals(List.of(input));
        world.tick();
        var status = roundTrip(registries, new FactorySnapshot.Update(7, 21, false,
                SnapshotDelta.between(full.view(), FactorySnapshot.capture(world, false))));
        assert status.merge(null) == null && status.merge(full.view()).cells() == full.view().cells();
        assert status.view().gameTime() == 2 && status.view().running();
        radio.receive(world.boards(), inKey::equals);
        var changed = roundTrip(registries, new FactorySnapshot.Update(7, 21, false,
                SnapshotDelta.between(full.view(), FactorySnapshot.capture(world, false))));
        var updated = changed.merge(full.view());
        assert updated.cells().size() == 4 && changed.view().cells().size() == 1;
        assert updated.cells().stream().anyMatch(c -> c.pos().equals(receive) && c.state().getValue(RedstoneLinkBlock.POWERED));
        assert !world.getBlockState(receive).getValue(RedstoneLinkBlock.POWERED);
        var saved = world.save(registries);
        world.release();
        var restored = new FactoryWorld(host, frequency, saved, registries);
        assert restored.running() && restored.gameTime() == 2;
        var restoredRadio = ((FactoryLevel) restored.boardAt(o).getLevel()).radio;
        restoredRadio.receive(restored.boards(), inKey::equals);
        assert restored.panelAt(output).redstonePowered;
        restored.pause();
        assert !restored.running();
        assert !restoredRadio.powered(receive);
        assert restored.setBlock(receive, restored.getBlockState(receive).cycle(RedstoneLinkBlock.RECEIVER));
        var switched = new FactoryWorld(host, frequency, restored.save(registries), registries);
        assert !switched.getBlockState(receive).getValue(RedstoneLinkBlock.RECEIVER);
        assert switched.panelAt(output).targetedByLinks.containsKey(receive);
        var switchedRadio = ((FactoryLevel) switched.boardAt(o).getLevel()).radio;
        switchedRadio.receive(switched.boards(), inKey::equals);
        assert !switched.panelAt(output).redstonePowered;
        switched.release();
        assert restored.removeBlock(receive) && restored.panelAt(output).targetedByLinks.size() == 1;
        assert restored.removeBlock(o) && restored.panelAt(output).targetedBy.isEmpty();
        assert restored.setBlock(o, gauge) && restored.enablePanel(input);
        assert restored.panelAt(output).targetedBy.isEmpty() && restored.panelAt(input).targeting.isEmpty();
        var reloaded = new FactoryWorld(host, frequency, restored.save(registries), registries);
        assert !reloaded.running() && reloaded.panelAt(output).targetedBy.isEmpty();
        reloaded.start(Level.OVERWORLD, o);
        for (var pos : reloaded.positions()) assert reloaded.removeBlock(pos);
        assert !reloaded.hasBlocks() && !reloaded.running();
        assert reloaded.setBlock(receive, link);
        var untuned = new FactoryWorld(host, frequency, reloaded.save(registries), registries);
        assert untuned.linkPositions().contains(receive);
        untuned.release();
        restored.release();
        reloaded.release();
        var corrupt = saved.copy();
        corrupt.getList("Blocks", Tag.TAG_COMPOUND).getCompound(0).getCompound("State").putString("Name", "minecraft:air");
        try {
            new FactoryWorld(host, frequency, corrupt, registries);
            throw new AssertionError("Silently accepted a missing block");
        } catch (IllegalArgumentException expected) { }
        var disconnected = saved.copy();
        for (var entry : disconnected.getList("Blocks", Tag.TAG_COMPOUND)) {
            var cell = (net.minecraft.nbt.CompoundTag) entry;
            if (cell.getLong("Pos") == receive.asLong()) cell.put("Link", new net.minecraft.nbt.CompoundTag());
        }
        try {
            new FactoryWorld(host, frequency, disconnected, registries);
            throw new AssertionError("Running without a wired radio channel");
        } catch (IllegalArgumentException expected) { }
        System.out.println("PASS: ordered radio channels, separate input/output, preview codec and deltas, pause/resume, no ghost wires");
    }

    // Exercise the GUI transform and actual pointer hit-testing without an OpenGL context.
    private static void projections() {
        var origin = new BlockPos(29999000, 120, -29999000);
        var near = new FactorySnapshot.Cell(origin, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        for (var face : net.minecraft.core.Direction.values()) {
            var behind = new FactorySnapshot.Cell(origin.relative(face.getOpposite()), near.state());
            var rotation = new org.joml.Quaternionf().rotationTo(face.step(), new Vector3f(0, 0, 1));
            var camera = new Matrix4f().translation(150, 90, 0).scale(40, -40, 20).rotate(rotation).translate(-.5f, -.5f, -.5f);
            var hit = PreviewMesh.pick(List.of(behind, near), origin, camera, 150, 90);
            assert hit != null && hit.cell() == near && hit.face() == face : hit;
            assert PreviewMesh.pick(List.of(near), origin, camera, 180, 90) == null;
        }
        System.out.println("PASS: six edit faces, nearest-cell occlusion and misses near the world border");
        for (int turn = 0; turn < 4; turn++) for (int mount = -1; mount <= 1; mount++) {
            float pitch = (float) (Math.PI * mount / 2), yaw = (float) (Math.PI * turn / 2);
            var camera = new Matrix4f().translation(180, 170, 0).scale(80, -80, 80).rotateX(-pitch).rotateY(-yaw);
            for (var slot : PanelSlot.values()) {
                var center = new Vector3f(.25f - .5f * slot.xOffset, .5f * slot.yOffset - .25f, -.36f).rotateX(pitch).rotateY(yaw);
                var marker = new FactoryPreview.Marker(null, 0);
                marker.project(new PreviewMesh.Face(center, yaw, pitch, Items.STONE, true), camera);
                int x = 180 + (slot.xOffset == 1 ? -20 : 20), y = 170 + (slot.yOffset == 1 ? -20 : 20);
                assert marker.hit(x, y) && marker.hit(x + 18, y - 18);
                assert !marker.hit(x + 21, y) && !marker.hit(x, y + 21);
            }
        }
        System.out.println("PASS: preview picking for 12 mount orientations and all four slots");
    }
}
