package com.distributed.cache.network;

import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.channel.ChannelOption;

/**
 * Channels to Raft nodes. In Kubernetes a restarted pod keeps its DNS name but gets a
 * new IP; connecting to the old IP hangs (packets are dropped) until the connect
 * timeout, and only then does gRPC re-resolve DNS. The default 20s timeout stalled
 * replication and client requests for seconds after every pod restart, so fail fast.
 */
public final class GrpcChannels {
    private static final int CONNECT_TIMEOUT_MS = 1000;
    private static final int MAX_MESSAGE_BYTES = 64 * 1024 * 1024;

    private GrpcChannels() {
    }

    public static ManagedChannel forTarget(String hostPort) {
        return NettyChannelBuilder.forTarget(hostPort)
                .usePlaintext()
                .withOption(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS)
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .build();
    }
}
