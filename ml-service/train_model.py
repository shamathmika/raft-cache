#!/usr/bin/env python3
"""Train the RandomForest cache eviction model on a Zipfian synthetic workload.

Run `python train_model.py` to regenerate cache_eviction_model.pkl.
"""

import datetime
import time

import joblib
import numpy as np
from sklearn.ensemble import RandomForestClassifier
from sklearn.metrics import (accuracy_score, classification_report,
                             confusion_matrix, roc_auc_score)
from sklearn.model_selection import train_test_split

from features import FEATURE_NAMES, MODEL_PATH
from workload import build_dataset, training_configs

RANDOM_SEED = 42

# The case LRU gets wrong: a key touched once a moment ago must rank below a
# frequently used key that has been idle for longer.
RANKING_CHECK = [
    ("frequent, idle 2.0s  (51 accesses)", dict(access_count=51, seconds_since_last_access=2.0,
                                                access_count_hour=51, access_count_day=51,
                                                avg_interval_seconds=0.1)),
    ("moderate, idle 1.5s  (21 accesses)", dict(access_count=21, seconds_since_last_access=1.5,
                                                access_count_hour=21, access_count_day=21,
                                                avg_interval_seconds=0.2)),
    ("rare, idle 0.2s      (2 accesses)", dict(access_count=2, seconds_since_last_access=0.2,
                                               access_count_hour=2, access_count_day=2,
                                               avg_interval_seconds=4.0)),
]


def generate_training_data():
    rng = np.random.default_rng(RANDOM_SEED)
    feature_blocks = []
    label_blocks = []

    for config in training_configs():
        started = time.time()
        features, labels = build_dataset(config, rng)
        feature_blocks.append(features)
        label_blocks.append(labels)
        print(f"  zipf s={config.zipf_s:.1f}  keys={config.n_keys:>4}  "
              f"{config.requests_per_second:>5.1f} req/s  ->  {len(labels):>6} rows  "
              f"({labels.mean() * 100:.1f}% reused, {time.time() - started:.1f}s)")

    return np.vstack(feature_blocks), np.concatenate(label_blocks)


def baseline_auc(features, labels, column, higher_is_better):
    scores = features[:, FEATURE_NAMES.index(column)]
    return roc_auc_score(labels, scores if higher_is_better else -scores)


def train(features, labels):
    x_train, x_test, y_train, y_test = train_test_split(
        features, labels, test_size=0.2, random_state=RANDOM_SEED, stratify=labels)

    model = RandomForestClassifier(
        n_estimators=200,
        max_depth=12,
        min_samples_leaf=10,
        class_weight="balanced",
        random_state=RANDOM_SEED,
        n_jobs=-1,
    )
    model.fit(x_train, y_train)

    predictions = model.predict(x_test)
    probabilities = model.predict_proba(x_test)[:, 1]

    accuracy = accuracy_score(y_test, predictions)
    auc = roc_auc_score(y_test, probabilities)

    print(f"\nTrain rows: {len(y_train)}   Test rows: {len(y_test)}")
    print(f"Accuracy: {accuracy:.4f}")
    print(f"ROC AUC : {auc:.4f}\n")
    print(classification_report(y_test, predictions, target_names=["Not reused", "Reused"]))
    print("Confusion matrix:")
    print(confusion_matrix(y_test, predictions))

    print("\nFeature importance:")
    for name, importance in sorted(zip(FEATURE_NAMES, model.feature_importances_),
                                   key=lambda pair: -pair[1]):
        print(f"  {name:28s} {importance:.4f}")

    lru_auc = baseline_auc(x_test, y_test, "seconds_since_last_access", higher_is_better=False)
    lfu_auc = baseline_auc(x_test, y_test, "access_count", higher_is_better=True)
    print("\nRanking quality against single-signal baselines (ROC AUC):")
    print(f"  LRU  (recency only)   {lru_auc:.4f}")
    print(f"  LFU  (frequency only) {lfu_auc:.4f}")
    print(f"  RandomForest          {auc:.4f}")

    return model, {
        "accuracy": round(float(accuracy), 4),
        "roc_auc": round(float(auc), 4),
        "lru_baseline_auc": round(float(lru_auc), 4),
        "lfu_baseline_auc": round(float(lfu_auc), 4),
        "feature_importance": {name: round(float(value), 4)
                               for name, value in zip(FEATURE_NAMES, model.feature_importances_)},
    }


def check_ranking(model):
    """Verify the model ranks frequency above recency on the LRU failure case."""
    from features import build_features

    rows = [build_features(**values) for _, values in RANKING_CHECK]
    probabilities = model.predict_proba(np.array(rows))[:, 1]

    print("\nRanking check:")
    for (label, _), probability in zip(RANKING_CHECK, probabilities):
        print(f"  {label:38s} p(reuse) = {probability:.3f}")

    ranks_correct = probabilities[0] > probabilities[1] > probabilities[2]
    print("  result:", "frequency outranks recency" if ranks_correct else "UNEXPECTED ORDER")
    return bool(ranks_correct)


def train_and_save(model_path=MODEL_PATH):
    print("Generating Zipfian workload traces...")
    features, labels = generate_training_data()
    print(f"\nTotal rows: {len(labels)}   reused: {labels.mean() * 100:.1f}%")

    model, metrics = train(features, labels)
    ranking_ok = check_ranking(model)

    bundle = {
        "model": model,
        "feature_names": FEATURE_NAMES,
        "metadata": {
            "model_type": "RandomForestClassifier",
            "n_estimators": model.n_estimators,
            "max_depth": model.max_depth,
            "trained_at": datetime.datetime.now().isoformat(timespec="seconds"),
            "training_rows": int(len(labels)),
            "workload": "zipfian synthetic trace with popularity churn and one-hit wonders",
            "label": "key requested again within the reuse horizon",
            "ranking_check_passed": ranking_ok,
            **metrics,
        },
    }
    joblib.dump(bundle, model_path)
    print(f"\nSaved model to {model_path}")
    return bundle


if __name__ == "__main__":
    train_and_save()
