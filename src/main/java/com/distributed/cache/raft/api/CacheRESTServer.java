package com.distributed.cache.raft.api;

import com.distributed.cache.grpc.DeleteRequest;
import com.distributed.cache.grpc.DeleteResponse;
import com.distributed.cache.grpc.GetRequest;
import com.distributed.cache.grpc.GetResponse;
import com.distributed.cache.grpc.PutRequest;
import com.distributed.cache.grpc.PutResponse;
import com.distributed.cache.grpc.ReadMode;
import com.distributed.cache.network.CacheGrpcService;
import com.distributed.cache.raft.RaftNode;
import com.distributed.cache.raft.RaftState;
import com.distributed.cache.store.KeyValueStore;
import com.distributed.cache.store.ReadConsistency;
import io.grpc.StatusRuntimeException;
import com.google.gson.Gson;
import io.javalin.Javalin;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * CacheRESTServer exposes an HTTP API for client interaction with the
 * distributed Raft-based key-value store.
 *
 * Routes:
 * POST /cache/{key}
 * GET /cache/{key}
 * DELETE /cache/{key}
 * GET /cache/all
 * GET /cache/access-stats
 * GET /cache/eviction-candidates
 * GET /status
 * GET /health
 * GET /stats
 */
public class CacheRESTServer {

    private static final Logger logger = LoggerFactory.getLogger(CacheRESTServer.class);
    private final RaftNode raftNode;
    private final KeyValueStore kvStore;
    private final CacheGrpcService cacheService;
    private final int httpPort;
    private final Gson gson = new Gson();
    private Javalin app;

    /**
     * The REST API is a thin JSON wrapper over the gRPC CacheService (same leader
     * forwarding and error semantics); it is kept for the web UI and curl.
     */
    public CacheRESTServer(RaftNode raftNode, int httpPort) {
        this.raftNode = raftNode;
        this.kvStore = raftNode.getKvStore();
        this.cacheService = raftNode.getCacheService();
        this.httpPort = httpPort;
    }

