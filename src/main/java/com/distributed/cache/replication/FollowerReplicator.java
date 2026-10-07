package com.distributed.cache.replication;

import com.distributed.cache.grpc.AppendEntriesRequest;
import com.distributed.cache.grpc.RaftEntry;
import com.distributed.cache.raft.LogEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * FollowerReplicator handles the log side of AppendEntries on follower nodes
 * (Raft §5.3). Term checks and timer resets are done by RaftNode before calling in.
 */
public class FollowerReplicator {
    private static final Logger logger = LoggerFactory.getLogger(FollowerReplicator.class);

    private final String nodeId;
    private final RaftLog raftLog;

    public record Result(boolean success, long matchIndex) {
    }

    public FollowerReplicator(String nodeId, RaftLog raftLog) {
        this.nodeId = nodeId;
        this.raftLog = raftLog;
        logger.info("FollowerReplicator initialized for node {}", nodeId);
    }

    /**
     * Apply an AppendEntries request from the current leader to the local log.
     */
    public Result handleAppendEntries(AppendEntriesRequest request) {
        long prevLogIndex = request.getPrevLogIndex();
        long snapshotIndex = raftLog.getSnapshotIndex();

        // 1. Our log must contain an entry at prevLogIndex with prevLogTerm. Anything at
        //    or below our snapshot is committed, and committed entries always match.
        if (prevLogIndex > snapshotIndex) {
            int ourTerm = raftLog.getTermAt(prevLogIndex);
            if (ourTerm == -1) {
                logger.debug("Rejecting AppendEntries: missing entry at prevLogIndex {}", prevLogIndex);
                return new Result(false, 0);
            }
            if (ourTerm != request.getPrevLogTerm()) {
                logger.debug("Rejecting AppendEntries: term mismatch at prevLogIndex {} (expected {}, got {})",
                        prevLogIndex, request.getPrevLogTerm(), ourTerm);
                // The conflicting entry and everything after it are uncommitted; drop them
                raftLog.deleteEntriesFrom(prevLogIndex);
                return new Result(false, 0);
            }
        }

        // 2. Append new entries, truncating at the first conflict (§5.3 step 3-4)
        int appended = 0;
        for (RaftEntry proto : request.getEntriesList()) {
            if (proto.getIndex() <= raftLog.getSnapshotIndex()) {
                continue;
            }
            int existingTerm = raftLog.getTermAt(proto.getIndex());
            if (existingTerm == proto.getTerm()) {
                continue;
            }
            if (existingTerm != -1) {
                logger.info("Conflict at index {}: deleting entries from here", proto.getIndex());
                raftLog.deleteEntriesFrom(proto.getIndex());
            }
            raftLog.append(LogEntry.fromProto(proto));
            appended++;
        }
        if (appended > 0) {
            logger.debug("Appended {} new entries to log", appended);
        }

        // 3. Only entries up to the last one this request vouched for are known to
        //    match the leader; anything beyond may be stale and must not be committed.
        long lastVerified = Math.max(prevLogIndex + request.getEntriesCount(), snapshotIndex);
        if (request.getLeaderCommit() > raftLog.getCommitIndex()) {
            raftLog.setCommitIndex(Math.min(request.getLeaderCommit(), lastVerified));
        }
        return new Result(true, lastVerified);
    }
}
