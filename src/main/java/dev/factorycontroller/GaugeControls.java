package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.GaugeAction.Kind;
import net.minecraft.core.BlockPos;
import net.minecraft.util.StringUtil;

/** Unscaled editor coordinates and immutable choices from one committed layout revision. */
final class GaugeControls {
    static final int WIDTH = 282, HEIGHT = 194;
    record Frame(int x, int y, float scale) {
        static Frame fit(int width, int height) {
            float scale = Math.min(1, Math.min(Math.max(1, width - 6) / (float) WIDTH,
                    Math.max(1, height - 34) / (float) HEIGHT));
            return new Frame(Math.round((width - WIDTH * scale) / 2), Math.round((height - HEIGHT * scale) / 2), scale);
        }
        int localX(double mouse) { return (int) Math.floor((mouse - x) / scale); }
        int localY(double mouse) { return (int) Math.floor((mouse - y) / scale); }
    }

    record Area(int x, int y, int width, int height) {
        boolean contains(int mx, int my) { return mx >= x && mx < x + width && my >= y && my < y + height; }
    }

    // A right drag must still pan even if it starts on a gauge. Never turn a return drag into a click.
    record Press(double x, double y, int button, FactoryPanelPosition key, long revision) {
        boolean moved(double mx, double my) { return Math.hypot(mx - x, my - y) > 3; }
        boolean opensSlider(int heldTicks, FactoryPanelPosition pointed, Gauge gauge) {
            // ValueSettingsClient compares interactHeldTicks++ against five before opening.
            return button == 1 && heldTicks >= 5 && key.equals(pointed) && gauge != null
                    && gauge.key().equals(key) && PanelGesture.hold(gauge);
        }
    }

    static boolean editable(long revision, long preview, long full, boolean running) {
        return revision >= 0 && revision == preview && revision == full && !running;
    }

    static boolean address(String text) {
        return text.length() <= 25 && text.equals(StringUtil.filterText(text))
                && text.codePoints().noneMatch(c -> Character.isISOControl(c) || c >= 0xd800 && c <= 0xdfff);
    }

    static FactoryPanelPosition endpoint(BlockPos pos) { return new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT); }

    static GaugeAction command(int menu, int view, long revision, Kind kind, FactoryPanelPosition target,
            FactoryPanelPosition selected, int value, int hotbar, String text) {
        var to = kind == Kind.ADD_SLOT ? selected : target;
        var from = switch (kind) {
            case CONNECT, DISCONNECT, LINK, UNLINK, MOVE -> selected;
            default -> to;
        };
        return new GaugeAction(menu, view, revision, kind, to, from, value, hotbar, text);
    }

    private final Map<FactoryPanelPosition, Gauge> gauges = new HashMap<>();
    private final Map<BlockPos, Cell> radios = new HashMap<>();
    private final Map<BlockPos, Cell> boards = new HashMap<>();
    private final List<FactoryPanelPosition> panels = new ArrayList<>(), links = new ArrayList<>();
    private FactoryPanelPosition emptyBoard;

    GaugeControls(FactorySnapshot view) {
        for (Gauge gauge : view.gauges()) {
            panels.add(gauge.key());
            gauges.put(gauge.key(), gauge);
        }
        for (Cell cell : view.cells() instanceof SectionCells sections ? sections.devices() : view.cells()) {
            if (cell.state().getBlock() instanceof RedstoneLinkBlock) {
                links.add(endpoint(cell.pos()));
                radios.put(cell.pos(), cell);
            } else if (cell.state().getBlock() instanceof FactoryPanelBlock || Templates.block(cell.state())) {
                boards.put(cell.pos(), cell);
                if (emptyBoard == null) emptyBoard = endpoint(cell.pos());
            }
        }
        var order = Comparator.comparing(FactoryPanelPosition::pos).thenComparing(FactoryPanelPosition::slot);
        panels.sort(order);
        links.sort(order);
    }

    FactoryPanelPosition fallback() {
        return !panels.isEmpty() ? panels.getFirst() : !links.isEmpty() ? links.getFirst() : emptyBoard;
    }

    Gauge gauge(FactoryPanelPosition key) { return gauges.get(key); }
    Cell board(FactoryPanelPosition key) { return boards.get(key.pos()); }
    boolean template(FactoryPanelPosition key) {
        var cell = boards.get(key.pos());
        return cell != null && Templates.block(cell.state());
    }
    Cell radio(FactoryPanelPosition key) { return radios.get(key.pos()); }

    boolean acknowledged(Kind sent, FactoryPanelPosition key, long receipt, long revision) {
        if (sent == null || key == null || receipt < 0 || receipt != revision) return false;
        return switch (sent) {
            case MODE, CHANNEL -> radio(key) != null;
            case REMOVE_SLOT -> gauge(key) == null && radio(key) == null;
            case ADD_SLOT -> boards.containsKey(key.pos());
            default -> gauge(key) != null;
        };
    }

    // Keep old edges visible for removal even when they are no longer valid for creation.
    String blocked(Gauge product, FactoryPanelPosition source, boolean wireless) {
        if (product == null || source == null || product.key().equals(source)) return "other";
        if (product.device() != null || !wireless && gauge(source) != null && gauge(source).device() != null) {
            if (wireless || gauge(source) == null) return "other";
            var input = gauge(source).device();
            if (product.device() == null || product.device().type().path.equals("passive")) {
                if (input != null && !input.type().path.equals("filter") && !input.type().path.equals("passive")) return "other";
            } else if (input == null || !input.type().feeds(product.device().type())) return "other";
        }
        if (wireless && connected(product, source, true)) return null;
        if (!wireless) {
            if (gauge(source) == null) return "other";
            if (product.restocker() || gauge(source).restocker()) return "restocker";
            if (product.crafting()) return "locked";
            if (product.inputs().size() >= 9 && !connected(product, source, false)) return "full_inputs";
        }
        var from = wireless ? radio(source) : boards.get(source.pos());
        var to = boards.get(product.key().pos());
        return from != null && to != null && GaugeEditor.compatible(to.state(), to.pos(), from.state(), from.pos(), wireless)
                ? null : "range";
    }

    static boolean connected(Gauge product, FactoryPanelPosition key, boolean wireless) {
        return wireless ? product.links().contains(key.pos()) : product.inputs().contains(key);
    }

    static int amount(Gauge product, FactoryPanelPosition key) {
        int i = product.inputs().indexOf(key);
        return i < 0 ? 1 : product.inputAmounts().get(i);
    }
}
