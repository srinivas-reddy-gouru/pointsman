#!/usr/bin/env bash
# DOES THE QUICKSTART WORK ON A MACHINE THAT HAS NEVER RUN THIS?
#
# CLAUDE.md pre-commits an abort on exactly this: "Demo doesn't work on a fresh machine at Week 12
# -> delay launch 1-2 weeks (broken `docker compose up` on launch day is unrecoverable)." Nothing
# checked it. Every other harness starts from a tree that has already been built, in a shell that
# already has the variables, against images that are already pulled - which is the one situation a
# new reader is never in.
#
# So this runs docs/tutorial/README.md, step by step, as written. The commands are the DOCUMENTED
# ones; the only substitutions are the ones interactivity forces (a password on the command line
# rather than a prompt) and the clone, because the branch under test is not pushed - the reachability
# of the documented clone URL is checked separately rather than skipped.
#
# It asserts what the tutorial PROMISES, not merely that nothing crashed: readiness answers, the two
# admin calls return an id and a key, the completion comes back OpenAI-shaped, the documented response
# headers are present, the identical second request reports the cache, and the dashboard serves.
#
# COST: two small gpt-4o-mini completions, about a ten-thousandth of a dollar. It needs a real
# OPENAI_API_KEY because the tutorial does; the key is read from SECRETS_FILE and never printed.
set -uo pipefail
cd "$(dirname "$0")/.."
SRC=$(pwd)

STAMP=$(date -u +%Y%m%dT%H%M%SZ)
EVIDENCE=${EVIDENCE_DIR:-/srv/pointsman-testing/evidence/clean-install-$STAMP}
SECRETS_FILE=${SECRETS_FILE:-/srv/pointsman-testing/secrets/providers.env}
FRESH=${FRESH_DIR:-/tmp/pointsman-fresh-$STAMP}
CLONE_URL=https://github.com/srinivas-reddy-gouru/pointsman.git
ADMIN_PASS="rehearsal-$(openssl rand -hex 12)"
PASS=0; FAIL=0
mkdir -p "$EVIDENCE"
say()  { echo "$(date -u +%FT%TZ) $*" | tee -a "$EVIDENCE/status"; }
ok()   { PASS=$((PASS+1)); echo "  PASS $*" | tee -a "$EVIDENCE/status"; }
bad()  { FAIL=$((FAIL+1)); echo "  FAIL $*" | tee -a "$EVIDENCE/status"; }
check(){ if [ "$1" = 0 ]; then ok "$2"; else bad "$2${3:+ - $3}"; fi; }

compose() { docker compose --env-file docker/.env -f docker/docker-compose.yml "$@"; }

cleanup() {
  say "TEARDOWN"
  ( cd "$FRESH" 2>/dev/null && compose down -v >> "$EVIDENCE/teardown.log" 2>&1 )
  rm -rf "$FRESH"
}
trap cleanup EXIT

[ -f "$SECRETS_FILE" ] || { say "TERMINAL FAIL no secrets file at $SECRETS_FILE"; exit 1; }
# A port still held right after the previous phase tore down is a teardown finishing, not a
# competing run. In an unattended sequence an instant refusal here throws away the whole window for
# a few seconds of docker cleanup, so wait briefly first and then refuse exactly as before.
wait_for_free() {  # wait_for_free <port>...
  local port waited
  for port in "$@"; do
    waited=0
    while ss -ltn "sport = :$port" 2>/dev/null | grep -q LISTEN; do
      [ "$waited" -ge 90 ] && return 1
      [ "$waited" = 0 ] && say "  port $port is still held; waiting up to 90s for a teardown to finish"
      sleep 5; waited=$((waited + 5))
    done
    [ "$waited" -gt 0 ] && say "  port $port free after ${waited}s"
  done
  return 0
}
wait_for_free 8080 3001 || { say "TERMINAL FAIL a port is still in use after 90s"; exit 1; }

