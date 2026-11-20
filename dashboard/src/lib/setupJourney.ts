import { createContext, useContext } from "react";
import type { Me } from "@/lib/api";
export type Recipe = "request" | "budget" | "routing";
export type Preferences = { recipe: Recipe; dismissed: boolean };
/** Correlation only, in memory. Never include a key, prompt, output or tenant identity. */
export type RequestReceipt = {
  requestId: string | null; gatewayRequestId: string | null;
  traceId: string | null; status: number; receivedAt: string;
};
export type Journey = Preferences & {
  receipt: RequestReceipt | null;
  choose: (recipe: Recipe) => void;
  dismiss: (hidden: boolean) => void;
  remember: (receipt: RequestReceipt | null) => void;
};
export const SetupJourneyContext = createContext<Journey | null>(null);
export const journeyStorageKey = (account: string, origin: string) => `pointsman.guide.v1:${origin}:${account}`;
export const canIssueKey = (me: Me) => me.role === "ADMIN" || me.role === "TENANT_ADMIN" || me.workspaces.length > 0;

export const useSetupJourney = () => useContext(SetupJourneyContext);
