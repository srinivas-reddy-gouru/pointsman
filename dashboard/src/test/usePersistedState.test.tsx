import { describe, it, expect, beforeEach } from "vitest";
import { renderHook, act } from "@testing-library/react";
import { usePersistedState, ORG_KEY, WINDOW_KEY, clearTransientSelections } from "@/lib/usePersistedState";

// Account/tenant selections are transient; ordinary display preferences can persist.
describe("usePersistedState", () => {
  beforeEach(() => {window.localStorage.clear(); clearTransientSelections();});

  it("persists only display preferences across remounts", () => {
    const first = renderHook(() => usePersistedState(WINDOW_KEY, "24h"));
    act(() => first.result.current[1]("7d"));
    first.unmount();
    expect(renderHook(() => usePersistedState(WINDOW_KEY, "24h")).result.current[0]).toBe("7d");
  });
  it("does not restore legacy tenant details or carry a selection across account changes", () => {
    localStorage.setItem(ORG_KEY, JSON.stringify("old-tenant"));
    const first = renderHook(() => usePersistedState<string | null>(ORG_KEY, null));
    expect(first.result.current[0]).toBeNull();
    act(() => first.result.current[1]("sample-org"));
    expect(localStorage.getItem(ORG_KEY)).toBeNull();
    first.unmount(); clearTransientSelections();
    expect(renderHook(() => usePersistedState<string | null>(ORG_KEY, null)).result.current[0]).toBeNull();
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
