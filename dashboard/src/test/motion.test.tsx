/**
 * The motion SYSTEM's contract (tokens → primitives → inherited):
 *  · the tokens exist in the theme (easing + the two density durations);
 *  · the dialog primitive carries the data-[state] enter/exit animation — a
 *    vendor refresh that drops it silently reverts to snap-open (the original
 *    bug), so this pins it at render level;
 *  · the select dropdown carries the same convention (source-level pin);
 *  · the global prefers-reduced-motion guard collapses animations/transitions.
 *
 * Mutations:
 *  · M-SNAP: remove the data-[state] animation classes from dialog.tsx →
 *    the rendered-dialog assertion reddens.
 *  · M-MOTIONSICK: delete the global reduced-motion block from index.css →
 *    the reduced-motion assertion reddens.
 */
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import { Dialog, DialogContent, DialogTitle } from "@/components/ui/dialog";

// read as FILES, not vite imports: the vitest config sets css:false (imports
// of .css resolve empty), and ?raw doesn't bypass that for stylesheets.
// vitest transforms import.meta.url off the file: scheme — resolve from the
// package root (vitest's cwd) instead.
const css = readFileSync(resolve(process.cwd(), "src/index.css"), "utf8");
const selectSource = readFileSync(resolve(process.cwd(), "src/components/ui/select.tsx"), "utf8");

describe("motion tokens (the shared vocabulary)", () => {
  it("theme defines the character: soft-landing enters, quicker exits, density durations", () => {
    // THE curve — gentle deceleration into place, never linear, never springy
    expect(css).toMatch(/--ease-out:\s*cubic-bezier\(0\.16, 1, 0\.3, 1\)/);
    expect(css).toMatch(/--ease-exit:\s*cubic-bezier/);
    expect(css).toMatch(/--duration-fast:\s*150ms/);
    // exits leave a touch faster than things arrive
    expect(css).toMatch(/--duration-exit:\s*120ms/);
    expect(css).toMatch(/--duration-moment:\s*350ms/);
  });

  it("the animate-* vocabulary is token-driven (no ad-hoc durations in the entries)", () => {
    for (const name of ["overlay-in", "overlay-out", "pop-in", "pop-out", "drop-in", "drop-out", "expand-in", "rise-in"]) {
      expect(css).toContain(`--animate-${name}:`);
    }
    // every entry rides the tokens, not literals — ins decelerate, outs exit quicker
    expect(css).toMatch(/--animate-pop-in: pop-in var\(--duration-fast\) var\(--ease-out\)/);
    expect(css).toMatch(/--animate-pop-out: pop-out var\(--duration-exit\) var\(--ease-exit\)/);
    expect(css).toMatch(/--animate-rise-in: rise-in var\(--duration-moment\) var\(--ease-out\)/);
  });
});

describe("the dialog primitive animates (the settings-snap fix, pinned)", () => {
  it("an open dialog's content and overlay carry the data-[state] animation classes", () => {
    render(
      <Dialog open>
        <DialogContent aria-describedby={undefined}>
          <DialogTitle>Pinned</DialogTitle>
        </DialogContent>
      </Dialog>
    );
    const content = screen.getByRole("dialog");
    expect(content.className).toContain("data-[state=open]:animate-pop-in");
    expect(content.className).toContain("data-[state=closed]:animate-pop-out");
    // the overlay is the content's sibling in the portal
    const overlay = content.parentElement?.querySelector('[class*="animate-overlay-in"]');
    expect(overlay, "overlay carries the fade animation").toBeTruthy();
  });

  it("the select dropdown carries the same data-[state] convention", () => {
    expect(selectSource).toContain("data-[state=open]:animate-drop-in");
    expect(selectSource).toContain("data-[state=closed]:animate-drop-out");
  });
});

describe("reduced motion (non-negotiable)", () => {
  it("one global guard collapses animations AND transitions, and stills the aurora", () => {
    const guard = css.split("@media (prefers-reduced-motion: reduce)")[1] ?? "";
    expect(guard).toContain("animation-duration: 0.01ms !important");
    expect(guard).toContain("transition-duration: 0.01ms !important");
    expect(guard).toContain(".aurora-blob { animation: none !important; }");
  });
});
