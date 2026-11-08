package com.advancedcolonies.mixin.buildings.warehouse;

import com.advancedcolonies.buildings.warehouse.MultiWarehouseLogisticsHelper;
import com.minecolonies.api.colony.requestsystem.manager.IRequestManager;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.deliveryman.Pickup;
import com.minecolonies.core.colony.requestsystem.resolvers.PickupRequestResolver;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Thin Mixin hook on {@link PickupRequestResolver} improving pickup routing across
 * multiple Warehouses by factoring in free rack capacity and courier queue load.
 */
@Mixin(value = PickupRequestResolver.class, remap = false)
public abstract class PickupRequestResolverMixin {

    @Inject(method = "getSuitabilityMetric", at = @At("RETURN"), cancellable = true, remap = false)
    private void advancedcolonies$computeMultiWarehousePickupSuitability(
            @NotNull final IRequestManager manager,
            @NotNull final IRequest<? extends Pickup> request,
            final CallbackInfoReturnable<Integer> cir) {
        final PickupRequestResolver self = (PickupRequestResolver) (Object) this;
        final int improved = MultiWarehouseLogisticsHelper.computePickupSuitabilityMetric(
                self,
                manager,
                request,
                cir.getReturnValueI());
        if (improved != cir.getReturnValueI()) {
            cir.setReturnValue(improved);
        }
    }
}
