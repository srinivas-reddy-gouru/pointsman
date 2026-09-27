import { Link } from "react-router-dom";
import { ArrowUpRight, Route, SlidersHorizontal, Workflow } from "lucide-react";

const WORKSPACES = [
  { id: "studio", title: "Configuration Studio", purpose: "Understand & prepare", description: "Explore settings. Try local drafts. Review what to deploy.", icon: SlidersHorizontal },
  { id: "canvas", title: "Request Canvas", purpose: "See the whole journey", description: "Inspect gateway stages and trace a sample request.", icon: Workflow },
  { id: "routing", title: "Routing", purpose: "Explain model selection", description: "Explore selection rules, candidates and fallback paths.", icon: Route },
] as const;

/** Task navigation, not another settings editor or an invented live-status display. */
export function ControlWorkspaces({ active }: { active: typeof WORKSPACES[number]["id"] }) {
  return <nav className="control-workspaces" aria-label="Choose a control workspace">
    {WORKSPACES.map(({ id, title, purpose, description, icon: Icon }) => (
      <Link key={id} to={`/control/${id}`} aria-current={active === id ? "page" : undefined}>
        <span className="workspace-link-icon"><Icon aria-hidden size={19} /></span>
        <span><small>{purpose}</small><strong>{title}</strong><span>{description}</span></span>
        <ArrowUpRight className="workspace-link-arrow" size={15} aria-hidden />
      </Link>
    ))}
  </nav>;
}