    /** Start HTTP server and register routes. */
    public void start() {
        app = Javalin.create(conf -> {
            conf.http.defaultContentType = "application/json";
            conf.plugins.enableCors(cors -> cors.add(it -> it.anyHost()));
        });

        // POST /cache/{key} → create/update key (followers forward to the leader over gRPC)
        app.post("/cache/{key}", ctx -> {
            ClientRequest req = gson.fromJson(ctx.body(), ClientRequest.class);
            if (req == null || req.getValue() == null) {
                ctx.status(HttpStatus.BAD_REQUEST).json(new ClientResponse(false, null, "Missing value", null));
                return;
            }
            try {
                PutResponse resp = cacheService.put(PutRequest.newBuilder()
                        .setKey(ctx.pathParam("key"))
                        .setValue(req.getValue())
                        .setClientId(req.getClientId() == null ? "" : req.getClientId())
                        .setSequence(req.getSequenceNumber())
                        .build());
                ctx.json(new ClientResponse(true, req.getValue(), null, resp.getServedBy()));
            } catch (StatusRuntimeException e) {
                fail(ctx, e);
            }
        });

        // GET /cache/all - Get all cache contents
        // Registered before /cache/{key} so the literal path wins
        app.get("/cache/all", ctx -> {
            try {
                ctx.json(Map.of(
                        "nodeId", raftNode.getNodeId(),
                        "role", raftNode.getState().name(),
                        "data", kvStore.getAllData()));
            } catch (Exception e) {
                logger.error("Failed to get all cache data", e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .json(Map.of("error", e.getMessage()));
            }
        });

        // GET /cache/access-stats - Access statistics that feed the model
        // Registered before /cache/{key} so the literal path wins
        app.get("/cache/access-stats", ctx -> {
            try {
                ctx.json(Map.of(
                        "nodeId", raftNode.getNodeId(),
                        "trackedKeys", kvStore.getAccessTracker().getTrackedKeyCount(),
                        "stats", kvStore.getAccessTracker().getAllStatsAsMaps()));
            } catch (Exception e) {
                logger.error("Failed to get access stats", e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .json(Map.of("error", e.getMessage()));
            }
        });

        // GET /cache/eviction-candidates - Rank resident keys with the ML model
        // Registered before /cache/{key} so the literal path wins
        app.get("/cache/eviction-candidates", ctx -> {
            try {
                List<Map<String, Object>> candidates = kvStore.previewEvictionCandidates().stream()
                        .map(prediction -> Map.<String, Object>of(
                                "key", prediction.getKey(),
                                "probability", prediction.getProbability(),
                                "willBeAccessed", prediction.willBeAccessed()))
                        .toList();

                ctx.json(Map.of(
                        "nodeId", raftNode.getNodeId(),
                        "policy", kvStore.getEvictionPolicyName(),
                        "candidates", candidates));
            } catch (Exception e) {
                logger.error("Failed to get eviction candidates", e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .json(Map.of("error", e.getMessage()));
            }
        });

        // GET /cache/{key}?consistency=[strong|lease|eventual] - Read with configurable
        // consistency
        app.get("/cache/{key}", ctx -> {
            String key = ctx.pathParam("key");
            String consistencyParam = ctx.queryParam("consistency");

            ReadConsistency consistency = ReadConsistency.STRONG;
            if (consistencyParam != null) {
                try {
                    consistency = ReadConsistency.valueOf(consistencyParam.toUpperCase());
                } catch (IllegalArgumentException e) {
                    ctx.status(HttpStatus.BAD_REQUEST)
                            .json(new ClientResponse(false, null,
                                    "Invalid consistency level. Use: strong, lease, or eventual",
                                    raftNode.getNodeId()));
                    return;
                }
            }

            try {
                long startTime = System.nanoTime();
                GetResponse resp = cacheService.get(GetRequest.newBuilder()
                        .setKey(key)
                        .setMode(ReadMode.valueOf(consistency.name()))
                        .build());
                long latencyMs = (System.nanoTime() - startTime) / 1_000_000;

                ctx.header("X-Raft-Role", raftNode.getState().name());
                ctx.header("X-Consistency-Level", consistency.name());
                ctx.header("X-Read-Latency-Ms", String.valueOf(latencyMs));
                ctx.header("X-Served-By", resp.getServedBy());
                if (raftNode.hasValidReadLease()) {
                    ctx.header("X-Lease-Remaining-Ms", String.valueOf(raftNode.getLeaseRemainingMs()));
                }

                if (!resp.getFound()) {
                    ctx.status(HttpStatus.NOT_FOUND)
                            .json(new ClientResponse(false, null, "Key not found", resp.getServedBy()));
                } else {
                    ctx.json(new ClientResponse(true, resp.getValue(), null, resp.getServedBy()));
                }
            } catch (StatusRuntimeException e) {
                fail(ctx, e);
            }
        });

        // DELETE /cache/{key}
        app.delete("/cache/{key}", ctx -> {
            ClientRequest req = ctx.body().isBlank() ? null : gson.fromJson(ctx.body(), ClientRequest.class);
            try {
                DeleteResponse resp = cacheService.delete(DeleteRequest.newBuilder()
                        .setKey(ctx.pathParam("key"))
                        .setClientId(req == null || req.getClientId() == null ? "" : req.getClientId())
                        .setSequence(req == null ? 0 : req.getSequenceNumber())
                        .build());
                ctx.json(new ClientResponse(true, null, null, resp.getServedBy()));
            } catch (StatusRuntimeException e) {
                fail(ctx, e);
            }
        });

        // GET /status
        app.get("/status", ctx -> {
            String leaderId = raftNode.getLeaderId();
            ctx.json(Map.of(
                    "nodeId", raftNode.getNodeId(),
                    "role", raftNode.getState().name(),
                    "currentTerm", raftNode.getCurrentTerm(),
                    "commitIndex", raftNode.getCommitIndex(),
                    "leaderId", leaderId != null ? leaderId : "",
                    "logSize", raftNode.getRaftLog().getLastIndex(),
                    "snapshotIndex", raftNode.getRaftLog().getSnapshotIndex(),
                    "clusterSize", raftNode.getClusterSize()));
        });

        // GET /health
        app.get("/health", ctx -> {
            boolean healthy = (raftNode.getState() == RaftState.LEADER)
                    || (System.currentTimeMillis() - raftNode.getLastHeartbeatReceived() < 2000);
            if (healthy)
                ctx.status(HttpStatus.OK).result("OK");
            else
                ctx.status(HttpStatus.SERVICE_UNAVAILABLE).result("Unhealthy");
        });

        // GET /stats - Cache statistics and eviction info
        app.get("/stats", ctx -> {
            Map<String, Object> stats = kvStore.getStats();
            stats.put("nodeId", raftNode.getNodeId());
            stats.put("role", raftNode.getState().name());
            stats.put("currentTerm", raftNode.getCurrentTerm());
            ctx.json(stats);
        });

        // GET /raft/log - Get all log entries
        app.get("/raft/log", ctx -> {
            try {
                ctx.json(raftNode.getRaftLog().getAllEntries());
            } catch (Exception e) {
                logger.error("Failed to get raft log", e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .json(Map.of("error", e.getMessage()));
            }
        });

        // GET /raft/replication-state - Get log replication state (leader only)
        app.get("/raft/replication-state", ctx -> {
            try {
                boolean isLeader = raftNode.getState() == RaftState.LEADER;
                var replicator = raftNode.getLeaderReplicator();

                if (isLeader && replicator != null) {
                    ctx.json(Map.of(
                            "isLeader", true,
                            "nodeId", raftNode.getNodeId(),
                            "currentTerm", raftNode.getCurrentTerm(),
                            "lastLogIndex", raftNode.getRaftLog().getLastIndex(),
                            "commitIndex", raftNode.getCommitIndex(),
                            "nextIndex", replicator.getAllNextIndex(),
                            "matchIndex", replicator.getAllMatchIndex(),
                            "followers", replicator.getPeerIds()));
                } else {
                    ctx.json(Map.of(
                            "isLeader", false,
                            "nodeId", raftNode.getNodeId(),
                            "role", raftNode.getState().name(),
                            "currentTerm", raftNode.getCurrentTerm(),
                            "lastLogIndex", raftNode.getRaftLog().getLastIndex(),
                            "commitIndex", raftNode.getCommitIndex()));
                }
            } catch (Exception e) {
                logger.error("Failed to get replication state", e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .json(Map.of("error", e.getMessage()));
            }
        });

        // POST /admin/shutdown - Gracefully shutdown this node
        app.post("/admin/shutdown", ctx -> {
            logger.warn("Received shutdown request - node will terminate in 500ms");
            ctx.json(Map.of("status", "shutting_down", "nodeId", raftNode.getNodeId()));

            new Thread(() -> {
                try {
                    Thread.sleep(500);
                    logger.info("Executing shutdown...");
                    raftNode.shutdown();
                    System.exit(0);
                } catch (Exception e) {
                    logger.error("Error during shutdown", e);
                    System.exit(1);
                }
            }).start();
        });

        app.start(httpPort);
        logger.info("CacheRESTServer started on port {}", httpPort);
    }

    private void fail(io.javalin.http.Context ctx, StatusRuntimeException e) {
        HttpStatus status = switch (e.getStatus().getCode()) {
            case UNAVAILABLE, DEADLINE_EXCEEDED -> HttpStatus.SERVICE_UNAVAILABLE;
            case INVALID_ARGUMENT, FAILED_PRECONDITION -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        ctx.status(status).json(new ClientResponse(false, null, e.getStatus().getDescription(), raftNode.getLeaderId()));
    }

    public void stop() {
        if (app != null) {
            app.stop();
            logger.info("CacheRESTServer stopped");
        }
    }
}
