import axios from 'axios'

export const ML_SERVICE_URL = 'http://localhost:5001'

/**
 * Turn one entry of /cache/access-stats into the feature payload the model
 * expects. Keep this in sync with ml-service/features.py.
 */
export function toKeyFeatures(stat) {
  const timestamps = stat.recentTimestamps || []
  const avgIntervalMs = timestamps.length > 1
    ? (timestamps[timestamps.length - 1] - timestamps[0]) / (timestamps.length - 1)
    : 0

  return {
    key: stat.key,
    access_count: stat.totalAccessCount,
    last_access_ms: stat.lastAccessTime,
    first_access_ms: timestamps.length > 0 ? timestamps[0] : 0,
    access_count_hour: stat.accessCountHour,
    access_count_day: stat.accessCountDay,
    avg_interval_ms: avgIntervalMs
  }
}

/**
 * Score keys with the RandomForest model, lowest reuse probability first.
 */
export async function fetchPredictions(stats, currentTime = Date.now()) {
  if (!stats || stats.length === 0) return []

  const response = await axios.post(`${ML_SERVICE_URL}/predict`, {
    keys: stats.map(toKeyFeatures),
    currentTime
  })

  return [...response.data.predictions].sort((a, b) => a.probability - b.probability)
}

export async function fetchModelInfo() {
  const response = await axios.get(`${ML_SERVICE_URL}/model`)
  return response.data
}
