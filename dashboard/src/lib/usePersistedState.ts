import { useEffect, useState } from "react";

/**
 * useState that survives a refresh and is SHARED across pages: one localStorage key is one
 * selection everywhere it is used. The org picker's contract - before this hook, each page
 * held its own useState(null), so the selection not only died on refresh, it did not even
 * carry from Analytics to Requests within a single session.
 *
 * Storage failures (private mode, quota) degrade to plain useState - never a crash.
 */
export function usePersistedState<T>(key: string, initial: T): [T, (v: T) => void] {
  const [value, setValue] = useState<T>(() => {
    try {
      const raw = window.localStorage.getItem(key);
      return raw === null ? initial : (JSON.parse(raw) as T);
    } catch {
      return initial;
    }
  });
  useEffect(() => {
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

/** The one shared org selection, used by every org-scoped page. */
export const ORG_KEY = "pointsman.org";
/** The analytics time-window selection. */
export const WINDOW_KEY = "pointsman.observe.window";
