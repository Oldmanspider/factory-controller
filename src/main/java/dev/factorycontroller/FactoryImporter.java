package dev.factorycontroller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;

import com.simibubi.create.AllDataComponents;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.schematics.SchematicItem;
import com.simibubi.create.foundation.utility.CreateLang;
import com.simibubi.create.foundation.utility.CreatePaths;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounterException;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.StringUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** An explicit, server-thread operation. Never used for slot validation, placement or item creation. */
final class FactoryImporter extends FactoryWork.Job {
    // Protocol ceilings, independent of the server's admission policy and the palette size.
    static final int MAX_SIDE = 128, MAX_VOLUME = MAX_SIDE * MAX_SIDE * MAX_SIDE, MAX_BLOCKS = MAX_VOLUME;
    static final int MAX_PANELS = 4096, MAX_LINKS = 512;
    static final int MAX_FILE_BYTES = 32 << 20, MAX_NBT_BYTES = 128 << 20;

    record Result(FactoryWorld world, String error, int blocks, int panels, int links) {
        private static Result failure(String error) { return new Result(null, error, 0, 0, 0); }
    }

    // Borrow the game's IO executor for bytes and raw tags only. No registry, world, stack or
    // player escapes the server thread. Bound concurrent inflations even across frequencies.
    private static final Semaphore reads = new Semaphore(2);
    private record Source(Path uploads, String owner, String file) {
        SchematicReader read() {
            try {
                byte[] bytes = readUpload(uploads, owner, file);
                try { return SchematicReader.read(bytes); }
                catch (IOException malformed) { throw new Rejected("invalid"); }
            } catch (IOException | SecurityException unavailable) { throw new Rejected("unavailable"); }
        }
    }

    private static Source source(ItemStack paper, String player, Path uploads) {
        if (paper.isEmpty() || !(paper.getItem() instanceof SchematicItem)) throw new Rejected("missing");
        String owner = paper.get(AllDataComponents.SCHEMATIC_OWNER);
        String file = paper.get(AllDataComponents.SCHEMATIC_FILE);
        if (file == null || owner == null) throw new Rejected("missing");
        if (!owner.equals(player)) throw new Rejected("owner");
        return new Source(uploads, owner, file);
    }

    static FactoryImporter start(ServerPlayer actor, UUID frequency, ItemStack paper) {
        if (!actor.server.isSameThread()) throw new IllegalStateException();
        var host = actor.server.overworld();
        var job = new FactoryImporter(new FactoryWorld(host, frequency), host.registryAccess());
        try {
            var source = source(paper, actor.getGameProfile().getName(), CreatePaths.UPLOADED_SCHEMATICS_DIR);
            if (!reads.tryAcquire()) throw new Rejected("cooldown");
            try {
                job.input = CompletableFuture.supplyAsync(() -> {
                    try { return source.read(); }
                    finally { reads.release(); }
                }, net.minecraft.Util.ioPool());
            } catch (RuntimeException failure) { reads.release(); throw failure; }
        } catch (RuntimeException failure) { job.reject(failure); }
        return job;
    }

    // The production entry point supplies all three from the server, never an action packet.
    static Result load(Level host, UUID frequency, ItemStack paper, String player,
                       HolderLookup.Provider registries, Path uploads) {
        try (var job = new FactoryImporter(new FactoryWorld(host, frequency), registries)) {
            try {
                job.begin(source(paper, player, uploads).read());
                while (!job.buildBatch()) { /* synchronous entry for offline checks */ }
                job.done = true;
                return job.take();
            } catch (RuntimeException failure) { job.reject(failure); return Result.failure(job.error); }
        }
    }

