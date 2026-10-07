package com.distributed.cache.raft.config;

import org.yaml.snakeyaml.Yaml;

import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Node configuration, from a YAML file (--config) or from the environment:
 *
 * NODE_ID          this node's id (defaults to HOSTNAME, i.e. the StatefulSet pod name)
 * GRPC_PORT        port for Raft RPCs and the client gRPC API (default 9090)
 * HTTP_PORT        port for the REST/dashboard API, 0 disables it (default 8080)
 * CLUSTER_MEMBERS  every member including this one: "id=host:port,id=host:port,..."
 *
 * The cluster size is simply the number of members.
 */
public class NodeConfiguration {

    private String nodeId;
    private int raftPort;
    private int httpPort;
    private String dataDir;
    private Map<String, String> peerMap;

    // Getters
    public String getNodeId() {
        return nodeId;
    }

    /** gRPC port (Raft RPCs + client API). */
    public int getRaftPort() {
        return raftPort;
    }

    public int getHttpPort() {
        return httpPort;
    }

    public String getDataDir() {
        return dataDir;
    }

    /** Other members: id -> host:port of their gRPC server. */
    public Map<String, String> getPeerMap() {
        return peerMap;
    }

    @SuppressWarnings("unchecked")
    public static NodeConfiguration load(String path) {
        try (InputStream input = new FileInputStream(Paths.get(path).toFile())) {
            Yaml yaml = new Yaml();
            Map<String, Object> obj = yaml.load(input);

            Map<String, Object> node = (Map<String, Object>) obj.get("node");
            Map<String, Object> cluster = (Map<String, Object>) obj.get("cluster");

            NodeConfiguration conf = new NodeConfiguration();
            conf.nodeId = (String) node.get("id");
            conf.raftPort = (Integer) node.get("raftPort");
            conf.httpPort = (Integer) node.get("httpPort");
            conf.dataDir = (String) node.get("dataDir");

            Map<String, String> members = new LinkedHashMap<>();
            for (Map<String, Object> n : (Iterable<Map<String, Object>>) cluster.get("nodes")) {
                members.put((String) n.get("id"), (String) n.get("raftAddress"));
            }
            conf.peerMap = peersOf(conf.nodeId, members);
            return conf;
        } catch (Exception e) {
            throw new RuntimeException("Failed to load --config", e);
        }
    }

    public static NodeConfiguration fromEnv(Map<String, String> env) {
        NodeConfiguration conf = new NodeConfiguration();
        conf.nodeId = env.getOrDefault("NODE_ID", env.get("HOSTNAME"));
        if (conf.nodeId == null || conf.nodeId.isBlank()) {
            throw new IllegalArgumentException("NODE_ID (or HOSTNAME) must be set");
        }
        conf.raftPort = Integer.parseInt(env.getOrDefault("GRPC_PORT", "9090"));
        conf.httpPort = Integer.parseInt(env.getOrDefault("HTTP_PORT", "8080"));
        conf.dataDir = "data/node-" + conf.nodeId;
        conf.peerMap = peersOf(conf.nodeId, parseMembers(env.get("CLUSTER_MEMBERS")));
        return conf;
    }

    /**
     * Parse "id=host:port,id=host:port" into an ordered id -> address map.
     */
    public static Map<String, String> parseMembers(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalArgumentException("CLUSTER_MEMBERS must be set, e.g. node1=host1:9090,node2=host2:9090");
        }
        Map<String, String> members = new LinkedHashMap<>();
        for (String member : spec.split(",")) {
            String[] parts = member.trim().split("=", 2);
            if (parts.length != 2 || parts[0].isBlank() || !parts[1].contains(":")) {
                throw new IllegalArgumentException("Bad CLUSTER_MEMBERS entry '" + member + "', expected id=host:port");
            }
            members.put(parts[0].trim(), parts[1].trim());
        }
        return members;
    }

    private static Map<String, String> peersOf(String nodeId, Map<String, String> members) {
        if (!members.containsKey(nodeId)) {
            throw new IllegalArgumentException("Node " + nodeId + " is not in the cluster member list " + members.keySet());
        }
        Map<String, String> peers = new LinkedHashMap<>(members);
        peers.remove(nodeId);
        return peers;
    }
}
