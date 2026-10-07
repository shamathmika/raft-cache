package com.distributed.cache.store;

import com.distributed.cache.eviction.EvictionPolicy;
import com.distributed.cache.eviction.MLEvictionPolicy;
import com.distributed.cache.eviction.MLPrediction;
import com.distributed.cache.raft.LogEntry;
import com.distributed.cache.raft.LogEntryType;
import com.distributed.cache.raft.NotLeaderException;
import com.distributed.cache.raft.RaftNode;
import com.distributed.cache.raft.ReadIndexManager;
import com.distributed.cache.raft.Snapshot;
import com.distributed.cache.replication.RaftLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Key-value store state machine that integrates with Raft consensus.
 *
 * Writes (PUT/DELETE) are appended to the Raft log and complete once the entry is
 * committed and applied. Committed entries are applied strictly in log order by
 * {@link #applyCommitted()}, the only code path that mutates the data.
 */
public class KeyValueStore {
    private static final Logger logger = LoggerFactory.getLogger(KeyValueStore.class);
    private static final int DEFAULT_MAX_CACHE_SIZE = 1000;
    private static final double EVICTION_BATCH_RATIO = 0.1;
    private static final int EVICTION_HISTORY_SIZE = 20;
    private static final long APPLY_WAIT_TIMEOUT_MS = 5000;

    private final ConcurrentHashMap<String, String> data;
    private final Map<String, Long> lastAppliedSequence;
    private final RaftLog raftLog;
    private final String nodeId;
    private final AccessTracker accessTracker;
    private ReadIndexManager readIndexManager;
    private RaftNode raftNode;
    private final EvictionPolicy evictionPolicy;
    private final int maxCacheSize;
    private final Deque<Map<String, Object>> recentEvictions = new ConcurrentLinkedDeque<>();
    private final AtomicLong evictionCount = new AtomicLong();

    // index -> futures completed with the term of the entry applied at that index
    // (or -1 when the index was covered by an installed snapshot instead)
    private final TreeMap<Long, List<CompletableFuture<Long>>> applyWaiters = new TreeMap<>();

    public KeyValueStore(String nodeId, RaftLog raftLog) {
        this.nodeId = nodeId;
        this.data = new ConcurrentHashMap<>();
        this.lastAppliedSequence = new ConcurrentHashMap<>();
        this.raftLog = raftLog;
        this.accessTracker = new AccessTracker();
        this.accessTracker.start();
        this.maxCacheSize = resolveMaxCacheSize();
        this.evictionPolicy = new MLEvictionPolicy(accessTracker);

        logger.info("KeyValueStore initialized for node {} with ML-based eviction (max size: {})",
                nodeId, maxCacheSize);
    }

    /**
     * Cache capacity, overridable with -Dcache.max.size or CACHE_MAX_SIZE.
     */
    private static int resolveMaxCacheSize() {
        String configured = System.getProperty("cache.max.size", System.getenv("CACHE_MAX_SIZE"));
        if (configured != null && !configured.isBlank()) {
            try {
                int size = Integer.parseInt(configured.trim());
                if (size > 0) {
                    return size;
                }
                logger.warn("Ignoring non-positive cache size '{}'", configured);
            } catch (NumberFormatException e) {
                logger.warn("Ignoring invalid cache size '{}'", configured);
            }
        }
        return DEFAULT_MAX_CACHE_SIZE;
    }

    /**
     * Feed an access to both the statistics tracker used by the model and the
     * eviction policy's own bookkeeping.
     */
    private void recordAccess(String key) {
        accessTracker.recordAccess(key);
        evictionPolicy.recordAccess(key);
    }

    /**
     * Set the ReadIndexManager (called by RaftNode after initialization)
     */
    public void setReadIndexManager(ReadIndexManager readIndexManager) {
        this.readIndexManager = readIndexManager;
    }

    /**
     * Set the RaftNode (called by RaftNode after initialization)
     */
    public void setRaftNode(RaftNode raftNode) {
        this.raftNode = raftNode;
    }

    /**
     * Put a key-value pair into the store.
     * This operation goes through Raft consensus.
     *
     * @param key The key
     * @param value The value
     * @param clientId The client ID (for deduplication, may be null)
     * @param sequenceNumber The sequence number (for deduplication)
     * @return CompletableFuture that completes with the log index once committed and applied
     * @throws NotLeaderException if this node is not the leader
     */
    public CompletableFuture<Long> put(String key, String value, String clientId, long sequenceNumber) {
        logger.debug("PUT request: key='{}', value='{}', clientId='{}', seq={}", key, value, clientId, sequenceNumber);
        return submit(KeyValueCommand.put(key, value, clientId, sequenceNumber));
    }

    /**
     * Delete a key from the store.
     * This operation goes through Raft consensus.
     *
     * @return CompletableFuture that completes with the log index once committed and applied
     * @throws NotLeaderException if this node is not the leader
     */
    public CompletableFuture<Long> delete(String key, String clientId, long sequenceNumber) {
        logger.debug("DELETE request: key='{}', clientId='{}', seq={}", key, clientId, sequenceNumber);
        return submit(KeyValueCommand.delete(key, clientId, sequenceNumber));
    }

    private CompletableFuture<Long> submit(KeyValueCommand command) {
        if (raftNode == null) {
            throw new NotLeaderException("Store is not attached to a Raft node");
        }
        LogEntry entry = raftNode.appendCommand(command.toJson());
        return awaitApplied(entry.getIndex()).thenApply(appliedTerm -> {
            // A different term at our index means we lost leadership and a new leader
            // overwrote the entry: the write did not happen.
            if (appliedTerm != entry.getTerm()) {
                throw new NotLeaderException("Leadership lost before index " + entry.getIndex() + " committed");
            }
            return entry.getIndex();
        });
    }

    /**
     * Future completed once the state machine has applied the given index.
     * Its value is the term of the entry applied at exactly that index (-1 if a
     * snapshot covered it).
     */
    public CompletableFuture<Long> awaitApplied(long index) {
        CompletableFuture<Long> future = new CompletableFuture<>();
        synchronized (applyWaiters) {
            if (raftLog.getLastApplied() >= index) {
                future.complete(-1L);
            } else {
                applyWaiters.computeIfAbsent(index, k -> new ArrayList<>()).add(future);
            }
        }
        return future.orTimeout(APPLY_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private void completeWaiters(long appliedIndex, long appliedTerm) {
        synchronized (applyWaiters) {
            while (!applyWaiters.isEmpty() && applyWaiters.firstKey() <= appliedIndex) {
                Map.Entry<Long, List<CompletableFuture<Long>>> first = applyWaiters.pollFirstEntry();
                long term = first.getKey() == appliedIndex ? appliedTerm : -1L;
                first.getValue().forEach(f -> f.complete(term));
            }
        }
    }

    /**
     * Local read with no consistency checks.
     *
     * @param key The key
     * @return The value, or null if not found
     */
    public String get(String key) {
        String value = data.get(key);

        if (value != null) {
            recordAccess(key);
        }

        logger.debug("GET request (local): key='{}', value='{}'", key, value);
        return value;
    }

    /**
     * Get a value from the store with linearizable read guarantee.
     * Uses ReadIndex protocol to ensure the read sees all committed writes.
     *
     * @param key The key
     * @return CompletableFuture that completes with the value, or null if not found
     * @throws com.distributed.cache.raft.NotLeaderException if this node is not the leader
     */
    public CompletableFuture<String> getSafe(String key) {
        return readIndexManager.confirmReadIndex()
            .thenCompose(this::awaitApplied)
            .thenApply(ignored -> get(key));
    }

    /**
     * Get a value from the store with configurable consistency level.
     *
     * @param key The key
     * @param consistency The consistency level (STRONG, LEASE, or EVENTUAL)
     * @return CompletableFuture that completes with the value, or null if not found
     */
    public CompletableFuture<String> get(String key, ReadConsistency consistency) {
        switch (consistency) {
            case LEASE:
                if (raftNode != null && raftNode.hasValidReadLease()) {
                    // The lease proves no other leader exists; read once our own
                    // commitIndex has been applied.
                    logger.debug("GET request (lease): key='{}', leaseRemaining={}ms",
                               key, raftNode.getLeaseRemainingMs());
                    return awaitApplied(raftLog.getCommitIndex()).thenApply(ignored -> get(key));
                }
                logger.debug("GET request (lease -> strong): lease not valid, using ReadIndex");
                return getSafe(key);

            case EVENTUAL:
                return CompletableFuture.completedFuture(get(key));

            case STRONG:
            default:
                return getSafe(key);
        }
    }

    /**
     * Apply every committed-but-unapplied entry, in log order.
     */
    public synchronized void applyCommitted() {
        long commitIndex = raftLog.getCommitIndex();
        for (long i = raftLog.getLastApplied() + 1; i <= commitIndex; i++) {
            LogEntry entry = raftLog.getEntry(i);
            if (entry == null) {
                logger.error("Missing log entry at index {} (lastApplied={}, commitIndex={})",
                        i, raftLog.getLastApplied(), commitIndex);
                return;
            }
            applyCommand(entry);
        }
    }

    /**
     * Apply a committed log entry to the state machine.
     *
     * @param entry The log entry to apply
     */
    public synchronized void applyCommand(LogEntry entry) {
        try {
            if (entry.getType() == LogEntryType.COMMAND) {
                applyKeyValueCommand(KeyValueCommand.fromJson(entry.getCommand()));
            }
        } catch (Exception e) {
            logger.error("Failed to apply command from entry: {}", entry, e);
        }
        raftLog.setLastApplied(entry.getIndex());
        completeWaiters(entry.getIndex(), entry.getTerm());
    }

    private void applyKeyValueCommand(KeyValueCommand command) {
        String clientId = command.getClientId();
        if (clientId != null && !clientId.isEmpty()) {
            Long lastSeq = lastAppliedSequence.get(clientId);
            if (lastSeq != null && lastSeq >= command.getSequenceNumber()) {
                logger.debug("Skipping duplicate command: clientId='{}', seq={} (already applied seq={})",
                        clientId, command.getSequenceNumber(), lastSeq);
                return;
            }
            lastAppliedSequence.put(clientId, command.getSequenceNumber());
        }

        switch (command.getType()) {
            case PUT:
                if (!data.containsKey(command.getKey())) {
                    checkAndEvict();
                }
                data.put(command.getKey(), command.getValue());
                recordAccess(command.getKey());
                logger.debug("Applied PUT: key='{}'", command.getKey());
                break;

            case DELETE:
                data.remove(command.getKey());
                accessTracker.removeKey(command.getKey());
                evictionPolicy.onEvicted(command.getKey());
                logger.debug("Applied DELETE: key='{}'", command.getKey());
                break;

            default:
                logger.debug("Ignoring {} command for key '{}'", command.getType(), command.getKey());
        }
    }

    /**
     * Get a snapshot of the entire store (for debugging/testing)
     */
    public Map<String, String> getSnapshot() {
        return new HashMap<>(data);
    }

    /**
     * Get the number of key-value pairs in the store
     */
    public int size() {
        return data.size();
    }

    /**
     * Get the access tracker for statistics and ML predictions.
     */
    public AccessTracker getAccessTracker() {
        return accessTracker;
    }

    /**
     * Get all data in the store.
     *
     * @return A copy of all key-value pairs
     */
    public Map<String, String> getAllData() {
        return new HashMap<>(data);
    }

    /**
     * Capture the state machine at exactly lastApplied (the applier is excluded
     * while copying, so data and index agree).
     */
    public synchronized Snapshot captureSnapshot() {
        long index = raftLog.getLastApplied();
        int term = index > 0 ? raftLog.getTermAt(index) : 0;
        return new Snapshot(index, term, new HashMap<>(data), new HashMap<>(lastAppliedSequence));
    }

    /**
     * Replace the state with a snapshot received from the leader.
     */
    public synchronized void installSnapshot(Snapshot snapshot, RaftLog log) {
        log.installSnapshot(snapshot.getLastIncludedIndex(), snapshot.getLastIncludedTerm());
        restoreFromSnapshot(snapshot.getData(), snapshot.getLastAppliedSequence());
        completeWaiters(snapshot.getLastIncludedIndex(), -1L);
    }

    /**
     * Restore state from a snapshot.
     *
     * @param snapshotData The key-value data from the snapshot
     * @param snapshotSequence The last applied sequence numbers from the snapshot
     */
    public synchronized void restoreFromSnapshot(Map<String, String> snapshotData, Map<String, Long> snapshotSequence) {
        data.clear();
        data.putAll(snapshotData);
        lastAppliedSequence.clear();
        lastAppliedSequence.putAll(snapshotSequence);
        logger.info("Restored from snapshot: {} keys, {} client sequences",
                   snapshotData.size(), snapshotSequence.size());
    }

    /**
     * Make room for a new key once the cache is at capacity.
     */
    private void checkAndEvict() {
        if (data.size() < maxCacheSize) {
            return;
        }

        int numToEvict = Math.max(1, (int) (maxCacheSize * EVICTION_BATCH_RATIO));
        String policyName = evictionPolicy.getPolicyName();

        logger.info("Cache full ({}/{}), evicting {} keys using {} policy",
                data.size(), maxCacheSize, numToEvict, policyName);

        List<String> keysToEvict = evictionPolicy.selectKeysToEvict(new HashMap<>(data), numToEvict);
        long timestamp = System.currentTimeMillis();

        for (String key : keysToEvict) {
            data.remove(key);
            accessTracker.removeKey(key);
            evictionPolicy.onEvicted(key);
            evictionCount.incrementAndGet();

            recentEvictions.addLast(Map.of("key", key, "policy", policyName, "timestamp", timestamp));
            while (recentEvictions.size() > EVICTION_HISTORY_SIZE) {
                recentEvictions.pollFirst();
            }
        }

        logger.info("Evicted {} keys, cache size now: {}", keysToEvict.size(), data.size());
    }

    public String getEvictionPolicyName() {
        return evictionPolicy.getPolicyName();
    }

    /**
     * Score the resident keys with the eviction policy without evicting them.
     */
    public List<MLPrediction> previewEvictionCandidates() {
        if (evictionPolicy instanceof MLEvictionPolicy mlPolicy) {
            List<MLPrediction> predictions = mlPolicy.predict(data.keySet());
            predictions.sort(Comparator.comparingDouble(MLPrediction::getProbability));
            return predictions;
        }
        return List.of();
    }

    public Map<String, Object> getStats() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("cacheSize", data.size());
        stats.put("maxCacheSize", maxCacheSize);
        stats.put("evictionCount", evictionCount.get());
        stats.put("evictionPolicy", evictionPolicy.getPolicyName());
        stats.put("recentEvictions", new ArrayList<>(recentEvictions));
        stats.put("trackedKeys", accessTracker.getTrackedKeyCount());

        if (evictionPolicy instanceof MLEvictionPolicy mlPolicy) {
            stats.put("mlServiceAvailable", mlPolicy.isMLAvailable());
            Map<String, Object> modelInfo = mlPolicy.getModelInfo();
            if (modelInfo != null) {
                stats.put("model", modelInfo);
            }
        }

        return stats;
    }

    /**
     * Shutdown the key-value store and clean up resources.
     */
    public void shutdown() {
        accessTracker.stop();
        synchronized (applyWaiters) {
            applyWaiters.values().forEach(list -> list.forEach(
                    f -> f.completeExceptionally(new NotLeaderException("Node shutting down"))));
            applyWaiters.clear();
        }
        logger.info("KeyValueStore shutdown for node {}", nodeId);
    }
}
