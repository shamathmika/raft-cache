package com.distributed.cache.raft;

import com.distributed.cache.replication.RaftLog;
import com.distributed.cache.store.KeyValueStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SnapshotManager handles the creation and restoration of snapshots.
 * Snapshots are created when the log size exceeds SNAPSHOT_THRESHOLD, or on demand
 * (TakeSnapshot RPC). The latest snapshot is kept in memory so the leader can send
 * it to followers whose next entry has already been compacted away.
 */
public class SnapshotManager {
    private static final Logger logger = LoggerFactory.getLogger(SnapshotManager.class);
    private static final long SNAPSHOT_THRESHOLD = 1000;

    private final String nodeId;
    private final RaftLog raftLog;
    private final KeyValueStore kvStore;
    private volatile Snapshot latest;

    public SnapshotManager(String nodeId, RaftLog raftLog, KeyValueStore kvStore) {
        this.nodeId = nodeId;
        this.raftLog = raftLog;
        this.kvStore = kvStore;
    }

    /**
     * Check if a snapshot should be created and create it if necessary.
     * Should be called periodically or after significant log growth.
     *
     * @return true if a snapshot was created, false otherwise
     */
    public boolean checkAndCreateSnapshot() {
        long logSize = raftLog.getLogSize();

        if (logSize >= SNAPSHOT_THRESHOLD) {
            logger.info("Log size {} exceeds threshold {}, creating snapshot",
                       logSize, SNAPSHOT_THRESHOLD);
            return createSnapshot() != null;
        }

        return false;
    }

    /**
     * Snapshot the state machine at lastApplied, persist it, then compact the log.
     *
     * @return the newest snapshot (possibly an existing one if nothing new was applied),
     *         or null if nothing has been applied yet or saving failed
     */
    public synchronized Snapshot createSnapshot() {
        Snapshot snapshot = kvStore.captureSnapshot();
        if (snapshot.getLastIncludedIndex() <= 0) {
            logger.debug("No entries applied yet, skipping snapshot");
            return null;
        }
        if (latest != null && snapshot.getLastIncludedIndex() <= latest.getLastIncludedIndex()) {
            return latest;
        }

        if (!snapshot.saveToDisk(nodeId)) {
            logger.error("Failed to save snapshot to disk");
            return null;
        }
        latest = snapshot;

        int deletedCount = raftLog.compact(snapshot.getLastIncludedIndex(), snapshot.getLastIncludedTerm());
        logger.info("Snapshot created: lastIndex={}, term={}, dataSize={}, deletedEntries={}",
                snapshot.getLastIncludedIndex(), snapshot.getLastIncludedTerm(),
                snapshot.getData().size(), deletedCount);
        return snapshot;
    }

    /**
     * Install a snapshot sent by the leader: persist it, reset the log around it
     * and replace the state machine contents.
     */
    public synchronized void installSnapshot(Snapshot snapshot) {
        if (!snapshot.saveToDisk(nodeId)) {
            throw new IllegalStateException("Failed to persist installed snapshot");
        }
        kvStore.installSnapshot(snapshot, raftLog);
        latest = snapshot;
        logger.info("Installed snapshot from leader: lastIndex={}, term={}, dataSize={}",
                snapshot.getLastIncludedIndex(), snapshot.getLastIncludedTerm(), snapshot.getData().size());
    }

    /**
     * Load the latest snapshot from disk and restore the state.
     *
     * @return The loaded snapshot, or null if no snapshot exists
     */
    public synchronized Snapshot loadLatestSnapshot() {
        Snapshot snapshot = Snapshot.loadFromDisk(nodeId);

        if (snapshot == null) {
            logger.info("No snapshot found for node {}", nodeId);
            return null;
        }

        kvStore.restoreFromSnapshot(snapshot.getData(), snapshot.getLastAppliedSequence());
        raftLog.restoreSnapshotMeta(snapshot.getLastIncludedIndex(), snapshot.getLastIncludedTerm());
        latest = snapshot;

        logger.info("Snapshot restored: lastIndex={}, term={}, dataSize={}",
                   snapshot.getLastIncludedIndex(),
                   snapshot.getLastIncludedTerm(),
                   snapshot.getData().size());
        return snapshot;
    }

    public Snapshot getLatestSnapshot() {
        return latest;
    }

    /**
     * Get the current snapshot threshold.
     */
    public static long getSnapshotThreshold() {
        return SNAPSHOT_THRESHOLD;
    }
}