    private static byte[] readUpload(Path uploads, String owner, String file) throws IOException {
        // A Create schematic is a reference, not a capability to read another player's directory.
        require(owner.matches("[A-Za-z0-9_]{1,16}") && file.length() > 4 && file.length() <= 255
                && file.endsWith(".nbt") && file.chars().noneMatch(c -> c < 32 || c == '/' || c == '\\' || c == ':'));
        Path root = uploads.toAbsolutePath().normalize();
        Path directory = root.resolve(owner);
        Path source = directory.resolve(file);
        require(source.getParent().equals(directory) && source.getFileName().toString().equals(file));
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                || !source.toRealPath().equals(source)) throw new Rejected("unavailable");
        long size = Files.size(source);
        limit(size <= MAX_FILE_BYTES);
        try (var in = Files.newInputStream(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = new byte[(int) size];
            if (in.readNBytes(bytes, 0, bytes.length) != bytes.length) throw new Rejected("unavailable");
            if (in.read() != -1) throw new Rejected(size == MAX_FILE_BYTES ? "limit" : "unavailable");
            return bytes;
        }
    }

    private final FactoryWorld world;
    private final HolderLookup.Provider registries;
    private final Map<FactoryPanelPosition, Wiring> panels = new HashMap<>();
    private final Map<FactoryPanelPosition, Wiring> templates = new HashMap<>();
    private final Map<BlockPos, CompoundTag> templateData = new HashMap<>();
    private final Map<BlockPos, Set<FactoryPanelPosition>> links = new HashMap<>();
    private final int blockLimit = Math.min(MAX_BLOCKS, FactoryLimits.blocks());
    private final int panelLimit = Math.min(MAX_PANELS, FactoryLimits.panels());
    private final int linkLimit = Math.min(MAX_LINKS, FactoryLimits.links());
    private BlockPos origin;
    private CompletableFuture<SchematicReader> input;
    private SchematicReader root;
    private BlockState[] states, placement;
    private int paletteCursor, cursor, count;
    private boolean transferred;
    private final long rules = VirtualTickers.rulesVersion();
    private FactoryMaterials.Scan scan;

    FactoryImporter(FactoryWorld world, HolderLookup.Provider registries) {
        if (world.published() || world.running() || world.hasBlocks()) throw new IllegalArgumentException("Not an empty draft");
        this.world = world;
        this.registries = registries;
    }

    private void reject(Throwable failure) {
        error = failure instanceof NbtAccounterException ? "limit"
                : failure instanceof Rejected || failure instanceof AddonPanels.Unsupported ? failure.getMessage() : "invalid";
        close();
    }

    @Override void dispose() {
        // Don't cancel an IO future before its finally can return the read permit.
        input = null;
        root = null;
        if (!transferred && !world.isClosed()) world.release();
    }

    boolean current() { return !world.isClosed() && rules == VirtualTickers.rulesVersion(); }
    boolean waiting() { return input != null && !input.isDone(); }
    @Override int percent() {
        if (scan != null) return 50 + scan.percent() / 2;
        return root == null ? 0 : 1 + 48 * cursor / Math.max(1, root.count());
    }
    @Override boolean step() {
        if (!current()) { reject(new Rejected("changed")); return true; }
        if (scan != null) {
            scan.runBatch();
            error = scan.error;
            return scan.done;
        }
        try {
            if (input != null) {
                if (waiting()) return false;
                begin(input.join());
                input = null;
            }
            if (buildBatch()) {
                root = null;
                states = placement = null;
                if (!AddonPanels.canPublish(world)) throw new Rejected("addon_unavailable");
                scan = world.scan(false);
            }
            return false;
        } catch (java.util.concurrent.CompletionException failure) { reject(failure.getCause()); }
        catch (RuntimeException failure) { reject(failure); }
        return true;
    }

    FactoryMaterials.Scan pricing() { return scan; }
    Result take() {
        if (!done || transferred || !current() || !error.isEmpty()) throw new IllegalStateException();
        transferred = true;
        return new Result(world, "", count, panels.size() + templates.size(), links.size());
    }

    void begin(SchematicReader data) {
        root = data;
        states = new BlockState[root.palette().size()];
        placement = new BlockState[states.length];
    }

