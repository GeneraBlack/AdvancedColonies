package com.advancedcolonies.workers.deliveryman;

import com.advancedcolonies.buildings.warehouse.MultiWarehouseLogisticsHelper;
import com.advancedcolonies.config.AdvancedColoniesConfig;
import com.minecolonies.api.colony.ICitizenData;
import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.colony.requestsystem.location.ILocation;
import com.minecolonies.api.colony.requestsystem.manager.IRequestManager;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.deliveryman.Delivery;
import com.minecolonies.api.colony.requestsystem.requestable.deliveryman.IDeliverymanRequestable;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.api.crafting.ItemStorage;
import com.minecolonies.api.entity.ai.statemachine.states.AIWorkerState;
import com.minecolonies.api.entity.ai.statemachine.states.IAIState;
import com.minecolonies.api.entity.citizen.AbstractEntityCitizen;
import com.minecolonies.api.util.BlockPosUtil;
import com.minecolonies.api.util.FoodUtils;
import com.minecolonies.api.util.InventoryUtils;
import com.minecolonies.core.colony.buildings.modules.BuildingModules;
import com.minecolonies.core.colony.buildings.modules.RestaurantMenuModule;
import com.minecolonies.core.colony.buildings.modules.WarehouseRequestQueueModule;
import com.minecolonies.core.colony.jobs.JobDeliveryman;
import com.minecolonies.core.colony.requestsystem.requests.StandardRequests;
import com.minecolonies.core.entity.ai.minimal.EntityAIEatTask;
import com.minecolonies.core.entity.citizen.EntityCitizen;
import com.minecolonies.core.entity.pathfinding.navigation.EntityNavigationUtils;
import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util. Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;

import static com.minecolonies.api.util.constant.CitizenConstants.FULL_SATURATION;

/**
 * Optimizes Courier ({@link JobDeliveryman}) logistics across single and multiple Warehouses:
 * <ul>
 *   <li>Sanitizes vanilla {@link JobDeliveryman#getCurrentTask()} queue ordering so a {@code DeliveryRequest}
 *       is never inserted ahead of a {@code PickupRequest} or mixed across different source Warehouses</li>
 *   <li>Expanded same-source/same-destination parallel delivery batching (up to 12 tasks)</li>
 *   <li>Idle courier cross-warehouse assistance for 0-courier or backlogged Warehouses</li>
 *   <li>Multi-request pickup chaining when open inventory slots remain</li>
 *   <li>Overflow dump routing to non-full Warehouses</li>
 *   <li>Direct Warehouse dining across any Warehouse with available food</li>
 * </ul>
 */
public final class DeliverymanLogisticsOptimizer {

    /**
     * Effective secondary skill level returned during parallel delivery preparation
     * when enhanced deliveryman AI is active, allowing up to 12 parallel deliveries.
     */
    private static final int ENHANCED_PARALLEL_SKILL_LEVEL = 55;

    private DeliverymanLogisticsOptimizer() {
    }

    /**
     * Returns an elevated secondary skill level during {@code prepareDelivery()}
     * when {@code enableEnhancedDeliverymanAI} is enabled so couriers can bundle
     * more same-destination deliveries in a single trip.
     *
     * @param vanillaSkillLevel the courier's actual secondary skill level
     * @return the effective skill level for parallel delivery calculation
     */
    public static int getEffectiveParallelDeliverySkillLevel(final int vanillaSkillLevel) {
        if (!AdvancedColoniesConfig.LOGISTICS.enableEnhancedDeliverymanAI.get()) {
            return vanillaSkillLevel;
        }
        return Math.max(vanillaSkillLevel, ENHANCED_PARALLEL_SKILL_LEVEL);
    }

    /**
     * Removes any stale/invalidated tokens at the front of the courier's personal task queue
     * (whose request no longer exists in {@link IRequestManager}) so a courier never gets permanently
     * stuck on a null request, and returns whether the queue is empty on entry to {@code getCurrentTask()}.
     */
    public static boolean pruneStaleLeadingTasksAndCheckEmpty(final JobDeliveryman job) {
        if (!(job instanceof IJobDeliverymanAccess access) || job.getColony() == null) {
            return false;
        }
        final LinkedList<IToken<?>> mutableQueue = access.advancedColonies$getMutableTaskQueue();
        if (mutableQueue == null) {
            return false;
        }
        final IRequestManager requestManager = job.getColony().getRequestManager();
        while (!mutableQueue.isEmpty()) {
            final IToken<?> first = mutableQueue.peekFirst();
            if (first == null || requestManager.getRequestForToken(first) == null) {
                mutableQueue.pollFirst();
            } else {
                break;
            }
        }
        return mutableQueue.isEmpty();
    }

