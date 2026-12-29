package dev.factorycontroller;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/** FluidLogistics shares Create's host block. Never treat a resource slot as an item order. */
final class FluidGauges {
    private FluidGauges() {}
    static final ResourceLocation TYPE = ResourceLocation.parse("fluidlogistics:fluid");
    private static final ResourceLocation ITEM = ResourceLocation.parse("fluidlogistics:fluid_factory_gauge");
    private static final String ROOT = "com.yision.fluidlogistics.content.logistics.";
    private static final String GAUGE = ROOT + "factoryGauge.";
    static final String PANEL = GAUGE + "ResourceFactoryPanelBehaviour";
    private static final String PROXY = ROOT + "fluidPackage.FluidProxyItem";

    private record Api(Method type, Method add, Method ensure, Method setType, Method reset,
                       Method displayOf, Method restockPolicy, Method batchMaximum,
                       Field runtime, Field stock, Field promised, Field unloaded) {
        private static Field cached(Class<?> owner, String name) throws ReflectiveOperationException {
            var field = owner.getDeclaredField(name);
            if (!field.trySetAccessible()) throw new IllegalAccessException(name);
            return field;
        }

        static Api resolve() {
            return AddonCompatibility.FLUID.installed() ? bind() : null;
        }

        private static Api bind() {
            try {
                var loader = FactoryPanelBehaviour.class.getClassLoader();
                var panel = Class.forName(PANEL, false, loader);
                var hooks = Class.forName(GAUGE + "FactoryGaugeHostHooks", false, loader);
                var runtime = cached(panel, "resourceRuntime");
                String api = "com.yision.fluidlogistics.api.packager.";
                var policy = Class.forName(api + "PackageResourceDisplay", false, loader)
                        .getMethod("factoryPanelRestockPolicy", ItemStack.class);
                return new Api(panel.getMethod("gaugeTypeId"), hooks.getMethod("addPanelOfType", FactoryPanelBlockEntity.class,
                        PanelSlot.class, UUID.class, ResourceLocation.class), hooks.getMethod("ensureResourceBehaviour",
                        FactoryPanelBlockEntity.class, PanelSlot.class), panel.getMethod("setGaugeTypeId", ResourceLocation.class),
                        panel.getMethod("resetResourceSettings"),
                        Class.forName(api + "PackageResources", false, loader).getMethod("displayOf", ItemStack.class),
                        policy, policy.getReturnType().getMethod("maxRequestPerBatch"),
                        runtime, cached(runtime.getType(), "lastStored"),
                        cached(runtime.getType(), "lastPromised"), cached(runtime.getType(), "lastUnloadedLinks"));
            } catch (ReflectiveOperationException error) { throw new IllegalStateException("FluidLogistics gauge API", error); }
        }
    }

    private static final Api API = Api.resolve();
    static void verify() throws ReflectiveOperationException {
        if (API == null) throw new IllegalStateException("Missing FluidLogistics gauge bindings");
        var type = Class.forName(PANEL, false, FluidGauges.class.getClassLoader());
        if (!FactoryPanelBehaviour.class.isAssignableFrom(type) || API.type.getReturnType() != ResourceLocation.class)
            throw new NoSuchMethodException(PANEL + ".gaugeTypeId():ResourceLocation");
        if (!java.lang.reflect.Modifier.isStatic(API.add.getModifiers()) || API.add.getReturnType() != boolean.class)
            throw new NoSuchMethodException("FactoryGaugeHostHooks.addPanelOfType:static boolean");
        if (!java.lang.reflect.Modifier.isStatic(API.ensure.getModifiers()))
            throw new NoSuchMethodException("FactoryGaugeHostHooks.ensureResourceBehaviour:static");
        if (type.getMethod("registeredType").getReturnType() != java.util.Optional.class)
            throw new NoSuchMethodException(PANEL + ".registeredType():Optional");
        if (type.getDeclaredMethod("setFilter", ItemStack.class).getReturnType() != boolean.class)
            throw new NoSuchMethodException(PANEL + ".setFilter(ItemStack):boolean");
    }
    static AddonPanels.Unsupported unsupported() { return new AddonPanels.Unsupported("addon_fluid"); }

    static boolean registered(Item item) { return item.getClass().getName().equals(GAUGE + "RegisteredFactoryGaugeItem"); }

    static Item item() {
        var item = BuiltInRegistries.ITEM.get(ITEM);
        if (API == null || !registered(item)) throw unsupported();
        return item;
    }

    static boolean proxy(ItemStack stack) {
        return !stack.isEmpty() && proxy(stack.getItem()) && stack.getComponentsPatch().isEmpty();
    }
    static boolean proxy(Item item) { return item.getClass().getName().equals(PROXY); }

    static boolean pausedOutput(FactoryWorld world, java.util.function.Predicate<Item> matches) {
        if (world.running() || world.faulted()) return false;
        for (var board : world.boards()) {
            if (board.restocker) continue;
            for (var panel : board.panels.values()) {
                if (!panel.isActive() || panel.targetedBy.isEmpty() || !fluid(panel)) continue;
                var filter = panel.getFilter();
                if (proxy(filter) && matches.test(filter.getItem())) return true;
            }
        }
        return false;
    }

