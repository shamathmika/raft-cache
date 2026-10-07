package com.distributed.cache.raft;

import com.distributed.cache.grpc.AppendEntriesRequest;
import com.distributed.cache.grpc.AppendEntriesResponse;
import com.distributed.cache.grpc.CacheServiceGrpc;
import com.distributed.cache.grpc.InstallSnapshotRequest;
import com.distributed.cache.grpc.InstallSnapshotResponse;
import com.distributed.cache.grpc.RaftServiceGrpc;
import com.distributed.cache.grpc.RequestVoteRequest;
import com.distributed.cache.grpc.RequestVoteResponse;
import com.distributed.cache.network.CacheGrpcService;
import com.distributed.cache.network.RaftGrpcService;
import com.distributed.cache.persistence.PersistentState;
import com.distributed.cache.replication.FollowerReplicator;
import com.distributed.cache.replication.LeaderReplicator;
import com.distributed.cache.replication.RaftLog;
import com.distributed.cache.store.KeyValueStore;
import io.grpc.ConnectivityState;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * RaftNode: core Raft state machine (elections, replication, snapshots) with gRPC
 * as the transport for both inter-node RPCs and the client API.
 *
 * Key behaviors:
 * - Hosts one gRPC server per node with RaftService and CacheService.
 * - Election timer for followers/candidates; LeaderReplicator ticks as heartbeat.
 * - Committed entries are applied in order by a single applier thread.
 *
 * Thread-safety: every Raft state transition happens under this object's monitor.
 */
public class RaftNode {
    private static final Logger logger = LoggerFactory.getLogger(RaftNode.class);

    static final long HEARTBEAT_INTERVAL_MS = 50;
    // Overridable so slower environments (e.g. kind) can avoid spurious elections.
    static final long ELECTION_TIMEOUT_MIN_MS = Long.parseLong(
            System.getProperty("raft.election.timeout.ms",
                    System.getenv().getOrDefault("RAFT_ELECTION_TIMEOUT_MS", "150")));
    static final long ELECTION_TIMEOUT_MAX_MS = 2 * ELECTION_TIMEOUT_MIN_MS;
    // Must stay below the election timeout: see ReadLease.
    static final long LEASE_DURATION_MS = ELECTION_TIMEOUT_MIN_MS / 2;
    private static final long RPC_TIMEOUT_MS = 500;
    private static final int MAX_MESSAGE_BYTES = 64 * 1024 * 1024;

    private final String nodeId;
    private final int port;

    private volatile long currentTerm;
    private volatile String votedFor;
    private volatile RaftState state = RaftState.FOLLOWER;
    private volatile String leaderId;

    private final Map<String, String> peers = new ConcurrentHashMap<>();
    private final Map<String, ManagedChannel> channels = new ConcurrentHashMap<>();
    private final Map<String, Long> lastContact = new ConcurrentHashMap<>();
    private final Map<String, Long> lastBackoffReset = new ConcurrentHashMap<>();

    private Server server;
    private CacheGrpcService cacheService;
    private volatile boolean running = false;

    private ScheduledExecutorService timer;
    private ScheduledExecutorService applier;
    private ScheduledFuture<?> electionTask;

    private final Set<String> votesReceived = new HashSet<>();
    private final Set<String> preVotesReceived = new HashSet<>();
    private long preVoteRound = 0;
    private final ReadLease readLease = new ReadLease(LEASE_DURATION_MS);

    private volatile long lastHeartbeatReceived = 0;
    private volatile long heartbeatsReceived = 0;
    private volatile long electionsStarted = 0;
    private long heartbeatsSentBefore = 0; // rounds from previous leaderships

    private final PersistentState persistentState;
    private final RaftLog raftLog;
    private final KeyValueStore kvStore;
    private final FollowerReplicator followerReplicator;
    private final SnapshotManager snapshotManager;
    private LeaderReplicator replicator;

