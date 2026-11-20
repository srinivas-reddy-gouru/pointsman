#!/usr/bin/env python3
"""THE ADVERTISED CONTRACT, TESTED AGAINST REAL PROVIDERS, UNDER A GATEWAY-ACCOUNTED CEILING.

docs/reference/compatibility.md is a launch contract: it says which Chat Completions controls are supported,
which are refused, and which are tolerated and dropped. Until now it was prose. This checks it.

TWO PHASES, BOTH WITH POSSIBLE PROVIDER CALLS.

  CONTRACT  pre-dispatch refusals plus paid positive controls that must succeed. A refusal that arrives
            as a 200 is a broken promise; an outage cannot pass an accepted-control case.
  LIVE      behaviour that only a real vendor can establish - streaming to completion, tool pass-through, output
            caps, cancellation mid-stream, fallback between arms - run per provider, with the spend tracked from
            the gateway's OWN ledger and a gateway-accounted ceiling, not a guaranteed provider invoice cap.

WHAT A PASS MEANS. A CONTRACT case passes when the gateway answers as the document says. A LIVE case checks the returned wire behaviour. The run writes client outcomes; this alone does NOT
establish ledger exactly-once or provider-invoice agreement. Those require a separately retained join.

Keys are read from the environment by the GATEWAY, never by this program: rows carry an `env:NAME` reference and
the secret stays in the gateway's process. Nothing here prints, logs or stores a key.
"""
import argparse, json, math, os, ssl, sys, time, urllib.error, urllib.request

HEADER = ("client_request_id,cohort,phase,replica,started_at_ms,latency_ms,http_status,error_code,"
          "id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars")


def read_spend(path, max_age_seconds=15):
    if not path or time.time() - os.stat(path).st_mtime > max_age_seconds:
        raise ValueError("spend meter missing or stale")
    with open(path) as handle:
        value = float(handle.read().strip())
    if not math.isfinite(value) or value < 0:
        raise ValueError("spend meter must be finite and nonnegative")
    return value


def valid_tool_calls(calls):
    if not isinstance(calls, list) or not calls:
        return False
    try:
        return all(call.get("id") and call.get("type") == "function"
                   and call["function"]["name"] == "get_weather"
                   and isinstance(json.loads(call["function"]["arguments"]), dict)
                   for call in calls)
    except (KeyError, TypeError, ValueError):
        return False


class Gateway:
    def __init__(self, base, key, timeout=120):
        self.base, self.key, self.timeout = base.rstrip("/"), key, timeout
        self.ctx = ssl.create_default_context()
        self.ctx.check_hostname = False
        self.ctx.verify_mode = ssl.CERT_NONE

    def get(self, path):
        req = urllib.request.Request(self.base + path, method="GET")
        req.add_header("Authorization", "Bearer " + self.key)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout, context=self.ctx) as r:
                return r.status, json.loads(r.read().decode())
        except urllib.error.HTTPError as e:
            return e.code, None
        except Exception:
            return -1, None

    def post_raw(self, path, body):
        req = urllib.request.Request(self.base + path, data=json.dumps(body).encode(), method="POST")
        req.add_header("Authorization", "Bearer " + self.key)
        req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout, context=self.ctx) as r:
                return r.status
        except urllib.error.HTTPError as e:
            return e.code
        except Exception:
            return -1

    def chat(self, body, request_id, stream=False, read_chunks=None):
        """Returns (status, headers, payload_or_events, error_code). Never raises for an HTTP status."""
        data = json.dumps(body).encode()
        req = urllib.request.Request(self.base + "/v1/chat/completions", data=data, method="POST")
        req.add_header("Authorization", "Bearer " + self.key)
        req.add_header("Content-Type", "application/json")
        req.add_header("X-Request-ID", request_id)
        req.add_header("Accept", "text/event-stream" if stream else "application/json")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout, context=self.ctx) as r:
                headers = {k.lower(): v for k, v in r.headers.items()}
                if not stream:
                    return r.status, headers, json.loads(r.read().decode()), None
                events, done = [], False
                for raw in r:
                    line = raw.decode("utf-8", "replace").strip()
                    if not line.startswith("data:"):
                        continue
                    payload = line[5:].strip()
                    if payload == "[DONE]":
                        done = True
                        break
                    events.append(payload)
                    if read_chunks is not None and len(events) >= read_chunks:
                        return r.status, headers, {"events": events, "done": False, "cancelled": True}, None
                return r.status, headers, {"events": events, "done": done, "cancelled": False}, None
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", "replace")
            code = None
            try:
                code = json.loads(raw).get("error", {}).get("code")
            except Exception:
                pass
            return e.code, {k.lower(): v for k, v in e.headers.items()}, raw, code
        except Exception as e:
            return -1, {}, str(e), type(e).__name__


