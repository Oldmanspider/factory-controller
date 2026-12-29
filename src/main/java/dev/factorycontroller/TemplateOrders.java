package dev.factorycontroller;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import com.google.common.cache.Cache;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;

/** Improve 1.4.5 indexes by (frequency, position, slot), with no Level. Give each board a persistent
 * non-placeable order address. Never change the physical position or any local connection. */
public final class TemplateOrders {
    public interface Isolated {}
    private static final int BASE = 31_000_000;
    private final Map<BlockPos, BlockEntity> local = new HashMap<>();
    private final Map<BlockPos, BlockPos> exported = new HashMap<>();
    private final Map<Object, FilteringBehaviour> registered = new HashMap<>();
    private final UUID network;

    TemplateOrders(UUID network) { this.network = network; }

    private static final ClassValue<Method> POSITION = new ClassValue<>() {
        @Override protected Method computeValue(Class<?> type) {
            try { return type.getMethod("getPanelPosition"); }
            catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    };
    private record Access(Method slot, Constructor<?> constructor, Cache<?, ?> registry) {
        static Access resolve(Class<?> type) {
            try {
                var position = POSITION.get(type);
                var slot = position.getReturnType().getMethod("slot");
                var cache = type.getDeclaredField("NETWORK_REGISTRY");
                cache.setAccessible(true);
                return new Access(slot, position.getReturnType().getConstructor(BlockPos.class, slot.getReturnType()),
                        (Cache<?, ?>) cache.get(null));
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    }
    private static final ClassValue<Access> API = new ClassValue<>() {
        @Override protected Access computeValue(Class<?> type) { return Access.resolve(type); }
    };

    // Called only at Improve's two getPanelPosition() call sites. The original method remains intact.
    public static Object key(Object panel) {
        try {
            var original = POSITION.get(panel.getClass()).invoke(panel);
            if (!(panel instanceof FilteringBehaviour filter) || !(filter.getWorld() instanceof FactoryLevel level)) return original;
            var api = API.get(panel.getClass());
            var orders = level.orders;
            var pos = orders.exported.get(filter.getPos());
            if (pos == null || orders.local.get(pos) != filter.blockEntity || !level.ordersEnabled())
                throw new IllegalStateException("Unpublished template");
            Object address = api.constructor.newInstance(pos, api.slot.invoke(original));
            if (api.registry.getIfPresent(orders.network) instanceof Cache<?, ?> entries
                    && entries.getIfPresent(address) instanceof WeakReference<?> reference) {
                var owner = reference.get();
                if (owner != null && owner != panel) throw new IllegalStateException("Duplicate template address");
            }
            orders.registered.put(address, filter);
            return address;
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    void add(BlockEntity board, BlockPos address) {
        if (address == null) {
            var rng = ThreadLocalRandom.current();
            do address = new BlockPos(rng.nextInt(BASE, 1 << 25), rng.nextInt(-2048, 2048), rng.nextInt(-(1 << 25), 1 << 25));
            while (local.containsKey(address));
        }
        if (address.getX() < BASE || !BlockPos.of(address.asLong()).equals(address) || local.putIfAbsent(address, board) != null)
            throw new IllegalArgumentException("Invalid template address");
        exported.put(board.getBlockPos(), address);
    }
    BlockPos address(BlockPos pos) { return exported.get(pos); }
    BlockEntity resolve(BlockPos pos) { return pos.getX() < BASE ? null : local.get(pos); }
    void remove(BlockPos pos) {
        var address = exported.remove(pos);
        if (address != null) local.remove(address);
    }
    void stop() {
        registered.forEach((address, panel) -> {
            var api = API.get(panel.getClass());
            if (api.registry.getIfPresent(network) instanceof Cache<?, ?> entries
                    && entries.getIfPresent(address) instanceof WeakReference<?> reference && reference.get() == panel)
                entries.asMap().remove(address, reference);
        });
        registered.clear();
    }
}
