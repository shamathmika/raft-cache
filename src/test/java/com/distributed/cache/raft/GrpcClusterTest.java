package com.distributed.cache.raft;

import com.distributed.cache.grpc.GetResponse;
import com.distributed.cache.grpc.PutResponse;
import com.distributed.cache.grpc.RaftServiceGrpc;
import com.distributed.cache.grpc.ReadMode;
import com.distributed.cache.grpc.RequestVoteRequest;
import com.distributed.cache.grpc.RequestVoteResponse;
import com.distributed.cache.raft.client.CacheClient;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Leader election and log replication over the gRPC transport (3 nodes).
 */
class GrpcClusterTest {
    private LocalCluster cluster;

    @BeforeEach
    void setUp() throws Exception {
        cluster = new LocalCluster("grpc", 3);
    }

    @AfterEach
    void tearDown() {
        cluster.close();
    }

    @Test
    void electsExactlyOneLeaderOverGrpc() throws Exception {
        RaftNode leader = cluster.awaitLeader(5000);

        assertEquals(1, cluster.running().stream().filter(RaftNode::isLeader).count());
        for (RaftNode n : cluster.running()) {
            assertEquals(leader.getCurrentTerm(), n.getCurrentTerm());
            assertEquals(leader.getNodeId(), n.getLeaderId());
            if (n != leader) {
                assertEquals(RaftState.FOLLOWER, n.getState());
                assertTrue(n.getHeartbeatsReceived() > 0, n.getNodeId() + " should receive heartbeats");
            }
        }
    }

    @Test
    void newLeaderIsElectedAfterLeaderStops() throws Exception {
        RaftNode first = cluster.awaitLeader(5000);
        long firstTerm = first.getCurrentTerm();

        cluster.stop(cluster.indexOf(first));
        RaftNode second = cluster.awaitLeader(5000);

        assertNotEquals(first.getNodeId(), second.getNodeId());
        assertTrue(second.getCurrentTerm() > firstTerm);
    }

    @Test
    void replicatesWritesToEveryNodeOverGrpc() throws Exception {
        RaftNode leader = cluster.awaitLeader(5000);
        RaftNode follower = cluster.running().stream().filter(n -> n != leader).findFirst().orElseThrow();

        // Talk only to a follower: it must forward writes to the leader
        try (CacheClient client = new CacheClient(cluster.address(cluster.indexOf(follower)))) {
            long lastIndex = 0;
            for (int i = 0; i < 50; i++) {
                PutResponse r = client.put("key-" + i, "value-" + i);
                assertEquals(leader.getNodeId(), r.getServedBy());
                assertTrue(r.getIndex() > lastIndex, "commit indexes must increase");
                lastIndex = r.getIndex();
            }
            client.delete("key-0");

            long commit = leader.getCommitIndex();
            LocalCluster.await(() -> cluster.running().stream()
                    .allMatch(n -> n.getRaftLog().getLastApplied() >= commit), 5000, "all nodes apply the writes");
        }

        // Every node holds the identical log and state
        List<LogEntry> leaderLog = leader.getRaftLog().getAllEntries();
        for (RaftNode n : cluster.running()) {
            List<LogEntry> log = n.getRaftLog().getAllEntries();
            assertEquals(leaderLog.size(), log.size(), n.getNodeId() + " log length");
            for (int i = 0; i < log.size(); i++) {
                assertEquals(leaderLog.get(i).getIndex(), log.get(i).getIndex());
                assertEquals(leaderLog.get(i).getTerm(), log.get(i).getTerm());
                assertEquals(leaderLog.get(i).getCommand(), log.get(i).getCommand());
            }
            assertEquals(49, n.getKvStore().size(), n.getNodeId() + " key count");
            assertNull(n.getKvStore().get("key-0"));
            assertEquals("value-49", n.getKvStore().get("key-49"));
        }
    }

    @Test
    void readModesAreRoutedAsSpecified() throws Exception {
        RaftNode leader = cluster.awaitLeader(5000);
        RaftNode follower = cluster.running().stream().filter(n -> n != leader).findFirst().orElseThrow();

        try (CacheClient client = new CacheClient(cluster.address(cluster.indexOf(follower)))) {
            client.put("k", "v");

            GetResponse strong = client.get("k", ReadMode.STRONG);
            assertTrue(strong.getFound());
            assertEquals("v", strong.getValue());
            assertEquals(leader.getNodeId(), strong.getServedBy(), "STRONG reads are served by the leader");

            GetResponse lease = client.get("k", ReadMode.LEASE);
            assertEquals("v", lease.getValue());
            assertEquals(leader.getNodeId(), lease.getServedBy(), "LEASE reads are served by the leader");

            LocalCluster.await(() -> "v".equals(follower.getKvStore().get("k")), 2000, "follower applies k");
            GetResponse eventual = client.get("k", ReadMode.EVENTUAL);
            assertEquals("v", eventual.getValue());
            assertEquals(follower.getNodeId(), eventual.getServedBy(), "EVENTUAL reads are served locally");

            assertFalse(client.get("missing", ReadMode.STRONG).getFound());
        }
    }

    @Test
    void requestVoteRpcRejectsCandidateWithStaleLog() throws Exception {
        RaftNode leader = cluster.awaitLeader(5000);
        try (CacheClient client = new CacheClient(cluster.address(cluster.indexOf(leader)))) {
            client.put("k", "v");
        }
        RaftNode voter = cluster.running().stream().filter(n -> n != leader).findFirst().orElseThrow();
        LocalCluster.await(() -> voter.getRaftLog().getLastIndex() >= 2, 2000, "voter has the entries");
        cluster.stop(cluster.indexOf(leader)); // so the voter is not protected by leader stickiness
        Thread.sleep(RaftNode.ELECTION_TIMEOUT_MIN_MS);

        ManagedChannel channel = Grpc.newChannelBuilder(cluster.address(cluster.indexOf(voter)),
                InsecureChannelCredentials.create()).build();
        try {
            long term = voter.getCurrentTerm() + 100;
            RequestVoteResponse response = RaftServiceGrpc.newBlockingStub(channel).requestVote(
                    RequestVoteRequest.newBuilder()
                            .setTerm(term)
                            .setCandidateId("stale-candidate")
                            .setLastLogIndex(0)
                            .setLastLogTerm(0)
                            .build());
            assertFalse(response.getVoteGranted(), "a candidate missing committed entries must not get a vote");
            assertTrue(response.getTerm() >= term, "voter adopts the higher term even when denying");
        } finally {
            channel.shutdownNow();
        }
    }
}
