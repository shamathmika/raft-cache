# Distributed Raft Cache

A distributed cache built on the Raft consensus algorithm, with machine-learned cache eviction, read lease optimization and an interactive web UI.

## Project Overview

This project implements a distributed key-value cache with:
- **Raft Consensus**: Ensures strong consistency across multiple nodes
- **Read Lease Optimization**: 105x speedup for read operations
- **ML-Based Eviction**: Intelligent cache eviction using access pattern prediction
- **Snapshot Support**: Efficient state persistence and recovery
- **Multiple Read Consistency Levels**: STRONG, LEASE, and EVENTUAL
- **High Availability**: Automatic leader election and follower recovery

<img alt="NotebookLM Mind Map" src="https://github.com/user-attachments/assets/206b2f19-9d2a-4920-8b0e-a01c0a2656bf" />


## Features

### Core Capabilities
✅ **Raft Consensus Protocol**
- Leader election with randomized timeouts
- Log replication with majority quorum
- Committed entry durability
- NO-OP entries for immediate leadership confirmation

✅ **Read Optimizations**
- **ReadIndex Protocol**: Linearizable reads without log appends
- **Read Lease**: Time-based leases for 105x faster reads
- **Eventual Consistency**: Fastest reads for non-critical data

✅ **Cache Eviction**
- **ML-Based**: RandomForest trained on a Zipfian synthetic workload scores every resident key
- **LRU Fallback**: Graceful degradation when ML unavailable
- **Access Tracking**: Detailed statistics for prediction
- **Configurable capacity**: `-Dcache.max.size=N` or `CACHE_MAX_SIZE=N` sets when eviction kicks in

✅ **Persistence & Recovery**
- **Snapshots**: Automatic snapshot creation every 1000 entries
- **Log Persistence**: Durable storage of Raft logs
- **Crash Recovery**: Followers catch up after downtime

✅ **Testing**
- JUnit suite covering cache store, cluster config, networking, persistence,
  term management and log replication
- Smoke test for the ML service and its ranking behaviour

## Architecture

```
┌─────────────────────────────────────────────────────────┐
│              Java Raft Cache Cluster                    │
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────┐  │
│  │   Node 1     │  │   Node 2     │  │   Node 3     │  │
│  │  (Leader)    │  │  (Follower)  │  │  (Follower)  │  │
│  │              │  │              │  │              │  │
│  │ HTTP: 8081   │  │ HTTP: 8082   │  │ HTTP: 8083   │  │
│  │ Raft: 9001   │  │ Raft: 9002   │  │ Raft: 9003   │  │
│  └──────┬───────┘  └──────┬───────┘  └──────┬───────┘  │
│         │                 │                 │            │
│         └─────────────────┴─────────────────┘            │
│              Raft Protocol (Netty)                       │
└────────────────────────┬────────────────────────────────┘
                         │ HTTP REST API
                         ↓
                  ┌──────────────┐
                  │  Python ML   │
                  │  Service     │
                  │  Port: 5001  │
                  └──────────────┘
```

## Quick Start

### Prerequisites
- Java 17 or later
- Maven 3.6+
- Python 3.8+ (for ML service and node manager)
- Node.js 18+ (for the web UI)

### Build the Project

```bash
# Clone the repository
git clone https://github.com/jahnavikedia/raft-cache.git
cd raft-cache

# Build with Maven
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
# Start 3-node cluster (cleans data directory for fresh start)
./scripts/start-cluster.sh

# Stop the cluster
./scripts/stop-cluster.sh
```

### Run Tests

```bash
# Java test suite
mvn test

# ML service endpoints and ranking behaviour (service must be running)
./ml-service/test_ml_service.sh
```

The Raft election tests bind ports 8001-8003; stop anything else listening
there first.

## API Usage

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