    public RaftNode(String nodeId, int port) {
        this.nodeId = nodeId;
        this.port = port;

        // Load persistent state from disk
        this.persistentState = new PersistentState(nodeId);
        this.currentTerm = persistentState.getStoredTerm();
        this.votedFor = persistentState.getStoredVotedFor();

        // Log, state machine, and snapshot (the snapshot restores state and trims the log)
        this.raftLog = new RaftLog(nodeId);
        this.kvStore = new KeyValueStore(nodeId, raftLog);
        this.followerReplicator = new FollowerReplicator(nodeId, raftLog);
        this.kvStore.setReadIndexManager(new ReadIndexManager(this));
        this.kvStore.setRaftNode(this);
        this.snapshotManager = new SnapshotManager(nodeId, raftLog, kvStore);
        Snapshot loadedSnapshot = snapshotManager.loadLatestSnapshot();
        if (loadedSnapshot != null) {
            logger.info("Loaded snapshot on startup: lastIndex={}, dataSize={}",
                    loadedSnapshot.getLastIncludedIndex(), loadedSnapshot.getData().size());
        }

        logger.info("RaftNode initialized: id={}, port={}, initial_term={}, votedFor={}, lastLogIndex={}",
                nodeId, port, currentTerm, votedFor, raftLog.getLastIndex());
    }

    public void configurePeers(Map<String, String> peerMap) {
        peers.putAll(peerMap);
        logger.info("Configured {} peers: {}", peerMap.size(), peerMap.keySet());
    }

    public void addPeer(String peerId, String host, int port) {
        peers.put(peerId, host + ":" + port);
        logger.info("Added peer: {} at {}:{}", peerId, host, port);
    }

    public void start() throws IOException {
        logger.info("Starting Raft node: {}", nodeId);
        createExecutors();

        cacheService = new CacheGrpcService(this);
        server = Grpc.newServerBuilderForPort(port, InsecureServerCredentials.create())
                .addService(new RaftGrpcService(this))
                .addService(cacheService)
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .build()
                .start();

        for (Map.Entry<String, String> peer : peers.entrySet()) {
            channels.put(peer.getKey(), Grpc.newChannelBuilder(peer.getValue(), InsecureChannelCredentials.create())
                    .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                    .build());
        }

        running = true;
        lastHeartbeatReceived = System.currentTimeMillis();
        applier.scheduleWithFixedDelay(this::applyCommitted, 50, 50, TimeUnit.MILLISECONDS);
        applier.scheduleWithFixedDelay(() -> {
            try {
                takeSnapshotIfLogLarge();
            } catch (Exception e) {
                logger.error("Error during periodic snapshot check", e);
            }
        }, 10, 10, TimeUnit.SECONDS);

        synchronized (this) {
            resetElectionTimer();
        }
        logger.info("Node {} started gRPC server on port {}. State={}, Term={}", nodeId, port, state, currentTerm);
    }

