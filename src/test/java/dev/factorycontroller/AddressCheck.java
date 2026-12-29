package dev.factorycontroller;

import java.util.List;
import java.util.UUID;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.items.ItemStackHandler;

/** FML-only entry. Never put any optional provider, player or replacement registry in the probe. */
public final class AddressCheck {
    static final FactoryPanelPosition STOCK = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
    static final FactoryPanelPosition FLUID = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_RIGHT);
    static final FactoryPanelPosition TEMPLATE = new FactoryPanelPosition(BlockPos.ZERO.east(), PanelSlot.TOP_LEFT);

    public static void run() throws Exception { exercise(false); }
    private static void exercise(boolean client) throws Exception {
        if (!AddressCheck.class.desiredAssertionStatus()) throw new AssertionError();
        net.neoforged.fml.config.ConfigTracker.INSTANCE.loadDefaultServerConfigs();
        var host = new TestHost();
        var access = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var id = UUID.randomUUID();
        var world = new FactoryWorld(host,id);
        var book = new LayoutBook(host,id,()->{});
        try {
            assert world.setBlock(STOCK.pos(), AllBlocks.FACTORY_GAUGE.getDefaultState());
            assert world.enablePanel(STOCK);
            assert world.panelAt(STOCK).setFilter(new ItemStack(Items.IRON_INGOT));
            world.panelAt(STOCK).recipeAddress = "仓库";
            boolean mixed = AddonCompatibility.IMPROVE.installed() && AddonCompatibility.FLUID.installed();
            if (mixed) {
                var block = BuiltInRegistries.BLOCK.stream().filter(b -> Templates.block(b.defaultBlockState())).findFirst().orElseThrow();
                assert world.setBlock(TEMPLATE.pos(), block.defaultBlockState());
                var tag = new CompoundTag();
                var slot = new CompoundTag();
                slot.put("Filter",new ItemStack(Items.IRON_BLOCK).save(access));
                slot.putInt("RecipeOutput",1);
                slot.putString("RecipeAddress","模板");
                tag.put("top_left",slot);
                world.templateAt(TEMPLATE.pos()).read(tag,id,access);
                assert PanelDevices.add(world,world.boardAt(FLUID.pos()),FLUID.slot(),new ItemStack(FluidGauges.item()));
                var water = BuiltInRegistries.ITEM.get(ResourceLocation.parse("fluidlogistics:fluid_proxy/minecraft/water"));
                assert FluidGauges.proxy(water) && world.panelAt(FLUID).setFilter(new ItemStack(water));
                world.panelAt(FLUID).recipeAddress = "水站";
            }
            var saved = new CompoundTag();
            var entry = new CompoundTag();
            entry.putString("Name","test"); entry.put("World",world.save(access));
            var rows = new net.minecraft.nbt.ListTag();
            rows.add(entry); saved.put("FactoryLayouts",rows);
            book.append(saved,access,false);
            var row = book.entries().getFirst();
            var inventory = new ItemStackHandler(0);
            for (var key : mixed ? List.of(STOCK,TEMPLATE,FLUID) : List.of(STOCK)) {
                String old = key == STOCK ? "仓库" : key == TEMPLATE ? "模板" : "水站";
                var query = new AddressQuery(9,3,row.contentVersion(),key,UUID.randomUUID());
                assert old.equals(query.read(row.world())) : key;
                var session = new PanelSession(9,3,row.contentVersion(),row.world(),row.world().geometryVersion());
                var gate = new AddressQuery.Gate();
                assert gate.open(query,session,row,false).address() == null;
                assert gate.open(query,new PanelSession(9,4,session.revision(),session.world(),session.geometry()),row,true).address() == null;
                assert gate.open(query,new PanelSession(9,3,session.revision(),session.world(),session.geometry()+1),row,true).address() == null;
                var missing = new AddressQuery(9,3,row.contentVersion(),new FactoryPanelPosition(BlockPos.ZERO.above(),key.slot()),UUID.randomUUID());
                assert gate.open(missing,session,row,true).address() == null;
                var submit = new AddressQuery.Submit(query.nonce(),query.change(old,"",null,null));
                assert !gate.consume(submit,row);
                assert old.equals(gate.open(query,session,row,true).address());
                assert gate.consume(submit,row) && !gate.consume(submit,row);
                assert old.equals(gate.open(query,session,row,true).address());
                gate.cancel();
                assert !gate.consume(submit,row);
                var invalid = new PanelForm(PanelForm.Operation.SAVE,1,-1,List.of(new PanelForm.Input(missing.key(),1)),List.of(),false,false);
                assert !book.editGauge(row,query.change(old,"",invalid,null),ItemStack.EMPTY,inventory,access).isEmpty();
                assert row.contentVersion() == query.revision() && row.world() == session.world() && old.equals(query.read(row.world()));
                if (client) Client.display(row.world(), query, access, old);
                var change = query.change(old,old+" 2",null,null);
                String status = book.editGauge(row,change,ItemStack.EMPTY,inventory,access);
                assert status.isEmpty() : status;
                assert book.editGauge(row,change,ItemStack.EMPTY,inventory,access).equals("changed");
                var next = new AddressQuery(9,3,row.contentVersion(),key,UUID.randomUUID());
                assert (old+" 2").equals(next.read(row.world()));
                if (client) Client.display(row.world(),next,access,old+" 2");
                var clear = next.change(old+" 2","",null,null);
                assert book.editGauge(row,clear,ItemStack.EMPTY,inventory,access).isEmpty();
                assert "".equals(next.read(row.world()));
                var configure = new PanelForm(PanelForm.Operation.SAVE,key == FLUID ? 1000 : 2,-1,
                        List.of(),List.of(),false,false,key == FLUID ? new FluidSettings(16000,500,4000,1000,true) : null);
                for (String value : List.of(old,old,"")) {
                    var current = new AddressQuery(9,3,row.contentVersion(),key,UUID.randomUUID());
                    var edit = current.change(current.read(row.world()),value,configure,null);
                    var result = book.editGauge(row,edit,ItemStack.EMPTY,inventory,access);
                    assert result.isEmpty() : key + " " + result;
                    assert value.equals(current.read(row.world()));
                }
                var copy = new FactoryWorld(host,id,row.world().save(access),access);
                try {
                    assert next.read(copy) == null; // unpublished
                    copy.publish();
                    var again = new AddressQuery(9,3,row.contentVersion(),key,UUID.randomUUID());
                    assert "".equals(again.read(copy));
                    if (client) Client.display(copy,again,access,"");
                    copy.start(net.minecraft.world.level.Level.OVERWORLD,BlockPos.ZERO);
                    assert again.read(copy) == null;
                } finally { copy.release(); }
                System.out.println("PROBE PASS address " + (key==STOCK?"stock":key==FLUID?"fluid":"template")
                        + " denied, stale, single-use, rollback, edit, clear, combined set/keep/clear, reload, paused-only; detached draft=" + client);
            }
        } finally { book.releaseWorlds(); world.release(); }
    }

    public static final class Client extends net.neoforged.neoforge.internal.CommonModLoader {
        public static void run() throws Exception {
            begin(() -> {},false);
            // No resource reload in a headless client. Run the upstream common bootstrap, not a replacement registry.
            var catalog = new PanelCatalog.Builder();
            if (AddonCompatibility.FLUID.installed()) {
                for (var type : List.of("packager.PackageResources", "factorygauge.FactoryGauges"))
                    Class.forName("com.yision.fluidlogistics.api." + type).getMethod("bootstrap").invoke(null);
                FluidGauges.register(catalog);
            }
            PanelDevices.install(catalog, null);
            exercise(true);
        }
        static void display(FactoryWorld world, AddressQuery query, RegistryAccess access, String expected) throws Exception {
            var view = FactorySnapshot.devices(world,false);
            var gauge = new GaugeControls(view).gauge(query.key());
            try (var mirror = new ClientFactoryLevel(new TestHost(true))) {
                mirror.update(view,access);
                var local = mirror.behaviour(query.key());
                var address = query.read(world);
                if (query.key() == TEMPLATE) {
                    var draft = AddonPage.display(mirror,gauge,address);
                    assert expected.equals(TemplateEdit.Fields.ADDRESS.get(draft));
                    assert "".equals(TemplateEdit.Fields.ADDRESS.get(local));
                } else {
                    var panel = (FactoryPanelBehaviour)local;
                    var draft = query.key()==STOCK ? VirtualPanelScreen.display(panel,gauge,address)
                            : (FactoryPanelBehaviour)AddonPage.display(mirror,gauge,address);
                    assert expected.equals(draft.recipeAddress) && panel.recipeAddress.isEmpty();
                }
            }
        }
    }
}
