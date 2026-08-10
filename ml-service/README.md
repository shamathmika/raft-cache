# ML-Based Cache Eviction Service

Scores the keys resident in the Raft cache with a RandomForest classifier and
returns, for each key, the probability that it will be requested again. The
cache evicts the lowest scoring keys.

## How the model is trained

`train_model.py` does not use recorded production traffic; it simulates it. The
generator in `workload.py` produces request traces where:

- key popularity follows a **Zipf law** (`p(rank) ∝ 1 / rank^s`), which is how
  real cache traffic is distributed - a handful of keys serve most requests
- the popularity ranking **churns** periodically, so no key stays hot forever
- ~8% of requests are **one-hit wonders**, keys touched once and never again;
  these are exactly the keys LRU keeps and should not
- rows are sampled only from keys a **bounded cache** would still be holding

A sample is labelled `1` when the key is requested again within the next
`cache_capacity` requests, i.e. before the cache would have dropped it anyway.

Seven traces are generated across request rates from 0.5/s to 200/s and skews
from `s = 0.8` to `1.3`, so the model does not tie its decisions to a single
timescale.

### Features

Every feature is derived from what `AccessStats` already tracks on the Java
side, so training and serving see identical inputs (`features.py` is the shared
definition):

| Feature | Meaning |
| --- | --- |
| `access_count` | accesses recorded for the key (capped at 100, as in `AccessStats`) |
| `seconds_since_last_access` | recency |
| `access_count_hour` | accesses in the last hour |
| `access_count_day` | accesses in the last day |
| `avg_interval_seconds` | mean gap between accesses |

### Typical results

```
Accuracy: 0.81      ROC AUC: 0.807

Feature importance
  access_count_day             0.30
  access_count                 0.29
  access_count_hour            0.18
  avg_interval_seconds         0.15
  seconds_since_last_access    0.07

Ranking quality (ROC AUC)
  LRU  (recency only)   0.60
  LFU  (frequency only) 0.80
  RandomForest          0.81
```

The model learns that on a Zipfian workload **frequency predicts reuse far
better than recency**, which is precisely why it beats LRU: a key touched once a
moment ago scores ~0.29 while a key touched 8 times but idle for 30 seconds
scores ~0.86.

## Setup

```bash
cd ml-service
python3 -m venv venv
source venv/bin/activate
pip install -r requirements.txt
python train_model.py     # writes cache_eviction_model.pkl
python app.py             # serves on port 5001
```

`app.py` trains the model automatically if the `.pkl` file is missing, and
`start_demo.sh` does both steps for you.

## API

### `GET /health`

```json
{"status": "healthy", "model": "RandomForestClassifier", "trainedAt": "..."}
```

### `GET /model`

Metadata for the loaded model: features, accuracy, ROC AUC, the LRU/LFU
baselines and feature importances. The UI renders this as the model card.

### `POST /predict`

```json
{
  "currentTime": 1700001000000,
  "keys": [
    {"key": "user:123", "access_count": 50, "last_access_ms": 1700000998000,
     "first_access_ms": 1700000900000, "access_count_hour": 50,
     "access_count_day": 50, "avg_interval_ms": 2000}
  ]
}
```

Response, sorted with the best eviction candidate first:

```json
{
  "evictKey": "session:456",
  "confidence": 0.71,
  "model": "RandomForestClassifier",
  "predictions": [
    {"key": "session:456", "probability": 0.2877, "willBeAccessed": false,
     "debug": {"accessCount": 1, "secSinceAccess": 0.5, "accessCountHour": 1,
               "accessCountDay": 1, "avgIntervalSec": 0.0}}
  ]
}
```

Missing fields are derived where possible: `avg_interval_ms` is reconstructed
from the first/last access when it is absent, and a key with no recorded access
is treated as one week idle.

## Testing

```bash
./test_ml_service.sh
```

Checks both endpoints and asserts that a just-touched one-hit key is ranked
below a less recent but frequently used key.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `ML_SERVICE_PORT` | `5001` | port the Flask app binds to |

The cache nodes point at `http://localhost:5001` unless `-Dml.service.url` or
`ML_SERVICE_URL` says otherwise.
