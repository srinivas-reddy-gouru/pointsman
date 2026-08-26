import { describe, it, expect, beforeEach } from "vitest";
import { renderHook, act } from "@testing-library/react";
import { usePersistedState, ORG_KEY } from "@/lib/usePersistedState";

// The org-selection contract: one localStorage key = one selection that survives a refresh
// and is SHARED across every page that uses it. Before the hook, each page held its own
// useState(null): the selection died on refresh and did not even carry between pages.
describe("usePersistedState", () => {
  beforeEach(() => window.localStorage.clear());

  it("persists a selection and rehydrates it (the refresh survives)", () => {
    const first = renderHook(() => usePersistedState<string | null>(ORG_KEY, null));
    act(() => first.result.current[1]("org-123"));
    expect(window.localStorage.getItem(ORG_KEY)).toBe(JSON.stringify("org-123"));
    first.unmount();

    // a fresh mount = a page refresh: the selection comes back
    const second = renderHook(() => usePersistedState<string | null>(ORG_KEY, null));
    expect(second.result.current[0]).toBe("org-123");
  });

  it("is shared across pages: two independent consumers of one key see one selection", () => {
    const analytics = renderHook(() => usePersistedState<string | null>(ORG_KEY, null));
    act(() => analytics.result.current[1]("org-xyz"));

    // Requests mounts later (navigation) and reads the same key
    const requests = renderHook(() => usePersistedState<string | null>(ORG_KEY, null));
    expect(requests.result.current[0]).toBe("org-xyz");
  });

  it("null clears the stored selection back to the default", () => {
    const hook = renderHook(() => usePersistedState<string | null>(ORG_KEY, null));
    act(() => hook.result.current[1]("org-1"));
    act(() => hook.result.current[1](null));
    expect(window.localStorage.getItem(ORG_KEY)).toBeNull();
  });
});
