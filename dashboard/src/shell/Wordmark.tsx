/**
 * The wordmark slot: a geometric gate/threshold mark, and whose console this is.
 *
 * <p>The mark is constant; the NAME beside it is not. A member of one organization sees that
 * organization, and whoever runs the platform sees "Pointsman" - see {@code useTenantName} for why
 * the branch is on role. Callers pass the resolved name; this component does no fetching, so the
 * login screen (where there is no identity yet, and no org) keeps the product name by simply not
 * passing one.
 *
 * <p>`pending` renders a placeholder of roughly name width rather than the product name. Showing
 * "Pointsman" and then replacing it with a customer's name is a visible flash of the wrong brand,
 * which is worse than a beat of nothing.
 */
export function Wordmark({ compact = false, name, pending = false }: {
  compact?: boolean; name?: string | null; pending?: boolean;
}) {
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
      {!compact && (pending
        ? <span aria-hidden className="h-4 w-24 animate-pulse rounded bg-hairline" />
        : <span className="truncate text-base font-semibold tracking-tight text-ink"
            title={name ?? "Pointsman"}>{name ?? "Pointsman"}</span>)}
    </div>
  );
}
