package com.distributed.cache.network;

import com.distributed.cache.grpc.AppendEntriesRequest;
import com.distributed.cache.grpc.AppendEntriesResponse;
import com.distributed.cache.grpc.InstallSnapshotRequest;
import com.distributed.cache.grpc.InstallSnapshotResponse;
import com.distributed.cache.grpc.RaftServiceGrpc;
import com.distributed.cache.grpc.RequestVoteRequest;
import com.distributed.cache.grpc.RequestVoteResponse;
import com.distributed.cache.raft.RaftNode;
import io.grpc.stub.StreamObserver;

/**
 * Server side of the inter-node Raft RPCs; all logic lives in RaftNode.
 */
public class RaftGrpcService extends RaftServiceGrpc.RaftServiceImplBase {
    private final RaftNode node;

    public RaftGrpcService(RaftNode node) {
        this.node = node;
    }

    @Override
    public void requestVote(RequestVoteRequest request, StreamObserver<RequestVoteResponse> observer) {
        observer.onNext(node.handleRequestVote(request));
        observer.onCompleted();
    }

    @Override
    public void appendEntries(AppendEntriesRequest request, StreamObserver<AppendEntriesResponse> observer) {
        observer.onNext(node.handleAppendEntries(request));
        observer.onCompleted();
    }

    @Override
    public void installSnapshot(InstallSnapshotRequest request, StreamObserver<InstallSnapshotResponse> observer) {
        observer.onNext(node.handleInstallSnapshot(request));
        observer.onCompleted();
    }
}