# Lease-based read (105x faster when lease valid)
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
# Returns: {"nodeId":"node1","role":"LEADER","currentTerm":5,...}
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
│   ├── src/
│   │   ├── App.jsx                        # Main application
│   │   └── components/
│   │       ├── ClusterStatus.jsx          # Node status cards
│   │       ├── ElectionDemo.jsx           # Election visualization
│   │       ├── ReplicationDemo.jsx        # Log replication visualization
│   │       ├── CacheView.jsx              # Cache operations
│   │       ├── LatencyComparison.jsx      # Performance comparison
│   │       └── EvictionDemo.jsx           # LRU vs ML eviction comparison
│   └── package.json
├── node-manager.py                        # Python cluster manager (Flask API)
├── src/main/java/com/distributed/cache/
│   ├── Main.java                          # Entry point
│   ├── raft/
│   │   ├── RaftNode.java                  # Core Raft logic
│   │   ├── RaftState.java                 # Leader/Follower/Candidate states
│   │   ├── LogEntry.java                  # Log entry structure
│   │   ├── ReadIndexManager.java          # ReadIndex protocol
│   │   ├── ReadLease.java                 # Lease-based reads
│   │   ├── Snapshot.java                  # Snapshot data structure
│   │   ├── SnapshotManager.java           # Snapshot creation/restoration
│   │   └── api/
│   │       ├── CacheRESTServer.java       # HTTP API
│   │       └── LeaderProxy.java           # Request forwarding
│   ├── replication/
│   │   ├── LeaderReplicator.java          # Leader-side replication
│   │   ├── FollowerReplicator.java        # Follower-side log handling
│   │   └── RaftLog.java                   # Log management
│   ├── store/
│   │   ├── KeyValueStore.java             # State machine
│   │   ├── AccessTracker.java             # Access pattern tracking
│   │   ├── AccessStats.java               # Per-key statistics
│   │   └── ReadConsistency.java           # Consistency level enum
│   ├── eviction/
│   │   ├── EvictionPolicy.java            # Eviction interface
│   │   ├── MLEvictionPolicy.java          # ML-based eviction
│   │   ├── LRUEvictionPolicy.java         # LRU fallback
│   │   ├── MLClient.java                  # ML service client
│   │   └── MLPrediction.java              # Prediction result
│   ├── network/
│   │   └── NetworkBase.java               # Netty-based communication
│   └── storage/
│       └── LogPersistence.java            # Disk persistence
├── ml-service/
│   ├── app.py                             # Flask service serving the RandomForest
│   ├── train_model.py                     # Trains the model on the Zipfian workload
│   ├── workload.py                        # Zipfian trace generator + labelling
│   ├── features.py                        # Feature definitions shared by both
│   └── requirements.txt                   # Python dependencies
├── config/
│   ├── node1.yaml                         # Node 1 configuration
│   ├── node2.yaml                         # Node 2 configuration
│   └── node3.yaml                         # Node 3 configuration
├── scripts/
│   ├── start-cluster.sh                   # Start cluster helper
│   └── stop-cluster.sh                    # Stop cluster helper
├── start_demo.sh                          # Build and launch the full stack
└── pom.xml                                # Maven configuration
```

## Implementation Progress

### ✅ Completed Features

**Core Raft**
- [x] Leader election with randomized timeouts
- [x] Log replication with majority quorum
- [x] State machine (key-value store)
- [x] Log persistence and recovery
- [x] Network communication (Netty)
- [x] REST API for client operations

**Advanced Features**
- [x] ReadIndex protocol for linearizable reads
- [x] Read Lease optimization (105x speedup)
- [x] Snapshot creation and restoration
- [x] Access pattern tracking
- [x] ML-based cache eviction
- [x] Multiple consistency levels (STRONG/LEASE/EVENTUAL)

**Testing & Quality**
- [x] JUnit suite across cache, config, network, persistence and replication
- [x] ML service smoke test asserting frequency outranks recency
- [x] Bug fix: Snapshot/log index mismatch

### Performance Benchmarks

**Read Latency** (local 3-node cluster):
- **STRONG**: ~50-100ms (ReadIndex protocol with heartbeat)
- **LEASE**: ~0.5-1ms (lease-based, 105x faster)
- **EVENTUAL**: ~0.3-0.5ms (local read, fastest)

**Write Throughput**:
- 120 concurrent writes in ~8 seconds
- 15 writes/second with 4 concurrent clients
- 100% success rate, 0% data loss

**Recovery Time**:
- Leader election: ~5 seconds
- Follower catch-up: ~10 seconds for 50 entries
- Snapshot restoration: <1 second

## Configuration

Each node has a YAML configuration file:

```yaml
# config/node1.yaml
node:
  id: node1
  raftPort: 9001
  httpPort: 8081
  dataDir: data/node1

cluster:
  nodes:
    - id: node1
      raftAddress: localhost:9001
      httpAddress: localhost:8081
    - id: node2
      raftAddress: localhost:9002
      httpAddress: localhost:8082
    - id: node3
      raftAddress: localhost:9003
      httpAddress: localhost:8083
```

Cache capacity is set per node with `-Dcache.max.size=N` or the
`CACHE_MAX_SIZE` environment variable, and the ML service URL with
`-Dml.service.url` or `ML_SERVICE_URL`.

## Testing

### Test Suite

1. **Java unit and integration tests** (`mvn test`)
   - Cache store, cluster configuration parsing, Netty messaging,
     persistent state, term management and log replication
   - The election tests bind ports 8001-8003 and fail if those are taken

2. **ML service smoke test** (`ml-service/test_ml_service.sh`)
   - Exercises `/health`, `/model` and `/predict`
   - Asserts a key touched once a moment ago ranks below a frequently used
     key that has been idle longer - the case LRU gets wrong

3. **Model training report** (`python ml-service/train_model.py`)
   - Prints accuracy, ROC AUC, feature importance and the LRU/LFU baselines

```bash
mvn test
./ml-service/test_ml_service.sh
```

## Known Issues & Limitations

### Current Limitations
1. **Snapshot/Log Reconciliation**: Test script cleans data directory on startup (not production-safe)
2. **No Log Rotation**: Logs grow unbounded
3. **No Graceful Shutdown**: Uses `kill -9` in tests
4. **Hard-coded Timeouts**: Should be configurable
5. **No Dynamic Membership**: Cluster topology is static

### Future Improvements
- [ ] Proper snapshot/log reconciliation for restarts
- [ ] Log rotation and compaction
- [ ] Graceful shutdown mechanism
- [ ] Configuration-based timeouts
- [ ] Dynamic cluster membership (add/remove nodes)
- [ ] Monitoring and metrics export (Prometheus)
- [ ] Leader transfer for rolling upgrades

## Documentation

- **[ml-service/README.md](ml-service/README.md)**: Zipfian workload, feature set, training pipeline and prediction API

## Technology Stack

### Java Backend
- **Java 17**: Core language
- **Maven**: Build and dependency management
- **Netty**: Asynchronous network communication
- **Javalin**: Lightweight HTTP framework
- **Gson**: JSON serialization
- **SLF4J + Logback**: Logging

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

### Testing
- **Bash**: Test scripts
- **jq**: JSON parsing in tests
- **curl**: HTTP client

## Contributing

This is an academic project demonstrating distributed systems concepts. For questions or suggestions, please open an issue.

## References

- "In Search of an Understandable Consensus Algorithm" (Raft Paper) - Diego Ongaro & John Ousterhout
- "Rethink the Linearizability Constraints of Raft" - Performance optimizations for reads
- Raft Visualization: [thesecretlivesofdata.com/raft](https://thesecretlivesofdata.com/raft/)

