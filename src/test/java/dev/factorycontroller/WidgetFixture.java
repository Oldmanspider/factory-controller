package dev.factorycontroller;

import java.nio.file.Files;
import java.nio.file.Path;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Test JVM only: the one Create/Catnip AT needed to instantiate a real IconButton without launching MC. */
public final class WidgetFixture {
    public static void main(String[] args) throws Exception {
        if (System.getProperty("draftDeployer") != null) ConnectionFixture.install(Path.of(args[0]));
        if (args.length > 1) template(Path.of(args[0]), args[1]);
        if (args.length > 2) fluid(Path.of(args[0]), args[2]);
        move(Path.of(args[0]), "com/simibubi/create/content/logistics/factoryBoard/FactoryPanelBehaviour.class", args.length > 1);
        if (System.getProperty("draftExtra") != null) width(Path.of(args[0]), System.getProperty("draftExtra"));
        if (args.length > 1) move(Path.of(args[0]), "com/molox/createimp/block/template_panel/TemplatePanelBehaviour.class", true);
        String file = "net/minecraft/client/gui/components/AbstractWidget.class";
        var output = Path.of(args[0]).resolve(file);
        try (var stream = WidgetFixture.class.getClassLoader().getResourceAsStream(file)) {
            var reader = new ClassReader(stream);
            var writer = new ClassWriter(reader, 0);
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                    if (name.equals("render") && desc.equals("(Lnet/minecraft/client/gui/GuiGraphics;IIF)V"))
                        access &= ~Opcodes.ACC_FINAL;
                    return super.visitMethod(access, name, desc, signature, exceptions);
                }
            }, 0);
            Files.createDirectories(output.getParent());
            Files.write(output, writer.toByteArray());
        }
    }

    // Apply just the actual WidthModifier accessors to our private behaviour, on top of Improve if present.
    private static void width(Path output, String jar) throws Exception {
        var file = output.resolve("com/simibubi/create/content/logistics/factoryBoard/FactoryPanelBehaviour.class");
        var panel = new org.objectweb.asm.tree.ClassNode();
        new ClassReader(Files.readAllBytes(file)).accept(panel, 0);
        var mixin = new org.objectweb.asm.tree.ClassNode();
        try (var source = new java.util.zip.ZipFile(jar)) {
            new ClassReader(source.getInputStream(source.getEntry("net/liukrast/eg/mixin/FactoryPanelBehaviourMixin.class"))).accept(mixin, 0);
        }
        panel.interfaces.add("net/liukrast/eg/mixinExtension/WidthModifier");
        panel.fields.add(mixin.fields.stream().filter(f -> f.name.equals("extra_gauges$width")).findFirst().orElseThrow());
        for (var method : mixin.methods) if (method.name.equals("extra_gauges$getWidth") || method.name.equals("extra_gauges$setWidth")) {
            for (var inst : method.instructions) if (inst instanceof org.objectweb.asm.tree.FieldInsnNode field) field.owner = panel.name;
            panel.methods.add(method);
        }
        for (var method : panel.methods) if (method.name.equals("<init>")) {
            var code = method.instructions;
            for (var inst : code.toArray()) if (inst.getOpcode() == Opcodes.RETURN) {
                code.insertBefore(inst, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                code.insertBefore(inst, new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_3));
                code.insertBefore(inst, new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTFIELD, panel.name, "extra_gauges$width", "I"));
            }
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        panel.accept(writer);
        Files.write(file, writer.toByteArray());
    }

    // Keep both real moveTo bodies. Substitute the standalone registry and stop at the same
    // feedback call as PanelMoveMixin (there is no player, game loader or Mixin engine here).
    private static void move(Path dir, String file, boolean previous) throws Exception {
        var node = new org.objectweb.asm.tree.ClassNode();
        var path = dir.resolve(file);
        try (var in = previous ? Files.newInputStream(path) : WidgetFixture.class.getClassLoader().getResourceAsStream(file)) {
            new ClassReader(in).accept(node, 0);
        }
        node.interfaces.add("dev/factorycontroller/PanelMove$Local");
        var code = node.methods.stream().filter(m -> m.name.equals("moveTo")).findFirst().orElseThrow().instructions;
        int feedback = 0;
        for (var insn : code.toArray()) {
            if (insn instanceof org.objectweb.asm.tree.FieldInsnNode f && f.name.equals("FACTORY_GAUGE")) {
                var has = f.getNext().getNext();
                code.remove(f);
                code.set(has, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, "dev/factorycontroller/NativeAddonCheck",
                        "isGauge", "(Lnet/minecraft/world/level/block/state/BlockState;)Z", false));
            }
            if (insn instanceof org.objectweb.asm.tree.FieldInsnNode f && f.name.equals("TEMPLATE_PANEL")) {
                code.remove(f.getNext());
                code.set(f, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, "dev/factorycontroller/NativeAddonCheck",
                        "templateBlock", "()Lnet/minecraft/world/level/block/Block;", false));
            }
            if (insn instanceof org.objectweb.asm.tree.MethodInsnNode m && m.name.equals("displayClientMessage")) {
                feedback++;
                while (m.getNext().getOpcode() != Opcodes.RETURN) code.remove(m.getNext());
                code.insertBefore(m, new org.objectweb.asm.tree.InsnNode(Opcodes.POP2));
                code.set(m, new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
            }
        }
        if (feedback != 1) throw new AssertionError("Wrong moveTo feedback call count");
        var out = new ClassWriter(0);
        node.accept(out);
        Files.createDirectories(path.getParent());
        Files.write(path, out.toByteArray());
    }

    // Supply the test registry's gauge block instead of Registrate's unbound AllBlocks entry.
    private static void fluid(Path output, String jar) throws Exception {
        // Only the test copy allows installing the real reflection bindings after the missing-mod tests.
        String bridge = "dev/factorycontroller/FluidGauges.class";
        try (var stream = WidgetFixture.class.getClassLoader().getResourceAsStream(bridge)) {
            var reader = new ClassReader(stream);
            var writer = new ClassWriter(reader, 0);
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
                    return super.visitField(name.equals("API") ? access & ~Opcodes.ACC_FINAL : access, name, desc, signature, value);
                }
            }, 0);
            Files.createDirectories(output.resolve(bridge).getParent());
            Files.write(output.resolve(bridge), writer.toByteArray());
        }
        String file = "com/yision/fluidlogistics/content/logistics/factoryGauge/RegisteredFactoryGaugeItem.class";
        try (var zip = new java.util.zip.ZipFile(jar)) {
            picker(output, zip);
            var reader = new ClassReader(zip.getInputStream(zip.getEntry(file)));
            var writer = new ClassWriter(reader, 0);
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                    var visitor = super.visitMethod(access, name, desc, signature, exceptions);
                    if (!name.equals("getFactoryGaugeBlock")) return visitor;
                    visitor.visitCode();
                    visitor.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/factorycontroller/NativeAddonCheck", "gaugeBlock", desc, false);
                    visitor.visitInsn(Opcodes.ARETURN);
                    visitor.visitMaxs(1, 0);
                    visitor.visitEnd();
                    return null;
                }
            }, 0);
            Files.createDirectories(output.resolve(file).getParent());
            Files.write(output.resolve(file), writer.toByteArray());
        }
    }

    // Mirror the production session accessors and the Level redirect. Keep the actual resource
    // menu constructor, ghost inventory, click handling, resolver and screen unmodified otherwise.
    private static void picker(Path output, java.util.zip.ZipFile zip) throws Exception {
        var menu = new org.objectweb.asm.tree.ClassNode();
        var mixin = new org.objectweb.asm.tree.ClassNode();
        var file = "com/yision/fluidlogistics/content/logistics/factoryGauge/ResourceFactoryGaugeSetFilterMenu.class";
        new ClassReader(zip.getInputStream(zip.getEntry(file))).accept(menu, 0);
        try (var stream = WidgetFixture.class.getClassLoader().getResourceAsStream("dev/factorycontroller/mixin/FluidPickerMixin.class")) {
            new ClassReader(stream).accept(mixin, 0);
        }
        menu.interfaces.addAll(mixin.interfaces);
        menu.fields.addAll(mixin.fields);
        for (var method : mixin.methods) {
            if (method.name.equals("<init>") || method.name.equals("factoryController$noImplicitCommit")) continue;
            for (var inst : method.instructions) if (inst instanceof org.objectweb.asm.tree.FieldInsnNode field
                    && field.owner.equals(mixin.name)) field.owner = menu.name;
            method.visibleAnnotations = method.invisibleAnnotations = null;
            menu.methods.add(method);
        }
        int sites = 0;
        for (var method : menu.methods) if (method.name.equals("resolveResourceKey")) {
            var code = method.instructions;
            for (var insn : code.toArray()) if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                    && call.name.equals("level") && call.owner.equals("net/minecraft/world/entity/player/Player")) {
                sites++;
                code.insertBefore(call, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                code.insertBefore(call, new org.objectweb.asm.tree.InsnNode(Opcodes.SWAP));
                code.set(call, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, menu.name, "factoryController$sampleLevel",
                        "(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/level/Level;", false));
            }
        }
        if (sites != 1) throw new AssertionError("Missing FluidLogistics level lookup");
        var out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        menu.accept(out);
        Files.createDirectories(output.resolve(file).getParent());
        Files.write(output.resolve(file), out.toByteArray());
    }

    // Standalone Java has no Mixin launcher. Mirror just the two redirects on a private classpath copy.
    private static void template(Path output, String jar) throws Exception {
        String prefix = "com/molox/createimp/block/template_panel/TemplatePanel";
        String file = prefix + "Behaviour.class";
        try (var zip = new java.util.zip.ZipFile(jar)) {
            // No ClothConfig/FML bootstrap here. Keep Improve's actual config fields and constructors,
            // removing only the absent marker interface and supplying an in-memory getConfig().
            String entry = "com/molox/createimp/CreateImp", config = entry + "Config";
            var settings = new org.objectweb.asm.tree.ClassNode();
            new ClassReader(zip.getInputStream(zip.getEntry(config + ".class"))).accept(settings, 0);
            settings.interfaces.remove("me/shedaniel/autoconfig/ConfigData");
            var configWriter = new ClassWriter(0);
            settings.accept(configWriter);
            Files.createDirectories(output.resolve(entry).getParent());
            Files.write(output.resolve(config + ".class"), configWriter.toByteArray());
            var owner = new ClassWriter(0);
            owner.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, entry, null, "java/lang/Object", null);
            owner.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "fixture", "L" + config + ";", null, null).visitEnd();
            var getter = owner.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getConfig", "()L" + config + ";", null, null);
            getter.visitCode();
            getter.visitFieldInsn(Opcodes.GETSTATIC, entry, "fixture", "L" + config + ";");
            getter.visitInsn(Opcodes.ARETURN);
            getter.visitMaxs(1, 0);
            getter.visitEnd();
            owner.visitEnd();
            Files.write(output.resolve(entry + ".class"), owner.toByteArray());
            // The native material calculator casts ordinary ingredients to this Improve mixin interface.
            // Copy only its upstream boolean and two accessors; leave the request ticker untouched.
            var mixin = new org.objectweb.asm.tree.ClassNode();
            new ClassReader(zip.getInputStream(zip.getEntry("com/molox/createimp/mixin/MixinFactoryPanelBehaviour.class"))).accept(mixin, 0);
            var target = new org.objectweb.asm.tree.ClassNode();
            String base = "com/simibubi/create/content/logistics/factoryBoard/FactoryPanelBehaviour.class";
            try (var in = WidgetFixture.class.getClassLoader().getResourceAsStream(base)) { new ClassReader(in).accept(target, 0); }
            target.interfaces.add("com/molox/createimp/util/IFactoryPanelBehaviourDemandMode");
            target.fields.add(mixin.fields.stream().filter(f -> f.name.equals("createimp$demandMode")).findFirst().orElseThrow());
            for (var method : mixin.methods) if (method.name.equals("createimp$isDemandMode") || method.name.equals("createimp$setDemandMode")) {
                for (var inst : method.instructions) if (inst instanceof org.objectweb.asm.tree.FieldInsnNode field) field.owner = target.name;
                target.methods.add(method);
            }
            var transformed = new ClassWriter(0);
            target.accept(transformed);
            Files.createDirectories(output.resolve(base).getParent());
            Files.write(output.resolve(base), transformed.toByteArray());
            var reader = new ClassReader(zip.getInputStream(zip.getEntry(file)));
            var writer = new ClassWriter(reader, 0);
            var hits = new java.util.HashSet<String>();
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public void visit(int v, int access, String name, String sig, String parent, String[] interfaces) {
                    var all = java.util.Arrays.copyOf(interfaces, interfaces.length + 1);
                    all[interfaces.length] = "dev/factorycontroller/TemplateOrders$Isolated";
                    super.visit(v, access, name, sig, parent, all);
                }
                @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                    var visitor = super.visitMethod(access, name, desc, signature, exceptions);
                    if (!name.equals("keepAlive") && !name.equals("collectOrderableTemplates")) return visitor;
                    return new MethodVisitor(Opcodes.ASM9, visitor) {
                        @Override public void visitMethodInsn(int op, String owner, String method, String descriptor, boolean itf) {
                            if (op == Opcodes.INVOKEVIRTUAL && owner.equals(prefix + "Behaviour") && method.equals("getPanelPosition")
                                    && descriptor.equals("()L" + prefix + "Position;")) {
                                if (!hits.add(name)) throw new AssertionError("Duplicate call site");
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/factorycontroller/TemplateOrders", "key", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
                                super.visitTypeInsn(Opcodes.CHECKCAST, prefix + "Position");
                            } else super.visitMethodInsn(op, owner, method, descriptor, itf);
                        }
                    };
                }
            }, 0);
            if (hits.size() != 2) throw new AssertionError("Missing Improve call site");
            Files.createDirectories(output.resolve(file).getParent());
            Files.write(output.resolve(file), writer.toByteArray());
        }
    }
}