    /**
     * Sanitizes the courier's personal task queue after {@link JobDeliveryman#getCurrentTask()} and
     * pulls additional matching {@code DeliveryRequest}s from the Warehouse queue when starting a batch:
     * <ol>
     *   <li>Fixes the vanilla bug where {@code getCurrentTask()} bundles a {@code DeliveryRequest} at
     *       index 0 ahead of a {@code PickupRequest} (or bundles deliveries from different source Warehouses).</li>
     *   <li>When {@code primaryRequest} is a {@code DeliveryRequest} and enhanced deliveryman AI is enabled,
     *       batches up to 12 total {@code DeliveryRequest}s that share the same source and destination.</li>
     * </ol>
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void sanitizeAndBatchWarehouseRequests(
            final JobDeliveryman job,
            final IRequest<?> primaryRequest,
            @Nullable final IWareHouse explicitWarehouse) {
        if (!(job instanceof IJobDeliverymanAccess access) || job.getColony() == null) {
            return;
        }

        final LinkedList<IToken<?>> mutableQueue = access.advancedColonies$getMutableTaskQueue();
        if (mutableQueue == null || mutableQueue.isEmpty()) {
            return;
        }

        final IBuilding warehouse = explicitWarehouse != null ? explicitWarehouse : job.findWareHouse();
        final WarehouseRequestQueueModule queueModule = warehouse != null
                ? warehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE)
                : null;
        final IRequestManager requestManager = job.getColony().getRequestManager();
        final IToken<?> primaryToken = primaryRequest.getId();

        // Case 1: Primary task is a PickupRequest -> never allow vanilla's loop to pre-bundle
        // DeliveryRequests or extra PickupRequests ahead of the active PickupRequest
        if (primaryRequest instanceof StandardRequests.PickupRequest) {
            if (mutableQueue.size() > 1) {
                boolean returnedAny = false;
                final Iterator<IToken<?>> it = mutableQueue.iterator();
                while (it.hasNext()) {
                    final IToken<?> token = it.next();
                    if (!token.equals(primaryToken)) {
                        it.remove();
                        if (queueModule != null && !queueModule.getMutableRequestList().contains(token)) {
                            queueModule.getMutableRequestList().add(0, token);
                            returnedAny = true;
                        }
                    }
                }
                if (returnedAny) {
                    queueModule.markDirty();
                }
            }
            return;
        }

        // Case 2: Primary task is a DeliveryRequest
        if (primaryRequest instanceof StandardRequests.DeliveryRequest
                && primaryRequest.getRequest() instanceof Delivery primaryDelivery) {
            // Remove any mismatched tasks (e.g., PickupRequests or DeliveryRequests from a different source Warehouse)
            // that vanilla's target-only check may have inserted into mutableQueue
            if (mutableQueue.size() > 1) {
                boolean returnedAny = false;
                final Iterator<IToken<?>> it = mutableQueue.iterator();
                while (it.hasNext()) {
                    final IToken<?> token = it.next();
                    if (token.equals(primaryToken)) {
                        continue;
                    }
                    final IRequest<?> otherReq = requestManager.getRequestForToken(token);
                    final boolean validMatch = otherReq instanceof StandardRequests.DeliveryRequest
                            && otherReq.getRequest() instanceof Delivery otherDelivery
                            && access.advancedColonies$haveTasksSameSourceAndDest(primaryDelivery, otherDelivery);
                    if (!validMatch) {
                        it.remove();
                        if (queueModule != null && !queueModule.getMutableRequestList().contains(token)) {
                            queueModule.getMutableRequestList().add(0, token);
                            returnedAny = true;
                        }
                    }
                }
                if (returnedAny) {
                    queueModule.markDirty();
                }
            }

            // Ensure primaryToken is at the front of the queue
            if (!primaryToken.equals(mutableQueue.peekFirst()) && mutableQueue.remove(primaryToken)) {
                mutableQueue.addFirst(primaryToken);
            }

            if (!AdvancedColoniesConfig.LOGISTICS.enableEnhancedDeliverymanAI.get()) {
                return;
            }
            if (queueModule == null || queueModule.getMutableRequestList().isEmpty()) {
                return;
            }

            int count = mutableQueue.size();
            final List<IToken<?>> toRemove = new ArrayList<>();
            for (final IToken<?> candidateToken : queueModule.getMutableRequestList()) {
                if (count >= 12) {
                    break;
                }
                if (mutableQueue.contains(candidateToken)) {
                    continue;
                }
                final IRequest localRequest = requestManager.getRequestForToken(candidateToken);
                if (localRequest instanceof StandardRequests.DeliveryRequest
                        && hasSameDestinationInQueue(job, access, mutableQueue, (IRequest<? extends Delivery>) localRequest)) {
                    mutableQueue.add(Math.min(count, mutableQueue.size()), candidateToken);
                    toRemove.add(candidateToken);
                    count++;
                }
            }
            if (!toRemove.isEmpty()) {
                queueModule.getMutableRequestList().removeAll(toRemove);
                queueModule.markDirty();
            }
        }
    }

    /**
     * When a Courier's personal task queue and primary Warehouse request queue are both empty,
     * allows the idle Courier to assist another built Warehouse in the colony that either has
     * 0 assigned Couriers or has a heavy request backlog.
     */
    @Nullable
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static IRequest<IDeliverymanRequestable> tryAssistOtherWarehouseWhenIdle(final JobDeliveryman job) {
        if (!(job instanceof IJobDeliverymanAccess access)) {
            return null;
        }
        final LinkedList<IToken<?>> mutableQueue = access.advancedColonies$getMutableTaskQueue();
        if (mutableQueue == null || !mutableQueue.isEmpty()) {
            return null;
        }

        final IColony colony = job.getColony();
        if (colony == null || colony.getServerBuildingManager() == null) {
            return null;
        }

        final List<IWareHouse> warehouses = colony.getServerBuildingManager().getWareHouses();
        if (warehouses.size() <= 1) {
            return null;
        }

        final IWareHouse primaryWarehouse = job.findWareHouse();
        final BlockPos primaryPos = primaryWarehouse != null ? primaryWarehouse.getID() : null;

        IWareHouse bestWarehouse = null;
        WarehouseRequestQueueModule bestQueueModule = null;
        double bestUrgencyScore = -1.0D;

        for (final IWareHouse candidate : warehouses) {
            if (candidate == null
                    || candidate.getBuildingLevel() <= 0
                    || (primaryPos != null && candidate.getID().equals(primaryPos))) {
                continue;
            }
            final WarehouseRequestQueueModule queueModule = candidate.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
            if (queueModule == null || queueModule.getMutableRequestList().isEmpty()) {
                continue;
            }

            final int courierCount = MultiWarehouseLogisticsHelper.getAssignedCourierCount(candidate);
            final int queueSize = queueModule.getMutableRequestList().size();

            // Assist if the other Warehouse has 0 Couriers or has more than 2 pending tasks per Courier
            if (courierCount > 0 && queueSize <= courierCount * 2) {
                continue;
            }

            final double urgency = courierCount == 0
                    ? 10000.0D + queueSize
                    : (double) queueSize / (double) courierCount;
            if (urgency > bestUrgencyScore) {
                bestUrgencyScore = urgency;
                bestWarehouse = candidate;
                bestQueueModule = queueModule;
            }
        }

        if (bestWarehouse == null || bestQueueModule == null) {
            return null;
        }

        final IRequestManager requestManager = colony.getRequestManager();
        final BlockPos refPos = job.getCitizen() != null && job.getCitizen().getEntity().isPresent()
                ? job.getCitizen().getEntity().get().blockPosition()
                : bestWarehouse.getID();

        IRequest<IDeliverymanRequestable> chosenRequest = null;
        int bestPriority = -1;
        long bestDistance = Long.MAX_VALUE;
        final List<IToken<?>> invalidTokens = new ArrayList<>();

        for (final IToken<?> token : bestQueueModule.getMutableRequestList()) {
            final IRequest localRequest = requestManager.getRequestForToken(token);
            if (!(localRequest instanceof StandardRequests.DeliveryRequest)
                    && !(localRequest instanceof StandardRequests.PickupRequest)) {
                invalidTokens.add(token);
                continue;
            }
            final IDeliverymanRequestable requestable = (IDeliverymanRequestable) localRequest.getRequest();
            final int priority = requestable.getPriority();
            final ILocation targetLoc = localRequest instanceof StandardRequests.DeliveryRequest
                    ? ((Delivery) requestable).getTarget()
                    : localRequest.getRequester().getLocation();
            final long dist = BlockPosUtil.getDistance2D(refPos, targetLoc.getInDimensionLocation());

            if (priority > bestPriority || (priority == bestPriority && dist < bestDistance)) {
                bestPriority = priority;
                bestDistance = dist;
                chosenRequest = localRequest;
            }
        }

        if (!invalidTokens.isEmpty()) {
            bestQueueModule.getMutableRequestList().removeAll(invalidTokens);
            bestQueueModule.markDirty();
        }

        if (chosenRequest != null) {
            bestQueueModule.getMutableRequestList().remove(chosenRequest.getId());
            bestQueueModule.markDirty();
            mutableQueue.add(chosenRequest.getId());
            sanitizeAndBatchWarehouseRequests(job, chosenRequest, bestWarehouse);
            return chosenRequest;
        }

        return null;
    }

