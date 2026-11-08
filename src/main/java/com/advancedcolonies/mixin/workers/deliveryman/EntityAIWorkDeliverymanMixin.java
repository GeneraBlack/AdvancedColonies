package com.advancedcolonies.mixin.workers.deliveryman;

import com.advancedcolonies.buildings.warehouse.MultiWarehouseLogisticsHelper;
import com.advancedcolonies.workers.deliveryman.DeliverymanLogisticsOptimizer;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.entity.ai.statemachine.states.IAIState;
import com.minecolonies.core.colony.buildings.workerbuildings.BuildingDeliveryman;
import com.minecolonies.core.colony.jobs.JobDeliveryman;
import com.minecolonies.core.entity.ai.workers.AbstractEntityAIInteract;
import com.minecolonies.core.entity.ai.workers.service.EntityAIWorkDeliveryman;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Thin Mixin hook on {@link EntityAIWorkDeliveryman} delegating parallel delivery
 * batching, consecutive hut pickup chaining, immediate multi-warehouse auto-assignment,
 * and overflow dump warehouse selection to {@link DeliverymanLogisticsOptimizer}.
 */
@Mixin(value = EntityAIWorkDeliveryman.class, remap = false)
public abstract class EntityAIWorkDeliverymanMixin
        extends AbstractEntityAIInteract<JobDeliveryman, BuildingDeliveryman> {

    protected EntityAIWorkDeliverymanMixin(@NotNull final JobDeliveryman job) {
        super(job);
    }

    @Shadow(remap = false)
    protected abstract boolean cannotHoldMoreItems();

    @Inject(method = "getAndCheckWareHouse", at = @At("RETURN"), cancellable = true, remap = false)
    private void advancedcolonies$autoAssignWarehouseIfMissing(final CallbackInfoReturnable<IWareHouse> cir) {
        if (cir.getReturnValue() == null && this.job != null) {
            final IWareHouse assigned = MultiWarehouseLogisticsHelper.tryImmediateAutoAssignCourier(this.job);
            if (assigned != null) {
                cir.setReturnValue(assigned);
            }
        }
    }

    @Redirect(
            method = "dump",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/minecolonies/core/entity/ai/workers/service/EntityAIWorkDeliveryman;getAndCheckWareHouse()Lcom/minecolonies/api/colony/buildings/workerbuildings/IWareHouse;"
            ),
            remap = false
    )
    private IWareHouse advancedcolonies$resolveBestDumpWarehouse(final EntityAIWorkDeliveryman self) {
        return DeliverymanLogisticsOptimizer.resolveBestDumpWarehouse(this.job, this.worker);
    }

    @Redirect(
            method = "prepareDelivery",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/minecolonies/core/colony/jobs/JobDeliveryman;getMaxParallelDeliveries()I"
            ),
            remap = false
    )
    private int advancedcolonies$expandParallelDeliveryLimit(final JobDeliveryman jobInstance) {
        final int effectiveSkill = DeliverymanLogisticsOptimizer.getEffectiveParallelDeliverySkillLevel(this.getSecondarySkillLevel());
        return Math.max(jobInstance.getMaxParallelDeliveries(), 1 + (effectiveSkill / 5));
    }

    @Inject(
            method = "pickup",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/minecolonies/core/colony/jobs/JobDeliveryman;finishRequest(Z)V",
                    ordinal = 1,
                    shift = At.Shift.AFTER
            ),
            cancellable = true,
            remap = false
    )
    private void advancedcolonies$chainConsecutivePickups(final CallbackInfoReturnable<IAIState> cir) {
        final IAIState chainedState = DeliverymanLogisticsOptimizer.tryChainNextPickup(
                this.job,
                this.worker,
                this.cannotHoldMoreItems());
        if (chainedState != null) {
            cir.setReturnValue(chainedState);
        }
    }
}
