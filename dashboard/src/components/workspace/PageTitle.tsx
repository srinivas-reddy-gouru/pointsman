import type { ReactNode } from "react";
import { pageIdentity } from "@/shell/pageIdentity";
import { cn } from "@/lib/utils";

/** A consistent identity for each workspace, without adding requests or invented status. */
export function PageTitle({ page, children, className }: { page: string; children: ReactNode; className?: string }) {
  const { icon: Icon, eyebrow } = pageIdentity(page);
  return <div className="page-heading" data-page-identity={page}>
    <div className="page-heading-icon" aria-hidden><Icon strokeWidth={1.65} /></div>
    <div className="min-w-0"><p className="page-eyebrow">{eyebrow}</p><h1 className={cn("text-ink", className)}>{children}</h1></div>
  </div>;
}
