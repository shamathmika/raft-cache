#!/bin/bash
# Start the local 5-node Raft cluster (gRPC on 9001-9005, REST on 8081-8085).
# Cluster membership comes from config/nodeN.yaml.

cd "$(dirname "$0")/.."
pkill -f "raft-cache" 2>/dev/null || true
sleep 2

# Fresh start: drop old logs/snapshots
rm -rf data logs
mkdir -p logs data

for i in 1 2 3 4 5; do
  java -jar target/raft-cache-1.0-SNAPSHOT.jar --config config/node$i.yaml > logs/node$i.log 2>&1 &
done

echo "Cluster starting..."
sleep 5
echo "Cluster ready"