class Run:
    def __init__(self, evidence, ceiling):
        self.rows, self.results = [], []
        self.evidence, self.ceiling = evidence, ceiling
        # What the tool cases were actually asked with. A tool result means nothing without it:
        # the same vendor passes with auto and is refused outright with required.
        self.tool_profile = {}
        self.n = 0
        os.makedirs(evidence, exist_ok=True)

    def record(self, name, phase, ok, detail, cid=None, cohort="syn", status=0, latency=0, chunks=0,
               done=False, cancelled=False, prompt_chars=0, cache="(absent)", echoed="no", error="(none)"):
        self.results.append({"case": name, "phase": phase, "ok": bool(ok), "detail": detail})
        mark = "PASS" if ok else "FAIL"
        print("  %-4s %-34s %s" % (mark, name, detail), flush=True)
        if cid:
            self.rows.append("%s,%s,%s,%s,%d,%d,%d,%s,%s,%s,%d,%s,%s,%d" % (
                cid, cohort, "MEASURED", "A", int(time.time() * 1000), latency, status, error,
                echoed, cache, chunks, "yes" if done else "no", "yes" if cancelled else "no", prompt_chars))

    def cid(self, tag):
        self.n += 1
        return "live-%s-A-%d" % (tag, self.n)

    def failures(self):
        return [r for r in self.results if not r["ok"]]

    def write(self):
        with open(os.path.join(self.evidence, "client-outcomes.csv"), "w") as f:
            f.write(HEADER + "\n")
            for r in self.rows:
                f.write(r + "\n")
        with open(os.path.join(self.evidence, "live-matrix.json"), "w") as f:
            json.dump({"results": self.results, "ceiling_usd": self.ceiling,
                       "tool_profile": self.tool_profile}, f, indent=2)


