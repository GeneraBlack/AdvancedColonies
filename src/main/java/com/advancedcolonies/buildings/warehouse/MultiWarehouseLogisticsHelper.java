package com.advancedcolonies.buildings.warehouse;

import com.minecolonies.api.colony.ICitizenData;
import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.IColonyView;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.ICommonBuilding;
import com.minecolonies.api.colony.buildings.views.IBuildingView;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.colony.jobs.ModJobs;
import com.minecolonies.api.colony.requestsystem.location.ILocation;
import com.minecolonies.api.colony.requestsystem.manager.IRequestManager;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.IDeliverable;
import com.minecolonies.api.colony.requestsystem.requestable.deliveryman.Pickup;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.api.inventory.InventoryCitizen;
import com.minecolonies.api.tileentities.AbstractTileEntityRack;
import com.minecolonies.api.tileentities.AbstractTileEntityWareHouse;
import com.minecolonies.api.util.BlockPosUtil;
import com.minecolonies.api.util.InventoryUtils;
import com.minecolonies.api.util.ItemStackUtils;
import com.minecolonies.api.util.WorldUtil;
import com.minecolonies.core.colony.Colony;
import com.minecolonies.core.colony.buildings.modules.BuildingModules;
import com.minecolonies.core.colony.buildings.modules.CourierAssignmentModule;
import com.minecolonies.core.colony.buildings.modules.WarehouseRequestQueueModule;
import com.minecolonies.core.colony.buildings.moduleviews.CourierAssignmentModuleView;
import com.minecolonies.core.colony.buildings.workerbuildings.BuildingWareHouse;
import com.minecolonies.core.colony.jobs.JobDeliveryman;
import com.minecolonies.core.colony.requestsystem.resolvers.DeliverymenRequestResolver;
import com.minecolonies.core.colony.requestsystem.resolvers.PickupRequestResolver;
import com.minecolonies.core.colony.requestsystem.resolvers.core.AbstractWarehouseRequestResolver;
import com.minecolonies.core.tileentities.TileEntityRack;
import com.minecolonies.core.tileentities.TileEntityWareHouse;
import com.minecolonies.core.util.BuildingUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * Coordinates Multi-Warehouse logistics across a colony:
 * <ul>
 *   <li>Fair auto-hiring, deduplication, and proportional Courier rebalancing across multiple Warehouses</li>
 *   <li>Direct single-click Courier reassignment between Warehouses in the client/server UI</li>
 *   <li>Fixes vanilla {@link AbstractWarehouseRequestResolver#isRequestChainValid} to prevent cross-warehouse request loops</li>
 *   <li>Prevents double-counting of ancestor Warehouses and stranded deliveries in 0-courier Warehouses</li>
 *   <li>Allows Couriers from active Warehouses to rescue deliveries from 0-courier Warehouses</li>
 *   <li>Overflow inventory dumping into secondary Warehouses when a Courier's primary Warehouse is full</li>
 * </ul>
 */
public final class MultiWarehouseLogisticsHelper {

    /**
     * Cooldown in game ticks (60 seconds) after a Courier is manually unassigned from a Warehouse
     * before that same Warehouse is allowed to auto-hire or auto-rebalance that Courier back.
     */
    private static final long MANUAL_UNASSIGN_COOLDOWN_TICKS = 1200L;

    /**
     * Maximum parent-chain traversal depth when validating request chains.
     */
    private static final int MAX_REQUEST_CHAIN_DEPTH = 32;

    /**
     * Tracks recently unassigned Couriers per Warehouse {@link BlockPos} (Citizen ID -> GameTime)
     * so auto-hire does not immediately re-grab a Courier that the player just unassigned.
     */
    private static final Map<BlockPos, Map<Integer, Long>> RECENTLY_UNASSIGNED = new ConcurrentHashMap<>();

    /**
     * Guard flag set while internal courier rebalancing is moving a Courier between Warehouses.
     */
    private static final ThreadLocal<Boolean> INTERNAL_REBALANCE_ACTIVE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private MultiWarehouseLogisticsHelper() {
    }

    /**
     * Called when a Courier is assigned to {@code module}. Removes the Courier from any other
     * Warehouse in the colony so a Courier is never double-assigned to multiple Warehouses.
     */
    public static void onCourierAssigned(final CourierAssignmentModule module, @Nullable final ICitizenData citizen) {
        if (citizen == null || module.getBuilding() == null || module.getBuilding().getColony() == null) {
            return;
        }

        final IColony colony = module.getBuilding().getColony();
        final BlockPos thisPos = module.getBuilding().getID();
        final Map<Integer, Long> cooldowns = RECENTLY_UNASSIGNED.get(thisPos);
        if (cooldowns != null) {
            cooldowns.remove(citizen.getId());
        }

        if (colony.getServerBuildingManager() == null) {
            return;
        }

        final boolean wasInternal = INTERNAL_REBALANCE_ACTIVE.get();
        INTERNAL_REBALANCE_ACTIVE.set(Boolean.TRUE);
        try {
            for (final IWareHouse warehouse : colony.getServerBuildingManager().getWareHouses()) {
                if (warehouse == null || warehouse.getID().equals(thisPos)) {
                    continue;
                }
                final CourierAssignmentModule otherModule = warehouse.getModule(BuildingModules.WAREHOUSE_COURIERS);
                if (otherModule != null && otherModule.hasAssignedCitizen(citizen)) {
                    otherModule.removeCitizen(citizen);
                    if (!wasInternal) {
                        recordUnassignedCooldown(warehouse.getID(), citizen.getId(), colony);
                    }
                }
            }
        } finally {
            INTERNAL_REBALANCE_ACTIVE.set(wasInternal);
        }
    }

    /**
     * Called when a Courier is removed from {@code module}. Records a cooldown if removed manually
     * so the same Warehouse does not immediately re-hire the Courier on the next colony tick.
     */
    public static void onCourierRemoved(final CourierAssignmentModule module, @Nullable final ICitizenData citizen) {
        if (citizen == null || INTERNAL_REBALANCE_ACTIVE.get()) {
            return;
        }
        final IBuilding building = module.getBuilding();
        if (building != null && building.getColony() != null) {
            recordUnassignedCooldown(building.getID(), citizen.getId(), building.getColony());
        }
    }

    private static void recordUnassignedCooldown(final BlockPos warehousePos, final int citizenId, final IColony colony) {
        final Level world = colony.getWorld();
        if (world == null) {
            return;
        }
        RECENTLY_UNASSIGNED
                .computeIfAbsent(warehousePos, k -> new ConcurrentHashMap<>())
                .put(citizenId, world.getGameTime());
    }

    private static boolean isOnUnassignedCooldown(final BlockPos warehousePos, final int citizenId, final IColony colony) {
        final Level world = colony.getWorld();
        if (world == null) {
            return false;
        }
        final Map<Integer, Long> map = RECENTLY_UNASSIGNED.get(warehousePos);
        if (map == null) {
            return false;
        }
        final Long timestamp = map.get(citizenId);
        if (timestamp == null) {
            return false;
        }
        if (world.getGameTime() - timestamp >= MANUAL_UNASSIGN_COOLDOWN_TICKS) {
            map.remove(citizenId);
            return false;
        }
        return true;
    }

    /**
     * Replaces vanilla {@link CourierAssignmentModule#onColonyTick(IColony)} with multi-warehouse-aware
     * courier cleanup, deduplication, fair auto-hiring, and proportional courier rebalancing.
     */
    public static void onWarehouseColonyTick(final CourierAssignmentModule module, final IColony colony) {
        if (colony == null || colony.getServerBuildingManager() == null || module.getBuilding() == null) {
            return;
        }

        // 1. Remove any assigned citizens that are no longer Deliverymen or are duplicate-assigned to an earlier Warehouse
        for (final ICitizenData citizen : new ArrayList<>(module.getAssignedCitizen())) {
            if (!(citizen.getJob() instanceof JobDeliveryman job)) {
                INTERNAL_REBALANCE_ACTIVE.set(Boolean.TRUE);
                try {
                    module.removeCitizen(citizen);
                } finally {
                    INTERNAL_REBALANCE_ACTIVE.set(Boolean.FALSE);
                }
            } else {
                final IWareHouse primaryWarehouse = job.findWareHouse();
                if (primaryWarehouse != null && !primaryWarehouse.getID().equals(module.getBuilding().getID())) {
                    INTERNAL_REBALANCE_ACTIVE.set(Boolean.TRUE);
                    try {
                        module.removeCitizen(citizen);
                    } finally {
                        INTERNAL_REBALANCE_ACTIVE.set(Boolean.FALSE);
                    }
                }
            }
        }

        final IBuilding thisBuilding = module.getBuilding();
        if (thisBuilding.getBuildingLevel() <= 0) {
            return;
        }

        final List<IWareHouse> allWarehouses = colony.getServerBuildingManager().getWareHouses();

        // 2. Fair Auto-Hire of unassigned Couriers across all auto-hiring Warehouses
        if (!module.isFull() && canWarehouseAutoHire(thisBuilding, module)) {
            for (final ICitizenData citizen : colony.getCitizenManager().getCitizens()) {
                if (module.isFull()) {
                    break;
                }
                if (!(citizen.getJob() instanceof JobDeliveryman job)) {
                    continue;
                }
                if (module.hasAssignedCitizen(citizen) || job.findWareHouse() != null) {
                    continue;
                }

                final CourierAssignmentModule bestTarget = findBestAutoHireWarehouseForCourier(
                        allWarehouses,
                        citizen.getId(),
                        colony);
                if (bestTarget == module) {
                    INTERNAL_REBALANCE_ACTIVE.set(Boolean.TRUE);
                    try {
                        module.assignCitizen(citizen);
                    } finally {
                        INTERNAL_REBALANCE_ACTIVE.set(Boolean.FALSE);
                    }
                } else if (bestTarget != null && !bestTarget.isFull()) {
                    INTERNAL_REBALANCE_ACTIVE.set(Boolean.TRUE);
                    try {
                        bestTarget.assignCitizen(citizen);
                    } finally {
                        INTERNAL_REBALANCE_ACTIVE.set(Boolean.FALSE);
                    }
                }
            }
        }

        // 3. Proportional Courier Rebalancing for multi-warehouse colonies
        if (allWarehouses.size() > 1 && !module.isFull() && canWarehouseAutoHire(thisBuilding, module)) {
            tryRebalanceCourierIntoWarehouse(module, thisBuilding, allWarehouses, colony);
        }
    }

    private static boolean canWarehouseAutoHire(final IBuilding warehouseBuilding, final CourierAssignmentModule module) {
        return warehouseBuilding.getBuildingLevel() > 0
                && !module.isFull()
                && BuildingUtils.canAutoHire(warehouseBuilding, module.getHiringMode(), ModJobs.delivery.get());
    }

    @Nullable
    public static IWareHouse tryImmediateAutoAssignCourier(final JobDeliveryman job) {
        final IWareHouse existing = job.findWareHouse();
        if (existing != null) {
            return existing;
        }
        final ICitizenData citizen = job.getCitizen();
        final IColony colony = job.getColony();
        if (citizen == null || colony == null || colony.getServerBuildingManager() == null) {
            return null;
        }
        final List<IWareHouse> warehouses = colony.getServerBuildingManager().getWareHouses();
        if (warehouses.isEmpty()) {
            return null;
        }
        final CourierAssignmentModule bestTarget = findBestAutoHireWarehouseForCourier(
                warehouses,
                citizen.getId(),
                colony);
        if (bestTarget != null && !bestTarget.isFull()) {
            INTERNAL_REBALANCE_ACTIVE.set(Boolean.TRUE);
            try {
                bestTarget.assignCitizen(citizen);
            } finally {
                INTERNAL_REBALANCE_ACTIVE.set(Boolean.FALSE);
            }
            return job.findWareHouse();
        }
        return null;
    }

    @Nullable
    private static CourierAssignmentModule findBestAutoHireWarehouseForCourier(
            final List<IWareHouse> warehouses,
            final int citizenId,
            final IColony colony) {
        CourierAssignmentModule bestModule = null;
        double bestRatio = Double.MAX_VALUE;
        int bestCount = Integer.MAX_VALUE;

        for (final IWareHouse warehouse : warehouses) {
            if (warehouse == null || warehouse.getBuildingLevel() <= 0) {
                continue;
            }
            final CourierAssignmentModule candidate = warehouse.getModule(BuildingModules.WAREHOUSE_COURIERS);
            if (candidate == null || !canWarehouseAutoHire(warehouse, candidate)) {
                continue;
            }
            if (isOnUnassignedCooldown(warehouse.getID(), citizenId, colony)) {
                continue;
            }

            final int count = candidate.getAssignedCitizen().size();
            final double ratio = (double) count / (double) Math.max(1, warehouse.getBuildingLevel());

            // Strictly prioritize any built Warehouse that currently has 0 couriers
            final boolean bestHasZero = bestCount == 0;
            final boolean candidateHasZero = count == 0;
            if (candidateHasZero && !bestHasZero) {
                bestModule = candidate;
                bestRatio = ratio;
                bestCount = count;
            } else if (candidateHasZero == bestHasZero && (ratio < bestRatio - 1e-6 || (Math.abs(ratio - bestRatio) <= 1e-6 && count < bestCount))) {
                bestModule = candidate;
                bestRatio = ratio;
                bestCount = count;
            }
        }

        return bestModule;
    }

    private static void tryRebalanceCourierIntoWarehouse(
            final CourierAssignmentModule receiverModule,
            final IBuilding receiverBuilding,
            final List<IWareHouse> allWarehouses,
            final IColony colony) {
        final int receiverCount = receiverModule.getAssignedCitizen().size();
        final int receiverLevel = Math.max(1, receiverBuilding.getBuildingLevel());

        CourierAssignmentModule bestDonor = null;
        ICitizenData bestCourier = null;
        double bestDonorRatio = -1.0D;

        for (final IWareHouse otherWarehouse : allWarehouses) {
            if (otherWarehouse == null || otherWarehouse.getID().equals(receiverBuilding.getID()) || otherWarehouse.getBuildingLevel() <= 0) {
                continue;
            }
            final CourierAssignmentModule donorModule = otherWarehouse.getModule(BuildingModules.WAREHOUSE_COURIERS);
            if (donorModule == null || !BuildingUtils.canAutoHire(otherWarehouse, donorModule.getHiringMode(), ModJobs.delivery.get())) {
                continue;
            }

            final List<ICitizenData> donorCouriers = donorModule.getAssignedCitizen();
            final int donorCount = donorCouriers.size();
            if (donorCount < 2) {
                // Never take the last courier from another Warehouse
                continue;
            }

            final int donorLevel = Math.max(1, otherWarehouse.getBuildingLevel());
            final boolean rescueZeroCourierWarehouse = receiverCount == 0;
            final double donorRatioAfterTransfer = (double) (donorCount - 1) / (double) donorLevel;
            final double receiverRatioAfterTransfer = (double) (receiverCount + 1) / (double) receiverLevel;
            final boolean proportionalImbalance = donorCount > receiverCount + 1
                    && donorRatioAfterTransfer >= receiverRatioAfterTransfer - 1e-6;

            if (!rescueZeroCourierWarehouse && !proportionalImbalance) {
                continue;
            }

            final ICitizenData candidateCourier = selectBestCourierToTransfer(
                    donorCouriers,
                    receiverBuilding.getID(),
                    rescueZeroCourierWarehouse,
                    colony);
            if (candidateCourier == null) {
                continue;
            }

            final double currentDonorRatio = (double) donorCount / (double) donorLevel;
            if (currentDonorRatio > bestDonorRatio) {
                bestDonorRatio = currentDonorRatio;
                bestDonor = donorModule;
                bestCourier = candidateCourier;
            }
        }

        if (bestDonor != null && bestCourier != null) {
            INTERNAL_REBALANCE_ACTIVE.set(Boolean.TRUE);
            try {
                if (bestDonor.removeCitizen(bestCourier)) {
                    receiverModule.assignCitizen(bestCourier);
                }
            } finally {
                INTERNAL_REBALANCE_ACTIVE.set(Boolean.FALSE);
            }
        }
    }

    @Nullable
    private static ICitizenData selectBestCourierToTransfer(
            final List<ICitizenData> donorCouriers,
            final BlockPos receiverPos,
            final boolean allowBusyIfNecessary,
            final IColony colony) {
        ICitizenData bestIdle = null;
        ICitizenData bestLeastBusy = null;
        int minQueueSize = Integer.MAX_VALUE;

        for (final ICitizenData citizen : donorCouriers) {
            if (!(citizen.getJob() instanceof JobDeliveryman job)) {
                continue;
            }
            if (isOnUnassignedCooldown(receiverPos, citizen.getId(), colony)) {
                continue;
            }
            final int queueSize = job.getTaskQueue().size();
            if (queueSize == 0) {
                bestIdle = citizen;
                break;
            }
            if (allowBusyIfNecessary && queueSize < minQueueSize) {
                minQueueSize = queueSize;
                bestLeastBusy = citizen;
            }
        }

        return bestIdle != null ? bestIdle : bestLeastBusy;
    }

    /**
     * Client-side helper for {@link CourierAssignmentModuleView#addCitizen}: when the player assigns
     * a Courier to a Warehouse in {@code WindowHireWorker}, immediately removes that Courier's ID from
     * any other Warehouse's client view so the UI stays in sync without requiring a manual unassign first.
     */
    public static void onClientCourierAdded(final CourierAssignmentModuleView view, final int citizenId) {
        final IBuildingView buildingView = view.getBuildingView();
        if (buildingView == null || buildingView.getColony() == null) {
            return;
        }
        final IColonyView colonyView = buildingView.getColony();
        if (colonyView.getClientBuildingManager() == null) {
            return;
        }
        for (final IBuildingView otherBuilding : colonyView.getClientBuildingManager().getBuildings().values()) {
            if (otherBuilding == null || otherBuilding.getID().equals(buildingView.getID())) {
                continue;
            }
            final CourierAssignmentModuleView otherView = otherBuilding.getModuleViewMatching(
                    CourierAssignmentModuleView.class,
                    m -> m != view);
            if (otherView instanceof ICourierAssignmentModuleViewAccess access) {
                access.advancedColonies$removeWorkerIdLocally(citizenId);
            }
        }
    }

    /**
     * Fixes vanilla {@link AbstractWarehouseRequestResolver#isRequestChainValid(IRequestManager, IRequest)}
     * which in MineColonies 1.1.1403 walks up to the root and unconditionally returns {@code true}.
     * Blocks a Warehouse from resolving a child/descendant request if this Warehouse is already an
     * ancestor requester in the chain, or if two Warehouses are already chained.
     */
    public static boolean isWarehouseRequestChainValid(
            final AbstractWarehouseRequestResolver resolver,
            final IRequestManager manager,
            @Nullable final IRequest<?> requestToCheck) {
        if (requestToCheck == null || !requestToCheck.hasParent()) {
            return true;
        }

        final ILocation selfLocation = resolver.getLocation();
        final IColony colony = manager.getColony();
        int warehouseAncestors = 0;

        IToken<?> parentToken = requestToCheck.getParent();
        int depth = 0;
        while (parentToken != null && depth < MAX_REQUEST_CHAIN_DEPTH) {
            depth++;
            final IRequest<?> parentRequest = manager.getRequestForToken(parentToken);
            if (parentRequest == null) {
                break;
            }
            final ILocation parentRequesterLoc = parentRequest.getRequester().getLocation();
            if (selfLocation.equals(parentRequesterLoc)) {
                // This Warehouse already resolved an ancestor request in this chain
                return false;
            }
            if (colony instanceof Colony serverColony && serverColony.getServerBuildingManager() != null) {
                final ICommonBuilding building = serverColony.getServerBuildingManager()
                        .getBuilding(parentRequesterLoc.getInDimensionLocation());
                if (building instanceof IWareHouse) {
                    warehouseAncestors++;
                    if (warehouseAncestors >= 2) {
                        // Prevent multi-hop warehouse-to-warehouse-to-warehouse chains
                        return false;
                    }
                }
            }
            if (!parentRequest.hasParent()) {
                break;
            }
            parentToken = parentRequest.getParent();
        }
        return true;
    }

    /**
     * Validates whether {@code resolver} should be allowed to resolve {@code requestToCheck} after
     * vanilla {@link AbstractWarehouseRequestResolver#canResolveRequest} returns {@code true}:
     * <ol>
     *   <li>Excludes ancestor Warehouses in the request chain from the cross-warehouse item total so
     *       items in an ancestor Warehouse are never double-counted.</li>
     *   <li>Prevents a 0-courier Warehouse from claiming a request when another Warehouse that has
     *       assigned Couriers can fulfill the request directly.</li>
     * </ol>
     */
    public static boolean shouldAllowWarehouseResolution(
            final AbstractWarehouseRequestResolver resolver,
            final IRequestManager manager,
            final IRequest<? extends IDeliverable> requestToCheck,
            final ToIntFunction<BuildingWareHouse> internalCountGetter) {
        if (!(manager.getColony() instanceof Colony colony) || colony.getServerBuildingManager() == null) {
            return true;
        }

        final BlockPos thisPos = resolver.getLocation().getInDimensionLocation();
        final ICommonBuilding building = colony.getServerBuildingManager().getBuilding(thisPos);
        if (!(building instanceof BuildingWareHouse thisWarehouse)) {
            return false;
        }

        final int thisInternalCount = internalCountGetter.applyAsInt(thisWarehouse);
        if (thisInternalCount <= 0) {
            return false;
        }

        // Collect any Warehouse locations already in the ancestor request chain
        final Set<BlockPos> ancestorWarehousePositions = collectAncestorWarehousePositions(manager, colony, requestToCheck);

        // If an ancestor is ALREADY a Warehouse, this request is a split child request for missing items:
        // do not re-count other Warehouses' items that were already counted by the parent Warehouse.
        final int minCount = requestToCheck.getRequest().getMinimumCount();
        final int reqCount = requestToCheck.getRequest().getCount();

        if (!ancestorWarehousePositions.isEmpty()) {
            if (thisInternalCount < minCount) {
                return false;
            }
        } else {
            int validTotal = thisInternalCount;
            if (validTotal < minCount) {
                for (final IWareHouse other : colony.getServerBuildingManager().getWareHouses()) {
                    if (other instanceof BuildingWareHouse otherWh
                            && !otherWh.getID().equals(thisPos)
                            && !ancestorWarehousePositions.contains(otherWh.getID())) {
                        validTotal += internalCountGetter.applyAsInt(otherWh);
                        if (validTotal >= reqCount) {
                            break;
                        }
                    }
                }
                if (validTotal < minCount) {
                    return false;
                }
            }
        }

        // Check courier availability across Warehouses
        final int thisCouriers = getAssignedCourierCount(thisWarehouse);
        if (thisCouriers > 0) {
            return true;
        }

        boolean anyWarehouseHasCouriers = false;
        final int requiredForDirect = Math.min(reqCount, Math.max(1, minCount));
        for (final IWareHouse other : colony.getServerBuildingManager().getWareHouses()) {
            if (!(other instanceof BuildingWareHouse otherWh) || otherWh.getID().equals(thisPos)) {
                continue;
            }
            final int otherCouriers = getAssignedCourierCount(otherWh);
            if (otherCouriers > 0) {
                anyWarehouseHasCouriers = true;
                final int otherInternalCount = internalCountGetter.applyAsInt(otherWh);
                if (otherInternalCount >= requiredForDirect && otherInternalCount >= thisInternalCount) {
                    // Let the Warehouse that actually has Couriers and stock handle this request directly
                    return false;
                }
            }
        }

        // Only allow a 0-courier Warehouse to resolve if at least one other Warehouse in the colony
        // has Couriers that can rescue the resulting Delivery request
        return anyWarehouseHasCouriers;
    }

    private static Set<BlockPos> collectAncestorWarehousePositions(
            final IRequestManager manager,
            final Colony colony,
            final IRequest<?> request) {
        final Set<BlockPos> positions = new HashSet<>();
        IToken<?> parentToken = request.hasParent() ? request.getParent() : null;
        int depth = 0;
        while (parentToken != null && depth < MAX_REQUEST_CHAIN_DEPTH) {
            depth++;
            final IRequest<?> parent = manager.getRequestForToken(parentToken);
            if (parent == null) {
                break;
            }
            final BlockPos pos = parent.getRequester().getLocation().getInDimensionLocation();
            final ICommonBuilding building = colony.getServerBuildingManager().getBuilding(pos);
            if (building instanceof IWareHouse) {
                positions.add(pos);
            }
            parentToken = parent.hasParent() ? parent.getParent() : null;
        }
        return positions;
    }

    /**
     * Computes an improved suitability metric (lower = better) for {@link AbstractWarehouseRequestResolver}
     * that strongly prefers Warehouses with:
     * <ol>
     *   <li>Active assigned Couriers</li>
     *   <li>Enough stock to satisfy {@code minimumCount} without splitting across Warehouses</li>
     *   <li>Full or higher stock towards {@code count} rather than a 1-item partial stack</li>
     *   <li>Shorter distance and lower queue-per-courier backlog</li>
     * </ol>
     */
    public static int computeWarehouseSuitabilityMetric(
            final AbstractWarehouseRequestResolver resolver,
            final IRequestManager manager,
            final IRequest<? extends IDeliverable> request,
            final int vanillaMetric,
            final ToIntFunction<BuildingWareHouse> internalCountGetter) {
        if (!(manager.getColony() instanceof Colony colony) || colony.getServerBuildingManager() == null) {
            return vanillaMetric;
        }
        if (colony.getServerBuildingManager().getWareHouses().size() <= 1) {
            return vanillaMetric;
        }

        final BlockPos thisPos = resolver.getLocation().getInDimensionLocation();
        final ICommonBuilding building = colony.getServerBuildingManager().getBuilding(thisPos);
        if (!(building instanceof BuildingWareHouse warehouse)) {
            return vanillaMetric;
        }

        final BlockPos reqPos = request.getRequester().getLocation().getInDimensionLocation();
        final int distanceMetric = Math.max((int) (BlockPosUtil.getDistance(reqPos, thisPos) / 10.0D), 1);

        final int courierCount = getAssignedCourierCount(warehouse);
        final WarehouseRequestQueueModule queueModule = warehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
        final int queueSize = queueModule != null ? queueModule.getMutableRequestList().size() : 0;
        final int queueMetric = (queueSize * 2) / Math.max(1, courierCount);

        int metric = distanceMetric + queueMetric;

        if (courierCount == 0) {
            metric += 5000;
        }

        final int internalCount = internalCountGetter.applyAsInt(warehouse);
        final int reqCount = Math.max(1, request.getRequest().getCount());
        final int minCount = Math.max(1, request.getRequest().getMinimumCount());

        if (internalCount < minCount) {
            // Heavy penalty if this Warehouse cannot fulfill minimumCount on its own
            metric += 1000 + Math.min(500, (minCount - internalCount) * 5);
        } else if (internalCount < reqCount) {
            // Moderate penalty proportional to missing fraction so a Warehouse with full stock wins
            metric += ((reqCount - internalCount) * 25) / reqCount;
        }

        return metric;
    }

    /**
     * Allows a {@link DeliverymenRequestResolver} on Warehouse A (which has Couriers) to resolve a
     * {@code Delivery} request created by Warehouse B when Warehouse B has 0 assigned Couriers,
     * preventing deliveries from getting permanently stranded in a 0-courier Warehouse.
     */
    public static boolean canDeliverymenResolverAcceptRequest(
            final DeliverymenRequestResolver<?> resolver,
            final IRequestManager manager,
            final IRequest<?> request) {
        if (manager.getColony().getWorld().isClientSide) {
            return false;
        }
        if (!resolver.hasCouriers(manager)) {
            return false;
        }

        final BlockPos requesterPos = request.getRequester().getLocation().getInDimensionLocation();
        final ICommonBuilding requesterBuilding = manager.getColony()
                .getServerBuildingManager()
                .getBuilding(requesterPos);

        if (requesterBuilding instanceof IWareHouse requesterWarehouse) {
            if (request.getRequester().getLocation().equals(resolver.getLocation())) {
                return true;
            }
            // Rescue deliveries from another Warehouse if that Warehouse currently has 0 assigned Couriers
            return getAssignedCourierCount(requesterWarehouse) == 0;
        }

        return true;
    }

    /**
     * Normalizes {@link DeliverymenRequestResolver#getSuitabilityMetric} by the number of assigned Couriers
     * and adds a distance penalty when rescuing a cross-warehouse delivery.
     */
    public static int computeDeliverymenSuitabilityMetric(
            final DeliverymenRequestResolver<?> resolver,
            final IRequestManager manager,
            final IRequest<?> request,
            final int vanillaMetric) {
        final BlockPos thisPos = resolver.getLocation().getInDimensionLocation();
        final IWareHouse warehouse = manager.getColony()
                .getServerBuildingManager()
                .getBuilding(thisPos, IWareHouse.class);
        if (warehouse == null) {
            return vanillaMetric;
        }

        final BlockPos reqPos = request.getRequester().getLocation().getInDimensionLocation();
        final int distanceMetric = Math.max((int) (BlockPosUtil.getDistance(reqPos, thisPos) / 10.0D), 1);
        final int courierCount = Math.max(1, getAssignedCourierCount(warehouse));
        final WarehouseRequestQueueModule queueModule = warehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
        final int queueSize = queueModule != null ? queueModule.getMutableRequestList().size() : 0;

        return distanceMetric + (queueSize * 2) / courierCount;
    }

    /**
     * Computes an improved suitability metric for {@link PickupRequestResolver} that considers
     * distance, queue backlog per courier, and whether the Warehouse actually has free rack space.
     */
    public static int computePickupSuitabilityMetric(
            final PickupRequestResolver resolver,
            final IRequestManager manager,
            final IRequest<? extends Pickup> request,
            final int vanillaDistance) {
        if (manager.getColony().getServerBuildingManager() == null) {
            return vanillaDistance;
        }
        final List<IWareHouse> warehouses = manager.getColony().getServerBuildingManager().getWareHouses();
        if (warehouses.size() <= 1) {
            return vanillaDistance;
        }

        final BlockPos thisPos = resolver.getLocation().getInDimensionLocation();
        final IWareHouse warehouse = manager.getColony()
                .getServerBuildingManager()
                .getBuilding(thisPos, IWareHouse.class);
        if (warehouse == null) {
            return vanillaDistance;
        }

        final int courierCount = Math.max(1, getAssignedCourierCount(warehouse));
        final WarehouseRequestQueueModule queueModule = warehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
        final int queueSize = queueModule != null ? queueModule.getMutableRequestList().size() : 0;

        int metric = Math.max(vanillaDistance / 10, 1) + (queueSize * 3) / courierCount;
        if (!hasFreeRackSlots(warehouse)) {
            // Heavily penalize full Warehouses so pickups are routed to a Warehouse with free storage space
            metric += 10000;
        }
        return metric;
    }

    public static int getAssignedCourierCount(@Nullable final IWareHouse warehouse) {
        if (warehouse == null) {
            return 0;
        }
        final CourierAssignmentModule module = warehouse.getModule(BuildingModules.WAREHOUSE_COURIERS);
        return module != null ? module.getAssignedCitizen().size() : 0;
    }

    public static boolean hasFreeRackSlots(@Nullable final IWareHouse warehouse) {
        if (warehouse == null || warehouse.getColony() == null || warehouse.getColony().getWorld() == null) {
            return true;
        }
        final Level level = warehouse.getColony().getWorld();
        boolean checkedAnyLoadedRack = false;
        for (final BlockPos pos : warehouse.getContainers()) {
            if (!WorldUtil.isBlockLoaded(level, pos)) {
                continue;
            }
            final BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof AbstractTileEntityRack rack) {
                checkedAnyLoadedRack = true;
                if (rack.getFreeSlots() > 0) {
                    return true;
                }
            }
        }
        return !checkedAnyLoadedRack;
    }

    /**
     * Resolves a target rack for {@code stack} during {@link TileEntityWareHouse#dumpInventoryIntoWareHouse}:
     * if the primary Warehouse has no rack with space for {@code stack}, searches other built Warehouses
     * in the colony (closest first) and returns a rack with space so Couriers never get stuck in a
     * full-warehouse dumping loop when another Warehouse has free capacity.
     */
    @Nullable
    public static AbstractTileEntityRack getRackWithMultiWarehouseFallback(
            final TileEntityWareHouse primaryTile,
            final ItemStack stack) {
        final AbstractTileEntityRack primaryRack = primaryTile.getRackForStack(stack);
        if (primaryRack != null) {
            return primaryRack;
        }

        final IColony colony = primaryTile.getColony();
        if (colony == null || colony.getServerBuildingManager() == null) {
            return null;
        }

        final List<IWareHouse> warehouses = new ArrayList<>(colony.getServerBuildingManager().getWareHouses());
        if (warehouses.size() <= 1) {
            return null;
        }

        final BlockPos primaryPos = primaryTile.getBlockPos();
        warehouses.sort(Comparator.comparingDouble(w -> w.getID().distSqr(primaryPos)));

        for (final IWareHouse otherWarehouse : warehouses) {
            if (otherWarehouse == null
                    || otherWarehouse.getID().equals(primaryPos)
                    || otherWarehouse.getBuildingLevel() <= 0) {
                continue;
            }
            final AbstractTileEntityWareHouse otherTile = otherWarehouse.getTileEntity();
            if (otherTile instanceof TileEntityWareHouse otherWarehouseTile) {
                final AbstractTileEntityRack fallbackRack = otherWarehouseTile.getRackForStack(stack);
                if (fallbackRack != null) {
                    return fallbackRack;
                }
            }
        }

        return null;
    }

    /**
     * Post-pass after {@link TileEntityWareHouse#dumpInventoryIntoWareHouse(InventoryCitizen)} to transfer
     * any remaining partial stacks that did not fit into the first chosen rack into other available racks
     * across the primary or secondary Warehouses.
     */
    public static void dumpRemainingItemsAcrossWarehouses(
            final TileEntityWareHouse primaryTile,
            final InventoryCitizen inventoryCitizen) {
        if (inventoryCitizen == null || inventoryCitizen.isEmpty()) {
            return;
        }
        for (int slot = 0; slot < inventoryCitizen.getSlots(); slot++) {
            int safety = 0;
            while (safety++ < 8) {
                final ItemStack stack = inventoryCitizen.getStackInSlot(slot);
                if (ItemStackUtils.isEmpty(stack)) {
                    break;
                }
                final int countBefore = stack.getCount();
                final AbstractTileEntityRack rack = getRackWithMultiWarehouseFallback(primaryTile, stack);
                if (rack == null) {
                    break;
                }
                InventoryUtils.transferItemStackIntoNextBestSlotInItemHandler(
                        inventoryCitizen,
                        slot,
                        rack.getItemHandlerCap());
                final ItemStack stackAfter = inventoryCitizen.getStackInSlot(slot);
                if (ItemStackUtils.isEmpty(stackAfter) || stackAfter.getCount() >= countBefore) {
                    break;
                }
            }
        }
    }
}
