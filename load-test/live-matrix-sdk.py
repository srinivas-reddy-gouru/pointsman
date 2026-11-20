#!/usr/bin/env python3
"""THE OFFICIAL OPENAI PYTHON SDK, POINTED AT POINTSMAN.

The rest of the matrix builds its own HTTP requests, which proves the wire contract and nothing
about the clients people will actually use. A real SDK is a different test: it sends fields no
hand-written request sends (stream_options on every stream, its own headers, its own retry and
timeout behaviour), and it PARSES the response into typed objects, so a field we emit in the wrong
shape fails here even when the JSON looked fine.

The claim this supports is narrow and should stay narrow: the OpenAI Python SDK, this version, the
Chat Completions calls below. It is not a certification of every SDK or every method.

Exits non-zero if any case fails. Costs a handful of small completions.
"""
import json
import os
import sys
import runpy
from pathlib import Path
valid_tool_calls = runpy.run_path(str(Path(__file__).with_name("live-matrix.py")))["valid_tool_calls"]

try:
    import openai
except ImportError:
    print("openai SDK not installed"); sys.exit(2)

RESULTS = []


def case(name, fn):
    try:
        ok, detail = fn()
    except Exception as e:                                    # an exception IS the finding here
        ok, detail = False, "%s: %s" % (type(e).__name__, str(e)[:160])
    RESULTS.append((name, ok, detail))
    print("  %-4s %-34s %s" % ("PASS" if ok else "FAIL", name, detail), flush=True)