    /**
     * Resolves the best Warehouse for {@code EntityAIWorkDeliveryman.dump()}:
     * uses the Courier's primary Warehouse if it has free rack slots, or routes the Courier
     * to the closest built Warehouse with free rack capacity when the primary Warehouse is full.
     */
    @Nullable
    public static IWareHouse resolveBestDumpWarehouse(
            final JobDeliveryman job,
            @Nullable final AbstractEntityCitizen worker) {
        final IWareHouse primary = MultiWarehouseLogisticsHelper.tryImmediateAutoAssignCourier(job);
        if (primary != null && MultiWarehouseLogisticsHelper.hasFreeRackSlots(primary)) {
            return primary;
        }

        final IColony colony = job.getColony();
        if (colony == null || colony.getServerBuildingManager() == null) {
            return primary;
        }

        final BlockPos refPos = worker != null
                ? worker.blockPosition()
                : (primary != null ? primary.getID() : BlockPos.ZERO);

        IWareHouse bestFallback = null;
        double bestDistSq = Double.MAX_VALUE;

        for (final IWareHouse candidate : colony.getServerBuildingManager().getWareHouses()) {
            if (candidate == null
                    || candidate.getBuildingLevel() <= 0
                    || candidate.getTileEntity() == null
                    || !MultiWarehouseLogisticsHelper.hasFreeRackSlots(candidate)) {
                continue;
            }
            final double distSq = candidate.getID().distSqr(refPos);
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                bestFallback = candidate;
            }
        }

