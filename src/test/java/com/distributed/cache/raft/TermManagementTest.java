package com.distributed.cache.raft;

import com.distributed.cache.grpc.AppendEntriesRequest;
import com.distributed.cache.grpc.RequestVoteRequest;
import com.distributed.cache.persistence.PersistentState;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration-style tests for Raft term management and safety rules
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class TermManagementTest {

    private RaftNode node;

    @BeforeEach
    void setUp() {
        // fresh term, vote and log for every test
        LocalCluster.deleteData("testTerm");

        node = new RaftNode("testTerm", 9001);
        node.testInitializeForUnitTests();
    }

    @AfterEach
    void tearDown() {
        node.shutdown();
    }

    @Test
    @Order(1)
    void testUpdateTermHigherReplacesOldTermAndBecomesFollower() {
        node.setCurrentTerm(2);
        node.becomeLeader();
        node.stepDown(5);
        assertEquals(5, node.getCurrentTerm());
        assertEquals(RaftState.FOLLOWER, node.getState());
        assertNull(node.getVotedFor());
    }

    @Test
    @Order(2)
    void testUpdateTermLowerIsIgnored() {
        node.setCurrentTerm(10);
        node.stepDown(5);
        assertEquals(10, node.getCurrentTerm());
    }

    @Test
    @Order(3)
    void testVoteGrantingPersistsVotedFor() {
        node.setCurrentTerm(1);
        node.becomeFollower();
        RequestVoteRequest msg = RequestVoteRequest.newBuilder().setTerm(1).setCandidateId("node2").build();

        // Should grant and persist vote
        assertTrue(node.handleRequestVote(msg).getVoteGranted());

        PersistentState ps = new PersistentState("testTerm");
        assertEquals("node2", ps.getStoredVotedFor());
    }

    @Test
    @Order(4)
    void testLeaderStepsDownOnHigherTerm() {
        node.setCurrentTerm(2);
        node.becomeLeader();
        node.stepDown(5);
        assertEquals(RaftState.FOLLOWER, node.getState());
    }

    @Test
    @Order(5)
    void testPersistentStateReloadsAfterRestart() {
        PersistentState ps = new PersistentState("testTerm");
        ps.saveState(7, "node3");

        RaftNode restarted = new RaftNode("testTerm", 9001);
        assertEquals(7, restarted.getCurrentTerm());
        assertEquals("node3", restarted.getVotedFor());
    }

    @Test
    @Order(6)
    void testFollowerRejectsOldLeaderHeartbeat() {
        node.setCurrentTerm(5);
        AppendEntriesRequest oldHeartbeat = AppendEntriesRequest.newBuilder().setTerm(3).setLeaderId("oldLeader").build();
        assertFalse(node.handleAppendEntries(oldHeartbeat).getSuccess());
        assertEquals(5, node.getCurrentTerm());
    }
}
