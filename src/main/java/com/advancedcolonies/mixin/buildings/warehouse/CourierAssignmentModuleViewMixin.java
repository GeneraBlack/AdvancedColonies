package com.advancedcolonies.mixin.buildings.warehouse;

import com.advancedcolonies.buildings.common.BuildingCapacityHelper;
import com.advancedcolonies.buildings.warehouse.ICourierAssignmentModuleViewAccess;
import com.advancedcolonies.buildings.warehouse.MultiWarehouseLogisticsHelper;
import com.minecolonies.api.colony.ICitizenDataView;
import com.minecolonies.api.colony.buildings.modules.AbstractBuildingModuleView;
import com.minecolonies.api.colony.jobs.ModJobs;
import com.minecolonies.core.colony.buildings.moduleviews.CourierAssignmentModuleView;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

/**
 * Thin client-side Mixin hook on {@link CourierAssignmentModuleView} ensuring the
 * Warehouse GUI displays the scaled courier capacity and allows reassigning Couriers
 * directly between Warehouses without an empty list.
 */
@Mixin(value = CourierAssignmentModuleView.class, remap = false)
public abstract class CourierAssignmentModuleViewMixin
        extends AbstractBuildingModuleView
        implements ICourierAssignmentModuleViewAccess {

    @Shadow(remap = false)
    private Set<Integer> workerIDs;

    @Override
    public void advancedColonies$removeWorkerIdLocally(final int citizenId) {
        if (this.workerIDs != null) {
            this.workerIDs.remove(citizenId);
        }
    }

    @Inject(method = "getMaxInhabitants", at = @At("RETURN"), cancellable = true, remap = false)
    private void advancedcolonies$scaleClientCourierMax(final CallbackInfoReturnable<Integer> cir) {
        if (this.buildingView != null) {
            final int effective = BuildingCapacityHelper.computeWarehouseCourierMax(
                    this.buildingView.getBuildingLevel(),
                    cir.getReturnValue());
            if (effective != cir.getReturnValue()) {
                cir.setReturnValue(effective);
            }
        }
    }

    @Inject(method = "addCitizen", at = @At("HEAD"), remap = false)
    private void advancedcolonies$syncOtherWarehouseViewsOnAssign(
            @NotNull final ICitizenDataView citizen,
            final CallbackInfo ci) {
        MultiWarehouseLogisticsHelper.onClientCourierAdded((CourierAssignmentModuleView) (Object) this, citizen.getId());
    }

    @Inject(method = "canAssign", at = @At("HEAD"), cancellable = true, remap = false)
    private void advancedcolonies$allowReassigningEmployedCouriers(
            final ICitizenDataView citizen,
            final CallbackInfoReturnable<Boolean> cir) {
        final boolean assignable = !citizen.isChild()
                && citizen.getJobView() != null
                && citizen.getJobView().getEntry() == ModJobs.delivery.get();
        cir.setReturnValue(assignable);
    }
}
