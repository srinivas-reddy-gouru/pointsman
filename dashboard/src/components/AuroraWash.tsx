import { cn } from "@/lib/utils";

/**
 * The "moment" treatment (density rule, low-density end): a full-bleed pale
 * aurora emerging from white and dissolving back to white. Sky → mint →
 * violet as LIGHT, never paint — low-alpha radial washes over the white
 * ground, drifting slowly (static under prefers-reduced-motion).
 *
 * Use on: login, empty states, wizard payoffs. Never behind dense data —
 * working pages get white + accent instead (see DESIGN.md).
 */
export function AuroraWash({
  className,
  children,
}: {
  className?: string;
  children?: React.ReactNode;
}) {
  return (
    <div className={cn("relative isolate overflow-hidden bg-ground", className)}>
      <div aria-hidden className="absolute inset-0 -z-10">
        {/* sky — upper left, the largest presence */}
        <div
          className="aurora-blob absolute -left-[20%] -top-[30%] h-[80%] w-[70%] rounded-full opacity-45 blur-3xl"
          style={{
            background:
              "radial-gradient(closest-side, var(--color-aurora-sky), transparent 70%)",
            animation: "aurora-drift-a 26s ease-in-out infinite",
          }}
        />
        {/* mint — lower center, the freshness (pulled up: it balances the sky
            instead of pooling in the footer) */}
        <div
          className="aurora-blob absolute -bottom-[22%] left-[18%] h-[70%] w-[60%] rounded-full opacity-35 blur-3xl"
          style={{
            background:
              "radial-gradient(closest-side, var(--color-aurora-mint), transparent 70%)",
            animation: "aurora-drift-b 32s ease-in-out infinite",
          }}
        />
        {/* violet — right edge, deliberately the smallest and palest */}
        <div
          className="aurora-blob absolute -right-[25%] top-[10%] h-[70%] w-[55%] rounded-full opacity-25 blur-3xl"
          style={{
            background:
              "radial-gradient(closest-side, var(--color-aurora-violet), transparent 70%)",
            animation: "aurora-drift-a 38s ease-in-out infinite reverse",
          }}
        />
        {/* the white veil: the wash EMERGES from white instead of sitting on it */}
        <div className="absolute inset-0 bg-[radial-gradient(120%_90%_at_50%_0%,rgb(255_255_255/0.55),transparent_55%)]" />
      </div>
      {children}
    </div>
  );
}

/**
 * The working-page accent (density rule, high-density end): a thin aurora
 * hairline — a 2px gradient line for page headers. The gradient reduced to
 * punctuation.
 */
export function AuroraHairline({ className }: { className?: string }) {
  return (
    <div
      aria-hidden
      className={cn("h-0.5 w-full", className)}
      style={{
        background:
          "linear-gradient(90deg, transparent, var(--color-aurora-sky) 20%, var(--color-aurora-mint) 50%, var(--color-aurora-violet) 80%, transparent)",
        opacity: 0.6,
      }}
    />
  );
}
