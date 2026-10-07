# Distributed Raft Cache

A distributed cache built on the Raft consensus algorithm, with gRPC transport, a 5-node Kubernetes deployment, Kueue-scheduled batch jobs, machine-learned cache eviction, read lease optimization and an interactive web UI.

## Project Overview

This project implements a distributed key-value cache with:
- **Raft Consensus**: Ensures strong consistency across a 5-node cluster
- **gRPC Transport**: Protocol Buffers for the Raft RPCs and the client KV API
- **Kubernetes Deployment**: 5-node StatefulSet with stable pod identity and persistent volumes
- **Kueue Batch Jobs**: Snapshot, benchmark and backup jobs admitted under a resource quota
- **Multiple Read Consistency Levels**: STRONG, LEASE, and EVENTUAL, chosen per request
- **ML-Based Eviction**: Intelligent cache eviction using access pattern prediction
- **Snapshot Support**: Log compaction, InstallSnapshot catch-up, crash recovery

<img alt="NotebookLM Mind Map" src="https://github.com/user-attachments/assets/206b2f19-9d2a-4920-8b0e-a01c0a2656bf" />


## Features

### Core Capabilities
✅ **Raft Consensus Protocol**
- Leader election with randomized timeouts, PreVote and leader stickiness
  (a restarted or partitioned node cannot disrupt a healthy leader)
- Log replication with majority quorum; candidates must have an up-to-date log
- NO-OP entry on election so a new leader learns the commit index
- Exactly-once writes on retry (client id + sequence number deduplication)

✅ **Read Optimizations**
- **ReadIndex Protocol (STRONG)**: Linearizable reads, leadership confirmed by a fresh quorum heartbeat
- **Read Lease (LEASE)**: Leader serves reads locally while its lease is valid; the lease starts when the
  quorum-acknowledged heartbeat was *sent* and is shorter than the election timeout
- **Eventual Consistency (EVENTUAL)**: Local read on whichever node receives the request

✅ **Cache Eviction**
- **ML-Based**: RandomForest trained on a Zipfian synthetic workload scores every resident key
- **LRU Fallback**: Graceful degradation when ML unavailable
- **Access Tracking**: Detailed statistics for prediction
- **Configurable capacity**: `-Dcache.max.size=N` or `CACHE_MAX_SIZE=N` sets when eviction kicks in

✅ **Persistence & Recovery**
- **Log Persistence**: Raft log, term and vote on disk (a PersistentVolumeClaim per pod in Kubernetes)
- **Snapshots**: Created every 1000 entries or on demand; the log is compacted and rewritten
- **InstallSnapshot**: Followers that fall behind the compacted log receive the leader's snapshot
- **Crash Recovery**: A restarted node reloads snapshot + log and catches up from the leader

✅ **Testing**
- JUnit suite (57 tests) covering gRPC election and replication, 5-node follower recovery,
  concurrent writers and leader crashes - all assert zero loss of acknowledged writes
- Smoke test for the ML service and its ranking behaviour

## Architecture

```
                         clients (gRPC :9090 / REST :8080)
                                      │
                       ┌──────────────┴──────────────┐
                       │   Service "raft-cache"      │  any node accepts any request;
                       └──────────────┬──────────────┘  followers forward to the leader
        ┌───────────────┬─────────────┼─────────────┬───────────────┐
  ┌─────┴─────┐   ┌─────┴─────┐ ┌─────┴─────┐ ┌─────┴─────┐   ┌─────┴─────┐
  │raft-cache-0│  │raft-cache-1│ │raft-cache-2│ │raft-cache-3│  │raft-cache-4│
  │  LEADER    │  │ FOLLOWER   │ │ FOLLOWER   │ │ FOLLOWER   │  │ FOLLOWER   │
  │ PVC: log + │  │ PVC        │ │ PVC        │ │ PVC        │  │ PVC        │
  │ snapshots  │  │            │ │            │ │            │  │            │
  └─────┬─────┘   └─────┬─────┘ └─────┬─────┘ └─────┬─────┘   └─────┬─────┘
        └───────────────┴─── gRPC RaftService ──────┴───────────────┘
           RequestVote / AppendEntries / InstallSnapshot, peers found via
           headless Service DNS: raft-cache-N.raft-cache-headless:9090

  Kueue LocalQueue "raft-batch" ─▶ ClusterQueue "raft-batch-cq" (1 CPU, 2Gi quota)
     snapshot job · benchmark job · backup job   ─── gRPC CacheService ──▶ cluster
```

