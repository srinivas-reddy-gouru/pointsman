#!/usr/bin/env bash
# Onboard Grok (x.ai) and Kimi (Moonshot) as provider ROWS - no code, no deploy.
#
# Flow per vendor: create DISABLED -> bind a model -> probe (a real 1-token call) -> enable.
# The probe is advisory: it either confirms the base URL and credential work, or names what
# is wrong before any traffic reaches the row.
#
# Requires: the gateway up, and XAI_API_KEY / MOONSHOT_API_KEY present in the GATEWAY's
# environment (docker/.env), not just your shell. The row stores a REFERENCE (env:NAME);
# the secret never enters the database.
#
# Usage:  ADMIN_PASS=your-password ./onboard-grok-kimi.sh
#
# 2026-08-31 revision, against the registry contract at HEAD:
#   - routing_patterns is GONE from the model payloads. The field was retired (V41) and the
#     door now refuses a payload that carries it rather than silently dropping it.
#   - The quirk profiles are the MEASURED ones from the live rows, not the empty guesses the
#     first version shipped: Grok excludes reasoning tokens from completion_tokens (a 41
#     percent cost undercount without the fold, measured 194/1/334) and both vendors need
#     stream_options asked for or streamed responses ledger zero tokens. Kimi clamps
#     temperature and speaks the reasoning_content dialect.
#   - Base URLs match the rows that actually serve traffic: no /v1 suffix - the adapter
#     appends the standard paths.
#   - Prompt-cache READ rates are declared (cache_read_per1k) so cached tokens stop being
#     priced at the full input rate by the overstating fallback. Rates below are the vendors'
#     published cache-hit prices as of 2026-08; CHECK CURRENT RATES before trusting cost
#     figures from these rows. cache_write is left undeclared: neither vendor bills a write
#     premium, and undeclared overstates rather than understates if that ever changes.

set -uo pipefail   # deliberately NOT -e: one vendor failing should not abort the other

GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
ADMIN_USER=${ADMIN_USER:-admin}
ADMIN_PASS=${ADMIN_PASS:-change-me-now}
API="$GATEWAY_URL/admin/registry"
AUTH="-u ${ADMIN_USER}:${ADMIN_PASS}"

say() { printf '\n=== %s ===\n' "$1"; }

# onboard <name> <provider-json-disabled> <provider-json-enabled> <model-json...>
onboard() {
  local name="$1" disabled="$2" enabled="$3"; shift 3

  say "creating $name (disabled)"
  local created
  created=$(curl -s -X POST "$API/providers" $AUTH \
              -H "Content-Type: application/json" -d "$disabled")
  echo "$created" | jq . 2>/dev/null || { echo "FAILED: $created"; return 1; }

  local id
  id=$(echo "$created" | jq -r .id)
  if [ -z "$id" ] || [ "$id" = "null" ]; then
    echo "no provider id came back - stopping $name"
    return 1
  fi
  echo "provider id: $id"

  local m
  for m in "$@"; do
    say "binding model for $name"
    curl -s -X POST "$API/models" $AUTH \
      -H "Content-Type: application/json" -d "$m" \
      | jq '{model_id, provider_name, enabled, cache_read_per1k}' 2>/dev/null || echo "model create failed"
  done

  say "probing $name (a real 1-token call)"
  local probe
  probe=$(curl -s -X POST "$API/providers/$id/probe" $AUTH)
  echo "$probe" | jq '{name, probe_status, probe_at, credential_resolves}' 2>/dev/null \
    || { echo "probe failed: $probe"; return 1; }

  local status
  status=$(echo "$probe" | jq -r .probe_status)
  if [ "$status" != "ok" ]; then
    echo "probe status is '$status', NOT enabling $name."
    echo "The row exists and is disabled. Fix the base_url, the credential, or the model name,"
    echo "then re-probe and enable by hand. A failing probe is information, not a reason to force."
    return 1
  fi

  say "enabling $name"
  curl -s -X PUT "$API/providers/$id" $AUTH \
    -H "Content-Type: application/json" -d "$enabled" \
    | jq '{name, enabled, credential_resolves, probe_status}'
}

# -- Grok (x.ai) -------------------------------------------------------------
# OpenAI-compatible with two measured quirks. Model name is grok-4.3: that is what the
# provider actually served when 'grok-4' was requested, and a row should name the concrete
# model rather than the vendor's moving alias.
onboard grok \
  '{"name":"grok","adapter_type":"openai_compatible",
    "base_url":"https://api.x.ai","credential_ref":"env:XAI_API_KEY",
    "quirks":{"reasoningTokens":"excluded_from_completion","streamUsage":"stream_options"},
    "timeout_ms":60000,"enabled":false}' \
  '{"name":"grok","adapter_type":"openai_compatible",
    "base_url":"https://api.x.ai","credential_ref":"env:XAI_API_KEY",
    "quirks":{"reasoningTokens":"excluded_from_completion","streamUsage":"stream_options"},
    "timeout_ms":60000,"enabled":true}' \
  '{"provider_name":"grok","model_id":"grok-4.3",
    "input_per1k":0.003,"output_per1k":0.015,"cache_read_per1k":0.00075,
    "enabled":true}'

# -- Kimi (Moonshot) ---------------------------------------------------------
# OpenAI-compatible; reasoning_content dialect like DeepSeek, plus the measured temperature
# clamp. kimi-k2.6 is the model that answered directly; the account also lists
# kimi-k2.7-code, kimi-k2.7-code-highspeed and kimi-k3 (1M context).
onboard kimi \
  '{"name":"kimi","adapter_type":"openai_compatible",
    "base_url":"https://api.moonshot.ai","credential_ref":"env:MOONSHOT_API_KEY",
    "quirks":{"reasoningField":"reasoning_content","streamUsage":"stream_options",
              "temperatureClamp":[1.0,1.0]},
    "timeout_ms":60000,"enabled":false}' \
  '{"name":"kimi","adapter_type":"openai_compatible",
    "base_url":"https://api.moonshot.ai","credential_ref":"env:MOONSHOT_API_KEY",
    "quirks":{"reasoningField":"reasoning_content","streamUsage":"stream_options",
              "temperatureClamp":[1.0,1.0]},
    "timeout_ms":60000,"enabled":true}' \
  '{"provider_name":"kimi","model_id":"kimi-k2.6",
    "input_per1k":0.0006,"output_per1k":0.0025,"cache_read_per1k":0.00015,
    "enabled":true}'

say "done"
echo "Catalogue now:"
curl -s "$API/providers" $AUTH | jq '[.[] | {name, enabled, probe_status}]'
echo
echo "Try, with a virtual key:"
echo "  curl -s -i $GATEWAY_URL/v1/chat/completions \\"
echo "    -H \"Authorization: Bearer \$KEY\" -H 'Content-Type: application/json' \\"
echo "    -d '{\"model\":\"grok-4.3\",\"messages\":[{\"role\":\"user\",\"content\":\"say ok\"}]}'"