# ---- step 0: the documented clone URL, checked rather than assumed --------------------------------
say "STEP 0 the documented clone URL"
if "$SRC/scripts/anonymous-clone-check.sh" "$CLONE_URL" HEAD > "$EVIDENCE/clone-url.log" 2>&1; then
  ok "anonymous git ls-remote resolves $CLONE_URL"
else
  bad "the tutorial's clone URL does not resolve" "a new reader's first command fails"
fi

# ---- step 1: prepare the environment --------------------------------------------------------------
# A pristine tree: no target/, no out/, no node_modules, no docker/.env, nothing built. This is the
# substitution for the clone, and it is the strict version of it - a clone would also carry none of these.
say "STEP 1 prepare the environment (the tracked tree at HEAD, which is what a clone gives you)"
mkdir -p "$FRESH"
# git archive, not a filtered copy. It writes exactly the files git tracks at HEAD, which is precisely
# what `git clone` leaves in a working tree - no target, no node_modules, no docker/.env, and notably
# no gateway/.mvn/wrapper/maven-wrapper.jar, which is untracked here. A reader's build downloads that
# wrapper on first use, so excluding it is not a convenience, it is the condition under test. Guessing
# an exclude list would have got this right by luck and something else wrong silently.
git -C "$SRC" archive HEAD | tar -C "$FRESH" -xf - \
  || { say "TERMINAL FAIL pristine archive could not be created"; exit 1; }
cd "$FRESH"
[ -e docker/.env ] && { bad "the pristine tree already had docker/.env"; rm -f docker/.env; }
cp docker/.env.example docker/.env
PEPPER=$(openssl rand -hex 32)
set -a; . "$SECRETS_FILE"; set +a
# Exactly the entries the tutorial names, edited in place the way a reader would edit them.
python3 - "$PEPPER" "$ADMIN_PASS" <<'PY'
import os, re, sys
pepper, admin = sys.argv[1], sys.argv[2]
want = {"POINTSMAN_AUTH_PEPPER": pepper, "POINTSMAN_KEY_ENVIRONMENT": "test",
        "POINTSMAN_ADMIN_USERNAME": "admin", "POINTSMAN_ADMIN_PASSWORD": admin,
        "OPENAI_API_KEY": os.environ.get("OPENAI_API_KEY", ""), "ANTHROPIC_API_KEY": "dummy-key"}
lines, seen = [], set()
for line in open("docker/.env"):
    m = re.match(r"^([A-Z0-9_]+)=", line)
    if m and m.group(1) in want:
        seen.add(m.group(1)); lines.append("%s=%s\n" % (m.group(1), want[m.group(1)]))
    else:
        lines.append(line)
missing = [k for k in want if k not in seen]
open("docker/.env", "w").writelines(lines + ["%s=%s\n" % (k, want[k]) for k in missing])
print("entries the tutorial names that were NOT already in .env.example: %s" % (missing or "none"))
PY
chmod 600 docker/.env
ok "docker/.env created from the example and the six documented entries set"

# ---- step 2: start and check readiness ------------------------------------------------------------
say "STEP 2 start and check readiness (first build, images pulled)"
BUILD_START=$(date +%s)
compose up -d --build > "$EVIDENCE/compose-up.log" 2>&1
check $? "docker compose up -d --build"
compose ps > "$EVIDENCE/compose-ps.log" 2>&1
READY=""
for i in $(seq 1 120); do
  if curl --fail --show-error -s http://localhost:8080/actuator/health/readiness -o "$EVIDENCE/readiness.json" 2>/dev/null; then
    READY=$(( $(date +%s) - BUILD_START )); break
  fi
  sleep 5
done
if [ -n "$READY" ]; then
  ok "readiness answered ${READY}s after the up command ($(cat "$EVIDENCE/readiness.json"))"
else
  bad "readiness never answered within 10 minutes" "see compose-up.log and gateway.log"
  compose logs --tail=200 gateway > "$EVIDENCE/gateway.log" 2>&1
  say "TERMINAL FAIL the stack did not become ready"
  echo "$PASS passed, $FAIL failed" | tee -a "$EVIDENCE/status"
  exit 1
