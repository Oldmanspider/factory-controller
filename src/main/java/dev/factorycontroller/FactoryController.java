package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSetItemMenu;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBlockItem;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.extensions.IMenuTypeExtension;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

@Mod(FactoryController.MOD_ID)
public final class FactoryController {
    public static final String MOD_ID = "factory_controller";
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MOD_ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MOD_ID);
    private static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, MOD_ID);
    private static final DeferredRegister<MenuType<?>> MENUS = DeferredRegister.create(Registries.MENU, MOD_ID);

    public static final DeferredHolder<Block, FactoryControllerBlock> FACTORY_CONTROLLER =
            BLOCKS.registerBlock("factory_controller", FactoryControllerBlock::new,
                    Block.Properties.of().strength(2.0f).sound(SoundType.METAL));
    public static final DeferredHolder<Item, LogisticallyLinkedBlockItem> FACTORY_CONTROLLER_ITEM = ITEMS.register(
            "factory_controller", () -> new LogisticallyLinkedBlockItem(FACTORY_CONTROLLER.get(), new Item.Properties()));
    public static final DeferredHolder<MenuType<?>, MenuType<FactoryControllerMenu>> MENU =
            MENUS.register("factory_controller", () -> IMenuTypeExtension.create(FactoryControllerMenu::new));
    static final DeferredHolder<MenuType<?>, MenuType<FactoryPanelSetItemMenu>> PANEL_PICKER =
            MENUS.register("panel_picker", () -> IMenuTypeExtension.create(PickerSession::client));
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<FactoryControllerBlockEntity>> FACTORY_CONTROLLER_BE =
            BLOCK_ENTITIES.register("factory_controller", () -> BlockEntityType.Builder.of(
                    FactoryControllerBlockEntity::new, FACTORY_CONTROLLER.get()).build(null));

    public FactoryController(IEventBus bus, ModContainer container) {
        container.registerConfig(ModConfig.Type.SERVER, FactoryLimits.SPEC, "factory_controller-server.toml");
        BLOCKS.register(bus);
        ITEMS.register(bus);
        BLOCK_ENTITIES.register(bus);
        MENUS.register(bus);
        bus.addListener(FactoryController::addToCreativeTab);
        bus.addListener(AddonCompatibility::setup);
        bus.addListener(AddonCompatibility::discover);
        bus.addListener(LayoutAction::register);
        NeoForge.EVENT_BUS.addListener(FactoryNetworks::onServerTick);
        NeoForge.EVENT_BUS.addListener(FactoryNetworks::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(FactoryLevel::cancelExplosion);
        NeoForge.EVENT_BUS.addListener(VirtualTickers::tagsUpdated);
        NeoForge.EVENT_BUS.addListener(FactoryControllerMenu::refreshOverview);
    }

    private static void addToCreativeTab(BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey().equals(CreativeModeTabs.FUNCTIONAL_BLOCKS)) {
            event.accept(FACTORY_CONTROLLER_ITEM.get());
        }
    }
}
