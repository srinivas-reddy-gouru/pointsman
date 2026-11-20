import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { registrySummary } from "@/lib/registry";
import { canIssueKey, useSetupJourney, type Recipe } from "@/lib/setupJourney";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { RecordedRequestCheck, RequestCorrelation } from "@/components/workspace/RecordedRequestCheck";
import { SharedBudgetGuide, AdaptiveRecipe } from "@/components/workspace/SetupRecipes";

export default function GetStarted() {
  const { me } = useAuth();
  const guide = useSetupJourney();
  const [localRecipe, setLocalRecipe] = useState<Recipe>("request");
  const recipe = guide?.recipe ?? localRecipe;
  const admin = me?.role === "ADMIN";
  const canIssue = !!me && canIssueKey(me);
  const inventory = useQuery({ queryKey: ["registry-summary", me?.accountId], queryFn: registrySummary, enabled: admin });
  function inventoryText() {
    if (!admin) return "Provider and model registration belongs to the gateway administrator. Ask for a model usable by your application's key.";
    if (inventory.isError) return "Inventory unavailable. This is not evidence of an empty installation.";
    if (!inventory.data || inventory.isFetching) return "Reading inventory; configuration is not yet verified.";
    return `${inventory.data.enabledProviders} enabled providers and ${inventory.data.enabledModels} enabled models on enabled providers. ${inventory.data.enabledProviders === 0 || inventory.data.enabledModels === 0 ? "Configuration is incomplete in this inventory." : "Configuration exists; it may belong to other applications."} Enabled rows do not prove credential health or this user's setup.`;
  }
  return <div className="space-y-6">
    <header><PageTitle page="start">Get started with Pointsman</PageTitle>
      <p className="max-w-[74ch] text-sm leading-6 text-ink-soft">A gateway sits between your application and model providers. It checks access and limits, selects an eligible route, and records available outcomes. Choose a recipe; every provider request remains an explicit action.</p></header>
    <nav aria-label="Choose a setup recipe" className="flex flex-wrap gap-3">{([
      ["request", "First application request"], ["budget", "Protect a shared budget"], ["routing", "Consider adaptive routing"],
    ] as const).map(([id,label]) => <Button key={id} variant={recipe === id ? "default" : "outline"} aria-pressed={recipe === id} onClick={() => {setLocalRecipe(id); guide?.choose(id);}}>{label}</Button>)}</nav>
    {recipe === "request" && <>
      <section className="collection-toolbar space-y-3"><h2 className="font-semibold">Connect, Authorize, Send, Inspect</h2>
        <p className="text-sm leading-6">Provider credentials let the gateway contact an upstream service; provision them in the deployment secret system and register the supported reference. Model registrations describe that service's callable models, capabilities and declared prices, not secrets. Console login authorizes a person to manage or view this gateway. An application virtual key authorizes calls to /v1 within its own scope.</p>
        <p role="status" className="text-sm">{inventoryText()}</p>
        {admin && inventory.data && <p className="text-xs text-ink-soft">Inventory read at {new Date(inventory.dataUpdatedAt).toISOString()}. This is a configuration observation, not behavior verification.</p>}
        {inventory.isError && admin && <QueryProblem title="Could not verify setup inventory" onRetry={() => void inventory.refetch()} />}
      </section>
      <ol className="grid gap-4 md:grid-cols-2">{[
        {title:"Connect", detail: admin ? "Review one provider's adapter and credential reference, then register its model with accurate capabilities and prices. Save and read the row back. A failed save leaves a draft; a successful save is configuration, not health. Probing is explicit and may transmit data and incur spend." : "Ask a gateway administrator to connect a provider and register a model. Your role does not permit registry changes; this is an authorization boundary, not a broken installation.", path:admin?"/connect/providers":"/connect/playground", action:admin?"Review providers":"Check models with an application key"},
        {title:"Authorize", detail:canIssue?"Issue or review a key for the intended organization/application. Workspace members use their authorized placement. Parent allowlists and limits still apply. Copy a newly issued secret once and keep it securely; the guide never stores it.":"This read-only account cannot issue keys without a workspace membership. Ask an administrator or an authorized workspace member for an appropriately scoped application key.", path:canIssue?"/connect/keys":"/observe/requests", action:canIssue?"Review application keys":"Inspect existing requests"},
        {title:"Send", detail:"In Playground, apply the intended virtual key and choose from the catalog read with that key. The administrator's registry is not caller access. Review the prompt and click Send deliberately; it can transmit data and incur charges. No request is sent by this guide.", path:"/connect/playground", action:"Open Playground"},
        {title:"Inspect", detail:"Copy response correlation, open Requests, locate the numeric ledger ID and verify that exact record. Recording may be delayed. A recorded 2xx status does not establish stream completion, billing settlement or answer quality.", path:"/observe/requests", action:"Find the request"},
      ].map(step => <li key={step.title} className="collection-toolbar space-y-3"><h2 className="text-lg font-semibold">{step.title}</h2><p className="text-sm leading-6 text-ink-soft">{step.detail}</p><Button asChild variant="outline"><Link to={step.path}>{step.action}</Link></Button>{step.title === "Connect" && admin && <Link className="ml-3 text-sm underline" to="/connect/models">Review model registrations</Link>}</li>)}</ol>
      <RequestCorrelation />
      {me && <RecordedRequestCheck key={me.accountId} account={me.accountId} />}
    </>}
    {recipe === "budget" && <SharedBudgetGuide admin={admin} canManage={canIssue} />}
    {recipe === "routing" && <AdaptiveRecipe admin={admin} />}
  </div>;
}
