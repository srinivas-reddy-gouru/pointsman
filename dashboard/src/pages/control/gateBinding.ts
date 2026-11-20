import type { MetricView } from "@/lib/hierarchy";

/**
 * Which level's cap binds one metric of one key - the labeling the gates render.
 *
 * <p>Split from the component so the component file exports only components (Fast Refresh), and
 * because this is the one piece of gate logic worth pinning on its own: M-EFFECTIVE-FROM-SERVER
 * forbids the client recomputing a min, so this function only ever COMPARES the server's own
 * numbers to say which of them the effective equals. If it ever grows a Math.min it has become
 * the bug the invariant names.
 */

/** Which server number the effective equals - a comparison, never a min. */
export function bindingLabel(v: MetricView): string {
  if (v.effective == null) return "uncapped";
  if (v.set != null && v.effective === v.set) {
    return v.ceiling != null && v.ceiling === v.set
      ? `key cap (equal to the ${v.ceiling_source ?? "inherited"} ceiling)`
      : "the key's own cap";
  }
  return v.ceiling_source ? `the ${v.ceiling_source} ceiling` : "an inherited ceiling";
}
