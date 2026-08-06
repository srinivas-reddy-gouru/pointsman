import { Badge } from "@/components/ui/badge";
import type { Key } from "@/lib/keys";

/**
 * The kind cell (V34 surface). Three kinds, each rendered AS ITSELF:
 * service is a declaration somebody made; unclassified is the honest record that nobody was
 * asked - blurring them would undo the ruling that stamped old keys unclassified instead of
 * service. A personal key also says whose it is, since that is what bounds it now.
 */
export function KindCell({ k }: { k: Key }) {
  if (k.kind === "PERSONAL") {
    return (
      <div data-testid={`kind-${k.id}`}>
        <Badge variant="primary">personal</Badge>
        <div className="mt-0.5 text-[11px] text-ink-faint">
          {k.owner_username ? `bounded by ${k.owner_username}` : "bounded by its owner's account"}
        </div>
      </div>
    );
  }
  if (k.kind === "SERVICE") {
    return <div data-testid={`kind-${k.id}`}><Badge variant="neutral">service</Badge></div>;
  }
  return (
    <div data-testid={`kind-${k.id}`}>
      <Badge variant="warn">unclassified</Badge>
      <div className="mt-0.5 text-[11px] text-ink-faint">nobody was asked</div>
    </div>
  );
}
