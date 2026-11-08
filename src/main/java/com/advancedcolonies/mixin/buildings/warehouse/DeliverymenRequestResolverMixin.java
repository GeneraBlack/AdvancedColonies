package com.advancedcolonies.mixin.buildings.warehouse;

import com.advancedcolonies.buildings.warehouse.MultiWarehouseLogisticsHelper;
import com.minecolonies.api.colony.requestsystem.manager.IRequestManager;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.deliveryman.IDeliverymanRequestable;
import com.minecolonies.core.colony.requestsystem.resolvers.DeliverymenRequestResolver;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Thin Mixin hook on {@link DeliverymenRequestResolver} allowing Couriers from active
 * Warehouses to rescue stranded {@code Delivery} requests in 0-courier Warehouses and
 * normalizing suitability metrics by assigned courier count.
 */
@Mixin(value = DeliverymenRequestResolver.class, remap = false)
public abstract class DeliverymenRequestResolverMixin<R extends IDeliverymanRequestable> {

    @Inject(method = "canResolveRequest", at = @At("HEAD"), cancellable = true, remap = false)
    private void advancedcolonies$allowRescuingZeroCourierWarehouseDeliveries(
            @NotNull final IRequestManager manager,
            final IRequest<? extends R> requestToCheck,
            final CallbackInfoReturnable<Boolean> cir) {
        final DeliverymenRequestResolver<?> self = (DeliverymenRequestResolver<?>) (Object) this;
        cir.setReturnValue(MultiWarehouseLogisticsHelper.canDeliverymenResolverAcceptRequest(
                self,
                manager,
                requestToCheck));
    }

    @Inject(method = "getSuitabilityMetric", at = @At("RETURN"), cancellable = true, remap = false)
    private void advancedcolonies$normalizeSuitabilityByCourierCount(
            @NotNull final IRequestManager manager,
            @NotNull final IRequest<? extends R> request,
            final CallbackInfoReturnable<Integer> cir) {
        final DeliverymenRequestResolver<?> self = (DeliverymenRequestResolver<?>) (Object) this;
        final int improved = MultiWarehouseLogisticsHelper.computeDeliverymenSuitabilityMetric(
                self,
                manager,
                request,
                cir.getReturnValueI());
        if (improved != cir.getReturnValueI()) {
            cir.setReturnValue(improved);
        }
    }
}
