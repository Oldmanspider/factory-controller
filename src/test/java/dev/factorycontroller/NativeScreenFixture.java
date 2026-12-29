package dev.factorycontroller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** No FML, network, window, game client or Mixin engine. Transform disposable classpath copies only.
 * Keep native constructors, mode click/scroll, packet creation and callbacks. Replace texture bootstrap
 * and widget layout, mirror the two reviewed injections, and fail on a changed or extra send site. */
public final class NativeScreenFixture {
    private static final String BASE = "net/liukrast/deployer/lib/logistics/board/screen/BasicPanelScreen";
    private static final String MIXINS = "dev/factorycontroller/mixin/NativePanel";

    private static ClassNode read(String name) throws Exception {
        var node = new ClassNode();
        try (var in = NativeScreenFixture.class.getClassLoader().getResourceAsStream(name + ".class")) {
            new ClassReader(in).accept(node, 0);
        }
        return node;
    }
    private static MethodNode method(ClassNode type, String name) {
        return type.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }
    private static void save(Path dir, ClassNode type) throws Exception {
        var out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(out);
        var path = dir.resolve(type.name + ".class");
        Files.createDirectories(path.getParent());
        Files.write(path, out.toByteArray());
    }
    private static void empty(MethodNode m) {
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        if (m.localVariables != null) m.localVariables.clear();
        m.instructions.add(new InsnNode(RETURN));
    }
    private static void graft(ClassNode target, ClassNode mixin) {
        target.interfaces.addAll(mixin.interfaces);
        for (var f : mixin.fields) if (f.name.startsWith("factoryController$")) target.fields.add(f);
        for (var m : mixin.methods) if (m.name.startsWith("factoryController$")) {
            for (var i : m.instructions) {
                if (i instanceof FieldInsnNode field && field.owner.equals(mixin.name)) field.owner = target.name;
                if (i instanceof MethodInsnNode call && call.owner.equals(mixin.name)) call.owner = target.name;
                if (i instanceof FrameNode frame && frame.local != null) java.util.Collections.replaceAll(frame.local, mixin.name, target.name);
            }
            target.methods.add(m);
        }
    }
    public static void main(String[] args) throws Exception {
        WidgetFixture.main(args);
        var out = Path.of(args[0]);
        signals(out);
        renderers(out);
        var icons = read("net/liukrast/eg/content/EGIcons");
        var startup = method(icons, "<clinit>").instructions;
        while (!(startup.getFirst() instanceof FieldInsnNode atlas && atlas.name.equals("ICON_ATLAS")))
            startup.remove(startup.getFirst());
        startup.insert(new InsnNode(ACONST_NULL)); // texture only; keep the real enum icon catalogue
        save(out, icons);
        var base = read(BASE);
        empty(method(base, "<clinit>"));
        // Only suppress the parent frame's texture, font and Minecraft-dependent button layout.
        var layout = method(base, "init");
        empty(layout);
        layout.instructions.insert(new MethodInsnNode(INVOKEVIRTUAL, BASE, "clearWidgets", "()V", false));
        layout.instructions.insert(new VarInsnNode(ALOAD, 0));
        graft(base, read(MIXINS + "HostMixin"));
        String info = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
        for (var pair : List.of("onConfirm:confirm", "removed:back", "lambda$init$0:reset", "lambda$init$1:connect",
                "lambda$init$2:inputs", "lambda$init$3:move")) {
            var parts = pair.split(":");
            var original = method(base, parts[0]);
            if (!original.desc.equals("()V")) throw new AssertionError(pair);
            empty(original);
            var code = new InsnList();
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new TypeInsnNode(NEW, info));
            code.add(new InsnNode(DUP));
            code.add(new LdcInsnNode(parts[0]));
            code.add(new InsnNode(ICONST_1));
            code.add(new MethodInsnNode(INVOKESPECIAL, info, "<init>", "(Ljava/lang/String;Z)V", false));
            code.add(new InsnNode(DUP));
            code.add(new VarInsnNode(ASTORE, 1));
            code.add(new MethodInsnNode(INVOKESPECIAL, BASE, "factoryController$" + parts[1], "(L" + info + ";)V", false));
            code.add(new VarInsnNode(ALOAD, 1));
            code.add(new MethodInsnNode(INVOKESTATIC, "dev/factorycontroller/NativeScreenFixture", "requireCancelled", "(L" + info + ";)V", false));
            original.instructions.insert(code);
        }
        save(out, base);
        for (String id : List.of("pulse/Pulse", "led/Led")) {
            var screen = read("net/liukrast/eg/content/logistics/board/" + id + "PanelScreen");
            // Keep both native init methods: real input boxes, native validators and state buttons.
            int sends = 0, fields = 0;
            for (var m : screen.methods) for (var insn : m.instructions.toArray()) {
                if (insn instanceof FieldInsnNode f && f.name.equals("NETWORK")) {
                    m.instructions.insertBefore(f, new VarInsnNode(ALOAD, 0));
                    m.instructions.set(f, new InsnNode(ACONST_NULL)); // no physical fallback helper
                    fields++;
                }
                if (insn instanceof MethodInsnNode call && call.name.equals("sendToServer")) {
                    if (!m.name.equals("onConfirm")) throw new AssertionError(m.name);
                    m.instructions.set(call, new MethodInsnNode(INVOKESPECIAL, screen.name, "factoryController$capture",
                            "(L" + call.owner + ";" + call.desc.substring(1), false));
                    sends++;
                }
            }
            if (sends != 1 || fields != 1) throw new AssertionError(id);
            graft(screen, read(MIXINS + "SubmitMixin"));
            save(out, screen);
        }
    }

    // Supply only the four absent Mixin accessors, port registration and the unloaded config value.
    // Actual suppliers, collection, cyclic update guard, notifications, ticks and LED logic remain native.
    // Leave upstream control flow, colour, light, rotations and offsets intact. Intercept only the
    // atlas/cache and RenderType factories in this disposable VM. No transformed class is shipped.
    private static void renderers(Path out) throws Exception {
        for (var name : List.of("net/liukrast/eg/content/logistics/board/DisplayGaugeRenderer",
                "com/simibubi/create/content/logistics/factoryBoard/FactoryPanelRenderer",
                "net/liukrast/deployer/lib/logistics/board/AbstractPanelBehaviour$BulbState")) {
            var node = read(name);
            int cache = 0;
            for (var m : node.methods) {
                if (!List.of("<clinit>", "renderBulb", "onPanel", "renderLed").contains(m.name)) continue;
                for (var i : m.instructions.toArray()) {
                    if (i instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC && f.desc.endsWith("/PartialModel;"))
                        m.instructions.set(i, new InsnNode(ACONST_NULL));
                    if (!(i instanceof MethodInsnNode call) || call.getOpcode() != INVOKESTATIC) continue;
                    if (call.owner.endsWith("/CachedBuffers") && call.name.equals("partial")) {
                        call.owner = "dev/factorycontroller/NativeRenderCheck";
                        cache++;
                    } else if (call.name.equals("translucent") || call.name.equals("additive")) {
                        call.owner = "dev/factorycontroller/NativeRenderCheck";
                    }
                }
            }
            if (cache != (name.endsWith("DisplayGaugeRenderer") ? 1 : name.endsWith("FactoryPanelRenderer") ? 2 : 0))
                throw new AssertionError("Changed render entry " + name);
            save(out, node);
        }
    }

    private static void signals(Path out) throws Exception {
        String lib = "net/liukrast/deployer/lib/";
        var target = read(lib + "logistics/board/AbstractPanelBehaviour");
        var mixin = read(lib + "mixin/FactoryPanelBehaviourMixin");
        target.interfaces.add(lib + "mixinExtensions/FPBExtension");
        var init = new InsnList();
        for (var field : mixin.fields) {
            if (!List.of("deployer$connectionsOut", "deployer$connectionsIn", "deployer$targetedByExtra").contains(field.name)) continue;
            target.fields.add(field);
            var impl = field.desc.equals("Ljava/util/Set;") ? "java/util/HashSet" : "java/util/HashMap";
            init.add(new VarInsnNode(ALOAD, 0));
            init.add(new TypeInsnNode(NEW, impl));
            init.add(new InsnNode(DUP));
            init.add(new MethodInsnNode(INVOKESPECIAL, impl, "<init>", "()V", false));
            init.add(new FieldInsnNode(PUTFIELD, target.name, field.name, field.desc));
        }
        for (String id : List.of("getInputConnections", "getOutputConnections", "getExtra", "getConnectionValue", "registerDefaultConnections")) {
            var m = method(mixin, "deployer$" + id);
            for (var insn : m.instructions) {
                if (insn instanceof FieldInsnNode f && f.owner.equals(mixin.name)) f.owner = target.name;
                if (insn instanceof MethodInsnNode call && call.owner.equals(mixin.name)) call.owner = target.name;
            }
            target.methods.add(m);
        }
        var ctor = target.methods.stream().filter(m -> m.name.equals("<init>") && m.desc.startsWith("(L" + lib + "logistics/board/PanelType;")).findFirst().orElseThrow();
        for (var i : ctor.instructions.toArray()) if (i.getOpcode() == RETURN) ctor.instructions.insertBefore(i, init);
        var guard = method(target, "checkForRedstoneInput").instructions;
        for (var i : guard.toArray()) if (i instanceof FieldInsnNode f && f.name.equals("FACTORY_PANEL_MAX_CYCLES_PER_TICK")) {
            if (!(i.getNext() instanceof MethodInsnNode c) || !c.name.equals("getAsInt")) throw new AssertionError();
            guard.remove(c);
            guard.set(i, new IntInsnNode(BIPUSH, 32));
        }
        var registration = method(target, "deployer$registerDefaultConnections");
        registration.access = ACC_PUBLIC;
        save(out, target);
        for (var name : List.of("pulse/Pulse", "led/Led", "Counter", "Logic")) {
            var device = read("net/liukrast/eg/content/logistics/board/" + name + "PanelBehaviour");
            var code = method(device, "<init>").instructions;
            for (var i : code.toArray()) if (i.getOpcode() == RETURN) {
                code.insertBefore(i, new VarInsnNode(ALOAD, 0));
                for (int j = 0; j < 3; j++) code.insertBefore(i, new InsnNode(ACONST_NULL));
                code.insertBefore(i, new MethodInsnNode(INVOKEVIRTUAL, target.name, registration.name, registration.desc, false));
            }
            save(out, device);
        }
    }

    public static void requireCancelled(org.spongepowered.asm.mixin.injection.callback.CallbackInfo info) {
        if (!info.isCancelled()) throw new AssertionError("Physical callback would execute: " + info.getId());
    }
}
