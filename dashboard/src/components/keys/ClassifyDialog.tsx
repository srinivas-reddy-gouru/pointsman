import { useState } from "react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { ApiError } from "@/lib/api";
import { accounts } from "@/lib/accounts";
import { keys, type Key } from "@/lib/keys";

/**
 * Settles an UNCLASSIFIED key, once (V34). Only ever opened for unclassified keys - a declared
 * kind offers NO affordance at all (the inherited-rule shape: if it cannot be done, do not
 * offer it), and the server's 409 backs that if something slips through.
 *
 * Resolving to personal names an account. The accounts read is operator-only, so the picker
 * degrades honestly for tenant roles: a plain account-id field, validated by the server.
 */
export function ClassifyDialog({ keyRow, onClose, onDone }: {
  keyRow: Key; onClose: () => void; onDone: () => void;
}) {
  const [choice, setChoice] = useState<"personal" | "service" | "">("");
  const [ownerId, setOwnerId] = useState("");

  const accountsQ = useQuery({ queryKey: ["accounts"], queryFn: accounts.list, retry: false });

  const classify = useMutation({
    mutationFn: () => keys.classify(keyRow.id, choice === "personal"
      ? { kind: "personal", owner_account_id: ownerId }
      : { kind: "service" }),
    onSuccess: onDone,
  });

  const ready = choice === "service" || (choice === "personal" && ownerId.trim() !== "");

  return (
    <Dialog open onOpenChange={(open) => !open && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader><DialogTitle>Classify {keyRow.key_prefix}...</DialogTitle></DialogHeader>

        <p className="text-[12.5px] text-ink-soft">
          This key predates the personal/service distinction, so nobody was asked whose it is.
          The answer is permanent: to change it later, reissue the key.
        </p>

        <div className="grid grid-cols-1 gap-2">
          <button type="button" onClick={() => setChoice("personal")} aria-pressed={choice === "personal"}
            className={"rounded-control border p-2.5 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary "
              + (choice === "personal" ? "border-primary bg-primary/5" : "border-hairline")}>
            <div className="text-[12.5px] font-medium">Personal</div>
            <p className="text-xs text-ink-faint">
              Bounded by one person's account. Stops working when that account is disabled.
            </p>
          </button>
          <button type="button" onClick={() => setChoice("service")} aria-pressed={choice === "service"}
            className={"rounded-control border p-2.5 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary "
              + (choice === "service" ? "border-primary bg-primary/5" : "border-hairline")}>
            <div className="text-[12.5px] font-medium">Service</div>
            <p className="text-xs text-ink-faint">
              Belongs to the scope. Keeps working when people leave.
            </p>
          </button>
        </div>

        {choice === "personal" && (
          <div className="space-y-1.5">
            <Label htmlFor="cls-owner">Owner</Label>
            {accountsQ.data ? (
              <select id="cls-owner" value={ownerId} onChange={(e) => setOwnerId(e.target.value)}
                className="w-full rounded-control border border-hairline bg-surface px-2.5 py-2 text-[13px] text-ink">
                <option value="">Choose an account...</option>
                {accountsQ.data.map((a) => (
                  <option key={a.id} value={a.id}>{a.username}{a.enabled ? "" : " (disabled)"}</option>
                ))}
              </select>
            ) : (
              <>
                <Input id="cls-owner" value={ownerId} onChange={(e) => setOwnerId(e.target.value)}
                  placeholder="account id" className="font-data" />
                <p className="text-[11px] text-ink-faint">
                  Your role cannot list accounts, so the owner's account id must be pasted here.
                  The server checks it exists.
                </p>
              </>
            )}
          </div>
        )}

        {classify.error instanceof ApiError && (
          <p role="alert" className="text-[12.5px] font-medium text-danger">{classify.error.message}</p>
        )}

        <div className="flex justify-end gap-2 pt-1">
          <Button variant="outline" onClick={onClose} disabled={classify.isPending}>Cancel</Button>
          <Button data-testid="classify-submit" onClick={() => classify.mutate()}
            disabled={!ready || classify.isPending}>
            {classify.isPending ? "Classifying..." : "Classify key"}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  );
}