def contract_cases(gw, run, model):
    """Documented refusals plus accepted controls. The accepted-control cases call a provider.

    Each case asserts the STATUS and the TYPED CODE, because "refused" and "refused for the stated reason"
    are different promises and only the second is useful to a caller deciding what to change."""
    base = {"model": model, "messages": [{"role": "user", "content": "hello"}]}

    def refused(name, body, code="unsupported_request_control", status=400):
        cid = run.cid("contract")
        st, _, _, got = gw.chat(body, cid)
        ok = st == status and got == code
        run.record(name, "contract", ok, "%s / %s" % (st, got) if ok
                   else "got %s / %s, contract says %s / %s" % (st, got, status, code))

    # Controls the document lists as REFUSED BY NAME.
    refused("n_other_than_one_refused", dict(base, n=2))
    refused("response_format_refused", dict(base, response_format={"type": "json_object"}))
    refused("modalities_refused", dict(base, modalities=["text", "audio"]))
    refused("prediction_refused", dict(base, prediction={"type": "content", "content": "x"}))
    refused("web_search_options_refused", dict(base, web_search_options={}))
    refused("audio_refused", dict(base, audio={"voice": "alloy", "format": "wav"}))

    # reasoning_effort is refused during DESERIALISATION, not by the validator, so it is the one
    # refusal that can arrive with a different shape. Assert the status and record what shape it took.
    cid = run.cid("contract")
    st, _, _, got = gw.chat(dict(base, reasoning_effort="high"), cid)
    run.record("reasoning_effort_refused", "contract", st == 400, "400 / %s" % got if st == 400
               else "got %s, contract says 400" % st)

    # Output caps: one cap under two names, and an explicit cap that asks for nothing.
    refused("conflicting_output_caps_refused", dict(base, max_tokens=16, max_completion_tokens=32))
    refused("output_cap_below_one_refused", dict(base, max_tokens=0))
    refused("negative_output_cap_refused", dict(base, max_completion_tokens=-1))

    # Stop sequences: OpenAI's ceiling of four, and the string-or-array-of-strings shape.
    refused("more_than_four_stop_sequences_refused", dict(base, stop=["a", "b", "c", "d", "e"]))
    refused("non_string_stop_sequence_refused", dict(base, stop=["a", 7]))

    # logprobs pairing.
    refused("top_logprobs_without_logprobs_refused", dict(base, top_logprobs=3))

    # Content parts the gateway does not proxy in this release.
    refused("file_content_part_refused",
            {"model": model, "messages": [{"role": "user", "content": [
                {"type": "file", "file": {"file_id": "f-1"}}]}]})
    refused("input_audio_content_part_refused",
            {"model": model, "messages": [{"role": "user", "content": [
                {"type": "input_audio", "input_audio": {"data": "AA==", "format": "wav"}}]}]})

    # The role vocabulary. A capitalised role used to be demoted to `user` silently.
    refused("capitalised_role_refused",
            {"model": model, "messages": [{"role": "User", "content": "hello"}]}, code="unknown_role")
    refused("unknown_role_refused",
            {"model": model, "messages": [{"role": "moderator", "content": "hello"}]}, code="unknown_role")

    # MODEL RESOLUTION, asserted against the policy that actually ships. These two cases previously
    # demanded a 400, which is the behaviour of `pointsman.registry.resolution.unknown-model` set to
    # resolve-only or reject. The DEFAULT is fallback-to-allowed, documented in application.yml as
    # "collapse into the blank flow - availability by removing a special case, never 400 while E(r)
    # has a member". So a 400 here would have been the bug, and the passing assertion was the wrong
    # one. Both cases therefore assert the default and RECORD which model served, because "resolved
    # to something in the allow set" is the promise and the served model is the evidence for it.
    # The promise is MEMBERSHIP, so membership is what is checked. Asking only "did a model name
    # come back" passes a gateway that resolved to something nobody granted, which is the failure
    # worth catching here: silent substitution outside the permitted set. The allow set is read
    # from the gateway's own /v1/models, which is what the key is entitled to.
    _, listing = gw.get("/v1/models")
    allowed = {m.get("id") for m in (listing or {}).get("data", [])} if isinstance(listing, dict) else set()

    def falls_back(name, body_in):
        cid = run.cid("accept")
        st, _, body, got = gw.chat(body_in, cid)
        served = body.get("model") if st == 200 and isinstance(body, dict) else None
        member = bool(served) and served in allowed
        if not allowed:
            detail = "could not read the allow set from /v1/models, so membership is unverifiable"
        elif member:
            detail = "200, served by %s, which is in the allow set" % served
        elif served:
            detail = ("200 but served by %s, which is NOT in the allow set %s - resolution "
                      "substituted a model nobody granted" % (served, sorted(allowed)))
        else:
            detail = "status %s / %s (the shipped policy is fallback-to-allowed)" % (st, got)
        run.record(name, "contract", member, detail, cid=cid, status=st, prompt_chars=5)

    falls_back("unknown_model_falls_back_to_an_allowed_model",
               dict(base, max_tokens=8, model="model-that-does-not-exist"))
    falls_back("omitted_model_falls_back_to_an_allowed_model",
               {"messages": [{"role": "user", "content": "hello"}], "max_tokens": 8})

    # NEGATIVE CONTROLS. These must NOT be refused: the same cap under both names, and the
    # controls the document says are tolerated and dropped. A gateway that refuses everything
    # would pass every case above, so these are what make the phase mean something. They are
    # required to succeed: a 503 or provider error cannot demonstrate accepted controls.
    def not_refused(name, body):
        cid = run.cid("accept")
        t = time.time()
        st, hd, _, got = gw.chat(body, cid)
        ms = int((time.time() - t) * 1000)
        ok = st == 200 and got is None
        # These reach a provider, so they are recorded as client outcomes: a ledger row with no
        # client request behind it is exactly what the reconciler is there to catch.
        run.record(name, "contract", ok, "accepted (status 200)" if ok
                   else "got %s / %s; the accepted-control case did not succeed" % (st, got),
                   cid=cid, status=st, latency=ms, error=got or "(none)",
                   cache=hd.get("x-cache", "(absent)"),
                   echoed="yes" if hd.get("x-request-id") == cid else "no", prompt_chars=5)

    not_refused("same_cap_under_both_names_accepted", dict(base, max_tokens=8, max_completion_tokens=8))
    not_refused("tolerated_controls_accepted",
                dict(base, max_tokens=8, user="u-1", store=False, metadata={"k": "v"},
                     prompt_cache_key="pck-1", safety_identifier="sid-1"))
    not_refused("four_stop_sequences_accepted", dict(base, max_tokens=8, stop=["a", "b", "c", "d"]))
    not_refused("logprobs_pair_accepted", dict(base, max_tokens=8, logprobs=True, top_logprobs=3))

    # THE ENDPOINT SURFACE. The document lists what exists and what does not. "Not implemented"
    # is a promise too: a caller pointing an SDK at /v1/embeddings should get a clean 404, not a
    # 500, not a hang, and certainly not a 200 from some unintended handler.
    st, listing = gw.get("/v1/models")
    ids = [m.get("id") for m in (listing or {}).get("data", [])] if isinstance(listing, dict) else []
    run.record("models_endpoint_lists_models", "contract", st == 200 and len(ids) > 0,
               "200, %d model(s): %s" % (len(ids), ", ".join(sorted(ids)[:6])) if st == 200 and ids
               else "status %s, %d models" % (st, len(ids)))

    for path, body in [("/v1/embeddings", {"model": model, "input": "x"}),
                       ("/v1/responses", {"model": model, "input": "x"}),
                       ("/v1/audio/speech", {"model": model, "input": "x"}),
                       ("/v1/rerank", {"model": model, "query": "x", "documents": ["y"]}),
                       ("/v1/batches", {"input_file_id": "f", "endpoint": "/v1/chat/completions"})]:
        st = gw.post_raw(path, body)
        name = "unimplemented" + path.replace("/v1", "").replace("/", "_") + "_is_404"
        run.record(name, "contract", st in (404, 405),
                   "%s" % st if st in (404, 405) else "got %s, and the document says not implemented" % st)


