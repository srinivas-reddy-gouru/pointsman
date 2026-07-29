# Intelligent LLM Gateway

> An open-source LLM gateway with **bandit-based adaptive routing** — built for Java/Spring teams.

[![CI](https://github.com/YOUR_USERNAME/intelligent-ai-gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/YOUR_USERNAME/intelligent-ai-gateway/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.x-brightgreen.svg)](https://spring.io/projects/spring-boot)

## What is this?

A production-ready LLM gateway that **learns which model to use** based on actual outcomes — latency, cost, and response quality — rather than hand-written rules.

Unlike every other gateway (LiteLLM, Portkey, Helicone, Bifrost, TensorZero), it ships **bandit-based adaptive routing** as a first-class feature: a Thompson Sampling → LinUCB policy service that continuously improves routing decisions from real traffic feedback.

Built Java-native on Spring Boot 3.5 + Spring AI 1.1 — the stack Fortune 500 Java teams already run.

## Quickstart

```bash
# Prerequisites: Docker Desktop, Java 21
git clone https://github.com/YOUR_USERNAME/intelligent-ai-gateway.git
cd intelligent-ai-gateway

# Set your API keys
export OPENAI_API_KEY=sk-...
export ANTHROPIC_API_KEY=sk-ant-...

# Start everything
docker compose -f docker/docker-compose.yml up

# Test the gateway
curl localhost:8080/actuator/health
curl -X POST localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer your-virtual-key" \
  -d '{"model":"gpt-4o-mini","messages":[{"role":"user","content":"Hello"}]}'
```

## Features (v0.1 — in progress)

- [x] Monorepo scaffold
- [x] OpenAI-compatible `/v1/chat/completions` proxy (sync + SSE streaming)
- [x] Multi-provider: OpenAI + Anthropic + Ollama with fallback + circuit breaking
- [x] Two-tier semantic cache: exact (SHA-256) + semantic (vector KNN), contract-scoped & tenant-isolated, with hit verification and refresh-on-hit TTL — swappable in-process ⇄ Redis Stack backends
  - Embedder default is **semantic-when-possible**: MiniLM (all-MiniLM-L6-v2 ONNX) auto-loads at boot — first boot downloads `model.onnx` (~90 MB) + `tokenizer.json` from the Spring AI GitHub repo into `${java.io.tmpdir}/spring-ai-onnx-generative` (not durable across tmp cleanup). If the model can't load, the cache falls back to the lexical hashing embedder **loudly** (boot WARN + `gateway.cache.embedder.semantic` gauge = 0); set `illg.cache.require-semantic=true` to refuse the degradation and fail the boot instead. The gauge reads 1 only after the model passes a readiness probe (one real embed) — until then L2 lookups miss rather than serve lexical hits. Offline/deterministic deployments: bake the two artifacts into the image and point `illg.cache.minilm.model-uri` / `illg.cache.minilm.tokenizer-uri` at `file:`/`classpath:` resources — used as-is, no network.
- [x] API keys on a 4-level identity chain with hard budget enforcement (four-dimension rate limiting: RPM / TPM / concurrency / budget, on Redis + Lua)
  - Ops note: run the counter Redis with **AOF persistence** — it bounds budget-counter exposure to deliberate flushes; a data-loss event forgives at most one budget window (default 1 day) while the usage ledger keeps the durable record
- [ ] Bandit policy service: Thompson Sampling + ε-greedy (Week 8)
- [ ] Contextual bandit: LinUCB with prompt features (Week 9)
- [ ] React dashboard: cost, cache hit rate, per-arm reward (Week 10)

## How it compares

| Feature | This | LiteLLM | Portkey | Helicone | Bifrost | TensorZero |
|---------|------|---------|---------|----------|---------|------------|
| Language | Java/Spring | Python | TypeScript | TypeScript | Go | Rust |
| Adaptive routing | Thompson + LinUCB | Rule-based | Preference | Manual | Rule-based | Schema-based |
| Semantic cache | Redis Stack | ❌ | ✓ | ❌ | ✓ | ❌ |
| Multi-tenant | ✓ | ✓ | ✓ | ✓ | ✓ | ❌ |
| OSS license | Apache 2.0 | MIT | Apache 2.0 | Apache 2.0 | MIT | Apache 2.0 |

**The one thing no one else does:** routing that *learns* from outcome signals.

## Architecture

```
Client (OpenAI SDK)
    │ POST /v1/chat/completions
    ▼
Gateway (Spring Boot 3.5 / Java 21 / Virtual Threads)
    ├── ApiKeyAuthFilter → identity chain (org → app → user → key)
    ├── SemanticCacheService → L1 exact + L2 semantic (Redis Stack)
    ├── AdaptiveRouter → PolicyClient (50ms timeout + circuit breaker)
    │                        │
    │                   Policy Service (FastAPI / Python 3.12)
    │                   POST /policy/decide → Thompson / LinUCB
    │                   POST /policy/reward ← async feedback
    │
    ├── OpenAiProvider   (Spring AI)
    ├── AnthropicProvider (Spring AI)
    └── OllamaProvider   (Spring AI)
```

## Roadmap

See [docs/ROADMAP.md](docs/ROADMAP.md).

**v0.2 (Weeks 13–16):** Bedrock + Vertex providers, off-policy evaluation, LLM-as-judge worker  
**v0.3 (Weeks 17–20):** Guardrails (PII + jailbreak), SOC 2 prep, hosted Pro tier  
**Future:** Spring Boot 4 + Spring AI 2.0 migration, Neural LinUCB

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). This project is in active development — the proxy core, multi-provider fallback, and two-tier semantic cache are in place; the bandit policy service and dashboard are next.

Test gating for commits is tiered by what the diff touches; the policy is [docs/process/estate-gate.md](docs/process/estate-gate.md).

## License

Apache 2.0. See [LICENSE](LICENSE).