    // Read the Create/vanilla single-palette structure directly. Never call placeInWorld or load a supplied BE.
    private boolean buildBatch() {
        ListTag palette = root.palette();
        var blocks = registries.lookupOrThrow(Registries.BLOCK);
        int left = FactoryWork.BATCH;
        while (paletteCursor < states.length && left > 0) {
            int i = paletteCursor++;
            left--;
            CompoundTag entry = palette.getCompound(i);
            limit(entry.sizeInBytes() <= 4096);
            require(entry.contains("Name", Tag.TAG_STRING));
            var id = ResourceLocation.parse(entry.getString("Name"));
            require(BuiltInRegistries.BLOCK.containsKey(id));
            states[i] = NbtUtils.readBlockState(blocks, entry);
            FactoryRadio.validateMode(states[i], entry);
        }
        while (cursor < root.count() && left-- > 0) {
            int i = cursor++;
            int index = root.state(i);
            BlockState state = states[index];
            if (state.isAir() || state.is(Blocks.STRUCTURE_VOID)) continue;
            boolean board = state.getBlock() instanceof FactoryPanelBlock;
            boolean link = state.getBlock() instanceof RedstoneLinkBlock;
            // A fresh destination has identical context for every occurrence of this palette entry.
            if (placement[index] == null) placement[index] = VirtualSchematic.placementState(state);
            state = placement[index];
            if (state.isAir()) continue;
            if (link) require(state.getValue(RedstoneLinkBlock.RECEIVER) == states[index].getValue(RedstoneLinkBlock.RECEIVER));
            limit(++count <= blockLimit);
            BlockPos pos = root.position(i);
            if (board) {
                limit(panels.size() < panelLimit); // Every accepted board has at least one slot.
                state = state.setValue(FactoryPanelBlock.POWERED, false);
            }
            if (link) {
                limit(links.size() < linkLimit);
                state = state.setValue(RedstoneLinkBlock.POWERED, false);
            }
            if (Templates.block(state)) state = state.setValue(FactoryPanelBlock.POWERED, false);
            require(world.setBlock(pos, state));
            // A supplied id must describe the actual local entity, never select its factory.
            if (board || link || Templates.block(state)) {
                var data = root.data(i);
                if (data.contains("id")) require(data.getString("id").equals(world.deviceType(pos).toString()));
            }
            if (board) readBoard(pos, root.data(i));
            if (Templates.block(state)) readTemplate(pos, root.data(i));
            if (link) readLink(pos, root.data(i));
        }
        if (cursor != root.count()) return false;
        if (count == 0) throw new Rejected("empty");
        connect();
        connectTemplates();
        require(GaugeEditor.reindex(world).isEmpty());
        // Improve clears demand mode on a disconnected panel. Check only after rebuilding local edges.
        for (var board : world.boards()) AddonPanels.check(board);
        return true;
    }

    private void readOrigin(CompoundTag source) {
        if (!source.contains("ExportOrigin")) return;
        // Create Schematic Fix, per board. Validate against every origin already observed.
        int[] xyz = source.getIntArray("ExportOrigin");
        require(xyz.length == 3);
        recordOrigin(new BlockPos(xyz[0], xyz[1], xyz[2]));
    }

    private static String recipeAddress(CompoundTag raw) {
        require(!raw.contains("RecipeAddress") || raw.contains("RecipeAddress", Tag.TAG_STRING));
        String address = raw.getString("RecipeAddress");
        require(address.length() <= 25 && address.equals(StringUtil.filterText(address)));
        return address;
    }

