package com.distributed.cache.jobs;

import com.distributed.cache.grpc.SnapshotRequest;
import com.distributed.cache.grpc.SnapshotResponse;
import com.distributed.cache.raft.client.CacheClient;
import com.distributed.cache.raft.config.NodeConfiguration;

import java.util.Map;

/**
 * Batch job: snapshot + compact the Raft log on every node, then verify each snapshot.
 *
 * 1. Write a marker key and note the log index it committed at.
 * 2. Ask every node to snapshot once it has applied that index.
 * 3. Each node reads its snapshot back from disk; we check it covers the marker,
 *    contains it, and that the log was compacted to start right after it.
 *
 * Env: CLUSTER_MEMBERS (same value the nodes use).
 */
public class SnapshotJob {

    public static void main(String[] args) {
        Map<String, String> members = NodeConfiguration.parseMembers(System.getenv("CLUSTER_MEMBERS"));
        int failures = 0;

        try (CacheClient client = new CacheClient(String.join(",", members.values()))) {
            String marker = "snapshot-marker-" + System.currentTimeMillis();
            long markerIndex = client.put(marker, "ok").getIndex();
            System.out.printf("Wrote %s at log index %d%n", marker, markerIndex);

            for (Map.Entry<String, String> member : members.entrySet()) {
                try {
                    SnapshotResponse r = client.takeSnapshot(member.getValue(), SnapshotRequest.newBuilder()
                            .setMinIndex(markerIndex)
                            .setCheckKey(marker)
                            .build());
                    boolean ok = r.getLastIncludedIndex() >= markerIndex
                            && r.getCheckKeyPresent()
                            && r.getFirstLogIndex() == r.getLastIncludedIndex() + 1;
                    System.out.printf("%-14s snapshot@%d (term %d) keys=%d log %d -> %d entries, marker=%s  %s%n",
                            r.getNodeId(), r.getLastIncludedIndex(), r.getLastIncludedTerm(), r.getKeyCount(),
                            r.getLogEntriesBefore(), r.getLogEntriesAfter(), r.getCheckKeyPresent(),
                            ok ? "OK" : "FAILED");
                    if (!ok) {
                        failures++;
                    }
                } catch (Exception e) {
                    System.out.printf("%-14s FAILED: %s%n", member.getKey(), e.getMessage());
                    failures++;
                }
            }
        }

        System.out.println(failures == 0 ? "All snapshots verified" : failures + " node(s) failed verification");
        System.exit(failures == 0 ? 0 : 1);
    }
}
