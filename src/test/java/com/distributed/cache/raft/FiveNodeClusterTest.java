package com.distributed.cache.raft;

import com.distributed.cache.raft.client.CacheClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Durability tests against a 5-node cluster: every acknowledged write must be present
 * on every node after crashes, catch-up and concurrent load.
 */
class FiveNodeClusterTest {
    private LocalCluster cluster;

    @BeforeAll
    static void noEviction() {
        // eviction is a cache policy, not data loss; keep it out of these assertions
        System.setProperty("cache.max.size", "1000000");
    }

    @BeforeEach
    void setUp() throws Exception {
        cluster = new LocalCluster("five", 5);
    }

    @AfterEach
    void tearDown() {
        cluster.close();
    }

    @Test
    void followerReplaysItsOwnLogAndCatchesUpAfterCrash() throws Exception {
        RaftNode leader = cluster.awaitLeader(5000);
        int followerIdx = followerIndex(leader);
        Map<String, String> expected = new HashMap<>();

        try (CacheClient client = new CacheClient(cluster.clientAddresses())) {
            for (int i = 0; i < 50; i++) {
                client.put("a" + i, "v" + i);
                expected.put("a" + i, "v" + i);
            }
            long commit = leader.getCommitIndex();
            RaftNode follower = cluster.node(followerIdx);
            LocalCluster.await(() -> follower.getRaftLog().getLastApplied() >= commit, 5000, "follower applies");
            long logBeforeCrash = follower.getRaftLog().getLastIndex();

            cluster.stop(followerIdx);
            for (int i = 0; i < 50; i++) {
                client.put("b" + i, "v" + i);
                expected.put("b" + i, "v" + i);
            }

            RaftNode restarted = cluster.restart(followerIdx);
            assertTrue(restarted.getRaftLog().getLastIndex() >= logBeforeCrash,
                    "restarted node must reload its log from disk");
        }

        assertConverged(expected);
    }

    @Test
    void followerCatchesUpViaInstallSnapshotAfterLeaderCompacts() throws Exception {
        RaftNode leader = cluster.awaitLeader(5000);
        int followerIdx = followerIndex(leader);
        cluster.stop(followerIdx);
        Map<String, String> expected = new HashMap<>();

        try (CacheClient client = new CacheClient(cluster.clientAddresses())) {
            for (int i = 0; i < 200; i++) {
                client.put("k" + i, "v" + i);
                expected.put("k" + i, "v" + i);
            }
            // Compact the leader's log: the entries the follower is missing are gone
            assertNotNull(leader.takeSnapshot());
            assertTrue(leader.getRaftLog().getSnapshotIndex() > 0);

            for (int i = 0; i < 50; i++) {
                client.put("k" + i, "updated" + i);
                expected.put("k" + i, "updated" + i);
            }
            for (int i = 200; i < 250; i++) {
                client.put("k" + i, "v" + i);
                expected.put("k" + i, "v" + i);
            }
            client.delete("k199");
            expected.remove("k199");
        }

        RaftNode restarted = cluster.restart(followerIdx);
        assertConverged(expected);
        assertTrue(restarted.getRaftLog().getSnapshotIndex() > 0, "follower must have installed the leader's snapshot");
    }

    @Test
    void concurrentWritesFromManyClientsLoseNothing() throws Exception {
        cluster.awaitLeader(5000);
        int threads = 8;
        int writesPerThread = 100;
        Map<String, String> acked = new ConcurrentHashMap<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();

        List<Thread> writers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int id = t;
            writers.add(new Thread(() -> {
                // each writer enters the cluster through a different node
                try (CacheClient client = new CacheClient(rotated(cluster.clientAddresses(), id))) {
                    for (int i = 0; i < writesPerThread; i++) {
                        String key = "t" + id + "-k" + (i % 60); // later writes overwrite earlier keys
                        String value = "t" + id + "-v" + i;
                        client.put(key, value);
                        acked.put(key, value);
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            }));
        }
        writers.forEach(Thread::start);
        for (Thread w : writers) {
            w.join();
        }

        assertTrue(failures.isEmpty(), "writes failed: " + failures);
        assertEquals(threads * 60, acked.size());
        assertConverged(acked);
    }

    @Test
    void acknowledgedWritesSurviveLeaderCrash() throws Exception {
        RaftNode oldLeader = cluster.awaitLeader(5000);
        Map<String, String> acked = new ConcurrentHashMap<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicInteger ackedAfterCrash = new AtomicInteger();
        AtomicBoolean crashed = new AtomicBoolean(false);

        List<Thread> writers = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            int id = t;
            writers.add(new Thread(() -> {
                try (CacheClient client = new CacheClient(rotated(cluster.clientAddresses(), id))) {
                    for (int i = 0; !stop.get(); i++) {
                        String key = "w" + id + "-" + i;
                        client.put(key, "v" + i);
                        acked.put(key, "v" + i);
                        if (crashed.get()) {
                            ackedAfterCrash.incrementAndGet();
                        }
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            }));
        }
        writers.forEach(Thread::start);

        Thread.sleep(1000);
        int oldLeaderIdx = cluster.indexOf(oldLeader);
        cluster.stop(oldLeaderIdx);
        crashed.set(true);
        RaftNode newLeader = cluster.awaitLeader(10_000);
        LocalCluster.await(() -> ackedAfterCrash.get() > 20 || !failures.isEmpty(), 10_000,
                "writes continue under the new leader");
        stop.set(true);
        for (Thread w : writers) {
            w.join();
        }

        assertTrue(failures.isEmpty(), "writes failed: " + failures);
        assertTrue(ackedAfterCrash.get() > 20);
        assertNotEquals(oldLeader.getNodeId(), newLeader.getNodeId());
        assertConverged(acked);

        // the crashed leader comes back and converges too
        cluster.restart(oldLeaderIdx);
        assertConverged(acked);
    }

    private int followerIndex(RaftNode leader) {
        return (cluster.indexOf(leader) + 1) % cluster.size();
    }

    private static String rotated(String addresses, int by) {
        List<String> list = new ArrayList<>(List.of(addresses.split(",")));
        Collections.rotate(list, -by);
        return String.join(",", list);
    }

    /**
     * Every running node applies everything the leader committed, holds exactly the
     * expected data, and has an identical log.
     */
    private void assertConverged(Map<String, String> expected) throws InterruptedException {
        RaftNode leader = cluster.awaitLeader(10_000);
        long commit = leader.getCommitIndex();
        LocalCluster.await(() -> cluster.running().stream().allMatch(n -> n.getRaftLog().getLastApplied() >= commit),
                15_000, "all nodes apply up to " + commit);

        for (RaftNode n : cluster.running()) {
            assertEquals(expected, n.getKvStore().getAllData(), n.getNodeId() + " state differs from acknowledged writes");
            for (LogEntry e : leader.getRaftLog().getEntries(n.getRaftLog().getSnapshotIndex() + 1, Integer.MAX_VALUE)) {
                if (e.getIndex() > commit) {
                    break;
                }
                LogEntry mine = n.getRaftLog().getEntry(e.getIndex());
                if (mine != null) {
                    assertEquals(e.getTerm(), mine.getTerm(), n.getNodeId() + " log diverges at " + e.getIndex());
                }
            }
        }
    }
}
