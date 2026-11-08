package com.advancedcolonies.mixin.buildings.warehouse;

import com.advancedcolonies.buildings.warehouse.MultiWarehouseLogisticsHelper;
import com.minecolonies.api.colony.requestsystem.manager.IRequestManager;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.IDeliverable;
import com.minecolonies.core.colony.buildings.workerbuildings.BuildingWareHouse;
import com.minecolonies.core.colony.requestsystem.resolvers.core.AbstractWarehouseRequestResolver;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Thin Mixin hook on {@link AbstractWarehouseRequestResolver} fixing multi-warehouse
 * request chain validation, preventing double-counting of ancestor Warehouses, preventing
 * 0-courier Warehouses from stealing requests, and improving stock-completeness suitability metrics.
 */
@Mixin(value = AbstractWarehouseRequestResolver.class, remap = false)
public abstract class AbstractWarehouseRequestResolverMixin {

    @Shadow(remap = false)
    protected abstract int getWarehouseInternalCount(
            BuildingWareHouse wareHouse,
            IRequest<? extends IDeliverable> requestToCheck);

    @Inject(method = "isRequestChainValid", at = @At("HEAD"), cancellable = true, remap = false)
    private void advancedcolonies$validateWarehouseRequestChain(
            @NotNull final IRequestManager manager,
            final IRequest<?> requestToCheck,
            final CallbackInfoReturnable<Boolean> cir) {
        final AbstractWarehouseRequestResolver self = (AbstractWarehouseRequestResolver) (Object) this;
        cir.setReturnValue(MultiWarehouseLogisticsHelper.isWarehouseRequestChainValid(self, manager, requestToCheck));
    }

    @Inject(method = "canResolveRequest", at = @At("RETURN"), cancellable = true, remap = false)
    private void advancedcolonies$validateMultiWarehouseResolution(
            @NotNull final IRequestManager manager,
            final IRequest<? extends IDeliverable> requestToCheck,
            final CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            final AbstractWarehouseRequestResolver self = (AbstractWarehouseRequestResolver) (Object) this;
            final boolean allowed = MultiWarehouseLogisticsHelper.shouldAllowWarehouseResolution(
                    self,
                    manager,
                    requestToCheck,
                    wh -> this.getWarehouseInternalCount(wh, requestToCheck));
            if (!allowed) {
                cir.setReturnValue(false);
            }
        }
    }

    @Inject(method = "getSuitabilityMetric", at = @At("RETURN"), cancellable = true, remap = false)
    private void advancedcolonies$computeMultiWarehouseSuitability(
            @NotNull final IRequestManager manager,
            @NotNull final IRequest<? extends IDeliverable> request,
            final CallbackInfoReturnable<Integer> cir) {
        final AbstractWarehouseRequestResolver self = (AbstractWarehouseRequestResolver) (Object) this;
        final int improved = MultiWarehouseLogisticsHelper.computeWarehouseSuitabilityMetric(
                self,
                manager,
                request,
                cir.getReturnValueI(),
                wh -> this.getWarehouseInternalCount(wh, request));
        if (improved != cir.getReturnValueI()) {
            cir.setReturnValue(improved);
        }
    }
}