fi

# ---- step 3: an organization and a virtual key ----------------------------------------------------
say "STEP 3 create an organization and a virtual key"
ORG_ID=$(curl --fail-with-body --silent --show-error --user "admin:$ADMIN_PASS" \
  -H 'Content-Type: application/json' -d '{"name":"my-team"}' \
  http://localhost:8080/admin/organizations | jq -er '.id' 2>/dev/null)
check $? "POST /admin/organizations returned an id"
KEY=$(curl --fail-with-body --silent --show-error --user "admin:$ADMIN_PASS" \
  -H 'Content-Type: application/json' -d '{"label":"first-app","kind":"service"}' \
  "http://localhost:8080/admin/organizations/$ORG_ID/keys" | jq -er '.key' 2>/dev/null)
check $? "POST /admin/organizations/<id>/keys returned a key"
[ -n "${KEY:-}" ] && [ "$KEY" != "null" ] || { say "TERMINAL FAIL no virtual key"; exit 1; }

# ---- step 4: the first completion, and the repeat the tutorial tells you to try --------------------
say "STEP 4 send a completion (a real provider call, as the tutorial says)"
BODY='{"model":"gpt-4o-mini","max_tokens":64,"temperature":0,"messages":[{"role":"user","content":"Explain what an AI gateway does in one sentence."}]}'
curl --fail-with-body -s -D "$EVIDENCE/first-headers.txt" -o "$EVIDENCE/first-body.json" \
  http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' -d "$BODY"
check $? "the documented completion request succeeded"

jq -e '.choices[0].message.content and .usage.total_tokens > 0' "$EVIDENCE/first-body.json" > /dev/null 2>&1
check $? "the response is OpenAI-shaped (a message and a usage total)"

# The tutorial tells the reader to inspect these five. A documented header that is absent is a
# promise the first five minutes break.
for h in X-Request-ID X-Served-Provider X-Provider-Model X-Cache X-Cache-Semantic; do
  if grep -qi "^$h:" "$EVIDENCE/first-headers.txt"; then
    ok "$h present: $(grep -i "^$h:" "$EVIDENCE/first-headers.txt" | tr -d '\r' | cut -d' ' -f2-)"
  else
    bad "$h absent" "the tutorial tells the reader to inspect it"
  fi
done

say "STEP 4b repeat the identical request (the tutorial's cache claim)"
curl --fail-with-body -s -D "$EVIDENCE/second-headers.txt" -o "$EVIDENCE/second-body.json" \
  http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' -d "$BODY"
check $? "the repeated request succeeded"
CACHE=$(grep -i '^X-Cache:' "$EVIDENCE/second-headers.txt" | tr -d '\r' | cut -d' ' -f2- )
# The tutorial says an eligible response CAN produce HIT-L1, not that it must. Record what happened
# rather than failing on a claim the document was careful not to make.
say "  the repeated request reported X-Cache: ${CACHE:-(absent)} (the tutorial says a hit is possible, not guaranteed)"

# ---- step 5: the dashboard ------------------------------------------------------------------------
say "STEP 5 the dashboard"
CODE=$(curl -s -o "$EVIDENCE/dashboard.html" -w '%{http_code}' -m 20 http://localhost:3001/ 2>/dev/null)
if [ "$CODE" = 200 ]; then ok "localhost:3001 served the dashboard (HTTP 200)"; else bad "localhost:3001 returned $CODE"; fi

compose ps > "$EVIDENCE/compose-ps-final.log" 2>&1
say "RESULT $PASS passed, $FAIL failed"
[ "$FAIL" = 0 ] && say "TERMINAL PASS the documented quickstart works from a pristine tree" \
                || say "TERMINAL FAIL the documented quickstart has $FAIL broken step(s)"
exit "$FAIL"
