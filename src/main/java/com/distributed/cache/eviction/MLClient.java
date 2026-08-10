package com.distributed.cache.eviction;

import com.distributed.cache.store.AccessStats;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Talks to the Python ML service that scores cache keys with the RandomForest
 * model trained on a Zipfian workload.
 *
 * The service URL can be overridden with the ml.service.url system property or
 * the ML_SERVICE_URL environment variable.
 */
public class MLClient {
    private static final Logger logger = LoggerFactory.getLogger(MLClient.class);
    private static final String DEFAULT_ML_SERVICE_URL = "http://localhost:5001";
    private static final int TIMEOUT_SECONDS = 5;
    private static final long HEALTH_CACHE_MS = 5000;

    private final String mlServiceUrl;
    private final HttpClient httpClient;
    private final Gson gson;

    private volatile long lastHealthCheckMs = 0;
    private volatile boolean healthy = false;

    public MLClient() {
        this(resolveServiceUrl());
    }

    public MLClient(String mlServiceUrl) {
        this.mlServiceUrl = mlServiceUrl;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .build();
        this.gson = new Gson();
        logger.info("MLClient targeting {}", mlServiceUrl);
    }

    private static String resolveServiceUrl() {
        String url = System.getProperty("ml.service.url");
        if (url == null || url.isBlank()) {
            url = System.getenv("ML_SERVICE_URL");
        }
        return (url == null || url.isBlank()) ? DEFAULT_ML_SERVICE_URL : url;
    }

    /**
     * Score the given keys. Returns an empty list if the service cannot answer,
     * which callers treat as a signal to fall back to LRU.
     */
    public List<MLPrediction> getPredictions(Map<String, AccessStats> accessStatsMap) {
        List<MLPrediction> predictions = new ArrayList<>();
        long now = System.currentTimeMillis();

        try {
            JsonArray keysArray = new JsonArray();
            for (Map.Entry<String, AccessStats> entry : accessStatsMap.entrySet()) {
                keysArray.add(toKeyFeatures(entry.getKey(), entry.getValue()));
            }

            JsonObject requestBody = new JsonObject();
            requestBody.add("keys", keysArray);
            requestBody.addProperty("currentTime", now);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/predict"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(requestBody)))
                    .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                logger.error("ML service returned status {}: {}", response.statusCode(), response.body());
                return predictions;
            }

            JsonObject responseJson = gson.fromJson(response.body(), JsonObject.class);
            JsonArray predictionsArray = responseJson.getAsJsonArray("predictions");
            for (int i = 0; i < predictionsArray.size(); i++) {
                JsonObject prediction = predictionsArray.get(i).getAsJsonObject();
                predictions.add(new MLPrediction(
                        prediction.get("key").getAsString(),
                        prediction.get("probability").getAsDouble(),
                        prediction.get("willBeAccessed").getAsBoolean()));
            }

            logger.debug("Received {} predictions from ML service", predictions.size());

        } catch (Exception e) {
            logger.error("Failed to get ML predictions", e);
        }

        return predictions;
    }

    private JsonObject toKeyFeatures(String key, AccessStats stats) {
        List<Long> timestamps = stats.getAccessTimestamps();

        double avgIntervalMs = 0.0;
        if (timestamps.size() > 1) {
            long span = timestamps.get(timestamps.size() - 1) - timestamps.get(0);
            avgIntervalMs = (double) span / (timestamps.size() - 1);
        }

        JsonObject keyData = new JsonObject();
        keyData.addProperty("key", key);
        keyData.addProperty("access_count", stats.getTotalAccessCount());
        keyData.addProperty("last_access_ms", stats.getLastAccessTime());
        keyData.addProperty("first_access_ms", timestamps.isEmpty() ? 0 : timestamps.get(0));
        keyData.addProperty("access_count_hour", stats.getAccessCountHour());
        keyData.addProperty("access_count_day", stats.getAccessCountDay());
        keyData.addProperty("avg_interval_ms", avgIntervalMs);
        return keyData;
    }

    /**
     * Model metadata for the /stats API, or null when the service is down.
     */
    public Map<String, Object> getModelInfo() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/model"))
                    .GET()
                    .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return gson.fromJson(response.body(), new TypeToken<Map<String, Object>>() {
                }.getType());
            }
        } catch (Exception e) {
            logger.debug("Model info unavailable: {}", e.getMessage());
        }
        return null;
    }

    /**
     * Health of the ML service, cached briefly so eviction does not pay for an
     * HTTP round trip on every call.
     */
    public boolean isAvailable() {
        long now = System.currentTimeMillis();
        if (now - lastHealthCheckMs < HEALTH_CACHE_MS) {
            return healthy;
        }

        boolean reachable = false;
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/health"))
                    .GET()
                    .timeout(Duration.ofSeconds(2))
                    .build();
            reachable = httpClient.send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) {
            logger.debug("ML service not available: {}", e.getMessage());
        }

        healthy = reachable;
        lastHealthCheckMs = now;
        return reachable;
    }

    public String getServiceUrl() {
        return mlServiceUrl;
    }
}
