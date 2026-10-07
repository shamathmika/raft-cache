package com.distributed.cache.replication;

import com.distributed.cache.grpc.AppendEntriesRequest;
import com.distributed.cache.grpc.AppendEntriesResponse;
import com.distributed.cache.grpc.InstallSnapshotRequest;
import com.distributed.cache.grpc.InstallSnapshotResponse;
import com.distributed.cache.raft.LogEntry;
import com.distributed.cache.raft.RaftNode;
import com.distributed.cache.raft.Snapshot;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * LeaderReplicator manages log replication from the leader to followers over gRPC.
 *
 * For each follower, it tracks:
 * - nextIndex: the next log entry to send to that follower
 * - matchIndex: the highest log entry known to be replicated on that follower
 *
 * At most one RPC is in flight per follower; a response immediately triggers the
 * next send if the follower is still behind, and a heartbeat tick every
 * HEARTBEAT_INTERVAL_MS covers idle periods. All state is guarded by the RaftNode
 * monitor, so term changes and replication never interleave.
 */
public class LeaderReplicator {
    private static final Logger logger = LoggerFactory.getLogger(LeaderReplicator.class);

    private static final int MAX_ENTRIES_PER_RPC = 512;
    private static final long SNAPSHOT_RPC_TIMEOUT_MS = 10_000;

    private final RaftNode node;
    private final String nodeId;
    private final long term;
    private final RaftLog raftLog;
    private final long noOpIndex;

    private final Map<String, Long> nextIndex = new HashMap<>();
    private final Map<String, Long> matchIndex = new HashMap<>();
    private final Set<String> inFlight = new HashSet<>();
    // wall-clock send time of the newest request each follower acknowledged in this term
    private final Map<String, Long> lastAckSentAt = new HashMap<>();
    private final List<PendingConfirm> pendingConfirms = new ArrayList<>();

    private ScheduledFuture<?> heartbeatTask;
    private boolean stopped = false;
    private long heartbeatRounds = 0;

    private record PendingConfirm(long startedAt, CompletableFuture<Boolean> future) {
    }

    /**
     * @param noOpIndex index of the NO_OP this leader appended; reads are only safe
     *                  once it is committed (the leader then knows the commit index)
     */
    public LeaderReplicator(RaftNode node, long term, RaftLog raftLog, long noOpIndex) {
        this.node = node;
        this.nodeId = node.getNodeId();
        this.term = term;
        this.raftLog = raftLog;
        this.noOpIndex = noOpIndex;

        long lastLogIndex = raftLog.getLastIndex();
        for (String peerId : node.getPeerIds()) {
            nextIndex.put(peerId, lastLogIndex + 1);
            matchIndex.put(peerId, 0L);
            lastAckSentAt.put(peerId, 0L);
        }
        logger.info("LeaderReplicator initialized for term {} with {} followers", term, nextIndex.size());
    }

