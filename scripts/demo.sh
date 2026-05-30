#!/usr/bin/env bash
# 90-second demo script used to record the launch video.
# Shows: docker compose up → seed tenants → mixed traffic → bandit convergence → budget exhaustion

set -euo pipefail
GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
VIRTUAL_KEY_A=${VIRTUAL_KEY_A:-sk-demo-team-a}

echo "=== Intelligent LLM Gateway Demo ==="

echo "1. Health check"
curl -s "$GATEWAY_URL/actuator/health" | jq .status

echo "2. Send 5 chat requests (mixed task types)"
for i in 1 2 3 4 5; do
  curl -s -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $VIRTUAL_KEY_A" \
    -d "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"Request $i: summarize the concept of Thompson sampling\"}]}" \
    | jq -r '.choices[0].message.content' | head -1
done

echo "3. Check policy service arm probabilities"
curl -s http://localhost:8081/policy/arms 2>/dev/null || echo "(policy service not yet implemented — Week 8)"

echo "Done."
