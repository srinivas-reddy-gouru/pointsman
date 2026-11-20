import { ContactRound, LifeBuoy, PackageCheck, Rocket, Search, Tags, UsersRound, Activity, ArrowLeftRight, BarChart3, Blocks, BookOpen, Boxes, BrainCircuit, Building2, CircleGauge, DatabaseZap, FileInput, Fingerprint, Gauge, GitBranch, KeyRound, Network, Play, PlugZap, Route, ScanLine, ShieldCheck, SlidersHorizontal, Sparkles, Timer, UserPlus, Users, Workflow, type LucideIcon } from "lucide-react";

type Identity = { icon: LucideIcon; eyebrow: string };
export const PAGE_IDENTITY: Record<string, Identity> = {
  capacity: { icon: CircleGauge, eyebrow: "Deployment capacity" },
  start: { icon: Rocket, eyebrow: "Setup recipes" },
  delivery: { icon: PackageCheck, eyebrow: "Configuration rollout" },
  jev: { icon: Tags, eyebrow: "Task classification" },
  investigate: { icon: Search, eyebrow: "Request investigation" },
  recovery: { icon: LifeBuoy, eyebrow: "Budget recovery" },
  accounts: { icon: ContactRound, eyebrow: "Console access" },
  members: { icon: UsersRound, eyebrow: "Workspace membership" },
  providers: { icon: PlugZap, eyebrow: "Model infrastructure" },
  models: { icon: Boxes, eyebrow: "Model infrastructure" },
  catalog: { icon: BookOpen, eyebrow: "Discover & compare" },
  playground: { icon: Play, eyebrow: "Request workspace" },
  keys: { icon: KeyRound, eyebrow: "Application access" },
  import: { icon: FileInput, eyebrow: "Registry setup" },
  readiness: { icon: ShieldCheck, eyebrow: "Instance operations" },
  studio: { icon: SlidersHorizontal, eyebrow: "Configuration workspace" },
  canvas: { icon: Workflow, eyebrow: "Request intelligence" },
  routing: { icon: Route, eyebrow: "Traffic control" },
  guardrails: { icon: ShieldCheck, eyebrow: "Safety & governance" },
  budgets: { icon: Gauge, eyebrow: "Spend & capacity" },
  cache: { icon: DatabaseZap, eyebrow: "Answer reuse" },
  retention: { icon: Timer, eyebrow: "Data lifecycle" },
  "model-defaults": { icon: Route, eyebrow: "Request defaults" },
  overview: { icon: Activity, eyebrow: "Operating picture" },
  analytics: { icon: BarChart3, eyebrow: "Usage intelligence" },
  "budget-usage": { icon: CircleGauge, eyebrow: "Spend intelligence" },
  requests: { icon: ScanLine, eyebrow: "Request explorer" },
  learning: { icon: BrainCircuit, eyebrow: "Adaptive intelligence" },
  belief: { icon: Sparkles, eyebrow: "Adaptive intelligence" },
  convergence: { icon: ArrowLeftRight, eyebrow: "Adaptive intelligence" },
  "guardrail-health": { icon: ShieldCheck, eyebrow: "Safety intelligence" },
  audit: { icon: ScanLine, eyebrow: "Control-plane accountability" },
  "budget-trust": { icon: ShieldCheck, eyebrow: "Recovery visibility" },
  quality: { icon: ShieldCheck, eyebrow: "Evidence-guarded routing" },
  organizations: { icon: Building2, eyebrow: "Workspace administration" },
  apps: { icon: Blocks, eyebrow: "Application workspace" },
  users: { icon: Users, eyebrow: "People & access" },
  scopes: { icon: Network, eyebrow: "Access architecture" },
  onboard: { icon: UserPlus, eyebrow: "People & access" },
  setup: { icon: GitBranch, eyebrow: "Organization blueprint" },
};
export function pageIdentity(key: string): Identity {
  return PAGE_IDENTITY[key] ?? { icon: Fingerprint, eyebrow: "Gateway workspace" };
}
export function navigationIcon(path: string): LucideIcon {
  return pageIdentity(path === "/admin-area" ? "organizations" : path.split("/").at(-1)!).icon;
}
