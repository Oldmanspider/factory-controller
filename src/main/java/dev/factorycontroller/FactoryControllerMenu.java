package dev.factorycontroller;

import java.util.List;
import java.util.Map;

import com.mojang.logging.LogUtils;
import com.simibubi.create.content.schematics.SchematicItem;
import dev.factorycontroller.LayoutAction.Kind;
import dev.factorycontroller.LayoutBook.Layout;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.network.PacketDistributor;

public final class FactoryControllerMenu extends AbstractContainerMenu {
    private final FactoryControllerBlockEntity controller;
    private final LayoutBook book;
    long revision;
    private final long openedNameVersion;
    private final Layout selected;
    private List<Layout> targets;
    final boolean editing;
    final int scroll;
    final int fromPicker;
    List<String> names;
    private static final int HAS_WORLD = 1, RUNNING = 2, FAULTED = 4, SAVED_ROW = 8;
    private int flags;
    private long pendingImport = -1;
    private FactoryImporter preparing;
    private long importVersion;
    private ItemStack importPaper;
    private boolean queued;
    private FactoryMaterials.Scan materialScan;
    private long materialRules = -1;
    private boolean sendingMaterials, sentMaterials;
    private int sentPercent = -1;
    int materialPercent = -1, importPercent = -1;
    private ImportQuote quote;
    private int lastTicket;
    LayoutAction.Plan plan;
    private long nextPreview;
    private long nextEdit;
    private long nextAddressRead;
    private final AddressQuery.Gate forms = new AddressQuery.Gate();
    final AddressQuery.Inbox addresses = new AddressQuery.Inbox();
    private FactoryWorld previewWorld;
    private long geometry;
    boolean previewing;
    int viewId;
    FactorySnapshot preview;
    long previewRevision = -1, previewFullRevision = -1, gaugeAckRevision = -1;
    private long pendingGaugeReceipt = -1;
    private long sequence;
    private long completed;
    private PreviewStream.Sender outgoing;
    private FactorySnapshot baseline, sending;
    private Map<BlockPos, BlockState[]> terrain = Map.of();
    private final PreviewStream.Receiver receiver = new PreviewStream.Receiver();
    private long waitingSince = -1;
    // Server thread only. Opening another menu in the same tick must not reset the player's allowance.
    private static final Map<ServerPlayer, PreviewStream.Budget> budgets = new java.util.WeakHashMap<>();
    boolean navigating;
    String message = "";

    // A new container id per view keeps stale clicks out of the editor. The overview has zero slots.
    record Page(FactoryControllerBlockEntity controller, LayoutBook book, Layout selected, int scroll,
                int fromPicker, String result) implements MenuProvider {
        Page(FactoryControllerBlockEntity controller, LayoutBook book, Layout selected, int scroll) {
            this(controller, book, selected, scroll, 0, "");
        }
        @Override public Component getDisplayName() { return controller.getBlockState().getBlock().getName(); }
        @Override public boolean shouldTriggerClientSideContainerClosingOnOpen() { return false; }
        @Override public FactoryControllerMenu createMenu(int id, Inventory inv, Player player) {
            return new FactoryControllerMenu(id, inv, this);
        }
        @Override public void writeClientSideData(AbstractContainerMenu menu, RegistryFriendlyByteBuf buf) {
            FactoryControllerMenu view = (FactoryControllerMenu) menu;
            buf.writeBoolean(view.editing);
            buf.writeVarInt(view.scroll);
            buf.writeVarInt(fromPicker);
            LayoutAction.State.CODEC.encode(buf, view.state(result, false));
        }
    }

    Page returnToPreview(int picker, String result) {
        return new Page(controller, book, selected, scroll, picker, result);
    }

    static void open(ServerPlayer player, FactoryControllerBlockEntity controller, Layout selected, int scroll) {
        if (player.isSpectator()) return;
        if (!controller.accountAvailable()) {
            player.displayClientMessage(Component.translatable("gui.factory_controller.unavailable"), true);
            return;
        }
        LayoutBook book = controller.layouts();
        player.openMenu(new Page(controller, book, selected, Mth.clamp(scroll, 0, book.size() * 20)));
    }

