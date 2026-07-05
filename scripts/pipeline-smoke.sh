#!/usr/bin/env bash
# Pipeline Spine ① smoke — a REAL gateway boot (H2 test profile, no mocks inside the JVM), a
# real HTTP provider stub, identity + registry seeded through the real admin API, and the
# resolution/enforcement contract exercised end-to-end with curl. Exits non-zero on the first
# contract violation. (Phase 3(b) of the Spine ① slice.)
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STUB_PORT=9911
GW_PORT=8099
ADMIN_USER=smoke-admin
ADMIN_PASS=smoke-pass-123
STUB_PID=""
GW_PID=""
FAILURES=0

say()  { printf '%s\n' "$*"; }
pass() { say "PASS  $*"; }
fail() { say "FAIL  $*"; FAILURES=$((FAILURES + 1)); }

cleanup() {
  [ -n "$GW_PID" ] && kill "$GW_PID" 2>/dev/null
  [ -n "$STUB_PID" ] && kill "$STUB_PID" 2>/dev/null
  wait 2>/dev/null
}
trap cleanup EXIT

# ── 1. Provider stub: OpenAI wire shape, echoes the REQUEST body's model ─────────────────────
python3 - "$STUB_PORT" <<'PYEOF' &
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

class Echo(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"   # keep-alive; HTTP/1.0 close-before-read breaks Spring's client

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0)) or 0) or b"{}")
        model = body.get("model", "?")
        out = json.dumps({
            "id": "smoke-1", "object": "chat.completion", "model": model,
            "choices": [{"index": 0, "message": {"role": "assistant", "content": "smoke"},
                         "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 2, "completion_tokens": 1, "total_tokens": 3}}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *args):
        pass

ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Echo).serve_forever()
PYEOF
STUB_PID=$!
say "provider stub on :$STUB_PORT (pid $STUB_PID)"

# ── 2. Boot the gateway (test profile: H2, Redis off) against the stub ───────────────────────
export JAVA_HOME="${JAVA_HOME:-$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home}"
export ILLG_ADMIN_USERNAME="$ADMIN_USER"
export ILLG_ADMIN_PASSWORD="$ADMIN_PASS"
export SPRING_APPLICATION_JSON=$(cat <<JSON
{"server.port": $GW_PORT,
 "spring.ai.openai.base-url": "http://127.0.0.1:$STUB_PORT",
 "spring.ai.anthropic.base-url": "http://127.0.0.1:$STUB_PORT",
 "spring.ai.ollama.base-url": "http://127.0.0.1:$STUB_PORT"}
JSON
)
( cd "$ROOT/gateway" && ./mvnw -q spring-boot:test-run -Dspring-boot.run.profiles=test \
    > /tmp/pipeline-smoke-gateway.log 2>&1 ) &
GW_PID=$!
say "gateway booting on :$GW_PORT (pid $GW_PID, log /tmp/pipeline-smoke-gateway.log)"
for i in $(seq 1 120); do
  if curl -sf "http://127.0.0.1:$GW_PORT/actuator/health" | grep -q '"UP"'; then break; fi
  if ! kill -0 "$GW_PID" 2>/dev/null; then say "gateway process died — log tail:"; tail -30 /tmp/pipeline-smoke-gateway.log; exit 1; fi
  sleep 1
  [ "$i" = 120 ] && { say "gateway never became healthy"; exit 1; }
done
say "gateway healthy"

BASE="http://127.0.0.1:$GW_PORT"
AUTH="$ADMIN_USER:$ADMIN_PASS"

admin() { # METHOD PATH JSON
  curl -s -u "$AUTH" -X "$1" "$BASE$2" -H 'Content-Type: application/json' ${3:+-d "$3"}
}

# ── 3. Seed: provider, six models (mixed lifecycles/capabilities), two orgs, four keys ───────
admin POST /admin/registry/providers '{"name":"openai","adapter_type":"openai","base_url":"http://127.0.0.1:'"$STUB_PORT"'","enabled":true}' >/dev/null
admin POST /admin/registry/models '{"providerName":"openai","modelId":"m-alpha","aliases":["alpha-nick"],"inputPer1k":0.001,"outputPer1k":0.002,"contextWindow":128000,"enabled":true,"capabilities":{}}' >/dev/null
admin POST /admin/registry/models '{"providerName":"openai","modelId":"m-alpha-vision","inputPer1k":0.005,"outputPer1k":0.01,"contextWindow":128000,"enabled":true,"capabilities":{"input_modalities":["text","image"]}}' >/dev/null
admin POST /admin/registry/models '{"providerName":"openai","modelId":"m-base","inputPer1k":0.002,"outputPer1k":0.004,"contextWindow":64000,"enabled":true,"capabilities":{}}' >/dev/null
admin POST /admin/registry/models '{"providerName":"openai","modelId":"m-old","inputPer1k":0.001,"outputPer1k":0.001,"contextWindow":32000,"enabled":true,"capabilities":{},"lifecycle":"RETIRED","successorModel":"m-alpha"}' >/dev/null
admin POST /admin/registry/models '{"providerName":"openai","modelId":"m-dead","inputPer1k":0.001,"outputPer1k":0.001,"contextWindow":32000,"enabled":true,"capabilities":{},"lifecycle":"RETIRED","noSuccessorAck":true}' >/dev/null
admin POST /admin/registry/models '{"providerName":"openai","modelId":"m-outside","inputPer1k":0.001,"outputPer1k":0.001,"contextWindow":32000,"enabled":true,"capabilities":{}}' >/dev/null

ORG_ID=$(admin POST /admin/organizations '{"name":"smoke-org"}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
admin PUT "/admin/allow-policy/org/$ORG_ID" '{"allow_policy":"EXPLICIT","allowed_models":["m-alpha","m-alpha-vision","m-base","m-old"]}' >/dev/null
KEY=$(admin POST "/admin/organizations/$ORG_ID/keys" '{"label":"smoke-key"}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
KEY_TEXT=$(admin POST "/admin/organizations/$ORG_ID/keys" '{"label":"text-only","allowed_models":["m-base"]}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
KEY_DEF=$(admin POST "/admin/organizations/$ORG_ID/keys" '{"label":"with-default","default_model":"m-base"}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')

ORG2_ID=$(admin POST /admin/organizations '{"name":"smoke-org-retired"}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
admin PUT "/admin/allow-policy/org/$ORG2_ID" '{"allow_policy":"EXPLICIT","allowed_models":["m-dead"]}' >/dev/null
KEY_RETIRED=$(admin POST "/admin/organizations/$ORG2_ID/keys" '{"label":"all-retired"}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')

say "seeded: org=$ORG_ID org2=$ORG2_ID keys issued"
say ""

HDRS=/tmp/pipeline-smoke-headers.txt
BODY=/tmp/pipeline-smoke-body.json

chat() { # BEARER MODEL_JSON_FRAGMENT CONTENT
  curl -s -D "$HDRS" -o "$BODY" -w '%{http_code}' "$BASE/v1/chat/completions" \
    -H "Authorization: Bearer $1" -H 'Content-Type: application/json' \
    -d "{$2\"messages\":[{\"role\":\"user\",\"content\":$3}]}"
}
body_model() { python3 -c 'import json,sys; print(json.load(open("'"$BODY"'")).get("model",""))'; }
body_code()  { python3 -c 'import json,sys; print(json.load(open("'"$BODY"'")).get("error",{}).get("code",""))'; }
header()     { awk -v h="$1" 'BEGIN{IGNORECASE=1} tolower($1)==tolower(h)":"{sub(/^[^:]*: */,""); printf "%s", $0}' "$HDRS" | tr -d '\r'; }

# ── 4. The scenarios ──────────────────────────────────────────────────────────────────────────
# S1 exact name → served as-is, no resolution disclosure
CODE=$(chat "$KEY" '"model":"m-alpha",' '"S1 exact"')
[ "$CODE" = 200 ] && [ "$(body_model)" = "m-alpha" ] && [ -z "$(header X-Model-Resolution)" ] \
  && [ "$(header X-Requested-Model)" = "m-alpha" ] \
  && pass "S1 exact: 200, body=m-alpha, no X-Model-Resolution" \
  || fail "S1 exact (code=$CODE body=$(body_model) res='$(header X-Model-Resolution)')"

# S2 alias → canonical serves, disclosed
CODE=$(chat "$KEY" '"model":"alpha-nick",' '"S2 alias"')
[ "$CODE" = 200 ] && [ "$(body_model)" = "m-alpha" ] && [ "$(header X-Model-Resolution)" = "alias" ] \
  && echo "$(header X-Resolved-Model)" | grep -q 'm-alpha' \
  && pass "S2 alias: 200, body=m-alpha, X-Model-Resolution=alias, X-Resolved-Model='$(header X-Resolved-Model)'" \
  || fail "S2 alias (code=$CODE body=$(body_model) res='$(header X-Model-Resolution)')"

# S3 version-suffix typo of an ALLOWED base → prefix rung serves the base
CODE=$(chat "$KEY" '"model":"m-base-9.9",' '"S3 prefix allowed"')
[ "$CODE" = 200 ] && [ "$(body_model)" = "m-base" ] && [ "$(header X-Model-Resolution)" = "prefix" ] \
  && pass "S3 prefix-typo-allowed: 200, body=m-base, X-Model-Resolution=prefix" \
  || fail "S3 prefix-typo-allowed (code=$CODE body=$(body_model) res='$(header X-Model-Resolution)')"

# S4 version-suffix typo of a DISALLOWED base → catalog evidence ⇒ 403, never a serve
CODE=$(chat "$KEY" '"model":"m-outside-9.9",' '"S4 prefix disallowed"')
[ "$CODE" = 403 ] && [ "$(body_code)" = "model_not_allowed" ] \
  && pass "S4 prefix-typo-disallowed: 403 model_not_allowed" \
  || fail "S4 prefix-typo-disallowed (code=$CODE err=$(body_code))"

# S5 valid catalog model outside A* → 403 with disclosure of the requested name
CODE=$(chat "$KEY" '"model":"m-outside",' '"S5 denied"')
[ "$CODE" = 403 ] && [ "$(body_code)" = "model_not_allowed" ] \
  && [ "$(header X-Requested-Model)" = "m-outside" ] \
  && pass "S5 valid-but-disallowed: 403 model_not_allowed, X-Requested-Model present" \
  || fail "S5 valid-but-disallowed (code=$CODE err=$(body_code) req='$(header X-Requested-Model)')"

# S6 garbage name → NEVER 400 while E(r) has members: fallback serve, disclosed
CODE=$(chat "$KEY" '"model":"zz-total-garbage",' '"S6 garbage"')
[ "$CODE" = 200 ] && echo "$(header X-Model-Resolution)" | grep -q 'fallback' \
  && pass "S6 garbage-fallback: 200, X-Model-Resolution='$(header X-Model-Resolution)', served=$(body_model)" \
  || fail "S6 garbage-fallback (code=$CODE res='$(header X-Model-Resolution)')"

# S7 blank model → serves
CODE=$(chat "$KEY" '' '"S7 blank"')
[ "$CODE" = 200 ] && pass "S7 blank: 200, served=$(body_model)" || fail "S7 blank (code=$CODE)"

# S8 blank + image on a key whose DEFAULT is text-only → default skipped, vision model serves
CODE=$(chat "$KEY_DEF" '' '[{"type":"text","text":"S8"},{"type":"image_url","image_url":{"url":"https://x/i.png"}}]')
[ "$CODE" = 200 ] && [ "$(body_model)" = "m-alpha-vision" ] \
  && pass "S8 blank+image skips incapable default: 200, served=m-alpha-vision" \
  || fail "S8 blank+image default-skip (code=$CODE served=$(body_model))"

# S9 image on a text-only allow-list → E(r)=∅ ⇒ 400 no_capable_model_allowed + missing capability
CODE=$(chat "$KEY_TEXT" '"model":"m-base",' '[{"type":"text","text":"S9"},{"type":"image_url","image_url":{"url":"https://x/i.png"}}]')
[ "$CODE" = 400 ] && [ "$(body_code)" = "no_capable_model_allowed" ] \
  && echo "$(header X-Missing-Capability)" | grep -qi 'image' \
  && pass "S9 image-to-text-only: 400 no_capable_model_allowed, X-Missing-Capability='$(header X-Missing-Capability)'" \
  || fail "S9 image-to-text-only (code=$CODE err=$(body_code) missing='$(header X-Missing-Capability)')"

# S10 retired name with successor → successor serves, ASCII disclosure
CODE=$(chat "$KEY" '"model":"m-old",' '"S10 retired"')
[ "$CODE" = 200 ] && [ "$(body_model)" = "m-alpha" ] \
  && [ "$(header X-Model-Resolution)" = "retired->successor" ] \
  && pass "S10 retired-successor: 200, body=m-alpha, X-Model-Resolution=retired->successor" \
  || fail "S10 retired-successor (code=$CODE body=$(body_model) res='$(header X-Model-Resolution)')"

# S11 allow-list entirely RETIRED without successors → A*=∅ ⇒ 403, zero serves
CODE=$(chat "$KEY_RETIRED" '"model":"m-dead",' '"S11 all retired"')
[ "$CODE" = 403 ] && pass "S11 all-retired allow-list: 403 (A* exhausted)" \
  || fail "S11 all-retired (code=$CODE err=$(body_code))"

# S12 GET /v1/models lists exactly A* (+ usable aliases), never the wider catalog
MODELS=$(curl -s "$BASE/v1/models" -H "Authorization: Bearer $KEY" \
  | python3 -c 'import json,sys; print(" ".join(sorted(m["id"] for m in json.load(sys.stdin)["data"])))')
echo "$MODELS" | grep -q 'm-alpha' && echo "$MODELS" | grep -q 'm-alpha-vision' \
  && echo "$MODELS" | grep -q 'm-base' && echo "$MODELS" | grep -q 'alpha-nick' \
  && ! echo "$MODELS" | grep -q 'm-outside' && ! echo "$MODELS" | grep -q 'm-dead' \
  && ! echo "$MODELS" | grep -qw 'm-old' \
  && pass "S12 GET /v1/models = A* exactly: [$MODELS]" \
  || fail "S12 GET /v1/models (got: [$MODELS])"

# S13 lookup outside A* is a 404 (discovery never leaks the catalog)
CODE=$(curl -s -o "$BODY" -w '%{http_code}' "$BASE/v1/models/m-outside" -H "Authorization: Bearer $KEY")
[ "$CODE" = 404 ] && pass "S13 GET /v1/models/m-outside: 404 (no catalog leak)" \
  || fail "S13 model lookup leak (code=$CODE)"

say ""
if [ "$FAILURES" -gt 0 ]; then
  say "SMOKE RESULT: $FAILURES scenario(s) FAILED"
  exit 1
fi
say "SMOKE RESULT: all 13 scenarios passed"