def main():
    base = os.environ["GATEWAY_URL"].rstrip("/") + "/v1"
    model = os.environ["MODEL"]
    cap = int(os.environ.get("MAX_TOKENS", "64"))
    # Tool cases get their own, larger cap and their own tool_choice, both explicit. A 64-token
    # cap is too small for a reasoning model to emit a tool call - it stops on length first - and
    # tool_choice "required" is rejected outright by vendors with thinking enabled.
    tool_cap = int(os.environ.get("TOOL_MAX_TOKENS", "256"))
    tool_choice = os.environ.get("TOOL_CHOICE", "auto")
    client = openai.OpenAI(base_url=base, api_key=os.environ["POINTSMAN_KEY"], max_retries=0, timeout=120)
    print("openai SDK %s against %s, model %s" % (openai.__version__, base, model), flush=True)
    print("  tool profile: tool_choice=%s tool_max_tokens=%d (general cap %d)"
          % (tool_choice, tool_cap, cap), flush=True)

    def nonstreaming():
        r = client.chat.completions.create(
            model=model, max_tokens=cap, temperature=0,
            messages=[{"role": "user", "content": "Reply with the single word: ready"}])
        # The SDK parsed it into typed objects; assert the fields a caller actually reads.
        return (bool(r.id and r.choices and r.choices[0].message.content is not None
                     and r.usage and r.usage.total_tokens > 0),
                "id=%s finish=%s tokens=%s" % (r.id[:16], r.choices[0].finish_reason, r.usage.total_tokens))

    def streaming():
        # The SDK sends stream_options asking for usage; the gateway documents it as tolerated and
        # dropped, requesting upstream usage itself. Either way the stream must terminate cleanly.
        chunks, text = 0, []
        stream = client.chat.completions.create(
            model=model, max_tokens=cap, temperature=0, stream=True,
            messages=[{"role": "user", "content": "Count: one two three"}])
        for chunk in stream:
            chunks += 1
            if chunk.choices and chunk.choices[0].delta.content:
                text.append(chunk.choices[0].delta.content)
        return chunks > 0, "%d chunks parsed, %d chars assembled" % (chunks, len("".join(text)))

    def cancellation():
        # Closing the stream early is what a client does on a cancelled request.
        stream = client.chat.completions.create(
            model=model, max_tokens=cap, temperature=0, stream=True,
            messages=[{"role": "user", "content": "Write three short sentences."}])
        seen = 0
        for _ in stream:
            seen += 1
            if seen >= 1:
                break
        stream.close()
        return seen > 0, "closed the stream after %d chunk(s) without raising" % seen

    def tools():
        r = client.chat.completions.create(
            model=model, max_tokens=tool_cap, temperature=0,
            tools=[{"type": "function", "function": {
                "name": "get_weather", "description": "Get weather",
                "parameters": {"type": "object", "properties": {"city": {"type": "string"}},
                               "required": ["city"]}}}],
            tool_choice=tool_choice,
            messages=[{"role": "user", "content": "Weather in Helsinki?"}])
        calls = r.choices[0].message.tool_calls
        if not calls:
            return False, "no tool call returned; pass-through not exercised"
        if not valid_tool_calls([call.model_dump() for call in calls]):
            return False, "malformed tool call structure"
        args = calls[0].function.arguments
        try:
            json.loads(args)
            parsed = "arguments parse as JSON"
        except ValueError:
            return False, "the SDK returned arguments that are not JSON: %r" % args[:80]
        return True, "%d tool_call(s), %s" % (len(calls), parsed)

    def refusal_is_typed():
        # A refused control must reach the SDK as a typed BadRequestError, not as a parse failure
        # or a 200 with the field dropped. This is the contract's shape, seen from a real client.
        try:
            client.chat.completions.create(
                model=model, max_tokens=cap, n=2,
                messages=[{"role": "user", "content": "hello"}])
            return False, "n=2 was ACCEPTED; the contract says 400"
        except openai.BadRequestError as e:
            return True, "BadRequestError, status %s" % e.status_code

    def unknown_model_falls_back():
        # The same correction the contract cases needed. This asserted a typed error for an
        # unresolvable model, which is the behaviour of unknown-model set to resolve-only or
        # reject. The shipped default is fallback-to-allowed - "never 400 while E(r) has a
        # member" - so the SDK should receive an ordinary completion served by a model from the
        # allow set, and the served name is the evidence that resolution did its job.
        allowed = {m.id for m in client.models.list().data}
        r = client.chat.completions.create(
            model="model-that-does-not-exist", max_tokens=cap, temperature=0,
            messages=[{"role": "user", "content": "hello"}])
        if not allowed:
            return False, "could not read the allow set, so membership is unverifiable"
        if r.model in allowed:
            return True, "resolved and served by %s, which is in the allow set" % r.model
        return False, ("served by %s, which is NOT in the allow set %s - resolution substituted "
                       "a model nobody granted" % (r.model, sorted(allowed)))

    def restricted_authorization():
        allowed = {os.environ['RESTRICTED_ALLOWED']}
        denied = os.environ['RESTRICTED_DENIED']
        restricted = openai.OpenAI(base_url=base, api_key=os.environ['RESTRICTED_KEY'], max_retries=0, timeout=120)
        entries = restricted.models.list().data
        concrete = {m.id for m in entries if m.object == 'model' and not getattr(m, 'deprecated', False)}
        if concrete != allowed or any(m.id == denied for m in entries):
            return False, 'model discovery disagrees with the issued policy'
        for explicit in (True, False):
            kw = {'model': 'model-that-does-not-exist' if explicit else openai.NOT_GIVEN}
            r = restricted.chat.completions.create(**kw, max_tokens=8,
                    messages=[{'role':'user','content':'Say ok'}])
            if r.model not in allowed or not r.choices:
                return False, 'restricted fallback violated the policy or returned no choices'
        try:
            restricted.chat.completions.create(model=denied, max_tokens=8,
                    messages=[{'role':'user','content':'Say ok'}])
            return False, 'an existing disallowed model was accepted'
        except openai.PermissionDeniedError as exc:
            return exc.code == 'model_not_allowed', 'known disallowed model refused with code %s' % exc.code

    def models_list():
        ids = [m.id for m in client.models.list().data]
        return len(ids) > 0, "%d model(s) listed through the SDK" % len(ids)

    case("sdk_nonstreaming", nonstreaming)
    case("sdk_streaming", streaming)
    case("sdk_cancellation", cancellation)
    case("sdk_tools", tools)
    case("sdk_refused_control_is_typed_error", refusal_is_typed)
    case("sdk_unknown_model_falls_back", unknown_model_falls_back)
    case("sdk_models_list", models_list)
    case("sdk_restricted_authorization", restricted_authorization)

    bad = [r for r in RESULTS if not r[1]]
    print("\n%d SDK case(s), %d failing" % (len(RESULTS), len(bad)))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
