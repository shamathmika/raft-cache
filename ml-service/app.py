#!/usr/bin/env python3
"""Prediction service for ML-based cache eviction.

Serves the RandomForest model trained by train_model.py on a Zipfian workload.
Cache nodes POST the access statistics of their resident keys and get back the
probability that each key will be requested again; the lowest scoring keys are
the eviction candidates.
"""

import logging
import os

import joblib
import numpy as np
from flask import Flask, jsonify, request
from flask_cors import CORS

from features import FEATURE_NAMES, MODEL_PATH, features_from_key_stats

app = Flask(__name__)
CORS(app)
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

MODEL_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), MODEL_PATH)


def load_model():
    if os.path.exists(MODEL_FILE):
        bundle = joblib.load(MODEL_FILE)
        logger.info("Loaded %s trained at %s (accuracy %s)",
                    bundle["metadata"]["model_type"],
                    bundle["metadata"]["trained_at"],
                    bundle["metadata"]["accuracy"])
        return bundle

    logger.warning("%s not found - training a new model", MODEL_FILE)
    from train_model import train_and_save
    return train_and_save(MODEL_FILE)


BUNDLE = load_model()
MODEL = BUNDLE["model"]
METADATA = BUNDLE["metadata"]


@app.route("/health", methods=["GET"])
def health():
    return jsonify({
        "status": "healthy",
        "model": METADATA["model_type"],
        "trainedAt": METADATA["trained_at"],
    }), 200


@app.route("/model", methods=["GET"])
def model_info():
    return jsonify({
        "features": FEATURE_NAMES,
        **METADATA,
    }), 200


@app.route("/predict", methods=["POST"])
def predict():
    try:
        payload = request.get_json(silent=True) or {}
        keys = payload.get("keys", [])
        if not keys:
            return jsonify({"error": "No keys provided"}), 400

        current_time = payload.get("currentTime") or 0
        if not current_time:
            current_time = max((k.get("last_access_ms", 0) or 0) for k in keys)

        rows = [features_from_key_stats(key_data, current_time) for key_data in keys]
        probabilities = MODEL.predict_proba(np.array(rows, dtype=np.float64))[:, 1]

        predictions = []
        for key_data, row, probability in zip(keys, rows, probabilities):
            features = dict(zip(FEATURE_NAMES, row))
            predictions.append({
                "key": key_data.get("key"),
                "probability": float(round(probability, 4)),
                "willBeAccessed": bool(probability >= 0.5),
                "debug": {
                    "accessCount": int(features["access_count"]),
                    "secSinceAccess": round(features["seconds_since_last_access"], 1),
                    "accessCountHour": int(features["access_count_hour"]),
                    "accessCountDay": int(features["access_count_day"]),
                    "avgIntervalSec": round(features["avg_interval_seconds"], 2),
                },
            })

        predictions.sort(key=lambda item: item["probability"])
        logger.info("Scored %d keys, lowest is '%s' at %.2f",
                    len(predictions), predictions[0]["key"], predictions[0]["probability"])

        return jsonify({
            "predictions": predictions,
            "evictKey": predictions[0]["key"],
            "confidence": float(round(1.0 - predictions[0]["probability"], 4)),
            "model": METADATA["model_type"],
        }), 200

    except Exception as error:
        logger.exception("Prediction failed")
        return jsonify({"error": str(error)}), 500


if __name__ == "__main__":
    port = int(os.environ.get("ML_SERVICE_PORT", 5001))
    logger.info("Starting ML service on port %d", port)
    app.run(host="0.0.0.0", port=port, debug=False)