    // Never replace an open screen just because another terminal changed the same book.
    static void refreshOverview(PlayerTickEvent.Post event) {
        if (!(event.getEntity() instanceof ServerPlayer player) || !(player.containerMenu instanceof FactoryControllerMenu menu)
                || !menu.stillValid(player)) return;
        if (menu.quote != null && !menu.quote.valid(player.server.getTickCount())) {
            menu.discardQuote();
            menu.sync(player, "plan_expired", false);
        }
        if (menu.pendingImport != -1 && menu.getCarried().isEmpty() && !menu.previewing) {
            long requested = menu.pendingImport;
            menu.pendingImport = -1;
            if (menu.selected.contentVersion() == requested && !menu.selected.getStackInSlot(0).isEmpty()
                    && menu.selected.world() != null && !menu.selected.world().hasBlocks()) menu.inspectPaper(player);
        }
        if (menu.staleOverview() || menu.editing && (menu.revision != menu.selected.contentVersion()
                || menu.flags != menu.currentFlags())) menu.sync(player, "", false);
        if (menu.preparing != null) menu.advanceImport(player);
        if (menu.previewing) menu.sendPreview(player);
    }

    boolean staleOverview() { return !editing && book != null && revision != book.revision(); }
    boolean running() { return (flags & RUNNING) != 0; }
    boolean hasWorld() { return (flags & HAS_WORLD) != 0; }
    boolean savedRow() { return (flags & SAVED_ROW) != 0; }
    boolean faulted() { return (flags & FAULTED) != 0; }

    private int currentFlags() {
        var world = selected == null ? null : selected.world();
        if (world == null) return 0;
        return SAVED_ROW | (world.hasBlocks() ? HAS_WORLD : 0) | (world.running() ? RUNNING : 0) | (world.faulted() ? FAULTED : 0);
    }

    private LayoutAction.State state(String status, boolean ack) {
        return new LayoutAction.State(containerId, revision, flags, names, status, ack);
    }

    private void sync(ServerPlayer player, String status, boolean ack) {
        revision = editing ? selected.contentVersion() : book.revision();
        if (!editing) {
            targets = book.entries();
            names = targets.stream().map(Layout::name).toList();
        }
        flags = currentFlags();
        PacketDistributor.sendToPlayer(player, state(status, ack));
    }

    void accept(LayoutAction.State state) {
        if (state.menuId() != containerId || editing && state.names().size() != 1) return;
        if (state.revision() < revision) return;
        if (revision != state.revision() || !state.message().isEmpty()) importPercent = -1;
        if (previewing && revision != state.revision()) {
            materialPercent = -1;
            receiver.abandon();
            if (previewFullRevision < 0) preview = null;
            waitingSince = net.minecraft.Util.getMillis();
        }
        revision = state.revision();
        flags = state.flags();
        names = state.names();
        if (plan != null && (plan.revision() != revision || !state.message().isEmpty())) plan = null;
        if (!state.message().isEmpty()) message = state.message();
        if (state.ack()) navigating = false;
    }

    void accept(LayoutAction.Progress progress) {
        if (!editing || containerId != progress.menu() || revision != progress.revision()) return;
        if (previewing && viewId == progress.view()) materialPercent = progress.percent() == 100 ? -1 : progress.percent();
        if (!previewing && progress.view() == 0 && plan == null) importPercent = progress.percent();
    }

    private void progress(ServerPlayer player, int view, int percent) {
        if (sentPercent == percent || percent < 100 && sentPercent >= 0 && Math.abs(percent - sentPercent) < 5) return;
        PacketDistributor.sendToPlayer(player, new LayoutAction.Progress(containerId, revision, view, percent));
        sentPercent = percent;
    }

