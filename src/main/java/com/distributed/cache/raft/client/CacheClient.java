package com.distributed.cache.raft.client;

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
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * gRPC client for the Raft cache. Any node accepts any request (followers forward to
 * the leader), so the client just rotates through the given addresses on retryable
 * errors until the operation succeeds or the retry budget is spent.
 *
 * Writes carry this client's id and a sequence number, so a retried write is applied
 * at most once. Writes are serialized per client to keep that guarantee; use one
 * client per thread for parallel writes.
 *
 * CLI: java -cp raft-cache.jar com.distributed.cache.raft.client.CacheClient \
 *          host:9090[,host:9091...] put KEY VALUE | get KEY [STRONG|LEASE|EVENTUAL] | delete KEY | status
 */
public class CacheClient implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(CacheClient.class);
    private static final long RPC_TIMEOUT_MS = 5000;
    private static final long RETRY_BUDGET_MS = 20_000;

    private final List<String> addresses;
    private final Map<String, ManagedChannel> channels = new ConcurrentHashMap<>();
    private final String clientId = UUID.randomUUID().toString();
    private long sequenceNumber = 0;
    private volatile int current = 0;

    public CacheClient(List<String> addresses) {
        if (addresses.isEmpty()) {
            throw new IllegalArgumentException("At least one address is required");
        }
        this.addresses = List.copyOf(addresses);
    }

    /** Comma-separated host:port list. */
    public CacheClient(String addresses) {
        this(Arrays.stream(addresses.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList());
    }

    public synchronized PutResponse put(String key, String value) {
        PutRequest request = PutRequest.newBuilder()
                .setKey(key).setValue(value).setClientId(clientId).setSequence(++sequenceNumber).build();
        return withRetry(stub -> stub.put(request));
    }

    public synchronized DeleteResponse delete(String key) {
        DeleteRequest request = DeleteRequest.newBuilder()
                .setKey(key).setClientId(clientId).setSequence(++sequenceNumber).build();
        return withRetry(stub -> stub.delete(request));
    }

    public GetResponse get(String key, ReadMode mode) {
        GetRequest request = GetRequest.newBuilder().setKey(key).setMode(mode).build();
        return withRetry(stub -> stub.get(request));
    }

    /** Status of one specific node (no retry or rotation). */
    public StatusResponse status(String address) {
        return stub(address).status(StatusRequest.getDefaultInstance());
    }

    /** Snapshot one specific node. */
    public SnapshotResponse takeSnapshot(String address, SnapshotRequest request) {
        return stub(address).withDeadlineAfter(30, TimeUnit.SECONDS).takeSnapshot(request);
    }

    private CacheServiceGrpc.CacheServiceBlockingStub stub(String address) {
        ManagedChannel channel = channels.computeIfAbsent(address,
                a -> Grpc.newChannelBuilder(a, InsecureChannelCredentials.create())
                        .maxInboundMessageSize(64 * 1024 * 1024)
                        .build());
        return CacheServiceGrpc.newBlockingStub(channel).withDeadlineAfter(RPC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private <T> T withRetry(Function<CacheServiceGrpc.CacheServiceBlockingStub, T> call) {
        long deadline = System.currentTimeMillis() + RETRY_BUDGET_MS;
        long backoff = 50;
        while (true) {
            String address = addresses.get(Math.floorMod(current, addresses.size()));
            try {
                return call.apply(stub(address));
            } catch (StatusRuntimeException e) {
                Status.Code code = e.getStatus().getCode();
                // CANCELLED is what a node that dies mid-request looks like (stream reset).
                // Retrying is safe: writes are deduplicated by clientId/sequence.
                boolean retryable = code == Status.Code.UNAVAILABLE || code == Status.Code.DEADLINE_EXCEEDED
                        || code == Status.Code.CANCELLED;
                if (!retryable || System.currentTimeMillis() + backoff > deadline) {
                    throw e;
                }
                logger.debug("{} failed ({}), retrying on the next node", address, e.getStatus());
                current++;
                sleep(backoff);
                backoff = Math.min(backoff * 2, 1000);
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw Status.CANCELLED.asRuntimeException();
        }
    }

    @Override
    public void close() {
        channels.values().forEach(ManagedChannel::shutdownNow);
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("Usage: CacheClient host:port[,host:port...] put KEY VALUE | get KEY [MODE] | delete KEY | status");
            System.exit(1);
        }
        try (CacheClient client = new CacheClient(args[0])) {
            switch (args[1]) {
                case "put" -> System.out.println(client.put(args[2], args[3]));
                case "get" -> System.out.println(client.get(args[2],
                        args.length > 3 ? ReadMode.valueOf(args[3].toUpperCase()) : ReadMode.STRONG));
                case "delete" -> System.out.println(client.delete(args[2]));
                case "status" -> client.addresses.forEach(a -> {
                    try {
                        System.out.println(client.status(a));
                    } catch (StatusRuntimeException e) {
                        System.out.println(a + ": " + e.getStatus());
                    }
                });
                default -> {
                    System.err.println("Unknown command " + args[1]);
                    System.exit(1);
                }
            }
        }
    }
}
