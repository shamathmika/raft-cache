package com.distributed.cache.raft;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * ReadIndexManager implements the ReadIndex protocol for linearizable reads.
 *
 * The ReadIndex protocol ensures that reads see all committed writes by:
 * 1. Recording the current commitIndex (only valid once this leader's NO_OP committed)
 * 2. Confirming leadership with a majority via a fresh heartbeat round
 * 3. Waiting for state machine to apply up to that index
 *
 * This prevents reading stale data from a partitioned old leader.
 */
public class ReadIndexManager {
    private static final Logger logger = LoggerFactory.getLogger(ReadIndexManager.class);
    private static final long CONFIRMATION_TIMEOUT_MS = 1000;

    private final RaftNode raftNode;

    public ReadIndexManager(RaftNode raftNode) {
        this.raftNode = raftNode;
    }

    /**
     * Confirms read index using the ReadIndex protocol.
     *
     * @return CompletableFuture with readIndex
     * @throws NotLeaderException if not leader or loses leadership
     */
    public CompletableFuture<Long> confirmReadIndex() {
        if (!raftNode.isLeader()) {
            throw new NotLeaderException("Not leader, cannot serve reads", raftNode.getLeaderId());
        }

        long readIndex = raftNode.getCommitIndex();
        logger.debug("Starting ReadIndex confirmation: readIndex={}, term={}", readIndex, raftNode.getCurrentTerm());

        return raftNode.sendHeartbeatAndConfirmLeadership()
            .orTimeout(CONFIRMATION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .handle((confirmed, ex) -> {
                if (ex != null || !Boolean.TRUE.equals(confirmed)) {
                    throw new NotLeaderException("Could not confirm leadership with a quorum", raftNode.getLeaderId());
                }
                logger.debug("ReadIndex confirmed: readIndex={}", readIndex);
                return readIndex;
            });
    }
}
