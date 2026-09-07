import { describe, expect, it } from "vitest";
import { readFileSync, readdirSync, statSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

/**
 * The rendered-copy charset rule, made checkable instead of remembered.
 *
 * <p>The line is NOT "ASCII only". It is:
 *
 * <ul>
 *   <li><b>Mathematical notation is allowed</b> - α β μ σ Σ √ ± ≥ ≤ ≈ × − ∞ and sub/superscripts.
 *       These screens explain Thompson sampling, and a page that refuses to write
 *       <code>μ = α/(α+β)</code> cannot teach the thing it is displaying. Notation earns its place
 *       where it explains a formula, in a tooltip, a reading guide, or a caption beside the plain
 *       reading - never as the only thing on screen. That last part is a judgement no test can
 *       make, so it lives in review; what a test CAN hold is the second list.</li>
 *   <li><b>Typographic ornament is not.</b> Em dash, en dash, middot, curly quotes, ellipsis,
 *       chevrons, arrow glyphs. These carry no meaning ASCII cannot, they arrive by autocorrect and
 *       copy-paste rather than by decision, and they were the actual sprawl: 589 occurrences across
 *       the rendered surface before the sweep.</li>
 *   <li><b>Letterform icons are not.</b> A checkmark, triangle, lock or pencil typed as a character
 *       is an icon pretending to be text. Screen readers announce them inconsistently or not at
 *       all, and lucide-react is already a dependency. This is an accessibility rule wearing a
 *       charset rule's clothes.</li>
 * </ul>
 *
 * <p>Only STRING LITERALS and JSX TEXT are checked - what a user can actually read. Comments are on
 * the standing fold-on-touch rule and hold ~4100 occurrences that are nobody's emergency.
 */

/** dashboard/src - this file lives in src/test/, so one level up. */
const SRC = resolve(dirname(fileURLToPath(import.meta.url)), "..");

/** Ornament and letterform icons: never in rendered copy. The reason is per-character, on purpose. */
const FORBIDDEN: Record<string, string> = {
  "—": "em dash - use ' - '",
  "–": "en dash - use '-'",
  "·": "middot - use ' | ' between metadata, ', ' between list items",
  "‘": "curly quote - use '",
  "’": "curly quote - use '",
  "“": "curly quote - use \"",
  "”": "curly quote - use \"",
  "…": "ellipsis - use ...",
  "‹": "chevron - use '/' for a path, a ChevronRight icon for an affordance",
  "›": "chevron - use '/' for a path, a ChevronRight icon for an affordance",
  "→": "arrow glyph - use '->' in text, an icon on a control",
  "←": "arrow glyph - use an icon",
  "↓": "arrow glyph - use an icon",
  "⇒": "arrow glyph - use '=>'",
  " ": "non-breaking space - use a normal space",
  "✓": "checkmark - use a lucide Check icon",
  "✔": "checkmark - use a lucide Check icon",
  "✗": "cross - use a lucide X icon",
  "✖": "cross - use a lucide X icon",
  "✚": "plus glyph - use a lucide Plus icon",
  "✎": "pencil glyph - use a lucide Pencil icon",
  "▲": "triangle - use a lucide ChevronUp / TrendingUp icon",
  "▼": "triangle - use a lucide ChevronDown / TrendingDown icon",
  "▴": "triangle - use a lucide ChevronUp icon",
  "▾": "triangle - use a lucide ChevronDown icon",
  "▸": "triangle - use a lucide ChevronRight icon",
  "∅": "empty set - use a lucide CircleSlash icon",
  "•": "bullet - use '-'",
  "┊": "box drawing - use '|'",
  "️": "variation selector - drop it",
  "＝": "fullwidth equals - use '='",
};

/** Maths and the two symbols that only exist as symbols. Allowed wherever they explain something. */
const ALLOWED_NOTATION = new Set([
  ..."αβμσλθΔΣΠ",          // the bandit's own alphabet
  ..."√±≥≤≈≠×÷−∞∫∂",       // operators and comparisons
  ..."₀₁₂₃₄₅₆₇₈₉ᵢⱼₖₙ",     // subscripts: μ₁, σ₂, and the summation index pᵢ
  ..."⁰¹²³⁴⁵⁶⁷⁸⁹",         // superscripts: σ²
  ..."°′″",  // degree, prime, double prime
]);

/** Split a source file into comment / string / code(JSX text) regions. */
function zones(src: string): { start: number; end: number; kind: "comment" | "string" }[] {
  const out: { start: number; end: number; kind: "comment" | "string" }[] = [];
  let i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i];
    if (c === "/" && src[i + 1] === "/") {
      let j = src.indexOf("\n", i);
      if (j === -1) j = n;
      out.push({ start: i, end: j, kind: "comment" });
      i = j;
      continue;
    }
    if (c === "/" && src[i + 1] === "*") {
      let j = src.indexOf("*/", i + 2);
      j = j === -1 ? n : j + 2;
      out.push({ start: i, end: j, kind: "comment" });
      i = j;
      continue;
    }
    if (c === '"' || c === "'" || c === "`") {
      let j = i + 1;
      while (j < n) {
        if (src[j] === "\\") { j += 2; continue; }
        if (src[j] === c) break;
        if (c !== "`" && src[j] === "\n") break;
        j++;
      }
      out.push({ start: i, end: Math.min(j + 1, n), kind: "string" });
      i = Math.min(j + 1, n);
      continue;
    }
    i++;
  }
  return out;
}