    private void readTemplate(BlockPos pos, CompoundTag source) {
        var board = world.templateAt(pos);
        readOrigin(source);
        var clean = new CompoundTag();
        for (var slot : PanelSlot.values()) {
            String name = slot.getSerializedName();
            if (!source.contains(name)) continue;
            var raw = source.getCompound(name);
            limit(templates.size() + panels.size() < panelLimit && raw.sizeInBytes() <= 128 * 1024);
            require(!raw.isEmpty() && raw.contains("Filter", Tag.TAG_COMPOUND));
            var data = new CompoundTag();
            data.put("Filter", item(raw.getCompound("Filter")).saveOptional(registries));
            data.putInt("RecipeOutput", integer(raw, "RecipeOutput", 1, 1, 64));
            data.putString("RecipeAddress", recipeAddress(raw));
            require(!raw.contains("DemandMode") || raw.contains("DemandMode", Tag.TAG_BYTE) && (raw.getByte("DemandMode") & ~1) == 0);
            data.putBoolean("DemandMode", raw.getBoolean("DemandMode"));
            data.put("Craft", net.createmod.catnip.nbt.NBTHelper.writeItemList(craft(raw), registries));
            data.put("TargetedBy", new ListTag());
            data.put("Targeting", new ListTag());
            clean.put(name, data);
            // Improve reads its own TemplatePanelConnection, not the Deployer-extended codec.
            for (Tag edge : entries(raw, "TargetedBy", 9))
                if (((CompoundTag) edge).contains("deployer$path")) throw new AddonPanels.Unsupported("addon_extra");
            templates.put(new FactoryPanelPosition(pos, slot), new Wiring(connections(raw, "TargetedBy", 9), List.of(), positions(raw, "Targeting")));
        }
        require(!clean.isEmpty());
        templateData.put(pos, clean);
        board.read(clean, world.frequency(), registries);
        var safe = VirtualSchematic.prepare(board.entity);
        require(safe != null);
        for (String name : clean.getAllKeys()) {
            var slot = safe.getCompound(name);
            require(slot.getCompound("Filter").equals(clean.getCompound(name).getCompound("Filter")) && slot.contains("RecipeOutput"));
        }
    }

    private void connectTemplates() {
        if (templates.isEmpty()) return;
        limit(panels.size() + templates.size() <= panelLimit);
        if (origin == null) {
            // Factory ingredients don't store reverse template links. Only infer from a verifiable
            // template-to-template edge; a single unmatched factory endpoint is not an anchor.
            var witness = templates.entrySet().stream().filter(e -> !e.getValue().outputs().isEmpty()).findFirst();
            if (witness.isPresent()) {
                var node = witness.get();
                var target = node.getValue().outputs().iterator().next();
                BlockPos candidate = null;
                for (var entry : templates.entrySet()) {
                    if (entry.getKey().slot() != target.slot()) continue;
                    var offset = target.pos().subtract(entry.getKey().pos());
                    var ref = new FactoryPanelPosition(node.getKey().pos().offset(offset), node.getKey().slot());
                    if (entry.getValue().inputs().stream().noneMatch(edge -> edge.from.equals(ref))) continue;
                    require(candidate == null);
                    candidate = offset;
                }
                require(candidate != null);
                recordOrigin(candidate);
            }
        }
        for (var entry : templates.entrySet()) {
            var here = entry.getKey();
            var seen = new java.util.HashSet<FactoryPanelPosition>();
            for (var edge : entry.getValue().inputs()) {
                var from = local(edge.from);
                require(!here.equals(from) && seen.add(from) && compatible(here.pos(), from.pos(), false));
                var peer = templates.get(from);
                require(peer != null ? peer.outputs().contains(absolute(here))
                        && !world.templateAt(from.pos()).slots.get(from.slot()).getFilter().isEmpty()
                        : panels.containsKey(from) && !world.panelAt(from).getFilter().isEmpty());
            }
            for (var reference : entry.getValue().outputs()) {
                var to = local(reference);
                require(templates.containsKey(to) && templates.get(to).inputs().stream().anyMatch(e -> e.from.equals(absolute(here))));
            }
        }
        for (var board : world.templates()) {
            var data = templateData.get(board.entity.getBlockPos());
            for (var slot : PanelSlot.values()) {
                var wires = templates.get(new FactoryPanelPosition(board.entity.getBlockPos(), slot));
                if (wires == null) continue;
                var tag = data.getCompound(slot.getSerializedName());
                var inputs = wires.inputs();
                for (var edge : inputs) edge.from = local(edge.from);
                tag.put("TargetedBy", FactoryPanelConnection.CODEC.listOf().encodeStart(NbtOps.INSTANCE, inputs).getOrThrow());
                tag.put("Targeting", FactoryPanelPosition.CODEC.listOf().encodeStart(NbtOps.INSTANCE, wires.outputs().stream().map(this::local).toList()).getOrThrow());
            }
            board.read(data, world.frequency(), registries);
        }
        require(TemplateEdit.validChains(world));
    }

