package dev.factorycontroller;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import dev.engine_room.flywheel.lib.model.baked.PartialModel;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.createmod.catnip.render.SuperByteBuffer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;

/** Command spy at the GPU boundary. This is not a pixel or model test. */
public final class NativeRenderCheck {
    private static final List<String> layers = new ArrayList<>();
    private static final List<Integer> colors = new ArrayList<>();
    private static FactoryPanelPosition expected;
    private static int submitted, rotations, offsets;
    public static RenderType translucent() { layers.add("translucent"); return null; }
    public static RenderType additive() { layers.add("additive"); return null; }
    public static SuperByteBuffer partial(PartialModel model, BlockState state) {
        return (SuperByteBuffer) Proxy.newProxyInstance(NativeRenderCheck.class.getClassLoader(),
                new Class<?>[]{SuperByteBuffer.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "rotateCentered" -> rotations++;
                        case "translate" -> {
                            assert (double)args[0] == expected.slot().xOffset * .5 && (double)args[1] == 0
                                    && (double)args[2] == expected.slot().yOffset * .5;
                            offsets++;
                        }
                        case "color" -> colors.add((int)args[0] << 16 | (int)args[1] << 8 | (int)args[2]);
                        case "light" -> { assert (int)args[0] == 15728880; }
                        case "overlay" -> { assert (int)args[0] == 79; }
                        case "renderInto" -> {
                            var mat = ((PoseStack)args[0]).last().pose();
                            assert mat.m30() == 9 && mat.m31() == 17 && mat.m32() == 25 : mat;
                            submitted++;
                        }
                        default -> throw new AssertionError(method);
                    }
                    return proxy;
                });
    }
    static void dark(ClientFactoryLevel client, FactorySnapshot snapshot) {
        for (var gauge : snapshot.gauges()) {
            expected = gauge.key();
            layers.clear(); colors.clear(); submitted = offsets = rotations = 0;
            NativePanelRender.draw(client, expected, gauge.device(), new BlockPos(1, 3, 5), new Matrix4f().translation(10, 20, 30),
                    type -> null, 15728880, 79);
            if (gauge.device().type() == NativeFrame.Type.LED) {
                assert gauge.device().output() == 0 && colors.equals(List.of(0x282828));
                assert layers.equals(List.of("translucent")) && submitted == 1;
            } else assert submitted == 0 && layers.isEmpty() : gauge.device();
        }
    }
    static void run(ClientFactoryLevel client, FactorySnapshot snapshot, FactoryPanelPosition mid) {
        var view = new Matrix4f().translation(10, 20, 30);
        for (var gauge : snapshot.gauges()) {
            var readout = NativePanelRender.readout(client, gauge);
            assert readout.icon() != net.minecraft.world.item.Items.AIR && !readout.value().getString().isEmpty();
            expected = gauge.key();
            layers.clear(); colors.clear(); submitted = offsets = rotations = 0;
            NativePanelRender.draw(client, expected, gauge.device(), new BlockPos(1, 3, 5), view, type -> null, 15728880, 79);
            assert submitted == 2 && offsets == 2 && rotations == 6 : gauge.device() + " " + submitted;
            assert layers.equals(List.of("translucent", "additive"));
            assert view.equals(new Matrix4f().translation(10, 20, 30));
            if (gauge.device().type() == NativeFrame.Type.LED) {
                assert colors.size() == 2 && colors.getFirst() == gauge.device().output();
            }
        }
        assert snapshot.gauges().size() == 3 && client.behaviour(mid) != null;
        System.out.println("PASS: upstream LED and Create bulb commands, dark/disabled, slot offsets, three rotations and two light passes (GPU sinks stubbed)");
    }
}
