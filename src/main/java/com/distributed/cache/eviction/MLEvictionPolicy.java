package com.distributed.cache.eviction;

import com.distributed.cache.store.AccessStats;
import com.distributed.cache.store.AccessTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Evicts the keys the model considers least likely to be requested again.
 *
 * Scores come from the RandomForest served by the ML service; if that service
 * is unreachable the policy degrades to LRU so the cache keeps working.
 */
public class MLEvictionPolicy implements EvictionPolicy {
    private static final Logger logger = LoggerFactory.getLogger(MLEvictionPolicy.class);

    private final MLClient mlClient;
    private final AccessTracker accessTracker;
    private final LRUEvictionPolicy lruFallback;

    public MLEvictionPolicy(AccessTracker accessTracker) {
        this(accessTracker, new MLClient());
    }

    public MLEvictionPolicy(AccessTracker accessTracker, MLClient mlClient) {
        this.accessTracker = accessTracker;
        this.mlClient = mlClient;
        this.lruFallback = new LRUEvictionPolicy();
    }

    @Override
    public List<String> selectKeysToEvict(Map<String, String> currentData, int count) {
        if (currentData.isEmpty() || count <= 0) {
            return Collections.emptyList();
        }

        if (!mlClient.isAvailable()) {
            logger.warn("ML service unavailable, falling back to LRU eviction");
            return lruFallback.selectKeysToEvict(currentData, count);
        }

        try {
            List<MLPrediction> predictions = predict(currentData.keySet());

            if (predictions.isEmpty()) {
                logger.warn("No ML predictions received, falling back to LRU");
                return lruFallback.selectKeysToEvict(currentData, count);
            }

            predictions.sort(Comparator.comparingDouble(MLPrediction::getProbability));
            List<MLPrediction> victims = predictions.subList(0, Math.min(count, predictions.size()));

            logger.info("ML eviction selected {} keys, highest victim probability {}",
                    victims.size(),
                    String.format("%.3f", victims.get(victims.size() - 1).getProbability()));

            return victims.stream().map(MLPrediction::getKey).collect(Collectors.toList());

        } catch (Exception e) {
            logger.error("ML eviction failed, falling back to LRU", e);
            return lruFallback.selectKeysToEvict(currentData, count);
        }
    }

    /**
     * Score the given keys without evicting anything.
     */
    public List<MLPrediction> predict(Collection<String> keys) {
        Map<String, AccessStats> statsByKey = new HashMap<>();
        for (String key : keys) {
            AccessStats stats = accessTracker.getStats(key);
            statsByKey.put(key, stats != null ? stats : new AccessStats(key));
        }
        return mlClient.getPredictions(statsByKey);
    }

    @Override
    public void recordAccess(String key) {
        lruFallback.recordAccess(key);
    }

    @Override
    public void onEvicted(String key) {
        lruFallback.onEvicted(key);
    }

    @Override
    public String getPolicyName() {
        return mlClient.isAvailable() ? "ML-BASED" : "ML-BASED (LRU-FALLBACK)";
    }

    public boolean isMLAvailable() {
        return mlClient.isAvailable();
    }

    public Map<String, Object> getModelInfo() {
        return mlClient.getModelInfo();
    }
}
