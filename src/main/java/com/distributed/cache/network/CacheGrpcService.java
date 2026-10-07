package com.distributed.cache.network;

import com.distributed.cache.grpc.CacheServiceGrpc;
import com.distributed.cache.grpc.DeleteRequest;
import com.distributed.cache.grpc.DeleteResponse;
import com.distributed.cache.grpc.GetRequest;
import com.distributed.cache.grpc.GetResponse;
import com.distributed.cache.grpc.PutRequest;
import com.distributed.cache.grpc.PutResponse;
import com.distributed.cache.grpc.ReadMode;
import com.distributed.cache.grpc.SnapshotRequest;
import com.distributed.cache.grpc.SnapshotResponse;
import com.distributed.cache.grpc.StatusRequest;
import com.distributed.cache.grpc.StatusResponse;
import com.distributed.cache.raft.NotLeaderException;
import com.distributed.cache.raft.RaftNode;
import com.distributed.cache.raft.Snapshot;
import com.distributed.cache.store.KeyValueStore;
import com.distributed.cache.store.ReadConsistency;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Client-facing KV API. Any node accepts any request: writes and STRONG/LEASE reads
 * received by a follower are forwarded to the leader over gRPC; EVENTUAL reads are
 * served locally. The blocking methods are also used by the REST server.
 *
 * Retryable failures (no leader, leadership change, commit timeout) are reported as
 * UNAVAILABLE so clients know to retry.
 */
public class CacheGrpcService extends CacheServiceGrpc.CacheServiceImplBase {
    private static final Logger logger = LoggerFactory.getLogger(CacheGrpcService.class);
    private static final long REQUEST_TIMEOUT_MS = 5000;

    private final RaftNode node;
    private final KeyValueStore kvStore;

    public CacheGrpcService(RaftNode node) {
        this.node = node;
        this.kvStore = node.getKvStore();
    }

    // ------------------------------------------------------------------
    // Blocking API
    // ------------------------------------------------------------------

    public PutResponse put(PutRequest request) {
        if (!node.isLeader()) {
            return forward(stub -> stub.put(request));
        }
        long index = await(kvStore.put(request.getKey(), request.getValue(),
                request.getClientId(), request.getSequence()));
        return PutResponse.newBuilder().setIndex(index).setServedBy(node.getNodeId()).build();
    }

    public DeleteResponse delete(DeleteRequest request) {
        if (!node.isLeader()) {
            return forward(stub -> stub.delete(request));
        }
        long index = await(kvStore.delete(request.getKey(), request.getClientId(), request.getSequence()));
        return DeleteResponse.newBuilder().setIndex(index).setServedBy(node.getNodeId()).build();
    }

    public GetResponse get(GetRequest request) {
        ReadMode mode = request.getMode() == ReadMode.UNRECOGNIZED ? ReadMode.STRONG : request.getMode();
        if (mode != ReadMode.EVENTUAL && !node.isLeader()) {
            return forward(stub -> stub.get(request));
        }
        String value = await(kvStore.get(request.getKey(), ReadConsistency.valueOf(mode.name())));
        GetResponse.Builder response = GetResponse.newBuilder()
                .setFound(value != null)
                .setServedBy(node.getNodeId())
                .setMode(mode);
        if (value != null) {
            response.setValue(value);
        }
        return response.build();
    }

    public StatusResponse status() {
        String leaderId = node.getLeaderId();
        return StatusResponse.newBuilder()
                .setNodeId(node.getNodeId())
                .setRole(node.getState().name())
                .setTerm(node.getCurrentTerm())
                .setLeaderId(leaderId == null ? "" : leaderId)
                .setCommitIndex(node.getCommitIndex())
                .setLastApplied(node.getRaftLog().getLastApplied())
                .setLastLogIndex(node.getRaftLog().getLastIndex())
                .setSnapshotIndex(node.getRaftLog().getSnapshotIndex())
                .setKeyCount(kvStore.size())
                .setClusterSize(node.getClusterSize())
                .build();
    }

