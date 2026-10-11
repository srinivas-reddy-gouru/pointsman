# Chat Completions compatibility

[Documentation](../README.md) / Reference / API compatibility

This is the gateway's launch contract, not a claim that every OpenAI client feature
or every upstream model is supported. Adapter forwarding and provider/model support
are separate requirements. Check your actual client and model before rollout.

## Endpoints

| Endpoint | Launch behavior |
|---|---|
| `POST /v1/chat/completions` | Nonstreaming JSON and streaming SSE, subject to the controls below. |
| `GET /v1/models` | Model discovery. |
| `GET /v1/models/{id}` | One caller-available entry; unknown or disallowed entries return 404. |
| `POST /v1/feedback` | Pointsman outcome feedback, with decision ownership/provenance checks. |
| Responses, embeddings, audio, batch, rerank | Not implemented as gateway APIs. |
| MCP or tool execution | Not implemented. The gateway does not execute tools. |

For authentication, curl examples, response fields and errors, see the
[application API guide](client-api.md).

Use a Pointsman virtual key in `Authorization: Bearer ...`. Admin authentication is
a separate surface; see the [admin API](admin-api.md).

## Request controls

| Field or behavior | Support and boundary |
|---|---|
| `model`, `messages` | Core request fields; model resolution and access rules apply. Message roles are validated; capitalized roles are refused. In the v1 exact-tokenizer profile the prompt is counted after resolution, with the token encoding of the model or group the request resolves to: an unknown or omitted name follows the key's resolution policy exactly as in estimate mode (`fallback-to-allowed` and a key `default_model` serve an allowed model; `reject` and `resolve-only` refuse with `400 model_unresolvable`; a model outside the key's allow set is `403 model_not_allowed`). A resolved model, or a group member, whose row declares no `token_encoding` is refused with `400 unsupported_request_control`, and a fallback rung whose encoding the request was not counted with is skipped. |
| Text content | Supported. |
| `image_url` content | **Not supported in the v1 release profile**: its exact tokenizer mode cannot count image tokens and refuses the request with `400 unsupported_request_control`. Outside that profile, estimate mode forwards images to a vision-capable model; its fast estimates do not establish provider-exact image counts. |
| `stream` | Supported, with the streaming caveats below. |
| `max_tokens`, `max_completion_tokens` | One positive output cap under two names. Conflicting values or a value below 1 are rejected. Provider quirks select the outbound field name. |
| Omitted output cap | The gateway supplies a cap, bounded by its default (4,096), model output limit and available context. Set an explicit cap for a different requirement. |
| `temperature` | Supported where the selected provider/model supports it. Omission is not treated as zero for semantic-cache eligibility. |
| `stop`, `top_p` | Forwarded by the supported adapter families. |
| `seed`, penalties | Adapter-dependent; unsupported candidates are filtered. |
| `logit_bias`, `logprobs`, `top_logprobs` | OpenAI-compatible adapter support. `top_logprobs` requires `logprobs: true`. Logprob requests bypass cache/coalescing. |
| `tools`, `tool_choice`, `parallel_tool_calls`, function `strict` | OpenAI-compatible tool pass-through. Anthropic and Ollama adapters currently refuse tool requests. No tool execution or tool authorization layer. |
| `service_tier` | Carried by the request/provider path where supported; not a guarantee of upstream tier availability. |
| `response_format`, `reasoning_effort` | Refused rather than silently promising structured output or reasoning control. |
| `n` | Omitted or `1` only. Other values return 400. |
| `audio`, `modalities`, `prediction`, `web_search_options` | Refused when supplied with a non-null value. |
| File and input-audio content parts | Refused. |
| `cache_control` (Anthropic-style prompt-cache markers on a message or a content block) | **Not forwarded in v1.** Accepted without error and silently dropped: the block's text is forwarded, the marker is not, and the gateway requests no Anthropic cache strategy of its own (`AnthropicCacheControlContractTest`). A client cannot ask Anthropic to write a prompt cache through the gateway. Provider-reported cache usage is still accounted wherever the provider reports it: OpenAI `cached_tokens` and Anthropic cache-read and cache-write counts enter the usage total and are priced with the model row's `cache_read_per1k` / `cache_write_per1k` (`PromptCacheUsageTest`, `CachePricingTest`). |
| `user`, `metadata`, `store`, `prompt_cache_key`, `safety_identifier` | Tolerated and dropped; acceptance does not mean provider forwarding or persistence. |
| `stream_options` | Tolerated and dropped; the gateway requests upstream usage itself: always on the code-backed OpenAI adapter, and on a registry provider row only when the row carries the quirk `"streamUsage": "stream_options"` (see [adding a provider](../how-to/add-a-provider-and-a-model.md)). Without it a row's streamed response has no observable usage, and a completed stream is settled as an ESTIMATE: the admitted prompt estimate plus an output estimate of (streamed content characters + streamed tool-call argument characters) / `pointsman.estimate.chars-per-token`, integer division, so a very short reply can estimate zero output tokens. It is an approximation of what the provider bills, never the provider's count. With upstream usage the provider's reported counts are used (OBSERVED); a stream whose settlement itself fails is a separate, logged path. |

The detailed [adapter matrix](../explanation/modules/providers.md#request-controls-by-adapter)
is the source for adapter-specific forwarding. Unknown future provider fields are
not an implied pass-through contract.

## Streaming and accounting

SSE supports normal text streaming and cancellation. A streamed tool call is
currently emitted as an assembled chunk when complete, not as progressive argument
fragments. Once a stream has started, an error can arrive in-band on an HTTP 200;
clients must handle SSE error events as well as initial HTTP failures.

Usage can come from the provider or an estimate when provider usage is absent.
If a stream is cancelled or breaks before authoritative usage arrives, recorded usage
and cost can be estimates of the prompt and received output, not the provider's final
bill. Budget counters settle against those gateway accounting values; they are not a
provider-invoice hard cap. Tokenizer mode improves text counts using a declared encoding;
chat framing and tool scaffolding still prevent a provider-exact accounting claim. See
[configuration](configuration.md), [response headers](response-headers.md), and
[launch status](../launch-status.md).

## Evidence and source

Automated gateway tests cover these behaviors; the latest Linux test and stub-load
results are in [benchmarks](../benchmarks.md). That evidence is not a live-provider
certification for every SDK, model or streaming workload.

Implementation: [request DTO](../../gateway/src/main/java/dev/pointsman/gateway/api/dto/ChatCompletionRequest.java),
[control validation](../../gateway/src/main/java/dev/pointsman/gateway/api/RequestControls.java),
and [token accounting](../../gateway/src/main/java/dev/pointsman/gateway/ratelimit/TokenEstimator.java).
