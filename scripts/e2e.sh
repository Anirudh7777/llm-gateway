#!/usr/bin/env bash
# End-to-end check: client -> llm-gateway -> real inference server.
# Start both servers first (see README), then run:  bash scripts/e2e.sh
# Override with GATEWAY_URL and GATEWAY_KEY if yours differ.
set -euo pipefail

GW="${GATEWAY_URL:-http://localhost:8080}"
KEY="${GATEWAY_KEY:-demo-key-change-me}"

echo "== 1. a request with no API key is rejected"
code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GW/v1/completions" \
  -H 'Content-Type: application/json' -d '{"prompt":"hi"}')
[ "$code" = "401" ] || { echo "FAIL: expected 401, got $code"; exit 1; }
echo "ok: got 401"

echo
echo "== 2. a normal completion"
out=$(curl -sf "$GW/v1/completions" -H "X-API-Key: $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"prompt": "Once upon a time", "max_tokens": 20}')
echo "$out"
python3 - "$out" <<'PY'
import json, sys
d = json.loads(sys.argv[1])
n = d["usage"]["completion_tokens"]
assert 1 <= n <= 20, f"unexpected completion_tokens {n}"
print(f"ok: {n} tokens generated, first token {d['timing_ms']['first_token']} ms")
PY

echo
echo "== 3. a streamed completion"
stream=$(curl -sfN "$GW/v1/completions" -H "X-API-Key: $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"prompt": "Once upon a time", "max_tokens": 20, "stream": true}')
printf '%s\n' "$stream" | head -6
echo "..."
events=$(printf '%s\n' "$stream" | grep -c '^data:' || true)
[ "$events" -ge 3 ] || { echo "FAIL: expected several events, got $events"; exit 1; }
printf '%s\n' "$stream" | grep -Eq '^data: *\[DONE\]' || { echo "FAIL: stream did not end with [DONE]"; exit 1; }
echo "ok: $events events, ended with [DONE]"

echo
echo "== 4. the gateway counted both requests"
for i in 1 2 3 4 5 6 7 8 9 10; do
  usage=$(curl -sf "$GW/v1/usage" -H "X-API-Key: $KEY")
  python3 - "$usage" <<'PY' && break || sleep 1
import json, sys
u = json.loads(sys.argv[1])
assert u["requests"] >= 2 and u["completionTokens"] > 0 and u["errors"] == 0, u
PY
done
echo "$usage"
python3 - "$usage" <<'PY'
import json, sys
u = json.loads(sys.argv[1])
assert u["requests"] >= 2 and u["completionTokens"] > 0 and u["errors"] == 0, u
print(f"ok: {u['requests']} requests, {u['completionTokens']} completion tokens, {u['errors']} errors")
PY

echo
echo "ALL CHECKS PASSED"
