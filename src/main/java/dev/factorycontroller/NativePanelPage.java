package dev.factorycontroller;

import java.util.Objects;
import java.util.function.Consumer;

import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.liukrast.deployer.lib.logistics.board.ScrollPanelBehaviour;
import net.liukrast.deployer.lib.logistics.board.screen.BasicPanelScreen;
import net.liukrast.eg.content.logistics.board.led.LedPanelBehaviour;
import net.liukrast.eg.content.logistics.board.led.LedPanelScreen;
import net.liukrast.eg.content.logistics.board.pulse.PulsePanelBehaviour;
import net.liukrast.eg.content.logistics.board.pulse.PulsePanelScreen;
import net.liukrast.eg.networking.PulsePanelPressPacket;
import net.liukrast.eg.content.logistics.board.*;
import net.liukrast.eg.content.logistics.board.comparator.ComparatorPanelBehaviour;
import net.liukrast.eg.content.logistics.board.comparator.ComparatorPanelScreen;
import net.liukrast.eg.content.logistics.board.range.RangePanelScreen;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.common.Tags;

/** Embedded screen, never Minecraft.setScreen. Parent owns focus, lifecycle and subsequent graph actions. */
public final class NativePanelPage {
    public enum Exit { CONFIRM, BACK, RESET, CONNECT, INPUTS, MOVE }
    record Result(Exit exit, NativePanelEdit edit) {}
    public interface Host { void factoryController$bind(NativePanelPage page); NativePanelPage factoryController$page(); }
    public interface CapturesConfirm {}

    private final AbstractPanelBehaviour draft;
    final BasicPanelScreen<?> screen;
    private Consumer<Result> finish;
    private CustomPacketPayload pending;
    private CustomPacketPayload secondary;

    static void open(GaugeDialog parent, EmbeddedPanel host, com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour panel,
                      NativeFrame frame, boolean shortClick, int width, int height, AddressQuery.Reply ticket) {
        if (!(panel instanceof AbstractPanelBehaviour mirror) || !frame.equals(NativeSlots.capture(panel)))
            throw new IllegalStateException("Stale native preview");
        var client = net.minecraft.client.Minecraft.getInstance();
        var access = preview(mirror).registryAccess();
        if (shortClick && mirror instanceof PulsePanelBehaviour pulse) {
            var press = shortPress(pulse, net.minecraft.client.gui.screens.Screen.hasShiftDown(), client.player.getMainHandItem());
            if (press.isPresent()) {
                parent.nativeResult(null, press.get().intent(frame.type(), access), false, false);
                return;
            }
        }
        var page = new NativePanelPage(mirror, ticket == null ? null : ticket.address(), (screen, result) -> {
            if (result.exit == Exit.RESET && frame.type().stock()) {
                parent.clearNativeSample(screen);
                return;
            }
            boolean pick = result.exit == Exit.CONNECT || result.exit == Exit.INPUTS;
            boolean unsupported = result.exit == Exit.MOVE || result.exit == Exit.RESET || pick && frame.type() == NativeFrame.Type.PULSE;
            parent.nativeResult(screen, result.edit == null ? null : result.edit.intent(frame.type(), access), pick, unsupported, ticket);
        });
        host.attach(page.screen, page::discard, width, height);
    }

    private static ClientFactoryLevel preview(AbstractPanelBehaviour mirror) {
        if (!(mirror.getWorld() instanceof ClientFactoryLevel level) || !mirror.isActive() || !NativePanelEdit.supported(mirror)
                || level.behaviour(mirror.getPanelPosition()) != mirror) throw new IllegalArgumentException("Not a current preview panel");
        return level;
    }

    // Calling onShortInteract on a LocalPlayer would unconditionally use Catnip's physical channel.
    // Empty means open the settings page instead. Never delegate to a real-world right click.
    static java.util.Optional<NativePanelEdit> shortPress(PulsePanelBehaviour mirror, boolean shift, ItemStack hand) {
        var level = preview(mirror);
        if (!mirror.getMode().isInteractive() || shift || hand.is(Tags.Items.TOOLS_WRENCH)) return java.util.Optional.empty();
        return java.util.Optional.of(NativePanelEdit.capture(new PulsePanelPressPacket(mirror.getPanelPosition()), "", level.registryAccess()));
    }

    NativePanelPage(AbstractPanelBehaviour mirror, Consumer<Result> finish) {
        this(mirror, null, (screen, result) -> finish.accept(result));
    }

