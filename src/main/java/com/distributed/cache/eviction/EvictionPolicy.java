package com.distributed.cache.eviction;

import java.util.List;
import java.util.Map;

/**
 * Strategy for choosing which keys leave the cache when it is full.
 */
public interface EvictionPolicy {

    /**
     * Choose up to {@code count} keys to remove from {@code currentData}.
     */
    List<String> selectKeysToEvict(Map<String, String> currentData, int count);

    void recordAccess(String key);

    String getPolicyName();

    /**
     * Called after a key has been removed so the policy can drop its state.
     */
    default void onEvicted(String key) {
    }
}
