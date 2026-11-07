package com.taskforge.worker.execution;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class ClaimRegistry {

    private final ConcurrentHashMap<UUID, ActiveClaim> activeClaims = new ConcurrentHashMap<>();

    public void register(ActiveClaim claim) {
        activeClaims.put(claim.claimedRun().runId(), claim);
    }

    public boolean unregister(UUID runId) {
        return activeClaims.remove(runId) != null;
    }

    public List<ActiveClaim> snapshot() {
        return List.copyOf(activeClaims.values());
    }

    public int size() {
        return activeClaims.size();
    }

    public void clear() {
        activeClaims.clear();
    }

    public void interruptAll() {
        for (ActiveClaim claim : activeClaims.values()) {
            claim.markClaimLost();
        }
    }
}