    private void readBoard(BlockPos pos, CompoundTag source) {
        AddonPanels.validateBoard(source);
        readOrigin(source);
        var board = world.boardAt(pos);
        require(board != null);
        var extensions = new CompoundTag();
        // A restocker depends on a physical packager. Keep its mode so the virtual engine skips it.
        require(!source.contains("Restocker") || source.contains("Restocker", Tag.TAG_BYTE));
        board.restocker = source.getBoolean("Restocker");
        int before = panels.size();
        for (PanelSlot slot : PanelSlot.values()) {
            String key = CreateLang.asId(slot.name());
            if (!source.contains(key)) continue;
            CompoundTag raw = source.getCompound(key);
            require(!raw.isEmpty());
            limit(panels.size() < panelLimit && raw.sizeInBytes() <= 128 * 1024);
            // Only configuration crosses this boundary. No Freq, promises, timers, redstone or inventory reports.
            var extra = new CompoundTag();
            AddonPanels.importSlot(raw, extra);
            boolean fluid = extra.contains("CFLGaugeType");
            if (fluid && !FluidGauges.usable(extra)) throw FluidGauges.unsupported();
            if (!extra.isEmpty()) extensions.put(key, extra);
            var panel = board.panels.get(slot);
            require(!raw.contains("Filter") || raw.contains("Filter", Tag.TAG_COMPOUND));
            panel.active = true;
            // The native gauge host needs its type before reading a proxy. The validated pair is
            // merged below, after Create has accepted the fresh board via its safe writer.
            require(panel.setFilter(fluid ? ItemStack.EMPTY : item(raw.getCompound("Filter"))));
            require(!raw.contains("UpTo") || raw.contains("UpTo", Tag.TAG_BYTE));
            panel.upTo = raw.getBoolean("UpTo");
            panel.count = integer(raw, "FilterAmount", 0, 0, fluid ? FluidSettings.MAX : 100);
            panel.recipeOutput = integer(raw, "RecipeOutput", 1, 1, fluid ? FluidSettings.MAX : 64);
            panel.promiseClearingInterval = integer(raw, "PromiseClearingInterval", -1, -1, 30);
            panel.recipeAddress = recipeAddress(raw);
            panel.activeCraftingArrangement = craft(raw, AddonPanels.width(extra));
            panels.put(new FactoryPanelPosition(pos, slot), new Wiring(connections(raw, "TargetedBy", 9, fluid ? FluidSettings.MAX : 64),
                    connections(raw, "TargetedByLinks", MAX_LINKS), positions(raw, "Targeting")));
        }
        require(panels.size() > before);
        var clean = VirtualSchematic.prepare(board);
        require(clean != null);
        clean.merge(extensions); // Only the validated optional mode; no raw external tags.
        world.restoreBoard(pos, clean, registries); // FactoryLevel restores native slots and binds all four to this book.
        for (var panel : board.panels.values()) if (panel.isActive() && FluidGauges.fluid(panel)) {
            var inputs = panels.get(panel.getPanelPosition()).inputs();
            int max = panel.getFilter().isEmpty() ? 64 : FluidGauges.batchLimit(panel);
            require(panel.recipeOutput <= max && inputs.stream().allMatch(edge -> edge.amount <= max));
        }
    }

    private void readLink(BlockPos pos, CompoundTag raw) {
        if (raw.contains("LastKnownPosition", Tag.TAG_LONG))
            recordOrigin(BlockPos.of(raw.getLong("LastKnownPosition")).subtract(pos));
        links.put(pos, positions(raw, "LinkedGauges"));
        require(world.configureLink(pos, channel(raw, "FrequencyFirst"), channel(raw, "FrequencyLast")));
    }