    void accept(LayoutAction.Plan update) {
        if (!editing || previewing || containerId != update.menuId() || revision != update.revision()
                || update.ticket() <= lastTicket) return;
        lastTicket = update.ticket();
        importPercent = -1;
        plan = update;
        message = "";
    }

    void accept(PreviewStream.Part part, RegistryAccess registry) {
        if (!editing || !previewing || part.menu() != containerId || part.view() != viewId || part.revision() != revision) return;
        long now = net.minecraft.Util.getMillis();
        if (awaitingFirstPartExpired(now)) { failStream(); return; }
        try {
            var result = receiver.accept(part, registry, now);
            if (result == null) return;
            waitingSince = -1;
            preview = result.snapshot();
            previewRevision = result.revision();
            if (result.full()) {
                previewFullRevision = previewRevision;
                // A subsequent material manifest for the same revision isn't a new edit.
                if (result.ack() || gaugeAckRevision != previewRevision)
                    gaugeAckRevision = result.ack() ? previewRevision : -1;
            }
        } catch (RuntimeException invalid) { failStream(); }
    }

    void expectPreview() { waitingSince = net.minecraft.Util.getMillis(); }
    private boolean awaitingFirstPartExpired(long now) {
        return !receiver.waiting() && waitingSince >= 0 && now - waitingSince >= PreviewStream.TIMEOUT_MS;
    }
    int loadingPercent() { return receiver.waiting() ? receiver.percent() : waitingSince < 0 ? -1 : 0; }

    void updateLoading() {
        if (!previewing) return;
        long now = net.minecraft.Util.getMillis();
        if (awaitingFirstPartExpired(now) || receiver.expired(now)) { failStream(); return; }
        if (!receiver.waiting()) return;
        try {
            var partial = receiver.partial();
            if (partial != null) preview = partial; // No full revision, so the preview remains read-only.
        } catch (RuntimeException invalid) { failStream(); }
    }

    private void failStream() {
        previewing = false; // Ignore queued fragments before the next screen tick sends BACK.
        resetStream();
        message = "preview_interrupted";
    }

    void resetStream() {
        resetMaterials();
        importPercent = -1;
        addresses.cancel();
        forms.cancel();
        receiver.clear();
        waitingSince = -1;
        pendingGaugeReceipt = -1;
        outgoing = null;
        baseline = sending = null;
        completed = 0;
        terrain = Map.of();
        previewWorld = null;
        preview = null;
        previewRevision = previewFullRevision = gaugeAckRevision = -1;
    }

    private void resetMaterials() {
        if (materialScan != null) materialScan.detach();
        materialScan = null;
        materialRules = -1;
        sendingMaterials = sentMaterials = false;
        materialPercent = sentPercent = -1;
    }

