package com.advancedcolonies.buildings.warehouse;

/**
 * Internal accessor interface implemented by {@code CourierAssignmentModuleViewMixin}
 * to update client-side assigned courier sets when reassigning a courier between Warehouses.
 */
public interface ICourierAssignmentModuleViewAccess {

    /**
     * Removes {@code citizenId} from the local client-side {@code workerIDs} set without
     * sending a duplicate packet.
     */
    void advancedColonies$removeWorkerIdLocally(int citizenId);
}
