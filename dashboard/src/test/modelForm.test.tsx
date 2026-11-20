/**
 * ModelForm after the touch-up:
 *  · the routing-patterns control (and its live tester) is GONE — resolution
 *    never reads per-model regexes, and a control that does nothing lies;
 *  · create still submits a valid request without it (routing_patterns: [],
 *    the optional-field answer from Phase 0);
 *  · the fallback info-button reveals the ruled override copy.
 *
 * Mutation: resurrect the patterns textarea (or rename the info copy) → the
 * absent/copy assertions redden.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ModelForm, emptyModelDraft } from "@/pages/connect/ModelForm";

const fetchMock = vi.fn();

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

function renderForm() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <ModelForm initial={emptyModelDraft("openai")} providerNames={["openai"]} onDone={() => {}} />
    </QueryClientProvider>
  );
}

describe("the regex field is gone", () => {
  it("renders no routing-patterns control and no pattern tester", () => {
    renderForm();
    expect(screen.queryByLabelText(/routing patterns/i)).not.toBeInTheDocument();
    expect(screen.queryByLabelText(/pattern test input/i)).not.toBeInTheDocument();
    expect(screen.queryByText(/match\?/i)).not.toBeInTheDocument();
  });

  it("create still submits a valid request without it (routing_patterns sent as [])", async () => {
    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({ id: "m1" }), {
      status: 201, headers: { "Content-Type": "application/json" },
    }));
    renderForm();
    const user = userEvent.setup();
    await user.type(screen.getByLabelText(/model id/i), "gpt-4o");
    await user.type(screen.getByLabelText(/input \$\/1k/i), "0.0025");
    await user.type(screen.getByLabelText(/output \$\/1k/i), "0.01");
    await user.click(screen.getByRole("button", { name: /add model/i }));

    await waitFor(() => expect(fetchMock.mock.calls.some(c=>c[1]?.method==="POST")).toBe(true));
    const body = JSON.parse(fetchMock.mock.calls.find(c=>c[1]?.method==="POST")![1].body as string);
    expect(body.model_id).toBe("gpt-4o");
    // routing_patterns is retired server-side; the request must not mention it at all
    // (the door refuses any write that sets it).
    expect("routing_patterns" in body).toBe(false);
  });
});

describe("the fallback info-button", () => {
  it("reveals the ruled override copy on toggle", async () => {
    renderForm();
    const user = userEvent.setup();
    expect(screen.queryByTestId("fallback-info")).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /how the fallback is applied/i }));
    const info = screen.getByTestId("fallback-info");
    expect(info).toHaveTextContent(/a key's allow-list always wins/i);
    expect(info).toHaveTextContent(/must support what the request needs/i);
    expect(info).toHaveTextContent(/after other deployments of this exact model/i);
    // the field is LIVE (rung 15 landed) — the copy must not claim otherwise,
    // and it now explains the transitive chain + cycle guard
    expect(info).not.toHaveTextContent(/not yet acted on/i);
    expect(info).toHaveTextContent(/follows the links/i);

    await user.click(screen.getByRole("button", { name: /how the fallback is applied/i }));
    expect(screen.queryByTestId("fallback-info")).not.toBeInTheDocument();
  });
});
