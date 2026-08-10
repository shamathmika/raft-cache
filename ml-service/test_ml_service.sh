#!/bin/bash
# Smoke test for the ML prediction service.

set -e

ML_URL="${ML_URL:-http://localhost:5001}"

RED='\033[0;31m'
GREEN='\033[0;32m'
NC='\033[0m'

NOW=$(python3 -c "import time; print(int(time.time() * 1000))")

echo "Testing ML service at ${ML_URL}"
echo ""

if ! curl -s -f "${ML_URL}/health" > /dev/null 2>&1; then
    echo -e "${RED}ML service is not running${NC}"
    echo "Start it with: cd ml-service && source venv/bin/activate && python app.py"
    exit 1
fi

echo "1. /health"
curl -s "${ML_URL}/health" | python3 -m json.tool
echo ""

echo "2. /model"
curl -s "${ML_URL}/model" | python3 -m json.tool
echo ""

echo "3. /predict - hot, warm and cold keys"
REQUEST=$(cat <<EOF
{
  "currentTime": ${NOW},
  "keys": [
    {"key": "hot-key",   "access_count": 50, "last_access_ms": $((NOW - 2000)),
     "first_access_ms": $((NOW - 7000)), "access_count_hour": 50, "access_count_day": 50,
     "avg_interval_ms": 100},
    {"key": "warm-key",  "access_count": 8,  "last_access_ms": $((NOW - 30000)),
     "first_access_ms": $((NOW - 600000)), "access_count_hour": 8, "access_count_day": 8,
     "avg_interval_ms": 80000},
    {"key": "cold-key",  "access_count": 1,  "last_access_ms": $((NOW - 500)),
     "first_access_ms": $((NOW - 500)), "access_count_hour": 1, "access_count_day": 1,
     "avg_interval_ms": 0}
  ]
}
EOF
)

RESPONSE=$(curl -s -X POST "${ML_URL}/predict" -H "Content-Type: application/json" -d "${REQUEST}")
echo "${RESPONSE}" | python3 -m json.tool

EVICT_KEY=$(echo "${RESPONSE}" | python3 -c "import sys, json; print(json.load(sys.stdin)['evictKey'])")
echo ""

if [ "${EVICT_KEY}" == "cold-key" ]; then
    echo -e "${GREEN}Eviction candidate is cold-key - the model ranked frequency over recency${NC}"
else
    echo -e "${RED}Unexpected eviction candidate: ${EVICT_KEY}${NC}"
    exit 1
fi