function sourceFiles(dir: string, acc: string[] = []): string[] {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) sourceFiles(p, acc);
    else if (/\.(ts|tsx|css)$/.test(p)) acc.push(p);
  }
  return acc;
}

/** Every non-ASCII character in rendered copy (string literals + JSX text), with its location. */
function renderedNonAscii(): { file: string; line: number; char: string }[] {
  const hits: { file: string; line: number; char: string }[] = [];
  for (const file of sourceFiles(SRC)) {
    // This test's own tables list the forbidden characters by hand; it cannot police itself.
    if (file.endsWith("renderedCharset.test.ts")) continue;
    const src = readFileSync(file, "utf8");
    const commentRanges = zones(src).filter((z) => z.kind === "comment");
    const inComment = (idx: number) => commentRanges.some((z) => idx >= z.start && idx < z.end);
    for (let i = 0; i < src.length; i++) {
      if (src.charCodeAt(i) > 127 && !inComment(i)) {
        hits.push({
          file: relative(SRC, file),
          line: src.slice(0, i).split("\n").length,
          char: src[i],
        });
      }
    }
  }
  return hits;
}

describe("the rendered-copy charset rule", () => {
  const hits = renderedNonAscii();

  it("carries no typographic ornament or letterform icons in anything a user reads", () => {
    const offenders = hits
      .filter((h) => FORBIDDEN[h.char] !== undefined)
      .map((h) => `${h.file}:${h.line}  ${JSON.stringify(h.char)}  ${FORBIDDEN[h.char]}`);
    expect(offenders, `\n${offenders.join("\n")}\n`).toEqual([]);
  });

  it("allows mathematical notation, because these pages explain a bandit", () => {
    // Not a formality: this asserts the rule is the NARROW one. If someone later "fixes" the
    // charset by stripping alpha and beta out of the reading guides, this reddens and says why.
    const notation = hits.filter((h) => ALLOWED_NOTATION.has(h.char));
    expect(notation.length).toBeGreaterThan(0);

    const files = new Set(notation.map((h) => h.file));
    expect([...files].some((f) => f.includes("BeliefState"))).toBe(true);
  });

  it("has no non-ASCII character that is neither forbidden nor a documented notation symbol", () => {
    // The catch-all: a new character has to be classified, not merely arrive.
    const unclassified = hits
      .filter((h) => FORBIDDEN[h.char] === undefined && !ALLOWED_NOTATION.has(h.char))
      .map((h) => `${h.file}:${h.line}  ${JSON.stringify(h.char)} (U+${h.char
        .codePointAt(0)!
        .toString(16)
        .toUpperCase()
        .padStart(4, "0")})`);
    expect(unclassified, `\nUnclassified: add to FORBIDDEN or ALLOWED_NOTATION.\n${unclassified.join("\n")}\n`)
      .toEqual([]);
  });
});