    static boolean usable(CompoundTag slot) {
        if (API == null || !TYPE.toString().equals(slot.getString("CFLGaugeType"))
                || !registered(BuiltInRegistries.ITEM.get(ITEM))) return false;
        var filter = slot.getCompound("Filter");
        return filter.isEmpty() || AddonPanels.bareProxy(filter)
                && BuiltInRegistries.ITEM.get(ResourceLocation.parse(filter.getString("id"))).getClass().getName().equals(PROXY);
    }

    static boolean extension(FactoryPanelBehaviour panel) { return panel.getClass().getName().equals(PANEL); }

    static boolean fluid(FactoryPanelBehaviour panel) {
        if (panel.getClass() == FactoryPanelBehaviour.class || !extension(panel)) return false;
        if (API == null) throw unsupported();
        try {
            Object type = API.type.invoke(panel);
            if (type == null) return false;
            if (TYPE.equals(type)) return true;
        } catch (ReflectiveOperationException | LinkageError failure) { throw unsupported(); }
        throw unsupported();
    }

    static void register(PanelCatalog.Builder builder) throws ReflectiveOperationException {
        var gauges = Class.forName("com.yision.fluidlogistics.api.factorygauge.FactoryGauges");
        var item = item();
        var found = (java.util.Optional<?>) gauges.getMethod("findByItem", Item.class).invoke(null, item);
        var type = found.orElseThrow(FluidGauges::unsupported);
        if (!TYPE.equals(type.getClass().getMethod("id").invoke(type))) throw unsupported();
        builder.bind(item, FluidGauges::add, true);
    }

    static boolean add(FactoryPanelBlockEntity board, PanelSlot slot, UUID network, ItemStack selected) {
        if (!selected.is(item())) throw unsupported();
        try {
            return Boolean.TRUE.equals(API.add.invoke(null, board, slot, network, TYPE)) && fluid(board.panels.get(slot));
        } catch (ReflectiveOperationException | LinkageError failure) { throw unsupported(); }
    }

    static void prepare(FactoryPanelBlockEntity board, PanelSlot slot) {
        if (API == null) throw unsupported();
        try { API.ensure.invoke(null, board, slot); }
        catch (ReflectiveOperationException | LinkageError failure) { throw unsupported(); }
    }

    static void clear(FactoryPanelBehaviour panel) {
        if (!fluid(panel)) return;
        try {
            API.setType.invoke(panel, (Object) null);
            API.reset.invoke(panel);
        } catch (ReflectiveOperationException | LinkageError failure) { throw unsupported(); }
    }

    static void reset(FactoryPanelBehaviour panel) {
        try { API.reset.invoke(panel); }
        catch (ReflectiveOperationException error) { throw unsupported(); }
    }

    private static Object policy(FactoryPanelBehaviour panel) throws ReflectiveOperationException {
        var stack = panel.getFilter();
        var display = (java.util.Optional<?>) API.displayOf.invoke(null, stack);
        return API.restockPolicy.invoke(display.orElseThrow(FluidGauges::unsupported), stack);
    }

    static int batchLimit(FactoryPanelBehaviour panel) {
        try {
            var policy = policy(panel);
            return (int) API.batchMaximum.invoke(policy);
        } catch (ReflectiveOperationException error) { throw unsupported(); }
    }

    static boolean validBatch(FactoryPanelBehaviour panel, PanelForm form) {
        try {
            var policy = policy(panel);
            var type = policy.getClass();
            int max = (int) API.batchMaximum.invoke(policy);
            var old = FluidSettings.capture(panel);
            var next = form.fluid();
            return form.output() <= max && form.inputs().stream().allMatch(input -> input.amount() <= max)
                    && (old.threshold() == next.threshold() || (boolean) type.getMethod("configurableThreshold").invoke(policy))
                    && (old.limit() == next.limit() || (boolean) type.getMethod("configurablePromiseLimit").invoke(policy))
                    && (old.extra() == next.extra() || (boolean) type.getMethod("configurableAdditionalStock").invoke(policy));
        } catch (ReflectiveOperationException error) { throw unsupported(); }
    }

    static void promisesCleared(FactoryPanelBehaviour panel, int remaining) {
        try { API.promised.setInt(API.runtime.get(panel), remaining); }
        catch (IllegalAccessException failure) { throw unsupported(); }
    }

    // Do not call resource getters: on a server they query the live logistics network.
    static int report(FactoryPanelBehaviour panel, String field) {
        try {
            Field cached = switch (field) {
                case "lastReportedLevelInStorage" -> API.stock;
                case "lastReportedPromises" -> API.promised;
                case "lastReportedUnloadedLinks" -> API.unloaded;
                default -> throw unsupported();
            };
            return cached.getInt(API.runtime.get(panel));
        } catch (IllegalAccessException failure) { throw unsupported(); }
    }
}
