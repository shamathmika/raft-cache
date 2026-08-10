"""Zipfian synthetic cache workload used to train the eviction model.

Key popularity follows a Zipf law (a few keys serve most of the traffic), which
is what real cache traffic looks like. Three extra ingredients keep the trace
from being trivially predictable:

  * popularity churn - the popularity ranking is reshuffled periodically, so a
    key that was hot stays hot only for a while
  * one-hit wonders - a fraction of requests hit brand new keys that are never
    requested again, which is the case LRU handles badly
  * a bounded resident set - training rows are only sampled from keys a cache
    of that size would actually be holding

A row is labelled 1 when the key is requested again within the next
`reuse_horizon` requests. The horizon is the size of the resident set, so the
label answers the question an eviction policy actually faces: will this key be
needed again before the cache would have dropped it anyway?
"""

from bisect import bisect_right
from collections import OrderedDict, deque
from dataclasses import dataclass

import numpy as np

from features import MAX_TRACKED_TIMESTAMPS, build_features


@dataclass
class WorkloadConfig:
    n_keys: int = 1000
    zipf_s: float = 1.1
    n_requests: int = 30000
    requests_per_second: float = 10.0
    one_hit_fraction: float = 0.08
    churn_interval: int = 5000
    churn_fraction: float = 0.15
    cache_capacity: int = 400
    warmup_requests: int = 2000
    sample_every: int = 15
    keys_per_sample: int = 6

    @property
    def reuse_horizon(self):
        return self.cache_capacity


def zipf_probabilities(n_keys, s):
    weights = 1.0 / np.power(np.arange(1, n_keys + 1), s)
    return weights / weights.sum()


def generate_trace(cfg, rng):
    """Return (key ids, timestamps in seconds) for one synthetic trace."""
    probabilities = zipf_probabilities(cfg.n_keys, cfg.zipf_s)
    rank_to_key = rng.permutation(cfg.n_keys)

    keys = []
    one_hit_counter = 0

    for start in range(0, cfg.n_requests, cfg.churn_interval):
        segment_size = min(cfg.churn_interval, cfg.n_requests - start)
        ranks = rng.choice(cfg.n_keys, size=segment_size, p=probabilities)
        one_hit = rng.random(segment_size) < cfg.one_hit_fraction

        for rank, is_one_hit in zip(ranks, one_hit):
            if is_one_hit:
                one_hit_counter += 1
                keys.append(f"oneshot-{one_hit_counter}")
            else:
                keys.append(f"key-{rank_to_key[rank]}")

        n_churn = int(cfg.n_keys * cfg.churn_fraction)
        if n_churn > 1:
            churn_slots = rng.choice(cfg.n_keys, size=n_churn, replace=False)
            rank_to_key[churn_slots] = rng.permutation(rank_to_key[churn_slots])

    intervals = rng.exponential(1.0 / cfg.requests_per_second, size=len(keys))
    return keys, np.cumsum(intervals)


def build_dataset(cfg, rng):
    """Replay a trace and return (features, labels) sampled along the way."""
    keys, times = generate_trace(cfg, rng)

    occurrences = {}
    for index, key in enumerate(keys):
        occurrences.setdefault(key, []).append(index)

    timestamps = {}
    resident = OrderedDict()
    rows = []
    labels = []

    for index, key in enumerate(keys):
        now = times[index]

        history = timestamps.setdefault(key, deque(maxlen=MAX_TRACKED_TIMESTAMPS))
        history.append(now)
        resident[key] = True
        resident.move_to_end(key)
        while len(resident) > cfg.cache_capacity:
            evicted, _ = resident.popitem(last=False)
            timestamps.pop(evicted, None)

        if index < cfg.warmup_requests or index % cfg.sample_every != 0:
            continue
        if index + cfg.reuse_horizon >= len(keys):
            break

        candidates = list(resident.keys())
        sample_size = min(cfg.keys_per_sample, len(candidates))
        for position in rng.choice(len(candidates), size=sample_size, replace=False):
            sampled = candidates[position]
            rows.append(extract_features(timestamps[sampled], now))
            labels.append(is_reused(occurrences[sampled], index, cfg.reuse_horizon))

    return np.array(rows, dtype=np.float64), np.array(labels, dtype=np.int8)


def extract_features(history, now):
    """Mirror the statistics AccessStats keeps for a key on the Java side."""
    access_count = len(history)
    last_access = history[-1]
    first_access = history[0]

    hour_threshold = now - 3600.0
    day_threshold = now - 86400.0
    access_count_hour = sum(1 for t in history if t >= hour_threshold)
    access_count_day = sum(1 for t in history if t >= day_threshold)

    if access_count > 1:
        avg_interval = (last_access - first_access) / (access_count - 1)
    else:
        avg_interval = 0.0

    return build_features(
        access_count=access_count,
        seconds_since_last_access=now - last_access,
        access_count_hour=access_count_hour,
        access_count_day=access_count_day,
        avg_interval_seconds=avg_interval,
    )


def is_reused(key_occurrences, index, horizon):
    position = bisect_right(key_occurrences, index)
    if position >= len(key_occurrences):
        return 0
    return 1 if key_occurrences[position] <= index + horizon else 0


def training_configs():
    """Traces spanning several request rates, skews and working set sizes.

    Rates range from hundreds of requests a second down to one every two
    seconds, so the model does not tie its decisions to one absolute timescale.
    """
    return [
        WorkloadConfig(n_keys=500, zipf_s=1.2, requests_per_second=25.0, cache_capacity=200),
        WorkloadConfig(n_keys=1000, zipf_s=1.1, requests_per_second=10.0, cache_capacity=400),
        WorkloadConfig(n_keys=2000, zipf_s=0.9, requests_per_second=4.0, cache_capacity=600),
        WorkloadConfig(n_keys=1500, zipf_s=1.3, requests_per_second=1.0, cache_capacity=400),
        WorkloadConfig(n_keys=800, zipf_s=1.0, requests_per_second=50.0, cache_capacity=300),
        WorkloadConfig(n_keys=600, zipf_s=1.1, requests_per_second=200.0, cache_capacity=150),
        WorkloadConfig(n_keys=3000, zipf_s=0.8, requests_per_second=0.5, cache_capacity=800,
                       n_requests=20000),
    ]
