import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useAuth } from "@/auth/AuthContext";
import { operator } from "@/lib/operator";
import { reviewAttestation, type Attestation } from "@/lib/recovery";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
export default function RecoveryAssistant() {
  const { me } = useAuth();
  const q = useQuery({
    queryKey: ["budget-trust"],
    queryFn: operator.trust,
    enabled: me?.role === "ADMIN",
    refetchOnWindowFocus: false,
  });
  const [tag, setTag] = useState("");
  const [evidence, setEvidence] = useState("");
  const [balances, setBalances] = useState("");
  const [review, setReview] = useState<Attestation | null>(null);
  const [ack, setAck] = useState(false);
  const [typed, setTyped] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  if (me?.role !== "ADMIN")
    return <p role="alert">Recovery requires a gateway administrator.</p>;
  const row = q.data?.find((r) => r.tag === tag);
  const invalidate = () => {
    setReview(null);
    setAck(false);
    setTyped("");
    setError("");
    setNotice("");
  };
  async function attest() {
    if (!review || !ack || typed !== tag || busy) return;
    setBusy(true);
    setError("");
    try {
      const fresh = await operator.trust();
      const current = fresh.find((r) => r.tag === tag);
      if (
        !current ||
        current.generation !== review.expected_generation ||
        !["FENCED", "RECOVERING"].includes(current.state)
      )
        throw new Error(
          "Trust state changed. Refresh and review new recovery evidence before proceeding.",
        );
      const result = await operator.attest(tag, review);
      setReview(null);
      setAck(false);
      setTyped("");
      setNotice(
        `Attestation accepted for ${result.tag}, generation ${result.generation}. Refresh and verify activation, accounting and admission separately; this is not proof of completed recovery.`,
      );
      await q.refetch();
    } catch (e) {
      setReview(null);
      setAck(false);
      setTyped("");
      setError(
        `${(e as Error).message} Do not blindly retry: check the trust inventory and audit history first.`,
      );
      await q.refetch();
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="space-y-6">
      <header>
        <PageTitle page="budget-trust">Budget recovery assistant</PageTitle>
        <p className="text-sm text-ink-soft">
          Review durable evidence before attesting balances. This workflow can
          reopen spending.
        </p>
      </header>
      <section className="collection-toolbar space-y-3">
        <h2 className="font-semibold">Before you proceed</h2>
        <ol className="list-decimal pl-5 text-sm space-y-2">
          <li>
            Follow the recovery runbook, preserve the failure-point stores and
            journal, and identify the recovery point.
          </li>
          <li>
            Reconcile durable charges, reservations, pending delivery and
            preserved adjustments. A counter-to-ledger gap cannot identify lost
            usage.
          </li>
          <li>
            Obtain reviewed balances for the exact tag and generation. This form
            does not calculate them or prove completeness.
          </li>
          <li>
            Do not recover a qualification or production instance during an
            active test without coordinating that operation.
          </li>
        </ol>
        <Button
          variant="outline"
          disabled={busy}
          onClick={() => {
            invalidate();
            void q.refetch();
          }}
        >
          Refresh trust inventory
        </Button>
      </section>
      {q.isError && (
        <QueryProblem
          title="Could not verify recovery state"
          onRetry={() => void q.refetch()}
        />
      )}
      {notice && (
        <p role="status" className="collection-toolbar">
          {notice}
        </p>
      )}
      <section className="collection-toolbar space-y-4">
        <label className="block text-sm">
          Fenced budget tag
          <select
            className="studio-select mt-2 block w-full"
            disabled={busy}
            value={tag}
            onChange={(e) => {
              setTag(e.target.value);
              invalidate();
            }}
          >
            <option value="">Choose a tag</option>
            {q.data
              ?.filter((r) => ["FENCED", "RECOVERING"].includes(r.state))
              .map((r) => (
                <option key={r.tag} value={r.tag}>
                  {r.tag} | generation {r.generation} | {r.state} /{" "}
                  {r.activation}
                </option>
              ))}
          </select>
        </label>
        <label className="block text-sm">
          Durable evidence reference
          <input
            className="studio-select mt-2 block w-full"
            disabled={busy}
            value={evidence}
            onChange={(e) => {
              setEvidence(e.target.value);
              invalidate();
            }}
            placeholder="Incident / recovery evidence location"
          />
        </label>
        <label className="block text-sm">
          Reviewed counter balances (JSON, integer micros)
          <textarea
            className="mt-2 w-full h-40 border border-hairline rounded-xl p-3 font-data text-xs"
            disabled={busy}
            value={balances}
            onChange={(e) => {
              setBalances(e.target.value);
              invalidate();
            }}
          />
        </label>
        <p className="text-xs">
          No balances are inferred or prefilled. Values beyond JavaScript's
          safe-integer range must use a precise operator API client instead.
        </p>
        <Button
          disabled={busy || q.isError || !row}
          onClick={() => {
            try {
              if (!row) throw new Error("Select a current tag");
              setReview(reviewAttestation(row, evidence, balances));
              setAck(false);
              setTyped("");
              setError("");
            } catch (e) {
              setError((e as Error).message);
            }
          }}
        >
          Review attestation
        </Button>
      </section>
      {error && (
        <p role="alert" className="text-danger">
          {error}
        </p>
      )}
      {review && (
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">Final review</h2>
          <pre className="overflow-auto text-xs">
            {JSON.stringify(review, null, 2)}
          </pre>
          <label className="block text-sm">
            <input
              type="checkbox"
              checked={ack}
              disabled={busy}
              onChange={(e) => setAck(e.target.checked)}
            />{" "}
            I verified the evidence and complete balances for this recovery
            generation.
          </label>
          <label className="block text-sm">
            Type the exact tag to confirm
            <input
              className="studio-select mt-2 block w-full"
              disabled={busy}
              value={typed}
              onChange={(e) => setTyped(e.target.value)}
            />
          </label>
          <Button
            disabled={!ack || typed !== tag || busy || q.isError}
            onClick={() => void attest()}
          >
            {busy ? "Submitting once..." : "Attest reviewed balances"}
          </Button>
          <p className="text-xs">
            No automatic retry. A conflict or uncertain response invalidates
            this review. After acceptance, independently verify inventory,
            audit, reconciliation and controlled request admission.
          </p>
        </section>
      )}
    </div>
  );
}
