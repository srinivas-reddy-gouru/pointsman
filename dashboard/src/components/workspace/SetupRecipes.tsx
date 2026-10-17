import { Link } from "react-router-dom";
import { Button } from "@/components/ui/button";

const DOCS = "https://github.com/srinivas-reddy-gouru/pointsman/blob/main/docs/";

export function SharedBudgetGuide({ admin, canManage = true }: { admin?: boolean; canManage?: boolean }) {
  return <section className="collection-toolbar space-y-4" aria-label="Shared budget recipe">
    <h2 className="font-semibold">Protect a shared budget</h2>
    <p className="max-w-[75ch] text-sm leading-6">Gateway-wide ceilings are shared across organizations. Organization, application, user and key rules can add their own ceilings. A reservation sets aside an estimated amount before dispatch; later accounting has its own evidence. It is not an invoice guarantee.</p>
    <p className="text-sm leading-6"><b>Example (sample amounts):</b> a key can have $40 remaining while its organization has only $5. A request needing a $6 reservation can be refused at the organization. Nested ceilings are not balances to add together. Different windows cannot be reduced to the smallest displayed number.</p>
    <ol className="list-decimal space-y-2 pl-5 text-sm leading-6">
      <li>Review two application keys under one organization. Each can have its own rule while sharing the organization's counter. Ask an authorized administrator to change limits if your role is read-only.</li>
      <li>Inspect explicitly set and inherited values with their units and windows. Use the server's binding scope and rule references where supplied. Missing usage, reservation, reset or remaining fields stay unknown; this guide computes no effective limit.</li>
      <li>With the tree path off, mirrored fixed-chain rules still apply. A rule only on a deeper scope is preview evidence, not automatic request applicability. Management grants are separate from spending constraints.</li>
      <li>Inspect an existing refusal's scope/dimension headers and ledger evidence. No request is sent and no real budget is deliberately exhausted by this recipe.</li>
    </ol>
    <div className="flex flex-wrap gap-3">{canManage ? <Button asChild variant="outline"><Link to={admin ? "/control/budgets" : "/admin-area"}>Review authorized limits</Link></Button> : <p className="text-sm">Ask an authorized administrator to review limits for your application.</p>}<Button asChild variant="outline"><Link to="/observe/requests">Inspect recorded refusals</Link></Button>{admin && <Link className="self-center underline text-sm" to="/admin-area/scopes">Scope previews and grants</Link>}</div>
    <p className="text-xs"><a className="underline" href={`${DOCS}explanation/the-fixed-chain.md`}>Fixed-chain reference</a> | <a className="underline" href={`${DOCS}how-to/issue-keys-and-set-budgets.md`}>Key and budget guide</a></p>
  </section>;
}

export function AdaptiveRecipe({ admin }: { admin?: boolean }) {
  return <section className="collection-toolbar space-y-4" aria-label="Adaptive routing recipe">
    <h2 className="font-semibold">Decide when to try adaptive routing</h2>
    <ol className="list-decimal space-y-2 pl-5 text-sm leading-6">
      <li>Name a workload and its incumbent model. Define acceptable cost, latency and quality evidence before changing selection.</li>
      <li>Inspect available request outcomes, learning provenance and feedback coverage. Missing feedback is not proof of good quality. Recorded cost and latency alone do not judge an answer.</li>
      <li>Choose deliberately: a concrete model names a fixed selection (availability fallback can still substitute); weighted-random uses configured weights. Bandit groups support balanced and cost objectives. Inspect the current reference for eligibility, learning and objective semantics; quality-guarded routing remains experimental.</li>
      <li>Review a complete group draft, including all off-page members, objective, conditions and fallback. Export is a local draft; merge through the documented deployment path, restart as required and read current settings back before an explicit authorized request.</li>
    </ol>
    <p className="text-sm leading-6">Jev is optional task classification, not an answer-quality judgment or a prerequisite for the first request. It requires explicit tenant opt-in and consent to its data destination. This guide runs no evaluation or classifier and promises no best model, savings percentage or preserved quality.</p>
    <p className="text-xs text-ink-soft">Integration dependency: final provider/model cost-arm DTOs and learner semantics must be reconciled in the combined build. Follow the routing reference; this guide does not reinterpret rankings or qualify adaptive benefits.</p>
    <div className="flex flex-wrap gap-3"><Button asChild variant="outline"><Link to="/observe/learning">Inspect learning evidence</Link></Button>{admin ? <><Button asChild variant="outline"><Link to="/control/routing">Review routing and group drafts</Link></Button><Link to="/control/quality" className="self-center text-sm underline">Experimental quality evidence</Link></> : <p className="text-sm">Ask the gateway administrator to review and deploy a group draft; your scoped views do not grant global routing edits.</p>}</div>
    <p className="text-xs"><a className="underline" href={`${DOCS}routing-strategies.md`}>Supported strategies</a> | <a className="underline" href={`${DOCS}how-to/turn-on-outcome-learning.md`}>Outcome learning</a> | <a className="underline" href={`${DOCS}how-to/jev-routing.md`}>Optional Jev setup</a></p>
  </section>;
}