    /**
     * Start the heartbeat/replication tick.
     */
    public void startReplication(ScheduledExecutorService timer, long intervalMs) {
        heartbeatTask = timer.scheduleAtFixedRate(this::tick, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Stop replication (called when stepping down from leader). Caller holds the node lock.
     */
    public void stopReplication() {
        stopped = true;
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
        }
        for (PendingConfirm p : pendingConfirms) {
            p.future().complete(false);
        }
        pendingConfirms.clear();
    }

    private void tick() {
        synchronized (node) {
            if (stopped) {
                return;
            }
            heartbeatRounds++;
            for (String peerId : nextIndex.keySet()) {
                sendTo(peerId);
            }
            advanceCommitIndex();
        }
    }

    /**
     * Push newly appended entries out right away instead of waiting for the next tick.
     * Caller holds the node lock.
     */
    public void kick() {
        for (String peerId : nextIndex.keySet()) {
            sendTo(peerId);
        }
        advanceCommitIndex();
    }

    // Caller holds the node lock.
    private void sendTo(String peerId) {
        if (stopped || inFlight.contains(peerId)) {
            return;
        }
        long next = nextIndex.get(peerId);
        long sentAt = System.currentTimeMillis();

        if (next <= raftLog.getSnapshotIndex()) {
            sendSnapshot(peerId, sentAt);
            return;
        }

        long prevLogIndex = next - 1;
        int prevLogTerm = raftLog.getTermAt(prevLogIndex);
        if (prevLogTerm == -1) {
            // compacted since the check above
            sendSnapshot(peerId, sentAt);
            return;
        }
        AppendEntriesRequest.Builder request = AppendEntriesRequest.newBuilder()
                .setTerm(term)
                .setLeaderId(nodeId)
                .setPrevLogIndex(prevLogIndex)
                .setPrevLogTerm(prevLogTerm)
                .setLeaderCommit(raftLog.getCommitIndex());
        for (LogEntry entry : raftLog.getEntries(next, MAX_ENTRIES_PER_RPC)) {
            request.addEntries(entry.toProto());
        }

        inFlight.add(peerId);
        node.raftStub(peerId).appendEntries(request.build(), observer(peerId,
                response -> onAppendEntriesResponse(peerId, sentAt, response)));
    }

    private void sendSnapshot(String peerId, long sentAt) {
        Snapshot snapshot = node.getSnapshotManager().getLatestSnapshot();
        if (snapshot == null) {
            logger.error("Follower {} needs index {} but no snapshot is available", peerId, nextIndex.get(peerId));
            return;
        }
        logger.info("Sending snapshot (lastIndex={}) to follower {}", snapshot.getLastIncludedIndex(), peerId);
        InstallSnapshotRequest request = InstallSnapshotRequest.newBuilder()
                .setTerm(term)
                .setLeaderId(nodeId)
                .setSnapshot(snapshot.toProto())
                .build();
        inFlight.add(peerId);
        // the snapshot may carry the whole state, so allow more than the heartbeat deadline
        node.raftStub(peerId).withDeadlineAfter(SNAPSHOT_RPC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .installSnapshot(request, observer(peerId,
                response -> onInstallSnapshotResponse(peerId, sentAt, snapshot.getLastIncludedIndex(), response)));
    }

    private <T> StreamObserver<T> observer(String peerId, Consumer<T> onResponse) {
        return new StreamObserver<>() {
            @Override
            public void onNext(T response) {
                synchronized (node) {
                    inFlight.remove(peerId);
                    if (!stopped) {
                        onResponse.accept(response);
                    }
                }
            }

            @Override
            public void onError(Throwable t) {
                synchronized (node) {
                    inFlight.remove(peerId);
                }
                node.onPeerUnreachable(peerId, t);
            }

            @Override
            public void onCompleted() {
            }
        };
    }

    // Caller holds the node lock.
    private void onAppendEntriesResponse(String peerId, long sentAt, AppendEntriesResponse response) {
        node.recordContact(peerId);
        if (response.getTerm() > term) {
            node.stepDown(response.getTerm());
            return;
        }
        acknowledge(peerId, sentAt);

        if (response.getSuccess()) {
            long newMatch = response.getMatchIndex();
            if (newMatch > matchIndex.get(peerId)) {
                matchIndex.put(peerId, newMatch);
            }
            nextIndex.put(peerId, Math.max(nextIndex.get(peerId), newMatch + 1));
            advanceCommitIndex();
        } else {
            // Back up: never past the follower's last entry, always by at least one
            long current = nextIndex.get(peerId);
            long backedUp = Math.max(1, Math.min(current - 1, response.getLastLogIndex() + 1));
            nextIndex.put(peerId, backedUp);
            logger.debug("Follower {} rejected AppendEntries, nextIndex {} -> {}", peerId, current, backedUp);
        }

        if (nextIndex.get(peerId) <= raftLog.getLastIndex() || !pendingConfirms.isEmpty()) {
            sendTo(peerId);
        }
    }

    // Caller holds the node lock.
    private void onInstallSnapshotResponse(String peerId, long sentAt, long snapshotIndex,
            InstallSnapshotResponse response) {
        node.recordContact(peerId);
        if (response.getTerm() > term) {
            node.stepDown(response.getTerm());
            return;
        }
        acknowledge(peerId, sentAt);
        matchIndex.put(peerId, Math.max(matchIndex.get(peerId), snapshotIndex));
        nextIndex.put(peerId, snapshotIndex + 1);
        advanceCommitIndex();
        sendTo(peerId);
    }

    /**
     * A follower answered with our term, i.e. it still accepts us as leader as of the
     * time the request was sent. Feeds both the read lease and ReadIndex confirmations.
     */
    private void acknowledge(String peerId, long sentAt) {
        lastAckSentAt.merge(peerId, sentAt, Math::max);

        long quorumAckTime = quorumAckTime();
        node.renewLease(quorumAckTime);

        pendingConfirms.removeIf(p -> {
            // strictly later: a request sent in the same millisecond may predate the read
            if (quorumAckTime > p.startedAt()) {
                p.future().complete(true);
                return true;
            }
            return false;
        });
    }

    /**
     * Latest time T such that a majority (counting the leader itself) acknowledged a
     * request sent at or after T.
     */
    private long quorumAckTime() {
        List<Long> times = new ArrayList<>(lastAckSentAt.values());
        times.add(Long.MAX_VALUE); // the leader always agrees with itself
        times.sort(Collections.reverseOrder());
        return times.get(majority() - 1);
    }

    private int majority() {
        return (nextIndex.size() + 1) / 2 + 1;
    }

    /**
     * If there exists an N such that N > commitIndex, a majority of
     * matchIndex[i] >= N, and log[N].term == currentTerm, then set commitIndex = N
     * (Raft §5.3, §5.4.2). Caller holds the node lock.
     */
    private void advanceCommitIndex() {
        List<Long> matches = new ArrayList<>(matchIndex.values());
        matches.add(raftLog.getLastIndex()); // leader's own log
        matches.sort(Collections.reverseOrder());
        long n = matches.get(majority() - 1);

        if (n > raftLog.getCommitIndex() && raftLog.getTermAt(n) == term) {
            raftLog.setCommitIndex(n);
            logger.debug("Advanced commitIndex to {}", n);
            node.signalApply();
        }
    }

    /**
     * ReadIndex step 2: complete with true once a majority acknowledges a heartbeat
     * sent after this call, proving we were still leader when the read started.
     * Caller holds the node lock.
     */
    public CompletableFuture<Boolean> confirmLeadership() {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        if (stopped) {
            future.complete(false);
            return future;
        }
        if (nextIndex.isEmpty()) {
            future.complete(true);
            return future;
        }
        pendingConfirms.add(new PendingConfirm(System.currentTimeMillis(), future));
        kick();
        return future;
    }

    /**
     * True once this leader's NO_OP is committed, i.e. its commitIndex is current.
     */
    public boolean isReadReady() {
        return raftLog.getCommitIndex() >= noOpIndex;
    }

    public long getHeartbeatRounds() {
        return heartbeatRounds;
    }

    public long getNextIndex(String followerId) {
        synchronized (node) {
            return nextIndex.getOrDefault(followerId, 0L);
        }
    }

    public long getMatchIndex(String followerId) {
        synchronized (node) {
            return matchIndex.getOrDefault(followerId, 0L);
        }
    }

    /**
     * Get all next indices (for replication state API)
     */
    public Map<String, Long> getAllNextIndex() {
        synchronized (node) {
            return new HashMap<>(nextIndex);
        }
    }

    /**
     * Get all match indices (for replication state API)
     */
    public Map<String, Long> getAllMatchIndex() {
        synchronized (node) {
            return new HashMap<>(matchIndex);
        }
    }

    /**
     * Get all peer IDs
     */
    public Set<String> getPeerIds() {
        return nextIndex.keySet();
    }
}