    private ItemStack channel(CompoundTag parent, String key) {
        // Frequency.of only compares item and dye. Do not decode a channel item's other components.
        require(parent.contains(key, Tag.TAG_COMPOUND));
        CompoundTag raw = parent.getCompound(key);
        if (raw.isEmpty()) return ItemStack.EMPTY;
        if (AddonPanels.carrier(raw)) throw new Rejected("addon_fluid");
        CompoundTag channel = new CompoundTag();
        channel.putString("id", raw.getString("id"));
        channel.putInt("count", 1);
        Tag dye = raw.getCompound("components").get("minecraft:dyed_color");
        if (dye != null) {
            CompoundTag patch = new CompoundTag();
            patch.put("minecraft:dyed_color", dye);
            channel.put("components", patch);
        }
        return item(channel);
    }

    private List<ItemStack> craft(CompoundTag raw) { return craft(raw, 0); }

    private List<ItemStack> craft(CompoundTag raw, int width) {
        var cells = entries(raw, "Craft", PanelForm.MAX_CELLS);
        require(ExtraGrid.valid(cells.size(), width));
        var result = new ArrayList<ItemStack>(cells.size());
        for (Tag cell : cells) result.add(item((CompoundTag) cell));
        return result;
    }

    private ItemStack item(CompoundTag data) {
        limit(data.sizeInBytes() <= FilterSample.MAX_BYTES);
        return FilterSample.decode(data, registries);
    }

    private record Wiring(List<FactoryPanelConnection> inputs, List<FactoryPanelConnection> wireless,
                          Set<FactoryPanelPosition> outputs) { }

    private static List<FactoryPanelConnection> connections(CompoundTag tag, String key, int maximum) {
        return connections(tag, key, maximum, 64);
    }

    private static List<FactoryPanelConnection> connections(CompoundTag tag, String key, int maximum, int maxAmount) {
        ListTag list = entries(tag, key, maximum);
        var edges = new ArrayList<FactoryPanelConnection>(list.size());
        for (Tag value : list) {
            CompoundTag entry = (CompoundTag) value;
            var edge = BoardData.connection(entry, key.equals("TargetedByLinks"));
            require(edge.amount >= 1 && edge.amount <= maxAmount && edge.arrowBendMode >= -1 && edge.arrowBendMode <= 3);
            edges.add(edge);
        }
        return edges;
    }

    private static Set<FactoryPanelPosition> positions(CompoundTag tag, String key) {
        ListTag list = entries(tag, key, MAX_PANELS);
        var result = Set.copyOf(FactoryPanelPosition.CODEC.listOf().parse(NbtOps.INSTANCE, list).getOrThrow());
        require(result.size() == list.size());
        return result;
    }

    private void recordOrigin(BlockPos value) {
        require(Level.isInSpawnableBounds(value) && (origin == null || origin.equals(value)));
        origin = value;
    }