    private void createExecutors() {
        timer = Executors.newScheduledThreadPool(1, r -> daemon(r, "RaftTimer-" + nodeId));
        applier = Executors.newScheduledThreadPool(1, r -> daemon(r, "ApplyEntries-" + nodeId));
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public void shutdown() {
        logger.info("Shutting down Raft node: {}", nodeId);
        synchronized (this) {
            running = false;
            stopElectionTimer();
            if (replicator != null) {
                replicator.stopReplication();
            }
        }
        // Stop accepting calls, fail requests still waiting on a commit (clients see
        // UNAVAILABLE and retry elsewhere), then let in-flight handlers finish.
        if (server != null) {
            server.shutdown();
        }
        kvStore.shutdown();
        if (timer != null) {
            timer.shutdownNow();
        }
        if (applier != null) {
            applier.shutdownNow();
        }
        try {
            if (server != null && !server.awaitTermination(1, TimeUnit.SECONDS)) {
                server.shutdownNow();
            }
            if (applier != null) {
                applier.awaitTermination(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        channels.values().forEach(ManagedChannel::shutdownNow);
        raftLog.close();
        logger.info("Node {} shutdown complete", nodeId);
    }

    // ------------------------------------------------------------------
    // Timers and elections
    // ------------------------------------------------------------------

    private void resetElectionTimer() {
        stopElectionTimer();
        if (timer == null || timer.isShutdown()) {
            return;
        }
        long timeout = ThreadLocalRandom.current().nextLong(ELECTION_TIMEOUT_MIN_MS, ELECTION_TIMEOUT_MAX_MS);
        electionTask = timer.schedule(this::onElectionTimeout, timeout, TimeUnit.MILLISECONDS);
    }

    private void stopElectionTimer() {
        if (electionTask != null) {
            electionTask.cancel(false);
        }
    }

    private synchronized void onElectionTimeout() {
        if (!running || state == RaftState.LEADER) {
            return;
        }
        logger.info("Node {} election timeout ({}ms since last heartbeat), starting pre-vote",
                nodeId, System.currentTimeMillis() - lastHeartbeatReceived);
        startPreVote();
    }

    /**
     * Ask peers whether they would vote for us at currentTerm + 1 before actually
     * bumping the term. Only a majority of "yes" starts a real election.
     */
    private synchronized void startPreVote() {
        preVoteRound++;
        preVotesReceived.clear();
        preVotesReceived.add(nodeId);
        resetElectionTimer(); // retry later if the pre-vote fails
        if (preVotesReceived.size() >= getMajority()) {
            startElection();
            return;
        }
        RequestVoteRequest request = RequestVoteRequest.newBuilder()
                .setTerm(currentTerm + 1)
                .setCandidateId(nodeId)
                .setLastLogIndex(raftLog.getLastIndex())
                .setLastLogTerm(raftLog.getLastTerm())
                .setPreVote(true)
                .build();
        long round = preVoteRound;
        for (String peerId : peers.keySet()) {
            raftStub(peerId).requestVote(request, voteObserver(peerId, r -> handlePreVoteResponse(round, r)));
        }
    }

    private synchronized void handlePreVoteResponse(long round, RequestVoteResponse response) {
        if (response.getTerm() > currentTerm) {
            stepDown(response.getTerm());
            return;
        }
        if (round != preVoteRound || state == RaftState.LEADER || !response.getVoteGranted()) {
            return;
        }
        preVotesReceived.add(response.getVoterId());
        if (preVotesReceived.size() >= getMajority()) {
            preVoteRound++; // start at most one election per round
            startElection();
        }
    }

    private StreamObserver<RequestVoteResponse> voteObserver(String peerId,
            java.util.function.Consumer<RequestVoteResponse> handler) {
        return new StreamObserver<>() {
            @Override
            public void onNext(RequestVoteResponse response) {
                recordContact(peerId);
                handler.accept(response);
            }

            @Override
            public void onError(Throwable t) {
                onPeerUnreachable(peerId, t);
            }

            @Override
            public void onCompleted() {
            }
        };
    }

    private synchronized void startElection() {
        currentTerm++;
        votedFor = nodeId;
        persistentState.saveState(currentTerm, votedFor);
        state = RaftState.CANDIDATE;
        leaderId = null;
        electionsStarted++;
        votesReceived.clear();
        votesReceived.add(nodeId);
        logger.info("Node {} started election for term {} (election #{})", nodeId, currentTerm, electionsStarted);

        resetElectionTimer();
        if (votesReceived.size() >= getMajority()) {
            becomeLeader();
            return;
        }

        RequestVoteRequest request = RequestVoteRequest.newBuilder()
                .setTerm(currentTerm)
                .setCandidateId(nodeId)
                .setLastLogIndex(raftLog.getLastIndex())
                .setLastLogTerm(raftLog.getLastTerm())
                .build();
        long electionTerm = currentTerm;
        for (String peerId : peers.keySet()) {
            raftStub(peerId).requestVote(request, voteObserver(peerId, r -> handleRequestVoteResponse(electionTerm, r)));
        }
    }

    private synchronized void handleRequestVoteResponse(long electionTerm, RequestVoteResponse response) {
        if (response.getTerm() > currentTerm) {
            stepDown(response.getTerm());
            return;
        }
        if (state != RaftState.CANDIDATE || currentTerm != electionTerm || !response.getVoteGranted()) {
            return;
        }
        votesReceived.add(response.getVoterId());
        logger.info("Node {} received vote from {}. Total: {}/{}", nodeId, response.getVoterId(),
                votesReceived.size(), getMajority());
        if (votesReceived.size() >= getMajority()) {
            logger.info("Node {} WON election with {}/{} votes!", nodeId, votesReceived.size(), getTotalNodes());
            becomeLeader();
        }
    }

    /**
     * RequestVote RPC handler (Raft §5.2, §5.4.1).
     */
    public synchronized RequestVoteResponse handleRequestVote(RequestVoteRequest request) {
        String candidateId = request.getCandidateId();
        recordContact(candidateId);
        boolean logOk = raftLog.isUpToDate(request.getLastLogIndex(), (int) request.getLastLogTerm());

        if (request.getPreVote()) {
            // Grant only if we would really vote: their term is ahead, their log is
            // current, and we have no live leader. Nothing about our state changes.
            boolean heardFromLeader = state == RaftState.LEADER || (leaderId != null
                    && System.currentTimeMillis() - lastHeartbeatReceived < ELECTION_TIMEOUT_MIN_MS);
            boolean grant = request.getTerm() > currentTerm && logOk && !heardFromLeader;
            logger.debug("Node {} pre-vote for {} at term {}: {}", nodeId, candidateId, request.getTerm(), grant);
            return voteResponse(grant);
        }

        // Leader stickiness (Raft thesis §4.2.3): while we hear from a live leader, ignore
        // candidates entirely. This is also what makes the leader's read lease safe.
        boolean leaderAlive = state == RaftState.FOLLOWER && leaderId != null
                && System.currentTimeMillis() - lastHeartbeatReceived < ELECTION_TIMEOUT_MIN_MS;
        if (leaderAlive && request.getTerm() > currentTerm) {
            logger.info("Node {} ignoring RequestVote from {} (term {}): leader {} is alive",
                    nodeId, candidateId, request.getTerm(), leaderId);
            return voteResponse(false);
        }

        if (request.getTerm() > currentTerm) {
            stepDown(request.getTerm());
        }

        boolean grant = request.getTerm() == currentTerm
                && (votedFor == null || votedFor.equals(candidateId))
                && logOk;
        if (grant) {
            votedFor = candidateId;
            persistentState.saveVotedFor(votedFor);
            resetElectionTimer();
            logger.info("Node {} GRANTED vote to {} for term {}", nodeId, candidateId, currentTerm);
        } else {
            logger.info("Node {} DENIED vote to {} for term {} (votedFor={}, logUpToDate={})",
                    nodeId, candidateId, request.getTerm(), votedFor, logOk);
        }
        return voteResponse(grant);
    }

    private RequestVoteResponse voteResponse(boolean granted) {
        return RequestVoteResponse.newBuilder()
                .setTerm(currentTerm).setVoteGranted(granted).setVoterId(nodeId).build();
    }

    /**
     * AppendEntries RPC handler (Raft §5.3).
     */
    public synchronized AppendEntriesResponse handleAppendEntries(AppendEntriesRequest request) {
        recordContact(request.getLeaderId());
        AppendEntriesResponse.Builder response = AppendEntriesResponse.newBuilder().setFollowerId(nodeId);

        if (request.getTerm() < currentTerm) {
            logger.debug("Rejecting AppendEntries from {} - stale term ({} < {})", request.getLeaderId(),
                    request.getTerm(), currentTerm);
            return response.setTerm(currentTerm).setSuccess(false).setLastLogIndex(raftLog.getLastIndex()).build();
        }

        acceptLeader(request.getTerm(), request.getLeaderId());

        FollowerReplicator.Result result = followerReplicator.handleAppendEntries(request);
        if (raftLog.getCommitIndex() > raftLog.getLastApplied()) {
            signalApply();
        }
        return response.setTerm(currentTerm)
                .setSuccess(result.success())
                .setMatchIndex(result.matchIndex())
                .setLastLogIndex(raftLog.getLastIndex())
                .build();
    }

    /**
     * InstallSnapshot RPC handler (Raft §7).
     */
    public synchronized InstallSnapshotResponse handleInstallSnapshot(InstallSnapshotRequest request) {
        recordContact(request.getLeaderId());
        if (request.getTerm() >= currentTerm) {
            acceptLeader(request.getTerm(), request.getLeaderId());
            if (request.getSnapshot().getLastIncludedIndex() > raftLog.getLastApplied()) {
                snapshotManager.installSnapshot(Snapshot.fromProto(request.getSnapshot()));
            }
        }
        return InstallSnapshotResponse.newBuilder().setTerm(currentTerm).setFollowerId(nodeId).build();
    }

    // Caller holds the monitor; request.term >= currentTerm.
    private void acceptLeader(long term, String newLeaderId) {
        if (term > currentTerm || state != RaftState.FOLLOWER) {
            stepDown(term);
        }
        if (!newLeaderId.equals(leaderId)) {
            logger.info("Node {} recognizes {} as leader for term {}", nodeId, newLeaderId, term);
        }
        leaderId = newLeaderId;
        lastHeartbeatReceived = System.currentTimeMillis();
        heartbeatsReceived++;
        resetElectionTimer();
    }

    // ------------------------------------------------------------------
    // Role transitions
    // ------------------------------------------------------------------

    public synchronized void becomeLeader() {
        if (state == RaftState.LEADER) {
            return;
        }
        logger.info("Node {} transitioning to LEADER (term={})", nodeId, currentTerm);
        state = RaftState.LEADER;
        leaderId = nodeId;
        stopElectionTimer();
        if (timer == null) {
            createExecutors();
        }

        // Append NO_OP entry to commit entries from previous terms
        long noOpIndex = raftLog.getLastIndex() + 1;
        raftLog.append(new LogEntry(noOpIndex, (int) currentTerm, "", LogEntryType.NO_OP));

        replicator = new LeaderReplicator(this, currentTerm, raftLog, noOpIndex);
        replicator.startReplication(timer, HEARTBEAT_INTERVAL_MS);
        replicator.kick();
        logger.info("Node {} is now LEADER - heartbeats every {}ms", nodeId, HEARTBEAT_INTERVAL_MS);
    }

    /**
     * Revert to follower, adopting newTerm if it is higher (also used by leaders and
     * candidates that discover a higher term).
     */
    public synchronized void stepDown(long newTerm) {
        if (newTerm > currentTerm) {
            logger.info("Node {} updating term from {} -> {}", nodeId, currentTerm, newTerm);
            currentTerm = newTerm;
            votedFor = null;
            leaderId = null;
            persistentState.saveState(currentTerm, votedFor);
        }
        if (state == RaftState.LEADER) {
            logger.warn("Node {} stepping down from leader (term={})", nodeId, currentTerm);
            heartbeatsSentBefore += replicator.getHeartbeatRounds();
            replicator.stopReplication();
            replicator = null;
            readLease.invalidate();
        }
        state = RaftState.FOLLOWER;
        resetElectionTimer();
    }

    public synchronized void becomeFollower() {
        stepDown(currentTerm);
    }

    // ------------------------------------------------------------------
    // Client-facing operations
    // ------------------------------------------------------------------

    /**
     * Append a client command to the log (leader only) and start replicating it.
     *
     * @throws NotLeaderException if this node is not the leader
     */
    public synchronized LogEntry appendCommand(String command) {
        if (state != RaftState.LEADER || replicator == null) {
            throw new NotLeaderException("Not leader", leaderId);
        }
        LogEntry entry = new LogEntry(raftLog.getLastIndex() + 1, (int) currentTerm, command, LogEntryType.COMMAND);
        raftLog.append(entry);
        replicator.kick();
        return entry;
    }

    /**
     * Confirm with a quorum that this node is still leader (ReadIndex).
     */
    public CompletableFuture<Boolean> sendHeartbeatAndConfirmLeadership() {
        synchronized (this) {
            if (state != RaftState.LEADER || replicator == null || !replicator.isReadReady()) {
                return CompletableFuture.completedFuture(false);
            }
            return replicator.confirmLeadership();
        }
    }

    /**
     * Snapshot + compact under the node monitor, so compaction never interleaves with
     * AppendEntries handling or replication reading the log.
     */
    public synchronized Snapshot takeSnapshot() {
        return snapshotManager.createSnapshot();
    }

    private synchronized void takeSnapshotIfLogLarge() {
        snapshotManager.checkAndCreateSnapshot();
    }

    // ------------------------------------------------------------------
    // Hooks used by LeaderReplicator / services
    // ------------------------------------------------------------------

    public void signalApply() {
        ScheduledExecutorService a = applier;
        if (a != null && !a.isShutdown()) {
            try {
                a.execute(this::applyCommitted);
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                // shutting down
            }
        }
    }

    private void applyCommitted() {
        try {
            kvStore.applyCommitted();
        } catch (Exception e) {
            logger.error("Error applying committed entries", e);
        }
    }

    public void renewLease(long sentAtMillis) {
        readLease.renewLease(sentAtMillis);
    }

    public void recordContact(String peerId) {
        if (peerId != null && peers.containsKey(peerId)) {
            lastContact.put(peerId, System.currentTimeMillis());
        }
    }

    /**
     * A peer RPC failed. gRPC backs off reconnects exponentially (up to minutes); a
     * Raft peer that restarts should be retried promptly, so reset the backoff at most
     * once a second per peer.
     */
    public void onPeerUnreachable(String peerId, Throwable t) {
        logger.debug("RPC to {} failed: {}", peerId, t.getMessage());
        ManagedChannel channel = channels.get(peerId);
        long now = System.currentTimeMillis();
        if (channel != null && channel.getState(false) == ConnectivityState.TRANSIENT_FAILURE
                && now - lastBackoffReset.getOrDefault(peerId, 0L) > 1000) {
            lastBackoffReset.put(peerId, now);
            channel.resetConnectBackoff();
        }
    }

    public RaftServiceGrpc.RaftServiceStub raftStub(String peerId) {
        return RaftServiceGrpc.newStub(channels.get(peerId)).withDeadlineAfter(RPC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Client stub to the current leader, or null if this node is leader / leader unknown.
     */
    public CacheServiceGrpc.CacheServiceBlockingStub leaderStub() {
        String leader = leaderId;
        if (leader == null || leader.equals(nodeId) || !channels.containsKey(leader)) {
            return null;
        }
        return CacheServiceGrpc.newBlockingStub(channels.get(leader));
    }

    public Set<String> getPeerIds() {
        return peers.keySet();
    }

    // ------------------------------------------------------------------
    // Getters for services, tests and instrumentation
    // ------------------------------------------------------------------

    private int getMajority() {
        return getTotalNodes() / 2 + 1;
    }

    private int getTotalNodes() {
        return peers.size() + 1;
    }

    public int getClusterSize() {
        return getTotalNodes();
    }

    public String getNodeId() {
        return nodeId;
    }

    public KeyValueStore getKvStore() {
        return kvStore;
    }

    public RaftLog getRaftLog() {
        return raftLog;
    }

    public SnapshotManager getSnapshotManager() {
        return snapshotManager;
    }

    public CacheGrpcService getCacheService() {
        return cacheService;
    }

    public int getPort() {
        return port;
    }

    public RaftState getState() {
        return state;
    }

    public long getCurrentTerm() {
        return currentTerm;
    }

    public long getCommitIndex() {
        return raftLog.getCommitIndex();
    }

    public String getLeaderId() {
        return leaderId;
    }

    public synchronized long getHeartbeatsSent() {
        return heartbeatsSentBefore + (replicator != null ? replicator.getHeartbeatRounds() : 0);
    }

    public long getHeartbeatsReceived() {
        return heartbeatsReceived;
    }

    public long getLastHeartbeatReceived() {
        return lastHeartbeatReceived;
    }

    /**
     * Peers we exchanged an RPC with within the last election-timeout window.
     */
    public int getConnectedPeerCount() {
        long cutoff = System.currentTimeMillis() - 2 * ELECTION_TIMEOUT_MAX_MS;
        return (int) lastContact.values().stream().filter(t -> t >= cutoff).count();
    }

    public String getVotedFor() {
        return votedFor;
    }

    public synchronized int getVoteCount() {
        return votesReceived.size();
    }

    public long getElectionsStarted() {
        return electionsStarted;
    }

    /**
     * Get the leader replicator (only available when this node is leader)
     */
    public LeaderReplicator getLeaderReplicator() {
        return replicator;
    }

    public synchronized void setCurrentTerm(long term) {
        this.currentTerm = term;
    }

    /**
     * Check if this node is currently the leader.
     */
    public boolean isLeader() {
        return state == RaftState.LEADER;
    }

    /**
     * Check if this node has a valid read lease.
     * A lease is valid only when the node is leader AND the lease hasn't expired.
     */
    public boolean hasValidReadLease() {
        return state == RaftState.LEADER && readLease.isValid();
    }

    /**
     * Get the remaining time on the read lease in milliseconds.
     */
    public long getLeaseRemainingMs() {
        return readLease.getRemainingMs();
    }

    // ====== Testing Initializer (no network startup) ======
    void testInitializeForUnitTests() {
        if (timer == null) {
            createExecutors();
        }
        running = true;
    }
}