        return bestFallback != null ? bestFallback : primary;
    }

    private static boolean hasSameDestinationInQueue(
            final JobDeliveryman job,
            final IJobDeliverymanAccess access,
            final List<IToken<?>> queue,
            final IRequest<? extends Delivery> candidateRequest) {
        final Delivery candidateDelivery = candidateRequest.getRequest();
        if (candidateDelivery == null) {
            return false;
        }
        for (final IToken<?> existingToken : queue) {
            final IRequest<?> existingReq = job.getColony().getRequestManager().getRequestForToken(existingToken);
            if (existingReq != null && existingReq.getRequest() instanceof Delivery existingDelivery) {
                if (access.advancedColonies$haveTasksSameSourceAndDest(existingDelivery, candidateDelivery)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Attempts to chain another hut pickup immediately after completing a {@code PickupRequest}
     * if the courier still has free inventory space.
     *
     * @param job    the courier job
     * @param worker the courier entity
     * @param full   whether {@code cannotHoldMoreItems()} is true for the courier's hut level
     * @return {@link AIWorkerState#PICKUP} if another pickup was chained, or {@code null} to use default transition
     */
    @Nullable
    public static IAIState tryChainNextPickup(
            final JobDeliveryman job,
            final AbstractEntityCitizen worker,
            final boolean full) {
        if (!AdvancedColoniesConfig.LOGISTICS.enableEnhancedDeliverymanAI.get() || full) {
            return null;
        }

        if (InventoryUtils.openSlotCount(worker.getInventoryCitizen()) <= 1) {
            return null;
        }

        if (!(job instanceof IJobDeliverymanAccess access) || job.getColony() == null) {
            return null;
        }

        final LinkedList<IToken<?>> mutableQueue = access.advancedColonies$getMutableTaskQueue();
        if (mutableQueue == null) {
            return null;
        }

        final IRequestManager requestManager = job.getColony().getRequestManager();

        // Check if the personal queue already has a PickupRequest at the head without triggering getCurrentTask()
        // (which would pull a DeliveryRequest if one had higher priority)
        pruneStaleLeadingTasksAndCheckEmpty(job);
        if (!mutableQueue.isEmpty()) {
            final IRequest<?> nextQueued = requestManager.getRequestForToken(mutableQueue.peekFirst());
            if (nextQueued instanceof StandardRequests.PickupRequest) {
                return AIWorkerState.PICKUP;
            }
        } else {
            // Personal queue is empty: look for the closest pending PickupRequest in the primary Warehouse
            // (or in a 0-courier / backlogged secondary Warehouse)
            final BlockPos workerPos = worker.blockPosition();
            final IWareHouse primaryWarehouse = job.findWareHouse();
            if (primaryWarehouse != null && pullClosestPickupFromWarehouse(primaryWarehouse, workerPos, requestManager, mutableQueue)) {
                return AIWorkerState.PICKUP;
            }

            if (job.getColony().getServerBuildingManager() != null) {
                for (final IWareHouse otherWarehouse : job.getColony().getServerBuildingManager().getWareHouses()) {
                    if (otherWarehouse == null
                            || otherWarehouse.getBuildingLevel() <= 0
                            || (primaryWarehouse != null && otherWarehouse.getID().equals(primaryWarehouse.getID()))) {
                        continue;
                    }
                    final int couriers = MultiWarehouseLogisticsHelper.getAssignedCourierCount(otherWarehouse);
                    final WarehouseRequestQueueModule qm = otherWarehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
                    if (qm != null && (couriers == 0 || qm.getMutableRequestList().size() > couriers * 2)) {
                        if (pullClosestPickupFromWarehouse(otherWarehouse, workerPos, requestManager, mutableQueue)) {
                            return AIWorkerState.PICKUP;
                        }
                    }
                }
            }
        }

        // If the courier's inventory is not empty and no more pickups exist, dump at the warehouse now
        if (!worker.getInventoryCitizen().isEmpty()) {
            return AIWorkerState.DUMPING;
        }

        return null;
    }

    private static boolean pullClosestPickupFromWarehouse(
            final IBuilding warehouse,
            final BlockPos workerPos,
            final IRequestManager requestManager,
            final LinkedList<IToken<?>> mutableQueue) {
        final WarehouseRequestQueueModule queueModule = warehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
        if (queueModule == null || queueModule.getMutableRequestList().isEmpty()) {
            return false;
        }
        IToken<?> bestPickupToken = null;
        double bestDistSq = Double.MAX_VALUE;

        for (final IToken<?> token : queueModule.getMutableRequestList()) {
            final IRequest<?> req = requestManager.getRequestForToken(token);
            if (req instanceof StandardRequests.PickupRequest) {
                final BlockPos targetPos = req.getRequester().getLocation().getInDimensionLocation();
                final double distSq = workerPos.distSqr(targetPos);
                if (distSq < bestDistSq) {
                    bestDistSq = distSq;
                    bestPickupToken = token;
                }
            }
        }

        if (bestPickupToken != null) {
            mutableQueue.addFirst(bestPickupToken);
            queueModule.getMutableRequestList().remove(bestPickupToken);
            queueModule.markDirty();
            return true;
        }
        return false;
    }

    /**
     * Allows a hungry Courier ({@link JobDeliveryman}) to walk to their assigned Warehouse
     * (or another built Warehouse in the colony if their primary Warehouse has no food)
     * and eat food directly from the Warehouse inventory instead of walking to a Restaurant.
     *
     * @param citizen the eating citizen entity
     * @return {@link EntityAIEatTask.EatingState#GO_TO_HUT} while walking to the Warehouse,
     *         {@link EntityAIEatTask.EatingState#EAT} once food is acquired,
     *         or {@code null} if the citizen is not a courier or no Warehouse has food
     */
    @Nullable
    public static EntityAIEatTask.EatingState tryEatAtWarehouse(final EntityCitizen citizen) {
        if (!AdvancedColoniesConfig.LOGISTICS.deliverymanEatAtWarehouse.get()) {
            return null;
        }

        final ICitizenData citizenData = citizen.getCitizenData();
        if (citizenData == null || !(citizenData.getJob() instanceof JobDeliveryman deliveryJob)) {
            return null;
        }

        final IWareHouse primaryWarehouse = deliveryJob.findWareHouse();
        if (primaryWarehouse == null) {
            return null;
        }

        // Check if the courier already has edible food in their inventory
        final RestaurantMenuModule primaryMenuModule = primaryWarehouse.getModule(BuildingModules.NETHERMINER_MENU);
        final Set<ItemStorage> primaryMenu = (primaryMenuModule != null && !primaryMenuModule.getMenu().isEmpty())
                ? primaryMenuModule.getMenu()
                : null;

        int existingSlot = FoodUtils.getBestFoodForCitizen(citizen.getInventoryCitizen(), citizenData, primaryMenu);
        if (existingSlot == -1 && primaryMenu != null) {
            existingSlot = FoodUtils.getBestFoodForCitizen(citizen.getInventoryCitizen(), citizenData, null);
        }
        if (existingSlot != -1) {
            return EntityAIEatTask.EatingState.EAT;
        }

        // Find the best Warehouse with edible food (checking primary Warehouse first, then secondary Warehouses)
        IWareHouse targetWarehouse = primaryWarehouse;
        ItemStorage storageToGet = findEdibleFoodInWarehouse(citizenData, primaryWarehouse);

        if (storageToGet == null && citizenData.getColony() != null && citizenData.getColony().getServerBuildingManager() != null) {
            final List<IWareHouse> warehouses = new ArrayList<>(citizenData.getColony().getServerBuildingManager().getWareHouses());
            final BlockPos citizenPos = citizen.blockPosition();
            warehouses.sort(Comparator.comparingDouble(w -> w.getID().distSqr(citizenPos)));
            for (final IWareHouse candidate : warehouses) {
                if (candidate == null || candidate.getID().equals(primaryWarehouse.getID()) || candidate.getBuildingLevel() <= 0) {
                    continue;
                }
                final ItemStorage candidateFood = findEdibleFoodInWarehouse(citizenData, candidate);
                if (candidateFood != null) {
                    targetWarehouse = candidate;
                    storageToGet = candidateFood;
                    break;
                }
            }
        }

        if (storageToGet == null) {
            return null;
        }

        if (!EntityNavigationUtils.walkToBuilding(citizen, targetWarehouse)) {
            return EntityAIEatTask.EatingState.GO_TO_HUT;
        }

        final double foodValue = Math.max(1.0D, FoodUtils.getFoodValue(storageToGet.getItemStack(), citizen));
        final int qty = Math.max(1, (int) Math.ceil((FULL_SATURATION - citizenData.getSaturation()) / foodValue));
        if (InventoryUtils.transferItemStackIntoNextBestSlotInItemHandler(
                targetWarehouse,
                storageToGet,
                qty,
                citizen.getInventoryCitizen())) {
            return EntityAIEatTask.EatingState.EAT;
        }

        return null;
    }

    @Nullable
    private static ItemStorage findEdibleFoodInWarehouse(final ICitizenData citizenData, final IWareHouse warehouse) {
        final RestaurantMenuModule menuModule = warehouse.getModule(BuildingModules.NETHERMINER_MENU);
        final Set<ItemStorage> menu = (menuModule != null && !menuModule.getMenu().isEmpty())
                ? menuModule.getMenu()
                : null;
        ItemStorage storage = FoodUtils.checkForFoodInBuilding(citizenData, menu, warehouse);
        if (storage == null && menu != null) {
            storage = FoodUtils.checkForFoodInBuilding(citizenData, null, warehouse);
        }
        return storage;
    }
}
