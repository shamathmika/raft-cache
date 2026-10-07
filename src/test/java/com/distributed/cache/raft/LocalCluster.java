package com.distributed.cache.raft;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * In-process N-node Raft cluster talking gRPC on ephemeral localhost ports.
 * Each node gets a fresh data directory; stop()/restart() keep it, like a crash.
 */
public class LocalCluster implements AutoCloseable {
    private final List<String> ids = new ArrayList<>();
    private final Map<String, String> addresses = new LinkedHashMap<>();
    private final RaftNode[] nodes;

    public LocalCluster(String prefix, int size) throws IOException {
        nodes = new RaftNode[size];
        for (int i = 0; i < size; i++) {
            String id = prefix + "-" + i;
            ids.add(id);
            addresses.put(id, "localhost:" + freePort());
            deleteData(id);
        }
        for (int i = 0; i < size; i++) {
            nodes[i] = newNode(i);
        }
        for (RaftNode node : nodes) {
            node.start();
        }
    }

    private RaftNode newNode(int i) {
        String id = ids.get(i);
        int port = Integer.parseInt(addresses.get(id).split(":")[1]);
        RaftNode node = new RaftNode(id, port);
        Map<String, String> peers = new LinkedHashMap<>(addresses);
        peers.remove(id);
        node.configurePeers(peers);
        return node;
    }

    public RaftNode node(int i) {
        return nodes[i];
    }

    public int size() {
        return nodes.length;
    }

    public int indexOf(RaftNode node) {
        return ids.indexOf(node.getNodeId());
    }

    public List<RaftNode> running() {
        List<RaftNode> list = new ArrayList<>();
        for (RaftNode n : nodes) {
            if (n != null) {
                list.add(n);
            }
        }
        return list;
    }

    /** gRPC addresses of the running nodes, for CacheClient. */
    public String clientAddresses() {
        return running().stream().map(n -> addresses.get(n.getNodeId())).collect(Collectors.joining(","));
    }

    public String address(int i) {
        return addresses.get(ids.get(i));
    }

    /** Simulated crash: the process goes away, its disk stays. */
    public void stop(int i) {
        nodes[i].shutdown();
        nodes[i] = null;
    }

    public RaftNode restart(int i) throws IOException {
        nodes[i] = newNode(i);
        nodes[i].start();
        return nodes[i];
    }

    /**
     * Wait until exactly one running node is leader and every running node agrees on it.
     */
    public RaftNode awaitLeader(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            List<RaftNode> leaders = running().stream().filter(RaftNode::isLeader).toList();
            if (leaders.size() == 1) {
                RaftNode leader = leaders.get(0);
                boolean agreed = running().stream().allMatch(n ->
                        leader.getNodeId().equals(n.getLeaderId()) && n.getCurrentTerm() == leader.getCurrentTerm());
                if (agreed) {
                    return leader;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("No agreed leader within " + timeoutMs + "ms: " + running().stream()
                .map(n -> n.getNodeId() + "=" + n.getState() + "/t" + n.getCurrentTerm() + "/leader:" + n.getLeaderId())
                .collect(Collectors.joining(", ")));
    }

    public static void await(BooleanSupplier condition, long timeoutMs, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out: " + message);
            }
            Thread.sleep(20);
        }
    }

    @Override
    public void close() {
        for (RaftNode n : running()) {
            n.shutdown();
        }
        ids.forEach(LocalCluster::deleteData);
    }

    public static void deleteData(String nodeId) {
        deleteRecursively(new File("data/node-" + nodeId));
    }

    private static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        f.delete();
    }

    public static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }
}
