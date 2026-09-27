import { cn } from "@/lib/utils";

/**
 * The working-treatment table (density rule, high end): white ground,
 * hairline row dividers, near-white header band, no zebra paint. Data cells
 * that carry measurements use .font-data at the call site.
 */
export function RegistryTable({
  head,
  children,
  className,
}: {
  head: React.ReactNode;
  children: React.ReactNode;
  className?: string;
}) {
  return (
    <div className={cn("data-surface relative overflow-x-auto rounded-(--radius-card) border border-hairline", className)}>
      <table className="console-table w-full border-collapse text-sm">
        <thead>
          <tr className="border-b border-hairline bg-surface text-left text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">
            {head}
          </tr>
        </thead>
        {/* rows ease their hover paint (the motion system's fast token) */}
        <tbody className="divide-y divide-hairline bg-ground [&>tr]:transition-colors [&>tr]:duration-(--duration-fast) [&>tr]:ease-(--ease-out)">{children}</tbody>
      </table>
    </div>
  );
}

export function Th({ children, className }: { children?: React.ReactNode; className?: string }) {
  return <th className={cn("px-4 py-2.5 font-medium", className)}>{children}</th>;
}

export function Td({ children, className }: { children?: React.ReactNode; className?: string }) {
  return <td className={cn("px-4 py-3 align-middle", className)}>{children}</td>;
}