    private void connect() {
        boolean anchored = origin != null;
        // Vanilla fillFromWorld saves relative block positions but absolute graph endpoints, with no BE xyz.
        // In a complete graph the set of local consumers and the set of referenced consumers differ by a
        // single translation. Lexicographic minima commute with translation even for cycles and tied slots.
        // This is only a candidate: validate both directions of every edge before handing the world out.
        if (origin == null) {
            var first = panels.entrySet().stream().filter(e -> !e.getValue().inputs().isEmpty())
                    .map(e -> e.getKey().pos()).min(BlockPos::compareTo);
            var target = panels.values().stream().flatMap(w -> w.outputs().stream())
                    .map(FactoryPanelPosition::pos).min(BlockPos::compareTo);
            require(first.isPresent() == target.isPresent());
            if (first.isPresent()) recordOrigin(target.get().subtract(first.get()));
        }
        if (origin == null) {
            var first = panels.entrySet().stream().filter(e -> !e.getValue().wireless().isEmpty())
                    .map(e -> e.getKey().pos()).min(BlockPos::compareTo);
            var target = links.values().stream().flatMap(Set::stream).map(FactoryPanelPosition::pos).min(BlockPos::compareTo);
            require(first.isPresent() == target.isPresent());
            if (first.isPresent()) recordOrigin(target.get().subtract(first.get()));
        }
        // Consume the freshly decoded edges only after every reverse reference has been checked
        // in its original coordinate space. Reconstructing edges would discard Deployer's fields.
        for (var entry : panels.entrySet()) {
            for (var target : entry.getValue().outputs()) {
                var consumer = panels.get(local(target));
                require(consumer != null && consumer.inputs().stream().anyMatch(e -> e.from.equals(absolute(entry.getKey()))));
            }
        }
        for (var entry : panels.entrySet()) {
            FactoryPanelPosition here = entry.getKey();
            var panel = world.panelAt(here);
            require(panel != null && world.frequency().equals(panel.network));
            for (FactoryPanelConnection edge : entry.getValue().inputs()) {
                FactoryPanelPosition from = local(edge.from);
                require(!from.equals(here) && panels.containsKey(from) && compatible(here.pos(), from.pos(), false));
                var source = world.panelAt(from);
                require(source != null && !source.panelBE().restocker && !panel.panelBE().restocker);
                // Create may notify only the consumer when connecting two boards. An independent origin
                // lets us rebuild missing reverse indexes without guessing which source was intended.
                require(anchored || panels.get(from).outputs().contains(absolute(here)));
                edge.from = from;
                require(panel.targetedBy.put(from, edge) == null);
                source.targeting.add(here);
            }
            for (FactoryPanelConnection edge : entry.getValue().wireless()) {
                FactoryPanelPosition from = local(edge.from);
                var reverse = links.get(from.pos());
                require(edge.amount == 1 && reverse != null && compatible(here.pos(), from.pos(), true));
                // Link.connect() only marks the BE dirty. An exported client snapshot can lack its reverse list.
                require(anchored || reverse.isEmpty() || reverse.contains(absolute(here)));
                edge.from = from;
                require(panel.targetedByLinks.put(from.pos(), edge) == null);
            }
        }
        for (var entry : links.entrySet()) {
            for (FactoryPanelPosition reference : entry.getValue()) {
                var local = local(reference);
                require(panels.containsKey(local));
                var panel = world.panelAt(local);
                require(panel != null && panel.targetedByLinks.containsKey(entry.getKey()));
            }
        }
    }

    private boolean compatible(BlockPos pos, BlockPos source, boolean wireless) {
        return GaugeEditor.compatible(world, pos, source, wireless);
    }

    private FactoryPanelPosition absolute(FactoryPanelPosition pos) {
        return new FactoryPanelPosition(pos.pos().offset(origin), pos.slot());
    }

    private FactoryPanelPosition local(FactoryPanelPosition pos) {
        require(origin != null && Level.isInSpawnableBounds(pos.pos()));
        return new FactoryPanelPosition(pos.pos().subtract(origin), pos.slot());
    }

    private static ListTag entries(CompoundTag tag, String key, int max) {
        if (!tag.contains(key)) return new ListTag();
        require(tag.contains(key, Tag.TAG_LIST));
        var result = (ListTag) tag.get(key);
        require(result.isEmpty() || result.getElementType() == Tag.TAG_COMPOUND);
        limit(result.size() <= max);
        return result;
    }

    private static int integer(CompoundTag tag, String key, int fallback, int min, int max) {
        require(!tag.contains(key) || tag.contains(key, Tag.TAG_INT));
        int value = tag.contains(key) ? tag.getInt(key) : fallback;
        require(value >= min && value <= max);
        return value;
    }

    static void require(boolean ok) { if (!ok) throw new Rejected("invalid"); }
    static void limit(boolean ok) { if (!ok) throw new Rejected("limit"); }
    private static final class Rejected extends RuntimeException {
        Rejected(String error) { super(error); }
    }
}
