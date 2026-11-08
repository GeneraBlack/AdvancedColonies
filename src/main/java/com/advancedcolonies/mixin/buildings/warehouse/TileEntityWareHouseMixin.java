package com.advancedcolonies.mixin.buildings.warehouse;

import com.advancedcolonies.buildings.warehouse.MultiWarehouseLogisticsHelper;
import com.minecolonies.api.inventory.InventoryCitizen;
import com.minecolonies.api.tileentities.AbstractTileEntityRack;
import com.minecolonies.core.tileentities.TileEntityWareHouse;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Thin Mixin hook on {@link TileEntityWareHouse} allowing Couriers to overflow-dump
 * items into secondary Warehouses when their primary Warehouse has no free rack slots.
 */
@Mixin(value = TileEntityWareHouse.class, remap = false)
public abstract class TileEntityWareHouseMixin {

    @Redirect(
            method = "dumpInventoryIntoWareHouse",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/minecolonies/core/tileentities/TileEntityWareHouse;getRackForStack(Lnet/minecraft/world/item/ItemStack;)Lcom/minecolonies/api/tileentities/AbstractTileEntityRack;"
            ),
            remap = false
    )
    private AbstractTileEntityRack advancedcolonies$findRackWithMultiWarehouseOverflow(
            final TileEntityWareHouse self,
            final ItemStack stack) {
        return MultiWarehouseLogisticsHelper.getRackWithMultiWarehouseFallback(self, stack);
    }

    @Inject(method = "dumpInventoryIntoWareHouse", at = @At("TAIL"), remap = false)
    private void advancedcolonies$dumpRemainingPartialStacksAcrossWarehouses(
            @NotNull final InventoryCitizen inventoryCitizen,
            final CallbackInfo ci) {
        final TileEntityWareHouse self = (TileEntityWareHouse) (Object) this;
        MultiWarehouseLogisticsHelper.dumpRemainingItemsAcrossWarehouses(self, inventoryCitizen);
    }
}
