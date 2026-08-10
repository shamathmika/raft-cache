"""Feature definitions shared by the trainer and the prediction service.

Both sides must build feature vectors here so that the model always sees the
same columns in the same order.
"""

MODEL_PATH = "cache_eviction_model.pkl"

FEATURE_NAMES = [
    "access_count",
    "seconds_since_last_access",
    "access_count_hour",
    "access_count_day",
    "avg_interval_seconds",
]

# AccessStats on the Java side keeps at most this many timestamps per key.
MAX_TRACKED_TIMESTAMPS = 100

# Cap for keys that have never been accessed (one week).
MAX_RECENCY_SECONDS = 7 * 24 * 3600.0


def build_features(access_count, seconds_since_last_access, access_count_hour,
                   access_count_day, avg_interval_seconds):
    return [
        float(min(access_count, MAX_TRACKED_TIMESTAMPS)),
        float(min(max(seconds_since_last_access, 0.0), MAX_RECENCY_SECONDS)),
        float(min(access_count_hour, MAX_TRACKED_TIMESTAMPS)),
        float(min(access_count_day, MAX_TRACKED_TIMESTAMPS)),
        float(min(max(avg_interval_seconds, 0.0), MAX_RECENCY_SECONDS)),
    ]


def features_from_key_stats(key_data, current_time_ms):
    """Build a feature row from the JSON payload sent by the cache nodes.

    Missing fields are derived where possible so that callers which only track
    part of the statistics still get a usable prediction.
    """
    access_count = int(key_data.get("access_count", 0) or 0)
    last_access_ms = float(key_data.get("last_access_ms", 0) or 0)
    first_access_ms = float(key_data.get("first_access_ms", 0) or 0)
    access_count_hour = int(key_data.get("access_count_hour", 0) or 0)
    access_count_day = int(key_data.get("access_count_day", 0) or 0)
    avg_interval_ms = float(key_data.get("avg_interval_ms", 0) or 0)

    if last_access_ms > 0:
        seconds_since_last_access = max(current_time_ms - last_access_ms, 0.0) / 1000.0
    else:
        seconds_since_last_access = MAX_RECENCY_SECONDS

    if avg_interval_ms <= 0 and access_count > 1 and first_access_ms > 0:
        avg_interval_ms = max(last_access_ms - first_access_ms, 0.0) / (access_count - 1)

    if access_count_day == 0:
        access_count_day = access_count
    if access_count_hour == 0 and seconds_since_last_access < 3600:
        access_count_hour = min(access_count, access_count_day)

    return build_features(
        access_count=access_count,
        seconds_since_last_access=seconds_since_last_access,
        access_count_hour=access_count_hour,
        access_count_day=access_count_day,
        avg_interval_seconds=avg_interval_ms / 1000.0,
    )
