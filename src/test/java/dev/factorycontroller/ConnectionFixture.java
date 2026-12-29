package dev.factorycontroller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.ToIntFunction;
import java.util.zip.ZipFile;

import com.mojang.serialization.Codec;
import com.mojang.serialization.Lifecycle;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Standalone test JVM only. Use Deployer's real codec decorator and path parser, not a SWNE lookalike. */
public final class ConnectionFixture {
    private static final String LIB = "net/liukrast/deployer/lib/";
    private static final String MIXIN = LIB + "mixin/FactoryPanelConnectionMixin";
    private static final String SELF = "dev/factorycontroller/ConnectionFixture";

    public static Codec<?> wrap(Codec<?> base) throws ReflectiveOperationException {
        var ctor = Class.forName(MIXIN.replace('/', '.') + "$1").getDeclaredConstructor(Codec.class);
        ctor.setAccessible(true);
        return (Codec<?>) ctor.newInstance(base);
    }

    public static Registry<Object> modes() throws ReflectiveOperationException {
        var registry = new MappedRegistry<Object>(ResourceKey.createRegistryKey(ResourceLocation.parse("test:modes")), Lifecycle.stable());
        var ctor = Class.forName("net.liukrast.deployer.lib.logistics.board.connection.PanelConnection").getConstructor(ToIntFunction.class);
        for (var id : java.util.List.of("deployer:stock_connection", "deployer:redstone"))
            Registry.register(registry, id, ctor.newInstance((ToIntFunction<Object>) ignored -> 0));
        return registry.freeze();
    }

    static void install(Path output) throws Exception {
        var target = new ClassNode();
        var mixin = new ClassNode();
        try (var jar = new ZipFile(System.getProperty("draftDeployer"));
             var in = ConnectionFixture.class.getClassLoader().getResourceAsStream("com/simibubi/create/content/logistics/factoryBoard/FactoryPanelConnection.class")) {
            new ClassReader(in).accept(target, 0);
            new ClassReader(jar.getInputStream(jar.getEntry(MIXIN + ".class"))).accept(mixin, 0);
        }
        target.interfaces.add(LIB + "mixinExtensions/FPCExtension");
        for (var f : mixin.fields) if (f.name.startsWith("deployer$")) target.fields.add(f);
        for (var m : mixin.methods) if (m.name.startsWith("deployer$get") || m.name.startsWith("deployer$set")) {
            for (var instruction : m.instructions) if (instruction instanceof FieldInsnNode f && MIXIN.equals(f.owner)) f.owner = target.name;
            target.methods.add(m);
        }
        for (var m : target.methods) {
            var code = m.instructions;
            if (m.name.equals("<clinit>")) for (var i : code.toArray()) if (i.getOpcode() == Opcodes.PUTSTATIC && ((FieldInsnNode) i).name.equals("CODEC"))
                code.insertBefore(i, new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "wrap", "(Lcom/mojang/serialization/Codec;)Lcom/mojang/serialization/Codec;", false));
            if (m.name.equals("<init>") && m.desc.endsWith("II)V")) {
                var end = code.getLast();
                while (end.getOpcode() != Opcodes.RETURN) end = end.getPrevious();
                code.insertBefore(end, new VarInsnNode(Opcodes.ALOAD, 0));
                code.insertBefore(end, new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/List", "of", "()Ljava/util/List;", true));
                code.insertBefore(end, new FieldInsnNode(Opcodes.PUTFIELD, target.name, "deployer$drawnPath", "Ljava/util/List;"));
            }
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        target.accept(writer);
        write(output, target.name, writer);
        // Only the two permitted registry entries. Do not boot FML or register anything globally.
        var name = LIB + "registry/DeployerRegistries";
        var stub = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        stub.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        String reg = "Lnet/minecraft/core/Registry;";
        stub.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "PANEL_CONNECTION", reg, null, null).visitEnd();
        var init = stub.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        init.visitCode();
        init.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "modes", "()" + reg, false);
        init.visitFieldInsn(Opcodes.PUTSTATIC, name, "PANEL_CONNECTION", reg);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        stub.visitEnd();
        write(output, name, stub);
    }

    private static void write(Path root, String name, ClassWriter writer) throws Exception {
        var file = root.resolve(name + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, writer.toByteArray());
    }
}
