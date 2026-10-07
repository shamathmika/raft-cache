package com.distributed.cache.replication;

import com.distributed.cache.raft.LogEntry;
import com.distributed.cache.storage.LogPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * RaftLog manages the replicated log for a Raft node.
 *
 * The log is stored both in-memory (for fast access) and on disk (for durability).
 * All operations are thread-safe using read-write locks.
 *
 * Log indices are 1-based. Entries up to {@code snapshotIndex} have been compacted
 * into a snapshot; the in-memory list holds entries snapshotIndex+1 .. lastIndex.
 */
public class RaftLog {
    private static final Logger logger = LoggerFactory.getLogger(RaftLog.class);

    private final List<LogEntry> entries;
    private final LogPersistence persistence;
    private final ReadWriteLock lock;

    private long snapshotIndex = 0;
    private int snapshotTerm = 0;

    private volatile long commitIndex;
    private volatile long lastApplied;

    /**
     * Create a new RaftLog instance
     *
     * @param nodeId The ID of this node (for persistence)
     */
    public RaftLog(String nodeId) {
        this.entries = new ArrayList<>();
        this.persistence = new LogPersistence(nodeId);
        this.lock = new ReentrantReadWriteLock();
        this.commitIndex = 0;
        this.lastApplied = 0;

        // Load existing log from disk
        List<LogEntry> loadedEntries = persistence.loadLog();
        entries.addAll(loadedEntries);
        if (!entries.isEmpty()) {
            // A compacted log starts after the snapshot; the snapshot term is filled in
            // by restoreSnapshotMeta() once the snapshot itself has been loaded.
            snapshotIndex = entries.get(0).getIndex() - 1;
        }

        logger.info("RaftLog initialized for node {}: {} entries loaded from disk", nodeId, entries.size());
    }

    private int offset(long index) {
        return (int) (index - snapshotIndex - 1);
    }

    private long getLastIndexUnlocked() {
        return snapshotIndex + entries.size();
    }

