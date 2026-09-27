/**
 * The wordmark slot: the Pointsman branching-route mark, and whose console this is.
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
      <span className="pointsman-brand-mark" aria-hidden="true">
        <img className="pointsman-mark-light" src="/brand/pointsman-mark.svg" width="32" height="32" alt="" />
        <img className="pointsman-mark-dark" src="/brand/pointsman-mark-dark.svg" width="32" height="32" alt="" />
      </span>
      {!compact && (pending
        ? <span aria-hidden className="h-4 w-24 animate-pulse rounded bg-hairline" />
        : <span className="truncate text-base font-semibold tracking-tight text-ink"
            title={name ?? "Pointsman"}>{name ?? "Pointsman"}</span>)}
    </div>
  );
}
