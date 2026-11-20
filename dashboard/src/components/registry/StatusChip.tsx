import { Badge } from "@/components/ui/badge";
import type { Lifecycle } from "@/lib/registry";

/**
 * The three registry status chips — one component, three variants, all
 * token-tinted (no ad-hoc colors). Copy is written from the operator's side:
 * a chip states what IS and, when amber/red, names the thing to fix.
 */

/** credential_resolves → does the env var behind credential_ref exist? */
export function CredentialChip({
  resolves,
  credentialRef,
}: {
  resolves: boolean;
  credentialRef: string | null;
}) {
  if (!credentialRef) {
    // no row credential_ref = a built-in adapter that reads its own key from the gateway's environment
    // (e.g. OPENAI_API_KEY); the registry cannot see whether that variable is set, so this chip says so
    return (
      <Badge variant="neutral" data-testid="credential-chip-adapter"
          title="The built-in adapter reads its key from the gateway environment; its presence is not checked here. Probe the provider to confirm.">
        adapter env key - not checked
      </Badge>
    );
  }
  return resolves ? (
    <Badge variant="ok" data-testid="credential-chip-ok">env set</Badge>
  ) : (
    <Badge variant="warn" data-testid="credential-chip-missing">
      env missing - <span className="font-data">{credentialRef}</span>
    </Badge>
  );
}

/** probe_status: "ok" | "failed: <reason>" | null (never probed). */
export function ProbeChip({
  status,
  probedAt,
}: {
  status: string | null;
  probedAt: string | null;
}) {
  if (!status) {
    return <Badge variant="neutral">never probed</Badge>;
  }
  const ok = status === "ok";
  const when = probedAt ? new Date(probedAt).toLocaleString() : null;
  return (
    <Badge variant={ok ? "ok" : "danger"} title={when ? `probed ${when}` : undefined}
        data-testid={ok ? "probe-chip-ok" : "probe-chip-failed"}>
      {ok ? "probe ok" : status}
    </Badge>
  );
}

export function LifecycleBadge({ lifecycle }: { lifecycle: Lifecycle | null }) {
  const effective = lifecycle ?? "ACTIVE";
  const variant = effective === "ACTIVE" ? "ok" : effective === "DEPRECATED" ? "warn" : "neutral";
  return <Badge variant={variant}>{effective.toLowerCase()}</Badge>;
}