    private NativePanelPage(AbstractPanelBehaviour mirror, String address, java.util.function.BiConsumer<BasicPanelScreen<?>,Result> callback) {
        var level = preview(mirror);
        // Same method as Deployer's BE read. Never attach this temporary behaviour to either BE index.
        draft = mirror.getPanelType().create(mirror.panelBE(), mirror.slot);
        if (draft == mirror || draft.getClass() != mirror.getClass() || draft.getWorld() != level) throw new IllegalStateException();
        var tag = new net.minecraft.nbt.CompoundTag();
        mirror.easyWrite(tag, level.registryAccess(), true);
        if (address != null && draft instanceof OverflowPanelBehaviour) tag.putString("Address", address);
        draft.easyRead(tag, level.registryAccess(), true);
        var current = level.gauge(mirror.getPanelPosition());
        if (current != null && current.device()!=null && current.device().type().extended()) NativeSignals.preview(draft, current);
        draft.setCustomName(mirror.getCustomName());
        draft.active = true;
        screen = switch (draft) {
            // Screen.onClose would close the real menu on Escape/inventory key. Route it via the local Back path.
            case PulsePanelBehaviour pulse -> new PulsePanelScreen(pulse) { @Override public void onClose() { removed(); } };
            case LedPanelBehaviour led -> new LedPanelScreen(led) { @Override public void onClose() { removed(); } };
            case ComparatorPanelBehaviour comparator -> new ComparatorPanelScreen(comparator) { @Override public void onClose() { removed(); } };
            case ExpressionPanelBehaviour expression -> new ExpressionPanelScreen(expression) { @Override public void onClose() { removed(); } };
            case StringPanelBehaviour string -> new StringPanelScreen(string, false) { @Override public void onClose() { removed(); } };
            case DialPanelBehaviour dial -> new RangePanelScreen<>(dial) { @Override public void onClose() { removed(); } };
            case OverflowPanelBehaviour overflow -> new RangePanelScreen<>(overflow) { @Override public void onClose() { removed(); } };
            default -> new BasicPanelScreen<>(draft) { @Override public void onClose() { removed(); } };
        };
        if (!(screen instanceof Host host) || needsPacket() && !(screen instanceof CapturesConfirm))
            throw new IllegalStateException("Missing local GUI hooks");
        finish = result -> callback.accept(screen, result);
        host.factoryController$bind(this);
    }

    private boolean needsPacket() { return draft instanceof PulsePanelBehaviour || draft instanceof LedPanelBehaviour
            || draft instanceof ExpressionPanelBehaviour || draft instanceof StringPanelBehaviour
            || draft instanceof ComparatorPanelBehaviour || draft instanceof net.liukrast.eg.content.logistics.board.range.RangePanel; }

    public net.minecraft.network.chat.Component variable(com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection edge) {
        var source = ((ClientFactoryLevel)draft.getWorld()).behaviour(edge.from);
        return source instanceof AbstractPanelBehaviour p ? p.getPanelName() : net.minecraft.network.chat.Component.empty();
    }

    com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBoard valueBoard() {
        return draft instanceof ScrollPanelBehaviour scroll ? scroll.createBoard(null, null) : null;
    }

    public void capture(CustomPacketPayload packet) {
        if (finish == null) return;
        if (pending == null) pending = Objects.requireNonNull(packet);
        else if (draft instanceof ComparatorPanelBehaviour && secondary == null) secondary = Objects.requireNonNull(packet);
        else throw new IllegalStateException("Duplicate submission");
    }

    public void exit(Exit exit, String name) {
        if (finish == null) return;
        var send = finish;
        finish = null; // Even a stale, failed or re-entrant callback must never fall back to a physical send.
        String value = name == null ? draft.getCustomName() : name.strip();
        NativePanelEdit edit = null;
        if (exit == Exit.CONFIRM && needsPacket()) {
            edit = draft instanceof ComparatorPanelBehaviour comparator
                    ? NativePanelEdit.comparator(comparator, pending, secondary, value, draft.getWorld().registryAccess())
                    : NativePanelEdit.capture(Objects.requireNonNull(pending), value, draft.getWorld().registryAccess());
        } else if (exit != Exit.RESET && !value.equals(draft.getCustomName())) {
            // BasicPanelScreen.removed sends a changed name, not the unconfirmed mode/colours.
            edit = new NativePanelEdit(NativePanelEdit.Action.NAME, value, new byte[0]);
        }
        pending = secondary = null;
        send.accept(new Result(exit, edit));
    }

    void discard() { finish = null; pending = secondary = null; }
}