def restricted_cases(gw, run, allowed, denied):
    """Expected rights come from the issued policy, never from the API being tested."""
    st, listing = gw.get('/v1/models')
    entries = listing.get('data', []) if isinstance(listing, dict) else []
    concrete = {m.get('id') for m in entries if m.get('object') == 'model' and not m.get('deprecated')}
    run.record('restricted_discovery_matches_policy', 'authorization',
               st == 200 and concrete == allowed and all(m.get('id') != denied for m in entries),
               'expected=%s concrete=%s' % (sorted(allowed), sorted(concrete)))
    for name, model in [('unknown', 'model-that-does-not-exist'), ('omitted', None)]:
        cid = run.cid('restricted')
        body = {'messages': [{'role': 'user', 'content': 'Say ok'}], 'max_tokens': 8}
        if model is not None: body['model'] = model
        st, hd, response, code = gw.chat(body, cid)
        ok = (st == 200 and isinstance(response, dict) and response.get('model') in allowed
              and bool(response.get('choices')) and code is None and hd.get('x-request-id') == cid)
        run.record('restricted_' + name + '_fallback', 'authorization', ok,
                   'status=%s served=%s' % (st, response.get('model') if isinstance(response, dict) else None),
                   cid=cid, status=st, echoed='yes' if hd.get('x-request-id') == cid else 'no')
    st, _, _, code = gw.chat({'model': denied, 'messages': [{'role':'user','content':'Say ok'}],
                              'max_tokens':8}, run.cid('denied'))
    run.record('restricted_known_model_denied', 'authorization', st == 403 and code == 'model_not_allowed',
               'status=%s code=%s' % (st, code))


