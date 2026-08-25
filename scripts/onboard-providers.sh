#!/usr/bin/env bash
# Onboard the four launch vendors — DeepSeek, Grok (x.ai), Groq, Gemini (OpenAI-compat) — as
# providers ROWS (registry Phase 2): no code, no deploy. Each vendor is a POST with a base_url,
# an env credential REFERENCE (the secret itself stays in your environment), and its quirk flags.
#
# Flow per vendor: create DISABLED → bind a model → 1-token probe → enable (PUT). The probe is
# advisory — if you know better than it, enable anyway (force-enable is just… enable).
#
# Requires: the gateway up, admin credentials in POINTSMAN_ADMIN_USERNAME / POINTSMAN_ADMIN_PASSWORD
# (HTTP Basic - the control plane's script auth; there are no bearer admin tokens), and the
# vendor API keys exported: DEEPSEEK_API_KEY, XAI_API_KEY, GROQ_API_KEY, GEMINI_API_KEY.

set -euo pipefail
GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
ADMIN_USER=${POINTSMAN_ADMIN_USERNAME:?"export POINTSMAN_ADMIN_USERNAME"}
ADMIN_PASS=${POINTSMAN_ADMIN_PASSWORD:?"export POINTSMAN_ADMIN_PASSWORD"}
ADMIN="-u $ADMIN_USER:$ADMIN_PASS"
API="$GATEWAY_URL/admin/registry"

# create <name> <json-payload> → provider id
create_provider() {
  curl -sf -X POST "$API/providers" $ADMIN -H "Content-Type: application/json" \
    -d "$2" | tee /dev/stderr | jq -r .id
}

create_model() {
  curl -sf -X POST "$API/models" $ADMIN -H "Content-Type: application/json" \
    -d "$1" | jq -r .id > /dev/null
}

probe_then_enable() { # id name payload
  echo "probing $2 ..."
  curl -sf -X POST "$API/providers/$1/probe" $ADMIN | jq '{name, probe_status, probe_at}'
  echo "enabling $2 ..."
  curl -sf -X PUT "$API/providers/$1" $ADMIN -H "Content-Type: application/json" \
    -d "$3" | jq '{name, enabled, credential_resolves}'
}

# ── DeepSeek — R1-style reasoning dialect: reasoning_content dropped by default,
#    passed through per-request via X-Include-Reasoning: true ─────────────────────
DEEPSEEK=$(create_provider deepseek '{
  "name": "deepseek", "adapter_type": "openai_compatible",
  "base_url": "https://api.deepseek.com",
  "credential_ref": "env:DEEPSEEK_API_KEY",
  "quirks": {"reasoningField": "reasoning_content"},
  "timeout_ms": 60000, "enabled": false}')
create_model '{"provider_name":"deepseek","model_id":"deepseek-chat","input_per1k":0.00027,"output_per1k":0.0011,"routing_patterns":["^deepseek-"],"enabled":true}'
create_model '{"provider_name":"deepseek","model_id":"deepseek-reasoner","input_per1k":0.00055,"output_per1k":0.00219,"enabled":true}'
probe_then_enable "$DEEPSEEK" deepseek '{
  "name": "deepseek", "adapter_type": "openai_compatible",
  "base_url": "https://api.deepseek.com", "credential_ref": "env:DEEPSEEK_API_KEY",
  "quirks": {"reasoningField": "reasoning_content"}, "timeout_ms": 60000, "enabled": true}'

# -- Grok (x.ai) - OpenAI-compat on the wire, but its usage dialect EXCLUDES reasoning
# tokens from completion_tokens (folded only into total_tokens; measured live: 194/1/334,
# a 41 percent cost undercount without the fold). The reasoningTokens quirk normalizes.
# streamUsage: like OpenAI itself, usage arrives on streams only when stream_options asks -
# without it every streamed response ledgers 0 tokens / zero spend (the corpus finding).
GROK=$(create_provider grok '{
  "name": "grok", "adapter_type": "openai_compatible",
  "base_url": "https://api.x.ai",
  "credential_ref": "env:XAI_API_KEY",
  "quirks": {"reasoningTokens": "excluded_from_completion", "streamUsage": "stream_options"},
  "timeout_ms": 60000, "enabled": false}')
create_model '{"provider_name":"grok","model_id":"grok-3","input_per1k":0.003,"output_per1k":0.015,"routing_patterns":["^grok-"],"enabled":true}'
probe_then_enable "$GROK" grok '{
  "name": "grok", "adapter_type": "openai_compatible",
  "base_url": "https://api.x.ai", "credential_ref": "env:XAI_API_KEY",
  "quirks": {"reasoningTokens": "excluded_from_completion", "streamUsage": "stream_options"},
  "timeout_ms": 60000, "enabled": true}'

# ── Groq — wants stream_options for usage on streams ─────────────────────────────
GROQ=$(create_provider groq '{
  "name": "groq", "adapter_type": "openai_compatible",
  "base_url": "https://api.groq.com/openai",
  "credential_ref": "env:GROQ_API_KEY",
  "quirks": {"streamUsage": "stream_options"},
  "timeout_ms": 30000, "enabled": false}')
create_model '{"provider_name":"groq","model_id":"llama-3.3-70b-versatile","input_per1k":0.00059,"output_per1k":0.00079,"routing_patterns":["^llama-3\\.3"],"enabled":true}'
probe_then_enable "$GROQ" groq '{
  "name": "groq", "adapter_type": "openai_compatible",
  "base_url": "https://api.groq.com/openai", "credential_ref": "env:GROQ_API_KEY",
  "quirks": {"streamUsage": "stream_options"}, "timeout_ms": 30000, "enabled": true}'

# ── Gemini (OpenAI-compat endpoint) — google error grammar + max_completion_tokens ─
# base_url note, verified 2026-08-23: the adapter (Spring AI OpenAiApi) appends
# /v1/chat/completions, so this base yields .../v1beta/openai/v1/chat/completions.
# Google's compat router TOLERATES the extra /v1 segment (probed: it reaches the auth
# layer; a bogus path segment 404s), and no base can yield the canonical
# .../v1beta/openai/chat/completions under a client that appends /v1/... - so this row
# is correct AS IS. Do not "fix" it by symmetry with grok/groq, whose vendors 404 on
# the doubled path and whose bases therefore must NOT carry /v1.
GEMINI=$(create_provider gemini-compat '{
  "name": "gemini-compat", "adapter_type": "openai_compatible",
  "base_url": "https://generativelanguage.googleapis.com/v1beta/openai",
  "credential_ref": "env:GEMINI_API_KEY",
  "quirks": {"errorGrammar": "google", "maxTokensField": "max_completion_tokens"},
  "timeout_ms": 60000, "enabled": false}')
create_model '{"provider_name":"gemini-compat","model_id":"gemini-2.0-flash","input_per1k":0.0001,"output_per1k":0.0004,"routing_patterns":["^gemini-"],"enabled":true}'
probe_then_enable "$GEMINI" gemini-compat '{
  "name": "gemini-compat", "adapter_type": "openai_compatible",
  "base_url": "https://generativelanguage.googleapis.com/v1beta/openai",
  "credential_ref": "env:GEMINI_API_KEY",
  "quirks": {"errorGrammar": "google", "maxTokensField": "max_completion_tokens"},
  "timeout_ms": 60000, "enabled": true}'

echo "Done. Four vendors onboarded as rows: deepseek, grok, groq, gemini-compat."
echo "Try: curl $GATEWAY_URL/v1/chat/completions -d '{\"model\":\"deepseek-chat\", ...}'"
