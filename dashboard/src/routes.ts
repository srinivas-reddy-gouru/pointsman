import OperationalReadiness from "@/pages/control/OperationalReadiness";
import CapacityTuning from "@/pages/control/CapacityTuning";
import RecoveryAssistant from "@/pages/observe/RecoveryAssistant";
import Investigate from "@/pages/observe/Investigate";
import JevSetup from "@/pages/control/JevSetup";
import Delivery from "@/pages/control/Delivery";
import GetStarted from "@/pages/connect/GetStarted";
import Memberships from "@/pages/admin/Memberships";
import Accounts from "@/pages/admin/Accounts";
import AuditLog from "@/pages/admin/AuditLog";
import BudgetTrust from "@/pages/observe/BudgetTrust";
import QualityRouting from "@/pages/control/QualityRouting";
/**
 * The route table: every real page, by path.
 *
 * <p>Lifted out of {@code App.tsx} so that file exports only components. A module exporting both a
 * component and a constant breaks Fast Refresh for everything in it - React cannot tell whether the
 * non-component export is safe to swap, so it falls back to a full reload. That was one of the two
 * lint errors standing between this package and a `lint` step in CI, and the split is worth having
 * on its own terms: the shell and the map of what it can render are different concerns.
 *
 * <p><b>Not every page is here.</b> The hierarchy drill's levels take route params and are wired
 * directly in the shell's route tree, so they stay imported there. This table is the FLAT nav
 * pages only, which is exactly what the pin below needs it to be.
 *
 * <p>Exported for the M-NAV-NO-DEAD-ITEMS pin: every nav path must resolve here. A nav item with no
 * page behind it is a lying control, and the pin makes that structural. The Placeholder fallback in
 * the shell stays as defense in depth, but the pin ensures it never renders for a nav item.
 */
import Providers from "@/pages/connect/Providers";
import Models from "@/pages/connect/Models";
import ModelCatalog from "@/pages/connect/ModelCatalog";
import Playground from "@/pages/connect/Playground";
import Keys from "@/pages/connect/Keys";
import Import from "@/pages/connect/Import";
import ControlCanvas from "@/pages/control/Canvas";
import ConfigurationStudio from "@/pages/control/ConfigurationStudio";
import ControlRouting from "@/pages/control/Routing";
import ControlGuardrails from "@/pages/control/Guardrails";
import ControlBudgets from "@/pages/control/Budgets";
import ControlCache from "@/pages/control/Cache";
import ControlRetention from "@/pages/control/Retention";
import ModelDefaults from "@/pages/control/ModelDefaults";
import Requests from "@/pages/observe/Requests";
import Overview from "@/pages/observe/Overview";
import Analytics from "@/pages/observe/Analytics";
import BudgetUsage from "@/pages/observe/BudgetUsage";
import Learning from "@/pages/observe/Learning";
import BeliefState from "@/pages/observe/BeliefState";
import Convergence from "@/pages/observe/Convergence";
import GuardrailHealth from "@/pages/observe/GuardrailHealth";
import AdminHierarchyHome from "@/pages/admin/hierarchy/AdminHierarchyHome";
import ScopeTree from "@/pages/admin/hierarchy/ScopeTree";
import OnboardPeople from "@/pages/admin/OnboardPeople";
import OrgSetup from "@/pages/admin/OrgSetup";

export const PAGES: Record<string, React.ComponentType> = {
  "/control/capacity": CapacityTuning,
  "/control/readiness": OperationalReadiness,
  "/observe/recovery": RecoveryAssistant,
  "/observe/investigate": Investigate,
  "/control/jev": JevSetup,
  "/control/quality": QualityRouting,
  "/control/delivery": Delivery,
  "/connect/start": GetStarted,
  "/admin-area/members": Memberships,
  "/admin-area/accounts": Accounts,
  "/connect/providers": Providers,
  "/connect/models": Models,
  "/connect/catalog": ModelCatalog,
  "/connect/playground": Playground,
  "/connect/keys": Keys,
  "/connect/import": Import,
  "/control/canvas": ControlCanvas,
  "/control/studio": ConfigurationStudio,
  "/control/routing": ControlRouting,
  "/control/guardrails": ControlGuardrails,
  "/control/budgets": ControlBudgets,
  "/control/cache": ControlCache,
  "/control/retention": ControlRetention,
  "/control/model-defaults": ModelDefaults,
  "/observe/requests": Requests,
  "/observe/overview": Overview,
  "/observe/analytics": Analytics,
  "/observe/budget-usage": BudgetUsage,
  "/observe/budget-trust": BudgetTrust,
  "/admin-area/audit": AuditLog,
  "/observe/learning": Learning,
  "/observe/belief": BeliefState,
  "/observe/convergence": Convergence,
  "/observe/guardrail-health": GuardrailHealth,
  // Slice 1a — /admin-area resolves the role-scoped root; the drill levels are explicit nested
  // routes (below), outside the NAV loop, so breadcrumbs + deep-linking work.
  "/admin-area": AdminHierarchyHome,
  "/admin-area/scopes": ScopeTree,
  "/admin-area/onboard": OnboardPeople,
  "/admin-area/setup": OrgSetup,
};
