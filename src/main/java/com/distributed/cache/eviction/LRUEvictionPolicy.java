package com.distributed.cache.eviction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Evicts the keys that were accessed least recently.
 */
public class LRUEvictionPolicy implements EvictionPolicy {
    private static final Logger logger = LoggerFactory.getLogger(LRUEvictionPolicy.class);

    private final Map<String, Long> accessTimes;

    public LRUEvictionPolicy() {
        this.accessTimes = new ConcurrentHashMap<>();
    }

    @Override
    public List<String> selectKeysToEvict(Map<String, String> currentData, int count) {
        if (currentData.isEmpty() || count <= 0) {
            return Collections.emptyList();
        }

        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        for (String key : currentData.keySet()) {
            entries.add(new AbstractMap.SimpleEntry<>(key, accessTimes.getOrDefault(key, 0L)));
        }
        entries.sort(Comparator.comparingLong(Map.Entry::getValue));

        List<String> keysToEvict = new ArrayList<>();
        for (int i = 0; i < Math.min(count, entries.size()); i++) {
            keysToEvict.add(entries.get(i).getKey());
        }

        logger.info("LRU selected {} keys for eviction", keysToEvict.size());
        return keysToEvict;
    }

    @Override
    public void recordAccess(String key) {
        accessTimes.put(key, System.currentTimeMillis());
    }

    @Override
    public String getPolicyName() {
        return "LRU";
    }

    @Override
    public void onEvicted(String key) {
        accessTimes.remove(key);
    }
}
