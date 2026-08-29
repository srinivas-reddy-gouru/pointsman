import React from "react";
import { AlertTriangle } from "lucide-react";

/**
 * The dashboard's error boundaries — the page seam (primary) and the ruled chart exception
 * (Ruling U). Closes an OBSERVED defect: one wrong-shaped payload crashed a single component and
 * React unmounted the entire app to a white page.
 *
 * <p><b>Scope honesty:</b> React error boundaries catch RENDER-PHASE errors only — not event
 * handlers, not async callbacks, not code outside the React tree. That happens to be exactly the
 * white-screen class this closes; it does NOT make the dashboard unbreakable, and nothing here
 * claims otherwise.
 *
 * <p><b>Redact by default (invariant #5):</b> the rendered fallback carries the error's
 * CONSTRUCTOR NAME and a short correlation id only — never {@code error.message}, which can carry
 * interpolated request content. Full detail goes to the browser console (local to the operator);
 * the boundary never swallows silently.
 *
 * <p>Hand-rolled class component (boundaries require {@code getDerivedStateFromError} /
 * {@code componentDidCatch}; there is no hook equivalent) — no new dependency.
 */

export interface CaughtRenderError {
  /** The error's constructor name — class-level detail only, never the message. */
  name: string;
  /** A short correlation id the operator can quote; the console carries the full error under it. */
  id: string;
}

interface BoundaryProps {
  fallback: (caught: CaughtRenderError) => React.ReactNode;
  children: React.ReactNode;
}

interface BoundaryState {
  caught: CaughtRenderError | null;
}

export class ErrorBoundary extends React.Component<BoundaryProps, BoundaryState> {
  state: BoundaryState = { caught: null };

  static getDerivedStateFromError(error: unknown): BoundaryState {
    const name = error instanceof Error ? error.constructor.name : typeof error;
    const id = Math.random().toString(36).slice(2, 8);
    return { caught: { name, id } };
  }

  componentDidCatch(error: unknown, info: React.ErrorInfo) {
    // Loud locally, redacted in the DOM: the console gets everything, under the correlation id.
    console.error(`[render-error ${this.state.caught?.id ?? "?"}]`, error, info.componentStack);
  }

  render() {
    return this.state.caught ? this.props.fallback(this.state.caught) : this.props.children;
  }
}

/**
 * The page-seam fallback: names the failed page, points at the recovery path that is VISIBLY still
 * alive (the nav), and carries class-name + correlation-id detail only. Mounted inside AppShell's
 * pathname-keyed wrapper, so navigating anywhere resets the boundary — the nav IS the retry.
 */
export function PageFallback({ caught, pathname }: { caught: CaughtRenderError; pathname: string }) {
  return (
    <div data-testid="page-render-error"
      className="mx-auto mt-10 max-w-xl rounded-(--radius-card) border border-danger/30 bg-danger/5 px-6 py-10 text-center">
      <AlertTriangle aria-hidden className="mx-auto size-6 text-danger" />
      <h2 className="mt-3 text-lg font-semibold text-ink">This page hit a render error</h2>
      <p className="mx-auto mt-1.5 max-w-md text-[13px] leading-relaxed text-ink-soft">
        <span className="font-data">{pathname}</span> could not render. The rest of the dashboard is
        unaffected - use the navigation to keep working; returning here retries the page.
      </p>
      <p className="mt-3 font-data text-[11px] text-ink-faint">
        {caught.name} · ref {caught.id} - details in the browser console
      </p>
    </div>
  );
}

/**
 * Ruling U — the chart-slot boundary, the ONE granted exception to page-level-only. Chart-datum
 * crashes are the likeliest instance of this class, and degrading a whole page for one bad datum is
 * over-degradation. Conditions (all load-bearing, pinned):
 * <ul>
 *   <li>The fallback occupies the chart's slot and NAMES the failure — never blank space, never
 *       anything that reads as data.</li>
 *   <li>It is IMPOSSIBLE to confuse with an honest empty state ("learning hasn't arrived yet",
 *       "no bandit-routed traffic"): danger-toned, distinct copy, distinct test id. A crashed chart
 *       that looks like "no data yet" would be a lying surface on screens whose entire point is
 *       honesty about what they know.</li>
 *   <li>Captions, disclosures, and sibling charts keep rendering — that is the exception's
 *       justification.</li>
 * </ul>
 * NOT a precedent for wrapping panels generally — a dashboard that renders 80% and looks whole is a
 * lying surface.
 */
export function ChartBoundary({ height = 150, children }: { height?: number; children: React.ReactNode }) {
  return (
    <ErrorBoundary
      fallback={(caught) => (
        <div data-testid="chart-render-error" role="img" aria-label="chart failed to render"
          style={{ height }}
          className="flex items-center justify-center gap-2 rounded-(--radius-control) border border-dashed border-danger/40 bg-danger/5 text-[12.5px] text-danger">
          <AlertTriangle aria-hidden className="size-4" />
          <span>
            This chart couldn't be drawn - render error
            <span className="ml-1.5 font-data text-[11px] opacity-80">({caught.name} · ref {caught.id})</span>
          </span>
        </div>
      )}>
      {children}
    </ErrorBoundary>
  );
}
