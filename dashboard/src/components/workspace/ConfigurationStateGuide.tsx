import { CONFIGURATION_GUIDANCE } from "@/lib/configurationGuidance";

/** Contextual help only. No lifecycle label here is a status badge for the current row. */
export function ConfigurationStateGuide({ pathname }: { pathname: string }) {
  const guide = CONFIGURATION_GUIDANCE[pathname] ?? (pathname.startsWith("/admin-area/orgs/") ? CONFIGURATION_GUIDANCE["/admin-area"] : undefined);
  if (!guide) return null;
  return <details className="mb-5 rounded-(--radius-card) border border-hairline bg-surface/40 px-4 py-3 text-sm">
    <summary className="cursor-pointer font-medium">What changes here, and how to verify it</summary>
    <p className="mt-3 max-w-[76ch] leading-6">{guide.purpose}</p>
    <dl className="mt-4 space-y-3 text-xs leading-5">{[
      ["Who it affects", guide.scope], ["Value and provenance", guide.source],
      ["Saving and activation", guide.activation], ["Failure or conflict", guide.refusal],
      ["Verification", guide.verify],
    ].map(([label, value]) => <div key={label}><dt className="font-semibold">{label}</dt><dd className="mt-1 max-w-[90ch] text-ink-soft">{value}</dd></div>)}</dl>
    <p className="mt-4 text-xs leading-5">Local draft, Saved configuration, Deployment required, Observed effective value and Behavior verified describe separate facts. A remembered step or successful save cannot establish all of them.</p>
    <a className="mt-3 inline-block text-xs underline" href={`https://github.com/srinivas-reddy-gouru/pointsman/blob/main/docs/${guide.reference}`}>Read the relevant guide</a>
  </details>;
}