**One gRPC server per node** hosts two services defined in
[src/main/proto/raft.proto](src/main/proto/raft.proto):

| Service | RPCs | Used by |
|---|---|---|
| `RaftService` | `RequestVote` (with `pre_vote`), `AppendEntries`, `InstallSnapshot` | nodes talking to each other |
| `CacheService` | `Get` (with `ReadMode` STRONG/LEASE/EVENTUAL), `Put`, `Delete`, `Status`, `TakeSnapshot` | clients, batch jobs, REST layer |

gRPC is the primary transport. The Javalin REST API on `:8080` is a thin JSON wrapper over
`CacheService` (same forwarding and errors), kept for the web UI, curl and the Kubernetes probes.

**Routing:** writes and STRONG/LEASE reads sent to a follower are forwarded to the leader over
gRPC; EVENTUAL reads are answered locally. Retryable failures (no leader yet, leadership change,
commit timeout) come back as `UNAVAILABLE`, and the bundled client retries on another node.

## Quick Start

### Prerequisites
- Java 17 and Maven 3.6+ (`protoc` and the gRPC plugin are downloaded by Maven)
- Docker, [kind](https://kind.sigs.k8s.io/) and kubectl for the Kubernetes setup
- Python 3.8+ (for ML service and node manager)
- Node.js 18+ (for the web UI)

### Build the Project

```bash
# Clone the repository
git clone https://github.com/jahnavikedia/raft-cache.git
cd raft-cache

# Build with Maven (generates the gRPC stubs from src/main/proto)
mvn clean package

# Start the ML service (optional - cache falls back to LRU if it is unavailable)
cd ml-service
python3 -m venv venv && source venv/bin/activate
pip install -r requirements.txt
python train_model.py    # trains the RandomForest on the Zipfian workload
python app.py &
cd ..
```

`./start_demo.sh` runs all of the above - build, train, ML service, cluster and UI - in one step.
Set a small capacity to exercise eviction: `CACHE_MAX_SIZE=12 ./start_demo.sh`.

### Start the Cluster and UI

```bash
# Start the node manager (manages cluster lifecycle)
python node-manager.py &

# Start the web UI
cd frontend
npm install
npm run dev &
cd ..

# Open http://localhost:5173 in your browser
```

### Alternative: Command Line Only

```bash
# Start the local 5-node cluster: gRPC on 9001-9005, REST on 8081-8085
# (cleans the data directory for a fresh start)
./scripts/start-cluster.sh

# Stop the cluster
./scripts/stop-cluster.sh
```

### Run Tests

```bash
# Java test suite (in-process clusters on ephemeral ports)
mvn test

# ML service endpoints and ranking behaviour (service must be running)
./ml-service/test_ml_service.sh
```

## API Usage

### gRPC (primary)

The jar contains a small gRPC client. Give it one or more node addresses; it retries on another
node if one is down or is not the leader.

```bash
CLI="java -cp target/raft-cache-1.0-SNAPSHOT.jar com.distributed.cache.raft.client.CacheClient"
NODES=localhost:9001,localhost:9002,localhost:9003,localhost:9004,localhost:9005

$CLI $NODES put mykey myvalue          # -> index: <log index>, served_by: <leader>
$CLI $NODES get mykey STRONG           # ReadIndex (linearizable)
$CLI $NODES get mykey LEASE            # leader lease
$CLI localhost:9003 get mykey EVENTUAL # local read on node3
$CLI $NODES delete mykey
$CLI $NODES status                     # role, term, leader, commit/applied/snapshot index per node
```

Any gRPC tool works too, e.g. `grpcurl -plaintext -import-path src/main/proto -proto raft.proto -d '{"key":"mykey","mode":"LEASE"}' localhost:9001 raftcache.CacheService/Get`.

### REST

### Write Data (PUT)
```bash
curl -X POST http://localhost:8081/cache/mykey \
  -H 'Content-Type: application/json' \
  -d '{"value":"myvalue","clientId":"client1","sequenceNumber":1}'
```

### Read Data (GET)
```bash
# Strong consistency (linearizable via ReadIndex)
curl "http://localhost:8081/cache/mykey?consistency=strong"

# Lease-based read (leader serves locally while its lease is valid)
curl "http://localhost:8081/cache/mykey?consistency=lease"

# Eventual consistency (fastest, may be stale)
curl "http://localhost:8081/cache/mykey?consistency=eventual"
```

### Delete Data
```bash
curl -X DELETE http://localhost:8081/cache/mykey \
  -H 'Content-Type: application/json' \
  -d '{"clientId":"client1","sequenceNumber":2}'
```

### Check Node Status
```bash
curl http://localhost:8081/status
# Returns: {"nodeId":"node1","role":"LEADER","currentTerm":5,"leaderId":"node1","clusterSize":5,...}
```

### Get Cache Statistics
```bash
curl http://localhost:8081/stats
# Cache size, eviction count, active policy, recent evictions and model metadata
```

### Inspect ML Eviction Candidates
```bash
curl http://localhost:8081/cache/eviction-candidates
# Every resident key scored by the RandomForest, lowest reuse probability first

curl http://localhost:8081/cache/access-stats
# Raw per-key access statistics the model is fed
```

## Kubernetes (kind)

The cluster runs as a 5-replica StatefulSet. Manifests are in [k8s/](k8s/):

| File | What it defines |
|---|---|
| [k8s/configmap.yaml](k8s/configmap.yaml) | `CLUSTER_MEMBERS` (peer list from stable pod DNS), ports, election timeout, cache size |
| [k8s/services.yaml](k8s/services.yaml) | headless `raft-cache-headless` (peer discovery, `publishNotReadyAddresses`) and client-facing `raft-cache` |
| [k8s/statefulset.yaml](k8s/statefulset.yaml) | 5 pods, `NODE_ID` = pod name, readiness (`/health`: leader known) and liveness (`/status`) probes, a PVC per pod for the Raft log and snapshots |
| [k8s/kueue/queues.yaml](k8s/kueue/queues.yaml) | ResourceFlavor, ClusterQueue with a CPU/memory quota, LocalQueue, results PVC |
| [k8s/kueue/*-job.yaml](k8s/kueue/) | snapshot, benchmark and backup Jobs submitted to the LocalQueue |

Each pod's id is its ordinal name (`raft-cache-0` … `raft-cache-4`) and its peers are the
stable DNS names `raft-cache-N.raft-cache-headless:9090`, so a rescheduled pod comes back with the
same identity and the same volume. To change the cluster size, edit `CLUSTER_MEMBERS` and
`replicas` together.

### Bring it up

`./scripts/kind-up.sh` does all of this; the individual commands are:

```bash
# 1. Image (multi-stage: Maven build, then a JRE runtime image)
docker build -t raft-cache:dev .

# 2. kind cluster and image
kind create cluster --config k8s/kind-config.yaml
kind load docker-image raft-cache:dev --name raft-cache

# 3. The 5-node Raft cluster
kubectl apply -f k8s/namespace.yaml -f k8s/configmap.yaml -f k8s/services.yaml -f k8s/statefulset.yaml
kubectl -n raft-cache rollout status statefulset/raft-cache

# 4. Kueue and the queues
kubectl apply --server-side -f https://github.com/kubernetes-sigs/kueue/releases/download/v0.20.0/manifests.yaml
kubectl -n kueue-system rollout status deployment/kueue-controller-manager
kubectl apply -f k8s/kueue/queues.yaml
```

### Check the cluster

```bash
kubectl -n raft-cache get pods,pvc

CLI="java -cp /app/raft-cache.jar com.distributed.cache.raft.client.CacheClient"
PEERS=raft-cache-0.raft-cache-headless:9090,raft-cache-1.raft-cache-headless:9090,raft-cache-2.raft-cache-headless:9090,raft-cache-3.raft-cache-headless:9090,raft-cache-4.raft-cache-headless:9090
kubectl -n raft-cache exec raft-cache-0 -- sh -c "$CLI $PEERS status"
kubectl -n raft-cache exec raft-cache-0 -- sh -c "$CLI raft-cache:9090 put hello world"
kubectl -n raft-cache exec raft-cache-0 -- sh -c "$CLI raft-cache:9090 get hello LEASE"

# From your machine instead:
kubectl -n raft-cache port-forward svc/raft-cache 9090:9090 8080:8080
java -cp target/raft-cache-1.0-SNAPSHOT.jar com.distributed.cache.raft.client.CacheClient localhost:9090 get hello STRONG
```

Failover: `kubectl -n raft-cache delete pod <leader>` - a new leader is elected, writes continue, and
the recreated pod reloads its log from its PVC and rejoins as a follower without forcing another
election (PreVote).

## Kueue Batch Jobs

Kueue admits the batch jobs against the `raft-batch-cq` quota (1 CPU, 2Gi) while the serving
StatefulSet - which has no `kueue.x-k8s.io/queue-name` label - is left alone. All jobs use the same
image as the nodes and read `CLUSTER_MEMBERS` from the same ConfigMap.

| Job | Requests | What it does |
|---|---|---|
| `snapshot-job.yaml` | 250m / 256Mi | Writes a marker key, asks **every** node to snapshot once it has applied that index, then checks each snapshot read back from disk covers and contains the marker and that the log was compacted. Fails the job otherwise. |
| `benchmark-job.yaml` | 500m / 512Mi | 16 workers, 20,000 ops, 80% reads spread over STRONG/LEASE/EVENTUAL. Records p50/p95/p99/max per operation to `/results/benchmark-*.json` on the `raft-batch-results` PVC, then reads every key back with STRONG reads and fails if any acknowledged write is missing. |
| `backup-job.yaml` | 250m / 256Mi | Snapshots the leader and exports it as JSON to `/backup/snapshot-<index>-<ts>.json` on the same PVC, then reads the file back to verify it. |

Jobs have `backoffLimit: 0`, so a failed verification fails the job instead of being retried away.

### Run them

```bash
# Submit two benchmarks, a snapshot and a backup at once: 1.5 CPU against a 1 CPU quota
kubectl create -f k8s/kueue/benchmark-job.yaml -f k8s/kueue/benchmark-job.yaml \
               -f k8s/kueue/snapshot-job.yaml -f k8s/kueue/backup-job.yaml

# Queued vs admitted
kubectl -n raft-cache get localqueue raft-batch
kubectl -n raft-cache get workloads
kubectl -n raft-cache get jobs

# Results
kubectl -n raft-cache wait --for=condition=complete job --all --timeout=300s
kubectl -n raft-cache logs -l app=raft-benchmark
kubectl -n raft-cache logs -l app=raft-snapshot
kubectl -n raft-cache logs -l app=raft-backup
```

`kubectl create` (not `apply`) is used because the Jobs have `generateName`, so the same file can
be submitted repeatedly.

What a run looks like (fresh kind cluster):

```
NAME         CLUSTERQUEUE    PENDING WORKLOADS   ADMITTED WORKLOADS
raft-batch   raft-batch-cq   1                   3

WORKLOAD                         QUOTA_RESERVED   REASON
job-raft-backup-r9qg9-412e2      True             QuotaReserved
job-raft-benchmark-84blc-98721   False            WaitingForQuota     <- held until quota frees up
job-raft-benchmark-86qlr-e347a   True             QuotaReserved
job-raft-snapshot-764cp-4a4e3    True             QuotaReserved

NAME                   STATUS     COMPLETIONS   DURATION
raft-backup-r9qg9      Complete   1/1           9s
raft-benchmark-84blc   Complete   1/1           9s
raft-benchmark-86qlr   Complete   1/1           16s
raft-snapshot-764cp    Complete   1/1           3s
```

```
raft-cache-0   snapshot@5 (term 3) keys=3 log 5 -> 0 entries, marker=true  OK
...
raft-cache-4   snapshot@5 (term 3) keys=3 log 5 -> 0 entries, marker=true  OK
All snapshots verified

Backed up snapshot@685 (term 1) from raft-cache-3: 545 keys -> /backup/snapshot-685-....json
```

### Benchmark results

Measured by the benchmark job on a single-node kind cluster (laptop, all 5 pods on one node),
20,000 ops, 16 workers, 80% reads:

| Operation | p50 | p95 | p99 |
|---|---|---|---|
| GET EVENTUAL | 0.58 ms | 1.46 ms | 2.44 ms |
| GET LEASE | 0.68 ms | 1.73 ms | 2.91 ms |
| GET STRONG (ReadIndex) | 3.32 ms | 5.52 ms | 7.71 ms |
| PUT (quorum commit) | 3.15 ms | 5.56 ms | 7.53 ms |

Throughput 4,000-6,000 ops/s per job; 0 errors and 0 lost keys across every run. LEASE reads are
about 5x faster than STRONG at the median because they skip the quorum round trip.

## ML-Based Eviction

When a node reaches capacity it asks the model which keys to drop instead of
guessing from recency alone.

```
PUT (committed)  →  KeyValueStore.checkAndEvict()
                        │
                        ├─ AccessTracker: per-key access history
                        ▼
                    MLEvictionPolicy  ──HTTP──▶  ML service  ──▶  RandomForest
                        │                                            │
                        │      probability of reuse per key  ◀───────┘
                        ▼
                    evict the lowest scoring keys
                        │
                        └─ ML service down? fall back to LRU
```

The model is a RandomForest (200 trees) trained on a **Zipfian synthetic
workload**: key popularity follows `p(rank) ∝ 1/rank^s`, the ranking churns over
time, and ~8% of requests are one-hit wonders. A key is labelled "reused" when
it is requested again before the cache would have evicted it.

On held-out traces the model reaches ROC AUC 0.81, against 0.60 for recency
alone (what LRU uses) and 0.80 for frequency alone. It learns that on skewed
traffic **frequency predicts reuse better than recency**, which is why it keeps
a hot key that has been idle a few seconds and evicts the one-hit key that was
just touched - the case where LRU throws away the wrong entry.

See [ml-service/README.md](ml-service/README.md) for the feature list, the
training pipeline and the API.

## Web UI

A React interface for driving and observing the cluster:

- **Cluster Status**: Real-time view of all nodes (Leader/Follower status, Term, Log size)
- **Raft Election**: Visualize leader election by killing/starting nodes
- **Log Replication**: Watch log entries replicate across the cluster
- **Cache Operations**: Write, read, and delete cache entries
- **Performance**: Compare read latency across consistency levels (Strong vs Lease vs Eventual)
- **ML Eviction**: ML-based cache eviction ranked against traditional LRU

## Project Structure

```
raft-cache/
├── frontend/                              # React web UI
├── node-manager.py                        # Python cluster manager (Flask API)
├── Dockerfile                             # one image for the nodes and the batch jobs
├── k8s/
│   ├── kind-config.yaml
│   ├── namespace.yaml, configmap.yaml, services.yaml, statefulset.yaml
│   └── kueue/                             # queues + snapshot/benchmark/backup Jobs
├── src/main/proto/raft.proto              # RaftService + CacheService definitions
├── src/main/java/com/distributed/cache/
│   ├── Main.java                          # Entry point (--config YAML or env)
│   ├── raft/
│   │   ├── RaftNode.java                  # Elections, PreVote, role transitions, gRPC server
│   │   ├── ReadIndexManager.java          # ReadIndex protocol
│   │   ├── ReadLease.java                 # Lease-based reads
│   │   ├── Snapshot.java                  # Snapshot data structure
│   │   ├── SnapshotManager.java           # Snapshot creation/restoration/installation
│   │   ├── api/CacheRESTServer.java       # REST wrapper over CacheService
│   │   ├── client/CacheClient.java        # gRPC client + CLI
│   │   └── config/NodeConfiguration.java  # YAML / CLUSTER_MEMBERS env
│   ├── network/
│   │   ├── RaftGrpcService.java           # RaftService server side
│   │   ├── CacheGrpcService.java          # CacheService: KV API, leader forwarding
│   │   └── GrpcChannels.java              # peer/client channels
│   ├── replication/
│   │   ├── LeaderReplicator.java          # nextIndex/matchIndex, commit, InstallSnapshot
│   │   ├── FollowerReplicator.java        # Follower-side log handling
│   │   └── RaftLog.java                   # Log with snapshot offset
│   ├── jobs/                              # SnapshotJob, BenchmarkJob, BackupJob
│   ├── store/                             # KeyValueStore state machine, access tracking
│   ├── eviction/                          # ML and LRU eviction policies
│   └── storage/LogPersistence.java        # Disk persistence
├── ml-service/                            # Flask service serving the RandomForest
├── config/node1.yaml … node5.yaml         # Local 5-node configuration
├── scripts/
│   ├── start-cluster.sh / stop-cluster.sh # Local 5-node cluster
│   └── kind-up.sh                         # kind + StatefulSet + Kueue in one step
├── start_demo.sh                          # Build and launch the full stack
└── pom.xml                                # Maven configuration
```

## Implementation Progress

### ✅ Completed Features

**Core Raft**
- [x] Leader election with randomized timeouts, PreVote, leader stickiness
- [x] Log replication with majority quorum and log up-to-date voting rule
- [x] State machine (key-value store) with exactly-once client writes
- [x] Log persistence, snapshots, compaction and crash recovery
- [x] InstallSnapshot for followers behind the compacted log
- [x] gRPC transport (Protocol Buffers) for Raft RPCs and the client API

**Advanced Features**
- [x] ReadIndex protocol for linearizable reads
- [x] Read Lease optimization
- [x] Access pattern tracking and ML-based cache eviction
- [x] Multiple consistency levels (STRONG/LEASE/EVENTUAL)

**Deployment**
- [x] Configurable cluster size, peers from config/env (5 nodes by default)
- [x] Kubernetes StatefulSet, headless + client Services, probes, PVCs
- [x] Kueue ResourceFlavor / ClusterQueue / LocalQueue with snapshot, benchmark and backup Jobs

## Configuration

Locally each node has a YAML file; `raftAddress` is the node's gRPC address and the member list
defines the cluster size:

```yaml
# config/node1.yaml
node:
  id: node1
  raftPort: 9001   # gRPC: Raft RPCs + client API
  httpPort: 8081   # REST / dashboard
  dataDir: data/node-node1

cluster:
  nodes:
    - id: node1
      raftAddress: localhost:9001
    - id: node2
      raftAddress: localhost:9002
    # ... node3 - node5
```

Without `--config`, a node reads the environment (this is what Kubernetes uses):

| Variable | Meaning | Default |
|---|---|---|
| `NODE_ID` | this node's id | `HOSTNAME` (pod name) |
| `CLUSTER_MEMBERS` | `id=host:port,...` for every member, including this one | required |
| `GRPC_PORT` | gRPC port | 9090 |
| `HTTP_PORT` | REST port (0 disables) | 8080 |
| `RAFT_ELECTION_TIMEOUT_MS` | minimum election timeout (max is 2x, lease is half) | 150 |
| `CACHE_MAX_SIZE` | cache capacity before eviction | 1000 |
| `ML_SERVICE_URL` | ML eviction service | `http://localhost:5001` |

Raft state lives under `data/node-<id>/` relative to the working directory (`/app/data` in the
container, backed by the pod's PVC).

## Testing

1. **Java unit and integration tests** (`mvn test`, 57 tests)
   - `GrpcClusterTest`: election over gRPC, failover, replication through a follower (forwarding),
     identical logs on every node, read-mode routing, RequestVote rejecting a stale log
   - `FiveNodeClusterTest`: follower crash + log replay, follower catch-up via InstallSnapshot after
     the leader compacts, 8 concurrent writers, leader crash during writes - each asserts every
     acknowledged write is on every node
   - Election, term management, persistence, cache store and config tests
   - Clusters run in-process on ephemeral ports, so nothing needs to be free beforehand

2. **Kubernetes jobs** - the snapshot and benchmark jobs verify the live cluster (see above)

3. **ML service smoke test** (`ml-service/test_ml_service.sh`)
   - Exercises `/health`, `/model` and `/predict`
   - Asserts a key touched once a moment ago ranks below a frequently used
     key that has been idle longer - the case LRU gets wrong

4. **Model training report** (`python ml-service/train_model.py`)
   - Prints accuracy, ROC AUC, feature importance and the LRU/LFU baselines

## Known Issues & Limitations

1. **Static membership**: changing the cluster size means editing `CLUSTER_MEMBERS` and restarting; no joint consensus
2. **Log flush, not fsync**: log appends are flushed to the OS, which survives process crashes but not power loss (snapshots are fsynced)
3. **Single-node kind**: all pods share one node, so this demonstrates process/pod failure, not machine failure; the `raft-batch-results` PVC is ReadWriteOnce, which works because jobs land on that node
4. **Restart blip**: right after a pod restarts, the first requests that reach it can take ~1-2 s while peers' gRPC channels re-resolve its new IP
5. **ML service is not deployed in Kubernetes**: nodes there fall back to LRU eviction
6. **No TLS or auth** on gRPC or REST

### Future Improvements
- [ ] Dynamic cluster membership (add/remove nodes)
- [ ] Monitoring and metrics export (Prometheus)
- [ ] Leader transfer for rolling upgrades
- [ ] Deploy the ML service alongside the cluster

## Technology Stack

### Java Backend
- **Java 17**: Core language
- **Maven**: Build and dependency management
- **gRPC + Protocol Buffers**: Raft RPCs and client API
- **Javalin**: REST wrapper for the UI and probes
- **Gson / Jackson**: JSON serialization
- **SLF4J + Logback**: Logging

### Infrastructure
- **Docker**: multi-stage image for nodes and jobs
- **Kubernetes (kind)**: StatefulSet, Services, PVCs
- **Kueue**: quota-based admission for batch jobs

### React Frontend
- **React 18**: UI framework
- **Vite**: Build tool
- **Axios**: HTTP client
- **Lucide React**: Icons
- **Tailwind CSS**: Styling

### Python Services
- **Flask**: REST API framework (ML service + node manager)
- **scikit-learn**: RandomForest for eviction prediction
- **NumPy**: Numerical computations

## Contributing

This is an academic project demonstrating distributed systems concepts. For questions or suggestions, please open an issue.

## References

- "In Search of an Understandable Consensus Algorithm" (Raft Paper) - Diego Ongaro & John Ousterhout
- "Consensus: Bridging Theory and Practice" (Ongaro's thesis) - PreVote, leader stickiness, leases
- "Rethink the Linearizability Constraints of Raft" - Performance optimizations for reads
- [Kueue documentation](https://kueue.sigs.k8s.io/)
- Raft Visualization: [thesecretlivesofdata.com/raft](https://thesecretlivesofdata.com/raft/)
