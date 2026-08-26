/**
 * The swappable wordmark slot: a geometric gate/threshold mark + "Pointsman"
 * in Geist. The product has its name now - this is the ONE component that
 * carries it. (Same mark as the design prototype.)
 */
export function Wordmark({ compact = false }: { compact?: boolean }) {
  return (
    <div className="flex items-center gap-2.5 select-none">
      <svg width="24" height="24" viewBox="0 0 26 26" fill="none" aria-hidden="true">
        <defs>
          <linearGradient id="wm-g" x1="0" y1="0" x2="26" y2="26">
            <stop stopColor="var(--color-primary)" />
            <stop offset="1" stopColor="var(--color-aurora-violet)" />
          </linearGradient>
        </defs>
        <rect x="3.5" y="3.5" width="19" height="19" rx="6" stroke="url(#wm-g)" strokeWidth="2" />
        <path d="M13 3.5V22.5" stroke="url(#wm-g)" strokeWidth="2" opacity=".35" />
        <circle cx="18.5" cy="13" r="2.4" fill="url(#wm-g)" />
      </svg>
      {!compact && <span className="text-base font-semibold tracking-tight text-ink">Pointsman</span>}
    </div>
  );
}