    private void sendPreview(ServerPlayer player) {
        long now = player.getServer().getTickCount();
        FactoryWorld world = selected.world();
        if (world == null) return;
        if (revision != selected.contentVersion()) sync(player, "", false);
        try {
            if (outgoing != null && outgoing.revision() != revision) { outgoing = null; sending = null; }
            if (materialRules != VirtualTickers.rulesVersion() || materialScan != null && !materialScan.current(world)) {
                resetMaterials();
                materialRules = VirtualTickers.rulesVersion();
            }
            boolean gaugeAck = pendingGaugeReceipt == revision;
            boolean full = gaugeAck || world != previewWorld || geometry != world.geometryVersion()
                    || previewFullRevision != revision || baseline == null || !sentMaterials && (materialScan == null || materialScan.done);
            if (materialScan != null && !materialScan.done) progress(player, viewId, materialScan.percent());
            if (outgoing == null && !full && now < nextPreview) return;
            var budget = budgets.computeIfAbsent(player, ignored -> new PreviewStream.Budget());
            // Check before walking device connections or allocating a potentially multi-MiB manifest.
            if (!budget.available(now)) return;
            if (outgoing == null) {
                nextPreview = now + 20;
                if (full && materialScan == null) {
                    materialScan = world.materials.request(world, FactoryNetworks.get(player.server).work);
                    if (materialScan != null) {
                        sentMaterials = false;
                        sentPercent = -1;
                        progress(player, viewId, Math.min(99, materialScan.percent()));
                    }
                }
                sendingMaterials = full && (materialScan == null || materialScan.done);
                boolean include = sendingMaterials && (materialScan == null || materialScan.error.isEmpty());
                var current = full ? FactorySnapshot.devices(world, include) : FactorySnapshot.status(world, baseline);
                if (!full && current == baseline) return;
                var data = full ? current : SnapshotDelta.between(baseline, current);
                var packet = new FactorySnapshot.Update(containerId, viewId, full, data, revision, ++sequence, gaugeAck);
                outgoing = new PreviewStream.Sender(packet, player.registryAccess(), completed, terrain,
                        full ? world.terrain() : terrain);
                pendingGaugeReceipt = -1;
                sending = current;
            }
            if (!outgoing.send(now, budget, part -> PacketDistributor.sendToPlayer(player, part))) return;
            terrain = outgoing.terrain();
            completed = outgoing.id();
            baseline = sending;
            outgoing = null;
            sending = null;
            previewWorld = world;
            geometry = world.geometryVersion();
            previewFullRevision = revision;
            if (sendingMaterials) {
                sentMaterials = true;
                if (sentPercent >= 0) progress(player, viewId, 100);
                if (materialScan != null && materialScan.error.isEmpty()) {
                    materialScan.detach();
                    materialScan = null;
                }
            }
        } catch (RuntimeException failure) {
            previewing = false;
            resetStream();
            LogUtils.getLogger().error("Could not capture the virtual factory preview", failure);
            sync(player, "preview_failed", false);
            return;
        }
    }

    private FactoryControllerMenu(int id, Inventory inventory, Page page) {
        super(FactoryController.MENU.get(), id);
        controller = page.controller;
        book = page.book;
        selected = page.selected;
        editing = selected != null;
        revision = editing ? selected.contentVersion() : book.revision();
        openedNameVersion = editing ? selected.nameVersion() : 0;
        flags = currentFlags();
        scroll = page.scroll;
        fromPicker = page.fromPicker;
        if (fromPicker != 0) resumePreview();
        targets = editing ? List.of(selected) : book.entries();
        names = targets.stream().map(Layout::name).toList();
        if (editing) addEditorSlots(inventory, selected);
    }

    public FactoryControllerMenu(int id, Inventory inventory, RegistryFriendlyByteBuf buf) {
        super(FactoryController.MENU.get(), id);
        controller = null;
        book = null;
        openedNameVersion = 0;
        selected = null;
        targets = List.of();
        editing = buf.readBoolean();
        scroll = buf.readVarInt();
        fromPicker = buf.readVarInt();
        accept(LayoutAction.State.CODEC.decode(buf));
        if (fromPicker != 0) {
            resumePreview();
            expectPreview();
        }
        if (editing) addEditorSlots(inventory, new Layout());
    }

    private void resumePreview() {
        if (!editing || !savedRow()) throw new IllegalStateException("Missing picker layout");
        previewing = true;
        viewId = 1; // Fresh container, fresh stream. No editing until its first full snapshot.
    }

