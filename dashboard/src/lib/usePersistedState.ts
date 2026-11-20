import { useEffect, useState } from "react";

/** Display preferences can persist; the selected organization is session memory only.
 * It survives route navigation, never a reload or account change. */
let selectedOrganization: unknown = null;
export function clearTransientSelections() {
  selectedOrganization = null;
  try { window.localStorage.removeItem(ORG_KEY); } catch { /* storage may be unavailable */ }
}

export function usePersistedState<T>(key: string, initial: T): [T, (v: T) => void] {
  const [value, setValue] = useState<T>(() => {
    if (key === ORG_KEY) return (selectedOrganization ?? initial) as T;
    try {
      const raw = window.localStorage.getItem(key);
      return raw === null ? initial : (JSON.parse(raw) as T);
    } catch {
      return initial;
    }
  });
  useEffect(() => {
    if (key === ORG_KEY) {
      selectedOrganization = value;
      try { window.localStorage.removeItem(ORG_KEY); } catch { /* Remove legacy persisted tenant selection when possible. */ }
      return;
    }
    try {
      if (value === null || value === undefined) {
        window.localStorage.removeItem(key);
      } else {
        window.localStorage.setItem(key, JSON.stringify(value));
      }
    } catch {
      // storage unavailable: behave as plain state
    }
  }, [key, value]);
  return [value, setValue];
}

/** Shared in memory until logout/account change; never persisted. */
export const ORG_KEY = "pointsman.org";
/** The analytics time-window selection. */
export const WINDOW_KEY = "pointsman.observe.window";