    /**
     * Snapshot and compact this node's log, then read the snapshot back from disk to
     * verify it.
     */
    public SnapshotResponse takeSnapshot(SnapshotRequest request) {
        if (request.getMinIndex() > 0) {
            await(kvStore.awaitApplied(request.getMinIndex()));
        }
        long entriesBefore = node.getRaftLog().size();
        Snapshot snapshot = node.takeSnapshot();
        if (snapshot == null) {
            throw Status.FAILED_PRECONDITION.withDescription("Nothing applied yet").asRuntimeException();
        }
        Snapshot onDisk = Snapshot.loadFromDisk(node.getNodeId());
        if (onDisk == null || onDisk.getLastIncludedIndex() != snapshot.getLastIncludedIndex()) {
            throw Status.INTERNAL.withDescription("Snapshot could not be read back from disk").asRuntimeException();
        }

        SnapshotResponse.Builder response = SnapshotResponse.newBuilder()
                .setNodeId(node.getNodeId())
                .setLastIncludedIndex(onDisk.getLastIncludedIndex())
                .setLastIncludedTerm(onDisk.getLastIncludedTerm())
                .setKeyCount(onDisk.getData().size())
                .setLogEntriesBefore(entriesBefore)
                .setLogEntriesAfter(node.getRaftLog().size())
                .setFirstLogIndex(node.getRaftLog().getSnapshotIndex() + 1)
                .setCheckKeyPresent(!request.getCheckKey().isEmpty()
                        && onDisk.getData().containsKey(request.getCheckKey()));
        if (request.getIncludeData()) {
            response.setSnapshot(onDisk.toProto());
        }
        return response.build();
    }

    private <T> T forward(Function<CacheServiceGrpc.CacheServiceBlockingStub, T> call) {
        CacheServiceGrpc.CacheServiceBlockingStub leader = node.leaderStub();
        if (leader == null) {
            throw Status.UNAVAILABLE.withDescription("No leader elected yet").asRuntimeException();
        }
        logger.debug("Forwarding request to leader {}", node.getLeaderId());
        // The incoming call's deadline also applies, so forwarding chains always terminate.
        return call.apply(leader.withDeadlineAfter(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS));
    }

    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw Status.UNAVAILABLE.withDescription("Timed out waiting for commit").asRuntimeException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw Status.CANCELLED.asRuntimeException();
        } catch (ExecutionException e) {
            throw toStatus(e.getCause());
        }
    }

    private static StatusRuntimeException toStatus(Throwable t) {
        if (t instanceof StatusRuntimeException sre) {
            return sre;
        }
        if (t instanceof NotLeaderException || t instanceof TimeoutException) {
            return Status.UNAVAILABLE.withDescription(t.getMessage()).asRuntimeException();
        }
        return Status.INTERNAL.withDescription(String.valueOf(t)).withCause(t).asRuntimeException();
    }

    // ------------------------------------------------------------------
    // gRPC bindings
    // ------------------------------------------------------------------

    @Override
    public void get(GetRequest request, StreamObserver<GetResponse> observer) {
        respond(observer, () -> get(request));
    }

    @Override
    public void put(PutRequest request, StreamObserver<PutResponse> observer) {
        respond(observer, () -> put(request));
    }

    @Override
    public void delete(DeleteRequest request, StreamObserver<DeleteResponse> observer) {
        respond(observer, () -> delete(request));
    }

    @Override
    public void status(StatusRequest request, StreamObserver<StatusResponse> observer) {
        respond(observer, this::status);
    }

    @Override
    public void takeSnapshot(SnapshotRequest request, StreamObserver<SnapshotResponse> observer) {
        respond(observer, () -> takeSnapshot(request));
    }

    private static <T> void respond(StreamObserver<T> observer, Callable<T> call) {
        try {
            observer.onNext(call.call());
            observer.onCompleted();
        } catch (Exception e) {
            StatusRuntimeException status = toStatus(e);
            if (status.getStatus().getCode() == Status.Code.INTERNAL) {
                logger.error("Request failed", e);
            }
            observer.onError(status);
        }
    }
}
