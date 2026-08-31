/**
 * N-2b - parsing the successor-narrowing wire strings into display text.
 *
 * <p>Split out of {@code NarrowingChip.tsx} so that file exports only components: a module that
 * exports both a component and a plain function breaks Fast Refresh for everything in it. The
 * separation is honest anyway - this is a pure parser with its own test surface, and it is the
 * component's input rather than part of it.
 *
 * <p><b>The formatter never drops information.</b> The wire strings are N-2a's single derivation's
 * exact output. This parses the six known shapes (input modality, output modality, feature,
 * streaming-lost, window-narrowed, window-dropped) into short display text plus a kind tag for the
 * panel, and FALLS BACK TO THE VERBATIM STRING for anything it does not recognise - so a new
 * warning shape added server-side renders raw rather than disappearing.
 */

export type NarrowingKind = "modality" | "feature" | "window" | "other";

export interface FormattedNarrowing {
  /** Short display text (e.g. "image (input)", "max output 8192 → 4096"); verbatim on fallback. */
  text: string;
  kind: NarrowingKind;
}

const INPUT_MODALITY = /^successor lacks input modality '(.+)'$/;
const OUTPUT_MODALITY = /^successor lacks output modality '(.+)'$/;
const FEATURE = /^successor lacks feature '(.+)'$/;
const STREAMING_LOST = /^streaming lost \(successor declares no_streaming\)$/;
const WINDOW_NARROWED = /^(max_input|max_output) narrowed: (\d+) -> (\d+)$/;
const WINDOW_DROPPED = /^(max_input|max_output) guarantee dropped \(was (\d+)\)$/;

export function formatNarrowing(warning: string): FormattedNarrowing {
  let m = warning.match(INPUT_MODALITY);
  if (m) return { text: `${m[1]} (input)`, kind: "modality" };
  m = warning.match(OUTPUT_MODALITY);
  if (m) return { text: `${m[1]} (output)`, kind: "modality" };
  m = warning.match(FEATURE);
  if (m) return { text: m[1].replace(/_/g, " "), kind: "feature" };
  if (STREAMING_LOST.test(warning)) return { text: "streaming", kind: "feature" };
  m = warning.match(WINDOW_NARROWED);
  if (m) return { text: `${m[1].replace("_", " ")} narrowed: ${m[2]} -> ${m[3]}`, kind: "window" };
  m = warning.match(WINDOW_DROPPED);
  if (m) return { text: `${m[1].replace("_", " ")} guarantee dropped (was ${m[2]})`, kind: "window" };
  return { text: warning, kind: "other" };   // never drop information — verbatim fallback
}