def live_cases(gw, run, provider, model, spend, args):
    """What only a real vendor establishes. Each call is small and capped; spend is checked between cases."""
    tag = provider.replace("_", "-")

    def guard():
        try:
            spend["usd"] = read_spend(args.spend, args.meter_max_age_seconds)
        except (OSError, ValueError) as exc:
            run.record("%s_spend_unverifiable" % tag, "live", False, str(exc))
            return False
        if spend["usd"] >= run.ceiling:
            run.record("%s_ceiling_reached" % tag, "live", False,
                       "stopping: ledger spend $%.4f reached the $%.2f ceiling" % (spend["usd"], run.ceiling))
            return False
        return True

    if not guard():
        return False

    # 1. Non-streaming, explicit small cap: the baseline path, and the one the ledger must price.
    cid = run.cid(tag)
    t = time.time()
    st, hd, body, code = gw.chat({"model": model, "max_tokens": args.max_tokens, "temperature": 0,
                                  "messages": [{"role": "user", "content": "Reply with the single word: ready"}]}, cid)
    ms = int((time.time() - t) * 1000)
    ok = st == 200 and isinstance(body, dict) and body.get("choices")
    run.record("%s_nonstreaming" % tag, "live", ok,
               ("finish=%s usage=%s" % (body["choices"][0].get("finish_reason"), body.get("usage"))) if ok
               else "status %s %s" % (st, str(body)[:120]),
               cid=cid, status=st, latency=ms, cache=hd.get("x-cache", "(absent)"),
               echoed="yes" if hd.get("x-request-id") == cid else "no", prompt_chars=44)
    if not ok or not guard():
        return ok

    # 2. Streaming to [DONE].
    cid = run.cid(tag)
    t = time.time()
    st, hd, body, code = gw.chat({"model": model, "max_tokens": args.max_tokens, "temperature": 0, "stream": True,
                                  "messages": [{"role": "user", "content": "Count: one two three"}]}, cid, stream=True)
    ms = int((time.time() - t) * 1000)
    ok = st == 200 and isinstance(body, dict) and body.get("done") and len(body.get("events", [])) >= 1
    run.record("%s_streaming_to_done" % tag, "live", ok,
               ("%d chunks, terminated" % len(body["events"])) if ok else "status %s %s" % (st, str(body)[:120]),
               cid=cid, cohort="sse", status=st, latency=ms, chunks=len(body.get("events", [])) if isinstance(body, dict) else 0,
               done=bool(isinstance(body, dict) and body.get("done")),
               echoed="yes" if hd.get("x-request-id") == cid else "no", prompt_chars=21)
    if not guard():
        return ok

    # 3. Cancellation mid-stream: the client disconnects after the first chunk.
    cid = run.cid(tag)
    t = time.time()
    st, hd, body, code = gw.chat({"model": model, "max_tokens": args.max_tokens, "temperature": 0, "stream": True,
                                  "messages": [{"role": "user", "content": "Write three short sentences."}]},
                                 cid, stream=True, read_chunks=1)
    ms = int((time.time() - t) * 1000)
    ok = st == 200 and isinstance(body, dict) and body.get("cancelled")
    run.record("%s_cancel_midstream" % tag, "live", ok,
               "disconnected after %d chunk(s)" % len(body.get("events", [])) if ok else "status %s" % st,
               cid=cid, cohort="ssc", status=st, latency=ms,
               chunks=len(body.get("events", [])) if isinstance(body, dict) else 0, cancelled=True, prompt_chars=28)
    if not guard():
        return ok

    # 4. Tool pass-through. The document says OpenAI-compatible adapters forward it and Anthropic REFUSES it.
    cid = run.cid(tag)
    tools = [{"type": "function", "function": {"name": "get_weather", "description": "Get weather",
              "parameters": {"type": "object", "properties": {"city": {"type": "string"}},
                             "required": ["city"]}}}]
    # tool_choice "auto", and a cap big enough to fit a tool call.
    #
    # This case used tool_choice "required" with the run's 64-token cap, and failed on two of the
    # five vendors for reasons that were nothing to do with tool pass-through. Measured directly
    # against both vendors on 20 September: kimi-k2.6 answers "tool_choice 'required' is
    # incompatible with thinking enabled" and deepseek-flash answers "Thinking mode does not
    # support this tool_choice" - reasoning models decline to have a tool call forced. With "auto"
    # and 256 tokens BOTH return a complete tool call. At 64 tokens kimi stopped on length before
    # it could decide, so the cap was hiding the capability as well.
    #
    # The assertion is not weakened: the vendor must still return a well-formed tool call, which is
    # the thing being tested. What changed is the mechanism used to ask for one, which two of the
    # five vendors reject outright.
    tool_cap = args.tool_max_tokens
    tool_choice = args.tool_choice
    st, hd, body, code = gw.chat({"model": model, "max_tokens": tool_cap, "tools": tools,
                                  "tool_choice": tool_choice, "temperature": 0,
                                  "messages": [{"role": "user", "content": "Weather in Helsinki?"}]}, cid)
    if provider == "anthropic":
        ok = st == 400 and code == "no_capable_model_allowed"
        detail = "refused with %s as the contract states" % st if ok else "ACCEPTED a tool request the contract says is refused (status %s)" % st
    else:
        ok = st == 200
        calls = (body.get("choices", [{}])[0].get("message", {}).get("tool_calls") if ok and isinstance(body, dict) else None)
        ok = ok and valid_tool_calls(calls)
        detail = "forwarded; tool_calls %s" % ("returned" if calls else "not returned by the model") if ok \
            else "status %s %s" % (st, str(body)[:120])
    run.record("%s_tools" % tag, "live", ok, detail, cid=cid, status=st, prompt_chars=20)
    if not guard():
        return ok

    # 4b. THE STREAMED TOOL CALL'S SHAPE. The document says an assembled chunk when complete,
    # NOT progressive argument fragments - a real difference to a client that tries to parse
    # arguments incrementally. Counting the deltas that carry tool_calls is how you tell.
    if provider != "anthropic":
        cid = run.cid(tag)
        st, hd, body, code = gw.chat({"model": model, "max_tokens": tool_cap, "tools": tools,
                                      "tool_choice": tool_choice, "temperature": 0, "stream": True,
                                      "messages": [{"role": "user", "content": "Weather in Oslo?"}]},
                                     cid, stream=True)
        # Structure, not just parseable arguments. The non-streaming case validates through
        # valid_tool_calls; this one only parsed the arguments string, so a delta carrying a call
        # with no function name, no id, or the wrong type counted as complete. A client cannot
        # dispatch any of those, so they are not tool calls. Same rule, both paths.
        carrying, whole = 0, 0
        if st == 200 and isinstance(body, dict):
            for raw in body.get("events", []):
                try:
                    delta = json.loads(raw)["choices"][0].get("delta", {})
                except Exception:
                    continue
                calls = delta.get("tool_calls")
                if not calls:
                    continue
                carrying += 1
                if valid_tool_calls(calls):
                    whole += 1
        if carrying == 0:
            detail = "the model returned no tool call on this stream; shape not established"
            ok2 = False
        else:
            ok2 = st == 200 and bool(body.get("done")) and carrying == 1 and whole >= 1
            detail = ("one delta carried a complete arguments object, as documented" if ok2
                      else "%d deltas carried tool_calls, %d with parseable arguments - that is "
                           "PROGRESSIVE, and the document promises an assembled chunk" % (carrying, whole))
        run.record("%s_streamed_tool_call_assembled" % tag, "live", ok2, detail,
                   cid=cid, cohort="sse", status=st,
                   chunks=len(body.get("events", [])) if isinstance(body, dict) else 0,
                   done=bool(isinstance(body, dict) and body.get("done")), prompt_chars=17)
        if not guard():
            return ok

    # 5. An omitted output cap: the gateway must supply one rather than letting the model run to its own limit.
    cid = run.cid(tag)
    st, hd, body, code = gw.chat({"model": model, "temperature": 0,
                                  "messages": [{"role": "user", "content": "Say: ok"}]}, cid)
    ok = st == 200
    run.record("%s_omitted_cap_served" % tag, "live", ok,
               "usage %s" % (body.get("usage") if ok and isinstance(body, dict) else st),
               cid=cid, status=st, prompt_chars=7)
    return ok


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--gateway", required=True)
    p.add_argument("--key", required=True, help="a Pointsman VIRTUAL key, not a provider key")
    p.add_argument("--evidence", required=True)
    p.add_argument("--ceiling-usd", type=float, default=5.0)
    p.add_argument("--max-tokens", type=int, default=64)
    # The tool cases carry their own budget and their own tool_choice, stated rather than derived.
    # 64 tokens is too few for a reasoning model to emit a tool call - it stops on length first -
    # and tool_choice "required" is rejected outright by vendors with thinking enabled, so neither
    # value can be inherited from the general case without excluding vendors for the wrong reason.
    p.add_argument("--tool-max-tokens", type=int, default=256,
                   help="output cap for the tool cases only (default 256)")
    p.add_argument("--tool-choice", default="auto", choices=["auto", "required", "none"],
                   help="the tool_choice sent by the tool cases (default auto, the portable value)")
    p.add_argument("--contract-model", required=True, help="a registered model for contract cases, including paid positive controls")
    p.add_argument("--restricted-key", default=os.environ.get("RESTRICTED_KEY", ""))
    p.add_argument("--restricted-allowed", required=True)
    p.add_argument("--restricted-denied", required=True)
    p.add_argument("--live", default="", help="provider=model pairs, comma separated")
    p.add_argument("--spend", default="", help="a file the driver refreshes with the ledger's spend in USD")
    p.add_argument("--meter-max-age-seconds", type=float, default=15)
    args = p.parse_args()
    if not math.isfinite(args.ceiling_usd) or args.ceiling_usd <= 0 or min(args.max_tokens, args.tool_max_tokens) <= 0:
        p.error("a positive finite ceiling and positive output cap are required")
    if args.live and not args.spend:
        p.error("live calls require a spend meter")

    if not args.restricted_key or args.restricted_allowed == args.restricted_denied:
        p.error("a restricted key and distinct allowed/denied models are required")
    gw = Gateway(args.gateway, args.key)
    run = Run(args.evidence, args.ceiling_usd)
    # The profile the tool cases were actually asked with, recorded in the structured evidence and
    # not only in the console. A tool result is not interpretable without it: the same vendor
    # returns a call with auto and is refused outright with required.
    run.tool_profile = {"tool_choice": args.tool_choice,
                        "tool_max_tokens": args.tool_max_tokens,
                        "general_max_tokens": args.max_tokens}
    print("tool profile: tool_choice=%s tool_max_tokens=%d (general cap %d)"
          % (args.tool_choice, args.tool_max_tokens, args.max_tokens), flush=True)
    spend = {"usd": 0.0}

    def refresh_spend():
        try:
            spend["usd"] = read_spend(args.spend, args.meter_max_age_seconds)
            return True
        except (OSError, ValueError) as exc:
            run.record("spend_unverifiable", "live", False, str(exc))
            return False

    print("CONTRACT cases (accepted controls call a provider):", flush=True)
    contract_cases(gw, run, args.contract_model)
    restricted_cases(Gateway(args.gateway, args.restricted_key), run,
                     {args.restricted_allowed}, args.restricted_denied)

    if args.live:
        print("\nLIVE cases, ceiling $%.2f:" % args.ceiling_usd, flush=True)
        for pair in args.live.split(","):
            if not pair.strip():
                continue
            provider, _, model = pair.partition("=")
            if not refresh_spend():
                break
            print(" %s (%s), ledger spend so far $%.4f" % (provider, model, spend["usd"]), flush=True)
            live_cases(gw, run, provider.strip(), model.strip(), spend, args)
        refresh_spend()
        print("\nledger spend after the live phase: $%.4f of the $%.2f ceiling" % (spend["usd"], args.ceiling_usd))

    run.write()
    bad = run.failures()
    print("\n%d case(s), %d failing" % (len(run.results), len(bad)))
    for b in bad:
        print("  FAIL %s: %s" % (b["case"], b["detail"]))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
