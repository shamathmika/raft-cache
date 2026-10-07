package com.distributed.cache.jobs;

import com.distributed.cache.grpc.SnapshotRequest;
import com.distributed.cache.grpc.SnapshotResponse;
import com.distributed.cache.grpc.StatusResponse;
import com.distributed.cache.raft.client.CacheClient;
import com.distributed.cache.raft.config.NodeConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Batch job: take a fresh snapshot on the leader and export it as JSON to a volume.
 *
 * Env: CLUSTER_MEMBERS, BACKUP_DIR (default /backup).
 */
public class BackupJob {

    public static void main(String[] args) throws Exception {
        Map<String, String> members = NodeConfiguration.parseMembers(System.getenv("CLUSTER_MEMBERS"));
        File dir = new File(System.getenv().getOrDefault("BACKUP_DIR", "/backup"));

        try (CacheClient client = new CacheClient(String.join(",", members.values()))) {
            String leaderAddress = findLeader(client, members);
            SnapshotResponse r = client.takeSnapshot(leaderAddress,
                    SnapshotRequest.newBuilder().setIncludeData(true).build());

            Map<String, Object> backup = new LinkedHashMap<>();
            backup.put("nodeId", r.getNodeId());
            backup.put("lastIncludedIndex", r.getLastIncludedIndex());
            backup.put("lastIncludedTerm", r.getLastIncludedTerm());
            backup.put("createdAt", System.currentTimeMillis());
            backup.put("data", r.getSnapshot().getDataMap());
            backup.put("clientSequences", r.getSnapshot().getClientSequencesMap());

            dir.mkdirs();
            File out = new File(dir, String.format("snapshot-%d-%d.json", r.getLastIncludedIndex(), System.currentTimeMillis()));
            ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
            mapper.writeValue(out, backup);

            // read it back so a truncated/unwritable volume fails the job
            Map<?, ?> readBack = mapper.readValue(out, Map.class);
            int keys = ((Map<?, ?>) readBack.get("data")).size();
            if (keys != r.getKeyCount()) {
                throw new IllegalStateException("Backup has " + keys + " keys, snapshot had " + r.getKeyCount());
            }
            System.out.printf("Backed up snapshot@%d (term %d) from %s: %d keys -> %s (%d bytes)%n",
                    r.getLastIncludedIndex(), r.getLastIncludedTerm(), r.getNodeId(), keys, out, out.length());
        }
    }

    static String findLeader(CacheClient client, Map<String, String> members) {
        for (String address : members.values()) {
            try {
                StatusResponse s = client.status(address);
                if (members.containsKey(s.getLeaderId())) {
                    return members.get(s.getLeaderId());
                }
            } catch (Exception e) {
                // node down; ask the next one
            }
        }
        throw new IllegalStateException("No leader found among " + members.keySet());
    }
}
