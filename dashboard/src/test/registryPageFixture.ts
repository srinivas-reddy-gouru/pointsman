/** Test server: filters BEFORE slicing, so off-page searches need another HTTP request. */
export function providerPage(url: string, rows: unknown[]) {
  const q = new URL(url, "http://localhost").searchParams;
  const page = Number(q.get("page") ?? 0), size = Number(q.get("size") ?? 25);
  const search = (q.get("search") ?? "").trim().toLowerCase();
  const matches = (rows as { name: string; adapter_type: string; base_url?: string }[])
    .filter(p => `${p.name} ${p.adapter_type} ${p.base_url ?? ""}`.toLowerCase().includes(search));
  const items = matches.slice(page * size, (page + 1) * size);
  return { items, total: matches.length, page, size, modelCounts: Object.fromEntries(items.map(p => [p.name, 0])) };
}