    /**
     * Append a new entry to the log
     *
     * @param entry The entry to append
     */
    public void append(LogEntry entry) {
        lock.writeLock().lock();
        try {
            if (entry.getIndex() != getLastIndexUnlocked() + 1) {
                throw new IllegalStateException("Out of order append: index " + entry.getIndex()
                        + " after " + getLastIndexUnlocked());
            }
            entries.add(entry);
            persistence.appendEntry(entry);
            logger.debug("Appended entry: {}", entry);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Get a log entry at a specific index
     *
     * @param index The index (1-based)
     * @return The log entry, or null if it is compacted or out of bounds
     */
    public LogEntry getEntry(long index) {
        lock.readLock().lock();
        try {
            if (index <= snapshotIndex || index > getLastIndexUnlocked()) {
                return null;
            }
            return entries.get(offset(index));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Term of the entry at index, including the snapshot boundary.
     *
     * @return the term, or -1 if the index is compacted away or beyond the log
     */
    public int getTermAt(long index) {
        lock.readLock().lock();
        try {
            if (index == snapshotIndex) {
                return snapshotTerm;
            }
            if (index < snapshotIndex || index > getLastIndexUnlocked()) {
                return -1;
            }
            return entries.get(offset(index)).getTerm();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get all entries starting from a specific index
     *
     * @param index The starting index (1-based, inclusive)
     * @return List of entries from index onwards
     */
    public List<LogEntry> getEntriesSince(long index) {
        return getEntries(index, Integer.MAX_VALUE);
    }

    /**
     * Get at most max entries starting at index (inclusive).
     */
    public List<LogEntry> getEntries(long index, int max) {
        lock.readLock().lock();
        try {
            if (index <= snapshotIndex || index > getLastIndexUnlocked()) {
                return new ArrayList<>();
            }
            int start = offset(index);
            int end = (int) Math.min(entries.size(), (long) start + max);
            return new ArrayList<>(entries.subList(start, end));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Delete all entries from a specific index onwards
     * Used when resolving log conflicts
     *
     * @param index The index to delete from (1-based, inclusive)
     */
    public void deleteEntriesFrom(long index) {
        lock.writeLock().lock();
        try {
            if (index <= snapshotIndex || index > getLastIndexUnlocked()) {
                return;
            }
            int start = offset(index);
            int removed = entries.size() - start;
            entries.subList(start, entries.size()).clear();
            persistence.rewrite(entries);
            logger.info("Deleted {} entries from index {}", removed, index);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Get the index of the last entry in the log
     *
     * @return The last index, or the snapshot index if no entries follow it
     */
    public long getLastIndex() {
        lock.readLock().lock();
        try {
            return getLastIndexUnlocked();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get the term of the last entry in the log
     *
     * @return The last term, or the snapshot term if no entries follow it
     */
    public int getLastTerm() {
        lock.readLock().lock();
        try {
            if (entries.isEmpty()) {
                return snapshotTerm;
            }
            return entries.get(entries.size() - 1).getTerm();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Check if a candidate's log is at least as up-to-date as this log (Raft §5.4.1).
     *
     * @param lastLogIndex The candidate's last log index
     * @param lastLogTerm The candidate's last log term
     * @return true if the candidate's log is at least as up-to-date as ours
     */
    public boolean isUpToDate(long lastLogIndex, int lastLogTerm) {
        lock.readLock().lock();
        try {
            int ourLastTerm = getLastTerm();
            long ourLastIndex = getLastIndexUnlocked();

            // Higher term wins
            if (lastLogTerm != ourLastTerm) {
                return lastLogTerm > ourLastTerm;
            }

            // Same term: longer log wins
            return lastLogIndex >= ourLastIndex;
        } finally {
            lock.readLock().unlock();
        }
    }

    public long getSnapshotIndex() {
        lock.readLock().lock();
        try {
            return snapshotIndex;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get the current commit index
     */
    public long getCommitIndex() {
        return commitIndex;
    }

    /**
     * Set the commit index
     * The commit index should only increase
     */
    public synchronized void setCommitIndex(long commitIndex) {
        if (commitIndex > this.commitIndex) {
            long oldCommitIndex = this.commitIndex;
            this.commitIndex = commitIndex;
            logger.debug("Updated commitIndex: {} -> {}", oldCommitIndex, commitIndex);
        }
    }

    /**
     * Get the last applied index
     */
    public long getLastApplied() {
        return lastApplied;
    }

    /**
     * Set the last applied index
     * The last applied index should only increase
     */
    public synchronized void setLastApplied(long lastApplied) {
        if (lastApplied > this.lastApplied) {
            long oldLastApplied = this.lastApplied;
            this.lastApplied = lastApplied;
            logger.debug("Updated lastApplied: {} -> {}", oldLastApplied, lastApplied);
        }
    }

    /**
     * Number of entries held in the log (i.e. not yet compacted into a snapshot).
     * Used by snapshot manager to determine when to create snapshots.
     */
    public long getLogSize() {
        return size();
    }

    /**
     * Compact the log: drop every entry up to and including upToIndex, which a
     * snapshot now covers, and rewrite the on-disk log without them.
     *
     * @return The number of entries deleted
     */
    public int compact(long upToIndex, int upToTerm) {
        lock.writeLock().lock();
        try {
            if (upToIndex <= snapshotIndex) {
                return 0;
            }
            int deleted = (int) Math.min(entries.size(), upToIndex - snapshotIndex);
            entries.subList(0, deleted).clear();
            snapshotIndex = upToIndex;
            snapshotTerm = upToTerm;
            persistence.rewrite(entries);
            logger.info("Compacted {} log entries up to index {}", deleted, upToIndex);
            return deleted;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Called on startup after a snapshot is loaded from disk: entries the snapshot
     * covers are dropped (they may still be on disk if we crashed mid-compaction).
     */
    public void restoreSnapshotMeta(long index, int term) {
        lock.writeLock().lock();
        try {
            int drop = (int) Math.max(0, Math.min(entries.size(), index - snapshotIndex));
            entries.subList(0, drop).clear();
            snapshotIndex = index;
            snapshotTerm = term;
            if (drop > 0) {
                persistence.rewrite(entries);
            }
        } finally {
            lock.writeLock().unlock();
        }
        setCommitIndex(index);
        setLastApplied(index);
    }

    /**
     * Install a snapshot received from the leader (Raft §7). If our log has an entry
     * matching the snapshot's last entry, the entries after it are kept; otherwise
     * the whole log is discarded.
     */
    public void installSnapshot(long index, int term) {
        lock.writeLock().lock();
        try {
            boolean matches = index > snapshotIndex && index <= getLastIndexUnlocked()
                    && entries.get(offset(index)).getTerm() == term;
            if (matches) {
                entries.subList(0, offset(index) + 1).clear();
            } else {
                entries.clear();
            }
            snapshotIndex = index;
            snapshotTerm = term;
            persistence.rewrite(entries);
        } finally {
            lock.writeLock().unlock();
        }
        setCommitIndex(index);
        setLastApplied(index);
    }

    /**
     * Get the total number of entries in the log
     */
    public int size() {
        lock.readLock().lock();
        try {
            return entries.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get a copy of all entries (for debugging/testing)
     */
    public List<LogEntry> getAllEntries() {
        lock.readLock().lock();
        try {
            return new ArrayList<>(entries);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Close the log and release resources
     */
    public void close() {
        persistence.close();
    }
}
