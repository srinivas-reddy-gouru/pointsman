import { useEffect, useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { ArrowRight, BookOpen, Command, Search } from "lucide-react";
import type { Me } from "@/lib/api";
import { visibleSections } from "@/shell/nav";
import { guideFor, PAGE_GUIDES } from "@/shell/pageGuides";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";

export function WorkspaceTools({ me, pathname }: { me: Me; pathname: string }) {
  const [searchOpen, setSearchOpen] = useState(false);
  const [guideOpen, setGuideOpen] = useState(false);
  const [query, setQuery] = useState("");
  const navigate = useNavigate();
  const sections = visibleSections(me);
  const pages = sections.flatMap((s) => s.pages.map((p) => ({ ...p, section: s.label, name: p.labelFor?.(me) ?? p.label })));
  const visible = new Set(pages.map((p) => p.path));
  const guide = guideFor(pathname);
  const matches = pages.filter((p) => `${p.name} ${p.section} ${PAGE_GUIDES[p.path]?.purpose ?? ""} ${PAGE_GUIDES[p.path]?.steps.join(" ") ?? ""}`.toLowerCase().includes(query.trim().toLowerCase()));
  useEffect(() => {
    function key(event: KeyboardEvent) { if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === "k") { event.preventDefault(); setSearchOpen((v) => !v); } }
    window.addEventListener("keydown", key); return () => window.removeEventListener("keydown", key);
  }, []);
  return <div className="flex items-center gap-1.5">
    <Button variant="outline" size="sm" aria-label="Search pages and tasks" onClick={() => setSearchOpen(true)}><Search aria-hidden /><span className="hidden xl:inline">Find anything</span><kbd className="hidden items-center gap-0.5 rounded border border-hairline px-1 text-[10px] text-ink-faint xl:flex"><Command className="!size-2.5" aria-hidden />K</kbd></Button>
    {guide && <Button variant="ghost" size="sm" aria-label="How this page works" onClick={() => setGuideOpen(true)}><BookOpen aria-hidden /><span className="hidden lg:inline">Page guide</span></Button>}
    <Dialog open={searchOpen} onOpenChange={(open) => { setSearchOpen(open); if (!open) setQuery(""); }}><DialogContent className="max-w-xl"><DialogTitle>What would you like to do?</DialogTitle><DialogDescription>Find a page by name or task. Results follow your workspace access.</DialogDescription><Input type="search" aria-label="Search pages and tasks" placeholder="Try budget, fallback, or teammate..." value={query} onChange={(e) => setQuery(e.target.value)} autoFocus onKeyDown={(e) => { if (e.key === "Enter" && matches.length === 1) { navigate(matches[0].path); setSearchOpen(false); setQuery(""); } }} />
      <div className="max-h-[50vh] space-y-1 overflow-auto">{matches.map((p) => <Link key={p.path} to={p.path} onClick={() => { setSearchOpen(false); setQuery(""); }} className="group flex items-center justify-between gap-3 rounded-xl p-3 hover:bg-primary-wash"><div><p className="text-sm font-medium">{p.name}<span className="ml-2 text-[11px] font-normal text-ink-faint">{p.section}</span></p><p className="mt-1 text-xs leading-5 text-ink-soft">{PAGE_GUIDES[p.path]?.purpose}</p></div><ArrowRight className="size-4 shrink-0 text-ink-faint group-hover:text-primary" aria-hidden /></Link>)}{matches.length === 0 && <p role="status" className="p-5 text-sm text-ink-soft">No matching pages in your workspace. Try another task.</p>}</div>
    </DialogContent></Dialog>
    <Dialog open={guideOpen} onOpenChange={setGuideOpen}><DialogContent className="max-w-lg"><DialogTitle>{guide?.purpose ?? "Page guide"}</DialogTitle><DialogDescription>A short path from understanding to action.</DialogDescription><ol className="space-y-5 py-2">{guide?.steps.map((s, i) => <li key={s} className="flex items-start gap-3"><span className="flex size-7 shrink-0 items-center justify-center rounded-lg bg-primary-wash font-data text-xs text-primary-deep">{i + 1}</span><p className="pt-1 text-sm leading-6">{s}</p></li>)}</ol><p className="rounded-xl border border-hairline bg-surface p-4 text-xs leading-6 text-ink-soft">{guide?.caution}</p><div className="flex flex-wrap gap-2">{guide?.next.filter((n) => visible.has(n.path.split("?")[0])).map((n) => <Button key={n.path} asChild variant="outline" size="sm"><Link to={n.path} onClick={() => setGuideOpen(false)}>{n.label}<ArrowRight aria-hidden /></Link></Button>)}</div></DialogContent></Dialog>
  </div>;
}
