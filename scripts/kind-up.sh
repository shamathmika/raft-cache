#!/bin/bash
# Build the image, create a kind cluster, deploy the 5-node Raft StatefulSet and Kueue.
# Every step is also listed in the README ("Kubernetes (kind)").
set -euo pipefail
cd "$(dirname "$0")/.."

KUEUE_VERSION=v0.20.0

docker build -t raft-cache:dev .
kind get clusters | grep -qx raft-cache || kind create cluster --config k8s/kind-config.yaml
kind load docker-image raft-cache:dev --name raft-cache

kubectl apply -f k8s/namespace.yaml -f k8s/configmap.yaml -f k8s/services.yaml -f k8s/statefulset.yaml
kubectl -n raft-cache rollout status statefulset/raft-cache --timeout=300s

kubectl apply --server-side -f "https://github.com/kubernetes-sigs/kueue/releases/download/${KUEUE_VERSION}/manifests.yaml"
kubectl -n kueue-system rollout status deployment/kueue-controller-manager --timeout=300s
# the webhook needs a moment after the deployment is ready
until kubectl apply -f k8s/kueue/queues.yaml 2>/dev/null; do sleep 3; done

kubectl -n raft-cache get pods,pvc
kubectl get clusterqueue
kubectl -n raft-cache get localqueue