    private void addEditorSlots(Inventory inventory, ItemStackHandler paper) {
        addSlot(new SlotItemHandler(paper, 0, 16, 24) {
            // StockKeeperCategoryMenu's filter slot, with only the accepted item class changed.
            @Override public boolean mayPlace(ItemStack stack) {
                return !previewing && (controller == null || bound()) && super.mayPlace(stack)
                        && (stack.isEmpty() || stack.getItem() instanceof SchematicItem);
            }

            @Override public boolean mayPickup(Player player) {
                return !previewing && (controller == null || bound()) && super.mayPickup(player);
            }

            @Override public void setByPlayer(ItemStack stack, ItemStack old) {
                boolean fresh = controller != null && selected.world() == null;
                super.setByPlayer(stack, old);
                if (controller != null && !stack.isEmpty()) {
                    book.keep(selected);
                    // The first insertion opens a quotation, never an automatic debit.
                    if (fresh && selected.world() != null) pendingImport = selected.contentVersion();
                }
            }
        });
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++)
                addSlot(new Slot(inventory, 9 + row * 9 + col, 18 + col * 18, 106 + row * 18));
        }
        for (int col = 0; col < 9; col++) addSlot(new Slot(inventory, col, 18 + col * 18, 164));
    }

    // A retuned terminal cannot keep using a previously opened network's slots or draft.
    boolean bound() {
        return !controller.isRemoved() && controller.frequency().equals(book.frequency())
                && (!editing || book.available(selected));
    }

    @Override public boolean stillValid(Player player) {
        return controller == null || (!player.isSpectator() && bound() && player.level() == controller.getLevel()
                && Container.stillValidBlockEntity(controller, player));
    }

    @Override public void clicked(int slot, int button, ClickType type, Player player) {
        if (!previewing) super.clicked(slot, button, type, player);
    }

    @Override public ItemStack quickMoveStack(Player player, int index) {
        if (previewing || !editing || index < 0 || index >= slots.size() || (controller != null && !bound())) return ItemStack.EMPTY;
        Slot source = getSlot(index);
        ItemStack stack = source.getItem();
        if (stack.isEmpty()) return ItemStack.EMPTY;
        ItemStack original = stack.copy();
        boolean moved = index == 0 ? moveItemStackTo(stack, 1, slots.size(), true)
                : !getSlot(0).hasItem() && moveItemStackTo(stack, 0, 1, false);
        if (!moved || original.getCount() == stack.getCount()) return ItemStack.EMPTY;
        if (stack.isEmpty()) source.setByPlayer(ItemStack.EMPTY);
        else source.setChanged();
        source.onTake(player, stack);
        return original;
    }

    private void discardQuote() {
        if (preparing != null) preparing.close();
        preparing = null;
        importPaper = null;
        if (quote != null) quote.close();
        quote = null;
    }

    @Override public void removed(Player player) {
        discardQuote();
        resetStream();
        plan = null;
        super.removed(player);
    }

    private void inspectPaper(ServerPlayer player) {
        pendingImport = -1;
        if (preparing != null) return;
        discardQuote();
        int now = player.server.getTickCount();
        if (selected.world() == null || selected.getStackInSlot(0).isEmpty()) { sync(player, "missing", false); return; }
        if (!player.mayBuild() || previewing || !getCarried().isEmpty()) { sync(player, "edit_denied", false); return; }
        if (selected.world().running()) { sync(player, "stop_first", false); return; }
        if (!book.beginImport(now)) { sync(player, "cooldown", false); return; }
        importVersion = selected.contentVersion();
        importPaper = selected.getStackInSlot(0).copy();
        preparing = FactoryImporter.start(player, book.frequency(), importPaper);
        queued = false;
        sentPercent = -1;
        sync(player, "", false);
    }

    private void advanceImport(ServerPlayer player) {
        var job = preparing;
        String problem = job.error;
        if (problem.isEmpty() && (!job.current() || selected.contentVersion() != importVersion || selected.world() == null
                || selected.world().running() || !ItemStack.matches(importPaper, selected.getStackInSlot(0)))) problem = "changed";
        if (!player.mayBuild() || previewing) problem = "edit_denied";
        if (!problem.isEmpty()) {
            discardQuote();
            sync(player, problem.equals("unavailable") ? "unavailable_file" : problem, false);
            return;
        }
        if (!job.done || !getCarried().isEmpty()) {
            if (!queued && !job.waiting()) {
                FactoryNetworks.get(player.server).work.submit(job);
                queued = true;
            }
            progress(player, 0, Math.min(99, job.percent()));
            return;
        }
        preparing = null;
        importPaper = null;
        int id = ++lastTicket;
        var staged = job.take().world();
        try {
            if (!AddonPanels.canPublish(staged)) { sync(player, "addon_unavailable", false); return; }
            var pricing = job.pricing();
            var data = MaterialPlan.inspect(selected.world(), pricing.bill(staged), () -> MaterialExchange.adjacent(controller));
            if (selected.contentVersion() != importVersion || !job.current()) { sync(player, "changed", false); return; }
            sync(player, "", false); // automatic first insertion can also change the row revision
            PacketDistributor.sendToPlayer(player, new LayoutAction.Plan(containerId, revision, id, data));
            if (data.ready()) quote = new ImportQuote(selected, staged, id, player.server.getTickCount(), pricing);
        } catch (MaterialExchange.UnopenedStorage unopened) {
            sync(player, "unopened_storage", false);
        } catch (RuntimeException failure) {
            LogUtils.getLogger().error("Could not prepare factory material quote", failure);
            sync(player, "storage_error", false);
        } finally {
            if (quote == null) staged.release();
        }
    }

    private void confirmPaper(ServerPlayer player, LayoutAction action) {
        if (previewing || quote == null || !quote.matches(action.row())) { sync(player, "plan_expired", false); return; }
        try (var current = quote) {
            quote = null;
            if (!player.mayBuild() || !getCarried().isEmpty()) { sync(player, "edit_denied", false); return; }
            String failure = current.confirm(book, action.row(), action.revision(), player.server.getTickCount(),
                    () -> MaterialExchange.adjacent(controller));
            sync(player, failure.isEmpty() ? "imported" : failure, false);
        }
    }

    private void edit(ServerPlayer player, LayoutAction action) {
        if (previewing && action.kind() != Kind.BACK) return;
        if (action.kind() == Kind.DONE) {
            pendingImport = -1;
            discardQuote();
            if (selected.nameVersion() == openedNameVersion) book.rename(selected, action.name());
            else if (!action.name().equals(names.getFirst()))
                player.displayClientMessage(Component.translatable("gui.factory_controller.name_changed"), true);
            open(player, controller, null, scroll);
            return;
        }
        if (action.kind() == Kind.VIEW || action.kind() == Kind.BACK) {
            if (action.kind() == Kind.BACK && (!previewing || action.row() != viewId)) return;
            if (action.kind() == Kind.VIEW && (action.row() <= viewId || selected.world() == null || !getCarried().isEmpty())) {
                sync(player, "preview_failed", false);
                return;
            }
            discardQuote();
            pendingImport = -1;
            previewing = action.kind() == Kind.VIEW;
            resetStream();
            if (previewing) {
                viewId = action.row(); // Opaque echo to discard in-flight frames from a previous view.
                // PlayerTick.Post coalesces repeated open/close requests before doing any capture.
                nextPreview = 0;
            }
            return;
        }
        if (action.kind() == Kind.CANCEL) {
            if (quote != null && quote.matches(action.row())) discardQuote();
            return;
        }
        if (action.revision() != selected.contentVersion()) {
            sync(player, "changed", false);
            return;
        }
        var world = selected.world();
        if (action.kind() == Kind.IMPORT) inspectPaper(player);
        else if (action.kind() == Kind.CONFIRM) confirmPaper(player, action);
        else if (world != null) {
            if (action.kind() == Kind.START && world.hasBlocks() && !world.running()) {
                if (!AddonPanels.canPublish(world)) { sync(player, "addon_unavailable", false); return; }
                world.start(player.level().dimension(), controller.getBlockPos());
            }
            else if (action.kind() == Kind.PAUSE && world.running()) world.pause();
            else return;
            discardQuote();
            selected.touch();
            sync(player, "", false);
        }
    }

    private PanelSession session() {
        return new PanelSession(containerId, viewId, previewFullRevision, previewWorld, geometry);
    }

    private boolean hasView() { return editing && previewing && outgoing == null && bound(); }

    boolean currentView(int id, long expected) {
        return hasView() && session().current(selected, containerId, id, expected);
    }

    private boolean mayEdit(ServerPlayer player) {
        return player.mayBuild() && !player.isSpectator() && getCarried().isEmpty()
                && com.simibubi.create.Create.LOGISTICS.mayInteract(book.frequency(), player);
    }

    void requestAddress(ServerPlayer player, AddressQuery query) {
        AddressQuery.Reply reply;
        long now = player.server.getTickCount();
        try {
            boolean permitted = now >= nextAddressRead && hasView() && mayEdit(player);
            nextAddressRead = now + 1; // a read must never consume the save cooldown
            reply = forms.open(query, session(), selected, permitted);
        } catch (RuntimeException | LinkageError failure) {
            forms.cancel();
            LogUtils.getLogger().warn("Virtual address unavailable: {}", failure.getClass().getSimpleName());
            reply = new AddressQuery.Reply(query, null);
        }
        PacketDistributor.sendToPlayer(player, reply);
    }

    void submitForm(ServerPlayer player, AddressQuery.Submit submit) {
        if (!forms.consume(submit, selected)) { sync(player, "changed", false); return; }
        applyGauge(player, submit.edit()); // recheck permissions, pause, world identity, revision and geometry
    }

    private boolean beginEdit(ServerPlayer player, int id, long expected) {
        if (!editing || !previewing || viewId != id) return false;
        if (!mayEdit(player)) {
            sync(player, "edit_denied", false);
            return false;
        }
        long now = player.server.getTickCount();
        if (now < nextEdit) { sync(player, "edit_cooldown", false); return false; }
        nextEdit = now + 3;
        if (!currentView(id, expected)) {
            sync(player, "changed", false);
            return false;
        }
        return true;
    }

    void editGauge(ServerPlayer player, GaugeAction edit) {
        if (edit.fromForm()) { sync(player, "changed", false); return; }
        applyGauge(player, edit);
    }

    private void applyGauge(ServerPlayer player, GaugeAction edit) {
        if (edit.menuId() != containerId || !beginEdit(player, edit.viewId(), edit.revision())) return;
        if (edit.kind() == GaugeAction.Kind.CLEAR_PROMISES) {
            if (!FactoryLogistics.clearPromises(selected.world(), book.frequency(), edit.target())) {
                sync(player, "changed", false);
                return;
            }
            selected.touch();
            finishEdit(player, "", true);
            return;
        }
        if (edit.kind() == GaugeAction.Kind.PICK_FILTER) {
            var template = selected.world().templateAt(edit.target().pos());
            if (template != null) {
                var slot = PanelSession.source(selected.world(), edit.target());
                if (slot == null || !slot.isActive() || !slot.getFilter().isEmpty()) { sync(player, "changed", false); return; }
                player.openMenu(new VirtualPanelPicker.Page(this, edit, selected.world(), geometry,
                        template.entity.getBlockState().getBlock().getName()));
                return;
            }
            var panel = PanelSession.local(selected.world(), edit.target());
            if (panel == null || panel.panelBE().restocker || (PanelDevices.custom(panel)
                    ? !NativeSlots.type(panel).stock() || NativeSlots.capture(panel).projection().selected() : !panel.getFilter().isEmpty())) {
                sync(player, "changed", false); return;
            }
            if (!panel.activeCraftingArrangement.isEmpty() || GaugeEditor.usedInCraft(selected.world(), edit.target().pos(),
                    edit.target().slot())) { sync(player, "gauge_craft", false); return; }
            player.openMenu(new VirtualPanelPicker.Page(this, edit, selected.world(), geometry, panel.getDisplayName()));
            return;
        }
        ItemStack sample = ItemStack.EMPTY;
        if ((edit.kind() == GaugeAction.Kind.FILTER || edit.kind() == GaugeAction.Kind.CHANNEL) && edit.hotbar() >= 0) {
            var held = player.getInventory().getItem(edit.hotbar());
            if (held.isEmpty()) { sync(player, "empty_sample", false); return; }
            sample = held.copyWithCount(1);
        }
        finishEdit(player, commitGauge(player, session(), edit, sample), true);
    }

    boolean validPicker(ServerPlayer player, GaugeAction edit, FactoryWorld world, long expectedGeometry) {
        return edit.kind() == GaugeAction.Kind.PICK_FILTER && stillValid(player) && player.mayBuild()
                && com.simibubi.create.Create.LOGISTICS.mayInteract(book.frequency(), player)
                && new PanelSession(containerId, viewId, revision, world, expectedGeometry)
                .current(selected, edit.menuId(), edit.viewId(), edit.revision());
    }

    String commitPicker(ServerPlayer player, VirtualPanelPicker.Page page, ItemStack sample) {
        var edit = page.request();
        if (page.parent() != this || !validPicker(player, edit, page.world(), page.geometry())) return "changed";
        return commitGauge(player, new PanelSession(containerId, viewId, revision, page.world(), page.geometry()), edit, sample);
    }

    private String commitGauge(ServerPlayer player, PanelSession session, GaugeAction edit, ItemStack sample) {
        try {
            var commit = PanelCommit.bind(session, selected, edit);
            return commit == null ? "changed" : commit.submit(book, selected, sample,
                    MaterialExchange.backpack(player.getInventory()), player.registryAccess(), player);
        } catch (RuntimeException | LinkageError error) {
            LogUtils.getLogger().error("Could not stage virtual gauge change", error);
            return "storage_error";
        }
    }

    void editCell(ServerPlayer player, LayoutAction.BlockEdit edit) {
        if (edit.menuId() != containerId || !beginEdit(player, edit.viewId(), edit.revision())) return;
        String failure;
        try {
            failure = book.build(selected, edit, player.getInventory(), player.registryAccess());
        } catch (AddonPanels.Unsupported unsupported) {
            failure = unsupported.getMessage();
        } catch (RuntimeException | LinkageError error) {
            LogUtils.getLogger().error("Could not stage factory block change", error);
            failure = "storage_error";
        }
        finishEdit(player, failure, false);
    }

    private void finishEdit(ServerPlayer player, String failure, boolean gaugeEdit) {
        sync(player, failure, false);
        if (failure.isEmpty()) {
            player.getInventory().setChanged();
            broadcastChanges();
            nextPreview = 0;
            // PlayerTick.Post is the single pump. Never acknowledge a later edit from another terminal.
            pendingGaugeReceipt = gaugeEdit ? revision : -1;
        }
    }

    void apply(ServerPlayer player, LayoutAction action) {
        if (!bound()) return;
        int row = action.row();
        if (editing) {
            edit(player, action);
            return;
        }
        if (staleOverview() || action.revision() != revision) {
            sync(player, "changed", true);
            return;
        }
        if (action.kind() == Kind.NEW) {
            if (book.full()) sync(player, "changed", true);
            else open(player, controller, new Layout(), action.scroll());
            return;
        }
        if (row < 0 || row >= targets.size()) {
            sync(player, "changed", true);
            return;
        }
        Layout target = targets.get(row);
        switch (action.kind()) {
            case EDIT -> { open(player, controller, target, action.scroll()); return; }
            case DELETE -> {
                if (!player.mayBuild() || !getCarried().isEmpty()) { sync(player, "edit_denied", true); return; }
                var paper = target.getStackInSlot(0);
                if (!paper.isEmpty() && !ItemHandlerHelper.insertItemStacked(MaterialExchange.backpack(player.getInventory()),
                        paper.copy(), true).isEmpty()) {
                    sync(player, "player_full", true);
                    return;
                }
                String failure = book.remove(target, () -> MaterialExchange.adjacent(controller),
                        player.getInventory()::placeItemBackInInventory);
                sync(player, failure, true);
                return;
            }
            case UP -> book.move(target, row - 1);
            case DOWN -> book.move(target, row + 1);
            case TOP -> book.move(target, 0);
            case BOTTOM -> book.move(target, targets.size() - 1);
            default -> { return; }
        }
        sync(player, "", true);
    }
}
