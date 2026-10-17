import { useEffect, useMemo, useState } from "react";
import { Link, useLocation } from "react-router-dom";
import type { Me } from "@/lib/api";
import { Button } from "@/components/ui/button";

import { useSetupJourney, SetupJourneyContext, journeyStorageKey, canIssueKey, type Preferences, type RequestReceipt, type Journey } from "@/lib/setupJourney";
const DEFAULT: Preferences = { recipe: "request", dismissed: false };

function load(key: string): Preferences {
  try {
    const value = JSON.parse(localStorage.getItem(key) ?? "null");
    return { recipe: ["request", "budget", "routing"].includes(value?.recipe) ? value.recipe : "request", dismissed: value?.dismissed === true };
  } catch { return DEFAULT; }
}

/** Key the provider by account at the shell boundary, clearing all transient request state. */
export function SetupJourneyProvider({ account, children }: { account: string; children: React.ReactNode }) {
  const key = journeyStorageKey(account, window.location.origin);
  const [preferences, setPreferences] = useState(() => load(key));
  const [receipt, remember] = useState<RequestReceipt | null>(null);
  useEffect(() => {
    try { localStorage.setItem(key, JSON.stringify({ recipe: preferences.recipe, dismissed: preferences.dismissed })); }
    catch { /* A blocked storage area leaves an ordinary in-memory guide. */ }
  }, [key, preferences]);
  const value = useMemo<Journey>(() => ({ ...preferences, receipt, remember,
    choose: recipe => setPreferences({recipe, dismissed: false}),
    dismiss: dismissed => setPreferences(p => ({...p, dismissed})),
  }), [preferences, receipt]);
  return <SetupJourneyContext.Provider value={value}>{children}</SetupJourneyContext.Provider>;
}


export function SetupJourneyStrip({ me }: { me: Me }) {
  const guide = useSetupJourney();
  const { pathname } = useLocation();
  if (!guide) return null;
  if (guide.dismissed) return <div className="mb-4"><Button variant="ghost" size="sm" onClick={() => guide.dismiss(false)}>Show setup guide</Button></div>;
  const steps = guide.recipe === "request" ? [
    {label: "Connect", path: me.role === "ADMIN" ? "/connect/providers" : "/connect/start", matches: ["/connect/start", "/connect/providers", "/connect/models", "/connect/catalog"], next: me.role === "ADMIN" ? "Review provider and model configuration" : "Review setup and ask your administrator about provider access"},
    {label: "Authorize", path: canIssueKey(me) ? "/connect/keys" : "/connect/start", matches: ["/connect/keys"], next: canIssueKey(me) ? "Review the application's key, scope and allowed models" : "Ask an administrator or workspace member to issue an application key"},
    {label: "Send", path: "/connect/playground", matches: ["/connect/playground"], next: "Use the intended application key; sending is explicit and may cost money"},
    {label: "Inspect", path: "/observe/requests", matches: ["/observe/requests", "/observe/investigate"], next: "Find the numeric ledger ID and verify that exact record"},
  ] : guide.recipe === "budget" ? [
    {label: "Understand ceilings", path: "/connect/start", matches: ["/connect/start"], next: "Read the shared-budget example"},
    {label: "Review limits", path: me.role === "ADMIN" ? "/control/budgets" : canIssueKey(me) ? "/admin-area" : "/connect/start", matches: ["/control/budgets", "/admin-area", "/admin-area/scopes"], next: "Review authorized scope rules, units and windows"},
    {label: "Inspect refusal", path: "/observe/requests", matches: ["/observe/requests", "/observe/investigate"], next: "Inspect existing refusal evidence; no test request is sent by this guide"},
  ] : [
    {label: "Define workload", path: "/connect/start", matches: ["/connect/start"], next: "Name the workload and incumbent; decide what evidence you need"},
    {label: "Inspect evidence", path: "/observe/learning", matches: ["/observe/learning"], next: "Review available cost, latency and quality coverage; missing feedback is unknown"},
    {label: "Review draft", path: me.role === "ADMIN" ? "/control/routing" : "/connect/start", matches: ["/control/routing"], next: me.role === "ADMIN" ? "Choose a supported strategy deliberately, review and follow deployment instructions" : "Ask the gateway administrator to review a routing draft"},
  ];
  const current = steps.findIndex(step => step.matches.some(path => pathname === path || pathname.startsWith(`${path}/`)));
  const step = steps[Math.max(0, current)];
  return <aside aria-label="Setup journey" className="mb-5 space-y-3 border-b border-hairline pb-4 text-sm">
    <div className="flex flex-wrap items-center justify-between gap-2"><Link to="/connect/start" className="font-medium underline">Setup recipes</Link><Button variant="ghost" size="sm" onClick={() => guide.dismiss(true)}>Hide guide</Button></div>
    <nav aria-label="Journey steps" className="flex flex-wrap gap-x-5 gap-y-2">{steps.map((item, i) => <Link key={item.label} to={item.path} aria-current={i === current ? "step" : undefined} className={i === current ? "font-semibold text-primary-deep underline" : "text-ink-soft underline"}>{item.label}</Link>)}</nav>
    <p className="text-xs text-ink-soft">Next: {step.next}. These are directions, not completion checkmarks.</p>
  </aside>;
}
